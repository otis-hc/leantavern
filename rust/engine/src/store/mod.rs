//! Everything the app keeps, in one tachyon-db file encrypted by glomar. Records are JSON, each
//! stored as one zstd frame ([`pack`]), next to small plain rows for what they're listed, sorted
//! or joined by. Secrets stay as they are: compressed next to text an attacker chose, their size
//! would tell about them. No clock time is stored anywhere: recency is a counter (`ChatRow::used`).

use crate::error::{Error, Result};
use crate::ext;
use crate::model::{
    Character, CharacterSummary, Chat, ImageEntry, ImageInfo, LoreEntry, Lorebook, Message, Persona,
};
use crate::picture::Clean;
use crate::world::Timed;
use ruzstd::decoding::StreamingDecoder;
use ruzstd::encoding::{CompressionLevel, compress_to_vec};
use serde::Serialize;
use serde::de::DeserializeOwned;
use std::cell::{Cell, RefCell};
use std::cmp::Reverse;
use std::collections::{BTreeSet, HashMap, HashSet};
use std::io::Read;
use std::ops::{Bound, RangeInclusive};
use std::path::Path;
use tachyon_db::{
    Db, Encryption, EncryptionKey, Options, Provider, TableDef, TableMut, Value, WriteTxn, record,
};
use zeroize::Zeroizing;

/// Length of the database key: 256 bits, used raw by tachyon-db.
pub const KEY_BYTES: usize = 32;

const EXCERPT_CHARS: usize = 120;
const SCHEMA_VERSION: u64 = 1;
/// The most a record may hold, packed or not: past any reply or card, short of exhausting memory.
const MAX_RECORD: u64 = 256 << 20;

record! {
    struct CharacterRow => CharacterRowRef {
        name: String,
        fav: bool,
        version: String,
        excerpt: String,
        tags: Vec<String>,
    }
}

record! {
    #[derive(Default)]
    struct ChatRow => ChatRowRef {
        character_id: i64,
        name: String,
        used: i64,
        /// Locked persona, 0 for none.
        persona: i64,
        /// `Timed` as JSON.
        timed: String,
        pristine: bool,
        /// The chat this one was branched from, 0 for none.
        parent: i64,
    }
}

record! {
    struct ImageRow => ImageRowRef {
        fav: bool,
        /// Packed `ImageInfo`.
        info: Vec<u8>,
    }
}

const META: TableDef<str, u64> = TableDef::new("meta");
const SETTINGS: TableDef<str, [u8]> = TableDef::new("settings");
const SECRETS: TableDef<str, str> = TableDef::new("secrets");
const CHARACTERS: TableDef<i64, CharacterRow> = TableDef::new("characters");
const CHARACTER_DATA: TableDef<i64, [u8]> = TableDef::new("character_data");
const CHARACTER_AVATARS: TableDef<i64, [u8]> = TableDef::new("character_avatars");
const CHARACTER_THUMBS: TableDef<i64, [u8]> = TableDef::new("character_thumbs");
const CHATS: TableDef<i64, ChatRow> = TableDef::new("chats");
const PERSONAS: TableDef<i64, [u8]> = TableDef::new("personas");
const PERSONA_AVATARS: TableDef<i64, [u8]> = TableDef::new("persona_avatars");
const PERSONA_THUMBS: TableDef<i64, [u8]> = TableDef::new("persona_thumbs");
const LOREBOOKS: TableDef<i64, str> = TableDef::new("lorebooks");
const IMAGES: TableDef<i64, ImageRow> = TableDef::new("images");
const IMAGE_FILES: TableDef<i64, [u8]> = TableDef::new("image_files");
const IMAGE_THUMBS: TableDef<i64, [u8]> = TableDef::new("image_thumbs");
/// Chat id -> the built-in extensions' state for it (packed [`ext::State`]).
const CHAT_EXTENSIONS: TableDef<i64, [u8]> = TableDef::new("chat_extensions");

/// Records kept by their parent, so a parent's records are one range: `(parent, id) -> packed
/// record`, and `id -> parent` to find one by id alone.
#[derive(Clone, Copy)]
struct Children {
    items: TableDef<(i64, i64), [u8]>,
    parents: TableDef<i64, i64>,
}

const MESSAGES: Children = Children {
    items: TableDef::new("messages"),
    parents: TableDef::new("message_chats"),
};
const ENTRIES: Children = Children {
    items: TableDef::new("lore_entries"),
    parents: TableDef::new("lore_entry_books"),
};

/// Whose avatar.
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Deserialize)]
#[serde(rename_all = "lowercase")]
pub(crate) enum Owner {
    Character,
    Persona,
}

impl Owner {
    const fn name(self) -> &'static str {
        match self {
            Self::Character => "character",
            Self::Persona => "persona",
        }
    }

    /// The full-size avatars and their thumbnails.
    const fn tables(self) -> (TableDef<i64, [u8]>, TableDef<i64, [u8]>) {
        match self {
            Self::Character => (CHARACTER_AVATARS, CHARACTER_THUMBS),
            Self::Persona => (PERSONA_AVATARS, PERSONA_THUMBS),
        }
    }

    /// The app's key for the avatar, which its image view loads by.
    pub(crate) fn key(self, id: i64) -> String {
        format!("db:{}:{id}", self.name())
    }
}

/// The transaction [`Store::atomic`] keeps open for every call inside it.
struct Open {
    tx: WriteTxn,
    /// A change inside failed: the whole transaction is dropped, even if the error was caught.
    failed: Cell<bool>,
}

pub(crate) struct Store {
    open: RefCell<Option<Open>>,
    db: Db,
}

