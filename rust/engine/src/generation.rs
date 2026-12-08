//! The reply being generated: at most one at a time, streamed into memory and saved to the chat as
//! it arrives, so a crash or a broken stream keeps what came. The app polls it, and a poll can
//! wait for news.
//!
//! Saving is a database commit, slow next to the stream: it runs on its own task from a copy of
//! the reply, so neither the stream nor a poll ever waits on it.

use crate::api::{self, ChatMessage, Delta, Effort, Sampling};
use crate::config::{self, Config};
use crate::error::{Error, Result};
use crate::log::Log;
use crate::model::{Character, LoreEntry, Message, Persona, Source};
use crate::store::Store;
use crate::{Engine, ext, lock, prompt, world};
use glomar::zeroize::Zeroizing;
use serde::Deserialize;
use serde_json::{Value, json};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// The most messages a prompt reads back.
pub(crate) const HISTORY: usize = 1000;
/// How many times a reply may go back to the model with tool results before it's taken as it is.
const MAX_TOOL_ROUNDS: usize = 2;
/// While streaming, what arrived is saved this often, even if the stream then goes quiet. Each save
/// rewrites the whole reply: more often would cost storage wear for little.
const SAVE_EVERY: Duration = Duration::from_secs(1);
/// The longest a poll waits for news.
const MAX_WAIT: Duration = Duration::from_secs(10);
/// Tells jobs apart: a stopped task still running to its next await point must not touch the next.
static SERIAL: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "snake_case")]
enum Mode {
    /// A new reply.
    New,
    /// Another version of the last reply.
    Swipe,
    /// More of the last reply.
    Continue,
}

#[derive(Debug, Clone, Copy, Deserialize)]
pub(crate) struct Generate {
    chat_id: i64,
    mode: Mode,
}

/// How much of the reply the app already has (the byte lengths its last poll reported), and how
/// long to wait for more.
#[derive(Debug, Clone, Copy, Default, Deserialize)]
#[serde(default)]
pub(crate) struct Seen {
    text: usize,
    reasoning: usize,
    wait_ms: u64,
}

/// The generation in flight, until the app has seen it finish.
pub(crate) struct Job {
    serial: u64,
    chat_id: i64,
    mode: Mode,
    /// The reply being swiped or continued, as it was before; `None` for a new one.
    base: Option<Message>,
    /// The reply's id; 0 until a new one is first saved.
    id: i64,
    name: String,
    /// What a continued reply's new text starts with, as the prompt showed it; empty otherwise.
    postfix: String,
    /// The new text, from the postfix on once any has come: as the app shows it and it's saved.
    text: Zeroizing<String>,
    reasoning: Zeroizing<String>,
    /// While the model reasons: since when. It stops at the first visible text.
    thinking_since: Option<Instant>,
    /// Reasoning time of finished stretches.
    thought: Duration,
    /// Something arrived since the last save.
    unsaved: bool,
    finished: bool,
    error: Option<String>,
    /// Shown to the user once, without stopping anything.
    warning: Option<String>,
    message: Option<Message>,
    /// The reply's changes to the memory notes, kept on its swipe.
    changes: Vec<ext::Change>,
    task: Option<tokio::task::AbortHandle>,
}

/// Everything a generation needs, read from the database up front.
struct Request {
    job: Job,
    messages: Vec<ChatMessage>,
    tools: api::Tools,
    /// The notes as the reply starts, its turn, and how many notes there may be.
    memory: (ext::Memory, u64, usize),
    sampling: Sampling,
    backend: api::Backend,
}

