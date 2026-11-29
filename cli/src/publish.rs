//! `prism publish`: publishes a local service at `https://<name>.quickme.at/`
//! and `https://quickme.at/<code>` for as long as this process runs
//! (docs/worker.md, "Publications").
//!
//! It forwards a port on this machine's NetBird address to the service,
//! asks the workers for the publication, waits until the edge reaches it
//! through the public name, and renews the lease every 30 seconds. Ctrl-C,
//! SIGTERM or SIGHUP end the publication; so does the owner in a Prism app,
//! which ends this process. Killed outright, the lease lapses within two
//! minutes, and the forwarder is gone with the process at once.

use crate::client::{Client, text};
use serde_json::{Value, json};
use std::io::{Read, Write};
use std::net::{IpAddr, Ipv4Addr, Shutdown, SocketAddr, TcpListener, TcpStream, ToSocketAddrs};
use std::sync::atomic::{AtomicI32, Ordering};
use std::time::{Duration, Instant};

/// The ports the workers accept (their `publish.port_min..=port_max`), which
/// fleet opens on the NetBird interface.
const PORTS: std::ops::RangeInclusive<u16> = 47000..=47099;
const RENEW_EVERY: Duration = Duration::from_secs(30);
/// How long to wait for the edge to reach the forwarder.
const VERIFY_FOR: Duration = Duration::from_secs(90);
/// The path the forwarder answers itself, never forwarded.
const PROBE_PREFIX: &str = "/.well-known/prism-publish/";

pub const USAGE: &str = "usage: prism publish [--name NAME] [--title TEXT] [--for DURATION] [--keep-host] [--json] [HOST:]PORT";

static SIGNALLED: AtomicI32 = AtomicI32::new(0);

extern "C" fn note(signal: libc::c_int) {
    SIGNALLED.store(signal, Ordering::SeqCst);
}

fn catch_signals() {
    for signal in [libc::SIGINT, libc::SIGTERM, libc::SIGHUP] {
        // SAFETY: a zeroed sigaction with a handler is a valid argument.
        unsafe {
            let mut action: libc::sigaction = std::mem::zeroed();
            action.sa_sigaction = note as *const () as libc::sighandler_t;
            action.sa_flags = libc::SA_RESTART;
            libc::sigemptyset(&mut action.sa_mask);
            libc::sigaction(signal, &action, std::ptr::null_mut());
        }
    }
    // A visitor who hangs up mid-write must not end the process.
    // SAFETY: ignoring SIGPIPE is always valid.
    unsafe {
        libc::signal(libc::SIGPIPE, libc::SIG_IGN);
    }
}

#[derive(Debug, Default, PartialEq)]
pub struct Options {
    pub name: String,
    pub title: String,
    pub for_seconds: i64,
    pub keep_host: bool,
    pub json: bool,
    pub target: String,
}

/// `90`, `90s`, `45m`, `8h`, `2d`.
pub fn parse_duration(s: &str) -> Option<i64> {
    let s = s.trim();
    let (digits, unit) = match s.find(|c: char| !c.is_ascii_digit()) {
        Some(i) => s.split_at(i),
        None => (s, "s"),
    };
    let n: i64 = digits.parse().ok()?;
    let mult = match unit {
        "s" => 1,
        "m" => 60,
        "h" => 3600,
        "d" => 86400,
        _ => return None,
    };
    Some(n * mult).filter(|v| *v > 0)
}

pub fn parse_args(args: &[String]) -> Result<Options, String> {
    let mut o = Options::default();
    let mut i = 0;
    while i < args.len() {
        let a = args[i].as_str();
        let flag = a.trim_start_matches('-');
        let (flag, inline) = match flag.split_once('=') {
            Some((f, v)) => (f, Some(v.to_string())),
            None => (flag, None),
        };
        let mut value = || -> Result<String, String> {
            if let Some(v) = inline.clone() {
                return Ok(v);
            }
            i += 1;
            args.get(i)
                .cloned()
                .ok_or_else(|| format!("--{flag} needs a value"))
        };
        match (a.starts_with('-'), flag) {
            (true, "name") => o.name = value()?,
            (true, "title") => o.title = value()?,
            (true, "for") => {
                let v = value()?;
                o.for_seconds = parse_duration(&v)
                    .ok_or_else(|| format!("--for {v}: say 90s, 45m, 8h or 2d"))?;
            }
            (true, "keep-host") => o.keep_host = true,
            (true, "json") => o.json = true,
            (true, _) => return Err(format!("unknown flag {a}")),
            (false, _) if o.target.is_empty() => o.target = a.to_string(),
            (false, _) => return Err(format!("one service at a time: {a}")),
        }
        i += 1;
    }
    if o.target.is_empty() {
        return Err(USAGE.into());
    }
    Ok(o)
}

