//! Names through `DNSCrypt`, which also brings a server's HTTPS records (RFC 9460) and the ECH
//! configs in them (RFC 9848) authenticated, so TLS can hide which host it's for (RFC 9849).
//! What `DNSCrypt` can't answer (local names, a network that blocks it) falls back to the system
//! resolver, and that connection to GREASE instead of ECH.

use dnscrypt::RecordType;
use smolrequest::dns::{Addrs, Name, Resolve, Resolving, ResolvingHttps};
use std::net::SocketAddr;
use std::sync::LazyLock;
use std::time::Duration;

/// A network that drops `DNSCrypt` shouldn't stall every request for long.
const DNSCRYPT_TIMEOUT: Duration = Duration::from_secs(3);

/// Shared, as each request builds its own client: sessions and cached answers outlive it.
static DNSCRYPT: LazyLock<dnscrypt::Client> = LazyLock::new(dnscrypt::Client::default);

#[derive(Debug, Clone, Copy)]
pub(super) struct Dns;

impl Resolve for Dns {
    fn resolve(&self, name: Name) -> Resolving {
        Box::pin(async move {
            let host = name.as_str();
            let addrs: Addrs =
                match tokio::time::timeout(DNSCRYPT_TIMEOUT, DNSCRYPT.lookup(host)).await {
                    Ok(Ok(ips)) => Box::new(ips.into_iter().map(|ip| SocketAddr::new(ip, 0))),
                    _ => Box::new(tokio::net::lookup_host((host.to_owned(), 0)).await?),
                };
            Ok(addrs)
        })
    }

    /// A failure counts as no records: smolrequest then offers GREASE.
    fn resolve_https(&self, name: Name) -> ResolvingHttps {
        Box::pin(async move {
            let query = DNSCRYPT.query(name.as_str(), RecordType::HTTPS);
            let response = tokio::time::timeout(DNSCRYPT_TIMEOUT, query).await??;
            Ok(response
                .records()
                .filter(|r| r.rtype == RecordType::HTTPS)
                .map(|r| r.rdata.to_vec())
                .collect())
        })
    }
}