impl Engine {
    pub(crate) fn start(&self, a: Generate) -> Result<()> {
        // Held from the check to the new job (job before store, as everywhere): a refused start
        // writes nothing, and a failed prepare takes back its writes (timed lore effects).
        let mut slot = lock(&self.job);
        if slot.as_ref().is_some_and(|j| !j.finished) {
            return Err(Error::Invalid("already generating".into()));
        }
        let Request {
            job,
            messages,
            tools,
            memory: (mut memory, turn, max_notes),
            sampling,
            backend,
        } = {
            let store = self.store();
            store.atomic(|| prepare(&store, a))?
        };
        let serial = SERIAL.fetch_add(1, Ordering::Relaxed);
        let live = Live {
            serial,
            job: Arc::clone(&self.job),
            saving: Arc::clone(&self.saving),
            store: Arc::clone(&self.store),
            log: Arc::clone(&self.log),
        };
        let progress = self.progress.clone();
        let busy = Arc::clone(&self.busy);
        let chat_id = a.chat_id;
        let task = self.runtime.spawn(async move {
            let autosave = tokio::spawn(live.clone().autosave());
            let mut seen_field = None;
            let mut tools = tools;
            let mut result = Ok(());
            for round in 0..=MAX_TOOL_ROUNDS {
                let from = live.lengths();
                let calls = api::chat(&backend, &messages, &tools, &sampling, &live.log, |delta| {
                    let mut slot = lock(&live.job);
                    let Some(job) = live.running(&mut slot) else {
                        return;
                    };
                    if let Some(field) = job.add(delta) {
                        seen_field = Some(field);
                    }
                    drop(slot);
                    progress.send_replace(());
                })
                .await;
                let calls = match calls {
                    Ok(calls) if !calls.is_empty() => calls,
                    Ok(_) => break,
                    Err(e) => {
                        result = Err(e);
                        break;
                    }
                };
                let mut results = Vec::with_capacity(calls.len());
                let mut changes = Vec::new();
                for call in &calls {
                    let (result, change) = memory.apply(call, turn, max_notes, ext::By::Reply);
                    results.push(result);
                    changes.extend(change);
                }
                if let Some(job) = live.running(&mut lock(&live.job)) {
                    job.changes.extend(changes);
                    job.unsaved = true;
                }
                progress.send_replace(());
                // A reply written beside its calls is whole: asking again would cost the prompt twice.
                let Some((text, reasoning)) = live.since(from) else {
                    break;
                };
                if !text.trim().is_empty() || round == MAX_TOOL_ROUNDS {
                    break;
                }
                tools.answer(&text, &reasoning, backend.reasoning_field, &calls, &results);
            }
            autosave.abort();
            drop(messages);
            if let Some(field) = seen_field.filter(|f| *f != backend.reasoning_field) {
                let learned = json!({ "url": backend.url, "field": field });
                let saved = lock(&live.store).set_setting(config::REASONING_FIELD, &learned);
                if let Err(e) = saved {
                    live.log
                        .write("error", || format!("saving the reasoning field: {e}"));
                }
            }
            if let Err(e) = &result {
                live.log.write("error", || format!("generation: {e}"));
            }
            let replied = result.is_ok();
            // A save in progress finishes first: the database blocks.
            tokio::task::block_in_place(|| live.finish(result.err()));
            progress.send_replace(());
            if replied && let Some(_claim) = busy.claim() {
                ext::after_reply(&live.store, &live.log, chat_id).await;
            }
        });
        *slot = Some(Job {
            serial,
            task: Some(task.abort_handle()),
            ..job
        });
        drop(slot);
        Ok(())
    }

