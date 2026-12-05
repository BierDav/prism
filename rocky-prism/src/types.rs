use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

pub const PLACEMENT_ROLES: &[&str] = &[
    "implementation",
    "research",
    "review",
    "design",
    "test",
    "general",
];

#[derive(Debug, thiserror::Error)]
pub enum PrismError {
    #[error("{0}")]
    InvalidInput(String),
    #[error("{0}")]
    Conflict(String),
    #[error("not found")]
    NotFound,
    #[error("storage error: {0}")]
    Storage(String),
    #[error("storage error: {0}")]
    SchemaMismatch(String),
    /// A failure Rocky marks retryable, such as a table that is not writable
    /// while synced rows are still being imported (`Incomplete`). The same
    /// write usually succeeds moments later; see `retry_unavailable`.
    #[error("storage busy: {0}")]
    Unavailable(String),
    /// The replica file is from an older Rocky (an older replica format,
    /// `ErrorKind::UnsupportedGeneration`); Rocky left it untouched. The
    /// device sets it aside and joins again (a new invitation, or a link).
    #[error("{0}")]
    OldReplica(String),
    /// The replica can't be opened and Rocky says it can't repair it in
    /// place ([`is_broken_replica`]); Rocky left it untouched. A worker pod
    /// other than pod 0 sets it aside and joins again (`provision::open`).
    #[error("{0}")]
    BrokenReplica(String),
    /// Rocky found an interrupted enrollment and no installed database.
    #[error("storage error: {0}")]
    JoinUnfinished(String),
}

/// Whether Rocky says this replica is inconsistent for good, so it has to be
/// moved aside and the device has to join again. The one place that decides
/// it, by Rocky's typed `ErrorKind`, never by its message. A retryable or
/// transient kind never is, and a replica Rocky repairs while opening (Rocky
/// #132) opens normally.
///
/// Only `ErrorKind::ReplicaDiverged` (Rocky v0.1.0-beta.28, code
/// `replica_diverged`, never retryable): a replica's open-time verification
/// found the copy contradicting its own history, meaning "move the directory
/// aside and join again as a new device". It also covers replicas broken by
/// Rocky's own upgrade bugs, which a later Rocky release may open again, so
/// the directory is set aside and never deleted. This keys on that kind
/// alone, never on `Storage` (which I/O, SQLite and durability failures
/// share), `Rejected` (a peer's rejected message too) or on message text.
pub fn is_broken_replica(kind: &rocky_sdk::ErrorKind) -> bool {
    matches!(kind, rocky_sdk::ErrorKind::ReplicaDiverged)
}

/// What [`PrismError::BrokenReplica`] says.
pub(crate) fn broken_replica(err: &rocky_sdk::Error) -> PrismError {
    PrismError::BrokenReplica(format!(
        "This device's replica can't be opened and Rocky can't repair it ({err}); it has to \
         join again with a fresh replica and a new invitation."
    ))
}

/// What [`PrismError::OldReplica`] says.
pub(crate) fn old_replica(err: &rocky_sdk::Error) -> PrismError {
    PrismError::OldReplica(format!(
        "This device's replica is from an older Rocky version ({err}); it has to join again \
         with a fresh replica and a new invitation."
    ))
}

impl From<rocky_sdk::Error> for PrismError {
    fn from(err: rocky_sdk::Error) -> Self {
        if matches!(err.kind(), rocky_sdk::ErrorKind::UnsupportedGeneration) {
            old_replica(&err)
        } else if is_broken_replica(err.kind()) {
            broken_replica(&err)
        } else if matches!(err.kind(), rocky_sdk::ErrorKind::SchemaMismatch { .. }) {
            PrismError::SchemaMismatch(err.to_string())
        } else if matches!(err.kind(), rocky_sdk::ErrorKind::JoinUnfinished) {
            PrismError::JoinUnfinished(err.to_string())
        } else if err.retryable() {
            PrismError::Unavailable(err.to_string())
        } else {
            PrismError::Storage(err.to_string())
        }
    }
}

