//! The replies being generated: at most one per chat, each streamed into memory and saved to its
//! chat as it arrives, so a crash or a broken stream keeps what came. The app polls each by its
//! chat, and a poll can wait for news.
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
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// The most messages a prompt reads back.
pub(crate) const HISTORY: usize = 1000;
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

/// How much of a chat's reply the app already has (the byte lengths its last poll reported), and
/// how long to wait for more.
#[derive(Debug, Clone, Copy, Default, Deserialize)]
#[serde(default)]
pub(crate) struct Seen {
    chat_id: i64,
    text: usize,
    reasoning: usize,
    wait_ms: u64,
}

/// The generations in flight by chat, each until the app has seen it finish.
pub(crate) type Jobs = HashMap<i64, Job>;

/// A generation in flight, until the app has seen it finish.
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
    /// Drop what follows the last finished sentence once the reply is done.
    trim_sentences: bool,
    message: Option<Message>,
    task: Option<tokio::task::AbortHandle>,
}

/// Everything a generation needs, read from the database up front.
struct Request {
    job: Job,
    messages: Vec<ChatMessage>,
    sampling: Sampling,
    backend: api::Backend,
}

impl Engine {
    pub(crate) fn start(&self, a: Generate) -> Result<()> {
        // Held from the check to the new job (jobs before store, as everywhere): a refused start
        // writes nothing, and a failed prepare takes back its writes (timed lore effects).
        let mut jobs = lock(&self.jobs);
        if jobs.get(&a.chat_id).is_some_and(|j| !j.finished) {
            return Err(Error::Invalid(
                "A reply is already on its way in this chat. Wait for it, or stop it.".into(),
            ));
        }
        let Request {
            job,
            messages,
            sampling,
            backend,
        } = {
            let store = self.store();
            store.atomic(|| prepare(&store, a))?
        };
        let serial = SERIAL.fetch_add(1, Ordering::Relaxed);
        let live = Live {
            serial,
            chat_id: a.chat_id,
            jobs: Arc::clone(&self.jobs),
            saving: Arc::clone(&self.saving),
            store: Arc::clone(&self.store),
            log: Arc::clone(&self.log),
        };
        let progress = self.progress.clone();
        let busy = Arc::clone(&self.busy);
        let task = self.runtime.spawn(async move {
            let autosave = tokio::spawn(live.clone().autosave());
            let mut seen_field = None;
            let result = api::chat(&backend, &messages, &sampling, &live.log, |delta| {
                let mut jobs = lock(&live.jobs);
                let Some(job) = live.running(&mut jobs) else {
                    return;
                };
                if let Some(field) = job.add(delta) {
                    seen_field = Some(field);
                }
                drop(jobs);
                progress.send_replace(());
            })
            .await;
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
                live.log
                    .write("error", || format!("generation: {}", e.logged()));
            }
            let replied = result.is_ok();
            let result = match result {
                Err(e) if e.is_dropped() && live.keep_partial(&e) => Ok(()),
                other => other,
            };
            // A save in progress finishes first: the database blocks.
            tokio::task::block_in_place(|| live.finish(result.err(), replied));
            progress.send_replace(());
            if replied && let Some(_claim) = busy.claim() {
                ext::after_reply(&live.store, &live.log, live.chat_id).await;
            }
        });
        jobs.insert(
            a.chat_id,
            Job {
                serial,
                task: Some(task.abort_handle()),
                ..job
            },
        );
        drop(jobs);
        Ok(())
    }

    /// What arrived of the chat's reply since `seen`: each piece with the byte offset it starts at
    /// (0 when the app's copy can't be extended) and the new length. With nothing new, it first
    /// waits up to `seen.wait_ms` for something to come. Once it reports finishing, the job is gone.
    pub(crate) fn poll(&self, seen: Seen) -> Value {
        // Subscribed before looking: news that comes in between still wakes the wait.
        let mut progress = self.progress.subscribe();
        let wait = Duration::from_millis(seen.wait_ms).min(MAX_WAIT);
        if !wait.is_zero() && !self.has_news(seen) {
            // Closing ends the wait like news does; the answer is the same either way.
            let _ = self.until_closing(async {
                // Woken by every chat's replies: only this one's news ends the wait.
                let news =
                    async { while progress.changed().await.is_ok() && !self.has_news(seen) {} };
                let _ = tokio::time::timeout(wait, news).await;
                Ok(())
            });
        }
        let mut jobs = lock(&self.jobs);
        let Some(job) = jobs.get_mut(&seen.chat_id) else {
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
        });
        if job.finished {
            jobs.remove(&seen.chat_id);
        }
        drop(jobs);
        out
    }

    fn has_news(&self, seen: Seen) -> bool {
        lock(&self.jobs).get(&seen.chat_id).is_none_or(|j| {
            j.finished
                || j.warning.is_some()
                || j.text.len() != seen.text
                || j.reasoning.len() != seen.reasoning
        })
    }

    /// The replies in flight are saved again and again by their ids: a change to one, or its chat
    /// going, stops it first (keeping what arrived), so a later save can't undo the change or bring
    /// the reply back.
    pub(crate) fn stop_if_touched(&self, method: &str, args: &Value) {
        // A save in progress has committed its reply but not yet noted the id: wait for it.
        let replies: Vec<(i64, i64)> = {
            let _saving = lock(&self.saving);
            lock(&self.jobs)
                .values()
                .filter(|j| !j.finished)
                .map(|j| (j.chat_id, j.id))
                .collect()
        };
        let id = args.get("id").and_then(Value::as_i64).unwrap_or(0);
        for (chat_id, reply) in replies {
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
                self.stop(chat_id);
            }
        }
    }

    /// Refuses the extensions' writes to a chat while a reply is written in it: they change its
    /// messages, which the reply's next save would write over. The self scan and backups wait for
    /// any reply.
    pub(crate) fn refuse_under_reply(&self, method: &str, args: &Value) -> Result<()> {
        if !matches!(
            method,
            "ext.summary.set" | "ext.summary.restore" | "store.scan" | "backup.create"
        ) {
            return Ok(());
        }
        let chat_id = args.get("chat_id").and_then(Value::as_i64).unwrap_or(0);
        let every_chat = matches!(method, "store.scan" | "backup.create");
        let busy = lock(&self.jobs)
            .values()
            .any(|j| !j.finished && (every_chat || j.chat_id == chat_id));
        if busy {
            return Err(Error::Invalid("Wait for the reply to finish.".into()));
        }
        Ok(())
    }

    /// Stops the chat's generation, keeping what arrived.
    pub(crate) fn stop(&self, chat_id: i64) {
        let _saving = lock(&self.saving);
        let mut jobs = lock(&self.jobs);
        if let Some(job) = jobs.get_mut(&chat_id).filter(|j| !j.finished) {
            if let Some(task) = job.task.take() {
                task.abort();
            }
            self.log.write("event", || "generation stopped".into());
            finish(job, &self.store(), None);
        }
        drop(jobs);
        self.progress.send_replace(());
    }

    /// Stops every generation, keeping what arrived.
    pub(crate) fn stop_all(&self) {
        let chats: Vec<i64> = lock(&self.jobs).keys().copied().collect();
        for chat_id in chats {
            self.stop(chat_id);
        }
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
    chat_id: i64,
    jobs: Arc<Mutex<Jobs>>,
    saving: Arc<Mutex<()>>,
    store: Arc<Mutex<Store>>,
    log: Arc<Log>,
}

