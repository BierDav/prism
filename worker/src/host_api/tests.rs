use super::*;
use crate::auth::{admin_token, machine_token};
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
        "david-mb",
        dir.path(),
        Config::parse("{}").expect("cfg"),
        "",
        env(&vars),
    );
    let app = host_router(
        state,
        HealthAnswer {
            machine: "david-mb".into(),
        },
    );
    let machine = machine_token(KEY, "david-tp").expect("token");
    let admin = admin_token(KEY).expect("admin");
    let netbird = Some(false);
    let local = Some(true);

    assert_eq!(
        call(&app, "GET", "/health", None, netbird).await,
        (StatusCode::OK, json!({"machine": "david-mb"}))
    );
    assert_eq!(
        call(&app, "GET", "/v1/ping", Some(&machine), netbird).await,
        (StatusCode::OK, json!({"machine": "david-tp"}))
    );
    assert_eq!(
        call(&app, "GET", "/v1/ping", None, netbird).await.0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        call(&app, "GET", "/v1/health", None, netbird).await,
        (StatusCode::OK, json!({"ok": true}))
    );
    let (status, traefik) = call(&app, "GET", "/traefik", None, netbird).await;
    assert_eq!(status, StatusCode::OK);
    assert!(traefik["http"]["routers"].is_object(), "{traefik}");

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
        ("PUT", "/v1/placement/account-limits/claude-david"),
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

/// The explicit config and the replicated fallback both work without
/// depending on the fleet files on the machine running the test.
#[tokio::test]
async fn the_host_reads_its_config_from_fleet_then_the_replica() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
        .await
        .expect("open");
    let (_, source) = published_config(&client).await.expect("defaults");
    assert_eq!(source, ConfigSource::Defaults);

    let published = json!({
        "publish": {"machines": {"david-tp": "100.64.0.7"}},
        "usage_url": "http://clickhouse.observability.svc:8123",
        "placement_log_url": "http://clickhouse.observability.svc:8123",
        "telemetry_url": "http://victoria.svc/api/v1/write",
    });
    client
        .set_setting(crate::direct::CONFIG_SETTING, &published.to_string(), 1)
        .await
        .expect("publish");
    let (cfg, source) = published_config(&client).await.expect("published");
    assert_eq!(source, ConfigSource::Published);
    assert_eq!(cfg.publish.machines["david-tp"], "100.64.0.7");
    assert!(cfg.usage_url.is_empty() && cfg.placement_log_url.is_empty());
    assert!(cfg.telemetry_url.is_empty());

    let file = dir.path().join("config.json");
    std::fs::write(
        &file,
        json!({"usage_url": "https://clickhouse.quickme.at"}).to_string(),
    )
    .expect("write");
    let vars = [("PRISM_HOST_CONFIG", file.display().to_string())];
    let (cfg, source) = host_config(&client, env(&vars)).await.expect("file");
    assert_eq!(source, ConfigSource::File(file.display().to_string()));
    assert_eq!(cfg.usage_url, "https://clickhouse.quickme.at");
    assert!(cfg.publish.machines.is_empty());
    let vars = [("PRISM_HOST_CONFIG", "/nonexistent/config.json".to_string())];
    assert!(host_config(&client, env(&vars)).await.is_err());
    client.close().await.expect("close");
}

/// The primary IPv4 address is often reachable locally even when NetBird's
/// address is routed only for other peers. UDP connect selects the address
/// without sending a packet; verify a full TCP round-trip (macOS firewalls or
/// VPN routes can accept a local SYN without delivering traffic).
fn netbird_like_address() -> Option<Ipv4Addr> {
    let socket = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.connect("192.0.2.1:9").ok()?;
    let std::net::IpAddr::V4(ip) = socket.local_addr().ok()?.ip() else {
        return None;
    };
    if ip.is_loopback() {
        return None;
    }
    let listener = std::net::TcpListener::bind((ip, 0)).ok()?;
    let addr = listener.local_addr().ok()?;
    let mut client = std::net::TcpStream::connect_timeout(&addr, Duration::from_secs(1)).ok()?;
    client.set_read_timeout(Some(Duration::from_secs(1))).ok()?;
    client.set_write_timeout(Some(Duration::from_secs(1))).ok()?;
    let (mut server, _) = listener.accept().ok()?;
    std::io::Write::write_all(&mut server, b"ok").ok()?;
    let mut buf = [0u8; 2];
    std::io::Read::read_exact(&mut client, &mut buf).ok()?;
    (buf == *b"ok").then_some(ip)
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
/// a fake ntfy), david-mb is a `prism host` serving its API on loopback and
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
        .invite(Some("prism-host-david-mb"))
        .await
        .expect("invite");
    let peers = pod0.contact().await.expect("contact");
    let vars = [
        ("PRISM_HOST_INVITATION", invitation),
        ("PRISM_HOST_PEERS", peers),
    ];
    let host = Arc::new(
        crate::host::open_replica(
            &dir.path().join("david-mb").display().to_string(),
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
        "david-mb",
        &dir.path().join("david-mb"),
        Config::parse("{}").expect("cfg"),
        "",
        env(&key_vars),
    );
    let netbird = netbird_like_address();
    let mut binds = vec![SocketAddr::from((Ipv4Addr::LOCALHOST, 0))];
    binds.extend(netbird.map(|ip| SocketAddr::from((ip, 0))));
    let served = serve_api(
        &binds,
        host_router(
            state,
            HealthAnswer {
                machine: "david-mb".into(),
            },
        ),
    )
    .await
    .expect("serve");
    let loopback = format!("http://{}", served.addrs[0]);
    // Another fleet host comes over NetBird; without such an address here,
    // over loopback (the admin check below then needs one and is skipped).
    let remote = match served.addrs.get(1) {
        Some(addr) => format!("http://{addr}"),
        None => {
            eprintln!("no non-loopback IPv4 address here: the remote calls use loopback");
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
                "cluster_machine": "david-server",
                "machines": {"david-server": {"t3_url": t3_url}},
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
    let token = machine_token(KEY, "ccs-oracle-1").expect("token");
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
    assert_eq!(ping, json!({"machine": "ccs-oracle-1"}));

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
        ("ccs-oracle-1", "nightly-backup")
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

    // The admin routes: refused over the NetBird-like address, answered on
    // loopback.
    let admin = admin_token(KEY).expect("admin");
    if served.addrs.len() > 1 {
        let res = http
            .get(format!("{remote}/v1/machines"))
            .header("X-Forwarded-For", "127.0.0.1")
            .bearer_auth(&admin)
            .send()
            .await
            .expect("machines");
        assert_eq!(res.status(), reqwest::StatusCode::FORBIDDEN);
        let body: Value = res.json().await.expect("json");
        assert_eq!(body["code"], "loopback_only");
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
        assert_eq!(health, json!({"machine": "david-mb"}));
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
