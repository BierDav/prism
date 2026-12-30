//! prism-ereader: Prism on the owner's e-reader (a jailbroken Kindle).
//!
//! It holds the e-reader's own replica of Prism's Rocky database, enrolled
//! like a Mac's from a provisioning fleet writes for it, and answers the
//! part of the Prism API the KOReader plugin uses (`routes.rs`) on a
//! loopback port, from that replica, as the apps' `Replica.call` does
//! (rocky-prism-ffi). The plugin (ereader/koreader/) is the screen; this is
//! the data. docs/ereader.md has the whole picture.
//!
//! ```text
//! prism-ereader --config /var/local/prism/config.json
//! ```

mod config;
mod routes;
mod server;

use std::process::ExitCode;
use std::sync::Arc;
use std::time::Duration;

use config::Config;
use rocky_prism_ffi::Replica;
use server::App;

/// How long to wait before opening the replica again after a failure (no
/// network yet at boot, the workers unreachable on the first join).
const RETRY: Duration = Duration::from_secs(30);

fn main() -> ExitCode {
    let mut args = std::env::args().skip(1);
    let path = match (args.next().as_deref(), args.next(), args.next()) {
        (Some("--config"), Some(path), None) => path,
        _ => {
            eprintln!("usage: prism-ereader --config FILE");
            return ExitCode::from(2);
        }
    };
    let config = match Config::load(&path) {
        Ok(config) => config,
        Err(err) => {
            eprintln!("prism-ereader: {path}: {err}");
            return ExitCode::from(2);
        }
    };
    let runtime = match tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
    {
        Ok(runtime) => runtime,
        Err(err) => {
            eprintln!("prism-ereader: starting tokio: {err}");
            return ExitCode::FAILURE;
        }
    };
    match runtime.block_on(run(config)) {
        Ok(()) => ExitCode::SUCCESS,
        Err(err) => {
            eprintln!("prism-ereader: {err}");
            ExitCode::FAILURE
        }
    }
}

async fn run(config: Config) -> Result<(), String> {
    let listener = tokio::net::TcpListener::bind(config.listen)
        .await
        .map_err(|err| format!("listening on {}: {err}", config.listen))?;
    eprintln!(
        "prism-ereader: {} on http://{}",
        config.device, config.listen
    );

    let app = Arc::new(App::new(&config));
    let opener = tokio::spawn(open(config, Arc::clone(&app)));

    let served = axum::serve(listener, server::router(Arc::clone(&app)))
        .with_graceful_shutdown(shutdown())
        .await;
    opener.abort();
    if let Some(replica) = app.replica()
        && let Err(err) = replica.shutdown().await
    {
        eprintln!("prism-ereader: closing the replica: {err}");
    }
    served.map_err(|err| format!("serving: {err}"))
}

/// Opens the replica, again every [`RETRY`] until it opens: until then the
/// API answers 503 and the plugin says Prism is starting.
async fn open(config: Config, app: Arc<App>) {
    loop {
        match open_once(&config).await {
            Ok(replica) => {
                eprintln!("prism-ereader: the replica is open");
                app.set_replica(replica);
                return;
            }
            Err(err) => {
                eprintln!("prism-ereader: opening the replica: {err}; again in {RETRY:?}");
                app.set_starting_error(err);
                tokio::time::sleep(RETRY).await;
            }
        }
    }
}

async fn open_once(config: &Config) -> Result<Arc<Replica>, String> {
    let provisioning = std::fs::read_to_string(&config.provisioning_file)
        .map_err(|err| format!("{}: {err}", config.provisioning_file))?;
    let provisioning = provisioning.trim();
    if provisioning.is_empty() {
        return Err(format!("{} is empty", config.provisioning_file));
    }
    let read = |file: &str| match file {
        "" => Ok(String::new()),
        file => std::fs::read_to_string(file).map_err(|err| format!("{file}: {err}")),
    };
    let (token, ca) = (read(&config.token_file)?, read(&config.ca_file)?);
    let replica = rocky_prism_ffi::open_provisioned_replica(
        config.directory.clone(),
        provisioning.to_owned(),
        config.peers.clone(),
    )
    .await
    .map_err(|err| err.to_string())?;
    replica
        .use_hosts(config.hosts.clone(), token, ca)
        .await
        .map_err(|err| err.to_string())?;
    Ok(replica)
}

/// SIGTERM (Upstart's `stop`) or SIGINT.
async fn shutdown() {
    use tokio::signal::unix::{SignalKind, signal};
    let mut term = match signal(SignalKind::terminate()) {
        Ok(term) => term,
        Err(err) => {
            eprintln!("prism-ereader: watching SIGTERM: {err}");
            let _ = tokio::signal::ctrl_c().await;
            return;
        }
    };
    tokio::select! {
        _ = term.recv() => {}
        _ = tokio::signal::ctrl_c() => {}
    }
}
