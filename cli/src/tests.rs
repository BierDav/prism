//! The commands against a fake Prism (Go's client tests in machines_test.go).

use super::*;
use std::collections::BTreeMap;
use std::io::{BufRead, BufReader};
use std::net::TcpListener;
use std::sync::{Arc, Mutex};

#[derive(Clone, Debug)]
struct Seen {
    method: String,
    path: String,
    auth: String,
    idempotency_key: String,
    body: Value,
}

type Handler = dyn Fn(&Seen) -> (u16, String) + Send + Sync;

/// A one-thread HTTP server that answers each request with `handler`.
fn serve(handler: Arc<Handler>) -> (String, Arc<Mutex<Vec<Seen>>>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = Arc::clone(&seen);
    std::thread::spawn(move || {
        for stream in listener.incoming() {
            let Ok(mut stream) = stream else { return };
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            let mut line = String::new();
            if reader.read_line(&mut line).is_err() {
                continue;
            }
            let mut parts = line.split_whitespace();
            let (method, path) = (
                parts.next().unwrap_or("").to_string(),
                parts.next().unwrap_or("").to_string(),
            );
            let mut headers = BTreeMap::new();
            loop {
                let mut h = String::new();
                if reader.read_line(&mut h).unwrap_or(0) == 0 || h.trim().is_empty() {
                    break;
                }
                if let Some((k, v)) = h.split_once(':') {
                    headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
                }
            }
            let len: usize = headers
                .get("content-length")
                .and_then(|v| v.parse().ok())
                .unwrap_or(0);
            let mut body = vec![0u8; len];
            let _ = reader.read_exact(&mut body);
            let req = Seen {
                method,
                path,
                auth: headers.get("authorization").cloned().unwrap_or_default(),
                idempotency_key: headers.get("idempotency-key").cloned().unwrap_or_default(),
                body: serde_json::from_slice(&body).unwrap_or(Value::Null),
            };
            assert_eq!(
                headers.get("user-agent").map(String::as_str),
                Some("prism-client")
            );
            log.lock().unwrap().push(req.clone());
            let (status, answer) = handler(&req);
            // "307 http://…": a redirect there.
            let (status, location) = match answer.strip_prefix("redirect ") {
                Some(to) => (status, format!("Location: {to}\r\n")),
                None => (status, String::new()),
            };
            let _ = write!(
                stream,
                "HTTP/1.1 {status} X\r\n{location}Content-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{answer}",
                answer.len()
            );
        }
    });
    (url, seen)
}

use std::io::Write;

fn s(v: &[&str]) -> Vec<String> {
    v.iter().map(|x| x.to_string()).collect()
}

