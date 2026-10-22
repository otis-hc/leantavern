//! Talking to OpenAI-compatible servers (`GET {base}/models`, `POST {base}/chat/completions`).
//!
//! Requests carry only what the server needs: no User-Agent, Origin, Referer, cookies or client
//! identifiers, and only the sampler values the user moved off their neutral defaults. Each
//! operation gets a fresh client, so nothing (connections, TLS sessions) links one to the next.

use crate::error::{Error, Result};
use crate::log::{self, Log};
use crate::proxy::Proxy;
use rustls::crypto::CryptoProvider;
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};
use std::cmp::Ordering;
use std::fmt::Write;
use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;
use url::{Host, Url};
use zeroize::Zeroizing;

/// Bodies above this are refused: a misbehaving server can't fill the phone's memory.
const MAX_BODY: usize = 8 << 20;
/// How long a server may go silent mid-reply: a stalled one mustn't keep a reply, and with it the
/// unlocked data, alive for good.
const READ_IDLE: Duration = Duration::from_secs(300);
/// An image reply carries its images as base64: up to four large ones fit.
const MAX_IMAGE_BODY: usize = 48 << 20;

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
    /// `reasoning_effort` for OpenAI-compatible servers, as `SillyTavern` maps it.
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
    url.host_str()
        .is_some_and(|h| h == "openrouter.ai" || h.ends_with(".openrouter.ai"))
}

/// A piece of the reply as it arrives.
pub(crate) enum Delta<'a> {
    Text(&'a str),
    /// Reasoning, and the field (of [`REASONING_FIELDS`]) it came in.
    Reasoning(&'a str, &'static str),
}

/// Lists the server's models; with `images`, only those that make images ([`makes_images`]).
pub(crate) async fn models(backend: &Backend, log: &Log, images: bool) -> Result<Vec<String>> {
    let (client, base) = connect(backend).await?;
    // The app waits on this call: a server that never answers mustn't hold it up for good.
    let request = client
        .get(join(&base, "models"))
        .timeout(Duration::from_secs(60));
    let body = read(send(backend, request, log).await?, MAX_BODY).await?;
    log.write("response body", || log::body(&body));
    let parsed: Value = serde_json::from_slice(&body)?;
    let mut ids: Vec<String> = parsed
        .get("data")
        .and_then(Value::as_array)
        .map(|list| {
            list.iter()
                .filter(|m| !images || makes_images(m))
                .filter_map(|m| m.get("id").and_then(Value::as_str).map(str::to_owned))
                .collect()
        })
        .unwrap_or_default();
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
    let body = Zeroizing::new(serde_json::to_vec(body)?);
    let request = client
        .post(join(&base, "images/generations"))
        .header("content-type", "application/json")
        // Image models can take minutes, but not forever.
        .timeout(Duration::from_secs(300))
        .body(body.to_vec());
    read(send(backend, request, log).await?, MAX_IMAGE_BODY).await
}

