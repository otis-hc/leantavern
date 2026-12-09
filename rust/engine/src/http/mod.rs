//! A small HTTP/1.1 client (RFC 9112): one request per connection, closed after the reply, over
//! TLS or plain TCP, straight or through a SOCKS5 or HTTP proxy. Only what the app's servers need:
//! no redirects, cookies, compression or connection reuse.
//!
//! Connecting races a host's addresses (Happy Eyeballs, RFC 8305) and is retried after a network
//! failure, which is safe because nothing has reached the server yet. Every read and write has a
//! deadline, and nothing a server sends can grow without bound.

mod tunnel;
mod url;

pub(crate) use url::{Host, Url};

use crate::error::{Error, Result};
use crate::proxy::{Kind, Proxy};
use glomar::zeroize::Zeroizing;
use rustls::pki_types::ServerName;
use std::io::ErrorKind;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncBufRead, AsyncBufReadExt, AsyncRead, AsyncWrite, AsyncWriteExt, BufReader};
use tokio::net::TcpStream;
use tokio::task::JoinSet;
use tokio_rustls::TlsConnector;

/// Connecting, the proxy handshake and TLS together. Through a proxy it can take longer: Tor
/// builds a circuit first, which for `.onion` services often takes tens of seconds.
const CONNECT_TIMEOUT: Duration = Duration::from_secs(30);
const PROXY_CONNECT_TIMEOUT: Duration = Duration::from_secs(90);
/// How long one address gets before the next starts racing it (RFC 8305 §5).
const ATTEMPT_DELAY: Duration = Duration::from_millis(250);
/// Connecting again after a network failure: a network switch or a dropped radio link.
const RETRIES: u32 = 2;
const RETRY_DELAY: Duration = Duration::from_millis(500);
/// How long a server may go silent mid-reply: a stalled one mustn't keep a reply, and with it the
/// unlocked data, alive for good.
const IDLE_TIMEOUT: Duration = Duration::from_secs(300);
const MAX_LINE: usize = 16 << 10;
const MAX_HEAD: usize = 64 << 10;
/// A status line's reason, which ends up in error messages.
const MAX_REASON: usize = 100;
/// Interim (1xx) replies skipped before the real one.
const MAX_INTERIM: usize = 8;
/// Set from the request itself, never by the caller: framing, and the connection-specific headers
/// of RFC 9110 §7.6.1, which could turn the connection into something this client doesn't speak.
const RESERVED_HEADERS: [&str; 10] = [
    "host",
    "content-length",
    "transfer-encoding",
    "connection",
    "keep-alive",
    "proxy-connection",
    "proxy-authorization",
    "te",
    "upgrade",
    "expect",
];

trait Io: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> Io for T {}

pub(crate) struct Header {
    pub(crate) name: String,
    pub(crate) value: Zeroizing<String>,
    /// Kept out of the debug log.
    pub(crate) sensitive: bool,
}

pub(crate) struct Request {
    pub(crate) method: &'static str,
    pub(crate) url: Url,
    pub(crate) headers: Vec<Header>,
    pub(crate) body: Zeroizing<Vec<u8>>,
}

impl Request {
    pub(crate) fn new(method: &'static str, url: Url) -> Self {
        Self {
            method,
            url,
            headers: Vec::new(),
            body: Zeroizing::default(),
        }
    }

    /// Adds a header; refuses one that isn't valid HTTP or that would change the framing.
    pub(crate) fn header(
        &mut self,
        name: &str,
        value: Zeroizing<String>,
        sensitive: bool,
    ) -> Result<()> {
        let name = name.to_ascii_lowercase();
        if name.is_empty()
            || !name.bytes().all(is_token)
            || RESERVED_HEADERS.contains(&name.as_str())
        {
            return Err(Error::Invalid(format!("bad header name {name}")));
        }
        if !value
            .bytes()
            .all(|b| b == b'\t' || (b' '..=b'~').contains(&b))
        {
            return Err(Error::Invalid(format!("bad value for header {name}")));
        }
        self.headers.push(Header {
            name,
            value,
            sensitive,
        });
        Ok(())
    }
}

/// How requests reach their server.
pub(crate) struct Client<'a> {
    /// `None` for plain http.
    tls: Option<Arc<rustls::ClientConfig>>,
    proxy: Option<&'a Proxy>,
    /// For a request without a proxy, the only addresses its host name may connect to.
    pinned: Vec<SocketAddr>,
}