impl Store {
    /// Opens (or creates) the database at `path`, encrypted with the raw 256-bit `key`.
    pub(crate) fn open(path: &Path, key: &[u8; KEY_BYTES]) -> Result<Self> {
        let options = Options {
            encryption: Some(Encryption::new(EncryptionKey::new(*key), Provider::Glomar)),
            ..Options::default()
        };
        let store = Self {
            open: RefCell::new(None),
            db: Db::open(path, options)?,
        };
        store.write(|tx| {
            let mut meta = tx.open(META)?;
            match meta.get("version")? {
                None => {
                    meta.insert("version", SCHEMA_VERSION)?;
                }
                Some(v) if v > SCHEMA_VERSION => {
                    return Err(Error::Invalid(format!(
                        "database version {v} is newer than supported version {SCHEMA_VERSION}"
                    )));
                }
                Some(v) if v < SCHEMA_VERSION => {
                    return Err(Error::Invalid(format!(
                        "database version {v} is older than supported version {SCHEMA_VERSION}"
                    )));
                }
                Some(_) => {}
            }
            Ok(())
        })?;
        Ok(store)
    }

    /// Runs `f` all or nothing. Calls nest by joining the outer transaction: any step that fails
    /// fails all of it, even if the caller went on.
    pub(crate) fn atomic<T>(&self, f: impl FnOnce() -> Result<T>) -> Result<T> {
        if let Some(open) = self.open.borrow().as_ref() {
            let result = f();
            if result.is_err() {
                open.failed.set(true);
            }
            return result;
        }
        let tx = self.db.begin_write()?;
        *self.open.borrow_mut() = Some(Open {
            tx,
            failed: Cell::new(false),
        });
        let result = f();
        let open = self
            .open
            .borrow_mut()
            .take()
            .ok_or_else(|| Error::Invalid("the transaction went missing".into()))?;
        let value = result?;
        if open.failed.get() {
            return Err(Error::Invalid(
                "a step of the change failed: nothing was saved".into(),
            ));
        }
        open.tx.commit()?;
        Ok(value)
    }

    /// Runs `f` on [`Self::atomic`]'s transaction, or commits it on its own.
    fn write<T>(&self, f: impl FnOnce(&WriteTxn) -> Result<T>) -> Result<T> {
        if let Some(open) = self.open.borrow().as_ref() {
            let result = f(&open.tx);
            if result.is_err() {
                open.failed.set(true);
            }
            return result;
        }
        let tx = self.db.begin_write()?;
        let value = f(&tx)?;
        tx.commit()?;
        Ok(value)
    }

    /// Runs `f` where it sees [`Self::atomic`]'s uncommitted changes, and changes nothing.
    fn read<T>(&self, f: impl FnOnce(&WriteTxn) -> Result<T>) -> Result<T> {
        if let Some(open) = self.open.borrow().as_ref() {
            return f(&open.tx);
        }
        f(&self.db.begin_write()?)
    }

    // --- Settings and secrets ---

    pub(crate) fn setting(&self, key: &str) -> Result<Option<serde_json::Value>> {
        self.read(|tx| match tx.open(SETTINGS)?.get_ref(key)? {
            Some(raw) => Ok(Some(serde_json::from_str(&unpack(raw.value()?)?)?)),
            None => Ok(None),
        })
    }

    pub(crate) fn set_setting(&self, key: &str, value: &serde_json::Value) -> Result<()> {
        let data = pack(&Zeroizing::new(value.to_string()))?;
        self.write(|tx| {
            tx.open(SETTINGS)?.insert(key, data.as_slice())?;
            Ok(())
        })
    }

    pub(crate) fn secret(&self, key: &str) -> Result<Option<Zeroizing<String>>> {
        self.read(|tx| Ok(tx.open(SECRETS)?.get(key)?.map(Zeroizing::new)))
    }

    /// An empty `value` removes the secret.
    pub(crate) fn set_secret(&self, key: &str, value: &str) -> Result<()> {
        self.write(|tx| {
            let mut secrets = tx.open(SECRETS)?;
            if value.is_empty() {
                secrets.remove(key)?;
            } else {
                secrets.insert(key, value)?;
            }
            Ok(())
        })
    }

    // --- Characters ---

    pub(crate) fn characters(&self) -> Result<Vec<CharacterSummary>> {
        self.read(|tx| {
            let mut stats: HashMap<i64, (i64, i64)> = HashMap::new();
            for entry in &tx.open(CHATS)? {
                let (_, chat) = entry?;
                let (count, recent) = stats.entry(chat.character_id).or_default();
                *count = count.saturating_add(1);
                *recent = (*recent).max(chat.used);
            }
            let data = tx.open(CHARACTER_DATA)?;
            let mut list = Vec::new();
            for entry in &tx.open(CHARACTERS)? {
                let (id, row) = entry?;
                let (chats, recent) = stats.get(&id).copied().unwrap_or_default();
                list.push(CharacterSummary {
                    id,
                    name: row.name,
                    fav: row.fav,
                    character_version: row.version,
                    excerpt: row.excerpt,
                    tags: row.tags,
                    chats,
                    recent,
                    size: size(data.get_ref(id)?.map_or(0, |r| r.value_len())),
                });
            }
            list.sort_by_cached_key(|c| c.name.to_ascii_lowercase());
            Ok(list)
        })
    }

    pub(crate) fn character(&self, id: i64) -> Result<Character> {
        self.read(|tx| record(&tx.open(CHARACTER_DATA)?, id))?
            .ok_or_else(|| Error::Invalid(format!("no character {id}")))
    }

