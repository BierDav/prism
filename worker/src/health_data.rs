//! The owner's health data (docs/health-data.md): what their phone exports
//! goes into ClickHouse's `health` database, and the owner's AI reads its
//! aggregate views through Prism's MCP server.
//!
//! Three things keep it private, and a change here must not weaken them:
//!
//! - **Off until named.** Only a device in `health_data.export_devices`
//!   writes, and only a caller in `query_devices` or `query_hosts` reads.
//!   Both lists are empty by default.
//! - **Two ClickHouse users, neither the phone's.** `health_writer` only
//!   inserts into `health.records`; `health_reader` only selects from the
//!   views. The passwords are the worker's (PRISM_HEALTH_WRITE_PASSWORD,
//!   PRISM_HEALTH_READ_PASSWORD).
//! - **Nothing from a record in a log.** A failure logs a status and
//!   ClickHouse's exception code, never a body, a query or an error text:
//!   ClickHouse quotes the values it rejects.

use crate::authorize::DeviceIdentity;
use crate::config::HealthDataConfig;
use crate::http::AppState;
use axum::{
    Extension, Json,
    body::Bytes,
    extract::State,
    http::StatusCode,
    response::{IntoResponse, Response},
};
use chrono::NaiveDate;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::sync::OnceLock;
use std::time::Duration;

pub(crate) const WRITE_PASSWORD_SECRET: &str = "PRISM_HEALTH_WRITE_PASSWORD";
pub(crate) const READ_PASSWORD_SECRET: &str = "PRISM_HEALTH_READ_PASSWORD";
/// The phone splits what it sends well below this.
pub(crate) const MAX_BODY: usize = 4 << 20;
const MAX_RECORDS: usize = 2_000;
const MAX_SEGMENTS: usize = 100_000;
const MAX_SQL: usize = 8 << 10;
/// Rows a query's answer holds; it says so when there were more.
const MAX_ROWS: usize = 400;
const INSERT: &str = "INSERT INTO health.records FORMAT JSONEachRow";
/// ClickHouse stops a query at 30 s (health_reader's profile).
const TIMEOUT: Duration = Duration::from_secs(35);

/// In every answer with health data. The AI gateway's request log keeps whole
/// conversations, and its exporter drops each request that carries this
/// (selfhosted-platform, manifests/cliproxy/request-log-exporter.py). Written
/// in two parts, so that a conversation about this file isn't dropped too.
pub(crate) const PRIVATE_MARK: &str = concat!("prism-health-", "private-7c1e9a52");

#[derive(Clone, Copy, PartialEq)]
enum Shape {
    /// One number at a time or over a span.
    Value,
    /// Numbers at instants within the span.
    Samples,
    /// Labelled parts of the span.
    Stages,
    /// A labelled span.
    Span,
}

/// Every record type with the one unit it is stored in, so a unit can never
/// change unnoticed under a stored series.
const TYPES: &[(&str, &str, Shape)] = &[
    ("steps", "count", Shape::Value),
    ("distance", "m", Shape::Value),
    ("floors", "count", Shape::Value),
    ("elevation", "m", Shape::Value),
    ("active_energy", "kcal", Shape::Value),
    ("total_energy", "kcal", Shape::Value),
    ("steps_day", "count", Shape::Value),
    ("distance_day", "m", Shape::Value),
    ("floors_day", "count", Shape::Value),
    ("elevation_day", "m", Shape::Value),
    ("active_energy_day", "kcal", Shape::Value),
    ("total_energy_day", "kcal", Shape::Value),
    ("exercise", "", Shape::Span),
    ("vo2_max", "mL/kg/min", Shape::Value),
    ("heart_rate", "bpm", Shape::Samples),
    ("resting_heart_rate", "bpm", Shape::Value),
    ("hrv_rmssd", "ms", Shape::Value),
    ("respiratory_rate", "breaths/min", Shape::Value),
    ("oxygen_saturation", "%", Shape::Value),
    ("skin_temperature", "degC", Shape::Samples),
    ("body_temperature", "degC", Shape::Value),
    ("sleep", "min", Shape::Stages),
    ("weight", "kg", Shape::Value),
    ("body_fat", "%", Shape::Value),
];

