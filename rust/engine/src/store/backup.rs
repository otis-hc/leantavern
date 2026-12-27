//! Backups: one plain tachyon-db file with everything but the API keys, and restoring one in
//! place of the data. A backup isn't encrypted, so the keys never go in it; a restore keeps this
//! install's own.

use super::{
    CHARACTER_DATA, CHARACTERS, CHAT_EXTENSIONS, CHATS, ENTRIES, IMAGE_FILES, IMAGES, KEY_BYTES,
    LOREBOOKS, MESSAGES, META, PERSONA_AVATARS, SCHEMA_VERSION, SECRETS, SETTINGS, Store, TABLES,
    decode, options,
};
use crate::config;
use crate::error::{Error, Result};
use crate::model::Persona;
use glomar::zeroize::Zeroizing;
use serde_json::Value;
use std::fs;
use std::path::{Path, PathBuf};
use tachyon_db::{BackupMode, Db, Options, ReadTxn};

/// Settings a new install may have changed without holding anything worth keeping: how the app
/// looks and locks, and what it sets up on its own. One ending in `.` covers every key under it.
const HARMLESS: [&str; 10] = [
    "security.",
    "reduced_motion",
    "debug.log",
    "bogus_folders",
    "persona.",
    "characters.",
    "recent_chats.",
    "world_info.sort",
    "world_info.per_page",
    "api.profile",
];

impl Store {
    /// Writes a backup of everything but the API keys to a new file at `path`.
    pub(crate) fn backup(&self, path: &Path) -> Result<()> {
        if self.open.borrow().is_some() {
            return Err(Error::Invalid(
                "a backup can't run inside another change".into(),
            ));
        }
        // The keys are dropped from an encrypted copy, so they never reach the disk in the clear;
        // the plain file is made from what's left, and holds nothing of what was dropped.
        let staging = Removed(beside(path, "staging"));
        remove_file(&staging.0)?;
        let mut key = Zeroizing::new([0_u8; KEY_BYTES]);
        crate::random(key.as_mut_slice())?;
        let copy = Db::open(&staging.0, options(&key))?;
        self.db.copy_to(&copy)?;
        copy.write(|tx| tx.delete_table(SECRETS.name()).map(drop))?;
        copy.backup_to(path, BackupMode::Plaintext)?;
        Ok(())
    }

    /// Whether nothing would be lost to a restore: no records, a persona only as the app made it,
    /// and no settings but [`HARMLESS`] ones.
    pub(crate) fn fresh(&self) -> Result<bool> {
        let records = self.read(|tx| {
            let mut records = 0_u64;
            for count in [
                tx.open(CHARACTERS)?.len()?,
                tx.open(CHARACTER_DATA)?.len()?,
                tx.open(CHATS)?.len()?,
                tx.open(MESSAGES.items)?.len()?,
                tx.open(CHAT_EXTENSIONS)?.len()?,
                tx.open(LOREBOOKS)?.len()?,
                tx.open(ENTRIES.items)?.len()?,
                tx.open(IMAGES)?.len()?,
                tx.open(IMAGE_FILES)?.len()?,
                tx.open(PERSONA_AVATARS)?.len()?,
                tx.open(SECRETS)?.len()?,
            ] {
                records = records.saturating_add(count);
            }
            let rows: Vec<String> = tx
                .open(SETTINGS)?
                .iter()
                .keys()
                .collect::<tachyon_db::Result<_>>()?;
            Ok(records == 0 && rows.iter().all(|k| k == config::SETTINGS || k == "draft"))
        })?;
        if !records {
            return Ok(false);
        }
        let draft = self.setting("draft")?;
        if draft.is_some_and(|d| d.as_str().is_none_or(|d| !d.is_empty())) {
            return Ok(false);
        }
        let untouched = |p: &Persona| {
            matches!(p.name.as_str(), "" | "User")
                && p.title.is_empty()
                && p.description.is_empty()
                && p.lorebook == 0
                && p.characters.is_empty()
        };
        let personas = self.personas()?;
        if personas.len() > 1 || !personas.iter().all(untouched) {
            return Ok(false);
        }
        let settings = self.setting(config::SETTINGS)?.unwrap_or_default();
        Ok(settings
            .as_object()
            .is_none_or(|all| all.iter().all(|(k, v)| harmless(k, v))))
    }
}

/// Replaces the data at `live`, opened with `key`, by the backup at `backup`, keeping the API keys
/// its connections still use. The new file is built beside it and renamed into place: until
/// then, and if anything fails, the data stays as it was.
pub(crate) fn restore(live: &Path, key: &[u8; KEY_BYTES], backup: &Path) -> Result<()> {
    let source = open_backup(backup)?;
    let settings = backup_settings(&source)?;
    let keys = live_secrets(live, key, &settings);
    let building = Removed(beside(live, "restoring"));
    remove_file(&building.0)?;
    let target = Db::open(&building.0, options(key))?;
    source.copy_to(&target)?;
    drop(source);
    target.write(|tx| {
        tx.delete_table(SECRETS.name())?;
        let mut secrets = tx.open(SECRETS)?;
        for (name, value) in &keys {
            secrets.insert(name.as_str(), value.as_str())?;
        }
        Ok(())
    })?;
    drop(target);
    fs::rename(&building.0, live)?;
    if let Some(dir) = live.parent() {
        fs::File::open(dir)?.sync_all()?;
    }
    Ok(())
}

