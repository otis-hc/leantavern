//! The built-in extensions: a running summary of the chat, and dice. Their settings live with the
//! app's (`ext.*`).
//!
//! The summary is put on the message swipe it came from (a [`Mark`]), the last message it covers,
//! not on the chat. What the chat shows decides what counts, so deleting, swiping or moving
//! messages, and branching a chat, need no bookkeeping: another swipe brings its own summary, and
//! a branch has exactly those of the messages it copies.
//!
//! Summaries are written after a reply, on their own small requests.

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
/// The most summary passes after one reply: a long chat summarized for the first time catches
/// up over the next replies.
const MAX_PASSES: usize = 4;
/// Where the summary goes: before the oldest message the prompt has room for.
const HISTORY_START: usize = usize::MAX;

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

/// `ext.summary.*`.
struct SummarySettings {
    on: bool,
    every: usize,
    /// The newest messages a summary never takes in. At least two: a swipe still sees the
    /// message it answers.
    keep: usize,
    words: usize,
    /// Leave the messages the summary covers out of the prompt.
    trim: bool,
    prompt: String,
    template: String,
}

impl SummarySettings {
    fn load(s: &Config) -> Self {
        Self {
            on: s.flag("ext.summary.enabled", false),
            every: s.count("ext.summary.every", 10, 1, 1000),
            keep: s.count("ext.summary.keep", 6, 2, 1000),
            words: s.count("ext.summary.words", 250, 20, 5000),
            trim: s.flag("ext.summary.trim", true),
            prompt: s.text("ext.summary.prompt", summary::DEFAULT_PROMPT),
            template: s.text("ext.summary.template", summary::DEFAULT_TEMPLATE),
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

/// What the extensions bring to a reply's prompt.
#[derive(Debug, Default)]
pub(crate) struct Prompted {
    pub(crate) inserts: Vec<(usize, ChatMessage)>,
    /// Messages up to this one stay out of the prompt: the summary tells them. 0: none.
    pub(crate) covered: i64,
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
    let summary = SummarySettings::load(s);
    let current = summary::current(history, &state.summary);
    if summary.on && !current.text.trim().is_empty() {
        let text = summary.template.replace("{{summary}}", current.text.trim());
        out.inserts.push((HISTORY_START, system(text)));
        if summary.trim {
            out.covered = current.through;
        }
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
        "ext.summary.reset" => {
            store.atomic(|| reset_summary(store, chat_id))?;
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

/// Rewrites the summary the prompt carries; a chat not summarized yet keeps it apart, covering no
/// message.
fn set_summary(store: &Store, chat_id: i64, text: &str) -> Result<()> {
    let mut history = store.messages(chat_id, generation::HISTORY, 0)?;
    let through = summary::current(&history, "").through;
    if let Some(m) = history.iter_mut().find(|m| through != 0 && m.id == through)
        && let Some(mark) = m.mark_mut(m.swipe_id)
    {
        text.clone_into(&mut mark.summary);
        return store.save_message(m).map(drop);
    }
    let mut state = store.extensions(chat_id)?;
    text.clone_into(&mut state.summary);
    store.set_extensions(chat_id, &state)
}

/// Forgets every summary in the chat, on every swipe: the next one starts from the beginning.
fn reset_summary(store: &Store, chat_id: i64) -> Result<()> {
    for mut m in store.messages(chat_id, usize::MAX, 0)? {
        if m.marks.iter().any(|k| !k.summary.is_empty()) {
            for mark in &mut m.marks {
                mark.summary.clear();
            }
            store.save_message(&m)?;
        }
    }
    let mut state = store.extensions(chat_id)?;
    state.summary.clear();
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

/// What runs after a reply: a summary pass, when it's due. What fails is noted on the chat for the
/// Extensions drawer, never shown as the reply's error.
pub(crate) async fn after_reply(store: &Mutex<Store>, log: &Log, chat_id: i64) {
    let notice = match summarize(store, log, chat_id, false).await {
        Ok(_) => String::new(),
        Err(e) => {
            let line = format!("Summary: {e}");
            log.write("error", || line.clone());
            line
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

/// Folds the messages the summary doesn't cover yet into it, once enough of them wait (with
/// `now`, any). Returns whether it changed.
pub(crate) async fn summarize(
    store: &Mutex<Store>,
    log: &Log,
    chat_id: i64,
    now: bool,
) -> Result<bool> {
    let mut changed = false;
    for _ in 0..MAX_PASSES {
        let Some(pass) = block_in_place(|| summary_pass(&lock(store), chat_id, now))? else {
            break;
        };
        let text = side_reply(&pass.backend, &pass.messages, log).await?;
        if text.is_empty() {
            return Err(Error::Invalid("the summary came back empty".into()));
        }
        let saved = block_in_place(|| {
            let store = lock(store);
            store.atomic(|| fold(&store, chat_id, &pass, &text))
        })?;
        if !saved {
            break;
        }
        changed = true;
    }
    Ok(changed)
}

/// One summary pass's request.
struct Pass {
    backend: api::Backend,
    messages: Vec<ChatMessage>,
    /// The summary it started from.
    from: Summary,
    /// The last message it takes in, where the new summary goes.
    through: Anchor,
}

fn summary_pass(store: &Store, chat_id: i64, now: bool) -> Result<Option<Pass>> {
    let s = Config::load(store)?;
    let set = SummarySettings::load(&s);
    if !set.on && !now {
        return Ok(None);
    }
    let state = store.extensions(chat_id)?;
    let history = store.messages(chat_id, generation::HISTORY, 0)?;
    let from = summary::current(&history, &state.summary);
    let pending = summary::pending(&history, &from, set.keep);
    if pending.len() < if now { 1 } else { set.every } {
        return Ok(None);
    }
    let batch = summary::batch(&pending);
    let Some(through) = batch.last().map(|m| Anchor::of(m)) else {
        return Ok(None);
    };
    let instruction =
        filled(store, chat_id, &set.prompt)?.replace("{{words}}", &set.words.to_string());
    Ok(Some(Pass {
        backend: side_backend(store, &s)?,
        messages: summary::request(instruction, &from, &batch),
        from,
        through,
    }))
}

/// Saves the summary a pass made on the last message it read, unless the chat changed under it
/// meanwhile: that message gone or swiped, or the summary it started from rewritten or reset.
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
async fn side_reply(backend: &api::Backend, messages: &[ChatMessage], log: &Log) -> Result<String> {
    let sampling = Sampling {
        max_tokens: None,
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