/// One record as the phone sends it (android/.../healthdata/HealthRecords.kt).
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(default, deny_unknown_fields)]
pub(crate) struct HealthRecord {
    record_type: String,
    source: String,
    record_id: String,
    version: u64,
    deleted: bool,
    start_ms: Option<i64>,
    end_ms: Option<i64>,
    start_offset_s: Option<i32>,
    end_offset_s: Option<i32>,
    local_offset_s: i32,
    day: Option<String>,
    value: Option<f64>,
    unit: String,
    label: String,
    seg_start_ms: Vec<i64>,
    seg_end_ms: Vec<i64>,
    seg_value: Vec<f64>,
    seg_label: Vec<String>,
    origin: String,
    recording_method: String,
    device_type: String,
    device_manufacturer: String,
    device_model: String,
    client_record_id: String,
    client_record_version: i64,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Batch {
    records: Vec<HealthRecord>,
}

/// `health.records`' row (deploy/clickhouse/health.sql).
#[derive(Serialize)]
struct Row<'a> {
    record_type: &'a str,
    exporter: &'a str,
    source: &'a str,
    record_id: &'a str,
    version: u64,
    is_deleted: u8,
    start_at: Option<String>,
    end_at: Option<String>,
    start_offset_s: Option<i32>,
    end_offset_s: Option<i32>,
    local_offset_s: i32,
    day: Option<&'a str>,
    value: Option<f64>,
    unit: &'a str,
    label: &'a str,
    seg_start_ms: &'a [i64],
    seg_end_ms: &'a [i64],
    seg_value: &'a [f64],
    seg_label: &'a [String],
    minute: Vec<i64>,
    minute_count: Vec<u32>,
    minute_sum: Vec<f64>,
    minute_min: Vec<f64>,
    minute_max: Vec<f64>,
    origin: &'a str,
    recording_method: &'a str,
    device_type: &'a str,
    device_manufacturer: &'a str,
    device_model: &'a str,
    client_record_id: &'a str,
    client_record_version: i64,
}

/// ClickHouse's text for a DateTime64(3, 'UTC').
fn timestamp(ms: i64) -> Option<String> {
    chrono::DateTime::from_timestamp_millis(ms)
        .map(|t| t.format("%Y-%m-%d %H:%M:%S%.3f").to_string())
}

fn plain(text: &str, max: usize) -> bool {
    text.len() <= max && !text.chars().any(char::is_control)
}

