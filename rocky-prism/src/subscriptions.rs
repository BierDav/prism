//! Subscriptions (docs/prism-api.md, "Subscriptions"): small scripts the
//! owner's assistant writes, which the leader runs on a cron schedule
//! (worker/src/subscriptions/) and which notify the owner when what they wait
//! for happened.
//!
//! - `subscriptions`: what devices write, one row per subscription (a save
//!   replaces it; a delete leaves a tombstone, so a late save from another
//!   replica can't bring it back).
//! - `subscription_state`: what the leader keeps of its runs.
//! - `subscription_events`: the notifications they sent (a week), until the
//!   owner dismisses them.
//! - `subscription_tests`: dry runs a device asks for (a day).
//!
//! What scripts propose to do beyond notifying is `subscription_actions`'.

use crate::client::{PrismClient, storage_err};
use crate::subscription_actions::{ActionWrite, insert_action, update_action};
use crate::types::PrismError;
use chrono::{DateTime, TimeZone, Utc};
use rocky_sdk::{Row, SqlValue, params};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

pub const URGENCY_SILENT: &str = "silent";
pub const URGENCY_NORMAL: &str = "normal";
pub const URGENCY_URGENT: &str = "urgent";
pub const URGENCY_RING: &str = "ring";
pub const URGENCIES: [&str; 4] = [URGENCY_SILENT, URGENCY_NORMAL, URGENCY_URGENT, URGENCY_RING];

/// The most notifications one dismissal names.
pub const MAX_DISMISS_EVENTS: usize = 200;

/// The longest script a subscription may have.
pub const MAX_SCRIPT_BYTES: usize = 64 * 1024;
/// The most state a script may keep between runs.
pub const MAX_STATE_BYTES: usize = 64 * 1024;
const MAX_TITLE_CHARS: usize = 200;
const MAX_DESCRIPTION_CHARS: usize = 2_000;
/// How long sent notifications stay.
pub const EVENT_KEEP_SECS: i64 = 7 * 24 * 60 * 60;
/// How long finished dry runs stay.
const TEST_KEEP_SECS: i64 = 24 * 60 * 60;
/// How long a tombstone stays.
const TOMBSTONE_KEEP_SECS: i64 = 30 * 24 * 60 * 60;

fn col_str(row: &Row, col: &str) -> String {
    row.get::<String>(col).unwrap_or_default()
}

fn col_i64(row: &Row, col: &str) -> i64 {
    row.get::<i64>(col).unwrap_or(0)
}

fn col_opt_i64(row: &Row, col: &str) -> Option<i64> {
    row.get::<Option<i64>>(col).ok().flatten()
}

fn col_opt_str(row: &Row, col: &str) -> Option<String> {
    row.get::<Option<String>>(col)
        .ok()
        .flatten()
        .filter(|s| !s.is_empty())
}

/// One subscription as devices wrote it.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct SubscriptionRow {
    pub id: String,
    pub title: String,
    pub description: String,
    pub script: String,
    pub schedule: String,
    pub timezone: String,
    pub urgency: String,
    pub enabled: bool,
    pub created_by: String,
    pub created_at: i64,
    pub updated_at: i64,
    pub run_requested_at: i64,
    pub deleted: bool,
}

impl SubscriptionRow {
    /// What `next_run_at` depends on: a change computes it again.
    pub fn schedule_key(&self) -> String {
        format!(
            "{}|{}|{}",
            self.schedule.trim(),
            self.timezone.trim(),
            self.enabled
        )
    }
}

/// What the leader keeps of a subscription's runs.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct SubscriptionStateRow {
    pub subscription_id: String,
    pub state_json: String,
    pub last_run_at: i64,
    pub last_status: String,
    pub last_error: String,
    pub last_log: String,
    pub next_run_at: i64,
    pub schedule_key: String,
    pub handled_run_request: i64,
    pub runs: i64,
    pub failures: i64,
    pub fired: i64,
    pub updated_at: i64,
}

