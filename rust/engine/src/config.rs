//! The app's settings, stored as one flat JSON object (`{"openai.temp": 0.7, ...}`), read with
//! types and defaults: a missing or malformed value is its default, never an error.

use crate::api::{self, Backend, Extra, REASONING_FIELDS};
use crate::error::{Error, Result};
use crate::model::Persona;
use crate::proxy::{Address, Proxy};
use crate::store::Store;
use serde_json::Value;

/// The settings row's key.
pub(crate) const SETTINGS: &str = "settings";
/// The reasoning field a server last replied with: `{"url": ..., "field": ...}`. Learned by the
/// engine, so it lives apart from the app's settings.
pub(crate) const REASONING_FIELD: &str = "api.reasoning_field";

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

/// The server from the API panel, with its key and proxy.
pub(crate) fn backend(store: &Store) -> Result<Backend> {
    let s = Config::load(store)?;
    let url = s.text("api.url", "");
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
    Ok(Backend {
        url,
        key: store.secret("api.key")?.unwrap_or_default(),
        model: s.text("api.model", "").trim().to_owned(),
        proxy,
        extra: Extra {
            body: lines(&s.text("api.include_body", ""))
                .map(|(k, v)| {
                    let value = serde_json::from_str(v).unwrap_or_else(|_| Value::String(v.into()));
                    (k.to_owned(), value)
                })
                .collect(),
            exclude: s
                .text("api.exclude_body", "")
                .split([',', '\n'])
                .map(|k| k.trim().trim_start_matches("- ").trim())
                .filter(|k| !k.is_empty())
                .map(str::to_owned)
                .collect(),
            headers: lines(&s.text("api.include_headers", ""))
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