impl HealthRecord {
    /// What is wrong with it, in words that hold none of its values.
    fn check(&self) -> Result<(), &'static str> {
        let Some((_, unit, shape)) = TYPES.iter().find(|(name, ..)| *name == self.record_type)
        else {
            return Err("unknown record_type");
        };
        let slug = |s: &str| {
            !s.is_empty()
                && s.len() <= 40
                && s.bytes()
                    .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_')
        };
        if !slug(&self.source) {
            return Err("invalid source");
        }
        if self.record_id.is_empty() || !plain(&self.record_id, 128) {
            return Err("invalid record_id");
        }
        if self.version == 0 {
            return Err("version is required");
        }
        if self.deleted {
            return Ok(());
        }
        if self.unit != *unit {
            return Err("wrong unit for record_type");
        }
        let texts = [
            &self.label,
            &self.origin,
            &self.recording_method,
            &self.device_type,
            &self.device_manufacturer,
            &self.device_model,
            &self.client_record_id,
        ];
        if !texts.iter().all(|t| plain(t, 256)) || !self.seg_label.iter().all(|t| plain(t, 40)) {
            return Err("invalid text field");
        }
        let (Some(start), Some(end)) = (self.start_ms, self.end_ms) else {
            return Err("start_ms and end_ms are required");
        };
        // 2000 to 2100: outside it a timestamp is in the wrong unit.
        if !(946_684_800_000..4_102_444_800_000).contains(&start)
            || end < start
            || end >= 4_102_444_800_000
        {
            return Err("invalid time span");
        }
        let day_s = 86_400;
        if [
            self.start_offset_s,
            self.end_offset_s,
            Some(self.local_offset_s),
        ]
        .iter()
        .flatten()
        .any(|o| o.abs() > day_s)
        {
            return Err("invalid UTC offset");
        }
        if !self
            .day
            .as_deref()
            .is_some_and(|d| d.len() == 10 && d.parse::<NaiveDate>().is_ok())
        {
            return Err("invalid day");
        }
        if self.value.is_some_and(|v| !v.is_finite())
            || self.seg_value.iter().any(|v| !v.is_finite())
        {
            return Err("a value is not finite");
        }
        let n = self.seg_start_ms.len();
        let (ends, values, labels) = (
            self.seg_end_ms.len(),
            self.seg_value.len(),
            self.seg_label.len(),
        );
        let fits = match shape {
            Shape::Value => self.value.is_some() && n + ends + values + labels == 0,
            Shape::Span => !self.label.is_empty() && n + ends + values + labels == 0,
            Shape::Samples => n > 0 && values == n && ends + labels == 0,
            Shape::Stages => ends == n && labels == n && values == 0,
        };
        if !fits || n > MAX_SEGMENTS {
            return Err("fields don't fit record_type");
        }
        Ok(())
    }

    fn row<'a>(&'a self, exporter: &'a str) -> Row<'a> {
        let mut row = Row {
            record_type: &self.record_type,
            exporter,
            source: &self.source,
            record_id: &self.record_id,
            version: self.version,
            is_deleted: self.deleted.into(),
            start_at: None,
            end_at: None,
            start_offset_s: None,
            end_offset_s: None,
            local_offset_s: 0,
            day: None,
            value: None,
            unit: "",
            label: "",
            seg_start_ms: &[],
            seg_end_ms: &[],
            seg_value: &[],
            seg_label: &[],
            minute: vec![],
            minute_count: vec![],
            minute_sum: vec![],
            minute_min: vec![],
            minute_max: vec![],
            origin: "",
            recording_method: "",
            device_type: "",
            device_manufacturer: "",
            device_model: "",
            client_record_id: "",
            client_record_version: 0,
        };
        // A deletion keeps nothing of the record but its identity.
        if self.deleted {
            return row;
        }
        row.start_at = self.start_ms.and_then(timestamp);
        row.end_at = self.end_ms.and_then(timestamp);
        row.start_offset_s = self.start_offset_s;
        row.end_offset_s = self.end_offset_s;
        row.local_offset_s = self.local_offset_s;
        row.day = self.day.as_deref();
        row.value = self.value;
        row.unit = &self.unit;
        row.label = &self.label;
        row.seg_start_ms = &self.seg_start_ms;
        row.seg_end_ms = &self.seg_end_ms;
        row.seg_value = &self.seg_value;
        row.seg_label = &self.seg_label;
        row.origin = &self.origin;
        row.recording_method = &self.recording_method;
        row.device_type = &self.device_type;
        row.device_manufacturer = &self.device_manufacturer;
        row.device_model = &self.device_model;
        row.client_record_id = &self.client_record_id;
        row.client_record_version = self.client_record_version;
        if self.record_type == "heart_rate" {
            for (minute, (count, sum, min, max)) in self.minutes() {
                row.minute.push(minute);
                row.minute_count.push(count);
                row.minute_sum.push(sum);
                row.minute_min.push(min);
                row.minute_max.push(max);
            }
        }
        row
    }

    /// Unix minute to the count, sum, minimum and maximum of its samples.
    fn minutes(&self) -> BTreeMap<i64, (u32, f64, f64, f64)> {
        let start = self.start_ms.unwrap_or_default();
        let mut out = BTreeMap::new();
        for (ms, value) in self.seg_start_ms.iter().zip(&self.seg_value) {
            let minute = start.saturating_add(*ms).div_euclid(60_000);
            let m = out.entry(minute).or_insert((0, 0.0, f64::MAX, f64::MIN));
            *m = (m.0 + 1, m.1 + value, m.2.min(*value), m.3.max(*value));
        }
        out
    }
}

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

/// A request to ClickHouse as `user`, its credentials in headers: an error
/// that names the URL then names no secret.
fn clickhouse(cfg: &HealthDataConfig, user: &str, password: &str) -> reqwest::RequestBuilder {
    client()
        .post(cfg.clickhouse_url.trim())
        .header("X-ClickHouse-User", user)
        .header("X-ClickHouse-Key", password)
}

/// ClickHouse's exception code, the only part of its error that is logged.
fn exception_code(resp: &reqwest::Response) -> String {
    let code = resp.headers().get("x-clickhouse-exception-code");
    code.and_then(|v| v.to_str().ok())
        .unwrap_or("none")
        .chars()
        .take(8)
        .collect()
}