    /// What arrived of the reply since `seen`: each piece with the byte offset it starts at (0
    /// when the app's copy can't be extended) and the new length. With nothing new, it first waits
    /// up to `seen.wait_ms` for something to come. Once it reports finishing, the job is gone.
    pub(crate) fn poll(&self, seen: Seen) -> Value {
        // Subscribed before looking: news that comes in between still wakes the wait.
        let mut progress = self.progress.subscribe();
        let wait = Duration::from_millis(seen.wait_ms).min(MAX_WAIT);
        if !wait.is_zero() && !self.has_news(seen) {
            // Closing ends the wait like news does; the answer is the same either way.
            let _ = self.until_closing(async {
                let _ = tokio::time::timeout(wait, progress.changed()).await;
                Ok(())
            });
        }
        let mut slot = lock(&self.job);
        let Some(job) = slot.as_mut() else {
            return json!({ "running": false });
        };
        let (text_at, text) = since(&job.text, seen.text);
        let (reasoning_at, reasoning) = since(&job.reasoning, seen.reasoning);
        let out = json!({
            "running": !job.finished,
            "chat_id": job.chat_id,
            "id": job.id,
            "text": text,
            "text_at": text_at,
            "text_end": job.text.len(),
            "reasoning": reasoning,
            "reasoning_at": reasoning_at,
            "reasoning_end": job.reasoning.len(),
            "thinking": job.thinking_since.is_some(),
            "thought_ms": job.thought_ms(),
            "error": job.error,
            "warning": job.warning.take(),
            "message": job.message,
            "changes": job.changes,
        });
        if job.finished {
            *slot = None;
        }
        drop(slot);
        out
    }

    fn has_news(&self, seen: Seen) -> bool {
        lock(&self.job).as_ref().is_none_or(|j| {
            j.finished
                || j.warning.is_some()
                || j.text.len() != seen.text
                || j.reasoning.len() != seen.reasoning
        })
    }

    /// The reply in flight is saved again and again by its id: a change to it, or its chat going,
    /// stops it first (keeping what arrived), so a later save can't undo the change or bring the
    /// reply back.
    pub(crate) fn stop_if_touched(&self, method: &str, args: &Value) {
        // A save in progress has committed the reply but not yet noted its id: wait for it.
        let target = {
            let _saving = lock(&self.saving);
            lock(&self.job)
                .as_ref()
                .filter(|j| !j.finished)
                .map(|j| (j.chat_id, j.id))
        };
        let Some((chat_id, reply)) = target else {
            return;
        };
        let id = args.get("id").and_then(Value::as_i64).unwrap_or(0);
        let touched = match method {
            "messages.delete"
            | "messages.delete_swipe"
            | "messages.edit"
            | "messages.hide"
            | "messages.swipe" => reply != 0 && id == reply,
            // Its neighbour can be the reply.
            "messages.move" => self.store().message(id).is_ok_and(|m| m.chat_id == chat_id),
            "chats.delete" => id == chat_id,
            "characters.delete" => self
                .store()
                .chat_character(chat_id)
                .is_ok_and(|character| character == id),
            _ => false,
        };
        if touched {
            self.stop();
        }
    }

    /// Refuses the extensions' writes to a chat while a reply is written in it: they change its
    /// messages, which the reply's next save would write over. The self scan waits for any reply.
    pub(crate) fn refuse_under_reply(&self, method: &str, args: &Value) -> Result<()> {
        if !matches!(
            method,
            "ext.memory" | "ext.summary.set" | "ext.summary.reset" | "store.scan"
        ) {
            return Ok(());
        }
        let chat_id = args.get("chat_id").and_then(Value::as_i64).unwrap_or(0);
        let busy = lock(&self.job)
            .as_ref()
            .is_some_and(|j| !j.finished && (method == "store.scan" || j.chat_id == chat_id));
        if busy {
            return Err(Error::Invalid("wait for the reply to finish".into()));
        }
        Ok(())
    }

    /// Stops the generation, keeping what arrived.
    pub(crate) fn stop(&self) {
        let _saving = lock(&self.saving);
        let mut slot = lock(&self.job);
        if let Some(job) = slot.as_mut()
            && !job.finished
        {
            if let Some(task) = job.task.take() {
                task.abort();
            }
            self.log.write("event", || "generation stopped".into());
            finish(job, &self.store(), None);
        }
        drop(slot);
        self.progress.send_replace(());
    }
}

/// `s` from byte `from` on, and `from`; all of `s` and 0 when `from` isn't a boundary in it.
fn since(s: &str, from: usize) -> (usize, &str) {
    s.get(from..).map_or((0, s), |rest| (from, rest))
}

