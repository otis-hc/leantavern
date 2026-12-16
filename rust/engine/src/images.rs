//! Image generation (`POST {base}/images/generations`), run as a job like a reply: the app starts
//! it, polls until it's done, and can stop it. Images are taken only as base64 in the reply, so no
//! second host is ever contacted, and each is sanitized ([`picture`]) before it's stored.

use crate::api::{self, Delta};
use crate::config::{self, Config};
use crate::error::{Error, Result};
use crate::model::ImageInfo;
use crate::picture::{self, Clean};
use crate::{Engine, generation, lock};
use base64_turbo::STANDARD;
use glomar::zeroize::Zeroizing;
use serde::Deserialize;
use serde::de::IgnoredAny;
use serde_json::{Map, Value, json};
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

const MAX_PROMPT: usize = 32_000;
const MAX_COUNT: u8 = 4;
/// How long the chat's model may take to write an image prompt.
const DESCRIBE_TIME: Duration = Duration::from_secs(300);
static SERIAL: AtomicU64 = AtomicU64::new(0);

/// What the app asks for.
#[derive(Debug, Deserialize)]
pub(crate) struct Generate {
    /// The connection profile; empty: the selected one.
    #[serde(default)]
    profile: String,
    #[serde(default)]
    model: String,
    prompt: String,
    /// Sent as given; empty: the server's default.
    #[serde(default)]
    size: String,
    #[serde(default)]
    quality: String,
    #[serde(default = "one")]
    n: u8,
    /// `key: value` lines merged into the body, as a connection's Additional Parameters.
    #[serde(default)]
    extra: String,
}

const fn one() -> u8 {
    1
}

impl Generate {
    fn body(&self) -> Result<Value> {
        let prompt = self.prompt.trim();
        if prompt.is_empty() {
            return Err(Error::Invalid("Write a prompt first.".into()));
        }
        if prompt.chars().count() > MAX_PROMPT {
            return Err(Error::Invalid(format!(
                "prompts are limited to {MAX_PROMPT} characters"
            )));
        }
        if !(1..=MAX_COUNT).contains(&self.n) {
            return Err(Error::Invalid(format!("ask for 1 to {MAX_COUNT} images")));
        }
        let mut body = Map::new();
        let model = self.model.trim();
        for (key, value) in [
            ("model", model),
            ("size", &self.size),
            ("quality", &self.quality),
        ] {
            if !value.trim().is_empty() {
                body.insert(key.into(), json!(value.trim()));
            }
        }
        for (key, value) in config::lines(&self.extra) {
            let value = serde_json::from_str(value).unwrap_or_else(|_| json!(value));
            body.insert(key.into(), value);
        }
        // After the extras, so they can't lift the limits or ask for a link. GPT Image models
        // always answer in base64 and refuse the parameter.
        body.insert("prompt".into(), json!(prompt));
        body.insert("n".into(), json!(self.n));
        if model.starts_with("gpt-image") {
            body.remove("response_format");
        } else {
            body.insert("response_format".into(), json!("b64_json"));
        }
        Ok(Value::Object(body))
    }
}

/// The generation in flight, until the app has seen it finish.
pub(crate) struct Job {
    serial: u64,
    task: tokio::task::AbortHandle,
    /// The new images' ids, or why there are none; `None` while running.
    outcome: Option<std::result::Result<Vec<i64>, String>>,
}

#[derive(Deserialize)]
struct Reply {
    #[serde(default)]
    data: Vec<Item>,
}

#[derive(Deserialize)]
struct Item {
    #[serde(default, deserialize_with = "crate::secret::deserialize_option")]
    b64_json: Option<Zeroizing<String>>,
    url: Option<IgnoredAny>,
    #[serde(default)]
    revised_prompt: String,
}

