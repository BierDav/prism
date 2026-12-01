//! A device's own route to T3, for when it cannot reach the workers.
//!
//! Every Prism device (the phone and the Macs) has its own T3 sessions on
//! each fleet T3 host: a client session, for approvals, and a full-access MCP
//! session, for launches, follow-ups, stops and answers. Each host mints them
//! itself (`prism register-t3-devices`, from fleet's hourly timer) and hands
//! them to the workers (`PUT /v1/t3/device-session`), which keep them in the
//! replicated `settings` table as `t3.device.<device>.<machine>.<kind>`. So
//! every device finds its own sessions in its replica, and nobody pairs by
//! hand. The leader also publishes the part of its config that decides
//! targets and prompts (`t3.config`, [`device_config`]).
//!
//! The workers stay the way requests normally run. When a device can't reach
//! them, it claims its own request row as `device:<name>`
//! (`rocky_prism::DEVICE_CLAIM_PREFIX`), which no worker reclaims, and runs
//! it with the code the leader runs, its own sessions standing in for the
//! workers'. The finished row syncs to the workers once they are back.
//!
//! A request for a machine running `prism host` is written claimed as
//! `host:<machine>` (`rocky_prism::hosts`). The device takes such a claim
//! over only for a machine it has an MCP session with ([`Direct::take_over`]).
//!
//! - one the host hasn't acknowledged: when the host doesn't acknowledge it
//!   within [`rocky_prism::HOST_ACK_GRACE_SECS`] (the device waits that long
//!   first, inside the request: the phone's call may block up to a minute
//!   during an outage, which is accepted for now), or at once when the host
//!   doesn't answer the device's probe of its `/health`, whatever the probe
//!   found: nobody has picked the request up, so it needs no proof the host
//!   is down;
//! - one the host acknowledged: only when the host is down to the device
//!   ([`Holder::Down`]: both its probes reached the host and failed, and
//!   Rocky heard nothing from the host's node for
//!   [`rocky_prism::HOST_STALE_SECS`]), never on probes that said nothing (no
//!   name, no route). The host may be launching it right now, and a launch
//!   can wait on T3 for minutes.
//!
//! It launches into that host's T3 with the same request-keyed
//! `clientRequestId` the host would. T3 scopes that key to the MCP session,
//! and the device's session is not the host's, so the claim rules (the
//! acknowledgement and the grace) are what keep the two apart.

use crate::agents::{process_agent_message, process_agent_request};
use crate::approvals::process_approval_answer;
use crate::config::Config;
use crate::leader::{CLAIM_TIMEOUT_SECS, Clock, run_alert_action};
use crate::magic::AUTO_CHOICE;
use crate::push::Pusher;
use crate::questions::process_question_answer;
use crate::t3::{Secrets, T3Hub};
use rocky_prism::{
    DEVICE_CLAIM_PREFIX, HOST_ACK_GRACE_SECS, HOST_CLAIM_PREFIX, PrismClient, PrismError,
    RequestTable, T3ClientSessionRow,
};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::sync::Arc;

/// The `settings` key of the config the devices run requests with.
pub const CONFIG_SETTING: &str = "t3.config";
const SESSION_PREFIX: &str = "t3.device.";
/// A T3 client API session: reads threads and answers approvals.
pub const KIND_CLIENT: &str = "client";
/// A T3 MCP session with full access: what the workers launch with.
pub const KIND_MCP: &str = "mcp";
pub const KINDS: [&str; 2] = [KIND_CLIENT, KIND_MCP];

/// One of a device's T3 sessions, as `settings` keeps it.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeviceSession {
    /// Where the device reaches this T3, e.g. `http://david-mb.netbird.cloud:3773`.
    pub origin: String,
    pub token: String,
    #[serde(default)]
    pub environment_id: String,
    pub expires_at: i64,
}

/// The `settings` key of `device`'s `kind` session with `machine`'s T3.
pub fn session_key(device: &str, machine: &str, kind: &str) -> String {
    format!("{SESSION_PREFIX}{device}.{machine}.{kind}")
}

/// `(device, machine, kind)` of a session key. Device and machine names are
/// DNS labels, so they hold no dots.
pub fn parse_session_key(key: &str) -> Option<(&str, &str, &str)> {
    let mut parts = key.strip_prefix(SESSION_PREFIX)?.split('.');
    let (device, machine, kind) = (parts.next()?, parts.next()?, parts.next()?);
    (parts.next().is_none() && KINDS.contains(&kind) && !device.is_empty() && !machine.is_empty())
        .then_some((device, machine, kind))
}

