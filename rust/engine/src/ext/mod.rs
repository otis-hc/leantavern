//! The built-in extensions: a running summary of the chat, dice, and the model's own notes
//! (memory). Their settings live with the app's (`ext.*`).
//!
//! What they keep is put on the message swipe it came from (a [`Mark`]), not on the chat: the
//! summary on the last message it covers, a note's change on the reply (or the newest message the
//! curator read) that made it. What the chat shows decides what counts, so deleting, swiping or
//! moving messages, and branching a chat, need no bookkeeping: a deleted message's notes are gone,
//! another swipe brings its own, and a branch has exactly those of the messages it copies.
//!
//! Summaries and memory work after a reply, on their own small requests: the memory "curator"
//! reads only the notes and the newest messages, so its cost doesn't grow with the chat. Memory
//! can instead give the chat's own model the `memory` tool ("Tools in replies").

mod dice;
mod memory;
mod summary;

pub(crate) use memory::{By, Change, Memory};
pub(crate) use summary::Summary;

use crate::api::{self, ChatMessage, Role, Sampling, ToolCall, Tools};
use crate::config::{self, Config};
use crate::error::{Error, Result};
use crate::log::Log;
use crate::model::Message;
use crate::store::Store;
use crate::{calls, generation, lock, prompt};
use glomar::zeroize::Zeroizing;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::fmt::Write;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::task::block_in_place;

/// How long one background request may take.
const SIDE_TIME: Duration = Duration::from_mins(5);
/// The most summary passes after one reply: a long chat summarized for the first time catches
/// up over the next replies.
const MAX_PASSES: usize = 4;
/// Where the summary and notes go: before the oldest message the prompt has room for.
const HISTORY_START: usize = usize::MAX;

const DEFAULT_CURATOR_PROMPT: &str = "You keep the private memory notes of a roleplay between \
{{char}} and {{user}}. {{user}} never sees the notes: they are {{char}}'s and the story's hidden \
state. Read the new messages and edit the notes with the memory tool: add what the story will \
need later, above all what {{user}} doesn't know yet (secrets, hidden motives and plans, what is \
being foreshadowed, the truth behind a lie), and what must stay consistent (promises, injuries, \
important items and places, how people feel about each other). Update notes that changed and \
remove notes that are no longer true. One short fact per note. Give passing things a number of \
turns. Leave out what the character sheet already says. If nothing needs to change, make no calls.";
const DEFAULT_MEMORY_HEADER: &str = "[Private memory notes: only you see these, never {{user}}]";
const DEFAULT_DICE_TEMPLATE: &str = "[Random roll: {{roll}}]";
const CURATOR_GUIDE: &str = "Add, update or remove one of the chat's private memory notes. \
Several calls at once are fine.";
const INLINE_GUIDE: &str = "Your private memory notes for this chat. They are shown to you, and \
only you, at the start of every turn; {{user}} never sees them. Keep in them what the story needs \
later but {{user}} must not learn yet (secrets, hidden motives, plans, foreshadowing, the truth \
behind a lie), and what must stay consistent (promises, injuries, items, places, feelings). \
Write your reply first, then make your calls at its end, several at once if needed; the notes \
never appear in the reply. Update or remove notes that changed or are no longer true.";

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
    /// The changes to the notes made on this swipe, in order.
    #[serde(
        skip_serializing_if = "Vec::is_empty",
        deserialize_with = "memory::valid_changes"
    )]
    pub(crate) changes: Vec<memory::Change>,
    /// The curator has read the chat up to here.
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub(crate) curated: bool,
    /// The running summary as of this message: it covers this one and all before it.
    #[serde(skip_serializing_if = "String::is_empty")]
    pub(crate) summary: String,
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

/// `ext.memory.*`.
struct MemorySettings {
    on: bool,
    /// The chat's model edits the notes itself, instead of the curator.
    inline: bool,
    /// The curator runs once this many replies came since it last did.
    every: usize,
    max: usize,
    header: String,
    prompt: String,
}

