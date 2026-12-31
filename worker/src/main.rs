use prism_worker::http::{self, AppState, router};
use prism_worker::rocky_route::{RockyRoute, valid_node};
use prism_worker::{auth, config, eprintln, leader, lease, provision};
use std::{future::IntoFuture, net::SocketAddr, path::PathBuf, sync::Arc, time::Duration};
use tokio::net::TcpListener;

/// How long open requests get to finish once the worker is told to stop;
/// the pod's termination grace period (30 s) also covers releasing the
/// leader lease (up to 6 s) and closing the replica.
const DRAIN: Duration = Duration::from_secs(10);
/// How long the replica then gets to close.
const CLOSE_WAIT: Duration = Duration::from_secs(12);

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

/// Rocky's own `tracing` events, to stderr, only when `RUST_LOG` is set
/// (e.g. `rocky_sdk=debug,rocky_tcp=debug`), with a line as each span
/// closes. Unset, nothing is installed and Rocky stays silent, as before.
fn init_tracing() {
    let Ok(filter) = tracing_subscriber::EnvFilter::try_from_env("RUST_LOG") else {
        return;
    };
    let _ = tracing_subscriber::fmt()
        .with_env_filter(filter)
        .with_span_events(tracing_subscriber::fmt::format::FmtSpan::CLOSE)
        .with_writer(std::io::stderr)
        .with_ansi(false)
        .try_init();
}

#[tokio::main]
async fn main() -> std::process::ExitCode {
    // Sends what is left of the log (up to 2 s) once it is dropped.
    #[cfg(feature = "sentry")]
    let _sentry = prism_worker::log::init();
    init_tracing();
    match run().await {
        Ok(()) => std::process::ExitCode::SUCCESS,
        Err(err) => {
            eprintln!("prism-worker: failed: {err}");
            std::process::ExitCode::FAILURE
        }
    }
}

async fn run() -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    if let Some(done) = provision::command(&std::env::args().collect::<Vec<_>>()).await {
        return done;
    }
    let rocky_bind: SocketAddr = std::env::var("PRISM_WORKER_BIND")
        .unwrap_or_else(|_| "0.0.0.0:7411".into())
        .parse()?;
    let http_bind: SocketAddr = std::env::var("PRISM_WORKER_HTTP_BIND")
        .unwrap_or_else(|_| "0.0.0.0:8080".into())
        .parse()?;
    // The internal port (the root holder's admin promotion); the cluster's
    // Service exposes it, no Ingress routes it.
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
    // wss://prism.example.org/rocky/prism-worker-0); other workers are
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

    eprintln!(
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
    let mut background = tokio::task::JoinSet::new();
    let every = std::env::var(prism_worker::rocky_status::EVERY_ENV).ok();
    match prism_worker::rocky_status::interval(every.as_deref()) {
        Some(every) => {
            background.spawn(prism_worker::rocky_status::watch(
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
    background.spawn(prism_worker::host::watch_hosts(
        Arc::clone(&client),
        None,
        prism_worker::host::NetbirdRoute::Node,
        Arc::new(|| chrono::Utc::now().timestamp()),
    ));
    background.spawn(prism_worker::device_api::keep_saving(state.clone()));
    let edge_listener = TcpListener::bind(edge_bind).await?;
    let edge = prism_worker::admin::internal_router(state.clone());
    background.spawn(async move {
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
    // A long-lived request (a Rocky WebSocket) would hold the drain open
    // past the grace period; the worker closes after DRAIN regardless.
    let mut stopping = stopping;
    tokio::select! {
        served = server.into_future() => served?,
        () = async {
            let _ = stopping.wait_for(|s| *s).await;
            tokio::time::sleep(DRAIN).await;
        } => eprintln!("prism-worker: requests still open after {DRAIN:?}; closing anyway"),
    }

    leader.shutdown().await;
    background.shutdown().await;
    provision::close(&client, CLOSE_WAIT).await;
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
    work.event_key = state.event_key.clone();
    let lease_cfg = lease::LeaseConfig::from_env(&state.node);
    Ok(leader::Leader::start_lease(work, lease_cfg)?)
}