/// The leader's config as the devices run requests with it: the machines,
/// the cluster's workspace, the instructions and the devices' public keys,
/// without the workers' T3 URLs, credentials and server-only settings.
pub fn device_config(cfg: &Config) -> String {
    let mut c = cfg.clone();
    c.t3_url.clear();
    for m in c.machines.values_mut() {
        m.t3_url.clear();
        m.t3_token.clear();
    }
    c.alertmanager_url.clear();
    c.metrics_url.clear();
    c.metrics_user.clear();
    c.text_generation = Default::default();
    c.android_publishers.clear();
    c.host_scans_by.clear();
    serde_json::to_string(&c).unwrap_or_default()
}

/// [`device_config`] as the leader `worker` on Rocky node `node` publishes
/// it: it hands each host its own T3's scans ([`Config::host_scans_by`]).
pub fn leader_config(cfg: &Config, worker: &str, node: &str) -> String {
    let mut c = cfg.clone();
    c.host_scans_by = scans_handed_by(worker, node);
    let mut out: Config = serde_json::from_str(&device_config(&c)).unwrap_or_default();
    out.host_scans_by = c.host_scans_by;
    serde_json::to_string(&out).unwrap_or_default()
}

/// The identity a leader hands the hosts their scans under.
pub fn scans_handed_by(worker: &str, node: &str) -> String {
    format!("{worker}@{}", node.to_ascii_lowercase())
}

/// `device`'s unexpired sessions, by machine and kind.
pub async fn device_sessions(
    client: &PrismClient,
    device: &str,
    now: i64,
) -> Result<BTreeMap<(String, String), DeviceSession>, PrismError> {
    let mut out = BTreeMap::new();
    for row in client.list_settings().await? {
        let Some((d, machine, kind)) = parse_session_key(&row.key) else {
            continue;
        };
        if d != device {
            continue;
        }
        let Ok(session) = serde_json::from_str::<DeviceSession>(&row.value) else {
            continue;
        };
        if session.expires_at > now && !session.token.is_empty() {
            out.insert((machine.to_string(), kind.to_string()), session);
        }
    }
    Ok(out)
}

/// Runs this device's own requests in T3 with its own sessions.
pub struct Direct {
    client: Arc<PrismClient>,
    claimer: String,
    cfg: Arc<Config>,
    hub: T3Hub,
    pusher: Pusher,
    secrets: Secrets,
    approvals: Vec<T3ClientSessionRow>,
    clock: Clock,
    /// How long it waits for a host to acknowledge a request it holds.
    host_grace: std::time::Duration,
    /// Probes the hosts' `/health` when it must know whether one is up.
    http: reqwest::Client,
}

fn storage(err: PrismError) -> String {
    format!("The replica failed: {err}")
}

/// What a device found about the `prism host` holding a request.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Holder {
    /// It answers: lately to this device's probes, or now.
    Alive,
    /// It doesn't answer, and nothing shows it is down: a probe said nothing
    /// (no name, no route from here), Rocky saw recent activity from its
    /// node, or there is no registered host running requests to probe.
    Silent,
    /// Both probes failed and Rocky saw no activity from its node for
    /// [`rocky_prism::HOST_STALE_SECS`].
    Down,
}

