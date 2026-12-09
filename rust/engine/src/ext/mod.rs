//! The built-in extensions: a running summary of the chat, and dice. Their settings live with the
//! app's (`ext.*`).
//!
//! The summary is put on the message swipe it came from (a [`Mark`]), the last message it covers,
//! not on the chat. What the chat shows decides what counts, so deleting, swiping or moving
//! messages, and branching a chat, need no bookkeeping: another swipe brings its own summary, and
//! a branch has exactly those of the messages it copies.
//!
//! Summaries are written after a reply, on their own requests.

mod dice;
mod summary;

pub(crate) use summary::Summary;

use crate::api::{self, ChatMessage, Role, Sampling};
use crate::config::{self, Config};
use crate::error::{Error, Result};
use crate::log::Log;
use crate::model::Message;
use crate::store::Store;
use crate::{calls, generation, lock, prompt};
use glomar::zeroize::Zeroizing;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::task::block_in_place;

/// How long one background request may take.
const SIDE_TIME: Duration = Duration::from_mins(5);

const DEFAULT_DICE_TEMPLATE: &str = "[Random roll: {{roll}}]";
/// What the extensions keep for one chat beside its messages.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct State {
    /// A summary written by hand before any message was summarized: it covers none of them.
    pub(crate) summary: String,
    /// What went wrong the last time they worked in the background; empty: nothing.
    pub(crate) notice: String,
}

/// What the extensions keep on one swipe of a message.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Mark {
    /// The running summary as of this message: it covers this one and all before it.
    #[serde(skip_serializing_if = "String::is_empty")]
    pub(crate) summary: String,
}

/// Whether no swipe keeps anything: then no marks are stored at all.
pub(crate) fn no_marks(marks: &[Mark]) -> bool {
    marks.iter().all(|m| *m == Mark::default())
}

/// A message's marks, by swipe: one that doesn't read is left empty, keeping the rest in place.
pub(crate) fn read_marks<'de, D: serde::Deserializer<'de>>(
    d: D,
) -> std::result::Result<Vec<Mark>, D::Error> {
    Ok(Vec::<Value>::deserialize(d)?
        .into_iter()
        .map(|v| serde_json::from_value(v).unwrap_or_default())
        .collect())
}

/// Where the summary goes in the prompt.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Place {
    /// Only where `{{summary}}` is written.
    Nowhere,
    BeforeMain,
    AfterMain,
    /// Among the chat messages, this many from the end.
    Depth(usize),
}

/// How the summary request is made.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Builder {
    /// The summary and the messages after it.
    Raw,
    /// The chat's whole prompt (World Info only `with_lore`), the summary prompt last.
    Classic { with_lore: bool },
}

/// `ext.summary.*`.
struct SummarySettings {
    on: bool,
    /// No automatic updates; the summary still goes into the prompt.
    paused: bool,
    builder: Builder,
    /// Update after this many messages, or words; 0: not by that.
    every: usize,
    every_words: usize,
    words: usize,
    /// The summary's response limit; 0: the chat's.
    reply_tokens: usize,
    /// The most messages one raw request takes in; 0: as many as fit.
    max_messages: usize,
    place: Place,
    role: Role,
    /// World Info also scans the summary.
    scan: bool,
    prompt: String,
    template: String,
}

impl SummarySettings {
    fn load(s: &Config) -> Self {
        Self {
            on: s.flag("ext.summary.enabled", false),
            paused: s.flag("ext.summary.paused", false),
            builder: match s.text("ext.summary.builder", "raw").as_str() {
                "classic" => Builder::Classic {
                    with_lore: !s.flag("ext.summary.skip_lore", false),
                },
                _ => Builder::Raw,
            },
            every: s.count("ext.summary.every", 10, 0, 250),
            every_words: s.count("ext.summary.every_words", 0, 0, 10_000),
            words: s.count("ext.summary.words", 200, 25, 1000),
            reply_tokens: s.count("ext.summary.reply_tokens", 0, 0, 4096),
            max_messages: s.count("ext.summary.max_messages", 0, 0, 250),
            place: match s.text("ext.summary.position", "after").as_str() {
                "none" => Place::Nowhere,
                "before" => Place::BeforeMain,
                "depth" => Place::Depth(s.count("ext.summary.depth", 2, 0, 9999)),
                _ => Place::AfterMain,
            },
            role: match s.text("ext.summary.role", "system").as_str() {
                "user" => Role::User,
                "assistant" => Role::Assistant,
                _ => Role::System,
            },
            scan: s.flag("ext.summary.scan", false),
            prompt: s.text("ext.summary.prompt", summary::DEFAULT_PROMPT),
            template: s.text("ext.summary.template", summary::DEFAULT_TEMPLATE),
        }
    }

