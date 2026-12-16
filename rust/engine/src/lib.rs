//! `LeanTavern`'s core: storage, prompt building and the OpenAI-compatible client. The Android app
//! talks to it through [`Engine::call`]: a method name and JSON arguments in, JSON out.
//!
//! Data is loaded when it's needed and dropped right after: the
//! character list holds summaries, a chat loads its latest page, and generation reads the card,
//! persona, lore and history from the database for that one request.

#![forbid(elided_lifetimes_in_paths, unsafe_code)]
#![cfg_attr(test, allow(clippy::unwrap_used, clippy::expect_used, clippy::panic))]

mod api;
mod calls;
mod config;
mod error;
mod ext;
mod generation;
mod http;
mod images;
mod log;
mod model;
mod picture;
mod prompt;
mod proxy;
mod secret;
mod store;
mod tokens;
mod transfer;
mod world;

pub use api::trust;
pub use error::{Error, Result};
pub use store::KEY_BYTES;

use glomar::zeroize::Zeroizing;
use serde::Deserialize;
use serde_json::{Value, json};
use std::fmt;
use std::future::Future;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use store::{Owner, Store};
use tokio::sync::watch;

/// Stack of each runtime thread, workers and blocking pool alike (Tokio's default: 2 MiB).
const THREAD_STACK: usize = 6 * 1024 * 1024;

/// The open data and everything that works on it: made by [`Engine::open`], driven by
/// [`Engine::call`].
pub struct Engine {
    store: Arc<Mutex<Store>>,
    runtime: tokio::runtime::Runtime,
    jobs: Arc<Mutex<generation::Jobs>>,
    /// Held across each save of a reply in flight, taken before `jobs`: saves stay in order
    /// while the streams and polls keep using `jobs`.
    saving: Arc<Mutex<()>>,
    images: Arc<Mutex<Option<images::Job>>>,
    /// An uploaded image, sanitized, waiting to be cropped into an avatar.
    upload: Mutex<Option<Zeroizing<Vec<u8>>>>,
    log: Arc<log::Log>,
    closing: watch::Sender<bool>,
    /// Bumped whenever a reply in flight changes: waiting polls wake.
    progress: watch::Sender<()>,
    /// Held while the extensions work in the background.
    busy: Arc<ext::Busy>,
}

/// Shows nothing of the data the engine holds.
impl fmt::Debug for Engine {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Engine").finish_non_exhaustive()
    }
}

const BUSY: &str = "The extensions are still working. Try again in a moment.";

impl Engine {
    /// Opens the data in `dir`, encrypted with `key`, creating it on first use.
    ///
    /// # Errors
    ///
    /// When `dir` can't be created, `key` doesn't open the database there, or the background
    /// runtime can't start.
    pub fn open(dir: &Path, key: &[u8; KEY_BYTES]) -> Result<Self> {
        std::fs::create_dir_all(dir)?;
        let path = dir.join(DATABASE);
        store::tidy(&path)?;
        let store = Store::open(&path, key)?;
        let debug = config::Config::load(&store)?.flag(DEBUG_LOG, false);
        let (closing, _) = watch::channel(false);
        let engine = Self {
            store: Arc::new(Mutex::new(store)),
            runtime: tokio::runtime::Builder::new_multi_thread()
                .worker_threads(1)
                .thread_stack_size(THREAD_STACK)
                .enable_all()
                .build()?,
            jobs: Arc::default(),
            saving: Arc::new(Mutex::new(())),
            images: Arc::new(Mutex::new(None)),
            upload: Mutex::new(None),
            log: Arc::new(log::Log::new(debug)),
            closing,
            progress: watch::channel(()).0,
            busy: Arc::default(),
        };
        Ok(engine)
    }

    /// Runs one request: `method` with JSON `args` (empty for none), answered in JSON. Blocks:
    /// never call it from the UI thread.
    ///
    /// # Errors
    ///
    /// [`Error::Invalid`] for an unknown method or bad arguments; otherwise what the database or
    /// the server reported.
    pub fn call(&self, method: &str, args: &str) -> Result<Value> {
        let result = self.dispatch(method, args);
        if let Err(e) = &result {
            self.log
                .write("error", || format!("{method}: {}", e.logged()));
        }
        result
    }

