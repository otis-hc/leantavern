//! Turns a character, persona, lore and chat history into chat completion messages:
//! the enabled prompts in the user's order,
//! each its own message, with the chat history where `chatHistory` stands and the at-depth
//! insertions (lore, persona, Character's Note) inside it.

use crate::api::{ChatMessage, Role};
use crate::error::{Error, Result};
use crate::ext::Prompted;
use crate::model::{Character, Message, Persona, PersonaPosition};
use crate::world::Activated;

pub(crate) const DEFAULT_MAIN_PROMPT: &str =
    "You are {{char}} in a fictional roleplay with {{user}}. Write {{char}}'s next message.";
pub(crate) const DEFAULT_ENHANCE_PROMPT: &str = "Use what you know about {{char}} to flesh out their lore and personality, but never contradict the character sheet.";
pub(crate) const DEFAULT_CONTINUE_NUDGE: &str =
    "[Pick up your last message where it stopped. Don't repeat what's already there.]";
/// Where the chat goes in the order.
pub(crate) const CHAT_HISTORY: &str = "chatHistory";
/// The default order, and whether each prompt starts enabled.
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
    pub(crate) lore: &'a Activated,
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
    pub(crate) extensions: &'a Prompted,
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

/// Tokens in `text`, estimated as current tokenizers would count them ([`crate::tokens`]).
pub(crate) fn count_tokens(text: &str) -> usize {
    crate::tokens::count(text)
}

/// The prompts around the chat history, before any chat message is placed.
struct Frame {
    before: Vec<ChatMessage>,
    after: Vec<ChatMessage>,
    start: Vec<ChatMessage>,
    nudge: Vec<ChatMessage>,
    at_depth: Vec<(usize, ChatMessage)>,
    with_history: bool,
    /// Tokens all of them take.
    tokens: usize,
}