    /// The summary request's response limit; 0: none sent.
    fn reply_tokens(&self, s: &Config) -> usize {
        match self.reply_tokens {
            0 => generation::reply_tokens(s),
            n => n,
        }
    }
}

/// `ext.dice.*`: the roll sent with each reply's prompt, `None` when that's off.
struct DiceSettings {
    sides: u32,
    count: usize,
    template: String,
}

impl DiceSettings {
    fn load(s: &Config) -> Option<Self> {
        (s.flag("ext.dice.enabled", false) && s.flag("ext.dice.auto", false)).then(|| Self {
            sides: u32::try_from(s.count("ext.dice.sides", 20, 2, 1000)).unwrap_or(20),
            count: s.count("ext.dice.count", 1, 1, dice::MAX_DICE),
            template: s.text("ext.dice.template", DEFAULT_DICE_TEMPLATE),
        })
    }
}

/// The connection background requests use: `ext.side_profile`, or the chat's.
fn side_backend(store: &Store, s: &Config) -> Result<api::Backend> {
    config::backend_for(store, &s.text("ext.side_profile", ""))
}

/// What the extensions bring to a reply's prompt, as it is (no macros).
#[derive(Debug, Default)]
pub(crate) struct Prompted {
    /// Placed among the chat messages, this many from the end.
    pub(crate) inserts: Vec<(usize, ChatMessage)>,
    pub(crate) before_main: Vec<ChatMessage>,
    pub(crate) after_main: Vec<ChatMessage>,
    /// Scanned by World Info along with the chat.
    pub(crate) scan: Vec<String>,
    /// What `{{summary}}` stands for.
    pub(crate) summary: String,
}

/// What the extensions add to the next prompt in `chat_id` (0: none), after `history` (the
/// messages the reply follows; a swiped reply already left out). `continuing`: more of the last
/// reply, which gets no new roll.
pub(crate) fn prompt(
    store: &Store,
    s: &Config,
    chat_id: i64,
    history: &[Message],
    continuing: bool,
) -> Result<Prompted> {
    if chat_id == 0 {
        return Ok(Prompted::default());
    }
    let state = store.extensions(chat_id)?;
    let system = |content: String| ChatMessage {
        role: Role::System,
        content,
    };
    let mut out = Prompted::default();
    let set = SummarySettings::load(s);
    let current = summary::current(history, &state.summary);
    let text = current.text.trim();
    if set.on && !text.is_empty() {
        let content = set.template.replace("{{summary}}", text);
        if set.scan {
            out.scan.push(content.clone());
        }
        let m = ChatMessage {
            role: set.role,
            content,
        };
        match set.place {
            Place::Nowhere => {}
            Place::BeforeMain => out.before_main.push(m),
            Place::AfterMain => out.after_main.push(m),
            Place::Depth(depth) => out.inserts.push((depth, m)),
        }
        text.clone_into(&mut out.summary);
    }
    if let Some(dice) = DiceSettings::load(s).filter(|_| !continuing) {
        let rolls = dice::roll(dice.sides, dice.count)?;
        let roll = dice::describe(&rolls, dice.sides);
        out.inserts
            .push((0, system(dice.template.replace("{{roll}}", &roll))));
    }
    Ok(out)
}

/// The requests answered from the database alone. The `ext.*` ones answer with the chat's
/// state ([`view`]) and what the request returned.
pub(crate) fn handle(store: &Store, method: &str, args: &Value) -> Result<Value> {
    match method {
        "dice.roll" => {
            let a: Roll = calls::arg(args)?;
            return Ok(json!(dice::roll(a.sides, a.count)?));
        }
        "ext.defaults" => {
            return Ok(json!({
                "summary_prompt": summary::DEFAULT_PROMPT,
                "summary_template": summary::DEFAULT_TEMPLATE,
                "dice_template": DEFAULT_DICE_TEMPLATE,
            }));
        }
        _ => {}
    }
    let chat_id = calls::arg::<ChatId>(args)?.chat_id;
    let result = match method {
        "ext.state" => Value::Null,
        "ext.summary.set" => {
            let text = calls::arg::<Text>(args)?.text;
            store.atomic(|| set_summary(store, chat_id, text.trim()))?;
            Value::Null
        }
        "ext.summary.restore" => {
            store.atomic(|| restore_summary(store, chat_id))?;
            Value::Null
        }
        "ext.notice.clear" => {
            let mut state = store.extensions(chat_id)?;
            state.notice.clear();
            store.set_extensions(chat_id, &state)?;
            Value::Null
        }
        _ => return Err(Error::Invalid(format!("unknown method {method}"))),
    };
    Ok(json!({ "state": view(store, chat_id)?, "result": result }))
}

