use rustls::CertificateError;
use std::fmt::{self, Write};
use std::io::ErrorKind;

/// Why an [`Engine`](crate::Engine) call failed. Its `Display` text is what the app shows: what
/// happened and what to do, on one line, then any detail the server gave.
#[derive(Debug)]
pub enum Error {
    /// The database refused: wrong key, corrupt file, or a constraint.
    Db(tachyon_db::Error),
    /// Arguments or stored data that aren't the JSON expected.
    Json(serde_json::Error),
    /// The server couldn't be reached, or the connection failed or broke off.
    Net(smolrequest::Error),
    /// Connecting through the proxy failed.
    Proxy(smolrequest::Error),
    /// The server accepts none of the key exchanges or ciphers the security settings allow. The
    /// text says which setting to turn on next.
    Handshake(smolrequest::Error, &'static str),
    /// The connection ended or went quiet before the reply was whole.
    Dropped(&'static str),
    /// The server or proxy answered with something that isn't valid HTTP, or nothing in time.
    Http(String),
    /// The server answered with an error status; `detail` is what it said, if readable.
    Status {
        /// The HTTP status code.
        code: u16,
        /// The status line's reason; may be empty.
        reason: String,
        /// The server's own message, empty when it gave none worth showing.
        detail: String,
    },
    /// The data directory couldn't be created or read.
    Io(std::io::Error),
    /// A request the caller got wrong: unknown method, bad arguments, refused URL.
    Invalid(String),
}

/// The engine's results.
pub type Result<T> = std::result::Result<T, Error>;

const CHECK_NETWORK: &str = "Check your network and try again.";
const DROPPED: &str = "The connection dropped. Check your network and try again.";

impl Error {
    /// The reply stopped partway for reasons outside the server's control: what arrived is good.
    pub(crate) fn is_dropped(&self) -> bool {
        match self {
            Self::Dropped(_) => true,
            Self::Net(e) => {
                cause::<rustls::Error>(e).is_none()
                    && (e.is_body()
                        || cause::<std::io::Error>(e).is_some_and(|io| is_drop(io.kind())))
            }
            _ => false,
        }
    }

    /// The `Display` text and the technical cause behind it, for the debug log.
    pub(crate) fn logged(&self) -> String {
        match self {
            Self::Net(e) | Self::Proxy(e) | Self::Handshake(e, _) => {
                format!("{self} [{}]", causes(e))
            }
            Self::Io(e) => format!("{self} [{:?}: {e}]", e.kind()),
            _ => self.to_string(),
        }
    }
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Db(e) => write!(f, "The database failed: {e}"),
            Self::Json(e) => write!(f, "The data isn't what was expected: {e}"),
            Self::Net(e) if e.is_dns() => {
                let host = e.url().and_then(smolrequest::Url::host_str);
                f.write_str(&crate::http::not_found(host.unwrap_or("the server")))
            }
            Self::Net(e) => f.write_str(net_text(e)),
            Self::Proxy(_) => f.write_str(
                "Connecting through the proxy failed: it isn't running, or it couldn't reach the \
                 server. Check the proxy address in API Connections, and the API URL.",
            ),
            Self::Handshake(_, advice) => f.write_str(advice),
            Self::Dropped(why) => write!(f, "{why} {CHECK_NETWORK}"),
            Self::Http(m) | Self::Invalid(m) => f.write_str(m),
            Self::Status {
                code,
                reason,
                detail,
            } => {
                write!(f, "{}\n{code}", status_text(*code))?;
                if !reason.is_empty() {
                    write!(f, " {reason}")?;
                }
                if !detail.is_empty() {
                    write!(f, ": {detail}")?;
                }
                Ok(())
            }
            Self::Io(e) => write!(f, "Reading or writing the app's files failed: {e}"),
        }
    }
}

impl std::error::Error for Error {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Db(e) => Some(e),
            Self::Json(e) => Some(e),
            Self::Net(e) | Self::Proxy(e) | Self::Handshake(e, _) => Some(e),
            Self::Io(e) => Some(e),
            _ => None,
        }
    }
}

const fn is_drop(kind: ErrorKind) -> bool {
    matches!(
        kind,
        ErrorKind::UnexpectedEof
            | ErrorKind::ConnectionReset
            | ErrorKind::ConnectionAborted
            | ErrorKind::BrokenPipe
            | ErrorKind::NotConnected
    )
}

/// The first cause of type `T` behind `e`, looking inside io errors too, which hide theirs.
pub(crate) fn cause<T: std::error::Error + 'static>(e: &smolrequest::Error) -> Option<&T> {
    let mut next = std::error::Error::source(e);
    while let Some(err) = next {
        if let Some(found) = err.downcast_ref::<T>() {
            return Some(found);
        }
        let inner = err
            .downcast_ref::<std::io::Error>()
            .and_then(std::io::Error::get_ref);
        if let Some(found) = inner.and_then(|inner| inner.downcast_ref::<T>()) {
            return Some(found);
        }
        next = err.source();
    }
    None
}

