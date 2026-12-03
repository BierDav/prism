//! Background automation scripts with optional micro-app cards (`automations`).
//!
//! Each automation is a TypeScript script executed by `prism host` (Bun) with
//! `@prism/sdk` access (`PRISM_URL` + scoped token). An automation may also
//! carry a [`MicroAppCard`] (`micro_app_json`) so Prism clients can list all
//! automations alongside their status cards or webhook endpoints.
//!
//! One row per `id`, replaced on every write. If two replicas write the same
//! `id` concurrently before syncing, reads keep the row with the highest
//! `updated_at` (breaking ties deterministically by `name` then `source`).

use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use rocky_sdk::{Row, params};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// Long-running background script.
pub const TRIGGER_DAEMON: &str = "daemon";
/// Periodically executed script (`interval_secs > 0`).
pub const TRIGGER_INTERVAL: &str = "interval";
/// Triggered via an HTTP webhook endpoint.
pub const TRIGGER_WEBHOOK: &str = "webhook";

/// Not currently running.
pub const AUTOMATION_STOPPED: &str = "stopped";
/// Currently running on its host.
pub const AUTOMATION_RUNNING: &str = "running";
/// Last start or run failed; see `last_error`.
pub const AUTOMATION_ERROR: &str = "error";

/// Maximum length of an automation id, in bytes.
pub const AUTOMATION_ID_MAX: usize = 128;
/// Maximum length of an automation name, in bytes.
pub const AUTOMATION_NAME_MAX: usize = 128;
/// Maximum length of an automation TypeScript source, in bytes.
pub const AUTOMATION_SOURCE_MAX: usize = 256 << 10;

/// Optional micro-app card metadata exposed to Prism clients.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MicroAppCard {
    pub title: String,
    #[serde(default)]
    pub subtitle: String,
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub status: String,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AutomationRow {
    pub id: String,
    pub name: String,
    pub description: String,
    /// TypeScript source executed by Bun with `@prism/sdk`.
    pub source: String,
    /// `daemon`, `interval`, or `webhook`.
    pub trigger_kind: String,
    /// Interval in seconds when `trigger_kind == "interval"`; 0 otherwise.
    pub interval_secs: i64,
    /// Serialized [`MicroAppCard`] JSON, or empty when no card is attached.
    pub micro_app_json: String,
    pub enabled: bool,
    /// Host assigned to run this automation (empty = any eligible host).
    pub host: String,
    /// `stopped`, `running`, or `error`.
    pub status: String,
    pub last_error: String,
    pub updated_at: i64,
}

impl AutomationRow {
    /// Parses `micro_app_json` into a [`MicroAppCard`] when present and valid.
    pub fn micro_app(&self) -> Option<MicroAppCard> {
        let trimmed = self.micro_app_json.trim();
        if trimmed.is_empty() {
            return None;
        }
        serde_json::from_str(trimmed).ok()
    }
}

/// Input for [`PrismClient::upsert_automation`].
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct UpsertAutomation {
    pub id: String,
    pub name: String,
    pub description: String,
    pub source: String,
    pub trigger_kind: String,
    pub interval_secs: i64,
    pub micro_app: Option<MicroAppCard>,
    pub enabled: bool,
    pub host: String,
}

/// Letters, digits, `.`, `_`, and `-`, at most [`AUTOMATION_ID_MAX`] bytes.
pub fn is_valid_automation_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= AUTOMATION_ID_MAX
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
}

pub fn is_valid_trigger_kind(kind: &str) -> bool {
    matches!(kind, TRIGGER_DAEMON | TRIGGER_INTERVAL | TRIGGER_WEBHOOK)
}

pub fn is_valid_automation_status(status: &str) -> bool {
    matches!(
        status,
        AUTOMATION_STOPPED | AUTOMATION_RUNNING | AUTOMATION_ERROR
    )
}

const COLUMNS: &str = "automation_id, name, description, source, trigger_kind, interval_secs, micro_app_json, enabled, host, status, last_error, updated_at";

fn automation_row(r: &Row) -> AutomationRow {
    AutomationRow {
        id: r.get("automation_id").unwrap_or_default(),
        name: r.get("name").unwrap_or_default(),
        description: r.get("description").unwrap_or_default(),
        source: r.get("source").unwrap_or_default(),
        trigger_kind: r.get("trigger_kind").unwrap_or_default(),
        interval_secs: r.get("interval_secs").unwrap_or(0),
        micro_app_json: r.get("micro_app_json").unwrap_or_default(),
        enabled: r.get::<i64>("enabled").unwrap_or(0) != 0,
        host: r.get("host").unwrap_or_default(),
        status: r.get("status").unwrap_or_default(),
        last_error: r.get("last_error").unwrap_or_default(),
        updated_at: r.get("updated_at").unwrap_or(0),
    }
}

fn merge(have: AutomationRow, other: AutomationRow) -> AutomationRow {
    match other.updated_at.cmp(&have.updated_at) {
        std::cmp::Ordering::Greater => other,
        std::cmp::Ordering::Less => have,
        std::cmp::Ordering::Equal => {
            if (&other.name, &other.source) > (&have.name, &have.source) {
                other
            } else {
                have
            }
        }
    }
}

