//! The requests answered from the database alone, one function per area.

use crate::config::{Config, key_secret, persona};
use crate::error::{Error, Result};
use crate::model::{Character, LoreEntry, Message, Persona};
use crate::prompt;
use crate::store::{Owner, Store};
use crate::transfer;
use glomar::zeroize::Zeroizing;
use serde::Deserialize;
use serde::de::DeserializeOwned;
use serde_json::{Value, json};

/// Messages loaded per page.
const PAGE: usize = 100;
/// Gallery images listed per page.
const IMAGE_PAGE: usize = 60;

pub(crate) fn handle(store: &Store, method: &str, args: &Value) -> Result<Value> {
    match method.split_once('.').map_or(method, |(area, _)| area) {
        "app" => app(store, method),
        "settings" | "secrets" | "tokens" | "presets" => settings(store, method, args),
        "characters" | "chats" => characters(store, method, args),
        "messages" => messages(store, method, args),
        "personas" => personas(store, method, args),
        "lorebooks" | "lore" => lore(store, method, args),
        "images" | "avatar" => images(store, method, args),
        "ext" | "dice" => crate::ext::handle(store, method, args),
        _ => Err(unknown(method)),
    }
}

fn app(store: &Store, method: &str) -> Result<Value> {
    match method {
        "app.bootstrap" => Ok(json!({
            "characters": with_avatars(store, Owner::Character, json!(store.characters()?))?,
            "personas": with_avatars(store, Owner::Persona, json!(store.personas()?))?,
            "lorebooks": store.lorebooks()?,
        })),
        _ => Err(unknown(method)),
    }
}

fn settings(store: &Store, method: &str, args: &Value) -> Result<Value> {
    Ok(match method {
        "settings.get" => store
            .setting(&arg::<Key>(args)?.key)?
            .unwrap_or(Value::Null),
        "settings.set" => {
            let a: KeyValue = arg(args)?;
            store.set_setting(&a.key, &a.value)?;
            Value::Null
        }
        "secrets.set" => {
            let a: Secret = arg(args)?;
            let api_key = a
                .key
                .strip_prefix("api.key.")
                .and_then(key_secret)
                .is_some();
            if !api_key {
                return Err(Error::Invalid(format!("unknown secret {}", a.key)));
            }
            store.set_secret(&a.key, a.value.trim())?;
            Value::Null
        }
        "secrets.has" => json!(store.secret(&arg::<Key>(args)?.key)?.is_some()),
        "tokens.count" => {
            let a: Texts = arg(args)?;
            let counts: Vec<usize> = a.texts.iter().map(|t| prompt::count_tokens(t)).collect();
            json!(counts)
        }
        "presets.import" => {
            let a: Import = arg(args)?;
            transfer::import_preset(store, &a.name, &a.data)?
        }
        "presets.export" => transfer::export_preset(store, &arg::<Name>(args)?.name)?,
        _ => return Err(unknown(method)),
    })
}

fn characters(store: &Store, method: &str, args: &Value) -> Result<Value> {
    Ok(match method {
        "characters.list" => with_avatars(store, Owner::Character, json!(store.characters()?))?,
        "characters.tags" => json!(store.tags()?),
        "characters.retag" => {
            let a: Retag = arg(args)?;
            json!(store.retag(&a.from, a.to.as_deref())?)
        }
        "characters.get" => {
            with_avatars(store, Owner::Character, json!(store.character(id(args)?)?))?
        }
        "characters.save" => {
            let c: Character = arg(args)?;
            json!(store.atomic(|| {
                let id = store.save_character(&c)?;
                if c.id != 0 {
                    sync_greetings(store, id)?;
                }
                Ok(id)
            })?)
        }
        "characters.delete" => {
            store.delete_character(id(args)?)?;
            Value::Null
        }
        "chats.list" => json!(store.chats(id(args)?)?),
        "chats.open" => {
            let character_id = id(args)?;
            match store.latest_chat(character_id)? {
                Some(chat) => json!(chat),
                None => json!(new_chat(store, character_id)?),
            }
        }
        "chats.load" => {
            let a: LoadChat = arg(args)?;
            let (character_id, chat_id) = if let Some(chat_id) = a.chat_id {
                (store.chat_character(chat_id)?, chat_id)
            } else if let Some(character_id) = a.character_id {
                let chat_id = match store.latest_chat(character_id)? {
                    Some(chat) => chat,
                    None => new_chat(store, character_id)?,
                };
                (character_id, chat_id)
            } else {
                return Err(Error::Invalid("chat_id or character_id is required".into()));
            };
            json!({
                "character": store.character(character_id)?,
                "chat_id": chat_id,
                "messages": store.messages(chat_id, a.limit.unwrap_or(PAGE), 0)?,
                "parent": store.chat_parent(chat_id)?,
                "persona": for_chat(store, chat_id)?,
            })
        }
        "chats.create" => json!(new_chat(store, id(args)?)?),
        "chats.branch" => json!(branch_chat(store, id(args)?)?),
        "chats.parent" => json!(store.chat_parent(id(args)?)?),
        "chats.search" => {
            let a: Search = arg(args)?;
            json!(store.search(&a.query, a.character_id)?)
        }
        "chats.recent" => {
            let a: Recent = arg(args)?;
            json!(store.recent_chats(a.max, &a.pinned)?)
        }
        "chats.rename" => {
            let a: Named = arg(args)?;
            store.rename_chat(a.id, &a.name)?;
            Value::Null
        }
        "chats.delete" => {
            store.delete_chat(id(args)?)?;
            Value::Null
        }
        "chats.lock_persona" => {
            let a: LockPersona = arg(args)?;
            store.lock_chat_persona(a.chat_id, a.persona_id)?;
            Value::Null
        }
        _ => return Err(unknown(method)),
    })
}

