//! The self scan: removes what doesn't read and what belongs to nothing, rewrites what reads only
//! with something left out or links to what's gone, all in one transaction, then gives the freed
//! space back to the disk.
//!
//! Only a record's own bytes decide: the file's checks pass first, so whatever fails after is the
//! record and not the page under it. A broken record can't be brought back and is never kept.

use super::{
    CHARACTER_DATA, CHARACTERS, CHAT_EXTENSIONS, CHATS, CharacterRow, Children, ENTRIES,
    IMAGE_FILES, IMAGE_THUMBS, IMAGES, LAST_USED, LOREBOOKS, MESSAGES, META, Owner, PERSONAS,
    SECRETS, SETTINGS, Store, Stored, TABLES, decode, max_used, pack, pack_record,
    remove_character, remove_chat, remove_children, remove_image, remove_persona, unpack,
};
use crate::config;
use crate::error::{Error, Result};
use crate::ext;
use crate::model::{Character, ImageInfo, LoreEntry, Message, Persona};
use crate::world::Timed;
use glomar::zeroize::Zeroizing;
use serde::Serialize;
use std::collections::{BTreeSet, HashMap, HashSet};
use tachyon_db::{AsValue, Key, TableMut, Value, WriteTxn};

/// What a [`Store::scan`] did.
#[derive(Debug, Default, Serialize)]
pub(crate) struct Scan {
    /// Records that didn't read or belonged to nothing, and tables the app doesn't know.
    pub(crate) removed: u64,
    /// Records rewritten without what didn't read in them, or made again from what they repeat.
    pub(crate) repaired: u64,
    pub(crate) bytes_before: u64,
    pub(crate) bytes_after: u64,
}

/// A packed record as it reads.
enum Checked<T> {
    Broken,
    Sound(T),
    /// Reads only with something left out: what it reads as, packed again.
    Repacked(T, Zeroizing<Vec<u8>>),
}

impl Store {
    /// Checks the whole database, removes what can't be read or belongs to nothing, and shrinks
    /// the file. A file failing its own checks is left as it is.
    pub(crate) fn scan(&self) -> Result<Scan> {
        if self.open.borrow().is_some() {
            return Err(Error::Invalid(
                "a scan can't run inside another change".into(),
            ));
        }
        self.db.check_integrity()?;
        let bytes_before = self.db.stats()?.file_bytes;
        let mut scan = self.write(sweep)?;
        self.db.compact()?;
        scan.bytes_before = bytes_before;
        scan.bytes_after = self.db.stats()?.file_bytes;
        Ok(scan)
    }
}

/// Parents before their children: what a removed parent leaves behind goes with it.
fn sweep(tx: &WriteTxn) -> Result<Scan> {
    let mut scan = Scan::default();
    scan.tables(tx)?;
    scan.settings(tx)?;
    let books = scan.lorebooks(tx)?;
    let characters = scan.characters(tx, &books)?;
    let personas = scan.personas(tx, &books, &characters)?;
    scan.avatars(tx, Owner::Character, &characters)?;
    scan.avatars(tx, Owner::Persona, &personas)?;
    let chats = scan.chats(tx, &characters, &personas)?;
    scan.extensions(tx, &chats)?;
    scan.children::<Message>(tx, MESSAGES, &chats)?;
    scan.children::<LoreEntry>(tx, ENTRIES, &books)?;
    scan.images(tx)?;
    Ok(scan)
}

impl Scan {
    const fn removed(&mut self) {
        self.removed = self.removed.saturating_add(1);
    }

    const fn repaired(&mut self) {
        self.repaired = self.repaired.saturating_add(1);
    }

    fn tables(&mut self, tx: &WriteTxn) -> Result<()> {
        for name in tx.list_tables()? {
            if !TABLES.contains(&name.as_str()) {
                tx.delete_table(&name)?;
                self.removed();
            }
        }
        Ok(())
    }

    fn settings(&mut self, tx: &WriteTxn) -> Result<()> {
        for key in keys(&tx.open(SETTINGS)?)? {
            let sound = match tx.open(SETTINGS)?.get_ref(key.as_str())? {
                Some(raw) => decode::<serde_json::Value>(raw.value()?).is_some(),
                None => true,
            };
            if !sound {
                tx.open(SETTINGS)?.remove(key.as_str())?;
                self.removed();
            }
        }
        let settings = match tx.open(SETTINGS)?.get_ref(config::SETTINGS)? {
            Some(raw) => decode::<serde_json::Value>(raw.value()?),
            None => None,
        };
        let settings = settings.unwrap_or_default();
        let used = config::profile_secrets(&settings);
        for key in keys(&tx.open(SECRETS)?)? {
            let unused = !used.contains_key(&key);
            if unused || readable(tx.open(SECRETS)?.get(key.as_str()))?.is_none() {
                tx.open(SECRETS)?.remove(key.as_str())?;
                self.removed();
            }
        }
        Ok(())
    }