impl<'a> Client<'a> {
    pub(crate) const fn new(
        tls: Option<Arc<rustls::ClientConfig>>,
        proxy: Option<&'a Proxy>,
        pinned: Vec<SocketAddr>,
    ) -> Self {
        Self { tls, proxy, pinned }
    }

    /// Sends `request` and reads the reply's head; the body follows through [`Response::chunk`].
    pub(crate) async fn send(&self, request: &Request) -> Result<Response> {
        let (stream, absolute) = self.open_retrying(&request.url).await?;
        let mut stream = BufReader::new(stream);
        // One write, so the head and body leave together instead of the body waiting on an ACK.
        let head = head(request, self.proxy.filter(|_| absolute));
        let mut wire = Zeroizing::new(Vec::with_capacity(
            head.len().saturating_add(request.body.len()),
        ));
        wire.extend_from_slice(head.as_bytes());
        wire.extend_from_slice(&request.body);
        idle(stream.get_mut().write_all(&wire)).await?;
        idle(stream.get_mut().flush()).await?;
        let head = read_head(&mut stream).await?;
        let framing = head.framing()?;
        Ok(Response {
            head,
            stream,
            framing,
        })
    }

    /// [`Self::open`] within its deadline, again after a failure that may pass.
    async fn open_retrying(&self, url: &Url) -> Result<(Box<dyn Io>, bool)> {
        let limit = if self.proxy.is_some() {
            PROXY_CONNECT_TIMEOUT
        } else {
            CONNECT_TIMEOUT
        };
        let mut attempt = 0;
        loop {
            let opened = tokio::time::timeout(limit, self.open(url))
                .await
                .unwrap_or_else(|_| {
                    Err(Error::Http(
                        "Connecting to the server timed out. Check your network and the API URL."
                            .into(),
                    ))
                });
            match opened {
                Err(e) if attempt < RETRIES && passing(&e) => {
                    attempt = attempt.saturating_add(1);
                    tokio::time::sleep(RETRY_DELAY.saturating_mul(attempt)).await;
                }
                done => return done,
            }
        }
    }

    /// A stream to the request's server, and whether the request goes to an HTTP proxy in its
    /// absolute form (plain http through an HTTP proxy, RFC 9112 §3.2.2).
    async fn open(&self, url: &Url) -> Result<(Box<dyn Io>, bool)> {
        let https = url.scheme() == "https";
        let mut absolute = false;
        let tcp = match self.proxy {
            None => connect(url.host(), url.port_or_default(), &self.pinned).await?,
            Some(proxy) => {
                let address = &proxy.url;
                let mut tcp = connect(address.host(), address.port_or_default(), &[]).await?;
                match proxy.kind {
                    Kind::Socks5 => tunnel::socks5(&mut tcp, url).await?,
                    Kind::Http if https => tunnel::connect(&mut tcp, url).await?,
                    Kind::Http => absolute = true,
                }
                tcp
            }
        };
        if !https {
            return Ok((Box::new(tcp), absolute));
        }
        let name = match url.host() {
            Host::Domain(d) => ServerName::try_from(d.strip_suffix('.').unwrap_or(d).to_owned())
                .map_err(|_| Error::Invalid(format!("bad TLS server name {d}")))?,
            ip => ServerName::IpAddress(
                ip.ip()
                    .ok_or_else(|| Error::Invalid("bad host".into()))?
                    .into(),
            ),
        };
        let config = self
            .tls
            .as_ref()
            .ok_or_else(|| Error::Invalid("no TLS set up for an https request".into()))?;
        let tls = TlsConnector::from(Arc::clone(config))
            .connect(name, tcp)
            .await
            .map_err(Error::Net)?;
        Ok((Box::new(tls), absolute))
    }
}

/// The request line and headers. Through an HTTP proxy (`via`), the target is the whole URL.
fn head(request: &Request, via: Option<&Proxy>) -> Zeroizing<String> {
    let url = &request.url;
    let target = if via.is_some() {
        url.to_string()
    } else {
        url.target()
    };
    let mut head = Zeroizing::new(format!(
        "{} {target} HTTP/1.1\r\nhost: {}\r\n",
        request.method,
        url.authority()
    ));
    for h in &request.headers {
        head.push_str(&h.name);
        head.push_str(": ");
        head.push_str(&h.value);
        head.push_str("\r\n");
    }
    if request.method != "GET" {
        head.push_str("content-length: ");
        head.push_str(&request.body.len().to_string());
        head.push_str("\r\n");
    }
    head.push_str("connection: close\r\n\r\n");
    head
}

