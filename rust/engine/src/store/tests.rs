use super::*;
use rand::RngExt;
use rand::seq::IndexedRandom;
use serde_json::json;
use std::path::Path;

fn random_text(rng: &mut impl rand::Rng, len: usize) -> String {
    (0..len)
        .map(|_| rng.random_range('\u{20}'..='\u{2fff}'))
        .collect()
}

#[test]
fn records_survive_reopen_and_need_the_key() {
    let mut rng = rand::rng();
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("t.tdb");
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
    drop(store);

    let raw = std::fs::read(&path).unwrap();
    assert!(!raw.windows(secret.len()).any(|w| w == secret.as_bytes()));
    let wrong: [u8; KEY_BYTES] = rng.random();
    assert!(Store::open(&path, &wrong).is_err());
}

#[test]
fn a_branch_copies_the_chat_up_to_the_message() {
    let mut rng = rand::rng();
    let dir = tempfile::tempdir().unwrap();
    let store = Store::open(&dir.path().join("t.tdb"), &rng.random()).unwrap();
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
    assert_eq!(store.message_count(chat_id).unwrap(), 0);
}

#[test]
fn a_failed_step_fails_the_whole_change() {
    let mut rng = rand::rng();
    let dir = tempfile::tempdir().unwrap();
    let store = Store::open(&dir.path().join("t.tdb"), &rng.random()).unwrap();
    let kept = random_text(&mut rng, 20);
    store.save_lorebook(0, &kept).unwrap();
    let fail = || Error::Invalid(String::new());

    // An inner failure the outer step swallows still takes everything back.
    let swallowed = store.atomic(|| {
        store.save_lorebook(0, &random_text(&mut rng, 20))?;
        let inner = store.atomic(|| {
            store.save_lorebook(0, &random_text(&mut rng, 20))?;
            Err::<(), _>(fail())
        });
        assert!(inner.is_err());
        Ok(())
    });
    assert!(swallowed.is_err());
    let failed = store.atomic(|| {
        store.save_lorebook(0, &random_text(&mut rng, 20))?;
        Err::<(), _>(fail())
    });
    assert!(failed.is_err());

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
    let path = dir.path().join("future.tdb");
    let key: [u8; KEY_BYTES] = rng.random();
    Store::open(&path, &key)
        .unwrap()
        .write(|tx| Ok(tx.open(META)?.insert("version", SCHEMA_VERSION + 1)?))
        .unwrap();

    let error = Store::open(&path, &key).err().unwrap().to_string();
    assert!(error.contains("newer than supported"), "{error}");
}

#[test]
fn records_are_stored_packed() {
    let mut rng = rand::rng();
    let dir = tempfile::tempdir().unwrap();
    let store = Store::open(&dir.path().join("t.tdb"), &rng.random()).unwrap();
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
    let stored = store
        .read(|tx| {
            Ok(tx
                .open(MESSAGES.items)?
                .get_ref((chat_id, id))?
                .unwrap()
                .value_len())
        })
        .unwrap();
    assert!(
        usize::try_from(stored).unwrap() < text.len() / 2,
        "{stored} of {}",
        text.len()
    );
}

fn random_bytes(rng: &mut impl rand::Rng) -> Vec<u8> {
    (0..rng.random_range(1..200))
        .map(|_| rng.random())
        .collect()
}

/// What the app can see of the store, to compare before and after a scan.
fn snapshot(store: &Store) -> String {
    let mut out = serde_json::to_string(&store.characters().unwrap()).unwrap();
    for c in store.characters().unwrap() {
        out += &serde_json::to_string(&store.character(c.id).unwrap()).unwrap();
        for chat in store.chats(c.id).unwrap() {
            out += &serde_json::to_string(&chat).unwrap();
            out +=
                &serde_json::to_string(&store.messages(chat.id, usize::MAX, 0).unwrap()).unwrap();
            out += &serde_json::to_string(&store.extensions(chat.id).unwrap()).unwrap();
        }
    }
    out += &serde_json::to_string(&store.personas().unwrap()).unwrap();
    for book in store.lorebooks().unwrap() {
        out += &serde_json::to_string(&store.entries(book.id).unwrap()).unwrap();
    }
    out += &serde_json::to_string(&store.images(0, "", false, usize::MAX).unwrap()).unwrap();
    out
}

