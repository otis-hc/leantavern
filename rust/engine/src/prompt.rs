//! Turns a character, persona, lore and chat history into chat completion messages the way
//! `SillyTavern`'s Chat Completion prompt manager does: the enabled prompts in the user's order,
//! each its own message, with the chat history where `chatHistory` stands and the at-depth
//! insertions (lore, persona, Character's Note) inside it.

use crate::api::{ChatMessage, Role};
use crate::model::{Character, LoreEntry, Message, Persona, PersonaPosition, Position};

pub(crate) const DEFAULT_MAIN_PROMPT: &str =
    "Write {{char}}'s next reply in a fictional chat between {{char}} and {{user}}.";
pub(crate) const DEFAULT_ENHANCE_PROMPT: &str = "If you have more knowledge of {{char}}, add to the character's lore and personality to enhance them but keep the Character Sheet's definitions absolute.";
pub(crate) const DEFAULT_CONTINUE_NUDGE: &str =
    "[Continue your last message without repeating its original content.]";
/// Where the chat goes in the order.
pub(crate) const CHAT_HISTORY: &str = "chatHistory";
/// `SillyTavern`'s default order, and whether each prompt starts enabled.
pub(crate) const DEFAULT_ORDER: [(&str, bool); 12] = [
    ("main", true),
    ("worldInfoBefore", true),
    ("personaDescription", true),
    ("charDescription", true),
    ("charPersonality", true),
    ("scenario", true),
    ("enhanceDefinitions", false),
    ("nsfw", true),
    ("worldInfoAfter", true),
    ("dialogueExamples", true),
    (CHAT_HISTORY, true),
    ("jailbreak", true),
];

pub(crate) struct Input<'a> {
    pub(crate) character: &'a Character,
    pub(crate) persona: &'a Persona,
    /// Oldest first.
    pub(crate) history: &'a [Message],
    pub(crate) lore: &'a [LoreEntry],
    /// The enabled prompts' identifiers, in order.
    pub(crate) order: &'a [String],
    /// The prompts with text of their own (`main`, `nsfw`, `jailbreak`, custom ones).
    pub(crate) texts: &'a [Text],
    pub(crate) formats: Formats,
    /// Merge consecutive system messages.
    pub(crate) squash: bool,
    pub(crate) names: Names,
    pub(crate) continue_last: bool,
    /// Continue by sending the reply as it is instead of a nudge after it.
    pub(crate) continue_prefill: bool,
    /// Added to the reply being continued (a space, a newline, ...).
    pub(crate) continue_postfix: &'a str,
    pub(crate) context_tokens: usize,
    pub(crate) reply_tokens: usize,
    pub(crate) world: WorldSettings,
}

/// "Character Names Behavior": when message contents start with the speaker's name.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Names {
    Never,
    /// Only for messages sent as another persona than the current one.
    PastPersonas,
    Always,
}

/// A prompt with text of its own; custom prompts are stored in this shape.
#[derive(Debug, Clone, Default, serde::Deserialize)]
#[serde(default)]
pub(crate) struct Text {
    pub(crate) identifier: String,
    pub(crate) role: Role,
    pub(crate) content: String,
}

/// The utility prompts.
pub(crate) struct Formats {
    /// `{0}` stands for the activated entries.
    pub(crate) world_info: String,
    pub(crate) scenario: String,
    pub(crate) personality: String,
    pub(crate) new_chat: String,
    pub(crate) new_example_chat: String,
    pub(crate) continue_nudge: String,
}

pub(crate) struct WorldSettings {
    /// How many of the latest messages are scanned for keys.
    pub(crate) depth: usize,
    /// Share of the context lore may take, in percent.
    pub(crate) budget_percent: usize,
    pub(crate) case_sensitive: bool,
    pub(crate) whole_words: bool,
}

/// Tokens in `text` by `o200k_base`, counted on the device. Special-token markers in the text count
/// as plain text.
pub(crate) fn count_tokens(text: &str) -> usize {
    tiktoken_rs::o200k_base_singleton()
        .encode_ordinary(text)
        .len()
}