/// What's behind `e`, for the log. Not `e`'s own text, which holds the URL.
fn causes(e: &smolrequest::Error) -> String {
    let mut text = String::new();
    let mut next = std::error::Error::source(e);
    while let Some(err) = next {
        if !text.is_empty() {
            text.push_str(": ");
        }
        let _ = write!(text, "{err}");
        next = err.source();
    }
    text
}

/// The error's own text is left for the log: it can be cryptic, or carry rustls' doc links.
fn net_text(e: &smolrequest::Error) -> &'static str {
    if let Some(e) = cause::<rustls::Error>(e) {
        return tls_text(e);
    }
    if e.is_timeout() {
        return if e.is_connect() {
            "Connecting to the server timed out. Check your network and the API URL."
        } else {
            "The server stopped sending. Check your network and try again."
        };
    }
    if e.is_body() {
        return DROPPED;
    }
    match cause::<std::io::Error>(e).map(std::io::Error::kind) {
        Some(kind) if is_drop(kind) => DROPPED,
        Some(ErrorKind::ConnectionRefused) => {
            "The server refused the connection. Check that it's running, and the API URL and port."
        }
        Some(ErrorKind::InvalidData) => {
            "The server's reply isn't valid HTTP. Check the API URL and port."
        }
        Some(
            ErrorKind::NetworkUnreachable
            | ErrorKind::NetworkDown
            | ErrorKind::HostUnreachable
            | ErrorKind::AddrNotAvailable,
        ) => "The server can't be reached. Check that you're online.",
        _ => "The connection failed. Check your network and try again.",
    }
}

const fn tls_text(e: &rustls::Error) -> &'static str {
    use CertificateError as C;
    use rustls::{AlertDescription as A, PeerIncompatible as P};
    match e {
        rustls::Error::InvalidCertificate(C::Expired | C::ExpiredContext { .. }) => {
            "The server's certificate has expired. Check the device's date, or ask whoever runs the server."
        }
        rustls::Error::InvalidCertificate(C::NotValidYet | C::NotValidYetContext { .. }) => {
            "The server's certificate isn't valid yet. Check the device's date and time."
        }
        rustls::Error::InvalidCertificate(C::UnknownIssuer) => {
            "The server's certificate isn't from an authority this device trusts. If it's your own \
             server, turn on Trust user-added certificates in User Settings."
        }
        rustls::Error::InvalidCertificate(
            C::NotValidForName | C::NotValidForNameContext { .. },
        ) => "The server's certificate is for another address. Check the API URL.",
        rustls::Error::InvalidCertificate(_) => {
            "The server's certificate was rejected, so the connection isn't safe to use."
        }
        rustls::Error::AlertReceived(A::ProtocolVersion)
        | rustls::Error::PeerIncompatible(
            P::ServerTlsVersionIsDisabledByOurConfig
            | P::ServerDoesNotSupportTls12Or13
            | P::SupportedVersionsExtensionRequired,
        ) => {
            "The server only offers TLS 1.2 or older, and the app only connects with TLS 1.3. No \
             setting changes this: tell whoever runs the server."
        }
        rustls::Error::PeerIncompatible(P::ServerRejectedEncryptedClientHello(_)) => {
            "The server turned down the encrypted hello its own DNS records offer, most likely \
             because its keys just changed. Try again in a few minutes."
        }
        rustls::Error::AlertReceived(_) | rustls::Error::PeerIncompatible(_) => {
            "The server refused the secure connection. Check the API URL; the server may not \
             support current TLS."
        }
        _ => "The secure connection failed. Check your network and try again.",
    }
}

const fn status_text(code: u16) -> &'static str {
    match code {
        400 => "The server rejected the request. Check the model name and any extra parameters.",
        401 => "The server didn't accept the API key. Check it in API Connections.",
        402 => "The account has no credits left. Add some with the provider, or pick a free model.",
        403 => "The server refused access. Check the API key, and that it may use this model.",
        404 => "The server has no such address or model. Check the API URL and the model name.",
        408 | 504 | 524 => "The server timed out. Try again in a moment.",
        413 => {
            "The prompt is too large for the server. Lower the context size in AI Response \
             Configuration."
        }
        429 => "Too many requests, or the quota is used up. Wait a moment and try again.",
        502 | 503 | 529 => "The server is unavailable or overloaded. Try again in a moment.",
        500..=599 => "The server failed. Try again in a moment.",
        _ => "The server refused the request.",
    }
}

impl From<tachyon_db::Error> for Error {
    fn from(e: tachyon_db::Error) -> Self {
        Self::Db(e)
    }
}

impl From<serde_json::Error> for Error {
    fn from(e: serde_json::Error) -> Self {
        Self::Json(e)
    }
}

impl From<std::io::Error> for Error {
    fn from(e: std::io::Error) -> Self {
        Self::Io(e)
    }
}