fn messages(store: &Store, method: &str, args: &Value) -> Result<Value> {
    let mut m = match method {
        "messages.list" => {
            let a: Page = arg(args)?;
            return Ok(json!(store.messages(
                a.chat_id,
                a.limit.unwrap_or(PAGE),
                a.before
            )?));
        }
        "messages.delete" => {
            store.delete_message(id(args)?)?;
            return Ok(Value::Null);
        }
        "messages.move" => {
            let a: Move = arg(args)?;
            return Ok(json!(store.move_message(a.id, a.up)?));
        }
        "messages.send" => {
            let a: Send = arg(args)?;
            Message {
                chat_id: a.chat_id,
                name: persona(store)?.name,
                is_user: true,
                swipes: vec![a.text],
                ..Default::default()
            }
        }
        "messages.edit" => {
            let a: Edit = arg(args)?;
            let mut m = store.message(a.id)?;
            if let Some(text) = m.swipes.get_mut(m.swipe_id) {
                *text = a.text;
            } else {
                m.push_swipe(a.text);
            }
            m
        }
        "messages.delete_swipe" => {
            let a: SwipeTo = arg(args)?;
            let mut m = store.message(a.id)?;
            if !m.remove_swipe(a.swipe_id) {
                return Err(Error::Invalid("no other swipe".into()));
            }
            m
        }
        "messages.hide" => {
            let a: Hide = arg(args)?;
            let mut m = store.message(a.id)?;
            m.is_system = a.hidden;
            m
        }
        "messages.rename_user" => {
            let chat_id = id(args)?;
            return Ok(json!(
                store.rename_user_messages(chat_id, &persona(store)?.name)?
            ));
        }
        "messages.swipe" => {
            let a: SwipeTo = arg(args)?;
            let mut m = store.message(a.id)?;
            if a.swipe_id >= m.swipes.len() {
                return Err(Error::Invalid("no such swipe".into()));
            }
            m.swipe_id = a.swipe_id;
            store.select_swipe(&m)?;
            return Ok(json!(m));
        }
        _ => return Err(unknown(method)),
    };
    m.id = store.save_message(&m)?;
    Ok(json!(m))
}

fn personas(store: &Store, method: &str, args: &Value) -> Result<Value> {
    Ok(match method {
        "personas.list" => with_avatars(store, Owner::Persona, json!(store.personas()?))?,
        "personas.for_chat" => for_chat(store, id(args)?)?,
        "personas.save" => json!(store.save_persona(&arg::<Persona>(args)?)?),
        "personas.delete" => {
            store.delete_persona(id(args)?)?;
            Value::Null
        }
        _ => return Err(unknown(method)),
    })
}