    /// Takes in a document (a portable JSON or PNG card, or an image to crop into an avatar).
    ///
    /// # Errors
    ///
    /// When the method, document format or embedded data is invalid.
    pub fn import(&self, method: &str, _args: &str, data: &[u8]) -> Result<Value> {
        match method {
            "characters.import" => {
                let document = transfer::document(data)?;
                transfer::import_character(&self.store(), document)
            }
            "personas.import" => {
                let document = transfer::document(data)?;
                transfer::import_persona(&self.store(), document)
            }
            "upload.open" => {
                let clean = picture::sanitize(data)?;
                *lock(&self.upload) = Some(Zeroizing::new(clean.png));
                Ok(json!({ "width": clean.width, "height": clean.height }))
            }
            _ => Err(Error::Invalid(format!("unknown import method {method}"))),
        }
    }

    /// Hands out bytes: a portable JSON or PNG document, a stored image, or an image's pixels for
    /// the app to show (`picture::pixels`). Images are decoded after the database is let go.
    ///
    /// # Errors
    ///
    /// When the method, arguments or requested format is invalid.
    pub fn export(&self, method: &str, args: &str) -> Result<Vec<u8>> {
        let args: Value = serde_json::from_str(args)?;
        match method {
            "characters.export" => transfer::export_character(&self.store(), &args),
            "personas.export" => transfer::export_persona(&self.store(), &args),
            "images.png" => self.store().image(calls::arg::<Shown>(&args)?.id, false),
            "images.pixels" => {
                let a: Shown = calls::arg(&args)?;
                let png = self.store().image(a.id, a.thumb)?;
                picture::pixels(&png, a.side)
            }
            "avatar.pixels" => {
                let a: calls::Whose = calls::arg(&args)?;
                let thumb = self.store().avatar(a.owner, a.id, true)?;
                thumb.map_or(Ok(Vec::new()), |png| {
                    picture::pixels(&png, picture::VIEW_SIDE)
                })
            }
            "upload.pixels" => {
                let side = calls::arg::<Shown>(&args)?.side;
                let png = lock(&self.upload).clone();
                let png = png.ok_or_else(|| Error::Invalid("Upload an image first.".into()))?;
                picture::pixels(&png, side)
            }
            _ => Err(Error::Invalid(format!("unknown export method {method}"))),
        }
    }

    /// Stops every generation, saving what arrived, before the engine and database are dropped.
    pub fn close(self) {
        self.cancel();
        self.stop_all();
        self.stop_images();
    }

    /// Crops the upload or a stored image into an avatar.
    fn set_avatar(&self, a: &SetAvatar) -> Result<()> {
        let source = if a.image == 0 {
            lock(&self.upload)
                .clone()
                .ok_or_else(|| Error::Invalid("Upload an image first.".into()))?
        } else {
            Zeroizing::new(self.store().image(a.image, false)?)
        };
        let avatar = picture::avatar(&source, a.crop)?;
        self.store().set_avatar(a.owner, a.id, Some(&avatar))?;
        if a.image == 0 {
            *lock(&self.upload) = None;
        }
        Ok(())
    }

    /// Runs `work` on the runtime, unless the engine closes first.
    pub(crate) fn until_closing<T>(&self, work: impl Future<Output = Result<T>>) -> Result<T> {
        let mut closing = self.closing.subscribe();
        if *closing.borrow() {
            return Err(Error::Invalid("engine is closing".into()));
        }
        self.runtime.block_on(async {
            tokio::select! {
                result = work => result,
                _ = closing.changed() => Err(Error::Invalid("engine is closing".into())),
            }
        })
    }