/// A subscription as the API shows it (`Subscription` in shared/).
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubscriptionView {
    pub id: String,
    pub title: String,
    pub description: String,
    pub script: String,
    pub schedule: String,
    pub timezone: String,
    pub urgency: String,
    pub enabled: bool,
    pub created_by: String,
    pub created_at: i64,
    pub updated_at: i64,
    pub last_run_at: i64,
    pub last_status: String,
    pub last_error: String,
    pub last_log: String,
    pub next_run_at: i64,
    pub runs: i64,
    pub failures: i64,
    pub fired: i64,
    /// `config`, `access` and `accessDigest` (`SubscriptionOptions::json`).
    #[serde(flatten)]
    pub options: serde_json::Map<String, serde_json::Value>,
}

impl SubscriptionView {
    /// With what the owner set for `sub`.
    pub fn with_options(
        mut self,
        sub: &SubscriptionRow,
        options: Option<&crate::SubscriptionOptions>,
    ) -> Self {
        let json = match options {
            Some(o) => o.json(&sub.script),
            None => crate::SubscriptionOptions::default().json(&sub.script),
        };
        if let serde_json::Value::Object(map) = json {
            self.options = map;
        }
        self
    }

    pub fn new(sub: &SubscriptionRow, state: Option<&SubscriptionStateRow>, now: i64) -> Self {
        let mut view = Self {
            id: sub.id.clone(),
            title: sub.title.clone(),
            description: sub.description.clone(),
            script: sub.script.clone(),
            schedule: sub.schedule.clone(),
            timezone: sub.timezone.clone(),
            urgency: sub.urgency.clone(),
            enabled: sub.enabled,
            created_by: sub.created_by.clone(),
            created_at: sub.created_at,
            updated_at: sub.updated_at,
            ..Default::default()
        };
        if let Some(s) = state {
            view.last_run_at = s.last_run_at;
            view.last_status = s.last_status.clone();
            view.last_error = s.last_error.clone();
            view.last_log = s.last_log.clone();
            view.runs = s.runs;
            view.failures = s.failures;
            view.fired = s.fired;
            if s.schedule_key == sub.schedule_key() {
                view.next_run_at = s.next_run_at;
            }
        }
        if sub.enabled && view.next_run_at == 0 {
            view.next_run_at = next_run(&sub.schedule, &sub.timezone, now).unwrap_or(0);
        }
        if !sub.enabled {
            view.next_run_at = 0;
        }
        view
    }
}

/// A notification a subscription sent (`subscription_id`), or a machine
/// (`source`, from `prism notify`).
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubscriptionEventRow {
    pub id: String,
    pub subscription_id: String,
    pub title: String,
    pub body: String,
    pub url: String,
    pub urgency: String,
    #[serde(default)]
    pub source: String,
    pub at: i64,
}

/// The most notifications one machine may send in an hour (`prism notify`).
pub const MACHINE_NOTIFY_PER_HOUR: usize = 30;

/// A dry run a device asked for.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct SubscriptionTestRow {
    pub request_id: String,
    pub script: String,
    pub state_json: String,
    pub requested_by: String,
    pub requested_at: i64,
    pub claimed_by: Option<String>,
    pub done_at: Option<i64>,
    pub result_json: String,
    pub error: String,
}

/// The schedule's cron expression, parsed: five fields, no seconds.
pub fn parse_schedule(schedule: &str) -> Result<croner::Cron, PrismError> {
    let fields = schedule.split_whitespace().count();
    if fields != 5 {
        return Err(PrismError::InvalidInput(format!(
            "The schedule needs five cron fields (minute hour day month weekday), not {fields}: {schedule:?}."
        )));
    }
    croner::parser::CronParser::builder()
        .seconds(croner::parser::Seconds::Disallowed)
        .year(croner::parser::Year::Disallowed)
        .build()
        .parse(schedule.trim())
        .map_err(|err| {
            PrismError::InvalidInput(format!(
                "The schedule {schedule:?} is not valid cron: {err}."
            ))
        })
}

