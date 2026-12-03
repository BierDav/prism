//! Replicated config registrations and the Space wake handoff.

use crate::client::{PrismClient, storage_err};
use crate::publications::is_valid_publication_name;
use crate::types::PrismError;
use rocky_sdk::params;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct MicroAppConfig {
    pub name: String,
    pub kind: MicroAppKind,
    pub port: u16,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub command: Option<String>,
    #[serde(default)]
    pub auth: MicroAppAuth,
    pub card: MicroAppCard,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub space_id: Option<String>,
    #[serde(default)]
    pub ephemeral: bool,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MicroAppKind {
    Http,
    Port,
    Desktop,
}

#[derive(Clone, Copy, Debug, Default, Eq, Ord, PartialEq, PartialOrd, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MicroAppAuth {
    Public,
    #[default]
    Owner,
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct MicroAppCard {
    pub title: String,
    #[serde(default)]
    pub subtitle: String,
    #[serde(default)]
    pub icon: String,
}

impl MicroAppConfig {
    pub fn validate(&self) -> Result<(), PrismError> {
        if !is_valid_publication_name(&self.name) {
            return Err(PrismError::InvalidInput(
                "name must be a DNS label of up to 40 lowercase letters, digits or single inner hyphens".into(),
            ));
        }
        if self.port == 0 || self.card.title.trim().is_empty() {
            return Err(PrismError::InvalidInput(
                "port must be nonzero and card.title is required".into(),
            ));
        }
        if self.kind != MicroAppKind::Http && self.auth == MicroAppAuth::Public {
            return Err(PrismError::InvalidInput(
                "public exposure requires kind = http".into(),
            ));
        }
        if let Some(id) = &self.space_id {
            validate_space_id(id)?;
        }
        Ok(())
    }
}

fn validate_space_id(id: &str) -> Result<(), PrismError> {
    if id.is_empty()
        || id.len() > 128
        || matches!(id, "." | "..")
        || !id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"-_.".contains(&b))
    {
        return Err(PrismError::InvalidInput(
            "space_id must contain 1–128 letters, digits, dots, underscores or hyphens".into(),
        ));
    }
    Ok(())
}

#[derive(Clone, Debug, Eq, PartialEq, Serialize)]
pub struct RegisteredMicroApp {
    pub machine: String,
    pub config: MicroAppConfig,
}

#[derive(Clone, Copy, Debug, Default, Eq, Ord, PartialEq, PartialOrd, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MicroAppSpaceState {
    #[default]
    Active,
    Suspended,
}

pub(crate) struct AppRow {
    pub(crate) machine: String,
    pub(crate) config: Option<MicroAppConfig>,
    pub(crate) revision: i64,
}

#[derive(Clone, Copy, Default, Eq, Ord, PartialEq, PartialOrd)]
struct SpaceRow {
    revision: i64,
    state: MicroAppSpaceState,
    wake_requested: bool,
}

type Spaces = BTreeMap<(String, String), SpaceRow>;

/// Read from Rocky so any edge provider has the same view as the host.
#[derive(Default)]
pub struct MicroAppRegistry {
    pub apps: Vec<RegisteredMicroApp>,
    spaces: Spaces,
}

impl MicroAppRegistry {
    pub fn state(&self, app: &RegisteredMicroApp) -> MicroAppSpaceState {
        app.config
            .space_id
            .as_ref()
            .and_then(|id| self.spaces.get(&(app.machine.clone(), id.clone())))
            .map_or(MicroAppSpaceState::Active, |row| row.state)
    }
}