impl PrismError {
    /// Rocky refused a read or write because this replica doesn't hold
    /// everything the table depends on yet (`Unavailable::Incomplete`). Unlike
    /// a busy database this lasts until the missing operations arrive, and for
    /// a node whose author log forked, forever. Rocky's SQL failure carries the
    /// reason only in its message.
    pub fn is_incomplete(&self) -> bool {
        matches!(self, PrismError::Unavailable(message) | PrismError::Storage(message)
            if message.contains("is not available: Incomplete"))
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlacementOption {
    pub id: String,
    /// A string, or a boolean for a T3 toggle option (fast mode).
    pub value: serde_json::Value,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlacementSelection {
    #[serde(rename = "instanceId")]
    pub instance_id: String,
    pub model: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub options: Vec<PlacementOption>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlacementActiveHours {
    pub start: i32,
    pub end: i32,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PlacementPolicy {
    #[serde(rename = "switchAtPercent")]
    pub switch_at_percent: f64,
    /// An entry with at most this many session windows of weekly slack is
    /// preferred for new threads ("promoted").
    #[serde(rename = "weeklySlackSessions")]
    pub weekly_slack_sessions: f64,
    /// At most this many, and running threads move onto it from entries with
    /// more slack. None means DEFAULT_WEEKLY_MOVE_SLACK_SESSIONS.
    #[serde(
        rename = "weeklyMoveSlackSessions",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub weekly_move_slack_sessions: Option<f64>,
    #[serde(
        rename = "activeHours",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub active_hours: Option<PlacementActiveHours>,
    #[serde(
        rename = "roleProfiles",
        default,
        skip_serializing_if = "BTreeMap::is_empty"
    )]
    pub role_profiles: BTreeMap<String, String>,
    /// Temporary limits per gateway account (`claude-alex`), set with
    /// `PrismClient::set_account_limit`; `set_placement_policy` leaves them
    /// alone, so an app that doesn't know them can't drop them.
    #[serde(
        rename = "accountLimits",
        default,
        skip_serializing_if = "BTreeMap::is_empty"
    )]
    pub account_limits: BTreeMap<String, PlacementAccountLimit>,
}

/// A temporary limit on one account: placement counts the account's session
/// window as full at `session_percent` used and its weekly window at
/// `weekly_percent`, until `until`. "Stop with 30% of the session left" is
/// `session_percent: 70`.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct PlacementAccountLimit {
    #[serde(
        rename = "sessionPercent",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub session_percent: Option<f64>,
    #[serde(
        rename = "weeklyPercent",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub weekly_percent: Option<f64>,
    /// When the limit ends (RFC 3339); empty: until it is removed.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub until: String,
}

pub const DEFAULT_WEEKLY_MOVE_SLACK_SESSIONS: f64 = 1.5;

impl PlacementPolicy {
    pub fn weekly_move_slack(&self) -> f64 {
        self.weekly_move_slack_sessions
            .unwrap_or(DEFAULT_WEEKLY_MOVE_SLACK_SESSIONS)
    }
}

impl Default for PlacementPolicy {
    fn default() -> Self {
        Self {
            switch_at_percent: 95.0,
            weekly_slack_sessions: 3.0,
            weekly_move_slack_sessions: None,
            active_hours: None,
            role_profiles: BTreeMap::new(),
            account_limits: BTreeMap::new(),
        }
    }
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PlacementWindow {
    #[serde(rename = "usedPercent")]
    pub used_percent: f64,
    #[serde(rename = "resetsAt", default, skip_serializing_if = "String::is_empty")]
    pub resets_at: String,
}

/// One gateway account's windows as the AI gateway last reported them, which
/// the worker reads from ClickHouse (`ai_usage.account_limits`). A model
/// `<account>/<model>` uses its account's windows.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct AccountUsage {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session: Option<PlacementWindow>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub weekly: Option<PlacementWindow>,
    /// A model family's own allowance, by lowercase family (`gemini` from
    /// the gateway's `model:Gemini` window): Antigravity meters Gemini apart
    /// from its weekly window, which counts Claude and GPT only.
    #[serde(
        rename = "modelWeekly",
        default,
        skip_serializing_if = "BTreeMap::is_empty"
    )]
    pub model_weekly: BTreeMap<String, PlacementWindow>,
    /// When the gateway last read the account's windows (unix seconds).
    #[serde(rename = "observedAt", default)]
    pub observed_at: i64,
    /// The gateway's provider for the account (`claude`, `codex`,
    /// `antigravity`, …), or empty when unknown.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub provider: String,
    /// The gateway turned the account off (an offline or signed-out login):
    /// it routes nothing to it, whatever its windows read.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub disabled: bool,
}

impl AccountUsage {
    /// The weekly window that limits `model` (`<account>/<model>`): its
    /// family's own allowance when the account reports one, else the
    /// account's weekly window, which on Antigravity limits Claude and GPT
    /// only ([`crate::is_third_party_model`]).
    pub fn weekly_for(&self, model: &str) -> Option<&PlacementWindow> {
        let name = model.split_once('/').map_or(model, |(_, name)| name);
        if let Some(window) = self
            .model_weekly
            .iter()
            .find(|(family, _)| {
                name.strip_prefix(family.as_str())
                    .is_some_and(|rest| rest.starts_with('-'))
            })
            .map(|(_, window)| window)
        {
            return Some(window);
        }
        if self.provider == crate::ANTIGRAVITY && !crate::is_third_party_model(model) {
            return None;
        }
        self.weekly.as_ref()
    }
}

