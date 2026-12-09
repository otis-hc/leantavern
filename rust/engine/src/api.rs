//! Talking to OpenAI-compatible servers (`GET {base}/models`, `POST {base}/chat/completions`).
//!
//! Requests carry only what the server needs: no User-Agent, Origin, Referer, cookies or client
//! identifiers, and only the sampler values the user moved off their neutral defaults. Each
//! operation gets a fresh client, so nothing (connections, TLS sessions) links one to the next.

use crate::error::{Error, Result};
use crate::http::{Client, Host, Request, Response, Url, not_found, printable};
use crate::log::{self, Log};
use crate::proxy::Proxy;
use glomar::zeroize::Zeroizing;
use regex::Regex;
use rustls::crypto::CryptoProvider;
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};
use std::cmp::Ordering;
use std::fmt::Write;
use std::net::{IpAddr, SocketAddr};
use std::sync::{Arc, PoisonError, RwLock};
use std::time::Duration;

/// Bodies above this are refused: a misbehaving server can't fill the phone's memory.
const MAX_BODY: usize = 8 << 20;
/// An image reply carries its images as base64: up to four large ones fit.
const MAX_IMAGE_BODY: usize = 48 << 20;
/// The most text and reasoning a reply may bring, whatever `max_tokens` said: the app draws and
/// saves it whole, so a server ignoring the limit mustn't be able to stall or exhaust either.
const MAX_REPLY: usize = 1 << 20;
/// The longest a reply may stream. A server trickling bytes in under the idle timeout would
/// otherwise keep it, and the data left open for it, running for good.
const MAX_REPLY_TIME: Duration = Duration::from_mins(30);
/// How long a refusal's body may take: it only feeds the error message.
const ERROR_BODY_TIME: Duration = Duration::from_secs(30);
/// What a server's error message is cut to.
const MAX_ERROR: usize = 300;
const TOO_LARGE: &str = "The server's reply is larger than the app accepts.";
/// Looking up a local name, which the system resolver could otherwise stall on for good.
const LOOKUP_TIMEOUT: Duration = Duration::from_secs(15);
/// The certificate authorities the device trusts, as [`trust`] last set them.
static ROOTS: RwLock<Option<Arc<rustls::RootCertStore>>> = RwLock::new(None);

/// The OpenAI-compatible server the user set up in the API panel.
pub(crate) struct Backend {
    /// Base URL, e.g. `http://127.0.0.1:5000/v1`.
    pub(crate) url: String,
    pub(crate) key: Zeroizing<String>,
    pub(crate) model: String,
    pub(crate) proxy: Option<Proxy>,
    pub(crate) extra: Extra,
    /// Where this server puts reasoning: one of [`REASONING_FIELDS`].
    pub(crate) reasoning_field: &'static str,
}

/// The message fields servers use for reasoning, the first the most common.
pub(crate) const REASONING_FIELDS: [&str; 2] = ["reasoning_content", "reasoning"];

/// "Additional Parameters": what the user adds to or takes out of every request.
#[derive(Debug, Clone, Default)]
pub(crate) struct Extra {
    /// Merged into the chat completion body, over what the app sets.
    pub(crate) body: Map<String, Value>,
    /// Body keys never sent.
    pub(crate) exclude: Vec<String>,
    pub(crate) headers: Vec<(String, String)>,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub(crate) enum Role {
    #[default]
    System,
    User,
    Assistant,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub(crate) struct ChatMessage {
    pub(crate) role: Role,
    pub(crate) content: String,
}

/// Generation settings. Values at their neutral default aren't sent.
#[derive(Debug, Clone)]
pub(crate) struct Sampling {
    /// `None`: no limit sent, the server decides.
    pub(crate) max_tokens: Option<u32>,
    pub(crate) temperature: f64,
    pub(crate) top_p: f64,
    /// Negative: random.
    pub(crate) seed: i64,
    pub(crate) reasoning_effort: Option<Effort>,
    pub(crate) verbosity: Option<&'static str>,
    /// Off: the reply comes as one JSON completion, so its pieces' sizes and timing never cross
    /// the network.
    pub(crate) stream: bool,
}

impl Default for Sampling {
    fn default() -> Self {
        Self {
            max_tokens: Some(300),
            temperature: 1.0,
            top_p: 1.0,
            seed: -1,
            reasoning_effort: None,
            verbosity: None,
            stream: true,
        }
    }
}

/// "Reasoning Effort", sent the way the server takes it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Effort {
    Minimum,
    Low,
    Medium,
    High,
    Maximum,
}

impl Effort {
    /// `reasoning_effort` for OpenAI-compatible servers.
    const fn openai(self) -> &'static str {
        match self {
            Self::Minimum | Self::Low => "low",
            Self::Medium => "medium",
            Self::High | Self::Maximum => "high",
        }
    }

    /// `reasoning.effort` for `OpenRouter`, which has a level past each end.
    const fn openrouter(self) -> &'static str {
        match self {
            Self::Minimum => "minimal",
            Self::Low => "low",
            Self::Medium => "medium",
            Self::High => "high",
            Self::Maximum => "xhigh",
        }
    }
}

/// `OpenRouter` takes its own form of some parameters; the endpoint tells it apart.
fn is_openrouter(url: &Url) -> bool {
    matches!(url.host(), Host::Domain(h) if h == "openrouter.ai" || h.ends_with(".openrouter.ai"))
}

/// A piece of the reply as it arrives.
#[derive(Debug, Clone, Copy)]
pub(crate) enum Delta<'a> {
    Text(&'a str),
    /// Reasoning, and the field (of [`REASONING_FIELDS`]) it came in.
    Reasoning(&'a str, &'static str),
}

