//! Everything the app keeps, in one `SQLCipher` database: pages and WAL are encrypted, temp data and
//! the WAL index stay in memory, nothing else is written. Records are JSON, each stored as one zstd
//! frame ([`pack`]) in a `data` column next to the plain columns they're listed, sorted or joined
//! by. Secrets stay as they are: compressed next to text an attacker chose, their size would tell
//! about them. No clock time is stored anywhere: recency is a counter (`chats.used`).

use crate::error::{Error, Result};
use crate::model::{
    Character, CharacterSummary, Chat, ImageEntry, ImageInfo, LoreEntry, Lorebook, Message, Persona,
};
use crate::picture::Clean;
use crate::world::Timed;
use rusqlite::config::DbConfig;
use rusqlite::types::{Type, ValueRef};
use rusqlite::{Connection, OptionalExtension, ToSql, params};
use ruzstd::decoding::StreamingDecoder;
use ruzstd::encoding::{CompressionLevel, compress_to_vec};
use serde::Serialize;
use serde::de::DeserializeOwned;
use std::fmt::Write;
use std::io::Read;
use std::path::Path;
use zeroize::Zeroizing;

/// Length of the database key: 256 bits, used raw by `SQLCipher`.
pub const KEY_BYTES: usize = 32;

const EXCERPT_CHARS: usize = 120;
const SCHEMA_VERSION: u16 = 7;
/// The most a record may hold, packed or not: past any reply or card, short of exhausting memory.
const MAX_RECORD: u64 = 256 << 20;

const SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value BLOB NOT NULL);
CREATE TABLE IF NOT EXISTS secrets (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS characters (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL,
    fav INTEGER NOT NULL,
    version TEXT NOT NULL,
    excerpt TEXT NOT NULL,
    tags TEXT NOT NULL,
    data BLOB NOT NULL,
    avatar BLOB,
    avatar_thumb BLOB
);
CREATE TABLE IF NOT EXISTS chats (
    id INTEGER PRIMARY KEY,
    character_id INTEGER NOT NULL REFERENCES characters(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    used INTEGER NOT NULL,
    persona INTEGER NOT NULL DEFAULT 0,
    timed TEXT NOT NULL DEFAULT '{}',
    pristine INTEGER NOT NULL DEFAULT 0,
    parent INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS messages (
    id INTEGER PRIMARY KEY,
    chat_id INTEGER NOT NULL REFERENCES chats(id) ON DELETE CASCADE,
    data BLOB NOT NULL
);
CREATE TABLE IF NOT EXISTS personas (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL,
    data BLOB NOT NULL,
    avatar BLOB,
    avatar_thumb BLOB
);
CREATE TABLE IF NOT EXISTS lorebooks (id INTEGER PRIMARY KEY, name TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS lore_entries (
    id INTEGER PRIMARY KEY,
    book_id INTEGER NOT NULL REFERENCES lorebooks(id) ON DELETE CASCADE,
    data BLOB NOT NULL
);
CREATE TABLE IF NOT EXISTS images (
    id INTEGER PRIMARY KEY,
    fav INTEGER NOT NULL DEFAULT 0,
    data BLOB NOT NULL,
    image BLOB NOT NULL,
    thumb BLOB NOT NULL
);
CREATE INDEX IF NOT EXISTS chats_by_character ON chats(character_id, used);
CREATE INDEX IF NOT EXISTS messages_by_chat ON messages(chat_id, id);
CREATE INDEX IF NOT EXISTS entries_by_book ON lore_entries(book_id);
PRAGMA user_version = 7;
";

/// Whose avatar: the table it's kept in.
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Deserialize)]
#[serde(rename_all = "lowercase")]
pub(crate) enum Owner {
    Character,
    Persona,
}

impl Owner {
    const fn table(self) -> &'static str {
        match self {
            Self::Character => "characters",
            Self::Persona => "personas",
        }
    }

    /// The app's key for the avatar, which its image view loads by.
    pub(crate) fn key(self, id: i64) -> String {
        match self {
            Self::Character => format!("db:character:{id}"),
            Self::Persona => format!("db:persona:{id}"),
        }
    }
}

pub(crate) struct Store {
    db: Connection,
}

impl Store {
    /// Opens (or creates) the database at `path`, encrypted with the raw 256-bit `key`.
    pub(crate) fn open(path: &Path, key: &[u8; KEY_BYTES]) -> Result<Self> {
        let db = connect(path, key)?;
        let version: u16 = db.query_row("PRAGMA user_version", [], |r| r.get(0))?;
        if version > SCHEMA_VERSION {
            return Err(Error::Invalid(format!(
                "database version {version} is newer than supported version {SCHEMA_VERSION}"
            )));
        }
        if version != 0 && version < SCHEMA_VERSION {
            return Err(Error::Invalid(format!(
                "database version {version} is older than supported version {SCHEMA_VERSION}"
            )));
        }
        // All or nothing, with the version set at the end of SCHEMA.
        let tx = db.unchecked_transaction()?;
        tx.execute_batch(SCHEMA)?;
        tx.commit()?;
        Ok(Self { db })
    }

    /// Runs `f` all or nothing. Calls nest: an inner one is a savepoint inside the outer one.
    pub(crate) fn atomic<T>(&self, f: impl FnOnce() -> Result<T>) -> Result<T> {
        self.db.execute_batch("SAVEPOINT atomic")?;
        let result = f();
        self.db.execute_batch(if result.is_ok() {
            "RELEASE atomic"
        } else {
            "ROLLBACK TO atomic; RELEASE atomic"
        })?;
        result
    }

    // --- Settings and secrets ---

    pub(crate) fn setting(&self, key: &str) -> Result<Option<serde_json::Value>> {
        let raw = self
            .db
            .query_row("SELECT value FROM settings WHERE key = ?1", [key], |r| {
                record(r, 0)
            })
            .optional()?;
        Ok(raw.map(|s| serde_json::from_str(&s)).transpose()?)
    }

    pub(crate) fn set_setting(&self, key: &str, value: &serde_json::Value) -> Result<()> {
        self.db.execute(
            "INSERT INTO settings (key, value) VALUES (?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![key, pack(&Zeroizing::new(value.to_string()))?.as_slice()],
        )?;
        Ok(())
    }

    pub(crate) fn secret(&self, key: &str) -> Result<Option<Zeroizing<String>>> {
        Ok(self
            .db
            .query_row("SELECT value FROM secrets WHERE key = ?1", [key], |r| {
                r.get(0).map(Zeroizing::new)
            })
            .optional()?)
    }

    /// An empty `value` removes the secret.
    pub(crate) fn set_secret(&self, key: &str, value: &str) -> Result<()> {
        if value.is_empty() {
            self.db
                .execute("DELETE FROM secrets WHERE key = ?1", [key])?;
        } else {
            self.db.execute(
                "INSERT INTO secrets (key, value) VALUES (?1, ?2)
                 ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                params![key, value],
            )?;
        }
        Ok(())
    }

    // --- Characters ---

    pub(crate) fn characters(&self) -> Result<Vec<CharacterSummary>> {
        let mut stmt = self.db.prepare(
            "SELECT c.id, c.name, c.fav, c.version,
                    c.excerpt, c.tags,
                    coalesce(s.chats, 0), coalesce(s.recent, 0),
                    length(c.data)
             FROM characters c
             LEFT JOIN (
                 SELECT character_id, count(*) chats, max(used) recent
                 FROM chats GROUP BY character_id
             ) s ON s.character_id = c.id
             ORDER BY c.name COLLATE NOCASE",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok((
                CharacterSummary {
                    id: r.get(0)?,
                    name: r.get(1)?,
                    fav: r.get(2)?,
                    character_version: r.get(3)?,
                    excerpt: r.get(4)?,
                    tags: Vec::new(),
                    chats: r.get(6)?,
                    recent: r.get(7)?,
                    size: r.get(8)?,
                },
                r.get::<_, String>(5)?,
            ))
        })?;
        rows.map(|row| {
            let (mut summary, tags) = row?;
            summary.tags = serde_json::from_str(&tags)?;
            Ok(summary)
        })
        .collect()
    }

    pub(crate) fn character(&self, id: i64) -> Result<Character> {
        self.one("SELECT id, data FROM characters WHERE id = ?1", id)
    }

    /// Inserts when `id` is 0, otherwise replaces; returns the id.
    pub(crate) fn save_character(&self, c: &Character) -> Result<i64> {
        let excerpt: String = c.creator_notes.chars().take(EXCERPT_CHARS).collect();
        let tags = serde_json::to_string(&c.tags)?;
        self.upsert(
            "characters",
            c.id,
            c,
            &[
                ("name", &c.name),
                ("fav", &c.fav),
                ("version", &c.version),
                ("excerpt", &excerpt),
                ("tags", &tags),
            ],
        )
    }

    /// Every tag on any character, sorted, each once.
    pub(crate) fn tags(&self) -> Result<Vec<String>> {
        let mut stmt = self.db.prepare(
            "SELECT DISTINCT tag.value
             FROM characters, json_each(characters.tags) tag
             WHERE tag.type = 'text'
             ORDER BY tag.value",
        )?;
        let rows = stmt.query_map([], |row| row.get(0))?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    /// Renames a tag on every character (`to` `None`: takes it off them); returns how many changed.
    pub(crate) fn retag(&self, from: &str, to: Option<&str>) -> Result<usize> {
        let all: Vec<Character> = self.all("SELECT id, data FROM characters", [])?;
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

    pub(crate) fn delete_character(&self, id: i64) -> Result<()> {
        self.delete("characters", id)
    }

    // --- Chats and messages ---

    /// The character's chats, most recently used first.
    pub(crate) fn chats(&self, character_id: i64) -> Result<Vec<Chat>> {
        self.chat_list("WHERE c.character_id = ?1", [character_id])
    }

    /// The most recently used chats of any character, `max` of them, plus the `pinned` ones.
    pub(crate) fn recent_chats(&self, max: usize, pinned: &[i64]) -> Result<Vec<Chat>> {
        let pinned = serde_json::to_string(pinned)?;
        let max = i64::try_from(max).unwrap_or(i64::MAX);
        self.chat_list(
            "WHERE c.id IN (SELECT value FROM json_each(?1))
                OR c.id IN (SELECT id FROM chats ORDER BY used DESC LIMIT ?2)",
            params![pinned, max],
        )
    }

    fn chat_list(&self, filter: &str, args: impl rusqlite::Params) -> Result<Vec<Chat>> {
        let mut stmt = self.db.prepare(&format!(
            "SELECT c.id, c.character_id, c.name,
                    (SELECT count(*) FROM chats WHERE character_id = c.character_id AND id <= c.id),
                    (SELECT count(*) FROM messages WHERE chat_id = c.id),
                    (SELECT coalesce(sum(length(data)), 0) FROM messages WHERE chat_id = c.id),
                    (SELECT data FROM messages WHERE chat_id = c.id ORDER BY id DESC LIMIT 1)
             FROM chats c {filter} ORDER BY c.used DESC"
        ))?;
        let rows = stmt.query_map(args, |r| {
            Ok((
                Chat {
                    id: r.get(0)?,
                    character_id: r.get(1)?,
                    name: r.get(2)?,
                    number: r.get(3)?,
                    messages: r.get(4)?,
                    size: r.get(5)?,
                    last: String::new(),
                },
                match r.get_ref(6)? {
                    ValueRef::Null => None,
                    _ => Some(record(r, 6)?),
                },
            ))
        })?;
        rows.map(|row| {
            let (mut chat, last) = row?;
            if let Some(data) = last {
                let m: Message = serde_json::from_str(&data)?;
                chat.last = m.text().chars().take(EXCERPT_CHARS).collect();
            }
            Ok(chat)
        })
        .collect()
    }

    pub(crate) fn rename_chat(&self, id: i64, name: &str) -> Result<()> {
        self.db.execute(
            "UPDATE chats SET name = ?2 WHERE id = ?1",
            params![id, name],
        )?;
        Ok(())
    }

    pub(crate) fn message_count(&self, chat_id: i64) -> Result<usize> {
        let n: i64 = self.db.query_row(
            "SELECT count(*) FROM messages WHERE chat_id = ?1",
            [chat_id],
            |r| r.get(0),
        )?;
        Ok(usize::try_from(n).unwrap_or(0))
    }

    /// The chat's World Info timed effects.
    pub(crate) fn timed(&self, chat_id: i64) -> Result<Timed> {
        let raw: String =
            self.db
                .query_row("SELECT timed FROM chats WHERE id = ?1", [chat_id], |r| {
                    r.get(0)
                })?;
        Ok(serde_json::from_str(&raw).unwrap_or_default())
    }

    pub(crate) fn set_timed(&self, chat_id: i64, timed: &Timed) -> Result<()> {
        self.db.execute(
            "UPDATE chats SET timed = ?2 WHERE id = ?1",
            params![chat_id, serde_json::to_string(timed)?],
        )?;
        Ok(())
    }

    pub(crate) fn latest_chat(&self, character_id: i64) -> Result<Option<i64>> {
        Ok(self
            .db
            .query_row(
                "SELECT id FROM chats WHERE character_id = ?1 ORDER BY used DESC LIMIT 1",
                [character_id],
                |r| r.get(0),
            )
            .optional()?)
    }

    pub(crate) fn chat_character(&self, chat_id: i64) -> Result<i64> {
        self.db
            .query_row(
                "SELECT character_id FROM chats WHERE id = ?1",
                [chat_id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| Error::Invalid(format!("no chat {chat_id}")))
    }

    pub(crate) fn create_chat(&self, character_id: i64, name: &str) -> Result<i64> {
        self.db.execute(
            "INSERT INTO chats (character_id, name, used)
             VALUES (?1, ?2, (SELECT coalesce(max(used), 0) + 1 FROM chats))",
            params![character_id, name],
        )?;
        Ok(self.db.last_insert_rowid())
    }

    /// The persona locked to the chat, 0 for none.
    pub(crate) fn chat_persona(&self, chat_id: i64) -> Result<i64> {
        Ok(self
            .db
            .query_row("SELECT persona FROM chats WHERE id = ?1", [chat_id], |r| {
                r.get(0)
            })
            .optional()?
            .unwrap_or(0))
    }

    pub(crate) fn lock_chat_persona(&self, chat_id: i64, persona: i64) -> Result<()> {
        self.db.execute(
            "UPDATE chats SET persona = ?2 WHERE id = ?1",
            params![chat_id, persona],
        )?;
        Ok(())
    }

    /// Names every user message in the chat `name`; returns how many there were.
    pub(crate) fn rename_user_messages(&self, chat_id: i64, name: &str) -> Result<usize> {
        let messages = self.messages(chat_id, usize::MAX, 0)?;
        self.atomic(|| {
            let mut renamed = 0_usize;
            for mut m in messages {
                if m.is_user && m.name != name {
                    name.clone_into(&mut m.name);
                    self.upsert("messages", m.id, &m, &[("chat_id", &m.chat_id)])?;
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
        self.atomic(|| {
            self.db.execute(
                "INSERT INTO chats (character_id, name, used, persona, parent)
                 SELECT character_id, ?2, (SELECT max(used) + 1 FROM chats), persona, id FROM chats WHERE id = ?1",
                params![chat_id, name],
            )?;
            let branch = self.db.last_insert_rowid();
            self.db.execute(
                "INSERT INTO messages (chat_id, data)
                 SELECT ?1, data FROM messages WHERE chat_id = ?2 AND id <= ?3 ORDER BY id",
                params![branch, chat_id, message_id],
            )?;
            Ok(branch)
        })
    }

    /// The chat this one was branched from, while it still exists. Its id can't have gone to
    /// another chat: a branch's id is higher, and `SQLite` only reuses the highest.
    pub(crate) fn chat_parent(&self, chat_id: i64) -> Result<Option<i64>> {
        Ok(self
            .db
            .query_row(
                "SELECT p.id FROM chats c JOIN chats p ON p.id = c.parent WHERE c.id = ?1",
                [chat_id],
                |r| r.get(0),
            )
            .optional()?)
    }

    pub(crate) fn delete_chat(&self, id: i64) -> Result<()> {
        self.delete("chats", id)
    }

    /// Up to `limit` messages before `before` (0: the newest), oldest first.
    pub(crate) fn messages(&self, chat_id: i64, limit: usize, before: i64) -> Result<Vec<Message>> {
        let before = if before <= 0 { i64::MAX } else { before };
        let mut stmt = self.db.prepare(
            "SELECT id, data FROM messages WHERE chat_id = ?1 AND id < ?2 ORDER BY id DESC LIMIT ?3",
        )?;
        let rows = stmt.query_map(
            params![chat_id, before, i64::try_from(limit).unwrap_or(i64::MAX)],
            id_and_data,
        )?;
        let mut list: Vec<Message> = rows
            .map(|row| {
                let (id, data) = row?;
                let mut m: Message = serde_json::from_str(&data)?;
                m.id = id;
                m.chat_id = chat_id;
                Ok(m)
            })
            .collect::<Result<_>>()?;
        list.reverse();
        Ok(list)
    }

    pub(crate) fn message(&self, id: i64) -> Result<Message> {
        self.db
            .query_row(
                "SELECT chat_id, data FROM messages WHERE id = ?1",
                [id],
                |row| Ok((row.get(0)?, record(row, 1)?)),
            )
            .optional()?
            .map(|(chat_id, data): (i64, _)| {
                let mut message: Message = serde_json::from_str(&data)?;
                message.id = id;
                message.chat_id = chat_id;
                Ok::<Message, Error>(message)
            })
            .transpose()?
            .ok_or_else(|| Error::Invalid(format!("no messages row {id}")))
    }

    /// Saves the message and moves its chat to the front of the recently used; returns the id.
    /// The chat is no longer pristine.
    pub(crate) fn save_message(&self, m: &Message) -> Result<i64> {
        self.atomic(|| {
            let id = self.upsert("messages", m.id, m, &[("chat_id", &m.chat_id)])?;
            self.db.execute(
                "UPDATE chats SET used = (SELECT max(used) + 1 FROM chats), pristine = 0 WHERE id = ?1",
                [m.chat_id],
            )?;
            Ok(id)
        })
    }

    /// Shows another of the message's swipes. Unlike [`Self::save_message`], picking one of the
    /// greetings leaves a pristine chat pristine.
    pub(crate) fn select_swipe(&self, m: &Message) -> Result<()> {
        self.atomic(|| {
            self.upsert("messages", m.id, m, &[("chat_id", &m.chat_id)])?;
            self.db.execute(
                "UPDATE chats SET used = (SELECT max(used) + 1 FROM chats) WHERE id = ?1",
                [m.chat_id],
            )?;
            Ok(())
        })
    }

    pub(crate) fn delete_message(&self, id: i64) -> Result<()> {
        self.atomic(|| {
            self.unmark(id)?;
            self.delete("messages", id)
        })
    }

    /// The message's chat is no longer pristine.
    fn unmark(&self, message_id: i64) -> Result<()> {
        self.db.execute(
            "UPDATE chats SET pristine = 0 WHERE id = (SELECT chat_id FROM messages WHERE id = ?1)",
            [message_id],
        )?;
        Ok(())
    }

    pub(crate) fn unmark_chat(&self, chat_id: i64) -> Result<()> {
        self.db
            .execute("UPDATE chats SET pristine = 0 WHERE id = ?1", [chat_id])?;
        Ok(())
    }

    /// Marks a chat that holds only the greeting it was opened with; any later write unmarks it.
    pub(crate) fn mark_pristine(&self, chat_id: i64) -> Result<()> {
        self.db
            .execute("UPDATE chats SET pristine = 1 WHERE id = ?1", [chat_id])?;
        Ok(())
    }

    /// The character's chats still marked pristine.
    pub(crate) fn pristine_chats(&self, character_id: i64) -> Result<Vec<i64>> {
        let mut stmt = self
            .db
            .prepare("SELECT id FROM chats WHERE character_id = ?1 AND pristine = 1")?;
        let ids = stmt.query_map([character_id], |r| r.get(0))?;
        Ok(ids.collect::<rusqlite::Result<_>>()?)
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
            let pristine: bool =
                self.db
                    .query_row("SELECT pristine FROM chats WHERE id = ?1", [chat_id], |r| {
                        r.get(0)
                    })?;
            let mut current = self.messages(chat_id, 2, 0)?;
            // The flag says untouched; the messages must agree, or the chat isn't ours to change.
            if !pristine || current.len() > 1 || current.iter().any(|m| m.is_user || m.is_system) {
                return Ok(());
            }
            match current.pop() {
                Some(old) if greetings.is_empty() => self.delete("messages", old.id)?,
                None if greetings.is_empty() => {}
                old => {
                    let mut m = old.unwrap_or_else(|| Message {
                        chat_id,
                        ..Default::default()
                    });
                    m.swipe_id = m.swipe_id.min(greetings.len().saturating_sub(1));
                    m.swipes = greetings;
                    name.clone_into(&mut m.name);
                    self.upsert("messages", m.id, &m, &[("chat_id", &chat_id)])?;
                }
            }
            Ok(())
        })
    }

    /// Swaps the message with its neighbour above or below in the same chat; returns where it went.
    pub(crate) fn move_message(&self, id: i64, up: bool) -> Result<Option<i64>> {
        let sql = if up {
            "SELECT b.id, b.data, a.data FROM messages a JOIN messages b ON b.chat_id = a.chat_id
             WHERE a.id = ?1 AND b.id < a.id ORDER BY b.id DESC LIMIT 1"
        } else {
            "SELECT b.id, b.data, a.data FROM messages a JOIN messages b ON b.chat_id = a.chat_id
             WHERE a.id = ?1 AND b.id > a.id ORDER BY b.id LIMIT 1"
        };
        let Some((other, theirs, ours)) = self
            .db
            .query_row(sql, [id], |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    Zeroizing::new(r.get::<_, Vec<u8>>(1)?),
                    Zeroizing::new(r.get::<_, Vec<u8>>(2)?),
                ))
            })
            .optional()?
        else {
            return Ok(None);
        };
        self.atomic(|| {
            self.unmark(id)?;
            self.db.execute(
                "UPDATE messages SET data = ?1 WHERE id = ?2",
                params![theirs.as_slice(), id],
            )?;
            self.db.execute(
                "UPDATE messages SET data = ?1 WHERE id = ?2",
                params![ours.as_slice(), other],
            )?;
            Ok(Some(other))
        })
    }

    // --- Personas ---

    pub(crate) fn personas(&self) -> Result<Vec<Persona>> {
        self.all(
            "SELECT id, data FROM personas ORDER BY name COLLATE NOCASE",
            [],
        )
    }

    pub(crate) fn persona(&self, id: i64) -> Result<Option<Persona>> {
        self.one("SELECT id, data FROM personas WHERE id = ?1", id)
            .map(Some)
            .or_else(|e| match e {
                Error::Db(rusqlite::Error::QueryReturnedNoRows) => Ok(None),
                e => Err(e),
            })
    }

    pub(crate) fn save_persona(&self, p: &Persona) -> Result<i64> {
        self.upsert("personas", p.id, p, &[("name", &p.name)])
    }

    /// Refuses to delete the last persona: there's always one to speak as.
    pub(crate) fn delete_persona(&self, id: i64) -> Result<()> {
        let count: i64 = self
            .db
            .query_row("SELECT count(*) FROM personas", [], |r| r.get(0))?;
        if count <= 1 {
            return Err(Error::Invalid("you need at least one persona".into()));
        }
        self.delete("personas", id)
    }

    // --- Avatars ---

    /// The avatar, or its thumbnail. `owner.table()` is a compile-time name.
    pub(crate) fn avatar(&self, owner: Owner, id: i64, thumb: bool) -> Result<Option<Vec<u8>>> {
        let column = if thumb { "avatar_thumb" } else { "avatar" };
        let sql = format!("SELECT {column} FROM {} WHERE id = ?1", owner.table());
        Ok(self
            .db
            .query_row(&sql, [id], |row| row.get(0))
            .optional()?
            .flatten())
    }

    /// `None` takes the avatar away.
    pub(crate) fn set_avatar(&self, owner: Owner, id: i64, avatar: Option<&Clean>) -> Result<()> {
        let sql = format!(
            "UPDATE {} SET avatar = ?2, avatar_thumb = ?3 WHERE id = ?1",
            owner.table()
        );
        let changed = self.db.execute(
            &sql,
            params![id, avatar.map(|a| &a.png), avatar.map(|a| &a.thumb)],
        )?;
        if changed == 0 {
            return Err(Error::Invalid(format!("no such {}", owner.table())));
        }
        Ok(())
    }

    /// The ids that have an avatar.
    pub(crate) fn with_avatars(&self, owner: Owner) -> Result<Vec<i64>> {
        let sql = format!(
            "SELECT id FROM {} WHERE avatar_thumb IS NOT NULL",
            owner.table()
        );
        let mut stmt = self.db.prepare(&sql)?;
        let ids = stmt.query_map([], |r| r.get(0))?;
        Ok(ids.collect::<rusqlite::Result<_>>()?)
    }

    // --- Images ---

    pub(crate) fn add_image(&self, info: &ImageInfo, image: &Clean) -> Result<i64> {
        let data = pack(&serde_json::to_string(info)?)?;
        self.db.execute(
            "INSERT INTO images (data, image, thumb) VALUES (?1, ?2, ?3)",
            params![data.as_slice(), image.png, image.thumb],
        )?;
        Ok(self.db.last_insert_rowid())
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
        let mut stmt = self.db.prepare(
            "SELECT id, fav, data FROM images
             WHERE (?1 = 0 OR id < ?1) AND (?2 = 0 OR fav = 1)
             ORDER BY id DESC",
        )?;
        let query = query.to_ascii_lowercase();
        let mut rows = stmt.query(params![before, fav_only])?;
        let mut list = Vec::new();
        while list.len() < limit
            && let Some(row) = rows.next()?
        {
            let info: ImageInfo = serde_json::from_str(&record(row, 2)?)?;
            if info.prompt.to_ascii_lowercase().contains(&query) {
                list.push(ImageEntry {
                    id: row.get(0)?,
                    fav: row.get(1)?,
                    info,
                });
            }
        }
        Ok(list)
    }

    pub(crate) fn image(&self, id: i64, thumb: bool) -> Result<Vec<u8>> {
        let column = if thumb { "thumb" } else { "image" };
        self.db
            .query_row(
                &format!("SELECT {column} FROM images WHERE id = ?1"),
                [id],
                |r| r.get(0),
            )
            .optional()?
            .ok_or_else(|| Error::Invalid("no such image".into()))
    }

    pub(crate) fn set_image_fav(&self, id: i64, fav: bool) -> Result<()> {
        self.db
            .execute("UPDATE images SET fav = ?2 WHERE id = ?1", params![id, fav])?;
        Ok(())
    }

    pub(crate) fn delete_images(&self, ids: &[i64]) -> Result<()> {
        self.atomic(|| {
            for id in ids {
                self.delete("images", *id)?;
            }
            Ok(())
        })
    }

    /// How many images there are, and the bytes they take.
    pub(crate) fn images_usage(&self) -> Result<(i64, i64)> {
        Ok(self.db.query_row(
            "SELECT count(*), coalesce(sum(length(image) + length(thumb)), 0) FROM images",
            [],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?)
    }

    // --- Lorebooks ---

    pub(crate) fn lorebooks(&self) -> Result<Vec<Lorebook>> {
        let mut stmt = self.db.prepare(
            "SELECT b.id, b.name, count(e.id)
             FROM lorebooks b LEFT JOIN lore_entries e ON e.book_id = b.id
             GROUP BY b.id ORDER BY b.name COLLATE NOCASE",
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(Lorebook {
                id: r.get(0)?,
                name: r.get(1)?,
                entries: r.get(2)?,
            })
        })?;
        Ok(rows.collect::<rusqlite::Result<_>>()?)
    }

    pub(crate) fn save_lorebook(&self, id: i64, name: &str) -> Result<i64> {
        self.db.execute(
            "INSERT INTO lorebooks (id, name) VALUES (NULLIF(?1, 0), ?2)
             ON CONFLICT(id) DO UPDATE SET name = excluded.name",
            params![id, name],
        )?;
        Ok(if id == 0 {
            self.db.last_insert_rowid()
        } else {
            id
        })
    }

    /// A copy of the book and its entries, named `name`.
    pub(crate) fn duplicate_lorebook(&self, id: i64, name: &str) -> Result<i64> {
        self.atomic(|| {
            let copy = self.save_lorebook(0, name)?;
            self.db.execute(
                "INSERT INTO lore_entries (book_id, data) SELECT ?1, data FROM lore_entries WHERE book_id = ?2",
                [copy, id],
            )?;
            Ok(copy)
        })
    }

    pub(crate) fn delete_lorebook(&self, id: i64) -> Result<()> {
        self.delete("lorebooks", id)
    }

    pub(crate) fn entries(&self, book_id: i64) -> Result<Vec<LoreEntry>> {
        let mut list: Vec<LoreEntry> = self.all(
            "SELECT id, data FROM lore_entries WHERE book_id = ?1 ORDER BY id",
            [book_id],
        )?;
        for e in &mut list {
            e.book_id = book_id;
        }
        Ok(list)
    }

    pub(crate) fn save_entry(&self, e: &LoreEntry) -> Result<i64> {
        self.upsert("lore_entries", e.id, e, &[("book_id", &e.book_id)])
    }

    /// Inserts a fully validated imported book in one transaction.
    pub(crate) fn import_lorebook(&self, name: &str, entries: &[LoreEntry]) -> Result<i64> {
        self.atomic(|| {
            self.db
                .execute("INSERT INTO lorebooks (name) VALUES (?1)", [name])?;
            let book_id = self.db.last_insert_rowid();
            let mut statement = self
                .db
                .prepare("INSERT INTO lore_entries (book_id, data) VALUES (?1, ?2)")?;
            for entry in entries {
                let data = pack(&Zeroizing::new(serde_json::to_string(entry)?))?;
                statement.execute(params![book_id, data.as_slice()])?;
            }
            Ok(book_id)
        })
    }

    pub(crate) fn delete_entry(&self, id: i64) -> Result<()> {
        self.delete("lore_entries", id)
    }

    // --- Helpers ---

    fn one<T: DeserializeOwned + HasId>(&self, sql: &str, id: i64) -> Result<T> {
        let (id, data) = self.db.query_row(sql, [id], id_and_data)?;
        let mut item: T = serde_json::from_str(&data)?;
        item.set_id(id);
        Ok(item)
    }

    fn all<T: DeserializeOwned + HasId>(
        &self,
        sql: &str,
        args: impl rusqlite::Params,
    ) -> Result<Vec<T>> {
        let mut stmt = self.db.prepare(sql)?;
        let rows = stmt.query_map(args, id_and_data)?;
        rows.map(|row| {
            let (id, data) = row?;
            let mut item: T = serde_json::from_str(&data)?;
            item.set_id(id);
            Ok(item)
        })
        .collect()
    }

    /// Inserts when `id` is 0, otherwise replaces. `table` and the column names are compile-time
    /// names, never user input.
    fn upsert(
        &self,
        table: &str,
        id: i64,
        item: &impl Serialize,
        columns: &[(&str, &dyn ToSql)],
    ) -> Result<i64> {
        if id < 0 {
            return Err(Error::Invalid(format!("bad id {id}")));
        }
        let data = pack(&Zeroizing::new(serde_json::to_string(item)?))?;
        let (mut names, mut marks, mut sets) = (String::new(), String::new(), String::new());
        // ?1 and ?2 are the id and the JSON.
        for ((name, _), mark) in columns.iter().zip(3_usize..) {
            // Writing to a String can't fail.
            let _ = write!(names, ", {name}");
            let _ = write!(marks, ", ?{mark}");
            let _ = write!(sets, ", {name} = excluded.{name}");
        }
        let sql = format!(
            "INSERT INTO {table} (id, data{names}) VALUES (NULLIF(?1, 0), ?2{marks})
             ON CONFLICT(id) DO UPDATE SET data = excluded.data{sets}"
        );
        let data = data.as_slice();
        let mut args: Vec<&dyn ToSql> = vec![&id, &data];
        args.extend(columns.iter().map(|(_, v)| *v));
        self.db.execute(&sql, args.as_slice())?;
        Ok(if id == 0 {
            self.db.last_insert_rowid()
        } else {
            id
        })
    }

    fn delete(&self, table: &str, id: i64) -> Result<()> {
        self.db
            .execute(&format!("DELETE FROM {table} WHERE id = ?1"), [id])?;
        Ok(())
    }
}

/// The database at `path`, keyed with the raw 256-bit `key` and locked down, before its schema is
/// looked at.
fn connect(path: &Path, key: &[u8; KEY_BYTES]) -> Result<Connection> {
    // Exclusive locking keeps WAL's index in memory: no unencrypted `-shm` file. One from a
    // killed run is stale and goes.
    let shm = path.with_extension("db-shm");
    if shm.exists() {
        std::fs::remove_file(shm)?;
    }
    let db = Connection::open(path)?;
    // No SQLCipher log (it would reach logcat), and its memory wiped on free.
    db.execute_batch("PRAGMA cipher_log_level = NONE; PRAGMA cipher_memory_security = ON;")?;
    let mut buffer = Zeroizing::new([0_u8; 2 * KEY_BYTES]);
    let hex = base16ct::lower::encode_str(key, buffer.as_mut_slice())
        .map_err(|_| Error::Invalid("bad database key".into()))?;
    // The raw-key form skips SQLCipher's passphrase KDF: the key is already random.
    db.execute_batch(&Zeroizing::new(format!("PRAGMA key = \"x'{hex}'\";")))?;
    db.execute_batch(
        "PRAGMA locking_mode = EXCLUSIVE; PRAGMA foreign_keys = ON; PRAGMA secure_delete = ON;
         PRAGMA temp_store = MEMORY; PRAGMA journal_mode = WAL; PRAGMA cell_size_check = ON;",
    )?;
    // The schema needs none of these, and each lets a crafted schema or query act.
    for (setting, on) in [
        (DbConfig::SQLITE_DBCONFIG_DEFENSIVE, true),
        (DbConfig::SQLITE_DBCONFIG_TRUSTED_SCHEMA, false),
        (DbConfig::SQLITE_DBCONFIG_ENABLE_TRIGGER, false),
        (DbConfig::SQLITE_DBCONFIG_ENABLE_VIEW, false),
        (DbConfig::SQLITE_DBCONFIG_DQS_DML, false),
        (DbConfig::SQLITE_DBCONFIG_DQS_DDL, false),
    ] {
        db.set_db_config(setting, on)?;
    }
    Ok(db)
}

fn id_and_data(r: &rusqlite::Row<'_>) -> rusqlite::Result<(i64, Zeroizing<String>)> {
    Ok((r.get(0)?, record(r, 1)?))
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

/// Column `i` of `row`, unpacked.
fn record(row: &rusqlite::Row<'_>, i: usize) -> rusqlite::Result<Zeroizing<String>> {
    let failed = |e: Box<dyn std::error::Error + Send + Sync>| {
        rusqlite::Error::FromSqlConversionFailure(i, Type::Blob, e)
    };
    let frame = row.get_ref(i)?.as_blob().map_err(|e| failed(Box::new(e)))?;
    unpack(frame).map_err(|e| failed(Box::new(e)))
}

/// Records keep their row id in the JSON-free `id` column.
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
mod tests {
    use super::*;
    use rand::RngExt;
    use rand::seq::IndexedRandom;

    fn random_text(rng: &mut impl rand::Rng, len: usize) -> String {
        (0..len)
            .map(|_| rng.random_range('\u{20}'..='\u{2fff}'))
            .collect()
    }

    #[test]
    fn records_survive_reopen_and_need_the_key() {
        let mut rng = rand::rng();
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("t.db");
        let key: [u8; KEY_BYTES] = rng.random();

        let character = Character {
            name: random_text(&mut rng, 12),
            description: random_text(&mut rng, 400),
            creator_notes: random_text(&mut rng, 200),
            alternate_greetings: vec![random_text(&mut rng, 50); 3],
            ..Default::default()
        };
        let message = Message {
            swipes: vec![random_text(&mut rng, 200), random_text(&mut rng, 200)],
            swipe_id: 1,
            ..Default::default()
        };
        let secret = random_text(&mut rng, 40);
        {
            let store = Store::open(&path, &key).unwrap();
            let character_id = store.save_character(&character).unwrap();
            let chat_id = store.create_chat(character_id, "").unwrap();
            store.create_chat(character_id, "").unwrap();
            store
                .save_message(&Message {
                    chat_id,
                    ..message.clone()
                })
                .unwrap();
            store.set_secret("api.key", &secret).unwrap();
        }

        let store = Store::open(&path, &key).unwrap();
        let summary = store.characters().unwrap().remove(0);
        let id = summary.id;
        assert_eq!(
            summary.excerpt,
            character
                .creator_notes
                .chars()
                .take(EXCERPT_CHARS)
                .collect::<String>()
        );
        assert_eq!(store.character(id).unwrap(), Character { id, ..character });
        // The first chat was used last, so it leads, still numbered by when it was started.
        let chats = store.chats(id).unwrap();
        let chat = chats.first().unwrap();
        assert_eq!((chat.number, chat.messages), (1, 1));
        assert_eq!(
            store
                .messages(chat.id, 10, 0)
                .unwrap()
                .first()
                .unwrap()
                .text(),
            message.text()
        );
        assert_eq!(store.secret("api.key").unwrap().as_deref(), Some(&secret));

        for file in std::fs::read_dir(dir.path()).unwrap() {
            let file = file.unwrap().path();
            assert_ne!(file.extension().unwrap(), "db-shm");
            let raw = std::fs::read(file).unwrap();
            assert!(!raw.windows(secret.len()).any(|w| w == secret.as_bytes()));
        }
        let wrong: [u8; KEY_BYTES] = rng.random();
        assert!(Store::open(&path, &wrong).is_err());
    }

    #[test]
    fn a_branch_copies_the_chat_up_to_the_message() {
        let mut rng = rand::rng();
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(&dir.path().join("t.db"), &rng.random()).unwrap();
        let character_id = store.save_character(&Character::default()).unwrap();
        let chat_id = store.create_chat(character_id, "").unwrap();
        store
            .lock_chat_persona(chat_id, rng.random_range(1..1000))
            .unwrap();
        let ids: Vec<i64> = (0..rng.random_range(2..20))
            .map(|_| {
                let m = Message {
                    chat_id,
                    is_system: rng.random(),
                    swipes: vec![random_text(&mut rng, 50)],
                    ..Default::default()
                };
                store.save_message(&m).unwrap()
            })
            .collect();
        let at = rng.random_range(0..ids.len());
        let name = random_text(&mut rng, 20);

        let branch = store.branch_chat(*ids.get(at).unwrap(), &name).unwrap();
        let strip = |list: Vec<Message>| -> Vec<(bool, Vec<String>)> {
            list.into_iter().map(|m| (m.is_system, m.swipes)).collect()
        };
        let mut expected = strip(store.messages(chat_id, usize::MAX, 0).unwrap());
        expected.truncate(at + 1);
        assert_eq!(
            strip(store.messages(branch, usize::MAX, 0).unwrap()),
            expected
        );
        let newest = store.chats(character_id).unwrap().remove(0);
        assert_eq!((newest.id, newest.name), (branch, name));
        assert_eq!(
            store.chat_persona(branch).unwrap(),
            store.chat_persona(chat_id).unwrap()
        );
        assert_eq!(store.chat_parent(branch).unwrap(), Some(chat_id));
        assert_eq!(store.chat_parent(chat_id).unwrap(), None);

        store.delete_chat(chat_id).unwrap();
        assert_eq!(store.chat_parent(branch).unwrap(), None);
    }

    #[test]
    fn a_failed_step_takes_back_only_its_own_writes() {
        let mut rng = rand::rng();
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(&dir.path().join("t.db"), &rng.random()).unwrap();
        let (kept, inner, outer) = (
            random_text(&mut rng, 20),
            random_text(&mut rng, 20),
            random_text(&mut rng, 20),
        );
        let fail = || Error::Invalid(String::new());

        store
            .atomic(|| {
                store.save_lorebook(0, &kept)?;
                let refused = store.atomic(|| {
                    store.save_lorebook(0, &inner)?;
                    Err::<(), _>(fail())
                });
                assert!(refused.is_err());
                Ok(())
            })
            .unwrap();
        let outer_failed = store.atomic(|| {
            store.save_lorebook(0, &outer)?;
            Err::<(), _>(fail())
        });
        assert!(outer_failed.is_err());

        let names: Vec<String> = store
            .lorebooks()
            .unwrap()
            .into_iter()
            .map(|b| b.name)
            .collect();
        assert_eq!(names, [kept]);
    }

    #[test]
    fn refuses_a_database_from_a_newer_version() {
        let mut rng = rand::rng();
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("future.db");
        let key: [u8; KEY_BYTES] = rng.random();
        {
            let store = Store::open(&path, &key).unwrap();
            store
                .db
                .pragma_update(None, "user_version", SCHEMA_VERSION + 1)
                .unwrap();
        }

        let error = Store::open(&path, &key).err().unwrap().to_string();
        assert!(error.contains("newer than supported"), "{error}");
    }

    #[test]
    fn records_are_stored_packed() {
        let mut rng = rand::rng();
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(&dir.path().join("t.db"), &rng.random()).unwrap();
        let words: Vec<String> = (0..20).map(|_| random_text(&mut rng, 6)).collect();
        let text = (0..rng.random_range(200..400))
            .map(|_| words.choose(&mut rng).unwrap().as_str())
            .collect::<Vec<_>>()
            .join(" ");
        let character_id = store.save_character(&Character::default()).unwrap();
        let chat_id = store.create_chat(character_id, "").unwrap();
        let id = store
            .save_message(&Message {
                chat_id,
                swipes: vec![text.clone()],
                ..Default::default()
            })
            .unwrap();

        assert_eq!(store.message(id).unwrap().text(), text);
        let (kind, stored): (String, i64) = store
            .db
            .query_row(
                "SELECT typeof(data), length(data) FROM messages WHERE id = ?1",
                [id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .unwrap();
        assert_eq!(kind, "blob");
        assert!(
            usize::try_from(stored).unwrap() < text.len() / 2,
            "{stored} of {}",
            text.len()
        );
    }

    /// A database written by the `OpenSSL` provider this app used before (fixture made once, with
    /// the key below) opens through AWS-LC: the same pages, MACs and keys, bit for bit. Its rows
    /// are read as they are: the fixture keeps the schema it was made with.
    #[test]
    fn openssl_databases_open_through_aws_lc_fips_on_a_hardened_build() {
        const FIXTURE_KEY: &str =
            "cb39d4e1cc9d517c5a348a5768292304d2f751106762c42808a06b5637b922a6";
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("t.db");
        std::fs::write(&path, include_bytes!("../fixtures/sqlcipher-openssl.db")).unwrap();
        let mut key = [0_u8; KEY_BYTES];
        base16ct::lower::decode(FIXTURE_KEY, &mut key).unwrap();

        let db = connect(&path, &key).unwrap();
        let text = |sql: &str| -> String { db.query_row(sql, [], |r| r.get(0)).unwrap() };
        assert_eq!(text("SELECT name FROM characters"), "Fixture");
        assert!(text("SELECT data FROM messages ORDER BY id DESC").contains("hello from openssl"));
        assert_eq!(
            text("SELECT value FROM secrets WHERE key = 'proxy.password'"),
            "fixture-secret"
        );
        assert_eq!(text("PRAGMA cipher_provider"), "aws-lc-fips");
        assert_eq!(text("PRAGMA cipher_fips_status"), "1");
        let options: Vec<String> = db
            .prepare("PRAGMA compile_options")
            .unwrap()
            .query_map([], |r| r.get(0))
            .unwrap()
            .collect::<rusqlite::Result<_>>()
            .unwrap();
        assert!(
            options.iter().any(|o| o == "OMIT_LOAD_EXTENSION"),
            "{options:?}"
        );
        assert!(options.iter().any(|o| o == "DQS=0"), "{options:?}");
        for unused in ["FTS", "RTREE", "DBSTAT", "SOUNDEX", "LOAD_EXTENSION"] {
            assert!(
                !options
                    .iter()
                    .any(|o| o.starts_with("ENABLE_") && o.contains(unused)),
                "{options:?}"
            );
        }
        assert!(db.db_config(DbConfig::SQLITE_DBCONFIG_DEFENSIVE).unwrap());
        assert!(
            !db.db_config(DbConfig::SQLITE_DBCONFIG_TRUSTED_SCHEMA)
                .unwrap()
        );
        // With triggers off, foreign keys still cascade.
        db.execute("DELETE FROM characters", []).unwrap();
        let left: i64 = db
            .query_row("SELECT count(*) FROM messages", [], |r| r.get(0))
            .unwrap();
        assert_eq!(left, 0);
    }
}