impl Engine {
    pub(crate) fn start_images(&self, a: &Generate) -> Result<()> {
        let body = a.body()?;
        let mut slot = lock(&self.images);
        if slot.as_ref().is_some_and(|j| j.outcome.is_none()) {
            return Err(Error::Invalid("An image is already on its way.".into()));
        }
        let backend = config::backend_for(&self.store(), &a.profile)?;
        let asked = a.n;
        let info = ImageInfo {
            prompt: a.prompt.trim().to_owned(),
            model: a.model.trim().to_owned(),
            size: a.size.trim().to_owned(),
            ..ImageInfo::default()
        };
        let serial = SERIAL.fetch_add(1, Ordering::Relaxed);
        let (jobs, store, log) = (
            Arc::clone(&self.images),
            Arc::clone(&self.store),
            Arc::clone(&self.log),
        );
        let task = self.runtime.spawn(async move {
            let outcome = generate(&backend, &body, asked, &log)
                .await
                .and_then(|images| {
                    let store = lock(&store);
                    store.atomic(|| {
                        images
                            .iter()
                            .map(|(clean, revised_prompt)| {
                                let info = ImageInfo {
                                    revised_prompt: revised_prompt.clone(),
                                    width: clean.width,
                                    height: clean.height,
                                    ..info.clone()
                                };
                                store.add_image(&info, clean)
                            })
                            .collect()
                    })
                });
            if let Err(e) = &outcome {
                log.write("error", || format!("image generation: {}", e.logged()));
            }
            if let Some(job) = lock(&jobs).as_mut().filter(|j| j.serial == serial) {
                job.outcome = Some(outcome.map_err(|e| e.to_string()));
            }
        });
        *slot = Some(Job {
            serial,
            task: task.abort_handle(),
            outcome: None,
        });
        drop(slot);
        Ok(())
    }

    /// `{running, ids, error}`. Once it reports finishing, the job is gone.
    pub(crate) fn poll_images(&self) -> Value {
        let mut slot = lock(&self.images);
        let finished = match slot.as_ref().map(|j| j.outcome.is_some()) {
            None => return json!({"running": false, "ids": [], "error": null}),
            Some(false) => return json!({"running": true, "ids": [], "error": null}),
            Some(true) => slot.take().and_then(|j| j.outcome),
        };
        drop(slot);
        match finished {
            Some(Ok(ids)) => json!({"running": false, "ids": ids, "error": null}),
            Some(Err(e)) => json!({"running": false, "ids": [], "error": e}),
            None => json!({"running": false, "ids": [], "error": null}),
        }
    }

    pub(crate) fn stop_images(&self) {
        let job = lock(&self.images).take();
        if let Some(job) = job {
            job.task.abort();
        }
    }
}

/// Asks the server for `asked` images and sanitizes what came, off the runtime's thread.
async fn generate(
    backend: &api::Backend,
    body: &Value,
    asked: u8,
    log: &crate::log::Log,
) -> Result<Vec<(Clean, String)>> {
    let raw = api::images(backend, body, log).await?;
    let reply: Reply = serde_json::from_slice(&raw)?;
    drop(raw);
    if reply.data.is_empty() {
        return Err(Error::Invalid(
            "The server sent no images. Check that the model makes images.".into(),
        ));
    }
    // Each costs a decode that can't be stopped once started, and a place in the gallery.
    if reply.data.len() > usize::from(asked) {
        return Err(Error::Invalid(format!(
            "the server sent {} images for {asked} asked",
            reply.data.len()
        )));
    }
    let mut encoded = Vec::with_capacity(reply.data.len());
    for item in reply.data {
        let Some(b64) = item.b64_json else {
            return Err(Error::Invalid(if item.url.is_some() {
                "the server sent a link instead of the image: only images sent in the reply \
                 (b64_json) are taken"
                    .into()
            } else {
                "the server sent an item without an image".into()
            }));
        };
        // Checked before decoding, so an oversized one isn't allocated for.
        if (b64.len() / 4).saturating_mul(3) > picture::MAX_ENCODED {
            return Err(Error::Invalid(
                "The image is over 16 MiB, more than the app accepts.".into(),
            ));
        }
        let b64 = b64.trim();
        let mut bytes = Zeroizing::new(vec![0_u8; STANDARD.decoded_len_estimate(b64.len())]);
        let length = STANDARD
            .decode_slice(b64, bytes.as_mut_slice())
            .map_err(|_| {
                Error::Invalid("The server sent an image that couldn't be read.".into())
            })?;
        bytes.truncate(length);
        let revised: String = item.revised_prompt.chars().take(MAX_PROMPT).collect();
        encoded.push((bytes, revised));
    }
    tokio::task::spawn_blocking(move || {
        encoded
            .into_iter()
            .map(|(bytes, revised)| Ok((picture::sanitize(&bytes)?, revised)))
            .collect()
    })
    .await
    .map_err(|_| Error::Invalid("The image couldn't be decoded.".into()))?
}