    /// Inserts when `id` is 0, otherwise replaces; returns the id.
    pub(crate) fn save_character(&self, c: &Character) -> Result<i64> {
        let row = CharacterRow {
            name: c.name.clone(),
            fav: c.fav,
            version: c.version.clone(),
            excerpt: c.creator_notes.chars().take(EXCERPT_CHARS).collect(),
            tags: c.tags.clone(),
        };
        let data = pack_json(c)?;
        self.write(|tx| {
            let mut characters = tx.open(CHARACTERS)?;
            let id = id_for(&characters, c.id)?;
            characters.insert(id, &row)?;
            tx.open(CHARACTER_DATA)?.insert(id, data.as_slice())?;
            Ok(id)
        })
    }

    /// Every tag on any character, sorted, each once.
    pub(crate) fn tags(&self) -> Result<Vec<String>> {
        self.read(|tx| {
            let mut tags = BTreeSet::new();
            for entry in &tx.open(CHARACTERS)? {
                tags.extend(entry?.1.tags);
            }
            Ok(tags.into_iter().collect())
        })
    }

    /// Renames a tag on every character (`to` `None`: takes it off them); returns how many changed.
    pub(crate) fn retag(&self, from: &str, to: Option<&str>) -> Result<usize> {
        let all: Vec<Character> = self.read(|tx| records(&tx.open(CHARACTER_DATA)?))?;
        self.atomic(|| {
            let mut changed = 0_usize;
            for mut c in all {
                if !c.tags.iter().any(|t| t == from) {
                    continue;
                }
                c.tags.retain(|t| t != from);
                if let Some(to) = to
                    && !c.tags.iter().any(|t| t == to)
                {
                    c.tags.push(to.to_owned());
                }
                self.save_character(&c)?;
                changed = changed.saturating_add(1);
            }
            Ok(changed)
        })
    }

    /// Deletes the character with its chats and avatar.
    pub(crate) fn delete_character(&self, id: i64) -> Result<()> {
        self.write(|tx| {
            let chats: Vec<i64> = chat_rows(tx)?
                .into_iter()
                .filter(|(_, row)| row.character_id == id)
                .map(|(chat, _)| chat)
                .collect();
            for chat in chats {
                remove_chat(tx, chat)?;
            }
            tx.open(CHARACTERS)?.remove(id)?;
            tx.open(CHARACTER_DATA)?.remove(id)?;
            remove_avatar(tx, Owner::Character, id)
        })
    }

    // --- Chats and messages ---

    /// The character's chats, most recently used first.
    pub(crate) fn chats(&self, character_id: i64) -> Result<Vec<Chat>> {
        self.read(|tx| chat_list(tx, |_, row| row.character_id == character_id))
    }

    /// The most recently used chats of any character, `max` of them, plus the `pinned` ones.
    pub(crate) fn recent_chats(&self, max: usize, pinned: &[i64]) -> Result<Vec<Chat>> {
        self.read(|tx| {
            let mut rows = chat_rows(tx)?;
            rows.sort_by_key(|(_, row)| Reverse(row.used));
            let keep: HashSet<i64> = rows
                .iter()
                .take(max)
                .map(|(id, _)| *id)
                .chain(pinned.iter().copied())
                .collect();
            chat_list(tx, |id, _| keep.contains(&id))
        })
    }

    pub(crate) fn rename_chat(&self, id: i64, name: &str) -> Result<()> {
        self.update_chat(id, |row| name.clone_into(&mut row.name))
    }

    pub(crate) fn message_count(&self, chat_id: i64) -> Result<usize> {
        self.read(|tx| {
            let messages = tx.open(MESSAGES.items)?;
            let mut count = 0_usize;
            for key in messages.range(of(chat_id)).keys() {
                key?;
                count = count.saturating_add(1);
            }
            Ok(count)
        })
    }

    /// The chat's World Info timed effects.
    pub(crate) fn timed(&self, chat_id: i64) -> Result<Timed> {
        Ok(serde_json::from_str(&self.chat_row(chat_id)?.timed).unwrap_or_default())
    }

    pub(crate) fn set_timed(&self, chat_id: i64, timed: &Timed) -> Result<()> {
        let timed = serde_json::to_string(timed)?;
        self.update_chat(chat_id, |row| row.timed = timed)
    }

    /// The extensions' state for the chat; a chat without one starts from the default.
    pub(crate) fn extensions(&self, chat_id: i64) -> Result<ext::State> {
        self.read(|tx| record_or_default(&tx.open(CHAT_EXTENSIONS)?, chat_id))
    }

    pub(crate) fn set_extensions(&self, chat_id: i64, state: &ext::State) -> Result<()> {
        let data = pack_json(state)?;
        self.write(|tx| {
            if !tx.open(CHATS)?.contains_key(chat_id)? {
                return Err(Error::Invalid(format!("no chat {chat_id}")));
            }
            tx.open(CHAT_EXTENSIONS)?.insert(chat_id, data.as_slice())?;
            Ok(())
        })
    }

    pub(crate) fn latest_chat(&self, character_id: i64) -> Result<Option<i64>> {
        self.read(|tx| {
            Ok(chat_rows(tx)?
                .into_iter()
                .filter(|(_, row)| row.character_id == character_id)
                .max_by_key(|(_, row)| row.used)
                .map(|(id, _)| id))
        })
    }

    pub(crate) fn chat_character(&self, chat_id: i64) -> Result<i64> {
        Ok(self.chat_row(chat_id)?.character_id)
    }

    pub(crate) fn create_chat(&self, character_id: i64, name: &str) -> Result<i64> {
        self.write(|tx| {
            if !tx.open(CHARACTERS)?.contains_key(character_id)? {
                return Err(Error::Invalid(format!("no character {character_id}")));
            }
            let mut chats = tx.open(CHATS)?;
            let id = id_for(&chats, 0)?;
            let row = ChatRow {
                character_id,
                name: name.to_owned(),
                used: next_used(&chats)?,
                timed: "{}".into(),
                ..ChatRow::default()
            };
            chats.insert(id, &row)?;
            Ok(id)
        })
    }

