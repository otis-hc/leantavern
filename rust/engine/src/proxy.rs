//! The proxy every request goes through, when one is set. Its kind follows the address's scheme,
//! or for a bare `host:port`, the port's well-known use. SOCKS5 always resolves names at the proxy
//! (`socks5h`, RFC 1928 domain-name addressing), so lookups can't leak around it; an HTTP proxy
//! gets the host name in its `CONNECT` request (RFC 9110 §9.3.6) and resolves it too.

use crate::error::{Error, Result};
use crate::http::Url;
use serde_json::{Value, json};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Kind {
    Http,
    Socks5,
}

impl Kind {
    const fn scheme(self) -> &'static str {
        match self {
            Self::Http => "http",
            Self::Socks5 => "socks5h",
        }
    }

    const fn label(self) -> &'static str {
        match self {
            Self::Http => "HTTP",
            Self::Socks5 => "SOCKS5",
        }
    }
}

/// Ports proxies listen on by default, for addresses typed without a scheme.
const PORTS: [(u16, Kind); 8] = [
    (9050, Kind::Socks5), // Tor, Orbot
    (9150, Kind::Socks5), // Tor Browser
    (1080, Kind::Socks5),
    (4447, Kind::Socks5), // I2P
    (4444, Kind::Http),   // I2P
    (8118, Kind::Http),   // Privoxy, Orbot
    (3128, Kind::Http),   // Squid
    (8080, Kind::Http),
];

/// Where the proxy is: `socks5h://host:port` or `http://host:port`, never with credentials.
#[derive(Debug)]
pub(crate) struct Proxy {
    pub(crate) kind: Kind,
    pub(crate) url: Url,
    text: String,
    /// The kind came from the port, not a scheme.
    guessed: bool,
}

impl Proxy {
    pub(crate) fn parse(raw: &str) -> Result<Self> {
        let raw = raw.trim();
        let (scheme, rest) = raw
            .split_once("://")
            .map_or((None, raw), |(s, r)| (Some(s), r));
        let parsed = Url::parse(&format!("socks5h://{rest}"))
            .map_err(|e| Error::Invalid(format!("bad proxy address: {e}")))?;
        if parsed.has_login() {
            return Err(Error::Invalid(
                "the proxy address can't hold a login".into(),
            ));
        }
        let Some(port) = parsed.port() else {
            return Err(Error::Invalid(
                "the proxy address needs a host and a port".into(),
            ));
        };
        if !matches!(parsed.path(), "" | "/") || parsed.query().is_some() || rest.contains('#') {
            return Err(Error::Invalid("the proxy address is only host:port".into()));
        }
        let kind = match scheme.map(str::to_ascii_lowercase).as_deref() {
            Some("socks5" | "socks5h" | "socks") => Kind::Socks5,
            Some("http") => Kind::Http,
            Some("socks4" | "socks4a") => {
                return Err(Error::Invalid("SOCKS4 has no IPv6: use socks5://".into()));
            }
            Some("https") => {
                return Err(Error::Invalid(
                    "TLS to the proxy isn't supported: use http:// (requests stay encrypted end to end)"
                        .into(),
                ));
            }
            Some(other) => {
                return Err(Error::Invalid(format!(
                    "unknown proxy type {other}: use socks5:// or http://"
                )));
            }
            None => PORTS.iter().find(|(p, _)| *p == port).map(|&(_, k)| k).ok_or_else(|| {
                Error::Invalid(format!(
                    "can't tell the proxy type from port {port}: start the address with socks5:// or http://"
                ))
            })?,
        };
        Ok(Self {
            kind,
            text: format!("{}://{}:{port}", kind.scheme(), parsed.host()),
            url: parsed,
            guessed: scheme.is_none(),
        })
    }

    pub(crate) fn as_str(&self) -> &str {
        &self.text
    }
}

/// What the app shows under the address field: how it will be used, or why it can't be.
pub(crate) fn describe(raw: &str) -> Value {
    match Proxy::parse(raw) {
        Ok(a) => json!({"kind": a.kind.label(), "url": a.text, "guessed": a.guessed}),
        Err(e) => json!({"error": e.to_string()}),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;

    #[test]
    fn socks5_always_resolves_names_at_the_proxy() {
        let mut rng = rand::rng();
        for _ in 0..100 {
            let host = format!(
                "10.{}.{}.{}",
                rng.random::<u8>(),
                rng.random::<u8>(),
                rng.random::<u8>()
            );
            let port: u16 = rng.random_range(1..=u16::MAX);
            for scheme in ["socks5", "socks5h", "SOCKS5", "socks"] {
                let a = Proxy::parse(&format!(" {scheme}://{host}:{port} ")).unwrap();
                assert_eq!(
                    (a.kind, a.as_str()),
                    (Kind::Socks5, format!("socks5h://{host}:{port}").as_str())
                );
            }
            let http = Proxy::parse(&format!("http://{host}:{port}/")).unwrap();
            assert_eq!(http.as_str(), format!("http://{host}:{port}"));
            for bad in ["socks4", "https", "ftp"] {
                assert!(
                    Proxy::parse(&format!("{bad}://{host}:{port}")).is_err(),
                    "{bad}"
                );
            }
            assert!(Proxy::parse(&format!("socks5://u:p@{host}:{port}")).is_err());
            assert!(Proxy::parse(&format!("socks5://{host}")).is_err());
        }
    }

    #[test]
    fn bare_addresses_take_their_kind_from_well_known_ports() {
        for (port, kind) in PORTS {
            let a = Proxy::parse(&format!("127.0.0.1:{port}")).unwrap();
            assert_eq!((a.kind, a.guessed), (kind, true));
        }
        let unknown = rand::rng().random_range(10_000..=u16::MAX);
        assert!(Proxy::parse(&format!("[::1]:{unknown}")).is_err());
        assert_eq!(
            Proxy::parse("[::1]:9050").unwrap().as_str(),
            "socks5h://[::1]:9050"
        );
    }
}