fn lore(store: &Store, method: &str, args: &Value) -> Result<Value> {
    Ok(match method {
        "lorebooks.list" => json!(store.lorebooks()?),
        "lorebooks.save" => {
            let a: Named = arg(args)?;
            json!(store.save_lorebook(a.id, &a.name)?)
        }
        "lorebooks.duplicate" => {
            let a: Named = arg(args)?;
            json!(store.duplicate_lorebook(a.id, &a.name)?)
        }
        "lorebooks.delete" => {
            store.delete_lorebook(id(args)?)?;
            Value::Null
        }
        "lorebooks.import" => {
            let a: Import = arg(args)?;
            json!(transfer::import_lorebook(store, &a.name, &a.data)?)
        }
        "lorebooks.export" => transfer::export_lorebook(store, id(args)?)?,
        "lore.entries" => json!(store.entries(id(args)?)?),
        "lore.save" => json!(store.save_entry(&arg::<LoreEntry>(args)?)?),
        "lore.delete" => {
            store.delete_entry(id(args)?)?;
            Value::Null
        }
        _ => return Err(unknown(method)),
    })
}

/// A chat opened with the character's greeting (alternate greetings as its swipes), marked
/// pristine until anything else is written to it.
fn new_chat(store: &Store, character_id: i64) -> Result<i64> {
    let c = store.character(character_id)?;
    let greetings = greetings(&c, &persona(store)?.name);
    store.atomic(|| {
        let chat = store.create_chat(character_id, "")?;
        if !greetings.is_empty() {
            let greeting = Message {
                chat_id: chat,
                name: c.name,
                swipes: greetings,
                ..Default::default()
            };
            store.save_message(&greeting)?;
        }
        store.mark_pristine(chat)?;
        Ok(chat)
    })
}

/// The first message and the alternate greetings, macros filled in for `user`.
fn greetings(c: &Character, user: &str) -> Vec<String> {
    std::iter::once(&c.first_mes)
        .chain(&c.alternate_greetings)
        .filter(|g| !g.trim().is_empty())
        .map(|g| prompt::macros(g, &c.name, user))
        .collect()
}

/// After a card changes: its pristine chats get the new greetings, for the persona each one uses.
fn sync_greetings(store: &Store, character_id: i64) -> Result<()> {
    let c = store.character(character_id)?;
    let current = persona(store)?.name;
    for chat in store.pristine_chats(character_id)? {
        let locked = store.chat_persona(chat)?;
        let user = match store.persona(locked)? {
            Some(p) if locked != 0 && !p.name.is_empty() => p.name,
            _ => current.clone(),
        };
        store.sync_greeting(chat, &c.name, greetings(&c, &user))?;
    }
    Ok(())
}

/// A branch of the chat up to `message_id`, named "<chat> - Branch #<n>",
/// the first free `n`, with any earlier branch suffix taken off.
fn branch_chat(store: &Store, message_id: i64) -> Result<i64> {
    let chat_id = store.message(message_id)?.chat_id;
    let chats = store.chats(store.chat_character(chat_id)?)?;
    let title = chats.iter().find(|c| c.id == chat_id).map_or_default(|c| {
        if c.name.is_empty() {
            format!("Chat #{}", c.number)
        } else {
            c.name.clone()
        }
    });
    let base = match title.rsplit_once(" - Branch #") {
        Some((base, n)) if !n.is_empty() && n.bytes().all(|b| b.is_ascii_digit()) => base,
        _ => &title,
    };
    let name = (1..=chats.len().saturating_add(1))
        .map(|n| format!("{base} - Branch #{n}"))
        .find(|name| chats.iter().all(|c| c.name != *name))
        .unwrap_or_default();
    store.branch_chat(message_id, &name)
}

/// The persona a chat opens with: the one locked to it, else those locked to its character (more
/// than one: the app asks), else the default persona; `source` says which.
fn for_chat(store: &Store, chat_id: i64) -> Result<Value> {
    let locked = store.chat_persona(chat_id)?;
    if locked != 0 && store.persona(locked)?.is_some() {
        return Ok(json!({ "source": "chat", "personas": [locked] }));
    }
    let character = store.chat_character(chat_id)?;
    let connected: Vec<i64> = store
        .personas()?
        .into_iter()
        .filter(|p| p.characters.contains(&character))
        .map(|p| p.id)
        .collect();
    if !connected.is_empty() {
        return Ok(json!({ "source": "character", "personas": connected }));
    }
    let default = Config::load(store)?.whole("persona.default", 0, 0, i64::MAX);
    if default != 0 && store.persona(default)?.is_some() {
        return Ok(json!({ "source": "default", "personas": [default] }));
    }
    Ok(json!({ "source": "", "personas": [] }))
}