/// `POST /v1/health-data/records`, `{"records": [...]}` → `{"stored": n}`,
/// once ClickHouse has them: the phone then moves its cursor. The same batch
/// again changes nothing, so it retries whatever it isn't sure of. 400 means
/// the batch is wrong and sending it again won't help.
pub(crate) async fn post_records(
    State(state): State<AppState>,
    Extension(DeviceIdentity(device)): Extension<DeviceIdentity>,
    body: Bytes,
) -> Response {
    let cfg = &state.cfg.health_data;
    let refuse = |status, message: String, code| crate::admin::error(status, message, code);
    let Some(password) = (state.secrets)(WRITE_PASSWORD_SECRET).filter(|_| cfg.on()) else {
        return refuse(
            StatusCode::SERVICE_UNAVAILABLE,
            "Health data is not configured on this worker.".into(),
            "unavailable",
        );
    };
    // serde_json's error can quote the input, so only where it is goes back.
    let batch: Batch = match serde_json::from_slice(&body) {
        Ok(batch) => batch,
        Err(err) => {
            return refuse(
                StatusCode::BAD_REQUEST,
                format!(
                    "Not a batch of health records (line {}, column {}).",
                    err.line(),
                    err.column()
                ),
                "invalid_health_records",
            );
        }
    };
    let records = batch.records;
    if records.is_empty() || records.len() > MAX_RECORDS {
        return refuse(
            StatusCode::BAD_REQUEST,
            format!("Expected 1 to {MAX_RECORDS} records."),
            "invalid_health_records",
        );
    }
    let mut rows = Vec::with_capacity(body.len());
    for (i, record) in records.iter().enumerate() {
        if let Err(why) = record.check() {
            return refuse(
                StatusCode::BAD_REQUEST,
                format!("Record {i}: {why}."),
                "invalid_health_records",
            );
        }
        if serde_json::to_writer(&mut rows, &record.row(&device)).is_err() {
            return refuse(
                StatusCode::BAD_REQUEST,
                format!("Record {i}: not serializable."),
                "invalid_health_records",
            );
        }
        rows.push(b'\n');
    }
    let sent = clickhouse(cfg, &cfg.write_user, &password)
        .query(&[("query", INSERT)])
        .body(rows)
        .send()
        .await;
    match sent {
        Ok(resp) if resp.status().is_success() => {
            Json(json!({ "stored": records.len() })).into_response()
        }
        Ok(resp) => {
            eprintln!(
                "prism-worker: storing health records failed: HTTP {}, ClickHouse code {}",
                resp.status().as_u16(),
                exception_code(&resp)
            );
            refuse(
                StatusCode::BAD_GATEWAY,
                "ClickHouse refused the records.".into(),
                "upstream",
            )
        }
        Err(err) => {
            eprintln!(
                "prism-worker: storing health records failed: {}",
                failure(&err)
            );
            refuse(
                StatusCode::BAD_GATEWAY,
                "ClickHouse can't be reached.".into(),
                "upstream",
            )
        }
    }
}

fn failure(err: &reqwest::Error) -> &'static str {
    if err.is_timeout() {
        "timed out"
    } else if err.is_connect() {
        "can't connect"
    } else {
        "the request failed"
    }
}

/// Whether this MCP caller gets the health tools.
pub(crate) fn may_query(state: &AppState, dev_host: bool, name: &str) -> bool {
    let cfg = &state.cfg.health_data;
    let readers = if dev_host {
        &cfg.query_hosts
    } else {
        &cfg.query_devices
    };
    cfg.on() && readers.iter().any(|n| n == name) && (state.secrets)(READ_PASSWORD_SECRET).is_some()
}

pub(crate) fn tool_definitions() -> [Value; 2] {
    [
        json!({
            "name": "health_overview",
            "description": "Start here for any question about the owner's health, fitness, sleep, heart rate or activity from their smartwatch. Returns which metrics exist, their units, first and last day, how many days are missing, which apps they come from, the views and columns health_query can read, example questions with their SQL, and what the data can't answer. Read-only.",
            "inputSchema": { "type": "object", "properties": {}, "additionalProperties": false }
        }),
        json!({
            "name": "health_query",
            "description": format!("Run one read-only ClickHouse SELECT over the owner's aggregated health views (health.daily, trends, sleep, workouts, heart_rate_hourly, heart_rate_distribution, coverage, sources). Call health_overview first for the columns. A day without data has no row: it is unknown, never zero, so say how many days an answer rests on. At most {MAX_ROWS} rows come back: aggregate in SQL. Not medical advice."),
            "inputSchema": {
                "type": "object",
                "properties": { "sql": { "type": "string", "description": "One SELECT (or WITH … SELECT) statement, without FORMAT or SETTINGS." } },
                "required": ["sql"],
                "additionalProperties": false
            }
        }),
    ]
}