/// A failure that connecting again may get past. Timeouts aren't: they already took long.
fn passing(e: &Error) -> bool {
    matches!(e, Error::Net(e) if matches!(
        e.kind(),
        ErrorKind::ConnectionRefused
            | ErrorKind::ConnectionReset
            | ErrorKind::ConnectionAborted
            | ErrorKind::NotConnected
            | ErrorKind::BrokenPipe
            | ErrorKind::UnexpectedEof
            | ErrorKind::NetworkUnreachable
            | ErrorKind::HostUnreachable
            | ErrorKind::NetworkDown
            | ErrorKind::AddrNotAvailable
    ))
}

/// The first address to connect, of `pinned` when given, else of what the name resolves to. They
/// race as RFC 8305 has it: families take turns, each attempt gets a head start over the next, and
/// a failed one starts the next at once.
async fn connect(host: &Host, port: u16, pinned: &[SocketAddr]) -> Result<TcpStream> {
    let addrs: Vec<SocketAddr> = match host {
        _ if !pinned.is_empty() => pinned.to_vec(),
        Host::Domain(name) => tokio::net::lookup_host((name.as_str(), port))
            .await
            .map_err(|_| Error::Http(not_found(name)))?
            .collect(),
        ip => ip
            .ip()
            .map(|ip| SocketAddr::new(ip, port))
            .into_iter()
            .collect(),
    };
    let mut queue = interleave(addrs).into_iter();
    // Dropped on return: the attempts still running are aborted.
    let mut attempts = JoinSet::new();
    let mut last = Error::Http(not_found(&host.to_string()));
    loop {
        if let Some(addr) = queue.next() {
            attempts.spawn(TcpStream::connect(addr));
        } else if attempts.is_empty() {
            return Err(last);
        }
        let more = !queue.as_slice().is_empty();
        tokio::select! {
            Some(done) = attempts.join_next() => match done {
                Ok(Ok(tcp)) => {
                    // Small writes (the request, SOCKS messages) go out at once.
                    tcp.set_nodelay(true).map_err(Error::Net)?;
                    return Ok(tcp);
                }
                Ok(Err(e)) => last = Error::Net(e),
                Err(_) => last = Error::Http("Connecting to the server failed.".into()),
            },
            () = tokio::time::sleep(ATTEMPT_DELAY), if more => {}
        }
    }
}

/// `addrs` with their families taking turns, starting with the first's (RFC 8305 §4).
fn interleave(addrs: Vec<SocketAddr>) -> Vec<SocketAddr> {
    let first_v6 = addrs.first().is_some_and(SocketAddr::is_ipv6);
    let (first, second): (Vec<_>, Vec<_>) =
        addrs.into_iter().partition(|a| a.is_ipv6() == first_v6);
    let (mut first, mut second) = (first.into_iter(), second.into_iter());
    let mut out = Vec::new();
    loop {
        let (a, b) = (first.next(), second.next());
        if a.is_none() && b.is_none() {
            return out;
        }
        out.extend(a.into_iter().chain(b));
    }
}

pub(crate) struct Head {
    pub(crate) status: u16,
    pub(crate) reason: String,
    /// Names in lowercase.
    pub(crate) headers: Vec<(String, String)>,
}

impl Head {
    pub(crate) fn is_success(&self) -> bool {
        (200..300).contains(&self.status)
    }

    fn values<'h>(&'h self, name: &'h str) -> impl Iterator<Item = &'h str> {
        self.headers
            .iter()
            .filter(move |(n, _)| n == name)
            .map(|(_, v)| v.as_str())
    }

    /// Where the body ends (RFC 9112 §6.3). Conflicting lengths and unknown codings are refused.
    fn framing(&self) -> Result<Framing> {
        if matches!(self.status, 204 | 304) {
            return Ok(Framing::Done);
        }
        let bad = malformed;
        let codings: Vec<&str> = self.values("transfer-encoding").collect();
        match codings.as_slice() {
            [] => {}
            [coding] if coding.eq_ignore_ascii_case("chunked") => return Ok(Framing::ChunkSize),
            _ => return Err(bad("unsupported transfer coding")),
        }
        let mut lengths = self.values("content-length");
        let Some(first) = lengths.next() else {
            return Ok(Framing::Close);
        };
        if first.is_empty()
            || !first.bytes().all(|b| b.is_ascii_digit())
            || lengths.any(|l| l != first)
        {
            return Err(bad("bad content-length"));
        }
        first
            .parse()
            .map(Framing::Length)
            .map_err(|_| bad("bad content-length"))
    }
}

