//! prism-ereader: Prism on the owner's e-reader (a jailbroken Kindle).
//!
//! It opens a local [`prism_client::Client`] configured with the owner's Prism
//! hosts and answers the part of the Prism API the KOReader plugin uses
//! (`routes.rs`) on a loopback port, as the apps' `Client.call` does
//! (prism-client). The plugin (ereader/koreader/) is the screen; this is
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
use prism_client::Client;
use server::App;

/// How long to wait before opening the client again after a failure.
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
    if let Some(client) = app.client()
        && let Err(err) = client.shutdown().await
    {
        eprintln!("prism-ereader: closing the client: {err}");
    }
    served.map_err(|err| format!("serving: {err}"))
}

/// Opens the client, again every [`RETRY`] until it opens: until then the
/// API answers 503 and the plugin says Prism is starting.
async fn open(config: Config, app: Arc<App>) {
    loop {
        match open_once(&config).await {
            Ok(client) => {
                eprintln!("prism-ereader: the client is open");
                app.set_client(client);
                return;
            }
            Err(err) => {
                eprintln!("prism-ereader: opening the client: {err}; again in {RETRY:?}");
                app.set_starting_error(err);
                tokio::time::sleep(RETRY).await;
            }
        }
    }
}

async fn open_once(config: &Config) -> Result<Arc<Client>, String> {
    let read = |file: &str| match file {
        "" => Ok(String::new()),
        file => std::fs::read_to_string(file).map_err(|err| format!("{file}: {err}")),
    };
    let (token, ca) = (read(&config.token_file)?, read(&config.ca_file)?);
    let client = prism_client::open_client(config.directory.clone())
        .await
        .map_err(|err| err.to_string())?;
    client
        .use_hosts(config.hosts.clone(), token, ca)
        .await
        .map_err(|err| err.to_string())?;
    Ok(client)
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
