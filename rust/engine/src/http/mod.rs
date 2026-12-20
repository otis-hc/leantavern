//! Requests through smolrequest: HTTP/1.1, straight or through the proxy, over TLS 1.3 offering
//! only what the security settings allow ([`TlsPolicy`]), with ECH wherever the server publishes
//! a config ([`dns`]). Redirects aren't followed, so the checks
//! the API URL passed ([`endpoint`](crate::api::endpoint)) hold for every connection.

mod dns;
mod url;

pub(crate) use url::{Host, Url};

use crate::error::{Error, Result, cause};
use crate::proxy::Proxy;
use glomar::zeroize::Zeroizing;
use smolrequest::header::{HeaderMap, HeaderName, HeaderValue};
use smolrequest::redirect::Policy;
use smolrequest::tls::{Cipher, KxGroup};
use smolrequest::{Certificate, Method};
use std::io::ErrorKind;
use std::net::SocketAddr;
use std::time::Duration;

/// Connecting, the proxy handshake and TLS together. Through a proxy it can take longer: Tor
/// builds a circuit first, which for `.onion` services often takes tens of seconds.
const CONNECT_TIMEOUT: Duration = Duration::from_secs(30);
const PROXY_CONNECT_TIMEOUT: Duration = Duration::from_secs(90);
/// Connecting again after a network failure: a network switch or a dropped radio link.
const RETRIES: u32 = 2;
const RETRY_DELAY: Duration = Duration::from_millis(500);
/// How long a server may go silent mid-reply: a stalled one mustn't keep a reply, and with it the
/// unlocked data, alive for good.
const IDLE_TIMEOUT: Duration = Duration::from_secs(300);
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

/// What TLS may offer beyond hybrid post-quantum key exchange and AES-256-GCM: the toggles under
/// Connection in User Settings.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub(crate) struct TlsPolicy {
    /// P-521 and P-384.
    pub(crate) classic_kx: bool,
    /// X25519 and P-256 as well; only with `classic_kx`.
    pub(crate) last_resort_kx: bool,
    /// ChaCha20-Poly1305 and AES-128-GCM.
    pub(crate) more_ciphers: bool,
}

impl TlsPolicy {
    /// Most preferred first.
    fn kx_groups(self) -> Vec<KxGroup> {
        let mut groups = vec![
            KxGroup::X25519MlKem768,
            KxGroup::Secp384r1MlKem1024,
            KxGroup::Secp256r1MlKem768,
        ];
        if self.classic_kx {
            groups.extend([KxGroup::Secp521r1, KxGroup::Secp384r1]);
            if self.last_resort_kx {
                groups.extend([KxGroup::X25519, KxGroup::Secp256r1]);
            }
        }
        groups
    }

    fn ciphers(self) -> Vec<Cipher> {
        let mut ciphers = vec![Cipher::Aes256Gcm];
        if self.more_ciphers {
            ciphers.extend([Cipher::ChaCha20Poly1305, Cipher::Aes128Gcm]);
        }
        ciphers
    }

    /// What to tell someone whose server accepts nothing this policy offers: the next setting to
    /// turn on, by the names User Settings shows.
    const fn advice(self) -> &'static str {
        if !self.classic_kx {
            "The server doesn't support quantum-safe encryption yet, which the app requires by \
             default. Nothing is broken: the server uses older encryption that's still widely \
             used. To connect, turn on Allow classic key exchange in User Settings, under Connection."
        } else if !self.last_resort_kx {
            "The server supports neither quantum-safe encryption nor the stronger classic kinds \
             (P-521, P-384). Nothing is broken: the server uses older encryption that's still \
             widely used. To connect, turn on Also allow X25519 and P-256 in User Settings, under \
             Connection."
        } else if !self.more_ciphers {
            "The server accepts none of the encryption your settings allow. Nothing is broken: it \
             most likely needs a cipher the app leaves off by default. To connect, turn on Allow \
             more ciphers in User Settings, under Connection."
        } else {
            "The server accepts none of the encryption the app offers, even with every option \
             under Connection in User Settings on. Your network and the app are fine: the server's \
             encryption setup is outdated or broken, so tell whoever runs it."
        }
    }
}

/// The server found nothing it accepts among the key exchanges and ciphers offered. TLS can't
/// tell which of the two it was.
const fn refuses_offer(e: &rustls::Error) -> bool {
    use rustls::{AlertDescription as A, PeerIncompatible as P};
    matches!(
        e,
        rustls::Error::AlertReceived(A::HandshakeFailure | A::InsufficientSecurity)
            | rustls::Error::PeerIncompatible(P::NoKxGroupsInCommon | P::NoCipherSuitesInCommon)
    )
}

pub(crate) struct Header {
    pub(crate) name: String,
    pub(crate) value: Zeroizing<String>,
    /// Kept out of the debug log.
    pub(crate) sensitive: bool,
}

pub(crate) struct Request {
    pub(crate) method: Method,
    pub(crate) url: Url,
    pub(crate) headers: Vec<Header>,
    pub(crate) body: Zeroizing<Vec<u8>>,
}