/// Reads a status line and headers, skipping a few interim (1xx) replies.
async fn read_head<R: AsyncBufRead + Unpin>(reader: &mut R) -> Result<Head> {
    let bad = malformed;
    let mut total: usize = 0;
    for _ in 0..=MAX_INTERIM {
        let line = read_line(reader).await?;
        total = total.saturating_add(line.len());
        let (status, reason) = std::str::from_utf8(&line)
            .ok()
            .and_then(|l| {
                l.strip_prefix("HTTP/1.1 ")
                    .or_else(|| l.strip_prefix("HTTP/1.0 "))
            })
            .and_then(|l| {
                let (code, reason) = l.split_at_checked(3)?;
                if !code.bytes().all(|b| b.is_ascii_digit())
                    || !(reason.is_empty() || reason.starts_with(' '))
                {
                    return None;
                }
                let code = code.parse().ok()?;
                Some((code, printable(reason.trim(), MAX_REASON)))
            })
            .ok_or_else(|| bad("bad status line"))?;
        let mut headers = Vec::new();
        loop {
            let line = read_line(reader).await?;
            total = total.saturating_add(line.len());
            if total > MAX_HEAD {
                return Err(bad("headers too large"));
            }
            if line.is_empty() {
                break;
            }
            let text = String::from_utf8_lossy(&line);
            let (name, value) = text
                .split_once(':')
                .filter(|(n, _)| !n.is_empty() && n.bytes().all(is_token))
                .ok_or_else(|| bad("bad header line"))?;
            headers.push((
                name.to_ascii_lowercase(),
                value.trim_matches([' ', '\t']).to_owned(),
            ));
        }
        if status == 101 {
            return Err(bad("the server switched protocols"));
        }
        if !(100..200).contains(&status) {
            return Ok(Head {
                status,
                reason,
                headers,
            });
        }
    }
    Err(bad("too many interim replies"))
}

/// One line without its line ending (CRLF, or a bare LF, RFC 9112 §2.2).
async fn read_line<R: AsyncBufRead + Unpin>(reader: &mut R) -> Result<Vec<u8>> {
    let mut line = Vec::new();
    loop {
        let buf = idle(reader.fill_buf()).await?;
        if buf.is_empty() {
            return Err(Error::Dropped(
                "The connection closed partway through the reply.",
            ));
        }
        let (taken, done) = buf
            .iter()
            .position(|&b| b == b'\n')
            .map_or((buf.len(), false), |end| (end.saturating_add(1), true));
        line.extend_from_slice(buf.get(..taken).unwrap_or_default());
        reader.consume(taken);
        if line.len() > MAX_LINE {
            return Err(malformed("line too long"));
        }
        if done {
            line.pop();
            if line.last() == Some(&b'\r') {
                line.pop();
            }
            return Ok(line);
        }
    }
}

enum Framing {
    Length(u64),
    ChunkSize,
    Chunk(u64),
    ChunkEnd,
    Close,
    Done,
}

pub(crate) struct Response {
    pub(crate) head: Head,
    stream: BufReader<Box<dyn Io>>,
    framing: Framing,
}

impl Response {
    /// A reply read from `stream`, as if it had been sent a request.
    #[cfg(test)]
    pub(crate) async fn over(
        stream: impl AsyncRead + AsyncWrite + Unpin + Send + 'static,
    ) -> Result<Self> {
        let stream: Box<dyn Io> = Box::new(stream);
        let mut stream = BufReader::new(stream);
        let head = read_head(&mut stream).await?;
        let framing = head.framing()?;
        Ok(Self {
            head,
            stream,
            framing,
        })
    }