impl Direct {
    /// The device's route from its replica: the published config and its
    /// sessions. Fails with the owner's text when it has neither yet.
    pub async fn open(
        client: Arc<PrismClient>,
        device: &str,
        clock: Clock,
    ) -> Result<Self, String> {
        let now = clock();
        let raw = client
            .get_setting(CONFIG_SETTING)
            .await
            .map_err(storage)?
            .ok_or("Prism's T3 settings have not reached this device yet.")?;
        let mut cfg = Config::parse(&raw)?;
        let sessions = device_sessions(&client, device, now)
            .await
            .map_err(storage)?;
        if sessions.is_empty() {
            return Err(format!(
                "{device} has no T3 sessions yet. Each T3 host registers them within an hour."
            ));
        }
        // The device's own MCP sessions stand in for the workers' T3 URLs
        // and credentials: T3Hub reads a machine's token through `secrets`.
        let mut tokens = BTreeMap::new();
        cfg.t3_url.clear();
        for (name, m) in cfg.machines.iter_mut() {
            m.t3_url.clear();
            m.t3_token.clear();
            if let Some(s) = sessions.get(&(name.clone(), KIND_MCP.to_string())) {
                let secret = format!("PRISM_DEVICE_MCP:{name}");
                m.t3_url = s.origin.trim_end_matches('/').to_string();
                m.t3_token = secret.clone();
                tokens.insert(secret, s.token.clone());
            }
        }
        let approvals = sessions
            .iter()
            .filter(|((_, kind), _)| kind == KIND_CLIENT)
            .map(|((machine, _), s)| T3ClientSessionRow {
                machine: machine.clone(),
                origin: s.origin.trim_end_matches('/').to_string(),
                token: s.token.clone(),
                environment_id: s.environment_id.clone(),
                expires_at: s.expires_at,
            })
            .collect();
        let tokens = Arc::new(tokens);
        // No push token: a device records its pushes unposted. It acted
        // itself, and the others see the result once they sync.
        let secrets: Secrets = Arc::new(move |name: &str| tokens.get(name).cloned());
        let cfg = Arc::new(cfg);
        Ok(Self {
            hub: T3Hub::new(Arc::clone(&cfg), Arc::clone(&secrets)),
            pusher: Pusher::new(&cfg.push.url, &cfg.push.topic, Arc::clone(&secrets)),
            claimer: format!("{DEVICE_CLAIM_PREFIX}{device}"),
            client,
            cfg,
            secrets,
            approvals,
            clock,
            host_grace: std::time::Duration::from_secs(HOST_ACK_GRACE_SECS as u64),
            http: crate::host::probe_client().map_err(|err| format!("HTTP client: {err}"))?,
        })
    }

    /// Waits `grace` (instead of [`HOST_ACK_GRACE_SECS`]) for a host to
    /// acknowledge a request before taking it over: for tests.
    pub fn with_host_grace(mut self, grace: std::time::Duration) -> Self {
        self.host_grace = grace;
        self
    }

    /// What this device finds about `machine`'s host ([`Holder`]). A recent
    /// answer to this device's own probe counts; otherwise it probes now
    /// (twice at most, each kept in memory) and, when both failed, asks
    /// Rocky whether it heard from the host's node lately. Nothing is
    /// written.
    async fn holder(&self, machine: &str) -> Result<Holder, String> {
        use rocky_prism::Probe;
        let now = (self.clock)();
        let Some(host) = self
            .client
            .hosts()
            .await
            .map_err(storage)?
            .into_iter()
            .find(|h| h.machine == machine)
        else {
            return Ok(Holder::Silent);
        };
        if !host.runs_requests {
            return Ok(Holder::Silent);
        }
        if self.client.host_live(&host, now) {
            return Ok(Holder::Alive);
        }
        let mut failed = true;
        for _ in 0..2 {
            let probe = crate::host::probe_judged(
                &self.client,
                &self.http,
                &host,
                crate::host::NetbirdRoute::Interface,
                now,
            )
            .await;
            if probe == Probe::Answered {
                return Ok(Holder::Alive);
            }
            failed &= probe == Probe::Failed;
        }
        if !failed {
            return Ok(Holder::Silent);
        }
        // Rocky heard from it lately: alive, whatever its /health says. A
        // view this replica can't read proves nothing either way.
        let now = (self.clock)();
        let heard = self.client.rocky_view(now).await.map_or(true, |view| {
            view.seen_since(&host.node, now - rocky_prism::HOST_STALE_SECS)
        });
        Ok(if heard { Holder::Silent } else { Holder::Down })
    }

    /// Probes the host a request for `target` would go to, so it is written
    /// pre-claimed for it when it is up: for a device about to write one.
    pub async fn probe_target(&self, target: &str) {
        crate::host::probe_target(&self.client, &self.http, target, (self.clock)()).await;
    }

    /// Whether `holder` acknowledged the request (or no longer holds it).
    async fn acknowledged(
        &self,
        table: RequestTable,
        holder: &str,
        request_id: &str,
    ) -> Result<bool, String> {
        Ok(self
            .client
            .held_requests(table, holder)
            .await
            .map_err(storage)?
            .iter()
            .find(|h| h.request_id == request_id)
            .is_none_or(|h| h.acknowledged()))
    }

