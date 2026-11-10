//! The model's own notes on a chat, kept through one `memory` tool (add, update, remove), each
//! note shown in every prompt until it's removed or its turns run out.
//!
//! A change is kept on the message swipe it was made on ([`super::Mark`]), never on the chat: the
//! notes are replayed from the swipes the chat shows. Deleting or swiping away a message takes its
//! changes with it, and a branch carries exactly the changes of the messages it copies.
//!
//! One tool with an `action`, rather than one per action, keeps the definition sent with every
//! request small; models make several calls at once when they need to.

use crate::api::ToolCall;
use crate::model::Message;
use serde::{Deserialize, Deserializer, Serialize};
use serde_json::{Value, json};
use std::fmt::Write;

pub(crate) const TOOL: &str = "memory";
/// Longest note, in characters: a note is one fact, not a diary.
pub(crate) const MAX_NOTE: usize = 400;
/// The most turns a note can be given.
const MAX_TURNS: u64 = 10_000;

/// A change to the notes, as it was made.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub(crate) struct Change {
    pub(crate) action: Action,
    pub(crate) id: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) text: Option<String>,
    /// How many more turns to show the note, counted from the turn of the change; 0: until removed.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub(crate) turns: Option<u64>,
    #[serde(default)]
    pub(crate) by: By,
}

impl Change {
    /// Whether [`Memory::apply`] could have made it.
    fn is_valid(&self) -> bool {
        let text_ok = self
            .text
            .as_deref()
            .is_none_or(|t| !t.trim().is_empty() && t.chars().count() <= MAX_NOTE);
        self.id > 0 && text_ok && (self.action != Action::Add || self.text.is_some())
    }
}

/// A swipe's changes, each that reads as one [`Memory::apply`] could have made: the rest are
/// dropped, and the message they're on is kept.
pub(crate) fn valid_changes<'de, D: Deserializer<'de>>(d: D) -> Result<Vec<Change>, D::Error> {
    Ok(Vec::<Value>::deserialize(d)?
        .into_iter()
        .filter_map(|v| serde_json::from_value::<Change>(v).ok())
        .filter(Change::is_valid)
        .collect())
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Action {
    Add,
    Update,
    Remove,
}

/// Who made a change.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum By {
    /// The chat's model, while replying.
    #[default]
    Reply,
    /// The background request that reads the newest messages.
    Curator,
    /// The user, in the Extensions drawer.
    User,
}

/// The notes as the changes so far left them.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
pub(crate) struct Memory {
    pub(crate) notes: Vec<Note>,
    /// The id the next note gets.
    #[serde(skip)]
    next: u32,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub(crate) struct Note {
    pub(crate) id: u32,
    pub(crate) text: String,
    /// The last turn it's shown in; `None`: until it's removed.
    pub(crate) until: Option<u64>,
}

impl Memory {
    /// The notes made by the swipes `history` shows, oldest first. A message's turn is the
    /// number of replies up to and including it, as [`turn_of`] counts them.
    pub(crate) fn replay(history: &[Message]) -> Self {
        let mut memory = Self::default();
        let mut turn = 0_u64;
        for m in history {
            if !m.is_user {
                turn = turn.saturating_add(1);
            }
            for change in m.mark().map(|k| k.changes.as_slice()).unwrap_or_default() {
                memory.take(change, turn);
            }
        }
        memory
    }