    /// Appends the next piece of the body to `out`: false, with nothing appended, once it has all
    /// arrived.
    pub(crate) async fn chunk(&mut self, out: &mut Vec<u8>) -> Result<bool> {
        let bad = malformed;
        loop {
            match self.framing {
                Framing::Done | Framing::Length(0) => {
                    self.framing = Framing::Done;
                    return Ok(false);
                }
                Framing::Close => {
                    if self.take(u64::MAX, out).await? == 0 {
                        self.framing = Framing::Done;
                        return Ok(false);
                    }
                    return Ok(true);
                }
                Framing::Length(left) => {
                    let n = self.take_some(left, out).await?;
                    self.framing = Framing::Length(left.saturating_sub(n));
                    return Ok(true);
                }
                Framing::Chunk(left) => {
                    let left = left.saturating_sub(self.take_some(left, out).await?);
                    self.framing = if left == 0 {
                        Framing::ChunkEnd
                    } else {
                        Framing::Chunk(left)
                    };
                    return Ok(true);
                }
                Framing::ChunkEnd => {
                    if !read_line(&mut self.stream).await?.is_empty() {
                        return Err(bad("chunk overran its size"));
                    }
                    self.framing = Framing::ChunkSize;
                }
                Framing::ChunkSize => {
                    let line = read_line(&mut self.stream).await?;
                    let size = line
                        .split(|&b| b == b';')
                        .next()
                        .unwrap_or_default()
                        .trim_ascii();
                    if size.is_empty() || !size.iter().all(u8::is_ascii_hexdigit) {
                        return Err(bad("bad chunk size"));
                    }
                    let size = std::str::from_utf8(size)
                        .ok()
                        .and_then(|s| u64::from_str_radix(s, 16).ok())
                        .ok_or_else(|| bad("bad chunk size"))?;
                    if size == 0 {
                        let mut trailers: usize = 0;
                        loop {
                            let line = read_line(&mut self.stream).await?;
                            if line.is_empty() {
                                break;
                            }
                            trailers = trailers.saturating_add(line.len());
                            if trailers > MAX_HEAD {
                                return Err(bad("trailers too large"));
                            }
                        }
                        self.framing = Framing::Done;
                    } else {
                        self.framing = Framing::Chunk(size);
                    }
                }
            }
        }
    }

    /// Appends up to `max` bytes of what has arrived to `out`, and says how many: 0 only when the
    /// connection closed.
    async fn take(&mut self, max: u64, out: &mut Vec<u8>) -> Result<u64> {
        let buf = idle(self.stream.fill_buf()).await?;
        let piece = buf
            .get(..usize::try_from(max).unwrap_or(usize::MAX).min(buf.len()))
            .unwrap_or_default();
        out.extend_from_slice(piece);
        let n = piece.len();
        self.stream.consume(n);
        Ok(u64::try_from(n).unwrap_or(u64::MAX))
    }

    async fn take_some(&mut self, max: u64, out: &mut Vec<u8>) -> Result<u64> {
        let n = self.take(max, out).await?;
        if n == 0 {
            return Err(Error::Dropped(
                "The connection closed partway through the reply.",
            ));
        }
        Ok(n)
    }
}

fn malformed(why: &str) -> Error {
    Error::Http(format!(
        "The server's reply isn't valid HTTP ({why}). Check the API URL and port."
    ))
}

pub(crate) fn not_found(name: &str) -> String {
    format!("Couldn't find {name}. Check the API URL, and that you're online.")
}

/// Server-sent `text` made safe to show, cut to `max` characters: control characters become
/// spaces, and the invisible ones that reorder text (bidi controls, Trojan Source) are dropped, so
/// it can't fake or hide what's around it.
pub(crate) fn printable(text: &str, max: usize) -> String {
    text.chars()
        .filter_map(|c| match c {
            '\u{061C}'
            | '\u{200B}'
            | '\u{200E}'
            | '\u{200F}'
            | '\u{202A}'..='\u{202E}'
            | '\u{2060}'
            | '\u{2066}'..='\u{2069}'
            | '\u{FEFF}' => None,
            c if c.is_control() => Some(' '),
            c => Some(c),
        })
        .take(max)
        .collect()
}

/// `tchar` (RFC 9110 §5.6.2).
const fn is_token(b: u8) -> bool {
    b.is_ascii_alphanumeric()
        || matches!(
            b,
            b'!' | b'#'
                | b'$'
                | b'%'
                | b'&'
                | b'\''
                | b'*'
                | b'+'
                | b'-'
                | b'.'
                | b'^'
                | b'_'
                | b'`'
                | b'|'
                | b'~'
        )
}

