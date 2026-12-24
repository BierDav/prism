//! What subscriptions do beyond notifying (docs/automations.md): actions
//! their scripts propose, which the owner approves on a device, or lets a
//! subscription do without asking, for exactly the scope they allowed.
//!
//! - `subscription_options`: a subscription's `config` (what the owner sets
//!   for the script), the `access` its author asks for, and which of it the
//!   owner allowed. Its own table, so an older app saving the subscription
//!   doesn't drop it. What the owner allowed holds for one digest of script,
//!   config and access: a change to any of them takes it back.
//! - `subscription_actions`: one row per subscription and `key`. A run says
//!   what should be done as of now ([`plan_actions`]); the key keeps the same thing
//!   from being proposed, sent or rung twice, however often it runs. The
//!   leader applies what is approved (worker/src/subscriptions/actions.rs).
//!
//! Every change is an update guarded on the state (and, where the content
//! matters, the revision) it leaves, so an approval that crosses a run or a
//! second replica's write never approves something else.

use crate::alerts::sha256_hex;
use crate::client::{PrismClient, storage_err};
use crate::subscriptions::{SubscriptionEventRow, SubscriptionRow, insert_event};
use crate::types::PrismError;
use rocky_sdk::{Row, SqlValue, params};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};
use std::collections::{BTreeMap, BTreeSet};

/// The most actions one run may propose.
pub const MAX_ACTIONS: usize = 50;
/// The largest arguments of a proposed tool call, as JSON.
pub const MAX_ARGUMENTS_BYTES: usize = 16 * 1024;
/// The largest config of a subscription, as JSON.
pub const MAX_CONFIG_BYTES: usize = 64 * 1024;
/// The most scopes a subscription may ask for.
pub const MAX_ACCESS: usize = 20;
/// The most actions one decision names.
pub const MAX_DECISIONS: usize = 200;
const MAX_KEY_CHARS: usize = 200;
/// How long an action that is over keeps its key after it was last proposed.
const ACTION_KEEP_SECS: i64 = 60 * 24 * 60 * 60;
/// How often a run says again that it still proposes an action that is over.
const SEEN_EVERY_SECS: i64 = 24 * 60 * 60;
/// How long after `at` a ring still rings.
const RING_LATE_SECS: i64 = 15 * 60;
/// How long after `at` a tool call still goes out.
const TOOL_LATE_SECS: i64 = 60 * 60;

/// Calls a tool of the owner's tool gateway.
pub const ACTION_TOOL: &str = "tool";
/// Rings the phone at `at`, as `notify` with urgency `ring` does.
pub const ACTION_RING: &str = "ring";
/// Not proposed: remembers the key of a notification that was sent.
pub const ACTION_NOTIFY: &str = "notify";
/// What the row of such a key is kept under. Proposals can't use it.
pub const NOTIFY_KEY_PREFIX: &str = "notify:";

pub const ACTION_PENDING: &str = "pending";
pub const ACTION_APPROVED: &str = "approved";
pub const ACTION_APPLYING: &str = "applying";
pub const ACTION_APPLIED: &str = "applied";
/// The gateway or the tool answered that it failed.
pub const ACTION_FAILED: &str = "failed";
/// It went out and no answer came: only the owner may send it again.
pub const ACTION_UNKNOWN: &str = "unknown";
pub const ACTION_DISMISSED: &str = "dismissed";
pub const ACTION_EXPIRED: &str = "expired";
/// The subscription no longer proposes it.
pub const ACTION_WITHDRAWN: &str = "withdrawn";

/// `approved_by` of what the owner's opt-in approved. No device is named so.
pub const APPROVED_BY_ACCESS: &str = "access:";

/// What a scope is for.
pub const ACCESS_READ: &str = "read";
pub const ACCESS_APPLY: &str = "apply";
pub const ACCESS_RING: &str = "ring";

/// `value` as JSON with every object's keys in order.
fn canonical(value: &Value) -> String {
    match value {
        Value::Object(map) => {
            let sorted: BTreeMap<&String, String> =
                map.iter().map(|(k, v)| (k, canonical(v))).collect();
            let fields: Vec<String> = sorted
                .into_iter()
                .map(|(k, v)| format!("{}:{v}", Value::String(k.clone())))
                .collect();
            format!("{{{}}}", fields.join(","))
        }
        Value::Array(items) => {
            format!(
                "[{}]",
                items.iter().map(canonical).collect::<Vec<_>>().join(",")
            )
        }
        other => other.to_string(),
    }
}

fn short_hash(text: &str) -> String {
    sha256_hex(text)[..24].to_string()
}

/// One thing a subscription asks to do without the owner's tap: read with a
/// tool while it runs (`read`), have the calls of a tool it proposes applied
/// (`apply`, only those whose `arguments` include these), or ring at the
/// times it proposes (`ring`).
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Access {
    pub kind: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub tool: String,
    #[serde(default, skip_serializing_if = "Map::is_empty")]
    pub arguments: Map<String, Value>,
}

impl Access {
    pub fn id(&self) -> String {
        short_hash(&canonical(&serde_json::to_value(self).unwrap_or_default()))
    }

    fn check(&self) -> Result<(), PrismError> {
        let bad = |why: &str| Err(PrismError::InvalidInput(format!("access: {why}")));
        match self.kind.as_str() {
            ACCESS_READ | ACCESS_APPLY if self.tool.trim().is_empty() => {
                bad("read and apply name a tool")
            }
            ACCESS_READ if !self.arguments.is_empty() => bad("read takes no arguments"),
            ACCESS_RING if !self.tool.is_empty() || !self.arguments.is_empty() => {
                bad("ring takes neither a tool nor arguments")
            }
            ACCESS_READ | ACCESS_APPLY | ACCESS_RING => Ok(()),
            other => bad(&format!("kind {other:?} is not read, apply or ring")),
        }
    }

    /// Whether this scope lets `action` go ahead without asking.
    pub fn covers(&self, action: &ProposedAction) -> bool {
        match self.kind.as_str() {
            ACCESS_APPLY => {
                action.kind == ACTION_TOOL
                    && action.tool == self.tool
                    && self
                        .arguments
                        .iter()
                        .all(|(k, v)| action.arguments.get(k) == Some(v))
            }
            ACCESS_RING => action.kind == ACTION_RING,
            _ => false,
        }
    }
}

