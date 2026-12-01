use prism_worker::http::{self, AppState, router};
use prism_worker::rocky_route::{RockyRoute, valid_node};
use prism_worker::{auth, config, leader, lease, provision};
use std::{future::IntoFuture, net::SocketAddr, path::PathBuf, sync::Arc, time::Duration};
use tokio::net::TcpListener;

/// How long open requests get to finish once the worker is told to stop;
/// the pod's termination grace period (30 s) also covers closing the replica.
const DRAIN: Duration = Duration::from_secs(10);

/// SIGTERM (Kubernetes) or Ctrl-C.
async fn shutdown_signal() {
    let mut term = match tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
        Ok(term) => term,
        Err(err) => {
            eprintln!("prism-worker: no SIGTERM handler ({err}); stopping on Ctrl-C only");
            let _ = tokio::signal::ctrl_c().await;
            return;
        }
    };
    tokio::select! {
        _ = tokio::signal::ctrl_c() => {}
        _ = term.recv() => {}
    }
    eprintln!("prism-worker: stopping");
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    if let Some(done) = provision::command(&std::env::args().collect::<Vec<_>>()).await {
        return done;
    }
    let rocky_bind: SocketAddr = std::env::var("PRISM_WORKER_BIND")
        .unwrap_or_else(|_| "0.0.0.0:7411".into())
        .parse()?;
    let http_bind: SocketAddr = std::env::var("PRISM_WORKER_HTTP_BIND")
        .unwrap_or_else(|_| "0.0.0.0:8080".into())
        .parse()?;
    // The internal port edge Traefik polls for the publications' routes;
    // the cluster's Service exposes it, no Ingress routes it.
    let edge_bind: SocketAddr = std::env::var("PRISM_WORKER_EDGE_BIND")
        .unwrap_or_else(|_| "0.0.0.0:8081".into())
        .parse()?;
    let data_dir = std::env::var("PRISM_WORKER_DATA").unwrap_or_else(|_| "./local/prism".into());
    let event_key = auth::secret("PRISM_EVENT_KEY").map(String::into_bytes);

    // This worker's node name: the StatefulSet pod name in the cluster.
    let node = std::env::var("PRISM_WORKER_NODE")
        .or_else(|_| std::env::var("HOSTNAME"))
        .unwrap_or_else(|_| "local".into());
    if !valid_node(&node) {
        return Err(format!("node name {node:?} is not a DNS label").into());
    }
    // Phones and Macs reach `<PRISM_WORKER_PUBLIC_URL>/<node>` (e.g.
    // wss://prism.quickme.at/rocky/prism-worker-0); other workers are
    // `<node>.<PRISM_WORKER_PEER_DOMAIN>` on the plain rocky-tcp port.
    let advertise = std::env::var("PRISM_WORKER_ADVERTISE").ok().or_else(|| {
        std::env::var("PRISM_WORKER_PUBLIC_URL")
            .ok()
            .map(|base| format!("{}/{node}", base.trim_end_matches('/')))
    });
    // Absolute (trailing dot), so the resolver's search list can't redirect it.
    let peer_domain = std::env::var("PRISM_WORKER_PEER_DOMAIN")
        .ok()
        .map(|domain| domain.trim_end_matches('.').to_owned());
    let rocky_port = rocky_bind.port();
    let http_port = http_bind.port();
    let peer_http: http::PeerHttp = {
        let peer_domain = peer_domain.clone();
        Arc::new(move |other: &str| {
            peer_domain
                .as_ref()
                .map(|domain| format!("http://{other}.{domain}.:{http_port}"))
        })
    };

    let mut options = rocky_tcp::Options::new(rocky_bind);
    if let Some(advertise) = advertise {
        options = options.advertise(advertise);
    }
    let attachment = options.start().await?;
    let transport = attachment.transport();
    let network = rocky_sdk::Network::Borrowed(Arc::clone(&transport));

    let client = Arc::new(provision::open(data_dir.clone(), network).await?);
    let listener = TcpListener::bind(http_bind).await?;

    println!(
        "prism-worker: Rocky over TCP at {}, HTTP at {}, data at {}",
        transport.address().await?.as_deref().unwrap_or("none"),
        listener.local_addr()?,
        data_dir,
    );

    let route = RockyRoute {
        node,
        attachment: attachment.clone(),
        forward: Arc::new(move |other| {
            peer_domain
                .as_ref()
                .map(|domain| format!("{other}.{domain}.:{rocky_port}"))
        }),
    };
    let every = std::env::var(prism_worker::rocky_status::EVERY_ENV).ok();
    match prism_worker::rocky_status::interval(every.as_deref()) {
        Some(every) => {
            tokio::spawn(prism_worker::rocky_status::watch(
                Arc::clone(&client),
                PathBuf::from(&data_dir),
                every,
            ));
        }
        None => eprintln!("prism-worker: Rocky status checks are off"),
    }
    let cfg = Arc::new(config::Config::load_from_env()?);
    let mut state = AppState::new(Arc::clone(&client), event_key);
    state.secrets = auth::configured_secrets(&cfg, false);
    let mut state = state
        .with_node(route.node.clone())
        .with_peer_http(peer_http)
        .with_rocky(route)
        .with_config(cfg)
        .with_data_dir(data_dir.into())
        .with_alerts_token(auth::secret("PRISM_ALERTS_TOKEN"));
    let leader = start_leader(&state)?;
    state.mesh_health = leader.health.clone();
    // The `prism host` mesh: probe every registered host's /health (kept in
    // memory, never written) and add its contact as a peer. A pod reaches
    // NetBird through its node, not an interface of its own.
    tokio::spawn(prism_worker::host::watch_hosts(
        Arc::clone(&client),
        String::new(),
        prism_worker::host::NetbirdRoute::Node,
        Arc::new(|| chrono::Utc::now().timestamp()),
    ));
    let usage_task = state.usage.as_ref().map(|source| {
        let source = Arc::clone(source);
        tokio::spawn(async move { source.observe().await })
    });
    let edge_listener = TcpListener::bind(edge_bind).await?;
    let edge = prism_worker::publications::edge_router(state.clone());
    tokio::spawn(async move {
        if let Err(err) = axum::serve(edge_listener, edge).await {
            eprintln!("prism-worker: the edge port stopped: {err}");
        }
    });
    let app = router(state.with_eligibility(leader.eligible.clone()));
    // Kubernetes stops the pod with SIGTERM; as PID 1 the worker gets no
    // default handler for it, and without one it waits out the grace period
    // and is killed before it closes the replica.
    let (stop, stopping) = tokio::sync::watch::channel(false);
    tokio::spawn(async move {
        shutdown_signal().await;
        let _ = stop.send(true);
    });
    let server = axum::serve(listener, app).with_graceful_shutdown({
        let mut stopping = stopping.clone();
        async move {
            let _ = stopping.wait_for(|s| *s).await;
        }
    });
    // A long-lived request (a placement stream) would hold the drain open
    // past the grace period; the worker closes after DRAIN regardless.
    let mut stopping = stopping;
    tokio::select! {
        served = server.into_future() => served?,
        () = async {
            let _ = stopping.wait_for(|s| *s).await;
            tokio::time::sleep(DRAIN).await;
        } => eprintln!("prism-worker: requests still open after {DRAIN:?}; closing anyway"),
    }

    if let Some(task) = usage_task {
        task.abort();
    }
    leader.shutdown().await;
    if let Ok(client) = Arc::try_unwrap(client) {
        let _ = client.close().await;
    }
    attachment.close().await;
    Ok(())
}

fn start_leader(
    state: &AppState,
) -> Result<leader::Leader, Box<dyn std::error::Error + Send + Sync>> {
    let mut work = leader::LeaderWork::new(
        Arc::clone(&state.client),
        Arc::clone(&state.cfg),
        state.node.clone(),
        Arc::clone(&state.secrets),
    );
    work.usage = state.usage.clone();
    if !work.cfg.mesh_leader {
        let lease_cfg = lease::LeaseConfig::from_env(&state.node);
        return Ok(leader::Leader::start_lease(work, lease_cfg)?);
    }
    // A standalone worker without an explicit mesh roster keeps serving
    // local work without waiting for the production deployment's peers.
    if work.cfg.mesh_precedence.is_empty()
        && state
            .peer_http
            .as_ref()
            .and_then(|peer| peer(&state.node))
            .is_none()
        && !config::WORKER_NAMES.contains(&state.node.as_str())
    {
        Arc::make_mut(&mut work.cfg).mesh_precedence = vec![state.node.clone()];
    }
    let peer = state.peer_http.clone();
    Ok(leader::Leader::start(
        work,
        Arc::new(move |node| {
            peer.as_ref()
                .and_then(|peer| peer(node))
                .map(|url| format!("{url}/health"))
        }),
    ))
}
