//! URLs as the app takes them (RFC 3986): `scheme://host[:port][/path][?query][#fragment]`.
//! Hosts are IPv4, `[IPv6]` or ASCII names (punycode for IDNs); anything outside visible ASCII is
//! refused, so no URL part can smuggle line breaks into a request.

use crate::error::{Error, Result};
use std::fmt;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum Host {
    Domain(String),
    Ipv4(Ipv4Addr),
    Ipv6(Ipv6Addr),
}

impl Host {
    pub(crate) const fn ip(&self) -> Option<IpAddr> {
        match self {
            Self::Domain(_) => None,
            Self::Ipv4(ip) => Some(IpAddr::V4(*ip)),
            Self::Ipv6(ip) => Some(IpAddr::V6(*ip)),
        }
    }
}

impl fmt::Display for Host {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Domain(d) => f.write_str(d),
            Self::Ipv4(ip) => write!(f, "{ip}"),
            Self::Ipv6(ip) => write!(f, "[{ip}]"),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Url {
    scheme: String,
    host: Host,
    port: Option<u16>,
    path: String,
    query: Option<String>,
    has_login: bool,
}

impl Url {
    pub(crate) fn parse(raw: &str) -> Result<Self> {
        let bad = |why: &str| Error::Invalid(format!("The URL isn't valid: {why}."));
        if !raw.bytes().all(|b| b.is_ascii_graphic()) {
            return Err(bad(
                "only visible ASCII is allowed (punycode for international names)",
            ));
        }
        let (scheme, rest) = raw
            .split_once("://")
            .ok_or_else(|| bad("it needs to start with https://"))?;
        let scheme_ok = scheme.starts_with(|c: char| c.is_ascii_alphabetic())
            && scheme
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"+-.".contains(&b));
        if !scheme_ok {
            return Err(bad("bad scheme"));
        }
        let rest = rest.split_once('#').map_or(rest, |(before, _)| before);
        let (rest, query) = rest
            .split_once('?')
            .map_or((rest, None), |(r, q)| (r, Some(q.to_owned())));
        let (authority, path) = rest
            .find('/')
            .map_or((rest, ""), |slash| rest.split_at(slash));
        let (login, host_port) = authority
            .rsplit_once('@')
            .map_or((None, authority), |(l, h)| (Some(l), h));
        let (host, port) = split_port(host_port).ok_or_else(|| bad("bad port"))?;
        Ok(Self {
            scheme: scheme.to_ascii_lowercase(),
            host: parse_host(host).ok_or_else(|| bad("bad host"))?,
            port,
            path: path.to_owned(),
            query,
            has_login: login.is_some(),
        })
    }

    pub(crate) fn scheme(&self) -> &str {
        &self.scheme
    }

    pub(crate) const fn host(&self) -> &Host {
        &self.host
    }

    pub(crate) const fn port(&self) -> Option<u16> {
        self.port
    }

    pub(crate) fn port_or_default(&self) -> u16 {
        self.port
            .unwrap_or(if self.scheme == "https" { 443 } else { 80 })
    }

    pub(crate) fn path(&self) -> &str {
        &self.path
    }

    pub(crate) fn query(&self) -> Option<&str> {
        self.query.as_deref()
    }

    /// Whether a `user:password@` came before the host.
    pub(crate) const fn has_login(&self) -> bool {
        self.has_login
    }

    /// `base` + `/path`, keeping the base's own path (`/v1`) and dropping its query.
    pub(crate) fn join(&self, path: &str) -> Self {
        Self {
            path: format!("{}/{path}", self.path.trim_end_matches('/')),
            query: None,
            ..self.clone()
        }
    }

    /// `host[:port]`, as the `Host` header and `CONNECT` take it.
    pub(crate) fn authority(&self) -> String {
        self.port.map_or_else(
            || self.host.to_string(),
            |port| format!("{}:{port}", self.host),
        )
    }