/// Lists the server's models; with `images`, only those that make images ([`makes_images`]).
pub(crate) async fn models(backend: &Backend, log: &Log, images: bool) -> Result<Vec<String>> {
    let (client, base) = connect(backend).await?;
    let request = Request::new("GET", base.join("models"));
    // The app waits on this call: a server that never answers mustn't hold it up for good.
    let body = within(Duration::from_secs(60), async {
        read(send(&client, backend, request, log).await?, MAX_BODY).await
    })
    .await?;
    log.write("response body", || log::body(&body));
    let parsed: Value = serde_json::from_slice(&body).map_err(unreadable)?;
    let mut ids: Vec<String> =
        parsed
            .get("data")
            .and_then(Value::as_array)
            .map_or_default(|list| {
                list.iter()
                    .filter(|m| !images || makes_images(m))
                    .filter_map(|m| m.get("id").and_then(Value::as_str).map(str::to_owned))
                    .collect()
            });
    ids.sort_by(|a, b| by_version(a, b));
    Ok(ids)
}

/// Image model families, for servers whose model list says nothing of what each model makes.
const IMAGE_FAMILIES: [&str; 18] = [
    "gpt-image",
    "dall-e",
    "imagen",
    "flux",
    "stable-diffusion",
    "sdxl",
    "sd3",
    "sd-",
    "midjourney",
    "ideogram",
    "recraft",
    "seedream",
    "hidream",
    "qwen-image",
    "kandinsky",
    "playground-v",
    "cogview",
    "kolors",
];

/// Whether a `/models` entry makes images: by what the server says (`OpenRouter`'s output
/// modalities, a `type` of `image`), else by a known family in its id.
fn makes_images(model: &Value) -> bool {
    let outputs = model
        .pointer("/architecture/output_modalities")
        .and_then(Value::as_array);
    if let Some(outputs) = outputs {
        return outputs.iter().any(|m| m == "image");
    }
    if let Some(kind) = model.get("type").and_then(Value::as_str) {
        return kind == "image";
    }
    let id = model
        .get("id")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_ascii_lowercase();
    IMAGE_FAMILIES.iter().any(|family| id.contains(family))
}

/// Model ids by name, newer versions first: `glm-5.3` before `glm-5.2`, `gpt-10` before `gpt-9`.
/// Runs of digits compare as numbers, larger first; text compares alphabetically, ignoring case,
/// and an id comes before its longer variants (`gpt-4o` before `gpt-4o-mini`).
fn by_version(a: &str, b: &str) -> Ordering {
    let (mut left, mut right) = (runs(a), runs(b));
    loop {
        let order = match (left.next(), right.next()) {
            (None, None) => return a.cmp(b),
            (None, Some(_)) => return Ordering::Less,
            (Some(_), None) => return Ordering::Greater,
            (Some(mine), Some(theirs)) if is_number(mine) && is_number(theirs) => {
                let mine = mine.trim_start_matches('0');
                let theirs = theirs.trim_start_matches('0');
                theirs.len().cmp(&mine.len()).then_with(|| theirs.cmp(mine))
            }
            (Some(mine), Some(theirs)) => mine
                .bytes()
                .map(|byte| byte.to_ascii_lowercase())
                .cmp(theirs.bytes().map(|byte| byte.to_ascii_lowercase())),
        };
        if order != Ordering::Equal {
            return order;
        }
    }
}

/// `s` cut where it changes between digits and anything else.
fn runs(s: &str) -> impl Iterator<Item = &str> {
    let mut rest = s;
    std::iter::from_fn(move || {
        let digits = rest.chars().next()?.is_ascii_digit();
        let end = rest
            .find(|c: char| c.is_ascii_digit() != digits)
            .unwrap_or(rest.len());
        let (run, tail) = rest.split_at(end);
        rest = tail;
        Some(run)
    })
}

fn is_number(run: &str) -> bool {
    run.bytes().all(|c| c.is_ascii_digit())
}

/// `POST {base}/images/generations` with `body`; the whole reply, which holds the images. Not
/// logged: it's mostly base64.
pub(crate) async fn images(
    backend: &Backend,
    body: &Value,
    log: &Log,
) -> Result<Zeroizing<Vec<u8>>> {
    let (client, base) = connect(backend).await?;
    let mut request = Request::new("POST", base.join("images/generations"));
    request.header(
        "content-type",
        Zeroizing::new("application/json".into()),
        false,
    )?;
    request.body = Zeroizing::new(serde_json::to_vec(body)?);
    // Image models can take minutes, but not forever.
    within(Duration::from_secs(300), async {
        read(send(&client, backend, request, log).await?, MAX_IMAGE_BODY).await
    })
    .await
}

pub(crate) async fn within<T>(limit: Duration, work: impl Future<Output = Result<T>>) -> Result<T> {
    tokio::time::timeout(limit, work)
        .await
        .map_err(|_| Error::Dropped("The server took too long."))?
}