/// What the task generating a reply shares with the engine.
#[derive(Clone)]
struct Live {
    serial: u64,
    job: Arc<Mutex<Option<Job>>>,
    saving: Arc<Mutex<()>>,
    store: Arc<Mutex<Store>>,
    log: Arc<Log>,
}

impl Live {
    /// This task's job, while it runs: a stopped task still running to its next await point
    /// mustn't touch the next one's.
    fn running<'a>(&self, slot: &'a mut Option<Job>) -> Option<&'a mut Job> {
        slot.as_mut()
            .filter(|j| j.serial == self.serial && !j.finished)
    }

    /// Saves what arrived every [`SAVE_EVERY`], until the job is over.
    async fn autosave(self) {
        let mut every = tokio::time::interval(SAVE_EVERY);
        every.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        every.tick().await;
        loop {
            every.tick().await;
            let live = self.clone();
            if !matches!(
                tokio::task::spawn_blocking(move || live.save()).await,
                Ok(true)
            ) {
                return;
            }
        }
    }

    /// Saves a copy of the reply as it stands, if anything arrived since the last save; false once
    /// the job is over. Only the copy is taken under the job's lock.
    fn save(&self) -> bool {
        let _saving = lock(&self.saving);
        let reply = {
            let mut slot = lock(&self.job);
            let Some(job) = self.running(&mut slot) else {
                return false;
            };
            if !std::mem::take(&mut job.unsaved) {
                return true;
            }
            job.reply()
        };
        let Some(reply) = reply else {
            return true;
        };
        let saved = lock(&self.store).save_message(&reply);
        let mut slot = lock(&self.job);
        if let Some(job) = self.running(&mut slot) {
            match saved {
                Ok(id) => job.id = id,
                Err(e) => {
                    job.unsaved = true;
                    self.log.write("error", || format!("saving the reply: {e}"));
                }
            }
        }
        true
    }

    /// Where the job's text and reasoning end now.
    fn lengths(&self) -> (usize, usize) {
        lock(&self.job)
            .as_ref()
            .map_or((0, 0), |j| (j.text.len(), j.reasoning.len()))
    }

    /// The text and reasoning that came since `from` ([`Self::lengths`]); `None` once the job is
    /// over.
    fn since(&self, (text, reasoning): (usize, usize)) -> Option<(String, String)> {
        let part = |s: &str, from: usize| s.get(from..).unwrap_or_default().to_owned();
        let mut slot = lock(&self.job);
        let new = self
            .running(&mut slot)
            .map(|job| (part(&job.text, text), part(&job.reasoning, reasoning)));
        drop(slot);
        new
    }

    fn finish(&self, error: Option<Error>) {
        let _saving = lock(&self.saving);
        if let Some(job) = lock(&self.job).as_mut().filter(|j| j.serial == self.serial) {
            finish(job, &lock(&self.store), error);
        }
    }
}

