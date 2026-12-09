//! Finding chats by their name, their character's, or the words in their messages.

use super::{Broken, CHARACTERS, MESSAGES, Store, of};
use crate::error::Result;
use crate::model::{Chat, Message};
use serde::Serialize;
use std::collections::HashMap;

/// Text shown before the match in a snippet, and in all.
const BEFORE: usize = 40;
const SNIPPET: usize = 160;

/// A chat that matched, and where.
#[derive(Debug, Serialize)]
pub(crate) struct Found {
    #[serde(flatten)]
    pub(crate) chat: Chat,
    /// How many of its messages matched.
    pub(crate) hits: usize,
    /// The newest message that matched (0: only the names did), how many messages follow it, and
    /// its text around the match.
    pub(crate) message_id: i64,
    pub(crate) after: usize,
    pub(crate) snippet: String,
}

impl Store {
    /// The chats (of `character_id`, 0: of everyone) where every word of `query` is in the chat's
    /// or character's name, or in one message's shown text, ignoring case; most recently used
    /// first.
    pub(crate) fn search(&self, query: &str, character_id: i64) -> Result<Vec<Found>> {
        let mut lowered = String::new();
        lower_into(query, &mut lowered);
        let words: Vec<&str> = lowered.split_whitespace().collect();
        if words.is_empty() {
            return Ok(Vec::new());
        }
        self.read(|tx| {
            let character_names: HashMap<i64, String> = tx
                .open(CHARACTERS)?
                .iter()
                .map(|entry| entry.map(|(id, row)| (id, row.name)))
                .collect::<tachyon_db::Result<_>>()?;
            let chats = self.chat_list(tx, |_, row| {
                character_id == 0 || row.character_id() == character_id
            })?;
            let messages = tx.open(MESSAGES.items)?;
            let mut text = String::new();
            let mut found = Vec::new();
            for chat in chats {
                let character = character_names
                    .get(&chat.character_id)
                    .map_or("", String::as_str);
                lower_into(&format!("{} {character}", chat.name), &mut text);
                let by_name = has_all(&text, &words);
                let (mut hits, mut newest) = (0_usize, None);
                for (after, entry) in messages.range(of(chat.id)).refs().rev().enumerate() {
                    let entry = entry?;
                    let (chat_id, id) = entry.key()?;
                    let broken = || Broken::Message { chat: chat_id, id };
                    let Some(m) = self.decoded::<Message>(entry.value()?, broken) else {
                        continue;
                    };
                    lower_into(m.text(), &mut text);
                    if has_all(&text, &words) {
                        hits = hits.saturating_add(1);
                        newest =
                            newest.or_else(|| Some((id, after, snippet(m.text(), &text, &words))));
                    }
                }
                if hits == 0 && !by_name {
                    continue;
                }
                let (message_id, after, snippet) = newest.unwrap_or_default();
                found.push(Found {
                    chat,
                    hits,
                    message_id,
                    after,
                    snippet,
                });
            }
            Ok(found)
        })
    }
}

/// `text` lowercased into `out` a character at a time: unlike `str::to_lowercase`, a word
/// lowercases the same alone as inside a text (no final sigma). ASCII runs go in whole.
fn lower_into(text: &str, out: &mut String) {
    out.clear();
    let mut rest = text;
    while !rest.is_empty() {
        let (ascii, tail) = rest.split_at(
            rest.bytes()
                .position(|b| !b.is_ascii())
                .unwrap_or(rest.len()),
        );
        let start = out.len();
        out.push_str(ascii);
        if let Some(run) = out.get_mut(start..) {
            run.make_ascii_lowercase();
        }
        let mut chars = tail.chars();
        if let Some(c) = chars.next() {
            out.extend(c.to_lowercase());
        }
        rest = chars.as_str();
    }
}

fn has_all(text: &str, words: &[&str]) -> bool {
    words.iter().all(|w| text.contains(w))
}

/// `text` around the first of `words` in `lower` (`text` lowercased), on one line. Lowercasing
/// can change a character's length, so the place is found by characters, close enough here.
fn snippet(text: &str, lower: &str, words: &[&str]) -> String {
    let at = words
        .iter()
        .filter_map(|w| lower.find(w))
        .min()
        .map_or(0, |byte| lower.get(..byte).map_or(0, |s| s.chars().count()));
    let start = at.saturating_sub(BEFORE);
    let flat: String = text
        .chars()
        .skip(start)
        .take(SNIPPET)
        .map(|c| if c.is_whitespace() { ' ' } else { c })
        .collect();
    let cut_end = text.chars().count() > start.saturating_add(SNIPPET);
    format!(
        "{}{}{}",
        if start > 0 { "…" } else { "" },
        flat.trim(),
        if cut_end { "…" } else { "" }
    )
}

#[cfg(test)]
mod tests {
    use rand::RngExt;

    #[test]
    fn lowering_matches_char_by_char_on_mixed_text() {
        let mut rng = rand::rng();
        let text: String = (0..4096)
            .map(|_| rng.random_range('\u{20}'..='\u{2fff}'))
            .collect();
        let mut out = String::from("left over");
        super::lower_into(&text, &mut out);
        assert_eq!(
            out,
            text.chars()
                .flat_map(char::to_lowercase)
                .collect::<String>()
        );
    }
}
