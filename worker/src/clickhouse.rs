//! Requests to the owner's ClickHouse, for what holds private data
//! (`health_data.rs`, `chats.rs`). Nothing sent or answered may reach a log:
//! ClickHouse quotes the values it rejects, so a failure is named by its
//! status and exception code only.

use std::sync::OnceLock;
use std::time::Duration;

/// ClickHouse stops a query at 30 s (these users' profiles).
const TIMEOUT: Duration = Duration::from_secs(35);

fn client() -> &'static reqwest::Client {
    static CLIENT: OnceLock<reqwest::Client> = OnceLock::new();
    CLIENT.get_or_init(|| {
        reqwest::Client::builder()
            .timeout(TIMEOUT)
            .connect_timeout(Duration::from_secs(5))
            .build()
            .expect("an HTTP client")
    })
}

/// A request to ClickHouse at `url` as `user`, its credentials in headers: an
/// error that names the URL then names no secret.
pub(crate) fn request(url: &str, user: &str, password: &str) -> reqwest::RequestBuilder {
    client()
        .post(url.trim())
        .header("X-ClickHouse-User", user)
        .header("X-ClickHouse-Key", password)
}

/// ClickHouse's exception code, the only part of its error that is logged.
pub(crate) fn exception_code(resp: &reqwest::Response) -> String {
    let code = resp.headers().get("x-clickhouse-exception-code");
    code.and_then(|v| v.to_str().ok())
        .unwrap_or("none")
        .chars()
        .take(8)
        .collect()
}

pub(crate) fn failure(err: &reqwest::Error) -> &'static str {
    if err.is_timeout() {
        "timed out"
    } else if err.is_connect() {
        "can't connect"
    } else {
        "the request failed"
    }
}