impl Job {
    /// Takes in a piece of the reply; for reasoning, the field it came in.
    fn add(&mut self, delta: Delta<'_>) -> Option<&'static str> {
        self.unsaved = true;
        match delta {
            Delta::Text(t) => {
                if !t.trim().is_empty() {
                    self.stop_thinking();
                }
                if self.text.is_empty() && !t.is_empty() {
                    self.text.push_str(&self.postfix);
                }
                self.text.push_str(t);
                None
            }
            Delta::Reasoning(r, field) => {
                if !r.is_empty() && self.thinking_since.is_none() && self.text.trim().is_empty() {
                    self.thinking_since = Some(Instant::now());
                }
                self.reasoning.push_str(r);
                Some(field)
            }
        }
    }

    fn stop_thinking(&mut self) {
        if let Some(since) = self.thinking_since.take() {
            self.thought = self.thought.saturating_add(since.elapsed());
        }
    }

    /// Time spent reasoning so far, the stretch in progress included.
    fn thought_ms(&self) -> u64 {
        let running = self.thinking_since.map_or(Duration::ZERO, |s| s.elapsed());
        u64::try_from(self.thought.saturating_add(running).as_millis()).unwrap_or(u64::MAX)
    }
}

fn prepare(store: &Store, a: Generate) -> Result<Request> {
    let s = Config::load(store)?;
    let backend = config::backend(store)?;
    let character = store.character(store.chat_character(a.chat_id)?)?;
    let persona = config::persona(store)?;
    let mut history = store.messages(a.chat_id, HISTORY, 0)?;
    let last = history.last().filter(|m| !m.is_user && !m.is_system);
    let base = match (a.mode, last) {
        (Mode::New, _) => None,
        (_, Some(m)) => Some(m.clone()),
        _ => {
            return Err(Error::Invalid(
                "there's no reply to swipe or continue".into(),
            ));
        }
    };
    // A reply on its way counts as using the chat, even before it's saved.
    store.unmark_chat(a.chat_id)?;
    if a.mode == Mode::Swipe {
        history.pop();
    }
    let lore = lore(store, &s, &character, &persona, &history, a, true)?;
    let warning = lore
        .overflow_warning
        .then(|| "World info budget reached.".to_owned());
    let extensions = ext::prompt(store, &s, a.chat_id, &history, a.mode == Mode::Continue)?;
    history.retain(|m| m.id > extensions.covered);
    let prompts = prompts(&s);
    let input = prompt::Input {
        inserts: &extensions.inserts,
        ..input(&s, &character, &persona, &history, &lore, &prompts, a.mode)
    };
    let reply_tokens = input.reply_tokens;
    let messages = prompt::build(&input)?;
    let sampling = sampling(&s, reply_tokens);
    Ok(Request {
        job: Job {
            serial: 0,
            chat_id: a.chat_id,
            mode: a.mode,
            id: base.as_ref().map_or(0, |m| m.id),
            base,
            name: character.name,
            postfix: if a.mode == Mode::Continue {
                prompts.postfix.clone()
            } else {
                String::new()
            },
            text: Zeroizing::new(String::new()),
            reasoning: Zeroizing::new(String::new()),
            thinking_since: None,
            thought: Duration::ZERO,
            unsaved: false,
            finished: false,
            error: None,
            warning,
            message: None,
            changes: Vec::new(),
            task: None,
        },
        messages,
        tools: extensions.tools,
        memory: (extensions.memory, extensions.turn, extensions.max_notes),
        sampling,
        backend,
    })
}

/// Tokens the prompts take in `chat_id` (0: none open, only the prompt manager's), before any chat
/// message. Reads only: the chat's timed lore effects stay as they are.
pub(crate) fn prompt_tokens(store: &Store, chat_id: i64) -> Result<usize> {
    next_prompt(store, chat_id, |input| Ok(prompt::prompt_tokens(input)))
}

/// Tokens by prompt for the next message in `chat_id` (0: none open), as [`prompt::breakdown`].
pub(crate) fn prompt_breakdown(
    store: &Store,
    chat_id: i64,
    ids: &[String],
) -> Result<prompt::Breakdown> {
    next_prompt(store, chat_id, |input| prompt::breakdown(input, ids))
}

/// The prompt for the next message in `chat_id`, with `instruction` (macros filled) after it, for
/// a one-off request on the chat's connection. Reads only, like [`prompt_breakdown`].
pub(crate) fn side_request(
    store: &Store,
    chat_id: i64,
    instruction: &str,
) -> Result<(api::Backend, Vec<ChatMessage>, Sampling)> {
    if chat_id == 0 {
        return Err(Error::Invalid("open a chat first".into()));
    }
    let backend = config::backend(store)?;
    let s = Config::load(store)?;
    let (mut messages, reply_tokens, instruction) = next_prompt(store, chat_id, |input| {
        Ok((
            prompt::build(input)?,
            input.reply_tokens,
            prompt::macros(instruction, &input.character.name, &input.persona.name),
        ))
    })?;
    messages.push(ChatMessage {
        role: api::Role::System,
        content: instruction,
    });
    Ok((backend, messages, sampling(&s, reply_tokens)))
}

/// Hands `f` the input of the next message's prompt in `chat_id`, without changing anything: the
/// chat's timed lore effects stay as they are.
fn next_prompt<T>(
    store: &Store,
    chat_id: i64,
    f: impl FnOnce(&prompt::Input<'_>) -> Result<T>,
) -> Result<T> {
    let s = Config::load(store)?;
    let persona = config::persona(store)?;
    let a = Generate {
        chat_id,
        mode: Mode::New,
    };
    let (character, mut history, lore) = if chat_id == 0 {
        (
            Character::default(),
            Vec::new(),
            world::Activated::default(),
        )
    } else {
        let character = store.character(store.chat_character(chat_id)?)?;
        let history = store.messages(chat_id, HISTORY, 0)?;
        let lore = lore(store, &s, &character, &persona, &history, a, false)?;
        (character, history, lore)
    };
    let extensions = ext::prompt(store, &s, chat_id, &history, false)?;
    history.retain(|m| m.id > extensions.covered);
    let prompts = prompts(&s);
    f(&prompt::Input {
        inserts: &extensions.inserts,
        ..input(&s, &character, &persona, &history, &lore, &prompts, a.mode)
    })
}

/// The prompt builder's input from the settings and what was read for this chat.
fn input<'a>(
    s: &Config,
    character: &'a Character,
    persona: &'a Persona,
    history: &'a [Message],
    lore: &'a world::Activated,
    prompts: &'a Prompts,
    mode: Mode,
) -> prompt::Input<'a> {
    prompt::Input {
        character,
        persona,
        history,
        lore,
        order: &prompts.order,
        texts: &prompts.texts,
        formats: prompt::Formats {
            world_info: s.text("openai.wi_format", "{0}"),
            scenario: s.text("openai.scenario_format", "{{scenario}}"),
            personality: s.text("openai.personality_format", "{{personality}}"),
            new_chat: s.text("openai.new_chat_prompt", "[Start a new Chat]"),
            new_example_chat: s.text("openai.new_example_chat_prompt", "[Example Chat]"),
            continue_nudge: s.text(
                "openai.continue_nudge_prompt",
                prompt::DEFAULT_CONTINUE_NUDGE,
            ),
        },
        squash: s.flag("openai.squash_system_messages", false),
        names: match s.text("openai.names_behavior", "Default").as_str() {
            "None" => prompt::Names::Never,
            "Message Content" => prompt::Names::Always,
            _ => prompt::Names::PastPersonas,
        },
        continue_prefill: s.flag("openai.continue_prefill", false),
        continue_postfix: &prompts.postfix,
        context_tokens: context_tokens(s),
        reply_tokens: s.count("openai.max_tokens", 300, 0, 1_048_576),
        continue_last: mode == Mode::Continue,
        inserts: &[],
    }
}