impl PrismClient {
    pub(crate) async fn micro_app_rows(&self) -> Result<BTreeMap<String, AppRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT name, machine, config, revision FROM micro_apps ORDER BY id",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut apps: BTreeMap<String, AppRow> = BTreeMap::new();
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let name = row.get("name").map_err(storage_err)?;
            let encoded: String = row.get("config").map_err(storage_err)?;
            let config = if encoded.is_empty() {
                None
            } else {
                let config: MicroAppConfig = serde_json::from_str(&encoded)
                    .map_err(|err| PrismError::Storage(err.to_string()))?;
                config.validate()?;
                if config.name != name {
                    return Err(PrismError::Storage(
                        "micro-app name differs from its config".into(),
                    ));
                }
                Some(config)
            };
            let candidate = AppRow {
                machine: row.get("machine").map_err(storage_err)?,
                revision: row.get("revision").map_err(storage_err)?,
                config,
            };
            // Equal revisions can arrive from different replicas. A delete
            // wins, then owner auth. The lowest Rocky id breaks other ties.
            let rank = |app: &AppRow| {
                (
                    app.revision,
                    app.config.is_none(),
                    app.config.as_ref().map(|cfg| cfg.auth),
                )
            };
            if apps
                .get(&name)
                .is_none_or(|app| rank(&candidate) > rank(app))
            {
                apps.insert(name, candidate);
            }
        }
        Ok(apps)
    }

    async fn micro_app_spaces(&self) -> Result<Spaces, PrismError> {
        let mut rows = self.db.query(
            "SELECT machine, space_id, revision, suspended, wake_requested FROM micro_app_spaces",
            params![],
        ).await.map_err(storage_err)?;
        let mut spaces: Spaces = BTreeMap::new();
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let key = (
                row.get("machine").map_err(storage_err)?,
                row.get("space_id").map_err(storage_err)?,
            );
            let candidate = SpaceRow {
                revision: row.get("revision").map_err(storage_err)?,
                state: if row.get::<i64>("suspended").map_err(storage_err)? != 0 {
                    MicroAppSpaceState::Suspended
                } else {
                    MicroAppSpaceState::Active
                },
                wake_requested: row.get::<i64>("wake_requested").map_err(storage_err)? != 0,
            };
            let existing = spaces.entry(key).or_default();
            *existing = (*existing).max(candidate);
        }
        Ok(spaces)
    }

    pub async fn micro_app_registry(&self) -> Result<MicroAppRegistry, PrismError> {
        let apps = self
            .micro_app_rows()
            .await?
            .into_values()
            .filter_map(|row| {
                Some(RegisteredMicroApp {
                    machine: row.machine,
                    config: row.config?,
                })
            })
            .collect();
        Ok(MicroAppRegistry {
            apps,
            spaces: self.micro_app_spaces().await?,
        })
    }

    /// Upsert under a globally unique name, owned by the registering machine.
    /// Retrying identical config does not create another Rocky write.
    pub async fn register_micro_app(
        &self,
        machine: &str,
        config: &MicroAppConfig,
    ) -> Result<bool, PrismError> {
        config.validate()?;
        let _guard = self.micro_apps_lock.lock().await;
        let rows = self.micro_app_rows().await?;
        let existing = rows.get(&config.name);
        if let Some(row) = existing.filter(|r| r.config.is_some()) {
            if row.machine != machine {
                return Err(PrismError::Conflict(
                    "that micro-app name is registered on another machine".into(),
                ));
            }
            if row.config.as_ref() == Some(config) {
                return Ok(false);
            }
        }
        let encoded =
            serde_json::to_string(config).map_err(|err| PrismError::Storage(err.to_string()))?;
        let revision = existing.map_or(1, |row| row.revision + 1);
        self.write_micro_app(machine, &config.name, encoded, revision)
            .await?;
        Ok(existing.is_none_or(|row| row.config.is_none()))
    }

    pub async fn delete_micro_app(&self, machine: &str, name: &str) -> Result<(), PrismError> {
        let _guard = self.micro_apps_lock.lock().await;
        let rows = self.micro_app_rows().await?;
        let row = rows
            .get(name)
            .filter(|row| row.config.is_some() && row.machine == machine)
            .ok_or(PrismError::NotFound)?;
        self.write_micro_app(machine, name, String::new(), row.revision + 1)
            .await
    }

    async fn write_micro_app(
        &self,
        machine: &str,
        name: &str,
        config: String,
        revision: i64,
    ) -> Result<(), PrismError> {
        let (machine, name) = (machine.to_owned(), name.to_owned());
        self.db.write(async move |tx| {
            tx.execute("DELETE FROM micro_apps WHERE name = ?", params![name.clone()]).await?;
            let id = tx.next_id("micro_apps").await?;
            tx.execute(
                "INSERT INTO micro_apps (id, name, machine, config, revision) VALUES (?, ?, ?, ?, ?)",
                params![id, name, machine, config, revision],
            ).await
        }).await.map(drop).map_err(storage_err)
    }

    /// Report a Space transition. Going active clears the pending wake.
    pub async fn set_micro_app_space_state(
        &self,
        machine: &str,
        space_id: &str,
        state: MicroAppSpaceState,
    ) -> Result<(), PrismError> {
        validate_space_id(space_id)?;
        let _guard = self.micro_apps_lock.lock().await;
        let existing = self
            .micro_app_spaces()
            .await?
            .remove(&(machine.into(), space_id.into()))
            .unwrap_or_default();
        if existing.state == state {
            return Ok(());
        }
        self.write_micro_app_space(
            machine,
            space_id,
            SpaceRow {
                revision: existing.revision + 1,
                state,
                wake_requested: false,
            },
        )
        .await
    }

    /// Queue at most one wake per suspension, shared by every app of the Space.
    /// Returns the current state so a stale edge route can report progress.
    pub async fn request_micro_app_wake(
        &self,
        machine: &str,
        space_id: &str,
    ) -> Result<MicroAppSpaceState, PrismError> {
        let _guard = self.micro_apps_lock.lock().await;
        let mut row = self
            .micro_app_spaces()
            .await?
            .remove(&(machine.into(), space_id.into()))
            .unwrap_or_default();
        if row.state == MicroAppSpaceState::Suspended && !row.wake_requested {
            row.wake_requested = true;
            self.write_micro_app_space(machine, space_id, row).await?;
        }
        Ok(row.state)
    }

    pub async fn pending_micro_app_wakes(&self, machine: &str) -> Result<Vec<String>, PrismError> {
        Ok(self
            .micro_app_spaces()
            .await?
            .into_iter()
            .filter(|((host, _), row)| host == machine && row.wake_requested)
            .map(|((_, id), _)| id)
            .collect())
    }

    async fn write_micro_app_space(
        &self,
        machine: &str,
        space_id: &str,
        row: SpaceRow,
    ) -> Result<(), PrismError> {
        let (machine, space_id) = (machine.to_owned(), space_id.to_owned());
        self.db.write(async move |tx| {
            tx.execute(
                "DELETE FROM micro_app_spaces WHERE machine = ? AND space_id = ?",
                params![machine.clone(), space_id.clone()],
            ).await?;
            let id = tx.next_id("micro_app_spaces").await?;
            tx.execute(
                "INSERT INTO micro_app_spaces (id, machine, space_id, revision, suspended, wake_requested) VALUES (?, ?, ?, ?, ?, ?)",
                params![id, machine, space_id, row.revision, row.state == MicroAppSpaceState::Suspended, row.wake_requested],
            ).await
        }).await.map(drop).map_err(storage_err)
    }
}
