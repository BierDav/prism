use prism_worker::eprintln;

#[tokio::main]
async fn main() -> std::process::ExitCode {
    // Sends what is left of the log (up to 2 s) once it is dropped.
    #[cfg(feature = "sentry")]
    let _sentry = prism_worker::log::init();
    match run().await {
        Ok(()) => std::process::ExitCode::SUCCESS,
        Err(err) => {
            eprintln!("prism-worker: failed: {err}");
            std::process::ExitCode::FAILURE
        }
    }
}

async fn run() -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let args: Vec<_> = std::env::args().skip(1).collect();
    let args: Vec<_> = args.iter().map(String::as_str).collect();
    const USAGE: &str = "Usage: prism-worker host [check]";
    match args.as_slice() {
        [] | ["host"] => prism_worker::host::main().await,
        ["host", "check"] => {
            reqwest::Client::builder()
                .no_proxy()
                .timeout(std::time::Duration::from_secs(5))
                .build()?
                .get("http://127.0.0.1:7412/v1/health")
                .send()
                .await?
                .error_for_status()?;
            println!("Prism host is healthy");
            Ok(())
        }
        ["help" | "-h" | "--help"] => {
            println!("{USAGE}");
            Ok(())
        }
        _ => Err(USAGE.into()),
    }
}
