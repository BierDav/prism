//! Prism's log: stderr (the journal, `kubectl logs`) and, with `SENTRY_DSN`
//! set, Sentry (docs/logs.md). Every `eprintln!` of this crate goes to both.
//!
//! A line names what it is about, never what was said there.

/// std's `eprintln!`, and the line in Sentry.
#[macro_export]
macro_rules! eprintln {
    ($($arg:tt)*) => {
        $crate::log::line(None, format!($($arg)*))
    };
}

/// The attribute with a chat's ID: the phone's lines about it have it too (Log.kt).
#[cfg(feature = "sentry")]
const CHAT: &str = "chat.id";

/// Logs `text`, about chat `chat` if one is given.
pub fn line(chat: Option<&str>, text: String) {
    std::eprintln!("{text}");
    #[cfg(feature = "sentry")]
    send(chat, &text);
    #[cfg(not(feature = "sentry"))]
    let _ = chat;
}

/// Sends the log and panics to `SENTRY_DSN`, if set, until the guard is
/// dropped, which sends what is left.
#[cfg(feature = "sentry")]
pub fn init() -> Option<sentry::ClientInitGuard> {
    let dsn: sentry::types::Dsn = std::env::var("SENTRY_DSN").ok()?.parse().ok()?;
    let mut options =
        sentry::ClientOptions::new().transport(std::sync::Arc::new(post::Post::new(&dsn)));
    options.dsn = Some(dsn);
    // The machine of a `prism host`, or the cluster's pod.
    options.server_name = ["PRISM_HOST_MACHINE", "PRISM_WORKER_NODE"]
        .iter()
        .find_map(|name| std::env::var(name).ok())
        .map(Into::into);
    Some(sentry::init(options))
}

#[cfg(feature = "sentry")]
fn send(chat: Option<&str>, text: &str) {
    use sentry::protocol::{Log, LogLevel, Map};
    // Not Hub::current: a thread's hub has no client if it is older than init.
    let hub = sentry::Hub::main();
    if hub.client().is_none() {
        return;
    }
    let mut attributes = Map::new();
    if let Some(id) = chat {
        attributes.insert(CHAT.into(), id.into());
    }
    hub.capture_log(Log {
        level: if failed(text) {
            LogLevel::Warn
        } else {
            LogLevel::Info
        },
        body: without_queries(text),
        trace_id: None,
        timestamp: std::time::SystemTime::now(),
        severity_number: None,
        attributes,
    });
}

/// Whether a line tells of trouble: the lines have no level of their own.
#[cfg(feature = "sentry")]
fn failed(text: &str) -> bool {
    [
        "fail",
        "could not",
        "couldn't",
        "can't",
        "refused",
        "rejected",
        "timed out",
    ]
    .iter()
    .any(|word| text.contains(word))
}

/// `text` without the queries of its URLs, which can hold a key.
#[cfg(feature = "sentry")]
fn without_queries(text: &str) -> String {
    static QUERY: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
        regex::Regex::new(r#"(\w+://[^\s?#"')]+)[?#][^\s"')]*"#).expect("a valid pattern")
    });
    QUERY.replace_all(text, "$1").into_owned()
}

/// Posts to Sentry with the crate's own HTTP client: each of the SDK's brings a
/// second crypto provider, and rustls panics when it finds two.
#[cfg(feature = "sentry")]
mod post {
    use sentry::{Envelope, Transport, types::Dsn};
    use std::sync::mpsc::{self, Receiver, SyncSender};
    use std::time::Duration;

    /// Envelopes that wait; more are dropped, as stderr has the lines anyway.
    const QUEUE: usize = 32;
    const TIMEOUT: Duration = Duration::from_secs(10);

    enum Job {
        Send(Box<Envelope>),
        Flush(SyncSender<()>),
    }

    pub(super) struct Post(SyncSender<Job>);

    impl Post {
        pub(super) fn new(dsn: &Dsn) -> Self {
            let (url, auth) = (dsn.envelope_api_url(), dsn.to_auth(None).to_string());
            let (jobs, queue) = mpsc::sync_channel(QUEUE);
            // Its own thread and runtime, so a busy worker still reports.
            let _ = std::thread::Builder::new()
                .name("sentry".into())
                .spawn(move || run(&queue, url.as_str(), &auth));
            Self(jobs)
        }
    }

    impl Transport for Post {
        fn send_envelope(&self, envelope: Envelope) {
            let _ = self.0.try_send(Job::Send(Box::new(envelope)));
        }

        fn flush(&self, timeout: Duration) -> bool {
            let (done, flushed) = mpsc::sync_channel(1);
            self.0.try_send(Job::Flush(done)).is_ok() && flushed.recv_timeout(timeout).is_ok()
        }
    }

    fn run(queue: &Receiver<Job>, url: &str, auth: &str) {
        let Ok(runtime) = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
        else {
            return;
        };
        let http = reqwest::Client::new();
        for job in queue {
            match job {
                Job::Send(envelope) => {
                    let mut body = Vec::new();
                    if envelope.to_writer(&mut body).is_err() {
                        continue;
                    }
                    let request = http
                        .post(url)
                        .header("X-Sentry-Auth", auth)
                        .timeout(TIMEOUT)
                        .body(body);
                    // Not logged: that line would come here again.
                    let _ = runtime.block_on(async { request.send().await });
                }
                Job::Flush(done) => {
                    let _ = done.try_send(());
                }
            }
        }
    }
}

#[cfg(all(test, feature = "sentry"))]
mod tests {
    use super::*;

    #[test]
    fn a_line_leaves_without_a_urls_query() {
        assert_eq!(
            without_queries("GET (https://a.example/x?key=abc): refused, why?"),
            "GET (https://a.example/x): refused, why?"
        );
    }

    #[test]
    fn what_the_sdk_hands_over_is_posted() {
        use sentry::Transport;
        use std::io::{Read, Write};
        let sentry = std::net::TcpListener::bind("127.0.0.1:0").expect("a port");
        let dsn = format!("http://key@{}/7", sentry.local_addr().expect("an address"));
        let post = post::Post::new(&dsn.parse().expect("a DSN"));
        post.send_envelope(sentry::Envelope::new());
        let (mut request, _) = sentry.accept().expect("a request");
        let mut head = [0; 24];
        request.read_exact(&mut head).expect("its first line");
        assert_eq!(&head, b"POST /api/7/envelope/ HT");
        request
            .write_all(b"HTTP/1.1 200 OK\r\ncontent-length: 0\r\n\r\n")
            .expect("an answer");
        assert!(post.flush(std::time::Duration::from_secs(10)));
    }
}