    /// Applies a change made on `turn`.
    fn take(&mut self, c: &Change, turn: u64) {
        let until = |turns: Option<u64>| {
            turns
                .filter(|&t| t > 0)
                .map(|t| turn.saturating_add(t.min(MAX_TURNS)))
        };
        match c.action {
            Action::Add => {
                // Two shown swipes can hold an add under the same id (one was swiped away while
                // the other was made): the later one is numbered anew.
                let id = if self.notes.iter().any(|n| n.id == c.id) {
                    self.next.max(1)
                } else {
                    c.id
                };
                self.next = self.next.max(id.saturating_add(1));
                self.notes.push(Note {
                    id,
                    text: c.text.clone().unwrap_or_default(),
                    until: until(c.turns),
                });
            }
            Action::Update => {
                if let Some(note) = self.notes.iter_mut().find(|n| n.id == c.id) {
                    if let Some(text) = &c.text {
                        text.clone_into(&mut note.text);
                    }
                    if c.turns.is_some() {
                        note.until = until(c.turns);
                    }
                }
            }
            Action::Remove => self.notes.retain(|n| n.id != c.id),
        }
        self.next = self.next.max(c.id.saturating_add(1));
    }

    /// Carries out a `memory` call made on `turn`: the result, written for the model, and the
    /// change it made, if any.
    pub(crate) fn apply(
        &mut self,
        call: &ToolCall,
        turn: u64,
        max_notes: usize,
        by: By,
    ) -> (String, Option<Change>) {
        if call.name != TOOL {
            return (
                format!("Error: there is no tool named {:?}.", call.name),
                None,
            );
        }
        let change = parse(&call.arguments).and_then(|op| self.change(op, max_notes, by));
        match change {
            Ok(c) => {
                let done = match c.action {
                    Action::Add => format!("Added note {}.", c.id),
                    Action::Update => format!("Updated note {}.", c.id),
                    Action::Remove => format!("Removed note {}.", c.id),
                };
                self.take(&c, turn);
                (done, Some(c))
            }
            Err(e) => (e, None),
        }
    }

    fn change(&self, op: Op, max_notes: usize, by: By) -> Result<Change, String> {
        let (action, id, text, turns) = match op {
            Op::Add { text, turns } => {
                if self.notes.len() >= max_notes {
                    return Err(format!(
                        "Error: memory is full ({max_notes} notes). Remove or update a note instead."
                    ));
                }
                (Action::Add, self.next.max(1), Some(text), turns)
            }
            Op::Update { id, text, turns } => (Action::Update, self.known(id)?, text, turns),
            Op::Remove { id } => (Action::Remove, self.known(id)?, None, None),
        };
        Ok(Change {
            action,
            id,
            text,
            turns,
            by,
        })
    }

    fn known(&self, id: u32) -> Result<u32, String> {
        self.notes
            .iter()
            .any(|n| n.id == id)
            .then_some(id)
            .ok_or_else(|| format!("Error: there is no note {id}."))
    }

    /// Drops the notes whose turns ran out before `turn`.
    pub(crate) fn expire(&mut self, turn: u64) {
        self.notes.retain(|n| n.until.is_none_or(|u| u >= turn));
    }