#[test]
fn broken_records_are_dropped_on_sight_and_deleted() {
    let mut rng = rand::rng();
    let dir = tempfile::tempdir().unwrap();
    let store = Store::open(&dir.path().join("t.tdb"), &rng.random()).unwrap();
    let character_id = store.save_character(&Character::default()).unwrap();
    let chat_id = store.create_chat(character_id, "").unwrap();
    let message = |text: String| Message {
        chat_id,
        swipes: vec![text],
        ..Default::default()
    };
    let kept = store
        .save_message(&message(random_text(&mut rng, 40)))
        .unwrap();
    let broken = store.save_message(&message(String::new())).unwrap();
    let summary = random_text(&mut rng, 30);
    let noted = json!({
        "chat_id": chat_id,
        "swipes": [random_text(&mut rng, 40), random_text(&mut rng, 40)],
        "marks": [{"summary": summary}, 7],
    });
    let raw = |id: i64, data: &[u8]| {
        store
            .write(|tx| Ok(tx.open(MESSAGES.items)?.insert((chat_id, id), data)?))
            .unwrap();
    };
    raw(broken, &random_bytes(&mut rng));
    let noted_id = store.save_message(&message(String::new())).unwrap();
    raw(noted_id, &pack(&noted.to_string()).unwrap());

    let ids: Vec<i64> = store
        .messages(chat_id, usize::MAX, 0)
        .unwrap()
        .iter()
        .map(|m| m.id)
        .collect();
    assert_eq!(ids, [kept, noted_id]);
    // A mark that doesn't read is left empty, keeping the others in place.
    let marks = store.message(noted_id).unwrap().marks;
    let summaries: Vec<&str> = marks.iter().map(|k| k.summary.as_str()).collect();
    assert_eq!(summaries, [summary.as_str(), ""]);
    assert!(store.message(broken).is_err());
    let gone = store
        .read(|tx| Ok(tx.open(MESSAGES.parents)?.contains_key(broken)?))
        .unwrap();
    assert!(!gone);
}

/// A few characters with a few chats each, every chat with messages and a summary; returns the
/// messages' ids.
fn random_chats(store: &Store, rng: &mut impl rand::Rng) -> Vec<i64> {
    let mut message_ids = Vec::new();
    for _ in 0..rng.random_range(1..4) {
        let character_id = store
            .save_character(&Character {
                name: random_text(rng, 10),
                tags: vec![random_text(rng, 5)],
                ..Default::default()
            })
            .unwrap();
        for _ in 0..rng.random_range(1..4) {
            let chat_id = store.create_chat(character_id, "").unwrap();
            for _ in 0..rng.random_range(1..10) {
                let m = Message {
                    chat_id,
                    is_user: rng.random(),
                    swipes: vec![random_text(rng, 80)],
                    ..Default::default()
                };
                message_ids.push(store.save_message(&m).unwrap());
            }
            let state = ext::State {
                summary: random_text(rng, 30),
                notice: String::new(),
            };
            store.set_extensions(chat_id, &state).unwrap();
        }
    }
    message_ids
}