    fn dispatch(&self, method: &str, args: &str) -> Result<Value> {
        let args: Value = if args.is_empty() {
            Value::Null
        } else {
            serde_json::from_str(args)?
        };
        match method {
            "api.models" => {
                let profile: Profile = if args.is_null() {
                    Profile::default()
                } else {
                    calls::arg(&args)?
                };
                let backend = config::backend_for(&self.store(), &profile.profile)?;
                let models = api::models(&backend, &self.log, profile.images);
                Ok(json!(self.until_closing(models)?))
            }
            "images.start" => self.start_images(&calls::arg(&args)?).map(|()| Value::Null),
            "images.poll" => Ok(self.poll_images()),
            "images.stop" => {
                self.stop_images();
                Ok(Value::Null)
            }
            "images.describe" => Ok(json!(self.describe(&calls::arg(&args)?)?)),
            "images.instructions" => Ok(images::Subject::defaults()),
            "avatar.set" => self.set_avatar(&calls::arg(&args)?).map(|()| Value::Null),
            "upload.clear" => {
                *lock(&self.upload) = None;
                Ok(Value::Null)
            }
            "proxy.describe" => Ok(proxy::describe(
                args.get("address")
                    .and_then(Value::as_str)
                    .unwrap_or_default(),
            )),
            "generate.start" => self.start(calls::arg(&args)?).map(|()| Value::Null),
            "generate.poll" => Ok(self.poll(if args.is_null() {
                generation::Seen::default()
            } else {
                calls::arg(&args)?
            })),
            "prompt.breakdown" => {
                let ids: Vec<String> =
                    args.get("ids")
                        .and_then(Value::as_array)
                        .map_or_default(|a| {
                            a.iter()
                                .filter_map(Value::as_str)
                                .map(str::to_owned)
                                .collect()
                        });
                let chat_id = args.get("chat_id").and_then(Value::as_i64).unwrap_or(0);
                Ok(json!(generation::prompt_breakdown(
                    &self.store(),
                    chat_id,
                    &ids
                )?))
            }
            "prompt.tokens" => Ok(json!(generation::prompt_tokens(
                &self.store(),
                args.get("chat_id").and_then(Value::as_i64).unwrap_or(0)
            )?)),
            "ext.summarize" => {
                let _claim = self
                    .busy
                    .claim()
                    .ok_or_else(|| Error::Invalid(BUSY.into()))?;
                let chat_id = calls::arg::<ChatOnly>(&args)?.chat_id;
                let changed =
                    self.until_closing(ext::summarize(&self.store, &self.log, chat_id, true))?;
                let mut out = calls::handle(&self.store(), "ext.state", &args)?;
                if let Some(o) = out.as_object_mut() {
                    o.insert("result".into(), json!(changed));
                }
                Ok(out)
            }
            "generate.stop" => {
                self.stop(calls::arg::<ChatOnly>(&args)?.chat_id);
                Ok(Value::Null)
            }
            "log.get" => Ok(self.log.entries()),
            "log.clear" => {
                self.log.clear();
                Ok(Value::Null)
            }
            "store.scan" => self.scan(),
            "backup.create" | "backup.check" => self.backup(method, &args),
            "settings.set" => {
                let result = calls::handle(&self.store(), method, &args)?;
                if args.get("key").and_then(Value::as_str) == Some(config::SETTINGS) {
                    let on = args.pointer(&format!("/value/{DEBUG_LOG}"));
                    self.log.set(on.and_then(Value::as_bool).unwrap_or(false));
                }
                Ok(result)
            }
            _ => {
                self.refuse_under_reply(method, &args)?;
                self.stop_if_touched(method, &args);
                calls::handle(&self.store(), method, &args)
            }
        }
    }

    /// A backup to a file (`backup.create`), or whether a file is one this version restores and
    /// restoring it would lose nothing (`backup.check`).
    fn backup(&self, method: &str, args: &Value) -> Result<Value> {
        let path = calls::arg::<BackupFile>(args)?.path;
        if method == "backup.check" {
            store::check_backup(&path)?;
            return Ok(json!(self.store().fresh()?));
        }
        self.refuse_under_reply(method, args)?;
        self.store().backup(&path).map(|()| Value::Null)
    }

    /// The self scan, never under a reply: it goes through every chat.
    fn scan(&self) -> Result<Value> {
        self.refuse_under_reply("store.scan", &Value::Null)?;
        let scan = self.store().scan()?;
        self.log.write("event", || format!("self scan: {scan:?}"));
        Ok(json!(scan))
    }

    fn store(&self) -> MutexGuard<'_, Store> {
        lock(&self.store)
    }

    /// Cancels blocking network discovery so shutdown cannot wait for its timeout.
    pub fn cancel(&self) {
        self.closing.send_replace(true);
    }
}

#[derive(Deserialize)]
struct BackupFile {
    path: PathBuf,
}

/// An image to hand out: its thumbnail or the image, and for pixels, the longest side wanted.
#[derive(Deserialize)]
struct Shown {
    #[serde(default)]
    id: i64,
    #[serde(default)]
    thumb: bool,
    #[serde(default = "view_side")]
    side: u32,
}