/// What the chat's model is asked to describe for a prompt.
#[derive(Debug, Clone, Copy, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum Subject {
    Character,
    Persona,
    Last,
    Scene,
}

impl Subject {
    /// The setting that overrides [`Self::default_instruction`].
    const fn key(self) -> &'static str {
        match self {
            Self::Character => "images.instruct.character",
            Self::Persona => "images.instruct.persona",
            Self::Last => "images.instruct.last",
            Self::Scene => "images.instruct.scene",
        }
    }

    /// Every subject's default instruction, for the app to start an edit from.
    pub(crate) fn defaults() -> Value {
        json!({
            "character": Self::Character.default_instruction(),
            "persona": Self::Persona.default_instruction(),
            "last": Self::Last.default_instruction(),
            "scene": Self::Scene.default_instruction(),
        })
    }

    pub(crate) const fn default_instruction(self) -> &'static str {
        match self {
            Self::Character => {
                "Describe {{char}} for an image generator, as one comma-separated list of visual \
                 keywords: species, gender, age, build, face, hair, eyes, clothing, accessories. \
                 Only what a camera would see: no names, personality, sounds or smells, and no \
                 full sentences. Begin with \"portrait,\"."
            }
            Self::Persona => {
                "Describe {{user}} for an image generator, as one comma-separated list of visual \
                 keywords: species, gender, age, build, face, hair, eyes, clothing, accessories. \
                 Only what a camera would see: no names, personality, sounds or smells, and no \
                 full sentences. Begin with \"portrait,\"."
            }
            Self::Last => {
                "Describe the scene of the last message for an image generator, as one \
                 comma-separated list of visual keywords: who is there and how they look, what \
                 they're doing, the place, the lighting and the mood. Only what a camera would \
                 see: no names, dialogue or thoughts, and no full sentences."
            }
            Self::Scene => {
                "Describe the current scene of this story for an image generator, as one \
                 comma-separated list of visual keywords: the setting, the characters present and \
                 how they look, the action, the lighting, the time of day and the mood. Only what \
                 a camera would see: no names, dialogue or thoughts, and no full sentences."
            }
        }
    }
}

#[derive(Debug, Deserialize)]
pub(crate) struct Describe {
    chat_id: i64,
    subject: Subject,
}