    /// Takes over a request `host:<machine>` holds, when this device may:
    /// it has a session with that machine (an MCP session, or for an
    /// approval answer a client session), and either the host is down or
    /// the request is still unacknowledged. An answering host gets the
    /// grace period to acknowledge. True when this device now holds it.
    async fn take_over(
        &self,
        table: RequestTable,
        request_id: &str,
        holder: &str,
        requested_at: i64,
    ) -> Result<bool, String> {
        let Some(machine) = holder.strip_prefix(HOST_CLAIM_PREFIX) else {
            return Ok(false);
        };
        let reachable = if table == RequestTable::ApprovalAnswers {
            self.approvals.iter().any(|s| s.machine == machine)
        } else {
            self.machines().iter().any(|m| m == machine)
        };
        if !reachable {
            return Err(format!(
                "this device has no T3 session with {machine}, so the request waits for its prism host."
            ));
        }
        let found = self.holder(machine).await?;
        if found == Holder::Alive {
            // The host may pick it up yet: give it the grace from when the
            // request was written, watching for its acknowledgement. Once
            // it acknowledged, it is in the host's hands.
            let waited = ((self.clock)() - requested_at).max(0) as u64;
            let left = self
                .host_grace
                .saturating_sub(std::time::Duration::from_secs(waited));
            let deadline = tokio::time::Instant::now() + left;
            loop {
                if self.acknowledged(table, holder, request_id).await? {
                    return Ok(false);
                }
                if tokio::time::Instant::now() >= deadline {
                    break;
                }
                tokio::time::sleep(std::time::Duration::from_millis(500).min(left)).await;
            }
        } else if found == Holder::Silent && self.acknowledged(table, holder, request_id).await? {
            return Ok(false);
        }
        let now = (self.clock)();
        // The grace has passed (waited out above), or the host doesn't
        // answer: every unacknowledged request written before now
        // qualifies; an acknowledged one only when the host is down (the
        // replica re-checks the acknowledgement as it writes).
        let before = now.max(requested_at + 1);
        self.client
            .take_over_host_claim(
                table,
                request_id,
                &self.claimer,
                now,
                before,
                (found == Holder::Down).then_some(holder),
            )
            .await
            .map_err(storage)
    }

    /// The machines this device can launch on directly.
    pub fn machines(&self) -> Vec<String> {
        self.cfg
            .machines
            .iter()
            .filter(|(_, m)| !m.t3_url.is_empty())
            .map(|(n, _)| n.clone())
            .collect()
    }

    fn stale_before(&self, now: i64) -> i64 {
        now - CLAIM_TIMEOUT_SECS
    }

    /// Runs an alert action (fix). False when it is not
    /// this device's to run: done, or held by a worker.
    pub async fn alert_action(&self, request_id: &str) -> Result<bool, String> {
        let now = (self.clock)();
        let Some(req) = self
            .client
            .alert_action(request_id)
            .await
            .map_err(storage)?
        else {
            return Ok(false);
        };
        if req.done_at.is_some() {
            return Ok(false);
        }
        let holder = req.claimed_by.clone().unwrap_or_default();
        let claimed = if holder.starts_with(HOST_CLAIM_PREFIX) {
            self.take_over(
                RequestTable::AlertActions,
                request_id,
                &holder,
                req.requested_at,
            )
            .await?
        } else {
            self.client
                .claim_alert_action(request_id, &self.claimer, now, self.stale_before(now))
                .await
                .map_err(storage)?
        };
        if !claimed {
            return Ok(false);
        }
        let outcome = match run_alert_action(
            &self.client,
            &self.hub,
            &self.pusher,
            &self.clock,
            &self.claimer,
            &req,
        )
        .await
        {
            Ok(outcome) => outcome,
            // Its launch waits (for the owner, or for T3): it stays pending.
            Err(why) => {
                eprintln!("prism: fix {request_id} waits: {why}");
                return Ok(false);
            }
        };
        self.client
            .finish_alert_action(request_id, &self.claimer, (self.clock)(), outcome)
            .await
            .map_err(storage)?;
        Ok(true)
    }