/// Fails unless `backup` is a sound backup this version can restore.
pub(crate) fn check_backup(backup: &Path) -> Result<()> {
    backup_settings(&open_backup(backup)?).map(drop)
}

fn open_backup(backup: &Path) -> Result<Db> {
    let not_ours =
        |e: &dyn std::fmt::Display| Error::Invalid(format!("this isn't a LeanTavern backup ({e})"));
    let source = Db::open(backup, Options::default()).map_err(|e| not_ours(&e))?;
    source.check_integrity()?;
    match source.read(check_tables)? {
        Some(SCHEMA_VERSION) => Ok(source),
        Some(v) if v > SCHEMA_VERSION => Err(Error::Invalid(
            "the backup is from a newer LeanTavern: update the app first".into(),
        )),
        Some(_) => Err(Error::Invalid(
            "the backup is from an older LeanTavern this one can't read".into(),
        )),
        None => Err(not_ours(&"no LeanTavern data in it")),
    }
}

/// Removes what a restore cut short left beside `live`.
pub(crate) fn tidy(live: &Path) -> Result<()> {
    remove_file(&beside(live, "restoring"))
}

/// The schema version, `None` when the file holds none of the app's data, or tables the app
/// doesn't know.
fn check_tables(rx: &ReadTxn) -> tachyon_db::Result<Option<u64>> {
    let tables = rx.list_tables()?;
    if !tables.iter().any(|t| t == META.name())
        || tables.iter().any(|t| !TABLES.contains(&t.as_str()))
    {
        return Ok(None);
    }
    rx.open(META)?.get("version")
}

fn backup_settings(db: &Db) -> Result<Value> {
    let settings = db.read(|rx| match rx.open(SETTINGS)?.get_ref(config::SETTINGS)? {
        Some(raw) => Ok(decode::<Value>(raw.value()?)),
        None => Ok(Some(Value::Object(serde_json::Map::new()))),
    })?;
    settings
        .filter(Value::is_object)
        .filter(config::valid_profiles)
        .ok_or_else(|| Error::Invalid("invalid backup settings".into()))
}

/// The API keys kept at `live`. None when it doesn't open: a restore may be what mends it.
fn live_secrets(
    live: &Path,
    key: &[u8; KEY_BYTES],
    restored: &Value,
) -> Vec<(String, Zeroizing<String>)> {
    let read = || -> Result<Vec<(String, Zeroizing<String>)>> {
        let db = Db::open(live, options(key))?;
        let current = backup_settings(&db)?;
        let original = config::profile_secrets(&current);
        let requested = config::profile_secrets(restored);
        Ok(db.read(|rx| {
            let secrets = rx.open(SECRETS)?;
            let mut kept = Vec::new();
            for (name, url) in original {
                if url.is_some()
                    && requested.get(&name) == Some(&url)
                    && let Some(value) = secrets.get(name.as_str())?
                {
                    kept.push((name, Zeroizing::new(value)));
                }
            }
            Ok(kept)
        })?)
    };
    if live.exists() {
        read().unwrap_or_default()
    } else {
        Vec::new()
    }
}

fn harmless(key: &str, value: &Value) -> bool {
    if key == "api.profiles" {
        // The empty connection the app makes on its first start.
        let blank = |p: &Value, field: &str| {
            p.get(field)
                .and_then(Value::as_str)
                .is_none_or(|s| s.trim().is_empty())
        };
        return value.as_array().is_some_and(|all| {
            all.iter().all(|p| {
                [
                    "url",
                    "model",
                    "key",
                    "include_body",
                    "exclude_body",
                    "include_headers",
                ]
                .iter()
                .all(|f| blank(p, f))
                    && p.get("keys")
                        .and_then(Value::as_array)
                        .is_none_or(Vec::is_empty)
            })
        });
    }
    HARMLESS.iter().any(|h| match h.strip_suffix('.') {
        Some(_) => key.starts_with(h),
        None => key == *h,
    })
}

/// `path` with `.suffix` added to its name.
fn beside(path: &Path, suffix: &str) -> PathBuf {
    let mut name = path.as_os_str().to_owned();
    name.push(".");
    name.push(suffix);
    PathBuf::from(name)
}

fn remove_file(path: &Path) -> Result<()> {
    match fs::remove_file(path) {
        Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(e.into()),
        _ => Ok(()),
    }
}

/// A file removed when this goes, whatever happened.
struct Removed(PathBuf);

impl Drop for Removed {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}
