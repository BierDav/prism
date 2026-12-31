use super::*;
use crate::auth::{admin_token, machine_token};
use crate::host::{HealthAnswer, health_router};
use crate::testutil::{FakeNtfy, FakeT3, serve};
use axum::body::Body;
use axum::http::Request as HttpRequest;
use http_body_util::BodyExt;
use serde_json::Value;
use std::net::Ipv4Addr;
use std::time::Duration;
use tower::ServiceExt;

const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";

fn env<'a>(vars: &'a [(&'a str, String)]) -> impl Fn(&str) -> Option<String> + Copy + use<'a> {
    move |k: &str| vars.iter().find(|(n, _)| *n == k).map(|(_, v)| v.clone())
}

async fn call(
    app: &Router,
    method: &str,
    uri: &str,
    token: Option<&str>,
    loopback: Option<bool>,
) -> (StatusCode, Value) {
    let mut req = HttpRequest::builder().method(method).uri(uri);
    if let Some(t) = token {
        req = req.header("authorization", format!("Bearer {t}"));
    }
    let mut req = req.body(Body::empty()).expect("request");
    if let Some(allowed) = loopback {
        req.extensions_mut()
            .insert(ConnectInfo(LoopbackConnection { allowed }));
    }
    let res = app.clone().oneshot(req).await.expect("response");
    let status = res.status();
    let bytes = res.into_body().collect().await.expect("body").to_bytes();
    (
        status,
        serde_json::from_slice(&bytes)
            .unwrap_or(Value::String(String::from_utf8_lossy(&bytes).into_owned())),
    )
}

/// The host's router: `/health` as before, the public API to any peer, the
/// admin routes to a loopback peer only, and none of the worker-only routes.
#[tokio::test]
async fn the_host_serves_the_api_to_everyone_and_admin_to_loopback_only() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = Arc::new(
        PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
            .await
            .expect("open"),
    );
    let key = String::from_utf8(KEY.to_vec()).expect("utf8");
    let vars = [("PRISM_EVENT_KEY", key)];
    let state = host_state(
        Arc::clone(&client),
        "demo-mb",
        dir.path(),
        Config::parse("{}").expect("cfg"),
        "",
        env(&vars),
    );
    let app = host_router(state, HealthAnswer::shared("demo-mb"));
    let machine = machine_token(KEY, "demo-tp").expect("token");
    let admin = admin_token(KEY).expect("admin");
    let netbird = Some(false);
    let local = Some(true);

    assert_eq!(
        call(&app, "GET", "/health", None, netbird).await,
        (StatusCode::OK, json!({"machine": "demo-mb"}))
    );
    assert_eq!(
        call(&app, "GET", "/v1/ping", Some(&machine), netbird).await,
        (StatusCode::OK, json!({"machine": "demo-tp"}))
    );
    assert_eq!(
        call(&app, "GET", "/v1/ping", None, netbird).await.0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        call(&app, "GET", "/v1/health", None, netbird).await,
        (StatusCode::OK, json!({"ok": true}))
    );
    // /traefik, edge Traefik's provider for `prism publish` and the micro
    // apps, is gone with them.
    for peer in [netbird, local] {
        assert_eq!(
            call(&app, "GET", "/traefik", None, peer).await.0,
            StatusCode::NOT_FOUND
        );
    }

    // Admin routes: refused to a NetBird peer even with the admin token, and
    // to a request that carries no peer; answered on loopback.
    for (method, uri) in [
        ("GET", "/v1/machines"),
        ("GET", "/v1/rocky/contact"),
        ("POST", "/v1/rocky/peers"),
        ("GET", "/v1/rocky/members"),
        ("POST", "/v1/rocky/unlink"),
        ("GET", "/v1/rocky/link-requests"),
        ("POST", "/v1/rocky/approve-link"),
        ("GET", "/v1/rocky/admins"),
        ("POST", "/v1/rocky/admins"),
        ("POST", "/v1/rocky/invite"),
        ("POST", "/v1/t3/pair"),
        ("POST", "/v1/t3/unpair"),
    ] {
        let (status, body) = call(&app, method, uri, Some(&admin), netbird).await;
        assert_eq!(status, StatusCode::FORBIDDEN, "{method} {uri}");
        assert_eq!(body["code"], "loopback_only", "{method} {uri}");
        assert_eq!(
            call(&app, method, uri, Some(&admin), None).await.0,
            StatusCode::FORBIDDEN,
            "{method} {uri} without a peer"
        );
    }
    assert_eq!(
        call(&app, "GET", "/v1/machines", Some(&admin), local)
            .await
            .0,
        StatusCode::OK
    );
    assert_eq!(
        call(&app, "GET", "/v1/machines", Some(&machine), local)
            .await
            .0,
        StatusCode::UNAUTHORIZED,
        "loopback still needs the admin token"
    );
    // The worker-only routes aren't there.
    for (method, uri) in [
        ("GET", "/rocky/prism-worker-0"),
        ("POST", "/alerts/cluster"),
        ("GET", "/ready"),
    ] {
        assert_eq!(
            call(&app, method, uri, None, local).await.0,
            StatusCode::NOT_FOUND,
            "{method} {uri}"
        );
    }
    drop(app);
    Arc::try_unwrap(client)
        .ok()
        .expect("one holder")
        .close()
        .await
        .expect("close");
}

#[tokio::test]
async fn host_alertmanager_webhook_requires_its_configured_token() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = Arc::new(
        PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open"),
    );
    let vars = [("PRISM_ALERTS_TOKEN", "hook".to_owned())];
    let state = host_state(
        Arc::clone(&client),
        "demo-server",
        dir.path(),
        Config::default(),
        "",
        env(&vars),
    );
    let app = host_router(state, HealthAnswer::shared("demo-server"));
    for (token, expected) in [
        (None, StatusCode::UNAUTHORIZED),
        (Some("wrong"), StatusCode::UNAUTHORIZED),
        (Some("hook"), StatusCode::OK),
    ] {
        let body = json!({"status": "firing", "alerts": [{
            "labels": {"alertname": "PodCrashLooping", "pod": "x"},
            "startsAt": "2026-11-21T10:00:00Z"
        }]})
        .to_string();
        let mut request = HttpRequest::builder()
            .method("POST")
            .uri("/alerts/cluster")
            .header("content-type", "application/json")
            .header("content-length", body.len().to_string());
        if let Some(token) = token {
            request = request.header("authorization", format!("Bearer {token}"));
        }
        let response = app
            .clone()
            .oneshot(request.body(Body::from(body)).expect("request"))
            .await
            .expect("webhook response");
        assert_eq!(response.status(), expected);
    }
    let alerts = client
        .list_alerts(rocky_prism::AlertFilter::Open)
        .await
        .expect("list alerts");
    assert_eq!(alerts.len(), 1);
    drop(app);
    Arc::try_unwrap(client)
        .ok()
        .expect("one holder")
        .close()
        .await
        .expect("close");
}