/// The World Info activated for this generation: persona, character and global lore, each book
/// once. With `save`, the chat's timed effects move on.
fn lore(
    store: &Store,
    s: &Config,
    character: &Character,
    persona: &Persona,
    history: &[Message],
    a: Generate,
    save: bool,
) -> Result<world::Activated> {
    let global_ids = s.ids("world_info.active");
    let mut global = Vec::new();
    for &book in &global_ids {
        global.extend(store.entries(book)?);
    }
    let own = |book: i64, other: i64| -> Result<Vec<LoreEntry>> {
        if book == 0 || book == other || global_ids.contains(&book) {
            return Ok(Vec::new());
        }
        store.entries(book)
    };
    let persona_lore = own(persona.lorebook, 0)?;
    let character_lore = own(character.world, persona.lorebook)?;
    let names = s.flag("world_info.include_names", true);
    let messages: Vec<String> = history
        .iter()
        .rev()
        .filter(|m| !m.is_system)
        .map(|m| {
            if names {
                format!("{}: {}", m.name, m.text())
            } else {
                m.text().to_owned()
            }
        })
        .collect();
    let sources = [
        (Source::PersonaDescription, persona.description.as_str()),
        (Source::CharacterDescription, character.description.as_str()),
        (Source::CharacterPersonality, character.personality.as_str()),
        (
            Source::CharacterDepthPrompt,
            character.depth_prompt.prompt.as_str(),
        ),
        (Source::Scenario, character.scenario.as_str()),
        (Source::CreatorNotes, character.creator_notes.as_str()),
    ];
    let settings = world::Settings {
        depth: s.count("world_info.depth", 2, 0, 1000),
        budget_percent: s.count("world_info.budget", 25, 1, 100),
        budget_cap: s.count("world_info.budget_cap", 0, 0, 65536),
        min_activations: s.count("world_info.min_activations", 0, 0, 100),
        min_activations_depth_max: s.count("world_info.min_activations_depth_max", 0, 0, 100),
        max_recursion_steps: s.count("world_info.max_recursion_steps", 0, 0, 10),
        strategy: match s.text("world_info.character_strategy", "").as_str() {
            "Sorted Evenly" => world::Strategy::Evenly,
            "Global Lore First" => world::Strategy::GlobalFirst,
            _ => world::Strategy::CharacterFirst,
        },
        recursive: s.flag("world_info.recursive", false),
        overflow_alert: s.flag("world_info.overflow_alert", false),
        matching: world::Matching {
            case_sensitive: s.flag("world_info.case_sensitive", false),
            whole_words: s.flag("world_info.match_whole_words", false),
            group_scoring: s.flag("world_info.use_group_scoring", false),
        },
    };
    let scan = world::Scan {
        settings: &settings,
        messages: &messages,
        sources: &sources,
        trigger: match a.mode {
            Mode::New => "normal",
            Mode::Swipe => "swipe",
            Mode::Continue => "continue",
        },
        character: &character.name,
        tags: &character.tags,
        chat_length: store
            .message_count(a.chat_id)?
            .saturating_sub(usize::from(a.mode == Mode::Swipe)),
        max_context: context_tokens(s),
    };
    let books = world::Books {
        persona: &persona_lore,
        character: &character_lore,
        global: &global,
    };
    let fill = |text: &str| prompt::macros(text, &character.name, &persona.name);
    let mut timed = store.timed(a.chat_id)?;
    let activated = world::scan(&scan, &books, &mut timed, &fill);
    if save {
        store.set_timed(a.chat_id, &timed)?;
    }
    Ok(activated)
}

