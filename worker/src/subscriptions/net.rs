//! The scripts' `fetch`: HTTP(S) to public addresses only. Each hop's host
//! is resolved here and checked, and the request goes to exactly the
//! addresses checked, so a script can't reach the cluster, the pod or the
//! owner's private and directly attached networks, even through a redirect
//! or a DNS answer that changes.

use super::runtime::{FetchRequest, FetchResponse};
use std::net::{IpAddr, SocketAddr};
use std::time::{Duration, Instant};

const MAX_REDIRECTS: usize = 5;
const MAX_BODY_BYTES: usize = 2 * 1024 * 1024;
const MAX_REQUEST_BODY_BYTES: usize = 256 * 1024;
const FETCH_TIMEOUT: Duration = Duration::from_secs(20);
const USER_AGENT: &str = "Prism-Subscriptions/1 (+https://prism.quickme.at)";

/// Whether `ip` is on the public internet.
pub fn public(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let o = v4.octets();
            !(v4.is_private()
                || v4.is_loopback()
                || v4.is_link_local()
                || v4.is_broadcast()
                || v4.is_documentation()
                || v4.is_unspecified()
                || v4.is_multicast()
                || o[0] == 0
                // Carrier-grade NAT, which NetBird uses (100.64.0.0/10).
                || (o[0] == 100 && (o[1] & 0xc0) == 64)
                // 192.0.0.0/24, benchmarking 198.18.0.0/15, reserved 240.0.0.0/4.
                || (o[0] == 192 && o[1] == 0 && o[2] == 0)
                || (o[0] == 198 && (o[1] & 0xfe) == 18)
                || o[0] >= 240)
        }
        IpAddr::V6(v6) => {
            if let Some(v4) = v6.to_ipv4_mapped() {
                return public(IpAddr::V4(v4));
            }
            let s = v6.segments();
            // IPv4-compatible ::a.b.c.d, 6to4 2002::/16 and Teredo 2001::/32
            // carry an IPv4 address that may be a private one.
            if (s[..6] == [0; 6] && (s[6] != 0 || s[7] > 1))
                || s[0] == 0x2002
                || (s[0] == 0x2001 && s[1] == 0)
            {
                return false;
            }
            !(v6.is_loopback()
                || v6.is_unspecified()
                || v6.is_multicast()
                // Unique local fc00::/7 and link-local fe80::/10.
                || (s[0] & 0xfe00) == 0xfc00
                || (s[0] & 0xffc0) == 0xfe80
                // Documentation 2001:db8::/32 and NAT64 64:ff9b::/96 (could map to anything).
                || (s[0] == 0x2001 && s[1] == 0x0db8)
                || (s[0] == 0x0064 && s[1] == 0xff9b))
        }
    }
}

/// Check even globally routable addresses on a local interface's network.
fn local_networks() -> Result<Vec<(IpAddr, IpAddr)>, String> {
    let mut networks = Vec::new();
    // SAFETY: this reads getifaddrs' live list, using sa_family to select the
    // concrete socket address types, and frees the list before returning.
    unsafe {
        let mut head = std::ptr::null_mut();
        if libc::getifaddrs(&mut head) != 0 {
            return Err("could not check local network addresses".into());
        }
        let mut current = head;
        while let Some(interface) = current.as_ref() {
            let address = interface.ifa_addr;
            let mask = interface.ifa_netmask;
            if !address.is_null()
                && !mask.is_null()
                && (*address).sa_family == (*mask).sa_family
                && interface.ifa_flags & libc::IFF_UP as libc::c_uint != 0
            {
                let ip = |address: *const libc::sockaddr| match i32::from((*address).sa_family) {
                    libc::AF_INET => {
                        let v4 = &*address.cast::<libc::sockaddr_in>();
                        Some(IpAddr::from(v4.sin_addr.s_addr.to_ne_bytes()))
                    }
                    libc::AF_INET6 => {
                        let v6 = &*address.cast::<libc::sockaddr_in6>();
                        Some(IpAddr::from(v6.sin6_addr.s6_addr))
                    }
                    _ => None,
                };
                if let (Some(address), Some(mask)) = (ip(address), ip(mask)) {
                    networks.push((address, mask));
                }
            }
            current = interface.ifa_next;
        }
        libc::freeifaddrs(head);
    }
    Ok(networks)
}

fn on_network(ip: IpAddr, address: IpAddr, mask: IpAddr) -> bool {
    match (ip.to_canonical(), address.to_canonical(), mask) {
        (IpAddr::V4(ip), IpAddr::V4(address), IpAddr::V4(mask)) => {
            (ip.to_bits() ^ address.to_bits()) & mask.to_bits() == 0
        }
        (IpAddr::V6(ip), IpAddr::V6(address), IpAddr::V6(mask)) => {
            (ip.to_bits() ^ address.to_bits()) & mask.to_bits() == 0
        }
        _ => false,
    }
}

/// The checked addresses of `url`'s host.
async fn resolve(url: &reqwest::Url) -> Result<Vec<SocketAddr>, String> {
    let host = url.host_str().ok_or("the URL has no host")?;
    let port = url.port_or_known_default().ok_or("the URL has no port")?;
    let host = host.trim_start_matches('[').trim_end_matches(']');
    let addrs: Vec<SocketAddr> = if let Ok(ip) = host.parse::<IpAddr>() {
        vec![SocketAddr::new(ip, port)]
    } else {
        tokio::net::lookup_host((host, port))
            .await
            .map_err(|e| format!("{host} does not resolve: {e}"))?
            .collect()
    };
    if addrs.is_empty() {
        return Err(format!("{host} does not resolve"));
    }
    let local = local_networks()?;
    if let Some(private) = addrs.iter().find(|a| {
        !public(a.ip())
            || local
                .iter()
                .any(|&(address, mask)| on_network(a.ip(), address, mask))
    }) {
        return Err(format!(
            "{host} is a private address ({}); scripts may only reach the public internet",
            private.ip()
        ));
    }
    Ok(addrs)
}