pub fn parse_timezone(timezone: &str) -> Result<chrono_tz::Tz, PrismError> {
    timezone.trim().parse::<chrono_tz::Tz>().map_err(|_| {
        PrismError::InvalidInput(format!(
            "Unknown time zone {timezone:?}; name an IANA zone such as Europe/Vienna."
        ))
    })
}

/// When `schedule` in `timezone` fires next after `after` (seconds since
/// 1970), at least a minute on.
pub fn next_run(schedule: &str, timezone: &str, after: i64) -> Result<i64, PrismError> {
    let cron = parse_schedule(schedule)?;
    let tz = parse_timezone(timezone)?;
    let start: DateTime<chrono_tz::Tz> = tz
        .timestamp_opt(after, 0)
        .single()
        .unwrap_or_else(|| Utc::now().with_timezone(&tz));
    cron.find_next_occurrence(&start, false)
        .map(|t| t.timestamp())
        .map_err(|err| {
            PrismError::InvalidInput(format!("The schedule {schedule:?} never fires: {err}."))
        })
}

/// Checks a subscription a device saves and tidies it.
pub fn check_subscription(row: &mut SubscriptionRow) -> Result<(), PrismError> {
    row.title = row.title.trim().chars().take(MAX_TITLE_CHARS).collect();
    row.description = row
        .description
        .trim()
        .chars()
        .take(MAX_DESCRIPTION_CHARS)
        .collect();
    row.schedule = row
        .schedule
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    row.timezone = row.timezone.trim().to_string();
    row.urgency = row.urgency.trim().to_ascii_lowercase();
    if row.urgency.is_empty() {
        row.urgency = URGENCY_NORMAL.into();
    }
    if row.title.is_empty() {
        return Err(PrismError::InvalidInput(
            "Give the subscription a title.".into(),
        ));
    }
    if row.script.trim().is_empty() {
        return Err(PrismError::InvalidInput(
            "The subscription needs a script.".into(),
        ));
    }
    if row.script.len() > MAX_SCRIPT_BYTES {
        return Err(PrismError::InvalidInput(format!(
            "The script is {} bytes; at most {MAX_SCRIPT_BYTES}.",
            row.script.len()
        )));
    }
    if !URGENCIES.contains(&row.urgency.as_str()) {
        return Err(PrismError::InvalidInput(format!(
            "Urgency {:?} is not one of {}.",
            row.urgency,
            URGENCIES.join(", ")
        )));
    }
    parse_timezone(&row.timezone)?;
    parse_schedule(&row.schedule)?;
    Ok(())
}

fn subscription_from(row: &Row) -> SubscriptionRow {
    SubscriptionRow {
        id: col_str(row, "subscription_id"),
        title: col_str(row, "title"),
        description: col_str(row, "description"),
        script: col_str(row, "script"),
        schedule: col_str(row, "schedule"),
        timezone: col_str(row, "timezone"),
        urgency: col_str(row, "urgency"),
        enabled: col_i64(row, "enabled") != 0,
        created_by: col_str(row, "created_by"),
        created_at: col_i64(row, "created_at"),
        updated_at: col_i64(row, "updated_at"),
        run_requested_at: col_i64(row, "run_requested_at"),
        deleted: col_i64(row, "deleted") != 0,
    }
}

fn state_from(row: &Row) -> SubscriptionStateRow {
    SubscriptionStateRow {
        subscription_id: col_str(row, "subscription_id"),
        state_json: col_str(row, "state_json"),
        last_run_at: col_i64(row, "last_run_at"),
        last_status: col_str(row, "last_status"),
        last_error: col_str(row, "last_error"),
        last_log: col_str(row, "last_log"),
        next_run_at: col_i64(row, "next_run_at"),
        schedule_key: col_str(row, "schedule_key"),
        handled_run_request: col_i64(row, "handled_run_request"),
        runs: col_i64(row, "runs"),
        failures: col_i64(row, "failures"),
        fired: col_i64(row, "fired"),
        updated_at: col_i64(row, "updated_at"),
    }
}

