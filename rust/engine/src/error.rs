use rustls::CertificateError;
use std::fmt;
use std::io::ErrorKind;

/// Why an [`Engine`](crate::Engine) call failed. Its `Display` text is what the app shows: what
/// happened and what to do, on one line, then any detail the server gave.
#[derive(Debug)]
pub enum Error {
    /// The database refused: wrong key, corrupt file, or a constraint.
    Db(tachyon_db::Error),
    /// Arguments or stored data that aren't the JSON expected.
    Json(serde_json::Error),
    /// The server or proxy couldn't be reached, or the connection failed.
    Net(std::io::Error),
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

impl Error {
    /// The reply stopped partway for reasons outside the server's control: what arrived is good.
    pub(crate) fn is_dropped(&self) -> bool {
        match self {
            Self::Dropped(_) => true,
            Self::Net(e) => tls(e).is_none() && is_drop(e.kind()),
            _ => false,
        }
    }

    /// The `Display` text and the technical cause behind it, for the debug log.
    pub(crate) fn logged(&self) -> String {
        match self {
            Self::Net(e) | Self::Io(e) => format!("{self} [{:?}: {e}]", e.kind()),
            _ => self.to_string(),
        }
    }
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Db(e) => write!(f, "The database failed: {e}"),
            Self::Json(e) => write!(f, "The data isn't what was expected: {e}"),
            Self::Net(e) => f.write_str(net_text(e)),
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
            Self::Net(e) | Self::Io(e) => Some(e),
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

fn tls(e: &std::io::Error) -> Option<&rustls::Error> {
    e.get_ref()?.downcast_ref()
}

/// The io error's own text is left for the log: it can be cryptic, or carry rustls' doc links.
fn net_text(e: &std::io::Error) -> &'static str {
    if let Some(e) = tls(e) {
        return tls_text(e);
    }
    match e.kind() {
        kind if is_drop(kind) => "The connection dropped. Check your network and try again.",
        ErrorKind::ConnectionRefused => {
            "The server refused the connection. Check that it's running, and the API URL and port."
        }
        ErrorKind::TimedOut => "The connection timed out. Check your network and try again.",
        ErrorKind::NetworkUnreachable
        | ErrorKind::NetworkDown
        | ErrorKind::HostUnreachable
        | ErrorKind::AddrNotAvailable => "The server can't be reached. Check that you're online.",
        _ => "The connection failed. Check your network and try again.",
    }
}

const fn tls_text(e: &rustls::Error) -> &'static str {
    use CertificateError as C;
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_dropped_tls_stream_reads_plainly_and_keeps_its_cause_for_the_log() {
        let eof = Error::Net(std::io::Error::new(
            ErrorKind::UnexpectedEof,
            "peer closed connection without sending TLS close_notify: \
             https://docs.rs/rustls/latest/rustls/manual/_03_howto/index.html#unexpected-eof",
        ));
        assert!(eof.is_dropped());
        assert!(!eof.to_string().contains("https://"));
        assert!(eof.logged().contains("close_notify"));

        let untrusted = Error::Net(std::io::Error::new(
            ErrorKind::InvalidData,
            rustls::Error::InvalidCertificate(CertificateError::UnknownIssuer),
        ));
        assert!(!untrusted.is_dropped());
        assert!(
            untrusted
                .to_string()
                .contains("Trust user-added certificates")
        );
    }
}