pub(crate) fn build(input: &Input<'_>) -> Vec<ChatMessage> {
    let fill = |text: &str| macros(text, &input.character.name, &input.persona.name);
    let active = activate(input);
    let mut before = Vec::new();
    let mut after = Vec::new();
    let mut with_history = false;
    for id in input.order {
        if id == CHAT_HISTORY {
            with_history = true;
        } else if let Some((role, text)) = piece(input, &active, id) {
            let m = ChatMessage {
                role,
                content: fill(&text),
            };
            if with_history {
                &mut after
            } else {
                &mut before
            }
            .push(m);
        }
    }
    if input.squash {
        before = squash(before);
        after = squash(after);
    }
    let mut start = Vec::new();
    let mut at_depth = Vec::new();
    let mut nudge = Vec::new();
    if with_history {
        start.extend(filled(Role::System, &input.formats.new_chat, &fill));
        at_depth = depth_insertions(input, &active, &fill);
        if input.continue_last && !input.continue_prefill {
            nudge.extend(nonempty(Role::System, &input.formats.continue_nudge));
        }
    }

    let fixed: usize = before
        .iter()
        .chain(&after)
        .chain(&start)
        .chain(&nudge)
        .chain(at_depth.iter().map(|(_, m)| m))
        .map(|m| count_tokens(&m.content))
        .sum();
    let budget = input
        .context_tokens
        .saturating_sub(input.reply_tokens)
        .saturating_sub(fixed);
    let mut history = if with_history {
        history(input, budget, &fill)
    } else {
        Vec::new()
    };
    if input.continue_last
        && let Some(last) = history.last_mut()
    {
        last.content.push_str(input.continue_postfix);
    }
    // Deepest first, so each insert leaves the shallower positions where they were.
    at_depth.sort_by_key(|(depth, _)| std::cmp::Reverse(*depth));
    for (depth, m) in at_depth {
        history.insert(history.len().saturating_sub(depth), m);
    }

    before.extend(start);
    before.extend(history);
    before.extend(nudge);
    before.extend(after);
    before
}

/// One prompt of the order, unfilled; `None` when it has nothing to say.
fn piece(input: &Input<'_>, active: &[&LoreEntry], id: &str) -> Option<(Role, String)> {
    let ch = input.character;
    let f = &input.formats;
    let lore = |position: Position| -> Option<(Role, String)> {
        let parts: Vec<&str> = active
            .iter()
            .filter(|e| e.position == position)
            .map(|e| e.content.as_str())
            .collect();
        let joined = parts.join("\n");
        nonempty_text(&joined).map(|_| (Role::System, f.world_info.replace("{0}", &joined)))
    };
    let format = |template: &str, name: &str, value: &str| {
        nonempty_text(value).map(|v| (Role::System, template.replace(name, v)))
    };
    let text = |id: &str| input.texts.iter().find(|t| t.identifier == id);
    let overridden = |id: &str, own: &str| {
        let t = text(id)?;
        let content = if own.trim().is_empty() {
            t.content.clone()
        } else {
            own.replace("{{original}}", &t.content)
        };
        nonempty_text(&content).map(|c| (t.role, c.to_owned()))
    };
    match id {
        "worldInfoBefore" => lore(Position::BeforeChar),
        "worldInfoAfter" => lore(Position::AfterChar),
        "charDescription" => nonempty_text(&ch.description).map(|d| (Role::System, d.to_owned())),
        "charPersonality" => format(&f.personality, "{{personality}}", &ch.personality),
        "scenario" => format(&f.scenario, "{{scenario}}", &ch.scenario),
        "personaDescription" => (input.persona.position == PersonaPosition::Prompt)
            .then(|| nonempty_text(&input.persona.description))
            .flatten()
            .map(|d| (Role::System, d.to_owned())),
        "dialogueExamples" => nonempty_text(&ch.mes_example)
            .map(|e| (Role::System, e.replace("<START>", &f.new_example_chat))),
        "main" => overridden("main", &ch.system_prompt),
        "jailbreak" => overridden("jailbreak", &ch.post_history_instructions),
        other => {
            text(other).and_then(|t| nonempty_text(&t.content).map(|c| (t.role, c.to_owned())))
        }
    }
}