/// The context size; 0 (the default) is unlimited.
fn context_tokens(s: &Config) -> usize {
    match s.count("openai.max_context", 0, 0, 16_777_216) {
        0 => usize::MAX,
        n => n,
    }
}

/// The request's generation settings. A reply limit of 0 sends none.
fn sampling(s: &Config, reply_tokens: usize) -> Sampling {
    Sampling {
        max_tokens: (reply_tokens > 0).then(|| u32::try_from(reply_tokens).unwrap_or(u32::MAX)),
        temperature: s.number("openai.temp", 1.0),
        top_p: s.number("openai.top_p", 1.0),
        seed: s.whole("openai.seed", -1, -1, i64::MAX),
        reasoning_effort: match s.text("openai.reasoning_effort", "Auto").as_str() {
            "Minimum" => Some(Effort::Minimum),
            "Low" => Some(Effort::Low),
            "Medium" => Some(Effort::Medium),
            "High" => Some(Effort::High),
            "Maximum" => Some(Effort::Maximum),
            _ => None,
        },
        verbosity: match s.text("openai.verbosity", "Auto").as_str() {
            "Low" => Some("low"),
            "Medium" => Some("medium"),
            "High" => Some("high"),
            _ => None,
        },
        stream: s.flag("openai.stream", true),
    }
}

/// The prompt manager's settings.
struct Prompts {
    /// The enabled prompts in order.
    order: Vec<String>,
    /// The prompts with text of their own.
    texts: Vec<prompt::Text>,
    /// What a continued reply gets before the new text.
    postfix: String,
}