    /// Launches an agent request, or takes it over from a `prism host` that
    /// doesn't run it ([`Direct::take_over`]).
    pub async fn agent_request(&self, request_id: &str) -> Result<bool, String> {
        let Some(req) = self
            .client
            .unfinished_agent_request(request_id)
            .await
            .map_err(storage)?
        else {
            return Ok(false);
        };
        let holder = req.claimed_by.clone().unwrap_or_default();
        let held_by_host = holder.starts_with(HOST_CLAIM_PREFIX);
        if !held_by_host
            && !self
                .client
                .claimable_agent_requests(i64::MAX)
                .await
                .map_err(storage)?
                .iter()
                .any(|r| r.request_id == request_id)
        {
            return Ok(false);
        }
        // Picking the project asks the workers' text generation, which the
        // published config leaves out. Claimed here, the request would end
        // in that error, or, if the device never finished it, stay its own
        // and never run, since no worker takes a device's claim. So it waits
        // for the workers.
        let tg = &self.cfg.text_generation;
        if req.project_id == AUTO_CHOICE && (tg.url.is_empty() || tg.model.is_empty()) {
            return Err(
                "picking the project needs the workers, so the request waits for them.".into(),
            );
        }
        let claimed = if held_by_host {
            self.take_over(
                RequestTable::AgentRequests,
                request_id,
                &holder,
                req.requested_at,
            )
            .await?
        } else {
            let now = (self.clock)();
            self.client
                .claim_agent_request(request_id, &self.claimer, now, self.stale_before(now))
                .await
                .map_err(storage)?
        };
        if !claimed {
            return Ok(false);
        }
        match process_agent_request(
            &self.client,
            &self.cfg,
            &self.hub,
            &self.pusher,
            &self.secrets,
            &self.claimer,
            (self.clock)(),
            &req,
        )
        .await?
        {
            crate::launches::Ran::Done => Ok(true),
            crate::launches::Ran::Waiting(why) => {
                eprintln!("prism: agent request {request_id} waits: {why}");
                Ok(false)
            }
        }
    }

    /// Sends a follow-up, or stops an agent; takes it over from a `prism
    /// host` that doesn't ([`Direct::take_over`]).
    pub async fn agent_message(&self, request_id: &str) -> Result<bool, String> {
        let Some(req) = self
            .client
            .unfinished_agent_message(request_id)
            .await
            .map_err(storage)?
        else {
            return Ok(false);
        };
        let holder = req.claimed_by.clone().unwrap_or_default();
        let claimed = if holder.starts_with(HOST_CLAIM_PREFIX) {
            self.take_over(
                RequestTable::AgentMessages,
                request_id,
                &holder,
                req.requested_at,
            )
            .await?
        } else {
            let now = (self.clock)();
            self.client
                .claimable_agent_messages(i64::MAX)
                .await
                .map_err(storage)?
                .iter()
                .any(|r| r.request_id == request_id)
                && self
                    .client
                    .claim_agent_message(request_id, &self.claimer, now, self.stale_before(now))
                    .await
                    .map_err(storage)?
        };
        if !claimed {
            return Ok(false);
        }
        process_agent_message(&self.client, &self.hub, &self.claimer, (self.clock)(), &req).await?;
        Ok(true)
    }

    /// Who holds request `request_id` of `table`, when a `prism host` does.
    async fn host_holder(
        &self,
        table: RequestTable,
        request_id: &str,
    ) -> Result<Option<String>, String> {
        Ok(self
            .client
            .request_outcome(table, request_id)
            .await
            .map_err(storage)?
            .filter(|o| o.done_at.is_none())
            .and_then(|o| o.claimed_by)
            .filter(|by| by.starts_with(HOST_CLAIM_PREFIX)))
    }

    /// Answers an agent's question, or takes the answer over from a `prism
    /// host` that doesn't ([`Direct::take_over`]).
    pub async fn question_answer(&self, request_id: &str) -> Result<bool, String> {
        let now = (self.clock)();
        let holder = self
            .host_holder(RequestTable::QuestionAnswers, request_id)
            .await?;
        let Some(req) = self
            .client
            .claimable_question_answers_for(i64::MAX, holder.as_deref().unwrap_or(&self.claimer))
            .await
            .map_err(storage)?
            .into_iter()
            .find(|r| r.request_id == request_id)
        else {
            return Ok(false);
        };
        let claimed = match &holder {
            Some(holder) => {
                self.take_over(
                    RequestTable::QuestionAnswers,
                    request_id,
                    holder,
                    req.requested_at,
                )
                .await?
            }
            None => self
                .client
                .claim_question_answer(request_id, &self.claimer, now, self.stale_before(now))
                .await
                .map_err(storage)?,
        };
        if !claimed {
            return Ok(false);
        }
        let error = process_question_answer(&self.client, &self.hub, &self.pusher, &req, now)
            .await
            .err()
            .unwrap_or_default();
        self.client
            .finish_question_answer(request_id, &self.claimer, (self.clock)(), &error)
            .await
            .map_err(storage)?;
        Ok(true)
    }

