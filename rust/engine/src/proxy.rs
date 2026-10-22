//! The proxy every request goes through, when one is set. Its kind follows the address's scheme,
//! or for a bare `host:port`, the port's well-known use. SOCKS5 always resolves names at the proxy
//! (`socks5h`, RFC 1928 domain-name addressing), so lookups can't leak around it; an HTTP proxy
//! gets the host name in its `CONNECT` request (RFC 9110 §9.3.6) and resolves it too.

use crate::error::{Error, Result};
use base64ct::{Base64, Encoding};
use serde_json::{Value, json};
use url::Url;
use zeroize::Zeroizing;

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
pub(crate) struct Address {
    pub(crate) kind: Kind,
    url: String,
    /// The kind came from the port, not a scheme.
    guessed: bool,
}

impl Address {
    pub(crate) fn parse(raw: &str) -> Result<Self> {
        let raw = raw.trim();
        let (scheme, rest) = raw
            .split_once("://")
            .map_or((None, raw), |(s, r)| (Some(s), r));
        let parsed = Url::parse(&format!("socks5h://{rest}"))
            .map_err(|e| Error::Invalid(format!("bad proxy address: {e}")))?;
        if !parsed.username().is_empty() || parsed.password().is_some() {
            return Err(Error::Invalid(
                "put the proxy's username and password in their own fields, not in the address"
                    .into(),
            ));
        }
        let (Some(host), Some(port)) = (parsed.host_str(), parsed.port()) else {
            return Err(Error::Invalid(
                "the proxy address needs a host and a port".into(),
            ));
        };
        if !matches!(parsed.path(), "" | "/")
            || parsed.query().is_some()
            || parsed.fragment().is_some()
        {
            return Err(Error::Invalid("the proxy address is only host:port".into()));
        }
        let kind = match scheme.map(str::to_ascii_lowercase).as_deref() {
            Some("socks5" | "socks5h" | "socks") => Kind::Socks5,
            Some("http") => Kind::Http,
            Some("socks4" | "socks4a") => {
                return Err(Error::Invalid("SOCKS4 has no passwords and no IPv6: use socks5://".into()));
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
            url: format!("{}://{host}:{port}", kind.scheme()),
            guessed: scheme.is_none(),
        })
    }

    pub(crate) fn as_str(&self) -> &str {
        &self.url
    }
}

pub(crate) struct Proxy {
    pub(crate) address: Address,
    pub(crate) user: String,
    pub(crate) password: Zeroizing<String>,
}

impl Proxy {
    /// The proxy with its login, as reqwest takes it. SOCKS5 sends the login as it is (RFC 1929);
    /// an HTTP proxy's goes in a `Proxy-Authorization: Basic` header (RFC 7617), encoded here in
    /// constant time rather than by the HTTP stack.
    pub(crate) fn reqwest(&self) -> Result<reqwest::Proxy> {
        if self.user.is_empty() {
            return Ok(reqwest::Proxy::all(self.address.as_str())?);
        }
        let bad = || Error::Invalid("bad proxy credentials".into());
        if self.address.kind == Kind::Socks5 {
            let mut url = Url::parse(self.address.as_str()).map_err(|_| bad())?;
            url.set_username(&self.user).map_err(|()| bad())?;
            url.set_password(Some(&self.password)).map_err(|()| bad())?;
            return Ok(reqwest::Proxy::all(
                Zeroizing::new(String::from(url)).as_str(),
            )?);
        }
        let login = Zeroizing::new(format!("{}:{}", self.user, self.password.as_str()));
        let encoded = Zeroizing::new(Base64::encode_string(login.as_bytes()));
        let value = Zeroizing::new(format!("Basic {}", encoded.as_str()));
        let mut header = reqwest::header::HeaderValue::from_str(&value).map_err(|_| bad())?;
        header.set_sensitive(true);
        Ok(reqwest::Proxy::all(self.address.as_str())?.custom_http_auth(header))
    }
}

/// What the app shows under the address field: how it will be used, or why it can't be.
pub(crate) fn describe(raw: &str) -> Value {
    match Address::parse(raw) {
        Ok(a) => json!({"kind": a.kind.label(), "url": a.url, "guessed": a.guessed}),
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
                let a = Address::parse(&format!(" {scheme}://{host}:{port} ")).unwrap();
                assert_eq!(
                    (a.kind, a.as_str()),
                    (Kind::Socks5, format!("socks5h://{host}:{port}").as_str())
                );
            }
            let http = Address::parse(&format!("http://{host}:{port}/")).unwrap();
            assert_eq!(http.as_str(), format!("http://{host}:{port}"));
            for bad in ["socks4", "https", "ftp"] {
                assert!(
                    Address::parse(&format!("{bad}://{host}:{port}")).is_err(),
                    "{bad}"
                );
            }
            assert!(Address::parse(&format!("socks5://u:p@{host}:{port}")).is_err());
            assert!(Address::parse(&format!("socks5://{host}")).is_err());
        }
    }

    #[test]
    fn bare_addresses_take_their_kind_from_well_known_ports() {
        for (port, kind) in PORTS {
            let a = Address::parse(&format!("127.0.0.1:{port}")).unwrap();
            assert_eq!((a.kind, a.guessed), (kind, true));
        }
        let unknown = rand::rng().random_range(10_000..=u16::MAX);
        assert!(Address::parse(&format!("[::1]:{unknown}")).is_err());
        assert_eq!(
            Address::parse("[::1]:9050").unwrap().as_str(),
            "socks5h://[::1]:9050"
        );
    }
}