    /// The characters kept. A card that doesn't read takes its chats along; a list row that
    /// doesn't is made again from the card, and a lorebook link to one that's gone is cut.
    fn characters(&mut self, tx: &WriteTxn, books: &HashSet<i64>) -> Result<HashSet<i64>> {
        let mut ids = keys(&tx.open(CHARACTERS)?)?;
        ids.extend(keys(&tx.open(CHARACTER_DATA)?)?);
        let mut live = HashSet::new();
        for id in ids {
            let Some(mut card) = self.packed::<_, Character>(&mut tx.open(CHARACTER_DATA)?, id)?
            else {
                remove_character(tx, id)?;
                self.removed();
                continue;
            };
            if card.world != 0 && !books.contains(&card.world) {
                card.world = 0;
                tx.open(CHARACTER_DATA)?
                    .insert(id, pack_record(&card)?.as_slice())?;
                self.repaired();
            }
            let mut rows = tx.open(CHARACTERS)?;
            if readable(rows.get(id))?.flatten().is_none() {
                rows.insert(id, CharacterRow::of(&card))?;
                self.repaired();
            }
            live.insert(id);
        }
        Ok(live)
    }

    /// The personas kept, without links to lorebooks or characters that are gone.
    fn personas(
        &mut self,
        tx: &WriteTxn,
        books: &HashSet<i64>,
        characters: &HashSet<i64>,
    ) -> Result<HashSet<i64>> {
        let mut live = HashSet::new();
        for id in keys(&tx.open(PERSONAS)?)? {
            let Some(mut persona) = self.packed::<_, Persona>(&mut tx.open(PERSONAS)?, id)? else {
                remove_persona(tx, id)?;
                self.removed();
                continue;
            };
            let linked = (persona.lorebook, persona.characters.len());
            if !books.contains(&persona.lorebook) {
                persona.lorebook = 0;
            }
            persona.characters.retain(|c| characters.contains(c));
            if (persona.lorebook, persona.characters.len()) != linked {
                tx.open(PERSONAS)?
                    .insert(id, pack_record(&persona)?.as_slice())?;
                self.repaired();
            }
            live.insert(id);
        }
        Ok(live)
    }

    fn avatars(&mut self, tx: &WriteTxn, owner: Owner, owners: &HashSet<i64>) -> Result<()> {
        for table in <[_; 2]>::from(owner.tables()) {
            for id in keys(&tx.open(table)?)? {
                if !owners.contains(&id) {
                    tx.open(table)?.remove(id)?;
                    self.removed();
                }
            }
        }
        Ok(())
    }

    fn lorebooks(&mut self, tx: &WriteTxn) -> Result<HashSet<i64>> {
        let mut live = HashSet::new();
        for id in keys(&tx.open(LOREBOOKS)?)? {
            if readable(tx.open(LOREBOOKS)?.get(id))?.is_some() {
                live.insert(id);
            } else {
                remove_children(tx, ENTRIES, id)?;
                tx.open(LOREBOOKS)?.remove(id)?;
                self.removed();
            }
        }
        Ok(live)
    }

    /// The chats kept: those whose row reads and whose character is still there. A locked persona
    /// or a parent chat that's gone is let go, and a recency counter behind theirs catches up.
    fn chats(
        &mut self,
        tx: &WriteTxn,
        characters: &HashSet<i64>,
        personas: &HashSet<i64>,
    ) -> Result<HashSet<i64>> {
        let mut live = HashSet::new();
        for id in keys(&tx.open(CHATS)?)? {
            let row = readable(tx.open(CHATS)?.get(id))?.flatten();
            let Some(mut row) = row.filter(|r| characters.contains(&r.character_id)) else {
                remove_chat(tx, id)?;
                self.removed();
                continue;
            };
            if serde_json::from_str::<Timed>(&row.timed).is_err() {
                row.timed = "{}".into();
                tx.open(CHATS)?.insert(id, &row)?;
                self.repaired();
            }
            if row.persona != 0 && !personas.contains(&row.persona) {
                row.persona = 0;
                tx.open(CHATS)?.insert(id, &row)?;
                self.repaired();
            }
            live.insert(id);
        }
        for id in &live {
            let mut chats = tx.open(CHATS)?;
            if let Some(mut row) = chats.get(*id)?
                && row.parent != 0
                && !live.contains(&row.parent)
            {
                row.parent = 0;
                chats.insert(*id, &row)?;
                self.repaired();
            }
        }
        let top = u64::try_from(max_used(&tx.open(CHATS)?)?).unwrap_or(0);
        let mut meta = tx.open(META)?;
        if meta.get(LAST_USED)?.is_some_and(|last| last < top) {
            meta.insert(LAST_USED, top)?;
            self.repaired();
        }
        Ok(live)
    }