impl Live {
    /// This task's job, while it runs: a stopped task still running to its next await point
    /// mustn't touch the next one's.
    fn running<'a>(&self, jobs: &'a mut Jobs) -> Option<&'a mut Job> {
        jobs.get_mut(&self.chat_id)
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
            let mut jobs = lock(&self.jobs);
            let Some(job) = self.running(&mut jobs) else {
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
        let mut jobs = lock(&self.jobs);
        if let Some(job) = self.running(&mut jobs) {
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

    /// Turns a reply cut short into a warning when part of it arrived; false when nothing did.
    fn keep_partial(&self, cause: &Error) -> bool {
        let mut jobs = lock(&self.jobs);
        let Some(job) = self.running(&mut jobs).filter(|j| j.reply().is_some()) else {
            return false;
        };
        job.warning = Some(format!(
            "The reply was cut off. What arrived is kept: Continue picks it up.\n{cause}"
        ));
        true
    }

    /// `replied`: the server ended the reply itself. One cut short keeps all of it, for Continue.
    fn finish(&self, error: Option<Error>, replied: bool) {
        let _saving = lock(&self.saving);
        if let Some(job) = lock(&self.jobs)
            .get_mut(&self.chat_id)
            .filter(|j| j.serial == self.serial)
        {
            if replied && job.trim_sentences {
                let end = sentences_end(&job.text);
                job.text.truncate(end);
            }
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
    let extensions = ext::prompt(store, &s, a.chat_id, &history, a.mode == Mode::Continue)?;
    let (lore, timed) = lore(
        store,
        &s,
        &character,
        &persona,
        &history,
        &extensions.scan,
        a,
    )?;
    store.set_timed(a.chat_id, &timed)?;
    let warning = lore
        .overflow_warning
        .then(|| "World info budget reached.".to_owned());
    let prompts = prompts(&s);
    let input = prompt::Input {
        extensions: &extensions,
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
            trim_sentences: s.flag("openai.trim_sentences", false),
            message: None,
            task: None,
        },
        messages,
        sampling,
        backend,
    })
}

/// Tokens the prompts take in `chat_id` (0: none open, only the prompt manager's), before any chat
/// message. Reads only: the chat's timed lore effects stay as they are.
pub(crate) fn prompt_tokens(store: &Store, chat_id: i64) -> Result<usize> {
    next_prompt(store, chat_id, true, |input| {
        Ok(prompt::prompt_tokens(input))
    })
}

/// Tokens by prompt for the next message in `chat_id` (0: none open), as [`prompt::breakdown`].
pub(crate) fn prompt_breakdown(
    store: &Store,
    chat_id: i64,
    ids: &[String],
) -> Result<prompt::Breakdown> {
    next_prompt(store, chat_id, true, |input| prompt::breakdown(input, ids))
}

/// The prompt for the next message in `chat_id`, with `instruction` (macros filled) after it, for
/// a one-off request on the chat's connection; World Info only `with_lore`. Reads only, like
/// [`prompt_breakdown`].
pub(crate) fn side_request(
    store: &Store,
    chat_id: i64,
    instruction: &str,
    with_lore: bool,
) -> Result<(api::Backend, Vec<ChatMessage>, Sampling)> {
    if chat_id == 0 {
        return Err(Error::Invalid("Open a chat first.".into()));
    }
    let backend = config::backend(store)?;
    let s = Config::load(store)?;
    let (mut messages, reply_tokens, instruction) =
        next_prompt(store, chat_id, with_lore, |input| {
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

/// Hands `f` the input of the next message's prompt in `chat_id`, World Info only `with_lore`,
/// without changing anything: the chat's timed lore effects stay as they are.
fn next_prompt<T>(
    store: &Store,
    chat_id: i64,
    with_lore: bool,
    f: impl FnOnce(&prompt::Input<'_>) -> Result<T>,
) -> Result<T> {
    let s = Config::load(store)?;
    let persona = config::persona(store)?;
    let a = Generate {
        chat_id,
        mode: Mode::New,
    };
    let (character, history) = if chat_id == 0 {
        (Character::default(), Vec::new())
    } else {
        let character = store.character(store.chat_character(chat_id)?)?;
        (character, store.messages(chat_id, HISTORY, 0)?)
    };
    let extensions = ext::prompt(store, &s, chat_id, &history, false)?;
    let lore = if chat_id == 0 || !with_lore {
        world::Activated::default()
    } else {
        lore(
            store,
            &s,
            &character,
            &persona,
            &history,
            &extensions.scan,
            a,
        )?
        .0
    };
    let prompts = prompts(&s);
    f(&prompt::Input {
        extensions: &extensions,
        ..input(&s, &character, &persona, &history, &lore, &prompts, a.mode)
    })
}

static NO_EXTENSIONS: ext::Prompted = ext::Prompted {
    inserts: Vec::new(),
    before_main: Vec::new(),
    after_main: Vec::new(),
    scan: Vec::new(),
    summary: String::new(),
};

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
        reply_tokens: reply_tokens(s),
        continue_last: mode == Mode::Continue,
        extensions: &NO_EXTENSIONS,
    }
}

/// The World Info activated for this generation: persona, character and global lore, each book
/// once, scanning `injects` along with the chat. Also returns the chat's timed effects, moved on.
fn lore(
    store: &Store,
    s: &Config,
    character: &Character,
    persona: &Persona,
    history: &[Message],
    injects: &[String],
    a: Generate,
) -> Result<(world::Activated, world::Timed)> {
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
        injects,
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
    Ok((activated, timed))
}

/// The reply limit; 0: none sent.
pub(crate) fn reply_tokens(s: &Config) -> usize {
    s.count("openai.max_tokens", 300, 0, 1_048_576)
}

/// The context size; 0 (the default) is unlimited.
pub(crate) fn context_tokens(s: &Config) -> usize {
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

/// End a sentence unless a letter or digit follows (`1.5`, `e.g`).
const SENTENCE_ENDS: [char; 4] = ['.', '!', '?', '…'];
/// End a sentence wherever they are: CJK text doesn't space its sentences apart.
const FULL_WIDTH_ENDS: [char; 3] = ['。', '！', '？'];
/// Belong to the sentence they follow: closing quotes, brackets and emphasis.
const CLOSERS: [char; 13] = [
    '"', '\'', '”', '’', '»', ')', ']', '*', '_', '~', '」', '』', '）',
];

/// Where `text` ends after its last finished sentence or closed code block, trailing whitespace
/// left out; all of it when nothing in it is finished. Marks inside code don't count.
fn sentences_end(text: &str) -> usize {
    let text = text.trim_end();
    let mut end = None;
    let mut in_code = false;
    let mut at = 0_usize;
    for line in text.split_inclusive('\n') {
        if line.trim_start().starts_with("```") {
            in_code = !in_code;
            if !in_code {
                end = Some(at.saturating_add(line.trim_end().len()));
            }
        } else if !in_code && let Some(e) = line_sentences_end(line) {
            end = Some(at.saturating_add(e));
        }
        at = at.saturating_add(line.len());
    }
    end.unwrap_or(text.len())
}

/// Where `line`'s last finished sentence ends, with the closers after its mark.
fn line_sentences_end(line: &str) -> Option<usize> {
    let mut end = None;
    // The end of a mark and the closers right after it, and whether the mark was full-width.
    let mut run: Option<(usize, bool)> = None;
    for (i, c) in line.char_indices() {
        let after = i.saturating_add(c.len_utf8());
        let wide = FULL_WIDTH_ENDS.contains(&c);
        if wide || SENTENCE_ENDS.contains(&c) {
            run = Some((after, wide));
        } else if let Some((_, wide)) = run.filter(|_| CLOSERS.contains(&c)) {
            run = Some((after, wide));
        } else {
            if let Some((e, wide)) = run
                && (wide || !c.is_alphanumeric())
            {
                end = Some(e);
            }
            run = None;
        }
    }
    run.map(|(e, _)| e).or(end)
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;
    use rand::seq::IndexedRandom;

    fn words(rng: &mut impl rand::Rng, count: usize) -> String {
        (0..count)
            .map(|_| {
                (0..rng.random_range(1..8))
                    .map(|_| rng.random_range('a'..='z'))
                    .collect::<String>()
            })
            .collect::<Vec<_>>()
            .join(" ")
    }

    #[test]
    fn cuts_after_the_last_finished_sentence() {
        let mut rng = rand::rng();
        let mut finished = String::new();
        for _ in 0..rng.random_range(1..6) {
            let count = rng.random_range(1..12);
            finished.push_str(&words(&mut rng, count));
            finished.push(*SENTENCE_ENDS.choose(&mut rng).unwrap());
            if rng.random_bool(0.5) {
                finished.push(*CLOSERS.choose(&mut rng).unwrap());
            }
            finished.push(' ');
        }
        let finished = finished.trim_end();
        let count = rng.random_range(1..12);
        let cut = format!("{finished} {}", words(&mut rng, count));
        assert_eq!(&cut[..sentences_end(&cut)], finished);
        assert_eq!(sentences_end(finished), finished.len());
    }

    #[test]
    fn keeps_numbers_full_width_marks_and_code_whole() {
        for (text, kept) in [
            ("It costs 1.5 coins and", "It costs 1.5 coins and"),
            ("*She nods.* \"Sit.\" Then she", "*She nods.* \"Sit.\""),
            ("座って。彼は", "座って。"),
            (
                "Here:\n```\nlet a = 1.5;\n```\nThen it",
                "Here:\n```\nlet a = 1.5;\n```",
            ),
            ("Done. Now:\n```\nx = 1.\ny", "Done."),
        ] {
            assert_eq!(&text[..sentences_end(text)], kept, "{text:?}");
        }
    }
}