/// Runs `req`, following redirects (each hop checked), until `deadline`.
pub async fn fetch(req: FetchRequest, deadline: Instant) -> Result<FetchResponse, String> {
    let mut url = reqwest::Url::parse(req.url.trim())
        .map_err(|e| format!("{:?} is not a URL: {e}", req.url))?;
    let mut method = match req.method.as_str() {
        "" => reqwest::Method::GET,
        m => reqwest::Method::from_bytes(m.as_bytes())
            .map_err(|_| format!("{m:?} is not an HTTP method"))?,
    };
    let mut body = req.body;
    if body
        .as_ref()
        .is_some_and(|b| b.len() > MAX_REQUEST_BODY_BYTES)
    {
        return Err(format!(
            "the request body is over {MAX_REQUEST_BODY_BYTES} bytes"
        ));
    }
    let origin = url.origin();
    for _ in 0..=MAX_REDIRECTS {
        if !matches!(url.scheme(), "http" | "https") {
            return Err(format!("only http and https URLs, not {}", url.scheme()));
        }
        let left = deadline.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return Err("the run's time is up".into());
        }
        let addrs = resolve(&url).await?;
        let host = url.host_str().unwrap_or_default().to_string();
        let http = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .resolve_to_addrs(&host, &addrs)
            .no_proxy()
            .user_agent(USER_AGENT)
            .timeout(FETCH_TIMEOUT.min(left))
            .build()
            .map_err(|e| e.to_string())?;
        let mut request = http.request(method.clone(), url.clone());
        // The script's headers (an Authorization, say) go only to the
        // origin it named, not to where that redirects.
        let headers = if url.origin() == origin {
            req.headers.iter().collect()
        } else {
            Vec::new()
        };
        for (k, v) in headers {
            if k.eq_ignore_ascii_case("host") {
                continue;
            }
            request = request.header(k, v);
        }
        if let Some(b) = &body {
            request = request.body(b.clone());
        }
        let mut resp = request.send().await.map_err(|e| describe(&e))?;
        let status = resp.status();
        if status.is_redirection()
            && let Some(location) = resp.headers().get(reqwest::header::LOCATION)
        {
            let location = location
                .to_str()
                .map_err(|_| "a redirect without a readable Location")?;
            url = url
                .join(location)
                .map_err(|e| format!("a redirect to {location:?}: {e}"))?;
            if matches!(status.as_u16(), 301..=303) {
                method = reqwest::Method::GET;
                body = None;
            }
            continue;
        }
        let headers = resp
            .headers()
            .iter()
            .filter_map(|(k, v)| Some((k.as_str().to_string(), v.to_str().ok()?.to_string())))
            .collect();
        let mut bytes = Vec::new();
        while let Some(chunk) = resp.chunk().await.map_err(|e| describe(&e))? {
            if bytes.len() + chunk.len() > MAX_BODY_BYTES {
                return Err(format!(
                    "the response is over {} MB",
                    MAX_BODY_BYTES / 1024 / 1024
                ));
            }
            bytes.extend_from_slice(&chunk);
        }
        return Ok(FetchResponse {
            status: status.as_u16(),
            url: url.to_string(),
            headers,
            text: String::from_utf8_lossy(&bytes).into_owned(),
        });
    }
    Err(format!("more than {MAX_REDIRECTS} redirects"))
}

fn describe(e: &reqwest::Error) -> String {
    if e.is_timeout() {
        "timed out".into()
    } else if e.is_connect() {
        format!("could not connect: {e}")
    } else {
        e.to_string()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_public_addresses() {
        for private in [
            "10.0.0.1",
            "172.16.4.2",
            "192.168.1.1",
            "127.0.0.1",
            "169.254.169.254",
            "100.92.1.2",
            "0.0.0.0",
            "::1",
            "fd00::1",
            "fe80::1",
            "::ffff:10.0.0.1",
            "64:ff9b::a00:1",
        ] {
            assert!(!public(private.parse().unwrap()), "{private}");
        }
        for open in ["140.82.112.3", "1.1.1.1", "2606:4700::1111", "100.128.0.1"] {
            assert!(public(open.parse().unwrap()), "{open}");
        }
    }

    #[tokio::test]
    async fn private_hosts_and_other_schemes_are_refused() {
        let deadline = Instant::now() + Duration::from_secs(5);
        let go = |url: &str| {
            fetch(
                FetchRequest {
                    url: url.into(),
                    ..Default::default()
                },
                deadline,
            )
        };
        assert!(
            go("http://127.0.0.1:7411/v1/health")
                .await
                .unwrap_err()
                .contains("private")
        );
        assert!(
            go("http://localhost/")
                .await
                .unwrap_err()
                .contains("private")
        );
        assert!(go("http://[::1]/").await.unwrap_err().contains("private"));
        assert!(
            go("file:///etc/passwd")
                .await
                .unwrap_err()
                .contains("only http")
        );
    }
}