/// What the owner sets for a subscription, apart from its script.
#[derive(Clone, Debug, PartialEq)]
pub struct SubscriptionOptions {
    pub subscription_id: String,
    /// The script's `config`: a JSON object.
    pub config: Value,
    pub access: Vec<Access>,
    /// The ids of the [`Access`] the owner allowed, for `allowed_for`.
    pub allowed: Vec<String>,
    pub allowed_for: String,
    pub updated_at: i64,
}

impl Default for SubscriptionOptions {
    fn default() -> Self {
        Self {
            subscription_id: String::new(),
            config: json!({}),
            access: Vec::new(),
            allowed: Vec::new(),
            allowed_for: String::new(),
            updated_at: 0,
        }
    }
}

impl SubscriptionOptions {
    /// What the owner's opt-in is for: this script with this config and access.
    pub fn digest(&self, script: &str) -> String {
        let access = serde_json::to_value(&self.access).unwrap_or_default();
        short_hash(&canonical(&json!([script, self.config, access])))
    }

    /// The scopes that hold for `script` as it is now.
    pub fn allowed_access(&self, script: &str) -> Vec<Access> {
        if self.allowed.is_empty() || self.allowed_for != self.digest(script) {
            return Vec::new();
        }
        self.access
            .iter()
            .filter(|a| self.allowed.contains(&a.id()))
            .cloned()
            .collect()
    }

    /// `config`, `access` (each with whether it is allowed) and the digest
    /// an opt-in names, as the API shows them.
    pub fn json(&self, script: &str) -> Value {
        let allowed = self.allowed_access(script);
        let access: Vec<Value> = self
            .access
            .iter()
            .map(|a| {
                json!({"id": a.id(), "kind": a.kind, "tool": a.tool, "arguments": a.arguments,
                       "allowed": allowed.contains(a)})
            })
            .collect();
        json!({"config": self.config, "access": access, "accessDigest": self.digest(script)})
    }
}

/// Checks a config and the access a subscription asks for.
pub fn check_options(config: &Value, access: &[Access]) -> Result<(), PrismError> {
    if !config.is_object() {
        return Err(PrismError::InvalidInput(
            "config must be a JSON object.".into(),
        ));
    }
    if config.to_string().len() > MAX_CONFIG_BYTES {
        return Err(PrismError::InvalidInput(format!(
            "config is over {MAX_CONFIG_BYTES} bytes."
        )));
    }
    if access.len() > MAX_ACCESS {
        return Err(PrismError::InvalidInput(format!(
            "A subscription asks for at most {MAX_ACCESS} kinds of access."
        )));
    }
    access.iter().try_for_each(Access::check)
}

/// An action as a script proposes it.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProposedAction {
    /// What makes it this action: the same key is the same thing to do.
    pub key: String,
    pub kind: String,
    pub title: String,
    pub detail: String,
    pub tool: String,
    pub arguments: Value,
    /// Not before (0: as soon as it is approved).
    pub at: i64,
    /// Not after (0: as long as the subscription proposes it).
    pub expires_at: i64,
}

impl ProposedAction {
    /// Checks and tidies what a script proposed.
    pub fn check(mut self) -> Result<Self, String> {
        self.key = self.key.trim().to_string();
        self.title = crate::truncate(self.title.trim(), 200);
        self.detail = crate::truncate(self.detail.trim(), 1_000);
        self.tool = self.tool.trim().to_string();
        if self.key.is_empty() || self.key.chars().count() > MAX_KEY_CHARS {
            return Err(format!("give a key of at most {MAX_KEY_CHARS} characters"));
        }
        if self.key.starts_with(NOTIFY_KEY_PREFIX) {
            return Err(format!(
                "{}: a key can't start with {NOTIFY_KEY_PREFIX}",
                self.key
            ));
        }
        if self.title.is_empty() {
            return Err(format!("{}: give a title", self.key));
        }
        if self.at < 0 || self.expires_at < 0 {
            return Err(format!(
                "{}: at and expires are seconds since 1970",
                self.key
            ));
        }
        match self.kind.as_str() {
            ACTION_TOOL => {
                if self.tool.is_empty() {
                    return Err(format!("{}: name the tool to call, or set ring", self.key));
                }
                if !self.arguments.is_object() {
                    return Err(format!("{}: arguments must be an object", self.key));
                }
                if self.arguments.to_string().len() > MAX_ARGUMENTS_BYTES {
                    return Err(format!(
                        "{}: arguments are over {MAX_ARGUMENTS_BYTES} bytes",
                        self.key
                    ));
                }
            }
            ACTION_RING => {
                if self.at == 0 {
                    return Err(format!("{}: say when to ring (at)", self.key));
                }
                if !self.tool.is_empty() {
                    return Err(format!("{}: either ring or a tool, not both", self.key));
                }
                self.arguments = json!({});
            }
            other => return Err(format!("{}: unknown kind {other:?}", self.key)),
        }
        if self.expires_at == 0 && self.at > 0 {
            self.expires_at = self.at
                + if self.kind == ACTION_RING {
                    RING_LATE_SECS
                } else {
                    TOOL_LATE_SECS
                };
        }
        if self.expires_at > 0 && self.expires_at <= self.at {
            return Err(format!("{}: expires must be after at", self.key));
        }
        Ok(self)
    }

    /// What an approval is for: what would be done, and when. A ring's text
    /// is what it does; a tool call's title and detail only describe it.
    pub fn revision(&self) -> String {
        let what = if self.kind == ACTION_RING {
            json!([self.kind, self.at, self.title, self.detail])
        } else {
            json!([self.kind, self.at, self.tool, self.arguments])
        };
        short_hash(&canonical(&what))
    }
}