/// [`AccountUsage`] per gateway account (`claude-alex`, `codex-2`).
pub type UsageByAccount = BTreeMap<String, AccountUsage>;

/// What the apps rank with (the `placement_usage` setting): the readings and
/// burn rates the workers ranked with last. Usage never goes into the host
/// reports, so it doesn't replicate with every change.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct PlacementUsageSnapshot {
    /// When a worker wrote it (unix seconds).
    #[serde(default)]
    pub at: i64,
    /// Lease generation of the leader that wrote this snapshot (0 for legacy
    /// unversioned snapshots). A stale writer with a lower generation cannot
    /// overwrite a successor's snapshot.
    #[serde(default)]
    pub generation: u64,
    /// Readings per model, keyed `<instanceId>/<model>`.
    #[serde(default)]
    pub models: BTreeMap<String, PlacementUsageReading>,
    /// Percent of the session window one running thread uses per hour, per
    /// model (`PlacementLoad::burn_per_thread_per_hour`).
    #[serde(default)]
    pub burn: BTreeMap<String, f64>,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct PlacementUsageReading {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session: Option<PlacementWindow>,
    /// When `session` was observed (unix seconds). Falls back to `snapshot.at`
    /// when absent.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session_at: Option<i64>,
    /// Latest known future reset for `session` when another reading in the
    /// same jitter window had a later reset than `session.resets_at`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session_latest_reset: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub weekly: Option<PlacementWindow>,
    /// When `weekly` was observed (unix seconds). Falls back to `snapshot.at`
    /// when absent.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub weekly_at: Option<i64>,
    /// Latest known future reset for `weekly` when another reading in the
    /// same jitter window had a later reset than `weekly.resets_at`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub weekly_latest_reset: Option<String>,
    /// Why the workers skip the model though its host offers it (the gateway
    /// turned its account off).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub blocked: Option<String>,
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct PlacementLoad {
    pub running: i32,
    pub burn_per_thread_per_hour: Option<f64>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct PlacementEntryInput {
    pub selection: PlacementSelection,
    pub enabled: bool,
    pub session_share_of_weekly: Option<f64>,
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct PlacementHostModel {
    pub blocked: Option<String>,
    pub session: Option<PlacementWindow>,
    pub weekly: Option<PlacementWindow>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PlacementEntryDecision {
    pub selection: PlacementSelection,
    pub state: String,
    pub reason: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session: Option<PlacementWindow>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub weekly: Option<PlacementWindow>,
    #[serde(rename = "runningThreads")]
    pub running_threads: i32,
    #[serde(
        rename = "predictedSessionPercent",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub predicted_session_percent: Option<f64>,
    #[serde(
        rename = "weeklySlackSessions",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub weekly_slack_sessions: Option<f64>,
    /// Live threads can keep their cache near a reset without admitting more work.
    #[serde(
        rename = "acceptsNewWork",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub accepts_new_work: Option<bool>,
    /// Why a running thread on this entry is compacted in place: the entry
    /// runs into its limit on purpose (its weekly allowance still has to be
    /// spent), and the limit is close. The thread compacts on this account and
    /// continues here, so the move at the limit hands over a short context.
    /// Not sent: T3 sees it only as a move whose `to` is its `from`.
    #[serde(skip)]
    pub compact_before_limit: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PlacementProfileDecision {
    pub id: String,
    pub label: String,
    pub next: Option<PlacementSelection>,
    pub ranked: Vec<PlacementEntryDecision>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PlacementMoveTarget {
    pub to: PlacementSelection,
    pub reason: String,
}

#[derive(Clone, Debug, PartialEq)]
pub struct PlacementSample {
    pub account: String,
    pub at: i64,
    pub used: f64,
    pub running: i32,
}

#[derive(Clone, Debug, PartialEq)]
pub struct PlacementProfileRow {
    pub id: String,
    pub label: String,
    pub position: i32,
    pub entries: Vec<PlacementEntryRow>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct PlacementEntryRow {
    pub profile_id: String,
    pub position: i32,
    pub instance_id: String,
    pub model: String,
    pub reasoning: String,
    pub enabled: bool,
    pub session_share_of_weekly: Option<f64>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct PlacementMoveRow {
    pub id: String,
    pub machine: String,
    pub thread_id: String,
    pub kind: String,
    pub from: PlacementSelection,
    pub to: PlacementSelection,
    pub reason: String,
    pub at: i64,
    pub state: String,
    pub done_at: Option<i64>,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct PlacementSyncRequest {
    #[serde(default)]
    pub v: i32,
    #[serde(rename = "environmentId", default)]
    pub environment_id: String,
    #[serde(default)]
    pub models: Vec<PlacementSyncModel>,
    #[serde(default)]
    pub threads: Vec<PlacementSyncThread>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub moves: Vec<PlacementMoveAck>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PlacementSyncModel {
    #[serde(rename = "instanceId")]
    pub instance_id: String,
    pub model: String,
    #[serde(default)]
    pub label: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub driver: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub provider: String,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub hidden: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reasoning: Option<PlacementSyncReasoning>,
    #[serde(default)]
    pub blocked: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub session: Option<PlacementWindow>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub weekly: Option<PlacementWindow>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlacementSyncReasoning {
    #[serde(rename = "optionId")]
    pub option_id: String,
    #[serde(default)]
    pub levels: Vec<String>,
    #[serde(default)]
    pub default: String,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlacementSyncThread {
    #[serde(rename = "threadId")]
    pub thread_id: String,
    #[serde(default)]
    pub title: String,
    pub profile: String,
    pub selection: PlacementSelection,
    #[serde(default)]
    pub running: bool,
    /// True for app-owned delegated child threads (never provider-native subagents).
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub delegate: bool,
    /// T3 thread status (`running`, `completed`, `failed`, `cancelled`, `interrupted`, …).
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub status: String,
    #[serde(
        rename = "latestRunId",
        default,
        skip_serializing_if = "String::is_empty"
    )]
    pub latest_run_id: String,
    #[serde(
        rename = "latestRunCompletedAt",
        default,
        skip_serializing_if = "String::is_empty"
    )]
    pub latest_run_completed_at: String,
    #[serde(
        rename = "stopRequested",
        default,
        skip_serializing_if = "std::ops::Not::not"
    )]
    pub stop_requested: bool,
    #[serde(
        rename = "waitingForOwner",
        default,
        skip_serializing_if = "std::ops::Not::not"
    )]
    pub waiting_for_owner: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub settled: bool,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub snoozed: bool,
    #[serde(
        rename = "pendingBackgroundWork",
        default,
        skip_serializing_if = "std::ops::Not::not"
    )]
    pub pending_background_work: bool,
    #[serde(
        rename = "lastErrorClass",
        default,
        skip_serializing_if = "String::is_empty"
    )]
    pub last_error_class: String,
    #[serde(
        rename = "lastError",
        default,
        skip_serializing_if = "String::is_empty"
    )]
    pub last_error: String,
    #[serde(
        rename = "usageLimitResetAt",
        default,
        skip_serializing_if = "String::is_empty"
    )]
    pub usage_limit_reset_at: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlacementMoveAck {
    pub id: String,
    pub state: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub detail: String,
}

