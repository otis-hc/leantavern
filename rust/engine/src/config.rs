//! The app's settings, stored as one flat JSON object (`{"openai.temp": 0.7, ...}`), read with
//! types and defaults: a missing or malformed value is its default, never an error.

use crate::api::{self, Backend, Extra, REASONING_FIELDS};
use crate::error::{Error, Result};
use crate::model::Persona;
use crate::proxy::{Address, Proxy};
use crate::store::Store;
use serde_json::Value;
use zeroize::Zeroizing;

/// The settings row's key.
pub(crate) const SETTINGS: &str = "settings";
/// The reasoning field a server last replied with: `{"url": ..., "field": ...}`. Learned by the
/// engine, so it lives apart from the app's settings.
pub(crate) const REASONING_FIELD: &str = "api.reasoning_field";
/// Connection profiles: `[{id, name, url, model, include_body, exclude_body, include_headers,
/// keys: [{id, label}], key}]`, each key's value kept as the secret `api.key.<id>` ([`key_secret`]).
const PROFILES: &str = "api.profiles";
/// The selected profile's id.
const PROFILE: &str = "api.profile";
/// What a profile copies from the single connection of older versions.
const LEGACY: [(&str, &str); 5] = [
    ("api.url", "url"),
    ("api.model", "model"),
    ("api.include_body", "include_body"),
    ("api.exclude_body", "exclude_body"),
    ("api.include_headers", "include_headers"),
];
const LEGACY_KEY: &str = "api.key";
const MIGRATED_ID: &str = "main";

pub(crate) struct Config(Value);

impl Config {
    pub(crate) fn load(store: &Store) -> Result<Self> {
        Ok(Self(store.setting(SETTINGS)?.unwrap_or(Value::Null)))
    }

    pub(crate) fn value(&self, key: &str) -> Option<&Value> {
        self.0.get(key)
    }

    pub(crate) fn number(&self, key: &str, default: f64) -> f64 {
        let value = self.0.get(key);
        value
            .and_then(Value::as_f64)
            .or_else(|| {
                value
                    .and_then(Value::as_str)
                    .and_then(|s| s.trim().parse().ok())
            })
            .unwrap_or(default)
    }

    /// A whole number in `min..=max`; anything else (fractions included) is `default`.
    pub(crate) fn whole(&self, key: &str, default: i64, min: i64, max: i64) -> i64 {
        let value = self.0.get(key);
        value
            .and_then(Value::as_i64)
            .or_else(|| {
                value
                    .and_then(Value::as_str)
                    .and_then(|s| s.trim().parse().ok())
            })
            .filter(|n| (min..=max).contains(n))
            .unwrap_or(default)
    }

    /// A count in `min..=max`, like [`Self::whole`].
    pub(crate) fn count(&self, key: &str, default: usize, min: usize, max: usize) -> usize {
        let value = self.0.get(key);
        value
            .and_then(Value::as_u64)
            .and_then(|n| usize::try_from(n).ok())
            .or_else(|| {
                value
                    .and_then(Value::as_str)
                    .and_then(|s| s.trim().parse().ok())
            })
            .filter(|n| (min..=max).contains(n))
            .unwrap_or(default)
    }

    pub(crate) fn flag(&self, key: &str, default: bool) -> bool {
        self.0.get(key).and_then(Value::as_bool).unwrap_or(default)
    }

    pub(crate) fn text(&self, key: &str, default: &str) -> String {
        match self.0.get(key).and_then(Value::as_str) {
            Some(s) if !s.is_empty() => s.to_owned(),
            _ => default.to_owned(),
        }
    }

    pub(crate) fn ids(&self, key: &str) -> Vec<i64> {
        self.0
            .get(key)
            .and_then(Value::as_array)
            .map(|a| a.iter().filter_map(Value::as_i64).collect())
            .unwrap_or_default()
    }
}

/// The current persona, named "User" when it has no name (or there's none).
pub(crate) fn persona(store: &Store) -> Result<Persona> {
    let id = Config::load(store)?.whole("persona.current", 0, 0, i64::MAX);
    let mut persona = store.persona(id)?.unwrap_or_default();
    if persona.name.is_empty() {
        "User".clone_into(&mut persona.name);
    }
    Ok(persona)
}

/// The secret holding a profile's key: ids are short and alphanumeric, so names can't collide.
pub(crate) fn key_secret(id: &str) -> Option<String> {
    let valid = (1..=32).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_alphanumeric());
    valid.then(|| format!("{LEGACY_KEY}.{id}"))
}

/// The selected connection profile, else the first.
fn profile(s: &Config) -> Option<Config> {
    let list = s.value(PROFILES)?.as_array()?;
    let selected = s.value(PROFILE).and_then(Value::as_str);
    list.iter()
        .find(|p| p.get("id").and_then(Value::as_str) == selected)
        .or_else(|| list.first())
        .cloned()
        .map(Config)
}

