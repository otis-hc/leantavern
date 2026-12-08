//! The debug log: off by default, kept in memory only, wiped when turned off, and bounded so a
//! chatty or hostile server can't grow it without limit (the oldest entries go first).

use glomar::zeroize::Zeroizing;
use serde::Serialize;
use serde_json::{Value, json};
use std::collections::VecDeque;
use std::sync::Mutex;
use std::time::Instant;

/// The whole log's text.
const MAX_BYTES: usize = 2 << 20;
/// One entry's text; the rest is cut.
pub(crate) const MAX_ENTRY: usize = 64 << 10;

#[derive(Debug)]
pub(crate) struct Log(Mutex<Inner>);

#[derive(Debug)]
struct Inner {
    on: bool,
    since: Instant,
    next: u64,
    bytes: usize,
    dropped: u64,
    entries: VecDeque<Entry>,
}

#[derive(Debug, Serialize)]
struct Entry {
    n: u64,
    /// Milliseconds since the log was turned on: an order to read it in, not a clock.
    ms: u64,
    kind: &'static str,
    #[serde(serialize_with = "crate::secret::serialize")]
    text: Zeroizing<String>,
}

impl Log {
    pub(crate) fn new(on: bool) -> Self {
        Self(Mutex::new(Inner::new(on)))
    }

    pub(crate) fn on(&self) -> bool {
        crate::lock(&self.0).on
    }

    /// Turning it off forgets everything.
    pub(crate) fn set(&self, on: bool) {
        let mut log = crate::lock(&self.0);
        if log.on != on {
            *log = Inner::new(on);
        }
    }

    pub(crate) fn clear(&self) {
        let mut log = crate::lock(&self.0);
        *log = Inner::new(log.on);
    }

    /// Adds an entry; `text` is only built while the log is on.
    pub(crate) fn write(&self, kind: &'static str, text: impl FnOnce() -> String) {
        let mut log = crate::lock(&self.0);
        if !log.on {
            return;
        }
        let mut text = Zeroizing::new(text());
        if text.len() > MAX_ENTRY {
            let cut = text.floor_char_boundary(MAX_ENTRY);
            text.truncate(cut);
            text.push_str("\n[cut]");
        }
        while log.bytes.saturating_add(text.len()) > MAX_BYTES {
            let Some(old) = log.entries.pop_front() else {
                break;
            };
            log.bytes = log.bytes.saturating_sub(old.text.len());
            log.dropped = log.dropped.saturating_add(1);
        }
        let entry = Entry {
            n: log.next,
            ms: u64::try_from(log.since.elapsed().as_millis()).unwrap_or(u64::MAX),
            kind,
            text,
        };
        log.next = log.next.saturating_add(1);
        log.bytes = log.bytes.saturating_add(entry.text.len());
        log.entries.push_back(entry);
    }

    pub(crate) fn entries(&self) -> Value {
        let log = crate::lock(&self.0);
        json!({ "on": log.on, "dropped": log.dropped, "entries": log.entries })
    }
}

impl Inner {
    fn new(on: bool) -> Self {
        Self {
            on,
            since: Instant::now(),
            next: 0,
            bytes: 0,
            dropped: 0,
            entries: VecDeque::new(),
        }
    }
}

/// A body as text: indented when it's JSON.
pub(crate) fn body(bytes: &[u8]) -> String {
    serde_json::from_slice::<Value>(bytes)
        .ok()
        .and_then(|v| serde_json::to_string_pretty(&v).ok())
        .unwrap_or_else(|| String::from_utf8_lossy(bytes).into_owned())
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;

    #[test]
    fn stays_within_budget_and_forgets_when_off() {
        let mut rng = rand::rng();
        let log = Log::new(false);
        log.write("event", || unreachable!("built while off"));
        log.set(true);
        for _ in 0..rng.random_range(100..300) {
            let len = rng.random_range(0..MAX_ENTRY * 2);
            log.write("event", || "é".repeat(len / 2));
        }
        let inner = crate::lock(&log.0);
        let total: usize = inner.entries.iter().map(|e| e.text.len()).sum();
        assert_eq!(total, inner.bytes);
        assert!(total <= MAX_BYTES);
        assert!(inner.entries.iter().all(|e| e.text.len() <= MAX_ENTRY + 6));
        drop(inner);
        log.set(false);
        assert_eq!(log.entries().pointer("/entries"), Some(&json!([])));
    }
}