fn frame(input: &Input<'_>, fill: &impl Fn(&str) -> String) -> Frame {
    let mut before = Vec::new();
    let mut after = Vec::new();
    let mut with_history = false;
    for id in input.order {
        if id == CHAT_HISTORY {
            with_history = true;
            continue;
        }
        let side = if with_history {
            &mut after
        } else {
            &mut before
        };
        let main = id == "main";
        if main {
            side.extend_from_slice(&input.extensions.before_main);
        }
        if let Some((role, text)) = piece(input, id) {
            side.push(ChatMessage {
                role,
                content: fill(&text),
            });
        }
        if main {
            side.extend_from_slice(&input.extensions.after_main);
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
        start.extend(filled(Role::System, &input.formats.new_chat, fill));
        at_depth = depth_insertions(input, fill);
        if input.continue_last && !input.continue_prefill {
            nudge.extend(nonempty(Role::System, &input.formats.continue_nudge));
        }
    }
    let tokens = before
        .iter()
        .chain(&after)
        .chain(&start)
        .chain(&nudge)
        .chain(at_depth.iter().map(|(_, m)| m))
        .map(|m| count_tokens(&m.content))
        .sum();
    Frame {
        before,
        after,
        start,
        nudge,
        at_depth,
        with_history,
        tokens,
    }
}

fn filler<'a>(input: &'a Input<'_>) -> impl Fn(&str) -> String + 'a {
    |text: &str| {
        outlets(
            &macros(text, &input.character.name, &input.persona.name)
                .replace("{{summary}}", &input.extensions.summary),
            &input.lore.outlets,
        )
    }
}

/// Tokens the prompts take without the chat history.
pub(crate) fn prompt_tokens(input: &Input<'_>) -> usize {
    frame(input, &filler(input)).tokens
}

/// The prompts, and the chat history that fits with them, its at-depth insertions in place.
struct Parts {
    before: Vec<ChatMessage>,
    /// The new chat marker, the history and the continue nudge: what `chatHistory` stands for.
    history: Vec<ChatMessage>,
    after: Vec<ChatMessage>,
}

/// # Errors
///
/// When the chat has messages but not even the newest fits in what the context size leaves after
/// the prompts and the reply: sending the prompts alone would answer nothing.
fn parts(input: &Input<'_>) -> Result<Parts> {
    let fill = filler(input);
    let Frame {
        before,
        after,
        start,
        nudge,
        mut at_depth,
        with_history,
        tokens: fixed,
    } = frame(input, &fill);
    let budget = input
        .context_tokens
        .saturating_sub(input.reply_tokens)
        .saturating_sub(fixed);
    let mut history = if with_history {
        history(input, budget, &fill)
    } else {
        Vec::new()
    };
    if with_history && history.is_empty() && input.history.iter().any(|m| !m.is_system) {
        return Err(Error::Invalid(format!(
            "the chat doesn't fit: the prompts take {fixed} tokens and the reply {} of the {}-token \
             context size. Raise the context size in AI Response Configuration (0: unlimited), or \
             lower the max response",
            input.reply_tokens, input.context_tokens
        )));
    }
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
    let mut all = start;
    all.extend(history);
    all.extend(nudge);
    Ok(Parts {
        before,
        history: all,
        after,
    })
}

/// # Errors
///
/// See [`parts`].
pub(crate) fn build(input: &Input<'_>) -> Result<Vec<ChatMessage>> {
    let Parts {
        mut before,
        history,
        after,
    } = parts(input)?;
    before.extend(history);
    before.extend(after);
    Ok(before)
}

/// Tokens by prompt, as the prompt manager lists them: each of `ids` on its own (enabled or not),
/// and `chatHistory` for the chat with what goes in it. `total` is the request as it would go out.
#[derive(Debug, serde::Serialize)]
pub(crate) struct Breakdown {
    pub(crate) prompts: std::collections::BTreeMap<String, usize>,
    pub(crate) total: usize,
}

/// # Errors
///
/// See [`parts`].
pub(crate) fn breakdown(input: &Input<'_>, ids: &[String]) -> Result<Breakdown> {
    let fill = filler(input);
    let parts = parts(input)?;
    let tokens = |messages: &[ChatMessage]| -> usize {
        messages.iter().map(|m| count_tokens(&m.content)).sum()
    };
    let mut prompts: std::collections::BTreeMap<String, usize> = ids
        .iter()
        .filter(|id| *id != CHAT_HISTORY)
        .filter_map(|id| Some((id.clone(), count_tokens(&fill(&piece(input, id)?.1)))))
        .collect();
    prompts.insert(CHAT_HISTORY.into(), tokens(&parts.history));
    Ok(Breakdown {
        prompts,
        total: tokens(&parts.before)
            .saturating_add(tokens(&parts.history))
            .saturating_add(tokens(&parts.after)),
    })
}

/// One prompt of the order, unfilled; `None` when it has nothing to say.
fn piece(input: &Input<'_>, id: &str) -> Option<(Role, String)> {
    let ch = input.character;
    let f = &input.formats;
    let lore =
        |text: &str| nonempty_text(text).map(|t| (Role::System, f.world_info.replace("{0}", t)));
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
        "worldInfoBefore" => lore(&input.lore.before),
        "worldInfoAfter" => lore(&input.lore.after),
        "charDescription" => nonempty_text(&ch.description).map(|d| (Role::System, d.to_owned())),
        "charPersonality" => format(&f.personality, "{{personality}}", &ch.personality),
        "scenario" => format(&f.scenario, "{{scenario}}", &ch.scenario),
        "personaDescription" => (input.persona.position == PersonaPosition::Prompt)
            .then(|| nonempty_text(&input.persona.description))
            .flatten()
            .map(|d| (Role::System, d.to_owned())),
        "dialogueExamples" => {
            let blocks: Vec<String> = input
                .lore
                .examples_before
                .iter()
                .chain([&ch.mes_example])
                .chain(&input.lore.examples_after)
                .flat_map(|e| example_blocks(e))
                .collect();
            nonempty_text(&blocks.concat())
                .map(|e| (Role::System, e.replace("<START>", &f.new_example_chat)))
        }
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
    fill: &impl Fn(&str) -> String,
) -> Vec<(usize, ChatMessage)> {
    let p = input.persona;
    let note = &input.character.depth_prompt;
    let mut out: Vec<(usize, ChatMessage)> = input
        .lore
        .depth
        .iter()
        .filter_map(|(depth, role, text)| filled(*role, text, fill).map(|m| (*depth, m)))
        .collect();
    if p.position == PersonaPosition::AtDepth {
        out.extend(filled(p.role, &p.description, fill).map(|m| (p.depth, m)));
    }
    out.extend(filled(note.role, &note.prompt, fill).map(|m| (note.depth, m)));
    out.extend(input.extensions.inserts.iter().cloned());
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
    for m in input.history.iter().rev().filter(|m| !m.is_system) {
        let named = match input.names {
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
            role: if m.is_user {
                Role::User
            } else {
                Role::Assistant
            },
            content,
        });
    }
    history.reverse();
    history
}