impl MemorySettings {
    fn load(s: &Config) -> Self {
        Self {
            on: s.flag("ext.memory.enabled", false),
            inline: s.text("ext.memory.mode", "") == "Tools in replies",
            every: s.count("ext.memory.every", 2, 1, 100),
            max: s.count("ext.memory.max", 24, 1, 200),
            header: s.text("ext.memory.header", DEFAULT_MEMORY_HEADER),
            prompt: s.text("ext.memory.prompt", DEFAULT_CURATOR_PROMPT),
        }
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
    pub(crate) tools: Tools,
    /// Messages up to this one stay out of the prompt: the summary tells them. 0: none.
    pub(crate) covered: i64,
    /// The notes as the reply starts, for its own `memory` calls to change.
    pub(crate) memory: Memory,
    /// The reply's turn.
    pub(crate) turn: u64,
    /// How many notes there may be.
    pub(crate) max_notes: usize,
}

/// What the extensions add to the next prompt in `chat_id` (0: none), after `history` (the
/// messages the reply follows; a swiped reply already left out). `continuing`: more of the last
/// reply, which keeps its turn and gets no new roll.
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
    let turn = memory::turn_of(history).saturating_sub(u64::from(continuing));
    let system = |content: String| ChatMessage {
        role: Role::System,
        content,
    };
    let set = MemorySettings::load(s);
    let mut out = Prompted {
        turn,
        max_notes: set.max,
        ..Prompted::default()
    };
    if set.on {
        out.memory = Memory::replay(history);
        out.memory.expire(turn);
    }
    // Inserts at one depth go in last first: the summary ends up before the notes.
    if let Some(block) = out
        .memory
        .block(turn, &filled(store, chat_id, &set.header)?)
    {
        out.inserts.push((HISTORY_START, system(block)));
    }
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
    if set.on && set.inline {
        let guide = filled(store, chat_id, INLINE_GUIDE)?;
        out.tools.definitions.push(memory::tool(&guide));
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
                "memory_prompt": DEFAULT_CURATOR_PROMPT,
                "memory_header": DEFAULT_MEMORY_HEADER,
                "dice_template": DEFAULT_DICE_TEMPLATE,
            }));
        }
        _ => {}
    }
    let chat_id = calls::arg::<ChatId>(args)?.chat_id;
    let result = match method {
        "ext.state" => Value::Null,
        "ext.memory" => json!(store.atomic(|| note_by_user(store, chat_id, args))?),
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

/// What the Extensions drawer shows of a chat: the next reply's turn, the summary the prompt
/// would carry, the notes it would show, and the last background error.
fn view(store: &Store, chat_id: i64) -> Result<Value> {
    let state = store.extensions(chat_id)?;
    let history = store.messages(chat_id, generation::HISTORY, 0)?;
    let turn = memory::turn_of(&history);
    let mut memory = Memory::replay(&history);
    memory.expire(turn);
    Ok(json!({
        "turn": turn,
        "summary": summary::current(&history, &state.summary),
        "memory": memory,
        "notice": state.notice,
    }))
}

/// A note added, changed or removed by hand: the change goes on the newest message, as if made
/// there. Returns the result.
fn note_by_user(store: &Store, chat_id: i64, args: &Value) -> Result<String> {
    let max = MemorySettings::load(&Config::load(store)?).max;
    let mut history = store.messages(chat_id, generation::HISTORY, 0)?;
    let turn = memory::turn_of(&history);
    let mut memory = Memory::replay(&history);
    memory.expire(turn);
    let Some(last) = history.last_mut() else {
        return Err(Error::Invalid(
            "the chat has no message to keep it on yet".into(),
        ));
    };
    let call = ToolCall {
        name: memory::TOOL.into(),
        arguments: args.to_string(),
        ..ToolCall::default()
    };
    // The newest message's turn: one before the next reply's.
    let (result, change) = memory.apply(&call, turn.saturating_sub(1), max, By::User);
    if let Some(change) = change
        && let Some(mark) = last.mark_mut(last.swipe_id)
    {
        mark.changes.push(change);
        store.save_message(last)?;
    }
    Ok(result)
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

/// What runs after a reply: a summary pass and a curator pass, when they're due. What fails is
/// noted on the chat for the Extensions drawer, never shown as the reply's error.
pub(crate) async fn after_reply(store: &Mutex<Store>, log: &Log, chat_id: i64) {
    let mut failed = Vec::new();
    if let Err(e) = summarize(store, log, chat_id, false).await {
        failed.push(format!("Summary: {e}"));
    }
    if let Err(e) = curate(store, log, chat_id).await {
        failed.push(format!("Memory: {e}"));
    }
    for line in &failed {
        log.write("error", || line.clone());
    }
    let notice = failed.join("\n");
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
        let (text, _) = side_reply(&pass.backend, &pass.messages, &Tools::default(), log).await?;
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

/// Shows the curator the notes and the messages since it last read, once enough replies came,
/// and keeps the changes it calls for on the newest of them.
async fn curate(store: &Mutex<Store>, log: &Log, chat_id: i64) -> Result<()> {
    let Some((backend, messages, anchor)) = block_in_place(|| curator_pass(&lock(store), chat_id))?
    else {
        return Ok(());
    };
    let tools = Tools {
        definitions: vec![memory::tool(CURATOR_GUIDE)],
        rounds: Vec::new(),
    };
    let (_, calls) = side_reply(&backend, &messages, &tools, log).await?;
    let results = block_in_place(|| {
        let store = lock(store);
        store.atomic(|| take_notes(&store, chat_id, &calls, anchor))
    })?;
    let refused: Vec<&String> = results.iter().filter(|r| r.starts_with("Error")).collect();
    if let Some(first) = refused.first() {
        return Err(Error::Invalid(format!(
            "{} of {} changes refused. {first}",
            refused.len(),
            results.len()
        )));
    }
    Ok(())
}

/// Carries out the curator's calls on the notes as of `anchor`, and keeps the changes there with
/// the mark that it has read up to it. A message gone or swiped meanwhile takes nothing: what
/// the curator read isn't the chat any more.
fn take_notes(
    store: &Store,
    chat_id: i64,
    calls: &[ToolCall],
    anchor: Anchor,
) -> Result<Vec<String>> {
    let max = MemorySettings::load(&Config::load(store)?).max;
    let mut history = store.messages(chat_id, generation::HISTORY, 0)?;
    let Some(at) = anchor.find(&history) else {
        return Ok(Vec::new());
    };
    history.truncate(at.saturating_add(1));
    let turn = memory::turn_of(&history).saturating_sub(1);
    let mut memory = Memory::replay(&history);
    memory.expire(turn);
    let Some(m) = history.last_mut() else {
        return Ok(Vec::new());
    };
    let mut results = Vec::with_capacity(calls.len());
    let mut changes = Vec::new();
    for call in calls {
        let (result, change) = memory.apply(call, turn, max, By::Curator);
        results.push(result);
        changes.extend(change);
    }
    if let Some(mark) = m.mark_mut(m.swipe_id) {
        mark.changes.extend(changes);
        mark.curated = true;
    }
    store.save_message(m)?;
    Ok(results)
}

fn curator_pass(
    store: &Store,
    chat_id: i64,
) -> Result<Option<(api::Backend, Vec<ChatMessage>, Anchor)>> {
    let s = Config::load(store)?;
    let set = MemorySettings::load(&s);
    if !set.on || set.inline {
        return Ok(None);
    }
    let history = store.messages(chat_id, generation::HISTORY, 0)?;
    let read = history
        .iter()
        .rposition(|m| m.mark().is_some_and(|k| k.curated))
        .map_or(0, |at| at.saturating_add(1));
    let unseen: Vec<&Message> = history
        .get(read..)
        .unwrap_or_default()
        .iter()
        .filter(|m| !m.is_system)
        .collect();
    let Some(anchor) = unseen.last().map(|m| Anchor::of(m)) else {
        return Ok(None);
    };
    if unseen.iter().filter(|m| !m.is_user).count() < set.every {
        return Ok(None);
    }
    // The newest, as many as one pass reads.
    let mut tokens = 0_usize;
    let mut shown: Vec<&Message> = Vec::new();
    for &m in unseen.iter().rev() {
        tokens = tokens.saturating_add(prompt::count_tokens(m.text()));
        if tokens > summary::PASS_TOKENS && !shown.is_empty() {
            break;
        }
        shown.push(m);
    }
    shown.reverse();
    let turn = memory::turn_of(&history);
    let mut memory = Memory::replay(&history);
    memory.expire(turn);
    let notes = memory
        .block(turn, "")
        .map_or_else(|| "(none yet)".to_owned(), |b| b.trim().to_owned());
    let mut content = format!("Current notes:\n{notes}\n\nNew messages:");
    for m in shown {
        let _ = write!(content, "\n\n{}: {}", m.name, m.text());
    }
    let messages = vec![
        ChatMessage {
            role: Role::System,
            content: filled(store, chat_id, &set.prompt)?,
        },
        ChatMessage {
            role: Role::User,
            content,
        },
    ];
    Ok(Some((side_backend(store, &s)?, messages, anchor)))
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

/// One background request, answered whole: its visible text and the calls it made.
async fn side_reply(
    backend: &api::Backend,
    messages: &[ChatMessage],
    tools: &Tools,
    log: &Log,
) -> Result<(String, Vec<ToolCall>)> {
    let sampling = Sampling {
        max_tokens: None,
        stream: false,
        ..Sampling::default()
    };
    let mut text = Zeroizing::new(String::new());
    let calls = api::within(
        SIDE_TIME,
        api::chat(backend, messages, tools, &sampling, log, |delta| {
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
    Ok((visible.trim().to_owned(), calls))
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