fn prompts(s: &Config) -> Prompts {
    let order = s
        .value("openai.prompt_order")
        .and_then(Value::as_array)
        .map_or_else(
            || {
                prompt::DEFAULT_ORDER
                    .iter()
                    .filter(|(_, on)| *on)
                    .map(|(id, _)| (*id).to_owned())
                    .collect()
            },
            |list| {
                list.iter()
                    .filter(|p| p.get("enabled").and_then(Value::as_bool) != Some(false))
                    .filter_map(|p| p.get("identifier").and_then(Value::as_str))
                    .map(str::to_owned)
                    .collect()
            },
        );
    let text = |identifier: &str, content: String| prompt::Text {
        identifier: identifier.to_owned(),
        role: api::Role::System,
        content,
    };
    let mut texts = vec![
        text(
            "main",
            s.text("openai.main_prompt", prompt::DEFAULT_MAIN_PROMPT),
        ),
        text("nsfw", s.text("openai.nsfw_prompt", "")),
        text("jailbreak", s.text("openai.jailbreak_prompt", "")),
        text(
            "enhanceDefinitions",
            s.text(
                "openai.enhance_definitions_prompt",
                prompt::DEFAULT_ENHANCE_PROMPT,
            ),
        ),
    ];
    if let Some(custom) = s.value("openai.custom_prompts") {
        texts.extend(Vec::<prompt::Text>::deserialize(custom).unwrap_or_default());
    }
    let postfix = match s.text("openai.continue_postfix", "Space").as_str() {
        "None" => "",
        "Newline" => "\n",
        "Double Newline" => "\n\n",
        _ => " ",
    }
    .to_owned();
    Prompts {
        order,
        texts,
        postfix,
    }
}

/// Saves what the job produced for the last time (once, whoever gets here first: the task or `stop`).
fn finish(job: &mut Job, store: &Store, error: Option<Error>) {
    if job.finished {
        return;
    }
    job.finished = true;
    job.stop_thinking();
    job.error = error.map(|e| e.to_string());
    match save(job, store) {
        Ok(m) => job.message = m,
        Err(e) => job.error = Some(e.to_string()),
    }
}

/// Writes the reply so far over the one saved before.
fn save(job: &mut Job, store: &Store) -> Result<Option<Message>> {
    let Some(mut m) = job.reply() else {
        return Ok(None);
    };
    m.id = store.save_message(&m)?;
    job.id = m.id;
    Ok(Some(m))
}

impl Job {
    /// The reply so far as it's saved, built again from the base each time; `None` until
    /// something has arrived.
    fn reply(&self) -> Option<Message> {
        if self.text.trim().is_empty() && self.reasoning.trim().is_empty() {
            return None;
        }
        let mut m = self.base.clone().unwrap_or_else(|| Message {
            chat_id: self.chat_id,
            name: self.name.clone(),
            ..Default::default()
        });
        m.id = self.id;
        match self.mode {
            Mode::Continue => {
                if let Some(text) = m.swipes.get_mut(m.swipe_id) {
                    text.push_str(&self.text);
                } else {
                    m.push_swipe(self.text.trim_start().to_owned());
                }
            }
            Mode::New | Mode::Swipe => {
                m.swipes.push(self.text.to_string());
                m.swipe_id = m.swipes.len().saturating_sub(1);
            }
        }
        if let Some(mark) = m.mark_mut(m.swipe_id) {
            mark.changes.extend(self.changes.iter().cloned());
            // A continued reply has new text the curator hasn't read.
            mark.curated &= self.mode != Mode::Continue;
        }
        if !self.reasoning.is_empty() {
            m.reasoning.resize(m.swipes.len(), String::new());
            if let Some(r) = m.reasoning.get_mut(m.swipe_id) {
                r.push_str(&self.reasoning);
            }
            m.thought_ms.resize(m.swipes.len(), 0);
            if let Some(ms) = m.thought_ms.get_mut(m.swipe_id) {
                *ms = ms.saturating_add(self.thought_ms());
            }
        }
        Some(m)
    }
}
