//! A running summary of the chat: every so often it's rewritten to also cover what came since,
//! and the prompt carries it.

use crate::api::{ChatMessage, Role};
use crate::model::Message;
use crate::prompt::count_tokens;
use serde::{Deserialize, Serialize};

/// Room kept free in a raw request's budget, for what the token estimate misses.
const PADDING: usize = 64;

pub(crate) const DEFAULT_PROMPT: &str = "Summarize the story between {{char}} and {{user}} so \
far. If there is a summary already, build on it and add what's new. Keep what the story needs \
later: who is who, relationships, promises and secrets, injuries and items, where everyone is, and \
the threads still open. Leave out small talk and wording. Write plain prose in the past tense, \
under {{words}} words. Reply with the summary only.";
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

/// Whether an automatic update is due: `every` messages or `every_words` words came after
/// `summary` (0 turns that trigger off).
pub(crate) fn due(
    history: &[Message],
    summary: &Summary,
    every: usize,
    every_words: usize,
) -> bool {
    let since = history.iter().filter(|m| m.id > summary.through);
    let (messages, words) = since.fold((0_usize, 0_usize), |(n, w), m| {
        (n.saturating_add(1), w.saturating_add(word_count(m.text())))
    });
    (every > 0 && messages >= every) || (every_words > 0 && words >= every_words)
}

fn word_count(text: &str) -> usize {
    text.split(|c: char| !c.is_alphanumeric() && c != '_')
        .filter(|w| !w.is_empty())
        .count()
}

/// Where a summary written now is kept: on the message before the newest (the only one, in a chat
/// of one), or on the newest if `summary` is kept there already.
pub(crate) fn anchor<'a>(history: &'a [Message], summary: &Summary) -> Option<&'a Message> {
    let newest = history.last()?;
    let before_newest = history
        .get(history.len().saturating_sub(2))
        .unwrap_or(newest);
    Some(if newest.id == summary.through {
        newest
    } else {
        before_newest
    })
}

/// The raw request: `instruction` (macros filled), then the summary and the messages after it,
/// oldest first, as many as fit `budget` tokens and at most `max` (0: no limit). The newest
/// message, hidden and empty ones are left out. Also returns the last message taken; `None` when
/// none is.
pub(crate) fn raw<'a>(
    history: &'a [Message],
    summary: &Summary,
    instruction: String,
    budget: usize,
    max: usize,
) -> Option<(Vec<ChatMessage>, &'a Message)> {
    let older = history.split_last().map_or(&[][..], |(_, rest)| rest);
    let previous = summary.text.trim();
    let mut tokens = count_tokens(&instruction)
        .saturating_add(count_tokens(previous))
        .saturating_add(PADDING);
    let mut parts: Vec<String> = Vec::new();
    if !previous.is_empty() {
        parts.push(previous.to_owned());
    }
    let open = older
        .iter()
        .filter(|m| m.id > summary.through && !m.is_system && !m.text().is_empty());
    let mut last = None;
    for (taken, m) in open.enumerate() {
        let entry = format!("{}:\n{}", m.name, m.text());
        tokens = tokens.saturating_add(count_tokens(&entry));
        if tokens > budget || (max > 0 && taken >= max) {
            break;
        }
        parts.push(entry);
        last = Some(m);
    }
    let messages = vec![
        ChatMessage {
            role: Role::System,
            content: instruction,
        },
        ChatMessage {
            role: Role::User,
            content: parts.join("\n\n"),
        },
    ];
    Some((messages, last?))
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;

    #[test]
    fn a_raw_request_takes_what_came_since_but_the_newest_within_its_limits() {
        let mut rng = rand::rng();
        let history: Vec<Message> = (1..rng.random_range(10..40))
            .map(|id| Message {
                id,
                name: "N".into(),
                is_system: rng.random_ratio(1, 5),
                swipes: vec!["word ".repeat(rng.random_range(1..300))],
                ..Default::default()
            })
            .collect();
        let summary = Summary {
            text: "before".into(),
            through: rng.random_range(0..5),
        };
        let max = rng.random_range(0..8);
        let budget = rng.random_range(500..5000);
        let open: Vec<&Message> = history
            .split_last()
            .unwrap()
            .1
            .iter()
            .filter(|m| !m.is_system && m.id > summary.through)
            .collect();
        let fixed = count_tokens("sum") + count_tokens("before") + PADDING;
        let fitting = open
            .iter()
            .scan(fixed, |tokens, m| {
                *tokens += count_tokens(&format!("N:\n{}", m.text()));
                (*tokens <= budget).then_some(m.id)
            })
            .take(if max == 0 { usize::MAX } else { max })
            .collect::<Vec<_>>();

        let request = raw(&history, &summary, "sum".into(), budget, max);
        assert_eq!(request.as_ref().map(|(_, m)| m.id), fitting.last().copied());
        if let Some((messages, _)) = request {
            let body = &messages.last().unwrap().content;
            assert!(body.starts_with("before\n\nN:\n"));
            assert_eq!(body.matches("N:\n").count(), fitting.len());
        }

        let since = history.iter().filter(|m| m.id > summary.through);
        let words: usize = since.clone().map(|m| word_count(m.text())).sum();
        let count = since.count();
        assert!(due(&history, &summary, count, 0) && !due(&history, &summary, count + 1, 0));
        assert!(due(&history, &summary, 0, words) && !due(&history, &summary, 0, words + 1));
        assert!(!due(&history, &summary, 0, 0));
    }
}