impl PrismClient {
    async fn automation_rows(
        &self,
        id: Option<&str>,
    ) -> Result<BTreeMap<String, AutomationRow>, PrismError> {
        let mut rows = match id {
            Some(id) => {
                self.db
                    .query(
                        &format!("SELECT {COLUMNS} FROM automations WHERE automation_id = ?"),
                        params![id.to_owned()],
                    )
                    .await
            }
            None => {
                self.db
                    .query(&format!("SELECT {COLUMNS} FROM automations"), params![])
                    .await
            }
        }
        .map_err(storage_err)?;
        let mut by_id: BTreeMap<String, AutomationRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let row = automation_row(&r);
            let merged = match by_id.remove(&row.id) {
                Some(have) => merge(have, row),
                None => row,
            };
            by_id.insert(merged.id.clone(), merged);
        }
        Ok(by_id)
    }

    /// Lists all automations ordered by `name`, then `id`.
    pub async fn list_automations(&self) -> Result<Vec<AutomationRow>, PrismError> {
        let mut rows: Vec<AutomationRow> = self.automation_rows(None).await?.into_values().collect();
        rows.sort_by(|a, b| a.name.cmp(&b.name).then_with(|| a.id.cmp(&b.id)));
        Ok(rows)
    }

    /// Fetches a single automation by `id`.
    pub async fn get_automation(&self, id: &str) -> Result<Option<AutomationRow>, PrismError> {
        Ok(self.automation_rows(Some(id)).await?.remove(id))
    }

    /// Creates or updates an automation, preserving existing runtime `status`
    /// and `last_error` when updating an existing row.
    pub async fn upsert_automation(
        &self,
        input: &UpsertAutomation,
        now: i64,
    ) -> Result<AutomationRow, PrismError> {
        if !is_valid_automation_id(&input.id) {
            return Err(PrismError::InvalidInput(format!(
                "{:?} is not a valid automation id: letters, digits, '.', '_' and '-', at most {AUTOMATION_ID_MAX} bytes",
                input.id
            )));
        }
        let name = input.name.trim();
        if name.is_empty() || name.len() > AUTOMATION_NAME_MAX {
            return Err(PrismError::InvalidInput(format!(
                "automation name must be 1..={AUTOMATION_NAME_MAX} bytes"
            )));
        }
        if input.source.len() > AUTOMATION_SOURCE_MAX {
            return Err(PrismError::InvalidInput(format!(
                "automation source holds at most {AUTOMATION_SOURCE_MAX} bytes"
            )));
        }
        let trigger_kind = if input.trigger_kind.is_empty() {
            TRIGGER_DAEMON
        } else {
            input.trigger_kind.as_str()
        };
        if !is_valid_trigger_kind(trigger_kind) {
            return Err(PrismError::InvalidInput(format!(
                "invalid trigger_kind {trigger_kind:?}: expected daemon, interval, or webhook"
            )));
        }
        if trigger_kind == TRIGGER_INTERVAL && input.interval_secs <= 0 {
            return Err(PrismError::InvalidInput(
                "interval trigger requires interval_secs > 0".into(),
            ));
        }
        let micro_app_json = match &input.micro_app {
            Some(card) => {
                serde_json::to_string(card).map_err(|e| PrismError::InvalidInput(e.to_string()))?
            }
            None => String::new(),
        };

        let existing = self.get_automation(&input.id).await?;
        let (status, last_error) = match existing {
            Some(prev) => (prev.status, prev.last_error),
            None => (AUTOMATION_STOPPED.to_owned(), String::new()),
        };

        let row = AutomationRow {
            id: input.id.clone(),
            name: name.to_owned(),
            description: input.description.clone(),
            source: input.source.clone(),
            trigger_kind: trigger_kind.to_owned(),
            interval_secs: if trigger_kind == TRIGGER_INTERVAL {
                input.interval_secs
            } else {
                0
            },
            micro_app_json,
            enabled: input.enabled,
            host: input.host.clone(),
            status,
            last_error,
            updated_at: now,
        };
        self.write_automation(&row).await?;
        Ok(row)
    }

    /// Enables or disables an existing automation.
    pub async fn set_automation_enabled(
        &self,
        id: &str,
        enabled: bool,
        now: i64,
    ) -> Result<AutomationRow, PrismError> {
        let Some(mut row) = self.get_automation(id).await? else {
            return Err(PrismError::NotFound);
        };
        row.enabled = enabled;
        row.updated_at = now;
        self.write_automation(&row).await?;
        Ok(row)
    }

    /// Updates an automation's runtime status (`stopped`, `running`, `error`)
    /// and `last_error`.
    pub async fn set_automation_status(
        &self,
        id: &str,
        status: &str,
        last_error: &str,
        now: i64,
    ) -> Result<AutomationRow, PrismError> {
        if !is_valid_automation_status(status) {
            return Err(PrismError::InvalidInput(format!(
                "invalid status {status:?}: expected stopped, running, or error"
            )));
        }
        let Some(mut row) = self.get_automation(id).await? else {
            return Err(PrismError::NotFound);
        };
        row.status = status.to_owned();
        row.last_error = last_error.to_owned();
        row.updated_at = now;
        self.write_automation(&row).await?;
        Ok(row)
    }

    /// Deletes an automation by `id`. Returns `true` if a row existed.
    pub async fn delete_automation(&self, id: &str) -> Result<bool, PrismError> {
        if self.get_automation(id).await?.is_none() {
            return Ok(false);
        }
        let id = id.to_owned();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM automations WHERE automation_id = ?",
                    params![id],
                )
                .await?;
                Ok::<(), rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)?;
        Ok(true)
    }

    async fn write_automation(&self, row: &AutomationRow) -> Result<(), PrismError> {
        let r = row.clone();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM automations WHERE automation_id = ?",
                    params![r.id.clone()],
                )
                .await?;
                let row_id = tx.next_id("automations").await?;
                tx.execute(
                    &format!("INSERT INTO automations (id, {COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"),
                    params![
                        row_id,
                        r.id,
                        r.name,
                        r.description,
                        r.source,
                        r.trigger_kind,
                        r.interval_secs,
                        r.micro_app_json,
                        if r.enabled { 1i64 } else { 0i64 },
                        r.host,
                        r.status,
                        r.last_error,
                        r.updated_at
                    ],
                )
                .await?;
                Ok::<(), rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    async fn client() -> (PrismClient, tempfile::TempDir) {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        (client, dir)
    }

    #[tokio::test]
    async fn crud_and_enable_disable() {
        let (c, _dir) = client().await;
        assert!(c.list_automations().await.unwrap().is_empty());

        let created = c
            .upsert_automation(
                &UpsertAutomation {
                    id: "pr-digest".into(),
                    name: "PR Digest".into(),
                    description: "Posts daily PR summary".into(),
                    source: "import { prism } from '@prism/sdk'; console.log(prism);".into(),
                    trigger_kind: TRIGGER_INTERVAL.into(),
                    interval_secs: 3600,
                    micro_app: Some(MicroAppCard {
                        title: "PR Digest".into(),
                        subtitle: "Hourly summary".into(),
                        url: "https://pr-digest.quickme.at".into(),
                        status: "idle".into(),
                    }),
                    enabled: true,
                    host: "david-mb".into(),
                },
                1000,
            )
            .await
            .unwrap();

        assert_eq!(created.id, "pr-digest");
        assert_eq!(created.status, AUTOMATION_STOPPED);
        assert!(created.enabled);
        let card = created.micro_app().expect("micro_app");
        assert_eq!(card.title, "PR Digest");
        assert_eq!(card.url, "https://pr-digest.quickme.at");

        let fetched = c.get_automation("pr-digest").await.unwrap().unwrap();
        assert_eq!(fetched, created);

        let disabled = c
            .set_automation_enabled("pr-digest", false, 1010)
            .await
            .unwrap();
        assert!(!disabled.enabled);
        assert_eq!(disabled.updated_at, 1010);

        let running = c
            .set_automation_status("pr-digest", AUTOMATION_RUNNING, "", 1020)
            .await
            .unwrap();
        assert_eq!(running.status, AUTOMATION_RUNNING);

        let listed = c.list_automations().await.unwrap();
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].status, AUTOMATION_RUNNING);

        assert!(c.delete_automation("pr-digest").await.unwrap());
        assert!(!c.delete_automation("pr-digest").await.unwrap());
        assert!(c.get_automation("pr-digest").await.unwrap().is_none());
    }

    #[tokio::test]
    async fn validation_rejects_bad_inputs() {
        let (c, _dir) = client().await;
        let err = c
            .upsert_automation(
                &UpsertAutomation {
                    id: "bad id/with spaces".into(),
                    name: "Bad".into(),
                    trigger_kind: TRIGGER_DAEMON.into(),
                    ..Default::default()
                },
                1000,
            )
            .await
            .unwrap_err();
        assert!(matches!(err, PrismError::InvalidInput(_)));

        let err = c
            .upsert_automation(
                &UpsertAutomation {
                    id: "bad-interval".into(),
                    name: "Bad Interval".into(),
                    trigger_kind: TRIGGER_INTERVAL.into(),
                    interval_secs: 0,
                    ..Default::default()
                },
                1000,
            )
            .await
            .unwrap_err();
        assert!(matches!(err, PrismError::InvalidInput(_)));

        let err = c
            .set_automation_enabled("missing", true, 1000)
            .await
            .unwrap_err();
        assert!(matches!(err, PrismError::NotFound));
    }

    #[test]
    fn micro_app_card_roundtrips_json() {
        let card = MicroAppCard {
            title: "Build Watcher".into(),
            subtitle: "CI status".into(),
            url: "https://ci.quickme.at".into(),
            status: "healthy".into(),
        };
        let encoded = serde_json::to_string(&card).unwrap();
        let row = AutomationRow {
            micro_app_json: encoded,
            ..Default::default()
        };
        assert_eq!(row.micro_app(), Some(card));
        assert_eq!(AutomationRow::default().micro_app(), None);
    }
}
