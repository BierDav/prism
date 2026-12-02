//! `prism publish`: publishes a local service at `https://<name>.quickme.at/`
//! and `https://quickme.at/<code>` for as long as this process runs
//! (docs/worker.md, "Publications").
//!
//! It forwards a port on this machine's NetBird address to the service,
//! asks the workers for the publication, waits until the edge reaches it
//! through the public name, and renews the lease every 30 seconds. It never
//! gives up on its own: without the network, NetBird, the workers or the
//! service it keeps trying, and a publication whose lease lapsed meanwhile
//! comes back with its name and short code. Ctrl-C, SIGTERM or SIGHUP end
//! it; so does Stop in a Prism app, `--for`, or a refusal that trying again
//! can't change. `--authenticated` lets only the owner through, signed in
//! with QuickMe; the process checks an anonymous visitor is sent to the
//! sign-in, and ends the publication if one ever gets through. Killed
//! outright, the lease lapses within two minutes, and the forwarder is gone
//! with the process at once.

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
/// The path the forwarder answers itself, never forwarded.
const PROBE_PREFIX: &str = "/.well-known/prism-publish/";
/// The forwarder's own answer when the service doesn't take a connection.
const UNANSWERED: &str = "The published service is not answering.\n";

pub const USAGE: &str = "usage: prism publish [--name NAME] [--title TEXT] [--for DURATION] [--keep-host] [--authenticated] [--json] [HOST:]PORT";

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
    pub authenticated: bool,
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
            (true, "authenticated") => o.authenticated = true,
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

/// Prism's own ports on a dev host: Rocky (7411) and the host API (7412).
pub const PRISM_PORTS: [u16; 2] = [7411, 7412];