/// Fleet PR review finding 9: a dev host has no event key, but its agents (the
/// Prism SDK) call its loopback API with the host's own machine token. The
/// host takes exactly that token as itself, refuses every other one, and
/// ignores a configured token issued for another machine.
#[tokio::test]
async fn a_host_takes_its_own_machine_token_without_the_event_key() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = Arc::new(
        PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
            .await
            .expect("open"),
    );
    let own = machine_token(KEY, "demo-mb").expect("token");
    let other = machine_token(KEY, "demo-tp").expect("token");
    let cfg = || {
        Config::parse(
            r#"{"publish": {"machines": {"demo-mb": "100.64.0.1", "demo-tp": "100.64.0.2"}}}"#,
        )
        .expect("cfg")
    };
    let router = |vars: &[(&str, String)]| {
        host_router(
            host_state(
                Arc::clone(&client),
                "demo-mb",
                dir.path(),
                cfg(),
                "",
                env(vars),
            ),
            HealthAnswer::shared("demo-mb"),
        )
    };
    let local = Some(true);

    let app = router(&[("PRISM_HOST_MACHINE_TOKEN", own.clone())]);
    assert_eq!(
        call(&app, "GET", "/v1/ping", Some(&own), local).await,
        (StatusCode::OK, json!({"machine": "demo-mb"}))
    );
    // A dev-host route (the SDK's status) gets past authorization as this host.
    assert_eq!(
        call(&app, "GET", "/v1/threads/t1/status", Some(&own), local)
            .await
            .0,
        StatusCode::NOT_FOUND
    );
    for token in [Some(other.as_str()), Some("demo-mb.00"), Some(""), None] {
        assert_eq!(
            call(&app, "GET", "/v1/ping", token, local).await.0,
            StatusCode::UNAUTHORIZED,
            "{token:?}"
        );
        assert_eq!(
            call(&app, "GET", "/v1/threads/t1/status", token, local)
                .await
                .0,
            StatusCode::UNAUTHORIZED,
            "{token:?}"
        );
    }
    drop(app);

    // Another machine's token configured as this host's: ignored, so nothing
    // can verify a machine token (503), and it never becomes demo-tp.
    let app = router(&[("PRISM_HOST_MACHINE_TOKEN", other.clone())]);
    assert_eq!(
        call(&app, "GET", "/v1/ping", Some(&other), local).await.0,
        StatusCode::SERVICE_UNAVAILABLE
    );
    drop(app);

    // With the event key as well, other machines' tokens verify as before.
    let key = String::from_utf8(KEY.to_vec()).expect("utf8");
    let app = router(&[
        ("PRISM_HOST_MACHINE_TOKEN", own.clone()),
        ("PRISM_EVENT_KEY", key),
    ]);
    assert_eq!(
        call(&app, "GET", "/v1/ping", Some(&other), local).await,
        (StatusCode::OK, json!({"machine": "demo-tp"}))
    );
    assert_eq!(
        call(&app, "GET", "/v1/ping", Some(&own), local).await,
        (StatusCode::OK, json!({"machine": "demo-mb"}))
    );
    drop(app);
    Arc::try_unwrap(client)
        .ok()
        .expect("one holder")
        .close()
        .await
        .expect("close");
}