    /// Answers an approval with this device's client session, or takes the
    /// answer over from a `prism host` that doesn't ([`Direct::take_over`]).
    pub async fn approval_answer(&self, request_id: &str) -> Result<bool, String> {
        let now = (self.clock)();
        let holder = self
            .host_holder(RequestTable::ApprovalAnswers, request_id)
            .await?;
        let Some(req) = self
            .client
            .claimable_approval_answers_for(i64::MAX, holder.as_deref().unwrap_or(&self.claimer))
            .await
            .map_err(storage)?
            .into_iter()
            .find(|r| r.request_id == request_id)
        else {
            return Ok(false);
        };
        let claimed = match &holder {
            Some(holder) => {
                self.take_over(
                    RequestTable::ApprovalAnswers,
                    request_id,
                    holder,
                    req.requested_at,
                )
                .await?
            }
            None => self
                .client
                .claim_approval_answer(request_id, &self.claimer, now, self.stale_before(now))
                .await
                .map_err(storage)?,
        };
        if !claimed {
            return Ok(false);
        }
        let error = process_approval_answer(
            &self.client,
            &self.cfg,
            &self.pusher,
            &req,
            &self.approvals,
            now,
        )
        .await
        .err()
        .unwrap_or_default();
        self.client
            .finish_approval_answer(request_id, &self.claimer, (self.clock)(), &error)
            .await
            .map_err(storage)?;
        Ok(true)
    }
}

// --- Registering the devices' sessions (the T3 hosts) -------------------

/// What `PUT /v1/t3/device-session` takes from a T3 host.
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeviceSessionPayload {
    #[serde(default)]
    pub device: String,
    #[serde(default)]
    pub kind: String,
    #[serde(default)]
    pub origin: String,
    #[serde(default)]
    pub token: String,
    #[serde(default)]
    pub expires_at: i64,
}

/// When each device's sessions with `machine` expire (0: none), so the
/// host mints only what is missing or due (`GET /v1/t3/device-sessions`).
pub async fn device_session_expiries(
    client: &PrismClient,
    cfg: &Config,
    machine: &str,
    now: i64,
) -> Result<serde_json::Value, PrismError> {
    let settings: BTreeMap<String, String> = client
        .list_settings()
        .await?
        .into_iter()
        .map(|r| (r.key, r.value))
        .collect();
    let mut out = Vec::new();
    for device in cfg.devices.keys() {
        for kind in KINDS {
            let expires = settings
                .get(&session_key(device, machine, kind))
                .and_then(|v| serde_json::from_str::<DeviceSession>(v).ok())
                .map(|s| s.expires_at)
                .filter(|at| *at > now)
                .unwrap_or(0);
            out.push(serde_json::json!({"device": device, "kind": kind, "expiresAt": expires}));
        }
    }
    Ok(serde_json::json!({"sessions": out}))
}

/// A session a T3 host minted for itself, checked against its T3.
pub(crate) struct VerifiedSession {
    /// The host's NetBird origin, as it sent it (without a trailing `/`).
    pub origin: String,
    /// Where the workers reach this T3: the configured `t3_url`, else `origin`.
    pub reach: String,
    pub environment_id: String,
    pub label: String,
}