/// Refuses to publish Prism itself: its host API answers admin requests
/// to loopback connections, and the forwarder connects over loopback, so
/// publishing it would hand its admin routes to the internet. `ports` are
/// the ports of the local API URLs the client uses, beside [`PRISM_PORTS`].
pub fn refuse_prism_target(target: &str, ports: &[u16]) -> Result<(), String> {
    let spec = target.trim_start_matches("http://").trim_end_matches('/');
    let port = if spec.bytes().all(|b| b.is_ascii_digit()) {
        spec.parse::<u16>().ok()
    } else {
        spec.rsplit_once(':')
            .and_then(|(_, p)| p.parse::<u16>().ok())
    };
    match port {
        Some(port) if PRISM_PORTS.contains(&port) || ports.contains(&port) => Err(format!(
            "{target} is Prism's own API (port {port}); prism publish never publishes it"
        )),
        _ => Ok(()),
    }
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
    // Anything under the probe's path is answered here and never forwarded:
    // a signed-in-only publication routes that path without the sign-in.
    let line = head.split(|b| *b == b'\r').next().unwrap_or_default();
    let path = line.split(|b| *b == b' ').nth(1).unwrap_or_default();
    if path.starts_with(PROBE_PREFIX.as_bytes()) {
        let ok = path == format!("{PROBE_PREFIX}{nonce}").as_bytes();
        let (status, body) = if ok {
            ("200 OK", nonce)
        } else {
            ("404 Not Found", "")
        };
        let _ = write!(
            visitor,
            "HTTP/1.1 {status}\r\nContent-Type: text/plain\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
        return;
    }
    let Ok(mut upstream) = TcpStream::connect_timeout(&target, Duration::from_secs(5)) else {
        let body = UNANSWERED;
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

/// One try at the probe through the public URL: whether the edge reaches
/// this forwarder, or what answered instead.
fn probe(http: &reqwest::blocking::Client, url: &str, nonce: &str) -> Result<(), String> {
    let probe = format!("{}{}{nonce}", url.trim_end_matches('/'), PROBE_PREFIX);
    match http.get(&probe).send() {
        Ok(resp) => {
            let status = resp.status().as_u16();
            let body = resp.text().unwrap_or_default();
            if status == 200 && body.trim() == nonce {
                Ok(())
            } else {
                Err(format!("HTTP {status}"))
            }
        }
        Err(err) => Err(err.to_string()),
    }
}

/// What an anonymous visitor of a signed-in-only publication gets.
#[derive(Debug, PartialEq)]
pub enum Gate {
    /// Sent to QuickMe's sign-in, or refused.
    Closed,
    /// Reached the service (or this forwarder) without signing in.
    Open(String),
    /// Nothing to tell from (no answer, the route not loaded yet).
    Unknown(String),
}

/// Judges an anonymous answer: a redirect to `sign_in` or 401/403 is the
/// gate; a success, another redirect or the forwarder's own 502 came through.
pub fn judge_gate(status: u16, location: Option<&str>, body: &str, sign_in: &str) -> Gate {
    match status {
        301 | 302 | 303 | 307 | 308 if location.is_some_and(|l| l.starts_with(sign_in)) => {
            Gate::Closed
        }
        401 | 403 => Gate::Closed,
        200..=399 => Gate::Open(format!("HTTP {status}")),
        502 if body.starts_with(UNANSWERED) => Gate::Open("the forwarder answered".into()),
        _ => Gate::Unknown(format!("HTTP {status}")),
    }
}

fn gate(http: &reqwest::blocking::Client, url: &str, sign_in: &str) -> Gate {
    match http.get(url).header("Accept", "text/html").send() {
        Ok(resp) => {
            let status = resp.status().as_u16();
            let location = resp
                .headers()
                .get("location")
                .and_then(|l| l.to_str().ok())
                .map(str::to_owned);
            let body = resp.text().unwrap_or_default();
            judge_gate(status, location.as_deref(), &body, sign_in)
        }
        Err(err) => Gate::Unknown(err.to_string()),
    }
}

/// Whether the short link redirects to the URL.
fn short_link_works(http: &reqwest::blocking::Client, short: &str, url: &str) -> bool {
    http.get(short).send().is_ok_and(|resp| {
        resp.status().is_redirection()
            && resp.headers().get("location").and_then(|l| l.to_str().ok()) == Some(url)
    })
}

fn ended_why(p: &Value) -> &'static str {
    match text(p, "endReason").as_str() {
        "stopped" => "the owner stopped it in Prism",
        "expired" => "its lease lapsed while this process could not renew it",
        "deadline" => "its time ran out",
        "closed" => "it was closed",
        _ => "it ended",
    }
}

/// How the workers answered a request.
#[derive(Debug, PartialEq)]
pub enum Answer {
    /// A refusal that trying again won't change (not allowed, bad input).
    Refused(String),
    /// The name is taken (409).
    Taken(String),
    /// Unknown to the workers (404): forgotten, or another machine's.
    Gone,
    /// No answer, or a server error: try again.
    Offline(String),
}

pub fn classify(err: &str) -> Answer {
    if err.contains("(409)") {
        Answer::Taken(err.to_owned())
    } else if err.contains("(404)") {
        Answer::Gone
    } else if ["(400)", "(401)", "(403)", "(413)"]
        .iter()
        .any(|c| err.contains(c))
    {
        Answer::Refused(err.to_owned())
    } else {
        Answer::Offline(err.to_owned())
    }
}

/// Classifies a `POST /v1/publications` failure using its delivery outcome:
/// creation is retried only after a pre-send connection failure or 429
/// (`Delivery::NotSent`), never after a 5xx or post-send error where the
/// publication may already have been created.
fn classify_create(err: &crate::client::RequestError) -> Answer {
    match err.delivery {
        crate::client::Delivery::Uncertain => Answer::Refused(err.message.clone()),
        crate::client::Delivery::NotSent | crate::client::Delivery::Refused => {
            classify(&err.message)
        }
    }
}

/// Sleeps `d` in short steps; false when a signal came.
fn pause(d: Duration) -> bool {
    let until = Instant::now() + d;
    while Instant::now() < until {
        if SIGNALLED.load(Ordering::SeqCst) != 0 {
            return false;
        }
        std::thread::sleep(Duration::from_millis(250).min(until - Instant::now()));
    }
    SIGNALLED.load(Ordering::SeqCst) == 0
}

/// Says something once per change, so an outage of hours prints one line.
#[derive(Default)]
struct Note(String);

impl Note {
    fn say(&mut self, text: impl Into<String>) {
        let text = text.into();
        if text != self.0 {
            eprintln!("prism: {text}");
            self.0 = text;
        }
    }
}

/// The next wait after `n` failures in a row: 2, 5, 10, then 30 seconds.
fn backoff(n: u32) -> Duration {
    Duration::from_secs(match n {
        0 | 1 => 2,
        2 => 5,
        3 => 10,
        _ => 30,
    })
}

/// The live publication this process holds.
struct Held {
    publication: Value,
    id: String,
    url: String,
    short: String,
    sign_in: String,
    verified: bool,
    next_renewal: Instant,
    next_check: Instant,
}

pub fn run(args: &[String], mut client: Client) -> i32 {
    let o = match parse_args(args) {
        Ok(o) => o,
        Err(err) => {
            eprintln!("prism: {err}");
            return 2;
        }
    };
    if let Err(err) = refuse_prism_target(&o.target, &client.local_ports()) {
        eprintln!("prism: {err}");
        return 2;
    }
    catch_signals();
    // This loop does its own retrying, for as long as the process runs.
    client.retry = Vec::new();
    client.timeout = Duration::from_secs(15);
    let http = match reqwest::blocking::Client::builder()
        .timeout(Duration::from_secs(10))
        .redirect(reqwest::redirect::Policy::none())
        .build()
    {
        Ok(h) => h,
        Err(err) => return crate::fail(err),
    };
    let mut note = Note::default();

    // The service, this machine's NetBird address and a port: waited for,
    // since any of them may come a little later.
    let (target, target_addr) = loop {
        match target_addr(&o.target) {
            Ok(t) => break t,
            Err(err) => note.say(format!("{err}; waiting for it")),
        }
        if !pause(Duration::from_secs(5)) {
            return 130;
        }
    };
    let address = loop {
        if let Some(a) = netbird_address() {
            break a;
        }
        note.say("this machine has no NetBird address (100.64.0.0/10) yet; waiting for NetBird");
        if !pause(Duration::from_secs(5)) {
            return 130;
        }
    };
    let listener = loop {
        match bind(address) {
            Ok(l) => break l,
            Err(err) => note.say(format!("{err}; waiting for one")),
        }
        if !pause(Duration::from_secs(10)) {
            return 130;
        }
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
    let nonce = nonce();
    forward(listener, target_addr, nonce.clone());

    let mut held: Option<Held> = None;
    // A publication whose lease lapsed, to take its name and code again.
    let mut resumes = String::new();
    let mut name = base.clone();
    let mut variant = 1;
    let mut failures = 0;
    let mut announced = false;
    loop {
        if SIGNALLED.load(Ordering::SeqCst) != 0 {
            if let Some(h) = &held {
                let _ = client.send("DELETE", &format!("/v1/publications/{}", h.id), None);
                eprintln!("prism: {} is no longer published.", h.url);
            }
            return 0;
        }
        let Some(h) = held.as_mut() else {
            // Ask for the publication, or for the lapsed one back.
            let body = json!({
                "name": name, "port": port, "address": IpAddr::V4(address).to_string(),
                "target": target, "title": o.title, "keepHost": o.keep_host,
                "authenticated": o.authenticated, "forSeconds": o.for_seconds,
                "resumes": resumes,
            });
            match client.json_with_outcome("POST", "/v1/publications", Some(&body)) {
                Ok(p) => {
                    failures = 0;
                    if o.authenticated
                        && (p.get("authenticated") != Some(&Value::Bool(true))
                            || text(&p, "signInUrl").is_empty())
                    {
                        // A worker that doesn't know --authenticated published it open.
                        let id = text(&p, "publicationId");
                        let _ = client.send("DELETE", &format!("/v1/publications/{id}"), None);
                        return crate::fail(
                            "the Prism workers don't support --authenticated yet; nothing is published",
                        );
                    }
                    let now = Instant::now();
                    let h = Held {
                        id: text(&p, "publicationId"),
                        url: text(&p, "url"),
                        short: text(&p, "shortUrl"),
                        sign_in: text(&p, "signInUrl"),
                        publication: p,
                        verified: false,
                        next_renewal: now + RENEW_EVERY,
                        next_check: now,
                    };
                    note.say(format!(
                        "publishing {target} as {} (forwarding {address}:{port}); waiting for the edge…",
                        h.url
                    ));
                    held = Some(h);
                }
                Err(err) => match classify_create(&err) {
                    Answer::Refused(err) => return crate::fail(err),
                    Answer::Taken(_) if !resumes.is_empty() => {
                        // Stopped or ended meanwhile: a new one, with a new code.
                        resumes.clear();
                    }
                    Answer::Taken(_) if o.name.is_empty() && variant < 9 => {
                        variant += 1;
                        name = format!("{base}-{variant}");
                    }
                    Answer::Taken(err) => {
                        // Most likely this process's own last run, whose lease
                        // lapses within two minutes.
                        note.say(format!("{name} is taken ({err}); trying again"));
                        if !pause(Duration::from_secs(15)) {
                            continue;
                        }
                    }
                    Answer::Gone | Answer::Offline(_) => {
                        failures += 1;
                        note.say(format!(
                            "Prism is unreachable ({}); trying again",
                            err.message
                        ));
                        if !pause(backoff(failures)) {
                            continue;
                        }
                    }
                },
            }
            continue;
        };
        let now = Instant::now();
        // Until the edge reaches the forwarder (and keeps the gate closed,
        // for --authenticated), check every few seconds; then every renewal.
        if now >= h.next_check {
            h.next_check = now
                + if h.verified {
                    RENEW_EVERY
                } else {
                    Duration::from_secs(3)
                };
            match probe(&http, &h.url, &nonce) {
                Ok(()) if !h.verified => {
                    let gate = if o.authenticated {
                        gate(&http, &h.url, &h.sign_in)
                    } else {
                        Gate::Closed
                    };
                    match gate {
                        Gate::Open(why) => {
                            let _ =
                                client.send("DELETE", &format!("/v1/publications/{}", h.id), None);
                            return crate::fail(format!(
                                "{} answered without QuickMe sign-in ({why}); ended it",
                                h.url
                            ));
                        }
                        Gate::Unknown(why) => {
                            note.say(format!("checking the sign-in of {}: {why}", h.url))
                        }
                        Gate::Closed => match client.json(
                            "PUT",
                            &format!("/v1/publications/{}", h.id),
                            Some(&json!({"verified": true})),
                        ) {
                            Ok(p) => {
                                h.verified = true;
                                h.publication = p;
                                h.next_renewal = Instant::now() + RENEW_EVERY;
                                if o.json {
                                    println!("{}", h.publication);
                                } else if announced {
                                    println!("Published again: {} ({})", h.url, h.short);
                                } else {
                                    let short_ok = short_link_works(&http, &h.short, &h.url);
                                    println!("Published {target}");
                                    println!("  {}", h.url);
                                    println!(
                                        "  {}{}",
                                        h.short,
                                        if short_ok {
                                            ""
                                        } else {
                                            " (the short link does not redirect yet)"
                                        }
                                    );
                                    if o.authenticated {
                                        println!("  only for you, after signing in with QuickMe");
                                    }
                                    println!("until this process stops (Ctrl-C ends it).");
                                }
                                let _ = std::io::stdout().flush();
                                announced = true;
                                note.say(format!("{} is live", h.url));
                            }
                            Err(err) => note
                                .say(format!("confirming {} failed ({err}); trying again", h.url)),
                        },
                    }
                }
                Ok(()) => {
                    if o.authenticated
                        && let Gate::Open(why) = gate(&http, &h.url, &h.sign_in)
                    {
                        let _ = client.send("DELETE", &format!("/v1/publications/{}", h.id), None);
                        return crate::fail(format!(
                            "{} answered without QuickMe sign-in ({why}); ended it",
                            h.url
                        ));
                    }
                }
                Err(why) if !h.verified => {
                    note.say(format!(
                        "waiting for the edge to reach {address}:{port} through {} ({why})",
                        h.url
                    ));
                }
                Err(_) => {}
            }
        }
        if Instant::now() >= h.next_renewal {
            match client.json(
                "PUT",
                &format!("/v1/publications/{}", h.id),
                Some(&json!({})),
            ) {
                Ok(p) if text(&p, "state") == "ended" => match text(&p, "endReason").as_str() {
                    // Offline for longer than the lease: take it back.
                    "expired" => {
                        note.say(format!("{} lapsed while offline; taking it back", h.url));
                        resumes = h.id.clone();
                        held = None;
                        continue;
                    }
                    "deadline" => {
                        eprintln!(
                            "prism: {} is no longer published: {}.",
                            h.url,
                            ended_why(&p)
                        );
                        return 0;
                    }
                    _ => {
                        eprintln!(
                            "prism: {} is no longer published: {}.",
                            h.url,
                            ended_why(&p)
                        );
                        return 3;
                    }
                },
                Ok(_) => {
                    failures = 0;
                    h.next_renewal = Instant::now() + RENEW_EVERY;
                    if h.verified {
                        note.say(format!("{} is live", h.url));
                    }
                }
                Err(err) => match classify(&err) {
                    Answer::Gone => {
                        // Forgotten (a new database): a new publication.
                        note.say(format!(
                            "Prism no longer knows {}; publishing it again",
                            h.url
                        ));
                        held = None;
                        continue;
                    }
                    Answer::Refused(err) => return crate::fail(err),
                    Answer::Taken(err) | Answer::Offline(err) => {
                        failures += 1;
                        note.say(format!("renewing {} failed ({err}); trying again", h.url));
                        h.next_renewal = Instant::now() + backoff(failures);
                    }
                },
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
    fn prism_itself_is_never_published() {
        for target in [
            "7412",
            "localhost:7412",
            "127.0.0.1:7411",
            "http://[::1]:7412/",
            "100.64.0.7:7412",
        ] {
            assert!(refuse_prism_target(target, &[]).is_err(), "{target}");
        }
        assert!(
            refuse_prism_target("17412", &[17412]).is_err(),
            "the client's own local API"
        );
        for target in ["3000", "localhost:8080", "127.0.0.1:47000"] {
            assert_eq!(refuse_prism_target(target, &[17412]), Ok(()), "{target}");
        }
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
        // Nothing under the probe's path is ever forwarded.
        assert_eq!(get("/.well-known/prism-publish/other"), "");
        assert_eq!(get("/.well-known/prism-publish/abc/../../admin"), "");
    }

    #[test]
    fn the_gate_is_closed_only_by_the_sign_in() {
        let sign_in = "https://auth.quickme.at/";
        let to = Some("https://auth.quickme.at/oidc/auth?client_id=x");
        assert_eq!(judge_gate(302, to, "", sign_in), Gate::Closed);
        assert_eq!(judge_gate(401, None, "", sign_in), Gate::Closed);
        assert!(matches!(
            judge_gate(200, None, "<html>", sign_in),
            Gate::Open(_)
        ));
        assert!(matches!(
            judge_gate(302, Some("/login"), "", sign_in),
            Gate::Open(_)
        ));
        assert!(matches!(
            judge_gate(502, None, UNANSWERED, sign_in),
            Gate::Open(_)
        ));
        // The route not loaded yet (the homepage's 404), or Traefik's 502.
        assert!(matches!(
            judge_gate(404, None, "", sign_in),
            Gate::Unknown(_)
        ));
        assert!(matches!(
            judge_gate(502, None, "Bad Gateway", sign_in),
            Gate::Unknown(_)
        ));
    }

    #[test]
    fn answers() {
        assert_eq!(
            classify("Prism rejected the request (403): no"),
            Answer::Refused("Prism rejected the request (403): no".into())
        );
        assert!(matches!(
            classify("Prism rejected the request (409): taken"),
            Answer::Taken(_)
        ));
        assert_eq!(
            classify("Prism rejected the request (404): gone"),
            Answer::Gone
        );
        assert!(matches!(classify("Prism answered 503"), Answer::Offline(_)));
        assert!(matches!(
            classify(
                "Post \"https://prism-events.quickme.at/v1/publications\": dial tcp: no route to host"
            ),
            Answer::Offline(_)
        ));
        assert_eq!(backoff(1), Duration::from_secs(2));
        assert_eq!(backoff(9), Duration::from_secs(30));

        // Creation retries only after a pre-send connect failure or 429
        // (Delivery::NotSent), never after a 5xx or post-send error
        // (Delivery::Uncertain) where the publication may have committed.
        let uncertain_503 = crate::client::RequestError {
            message: "Prism answered 503; not sent again, it may have been taken".into(),
            delivery: crate::client::Delivery::Uncertain,
        };
        assert_eq!(
            classify_create(&uncertain_503),
            Answer::Refused(uncertain_503.message.clone())
        );
        let rate_limited = crate::client::RequestError {
            message: "Prism answered 429".into(),
            delivery: crate::client::Delivery::NotSent,
        };
        assert!(matches!(classify_create(&rate_limited), Answer::Offline(_)));
        let connect_failed = crate::client::RequestError {
            message: "Post \"http://127.0.0.1:7412/v1/publications\": connection refused".into(),
            delivery: crate::client::Delivery::NotSent,
        };
        assert!(matches!(
            classify_create(&connect_failed),
            Answer::Offline(_)
        ));
    }

    #[test]
    fn post_503_is_uncertain_and_429_is_not_sent() {
        let server = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = server.local_addr().unwrap();
        let hits = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let hits_bg = hits.clone();
        std::thread::spawn(move || {
            for mut c in server.incoming().flatten() {
                let n = hits_bg.fetch_add(1, Ordering::SeqCst);
                let mut buf = [0u8; 1024];
                let _ = c.read(&mut buf);
                let status = if n == 0 {
                    "503 Service Unavailable"
                } else {
                    "429 Too Many Requests"
                };
                let _ = write!(
                    c,
                    "HTTP/1.1 {status}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                );
            }
        });
        let mut client = Client::new(&format!("http://{addr}"), "tok");
        client.retry = vec![];
        let err_503 = client
            .json_with_outcome("POST", "/v1/publications", Some(&json!({"name": "demo"})))
            .unwrap_err();
        assert_eq!(err_503.delivery, crate::client::Delivery::Uncertain);
        assert!(matches!(classify_create(&err_503), Answer::Refused(_)));
        assert_eq!(hits.load(Ordering::SeqCst), 1);

        let err_429 = client
            .json_with_outcome("POST", "/v1/publications", Some(&json!({"name": "demo"})))
            .unwrap_err();
        assert_eq!(err_429.delivery, crate::client::Delivery::NotSent);
        assert!(matches!(classify_create(&err_429), Answer::Offline(_)));
        assert_eq!(hits.load(Ordering::SeqCst), 2);
    }
}