/// The statement that inserts `e` (after its Rocky id) and its values.
pub(crate) fn insert_event(e: &SubscriptionEventRow) -> (&'static str, Vec<SqlValue>) {
    (
        "INSERT INTO subscription_events (id, event_id, subscription_id, title, body, url, urgency, source, at) \
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        params![
            e.id.clone(),
            e.subscription_id.clone(),
            e.title.clone(),
            e.body.clone(),
            e.url.clone(),
            e.urgency.clone(),
            e.source.clone(),
            e.at
        ],
    )
}

const SUBSCRIPTION_COLUMNS: &str = "subscription_id, title, description, script, schedule, timezone, urgency, \
     enabled, created_by, created_at, updated_at, run_requested_at, deleted";

impl PrismClient {
    /// Every subscription's latest row (tombstones included when asked),
    /// newest first.
    pub async fn list_subscriptions(
        &self,
        with_deleted: bool,
    ) -> Result<Vec<SubscriptionRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!("SELECT {SUBSCRIPTION_COLUMNS} FROM subscriptions ORDER BY updated_at ASC, id ASC"),
                params![],
            )
            .await
            .map_err(storage_err)?;
        // Replicas may each have written a row for the same subscription:
        // the latest wins, and a tombstone wins over everything.
        let mut latest: BTreeMap<String, SubscriptionRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let sub = subscription_from(&r);
            match latest.get(&sub.id) {
                Some(have) if have.deleted && !sub.deleted => {}
                _ => {
                    latest.insert(sub.id.clone(), sub);
                }
            }
        }
        let mut out: Vec<_> = latest
            .into_values()
            .filter(|s| with_deleted || !s.deleted)
            .collect();
        out.sort_by(|a, b| {
            b.created_at
                .cmp(&a.created_at)
                .then_with(|| a.id.cmp(&b.id))
        });
        Ok(out)
    }

    pub async fn get_subscription(&self, id: &str) -> Result<Option<SubscriptionRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT {SUBSCRIPTION_COLUMNS} FROM subscriptions WHERE subscription_id = ? \
                     ORDER BY deleted DESC, updated_at DESC, id DESC LIMIT 1"
                ),
                params![id],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows
            .next()
            .await
            .map_err(storage_err)?
            .map(|r| subscription_from(&r)))
    }

    /// Writes `row` as the subscription's only row. A deleted subscription
    /// stays deleted.
    pub async fn put_subscription(&self, row: &SubscriptionRow) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        if !row.deleted
            && let Some(have) = self.get_subscription(&row.id).await?
            && have.deleted
        {
            return Err(PrismError::Conflict(
                "This subscription was deleted.".into(),
            ));
        }
        let row = row.clone();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM subscriptions WHERE subscription_id = ?",
                    params![row.id.clone()],
                )
                .await?;
                let id = tx.next_id("subscriptions").await?;
                tx.execute(
                    &format!("INSERT INTO subscriptions (id, {SUBSCRIPTION_COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"),
                    params![
                        id,
                        row.id,
                        row.title,
                        row.description,
                        row.script,
                        row.schedule,
                        row.timezone,
                        row.urgency,
                        row.enabled,
                        row.created_by,
                        row.created_at,
                        row.updated_at,
                        row.run_requested_at,
                        row.deleted
                    ],
                )
                .await
            })
            .await
            .map(drop)
            .map_err(storage_err)
    }

    /// Deletes a subscription: a tombstone stays for a while, so another
    /// replica's late save can't bring it back.
    pub async fn delete_subscription(&self, id: &str, now: i64) -> Result<bool, PrismError> {
        let Some(have) = self.get_subscription(id).await? else {
            return Ok(false);
        };
        if have.deleted {
            return Ok(true);
        }
        let tombstone = SubscriptionRow {
            id: have.id,
            title: have.title,
            created_by: have.created_by,
            created_at: have.created_at,
            updated_at: now,
            enabled: false,
            deleted: true,
            ..Default::default()
        };
        self.put_subscription(&tombstone).await?;
        Ok(true)
    }

    /// Every subscription's state, by subscription.
    pub async fn subscription_states(
        &self,
    ) -> Result<BTreeMap<String, SubscriptionStateRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT subscription_id, state_json, last_run_at, last_status, last_error, last_log, next_run_at, \
                 schedule_key, handled_run_request, runs, failures, fired, updated_at \
                 FROM subscription_state ORDER BY updated_at ASC, id ASC",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut out = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let s = state_from(&r);
            out.insert(s.subscription_id.clone(), s);
        }
        Ok(out)
    }

    /// Records a run (leader only): the state row and the notifications it
    /// sent, in one write.
    pub async fn record_subscription_run(
        &self,
        state: &SubscriptionStateRow,
        events: &[SubscriptionEventRow],
    ) -> Result<(), PrismError> {
        self.record_subscription_outcome(state, events, &[]).await
    }

    /// Records a run with what it changed about the subscription's actions
    /// (`subscription_actions`), all in one write (leader only).
    pub async fn record_subscription_outcome(
        &self,
        state: &SubscriptionStateRow,
        events: &[SubscriptionEventRow],
        actions: &[ActionWrite],
    ) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let s = state.clone();
        let events = events.to_vec();
        let actions = actions.to_vec();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM subscription_state WHERE subscription_id = ?",
                    params![s.subscription_id.clone()],
                )
                .await?;
                let id = tx.next_id("subscription_state").await?;
                tx.execute(
                    "INSERT INTO subscription_state (id, subscription_id, state_json, last_run_at, last_status, \
                     last_error, last_log, next_run_at, schedule_key, handled_run_request, runs, failures, fired, updated_at) \
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    params![
                        id,
                        s.subscription_id,
                        s.state_json,
                        s.last_run_at,
                        s.last_status,
                        s.last_error,
                        s.last_log,
                        s.next_run_at,
                        s.schedule_key,
                        s.handled_run_request,
                        s.runs,
                        s.failures,
                        s.fired,
                        s.updated_at
                    ],
                )
                .await?;
                for e in &events {
                    let id = tx.next_id("subscription_events").await?;
                    let (sql, mut args) = insert_event(e);
                    args.insert(0, id.into());
                    tx.execute(sql, args).await?;
                }
                for write in &actions {
                    let (sql, args) = match write {
                        ActionWrite::Insert(row) => {
                            let id = tx.next_id("subscription_actions").await?;
                            let (sql, mut args) = insert_action(row);
                            args.insert(0, id.into());
                            (sql, args)
                        }
                        ActionWrite::Update { from_state, from_revision, row } => {
                            update_action(row, from_state, from_revision)
                        }
                    };
                    tx.execute(&sql, args).await?;
                }
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)
    }

    /// The notifications sent since `since`, newest first, at most `limit`.
    pub async fn subscription_events(
        &self,
        since: i64,
        limit: usize,
    ) -> Result<Vec<SubscriptionEventRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT event_id, subscription_id, title, body, url, urgency, source, at FROM subscription_events \
                 WHERE at >= ? ORDER BY at DESC, id DESC LIMIT ?",
                params![since, limit as i64],
            )
            .await
            .map_err(storage_err)?;
        let mut out = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            out.push(SubscriptionEventRow {
                id: col_str(&r, "event_id"),
                subscription_id: col_str(&r, "subscription_id"),
                title: col_str(&r, "title"),
                body: col_str(&r, "body"),
                url: col_str(&r, "url"),
                urgency: col_str(&r, "urgency"),
                source: col_str(&r, "source"),
                at: col_i64(&r, "at"),
            });
        }
        Ok(out)
    }

    /// Dismisses the notifications `event_ids` names (subscriptions' and
    /// machines'): they leave the Inbox on every device, and the leader no
    /// longer posts one it hasn't yet. Returns how many there were; an id
    /// with none (dismissed already, or older than a week) is no error.
    pub async fn dismiss_subscription_events(
        &self,
        event_ids: &[String],
    ) -> Result<usize, PrismError> {
        if event_ids.len() > MAX_DISMISS_EVENTS {
            return Err(PrismError::InvalidInput(format!(
                "Dismiss at most {MAX_DISMISS_EVENTS} notifications at once."
            )));
        }
        let ids: Vec<String> = event_ids
            .iter()
            .filter(|id| !id.is_empty())
            .cloned()
            .collect::<std::collections::BTreeSet<_>>()
            .into_iter()
            .collect();
        if ids.is_empty() {
            return Ok(0);
        }
        let marks = vec!["?"; ids.len()].join(", ");
        // Several workers may have written the same event: every copy goes.
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT COUNT(DISTINCT event_id) AS n FROM subscription_events WHERE event_id IN ({marks})"
                ),
                ids.iter().cloned().map(SqlValue::Text).collect(),
            )
            .await
            .map_err(storage_err)?;
        let found = match rows.next().await.map_err(storage_err)? {
            Some(r) => col_i64(&r, "n"),
            None => 0,
        };
        drop(rows);
        if found == 0 {
            return Ok(0);
        }
        let sql = format!("DELETE FROM subscription_events WHERE event_id IN ({marks})");
        self.db
            .write(async move |tx| {
                tx.execute(&sql, ids.into_iter().map(SqlValue::Text).collect())
                    .await
            })
            .await
            .map_err(storage_err)?;
        Ok(found as usize)
    }

    /// Records a notification a machine sends (`prism notify`): once per
    /// event id, at most [`MACHINE_NOTIFY_PER_HOUR`] an hour per machine.
    /// False when this id was recorded already.
    pub async fn record_machine_notification(
        &self,
        event: &SubscriptionEventRow,
    ) -> Result<bool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let mut rows = self
            .db
            .query(
                "SELECT 1 FROM subscription_events WHERE event_id = ? LIMIT 1",
                params![event.id.clone()],
            )
            .await
            .map_err(storage_err)?;
        if rows.next().await.map_err(storage_err)?.is_some() {
            return Ok(false);
        }
        drop(rows);
        let mut rows = self
            .db
            .query(
                "SELECT COUNT(*) AS n FROM subscription_events WHERE source = ? AND at > ?",
                params![event.source.clone(), event.at - 60 * 60],
            )
            .await
            .map_err(storage_err)?;
        let sent = match rows.next().await.map_err(storage_err)? {
            Some(r) => col_i64(&r, "n"),
            None => 0,
        };
        drop(rows);
        if sent >= MACHINE_NOTIFY_PER_HOUR as i64 {
            return Err(PrismError::Conflict(format!(
                "{} sent {MACHINE_NOTIFY_PER_HOUR} notifications in the last hour; try again later",
                event.source
            )));
        }
        let e = event.clone();
        self.db
            .write(async move |tx| {
                let id = tx.next_id("subscription_events").await?;
                tx.execute(
                    "INSERT INTO subscription_events (id, event_id, subscription_id, title, body, url, urgency, source, at) \
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    params![id, e.id, e.subscription_id, e.title, e.body, e.url, e.urgency, e.source, e.at],
                )
                .await
            })
            .await
            .map(drop)
            .map_err(storage_err)?;
        Ok(true)
    }

    /// Asks the leader for a dry run; asking again with the same request ID
    /// changes nothing.
    pub async fn request_subscription_test(
        &self,
        request_id: &str,
        script: &str,
        state_json: &str,
        requested_by: &str,
        now: i64,
    ) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        if self
            .request_exists("subscription_tests", request_id)
            .await?
        {
            return Ok(());
        }
        self.insert_one(
            "subscription_tests",
            "INSERT INTO subscription_tests (id, request_id, script, state_json, requested_by, requested_at, \
             claimed_by, claimed_at, done_at, result_json, error) VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, NULL, '', '')",
            params![request_id, script, state_json, requested_by, now],
        )
        .await
    }

    pub async fn get_subscription_test(
        &self,
        request_id: &str,
    ) -> Result<Option<SubscriptionTestRow>, PrismError> {
        Ok(self
            .subscription_tests_where("request_id = ?", params![request_id])
            .await?
            .into_iter()
            .next())
    }

    /// Dry runs not done and not claimed by another worker since `stale_before`.
    pub async fn claimable_subscription_tests(
        &self,
        stale_before: i64,
    ) -> Result<Vec<SubscriptionTestRow>, PrismError> {
        self.subscription_tests_where(
            "done_at IS NULL AND (claimed_by IS NULL OR claimed_at < ?)",
            params![stale_before],
        )
        .await
    }

    async fn subscription_tests_where(
        &self,
        filter: &str,
        args: Vec<rocky_sdk::SqlValue>,
    ) -> Result<Vec<SubscriptionTestRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT request_id, script, state_json, requested_by, requested_at, claimed_by, done_at, \
                     result_json, error FROM subscription_tests WHERE {filter} ORDER BY requested_at ASC, id ASC"
                ),
                args,
            )
            .await
            .map_err(storage_err)?;
        let mut out = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            out.push(SubscriptionTestRow {
                request_id: col_str(&r, "request_id"),
                script: col_str(&r, "script"),
                state_json: col_str(&r, "state_json"),
                requested_by: col_str(&r, "requested_by"),
                requested_at: col_i64(&r, "requested_at"),
                claimed_by: col_opt_str(&r, "claimed_by"),
                done_at: col_opt_i64(&r, "done_at"),
                result_json: col_str(&r, "result_json"),
                error: col_str(&r, "error"),
            });
        }
        Ok(out)
    }

    pub async fn claim_subscription_test(
        &self,
        request_id: &str,
        worker: &str,
        now: i64,
        stale_before: i64,
    ) -> Result<bool, PrismError> {
        self.claim_request("subscription_tests", request_id, worker, now, stale_before)
            .await
    }

    pub async fn finish_subscription_test(
        &self,
        request_id: &str,
        worker: &str,
        now: i64,
        result_json: &str,
        error: &str,
    ) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        self.exec_one(
            "UPDATE subscription_tests SET done_at = ?, result_json = ?, error = ? \
             WHERE request_id = ? AND claimed_by = ? AND done_at IS NULL",
            params![now, result_json, error, request_id, worker],
        )
        .await
    }

    /// Forgets old notifications, finished dry runs, old tombstones and the
    /// state of deleted subscriptions (leader only). Writes nothing when
    /// there is nothing to forget.
    pub async fn prune_subscriptions(&self, now: i64) -> Result<(), PrismError> {
        let events_before = now - EVENT_KEEP_SECS;
        let tests_before = now - TEST_KEEP_SECS;
        let tombstones_before = now - TOMBSTONE_KEEP_SECS;
        let checks: [(&str, Vec<rocky_sdk::SqlValue>); 4] = [
            (
                "SELECT 1 FROM subscription_events WHERE at < ? LIMIT 1",
                params![events_before],
            ),
            (
                "SELECT 1 FROM subscription_tests WHERE done_at IS NOT NULL AND done_at < ? LIMIT 1",
                params![tests_before],
            ),
            (
                "SELECT 1 FROM subscriptions WHERE deleted != 0 AND updated_at < ? LIMIT 1",
                params![tombstones_before],
            ),
            (
                "SELECT 1 FROM subscription_state WHERE subscription_id IN \
                 (SELECT subscription_id FROM subscriptions WHERE deleted != 0) LIMIT 1",
                params![],
            ),
        ];
        let mut any = false;
        for (sql, args) in checks {
            let mut rows = self.db.query(sql, args).await.map_err(storage_err)?;
            if rows.next().await.map_err(storage_err)?.is_some() {
                any = true;
                break;
            }
        }
        if !any {
            return Ok(());
        }
        let _guard = self.alerts_lock.lock().await;
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM subscription_events WHERE at < ?",
                    params![events_before],
                )
                .await?;
                tx.execute(
                    "DELETE FROM subscription_tests WHERE done_at IS NOT NULL AND done_at < ?",
                    params![tests_before],
                )
                .await?;
                tx.execute(
                    "DELETE FROM subscription_state WHERE subscription_id IN \
                     (SELECT subscription_id FROM subscriptions WHERE deleted != 0)",
                    params![],
                )
                .await?;
                tx.execute(
                    "DELETE FROM subscriptions WHERE deleted != 0 AND updated_at < ?",
                    params![tombstones_before],
                )
                .await?;
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn schedules_are_five_field_cron_in_a_time_zone() {
        // 2026-11-29 10:07:00 UTC is 11:07 in Vienna.
        let at = 1_795_946_820;
        assert_eq!(
            next_run("*/15 * * * *", "Europe/Vienna", at).unwrap(),
            at + 8 * 60
        );
        // 08:00 Vienna on the next weekday (Monday 30 November) is 07:00 UTC.
        assert_eq!(
            next_run("0 8 * * 1-5", "Europe/Vienna", at).unwrap(),
            1_796_022_000
        );
        assert!(next_run("0 0 8 * * *", "Europe/Vienna", at).is_err());
        assert!(next_run("* * *", "Europe/Vienna", at).is_err());
        assert!(next_run("61 * * * *", "Europe/Vienna", at).is_err());
        assert!(next_run("* * * * *", "Mars/Olympus", at).is_err());
    }

    #[test]
    fn a_subscription_is_checked_and_tidied() {
        let mut row = SubscriptionRow {
            id: "s1".into(),
            title: "  Theo's t3skills ".into(),
            script: "notify('x')".into(),
            schedule: " */30   * * * * ".into(),
            timezone: "Europe/Vienna".into(),
            urgency: "RING".into(),
            ..Default::default()
        };
        check_subscription(&mut row).unwrap();
        assert_eq!(row.title, "Theo's t3skills");
        assert_eq!(row.schedule, "*/30 * * * *");
        assert_eq!(row.urgency, "ring");
        row.urgency = "loud".into();
        assert!(check_subscription(&mut row).is_err());
    }

    #[tokio::test]
    async fn dismissed_notifications_leave_the_list() {
        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        let at = 1_796_800_000;
        for (id, offset) in [("e1", 0), ("e2", 1), ("e3", 2)] {
            let event = SubscriptionEventRow {
                id: id.into(),
                title: format!("Build {id} done"),
                urgency: URGENCY_NORMAL.into(),
                source: "david-server".into(),
                at: at + offset,
                ..Default::default()
            };
            assert!(client.record_machine_notification(&event).await.unwrap());
        }
        let ids = |events: Vec<SubscriptionEventRow>| -> Vec<String> {
            events.into_iter().map(|e| e.id).collect()
        };
        assert_eq!(
            client
                .dismiss_subscription_events(&["e2".into(), "e2".into(), "gone".into(), "".into()])
                .await
                .unwrap(),
            1
        );
        assert_eq!(
            ids(client.subscription_events(0, 10).await.unwrap()),
            ["e3", "e1"]
        );
        // Dismissed already, or nothing named: nothing to do.
        assert_eq!(
            client
                .dismiss_subscription_events(&["e2".into()])
                .await
                .unwrap(),
            0
        );
        assert_eq!(client.dismiss_subscription_events(&[]).await.unwrap(), 0);
        assert_eq!(
            client
                .dismiss_subscription_events(&["e1".into(), "e3".into()])
                .await
                .unwrap(),
            2
        );
        assert!(client.subscription_events(0, 10).await.unwrap().is_empty());
        let too_many = vec!["x".to_string(); MAX_DISMISS_EVENTS + 1];
        assert!(matches!(
            client.dismiss_subscription_events(&too_many).await,
            Err(PrismError::InvalidInput(_))
        ));
    }
}