/// A proposed action and what became of it.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct SubscriptionActionRow {
    pub id: String,
    pub subscription_id: String,
    pub action: ProposedAction,
    pub revision: String,
    pub state: String,
    /// The device whose owner approved it, or [`APPROVED_BY_ACCESS`].
    pub approved_by: String,
    pub claimed_by: String,
    /// What the tool answered.
    pub result: Value,
    pub error: String,
    pub created_at: i64,
    pub updated_at: i64,
    /// When a run last proposed it (to a day once it is over).
    pub seen_at: i64,
}

impl SubscriptionActionRow {
    /// Still to be decided or done.
    pub fn open(&self) -> bool {
        matches!(
            self.state.as_str(),
            ACTION_PENDING | ACTION_APPROVED | ACTION_APPLYING
        )
    }

    pub fn automatic(&self) -> bool {
        self.approved_by == APPROVED_BY_ACCESS
    }

    pub fn expired(&self, now: i64) -> bool {
        self.action.expires_at > 0 && now >= self.action.expires_at
    }

    /// As the API shows it.
    pub fn json(&self) -> Value {
        let a = &self.action;
        json!({
            "id": self.id, "subscriptionId": self.subscription_id, "key": a.key, "kind": a.kind,
            "title": a.title, "detail": a.detail, "tool": a.tool, "arguments": a.arguments,
            "at": a.at, "expiresAt": a.expires_at, "revision": self.revision, "state": self.state,
            "automatic": self.automatic(), "approvedBy": if self.automatic() { "" } else { &self.approved_by },
            "result": self.result, "error": self.error,
            "createdAt": self.created_at, "updatedAt": self.updated_at,
        })
    }

    /// As the script's `action(key)` sees it.
    pub fn script_json(&self) -> Value {
        json!({"state": self.state, "arguments": self.action.arguments, "at": self.action.at,
               "result": self.result, "error": self.error, "updatedAt": self.updated_at})
    }
}

/// The row id of `key` in `subscription_id`: the same on every replica.
pub fn action_id(subscription_id: &str, key: &str) -> String {
    short_hash(&format!("{subscription_id}\0{key}"))
}

/// One write of a run to `subscription_actions`.
#[derive(Clone, Debug, PartialEq)]
pub enum ActionWrite {
    Insert(SubscriptionActionRow),
    /// Replaces the row unless it left this state or revision meanwhile.
    Update {
        from_state: String,
        from_revision: String,
        row: SubscriptionActionRow,
    },
}

impl ActionWrite {
    pub fn row(&self) -> &SubscriptionActionRow {
        match self {
            Self::Insert(row) | Self::Update { row, .. } => row,
        }
    }

    /// Whether the owner has something new to decide.
    pub fn asks(&self) -> bool {
        self.row().state == ACTION_PENDING
            && match self {
                Self::Insert(_) => true,
                Self::Update {
                    from_state,
                    from_revision,
                    row,
                } => from_state != ACTION_PENDING || *from_revision != row.revision,
            }
    }
}

/// What a successful run changes about a subscription's actions. `proposed`
/// is everything it wants done as of now:
///
/// - a new key waits for the owner, or is approved when `allowed` covers it;
/// - a key that waits, or was approved, takes the new content; when what
///   would be done changed, it has to be approved again;
/// - a key that is over (applied, dismissed, failed, unknown) stays over;
/// - one withdrawn or expired comes back when it is proposed again;
/// - one that waits or was approved and is no longer proposed is withdrawn.
pub fn plan_actions(
    subscription_id: &str,
    existing: &BTreeMap<String, SubscriptionActionRow>,
    proposed: &[ProposedAction],
    allowed: &[Access],
    now: i64,
) -> Vec<ActionWrite> {
    let mut writes = Vec::new();
    let mut named = BTreeSet::new();
    for action in proposed {
        if !named.insert(action.key.as_str()) {
            continue;
        }
        let revision = action.revision();
        let automatic = allowed.iter().any(|a| a.covers(action));
        let fresh = || SubscriptionActionRow {
            id: action_id(subscription_id, &action.key),
            subscription_id: subscription_id.to_string(),
            action: action.clone(),
            revision: revision.clone(),
            state: if automatic {
                ACTION_APPROVED
            } else {
                ACTION_PENDING
            }
            .into(),
            approved_by: if automatic { APPROVED_BY_ACCESS } else { "" }.into(),
            result: Value::Null,
            created_at: now,
            updated_at: now,
            seen_at: now,
            ..Default::default()
        };
        let over = action.expires_at > 0 && now >= action.expires_at;
        let Some(have) = existing.get(&action.key) else {
            if !over {
                writes.push(ActionWrite::Insert(fresh()));
            }
            continue;
        };
        let update = |row| ActionWrite::Update {
            from_state: have.state.clone(),
            from_revision: have.revision.clone(),
            row,
        };
        match have.state.as_str() {
            ACTION_PENDING | ACTION_APPROVED | ACTION_WITHDRAWN | ACTION_EXPIRED => {
                if over {
                    // The leader's sweep ends an open one.
                    continue;
                }
                let same = have.revision == revision;
                // The owner's own approval holds; an opt-in only while it is given.
                let approved =
                    have.state == ACTION_APPROVED && same && (automatic || !have.automatic());
                if (approved || (have.state == ACTION_PENDING && same && !automatic))
                    && have.action == *action
                {
                    continue;
                }
                let mut row = fresh();
                row.created_at = have.created_at;
                if approved {
                    row.state = have.state.clone();
                    row.approved_by = have.approved_by.clone();
                    row.error = have.error.clone();
                    row.updated_at = have.updated_at;
                }
                writes.push(update(row));
            }
            ACTION_APPLYING => {}
            _ if now - have.seen_at >= SEEN_EVERY_SECS => {
                let mut row = have.clone();
                row.seen_at = now;
                writes.push(update(row));
            }
            _ => {}
        }
    }
    for have in existing.values() {
        if !named.contains(have.action.key.as_str())
            && matches!(have.state.as_str(), ACTION_PENDING | ACTION_APPROVED)
        {
            let mut row = have.clone();
            row.state = ACTION_WITHDRAWN.into();
            row.approved_by.clear();
            row.updated_at = now;
            writes.push(ActionWrite::Update {
                from_state: have.state.clone(),
                from_revision: have.revision.clone(),
                row,
            });
        }
    }
    writes
}