/// Runs one chat completion, streamed, handing the reply to `on_delta` piece by piece.
pub(crate) async fn chat(
    backend: &Backend,
    messages: &[ChatMessage],
    sampling: &Sampling,
    log: &Log,
    mut on_delta: impl FnMut(Delta<'_>),
) -> Result<()> {
    let (client, base) = connect(backend).await?;
    let body = Zeroizing::new(serde_json::to_vec(&request_body(
        &backend.model,
        messages,
        sampling,
        &backend.extra,
        backend.reasoning_field,
        is_openrouter(&base),
    ))?);
    let request = client
        .post(join(&base, "chat/completions"))
        .header("content-type", "application/json")
        .body(body.to_vec());
    let response = send(backend, request, log).await?;
    let mut raw = log.on().then(|| Zeroizing::new(Vec::new()));
    let result = events(response, &mut on_delta, raw.as_deref_mut()).await;
    if let Some(raw) = raw {
        log.write("response stream", || log::body(&raw));
    }
    result
}

/// Server-sent events: `data: {json}` lines, ending with `data: [DONE]`. The start of the raw
/// stream is copied to `raw`, for the debug log.
async fn events(
    mut response: reqwest::Response,
    on_delta: &mut impl FnMut(Delta<'_>),
    mut raw: Option<&mut Vec<u8>>,
) -> Result<()> {
    let mut pending = Zeroizing::new(Vec::new());
    let mut total: usize = 0;
    while let Some(chunk) = response.chunk().await? {
        total = total.saturating_add(chunk.len());
        if total > MAX_BODY {
            return Err(Error::Invalid("reply too large".into()));
        }
        if let Some(raw) = raw.as_deref_mut() {
            let room = log::MAX_ENTRY.saturating_sub(raw.len());
            raw.extend(chunk.iter().take(room));
        }
        // Only the new bytes are searched, so a long line arriving in pieces isn't rescanned.
        let mut from = pending.len();
        pending.extend_from_slice(&chunk);
        let mut consumed = 0;
        while let Some(relative_end) = pending
            .get(from..)
            .and_then(|new| new.iter().position(|&b| b == b'\n'))
        {
            let end = from.saturating_add(relative_end);
            let line = pending.get(consumed..=end).unwrap_or_default();
            if handle_event(line, on_delta)? {
                return Ok(());
            }
            consumed = end.saturating_add(1);
            from = consumed;
        }
        if consumed > 0 {
            pending.drain(..consumed);
        }
    }
    if !pending.trim_ascii().is_empty() && handle_event(&pending, on_delta)? {
        return Ok(());
    }
    Err(Error::Invalid("reply stream ended before [DONE]".into()))
}

fn handle_event(line: &[u8], on_delta: &mut impl FnMut(Delta<'_>)) -> Result<bool> {
    let Some(data) = line.trim_ascii().strip_prefix(b"data:") else {
        return Ok(false);
    };
    let data = data.trim_ascii();
    if data == b"[DONE]" {
        return Ok(true);
    }
    let event: Value = serde_json::from_slice(data)?;
    if let Some(e) = event.get("error") {
        return Err(Error::Invalid(format!("server error: {}", error_text(e))));
    }
    if let Some(delta) = event.pointer("/choices/0/delta") {
        if let Some((r, field)) = reasoning(delta) {
            on_delta(Delta::Reasoning(r, field));
        }
        on_delta(Delta::Text(text(delta)));
    }
    Ok(false)
}

fn text(message: &Value) -> &str {
    message
        .get("content")
        .and_then(Value::as_str)
        .unwrap_or_default()
}

fn reasoning(message: &Value) -> Option<(&str, &'static str)> {
    REASONING_FIELDS
        .into_iter()
        .find_map(|field| Some((message.get(field)?.as_str()?, field)))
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
    // Replies are only read as streams (and saved as they come): extra parameters can't turn it off.
    body.insert("stream".into(), json!(true));
    Value::Object(body)
}

fn authorize(
    request: reqwest::RequestBuilder,
    backend: &Backend,
) -> Result<reqwest::RequestBuilder> {
    if backend.key.is_empty() {
        return Ok(request);
    }
    let value = Zeroizing::new(format!("Bearer {}", backend.key.trim()));
    let mut header = reqwest::header::HeaderValue::from_str(&value)
        .map_err(|_| Error::Invalid("the API key has characters a request can't carry".into()))?;
    header.set_sensitive(true);
    Ok(request.header(reqwest::header::AUTHORIZATION, header))
}

async fn send(
    backend: &Backend,
    request: reqwest::RequestBuilder,
    log: &Log,
) -> Result<reqwest::Response> {
    let mut request = authorize(request, backend)?;
    for (name, value) in &backend.extra.headers {
        let name = reqwest::header::HeaderName::from_bytes(name.as_bytes())
            .map_err(|_| Error::Invalid(format!("bad header name {name}")))?;
        let mut value = reqwest::header::HeaderValue::from_str(value)
            .map_err(|_| Error::Invalid(format!("bad value for header {name}")))?;
        // Kept out of the debug log when it looks like a credential.
        value.set_sensitive(sensitive_header(name.as_str()));
        request = request.header(name, value);
    }
    let (client, request) = request.build_split();
    let request = request?;
    log.write("request", || describe(&request, backend.proxy.as_ref()));
    let response = client.execute(request).await?;
    let status = response.status();
    log.write("response", || {
        let mut text = status.to_string();
        for (name, value) in response.headers() {
            let shown = if sensitive_header(name.as_str()) {
                "[hidden]".into()
            } else {
                String::from_utf8_lossy(value.as_bytes())
            };
            let _ = write!(text, "\n{name}: {shown}");
        }
        text
    });
    if status.is_success() {
        return Ok(response);
    }
    let body = read(response, MAX_BODY).await.unwrap_or_default();
    log.write("response body", || log::body(&body));
    let detail = serde_json::from_slice::<Value>(&body)
        .ok()
        .and_then(|v| v.get("error").map(error_text))
        .unwrap_or_else(|| String::from_utf8_lossy(&body).chars().take(300).collect());
    Err(Error::Invalid(format!(
        "server answered {status}: {detail}"
    )))
}

/// The request as sent, minus what's marked sensitive (the API key).
fn describe(request: &reqwest::Request, proxy: Option<&Proxy>) -> String {
    let mut shown_url = request.url().clone();
    if shown_url.query().is_some() {
        shown_url.set_query(Some("[hidden]"));
    }
    shown_url.set_fragment(None);
    let mut text = format!("{} {shown_url}", request.method());
    if let Some(p) = proxy {
        let _ = write!(text, "\nvia proxy {}", p.address.as_str());
    }
    for (name, value) in request.headers() {
        let shown = if value.is_sensitive() {
            "[hidden]".into()
        } else {
            String::from_utf8_lossy(value.as_bytes())
        };
        let _ = write!(text, "\n{name}: {shown}");
    }
    if let Some(body) = request.body().and_then(reqwest::Body::as_bytes) {
        text.push_str("\n\n");
        text.push_str(&log::body(body));
    }
    text
}

fn sensitive_header(name: &str) -> bool {
    ["auth", "key", "token", "secret", "cookie"]
        .iter()
        .any(|part| name.contains(part))
}

fn error_text(e: &Value) -> String {
    e.get("message")
        .and_then(Value::as_str)
        .map_or_else(|| e.to_string(), str::to_owned)
}

async fn read(mut response: reqwest::Response, max: usize) -> Result<Zeroizing<Vec<u8>>> {
    let mut body = Zeroizing::new(Vec::new());
    while let Some(chunk) = response.chunk().await? {
        if body.len().saturating_add(chunk.len()) > max {
            return Err(Error::Invalid("reply too large".into()));
        }
        body.extend_from_slice(&chunk);
    }
    Ok(body)
}

/// TLS 1.3 only, AES-256-GCM only, FIPS-approved key exchange preferring post-quantum hybrids.
fn tls_provider() -> CryptoProvider {
    use rustls::crypto::aws_lc_rs::{cipher_suite, default_provider, kx_group};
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

/// TLS through rustls on AWS-LC's FIPS module, with Mozilla's roots compiled in: certificates the
/// device trusts (user-added or MDM CAs) are never trusted here. No session resumption, so
/// connections can't be linked. Refuses to run unless the whole configuration is FIPS.
fn tls_config() -> Result<rustls::ClientConfig> {
    let roots = rustls::RootCertStore {
        roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
    };
    let mut tls = rustls::ClientConfig::builder_with_provider(Arc::new(tls_provider()))
        .with_protocol_versions(&[&rustls::version::TLS13])
        .map_err(|e| Error::Invalid(e.to_string()))?
        .with_root_certificates(roots)
        .with_no_client_auth();
    tls.resumption = rustls::client::Resumption::disabled();
    tls.alpn_protocols = vec![b"h2".to_vec(), b"http/1.1".to_vec()];
    if !tls.fips() {
        return Err(Error::Invalid("TLS isn't running in FIPS mode".into()));
    }
    Ok(tls)
}

/// The backend's checked base URL, and a client that reaches it the way [`endpoint`] allows.
async fn connect(backend: &Backend) -> Result<(reqwest::Client, Url)> {
    let proxy = backend.proxy.as_ref();
    let base = endpoint(&backend.url, proxy)?;
    let mut builder = client(proxy)?;
    if base.scheme() == "http"
        && proxy.is_none()
        && let Some(Host::Domain(name)) = base.host()
    {
        let port = base.port_or_known_default().unwrap_or(80);
        builder = builder.resolve_to_addrs(name, &local_addrs(name, port).await?);
    }
    Ok((builder.build()?, base))
}

/// The addresses of a name trusted as local for plain http, which carries the API key: all must
/// be local, or a hostile network's DNS could send the key anywhere. They're pinned for the
/// request, so it can't go to a later, different answer.
async fn local_addrs(name: &str, port: u16) -> Result<Vec<SocketAddr>> {
    let addrs: Vec<SocketAddr> = tokio::net::lookup_host((name, port)).await?.collect();
    if addrs.is_empty() || !addrs.iter().all(|a| is_local(a.ip())) {
        return Err(Error::Invalid(format!(
            "{name} doesn't resolve to this device or the local network, so plain http to it is refused"
        )));
    }
    Ok(addrs)
}

fn client(proxy: Option<&Proxy>) -> Result<reqwest::ClientBuilder> {
    let tls = tls_config()?;
    let builder = reqwest::Client::builder()
        .tls_backend_preconfigured(tls)
        .connect_timeout(Duration::from_secs(15))
        .read_timeout(READ_IDLE)
        .redirect(reqwest::redirect::Policy::none())
        .referer(false);
    Ok(match proxy {
        // SOCKS5 and HTTP proxy logins travel unencrypted (RFC 1929, RFC 9110 §11.7.1).
        Some(p) if !p.user.is_empty() && !is_local_proxy(p) => {
            return Err(Error::Invalid(
                "the proxy's login would cross the network unencrypted: only a proxy on this \
                 device or the local network may have one"
                    .into(),
            ));
        }
        Some(p) => builder.proxy(p.reqwest()?),
        None => builder.no_proxy(),
    })
}

/// `base` + `/path`, keeping the base's own path (`/v1`).
fn join(base: &Url, path: &str) -> Url {
    let mut url = base.clone();
    let joined = format!("{}/{path}", base.path().trim_end_matches('/'));
    url.set_path(&joined);
    url
}

/// Accepts `https` anywhere. Plain `http` never crosses a network unencrypted: it may go straight
/// to this device or the local network, where self-hosted backends usually run without TLS, or
/// through a local proxy to Tor (`.onion`) and I2P (`.i2p`) addresses, whose own transport is
/// end-to-end encrypted.
pub(crate) fn endpoint(raw: &str, proxy: Option<&Proxy>) -> Result<Url> {
    let url = Url::parse(raw.trim()).map_err(|e| Error::Invalid(format!("bad URL: {e}")))?;
    let tld = match url.host() {
        Some(Host::Domain(d)) => tld(d),
        _ => "",
    };
    let overlay = tld == "onion" || tld == "i2p";
    if overlay && proxy.is_none() {
        return Err(Error::Invalid(format!(
            ".{tld} addresses are only reachable through a proxy (Tor: socks5://127.0.0.1:9050, \
             I2P: http://127.0.0.1:4444)"
        )));
    }
    if !url.username().is_empty() || url.password().is_some() {
        return Err(Error::Invalid(
            "put the API key in its own field, not in the URL".into(),
        ));
    }
    match url.scheme() {
        "https" => Ok(url),
        "http" if overlay && proxy.is_some_and(is_local_proxy) => Ok(url),
        "http" if overlay => Err(Error::Invalid(
            "plain http to .onion and .i2p needs a proxy on this device or the local network: \
             on the way to one farther off, the request would be readable"
                .into(),
        )),
        "http" if is_local_host(&url) && proxy.is_none() => Ok(url),
        "http" if is_local_host(&url) => Err(Error::Invalid(
            "plain http to the local network would leave through the proxy unencrypted: skip the \
             proxy for local addresses, or use https"
                .into(),
        )),
        "http" => Err(Error::Invalid(
            "plain http is only allowed to this device, the local network, .onion and .i2p".into(),
        )),
        other => Err(Error::Invalid(format!("unsupported scheme {other}"))),
    }
}

/// A proxy on this device or the local network, by its address. Of names, only `localhost` is
/// trusted: reqwest resolves a proxy's name where [`local_addrs`] can't check it.
fn is_local_proxy(proxy: &Proxy) -> bool {
    let Ok(url) = Url::parse(proxy.address.as_str()) else {
        return false;
    };
    match url.host() {
        Some(Host::Ipv4(ip)) => is_local(IpAddr::V4(ip)),
        Some(Host::Ipv6(ip)) => is_local(IpAddr::V6(ip)),
        // `socks5h` isn't a special scheme, so the url crate leaves its IPv4 addresses as names.
        Some(Host::Domain(d)) => {
            d.parse().is_ok_and(is_local) || d.strip_suffix('.').unwrap_or(d) == "localhost"
        }
        None => false,
    }
}

/// This device or the local network: a loopback, private or link-local address, or a
/// `localhost`, `.local` or `.lan` name.
pub(crate) fn is_local_host(url: &Url) -> bool {
    match url.host() {
        Some(Host::Ipv4(ip)) => is_local(IpAddr::V4(ip)),
        Some(Host::Ipv6(ip)) => is_local(IpAddr::V6(ip)),
        Some(Host::Domain(d)) => {
            d.strip_suffix('.').unwrap_or(d) == "localhost" || matches!(tld(d), "local" | "lan")
        }
        None => false,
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

    fn proxy(address: &str, user: &str) -> Proxy {
        Proxy {
            address: crate::proxy::Address::parse(address).unwrap(),
            user: user.into(),
            password: Zeroizing::default(),
        }
    }

    #[test]
    fn plain_http_never_crosses_a_network_unencrypted() {
        let mut rng = rand::rng();
        for _ in 0..100 {
            let port: u16 = rng.random_range(1..=u16::MAX);
            let (a, b, c): (u8, u8, u8) = rng.random();
            let first = rng.random_range(1..=9);
            let local = proxy(&format!("socks5://10.{a}.{b}.1:9050"), "");
            let remote = proxy(&format!("socks5://{first}.{c}.8.8:1080"), "");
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
            let login = |p: &Proxy| client(Some(&proxy(p.address.as_str(), "user"))).is_ok();
            assert!(login(&local) && !login(&remote));
        }
        assert!(endpoint("http://localhost:5001", None).is_ok());
        assert!(endpoint("http://localhost.:5001", None).is_ok());
        assert!(endpoint("http://x.localhost:5001", None).is_err());
        assert!(endpoint("http://[::1]:8080", None).is_ok());
        assert!(endpoint("ftp://127.0.0.1", None).is_err());
    }

    #[test]
    fn tls_runs_in_fips_mode() {
        assert!(tls_config().is_ok());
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
        let changed = request_body(
            "m",
            &messages,
            &Sampling {
                temperature,
                ..Default::default()
            },
            &Extra {
                body: Map::from_iter([
                    ("top_k".to_owned(), json!(40)),
                    ("stream".to_owned(), json!(false)),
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
        assert_eq!(changed.get("stream"), Some(&json!(true)));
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
    fn stream_events_deliver_a_final_line_and_recognize_the_terminator() {
        let mut text = String::new();
        assert!(
            !handle_event(
                br#"data: {"choices":[{"delta":{"content":"last"}}]}"#,
                &mut |delta| {
                    if let Delta::Text(part) = delta {
                        text.push_str(part);
                    }
                },
            )
            .unwrap()
        );
        assert_eq!(text, "last");
        assert!(handle_event(b"data: [DONE]", &mut |_| {}).unwrap());
    }

    #[test]
    fn debug_metadata_hides_credentials() {
        assert!(sensitive_header("set-cookie"));
        assert!(sensitive_header("x-api-key"));
        assert!(!sensitive_header("content-type"));

        let request = client(None)
            .unwrap()
            .build()
            .unwrap()
            .get("https://example.com/v1?api_key=secret")
            .build()
            .unwrap();
        let shown = describe(&request, None);
        assert!(shown.contains("hidden"));
        assert!(!shown.contains("api_key"));
        assert!(!shown.contains("secret"));
    }
}
