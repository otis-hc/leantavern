//! Opening a connection to the target through a proxy: SOCKS5 `CONNECT` (RFC 1928) or an HTTP
//! `CONNECT` tunnel (RFC 9110 §9.3.6), both without a login.

use super::{Host, Url, read_head};
use crate::error::{Error, Result};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader};

const VERSION: u8 = 5;
const NO_AUTH: u8 = 0;
const NO_METHOD: u8 = 0xff;
const CONNECT: u8 = 1;
const IPV4: u8 = 1;
const DOMAIN: u8 = 3;
const IPV6: u8 = 4;

/// Asks a SOCKS5 proxy to connect to `target`. Names go to the proxy unresolved.
pub(super) async fn socks5<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut S,
    target: &Url,
) -> Result<()> {
    stream
        .write_all(&[VERSION, 1, NO_AUTH])
        .await
        .map_err(Error::Net)?;
    let mut chosen = [0; 2];
    stream.read_exact(&mut chosen).await.map_err(Error::Net)?;
    match chosen {
        [VERSION, NO_AUTH] => {}
        [VERSION, NO_METHOD] => return Err(refused("wants a login")),
        _ => return Err(refused("didn't answer as SOCKS5")),
    }

    let mut request = vec![VERSION, CONNECT, 0];
    match target.host() {
        Host::Domain(name) => {
            let name = name.strip_suffix('.').unwrap_or(name);
            let len =
                u8::try_from(name.len()).map_err(|_| refused("can't take a name this long"))?;
            request.extend([DOMAIN, len]);
            request.extend_from_slice(name.as_bytes());
        }
        Host::Ipv4(ip) => {
            request.push(IPV4);
            request.extend(ip.octets());
        }
        Host::Ipv6(ip) => {
            request.push(IPV6);
            request.extend(ip.octets());
        }
    }
    request.extend(target.port_or_default().to_be_bytes());
    stream.write_all(&request).await.map_err(Error::Net)?;

    let mut reply = [0; 4];
    stream.read_exact(&mut reply).await.map_err(Error::Net)?;
    let [VERSION, code, 0, kind] = reply else {
        return Err(refused("didn't answer as SOCKS5"));
    };
    if code != 0 {
        return Err(refused(match code {
            2 => "isn't allowed to connect there",
            3 => "can't reach the network",
            4 => "can't reach the host",
            5 => "had the connection refused",
            6 => "timed out",
            _ => "failed to connect",
        }));
    }
    let bound = match kind {
        IPV4 => 4,
        IPV6 => 16,
        DOMAIN => usize::from(stream.read_u8().await.map_err(Error::Net)?),
        _ => return Err(refused("didn't answer as SOCKS5")),
    };
    let mut skip = vec![0; bound.saturating_add(2)];
    stream.read_exact(&mut skip).await.map_err(Error::Net)?;
    Ok(())
}

/// Asks an HTTP proxy for a tunnel to `target`.
pub(super) async fn connect<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut S,
    target: &Url,
) -> Result<()> {
    let authority = format!("{}:{}", target.host(), target.port_or_default());
    let request = format!("CONNECT {authority} HTTP/1.1\r\nHost: {authority}\r\n\r\n");
    stream
        .write_all(request.as_bytes())
        .await
        .map_err(Error::Net)?;
    let mut reader = BufReader::new(stream);
    let head = read_head(&mut reader).await?;
    if !head.is_success() {
        return Err(Error::Http(format!(
            "The proxy refused to connect to the server ({} {}). Check the proxy's settings.",
            head.status, head.reason
        )));
    }
    // The proxy has nothing to say before TLS starts; anything here would be lost or injected.
    if !reader.buffer().is_empty() {
        return Err(refused("sent data before the tunnel opened"));
    }
    Ok(())
}

fn refused(why: &str) -> Error {
    Error::Http(format!(
        "The proxy {why}. Check the proxy address in API Connections."
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::RngExt;
    use std::net::Ipv6Addr;

    #[tokio::test]
    async fn socks5_sends_names_unresolved() {
        let mut rng = rand::rng();
        let name: String = (0..rng.random_range(1..40))
            .map(|_| rng.random_range('a'..='z'))
            .collect();
        let port: u16 = rng.random();
        let bound = Ipv6Addr::from(rng.random::<u128>());
        let target = Url::parse(&format!("https://{name}.onion:{port}/")).unwrap();
        let (mut client, mut proxy) = tokio::io::duplex(1024);

        let server = async {
            let mut buf = [0; 3];
            proxy.read_exact(&mut buf).await.unwrap();
            assert_eq!(buf, [VERSION, 1, NO_AUTH]);
            proxy.write_all(&[VERSION, NO_AUTH]).await.unwrap();
            let host = format!("{name}.onion");
            let mut request = vec![0; 7 + host.len()];
            proxy.read_exact(&mut request).await.unwrap();
            let mut expected = vec![
                VERSION,
                CONNECT,
                0,
                DOMAIN,
                u8::try_from(host.len()).unwrap(),
            ];
            expected.extend(host.bytes());
            expected.extend(port.to_be_bytes());
            assert_eq!(request, expected);
            let mut reply = vec![VERSION, 0, 0, IPV6];
            reply.extend(bound.octets());
            reply.extend([0, 0]);
            proxy.write_all(&reply).await.unwrap();
        };
        let (result, ()) = tokio::join!(socks5(&mut client, &target), server);
        result.unwrap();
    }
}