/// What goes into the chat history: lore at depth, the persona at depth and the Character's Note.
fn depth_insertions(
    input: &Input<'_>,
    active: &[&LoreEntry],
    fill: &impl Fn(&str) -> String,
) -> Vec<(usize, ChatMessage)> {
    let p = input.persona;
    let note = &input.character.depth_prompt;
    let mut out: Vec<(usize, ChatMessage)> = active
        .iter()
        .filter(|e| e.position == Position::AtDepth)
        .map(|e| (e.depth, system_message(fill(&e.content))))
        .collect();
    if p.position == PersonaPosition::AtDepth {
        out.extend(filled(p.role, &p.description, fill).map(|m| (p.depth, m)));
    }
    out.extend(filled(note.role, &note.prompt, fill).map(|m| (note.depth, m)));
    out
}

fn squash(messages: Vec<ChatMessage>) -> Vec<ChatMessage> {
    let mut out: Vec<ChatMessage> = Vec::with_capacity(messages.len());
    for m in messages {
        match out.last_mut() {
            Some(last) if last.role == Role::System && m.role == Role::System => {
                last.content.push('\n');
                last.content.push_str(&m.content);
            }
            _ => out.push(m),
        }
    }
    out
}

fn nonempty_text(text: &str) -> Option<&str> {
    (!text.trim().is_empty()).then_some(text)
}

fn nonempty(role: Role, text: &str) -> Option<ChatMessage> {
    nonempty_text(text).map(|t| ChatMessage {
        role,
        content: t.to_owned(),
    })
}

fn filled(role: Role, text: &str, fill: &impl Fn(&str) -> String) -> Option<ChatMessage> {
    nonempty_text(text).map(|t| ChatMessage {
        role,
        content: fill(t),
    })
}

/// The latest messages that fit in `budget` tokens, oldest first.
fn history(
    input: &Input<'_>,
    mut budget: usize,
    fill: &impl Fn(&str) -> String,
) -> Vec<ChatMessage> {
    let mut history = Vec::new();
    for m in input.history.iter().rev() {
        let named = !m.is_system
            && match input.names {
                Names::Never => false,
                Names::PastPersonas => m.is_user && m.name != input.persona.name,
                Names::Always => true,
            };
        let content = if named {
            format!("{}: {}", m.name, fill(m.text()))
        } else {
            fill(m.text())
        };
        let Some(left) = budget.checked_sub(count_tokens(&content)) else {
            break;
        };
        budget = left;
        history.push(ChatMessage {
            role: match (m.is_system, m.is_user) {
                (true, _) => Role::System,
                (_, true) => Role::User,
                _ => Role::Assistant,
            },
            content,
        });
    }
    history.reverse();
    history
}

const fn system_message(content: String) -> ChatMessage {
    ChatMessage {
        role: Role::System,
        content,
    }
}

/// The entries the latest messages trigger (plus constant ones), highest `order` first within
/// the budget, returned in ascending `order` for insertion.
fn activate<'a>(input: &Input<'a>) -> Vec<&'a LoreEntry> {
    let w = &input.world;
    let scanned: Vec<&str> = input
        .history
        .iter()
        .rev()
        .take(w.depth)
        .map(Message::text)
        .collect();
    let mut text = scanned.join("\n");
    if !w.case_sensitive {
        text = text.to_lowercase();
    }
    let matches = |key: &String| {
        let key = key.trim();
        if key.is_empty() {
            return false;
        }
        let key = if w.case_sensitive {
            key.to_owned()
        } else {
            key.to_lowercase()
        };
        if w.whole_words {
            contains_word(&text, &key)
        } else {
            text.contains(&key)
        }
    };
    let mut active: Vec<&LoreEntry> = input
        .lore
        .iter()
        .filter(|e| e.enabled && !e.content.trim().is_empty())
        .filter(|e| {
            e.constant
                || (e.keys.iter().any(matches)
                    && (e.secondary_keys.is_empty() || e.secondary_keys.iter().any(matches)))
        })
        .collect();

    active.sort_by_key(|e| std::cmp::Reverse(e.order));
    let mut budget = input.context_tokens.saturating_mul(w.budget_percent) / 100;
    active.retain(|e| {
        let left = budget.checked_sub(count_tokens(&e.content));
        if let Some(left) = left {
            budget = left;
        }
        left.is_some()
    });
    active.reverse();
    active
}