    /// The persona locked to the chat, 0 for none.
    pub(crate) fn chat_persona(&self, chat_id: i64) -> Result<i64> {
        self.read(|tx| Ok(tx.open(CHATS)?.get(chat_id)?.map_or(0, |row| row.persona)))
    }

    pub(crate) fn lock_chat_persona(&self, chat_id: i64, persona: i64) -> Result<()> {
        self.update_chat(chat_id, |row| row.persona = persona)
    }

    /// Names every user message in the chat `name`; returns how many there were.
    pub(crate) fn rename_user_messages(&self, chat_id: i64, name: &str) -> Result<usize> {
        let messages = self.messages(chat_id, usize::MAX, 0)?;
        self.atomic(|| {
            let mut renamed = 0_usize;
            for mut m in messages {
                if m.is_user && m.name != name {
                    name.clone_into(&mut m.name);
                    self.write(|tx| put_message(tx, &m))?;
                    renamed = renamed.saturating_add(1);
                }
            }
            Ok(renamed)
        })
    }

    /// A new chat named `name` for the same character and persona, holding a copy of the messages
    /// up to and including `message_id`, with the chat it came from as its parent; returns its id.
    pub(crate) fn branch_chat(&self, message_id: i64, name: &str) -> Result<i64> {
        let chat_id = self.message(message_id)?.chat_id;
        let source = self.chat_row(chat_id)?;
        self.write(|tx| {
            let mut chats = tx.open(CHATS)?;
            let branch = id_for(&chats, 0)?;
            let row = ChatRow {
                character_id: source.character_id,
                name: name.to_owned(),
                used: next_used(&chats)?,
                persona: source.persona,
                timed: "{}".into(),
                pristine: false,
                parent: chat_id,
            };
            chats.insert(branch, &row)?;
            let copied: Vec<Zeroizing<Vec<u8>>> = tx
                .open(MESSAGES.items)?
                .range((chat_id, i64::MIN)..=(chat_id, message_id))
                .map(|entry| entry.map(|(_, data)| Zeroizing::new(data)))
                .collect::<tachyon_db::Result<_>>()?;
            for data in copied {
                put_child(tx, MESSAGES, branch, 0, &data)?;
            }
            // What the extensions keep on messages came with them; only the chat's own goes over.
            let state: ext::State = record_or_default(&tx.open(CHAT_EXTENSIONS)?, chat_id)?;
            let kept = ext::State {
                summary: state.summary,
                notice: String::new(),
            };
            if kept != ext::State::default() {
                tx.open(CHAT_EXTENSIONS)?
                    .insert(branch, pack_json(&kept)?.as_slice())?;
            }
            Ok(branch)
        })
    }

    /// The chat this one was branched from, while it still exists. Its id can't have gone to
    /// another chat: a branch's id is higher, and ids are only reused from the top.
    pub(crate) fn chat_parent(&self, chat_id: i64) -> Result<Option<i64>> {
        self.read(|tx| {
            let chats = tx.open(CHATS)?;
            let parent = chats.get(chat_id)?.map_or(0, |row| row.parent);
            Ok((parent != 0 && chats.contains_key(parent)?).then_some(parent))
        })
    }

    pub(crate) fn delete_chat(&self, id: i64) -> Result<()> {
        self.write(|tx| remove_chat(tx, id))
    }

    /// Up to `limit` messages before `before` (0: the newest), oldest first.
    pub(crate) fn messages(&self, chat_id: i64, limit: usize, before: i64) -> Result<Vec<Message>> {
        let before = if before <= 0 { i64::MAX } else { before };
        self.read(|tx| {
            let messages = tx.open(MESSAGES.items)?;
            let mut list = Vec::new();
            for entry in messages
                .range((chat_id, i64::MIN)..(chat_id, before))
                .refs()
                .rev()
                .take(limit)
            {
                let entry = entry?;
                let mut m: Message = serde_json::from_str(&unpack(entry.value()?)?)?;
                (m.chat_id, m.id) = entry.key()?;
                list.push(m);
            }
            list.reverse();
            Ok(list)
        })
    }

    pub(crate) fn message(&self, id: i64) -> Result<Message> {
        self.read(|tx| {
            let Some(chat_id) = tx.open(MESSAGES.parents)?.get(id)? else {
                return Ok(None);
            };
            let mut m: Option<Message> = record(&tx.open(MESSAGES.items)?, (chat_id, id))?;
            if let Some(m) = &mut m {
                (m.chat_id, m.id) = (chat_id, id);
            }
            Ok(m)
        })?
        .ok_or_else(|| Error::Invalid(format!("no message {id}")))
    }

    /// Saves the message and moves its chat to the front of the recently used; returns the id.
    /// The chat is no longer pristine.
    pub(crate) fn save_message(&self, m: &Message) -> Result<i64> {
        self.write(|tx| {
            let id = put_message(tx, m)?;
            touch(tx, m.chat_id, |row| row.pristine = false)?;
            Ok(id)
        })
    }

    /// Shows another of the message's swipes. Unlike [`Self::save_message`], picking one of the
    /// greetings leaves a pristine chat pristine.
    pub(crate) fn select_swipe(&self, m: &Message) -> Result<()> {
        self.write(|tx| {
            put_message(tx, m)?;
            touch(tx, m.chat_id, |_| {})
        })
    }

    pub(crate) fn delete_message(&self, id: i64) -> Result<()> {
        self.write(|tx| {
            if let Some(chat) = remove_child(tx, MESSAGES, id)? {
                unmark(tx, chat)?;
            }
            Ok(())
        })
    }

