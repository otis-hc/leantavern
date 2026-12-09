//! Data shared with the app as JSON. Field names follow the V2 character card's and lorebook's
//! portable formats, so cards, chats and worlds import without renaming.

use crate::api::Role;
use crate::ext;
use serde::{Deserialize, Serialize};

/// Ids are left out of the JSON while unset: the store keeps them in its keys instead.
fn is_default<T: Default + PartialEq>(value: &T) -> bool {
    *value == T::default()
}

/// A character card (V2 `data` fields). The avatar image lives in the store, not here.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Character {
    #[serde(skip_serializing_if = "is_default")]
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
    /// The card's stored (packed) size in bytes, for sorting by tokens.
    pub(crate) size: i64,
}

/// What's kept with a generated image. No date: images are ordered by id.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct ImageInfo {
    pub(crate) prompt: String,
    /// The prompt as the server rewrote it, when it did.
    pub(crate) revised_prompt: String,
    pub(crate) model: String,
    /// The size asked for (`1024x1024`, `auto`, ...); `width` and `height` are what came.
    pub(crate) size: String,
    pub(crate) width: u32,
    pub(crate) height: u32,
}

/// A gallery row: the image's details without its bytes.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub(crate) struct ImageEntry {
    pub(crate) id: i64,
    pub(crate) fav: bool,
    #[serde(flatten)]
    pub(crate) info: ImageInfo,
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
    /// Stored (packed) bytes of its messages.
    pub(crate) size: i64,
    pub(crate) last: String,
}

/// One chat message, without a timestamp. Regenerations are kept as `swipes`; `swipe_id` is the
/// one shown. `reasoning` is each swipe's reasoning and `thought_ms` how long it took, by the same
/// index (missing: none or unknown). A duration, never a clock time.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Message {
    #[serde(skip_serializing_if = "is_default")]
    pub(crate) id: i64,
    #[serde(skip_serializing_if = "is_default")]
    pub(crate) chat_id: i64,
    pub(crate) name: String,
    pub(crate) is_user: bool,
    pub(crate) is_system: bool,
    pub(crate) swipes: Vec<String>,
    pub(crate) swipe_id: usize,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub(crate) reasoning: Vec<String>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub(crate) thought_ms: Vec<u64>,
    /// What the extensions keep on each swipe, by the same index.
    #[serde(
        skip_serializing_if = "ext::no_marks",
        deserialize_with = "ext::read_marks"
    )]
    pub(crate) marks: Vec<ext::Mark>,
}

impl Message {
    pub(crate) fn text(&self) -> &str {
        self.swipes.get(self.swipe_id).map_or("", String::as_str)
    }

    /// The shown swipe's mark, if it has one.
    pub(crate) fn mark(&self) -> Option<&ext::Mark> {
        self.marks.get(self.swipe_id)
    }

    /// The mark of swipe `index`, made when it has none; `None` for a swipe it doesn't have.
    pub(crate) fn mark_mut(&mut self, index: usize) -> Option<&mut ext::Mark> {
        if index >= self.swipes.len() {
            return None;
        }
        if self.marks.len() <= index {
            self.marks
                .resize(index.saturating_add(1), ext::Mark::default());
        }
        self.marks.get_mut(index)
    }

    pub(crate) fn push_swipe(&mut self, text: String) {
        self.swipes.push(text);
        self.swipe_id = self.swipes.len().saturating_sub(1);
    }

    /// Drops one swipe with its reasoning, keeping the shown one where it can; the next takes a
    /// dropped shown swipe's place. `false` (nothing changed) for the only swipe or a missing one.
    pub(crate) fn remove_swipe(&mut self, index: usize) -> bool {
        if self.swipes.len() < 2 || index >= self.swipes.len() {
            return false;
        }
        self.swipes.remove(index);
        if index < self.reasoning.len() {
            self.reasoning.remove(index);
        }
        if index < self.thought_ms.len() {
            self.thought_ms.remove(index);
        }
        if index < self.marks.len() {
            self.marks.remove(index);
        }
        if self.swipe_id > index {
            self.swipe_id = self.swipe_id.saturating_sub(1);
        }
        self.swipe_id = self.swipe_id.min(self.swipes.len().saturating_sub(1));
        true
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Persona {
    #[serde(skip_serializing_if = "is_default")]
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
    BeforeExamples,
    AfterExamples,
    /// Around the Author's Note, which sits 4 messages deep by default.
    BeforeAuthorsNote,
    AfterAuthorsNote,
    /// Into the chat history, `depth` messages from the end, as `role`.
    AtDepth,
    /// Only where a prompt says `{{outlet::name}}`.
    Outlet,
}

/// How the optional filter keys combine with the primary match.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Logic {
    #[default]
    AndAny,
    AndAll,
    NotAll,
    NotAny,
}

/// Which characters (by name) or tags an entry is limited to, or kept from.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct CharacterFilter {
    pub(crate) names: Vec<String>,
    pub(crate) tags: Vec<String>,
    pub(crate) is_exclude: bool,
}