fn contains_word(text: &str, word: &str) -> bool {
    text.match_indices(word).any(|(at, _)| {
        let Some((head, tail)) = text.split_at_checked(at) else {
            return false;
        };
        let rest = tail.strip_prefix(word).unwrap_or(tail);
        !head.chars().next_back().is_some_and(char::is_alphanumeric)
            && !rest.chars().next().is_some_and(char::is_alphanumeric)
    })
}

/// `{{char}}`, `{{user}}` (any case) and the old `<BOT>` / `<USER>`; other macros stay as written.
pub(crate) fn macros(text: &str, char_name: &str, user: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some((head, after)) = rest.split_once("{{") {
        out.push_str(head);
        let Some((name, tail)) = after.split_once("}}") else {
            out.push_str("{{");
            rest = after;
            break;
        };
        match name.trim().to_ascii_lowercase().as_str() {
            "char" => out.push_str(char_name),
            "user" => out.push_str(user),
            _ => {
                out.push_str("{{");
                out.push_str(name);
                out.push_str("}}");
            }
        }
        rest = tail;
    }
    out.push_str(rest);
    out.replace("<BOT>", char_name).replace("<USER>", user)
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;

    fn word(rng: &mut impl rand::Rng) -> String {
        (0..rng.random_range(4..10))
            .map(|_| rng.random_range('a'..='z'))
            .collect()
    }

    fn say(text: String) -> Message {
        Message {
            swipes: vec![text],
            ..Default::default()
        }
    }

    #[test]
    fn counts_o200k_tokens() {
        assert_eq!(count_tokens("Hello, world!"), 4);
        assert_eq!(count_tokens("<|endoftext|>"), 7);
    }

    #[test]
    fn lore_triggers_by_key_and_history_fits_the_budget() {
        let mut rng = rand::rng();
        let (key, other) = (word(&mut rng), word(&mut rng));
        let character = Character {
            name: word(&mut rng),
            description: "{{char}} meets {{User}}.".into(),
            ..Default::default()
        };
        let lore = [
            LoreEntry {
                keys: vec![key.to_uppercase()],
                content: "keyed".into(),
                ..Default::default()
            },
            LoreEntry {
                keys: vec![other],
                content: "silent".into(),
                ..Default::default()
            },
            LoreEntry {
                constant: true,
                content: "deep".into(),
                position: Position::AtDepth,
                depth: 1,
                ..Default::default()
            },
        ];
        let filler: String = (0..400).map(|_| 'x').collect();
        let mut history: Vec<Message> = (0..50).map(|_| say(filler.clone())).collect();
        history.push(say(format!("about {key} today")));
        let persona = Persona {
            name: "Ann".into(),
            ..Default::default()
        };
        let order: Vec<String> = DEFAULT_ORDER
            .iter()
            .filter(|(_, on)| *on)
            .map(|(id, _)| (*id).to_owned())
            .collect();
        let input = Input {
            character: &character,
            persona: &persona,
            history: &history,
            lore: &lore,
            order: &order,
            texts: &[],
            formats: Formats {
                world_info: "{0}".into(),
                scenario: String::new(),
                personality: String::new(),
                new_chat: String::new(),
                new_example_chat: String::new(),
                continue_nudge: String::new(),
            },
            squash: true,
            names: Names::Never,
            continue_last: false,
            continue_prefill: false,
            continue_postfix: "",
            context_tokens: 1000,
            reply_tokens: 200,
            world: WorldSettings {
                depth: 2,
                budget_percent: 25,
                case_sensitive: false,
                whole_words: true,
            },
        };
        let out = build(&input);

        let system = &out.first().unwrap().content;
        assert!(system.contains(&format!("{} meets Ann.", character.name)));
        assert!(system.contains("keyed") && !system.contains("silent"));
        let total: usize = out.iter().map(|m| count_tokens(&m.content)).sum();
        assert!(total <= 800, "{total}");
        assert!(out.len() < 52);
        assert_eq!(out.iter().rev().nth(1).unwrap().content, "deep");
        assert!(out.last().unwrap().content.contains(&key));
    }
}