impl Request {
    pub(crate) fn new(method: Method, url: Url) -> Self {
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

/// How requests reach one server.
pub(crate) struct Client {
    inner: smolrequest::Client,
    tls: TlsPolicy,
    proxied: bool,
}

impl Client {
    /// A client for `base`'s server. `roots` are the only certificate authorities https trusts;
    /// `pinned`, when given, the only addresses `base`'s host name may connect to.
    pub(crate) fn new(
        base: &Url,
        tls: TlsPolicy,
        roots: Option<&[Certificate]>,
        proxy: Option<&Proxy>,
        pinned: &[SocketAddr],
    ) -> Result<Self> {
        let mut builder = smolrequest::Client::builder()
            .redirect(Policy::none())
            .connect_timeout(if proxy.is_some() {
                PROXY_CONNECT_TIMEOUT
            } else {
                CONNECT_TIMEOUT
            })
            .read_timeout(IDLE_TIMEOUT)
            .tls_kx_groups(tls.kx_groups())
            .tls_ciphers(tls.ciphers());
        if let Some(roots) = roots {
            builder = builder.tls_certs_only(roots.iter().cloned());
        }
        // A proxy resolves names itself (socks5h, HTTP CONNECT): .onion and .i2p stay with it.
        if let Some(proxy) = proxy {
            builder = builder.proxy(smolrequest::Proxy::all(proxy.as_str()).map_err(Error::Net)?);
        } else {
            builder = builder.dns_resolver(dns::Dns);
        }
        if let Host::Domain(name) = base.host()
            && !pinned.is_empty()
        {
            builder = builder.resolve_to_addrs(name, pinned);
        }
        Ok(Self {
            inner: builder.build().map_err(Error::Net)?,
            tls,
            proxied: proxy.is_some(),
        })
    }

    /// Sends `request` and reads the reply's head; the body follows through [`Response::chunk`].
    pub(crate) async fn send(&self, request: &Request) -> Result<Response> {
        let mut headers = HeaderMap::with_capacity(request.headers.len());
        for h in &request.headers {
            let bad = || Error::Invalid(format!("bad header {}", h.name));
            let name = HeaderName::from_bytes(h.name.as_bytes()).map_err(|_| bad())?;
            let mut value = HeaderValue::from_str(&h.value).map_err(|_| bad())?;
            value.set_sensitive(h.sensitive);
            headers.append(name, value);
        }
        let url = request.url.to_string();
        let mut attempt: u32 = 0;
        loop {
            let mut sending = self
                .inner
                .request(request.method.clone(), url.as_str())
                .headers(headers.clone());
            if !request.body.is_empty() {
                sending = sending.body(request.body.to_vec());
            }
            // Boxed: the request future is large, and would grow every caller's.
            match Box::pin(sending.send()).await {
                Ok(response) => return Ok(Response::new(response)),
                Err(e) if attempt < RETRIES && passing(&e) => {
                    attempt = attempt.saturating_add(1);
                    tokio::time::sleep(RETRY_DELAY.saturating_mul(attempt)).await;
                }
                Err(e) => return Err(self.failed(e)),
            }
        }
    }

    fn failed(&self, e: smolrequest::Error) -> Error {
        let tls = cause::<rustls::Error>(&e);
        if tls.is_some_and(refuses_offer) {
            return Error::Handshake(e, self.tls.advice());
        }
        if self.proxied && e.is_connect() && tls.is_none() && !e.is_timeout() {
            return Error::Proxy(e);
        }
        Error::Net(e)
    }
}

/// A connection failure that trying again may get past: nothing has reached the server yet.
/// Timeouts aren't: they already took long.
fn passing(e: &smolrequest::Error) -> bool {
    e.is_connect()
        && cause::<rustls::Error>(e).is_none()
        && cause::<std::io::Error>(e).is_some_and(|io| {
            matches!(
                io.kind(),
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
            )
        })
}

pub(crate) struct Head {
    pub(crate) status: u16,
    pub(crate) reason: &'static str,
    /// Names in lowercase.
    pub(crate) headers: Vec<(String, String)>,
}

impl Head {
    pub(crate) fn is_success(&self) -> bool {
        (200..300).contains(&self.status)
    }
}

pub(crate) struct Response {
    pub(crate) head: Head,
    inner: smolrequest::Response,
}

impl Response {
    fn new(inner: smolrequest::Response) -> Self {
        let status = inner.status();
        let headers = inner
            .headers()
            .iter()
            .map(|(name, value)| {
                let value = String::from_utf8_lossy(value.as_bytes());
                (name.as_str().to_owned(), value.into_owned())
            })
            .collect();
        Self {
            head: Head {
                status: status.as_u16(),
                reason: status.canonical_reason().unwrap_or_default(),
                headers,
            },
            inner,
        }
    }

    /// Appends the next piece of the body to `out`: false, with nothing appended, once it has all
    /// arrived.
    pub(crate) async fn chunk(&mut self, out: &mut Vec<u8>) -> Result<bool> {
        let piece = self.inner.chunk().await.map_err(Error::Net)?;
        Ok(piece.is_some_and(|piece| {
            out.extend_from_slice(&piece);
            true
        }))
    }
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

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    #[test]
    fn tls_widens_only_as_far_as_the_settings_allow() {
        for bits in 0..8_u8 {
            let policy = TlsPolicy {
                classic_kx: bits & 1 != 0,
                last_resort_kx: bits & 2 != 0,
                more_ciphers: bits & 4 != 0,
            };
            let groups = policy.kx_groups();
            assert!(groups.starts_with(&[
                KxGroup::X25519MlKem768,
                KxGroup::Secp384r1MlKem1024,
                KxGroup::Secp256r1MlKem768
            ]));
            assert_eq!(groups.contains(&KxGroup::Secp384r1), policy.classic_kx);
            assert_eq!(
                groups.contains(&KxGroup::X25519),
                policy.classic_kx && policy.last_resort_kx
            );
            let ciphers = policy.ciphers();
            assert_eq!(ciphers.first(), Some(&Cipher::Aes256Gcm));
            assert_eq!(ciphers.len() > 1, policy.more_ciphers);
        }
    }

    #[tokio::test]
    async fn a_server_refusing_every_offer_names_the_setting_to_try_next() {
        let mut rng = rand::rng();
        let policy = TlsPolicy {
            classic_kx: rng.random(),
            last_resort_kx: rng.random(),
            more_ciphers: rng.random(),
        };
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = Url::parse(&format!("https://{}/", listener.local_addr().unwrap())).unwrap();
        let server = tokio::spawn(async move {
            let (mut tcp, _) = listener.accept().await.unwrap();
            let mut record = [0; 5];
            tcp.read_exact(&mut record).await.unwrap();
            let mut hello = vec![0; usize::from(u16::from_be_bytes([record[3], record[4]]))];
            tcp.read_exact(&mut hello).await.unwrap();
            // A fatal handshake_failure alert (RFC 8446 §6).
            tcp.write_all(&[21, 3, 3, 0, 2, 2, 40]).await.unwrap();
        });

        let client = Client::new(&url, policy, None, None, &[]).unwrap();
        let error = client
            .send(&Request::new(Method::GET, url))
            .await
            .err()
            .unwrap();
        server.await.unwrap();
        assert!(!error.is_dropped());
        assert!(matches!(error, Error::Handshake(_, advice) if advice == policy.advice()));
        assert!(
            error.logged().contains("HandshakeFailure"),
            "{}",
            error.logged()
        );
    }

    #[tokio::test]
    async fn a_reply_cut_off_partway_counts_as_dropped() {
        let mut rng = rand::rng();
        let sent: Vec<u8> = (0..rng.random_range(1..500))
            .map(|_| rng.random())
            .collect();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = Url::parse(&format!("http://{}/", listener.local_addr().unwrap())).unwrap();
        let wire = [
            format!(
                "HTTP/1.1 200 OK\r\ncontent-length: {}\r\n\r\n",
                sent.len() + 1
            )
            .as_bytes(),
            &sent,
        ]
        .concat();
        let server = tokio::spawn(async move {
            let (mut tcp, _) = listener.accept().await.unwrap();
            let mut request = Vec::new();
            while !request.ends_with(b"\r\n\r\n") {
                request.push(tcp.read_u8().await.unwrap());
            }
            tcp.write_all(&wire).await.unwrap();
        });

        let client = Client::new(&url, TlsPolicy::default(), None, None, &[]).unwrap();
        let mut response = client.send(&Request::new(Method::GET, url)).await.unwrap();
        let mut body = Vec::new();
        let error = loop {
            match response.chunk(&mut body).await {
                Ok(true) => {}
                Ok(false) => panic!("a short body passed for whole"),
                Err(e) => break e,
            }
        };
        server.await.unwrap();
        assert_eq!(body, sent);
        assert!(error.is_dropped());
        assert!(error.to_string().starts_with("The connection dropped."));
    }

    #[test]
    fn headers_that_could_inject_lines_or_framing_are_refused() {
        let url = Url::parse("https://example.com/v1").unwrap();
        let mut request = Request::new(Method::POST, url);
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
        assert_eq!(request.headers.len(), 1);
    }

    /// Cloudflare's trace page says whether the hello it got was encrypted.
    #[tokio::test]
    #[ignore = "needs the network"]
    async fn offers_ech_where_dns_publishes_it() {
        let url = Url::parse("https://crypto.cloudflare.com/cdn-cgi/trace").unwrap();
        let client = Client::new(&url, TlsPolicy::default(), None, None, &[]).unwrap();
        let mut response = client.send(&Request::new(Method::GET, url)).await.unwrap();
        let mut body = Vec::new();
        while response.chunk(&mut body).await.unwrap() {}
        let trace = String::from_utf8(body).unwrap();
        assert!(trace.lines().any(|l| l == "sni=encrypted"), "{trace}");
    }
}