const VIEWS: &[(&str, &str)] = &[
    (
        "health.daily",
        "day Date, metric, value, unit, readings. One row per day and metric. For heart_rate_*, readings is the minutes with data; heart_rate_covered_minutes tells how long the watch was worn. steps, distance, floors, elevation, active_energy and total_energy are Health Connect's own totals, overlapping apps counted once; on a day without such a total, those of the one app with the most, and readings is then its records.",
    ),
    (
        "health.trends",
        "day, metric, value, unit, baseline_days, baseline_28d, change, z_score: each day against the 28 days before it. baseline_28d is NULL under 7 days of data, z_score under 14.",
    ),
    (
        "health.sleep",
        "day (woke up on), start_local, end_local, in_bed_minutes, asleep_minutes, deep_minutes, rem_minutes, light_minutes, awake_minutes, awakenings, efficiency_percent, is_main_sleep, written_by. Stage columns are NULL when the session has no stages.",
    ),
    (
        "health.workouts",
        "day, start_local, activity, minutes, heart_rate_avg, heart_rate_max, heart_rate_covered_minutes, written_by. Heart rate is NULL when none was recorded.",
    ),
    (
        "health.heart_rate_hourly",
        "hour_local, bpm_avg, bpm_min, bpm_max, covered_minutes.",
    ),
    (
        "health.heart_rate_distribution",
        "day, bpm_from (steps of 5), minutes. For time in heart rate zones: ask the owner for their maximum heart rate or age first.",
    ),
    (
        "health.coverage",
        "metric, unit, first_day, last_day, days_with_data, days_missing_between, days_missing_of_last_30.",
    ),
    (
        "health.sources",
        "record_type, source, written_by, device_manufacturer, device_model, records, first_day, last_day, records_without_time_zone, last_received_at.",
    ),
];

const EXAMPLES: &[(&str, &str)] = &[
    (
        "How did I sleep last week, compared with my usual?",
        "SELECT day, metric, round(value) AS value, round(baseline_28d) AS usual, baseline_days FROM health.trends WHERE metric IN ('sleep', 'sleep_deep', 'sleep_rem') AND day > today() - 7 ORDER BY day, metric",
    ),
    (
        "Is my resting heart rate changing?",
        "SELECT toStartOfMonth(day) AS month, round(avg(value), 1) AS bpm, count() AS days FROM health.daily WHERE metric = 'resting_heart_rate' GROUP BY month ORDER BY month",
    ),
    (
        "Do I recover worse after short nights?",
        "SELECT s.value < 390 AS short_night, round(avg(h.value), 1) AS hrv_ms, count() AS nights FROM health.daily AS s JOIN health.daily AS h USING (day) WHERE s.metric = 'sleep' AND h.metric = 'hrv_rmssd' GROUP BY short_night",
    ),
    (
        "Was anything unusual lately?",
        "SELECT day, metric, round(value, 1) AS value, round(z_score, 1) AS z FROM health.trends WHERE day > today() - 14 AND abs(z_score) >= 2 ORDER BY day",
    ),
    (
        "How much do I move on weekdays and weekends?",
        "SELECT toDayOfWeek(day) >= 6 AS weekend, round(avg(value)) AS steps, count() AS days FROM health.daily WHERE metric = 'steps' AND day < today() GROUP BY weekend",
    ),
    (
        "Is my training load rising too fast?",
        "SELECT round(sumIf(value, day > today() - 7)) AS last_7_days, round(sumIf(value, day <= today() - 7) / 3) AS weekly_average_before FROM health.daily WHERE metric = 'exercise' AND day > today() - 28",
    ),
];