    /// The path and query, as a request line takes them.
    pub(crate) fn target(&self) -> String {
        let path = if self.path.is_empty() {
            "/"
        } else {
            &self.path
        };
        self.query
            .as_ref()
            .map_or_else(|| path.to_owned(), |q| format!("{path}?{q}"))
    }
}

/// Never shows a login, which [`Url::parse`] notes but doesn't keep.
impl fmt::Display for Url {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}://{}{}", self.scheme, self.authority(), self.target())
    }
}

fn split_port(host_port: &str) -> Option<(&str, Option<u16>)> {
    let colon = match host_port.rfind(':') {
        Some(i) if !host_port.get(i..)?.contains(']') => i,
        _ => return Some((host_port, None)),
    };
    let (host, port) = host_port.split_at(colon);
    let port = port.get(1..)?;
    if port.is_empty() {
        return Some((host, None));
    }
    if !port.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    Some((host, Some(port.parse().ok()?)))
}

/// A name ending in a numeric label must be a plain dotted IPv4 address: resolvers read forms
/// like `127.1` or `0x7f.1` as addresses, and those mustn't pass for names.
fn parse_host(host: &str) -> Option<Host> {
    if let Some(v6) = host.strip_prefix('[') {
        return v6.strip_suffix(']')?.parse().ok().map(Host::Ipv6);
    }
    if let Ok(v4) = host.parse() {
        return Some(Host::Ipv4(v4));
    }
    let name = host.to_ascii_lowercase();
    let trimmed = name.strip_suffix('.').unwrap_or(&name);
    let labels_ok = !trimmed.is_empty()
        && trimmed.len() <= 253
        && trimmed.split('.').all(|label| {
            (1..=63).contains(&label.len())
                && label
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
        });
    let last = trimmed.rsplit('.').next().unwrap_or_default();
    let numeric = last.bytes().all(|b| b.is_ascii_digit()) || last.starts_with("0x");
    (labels_ok && !numeric).then_some(Host::Domain(name))
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;

    #[test]
    fn parses_what_requests_need_and_refuses_the_rest() {
        let mut rng = rand::rng();
        for _ in 0..100 {
            let (a, b): (u8, u8) = rng.random();
            let port: u16 = rng.random();
            let v6 = Ipv6Addr::from(rng.random::<u128>());
            let name: String = (0..rng.random_range(1..20))
                .map(|_| rng.random_range('a'..='z'))
                .collect();

            let url = Url::parse(&format!("HTTPS://10.{a}.{b}.1:{port}/v1?k=x#frag")).unwrap();
            assert_eq!(url.scheme(), "https");
            assert_eq!(url.host(), &Host::Ipv4(Ipv4Addr::new(10, a, b, 1)));
            assert_eq!(url.port(), Some(port));
            assert_eq!(url.target(), "/v1?k=x");
            assert_eq!(
                url.join("models").to_string(),
                format!("https://10.{a}.{b}.1:{port}/v1/models")
            );

            let url = Url::parse(&format!("http://[{v6}]/")).unwrap();
            assert_eq!(url.host(), &Host::Ipv6(v6));
            assert_eq!(url.port_or_default(), 80);
            assert_eq!(url.to_string(), format!("http://[{v6}]/"));

            let url = Url::parse(&format!("https://u:p@{}.example.", name.to_uppercase())).unwrap();
            assert!(url.has_login());
            assert_eq!(url.host(), &Host::Domain(format!("{name}.example.")));
            assert_eq!(url.to_string(), format!("https://{name}.example./"));
        }
        for bad in [
            "http://127.1",
            "http://0x7f.0.0.1",
            "http://a b.com",
            "http://exa\r\nmple.com",
            "http://bücher.de",
            "http://example.com:99999",
            "http://example.com:8x",
            "http://[::1",
            "http://",
            "example.com",
            "1http://example.com",
        ] {
            assert!(Url::parse(bad).is_err(), "{bad:?}");
        }
    }
}