/// Example dialogue split into `<START>` blocks.
fn example_blocks(text: &str) -> Vec<String> {
    let text = text.trim();
    if text.is_empty() || text == "<START>" {
        return Vec::new();
    }
    let text = if text.starts_with("<START>") {
        text.to_owned()
    } else {
        format!("<START>\n{text}")
    };
    text.split("<START>")
        .skip(1)
        .map(|block| format!("<START>\n{}\n", block.trim()))
        .collect()
}

/// `{{outlet::name}}`: the World Info entries sent to that outlet, or nothing.
fn outlets(text: &str, outlets: &[(String, String)]) -> String {
    const OPEN: &str = "{{outlet::";
    // ASCII lowercasing keeps byte offsets, so positions found in `lower` hold in `text`.
    let lower = text.to_ascii_lowercase();
    let mut out = String::with_capacity(text.len());
    let mut done = 0;
    while let Some(at) = lower
        .get(done..)
        .and_then(|l| l.find(OPEN))
        .and_then(|at| at.checked_add(done))
    {
        let Some((name, after)) = text
            .get(at.saturating_add(OPEN.len())..)
            .and_then(|t| t.split_once("}}"))
        else {
            break;
        };
        out.push_str(text.get(done..at).unwrap_or_default());
        if let Some((_, value)) = outlets.iter().find(|(n, _)| n == name.trim()) {
            out.push_str(value);
        }
        done = text.len().saturating_sub(after.len());
    }
    out.push_str(text.get(done..).unwrap_or_default());
    out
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
        let trimmed = name.trim();
        if trimmed.eq_ignore_ascii_case("char") {
            out.push_str(char_name);
        } else if trimmed.eq_ignore_ascii_case("user") {
            out.push_str(user);
        } else {
            out.push_str("{{");
            out.push_str(name);
            out.push_str("}}");
        }
        rest = tail;
    }
    out.push_str(rest);
    if out.contains("<BOT>") {
        out = out.replace("<BOT>", char_name);
    }
    if out.contains("<USER>") {
        out = out.replace("<USER>", user);
    }
    out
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

    fn build_tokens(messages: &[ChatMessage]) -> usize {
        messages.iter().map(|m| count_tokens(&m.content)).sum()
    }

    #[test]
    fn lore_goes_in_place_and_history_skips_hidden_and_fits_the_budget() {
        let mut rng = rand::rng();
        let key = word(&mut rng);
        let character = Character {
            name: word(&mut rng),
            description: "{{char}} meets {{User}}.".into(),
            ..Default::default()
        };
        let lore = Activated {
            before: format!("{{{{outlet::{key}}}}} keyed"),
            depth: vec![(1, Role::System, "deep".into())],
            outlets: vec![(key.clone(), "via outlet".into())],
            ..Default::default()
        };
        let filler: String = (0..400).map(|_| 'x').collect();
        let mut history: Vec<Message> = (0..50).map(|_| say(filler.clone())).collect();
        let hidden = format!("{} {}", word(&mut rng), word(&mut rng));
        history.push(Message {
            is_system: true,
            ..say(hidden.clone())
        });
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
            extensions: &Prompted::default(),
        };
        let out = build(&input).unwrap();

        let system = &out.first().unwrap().content;
        assert!(system.contains(&format!("{} meets Ann.", character.name)));
        assert!(system.contains("via outlet keyed"));
        let total: usize = out.iter().map(|m| count_tokens(&m.content)).sum();
        assert!(total <= 800, "{total}");
        assert!(out.len() < 52);
        assert_eq!(out.iter().rev().nth(1).unwrap().content, "deep");
        assert!(out.last().unwrap().content.contains(&key));
        assert!(out.iter().all(|m| !m.content.contains(&hidden)));

        let tokens = build_tokens(&out);
        let by_prompt = breakdown(&input, &order).unwrap();
        assert_eq!(by_prompt.total, tokens);
        assert_eq!(
            by_prompt.prompts.get("charDescription"),
            Some(&count_tokens(&format!("{} meets Ann.", character.name)))
        );

        let crowded = Input {
            reply_tokens: input.context_tokens,
            ..input
        };
        assert!(build(&crowded).is_err());

        // What the context size check counts is what goes out besides the chat.
        let alone = Input {
            history: &[],
            ..crowded
        };
        assert_eq!(prompt_tokens(&alone), build_tokens(&build(&alone).unwrap()));
    }
}