fn images(store: &Store, method: &str, args: &Value) -> Result<Value> {
    Ok(match method {
        "images.list" => {
            let a: Gallery = arg(args)?;
            json!(store.images(a.before, a.query.trim(), a.fav, IMAGE_PAGE)?)
        }
        "images.usage" => {
            let (count, bytes) = store.images_usage()?;
            json!({ "count": count, "bytes": bytes })
        }
        "images.fav" => {
            let a: Fav = arg(args)?;
            store.set_image_fav(a.id, a.fav)?;
            Value::Null
        }
        "images.delete" => {
            store.delete_images(&arg::<Ids>(args)?.ids)?;
            Value::Null
        }
        "avatar.remove" => {
            let a: Whose = arg(args)?;
            store.set_avatar(a.owner, a.id, None)?;
            Value::Null
        }
        _ => return Err(unknown(method)),
    })
}

/// `records` (one or a list) with `"avatar"`, the app's key to load it by, on those that have one.
fn with_avatars(store: &Store, owner: Owner, mut records: Value) -> Result<Value> {
    let ids = store.with_avatars(owner)?;
    let mut tag = |record: &mut Value| {
        let id = record.get("id").and_then(Value::as_i64).unwrap_or(0);
        if let Some(fields) = record
            .as_object_mut()
            .filter(|_| ids.binary_search(&id).is_ok())
        {
            fields.insert("avatar".into(), json!(owner.key(id)));
        }
    };
    match &mut records {
        Value::Array(list) => list.iter_mut().for_each(&mut tag),
        record => tag(record),
    }
    Ok(records)
}

fn unknown(method: &str) -> Error {
    Error::Invalid(format!("unknown method {method}"))
}

pub(crate) fn arg<T: DeserializeOwned>(args: &Value) -> Result<T> {
    T::deserialize(args).map_err(|e| Error::Invalid(format!("bad arguments: {e}")))
}

fn id(args: &Value) -> Result<i64> {
    Ok(arg::<Id>(args)?.id)
}

#[derive(Deserialize)]
struct Gallery {
    /// List from below this id; 0: from the newest.
    #[serde(default)]
    before: i64,
    #[serde(default)]
    query: String,
    #[serde(default)]
    fav: bool,
}

#[derive(Deserialize)]
struct Fav {
    id: i64,
    fav: bool,
}

#[derive(Deserialize)]
struct Ids {
    ids: Vec<i64>,
}

#[derive(Deserialize)]
pub(crate) struct Whose {
    pub(crate) owner: Owner,
    pub(crate) id: i64,
}

#[derive(Deserialize)]
struct Key {
    key: String,
}

#[derive(Deserialize)]
struct KeyValue {
    key: String,
    value: Value,
}

#[derive(Deserialize)]
struct Secret {
    key: String,
    #[serde(deserialize_with = "crate::secret::deserialize")]
    value: Zeroizing<String>,
}

#[derive(Deserialize)]
struct Texts {
    texts: Vec<String>,
}

#[derive(Deserialize)]
struct Id {
    id: i64,
}

#[derive(Deserialize)]
struct Named {
    #[serde(default)]
    id: i64,
    name: String,
}

#[derive(Deserialize)]
struct Name {
    name: String,
}

#[derive(Deserialize)]
struct Import {
    name: String,
    data: Value,
}

#[derive(Deserialize)]
struct Page {
    chat_id: i64,
    limit: Option<usize>,
    #[serde(default)]
    before: i64,
}

#[derive(Deserialize)]
struct LoadChat {
    character_id: Option<i64>,
    chat_id: Option<i64>,
    limit: Option<usize>,
}

#[derive(Deserialize)]
struct Send {
    chat_id: i64,
    text: String,
}

#[derive(Deserialize)]
struct Edit {
    id: i64,
    text: String,
}

#[derive(Deserialize)]
struct Hide {
    id: i64,
    hidden: bool,
}

#[derive(Deserialize)]
struct Retag {
    from: String,
    /// `None` takes the tag off.
    to: Option<String>,
}

#[derive(Deserialize)]
struct LockPersona {
    chat_id: i64,
    persona_id: i64,
}

#[derive(Deserialize)]
struct Move {
    id: i64,
    up: bool,
}

#[derive(Deserialize)]
struct SwipeTo {
    id: i64,
    swipe_id: usize,
}

#[derive(Deserialize)]
struct Search {
    query: String,
    /// 0: every character's chats.
    #[serde(default)]
    character_id: i64,
}

#[derive(Deserialize)]
struct Recent {
    max: usize,
    #[serde(default)]
    pinned: Vec<i64>,
}
