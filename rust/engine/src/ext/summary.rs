//! A running summary of the chat: every so often the messages it doesn't cover yet, except the
//! newest few, are folded into it. The prompt then carries the summary, and can leave out the
//! messages it covers.

use crate::api::{ChatMessage, Role};
use crate::model::Message;
use crate::prompt::count_tokens;
use serde::{Deserialize, Serialize};
use std::fmt::Write;

/// How much chat one pass reads: a long chat summarized for the first time takes several.
pub(crate) const PASS_TOKENS: usize = 12_000;

pub(crate) const DEFAULT_PROMPT: &str = "You keep the running summary of a roleplay between \
{{char}} and {{user}}. Rewrite the summary so it also covers the new messages. Keep what the story \
needs later: who is who, relationships, promises and secrets, injuries and items, where everyone \
is, and the threads still open. Leave out small talk and wording. Write plain prose in the past \
tense, under {{words}} words. Reply with the summary only.";
pub(crate) const DEFAULT_TEMPLATE: &str = "[Summary of the story so far: {{summary}}]";

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Summary {
    pub(crate) text: String,
    /// The last message it covers (a chat's ids follow its order); 0: none.
    pub(crate) through: i64,
}

/// The summary `history` holds: the newest one kept on a shown swipe, covering up to its message,
/// or else `base` (written by hand), covering none.
pub(crate) fn current(history: &[Message], base: &str) -> Summary {
    history
        .iter()
        .rev()
        .find_map(|m| {
            let mark = m.mark().filter(|k| !k.summary.is_empty())?;
            Some(Summary {
                text: mark.summary.clone(),
                through: m.id,
            })
        })
        .unwrap_or_else(|| Summary {
            text: base.to_owned(),
            through: 0,
        })
}

/// The messages a summary of `history` still has to take in, leaving the newest `keep` out.
/// Hidden messages are skipped, as the prompt skips them.
pub(crate) fn pending<'a>(
    history: &'a [Message],
    summary: &Summary,
    keep: usize,
) -> Vec<&'a Message> {
    let mut open: Vec<&Message> = history
        .iter()
        .filter(|m| !m.is_system && m.id > summary.through)
        .collect();
    open.truncate(open.len().saturating_sub(keep));
    open
}

/// One pass's share of `pending`, oldest first, up to [`PASS_TOKENS`] (and at least one message).
pub(crate) fn batch<'a>(pending: &[&'a Message]) -> Vec<&'a Message> {
    let mut tokens = 0_usize;
    let mut out = Vec::new();
    for &m in pending {
        tokens = tokens.saturating_add(count_tokens(m.text()));
        if tokens > PASS_TOKENS && !out.is_empty() {
            break;
        }
        out.push(m);
    }
    out
}

/// The request folding `batch` into `summary`; `instruction` has its macros filled.
pub(crate) fn request(
    instruction: String,
    summary: &Summary,
    batch: &[&Message],
) -> Vec<ChatMessage> {
    let mut content = String::from("Summary so far:\n");
    content.push_str(if summary.text.trim().is_empty() {
        "(none yet)"
    } else {
        summary.text.trim()
    });
    content.push_str("\n\nNew messages:");
    for m in batch {
        let _ = write!(content, "\n\n{}: {}", m.name, m.text());
    }
    vec![
        ChatMessage {
            role: Role::System,
            content: instruction,
        },
        ChatMessage {
            role: Role::User,
            content,
        },
    ]
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;

    #[test]
    fn the_newest_and_hidden_messages_wait_and_passes_stay_bounded() {
        let mut rng = rand::rng();
        let history: Vec<Message> = (1..rng.random_range(10..40))
            .map(|id| Message {
                id,
                is_system: rng.random_ratio(1, 5),
                swipes: vec!["word ".repeat(rng.random_range(1..3000))],
                ..Default::default()
            })
            .collect();
        let through = rng.random_range(0..5);
        let keep = rng.random_range(0..5);
        let summary = Summary {
            text: String::new(),
            through,
        };
        let open = pending(&history, &summary, keep);
        let visible: Vec<i64> = history
            .iter()
            .filter(|m| !m.is_system && m.id > through)
            .map(|m| m.id)
            .collect();
        let expected = visible.get(..visible.len().saturating_sub(keep)).unwrap();
        assert_eq!(open.iter().map(|m| m.id).collect::<Vec<_>>(), expected);

        let first = batch(&open);
        assert_eq!(first.is_empty(), open.is_empty());
        let tokens: usize = first.iter().map(|m| count_tokens(m.text())).sum();
        assert!(first.len() == 1 || tokens <= PASS_TOKENS, "{tokens}");
    }
}