const fn view_side() -> u32 {
    picture::VIEW_SIDE
}

#[derive(Deserialize)]
struct SetAvatar {
    owner: Owner,
    id: i64,
    /// The stored image to cut it from; 0: the upload.
    #[serde(default)]
    image: i64,
    crop: picture::Crop,
}

#[derive(Deserialize)]
struct ChatOnly {
    chat_id: i64,
}

/// A connection profile (empty: the selected one), and whether to list only its image models.
#[derive(Deserialize, Default)]
#[serde(default)]
struct Profile {
    profile: String,
    images: bool,
}

/// Replaces the data in `dir`, encrypted with `key`, by the backup at `backup`.
///
/// The backup is one `backup.create` made. The API keys its connections use are kept from the
/// data it replaces. Run it while no [`Engine`] has the data open: if it fails, the data is as it
/// was.
///
/// # Errors
///
/// When `backup` isn't a sound backup of the app's data this version reads, or the new data can't
/// be written.
pub fn restore(dir: &Path, key: &[u8; KEY_BYTES], backup: &Path) -> Result<()> {
    store::restore(&dir.join(DATABASE), key, backup)
}

/// The database's file in the data directory.
const DATABASE: &str = "tavern.tdb";

/// Fills `dest` from glomar's generator: the app's one source of randomness, the database key's
/// included.
///
/// # Errors
///
/// When the generator refuses to draw.
pub fn random(dest: &mut [u8]) -> Result<()> {
    glomar::rand::fill(dest)
        .map_err(|_| Error::Invalid("The device's random generator failed.".into()))
}

/// Whether the panic in progress is an image decoder's, which the engine turns into an error
/// rather than letting it reach the caller. A panic hook should let these unwind.
#[must_use]
pub fn panic_is_contained() -> bool {
    picture::decoding()
}

/// The setting that turns the in-memory debug log on.
const DEBUG_LOG: &str = "debug.log";