/// What the Extensions drawer shows of a chat: the summary the prompt would carry, and the last
/// background error.
fn view(store: &Store, chat_id: i64) -> Result<Value> {
    let state = store.extensions(chat_id)?;
    let history = store.messages(chat_id, generation::HISTORY, 0)?;
    Ok(json!({
        "summary": summary::current(&history, &state.summary),
        "notice": state.notice,
    }))
}

/// Keeps `text` as the summary as of now (see [`summary::anchor`]); an empty chat keeps it
/// apart, covering no message.
fn set_summary(store: &Store, chat_id: i64, text: &str) -> Result<()> {
    let mut history = store.messages(chat_id, generation::HISTORY, 0)?;
    let current = summary::current(&history, "");
    let at = summary::anchor(&history, &current).map(|m| m.id);
    keep_summary(store, chat_id, &mut history, at, text)
}

/// Drops the summary the prompt carries, so the one before it is back. Repeated, it clears them
/// all.
fn restore_summary(store: &Store, chat_id: i64) -> Result<()> {
    let mut history = store.messages(chat_id, generation::HISTORY, 0)?;
    let through = summary::current(&history, "").through;
    keep_summary(
        store,
        chat_id,
        &mut history,
        (through != 0).then_some(through),
        "",
    )
}

/// Keeps `text` on message `at`'s shown swipe, or, without one, apart from the messages.
fn keep_summary(
    store: &Store,
    chat_id: i64,
    history: &mut [Message],
    at: Option<i64>,
    text: &str,
) -> Result<()> {
    if let Some(m) = history.iter_mut().find(|m| Some(m.id) == at)
        && let Some(mark) = m.mark_mut(m.swipe_id)
    {
        text.clone_into(&mut mark.summary);
        return store.save_message(m).map(drop);
    }
    let mut state = store.extensions(chat_id)?;
    text.clone_into(&mut state.summary);
    store.set_extensions(chat_id, &state)
}

#[derive(Deserialize)]
struct Roll {
    sides: u32,
    #[serde(default = "one")]
    count: usize,
}

const fn one() -> usize {
    1
}

#[derive(Deserialize)]
struct ChatId {
    chat_id: i64,
}

#[derive(Deserialize)]
struct Text {
    text: String,
}

/// What runs after a reply: a summary update, when it's due. What fails is noted on the chat for the
/// Extensions drawer, never shown as the reply's error.
pub(crate) async fn after_reply(store: &Mutex<Store>, log: &Log, chat_id: i64) {
    let notice = match summarize(store, log, chat_id, false).await {
        Ok(_) => String::new(),
        Err(e) => {
            log.write("error", || format!("summary: {}", e.logged()));
            format!("Summary: {e}")
        }
    };
    let saved = block_in_place(|| {
        let store = lock(store);
        let mut state = store.extensions(chat_id)?;
        if state.notice == notice {
            return Ok(());
        }
        state.notice = notice;
        store.set_extensions(chat_id, &state)
    });
    if let Err(e) = saved {
        log.write("error", || format!("saving the extensions' state: {e}"));
    }
}

/// A message as a background request read it: what it adds is kept on that swipe, if it's still
/// the one shown.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Anchor {
    id: i64,
    swipe: usize,
    swipes: usize,
}

impl Anchor {
    const fn of(m: &Message) -> Self {
        Self {
            id: m.id,
            swipe: m.swipe_id,
            swipes: m.swipes.len(),
        }
    }

    /// Where the anchor is in `history`, while it shows the same swipe.
    fn find(self, history: &[Message]) -> Option<usize> {
        history
            .iter()
            .position(|m| m.id == self.id)
            .filter(|&at| history.get(at).is_some_and(|m| Self::of(m) == self))
    }
}

/// Rewrites the summary to cover what came since, once that's due (with `now`, right away).
/// Returns whether it changed.
pub(crate) async fn summarize(
    store: &Mutex<Store>,
    log: &Log,
    chat_id: i64,
    now: bool,
) -> Result<bool> {
    let Some(pass) = block_in_place(|| summary_pass(&lock(store), chat_id, now))? else {
        return Ok(false);
    };
    let text = side_reply(&pass.backend, &pass.messages, pass.max_tokens, log).await?;
    if text.is_empty() {
        return Err(Error::Invalid(
            "The summary came back empty. Try again, or check the summary prompt.".into(),
        ));
    }
    block_in_place(|| {
        let store = lock(store);
        store.atomic(|| fold(&store, chat_id, &pass, &text))
    })
}