/// `3000` is this machine's port 3000; `host:port` and `[v6]:port` as given.
pub fn target_addr(target: &str) -> Result<(String, SocketAddr), String> {
    let spec = if target.bytes().all(|b| b.is_ascii_digit()) {
        format!("localhost:{target}")
    } else {
        target
            .trim_start_matches("http://")
            .trim_end_matches('/')
            .to_string()
    };
    let addrs: Vec<SocketAddr> = spec
        .to_socket_addrs()
        .map_err(|err| format!("{spec}: {err}"))?
        .collect();
    // localhost: whichever of IPv4 and IPv6 the service listens on.
    for a in &addrs {
        if TcpStream::connect_timeout(a, Duration::from_secs(2)).is_ok() {
            return Ok((spec, *a));
        }
    }
    Err(format!(
        "nothing answers at {spec}: start the service first"
    ))
}

/// A DNS label from `raw` (the working directory's name by default).
pub fn sanitize_name(raw: &str) -> String {
    let mut out = String::new();
    for c in raw.to_lowercase().chars() {
        if c.is_ascii_lowercase() || c.is_ascii_digit() {
            out.push(c);
        } else if !out.is_empty() && !out.ends_with('-') {
            out.push('-');
        }
    }
    let out: String = out.trim_matches('-').chars().take(40).collect();
    let out = out.trim_end_matches('-').to_string();
    if out.is_empty() { "demo".into() } else { out }
}

/// This machine's NetBird IPv4 address (100.64.0.0/10), or
/// `PRISM_PUBLISH_ADDRESS`.
fn netbird_address() -> Option<Ipv4Addr> {
    if let Some(a) = std::env::var("PRISM_PUBLISH_ADDRESS")
        .ok()
        .and_then(|a| a.parse().ok())
    {
        return Some(a);
    }
    let mut found = None;
    // SAFETY: getifaddrs' list is read and freed here only.
    unsafe {
        let mut head: *mut libc::ifaddrs = std::ptr::null_mut();
        if libc::getifaddrs(&mut head) != 0 {
            return None;
        }
        let mut cur = head;
        while !cur.is_null() {
            let ifa = &*cur;
            if !ifa.ifa_addr.is_null() && i32::from((*ifa.ifa_addr).sa_family) == libc::AF_INET {
                let sin = &*(ifa.ifa_addr as *const libc::sockaddr_in);
                let ip = Ipv4Addr::from(u32::from_be(sin.sin_addr.s_addr));
                if ip.octets()[0] == 100 && ip.octets()[1] & 0xc0 == 0x40 {
                    found = Some(ip);
                    break;
                }
            }
            cur = ifa.ifa_next;
        }
        libc::freeifaddrs(head);
    }
    found
}

fn bind(address: Ipv4Addr) -> Result<TcpListener, String> {
    for port in PORTS {
        if let Ok(l) = TcpListener::bind((address, port)) {
            return Ok(l);
        }
    }
    Err(format!(
        "no free port in {}-{} on {address}",
        PORTS.start(),
        PORTS.end()
    ))
}

fn pipe(mut from: TcpStream, mut to: TcpStream) {
    let _ = std::io::copy(&mut from, &mut to);
    let _ = to.shutdown(Shutdown::Write);
}