/// Runs one chat completion, handing the reply to `on_delta` piece by piece as it streams, or
/// whole once it's complete.
pub(crate) async fn chat(
    backend: &Backend,
    messages: &[ChatMessage],
    sampling: &Sampling,
    log: &Log,
    mut on_delta: impl FnMut(Delta<'_>),
) -> Result<()> {
    let (client, base) = connect(backend).await?;
    let mut request = Request::new("POST", base.join("chat/completions"));
    request.header(
        "content-type",
        Zeroizing::new("application/json".into()),
        false,
    )?;
    request.body = Zeroizing::new(serde_json::to_vec(&request_body(
        &backend.model,
        messages,
        sampling,
        &backend.extra,
        backend.reasoning_field,
        is_openrouter(&base),
    ))?);
    let mut raw = log.on().then(|| Zeroizing::new(Vec::new()));
    let result = within(MAX_REPLY_TIME, async {
        let response = send(&client, backend, request, log).await?;
        events(response, &mut on_delta, raw.as_deref_mut()).await
    })
    .await;
    if let Some(raw) = raw {
        log.write("response stream", || log::body(&raw));
    }
    result
}

/// Where a reply stream stands after an event.
#[derive(Debug, PartialEq, Eq)]
enum Step {
    More,
    /// A choice gave its `finish_reason`: the reply is whole, though `[DONE]` may still follow.
    Finished,
    Done,
}

/// Server-sent events: `data: {json}` lines, ending with `data: [DONE]`, or with the connection
/// once a choice has finished. A server that ignores `stream` sends one JSON completion instead,
/// told apart by its opening `{`. The start of the raw stream is copied to `raw`, for the debug log.
async fn events(
    mut response: Response,
    on_delta: &mut impl FnMut(Delta<'_>),
    mut raw: Option<&mut Vec<u8>>,
) -> Result<()> {
    let mut pending = Zeroizing::new(Vec::new());
    let mut total: usize = 0;
    let mut finished = false;
    let mut budget = MAX_REPLY;
    // Undecided until the body's first visible byte.
    let mut whole = None;
    loop {
        // Only the new bytes are searched, so a long line arriving in pieces isn't rescanned.
        let mut from = pending.len();
        if !response.chunk(&mut pending).await? {
            break;
        }
        let chunk = pending.get(from..).unwrap_or_default();
        total = total.saturating_add(chunk.len());
        if total > MAX_BODY {
            return Err(Error::Invalid(TOO_LARGE.into()));
        }
        if let Some(raw) = raw.as_deref_mut() {
            let room = log::MAX_ENTRY.saturating_sub(raw.len());
            raw.extend(chunk.iter().take(room));
        }
        if whole.is_none() {
            whole = pending
                .iter()
                .find(|b| !b.is_ascii_whitespace())
                .map(|&b| b == b'{');
        }
        if whole != Some(false) {
            continue;
        }
        let mut consumed = 0;
        while let Some(relative_end) = pending
            .get(from..)
            .and_then(|new| new.iter().position(|&b| b == b'\n'))
        {
            let end = from.saturating_add(relative_end);
            let line = pending.get(consumed..=end).unwrap_or_default();
            match handle_event(line, &mut budget, on_delta)? {
                Step::Done => return Ok(()),
                Step::Finished => finished = true,
                Step::More => {}
            }
            consumed = end.saturating_add(1);
            from = consumed;
        }
        if consumed > 0 {
            pending.drain(..consumed);
        }
    }
    if whole == Some(true) {
        return completion(&pending, &mut budget, on_delta);
    }
    if !pending.trim_ascii().is_empty() {
        match handle_event(&pending, &mut budget, on_delta)? {
            Step::Done => return Ok(()),
            Step::Finished => finished = true,
            Step::More => {}
        }
    }
    if finished {
        return Ok(());
    }
    Err(Error::Dropped(
        "The reply ended before the server finished it.",
    ))
}

fn handle_event(
    line: &[u8],
    budget: &mut usize,
    on_delta: &mut impl FnMut(Delta<'_>),
) -> Result<Step> {
    let Some(data) = line.trim_ascii().strip_prefix(b"data:") else {
        return Ok(Step::More);
    };
    let data = data.trim_ascii();
    if data == b"[DONE]" {
        return Ok(Step::Done);
    }
    let event: Value = serde_json::from_slice(data).map_err(unreadable)?;
    if let Some(e) = event.get("error") {
        return Err(Error::Invalid(format!(
            "The server reported an error: {}",
            error_text(e)
        )));
    }
    if let Some(delta) = event.pointer("/choices/0/delta") {
        deliver(delta, budget, on_delta)?;
    }
    let finish = event.pointer("/choices/0/finish_reason");
    Ok(if finish.is_some_and(|f| !f.is_null()) {
        Step::Finished
    } else {
        Step::More
    })
}

/// A reply that came whole, not streamed.
fn completion(body: &[u8], budget: &mut usize, on_delta: &mut impl FnMut(Delta<'_>)) -> Result<()> {
    let reply: Value = serde_json::from_slice(body).map_err(unreadable)?;
    if let Some(e) = reply.get("error") {
        return Err(Error::Invalid(format!(
            "The server reported an error: {}",
            error_text(e)
        )));
    }
    let message = reply.pointer("/choices/0/message").ok_or_else(|| {
        Error::Http("The server's reply holds no message. Check the API URL.".into())
    })?;
    deliver(message, budget, on_delta)
}

/// Hands on what `message` holds, taken from what's left of the reply's `budget`. Empty pieces
/// (a role-only first event, a bare finish) are dropped: each delta costs the job's lock, a save
/// and a poll's wake-up.
fn deliver(
    message: &Value,
    budget: &mut usize,
    on_delta: &mut impl FnMut(Delta<'_>),
) -> Result<()> {
    let reasoning = reasoning(message);
    let text = text(message);
    let size = text
        .len()
        .saturating_add(reasoning.map_or(0, |(r, _)| r.len()));
    *budget = budget.checked_sub(size).ok_or_else(|| {
        Error::Invalid(format!(
            "The reply grew past {} MiB, more than a reply can be.",
            MAX_REPLY >> 20
        ))
    })?;
    if let Some((r, field)) = reasoning {
        on_delta(Delta::Reasoning(r, field));
    }
    if !text.is_empty() {
        on_delta(Delta::Text(text));
    }
    Ok(())
}

fn text(message: &Value) -> &str {
    message
        .get("content")
        .and_then(Value::as_str)
        .unwrap_or_default()
}

/// The first reasoning field with something in it: some servers send another, empty, beside it.
fn reasoning(message: &Value) -> Option<(&str, &'static str)> {
    REASONING_FIELDS.into_iter().find_map(|field| {
        let r = message.get(field)?.as_str()?;
        (!r.is_empty()).then_some((r, field))
    })
}

/// The messages as sent. A last assistant message holding a `<thinking>` block is the model's
/// reasoning so far: the block moves to `reasoning_field`, so the model carries it on.
fn messages_json(messages: &[ChatMessage], reasoning_field: &str) -> Value {
    let mut out = json!(messages);
    if let Some(last) = messages.last().filter(|m| m.role == Role::Assistant)
        && let Some((content, thinking)) = split_thinking(&last.content)
        && let Some(sent) = out
            .as_array_mut()
            .and_then(|a| a.last_mut())
            .and_then(Value::as_object_mut)
    {
        sent.insert("content".into(), json!(content));
        sent.insert(reasoning_field.into(), json!(thinking));
    }
    out
}

/// The text around the first `<thinking>` block, and the block's inside, which runs to the end
/// when it isn't closed.
fn split_thinking(text: &str) -> Option<(String, &str)> {
    let (before, rest) = text.split_once("<thinking>")?;
    let (inside, after) = rest.split_once("</thinking>").unwrap_or((rest, ""));
    Some((format!("{before}{after}"), inside))
}

fn request_body(
    model: &str,
    messages: &[ChatMessage],
    s: &Sampling,
    extra: &Extra,
    reasoning_field: &str,
    openrouter: bool,
) -> Value {
    let neutral = Sampling::default();
    let mut body = Map::new();
    if !model.is_empty() {
        body.insert("model".into(), json!(model));
    }
    body.insert("messages".into(), messages_json(messages, reasoning_field));
    if let Some(n) = s.max_tokens {
        body.insert("max_tokens".into(), json!(n));
    }
    for (name, value, default) in [
        ("temperature", s.temperature, neutral.temperature),
        ("top_p", s.top_p, neutral.top_p),
    ] {
        if value.total_cmp(&default).is_ne() {
            body.insert(name.into(), json!(value));
        }
    }
    if s.seed >= 0 {
        body.insert("seed".into(), json!(s.seed));
    }
    match s.reasoning_effort {
        Some(e) if openrouter => {
            body.insert(
                "reasoning".into(),
                json!({ "effort": e.openrouter(), "enabled": true }),
            );
        }
        Some(e) => {
            body.insert("reasoning_effort".into(), json!(e.openai()));
        }
        None => {}
    }
    if let Some(v) = s.verbosity {
        body.insert("verbosity".into(), json!(v));
    }
    body.extend(extra.body.clone());
    for key in &extra.exclude {
        body.remove(key);
    }
    // How the reply is read: extra parameters can't change it.
    body.insert("stream".into(), json!(s.stream));
    Value::Object(body)
}

async fn send(
    client: &Client<'_>,
    backend: &Backend,
    mut request: Request,
    log: &Log,
) -> Result<Response> {
    if !backend.key.is_empty() {
        let value = Zeroizing::new(format!("Bearer {}", backend.key.trim()));
        request.header("authorization", value, true).map_err(|_| {
            Error::Invalid(
                "The API key has characters a request can't carry. Check it for stray symbols."
                    .into(),
            )
        })?;
    }
    for (name, value) in &backend.extra.headers {
        // Kept out of the debug log when it looks like a credential.
        let sensitive = sensitive_header(&name.to_ascii_lowercase());
        request.header(name, Zeroizing::new(value.clone()), sensitive)?;
    }
    log.write("request", || describe(&request, backend.proxy.as_ref()));
    let response = client.send(&request).await?;
    let head = &response.head;
    let status = format!("{} {}", head.status, head.reason);
    log.write("response", || {
        let mut text = status.clone();
        for (name, value) in &head.headers {
            let shown = if sensitive_header(name) {
                "[hidden]"
            } else {
                value
            };
            let _ = write!(text, "\n{name}: {shown}");
        }
        text
    });
    if head.is_success() {
        return Ok(response);
    }
    let (code, reason) = (head.status, head.reason.clone());
    let body = within(ERROR_BODY_TIME, read(response, MAX_BODY))
        .await
        .unwrap_or_default();
    log.write("response body", || log::body(&body));
    let mut detail = error_detail(&body);
    if detail.eq_ignore_ascii_case(&status) {
        detail.clear();
    }
    Err(Error::Status {
        code,
        reason,
        detail,
    })
}

fn unreadable(_: serde_json::Error) -> Error {
    Error::Http("The server's reply isn't valid JSON. Check the API URL.".into())
}

/// What an error reply says: its JSON error message, an HTML page's title, or its text.
fn error_detail(body: &[u8]) -> String {
    if let Ok(v) = serde_json::from_slice::<Value>(body) {
        return ["error", "detail", "message"]
            .iter()
            .find_map(|key| v.get(key))
            .map_or_default(error_text);
    }
    let text = String::from_utf8_lossy(body);
    let text = text.trim();
    if !text.starts_with('<') {
        return printable(text, MAX_ERROR);
    }
    let title = Regex::new(r"(?is)<title[^>]*>(.*?)</title")
        .ok()
        .and_then(|r| r.captures(text)?.get(1))
        .map_or("", |m| m.as_str());
    printable(
        &title.split_whitespace().collect::<Vec<_>>().join(" "),
        MAX_ERROR,
    )
}

/// The request as sent, minus what's marked sensitive (the API key) and the URL's query.
fn describe(request: &Request, proxy: Option<&Proxy>) -> String {
    let url = &request.url;
    let path = if url.path().is_empty() {
        "/"
    } else {
        url.path()
    };
    let query = if url.query().is_some() {
        "?[hidden]"
    } else {
        ""
    };
    let mut text = format!(
        "{} {}://{}{path}{query}",
        request.method,
        url.scheme(),
        url.authority()
    );
    if let Some(p) = proxy {
        let _ = write!(text, "\nvia proxy {}", p.as_str());
    }
    for header in &request.headers {
        let shown = if header.sensitive {
            "[hidden]"
        } else {
            header.value.as_str()
        };
        let _ = write!(text, "\n{}: {shown}", header.name);
    }
    if !request.body.is_empty() {
        text.push_str("\n\n");
        text.push_str(&log::body(&request.body));
    }
    text
}

fn sensitive_header(name: &str) -> bool {
    ["auth", "key", "token", "secret", "cookie"]
        .iter()
        .any(|part| name.contains(part))
}

fn error_text(e: &Value) -> String {
    let text = e
        .as_str()
        .or_else(|| e.get("message").and_then(Value::as_str))
        .map_or_else(|| e.to_string(), str::to_owned);
    printable(&text, MAX_ERROR)
}

async fn read(mut response: Response, max: usize) -> Result<Zeroizing<Vec<u8>>> {
    let mut body = Zeroizing::new(Vec::new());
    while response.chunk(&mut body).await? {
        if body.len() > max {
            return Err(Error::Invalid(TOO_LARGE.into()));
        }
    }
    Ok(body)
}

/// Sets the certificate authorities TLS trusts: the device's, as DER certificates each preceded by
/// its length (4 bytes, big-endian). Ones that don't parse are skipped; returns how many are kept.
///
/// # Errors
///
/// When `framed` isn't a sequence of length-prefixed certificates.
pub fn trust(framed: &[u8]) -> Result<usize> {
    let bad = || Error::Invalid("malformed certificate list".into());
    let mut certificates = Vec::new();
    let mut rest = framed;
    while let Some((length, tail)) = rest.split_first_chunk::<4>() {
        let length = usize::try_from(u32::from_be_bytes(*length)).map_err(|_| bad())?;
        let (der, tail) = tail.split_at_checked(length).ok_or_else(bad)?;
        certificates.push(rustls::pki_types::CertificateDer::from(der));
        rest = tail;
    }
    if !rest.is_empty() {
        return Err(bad());
    }
    let mut roots = rustls::RootCertStore::empty();
    let (kept, _) = roots.add_parsable_certificates(certificates);
    *ROOTS.write().unwrap_or_else(PoisonError::into_inner) = Some(Arc::new(roots));
    Ok(kept)
}

/// TLS 1.3 only, AES-256-GCM only, key exchange preferring post-quantum hybrids.
fn tls_provider() -> CryptoProvider {
    use glomar_rustls::{cipher_suite, default_provider, kx_group};
    CryptoProvider {
        cipher_suites: vec![cipher_suite::TLS13_AES_256_GCM_SHA384],
        kx_groups: vec![
            kx_group::X25519MLKEM768,
            kx_group::SECP256R1MLKEM768,
            kx_group::MLKEM1024,
            kx_group::MLKEM768,
            kx_group::SECP384R1,
            kx_group::SECP256R1,
        ],
        ..default_provider()
    }
}

/// TLS through rustls on glomar, trusting the device's certificate authorities ([`trust`]). No
/// session resumption, so connections can't be linked.
fn tls_config() -> Result<rustls::ClientConfig> {
    let roots = ROOTS
        .read()
        .unwrap_or_else(PoisonError::into_inner)
        .clone()
        .filter(|r| !r.is_empty())
        .ok_or_else(|| {
            Error::Invalid(
                "The device trusts no certificate authorities, so https can't work.".into(),
            )
        })?;
    let mut tls = rustls::ClientConfig::builder_with_provider(Arc::new(tls_provider()))
        .with_protocol_versions(&[&rustls::version::TLS13])
        .map_err(|e| Error::Invalid(e.to_string()))?
        .with_root_certificates(roots)
        .with_no_client_auth();
    tls.resumption = rustls::client::Resumption::disabled();
    tls.alpn_protocols = vec![b"http/1.1".to_vec()];
    Ok(tls)
}

/// The backend's checked base URL, and a client that reaches it the way [`endpoint`] allows.
async fn connect(backend: &Backend) -> Result<(Client<'_>, Url)> {
    let proxy = backend.proxy.as_ref();
    let base = endpoint(&backend.url, proxy)?;
    let pinned = match base.host() {
        Host::Domain(name) if base.scheme() == "http" && proxy.is_none() => {
            local_addrs(name, base.port_or_default()).await?
        }
        _ => Vec::new(),
    };
    let tls = if base.scheme() == "https" {
        Some(Arc::new(tls_config()?))
    } else {
        None
    };
    Ok((Client::new(tls, proxy, pinned), base))
}

/// The addresses of a name trusted as local for plain http, which carries the API key: all must
/// be local, or a hostile network's DNS could send the key anywhere. They're pinned for the
/// request, so it can't go to a later, different answer.
async fn local_addrs(name: &str, port: u16) -> Result<Vec<SocketAddr>> {
    let addrs: Vec<SocketAddr> =
        tokio::time::timeout(LOOKUP_TIMEOUT, tokio::net::lookup_host((name, port)))
            .await
            .map_err(|_| {
                Error::Http(format!(
                    "Looking up {name} timed out. Check that you're online."
                ))
            })?
            .map_err(|_| Error::Http(not_found(name)))?
            .collect();
    if addrs.is_empty() || !addrs.iter().all(|a| is_local(a.ip())) {
        return Err(Error::Invalid(format!(
            "{name} isn't on this device or the local network, so plain http to it is refused. Use https."
        )));
    }
    Ok(addrs)
}

/// Accepts `https` anywhere. Plain `http` never crosses a network unencrypted: it may go straight
/// to this device or the local network, where self-hosted backends usually run without TLS, or
/// through a local proxy to Tor (`.onion`) and I2P (`.i2p`) addresses, whose own transport is
/// end-to-end encrypted.
pub(crate) fn endpoint(raw: &str, proxy: Option<&Proxy>) -> Result<Url> {
    let url = Url::parse(raw.trim())?;
    let tld = match url.host() {
        Host::Domain(d) => tld(d),
        _ => "",
    };
    let overlay = tld == "onion" || tld == "i2p";
    if overlay && proxy.is_none() {
        return Err(Error::Invalid(format!(
            ".{tld} addresses are only reachable through a proxy. Set one in API Connections (Tor: \
             socks5://127.0.0.1:9050, I2P: http://127.0.0.1:4444)."
        )));
    }
    if url.has_login() {
        return Err(Error::Invalid(
            "Put the API key in its own field, not in the URL.".into(),
        ));
    }
    match url.scheme() {
        "https" => Ok(url),
        "http" if overlay && proxy.is_some_and(is_local_proxy) => Ok(url),
        "http" if overlay => Err(Error::Invalid(
            "Plain http to .onion and .i2p needs a proxy on this device or the local network: \
             on the way to one farther off, the request would be readable."
                .into(),
        )),
        "http" if is_local_host(&url) && proxy.is_none() => Ok(url),
        "http" if is_local_host(&url) => Err(Error::Invalid(
            "Plain http to the local network would leave through the proxy unencrypted. Turn the \
             proxy off for local servers, or use https."
                .into(),
        )),
        "http" => Err(Error::Invalid(
            "Plain http is only allowed to this device, the local network, .onion and .i2p. Use https.".into(),
        )),
        other => Err(Error::Invalid(format!(
            "The API URL starts with {other}:, but only https and http work."
        ))),
    }
}

/// A proxy on this device or the local network, by its address. Of names, only `localhost` is
/// trusted: a proxy's name is resolved where [`local_addrs`] doesn't check it.
fn is_local_proxy(proxy: &Proxy) -> bool {
    match proxy.url.host() {
        Host::Domain(d) => d.strip_suffix('.').unwrap_or(d) == "localhost",
        ip => ip.ip().is_some_and(is_local),
    }
}

/// This device or the local network: a loopback, private or link-local address, or a
/// `localhost`, `.local` or `.lan` name.
fn is_local_host(url: &Url) -> bool {
    match url.host() {
        Host::Domain(d) => {
            d.strip_suffix('.').unwrap_or(d) == "localhost" || matches!(tld(d), "local" | "lan")
        }
        ip => ip.ip().is_some_and(is_local),
    }
}

/// The last label of a domain, ignoring the root's trailing dot (`x.onion.` is `x.onion`).
fn tld(domain: &str) -> &str {
    let domain = domain.strip_suffix('.').unwrap_or(domain);
    domain.rsplit_once('.').map_or(domain, |(_, tld)| tld)
}

const fn is_local(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => v4.is_loopback() || v4.is_private() || v4.is_link_local(),
        IpAddr::V6(v6) => v6.is_loopback() || v6.is_unique_local() || v6.is_unicast_link_local(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;
    use rand::seq::SliceRandom;

    #[test]
    fn only_image_models_are_offered_for_images() {
        let mut rng = rand::rng();
        let suffix: String = (0..rng.random_range(1..8))
            .map(|_| rng.random_range('a'..='z'))
            .collect();
        let models = [
            (json!({"id": format!("GPT-Image-{suffix}")}), true),
            (
                json!({"id": format!("black-forest-labs/flux-{suffix}")}),
                true,
            ),
            (json!({"id": format!("glm-{suffix}")}), false),
            (
                json!({"id": format!("vision-{suffix}"), "type": "image"}),
                true,
            ),
            (
                json!({"id": format!("flux-{suffix}"), "type": "chat"}),
                false,
            ),
            (
                json!({"id": suffix, "architecture": {"output_modalities": ["image", "text"]}}),
                true,
            ),
            (
                json!({"id": format!("dall-e-{suffix}"), "architecture": {"output_modalities": ["text"]}}),
                false,
            ),
        ];
        for (model, expected) in models {
            assert_eq!(makes_images(&model), expected, "{model}");
        }
    }

    #[test]
    fn newer_model_versions_come_first() {
        let mut rng = rand::rng();
        let family: String = (0..rng.random_range(1..8))
            .map(|_| rng.random_range('a'..='z'))
            .collect();
        let mut versions: Vec<(u32, u32)> = (0..rng.random_range(2..20))
            .map(|_| (rng.random_range(0..200), rng.random_range(0..200)))
            .collect();
        versions.sort_unstable();
        versions.dedup();
        let mut ids: Vec<String> = versions
            .iter()
            .map(|(major, minor)| format!("{family}-{major}.{minor}"))
            .collect();
        ids.shuffle(&mut rng);
        ids.sort_by(|a, b| by_version(a, b));
        let expected: Vec<String> = versions
            .iter()
            .rev()
            .map(|(major, minor)| format!("{family}-{major}.{minor}"))
            .collect();
        assert_eq!(ids, expected);

        let mut named = ["gpt-4o-mini", "GLM-5.2", "glm-5.10", "gpt-4o", "glm-5.3"];
        named.sort_by(|a, b| by_version(a, b));
        assert_eq!(
            named,
            ["glm-5.10", "glm-5.3", "GLM-5.2", "gpt-4o", "gpt-4o-mini"]
        );
    }

    #[test]
    fn plain_http_never_crosses_a_network_unencrypted() {
        let mut rng = rand::rng();
        for _ in 0..100 {
            let port: u16 = rng.random_range(1..=u16::MAX);
            let (a, b, c): (u8, u8, u8) = rng.random();
            let first = rng.random_range(1..=9);
            let local = Proxy::parse(&format!("socks5://10.{a}.{b}.1:9050")).unwrap();
            let remote = Proxy::parse(&format!("socks5://{first}.{c}.8.8:1080")).unwrap();
            let lan = format!("http://192.168.{a}.{b}:{port}/v1");
            let public = format!("http://{first}.{c}.8.8:{port}");
            assert!(endpoint(&lan, None).is_ok(), "{lan}");
            assert!(endpoint(&lan, Some(&local)).is_err(), "{lan}");
            assert!(endpoint(&public, Some(&local)).is_err(), "{public}");
            assert!(endpoint(&public.replacen("http", "https", 1), Some(&remote)).is_ok());
            let hidden: String = (0..56).map(|_| rng.random_range('a'..='z')).collect();
            for tld in ["onion", "i2p"] {
                let url = format!("http://{hidden}.{tld}:{port}/v1");
                assert!(endpoint(&url, Some(&local)).is_ok(), "{url}");
                assert!(endpoint(&url, Some(&remote)).is_err(), "{url}");
                assert!(endpoint(&url, None).is_err(), "{url}");
                let rooted = format!("https://{hidden}.{tld}.:{port}/v1");
                assert!(endpoint(&rooted, None).is_err(), "{rooted}");
            }
        }
        assert!(endpoint("http://localhost:5001", None).is_ok());
        assert!(endpoint("http://localhost.:5001", None).is_ok());
        assert!(endpoint("http://x.localhost:5001", None).is_err());
        assert!(endpoint("http://[::1]:8080", None).is_ok());
        assert!(endpoint("ftp://127.0.0.1", None).is_err());
    }

    #[test]
    fn trust_takes_only_framed_certificates_and_fails_closed() {
        let mut rng = rand::rng();
        let junk: Vec<u8> = (0..rng.random_range(1..200))
            .map(|_| rng.random())
            .collect();
        let mut framed = u32::try_from(junk.len()).unwrap().to_be_bytes().to_vec();
        framed.extend(&junk);
        assert_eq!(trust(&framed).unwrap(), 0);
        assert!(tls_config().is_err());
        framed.pop();
        assert!(trust(&framed).is_err());
        framed.truncate(3);
        assert!(trust(&framed).is_err());
    }

    #[test]
    fn body_sends_only_what_the_user_changed() {
        let mut rng = rand::rng();
        let messages = [ChatMessage {
            role: Role::User,
            content: "hi".into(),
        }];
        let neutral = request_body(
            "",
            &messages,
            &Sampling::default(),
            &Extra::default(),
            REASONING_FIELDS[0],
            false,
        );
        let keys: Vec<&str> = neutral
            .as_object()
            .unwrap()
            .keys()
            .map(String::as_str)
            .collect();
        assert_eq!(keys, ["max_tokens", "messages", "stream"]);
        let unlimited = Sampling {
            max_tokens: None,
            ..Default::default()
        };
        let body = request_body("", &messages, &unlimited, &Extra::default(), "", false);
        assert_eq!(body.get("max_tokens"), None);

        let thinking = Sampling {
            reasoning_effort: Some(Effort::Maximum),
            ..Default::default()
        };
        let body = request_body("", &messages, &thinking, &Extra::default(), "", false);
        assert_eq!(body.get("reasoning_effort"), Some(&json!("high")));
        let body = request_body("", &messages, &thinking, &Extra::default(), "", true);
        assert_eq!(
            body.get("reasoning"),
            Some(&json!({ "effort": "xhigh", "enabled": true }))
        );
        assert_eq!(body.get("reasoning_effort"), None);
        let openrouter = |u: &str| is_openrouter(&Url::parse(u).unwrap());
        assert!(openrouter("https://openrouter.ai/api/v1"));
        assert!(!openrouter("https://openrouter.ai.example.com/v1"));

        let temperature = rng.random_range(0.0..0.99);
        let stream = rng.random();
        let changed = request_body(
            "m",
            &messages,
            &Sampling {
                temperature,
                stream,
                ..Default::default()
            },
            &Extra {
                body: Map::from_iter([
                    ("top_k".to_owned(), json!(40)),
                    ("stream".to_owned(), json!(!stream)),
                ]),
                exclude: vec!["max_tokens".into()],
                headers: Vec::new(),
            },
            REASONING_FIELDS[0],
            false,
        );
        assert_eq!(changed.get("temperature"), Some(&json!(temperature)));
        assert_eq!(changed.get("model"), Some(&json!("m")));
        assert_eq!(changed.get("top_k"), Some(&json!(40)));
        assert_eq!(changed.get("max_tokens"), None);
        assert_eq!(changed.get("stream"), Some(&json!(stream)));
        assert_eq!(changed.as_object().unwrap().len(), 5);
    }

    #[test]
    fn a_last_assistant_thinking_block_goes_to_the_reasoning_field() {
        let mut rng = rand::rng();
        let mut word = || -> String {
            (0..rng.random_range(4..12))
                .map(|_| rng.random_range('a'..='z'))
                .collect()
        };
        let (before, thought, after, field) = (word(), word(), word(), word());
        let say = |role, content: String| ChatMessage { role, content };
        let mut messages = vec![
            say(Role::Assistant, format!("<thinking>{thought}</thinking>")),
            say(Role::User, word()),
            say(Role::Assistant, format!("{before}<thinking>{thought}")),
        ];
        let sent = messages_json(&messages, &field);
        assert_eq!(sent.pointer("/0"), Some(&json!(messages.first())));
        assert_eq!(
            sent.pointer("/2"),
            Some(&json!({ "role": "assistant", "content": before, field.as_str(): thought }))
        );

        let closed = format!("{before}<thinking>{thought}</thinking>{after}");
        messages.push(say(Role::Assistant, closed));
        let sent = messages_json(&messages, &field);
        assert_eq!(sent.pointer("/3/content"), Some(&json!(before + &after)));
        assert_eq!(sent.pointer(&format!("/3/{field}")), Some(&json!(thought)));

        messages.push(say(Role::User, format!("<thinking>{thought}")));
        assert_eq!(messages_json(&messages, &field), json!(messages));
    }

    #[test]
    fn error_replies_show_only_what_the_server_said() {
        let mut rng = rand::rng();
        let said: String = (0..rng.random_range(1..40))
            .map(|_| rng.random_range('a'..='z'))
            .collect();
        let page = format!(
            "\n<!DOCTYPE html><html><head><TITLE lang=en>\n  {said}\t</title>\
             <style>p{{}}</style></head><body><h1>{said}</h1></body></html>"
        );
        assert_eq!(error_detail(page.as_bytes()), said);
        assert_eq!(error_detail(b"<html><body>401</body></html>"), "");
        for body in [
            json!({"error": {"message": said, "code": 401}}),
            json!({"error": said}),
            json!({"detail": said}),
        ] {
            assert_eq!(error_detail(body.to_string().as_bytes()), said);
        }
    }

    /// The reply `wire` streams (or holds whole), its text and reasoning joined.
    async fn replied(wire: &[u8]) -> Result<(String, String)> {
        let mut head = b"HTTP/1.1 200 OK\r\n\r\n".to_vec();
        head.extend_from_slice(wire);
        let (mut server, client) = tokio::io::duplex(head.len());
        tokio::io::AsyncWriteExt::write_all(&mut server, &head)
            .await
            .unwrap();
        drop(server);
        let response = crate::http::Response::over(client).await?;
        let (mut text, mut thoughts) = (String::new(), String::new());
        events(
            response,
            &mut |delta| match delta {
                Delta::Text(t) | Delta::Reasoning(t, _) if t.is_empty() => panic!("empty delta"),
                Delta::Text(t) => text.push_str(t),
                Delta::Reasoning(r, _) => thoughts.push_str(r),
            },
            None,
        )
        .await?;
        Ok((text, thoughts))
    }

    #[tokio::test]
    async fn replies_end_on_done_on_a_finish_or_come_whole() {
        let mut rng = rand::rng();
        let mut word = || -> String {
            (0..rng.random_range(1..20))
                .map(|_| rng.random_range('a'..='z'))
                .collect()
        };
        let (a, b, r) = (word(), word(), word());
        let event = |delta: Value, finish: Value| {
            format!(
                "data: {}\n\n",
                json!({"choices": [{"delta": delta, "finish_reason": finish}]})
            )
        };
        let start = event(json!({"role": "assistant", "content": ""}), Value::Null)
            + &event(
                json!({"reasoning_content": "", "reasoning": r}),
                Value::Null,
            )
            + ": keep-alive\n\n"
            + &event(json!({"content": a}), Value::Null);
        let done = format!(
            "{start}{}data: [DONE]",
            event(json!({"content": b}), Value::Null)
        );
        let finished = start.clone() + &event(json!({"content": b}), json!("stop"));
        let expected = (format!("{a}{b}"), r.clone());
        assert_eq!(replied(done.as_bytes()).await.unwrap(), expected);
        assert_eq!(replied(finished.as_bytes()).await.unwrap(), expected);
        assert!(replied(start.as_bytes()).await.unwrap_err().is_dropped());

        let whole =
            json!({"choices": [{"message": {"content": format!("{a}{b}"), "reasoning": r}}]});
        let whole = format!("\n {whole}");
        assert_eq!(replied(whole.as_bytes()).await.unwrap(), expected);
        let refused = json!({"error": {"message": a}}).to_string();
        let error = replied(refused.as_bytes()).await.unwrap_err().to_string();
        assert!(error.contains(&a), "{error}");

        // A server ignoring max_tokens, and one dressing up its error.
        let flood = event(
            json!({"content": "x".repeat(MAX_REPLY / 2 + 1)}),
            Value::Null,
        );
        let flood = format!("{}data: [DONE]", flood.repeat(2));
        let error = replied(flood.as_bytes()).await.unwrap_err().to_string();
        assert!(error.contains("MiB"), "{error}");
        let spoof = format!(
            "{a}\u{202E}\r\n{}",
            "y".repeat(rng.random_range(MAX_ERROR..5000))
        );
        let error = error_text(&json!({ "message": spoof }));
        assert_eq!(
            error,
            format!("{a}  {}", "y".repeat(MAX_ERROR - a.len() - 2))
        );
    }

    #[test]
    fn debug_metadata_hides_credentials() {
        assert!(sensitive_header("set-cookie"));
        assert!(sensitive_header("x-api-key"));
        assert!(!sensitive_header("content-type"));

        let mut request = Request::new(
            "GET",
            Url::parse("https://example.com/v1?api_key=secret").unwrap(),
        );
        request
            .header("x-token", Zeroizing::new("hunter2".into()), true)
            .unwrap();
        let shown = describe(&request, None);
        assert!(shown.starts_with("GET https://example.com/v1?[hidden]"));
        assert!(!shown.contains("hunter2"));
        assert!(shown.contains("hidden"));
        assert!(!shown.contains("api_key"));
        assert!(!shown.contains("secret"));
    }
}