/// One summary update's request.
struct Pass {
    backend: api::Backend,
    messages: Vec<ChatMessage>,
    max_tokens: Option<u32>,
    /// The summary it started from.
    from: Summary,
    /// Where the new summary goes: the last message it covers.
    through: Anchor,
}

fn summary_pass(store: &Store, chat_id: i64, now: bool) -> Result<Option<Pass>> {
    let s = Config::load(store)?;
    let set = SummarySettings::load(&s);
    if !now && (!set.on || set.paused) {
        return Ok(None);
    }
    let state = store.extensions(chat_id)?;
    let history = store.messages(chat_id, generation::HISTORY, 0)?;
    let from = summary::current(&history, &state.summary);
    if !now && !summary::due(&history, &from, set.every, set.every_words) {
        return Ok(None);
    }
    let instruction = set.prompt.replace("{{words}}", &set.words.to_string());
    let reply_tokens = set.reply_tokens(&s);
    let (messages, through) = if let Builder::Classic { with_lore } = set.builder {
        let Some(through) = summary::anchor(&history, &from) else {
            return Ok(None);
        };
        let (_, messages, _) = generation::side_request(store, chat_id, &instruction, with_lore)?;
        (messages, through)
    } else {
        let budget = generation::context_tokens(&s).saturating_sub(reply_tokens);
        let instruction = filled(store, chat_id, &instruction)?;
        let Some(request) = summary::raw(&history, &from, instruction, budget, set.max_messages)
        else {
            return Ok(None);
        };
        request
    };
    Ok(Some(Pass {
        backend: side_backend(store, &s)?,
        messages,
        max_tokens: (reply_tokens > 0).then(|| u32::try_from(reply_tokens).unwrap_or(u32::MAX)),
        from,
        through: Anchor::of(through),
    }))
}

/// Saves the summary a pass made on the message it covers through, unless the chat changed under
/// it meanwhile: that message gone or swiped, or the summary it started from rewritten or dropped.
/// Returns whether it was saved.
fn fold(store: &Store, chat_id: i64, pass: &Pass, text: &str) -> Result<bool> {
    let mut history = store.messages(chat_id, generation::HISTORY, 0)?;
    let state = store.extensions(chat_id)?;
    if summary::current(&history, &state.summary) != pass.from {
        return Ok(false);
    }
    let Some(m) = pass
        .through
        .find(&history)
        .and_then(|at| history.get_mut(at))
    else {
        return Ok(false);
    };
    let Some(mark) = m.mark_mut(m.swipe_id) else {
        return Ok(false);
    };
    text.clone_into(&mut mark.summary);
    store.save_message(m)?;
    Ok(true)
}

/// `text` with the chat's character and the current persona named.
fn filled(store: &Store, chat_id: i64, text: &str) -> Result<String> {
    let character = store.character(store.chat_character(chat_id)?)?;
    Ok(prompt::macros(
        text,
        &character.name,
        &config::persona(store)?.name,
    ))
}

/// One background request, answered whole: its visible text.
async fn side_reply(
    backend: &api::Backend,
    messages: &[ChatMessage],
    max_tokens: Option<u32>,
    log: &Log,
) -> Result<String> {
    let sampling = Sampling {
        max_tokens,
        stream: false,
        ..Sampling::default()
    };
    let mut text = Zeroizing::new(String::new());
    api::within(
        SIDE_TIME,
        api::chat(backend, messages, &sampling, log, |delta| {
            if let api::Delta::Text(t) = delta {
                text.push_str(t);
            }
        }),
    )
    .await?;
    // Some servers leave the reasoning in the text.
    let visible = text
        .rsplit_once("</think>")
        .map_or(text.as_str(), |(_, after)| after);
    Ok(visible.trim().to_owned())
}

/// Only one background job at a time: a reply that ends while one runs leaves its work to the
/// next.
#[derive(Debug, Default)]
pub(crate) struct Busy(AtomicBool);

impl Busy {
    /// Holds the slot until the claim goes; `None` when it's taken.
    pub(crate) fn claim(self: &Arc<Self>) -> Option<Claim> {
        (!self.0.swap(true, Ordering::AcqRel)).then(|| Claim(Arc::clone(self)))
    }
}

pub(crate) struct Claim(Arc<Busy>);

impl Drop for Claim {
    fn drop(&mut self) {
        self.0.0.store(false, Ordering::Release);
    }
}