#[test]
fn a_scan_removes_only_what_is_broken_or_stray() {
    let mut rng = rand::rng();
    let dir = tempfile::tempdir().unwrap();
    let store = Store::open(&dir.path().join("t.tdb"), &rng.random()).unwrap();
    let message_ids = random_chats(&store, &mut rng);
    let persona = store
        .save_persona(&Persona {
            name: random_text(&mut rng, 10),
            ..Default::default()
        })
        .unwrap();
    let book = store.save_lorebook(0, &random_text(&mut rng, 10)).unwrap();
    for _ in 0..rng.random_range(1..5) {
        let entry = LoreEntry {
            book_id: book,
            content: random_text(&mut rng, 60),
            ..Default::default()
        };
        store.save_entry(&entry).unwrap();
    }
    let image = Clean {
        png: random_bytes(&mut rng),
        thumb: random_bytes(&mut rng),
        width: 1,
        height: 1,
    };
    let info = ImageInfo {
        prompt: random_text(&mut rng, 20),
        ..Default::default()
    };
    store.add_image(&info, &image).unwrap();
    store
        .set_avatar(Owner::Persona, persona, Some(&image))
        .unwrap();
    let sound = snapshot(&store);

    // One of each kind of junk, all written past the store's own checks.
    let gone = rng.random_range(1000..2000);
    let junk = random_bytes(&mut rng);
    let message = *message_ids.choose(&mut rng).unwrap();
    let chat = store.message(message).unwrap().chat_id;
    // Repaired, it's the record as it was stored.
    let stored = store
        .read(|tx| {
            unpack(
                tx.open(MESSAGES.items)?
                    .get_ref((chat, message))?
                    .unwrap()
                    .value()?,
            )
        })
        .unwrap();
    let mut padded: serde_json::Value = serde_json::from_str(&stored).unwrap();
    padded
        .as_object_mut()
        .unwrap()
        .insert("unknown".into(), json!(random_text(&mut rng, 10)));
    store
        .write(|tx| {
            tx.open(TableDef::<i64, [u8]>::new("left_over"))?
                .insert(1, junk.as_slice())?;
            tx.open(SETTINGS)?.insert("junk", junk.as_slice())?;
            tx.open(PERSONAS)?.insert(gone, junk.as_slice())?;
            tx.open(CHARACTER_THUMBS)?.insert(gone, junk.as_slice())?;
            tx.open(CHAT_EXTENSIONS)?.insert(gone, junk.as_slice())?;
            tx.open(IMAGE_THUMBS)?.insert(gone, junk.as_slice())?;
            tx.open(MESSAGES.items)?
                .insert((gone, gone), pack_json(&Message::default())?.as_slice())?;
            tx.open(ENTRIES.parents)?.insert(gone, book)?;
            tx.open(MESSAGES.items)?
                .insert((chat, message), pack(&padded.to_string())?.as_slice())?;
            Ok(())
        })
        .unwrap();

    let scan = store.scan().unwrap();
    assert_eq!((scan.removed, scan.repaired), (8, 1));
    assert_eq!(snapshot(&store), sound);
    let again = store.scan().unwrap();
    assert_eq!((again.removed, again.repaired), (0, 0));
}

/// A store at `dir/name` holding random chats, a persona, a lorebook, an image, and a connection
/// whose key is `secret`.
fn random_store(dir: &Path, name: &str, secret: &str, rng: &mut impl rand::Rng) -> Store {
    let store = Store::open(&dir.join(name), &rng.random()).unwrap();
    random_chats(&store, rng);
    store
        .save_persona(&Persona {
            name: random_text(rng, 10),
            ..Default::default()
        })
        .unwrap();
    let book = store.save_lorebook(0, &random_text(rng, 10)).unwrap();
    let entry = LoreEntry {
        book_id: book,
        content: random_text(rng, 60),
        ..Default::default()
    };
    store.save_entry(&entry).unwrap();
    let image = Clean {
        png: random_bytes(rng),
        thumb: random_bytes(rng),
        width: 1,
        height: 1,
    };
    store.add_image(&ImageInfo::default(), &image).unwrap();
    let profiles =
        json!({"api.profiles": [{"id": "p1", "url": "http://127.0.0.1/v1", "key": "k1"}]});
    store
        .set_setting(crate::config::SETTINGS, &profiles)
        .unwrap();
    store.set_secret("api.key.k1", secret).unwrap();
    store
}