fn env(vars: Vec<(&'static str, String)>) -> impl Fn(&str) -> Option<String> {
    let vars: BTreeMap<&str, String> = vars.into_iter().collect();
    move |k| vars.get(k).cloned()
}

const KEY: &str = "prism-test-event-key-0123456789abcdef";
const TOKEN: &str = "demo-mb.60549aa894764d6c1accb13232fb5be83cb198904a8f4063bd333633716709f5";

#[test]
fn matrix_upload_passes_local_pdf_bytes_to_the_gateway() {
    let (url, seen) = serve(Arc::new(|_| {
        (
            200,
            concat!(
                ": keep-alive\n\nevent: message\n",
                "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"structuredContent\":{\"event_id\":\"$file\"}}}\n\n"
            )
            .into(),
        )
    }));
    let dir = tempfile::tempdir().unwrap();
    let file = dir.path().join("group report.PDF");
    let bytes = b"%PDF-1.7\n\xff\0\n%%EOF";
    std::fs::write(&file, bytes).unwrap();
    let url = format!("{url}/mcp");
    assert_eq!(
        matrix::send_file(&url, KEY, "!group:example.org", &file, Some("Report")).unwrap(),
        "$file"
    );
    let seen = seen.lock().unwrap();
    assert_eq!(seen.len(), 1);
    let request = &seen[0];
    assert_eq!(request.method, "POST");
    assert_eq!(request.path, "/mcp");
    assert_eq!(request.auth, format!("Bearer {KEY}"));
    assert_eq!(request.body["params"]["name"], "matrix__send_file_bytes");
    assert_eq!(
        request.body["params"]["arguments"],
        json!({
            "room_id": "!group:example.org",
            "filename": "group report.PDF",
            "mime_type": "application/pdf",
            "caption": "Report",
            "body_base64": "JVBERi0xLjcK/wAKJSVFT0Y="
        })
    );
}

#[test]
fn matrix_upload_checks_base64_and_json_size_before_requesting_the_gateway() {
    let file = tempfile::NamedTempFile::new().unwrap();
    file.as_file().set_len(3 * 1024 * 1024).unwrap();
    let error =
        matrix::send_file("unused", KEY, "!group:example.org", file.path(), None).unwrap_err();
    assert!(error.contains("request size limit"), "{error}");
}

fn events(seen: &Seen) -> (u16, String) {
    if seen.auth != format!("Bearer {TOKEN}") {
        return (401, "invalid token".into());
    }
    match (seen.method.as_str(), seen.path.as_str()) {
        ("GET", "/v1/ping") => (200, r#"{"machine":"demo-mb"}"#.into()),
        ("POST", "/v1/events") => {
            let state = if seen.body["status"] == "failed" {
                "firing"
            } else {
                "resolved"
            };
            (
                202,
                json!({"machine": "demo-mb", "state": state}).to_string(),
            )
        }
        ("PUT", "/v1/t3/client-session") => (200, r#"{"ok":true}"#.into()),
        _ => (404, "not found".into()),
    }
}

#[test]
fn run_check_reports_failures_and_successes() {
    let (url, seen) = serve(Arc::new(events));
    let client = Client::new(&url, TOKEN);
    let (mut out, mut err) = (Vec::new(), Vec::new());
    let argv = s(&[
        "sh",
        "-c",
        "echo updating; echo 'Error: it broke' >&2; exit 3",
    ]);
    let code = run::run_check(
        Some(&client),
        "brew-update",
        "",
        "",
        &argv,
        &mut out,
        &mut err,
    );
    assert_eq!(code, 3);
    assert_eq!(out, b"updating\n");
    assert!(String::from_utf8_lossy(&err).contains("it broke"));
    let report = seen.lock().unwrap()[0].body.clone();
    assert_eq!(report["check"], "brew-update");
    assert_eq!(report["status"], "failed");
    assert_eq!(report["exit_code"], 3);
    assert!(
        report["output"]
            .as_str()
            .unwrap()
            .contains("Error: it broke")
    );
    assert_eq!(
        report["command"],
        r#"sh -c 'echo updating; echo '\''Error: it broke'\'' >&2; exit 3'"#
    );

    let code = run::run_check(
        Some(&client),
        "brew-update",
        "info",
        "s",
        &s(&["true"]),
        &mut out,
        &mut err,
    );
    assert_eq!(code, 0);
    assert_eq!(
        seen.lock().unwrap()[1].body,
        json!({"check": "brew-update", "status": "ok", "command": "true", "severity": "info"})
    );
    // A command that can't start still reports, with exit code 127.
    let code = run::run_check(
        Some(&client),
        "missing",
        "",
        "",
        &s(&["/nonexistent/cmd"]),
        &mut out,
        &mut err,
    );
    assert_eq!(code, 127);
    assert_eq!(seen.lock().unwrap()[2].body["exit_code"], 127);
    // A rejected token is reported on stderr and doesn't change the result.
    let mut bad = Client::new(&url, "demo-mb.00");
    bad.retry.clear();
    let mut err = Vec::new();
    let code = run::run_check(
        Some(&bad),
        "brew-update",
        "",
        "",
        &s(&["false"]),
        &mut out,
        &mut err,
    );
    assert_eq!(code, 1);
    assert_eq!(
        String::from_utf8_lossy(&err),
        "prism: could not report brew-update: Prism rejected the request (401): invalid token\n"
    );
}

#[test]
fn ping_report_and_register_t3() {
    let (url, seen) = serve(Arc::new(events));
    let e = env(vec![
        ("PRISM_CLIENT_CONFIG", "/nonexistent/client.json".into()),
        ("PRISM_URL", format!("{url}/")),
        ("PRISM_TOKEN", TOKEN.into()),
    ]);
    // An explicit settings file must exist.
    assert_eq!(dispatch(&s(&["prism", "ping"]), &e), 1);
    let e = env(vec![
        ("PRISM_CLIENT_CONFIG", "".into()),
        ("PRISM_URL", format!("{url}/")),
        ("PRISM_TOKEN", TOKEN.into()),
    ]);
    assert_eq!(dispatch(&s(&["prism", "ping"]), &e), 0);
    let c = Client::from_env(&e).unwrap();
    assert_eq!(
        c.ping().map(|(_, machine)| machine).as_deref(),
        Ok("demo-mb")
    );
    assert_eq!(
        dispatch(
            &s(&[
                "prism",
                "report",
                "--severity=critical",
                "--summary",
                "disk",
                "disk",
                "failed"
            ]),
            &e
        ),
        0
    );
    assert_eq!(
        seen.lock().unwrap().last().unwrap().body,
        json!({"check": "disk", "status": "failed", "summary": "disk", "severity": "critical"})
    );
    let dir = tempfile::tempdir().unwrap();
    let out = dir.path().join("out");
    std::fs::write(&out, b"tail \xff of it").unwrap();
    let args = s(&[
        "prism",
        "report",
        "--output",
        out.to_str().unwrap(),
        "disk",
        "ok",
    ]);
    assert_eq!(dispatch(&args, &e), 0);
    assert_eq!(
        seen.lock().unwrap().last().unwrap().body["output"],
        "tail  of it"
    );
    assert_eq!(
        dispatch(
            &s(&[
                "prism",
                "report",
                "--output",
                "/nonexistent/x",
                "disk",
                "ok"
            ]),
            &e
        ),
        1
    );
    for bad in [
        &["prism", "report", "disk"][..],
        &["prism", "report", "--bogus", "a", "b"],
        &["prism", "run", "x", "true"],
        &["prism", "run", "x", "--"],
    ] {
        assert_eq!(dispatch(&s(bad), &e), 2, "{bad:?}");
    }

    let session =
        r#"{"token": "t3-session", "expiresAt": "2026-12-01T10:00:00.5Z", "other": 1} trailing"#;
    c.register_t3("http://100.64.0.2:3773", session.as_bytes())
        .unwrap();
    assert_eq!(
        seen.lock().unwrap().last().unwrap().body,
        json!({"origin": "http://100.64.0.2:3773", "token": "t3-session", "environmentId": "", "expiresAt": 1_796_119_200})
    );
    assert_eq!(
        c.register_t3("o", "nope".as_bytes()),
        Err("invalid T3 session JSON".into())
    );
    assert_eq!(
        c.register_t3("o", r#"{"token": "t", "expiresAt": "tomorrow"}"#.as_bytes()),
        Err("T3 session token and expiry are required".into())
    );
    assert_eq!(
        c.register_t3("o", r#"{"expiresAt": "2026-12-01T10:00:00Z"}"#.as_bytes()),
        Err("T3 session token and expiry are required".into())
    );
}

#[test]
fn the_cli_uses_the_second_url_when_the_first_refuses_connections() {
    let (url, seen) = serve(Arc::new(events));
    let unavailable = TcpListener::bind("127.0.0.1:0").unwrap();
    let refused = format!("http://{}", unavailable.local_addr().unwrap());
    drop(unavailable);
    let dir = tempfile::tempdir().unwrap();
    let config = dir.path().join("client.json");
    std::fs::write(&config, json!({"urls": [refused, url]}).to_string()).unwrap();
    let e = env(vec![
        ("PRISM_CLIENT_CONFIG", config.display().to_string()),
        ("PRISM_TOKEN", TOKEN.into()),
    ]);
    let client = Client::from_env(&e).unwrap();
    assert_eq!(client.ping(), Ok((url.as_str(), "demo-mb".into())));
    assert_eq!(
        dispatch(&s(&["prism", "run", "backup", "--", "false"]), &e),
        1
    );
    assert_eq!(
        dispatch(&s(&["prism", "run", "backup", "--", "true"]), &e),
        0
    );
    let seen = seen.lock().unwrap();
    assert_eq!(seen.len(), 3);
    assert_eq!(seen[1].body["status"], "failed");
    assert_eq!(seen[2].body["status"], "ok");
}

#[test]
fn an_http_error_keeps_retries_on_the_answering_url() {
    let (backup, seen) = serve(Arc::new(events));
    let dir = tempfile::tempdir().unwrap();
    let config = dir.path().join("client.json");
    let e = env(vec![
        ("PRISM_CLIENT_CONFIG", config.display().to_string()),
        ("PRISM_TOKEN", TOKEN.into()),
    ]);
    for (status, attempts, error) in [
        (403, 1, "Prism rejected the request (403): denied"),
        (429, 2, "Prism answered 429"),
        (503, 2, "Prism answered 503"),
    ] {
        let (first, requests) = serve(Arc::new(move |_| (status, "denied".into())));
        std::fs::write(&config, json!({"urls": [first, backup]}).to_string()).unwrap();
        let mut client = Client::from_env(&e).unwrap();
        client.retry = vec![Duration::ZERO];
        assert_eq!(client.ping(), Err(error.into()));
        assert_eq!(requests.lock().unwrap().len(), attempts);
        assert!(seen.lock().unwrap().is_empty());
    }
}

/// Review finding 2 (second round): a server that took the report but
/// answered after the client's timeout. Behind the workers' ingress a
/// resend can reach another pod, whose replay cache never saw the first,
/// so it is not resent at all: exactly one POST in total, to the first URL,
/// and the timeout is the caller's error. The same holds for a
/// notification and for a POST without a key.
#[test]
fn a_post_that_may_have_arrived_is_never_sent_again() {
    // The server only replies after the caller has observed its timeout.
    // A bounded wait also releases the server if the test aborts.
    let (release, wait) = std::sync::mpsc::channel::<()>();
    let wait = Mutex::new(wait);
    let (slow, slow_seen) = serve(Arc::new(move |seen| {
        let _ = wait.lock().unwrap().recv_timeout(Duration::from_secs(10));
        events(seen)
    }));
    let (backup, backup_seen) = serve(Arc::new(events));
    let dir = tempfile::tempdir().unwrap();
    let config = dir.path().join("client.json");
    std::fs::write(&config, json!({"urls": [slow, backup]}).to_string()).unwrap();
    let e = env(vec![
        ("PRISM_CLIENT_CONFIG", config.display().to_string()),
        ("PRISM_TOKEN", TOKEN.into()),
    ]);
    let mut client = Client::from_env(&e).unwrap();
    client.timeout = Duration::from_millis(300);
    client.retry = vec![Duration::from_millis(1), Duration::from_millis(1)];
    let report = EventReport {
        check: "backup".into(),
        status: "failed".into(),
        ..Default::default()
    };
    let err = client.report(&report).unwrap_err();
    assert!(err.contains("not sent again"), "{err}");
    // Let the slow server finish what it took.
    release.send(()).unwrap();
    {
        let slow_seen = slow_seen.lock().unwrap();
        assert_eq!(slow_seen.len(), 1, "exactly one POST in total");
        assert_eq!(slow_seen[0].path, "/v1/events");
        assert_eq!(
            slow_seen[0].idempotency_key.len(),
            32,
            "the key is still sent"
        );
    }
    assert!(
        backup_seen.lock().unwrap().is_empty(),
        "never to another URL"
    );

    let (path, body) = ("/v1/notify", json!({"id": "n-1", "title": "t"}));
    slow_seen.lock().unwrap().clear();
    let err = client.send("POST", path, Some(&body)).unwrap_err();
    assert!(err.contains("not sent again"), "{path}: {err}");
    release.send(()).unwrap();
    assert_eq!(slow_seen.lock().unwrap().len(), 1, "{path}: one POST");
    assert!(backup_seen.lock().unwrap().is_empty(), "{path}");
    let err = client
        .notify(&json!({"id": "n-2", "title": "t"}))
        .unwrap_err();
    assert!(err.contains("not sent again"), "{err}");
    release.send(()).unwrap();
    let requests = slow_seen.lock().unwrap();
    assert_eq!(requests.len(), 2, "one POST per notification");
    assert_eq!(requests[1].idempotency_key, "n-2");
    assert!(
        backup_seen.lock().unwrap().is_empty(),
        "no uncertain POST reaches a backup"
    );
}

/// A POST whose connection was refused reached nobody: it goes to the next
/// URL, once.
#[test]
fn a_refused_post_fails_over_once() {
    let closed = TcpListener::bind("127.0.0.1:0").unwrap();
    let refused = format!("http://{}", closed.local_addr().unwrap());
    drop(closed);
    let (backup, backup_seen) = serve(Arc::new(events));
    let dir = tempfile::tempdir().unwrap();
    let config = dir.path().join("client.json");
    std::fs::write(&config, json!({"urls": [refused, backup]}).to_string()).unwrap();
    let e = env(vec![
        ("PRISM_CLIENT_CONFIG", config.display().to_string()),
        ("PRISM_TOKEN", TOKEN.into()),
    ]);
    let mut client = Client::from_env(&e).unwrap();
    client.retry = vec![Duration::ZERO];
    let report = EventReport {
        check: "backup".into(),
        status: "failed".into(),
        ..Default::default()
    };
    assert_eq!(client.report(&report).as_deref(), Ok("firing"));
    assert_eq!(backup_seen.lock().unwrap().len(), 1);
}

/// Re-review finding 1 (third round): a 503 may come after a write (an `ok`
/// report that ended one duplicate episode, then failed on the next), so a
/// POST answered 503 (or any 5xx) is sent exactly once. Only 429, which
/// Prism answers before it writes anything, sends it again, and only to the
/// server that answered.
#[test]
fn a_post_is_resent_only_after_a_429() {
    let dir = tempfile::tempdir().unwrap();
    let config = dir.path().join("client.json");
    let e = env(vec![
        ("PRISM_CLIENT_CONFIG", config.display().to_string()),
        ("PRISM_TOKEN", TOKEN.into()),
    ]);
    let (backup, backup_seen) = serve(Arc::new(events));
    let report = EventReport {
        check: "backup".into(),
        status: "ok".into(),
        ..Default::default()
    };
    for status in [500, 502, 503, 504] {
        let (first, seen) = serve(Arc::new(move |_: &Seen| (status, "try again".into())));
        std::fs::write(&config, json!({"urls": [first, backup]}).to_string()).unwrap();
        let mut client = Client::from_env(&e).unwrap();
        client.retry = vec![Duration::ZERO, Duration::ZERO];
        let err = client.report(&report).unwrap_err();
        assert_eq!(
            err,
            format!("Prism answered {status}; not sent again, it may have been taken")
        );
        assert_eq!(seen.lock().unwrap().len(), 1, "{status}: exactly one POST");
        let err = client
            .notify(&json!({"id": "n-1", "title": "t"}))
            .unwrap_err();
        assert!(err.contains("not sent again"), "{status}: {err}");
        assert_eq!(seen.lock().unwrap().len(), 2, "{status}: one notify POST");
    }
    assert!(backup_seen.lock().unwrap().is_empty());

    // 429 twice, then taken: three POSTs, all to the first URL.
    let calls = Arc::new(Mutex::new(0));
    let counter = Arc::clone(&calls);
    let (first, seen) = serve(Arc::new(move |req: &Seen| {
        let mut n = counter.lock().unwrap();
        *n += 1;
        if *n < 3 {
            (429, "too many".into())
        } else {
            events(req)
        }
    }));
    std::fs::write(&config, json!({"urls": [first, backup]}).to_string()).unwrap();
    let mut client = Client::from_env(&e).unwrap();
    client.retry = vec![Duration::ZERO, Duration::ZERO];
    assert!(client.report(&report).is_ok());
    assert_eq!(seen.lock().unwrap().len(), 3);
    assert!(backup_seen.lock().unwrap().is_empty());
}

/// Review finding 2: a redirect to a port nothing listens on. Followed, it
/// failed to connect and the report went to every URL. It is not followed
/// now: one POST, answered as a refusal.
#[test]
fn a_redirect_is_not_followed() {
    let closed = TcpListener::bind("127.0.0.1:0").unwrap();
    let nowhere = format!("http://{}/v1/events", closed.local_addr().unwrap());
    drop(closed);
    let (redirect, redirect_seen) = serve(Arc::new(move |_: &Seen| {
        (307, format!("redirect {nowhere}"))
    }));
    let (backup, backup_seen) = serve(Arc::new(events));
    let dir = tempfile::tempdir().unwrap();
    let config = dir.path().join("client.json");
    std::fs::write(&config, json!({"urls": [redirect, backup]}).to_string()).unwrap();
    let e = env(vec![
        ("PRISM_CLIENT_CONFIG", config.display().to_string()),
        ("PRISM_TOKEN", TOKEN.into()),
    ]);
    let mut client = Client::from_env(&e).unwrap();
    client.retry = vec![Duration::ZERO];
    let report = EventReport {
        check: "backup".into(),
        status: "ok".into(),
        ..Default::default()
    };
    let err = client.report(&report).unwrap_err();
    assert!(err.starts_with("Prism rejected the request (307)"), "{err}");
    assert_eq!(redirect_seen.lock().unwrap().len(), 1);
    assert!(backup_seen.lock().unwrap().is_empty());
}

#[test]
fn server_errors_are_retried_and_refusals_are_not() {
    let calls = Arc::new(Mutex::new(0));
    let counter = Arc::clone(&calls);
    let (url, _) = serve(Arc::new(move |_: &Seen| {
        let mut n = counter.lock().unwrap();
        *n += 1;
        if *n < 3 {
            (503, "busy".into())
        } else {
            (200, r#"{"machine":"m"}"#.into())
        }
    }));
    let mut c = Client::new(&url, "t");
    c.retry = vec![Duration::from_millis(1), Duration::from_millis(1)];
    assert_eq!(c.ping().map(|(_, machine)| machine).as_deref(), Ok("m"));
    assert_eq!(*calls.lock().unwrap(), 3);
    *calls.lock().unwrap() = -10;
    assert_eq!(c.ping(), Err("Prism answered 503".into()));

    let (url, seen) = serve(Arc::new(|_: &Seen| (429, "slow down".into())));
    let mut c = Client::new(&url, "t");
    c.retry = vec![Duration::from_millis(1)];
    assert_eq!(c.ping(), Err("Prism answered 429".into()));
    assert_eq!(seen.lock().unwrap().len(), 2);
}

fn admin_env(url: &str) -> impl Fn(&str) -> Option<String> {
    env(vec![
        ("PRISM_EVENT_KEY", KEY.into()),
        ("PRISM_URL", url.into()),
    ])
}

#[test]
fn pair_sends_the_link_once_with_the_admin_token() {
    let (url, seen) = serve(Arc::new(|req: &Seen| {
        if req.body["link"] == "one-use-code" {
            (
                200,
                json!({"paired": true, "answer": "Paired with demo-mb (auto access): …"})
                    .to_string(),
            )
        } else if req.body["link"] == "boom" {
            (503, "{}".into())
        } else {
            (200, json!({"paired": false, "answer": "Could not pair demo-mb. Create a fresh code and try again."}).to_string())
        }
    }));
    let e = admin_env(&url);
    assert_eq!(
        pair_command(&s(&["demo-mb", "auto"]), " one-use-code \n".as_bytes(), &e),
        Ok("Paired with demo-mb (auto access): …".into())
    );
    let req = seen.lock().unwrap()[0].clone();
    assert_eq!(
        (req.method.as_str(), req.path.as_str()),
        ("POST", "/v1/t3/pair")
    );
    assert_eq!(
        req.body,
        json!({"machine": "demo-mb", "link": "one-use-code", "access": "auto"})
    );
    assert_eq!(
        req.auth,
        format!("Bearer {}", token::admin_token(KEY.as_bytes()).unwrap())
    );
    assert_eq!(
        pair_command(&s(&["demo-mb"]), "stale".as_bytes(), &e),
        Err("Could not pair demo-mb. Create a fresh code and try again.".into())
    );
    assert_eq!(
        seen.lock().unwrap()[1].body,
        json!({"machine": "demo-mb", "link": "stale"})
    );
    // Never twice, even when the worker fails.
    assert_eq!(
        pair_command(&s(&["demo-mb"]), "boom".as_bytes(), &e),
        Err("Prism answered 503; not sent again, it may have been taken".into())
    );
    assert_eq!(seen.lock().unwrap().len(), 3);
    for bad in ["", "  \n", "a\nb"] {
        assert_eq!(
            pair_command(&s(&["demo-mb"]), bad.as_bytes(), &e),
            Err("pass the pairing link (or \"[url] <code>\") on one line on stdin".into())
        );
    }
    assert_eq!(seen.lock().unwrap().len(), 3);
    assert_eq!(dispatch(&s(&["prism", "pair"]), &e), 1);
    assert_eq!(dispatch(&s(&["prism", "pair", "a", "b", "c"]), &e), 1);
}

#[test]
fn unpair_fails_when_nothing_was_forgotten() {
    let (url, seen) = serve(Arc::new(|req: &Seen| {
        let gone = req.body["machine"] == "demo-old";
        (200, json!({"unpaired": gone, "answer": "…"}).to_string())
    }));
    let e = admin_env(&url);
    assert_eq!(dispatch(&s(&["prism", "unpair", "demo-old"]), &e), 0);
    assert_eq!(dispatch(&s(&["prism", "unpair", "demo-mb"]), &e), 1);
    assert_eq!(dispatch(&s(&["prism", "unpair"]), &e), 1);
    let seen = seen.lock().unwrap();
    assert_eq!(seen.len(), 2);
    assert_eq!(seen[0].path, "/v1/t3/unpair");
}

#[test]
fn machines_render_as_go_did() {
    let view = json!({
        "cluster": {"name": "cluster", "runsOn": "demo-server", "workspace": ""},
        "machines": [
            {"name": "cloud-node-1", "route": "ssh", "via": "demo-server", "state": "over SSH from demo-server", "detail": "", "sshRunner": false, "openAlerts": []},
            {"name": "demo-mb", "route": "direct", "via": "", "state": "reachable", "detail": "session expires in 3 days", "sshRunner": false, "openAlerts": [2, 5]},
            {"name": "demo-server", "route": "direct", "via": "", "state": "reachable", "detail": "", "sshRunner": true, "openAlerts": []},
            {"name": "reporter", "route": "reports", "via": "", "state": "", "detail": "", "sshRunner": false, "openAlerts": [4]}
        ]
    });
    assert_eq!(
        render_machines(&view),
        "cluster · default target · selfhosted-platform, agents run on demo-server\n\
         cloud-node-1 · ssh · via demo-server · over SSH from demo-server\n\
         demo-mb · direct · reachable · session expires in 3 days · open: #2, #5\n\
         demo-server · direct · reachable · SSH runner\n\
         reporter · reports · open: #4"
    );
    assert_eq!(
        render_machines(&json!({"cluster": {"runsOn": ""}, "machines": []})),
        "cluster · default target · selfhosted-platform, agents run on ?"
    );
}

#[test]
fn usage_and_exit_codes() {
    let e = env(vec![]);
    assert_eq!(dispatch(&s(&["prism"]), &e), 2);
    assert_eq!(dispatch(&s(&["prism", "serve"]), &e), 2);
    assert_eq!(dispatch(&s(&["prism", "help"]), &e), 0);
    assert_eq!(dispatch(&s(&["prism", "token"]), &e), 1);
    assert_eq!(dispatch(&s(&["prism", "token", "demo-mb"]), &e), 1);
    let e = env(vec![("PRISM_EVENT_KEY", KEY.into())]);
    assert_eq!(dispatch(&s(&["prism", "token", "demo-mb"]), &e), 0);
    assert_eq!(dispatch(&s(&["prism", "register-t3"]), &e), 1);
    assert_eq!(dispatch(&s(&["prism", "register-t3-mcp"]), &e), 1);
    // Device tokens are gone: the apps never used them.
    assert_eq!(
        dispatch(&s(&["prism", "device-token", "demo-pixel"]), &e),
        2
    );
    assert!(!USAGE.contains("device-token"));
    assert!(USAGE.contains("prism pair <machine> [access] < link"));
    assert!(!USAGE.contains("prism serve"));
    // `prism host [check]` becomes `prism-worker host [check]`.
    assert!(USAGE.contains("prism host [check]"));
    assert_eq!(dispatch(&s(&["prism", "host", "now"]), &e), 1);
    assert_eq!(dispatch(&s(&["prism", "host", "check", "now"]), &e), 1);
    let e = env(vec![("PRISM_WORKER", "/nonexistent/prism-worker".into())]);
    assert_eq!(dispatch(&s(&["prism", "host"]), &e), 1);
}

#[derive(Default)]
struct FakeT3 {
    issued: Mutex<Vec<(Vec<String>, String, String)>>,
    revoked: Mutex<Vec<String>>,
}

impl devices::T3Sessions for FakeT3 {
    fn issue(&self, scopes: &[&str], ttl: &str, label: &str) -> Result<devices::Issued, String> {
        let mut issued = self.issued.lock().unwrap();
        issued.push((
            scopes.iter().map(|s| s.to_string()).collect(),
            ttl.into(),
            label.into(),
        ));
        Ok(devices::Issued {
            session_id: format!("s{}", issued.len()),
            token: format!("tok-{label}"),
            expires_at: "2027-02-14T08:00:00.000Z".into(),
        })
    }
    fn revoke(&self, session_id: &str) {
        self.revoked.lock().unwrap().push(session_id.into());
    }
}

#[test]
fn register_t3_devices_mints_only_what_is_missing_or_due() {
    const NOW: i64 = 1_800_000_000;
    const DAY: i64 = 24 * 60 * 60;
    let handler = |seen: &Seen| -> (u16, String) {
        match (seen.method.as_str(), seen.path.as_str()) {
            ("GET", "/v1/t3/device-sessions") if seen.auth == format!("Bearer {TOKEN}") => (
                200,
                json!({"sessions": [
                    {"device": "demo-pixel", "kind": "client", "expiresAt": 0},
                    {"device": "demo-pixel", "kind": "mcp", "expiresAt": 0},
                    {"device": "demo-mb", "kind": "client", "expiresAt": NOW + 20 * DAY},
                    {"device": "demo-mb", "kind": "mcp", "expiresAt": NOW + 3 * DAY},
                ]})
                .to_string(),
            ),
            ("PUT", "/v1/t3/device-session") if seen.auth == format!("Bearer {TOKEN}") => {
                (200, r#"{"ok":true}"#.into())
            }
            ("POST", "/api/auth/pairing-token")
                if seen.auth == "Bearer tok-Prism device pairing"
                    && seen.body["access"] == "full-access" =>
            {
                (200, r#"{"credential":"PAIR-CODE"}"#.into())
            }
            ("POST", "/oauth/mcp/register") => (201, r#"{"client_id":"cid"}"#.into()),
            ("POST", "/oauth/mcp/decision")
                if seen.body["decision"]["code"] == "PAIR-CODE"
                    && seen.body["decision"]["access"] == "full-access" =>
            {
                let state = seen.body["authorization"]["state"].as_str().unwrap_or("");
                (
                    200,
                    json!({"redirectTo": format!("http://127.0.0.1/prism/paired?code=AC&state={state}")})
                        .to_string(),
                )
            }
            ("POST", "/oauth/mcp/token") => (
                200,
                r#"{"access_token":"mcp-token","expires_in":2592000}"#.into(),
            ),
            _ => (404, "not found".into()),
        }
    };
    let (url, seen) = serve(Arc::new(handler));
    let prism = Client::new(&url, TOKEN);
    let t3 = FakeT3::default();
    // The T3 origin is this host's NetBird name, which it may not reach
    // itself: the pairing goes to loopback, the sessions name the origin.
    let port = url.rsplit(':').next().unwrap();
    let origin = format!("http://t3-host.invalid:{port}");
    let done =
        devices::register_devices(&prism, &t3, &format!("{origin}/"), NOW).expect("register");
    assert_eq!(done, ["demo-pixel client", "demo-pixel mcp", "demo-mb mcp"]);
    let puts: Vec<Value> = seen
        .lock()
        .unwrap()
        .iter()
        .filter(|s| s.path == "/v1/t3/device-session")
        .map(|s| s.body.clone())
        .collect();
    assert_eq!(puts.len(), 3);
    assert_eq!(puts[0]["token"], "tok-Prism on demo-pixel");
    assert_eq!(puts[0]["kind"], "client");
    assert_eq!(puts[0]["origin"], origin.as_str());
    let decision = seen
        .lock()
        .unwrap()
        .iter()
        .find(|s| s.path == "/oauth/mcp/decision")
        .map(|s| s.body.clone())
        .expect("a pairing decision");
    assert_eq!(
        decision["authorization"]["resource"],
        format!("{origin}/mcp").as_str()
    );
    // 2027-02-14T08:00:00Z, as `t3 auth session issue` printed it.
    assert_eq!(puts[0]["expiresAt"], NOW + 30 * DAY);
    assert_eq!(puts[1]["token"], "mcp-token");
    assert_eq!(puts[1]["expiresAt"], NOW + 2_592_000);
    assert_eq!(puts[2]["device"], "demo-mb");
    // Client sessions: read and operate for 30 days; each MCP pairing used a
    // five-minute access session, revoked right after.
    let issued = t3.issued.lock().unwrap();
    assert_eq!(issued.len(), 3);
    assert_eq!(issued[0].0, ["orchestration:read", "orchestration:operate"]);
    assert_eq!(issued[0].1, "30d");
    assert!(issued[1].0.contains(&"access:write".to_string()));
    assert_eq!(issued[1].1, "5m");
    assert_eq!(*t3.revoked.lock().unwrap(), ["s2", "s3"]);
}

#[test]
fn register_t3_mcp_pairs_the_workers_only_when_they_want_it() {
    const NOW: i64 = 1_800_000_000;
    const DAY: i64 = 24 * 60 * 60;
    let state = Arc::new(Mutex::new(Value::Null));
    let answer = Arc::clone(&state);
    let handler = move |seen: &Seen| -> (u16, String) {
        match (seen.method.as_str(), seen.path.as_str()) {
            ("GET", "/v1/t3/mcp-session") if seen.auth == format!("Bearer {TOKEN}") => {
                (200, answer.lock().unwrap().to_string())
            }
            ("PUT", "/v1/t3/mcp-session") if seen.auth == format!("Bearer {TOKEN}") => {
                (200, r#"{"ok":true}"#.into())
            }
            ("POST", "/api/auth/pairing-token")
                if seen.auth == "Bearer tok-Prism device pairing"
                    && seen.body["label"] == "Prism" =>
            {
                (200, r#"{"credential":"PAIR-CODE"}"#.into())
            }
            ("POST", "/oauth/mcp/register") if seen.body["software_id"] == "prism" => {
                (201, r#"{"client_id":"cid"}"#.into())
            }
            ("POST", "/oauth/mcp/decision") if seen.body["decision"]["code"] == "PAIR-CODE" => {
                let state = seen.body["authorization"]["state"].as_str().unwrap_or("");
                (
                    200,
                    json!({"redirectTo": format!("/prism/paired?code=AC&state={state}")})
                        .to_string(),
                )
            }
            ("POST", "/oauth/mcp/token") => (
                200,
                r#"{"access_token":"mcp-token","expires_in":2592000}"#.into(),
            ),
            _ => (404, "not found".into()),
        }
    };
    let (url, seen) = serve(Arc::new(handler));
    let prism = Client::new(&url, TOKEN);
    let t3 = FakeT3::default();
    let register = || devices::register_workers(&prism, &t3, &format!("{url}/"), NOW);

    *state.lock().unwrap() = json!({"machine": "demo-mm-east", "wanted": false,
        "reason": "Prism reaches demo-mm-east through demo-mb's T3, which links it."});
    assert_eq!(
        register(),
        Ok("the workers take no session from demo-mm-east: Prism reaches demo-mm-east through demo-mb's T3, which links it.".into())
    );
    for current in [NOW + 20 * DAY, 0] {
        *state.lock().unwrap() = json!({"machine": "demo-mb", "wanted": true,
            "access": "full-access", "paired": true, "expiresAt": current});
        assert_eq!(
            register(),
            Ok("the workers' session with demo-mb is current".into())
        );
    }
    assert!(t3.issued.lock().unwrap().is_empty());

    // Due within 15 days: renewed with the access the owner paired with.
    *state.lock().unwrap() = json!({"machine": "demo-mb", "wanted": true,
        "access": "read-only", "paired": true, "expiresAt": NOW + 3 * DAY});
    assert_eq!(
        register(),
        Ok("registered the workers' session with demo-mb (read-only access)".into())
    );
    let seen = seen.lock().unwrap();
    let decision = seen
        .iter()
        .find(|s| s.path == "/oauth/mcp/decision")
        .expect("decision");
    assert_eq!(decision.body["decision"]["access"], "read-only");
    let put = seen.iter().find(|s| s.method == "PUT").expect("registered");
    assert_eq!(
        put.body,
        json!({"origin": url, "token": "mcp-token", "access": "read-only",
               "expiresAt": NOW + 2_592_000})
    );
    assert_eq!(*t3.revoked.lock().unwrap(), ["s1"]);
}

#[test]
fn notify_and_ring_send_one_notification_each() {
    let (url, seen) = serve(Arc::new(|req: &Seen| {
        match (req.method.as_str(), req.path.as_str()) {
        ("POST", "/v1/notify") => (
            202,
            json!({"machine": "demo-mb", "id": "x", "urgency": req.body["urgency"].as_str().filter(|u| !u.is_empty()).unwrap_or("normal")}).to_string(),
        ),
        _ => (404, "not found".into()),
    }
    }));
    let e = env(vec![
        ("PRISM_CLIENT_CONFIG", "".into()),
        ("PRISM_URL", url),
        ("PRISM_TOKEN", TOKEN.into()),
    ]);
    assert_eq!(
        dispatch(
            &s(&[
                "prism",
                "ring",
                "Deploy failed",
                "nixos-cluster-deploy exited 1"
            ]),
            &e
        ),
        0
    );
    assert_eq!(
        dispatch(
            &s(&[
                "prism",
                "notify",
                "--urgency=urgent",
                "--url",
                "https://ci.example/run/1",
                "CI done"
            ]),
            &e
        ),
        0
    );
    assert_eq!(dispatch(&s(&["prism", "notify", "Build done"]), &e), 0);
    let seen = seen.lock().unwrap();
    assert_eq!(seen.len(), 3);
    let body = |i: usize| {
        let mut b = seen[i].body.clone();
        assert!(!b["id"].as_str().unwrap().is_empty());
        b.as_object_mut().unwrap().remove("id");
        b
    };
    assert_eq!(seen[0].auth, format!("Bearer {TOKEN}"));
    assert_eq!(
        body(0),
        json!({"title": "Deploy failed", "body": "nixos-cluster-deploy exited 1", "url": "", "urgency": "ring"})
    );
    assert_eq!(
        body(1),
        json!({"title": "CI done", "body": "", "url": "https://ci.example/run/1", "urgency": "urgent"})
    );
    assert_eq!(body(2)["urgency"], "");
    assert_ne!(seen[0].body["id"], seen[1].body["id"]);
    drop(seen);

    // Usage errors send nothing.
    assert_eq!(dispatch(&s(&["prism", "notify"]), &e), 2);
    assert_eq!(
        dispatch(&s(&["prism", "ring", "--urgency", "silent", "x"]), &e),
        2
    );
    assert_eq!(dispatch(&s(&["prism", "notify", "--loud", "x"]), &e), 2);
    assert_eq!(dispatch(&s(&["prism", "notify", "a", "b", "c"]), &e), 2);
    assert_eq!(
        dispatch(&s(&["prism", "notify", "--urgency", "loud", "x"]), &e),
        1
    );
}