    fn extensions(&mut self, tx: &WriteTxn, chats: &HashSet<i64>) -> Result<()> {
        for id in keys(&tx.open(CHAT_EXTENSIONS)?)? {
            // An empty state is what a chat without a row has.
            let sound = chats.contains(&id)
                && self
                    .packed::<_, ext::State>(&mut tx.open(CHAT_EXTENSIONS)?, id)?
                    .is_some_and(|state| state != ext::State::default());
            if !sound {
                tx.open(CHAT_EXTENSIONS)?.remove(id)?;
                self.removed();
            }
        }
        Ok(())
    }

    /// Keeps the records that read under a parent that's kept, and the index by id in step with
    /// them: an entry pointing at nothing goes, a missing one is put back.
    fn children<T: Stored>(
        &mut self,
        tx: &WriteTxn,
        table: Children,
        parents: &HashSet<i64>,
    ) -> Result<()> {
        let mut index: HashMap<i64, i64> = tx
            .open(table.parents)?
            .iter()
            .collect::<tachyon_db::Result<_>>()?;
        let mut kept = HashSet::new();
        for (parent, id) in keys(&tx.open(table.items)?)? {
            // Ids are unique: one indexed under another parent makes this copy the stray.
            let sound = index.get(&id).is_none_or(|&p| p == parent)
                && parents.contains(&parent)
                && self
                    .packed::<_, T>(&mut tx.open(table.items)?, (parent, id))?
                    .is_some();
            if !sound {
                tx.open(table.items)?.remove((parent, id))?;
                self.removed();
                continue;
            }
            if index.insert(id, parent).is_none() {
                tx.open(table.parents)?.insert(id, parent)?;
                self.repaired();
            }
            kept.insert(id);
        }
        let mut ids = tx.open(table.parents)?;
        for id in index.into_keys().filter(|id| !kept.contains(id)) {
            ids.remove(id)?;
            self.removed();
        }
        Ok(())
    }

    /// An image needs its row, its details and its file.
    fn images(&mut self, tx: &WriteTxn) -> Result<()> {
        let mut ids = keys(&tx.open(IMAGES)?)?;
        ids.extend(keys(&tx.open(IMAGE_FILES)?)?);
        ids.extend(keys(&tx.open(IMAGE_THUMBS)?)?);
        for id in ids {
            let row = readable(tx.open(IMAGES)?.get(id))?.flatten();
            let file = tx.open(IMAGE_FILES)?.contains_key(id)?;
            let checked = match &row {
                Some(row) if file => check::<ImageInfo>(&row.info)?,
                _ => Checked::Broken,
            };
            match (checked, row) {
                (Checked::Sound(_), _) => {}
                (Checked::Repacked(_, info), Some(mut row)) => {
                    row.info = info.to_vec();
                    tx.open(IMAGES)?.insert(id, &row)?;
                    self.repaired();
                }
                _ => {
                    remove_image(tx, id)?;
                    self.removed();
                }
            }
        }
        Ok(())
    }

    /// The packed record under `key`, rewritten if it reads only with something left out; `None`
    /// when it's missing or doesn't read, for the caller to remove.
    fn packed<K, T>(&mut self, table: &mut TableMut<'_, K, [u8]>, key: K) -> Result<Option<T>>
    where
        K: Key + AsValue<K> + Copy,
        T: Stored,
    {
        let checked = match table.get_ref(key)? {
            Some(entry) => check(entry.value()?)?,
            None => Checked::Broken,
        };
        Ok(match checked {
            Checked::Broken => None,
            Checked::Sound(item) => Some(item),
            Checked::Repacked(item, data) => {
                table.insert(key, data.as_slice())?;
                self.repaired();
                Some(item)
            }
        })
    }
}

/// Reads the frame as a `T`; written again as it's stored, a record that left nothing out is the
/// same JSON.
fn check<T: Stored>(frame: &[u8]) -> Result<Checked<T>> {
    let Ok(json) = unpack(frame) else {
        return Ok(Checked::Broken);
    };
    let Ok(mut item) = serde_json::from_str::<T>(&json) else {
        return Ok(Checked::Broken);
    };
    item.clear_keys();
    let again = Zeroizing::new(serde_json::to_string(&item)?);
    Ok(if *again == *json {
        Checked::Sound(item)
    } else {
        let packed = pack(&again)?;
        Checked::Repacked(item, packed)
    })
}

/// `None` for a row that fails its own checks: with the file's passed, it's the row that's bad.
fn readable<T>(got: tachyon_db::Result<T>) -> Result<Option<T>> {
    match got {
        Ok(value) => Ok(Some(value)),
        Err(tachyon_db::Error::Corruption(_)) => Ok(None),
        Err(e) => Err(e.into()),
    }
}

fn keys<K: Key + ?Sized, V: Value + ?Sized>(
    table: &TableMut<'_, K, V>,
) -> Result<BTreeSet<K::Owned>>
where
    K::Owned: Ord,
{
    Ok(table.iter().keys().collect::<tachyon_db::Result<_>>()?)
}
