use std::fmt;

/// Why an [`Engine`](crate::Engine) call failed. Its `Display` text is what the app shows.
#[derive(Debug)]
pub enum Error {
    /// The database refused: wrong key, corrupt file, or a constraint.
    Db(tachyon_db::Error),
    /// Arguments or stored data that aren't the JSON expected.
    Json(serde_json::Error),
    /// The server or proxy couldn't be reached, or the connection failed.
    Net(std::io::Error),
    /// The server or proxy answered with something that isn't valid HTTP, or nothing in time.
    Http(String),
    /// The data directory couldn't be created or read.
    Io(std::io::Error),
    /// A request the caller got wrong: unknown method, bad arguments, refused URL.
    Invalid(String),
}

/// The engine's results.
pub type Result<T> = std::result::Result<T, Error>;

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Db(e) => write!(f, "database: {e}"),
            Self::Json(e) => write!(f, "json: {e}"),
            Self::Net(e) => write!(f, "network: {e}"),
            Self::Http(m) => write!(f, "http: {m}"),
            Self::Io(e) => write!(f, "io: {e}"),
            Self::Invalid(m) => f.write_str(m),
        }
    }
}

impl std::error::Error for Error {}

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