impl Engine {
    /// The chat's model writes an image prompt about `subject`; nothing is saved to the chat.
    pub(crate) fn describe(&self, a: &Describe) -> Result<String> {
        let store = self.store();
        let instruction =
            Config::load(&store)?.text(a.subject.key(), a.subject.default_instruction());
        let request = generation::side_request(&store, a.chat_id, &instruction, true);
        drop(store);
        let (backend, messages, sampling) = request?;
        let mut text = Zeroizing::new(String::new());
        let request = api::chat(&backend, &messages, &sampling, &self.log, |delta| {
            if let Delta::Text(t) = delta {
                text.push_str(t);
            }
        });
        // The app waits on this, and other server checks queue behind it.
        let request = api::within(DESCRIBE_TIME, request);
        self.until_closing(request)?;
        Ok(text.trim().to_owned())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::Engine;
    use image::codecs::png::PngEncoder;
    use image::{ExtendedColorType, ImageEncoder, Rgba, RgbaImage};
    use rand::RngExt;
    use std::io::{BufRead, BufReader, Read, Write};
    use std::net::TcpListener;

    /// Answers one request with `body`; returns the request head and body.
    fn serve_once(body: String) -> (u16, std::thread::JoinHandle<(String, Value)>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = std::thread::spawn(move || {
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
            let mut request = Vec::new();
            reader.take(length).read_to_end(&mut request).unwrap();
            let mut stream = stream;
            write!(
                stream,
                "HTTP/1.1 200 OK\r\ncontent-type: application/json\r\ncontent-length: {}\r\n\
                 connection: close\r\n\r\n{body}",
                body.len()
            )
            .unwrap();
            (head, serde_json::from_slice(&request).unwrap())
        });
        (port, server)
    }

    fn engine_for(port: u16) -> (tempfile::TempDir, Engine) {
        let dir = tempfile::tempdir().unwrap();
        let engine = Engine::open(dir.path(), &rand::rng().random()).unwrap();
        engine
            .call(
                "settings.set",
                &json!({"key": "settings", "value": {
                    "api.profiles": [{"id": "a1", "url": format!("http://127.0.0.1:{port}/v1")}],
                }})
                .to_string(),
            )
            .unwrap();
        (dir, engine)
    }

    fn finish(engine: &Engine) -> Value {
        loop {
            let state = engine.call("images.poll", "").unwrap();
            if state.get("running") == Some(&json!(false)) {
                return state;
            }
            std::thread::sleep(std::time::Duration::from_millis(5));
        }
    }

    #[test]
    fn images_arrive_sanitized_and_links_are_refused() {
        let mut rng = rand::rng();
        let count = rng.random_range(1..=MAX_COUNT);
        let images: Vec<RgbaImage> = (0..count)
            .map(|_| {
                let (w, h) = (rng.random_range(1..64), rng.random_range(1..64));
                RgbaImage::from_fn(w, h, |_, _| Rgba(rng.random()))
            })
            .collect();
        let data: Vec<Value> = images
            .iter()
            .map(|image| {
                let mut png = Vec::new();
                PngEncoder::new(&mut png)
                    .write_image(
                        image,
                        image.width(),
                        image.height(),
                        ExtendedColorType::Rgba8,
                    )
                    .unwrap();
                json!({"b64_json": STANDARD.encode(&png), "revised_prompt": "a fox"})
            })
            .collect();
        let (port, server) = serve_once(json!({ "data": data }).to_string());
        let (_dir, engine) = engine_for(port);
        let prompt: String = (0..rng.random_range(5..80))
            .map(|_| rng.random_range('a'..='z'))
            .collect();
        engine
            .call(
                "images.start",
                &json!({"model": "flux", "prompt": prompt, "n": count,
                    "extra": "response_format: url\nn: 100"})
                .to_string(),
            )
            .unwrap();
        let done = finish(&engine);
        assert_eq!(done.get("error"), Some(&Value::Null));

        let (head, request) = server.join().unwrap();
        let head = head.to_ascii_lowercase();
        assert!(head.starts_with("post /v1/images/generations "), "{head}");
        for header in ["user-agent", "origin", "referer", "cookie", "x-"] {
            assert!(!head.contains(&format!("\r\n{header}")), "sent {header}");
        }
        assert_eq!(request.get("response_format"), Some(&json!("b64_json")));
        assert_eq!(request.get("n"), Some(&json!(count)));
        assert_eq!(request.get("prompt"), Some(&json!(prompt)));

        let listed = engine.call("images.list", "{}").unwrap();
        let listed = listed.as_array().unwrap();
        assert_eq!(listed.len(), images.len());
        // Newest first: the last image of the reply was stored last.
        for (entry, image) in listed.iter().zip(images.iter().rev()) {
            assert_eq!(entry.get("prompt"), Some(&json!(prompt)));
            assert_eq!(entry.get("width"), Some(&json!(image.width())));
            let id = entry.get("id").unwrap();
            let png = engine
                .export("images.png", &json!({"id": id}).to_string())
                .unwrap();
            assert_eq!(&image::load_from_memory(&png).unwrap().into_rgba8(), image);
        }

        let (port, server) =
            serve_once(json!({ "data": data.iter().chain(&data).collect::<Vec<_>>() }).to_string());
        let (_dir, engine) = engine_for(port);
        engine
            .call(
                "images.start",
                &json!({"prompt": prompt, "n": count}).to_string(),
            )
            .unwrap();
        let error = finish(&engine).get("error").cloned().unwrap();
        assert!(error.as_str().unwrap().contains("asked"), "{error}");
        server.join().unwrap();
        assert_eq!(engine.call("images.list", "{}").unwrap(), json!([]));

        let (port, server) =
            serve_once(json!({"data": [{"url": "https://elsewhere.example/a.png"}]}).to_string());
        let (_dir, engine) = engine_for(port);
        engine
            .call("images.start", &json!({"prompt": prompt}).to_string())
            .unwrap();
        let refused = finish(&engine);
        assert!(
            refused
                .get("error")
                .and_then(Value::as_str)
                .unwrap()
                .contains("link")
        );
        server.join().unwrap();
        assert_eq!(engine.call("images.list", "{}").unwrap(), json!([]));
    }
}