/// Review finding 1: only fleet's local file configures a host. A config
/// some replica published in `settings` (it could name any publisher or
/// dev host) is never read: without the file every configured
/// feature is off, and an APK upload with a machine token the replicated
/// config would allow is refused.
#[tokio::test]
async fn the_host_reads_its_config_from_fleet_only() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = Arc::new(
        PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
            .await
            .expect("open"),
    );
    let published = json!({
        "android_publishers": ["demo-tp"],
        "publish": {"machines": {"demo-tp": "100.64.0.7"}},
        "devices": {"phone": {"key": "ssh-ed25519 AAAA"}},
        "metrics_url": "http://clickhouse.observability.svc:8123",
    });
    client
        .set_setting(crate::direct::CONFIG_SETTING, &published.to_string(), 1)
        .await
        .expect("publish");

    let file = dir.path().join("config.json");
    std::fs::write(
        &file,
        json!({"metrics_url": "https://clickhouse.example.org"}).to_string(),
    )
    .expect("write");
    let vars = [("PRISM_HOST_CONFIG", file.display().to_string())];
    let (cfg, source) = host_config(env(&vars)).expect("file");
    assert_eq!(source, ConfigSource::File(file.display().to_string()));
    assert_eq!(cfg.metrics_url, "https://clickhouse.example.org");
    assert!(cfg.dev_hosts.is_empty() && cfg.android_publishers.is_empty());
    let vars = [("PRISM_HOST_CONFIG", "/nonexistent/config.json".to_string())];
    assert!(host_config(env(&vars)).is_err());
    if !Path::new(DEFAULT_HOST_CONFIG).exists() {
        let (cfg, source) = host_config(env(&[])).expect("defaults");
        assert_eq!(source, ConfigSource::Defaults);
        assert!(cfg.android_publishers.is_empty() && cfg.devices.is_empty());
        assert!(cfg.dev_hosts.is_empty() && cfg.metrics_url.is_empty());
    }

    // A host without the file: demo-tp's upload is refused, although the
    // replicated config names it a publisher.
    let key = String::from_utf8(KEY.to_vec()).expect("utf8");
    let key_vars = [("PRISM_EVENT_KEY", key)];
    let app = host_router(
        host_state(
            Arc::clone(&client),
            "demo-mm-east",
            dir.path(),
            Config::parse("{}").expect("defaults"),
            "",
            env(&key_vars),
        ),
        HealthAnswer::shared("demo-mm-east"),
    );
    let tp = machine_token(KEY, "demo-tp").expect("token");
    let (status, _) = call(
        &app,
        "PUT",
        "/v1/android/release?versionCode=1&sha256=00",
        Some(&tp),
        Some(false),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    drop(app);
    Arc::try_unwrap(client)
        .ok()
        .expect("one holder")
        .close()
        .await
        .expect("close");
}

