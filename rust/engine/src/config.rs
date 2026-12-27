//! The app's settings, stored as one flat JSON object (`{"openai.temp": 0.7, ...}`), read with
//! types and defaults: a missing or malformed value is its default, never an error.

use crate::api::{Backend, Extra, REASONING_FIELDS};
use crate::error::{Error, Result};
use crate::http::TlsPolicy;
use crate::model::Persona;
use crate::proxy::Proxy;
use crate::store::Store;
use glomar::zeroize::Zeroizing;
use serde_json::Value;
use std::collections::HashMap;

/// The settings row's key.
pub(crate) const SETTINGS: &str = "settings";
/// The reasoning field a server last replied with: `{"url": ..., "field": ...}`. Learned by the
/// engine, so it lives apart from the app's settings.
pub(crate) const REASONING_FIELD: &str = "api.reasoning_field";
/// Connection profiles: `[{id, name, url, model, saved_models, include_body, exclude_body,
/// include_headers, keys: [{id, label}], key}]`, each key's value kept as the secret
/// `api.key.<id>` ([`key_secret`]).
const PROFILES: &str = "api.profiles";
/// The selected profile's id.
const PROFILE: &str = "api.profile";
/// What every profile key's secret name starts with ([`key_secret`]).
const KEY_PREFIX: &str = "api.key";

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
            .map_or_default(|a| a.iter().filter_map(Value::as_i64).collect())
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
    valid.then(|| format!("{KEY_PREFIX}.{id}"))
}

/// The Android connection picker expects objects for every profile and key row.
pub(crate) fn valid_profiles(settings: &Value) -> bool {
    settings.get(PROFILES).is_none_or(|list| {
        list.as_array().is_some_and(|profiles| {
            profiles.iter().all(|p| {
                p.is_object()
                    && p.get("keys").is_none_or(|keys| {
                        keys.as_array()
                            .is_some_and(|rows| rows.iter().all(Value::is_object))
                    })
            })
        })
    })
}

/// A key can only be carried across a restore when all its references agree on the URL.
pub(crate) fn profile_secrets(settings: &Value) -> HashMap<String, Option<&str>> {
    let mut names = HashMap::new();
    for profile in settings
        .get(PROFILES)
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
    {
        let url = profile
            .get("url")
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty());
        let ids = profile
            .get("keys")
            .and_then(Value::as_array)
            .into_iter()
            .flatten()
            .filter_map(|k| k.get("id"))
            .chain(profile.get("key"));
        for name in ids.filter_map(Value::as_str).filter_map(key_secret) {
            let known = names.entry(name).or_insert(url);
            if *known != url {
                *known = None;
            }
        }
    }
    names
}

/// The profile `id`, or the selected one when `id` is empty.
fn profile(s: &Config, id: &str) -> Option<Config> {
    let list = s.value(PROFILES)?.as_array()?;
    let selected = if id.is_empty() {
        s.value(PROFILE).and_then(Value::as_str)
    } else {
        Some(id)
    };
    list.iter()
        .find(|p| p.get("id").and_then(Value::as_str) == selected)
        .or_else(|| list.first())
        .cloned()
        .map(Config)
}

/// The selected connection profile's server, with its key, and the proxy.
pub(crate) fn backend(store: &Store) -> Result<Backend> {
    backend_for(store, "")
}

/// [`backend`] for the profile `id` (empty: the selected one).
pub(crate) fn backend_for(store: &Store, id: &str) -> Result<Backend> {
    let s = Config::load(store)?;
    let p = profile(&s, id).ok_or_else(|| Error::Invalid("add an API connection first".into()))?;
    let url = p.text("url", "");
    if url.trim().is_empty() {
        return Err(Error::Invalid("set the API URL first".into()));
    }
    let proxy = if s.flag("proxy.enabled", false) {
        Some(Proxy::parse(&s.text("proxy.address", ""))?)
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
        tls: TlsPolicy {
            classic_kx: s.flag("tls.classic_kx", false),
            last_resort_kx: s.flag("tls.last_resort_kx", false),
            more_ciphers: s.flag("tls.more_ciphers", false),
        },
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

/// `key: value` lines (a flat form of YAML). `#` starts a comment.
pub(crate) fn lines(text: &str) -> impl Iterator<Item = (&str, &str)> {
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

    fn word(rng: &mut impl rand::Rng) -> String {
        (0..rng.random_range(4..20))
            .map(|_| rng.random_range('a'..='z'))
            .collect()
    }

    #[test]
    fn key_secrets_stay_under_their_prefix() {
        let id = word(&mut rand::rng());
        assert_eq!(key_secret(&id), Some(format!("{KEY_PREFIX}.{id}")));
        for bad in ["", "../x", "a.b", &"k".repeat(33)] {
            assert_eq!(key_secret(bad), None);
        }
    }
}