/// Checks a session a T3 host minted with its own T3, for a device or for
/// the workers. The origin must be the host's NetBird name, which the
/// devices reach; T3 must answer as that machine and accept the token for
/// what its kind needs (`client`: orchestration read and operate; `mcp`: an
/// MCP call).
pub(crate) async fn verify_host_session(
    cfg: &Config,
    machine: &str,
    origin: &str,
    token: &str,
    kind: &str,
) -> Result<VerifiedSession, (axum::http::StatusCode, String)> {
    use axum::http::StatusCode;
    let bad = |m: &str| (StatusCode::BAD_REQUEST, m.to_string());
    let configured = match cfg.machines.get(machine) {
        Some(m) if m.has_t3() => m.clone(),
        _ => return Err(bad("This machine has no T3 in Prism's config.")),
    };
    let parsed = url::Url::parse(origin).map_err(|_| bad("The origin is not a URL."))?;
    let host_ok = parsed
        .host_str()
        .is_some_and(|h| h.eq_ignore_ascii_case(&format!("{machine}.{}", cfg.netbird_domain)));
    if !matches!(parsed.scheme(), "http" | "https") || parsed.path() != "/" || !host_ok {
        return Err(bad("The T3 origin must be this machine's NetBird name."));
    }
    let origin = parsed.as_str().trim_end_matches('/').to_string();
    // The workers check the session where they reach this T3.
    let reach = if configured.t3_url.is_empty() {
        origin.clone()
    } else {
        configured.t3_url.trim_end_matches('/').to_string()
    };
    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct EnvDesc {
        #[serde(default)]
        environment_id: String,
        #[serde(default)]
        label: String,
    }
    let unavailable = || {
        (
            StatusCode::SERVICE_UNAVAILABLE,
            "The machine's T3 did not answer.".to_string(),
        )
    };
    let rpc = crate::approvals::T3Rpc::new(&reach, token);
    let desc: EnvDesc = rpc
        .get("/.well-known/t3/environment")
        .await
        .map_err(|_| unavailable())?;
    if desc.environment_id.is_empty()
        || !desc
            .label
            .eq_ignore_ascii_case(configured.link_label(machine))
    {
        return Err(bad("The T3 environment does not match this machine."));
    }
    if kind == KIND_CLIENT {
        #[derive(Deserialize)]
        struct AuthSession {
            #[serde(default)]
            authenticated: bool,
            #[serde(default)]
            scopes: Vec<String>,
            #[serde(default)]
            permissions: Option<Vec<String>>,
        }
        let auth: AuthSession = rpc
            .get("/api/auth/session")
            .await
            .map_err(|_| bad("T3 refused this client session."))?;
        let perms = auth.permissions.unwrap_or(auth.scopes);
        if !auth.authenticated
            || !perms.iter().any(|s| s == "orchestration:read")
            || !perms.iter().any(|s| s == "orchestration:operate")
        {
            return Err(bad(
                "The client session needs orchestration read and operate permissions.",
            ));
        }
    } else {
        let token = token.to_string();
        let mcp =
            crate::t3::McpClient::new(format!("{reach}/mcp"), Box::new(move || token.clone()));
        if let Err(err) = mcp
            .call("t3_environment_links", serde_json::json!({}))
            .await
        {
            return Err(match err {
                crate::t3::T3Error::Status(401 | 403) | crate::t3::T3Error::Tool(_) => {
                    bad("T3 refused this MCP session.")
                }
                _ => unavailable(),
            });
        }
    }
    Ok(VerifiedSession {
        origin,
        reach,
        environment_id: desc.environment_id,
        label: desc.label,
    })
}

/// Checks a device session a T3 host minted for itself and stores it.
pub async fn register_device_session(
    client: &PrismClient,
    cfg: &Config,
    machine: &str,
    p: DeviceSessionPayload,
    now: i64,
) -> Result<(), (axum::http::StatusCode, String)> {
    use axum::http::StatusCode;
    let bad = |m: &str| (StatusCode::BAD_REQUEST, m.to_string());
    if !cfg.devices.contains_key(&p.device) {
        return Err(bad("Prism has no such device."));
    }
    if !KINDS.contains(&p.kind.as_str()) {
        return Err(bad("The kind is client or mcp."));
    }
    if p.token.is_empty() || p.expires_at <= now {
        return Err(bad("An unexpired session is required."));
    }
    let verified = verify_host_session(cfg, machine, &p.origin, &p.token, &p.kind).await?;
    let session = DeviceSession {
        origin: verified.origin,
        token: p.token,
        environment_id: verified.environment_id,
        expires_at: p.expires_at,
    };
    let value = serde_json::to_string(&session).unwrap_or_default();
    client
        .set_setting(&session_key(&p.device, machine, &p.kind), &value, now)
        .await
        .map_err(|e| (StatusCode::SERVICE_UNAVAILABLE, e.to_string()))
}