/// Whether a notification with `key` is still to be sent, and what remembers
/// the key: sent once, it is never sent again while runs keep naming it.
pub fn notify_once(
    subscription_id: &str,
    existing: &BTreeMap<String, SubscriptionActionRow>,
    key: &str,
    title: &str,
    now: i64,
) -> (bool, Option<ActionWrite>) {
    let key = format!("{NOTIFY_KEY_PREFIX}{key}");
    match existing.get(&key) {
        Some(have) if now - have.seen_at < SEEN_EVERY_SECS => (false, None),
        Some(have) => {
            let mut row = have.clone();
            row.seen_at = now;
            let write = ActionWrite::Update {
                from_state: have.state.clone(),
                from_revision: have.revision.clone(),
                row,
            };
            (false, Some(write))
        }
        None => {
            let row = SubscriptionActionRow {
                id: action_id(subscription_id, &key),
                subscription_id: subscription_id.to_string(),
                action: ProposedAction {
                    key,
                    kind: ACTION_NOTIFY.into(),
                    title: title.to_string(),
                    arguments: json!({}),
                    ..Default::default()
                },
                state: ACTION_APPLIED.into(),
                created_at: now,
                updated_at: now,
                seen_at: now,
                ..Default::default()
            };
            (true, Some(ActionWrite::Insert(row)))
        }
    }
}

/// What became of a decision: the ids approved and dismissed, and those that
/// had changed, or were over, since the owner saw them.
#[derive(Clone, Debug, Default, PartialEq, Serialize)]
pub struct Decision {
    pub approved: Vec<String>,
    pub dismissed: Vec<String>,
    pub changed: Vec<String>,
}

const OPTION_COLUMNS: &str =
    "subscription_id, config_json, access_json, allowed_json, allowed_for, updated_at";
const ACTION_COLUMNS: &str = "action_id, subscription_id, action_key, kind, title, detail, tool, arguments_json, \
     run_at, expires_at, revision, state, approved_by, claimed_by, result_json, error, created_at, updated_at, seen_at";

fn text(row: &Row, col: &str) -> String {
    row.get::<String>(col).unwrap_or_default()
}

fn int(row: &Row, col: &str) -> i64 {
    row.get::<i64>(col).unwrap_or(0)
}

fn json_col(row: &Row, col: &str) -> Value {
    serde_json::from_str(&text(row, col)).unwrap_or(Value::Null)
}

fn options_from(row: &Row) -> SubscriptionOptions {
    let config = json_col(row, "config_json");
    SubscriptionOptions {
        subscription_id: text(row, "subscription_id"),
        config: if config.is_object() {
            config
        } else {
            json!({})
        },
        access: serde_json::from_value(json_col(row, "access_json")).unwrap_or_default(),
        allowed: serde_json::from_value(json_col(row, "allowed_json")).unwrap_or_default(),
        allowed_for: text(row, "allowed_for"),
        updated_at: int(row, "updated_at"),
    }
}

fn action_from(row: &Row) -> SubscriptionActionRow {
    SubscriptionActionRow {
        id: text(row, "action_id"),
        subscription_id: text(row, "subscription_id"),
        action: ProposedAction {
            key: text(row, "action_key"),
            kind: text(row, "kind"),
            title: text(row, "title"),
            detail: text(row, "detail"),
            tool: text(row, "tool"),
            arguments: json_col(row, "arguments_json"),
            at: int(row, "run_at"),
            expires_at: int(row, "expires_at"),
        },
        revision: text(row, "revision"),
        state: text(row, "state"),
        approved_by: text(row, "approved_by"),
        claimed_by: text(row, "claimed_by"),
        result: json_col(row, "result_json"),
        error: text(row, "error"),
        created_at: int(row, "created_at"),
        updated_at: int(row, "updated_at"),
        seen_at: int(row, "seen_at"),
    }
}

/// The statement that inserts `r` (after its Rocky id) and its values.
pub(crate) fn insert_action(r: &SubscriptionActionRow) -> (String, Vec<SqlValue>) {
    let a = &r.action;
    (
        format!(
            "INSERT INTO subscription_actions (id, {ACTION_COLUMNS}) VALUES (?{})",
            ", ?".repeat(19)
        ),
        params![
            r.id.clone(),
            r.subscription_id.clone(),
            a.key.clone(),
            a.kind.clone(),
            a.title.clone(),
            a.detail.clone(),
            a.tool.clone(),
            a.arguments.to_string(),
            a.at,
            a.expires_at,
            r.revision.clone(),
            r.state.clone(),
            r.approved_by.clone(),
            r.claimed_by.clone(),
            r.result.to_string(),
            r.error.clone(),
            r.created_at,
            r.updated_at,
            r.seen_at
        ],
    )
}

/// The statement that writes `r` unless it left `from_state` or
/// `from_revision` meanwhile, and its values.
pub(crate) fn update_action(
    r: &SubscriptionActionRow,
    from_state: &str,
    from_revision: &str,
) -> (String, Vec<SqlValue>) {
    let a = &r.action;
    (
        "UPDATE subscription_actions SET title = ?, detail = ?, kind = ?, tool = ?, arguments_json = ?, \
         run_at = ?, expires_at = ?, revision = ?, state = ?, approved_by = ?, claimed_by = ?, error = ?, \
         updated_at = ?, seen_at = ? WHERE action_id = ? AND state = ? AND revision = ?"
            .into(),
        params![
            a.title.clone(),
            a.detail.clone(),
            a.kind.clone(),
            a.tool.clone(),
            a.arguments.to_string(),
            a.at,
            a.expires_at,
            r.revision.clone(),
            r.state.clone(),
            r.approved_by.clone(),
            r.claimed_by.clone(),
            r.error.clone(),
            r.updated_at,
            r.seen_at,
            r.id.clone(),
            from_state.to_string(),
            from_revision.to_string()
        ],
    )
}

