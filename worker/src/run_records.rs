//! Unified run records with side-effect-safe retries, in ClickHouse
//! (`observability.prism_run_records`).
//!
//! A run is one execution of a step that may write to the outside world,
//! such as an automation, a push, or mail sent for a subscription. A
//! `RunTracker` follows it: the step calls `record_external_write()` before
//! (or right after) each non-idempotent write, such as a message sent or a
//! payment made, and finishes with `finish_ok()` or `finish_with_error()`.
//!
//! A run that fails after at least one such write, and whose step is not
//! declared `safe_to_repeat`, ends `failed_after_side_effect`: its record's
//! `should_retry()` is false, so a caller never runs the step again and
//! sends the same thing twice. A run that failed before writing anything
//! (or whose writes are idempotent) ends `failed`, and may be retried.
//!
//! `RunLog` writes each run twice, a `running` row when it starts and the
//! final row when it ends, to `run_records_url` (ClickHouse's HTTP
//! interface) with the telemetry credential (`telemetry_user`,
//! PRISM_TELEMETRY_PASSWORD), as `placement_log.rs` does. A lone `running`
//! row leaves the outcome unknown. The run may still be active, or its
//! final row may have been lost. The retry decision stays in memory.

use crate::config::Config;
use crate::t3::Secrets;
use chrono::{DateTime, Utc};
use serde::Serialize;
use std::sync::Arc;
use std::time::{Duration, Instant};

const TABLE: &str = "observability.prism_run_records";

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum RunStatus {
    Running,
    Succeeded,
    /// Failed before any non-idempotent external write (or the step is
    /// safe to repeat): retrying is safe.
    Failed,
    /// Failed after at least one non-idempotent external write: never
    /// retried automatically.
    FailedAfterSideEffect,
}

/// One row of `observability.prism_run_records`.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct RunRecord {
    pub run_id: String,
    /// What runs, for example `automation` or `push`.
    pub kind: String,
    /// Which one of its kind, for example the automation's name.
    pub name: String,
    pub status: RunStatus,
    /// Non-idempotent writes to the outside world so far.
    pub external_write_count: u32,
    /// The step can be repeated safely even after an external write.
    pub safe_to_repeat: bool,
    #[serde(serialize_with = "serialize_started_at")]
    pub started_at: DateTime<Utc>,
    pub duration_ms: u64,
    pub error: String,
    pub host: String,
}

impl RunRecord {
    /// Whether a caller may run the step again: only a plain `failed` run.
    pub fn should_retry(&self) -> bool {
        self.status == RunStatus::Failed
    }
}

fn serialize_started_at<S: serde::Serializer>(
    started_at: &DateTime<Utc>,
    serializer: S,
) -> Result<S::Ok, S::Error> {
    serializer.collect_str(&started_at.format("%Y-%m-%d %H:%M:%S%.3f"))
}

/// Follows one run from start to finish.
#[derive(Debug)]
pub struct RunTracker {
    record: RunRecord,
    started: Instant,
}

impl RunTracker {
    pub fn start(kind: &str, name: &str, host: &str) -> Self {
        Self::start_at(new_run_id(), kind, name, host, Utc::now())
    }

    fn start_at(
        run_id: String,
        kind: &str,
        name: &str,
        host: &str,
        started_at: DateTime<Utc>,
    ) -> Self {
        Self {
            record: RunRecord {
                run_id,
                kind: kind.to_string(),
                name: name.to_string(),
                status: RunStatus::Running,
                external_write_count: 0,
                safe_to_repeat: false,
                started_at,
                duration_ms: 0,
                error: String::new(),
                host: host.to_string(),
            },
            started: Instant::now(),
        }
    }

    /// Declares whether the whole step is safe to repeat after an external write.
    pub fn safe_to_repeat(mut self, safe: bool) -> Self {
        self.record.safe_to_repeat = safe;
        self
    }

    /// Counts one non-idempotent write to the outside world. Call it before
    /// the write when its outcome may be unknown (a timeout after sending).
    pub fn record_external_write(&mut self) {
        self.record.external_write_count = self.record.external_write_count.saturating_add(1);
    }

    /// The run as it stands (`running`).
    pub fn record(&self) -> &RunRecord {
        &self.record
    }