/// A non-loopback IPv4 address of this machine that a TCP round-trip over
/// it works on, as a NetBird address does for the host's peers: the first
/// interface address that passes (a macOS firewall or a VPN route may
/// accept a local SYN without delivering anything), else why none did.
fn netbird_like_address() -> Result<Ipv4Addr, String> {
    let mut tried = Vec::new();
    for ip in interface_addresses() {
        match round_trip(ip) {
            Ok(()) => return Ok(ip),
            Err(err) => tried.push(format!("{ip}: {err}")),
        }
    }
    Err(if tried.is_empty() {
        "this machine has no non-loopback IPv4 address".into()
    } else {
        format!("no TCP round-trip over {}", tried.join("; "))
    })
}

fn interface_addresses() -> Vec<Ipv4Addr> {
    let mut out = Vec::new();
    // SAFETY: getifaddrs' list is read and freed here only.
    unsafe {
        let mut head: *mut libc::ifaddrs = std::ptr::null_mut();
        if libc::getifaddrs(&mut head) != 0 {
            return out;
        }
        let mut cur = head;
        while !cur.is_null() {
            let ifa = &*cur;
            if !ifa.ifa_addr.is_null() && i32::from((*ifa.ifa_addr).sa_family) == libc::AF_INET {
                let sin = &*(ifa.ifa_addr as *const libc::sockaddr_in);
                let ip = Ipv4Addr::from(u32::from_be(sin.sin_addr.s_addr));
                if !ip.is_loopback() && !ip.is_unspecified() && !out.contains(&ip) {
                    out.push(ip);
                }
            }
            cur = ifa.ifa_next;
        }
        libc::freeifaddrs(head);
    }
    out
}

fn round_trip(ip: Ipv4Addr) -> std::io::Result<()> {
    let listener = std::net::TcpListener::bind((ip, 0))?;
    let addr = listener.local_addr()?;
    let mut client = std::net::TcpStream::connect_timeout(&addr, Duration::from_secs(1))?;
    client.set_read_timeout(Some(Duration::from_secs(1)))?;
    client.set_write_timeout(Some(Duration::from_secs(1)))?;
    // The connect can succeed while the connection never reaches the
    // listener, so a blocking accept would wait forever: give it a deadline.
    listener.set_nonblocking(true)?;
    let deadline = std::time::Instant::now() + Duration::from_secs(1);
    let mut server = loop {
        match listener.accept() {
            Ok((server, _)) => break server,
            Err(err) if err.kind() == std::io::ErrorKind::WouldBlock => {
                if std::time::Instant::now() >= deadline {
                    return Err(std::io::Error::new(
                        std::io::ErrorKind::TimedOut,
                        "connected, but the listener never accepted",
                    ));
                }
                std::thread::sleep(Duration::from_millis(10));
            }
            Err(err) => return Err(err),
        }
    };
    server.set_nonblocking(false)?;
    server.set_write_timeout(Some(Duration::from_secs(1)))?;
    std::io::Write::write_all(&mut server, b"ok")?;
    let mut buf = [0u8; 2];
    std::io::Read::read_exact(&mut client, &mut buf)?;
    if buf == *b"ok" {
        Ok(())
    } else {
        Err(std::io::Error::other("garbled"))
    }
}