#[test]
fn a_backup_restores_everything_but_the_api_keys() {
    let mut rng = rand::rng();
    let dir = tempfile::tempdir().unwrap();
    let (old_key, new_key) = (random_text(&mut rng, 30), random_text(&mut rng, 30));
    let source = random_store(dir.path(), "old.tdb", &old_key, &mut rng);
    let backup = dir.path().join("backup");
    source.backup(&backup).unwrap();
    let raw = std::fs::read(&backup).unwrap();
    assert!(!raw.windows(old_key.len()).any(|w| w == old_key.as_bytes()));

    // Another install with data of its own and the same connection: its key stays.
    let live = dir.path().join("live.tdb");
    let key: [u8; KEY_BYTES] = rng.random();
    let fresh = Store::open(&live, &key).unwrap();
    fresh
        .save_persona(&Persona {
            name: "User".into(),
            ..Default::default()
        })
        .unwrap();
    assert!(fresh.fresh().unwrap());
    random_chats(&fresh, &mut rng);
    let mut settings = source.setting(crate::config::SETTINGS).unwrap().unwrap();
    fresh
        .set_setting(crate::config::SETTINGS, &settings)
        .unwrap();
    fresh.set_secret("api.key.k1", &new_key).unwrap();
    assert!(!fresh.fresh().unwrap());
    let before = snapshot(&fresh);
    drop(fresh);

    std::fs::write(dir.path().join("junk"), random_bytes(&mut rng)).unwrap();
    assert!(restore(&live, &key, &dir.path().join("junk")).is_err());
    assert_eq!(snapshot(&Store::open(&live, &key).unwrap()), before);

    restore(&live, &key, &backup).unwrap();
    let restored = Store::open(&live, &key).unwrap();
    assert_eq!(snapshot(&restored), snapshot(&source));
    assert_eq!(
        restored.secret("api.key.k1").unwrap().as_deref(),
        Some(&new_key)
    );

    // A second profile must not redirect a previously saved key.
    drop(restored);
    settings
        .get_mut("api.profiles")
        .unwrap()
        .as_array_mut()
        .unwrap()
        .push(json!({"id": "p2", "url": "https://other.invalid", "keys": [{"id": "k1"}]}));
    source
        .set_setting(crate::config::SETTINGS, &settings)
        .unwrap();
    let changed = dir.path().join("changed");
    source.backup(&changed).unwrap();
    restore(&live, &key, &changed).unwrap();
    assert!(
        Store::open(&live, &key)
            .unwrap()
            .secret("api.key.k1")
            .unwrap()
            .is_none()
    );
}

#[test]
fn malformed_connection_lists_are_rejected_before_restore() {
    let dir = tempfile::tempdir().unwrap();
    let key = rand::rng().random();
    let store = Store::open(&dir.path().join("live"), &key).unwrap();
    store
        .set_setting(
            crate::config::SETTINGS,
            &json!({"api.profiles": [{"keys": [null]}]}),
        )
        .unwrap();
    let path = dir.path().join("backup");
    store.backup(&path).unwrap();
    assert!(check_backup(&path).is_err());
}

#[test]
fn ids_are_never_reused_and_a_scan_cuts_links_to_what_is_gone() {
    let mut rng = rand::rng();
    let dir = tempfile::tempdir().unwrap();
    let store = Store::open(&dir.path().join("t.tdb"), &rng.random()).unwrap();
    let book = store.save_lorebook(0, &random_text(&mut rng, 10)).unwrap();
    let character = Character {
        name: random_text(&mut rng, 10),
        world: book,
        ..Default::default()
    };
    let id = store.save_character(&character).unwrap();
    store.delete_lorebook(book).unwrap();
    assert!(store.save_lorebook(0, &random_text(&mut rng, 10)).unwrap() > book);
    assert_eq!(store.character(id).unwrap().world, book);

    store.scan().unwrap();
    assert_eq!(store.character(id).unwrap().world, 0);
}