/// One visitor's connection: answers the probe itself, forwards the rest.
fn serve(mut visitor: TcpStream, target: SocketAddr, nonce: &str) {
    let _ = visitor.set_read_timeout(Some(Duration::from_secs(10)));
    let mut head = Vec::new();
    let mut buf = [0u8; 4096];
    // Enough of the first request to see its request line.
    while !head.windows(2).any(|w| w == b"\r\n") && head.len() < 8192 {
        match visitor.read(&mut buf) {
            Ok(0) | Err(_) => break,
            Ok(n) => head.extend_from_slice(&buf[..n]),
        }
    }
    let _ = visitor.set_read_timeout(None);
    let probe = format!("GET {PROBE_PREFIX}{nonce} ");
    if head.starts_with(probe.as_bytes()) {
        let _ = write!(
            visitor,
            "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{nonce}",
            nonce.len()
        );
        return;
    }
    let Ok(mut upstream) = TcpStream::connect_timeout(&target, Duration::from_secs(5)) else {
        let body = "The published service is not answering.\n";
        let _ = write!(
            visitor,
            "HTTP/1.1 502 Bad Gateway\r\nContent-Type: text/plain\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        return;
    };
    if upstream.write_all(&head).is_err() {
        return;
    }
    let (Ok(v2), Ok(u2)) = (visitor.try_clone(), upstream.try_clone()) else {
        return;
    };
    std::thread::spawn(move || pipe(v2, upstream));
    pipe(u2, visitor);
}

fn forward(listener: TcpListener, target: SocketAddr, nonce: String) {
    std::thread::spawn(move || {
        for conn in listener.incoming().flatten() {
            let nonce = nonce.clone();
            std::thread::spawn(move || serve(conn, target, &nonce));
        }
    });
}

fn nonce() -> String {
    let mut raw = [0u8; 16];
    if let Ok(mut f) = std::fs::File::open("/dev/urandom") {
        let _ = f.read_exact(&mut raw);
    }
    hex::encode(raw)
}

/// Waits until the public URL reaches this forwarder. `Err` says what
/// answered instead.
fn verify(url: &str, nonce: &str) -> Result<(), String> {
    let http = reqwest::blocking::Client::builder()
        .timeout(Duration::from_secs(10))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|e| e.to_string())?;
    let probe = format!("{}{}{nonce}", url.trim_end_matches('/'), PROBE_PREFIX);
    let started = Instant::now();
    let mut last = String::from("no answer");
    while started.elapsed() < VERIFY_FOR {
        if SIGNALLED.load(Ordering::SeqCst) != 0 {
            return Err("interrupted".into());
        }
        match http.get(&probe).send() {
            Ok(resp) => {
                let status = resp.status().as_u16();
                let body = resp.text().unwrap_or_default();
                if status == 200 && body.trim() == nonce {
                    return Ok(());
                }
                last = format!("HTTP {status}");
            }
            Err(err) => last = err.to_string(),
        }
        std::thread::sleep(Duration::from_secs(2));
    }
    Err(last)
}

/// Whether the short link redirects to the URL.
fn short_link_works(short: &str, url: &str) -> bool {
    let Ok(http) = reqwest::blocking::Client::builder()
        .timeout(Duration::from_secs(10))
        .redirect(reqwest::redirect::Policy::none())
        .build()
    else {
        return false;
    };
    for _ in 0..10 {
        if let Ok(resp) = http.get(short).send()
            && resp.status().is_redirection()
            && resp.headers().get("location").and_then(|l| l.to_str().ok()) == Some(url)
        {
            return true;
        }
        std::thread::sleep(Duration::from_secs(2));
    }
    false
}

fn ended_why(p: &Value) -> &'static str {
    match text(p, "endReason").as_str() {
        "stopped" => "the owner stopped it in Prism",
        "expired" => "its lease lapsed (this process could not renew it)",
        "deadline" => "its time ran out",
        "closed" => "it was closed",
        _ => "it ended",
    }
}

