//! Data shared with the app as JSON. Field names follow `SillyTavern`'s (and the V2 character card's
//! and lorebook's), so cards, chats and worlds import without renaming.

use crate::api::Role;
use serde::{Deserialize, Serialize};

/// A character card (V2 `data` fields). The avatar image lives in the store, not here.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Character {
    pub(crate) id: i64,
    pub(crate) name: String,
    pub(crate) description: String,
    pub(crate) personality: String,
    pub(crate) scenario: String,
    pub(crate) first_mes: String,
    pub(crate) mes_example: String,
    pub(crate) creator_notes: String,
    pub(crate) system_prompt: String,
    pub(crate) post_history_instructions: String,
    pub(crate) alternate_greetings: Vec<String>,
    pub(crate) tags: Vec<String>,
    pub(crate) creator: String,
    #[serde(rename = "character_version")]
    pub(crate) version: String,
    pub(crate) talkativeness: f32,
    pub(crate) fav: bool,
    /// The linked lorebook ("Link to World Info"), 0 for none.
    pub(crate) world: i64,
    /// The Character's Note.
    pub(crate) depth_prompt: DepthPrompt,
}

/// Text inserted into the chat `depth` messages from its end (`extensions.depth_prompt` in cards).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct DepthPrompt {
    pub(crate) prompt: String,
    pub(crate) depth: usize,
    pub(crate) role: Role,
}

impl Default for DepthPrompt {
    fn default() -> Self {
        Self {
            prompt: String::new(),
            depth: 4,
            role: Role::System,
        }
    }
}

/// What the character list shows: loaded for every character, so it stays small.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub(crate) struct CharacterSummary {
    pub(crate) id: i64,
    pub(crate) name: String,
    pub(crate) fav: bool,
    pub(crate) character_version: String,
    pub(crate) excerpt: String,
    pub(crate) tags: Vec<String>,
    /// How many chats it has.
    pub(crate) chats: i64,
    /// When it was last chatted with, relative to the others (higher: more recent; 0: never).
    pub(crate) recent: i64,
    /// The card's size in bytes, for sorting by tokens as `SillyTavern` does.
    pub(crate) size: i64,
}

/// A chat as the chat list shows it. No dates are kept: chats are ordered by when they were last
/// used relative to each other, and numbered in the order they were started.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Chat {
    pub(crate) id: i64,
    pub(crate) character_id: i64,
    pub(crate) name: String,
    /// 1 for the character's first chat, 2 for the next, ...
    pub(crate) number: i64,
    pub(crate) messages: i64,
    pub(crate) last: String,
}

/// One chat message, without a timestamp. Regenerations are kept as `swipes`; `swipe_id` is the
/// one shown.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Message {
    pub(crate) id: i64,
    pub(crate) chat_id: i64,
    pub(crate) name: String,
    pub(crate) is_user: bool,
    pub(crate) is_system: bool,
    pub(crate) swipes: Vec<String>,
    pub(crate) swipe_id: usize,
}

impl Message {
    pub(crate) fn text(&self) -> &str {
        self.swipes.get(self.swipe_id).map_or("", String::as_str)
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Persona {
    pub(crate) id: i64,
    pub(crate) name: String,
    /// Shown next to the name, never sent.
    pub(crate) title: String,
    pub(crate) description: String,
    pub(crate) position: PersonaPosition,
    /// For [`PersonaPosition::AtDepth`].
    pub(crate) depth: usize,
    pub(crate) role: Role,
    /// The persona's lorebook, 0 for none.
    pub(crate) lorebook: i64,
    /// Characters this persona is locked to: opening their chats selects it.
    pub(crate) characters: Vec<i64>,
}

impl Default for Persona {
    fn default() -> Self {
        Self {
            id: 0,
            name: String::new(),
            title: String::new(),
            description: String::new(),
            position: PersonaPosition::Prompt,
            depth: 2,
            role: Role::System,
            lorebook: 0,
            characters: Vec::new(),
        }
    }
}

/// Where the persona description goes.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum PersonaPosition {
    None,
    /// At the prompt manager's "Persona Description".
    #[default]
    Prompt,
    /// Into the chat history, `depth` messages from the end.
    AtDepth,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Lorebook {
    pub(crate) id: i64,
    pub(crate) name: String,
    pub(crate) entries: i64,
}

/// Where an activated entry goes in the prompt.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Position {
    #[default]
    BeforeChar,
    AfterChar,
    /// Into the chat history, `depth` messages from the end.
    AtDepth,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct LoreEntry {
    pub(crate) id: i64,
    pub(crate) book_id: i64,
    /// The entry's title ("memo" in `SillyTavern`'s editor).
    pub(crate) comment: String,
    pub(crate) keys: Vec<String>,
    /// When non-empty, at least one of these must match too ("selective").
    pub(crate) secondary_keys: Vec<String>,
    pub(crate) content: String,
    /// Always inserted, keys or not.
    pub(crate) constant: bool,
    pub(crate) enabled: bool,
    /// Higher goes later in its position, and survives the budget first.
    pub(crate) order: i64,
    pub(crate) position: Position,
    pub(crate) depth: usize,
}

impl Default for LoreEntry {
    fn default() -> Self {
        Self {
            id: 0,
            book_id: 0,
            comment: String::new(),
            keys: Vec::new(),
            secondary_keys: Vec::new(),
            content: String::new(),
            constant: false,
            enabled: true,
            order: 100,
            position: Position::BeforeChar,
            depth: 4,
        }
    }
}