#[test]
fn a_search_finds_chats_by_the_words_in_them() {
    let mut rng = rand::rng();
    let dir = tempfile::tempdir().unwrap();
    let store = Store::open(&dir.path().join("t.tdb"), &rng.random()).unwrap();
    let ids = random_chats(&store, &mut rng);
    let target = store.message(*ids.choose(&mut rng).unwrap()).unwrap();
    let query: String = target.text().chars().skip(10).take(20).collect();
    let later = store
        .messages(target.chat_id, usize::MAX, 0)
        .unwrap()
        .iter()
        .filter(|m| m.id > target.id)
        .count();

    let found = store.search(&query, 0).unwrap();
    let hit = found.iter().find(|f| f.chat.id == target.chat_id).unwrap();
    assert!(hit.message_id >= target.id && hit.after <= later);
    assert!(
        store
            .search(&format!("{query} {}", random_text(&mut rng, 30)), 0)
            .unwrap()
            .is_empty()
    );

    // Names count too, whatever their case.
    let name: String = (0..12).map(|_| rng.random_range('a'..='z')).collect();
    store.rename_chat(target.chat_id, &name).unwrap();
    let by_name = store.search(&name.to_uppercase(), 0).unwrap();
    assert_eq!(
        by_name.iter().map(|f| f.chat.id).collect::<Vec<_>>(),
        [target.chat_id]
    );
}

#[test]
fn a_saved_chat_leads_whatever_state_the_recency_counter_is_in() {
    let mut rng = rand::rng();
    let dir = tempfile::tempdir().unwrap();
    let store = Store::open(&dir.path().join("t.tdb"), &rng.random()).unwrap();
    random_chats(&store, &mut rng);
    random_chats(&store, &mut rng);
    let chats = store.recent_chats(usize::MAX, &[]).unwrap();
    let send = |chat: i64| {
        let m = Message {
            chat_id: chat,
            swipes: vec![random_text(&mut rand::rng(), 20)],
            ..Default::default()
        };
        store.save_message(&m).unwrap();
        assert_eq!(
            store.recent_chats(1, &[]).unwrap().first().unwrap().id,
            chat
        );
    };

    // A database from before the counter was kept.
    store
        .write(|tx| Ok(tx.open(META)?.remove(LAST_USED)?))
        .unwrap();
    send(chats.last().unwrap().id);

    // One left behind the chats' own is caught up by a scan.
    store
        .write(|tx| Ok(tx.open(META)?.insert(LAST_USED, 0)?))
        .unwrap();
    assert_eq!(store.scan().unwrap().repaired, 1);
    send(chats.first().unwrap().id);
}

#[test]
fn a_retag_changes_only_the_cards_with_the_tag() {
    let mut rng = rand::rng();
    let dir = tempfile::tempdir().unwrap();
    let store = Store::open(&dir.path().join("t.tdb"), &rng.random()).unwrap();
    let (from, to, other) = (
        random_text(&mut rng, 8),
        random_text(&mut rng, 8),
        random_text(&mut rng, 8),
    );
    let tagged = rng.random_range(1..6);
    for n in 0..tagged + rng.random_range(1..6) {
        let tags = if n < tagged {
            vec![from.clone(), other.clone()]
        } else {
            vec![other.clone()]
        };
        let c = Character {
            name: random_text(&mut rng, 10),
            tags,
            ..Default::default()
        };
        store.save_character(&c).unwrap();
    }

    assert_eq!(store.retag(&from, Some(&to)).unwrap(), tagged);
    let mut expected = vec![other.clone(), to.clone()];
    expected.sort();
    assert_eq!(store.tags().unwrap(), expected);
    assert_eq!(store.retag(&to, None).unwrap(), tagged);
    assert_eq!(store.tags().unwrap(), [other]);
}