    /// The notes as the model is shown them on `turn`, under `header`; `None` without any.
    pub(crate) fn block(&self, turn: u64, header: &str) -> Option<String> {
        if self.notes.is_empty() {
            return None;
        }
        let mut out = header.trim().to_owned();
        for n in &self.notes {
            let _ = write!(out, "\n#{} {}", n.id, n.text);
            match n.until.map(|u| u.saturating_sub(turn)) {
                Some(0) => out.push_str(" (last turn)"),
                Some(1) => out.push_str(" (1 more turn)"),
                Some(left) => {
                    let _ = write!(out, " ({left} more turns)");
                }
                None => {}
            }
        }
        Some(out)
    }
}

/// The turn of the next reply after `history`: one more than the replies in it. The greeting
/// counts as a reply, and hidden messages count too: hiding one doesn't move the clock.
pub(crate) fn turn_of(history: &[Message]) -> u64 {
    let replies = history.iter().filter(|m| !m.is_user).count();
    u64::try_from(replies).unwrap_or(u64::MAX).saturating_add(1)
}

/// The `memory` tool, as the `OpenAI` format defines functions. `guide` says when to call it.
pub(crate) fn tool(guide: &str) -> Value {
    json!({
        "type": "function",
        "function": {
            "name": TOOL,
            "description": guide,
            "parameters": {
                "type": "object",
                "properties": {
                    "action": {
                        "type": "string",
                        "enum": ["add", "update", "remove"],
                        "description": "add a new note, update one (its text, its turns or both), or remove one that is no longer true."
                    },
                    "id": {
                        "type": "integer",
                        "description": "The note's number as the notes show it (#3 is 3). For update and remove."
                    },
                    "text": {
                        "type": "string",
                        "description": "One short fact, under 400 characters. For add, and for update when the fact changed."
                    },
                    "turns": {
                        "type": "integer",
                        "description": "How many more turns to keep the note, for passing things. Leave out to keep it until removed; on update, 0 removes a limit."
                    }
                },
                "required": ["action"],
                "additionalProperties": false
            }
        }
    })
}

/// What a call asks for, from its JSON arguments.
#[derive(Debug, PartialEq, Eq)]
enum Op {
    Add {
        text: String,
        turns: Option<u64>,
    },
    Update {
        id: u32,
        text: Option<String>,
        turns: Option<u64>,
    },
    Remove {
        id: u32,
    },
}

/// Reads a call's arguments, forgiving the ways models differ: numbers as strings, a note id
/// written `#3`, `null` for a field left out, and the names other memory tools use (`command`,
/// `create`, `delete`, `content`), which models trained on them reach for.
fn parse(arguments: &str) -> Result<Op, String> {
    let bad = |why: &str| format!("Error: {why}");
    let args: Value = serde_json::from_str(if arguments.trim().is_empty() {
        "{}"
    } else {
        arguments
    })
    .map_err(|_| bad("the arguments aren't valid JSON."))?;
    let field = |names: &[&str]| {
        names
            .iter()
            .find_map(|n| args.get(*n).filter(|v| !v.is_null()))
    };
    let number = |names: &[&str]| -> Option<u64> {
        match field(names)? {
            Value::Number(n) => n.as_u64(),
            Value::String(s) => s.trim().trim_start_matches('#').parse().ok(),
            _ => None,
        }
    };
    let text = || -> Result<Option<String>, String> {
        let Some(t) = field(&["text", "content", "note", "fact"])
            .and_then(Value::as_str)
            .map(str::trim)
        else {
            return Ok(None);
        };
        if t.is_empty() {
            return Err(bad("the note is empty."));
        }
        if t.chars().count() > MAX_NOTE {
            return Err(bad(&format!("keep a note under {MAX_NOTE} characters.")));
        }
        Ok(Some(t.to_owned()))
    };
    let id = || {
        number(&["id", "note_id"])
            .and_then(|n| u32::try_from(n).ok())
            .ok_or_else(|| bad("give the note's id."))
    };
    let turns = number(&["turns"]);
    let action = field(&["action", "command", "operation"])
        .and_then(Value::as_str)
        .unwrap_or("");
    match action.trim().to_ascii_lowercase().as_str() {
        "add" | "create" | "new" | "insert" => Ok(Op::Add {
            text: text()?.ok_or_else(|| bad("give the note's text."))?,
            turns,
        }),
        "update" | "edit" | "replace" | "str_replace" => Ok(Op::Update {
            id: id()?,
            text: text()?,
            turns,
        }),
        "remove" | "delete" | "forget" => Ok(Op::Remove { id: id()? }),
        _ => Err(bad("action must be add, update or remove.")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ext::Mark;
    use rand::RngExt;

    fn call(arguments: &Value) -> ToolCall {
        ToolCall {
            id: "c".into(),
            name: TOOL.into(),
            arguments: arguments.to_string(),
        }
    }

    fn word(rng: &mut impl rand::Rng) -> String {
        (0..rng.random_range(3..30))
            .map(|_| rng.random_range('a'..='z'))
            .collect()
    }

    #[test]
    fn notes_are_added_changed_removed_and_run_out() {
        let mut rng = rand::rng();
        let mut memory = Memory::default();
        let turn = rng.random_range(0..1000);
        let turns = rng.random_range(1..20);
        let (kept, brief, changed) = (word(&mut rng), word(&mut rng), word(&mut rng));
        let apply = |memory: &mut Memory, args: Value, max| {
            memory.apply(&call(&args), turn, max, By::Reply).0
        };

        apply(&mut memory, json!({"action": "add", "text": kept}), 3);
        apply(
            &mut memory,
            json!({"command": "create", "content": brief, "turns": turns.to_string()}),
            3,
        );
        apply(&mut memory, json!({"action": "add", "text": "x"}), 4);
        let added = apply(&mut memory, json!({"action": "add", "text": "x"}), 4);
        assert_eq!(added, "Added note 4.");
        let full = apply(&mut memory, json!({"action": "add", "text": "y"}), 4);
        assert!(full.starts_with("Error"), "{full}");
        let missing = apply(&mut memory, json!({"action": "remove", "id": 99}), 3);
        assert!(missing.starts_with("Error"), "{missing}");

        apply(&mut memory, json!({"action": "remove", "id": "#3"}), 3);
        apply(&mut memory, json!({"action": "delete", "id": 4}), 3);
        apply(
            &mut memory,
            json!({"action": "update", "id": 1, "text": changed, "turns": null}),
            3,
        );
        let shown = memory.block(turn, "[Notes]").unwrap();
        assert_eq!(
            shown,
            format!("[Notes]\n#1 {changed}\n#2 {brief} ({turns} more turns)")
        );

        memory.expire(turn + turns);
        assert_eq!(memory.notes.len(), 2);
        memory.expire(turn + turns + 1);
        assert_eq!(memory.notes.len(), 1);

        let other = ToolCall {
            name: "search".into(),
            ..call(&json!({}))
        };
        assert!(
            memory
                .apply(&other, turn, 3, By::Reply)
                .0
                .starts_with("Error")
        );
        let long = json!({"action": "add", "text": "x".repeat(MAX_NOTE + 1)});
        assert!(apply(&mut memory, long, 9).starts_with("Error"));
    }

    /// Notes follow the swipes shown: the swipe that made one, and only while it's shown.
    #[test]
    fn notes_come_from_the_swipes_shown() {
        let mut rng = rand::rng();
        let (a, b, c) = (word(&mut rng), word(&mut rng), word(&mut rng));
        let reply = |swipes: Vec<Vec<Change>>| {
            let mut m = Message {
                swipes: vec![String::new(); swipes.len()],
                ..Default::default()
            };
            m.marks = swipes
                .into_iter()
                .map(|changes| Mark {
                    changes,
                    ..Default::default()
                })
                .collect();
            m
        };
        let add = |id, text: &str| Change {
            action: Action::Add,
            id,
            text: Some(text.into()),
            turns: None,
            by: By::Reply,
        };
        // A swipe made note 2 (b) and another, swiped away for now, made its own note 2 (c).
        let first = reply(vec![vec![add(1, &a)]]);
        let mut second = reply(vec![vec![add(2, &b)], vec![]]);
        let third = reply(vec![vec![add(2, &c)]]);
        let texts = |history: &[Message]| -> Vec<(u32, String)> {
            Memory::replay(history)
                .notes
                .into_iter()
                .map(|n| (n.id, n.text))
                .collect()
        };

        second.swipe_id = 1;
        let shown = [first.clone(), second.clone(), third.clone()];
        assert_eq!(texts(&shown), [(1, a.clone()), (2, c.clone())]);
        second.swipe_id = 0;
        let both = [first.clone(), second.clone(), third];
        assert_eq!(texts(&both), [(1, a.clone()), (2, b.clone()), (3, c)]);
        // A message deleted, or a branch cut before it, takes its notes along.
        assert_eq!(texts(&[second]), [(2, b)]);
        assert_eq!(texts(&[first]), [(1, a)]);
    }
}