/// Logged to ClickHouse when Prism stops retrying a failing delegate after its
/// restart cap is exhausted; not part of the T3 wire response.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PlacementRestartGaveUp {
    pub id: String,
    pub profile: String,
    pub thread_id: String,
    pub from_model: String,
    pub reason: String,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlacementSyncCapabilities {
    #[serde(
        rename = "delegateRestart",
        default,
        skip_serializing_if = "std::ops::Not::not"
    )]
    pub delegate_restart: bool,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PlacementSyncResponse {
    pub v: i32,
    #[serde(rename = "checkedAt")]
    pub checked_at: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub capabilities: Option<PlacementSyncCapabilities>,
    pub policy: PlacementPolicy,
    pub profiles: Vec<PlacementSyncProfileResp>,
    pub actions: PlacementSyncActions,
    pub moves: Vec<PlacementSyncMoveResp>,
    #[serde(skip)]
    pub restart_gave_up: Vec<PlacementRestartGaveUp>,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlacementSyncActions {
    #[serde(
        rename = "textGeneration",
        default,
        skip_serializing_if = "String::is_empty"
    )]
    pub text_generation: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlacementActions {
    #[serde(rename = "alertFix")]
    pub alert_fix: String,
    #[serde(
        rename = "textGeneration",
        default,
        skip_serializing_if = "String::is_empty"
    )]
    pub text_generation: String,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PlacementSyncProfileResp {
    pub id: String,
    pub label: String,
    pub entries: Vec<PlacementSyncEntryResp>,
    pub next: Option<PlacementSelection>,
    pub ranked: Vec<PlacementEntryDecision>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PlacementSyncEntryResp {
    pub selection: PlacementSelection,
    pub enabled: bool,
    #[serde(
        rename = "sessionShareOfWeekly",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub session_share_of_weekly: Option<f64>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlacementSyncMoveResp {
    pub id: String,
    #[serde(rename = "threadId")]
    pub thread_id: String,
    /// Omitted for normal moves/compactions; `"restart"` for a delegate auto-restart.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    pub from: PlacementSelection,
    pub to: PlacementSelection,
    pub reason: String,
    /// Prompt to dispatch when `kind == Some("restart")`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub prompt: Option<String>,
    /// Expected `latestRunId` when `kind == Some("restart")`; T3 refuses the
    /// restart if the live thread moved to a different run.
    #[serde(
        rename = "expectedRunId",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub expected_run_id: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PlacementView {
    pub profiles: Vec<PlacementProfileView>,
    pub models: Vec<PlacementModelView>,
    #[serde(rename = "alertFixProfile")]
    pub alert_fix_profile: String,
    pub actions: PlacementActions,
    pub roles: Vec<String>,
    pub policy: PlacementPolicy,
    pub moves: Vec<PlacementMoveView>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PlacementProfileView {
    pub id: String,
    pub label: String,
    /// The configured entries precede suggestions from the catalog.
    #[serde(rename = "configuredEntryCount", default)]
    pub configured_entry_count: usize,
    pub entries: Vec<PlacementEntryView>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PlacementEntryView {
    #[serde(rename = "instanceId")]
    pub instance_id: String,
    pub model: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub label: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub driver: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub provider: String,
    pub reasoning: String,
    pub enabled: bool,
    #[serde(
        rename = "sessionShareOfWeekly",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub session_share_of_weekly: Option<f64>,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub state: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub reason: String,
    #[serde(
        rename = "runningThreads",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub running_threads: Option<i32>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlacementModelView {
    #[serde(rename = "instanceId")]
    pub instance_id: String,
    pub model: String,
    pub label: String,
    pub driver: String,
    pub provider: String,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub hidden: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reasoning: Option<PlacementModelReasoningView>,
    pub machines: Vec<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlacementModelReasoningView {
    pub levels: Vec<String>,
    pub default: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct PlacementMoveView {
    pub machine: String,
    #[serde(rename = "threadId")]
    pub thread_id: String,
    /// Omitted for normal moves; `"restart"` for delegate restarts and cap-exhausted markers.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    pub from: String,
    pub to: String,
    pub reason: String,
    pub at: i64,
    pub state: String,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PutPlacementProfileRequest {
    pub label: String,
    #[serde(default)]
    pub entries: Vec<PutPlacementEntryInput>,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct PutPlacementEntryInput {
    #[serde(rename = "instanceId")]
    pub instance_id: String,
    pub model: String,
    #[serde(default)]
    pub reasoning: String,
    #[serde(default)]
    pub enabled: bool,
    #[serde(rename = "sessionShareOfWeekly", default)]
    pub session_share_of_weekly: Option<f64>,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct SetPlacementActionsRequest {
    #[serde(rename = "alertFix", default)]
    pub alert_fix: Option<String>,
    #[serde(rename = "textGeneration", default)]
    pub text_generation: Option<String>,
    #[serde(rename = "roleProfiles", default)]
    pub role_profiles: Option<BTreeMap<String, Option<String>>>,
}

#[cfg(test)]
mod broken_replica_tests {
    use rocky_sdk::ErrorKind;

    /// No kind Rocky has today means "move the replica aside": not `Storage`
    /// (real I/O failures too), not `Rejected`, not any other. The rejoin path
    /// waits for Rocky's dedicated kind.
    #[test]
    fn only_a_diverged_replica_is_set_aside() {
        assert!(super::is_broken_replica(&ErrorKind::ReplicaDiverged));
        for kind in [
            ErrorKind::Storage,
            ErrorKind::Rejected,
            ErrorKind::StoreSuperseded,
            ErrorKind::UnsupportedGeneration,
            ErrorKind::Internal,
            ErrorKind::Busy,
            ErrorKind::Conflict,
            ErrorKind::Closed,
            ErrorKind::NoDatabase,
            ErrorKind::JoinUnfinished,
            ErrorKind::HistoryFull,
            ErrorKind::Quota,
            ErrorKind::Removed,
            ErrorKind::Remote { retryable: false },
        ] {
            assert!(!super::is_broken_replica(&kind), "{kind:?}");
        }
    }
}