impl PrismClient {
    /// Every subscription's options, by subscription.
    pub async fn subscription_options(
        &self,
    ) -> Result<BTreeMap<String, SubscriptionOptions>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!("SELECT {OPTION_COLUMNS} FROM subscription_options ORDER BY updated_at ASC, id ASC"),
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut out = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let o = options_from(&r);
            out.insert(o.subscription_id.clone(), o);
        }
        Ok(out)
    }

    async fn write_options(&self, o: SubscriptionOptions) -> Result<(), PrismError> {
        let access = serde_json::to_string(&o.access).unwrap_or_default();
        let allowed = serde_json::to_string(&o.allowed).unwrap_or_default();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM subscription_options WHERE subscription_id = ?",
                    params![o.subscription_id.clone()],
                )
                .await?;
                let id = tx.next_id("subscription_options").await?;
                tx.execute(
                    &format!("INSERT INTO subscription_options (id, {OPTION_COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?)"),
                    params![
                        id,
                        o.subscription_id,
                        o.config.to_string(),
                        access,
                        allowed,
                        o.allowed_for,
                        o.updated_at
                    ],
                )
                .await
            })
            .await
            .map(drop)
            .map_err(storage_err)
    }

    /// Sets a subscription's config and the access it asks for (None: as it
    /// is). What the owner allowed stays only while nothing it was for changes.
    pub async fn put_subscription_options(
        &self,
        id: &str,
        config: Option<Value>,
        access: Option<Vec<Access>>,
        now: i64,
    ) -> Result<(), PrismError> {
        if config.is_none() && access.is_none() {
            return Ok(());
        }
        let _guard = self.alerts_lock.lock().await;
        let mut o = self
            .subscription_options()
            .await?
            .remove(id)
            .unwrap_or_default();
        let before = o.clone();
        o.subscription_id = id.to_string();
        o.config = config.unwrap_or(o.config);
        o.access = access.unwrap_or(o.access);
        check_options(&o.config, &o.access)?;
        if o == before {
            return Ok(());
        }
        o.updated_at = now;
        self.write_options(o).await
    }

    /// The owner's opt-in, from a device: exactly `allowed` (ids of the
    /// access it asks for) goes without asking from now on, for the script,
    /// config and access `digest` names. A conflict when those changed since
    /// the owner saw them.
    pub async fn allow_subscription_access(
        &self,
        id: &str,
        allowed: &[String],
        digest: &str,
        now: i64,
    ) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let sub = self
            .get_subscription(id)
            .await?
            .filter(|s| !s.deleted)
            .ok_or_else(|| PrismError::InvalidInput("No such subscription.".into()))?;
        let mut o = self
            .subscription_options()
            .await?
            .remove(id)
            .unwrap_or_default();
        if o.digest(&sub.script) != digest {
            return Err(PrismError::Conflict(
                "This subscription changed since you opened it. Look at it again.".into(),
            ));
        }
        let ids: Vec<String> = o.access.iter().map(Access::id).collect();
        if let Some(other) = allowed.iter().find(|a| !ids.contains(a)) {
            return Err(PrismError::InvalidInput(format!(
                "This subscription doesn't ask for access {other:?}."
            )));
        }
        o.subscription_id = id.to_string();
        o.allowed = ids.into_iter().filter(|i| allowed.contains(i)).collect();
        o.allowed_for = digest.to_string();
        o.updated_at = now;
        self.write_options(o).await
    }

    async fn actions_where(
        &self,
        filter: &str,
        args: Vec<SqlValue>,
    ) -> Result<Vec<SubscriptionActionRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT {ACTION_COLUMNS} FROM subscription_actions WHERE {filter} ORDER BY id"
                ),
                args,
            )
            .await
            .map_err(storage_err)?;
        // Two leaders may both have inserted a key: updates name the action,
        // so both rows say the same; the first counts.
        let mut seen = BTreeSet::new();
        let mut out = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let a = action_from(&r);
            if seen.insert(a.id.clone()) {
                out.push(a);
            }
        }
        Ok(out)
    }

    /// A subscription's actions by key, those that are over included.
    pub async fn actions_of_subscription(
        &self,
        subscription_id: &str,
    ) -> Result<BTreeMap<String, SubscriptionActionRow>, PrismError> {
        Ok(self
            .actions_where("subscription_id = ?", params![subscription_id])
            .await?
            .into_iter()
            .map(|a| (a.action.key.clone(), a))
            .collect())
    }

    /// Every action still to be decided or done.
    pub async fn open_subscription_actions(
        &self,
    ) -> Result<Vec<SubscriptionActionRow>, PrismError> {
        self.actions_where("state IN ('pending', 'approved', 'applying')", params![])
            .await
    }

    /// What the owner sees: open actions, and those over since `since`, the
    /// next to happen first. Withdrawn ones and notifications' keys are left out.
    pub async fn list_subscription_actions(
        &self,
        since: i64,
    ) -> Result<Vec<SubscriptionActionRow>, PrismError> {
        let mut out = self
            .actions_where(
                "kind != 'notify' AND state != 'withdrawn' \
                 AND (state IN ('pending', 'approved', 'applying') OR updated_at >= ?)",
                params![since],
            )
            .await?;
        out.sort_by_key(|a| {
            (
                !a.open(),
                if a.open() { a.action.at } else { -a.updated_at },
            )
        });
        Ok(out)
    }

    /// The owner's decision on a device: approves each action only as the
    /// `revision` they saw, and dismisses others for good.
    pub async fn decide_subscription_actions(
        &self,
        approve: &[(String, String)],
        dismiss: &[String],
        device: &str,
        now: i64,
    ) -> Result<Decision, PrismError> {
        if approve.len() + dismiss.len() > MAX_DECISIONS {
            return Err(PrismError::InvalidInput(format!(
                "Decide at most {MAX_DECISIONS} actions at once."
            )));
        }
        if device.is_empty() || device == APPROVED_BY_ACCESS {
            return Err(PrismError::InvalidInput("This device has no name.".into()));
        }
        let _guard = self.alerts_lock.lock().await;
        let mut out = Decision::default();
        let mut writes = Vec::new();
        for (id, revision) in approve {
            let have = self
                .actions_where("action_id = ?", params![id.clone()])
                .await?
                .pop();
            let decidable = have.is_some_and(|a| {
                a.revision == *revision
                    && !a.expired(now)
                    && a.action.kind != ACTION_NOTIFY
                    && matches!(
                        a.state.as_str(),
                        ACTION_PENDING | ACTION_FAILED | ACTION_UNKNOWN
                    )
            });
            if !decidable {
                out.changed.push(id.clone());
                continue;
            }
            writes.push((
                "UPDATE subscription_actions SET state = 'approved', approved_by = ?, error = '', updated_at = ? \
                 WHERE action_id = ? AND revision = ? AND state IN ('pending', 'failed', 'unknown')",
                params![device, now, id.clone(), revision.clone()],
            ));
            out.approved.push(id.clone());
        }
        for id in dismiss {
            let have = self
                .actions_where("action_id = ?", params![id.clone()])
                .await?
                .pop();
            if !have.is_some_and(|a| {
                matches!(
                    a.state.as_str(),
                    ACTION_PENDING | ACTION_APPROVED | ACTION_FAILED | ACTION_UNKNOWN
                )
            }) {
                out.changed.push(id.clone());
                continue;
            }
            writes.push((
                "UPDATE subscription_actions SET state = 'dismissed', updated_at = ? \
                 WHERE action_id = ? AND state IN ('pending', 'approved', 'failed', 'unknown')",
                params![now, id.clone()],
            ));
            out.dismissed.push(id.clone());
        }
        // All or none: a retry finds them as the owner saw them.
        self.db
            .write(async move |tx| {
                for (sql, args) in &writes {
                    tx.execute(*sql, args.clone()).await?;
                }
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)?;
        Ok(out)
    }

    /// Moves actions from the state and revision they have here to `to`, with
    /// `error` and what a tool answered, and records `event`, all in one write
    /// (leader only). What changed meanwhile stays as it is; when all of them
    /// did, the event isn't recorded either.
    pub async fn move_subscription_actions(
        &self,
        actions: &[SubscriptionActionRow],
        to: &str,
        error: &str,
        result: &Value,
        event: Option<&SubscriptionEventRow>,
        now: i64,
    ) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let mut writes = Vec::new();
        for from in actions {
            let still = self
                .actions_where(
                    "action_id = ? AND state = ? AND revision = ? AND claimed_by = ?",
                    params![
                        from.id.clone(),
                        from.state.clone(),
                        from.revision.clone(),
                        from.claimed_by.clone()
                    ],
                )
                .await?;
            if still.is_empty() {
                continue;
            }
            // No approval outlives what ends it or asks again.
            let approved_by = match to {
                ACTION_PENDING | ACTION_EXPIRED | ACTION_WITHDRAWN => "",
                _ => from.approved_by.as_str(),
            };
            writes.push(params![
                to,
                error,
                result.to_string(),
                approved_by,
                now,
                from.id.clone(),
                from.state.clone(),
                from.revision.clone(),
                from.claimed_by.clone()
            ]);
        }
        if writes.is_empty() {
            return Ok(());
        }
        let event = event.cloned();
        self.db
            .write(async move |tx| {
                for args in &writes {
                    tx.execute(
                        "UPDATE subscription_actions SET state = ?, error = ?, result_json = ?, approved_by = ?, \
                         updated_at = ? WHERE action_id = ? AND state = ? AND revision = ? AND claimed_by = ?",
                        args.clone(),
                    )
                    .await?;
                }
                if let Some(event) = &event {
                    let id = tx.next_id("subscription_events").await?;
                    let (sql, mut args) = insert_event(event);
                    args.insert(0, id.into());
                    tx.execute(sql, args).await?;
                }
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)
    }

    /// Takes an approved action to apply it (leader only), and returns it as
    /// taken: None when it is no longer approved as `action` has it. Tried
    /// again with the same `now`, it finds its own claim.
    pub async fn claim_subscription_action(
        &self,
        action: &SubscriptionActionRow,
        worker: &str,
        now: i64,
    ) -> Result<Option<SubscriptionActionRow>, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        self.exec_one(
            "UPDATE subscription_actions SET state = 'applying', claimed_by = ?, updated_at = ? \
             WHERE action_id = ? AND state = 'approved' AND revision = ?",
            params![worker, now, action.id.clone(), action.revision.clone()],
        )
        .await?;
        let rows = self
            .actions_where("action_id = ?", params![action.id.clone()])
            .await?;
        Ok(rows.into_iter().next().filter(|a| {
            a.state == ACTION_APPLYING
                && a.claimed_by == worker
                && a.updated_at == now
                && a.revision == action.revision
        }))
    }

    /// Forgets the actions of deleted subscriptions and those long over
    /// (leader only). Writes nothing when there is nothing to forget.
    pub async fn prune_subscription_actions(
        &self,
        subs: &[SubscriptionRow],
        now: i64,
    ) -> Result<(), PrismError> {
        let deleted: BTreeSet<&str> = subs
            .iter()
            .filter(|s| s.deleted)
            .map(|s| s.id.as_str())
            .collect();
        let before = now - ACTION_KEEP_SECS;
        let old: Vec<String> = self
            .actions_where("1 = 1", params![])
            .await?
            .into_iter()
            .filter(|a| {
                deleted.contains(a.subscription_id.as_str())
                    || (!a.open() && a.updated_at.max(a.seen_at) < before)
            })
            .map(|a| a.id)
            .collect();
        let options: Vec<String> = self
            .subscription_options()
            .await?
            .into_keys()
            .filter(|id| deleted.contains(id.as_str()))
            .collect();
        if old.is_empty() && options.is_empty() {
            return Ok(());
        }
        let _guard = self.alerts_lock.lock().await;
        self.db
            .write(async move |tx| {
                for id in &old {
                    tx.execute(
                        "DELETE FROM subscription_actions WHERE action_id = ?",
                        params![id.clone()],
                    )
                    .await?;
                }
                for id in &options {
                    tx.execute(
                        "DELETE FROM subscription_options WHERE subscription_id = ?",
                        params![id.clone()],
                    )
                    .await?;
                }
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::subscriptions::SubscriptionStateRow;

    const NOW: i64 = 1_800_000_000;

    fn call(key: &str, text: &str) -> ProposedAction {
        ProposedAction {
            key: key.into(),
            kind: ACTION_TOOL.into(),
            title: format!("Send {text}"),
            tool: "chat__send".into(),
            arguments: json!({"room": "team", "text": text}),
            ..Default::default()
        }
        .check()
        .unwrap()
    }

    fn after(writes: &[ActionWrite]) -> BTreeMap<String, SubscriptionActionRow> {
        writes
            .iter()
            .map(|w| (w.row().action.key.clone(), w.row().clone()))
            .collect()
    }

    fn scope(kind: &str, tool: &str, arguments: Value) -> Access {
        serde_json::from_value(json!({"kind": kind, "tool": tool, "arguments": arguments})).unwrap()
    }

    #[test]
    fn the_same_key_is_proposed_once_and_follows_its_content() {
        let first = plan_actions(
            "s",
            &BTreeMap::new(),
            &[call("a", "hi"), call("a", "again")],
            &[],
            NOW,
        );
        assert_eq!(first.len(), 1, "a key named twice in a run counts once");
        assert!(first[0].asks());
        let have = after(&first);
        assert!(plan_actions("s", &have, &[call("a", "hi")], &[], NOW + 60).is_empty());

        // New content while it waits: the owner is asked about that one.
        let changed = plan_actions("s", &have, &[call("a", "hello")], &[], NOW + 60);
        assert!(changed[0].asks());
        assert_ne!(changed[0].row().revision, have["a"].revision);

        // A new wording of the same call keeps the approval; a new call doesn't.
        let mut approved = have.clone();
        let row = approved.get_mut("a").unwrap();
        (row.state, row.approved_by) = (ACTION_APPROVED.into(), "phone".into());
        let mut reworded = call("a", "hi");
        reworded.detail = "In 3 days".into();
        let kept = plan_actions("s", &approved, &[reworded], &[], NOW + 60);
        assert_eq!(kept[0].row().state, ACTION_APPROVED);
        assert_eq!(kept[0].row().approved_by, "phone");
        let again = plan_actions("s", &approved, &[call("a", "hello")], &[], NOW + 60);
        assert!(again[0].asks());
        assert_eq!(again[0].row().approved_by, "");
    }

    #[test]
    fn what_is_over_stays_over_and_what_is_gone_is_withdrawn() {
        let have = after(&plan_actions(
            "s",
            &BTreeMap::new(),
            &[call("a", "hi")],
            &[],
            NOW,
        ));
        for over in [
            ACTION_APPLIED,
            ACTION_DISMISSED,
            ACTION_FAILED,
            ACTION_UNKNOWN,
        ] {
            let mut done = have.clone();
            done.get_mut("a").unwrap().state = over.into();
            assert!(
                plan_actions("s", &done, &[call("a", "changed")], &[], NOW + 60).is_empty(),
                "{over}"
            );
            // Still proposed a day later: only the key is kept longer.
            let seen = plan_actions(
                "s",
                &done,
                &[call("a", "changed")],
                &[],
                NOW + SEEN_EVERY_SECS,
            );
            assert_eq!(seen[0].row().state, over);
            assert_eq!(seen[0].row().updated_at, NOW);
            assert!(!seen[0].asks());
            assert!(plan_actions("s", &done, &[], &[], NOW + 60).is_empty());
        }
        let gone = plan_actions("s", &have, &[], &[], NOW + 60);
        assert_eq!(gone[0].row().state, ACTION_WITHDRAWN);
        assert!(!gone[0].asks());
        // Proposed again after all: asked again.
        assert!(plan_actions("s", &after(&gone), &[call("a", "hi")], &[], NOW + 120)[0].asks());
    }

    #[test]
    fn a_keyed_notification_is_sent_once() {
        let (send, write) = notify_once("s", &BTreeMap::new(), "late:7", "Hand it in", NOW);
        assert!(send);
        let have = after(&[write.unwrap()]);
        assert_eq!(
            notify_once("s", &have, "late:7", "Hand it in", NOW + 60),
            (false, None)
        );
        let (send, seen) = notify_once("s", &have, "late:7", "Hand it in", NOW + SEEN_EVERY_SECS);
        assert!(!send && seen.is_some());
        // It is no proposal: a run that proposes nothing leaves it.
        assert!(plan_actions("s", &have, &[], &[], NOW + 60).is_empty());
    }

    #[test]
    fn an_expired_proposal_is_not_made() {
        let mut late = call("a", "hi");
        late.expires_at = NOW;
        assert!(plan_actions("s", &BTreeMap::new(), &[late], &[], NOW).is_empty());
    }

    #[test]
    fn an_opt_in_covers_only_its_scope() {
        let team = [scope("apply", "chat__send", json!({"room": "team"}))];
        let go = |a: ProposedAction, allowed: &[Access]| {
            plan_actions("s", &BTreeMap::new(), &[a], allowed, NOW)[0]
                .row()
                .clone()
        };
        let sent = go(call("a", "hi"), &team);
        assert_eq!(
            (sent.state.as_str(), sent.automatic()),
            (ACTION_APPROVED, true)
        );
        let mut elsewhere = call("a", "hi");
        elsewhere.arguments["room"] = json!("boss");
        assert_eq!(go(elsewhere, &team).state, ACTION_PENDING);
        let mut other = call("a", "hi");
        other.tool = "mail__send".into();
        assert_eq!(go(other, &team).state, ACTION_PENDING);
        // Reading with a tool doesn't let it write, and ringing is its own.
        assert_eq!(
            go(call("a", "hi"), &[scope("read", "chat__send", json!({}))]).state,
            ACTION_PENDING
        );
        assert_eq!(
            go(call("a", "hi"), &[scope("ring", "", json!({}))]).state,
            ACTION_PENDING
        );

        // Taken back before it was done: the owner is asked.
        let have = BTreeMap::from([("a".to_string(), sent)]);
        assert!(plan_actions("s", &have, &[call("a", "hi")], &team, NOW + 60).is_empty());
        assert!(plan_actions("s", &have, &[call("a", "hi")], &[], NOW + 60)[0].asks());
        // Given while it waits: it goes ahead with the next run.
        let waiting = after(&plan_actions(
            "s",
            &BTreeMap::new(),
            &[call("a", "hi")],
            &[],
            NOW,
        ));
        assert!(
            plan_actions("s", &waiting, &[call("a", "hi")], &team, NOW + 60)[0]
                .row()
                .automatic()
        );
    }

    #[test]
    fn proposals_and_access_are_checked() {
        let bad = |a: ProposedAction| a.check().unwrap_err();
        assert!(
            bad(ProposedAction {
                key: "".into(),
                ..call("a", "x")
            })
            .contains("key")
        );
        assert!(
            bad(ProposedAction {
                tool: "".into(),
                ..call("a", "x")
            })
            .contains("tool")
        );
        assert!(
            bad(ProposedAction {
                arguments: json!([1]),
                ..call("a", "x")
            })
            .contains("object")
        );
        let ring = ProposedAction {
            kind: ACTION_RING.into(),
            tool: "".into(),
            ..call("a", "x")
        };
        assert!(bad(ring.clone()).contains("when"));
        let ring = ProposedAction { at: NOW, ..ring }.check().unwrap();
        assert_eq!(ring.expires_at, NOW + RING_LATE_SECS);
        assert!(check_options(&json!([]), &[]).is_err());
        assert!(check_options(&json!({}), &[scope("read", "", json!({}))]).is_err());
        assert!(check_options(&json!({}), &[scope("write", "x", json!({}))]).is_err());
        assert!(serde_json::from_value::<Access>(json!({"kind": "ring", "always": true})).is_err());
    }

    #[test]
    fn an_opt_in_ends_when_what_it_was_for_changes() {
        let mut o = SubscriptionOptions {
            access: vec![scope("ring", "", json!({}))],
            ..Default::default()
        };
        o.allowed = vec![o.access[0].id()];
        assert!(
            o.allowed_access("script").is_empty(),
            "allowed for nothing in particular"
        );
        o.allowed_for = o.digest("script");
        assert_eq!(o.allowed_access("script").len(), 1);
        assert!(o.allowed_access("another script").is_empty());
        let mut changed = o.clone();
        changed.config = json!({"to": "someone else"});
        assert!(changed.allowed_access("script").is_empty());
        // The order of a JSON object's keys is no change.
        assert_eq!(
            canonical(&json!({"b": [1, {"d": 1, "c": 2}], "a": "x"})),
            r#"{"a":"x","b":[1,{"c":2,"d":1}]}"#
        );
    }

    #[tokio::test]
    async fn decisions_name_what_the_owner_saw() {
        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        let state = SubscriptionStateRow {
            subscription_id: "s".into(),
            ..Default::default()
        };
        let writes = plan_actions(
            "s",
            &BTreeMap::new(),
            &[call("a", "hi"), call("b", "ho")],
            &[],
            NOW,
        );
        client
            .record_subscription_outcome(&state, &[], &writes)
            .await
            .unwrap();
        let have = client.actions_of_subscription("s").await.unwrap();
        assert_eq!(have, after(&writes));

        // It changed after the owner opened it: the old approval is refused.
        let changed = plan_actions(
            "s",
            &have,
            &[call("a", "hello"), call("b", "ho")],
            &[],
            NOW + 1,
        );
        client
            .record_subscription_outcome(&state, &[], &changed)
            .await
            .unwrap();
        let old = (have["a"].id.clone(), have["a"].revision.clone());
        let b = have["b"].id.clone();
        let d = client
            .decide_subscription_actions(&[old.clone()], &[b.clone()], "phone", NOW + 2)
            .await
            .unwrap();
        assert_eq!(
            d,
            Decision {
                approved: vec![],
                dismissed: vec![b],
                changed: vec![old.0.clone()]
            }
        );
        let now = client.actions_of_subscription("s").await.unwrap();
        assert_eq!(
            (now["a"].state.as_str(), now["b"].state.as_str()),
            (ACTION_PENDING, ACTION_DISMISSED)
        );

        // A run that crossed the approval doesn't undo it.
        let seen = (now["a"].id.clone(), now["a"].revision.clone());
        let stale = plan_actions("s", &now, &[], &[], NOW + 3);
        client
            .decide_subscription_actions(&[seen], &[], "phone", NOW + 3)
            .await
            .unwrap();
        client
            .record_subscription_outcome(&state, &[], &stale)
            .await
            .unwrap();
        let a = client
            .actions_of_subscription("s")
            .await
            .unwrap()
            .remove("a")
            .unwrap();
        assert_eq!(
            (a.state.as_str(), a.approved_by.as_str()),
            (ACTION_APPROVED, "phone")
        );

        // One claim, which a retry finds again, and one outcome.
        let claim = |worker: &'static str, now| client.claim_subscription_action(&a, worker, now);
        let mine = claim("w0", NOW + 4).await.unwrap().unwrap();
        assert_eq!(claim("w0", NOW + 4).await.unwrap(), Some(mine.clone()));
        assert_eq!(claim("w0", NOW + 5).await.unwrap(), None);
        assert_eq!(claim("w1", NOW + 4).await.unwrap(), None);
        let event = SubscriptionEventRow {
            id: "failed".into(),
            subscription_id: "s".into(),
            at: NOW + 5,
            ..Default::default()
        };
        let other = SubscriptionActionRow {
            claimed_by: "w1".into(),
            ..mine.clone()
        };
        client
            .move_subscription_actions(
                &[other],
                ACTION_FAILED,
                "not mine",
                &Value::Null,
                Some(&event),
                NOW + 5,
            )
            .await
            .unwrap();
        assert!(client.subscription_events(0, 10).await.unwrap().is_empty());
        client
            .move_subscription_actions(
                &[mine],
                ACTION_APPLIED,
                "",
                &json!({"id": 7}),
                None,
                NOW + 5,
            )
            .await
            .unwrap();
        let a = client
            .actions_of_subscription("s")
            .await
            .unwrap()
            .remove("a")
            .unwrap();
        assert_eq!(
            (a.state.as_str(), a.result),
            (ACTION_APPLIED, json!({"id": 7}))
        );
    }
}