/// A poisoned lock still guards consistent data here: every write is a whole value.
fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;
    use rand::seq::IndexedRandom;
    use std::io::{BufRead, BufReader, Read, Write};
    use std::net::TcpListener;

    /// Answers one chat completion with `reply`: its first half in two pieces sent together, then
    /// a stall until `gate` opens, then the rest. Returns the request head.
    fn serve_once(
        listener: TcpListener,
        reply: String,
        gate: std::sync::mpsc::Receiver<()>,
    ) -> std::thread::JoinHandle<String> {
        std::thread::spawn(move || {
            let (stream, _) = listener.accept().unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            let mut head = String::new();
            while !head.ends_with("\r\n\r\n") {
                reader.read_line(&mut head).unwrap();
            }
            let length: usize = head
                .lines()
                .find_map(|l| {
                    l.to_ascii_lowercase()
                        .strip_prefix("content-length:")
                        .map(|v| v.trim().parse().unwrap())
                })
                .unwrap();
            reader
                .take(u64::try_from(length).unwrap())
                .read_to_end(&mut Vec::new())
                .unwrap();
            let mut stream = stream;
            // No length: the body runs until the connection closes.
            write!(
                stream,
                "HTTP/1.1 200 OK\r\ncontent-type: text/event-stream\r\nconnection: close\r\n\r\n"
            )
            .unwrap();
            let event = |piece: &str| json!({"choices": [{"delta": {"content": piece}}]});
            let (first, second) = reply.split_at(reply.floor_char_boundary(reply.len() / 2));
            // The second piece lands right after a save: it must be saved while the stream stalls.
            let (a, b) = first.split_at(first.floor_char_boundary(first.len() / 2));
            write!(stream, "data: {}\n\ndata: {}\n\n", event(a), event(b)).unwrap();
            stream.flush().unwrap();
            // A gate dropped instead of opened cuts the reply off there.
            if gate.recv().is_ok() {
                write!(stream, "data: {}\n\ndata: [DONE]\n\n", event(second)).unwrap();
            }
            head
        })
    }

    /// An engine using the server on `port`, a chat holding the greeting and "hello", and a new
    /// reply to it started.
    fn replying(port: u16) -> (tempfile::TempDir, Engine, Value) {
        let dir = tempfile::tempdir().unwrap();
        let engine = Engine::open(dir.path(), &rand::rng().random()).unwrap();
        let call = |method: &str, args: Value| engine.call(method, &args.to_string()).unwrap();
        call(
            "settings.set",
            json!({"key": "settings", "value": {
                "api.profiles": [{"id": "a1", "url": format!("http://127.0.0.1:{port}/v1"), "key": "k1"}],
                "api.profile": "a1",
            }}),
        );
        call("secrets.set", json!({"key": "api.key.k1", "value": "k3y"}));
        let character = call(
            "characters.save",
            json!({"name": "Sera", "first_mes": "Hi {{user}}."}),
        );
        let chat = call("chats.open", json!({"id": character}));
        call("messages.send", json!({"chat_id": chat, "text": "hello"}));
        call("generate.start", json!({"chat_id": chat, "mode": "new"}));
        (dir, engine, chat)
    }

    /// Each message's shown text, and the last one's id.
    fn texts(engine: &Engine, chat: &Value) -> (Vec<String>, Value) {
        let messages = engine
            .call("messages.list", &json!({"chat_id": chat}).to_string())
            .unwrap();
        let messages = messages.as_array().unwrap();
        let last = messages.last().and_then(|m| m.get("id")).cloned();
        let shown = messages
            .iter()
            .map(|m| {
                m.pointer("/swipes/0")
                    .and_then(Value::as_str)
                    .unwrap()
                    .to_owned()
            })
            .collect();
        (shown, last.unwrap_or(Value::Null))
    }

    #[test]
    fn a_reply_is_saved_while_it_streams_without_identifying_headers() {
        let mut rng = rand::rng();
        // Multi-byte characters too: the app is sent each poll's new bytes from where it left off.
        let alphabet: Vec<char> = ('a'..='z').chain(['é', '猫', '🦀']).collect();
        let reply: String = (0..rng.random_range(20..200))
            .map(|_| *alphabet.choose(&mut rng).unwrap())
            .collect();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let (open, gate) = std::sync::mpsc::channel();
        let server = serve_once(listener, reply.clone(), gate);

        let (_dir, engine, chat) = replying(port);
        let call = |method: &str, args: Value| engine.call(method, &args.to_string()).unwrap();
        let texts = || texts(&engine, &chat).0;
        let mut streamed = String::new();
        let mut poll = || {
            let state = call(
                "generate.poll",
                json!({"chat_id": chat, "text": streamed.len(), "wait_ms": 20}),
            );
            let at = state.get("text_at").and_then(Value::as_u64).unwrap();
            streamed.truncate(usize::try_from(at).unwrap());
            streamed.push_str(state.get("text").and_then(Value::as_str).unwrap());
            state
        };
        let half = &reply[..reply.floor_char_boundary(reply.len() / 2)];
        let started = std::time::Instant::now();
        while texts().last().map(String::as_str) != Some(half) {
            assert!(
                started.elapsed().as_secs() < 10,
                "the stalled half was never saved"
            );
            assert_eq!(poll().get("running"), Some(&json!(true)));
        }
        open.send(()).unwrap();
        let done = loop {
            let state = poll();
            if state.get("running") == Some(&json!(false)) {
                break state;
            }
        };
        assert_eq!(done.get("error"), Some(&Value::Null));
        assert_eq!(streamed, reply);

        assert_eq!(texts(), ["Hi User.", "hello", reply.as_str()]);
        let head = server.join().unwrap().to_ascii_lowercase();
        assert!(head.starts_with("post /v1/chat/completions "), "{head}");
        assert!(head.contains("authorization: bearer k3y"));
        for header in ["user-agent", "origin", "referer", "cookie", "x-"] {
            assert!(
                !head.contains(&format!("\r\n{header}")),
                "sent {header}: {head}"
            );
        }
    }

    #[test]
    fn a_reply_cut_off_partway_is_kept_with_a_warning() {
        let mut rng = rand::rng();
        let reply: String = (0..rng.random_range(20..200))
            .map(|_| rng.random_range('a'..='z'))
            .collect();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let (open, gate) = std::sync::mpsc::channel();
        let server = serve_once(listener, reply.clone(), gate);
        let (_dir, engine, chat) = replying(port);
        drop(open);
        let mut warnings = Vec::new();
        let done = loop {
            let state = engine
                .call(
                    "generate.poll",
                    &json!({"chat_id": chat, "wait_ms": 20}).to_string(),
                )
                .unwrap();
            warnings.extend(
                state
                    .get("warning")
                    .and_then(Value::as_str)
                    .map(str::to_owned),
            );
            if state.get("running") == Some(&json!(false)) {
                break state;
            }
        };
        assert_eq!(done.get("error"), Some(&Value::Null));
        assert!(
            matches!(&warnings[..], [w] if w.contains("cut off")),
            "{warnings:?}"
        );
        let half = &reply[..reply.floor_char_boundary(reply.len() / 2)];
        assert_eq!(
            texts(&engine, &chat).0.last().map(String::as_str),
            Some(half)
        );
        server.join().unwrap();
    }

    #[test]
    fn replies_in_two_chats_stream_side_by_side_and_stop_apart() {
        let mut rng = rand::rng();
        let mut word = || -> String {
            (0..rng.random_range(20..200))
                .map(|_| rng.random_range('a'..='z'))
                .collect()
        };
        let replies = [word(), word()];
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let (gates, servers): (Vec<_>, Vec<_>) = replies
            .iter()
            .map(|reply| {
                let (open, gate) = std::sync::mpsc::channel();
                let server = serve_once(listener.try_clone().unwrap(), reply.clone(), gate);
                (open, server)
            })
            .unzip();
        let (_dir, engine, first) = replying(port);
        let call = |method: &str, args: Value| engine.call(method, &args.to_string());
        let hello = texts(&engine, &first).1;
        let second = call("chats.branch", json!({"id": hello})).unwrap();
        call("generate.start", json!({"chat_id": second, "mode": "new"})).unwrap();
        assert!(call("generate.start", json!({"chat_id": first, "mode": "new"})).is_err());

        let half = |r: &String| r[..r.len() / 2].to_owned();
        let last = |chat: &Value| texts(&engine, chat).0.pop().unwrap();
        let started = std::time::Instant::now();
        let mut halves = [half(&replies[0]), half(&replies[1])];
        halves.sort();
        while {
            let mut now = [last(&first), last(&second)];
            now.sort();
            now != halves
        } {
            assert!(started.elapsed().as_secs() < 10, "both halves never saved");
            std::thread::sleep(std::time::Duration::from_millis(5));
        }

        let stopped = last(&first);
        call("generate.stop", json!({"chat_id": first})).unwrap();
        let poll =
            |chat: &Value| call("generate.poll", json!({"chat_id": chat, "wait_ms": 20})).unwrap();
        assert_eq!(poll(&first).get("running"), Some(&json!(false)));
        assert_eq!(poll(&second).get("running"), Some(&json!(true)));
        for open in gates {
            open.send(()).unwrap();
        }
        while poll(&second).get("running") != Some(&json!(false)) {}
        for server in servers {
            let _ = server.join();
        }

        assert_eq!(last(&first), stopped);
        let finished = replies.iter().find(|r| half(r) != stopped).unwrap();
        assert_eq!(&last(&second), finished);
    }

    /// Answers one request after another with `replies` (whole JSON completions); returns each
    /// request's body.
    fn serve_all(
        listener: TcpListener,
        replies: Vec<Value>,
    ) -> std::thread::JoinHandle<Vec<Value>> {
        std::thread::spawn(move || {
            replies
                .into_iter()
                .map(|reply| {
                    let (stream, _) = listener.accept().unwrap();
                    let mut reader = BufReader::new(stream.try_clone().unwrap());
                    let mut head = String::new();
                    while !head.ends_with("\r\n\r\n") {
                        reader.read_line(&mut head).unwrap();
                    }
                    let length: u64 = head
                        .lines()
                        .find_map(|l| {
                            l.to_ascii_lowercase()
                                .strip_prefix("content-length:")
                                .map(|v| v.trim().parse().unwrap())
                        })
                        .unwrap();
                    let mut body = Vec::new();
                    reader.take(length).read_to_end(&mut body).unwrap();
                    let reply = reply.to_string();
                    let mut stream = stream;
                    write!(
                        stream,
                        "HTTP/1.1 200 OK\r\ncontent-type: application/json\r\ncontent-length: {}\r\n\
                         connection: close\r\n\r\n{reply}",
                        reply.len()
                    )
                    .unwrap();
                    serde_json::from_slice(&body).unwrap()
                })
                .collect()
        })
    }

    #[test]
    fn a_summary_covers_all_but_the_newest_message_and_goes_after_the_main_prompt() {
        let mut rng = rand::rng();
        let mut word = || -> String {
            (0..rng.random_range(5..30))
                .map(|_| rng.random_range('a'..='z'))
                .collect()
        };
        let summary = word();
        let said: Vec<String> = (0..rand::rng().random_range(3..12))
            .map(|_| word())
            .collect();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let whole = |content: &str| json!({"choices": [{"message": {"content": content}}]});
        let server = serve_all(
            listener,
            vec![whole(&format!("<think>hm</think> {summary}")), whole("ok")],
        );
        let dir = tempfile::tempdir().unwrap();
        let engine = Engine::open(dir.path(), &rand::rng().random()).unwrap();
        let call = |method: &str, args: Value| engine.call(method, &args.to_string()).unwrap();
        call(
            "settings.set",
            json!({"key": "settings", "value": {
                "api.profiles": [{"id": "a1", "url": format!("http://127.0.0.1:{port}/v1")}],
                "openai.stream": false,
                "ext.summary.enabled": true,
            }}),
        );
        let character = call("characters.save", json!({"name": "Sera"}));
        let chat = call("chats.open", json!({"id": character}));
        for text in &said {
            call("messages.send", json!({"chat_id": chat, "text": text}));
        }

        let done = call("ext.summarize", json!({"chat_id": chat}));
        assert_eq!(done.get("result"), Some(&json!(true)));
        assert_eq!(done.pointer("/state/summary/text"), Some(&json!(summary)));
        call("generate.start", json!({"chat_id": chat, "mode": "new"}));
        while call("generate.poll", json!({"chat_id": chat, "wait_ms": 20})).get("running")
            != Some(&json!(false))
        {}

        let bodies = server.join().unwrap();
        let [asked, replied] = bodies.as_slice() else {
            panic!("{} requests", bodies.len());
        };
        let folded = asked
            .pointer("/messages/1/content")
            .and_then(Value::as_str)
            .unwrap();
        let (newest, older) = said.split_last().unwrap();
        assert!(older.iter().all(|t| folded.contains(t.as_str())));
        assert!(!folded.contains(newest.as_str()));
        let sent: Vec<&str> = replied
            .get("messages")
            .and_then(Value::as_array)
            .unwrap()
            .iter()
            .filter_map(|m| m.get("content").and_then(Value::as_str))
            .collect();
        let at = sent
            .iter()
            .position(|m| *m == format!("[Summary of the story so far: {summary}]"))
            .unwrap();
        assert!(sent.get(at - 1).unwrap().contains("Sera"));
        assert!(sent.ends_with(&said.iter().map(String::as_str).collect::<Vec<_>>()));

        let restored = call("ext.summary.restore", json!({"chat_id": chat}));
        assert_eq!(restored.pointer("/state/summary/text"), Some(&json!("")));
    }

    #[test]
    fn a_reply_deleted_while_it_streams_stays_deleted() {
        let mut rng = rand::rng();
        let reply: String = (0..rng.random_range(20..200))
            .map(|_| rng.random_range('a'..='z'))
            .collect();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let (open, gate) = std::sync::mpsc::channel();
        let server = serve_once(listener, reply.clone(), gate);
        let (_dir, engine, chat) = replying(port);
        let call = |method: &str, args: Value| engine.call(method, &args.to_string()).unwrap();

        let half = &reply[..reply.len() / 2];
        let saved = loop {
            let (shown, last) = texts(&engine, &chat);
            if shown.last().map(String::as_str) == Some(half) {
                break last;
            }
            std::thread::sleep(std::time::Duration::from_millis(5));
        };
        call("messages.delete", json!({"id": saved}));
        open.send(()).unwrap();
        let _ = server.join();

        assert_eq!(
            call("generate.poll", json!({"chat_id": chat})).get("running"),
            Some(&json!(false))
        );
        assert_eq!(texts(&engine, &chat).0, ["Hi User.", "hello"]);
    }

    #[test]
    fn a_card_edit_reaches_only_chats_left_untouched() {
        let mut rng = rand::rng();
        let mut words = |n: usize| -> Vec<String> {
            (0..n)
                .map(|_| {
                    (0..rng.random_range(5..60))
                        .map(|_| rng.random_range('a'..='z'))
                        .collect()
                })
                .collect()
        };
        let (old, new) = (words(2), words(3));
        let dir = tempfile::tempdir().unwrap();
        let engine = Engine::open(dir.path(), &rand::rng().random()).unwrap();
        let call = |method: &str, args: Value| engine.call(method, &args.to_string()).unwrap();
        let card = |id: i64, greetings: &[String]| {
            let (first, alternate) = greetings.split_first().unwrap();
            json!({"id": id, "name": "Sera", "first_mes": first, "alternate_greetings": alternate})
        };
        let id = call("characters.save", card(0, &old)).as_i64().unwrap();
        let messages = |chat: &Value| call("messages.list", json!({"chat_id": chat}));
        let new_chat = || {
            let chat = call("chats.create", json!({"id": id}));
            let greeting = messages(&chat).pointer("/0/id").unwrap().clone();
            (chat, greeting)
        };

        let (untouched, greeting) = new_chat();
        let (picked, picked_greeting) = new_chat();
        call(
            "messages.swipe",
            json!({"id": picked_greeting, "swipe_id": 1}),
        );
        let (edited, edited_greeting) = new_chat();
        call(
            "messages.edit",
            json!({"id": edited_greeting, "text": "my own opening"}),
        );
        let (deleted, deleted_greeting) = new_chat();
        call("messages.delete", json!({"id": deleted_greeting}));
        let (replied, _) = new_chat();
        let sent = call(
            "messages.send",
            json!({"chat_id": replied, "text": "hello"}),
        );
        call("messages.delete", json!({"id": sent.get("id")}));
        let branch = call("chats.branch", json!({"id": greeting}));
        let engaged = [&edited, &deleted, &replied, &branch];
        let before: Vec<Value> = engaged.iter().map(|c| messages(c)).collect();

        call("characters.save", card(id, &new));

        for (chat, swipe_id) in [(&untouched, 0), (&picked, 1)] {
            let m = messages(chat);
            assert_eq!(m.as_array().unwrap().len(), 1);
            assert_eq!(m.pointer("/0/swipes"), Some(&json!(new)));
            assert_eq!(m.pointer("/0/swipe_id"), Some(&json!(swipe_id)));
        }
        let after: Vec<Value> = engaged.iter().map(|c| messages(c)).collect();
        assert_eq!(after, before);
    }

    #[test]
    fn deleting_a_swipe_keeps_the_others_and_never_the_last_one() {
        let mut rng = rand::rng();
        let mut greetings: Vec<String> = (0..rng.random_range(2..8))
            .map(|i| format!("{i}-{}", rng.random::<u64>()))
            .collect();
        let dir = tempfile::tempdir().unwrap();
        let engine = Engine::open(dir.path(), &rng.random()).unwrap();
        let call = |method: &str, args: Value| engine.call(method, &args.to_string());
        let (first, alternate) = greetings.split_first().unwrap();
        let card = json!({"name": "Sera", "first_mes": first, "alternate_greetings": alternate});
        let id = call("characters.save", card).unwrap();
        let chat = call("chats.create", json!({"id": id})).unwrap();
        let greeting = || {
            let list = call("messages.list", json!({"chat_id": chat})).unwrap();
            let m = list.pointer("/0").unwrap();
            let shown = m
                .pointer(&format!("/swipes/{}", m.get("swipe_id").unwrap()))
                .cloned();
            (m.clone(), shown)
        };
        let m = greeting().0.get("id").cloned().unwrap();

        while greetings.len() > 1 {
            let shown = rng.random_range(0..greetings.len());
            let dropped = rng.random_range(0..greetings.len());
            call("messages.swipe", json!({"id": m, "swipe_id": shown})).unwrap();
            let next = |i: usize| greetings.get(i).map(|text| json!(text));
            let expected = if shown == dropped {
                next(dropped.saturating_add(1)).or_else(|| next(dropped.saturating_sub(1)))
            } else {
                next(shown)
            };
            call(
                "messages.delete_swipe",
                json!({"id": m, "swipe_id": dropped}),
            )
            .unwrap();
            greetings.remove(dropped);

            let (after, now_shown) = greeting();
            assert_eq!(after.get("swipes"), Some(&json!(greetings)));
            assert_eq!(now_shown, expected);
        }
        assert!(call("messages.delete_swipe", json!({"id": m, "swipe_id": 0})).is_err());
        assert_eq!(greeting().0.get("swipes"), Some(&json!(greetings)));
    }
}