    pub(crate) fn unmark_chat(&self, chat_id: i64) -> Result<()> {
        self.update_chat(chat_id, |row| row.pristine = false)
    }

    /// Marks a chat that holds only the greeting it was opened with; any later write unmarks it.
    pub(crate) fn mark_pristine(&self, chat_id: i64) -> Result<()> {
        self.update_chat(chat_id, |row| row.pristine = true)
    }

    /// The character's chats still marked pristine.
    pub(crate) fn pristine_chats(&self, character_id: i64) -> Result<Vec<i64>> {
        self.read(|tx| {
            Ok(chat_rows(tx)?
                .into_iter()
                .filter(|(_, row)| row.character_id == character_id && row.pristine)
                .map(|(id, _)| id)
                .collect())
        })
    }

    /// Replaces a pristine chat's greeting with `greetings` (none: the chat goes empty), keeping
    /// the chosen swipe's place. A chat written to since it opened is left as it is.
    pub(crate) fn sync_greeting(
        &self,
        chat_id: i64,
        name: &str,
        greetings: Vec<String>,
    ) -> Result<()> {
        self.atomic(|| {
            let pristine = self.chat_row(chat_id)?.pristine;
            let mut current = self.messages(chat_id, 2, 0)?;
            // The flag says untouched; the messages must agree, or the chat isn't ours to change.
            if !pristine || current.len() > 1 || current.iter().any(|m| m.is_user || m.is_system) {
                return Ok(());
            }
            match current.pop() {
                Some(old) if greetings.is_empty() => {
                    self.write(|tx| remove_child(tx, MESSAGES, old.id))?;
                }
                None if greetings.is_empty() => {}
                old => {
                    let mut m = old.unwrap_or_else(|| Message {
                        chat_id,
                        ..Default::default()
                    });
                    m.swipe_id = m.swipe_id.min(greetings.len().saturating_sub(1));
                    m.swipes = greetings;
                    name.clone_into(&mut m.name);
                    self.write(|tx| put_message(tx, &m))?;
                }
            }
            Ok(())
        })
    }

    /// Swaps the message with its neighbour above or below in the same chat; returns where it went.
    pub(crate) fn move_message(&self, id: i64, up: bool) -> Result<Option<i64>> {
        self.write(|tx| {
            let Some(chat) = tx.open(MESSAGES.parents)?.get(id)? else {
                return Ok(None);
            };
            let mut messages = tx.open(MESSAGES.items)?;
            let neighbour = if up {
                messages
                    .range((chat, i64::MIN)..(chat, id))
                    .keys()
                    .next_back()
            } else {
                messages
                    .range((
                        Bound::Excluded((chat, id)),
                        Bound::Included((chat, i64::MAX)),
                    ))
                    .keys()
                    .next()
            };
            let Some((_, other)) = neighbour.transpose()? else {
                return Ok(None);
            };
            let (Some(ours), Some(theirs)) = (
                messages.get((chat, id))?.map(Zeroizing::new),
                messages.get((chat, other))?.map(Zeroizing::new),
            ) else {
                return Ok(None);
            };
            messages.insert((chat, id), theirs.as_slice())?;
            messages.insert((chat, other), ours.as_slice())?;
            unmark(tx, chat)?;
            Ok(Some(other))
        })
    }

    // --- Personas ---

    pub(crate) fn personas(&self) -> Result<Vec<Persona>> {
        let mut list: Vec<Persona> = self.read(|tx| records(&tx.open(PERSONAS)?))?;
        list.sort_by_cached_key(|p| p.name.to_ascii_lowercase());
        Ok(list)
    }

    pub(crate) fn persona(&self, id: i64) -> Result<Option<Persona>> {
        self.read(|tx| record(&tx.open(PERSONAS)?, id))
    }

    pub(crate) fn save_persona(&self, p: &Persona) -> Result<i64> {
        let data = pack_json(p)?;
        self.write(|tx| {
            let mut personas = tx.open(PERSONAS)?;
            let id = id_for(&personas, p.id)?;
            personas.insert(id, data.as_slice())?;
            Ok(id)
        })
    }

    /// Refuses to delete the last persona: there's always one to speak as.
    pub(crate) fn delete_persona(&self, id: i64) -> Result<()> {
        self.write(|tx| {
            let mut personas = tx.open(PERSONAS)?;
            if personas.len() <= 1 {
                return Err(Error::Invalid("you need at least one persona".into()));
            }
            personas.remove(id)?;
            remove_avatar(tx, Owner::Persona, id)
        })
    }

    // --- Avatars ---

    /// The avatar, or its thumbnail.
    pub(crate) fn avatar(&self, owner: Owner, id: i64, thumb: bool) -> Result<Option<Vec<u8>>> {
        let (full, thumbs) = owner.tables();
        self.read(|tx| Ok(tx.open(if thumb { thumbs } else { full })?.get(id)?))
    }

    /// `None` takes the avatar away.
    pub(crate) fn set_avatar(&self, owner: Owner, id: i64, avatar: Option<&Clean>) -> Result<()> {
        self.write(|tx| {
            let exists = match owner {
                Owner::Character => tx.open(CHARACTERS)?.contains_key(id)?,
                Owner::Persona => tx.open(PERSONAS)?.contains_key(id)?,
            };
            if !exists {
                return Err(Error::Invalid(format!("no such {}", owner.name())));
            }
            let Some(avatar) = avatar else {
                return remove_avatar(tx, owner, id);
            };
            let (full, thumbs) = owner.tables();
            tx.open(full)?.insert(id, avatar.png.as_slice())?;
            tx.open(thumbs)?.insert(id, avatar.thumb.as_slice())?;
            Ok(())
        })
    }