/// Inclusion groups: of the entries sharing a group name, one activates.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Group {
    /// Group names, comma separated.
    pub(crate) names: String,
    /// "Prioritize": wins its group (the highest `order` among prioritized ones).
    pub(crate) prioritize: bool,
    /// Relative chance to win its group.
    pub(crate) weight: u32,
    /// Only the entries matching the most keys compete.
    pub(crate) scoring: Option<bool>,
}

impl Default for Group {
    fn default() -> Self {
        Self {
            names: String::new(),
            prioritize: false,
            weight: 100,
            scoring: None,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct Recursion {
    /// "Non-recursable": not activated by other entries' content.
    pub(crate) exclude: bool,
    /// Its content doesn't activate other entries.
    pub(crate) prevent: bool,
    /// Only activated by recursion, at this level or later; 0: off.
    pub(crate) delay_until: u32,
}

/// Text outside the chat an entry's keys are also looked for in.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Source {
    PersonaDescription,
    CharacterDescription,
    CharacterPersonality,
    CharacterDepthPrompt,
    Scenario,
    CreatorNotes,
}

/// A World Info entry. `None` overrides fall back to the global setting.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub(crate) struct LoreEntry {
    #[serde(skip_serializing_if = "is_default")]
    pub(crate) id: i64,
    #[serde(skip_serializing_if = "is_default")]
    pub(crate) book_id: i64,
    /// The entry's title ("memo" in the editor).
    pub(crate) comment: String,
    pub(crate) keys: Vec<String>,
    /// The optional filter, combined by `logic`; ignored when empty.
    pub(crate) secondary_keys: Vec<String>,
    pub(crate) logic: Logic,
    pub(crate) content: String,
    /// Always inserted, keys or not.
    pub(crate) constant: bool,
    pub(crate) enabled: bool,
    /// Higher goes later in its position, and survives the budget first.
    pub(crate) order: i64,
    pub(crate) position: Position,
    pub(crate) depth: usize,
    pub(crate) role: Role,
    pub(crate) outlet_name: String,
    /// Chance to be inserted once triggered, in percent.
    pub(crate) probability: u8,
    pub(crate) scan_depth: Option<usize>,
    pub(crate) case_sensitive: Option<bool>,
    pub(crate) match_whole_words: Option<bool>,
    pub(crate) group: Group,
    /// Messages it stays active / can't activate again / can't activate before; 0: off.
    pub(crate) sticky: u32,
    pub(crate) cooldown: u32,
    pub(crate) delay: u32,
    pub(crate) recursion: Recursion,
    pub(crate) ignore_budget: bool,
    /// Scanned along with the chat ("Additional Matching Sources").
    pub(crate) match_sources: Vec<Source>,
    pub(crate) character_filter: CharacterFilter,
    /// Generation types it activates on ("normal", "continue", "swipe"); empty: all.
    pub(crate) triggers: Vec<String>,
    /// Position in the editor's "Custom" sort.
    pub(crate) display_index: i64,
}

impl Default for LoreEntry {
    fn default() -> Self {
        Self {
            id: 0,
            book_id: 0,
            comment: String::new(),
            keys: Vec::new(),
            secondary_keys: Vec::new(),
            logic: Logic::AndAny,
            content: String::new(),
            constant: false,
            enabled: true,
            order: 100,
            position: Position::BeforeChar,
            depth: 4,
            role: Role::System,
            outlet_name: String::new(),
            probability: 100,
            scan_depth: None,
            case_sensitive: None,
            match_whole_words: None,
            group: Group::default(),
            sticky: 0,
            cooldown: 0,
            delay: 0,
            recursion: Recursion::default(),
            ignore_budget: false,
            match_sources: Vec::new(),
            character_filter: CharacterFilter::default(),
            triggers: Vec::new(),
            display_index: 0,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;

    #[test]
    fn a_new_swipe_is_always_selected() {
        let mut rng = rand::rng();
        let existing = rng.random_range(0..20);
        let mut message = Message {
            swipes: (0..existing).map(|n| n.to_string()).collect(),
            swipe_id: rng.random_range(20_usize..100),
            ..Default::default()
        };
        let added = rng.random::<u64>().to_string();

        message.push_swipe(added.clone());

        assert_eq!(message.text(), added);
        assert_eq!(message.swipe_id, existing);
    }
}