pub fn run(args: &[String], client: Client) -> i32 {
    let o = match parse_args(args) {
        Ok(o) => o,
        Err(err) => {
            eprintln!("prism: {err}");
            return 2;
        }
    };
    let (target, target_addr) = match target_addr(&o.target) {
        Ok(t) => t,
        Err(err) => return crate::fail(err),
    };
    let Some(address) = netbird_address() else {
        return crate::fail("this machine has no NetBird address (100.64.0.0/10)");
    };
    let listener = match bind(address) {
        Ok(l) => l,
        Err(err) => return crate::fail(err),
    };
    let port = listener.local_addr().map(|a| a.port()).unwrap_or(0);
    let base = if o.name.is_empty() {
        sanitize_name(
            &std::env::current_dir()
                .ok()
                .and_then(|d| d.file_name().map(|n| n.to_string_lossy().into_owned()))
                .unwrap_or_default(),
        )
    } else {
        sanitize_name(&o.name)
    };
    catch_signals();
    let nonce = nonce();
    forward(listener, target_addr, nonce.clone());

    // The name, or the next free one (`demo-2`, ...) unless it was asked for.
    let mut publication = Value::Null;
    for n in 1..=9 {
        let name = if n == 1 {
            base.clone()
        } else {
            format!("{base}-{n}")
        };
        let body = json!({
            "name": name, "port": port, "address": IpAddr::V4(address).to_string(),
            "target": target, "title": o.title, "keepHost": o.keep_host,
            "forSeconds": o.for_seconds,
        });
        match client.json("POST", "/v1/publications", Some(&body)) {
            Ok(p) => {
                publication = p;
                break;
            }
            Err(err) if err.contains("(409)") && o.name.is_empty() => continue,
            Err(err) => return crate::fail(err),
        }
    }
    if publication.is_null() {
        return crate::fail(format!("{base} and its variants are all taken"));
    }
    let id = text(&publication, "publicationId");
    let url = text(&publication, "url");
    let short = text(&publication, "shortUrl");
    let path = format!("/v1/publications/{id}");
    let close = |client: &Client| {
        let _ = client.send("DELETE", &path, None);
    };
    eprintln!(
        "prism: publishing {target} as {url} (forwarding {address}:{port}); waiting for the edge…"
    );
    if let Err(err) = verify(&url, &nonce) {
        close(&client);
        if SIGNALLED.load(Ordering::SeqCst) != 0 {
            return 130;
        }
        return crate::fail(format!(
            "{url} did not reach this machine within {}s ({err}): the name may belong to a cluster service, or the edge can't reach {address}:{port}",
            VERIFY_FOR.as_secs()
        ));
    }
    match client.json("PUT", &path, Some(&json!({"verified": true}))) {
        Ok(p) => publication = p,
        Err(err) => eprintln!("prism: renewing failed, retrying: {err}"),
    }
    let short_ok = short_link_works(&short, &url);
    if o.json {
        println!("{publication}");
    } else {
        println!("Published {target}");
        println!("  {url}");
        if short_ok {
            println!("  {short}");
        } else {
            println!("  {short} (the short link does not redirect yet)");
        }
        println!("until this process stops (Ctrl-C ends it).");
    }
    let _ = std::io::stdout().flush();

    let mut next = Instant::now() + RENEW_EVERY;
    loop {
        if SIGNALLED.load(Ordering::SeqCst) != 0 {
            close(&client);
            eprintln!("prism: {url} is no longer published.");
            return 0;
        }
        if Instant::now() >= next {
            next = Instant::now() + RENEW_EVERY;
            match client.json("PUT", &path, Some(&json!({}))) {
                Ok(p) if text(&p, "state") == "ended" => {
                    eprintln!("prism: {url} is no longer published: {}.", ended_why(&p));
                    return 3;
                }
                Ok(_) => {}
                Err(err) => eprintln!("prism: renewing {url} failed, retrying: {err}"),
            }
        }
        std::thread::sleep(Duration::from_millis(250));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(a: &[&str]) -> Vec<String> {
        a.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn flags_and_target() {
        let o = parse_args(&args(&[
            "--name",
            "Demo",
            "--for=8h",
            "--keep-host",
            "3000",
        ]))
        .unwrap();
        assert_eq!(
            o,
            Options {
                name: "Demo".into(),
                for_seconds: 8 * 3600,
                keep_host: true,
                target: "3000".into(),
                ..Options::default()
            }
        );
        assert!(parse_args(&args(&[])).is_err());
        assert!(parse_args(&args(&["--nope", "3000"])).is_err());
        assert!(parse_args(&args(&["--for", "soon", "3000"])).is_err());
        assert!(parse_args(&args(&["3000", "4000"])).is_err());
    }

    #[test]
    fn durations() {
        assert_eq!(parse_duration("90"), Some(90));
        assert_eq!(parse_duration("45m"), Some(2700));
        assert_eq!(parse_duration("2d"), Some(172_800));
        assert_eq!(parse_duration("0"), None);
        assert_eq!(parse_duration("1w"), None);
    }

    #[test]
    fn names() {
        assert_eq!(sanitize_name("My Cool_App!"), "my-cool-app");
        assert_eq!(sanitize_name("--"), "demo");
        assert_eq!(sanitize_name(&"x".repeat(50)).len(), 40);
    }

    #[test]
    fn the_forwarder_answers_the_probe_and_forwards_the_rest() {
        let backend = TcpListener::bind("127.0.0.1:0").unwrap();
        let backend_addr = backend.local_addr().unwrap();
        std::thread::spawn(move || {
            for mut c in backend.incoming().flatten() {
                let mut buf = [0u8; 1024];
                let n = c.read(&mut buf).unwrap_or(0);
                let echo = String::from_utf8_lossy(&buf[..n])
                    .lines()
                    .next()
                    .unwrap_or("")
                    .to_string();
                let _ = write!(
                    c,
                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{echo}",
                    echo.len()
                );
            }
        });
        let front = TcpListener::bind("127.0.0.1:0").unwrap();
        let front_addr = front.local_addr().unwrap();
        forward(front, backend_addr, "abc".into());
        let get = |path: &str| {
            let mut c = TcpStream::connect(front_addr).unwrap();
            write!(
                c,
                "GET {path} HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
            )
            .unwrap();
            let mut out = String::new();
            c.read_to_string(&mut out).unwrap();
            out.rsplit("\r\n\r\n").next().unwrap().to_string()
        };
        assert_eq!(get("/.well-known/prism-publish/abc"), "abc");
        assert_eq!(get("/hello"), "GET /hello HTTP/1.1");
        assert_eq!(
            get("/.well-known/prism-publish/other"),
            "GET /.well-known/prism-publish/other HTTP/1.1"
        );
    }
}