async fn idle<T>(io: impl Future<Output = std::io::Result<T>>) -> Result<T> {
    tokio::time::timeout(IDLE_TIMEOUT, io)
        .await
        .map_err(|_| Error::Dropped("The server stopped sending."))?
        .map_err(Error::Net)
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;

    async fn reply(wire: Vec<u8>) -> Result<Vec<u8>> {
        let (mut server, client) = tokio::io::duplex(wire.len().max(1));
        server.write_all(&wire).await.unwrap();
        drop(server);
        let mut response = Response::over(client).await?;
        let mut body = Vec::new();
        while response.chunk(&mut body).await? {}
        Ok(body)
    }

    #[tokio::test]
    async fn bodies_end_where_their_framing_says() {
        let mut rng = rand::rng();
        let body: Vec<u8> = (0..rng.random_range(1..5000))
            .map(|_| rng.random())
            .collect();
        let head = "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\n";

        let mut chunked = format!("{head}Transfer-Encoding: chunked\r\n\r\n").into_bytes();
        let mut rest = body.as_slice();
        while !rest.is_empty() {
            let (piece, tail) = rest.split_at(rng.random_range(1..=rest.len()));
            chunked.extend(format!("{:X};ext=1\r\n", piece.len()).bytes());
            chunked.extend(piece);
            chunked.extend(b"\r\n");
            rest = tail;
        }
        chunked.extend(b"0\r\ntrailer: x\r\n\r\n");
        assert_eq!(reply(chunked).await.unwrap(), body);

        let mut sized = format!("{head}Content-Length: {}\r\n\r\n", body.len()).into_bytes();
        sized.extend(&body);
        sized.extend(b"trailing junk");
        assert_eq!(reply(sized.clone()).await.unwrap(), body);
        sized.truncate(sized.len() - 14);
        assert!(reply(sized).await.is_err());

        let mut closed = format!("{head}\n").into_bytes();
        closed.extend(&body);
        assert_eq!(reply(closed).await.unwrap(), body);

        for bad in [
            "HTTP/1.1 200 OK\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip, chunked\r\n\r\n",
            "HTTP/1.1 200 OK\r\nbad header\r\n\r\n",
            "HTTP/1.1 200 OK\r\n folded\r\n\r\n",
            "HTTP/1.1 2000 OK\r\n\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n+5\r\nhello\r\n0\r\n\r\n",
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n\r\n",
            &"HTTP/1.1 102 Processing\r\n\r\n".repeat(MAX_INTERIM + 1),
            &format!(
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n{}\r\n",
                "x: y\r\n".repeat(MAX_HEAD / 4 + 1)
            ),
        ] {
            assert!(reply(bad.into()).await.is_err(), "{bad:?}");
        }
    }

    #[tokio::test]
    async fn connecting_races_past_dead_addresses() {
        let mut rng = rand::rng();
        let live = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut addrs: Vec<SocketAddr> = Vec::new();
        for _ in 0..rng.random_range(1..6) {
            // Bound then closed: connecting there is refused.
            let dead = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
            addrs.push(dead.local_addr().unwrap());
        }
        addrs.push("[::1]:9".parse().unwrap());
        addrs.push(live.local_addr().unwrap());
        let ordered = interleave(addrs.clone());
        assert_eq!(ordered.get(1).map(SocketAddr::is_ipv6), Some(true));
        assert_eq!(ordered.len(), addrs.len());

        let host = Host::Domain("example.com".into());
        let tcp = connect(&host, 0, &addrs).await.unwrap();
        assert_eq!(tcp.peer_addr().unwrap(), live.local_addr().unwrap());
        assert!(tcp.nodelay().unwrap());
    }

    #[test]
    fn requests_carry_no_injected_lines_or_framing() {
        let url = Url::parse("https://example.com/v1").unwrap();
        let mut request = Request::new("POST", url);
        for (name, value) in [
            ("x-a", "b\r\nevil: 1"),
            ("x a", "b"),
            ("Content-Length", "0"),
            ("host", "x"),
            ("Upgrade", "websocket"),
            ("expect", "100-continue"),
        ] {
            assert!(
                request
                    .header(name, Zeroizing::new(value.into()), false)
                    .is_err(),
                "{name}"
            );
        }
        request
            .header("X-Key", Zeroizing::new("v".into()), true)
            .unwrap();
        request.body = Zeroizing::new(b"{}".to_vec());
        assert_eq!(
            head(&request, None).as_str(),
            "POST /v1 HTTP/1.1\r\nhost: example.com\r\nx-key: v\r\ncontent-length: 2\r\nconnection: close\r\n\r\n"
        );
    }
}