/// Turns the single connection of older versions into the first profile, its key included.
pub(crate) fn migrate(store: &Store) -> Result<()> {
    let Some(Value::Object(mut settings)) = store.setting(SETTINGS)? else {
        return Ok(());
    };
    if settings.contains_key(PROFILES) || !settings.contains_key("api.url") {
        return Ok(());
    }
    let mut profile = serde_json::Map::new();
    for (old, new) in LEGACY {
        if let Some(v) = settings.remove(old) {
            profile.insert(new.into(), v);
        }
    }
    let url = profile
        .get("url")
        .and_then(Value::as_str)
        .unwrap_or_default();
    let name = url::Url::parse(url.trim())
        .ok()
        .and_then(|u| u.host_str().map(str::to_owned))
        .unwrap_or_else(|| "Main".into());
    profile.insert("id".into(), MIGRATED_ID.into());
    profile.insert("name".into(), name.into());
    let key = store.secret(LEGACY_KEY)?;
    let keys = if key.is_some() {
        serde_json::json!([{ "id": MIGRATED_ID, "label": "Key" }])
    } else {
        serde_json::json!([])
    };
    profile.insert("keys".into(), keys);
    profile.insert("key".into(), MIGRATED_ID.into());
    settings.insert(PROFILES.into(), Value::Array(vec![Value::Object(profile)]));
    settings.insert(PROFILE.into(), MIGRATED_ID.into());
    store.atomic(|| {
        if let (Some(key), Some(name)) = (key, key_secret(MIGRATED_ID)) {
            store.set_secret(&name, &key)?;
        }
        store.set_setting(SETTINGS, &Value::Object(settings))?;
        store.set_secret(LEGACY_KEY, "")
    })
}

/// The selected connection profile's server, with its key, and the proxy.
pub(crate) fn backend(store: &Store) -> Result<Backend> {
    let s = Config::load(store)?;
    let p = profile(&s).ok_or_else(|| Error::Invalid("add an API connection first".into()))?;
    let url = p.text("url", "");
    if url.trim().is_empty() {
        return Err(Error::Invalid("set the API URL first".into()));
    }
    let skip_proxy = s.flag("proxy.skip_local", false)
        && url::Url::parse(url.trim()).is_ok_and(|u| api::is_local_host(&u));
    let proxy = if s.flag("proxy.enabled", false) && !skip_proxy {
        Some(Proxy {
            address: Address::parse(&s.text("proxy.address", ""))?,
            user: s.text("proxy.user", ""),
            password: store.secret("proxy.password")?.unwrap_or_default(),
        })
    } else {
        None
    };
    let learned = store.setting(REASONING_FIELD)?.unwrap_or_default();
    let reasoning_field = REASONING_FIELDS
        .into_iter()
        .find(|f| {
            learned.get("url") == Some(&Value::from(url.as_str()))
                && learned.get("field") == Some(&Value::from(*f))
        })
        .unwrap_or(REASONING_FIELDS[0]);
    let key = match key_secret(&p.text("key", "")) {
        Some(name) => store.secret(&name)?.unwrap_or_default(),
        None => Zeroizing::default(),
    };
    Ok(Backend {
        url,
        key,
        model: p.text("model", "").trim().to_owned(),
        proxy,
        extra: Extra {
            body: lines(&p.text("include_body", ""))
                .map(|(k, v)| {
                    let value = serde_json::from_str(v).unwrap_or_else(|_| Value::String(v.into()));
                    (k.to_owned(), value)
                })
                .collect(),
            exclude: p
                .text("exclude_body", "")
                .split([',', '\n'])
                .map(|k| k.trim().trim_start_matches("- ").trim())
                .filter(|k| !k.is_empty())
                .map(str::to_owned)
                .collect(),
            headers: lines(&p.text("include_headers", ""))
                .map(|(k, v)| (k.to_owned(), v.to_owned()))
                .collect(),
        },
        reasoning_field,
    })
}

/// `key: value` lines (`SillyTavern` takes YAML here; this is its flat form). `#` starts a comment.
fn lines(text: &str) -> impl Iterator<Item = (&str, &str)> {
    text.lines()
        .filter(|l| !l.trim_start().starts_with('#'))
        .filter_map(|l| l.split_once(':'))
        .map(|(k, v)| (k.trim(), v.trim()))
        .filter(|(k, _)| !k.is_empty())
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;
    use serde_json::json;

    fn word(rng: &mut impl rand::Rng) -> String {
        (0..rng.random_range(4..20))
            .map(|_| rng.random_range('a'..='z'))
            .collect()
    }

    #[test]
    fn the_old_connection_becomes_the_first_profile_with_its_key() {
        let mut rng = rand::rng();
        let dir = tempfile::tempdir().unwrap();
        let store = Store::open(&dir.path().join("t.db"), &rng.random()).unwrap();
        let (host, model, key) = (word(&mut rng), word(&mut rng), word(&mut rng));
        let url = format!("https://{host}.com/v1");
        let max_tokens: u32 = rng.random();
        store
            .set_setting(
                SETTINGS,
                &json!({"api.url": url, "api.model": model, "openai.max_tokens": max_tokens}),
            )
            .unwrap();
        store.set_secret(LEGACY_KEY, &key).unwrap();

        migrate(&store).unwrap();
        migrate(&store).unwrap();

        let settings = store.setting(SETTINGS).unwrap().unwrap();
        assert_eq!(settings.get("api.url"), None);
        assert_eq!(settings.get("openai.max_tokens"), Some(&json!(max_tokens)));
        assert_eq!(
            settings.pointer("/api.profiles/0/name"),
            Some(&json!(format!("{host}.com")))
        );
        assert_eq!(store.secret(LEGACY_KEY).unwrap(), None);
        let backend = backend(&store).unwrap();
        assert_eq!((backend.url, backend.model), (url, model));
        assert_eq!(backend.key.as_str(), key);
        assert_eq!(key_secret("../x"), None);
    }
}