    pub fn finish_ok(self) -> RunRecord {
        self.finish(RunStatus::Succeeded, String::new())
    }

    /// Ends the run failed: `failed_after_side_effect` once it has written
    /// to the outside world and is not safe to repeat, else `failed`.
    pub fn finish_with_error(self, error: impl Into<String>) -> RunRecord {
        let status = if self.record.external_write_count > 0 && !self.record.safe_to_repeat {
            RunStatus::FailedAfterSideEffect
        } else {
            RunStatus::Failed
        };
        self.finish(status, error.into())
    }

    fn finish(mut self, status: RunStatus, error: String) -> RunRecord {
        self.record.status = status;
        self.record.error = error;
        self.record.duration_ms =
            u64::try_from(self.started.elapsed().as_millis()).unwrap_or(u64::MAX);
        self.record
    }
}

fn new_run_id() -> String {
    let mut raw = [0u8; 16];
    getrandom::getrandom(&mut raw).expect("system randomness");
    hex::encode(raw)
}

/// Writes run records to ClickHouse, best effort.
pub struct RunLog {
    url: String,
    user: String,
    password: String,
    http: reqwest::Client,
}

impl RunLog {
    /// None when `run_records_url` is not configured.
    pub fn from_config(cfg: &Config, secrets: &Secrets) -> Option<Arc<Self>> {
        let url = cfg.run_records_url.trim_end_matches('/');
        if url.is_empty() {
            return None;
        }
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(10))
            .connect_timeout(Duration::from_secs(3))
            .build()
            .ok()?;
        Some(Arc::new(Self {
            url: url.to_string(),
            user: cfg.telemetry_user.clone(),
            password: secrets(crate::telemetry::PASSWORD_SECRET).unwrap_or_default(),
            http,
        }))
    }

    /// Writes the run's `running` row.
    pub fn started(self: &Arc<Self>, run: &RunTracker) {
        self.send(run.record());
    }

    /// Writes a finished run's row.
    pub fn finished(self: &Arc<Self>, record: &RunRecord) {
        self.send(record);
    }

    fn send(self: &Arc<Self>, record: &RunRecord) {
        let this = Arc::clone(self);
        let record = record.clone();
        tokio::spawn(async move {
            let body = match row_body(&record) {
                Ok(body) => body,
                Err(err) => {
                    eprintln!("prism-worker: serializing run record failed: {err}");
                    return;
                }
            };
            let result = this
                .http
                .post(&this.url)
                .query(&[("query", format!("INSERT INTO {TABLE} FORMAT JSONEachRow"))])
                .basic_auth(&this.user, Some(&this.password))
                .body(body)
                .send()
                .await;
            match result {
                Ok(resp) if resp.status().is_success() => {}
                Ok(resp) => {
                    let status = resp.status();
                    let text = resp.text().await.unwrap_or_default();
                    eprintln!(
                        "prism-worker: writing run records failed: {status}: {}",
                        text.chars().take(200).collect::<String>()
                    );
                }
                Err(err) => eprintln!("prism-worker: writing run records failed: {err}"),
            }
        });
    }
}

