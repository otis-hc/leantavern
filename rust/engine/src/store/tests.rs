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