async fn wait_until<F, Fut>(what: &str, mut done: F)
where
    F: FnMut() -> Fut,
    Fut: std::future::Future<Output = bool>,
{
    let deadline = std::time::Instant::now() + Duration::from_secs(120);
    while !done().await {
        assert!(
            std::time::Instant::now() < deadline,
            "timed out waiting for {what}"
        );
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
}

/// Slice 2b step 3's acceptance, on this machine: pod 0 leads (it pushes to
/// a fake ntfy), demo-mb is a `prism host` serving its API on loopback and
/// on a NetBird-like address. Over the NetBird-like address, as another
/// fleet host would: `prism ping`'s call, then `prism run`'s failing report,
/// which the leader numbers and pushes, then its passing one, which ends
/// the alert with a second push. The admin routes answer there with 403,
/// and on loopback.
#[tokio::test(flavor = "multi_thread")]
async fn a_host_takes_the_machines_checks_and_the_leader_pushes_them() {
    let dir = tempfile::tempdir().expect("tempdir");
    let (a, b) = (
        rocky_tcp::Options::new(([127, 0, 0, 1], 0).into())
            .start()
            .await
            .expect("loopback"),
        rocky_tcp::Options::new(([127, 0, 0, 1], 0).into())
            .start()
            .await
            .expect("loopback"),
    );
    let pod0 = Arc::new(
        PrismClient::open_or_create(
            dir.path().join("pod0").display().to_string(),
            rocky_sdk::Network::Borrowed(a.transport()).into(),
        )
        .await
        .expect("create"),
    );
    let invitation = pod0
        .invite(Some("prism-host-demo-mb"))
        .await
        .expect("invite");
    let peers = pod0.contact().await.expect("contact");
    let vars = [
        ("PRISM_HOST_INVITATION", invitation),
        ("PRISM_HOST_PEERS", peers),
    ];
    let host = Arc::new(
        crate::host::open_replica(
            &dir.path().join("demo-mb").display().to_string(),
            rocky_sdk::Network::Borrowed(b.transport()),
            env(&vars),
        )
        .await
        .expect("join"),
    );
    pod0.add_peers(vec![host.contact().await.expect("contact")])
        .await
        .expect("peers");

    // The host's API.
    let key = String::from_utf8(KEY.to_vec()).expect("utf8");
    let key_vars = [("PRISM_EVENT_KEY", key)];
    let state = host_state(
        Arc::clone(&host),
        "demo-mb",
        &dir.path().join("demo-mb"),
        Config::parse("{}").expect("cfg"),
        "",
        env(&key_vars),
    );
    let netbird = netbird_like_address();
    let mut binds = vec![SocketAddr::from((Ipv4Addr::LOCALHOST, 0))];
    binds.extend(netbird.iter().map(|ip| SocketAddr::from((*ip, 0))));
    let answer = HealthAnswer::shared("demo-mb");
    let served = serve_api(
        &binds,
        host_router(state, answer.clone()),
        health_router(answer),
    )
    .await
    .expect("serve");
    let loopback = format!("http://{}", served.addrs[0]);
    // Another fleet host comes over NetBird; without such an address here,
    // over loopback, and the real-socket admin refusal below is skipped,
    // which the output says.
    let remote = match served.addrs.get(1) {
        Some(addr) => format!("http://{addr}"),
        None => {
            eprintln!(
                "SKIPPED: the real-socket admin refusal over a non-loopback address ({}); \
                 the remote calls use loopback",
                netbird.as_ref().err().map_or("", String::as_str)
            );
            loopback.clone()
        }
    };

    // The leader: pod 0, pushing to a fake ntfy.
    let ntfy = FakeNtfy::default();
    let ntfy_url = serve(ntfy.router()).await;
    let t3 = FakeT3::default();
    let t3_url = serve(t3.router()).await;
    let cfg = Arc::new(
        Config::parse(
            &json!({
                "push": {"url": ntfy_url, "topic": "prism-test"},
                "cluster_machine": "demo-server",
                "machines": {"demo-server": {"t3_url": t3_url}},
            })
            .to_string(),
        )
        .expect("config"),
    );
    let secrets: crate::t3::Secrets = Arc::new(|name: &str| match name {
        "PRISM_PUSH_TOKEN" => Some("push-token".into()),
        "T3_ACCESS_TOKEN" => Some("t3-token".into()),
        _ => None,
    });
    let leader =
        crate::leader::LeaderWork::new(Arc::clone(&pod0), cfg, "prism-worker-0".into(), secrets);

    let http = reqwest::Client::builder()
        .no_proxy()
        .pool_max_idle_per_host(0)
        .timeout(Duration::from_secs(5))
        .build()
        .expect("client");
    let token = machine_token(KEY, "cloud-node-1").expect("token");
    // prism ping
    let ping: Value = http
        .get(format!("{remote}/v1/ping"))
        .bearer_auth(&token)
        .send()
        .await
        .expect("ping")
        .json()
        .await
        .expect("json");
    assert_eq!(ping, json!({"machine": "cloud-node-1"}));

    // prism run nightly-backup -- false
    let report = |status: &str| {
        let body = json!({
            "check": "nightly-backup", "status": status, "command": "false",
            "exit_code": if status == "failed" { 1 } else { 0 },
        });
        http.post(format!("{remote}/v1/events"))
            .bearer_auth(&token)
            .json(&body)
            .send()
    };
    let res = report("failed").await.expect("report");
    assert_eq!(res.status(), reqwest::StatusCode::ACCEPTED);
    let answer: Value = res.json().await.expect("json");
    assert_eq!(answer["state"], "firing");
    let pushed = |tag: &'static str| {
        let ntfy = ntfy.clone();
        move || {
            ntfy.posts.lock().expect("posts").iter().any(|(_, p)| {
                p["tags"]
                    .as_array()
                    .is_some_and(|t| t.contains(&json!(tag)))
            })
        }
    };
    let fired = pushed("alert-firing");
    wait_until("the leader numbers and pushes the failed check", || {
        let leader = &leader;
        let fired = &fired;
        async move {
            leader.tick().await.expect("tick");
            fired()
        }
    })
    .await;
    let open = pod0
        .list_alerts(rocky_prism::AlertFilter::Open)
        .await
        .expect("alerts");
    assert_eq!(open.len(), 1);
    assert_eq!(
        (open[0].host.as_str(), open[0].check.as_str()),
        ("cloud-node-1", "nightly-backup")
    );
    assert!(open[0].id > 0, "numbered");

    // prism run nightly-backup -- true
    let res = report("ok").await.expect("report");
    assert_eq!(res.status(), reqwest::StatusCode::ACCEPTED);
    let answer: Value = res.json().await.expect("json");
    assert_eq!(answer["state"], "resolved");
    let ended = pushed("alert-ended");
    wait_until("the leader pushes the end", || {
        let leader = &leader;
        let ended = &ended;
        async move {
            leader.tick().await.expect("tick");
            ended()
        }
    })
    .await;
    assert!(
        pod0.list_alerts(rocky_prism::AlertFilter::Open)
            .await
            .expect("alerts")
            .is_empty()
    );
    assert_eq!(ntfy.posts.lock().expect("posts").len(), 2, "one push each");

    // The admin routes: refused over the NetBird-like address, whenever
    // this machine has one, even claiming to be forwarded from loopback;
    // answered on loopback.
    let admin = admin_token(KEY).expect("admin");
    if netbird.is_ok() {
        for (method, path) in [
            (reqwest::Method::GET, "/v1/machines"),
            (reqwest::Method::POST, "/v1/rocky/invite"),
        ] {
            let res = http
                .request(method.clone(), format!("{remote}{path}"))
                .header("X-Forwarded-For", "127.0.0.1")
                .header("Forwarded", "for=127.0.0.1")
                .bearer_auth(&admin)
                .send()
                .await
                .expect("admin call");
            assert_eq!(
                res.status(),
                reqwest::StatusCode::FORBIDDEN,
                "{method} {path}"
            );
            let body: Value = res.json().await.expect("json");
            assert_eq!(body["code"], "loopback_only", "{method} {path}: {body}");
        }
        eprintln!("checked: admin routes refused over {remote} on a real socket");
    }
    let res = http
        .get(format!("{loopback}/v1/machines"))
        .bearer_auth(&admin)
        .send()
        .await
        .expect("machines");
    assert_eq!(res.status(), reqwest::StatusCode::OK);
    // /health still answers who the host is, on both.
    for base in [&loopback, &remote] {
        let health: Value = http
            .get(format!("{base}/health"))
            .send()
            .await
            .expect("health")
            .json()
            .await
            .expect("json");
        assert_eq!(health, json!({"machine": "demo-mb"}));
    }

    drop(http);
    served.task.abort();
    let _ = served.task.await;
    drop(leader);
    wait_until("the API connections to close", || async {
        Arc::strong_count(&host) == 1
    })
    .await;
    for client in [host, pod0] {
        Arc::try_unwrap(client)
            .ok()
            .expect("one holder")
            .close()
            .await
            .expect("close");
    }
    a.close().await;
    b.close().await;
}