fn row_body(record: &RunRecord) -> serde_json::Result<String> {
    let mut body = serde_json::to_string(record)?;
    body.push('\n');
    Ok(body)
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{Router, extract::Query, routing::post};
    use serde_json::{Value, json};
    use std::collections::BTreeMap;
    use tokio::net::TcpListener;

    fn tracker() -> RunTracker {
        let started_at = DateTime::from_timestamp_millis(100_250).unwrap();
        RunTracker::start_at(
            "run-1".into(),
            "automation",
            "send-invoice",
            "david-mb",
            started_at,
        )
    }

    #[test]
    fn success_is_succeeded_and_not_retried() {
        let mut run = tracker();
        assert_eq!(run.record().status, RunStatus::Running);
        run.record_external_write();
        let rec = run.finish_ok();
        assert_eq!(rec.status, RunStatus::Succeeded);
        assert_eq!(rec.external_write_count, 1);
        assert!(rec.error.is_empty());
        assert!(!rec.should_retry());
    }

    #[test]
    fn failure_before_any_write_may_retry() {
        let rec = tracker().finish_with_error("upstream 503");
        assert_eq!(rec.status, RunStatus::Failed);
        assert_eq!(rec.error, "upstream 503");
        assert!(rec.should_retry());
    }

    #[test]
    fn failure_after_a_write_is_never_retried() {
        let mut run = tracker();
        run.record_external_write();
        run.record_external_write();
        assert_eq!(run.record().external_write_count, 2);
        let rec = run.finish_with_error("timeout after send");
        assert_eq!(rec.status, RunStatus::FailedAfterSideEffect);
        assert_eq!(rec.external_write_count, 2);
        assert!(!rec.should_retry());
    }

    #[test]
    fn safe_to_repeat_steps_retry_even_after_writes() {
        let mut run = tracker().safe_to_repeat(true);
        run.record_external_write();
        let rec = run.finish_with_error("conflict");
        assert_eq!(rec.status, RunStatus::Failed);
        assert!(rec.safe_to_repeat);
        assert!(rec.should_retry());

        // Turning it off again restores the guard.
        let mut run = tracker().safe_to_repeat(true).safe_to_repeat(false);
        run.record_external_write();
        assert!(!run.finish_with_error("conflict").should_retry());
    }

    #[test]
    fn rows_serialize_for_clickhouse() {
        let mut run = tracker();
        run.record_external_write();
        let rec = run.finish_with_error("timeout\nafter send");
        let body = row_body(&rec).unwrap();
        assert_eq!(body.lines().count(), 1);
        assert!(body.ends_with('\n'));
        let row: Value = serde_json::from_str(&body).unwrap();
        assert_eq!(
            row,
            json!({
                "run_id": "run-1",
                "kind": "automation",
                "name": "send-invoice",
                "status": "failed_after_side_effect",
                "external_write_count": 1,
                "safe_to_repeat": false,
                "started_at": "1970-01-01 00:01:40.250",
                "duration_ms": rec.duration_ms,
                "error": "timeout\nafter send",
                "host": "david-mb",
            })
        );
    }

    #[test]
    fn run_ids_are_unique() {
        let a = RunTracker::start("automation", "x", "h");
        let b = RunTracker::start("automation", "x", "h");
        assert_eq!(a.record().run_id.len(), 32);
        assert_ne!(a.record().run_id, b.record().run_id);
    }

    #[tokio::test]
    async fn rows_reach_clickhouse_with_the_telemetry_credential() {
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<(String, String, String)>();
        let app = Router::new().route(
            "/",
            post(
                move |Query(q): Query<BTreeMap<String, String>>,
                      headers: axum::http::HeaderMap,
                      body: String| {
                    let tx = tx.clone();
                    async move {
                        let auth = headers
                            .get("authorization")
                            .and_then(|v| v.to_str().ok())
                            .unwrap_or_default()
                            .to_string();
                        let _ = tx.send((q.get("query").cloned().unwrap_or_default(), auth, body));
                        ""
                    }
                },
            ),
        );
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let addr = listener.local_addr().expect("addr");
        tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        let mut cfg = Config::parse("{}").expect("cfg");
        cfg.run_records_url = format!("http://{addr}/");
        let secrets: Secrets = Arc::new(|_| Some("pw".into()));
        let log = RunLog::from_config(&cfg, &secrets).expect("configured");

        let mut run = tracker();
        log.started(&run);
        let (query, auth, body) = tokio::time::timeout(Duration::from_secs(5), rx.recv())
            .await
            .expect("timely insert")
            .expect("insert");
        assert_eq!(
            query,
            "INSERT INTO observability.prism_run_records FORMAT JSONEachRow"
        );
        assert!(auth.starts_with("Basic "), "{auth}");
        let row: Value = serde_json::from_str(body.lines().next().unwrap()).unwrap();
        assert_eq!(row["status"], "running");

        run.record_external_write();
        log.finished(&run.finish_with_error("boom"));
        let (_, _, body) = tokio::time::timeout(Duration::from_secs(5), rx.recv())
            .await
            .expect("timely insert")
            .expect("insert");
        let row: Value = serde_json::from_str(body.lines().next().unwrap()).unwrap();
        assert_eq!(row["status"], "failed_after_side_effect");

        assert!(RunLog::from_config(&Config::parse("{}").unwrap(), &secrets).is_none());
    }
}