    /// The ids that have an avatar.
    pub(crate) fn with_avatars(&self, owner: Owner) -> Result<Vec<i64>> {
        self.read(|tx| {
            Ok(tx
                .open(owner.tables().1)?
                .iter()
                .keys()
                .collect::<tachyon_db::Result<_>>()?)
        })
    }

    // --- Images ---

    pub(crate) fn add_image(&self, info: &ImageInfo, image: &Clean) -> Result<i64> {
        let row = ImageRow {
            fav: false,
            info: pack(&serde_json::to_string(info)?)?.to_vec(),
        };
        self.write(|tx| {
            let mut images = tx.open(IMAGES)?;
            let id = id_for(&images, 0)?;
            images.insert(id, &row)?;
            tx.open(IMAGE_FILES)?.insert(id, image.png.as_slice())?;
            tx.open(IMAGE_THUMBS)?.insert(id, image.thumb.as_slice())?;
            Ok(id)
        })
    }

    /// Newest first, `limit` at a time from below `before` (0: from the newest), whose prompt
    /// contains `query` (ASCII letters ignoring case). Prompts are packed: they're matched here.
    pub(crate) fn images(
        &self,
        before: i64,
        query: &str,
        fav_only: bool,
        limit: usize,
    ) -> Result<Vec<ImageEntry>> {
        let before = if before == 0 { i64::MAX } else { before };
        let query = query.to_ascii_lowercase();
        self.read(|tx| {
            let images = tx.open(IMAGES)?;
            let mut list = Vec::new();
            for entry in images.range(..before).rev() {
                if list.len() >= limit {
                    break;
                }
                let (id, row) = entry?;
                if fav_only && !row.fav {
                    continue;
                }
                let info: ImageInfo = serde_json::from_str(&unpack(&row.info)?)?;
                if info.prompt.to_ascii_lowercase().contains(&query) {
                    list.push(ImageEntry {
                        id,
                        fav: row.fav,
                        info,
                    });
                }
            }
            Ok(list)
        })
    }

    pub(crate) fn image(&self, id: i64, thumb: bool) -> Result<Vec<u8>> {
        self.read(|tx| {
            Ok(tx
                .open(if thumb { IMAGE_THUMBS } else { IMAGE_FILES })?
                .get(id)?)
        })?
        .ok_or_else(|| Error::Invalid("no such image".into()))
    }

    pub(crate) fn set_image_fav(&self, id: i64, fav: bool) -> Result<()> {
        self.write(|tx| {
            let mut images = tx.open(IMAGES)?;
            if let Some(mut row) = images.get(id)? {
                row.fav = fav;
                images.insert(id, &row)?;
            }
            Ok(())
        })
    }

    pub(crate) fn delete_images(&self, ids: &[i64]) -> Result<()> {
        self.write(|tx| {
            let (mut images, mut files, mut thumbs) = (
                tx.open(IMAGES)?,
                tx.open(IMAGE_FILES)?,
                tx.open(IMAGE_THUMBS)?,
            );
            for &id in ids {
                images.remove(id)?;
                files.remove(id)?;
                thumbs.remove(id)?;
            }
            Ok(())
        })
    }

    /// How many images there are, and the bytes they take.
    pub(crate) fn images_usage(&self) -> Result<(i64, i64)> {
        self.read(|tx| {
            let mut bytes = 0_u64;
            for table in [IMAGE_FILES, IMAGE_THUMBS] {
                for entry in tx.open(table)?.iter().refs() {
                    bytes = bytes.saturating_add(entry?.value_len());
                }
            }
            Ok((size(tx.open(IMAGES)?.len()), size(bytes)))
        })
    }

    // --- Lorebooks ---

    pub(crate) fn lorebooks(&self) -> Result<Vec<Lorebook>> {
        self.read(|tx| {
            let entries = tx.open(ENTRIES.items)?;
            let mut list = Vec::new();
            for book in &tx.open(LOREBOOKS)? {
                let (id, name) = book?;
                let mut count = 0_i64;
                for key in entries.range(of(id)).keys() {
                    key?;
                    count = count.saturating_add(1);
                }
                list.push(Lorebook {
                    id,
                    name,
                    entries: count,
                });
            }
            list.sort_by_cached_key(|b| b.name.to_ascii_lowercase());
            Ok(list)
        })
    }

    /// Inserts when `id` is 0, otherwise renames; returns the id.
    pub(crate) fn save_lorebook(&self, id: i64, name: &str) -> Result<i64> {
        self.write(|tx| {
            let mut books = tx.open(LOREBOOKS)?;
            let id = id_for(&books, id)?;
            books.insert(id, name)?;
            Ok(id)
        })
    }

    /// A copy of the book and its entries, named `name`.
    pub(crate) fn duplicate_lorebook(&self, id: i64, name: &str) -> Result<i64> {
        self.atomic(|| {
            let copy = self.save_lorebook(0, name)?;
            self.write(|tx| {
                let entries: Vec<Zeroizing<Vec<u8>>> = tx
                    .open(ENTRIES.items)?
                    .range(of(id))
                    .map(|entry| entry.map(|(_, data)| Zeroizing::new(data)))
                    .collect::<tachyon_db::Result<_>>()?;
                for data in entries {
                    put_child(tx, ENTRIES, copy, 0, &data)?;
                }
                Ok(copy)
            })
        })
    }

    pub(crate) fn delete_lorebook(&self, id: i64) -> Result<()> {
        self.write(|tx| {
            remove_children(tx, ENTRIES, id)?;
            tx.open(LOREBOOKS)?.remove(id)?;
            Ok(())
        })
    }