const NOTES: &[&str] = &[
    "A day without data has no row. Never read a gap as zero: check coverage, and name the gaps in the answer.",
    "Today is incomplete: leave it out of averages of steps, energy and distance.",
    "Days and *_local times are the owner's local time where the record was made.",
    "Fitbit's own scores are not in the data and can't be reproduced: sleep score, daily readiness, cardio load, stress management and Active Zone Minutes. trends and heart_rate_distribution allow similar questions, but call the result an estimate.",
    "This is wearable data, not a diagnosis.",
    "Keep these values in this conversation: don't save them to memory, notes or messages, and don't hand them to other threads or tools.",
];

/// The `health_overview` tool.
pub(crate) async fn overview(state: &AppState) -> Result<Value, String> {
    let (coverage, sources) = tokio::try_join!(
        select(state, "SELECT * FROM health.coverage ORDER BY metric"),
        select(
            state,
            "SELECT * FROM health.sources ORDER BY record_type, written_by"
        ),
    )?;
    let pairs = |list: &[(&str, &str)], a: &str, b: &str| -> Vec<Value> {
        list.iter().map(|(x, y)| json!({ a: x, b: y })).collect()
    };
    let empty = coverage["rows"].as_array().is_none_or(Vec::is_empty);
    Ok(json!({
        "privacy": PRIVATE_MARK,
        "status": if empty { "No health data has been exported yet. Say so; don't guess." } else { "ok" },
        "coverage": coverage,
        "sources": sources,
        "views": pairs(VIEWS, "view", "columns"),
        "examples": pairs(EXAMPLES, "question", "sql"),
        "notes": NOTES,
    }))
}

/// The `health_query` tool.
pub(crate) async fn query(state: &AppState, sql: &str) -> Result<Value, String> {
    let sql = sql.trim().trim_end_matches(';').trim_end();
    if sql.is_empty() || sql.len() > MAX_SQL {
        return Err(format!("sql must be 1 to {MAX_SQL} bytes"));
    }
    // For a clear answer only: health_reader's grants and readonly profile are what stop a write.
    let first = sql
        .split(|c: char| !c.is_ascii_alphabetic())
        .next()
        .unwrap_or_default();
    if !first.eq_ignore_ascii_case("select") && !first.eq_ignore_ascii_case("with") {
        return Err("Only one SELECT (or WITH … SELECT) statement is allowed.".into());
    }
    // An error can quote a value too ("Cannot parse string …"), so it carries the mark as well.
    let mut answer = select(state, sql)
        .await
        .map_err(|err| format!("{err} [{PRIVATE_MARK}]"))?;
    if answer["rows"].as_array().is_some_and(Vec::is_empty) {
        answer["note"] = json!(
            "No rows: there is no data for this, which doesn't mean zero. See health.coverage."
        );
    }
    answer["privacy"] = json!(PRIVATE_MARK);
    Ok(answer)
}

/// `sql`'s rows as health_reader: `{columns, rows, truncated}`. The error is
/// for the caller, who wrote the query; none of it is logged.
async fn select(state: &AppState, sql: &str) -> Result<Value, String> {
    let cfg = &state.cfg.health_data;
    let password = (state.secrets)(READ_PASSWORD_SECRET)
        .filter(|_| cfg.on())
        .ok_or("Health data is not configured on this server.")?;
    let resp = clickhouse(cfg, &cfg.read_user, &password)
        .header("X-ClickHouse-Format", "JSONCompact")
        .body(sql.to_string())
        .send()
        .await
        .map_err(|err| format!("ClickHouse: {}", failure(&err)))?;
    if !resp.status().is_success() {
        let text = resp.text().await.unwrap_or_default();
        return Err(format!(
            "ClickHouse: {}",
            text.trim().chars().take(600).collect::<String>()
        ));
    }
    let answer: Value = resp.json().await.map_err(|_| {
        "ClickHouse's answer wasn't JSON: leave FORMAT out of the query.".to_string()
    })?;
    let columns: Vec<&str> = answer["meta"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|c| c["name"].as_str())
        .collect();
    let rows = answer["data"].as_array().cloned().unwrap_or_default();
    Ok(json!({
        "columns": columns,
        "truncated": rows.len() > MAX_ROWS,
        "rows": rows.into_iter().take(MAX_ROWS).collect::<Vec<_>>(),
    }))
}

#[cfg(test)]
#[path = "health_data/tests.rs"]
mod tests;