    pub(crate) fn entries(&self, book_id: i64) -> Result<Vec<LoreEntry>> {
        self.read(|tx| {
            let entries = tx.open(ENTRIES.items)?;
            let mut list = Vec::new();
            for entry in entries.range(of(book_id)).refs() {
                let entry = entry?;
                let mut e: LoreEntry = serde_json::from_str(&unpack(entry.value()?)?)?;
                (e.book_id, e.id) = entry.key()?;
                list.push(e);
            }
            Ok(list)
        })
    }

    pub(crate) fn save_entry(&self, e: &LoreEntry) -> Result<i64> {
        self.write(|tx| put_entry(tx, e.book_id, e.id, e))
    }

    /// Inserts a fully validated imported book in one transaction.
    pub(crate) fn import_lorebook(&self, name: &str, entries: &[LoreEntry]) -> Result<i64> {
        self.atomic(|| {
            let book_id = self.save_lorebook(0, name)?;
            self.write(|tx| {
                for entry in entries {
                    put_entry(tx, book_id, 0, entry)?;
                }
                Ok(book_id)
            })
        })
    }

    pub(crate) fn delete_entry(&self, id: i64) -> Result<()> {
        self.write(|tx| remove_child(tx, ENTRIES, id).map(drop))
    }

    // --- Helpers ---

    fn chat_row(&self, id: i64) -> Result<ChatRow> {
        self.read(|tx| tx.open(CHATS)?.get(id).map_err(Error::from))?
            .ok_or_else(|| Error::Invalid(format!("no chat {id}")))
    }

    /// Changes the chat's row, if there is one.
    fn update_chat(&self, id: i64, change: impl FnOnce(&mut ChatRow)) -> Result<()> {
        self.write(|tx| {
            let mut chats = tx.open(CHATS)?;
            if let Some(mut row) = chats.get(id)? {
                change(&mut row);
                chats.insert(id, &row)?;
            }
            Ok(())
        })
    }
}

/// Every key under `parent` in a [`Children`] table.
const fn of(parent: i64) -> RangeInclusive<(i64, i64)> {
    (parent, i64::MIN)..=(parent, i64::MAX)
}

/// `id`, or the next free one when it's 0. Ids only ever come from the top.
fn id_for<V: Value + ?Sized>(table: &TableMut<'_, i64, V>, id: i64) -> Result<i64> {
    match id {
        0 => Ok(table
            .iter()
            .keys()
            .next_back()
            .transpose()?
            .unwrap_or(0)
            .saturating_add(1)),
        id if id < 0 => Err(Error::Invalid(format!("bad id {id}"))),
        id => Ok(id),
    }
}

/// A count or length as the app's JSON carries it.
fn size(n: u64) -> i64 {
    i64::try_from(n).unwrap_or(i64::MAX)
}

fn chat_rows(tx: &WriteTxn) -> Result<Vec<(i64, ChatRow)>> {
    Ok(tx.open(CHATS)?.iter().collect::<tachyon_db::Result<_>>()?)
}

/// The chats `keep` picks, most recently used first, each numbered by when it was started among
/// its character's chats.
fn chat_list(tx: &WriteTxn, keep: impl Fn(i64, &ChatRow) -> bool) -> Result<Vec<Chat>> {
    let messages = tx.open(MESSAGES.items)?;
    let mut numbers: HashMap<i64, i64> = HashMap::new();
    let mut chats = Vec::new();
    for (id, row) in chat_rows(tx)? {
        let started = numbers.entry(row.character_id).or_default();
        *started = started.saturating_add(1);
        if !keep(id, &row) {
            continue;
        }
        let (mut count, mut bytes) = (0_u64, 0_u64);
        for entry in messages.range(of(id)).refs() {
            count = count.saturating_add(1);
            bytes = bytes.saturating_add(entry?.value_len());
        }
        let last = match messages.range(of(id)).refs().next_back().transpose()? {
            Some(entry) => {
                let m: Message = serde_json::from_str(&unpack(entry.value()?)?)?;
                m.text().chars().take(EXCERPT_CHARS).collect()
            }
            None => String::new(),
        };
        chats.push((
            row.used,
            Chat {
                id,
                character_id: row.character_id,
                name: row.name,
                number: *started,
                messages: size(count),
                size: size(bytes),
                last,
            },
        ));
    }
    chats.sort_by_key(|(used, _)| Reverse(*used));
    Ok(chats.into_iter().map(|(_, chat)| chat).collect())
}

/// The recency counter after every chat's.
fn next_used(chats: &TableMut<'_, i64, ChatRow>) -> Result<i64> {
    let mut used = 0_i64;
    for entry in chats {
        used = used.max(entry?.1.used);
    }
    Ok(used.saturating_add(1))
}

/// Moves the chat to the front of the recently used, and changes its row.
fn touch(tx: &WriteTxn, id: i64, change: impl FnOnce(&mut ChatRow)) -> Result<()> {
    let mut chats = tx.open(CHATS)?;
    if let Some(mut row) = chats.get(id)? {
        row.used = next_used(&chats)?;
        change(&mut row);
        chats.insert(id, &row)?;
    }
    Ok(())
}

/// The chat is no longer pristine.
fn unmark(tx: &WriteTxn, id: i64) -> Result<()> {
    let mut chats = tx.open(CHATS)?;
    if let Some(mut row) = chats.get(id)? {
        row.pristine = false;
        chats.insert(id, &row)?;
    }
    Ok(())
}

fn remove_chat(tx: &WriteTxn, id: i64) -> Result<()> {
    remove_children(tx, MESSAGES, id)?;
    tx.open(CHAT_EXTENSIONS)?.remove(id)?;
    tx.open(CHATS)?.remove(id)?;
    Ok(())
}

fn remove_avatar(tx: &WriteTxn, owner: Owner, id: i64) -> Result<()> {
    let (full, thumbs) = owner.tables();
    tx.open(full)?.remove(id)?;
    tx.open(thumbs)?.remove(id)?;
    Ok(())
}

fn put_message(tx: &WriteTxn, m: &Message) -> Result<i64> {
    if !tx.open(CHATS)?.contains_key(m.chat_id)? {
        return Err(Error::Invalid(format!("no chat {}", m.chat_id)));
    }
    put_child(tx, MESSAGES, m.chat_id, m.id, &pack_json(m)?)
}

fn put_entry(tx: &WriteTxn, book_id: i64, id: i64, e: &LoreEntry) -> Result<i64> {
    if !tx.open(LOREBOOKS)?.contains_key(book_id)? {
        return Err(Error::Invalid(format!("no lorebook {book_id}")));
    }
    put_child(tx, ENTRIES, book_id, id, &pack_json(e)?)
}

/// Stores the packed `data` under `parent` (inserting when `id` is 0, moving it from another
/// parent if it had one); returns the id.
fn put_child(tx: &WriteTxn, table: Children, parent: i64, id: i64, data: &[u8]) -> Result<i64> {
    let mut parents = tx.open(table.parents)?;
    let id = id_for(&parents, id)?;
    let mut items = tx.open(table.items)?;
    if let Some(old) = parents.get(id)?
        && old != parent
    {
        items.remove((old, id))?;
    }
    parents.insert(id, parent)?;
    items.insert((parent, id), data)?;
    Ok(id)
}

/// Removes the record; returns the parent it had.
fn remove_child(tx: &WriteTxn, table: Children, id: i64) -> Result<Option<i64>> {
    let parent = tx.open(table.parents)?.get(id)?;
    if let Some(parent) = parent {
        tx.open(table.items)?.remove((parent, id))?;
        tx.open(table.parents)?.remove(id)?;
    }
    Ok(parent)
}

fn remove_children(tx: &WriteTxn, table: Children, parent: i64) -> Result<()> {
    let mut items = tx.open(table.items)?;
    let ids: Vec<(i64, i64)> = items
        .range(of(parent))
        .keys()
        .collect::<tachyon_db::Result<_>>()?;
    items.remove_range(of(parent))?;
    let mut parents = tx.open(table.parents)?;
    for (_, id) in ids {
        parents.remove(id)?;
    }
    Ok(())
}

/// The packed record under `key`, with its id set from the key.
fn record<K, T>(table: &TableMut<'_, K, [u8]>, key: K) -> Result<Option<T>>
where
    K: tachyon_db::Key + tachyon_db::AsValue<K> + Copy + IdOf,
    T: DeserializeOwned + HasId,
{
    let Some(entry) = table.get_ref(key)? else {
        return Ok(None);
    };
    let mut item: T = serde_json::from_str(&unpack(entry.value()?)?)?;
    item.set_id(key.id());
    Ok(Some(item))
}

/// The packed JSON under `key`, or the default when there's none.
fn record_or_default<T: DeserializeOwned + Default>(
    table: &TableMut<'_, i64, [u8]>,
    key: i64,
) -> Result<T> {
    match table.get_ref(key)? {
        Some(entry) => Ok(serde_json::from_str(&unpack(entry.value()?)?)?),
        None => Ok(T::default()),
    }
}

/// Every packed record in the table, ids set.
fn records<T: DeserializeOwned + HasId>(table: &TableMut<'_, i64, [u8]>) -> Result<Vec<T>> {
    table
        .iter()
        .refs()
        .map(|entry| {
            let entry = entry?;
            let mut item: T = serde_json::from_str(&unpack(entry.value()?)?)?;
            item.set_id(entry.key()?);
            Ok(item)
        })
        .collect()
}

fn pack_json(item: &impl Serialize) -> Result<Zeroizing<Vec<u8>>> {
    pack(&Zeroizing::new(serde_json::to_string(item)?))
}

/// A record's JSON as stored: one zstd frame, about half the size for chat text.
pub(crate) fn pack(json: &str) -> Result<Zeroizing<Vec<u8>>> {
    if u64::try_from(json.len()).unwrap_or(u64::MAX) >= MAX_RECORD {
        return Err(Error::Invalid("the record is too large to store".into()));
    }
    Ok(Zeroizing::new(compress_to_vec(
        json.as_bytes(),
        CompressionLevel::Fastest,
    )))
}

fn unpack(frame: &[u8]) -> Result<Zeroizing<String>> {
    let bad = |e: &dyn std::fmt::Display| Error::Invalid(format!("bad record: {e}"));
    let decoder = StreamingDecoder::new(frame).map_err(|e| bad(&e))?;
    let mut json = Zeroizing::new(Vec::new());
    decoder.take(MAX_RECORD).read_to_end(&mut json)?;
    if u64::try_from(json.len()).unwrap_or(u64::MAX) >= MAX_RECORD {
        return Err(Error::Invalid("the record is too large to read".into()));
    }
    String::from_utf8(std::mem::take(&mut *json))
        .map(Zeroizing::new)
        .map_err(|e| bad(&e))
}

/// The record id in a table key.
trait IdOf {
    fn id(self) -> i64;
}

impl IdOf for i64 {
    fn id(self) -> i64 {
        self
    }
}

impl IdOf for (i64, i64) {
    fn id(self) -> i64 {
        self.1
    }
}

/// Records keep their id in the table key, not in the JSON.
trait HasId {
    fn set_id(&mut self, id: i64);
}

macro_rules! has_id {
    ($($t:ty),*) => {$(impl HasId for $t {
        fn set_id(&mut self, id: i64) {
            self.id = id;
        }
    })*};
}

has_id!(Character, Message, Persona, LoreEntry);

#[cfg(test)]
mod tests;
