//! The leader's once-only work: numbering new alert episodes, posting their
//! ntfy wake-ups, claiming and running the owner's requests, and reconciling
//! with Alertmanager. It runs only while this worker leads and stops as soon
//! as leadership ends.

use crate::config::Config;
use crate::health::Eligibility;
use crate::launches::Prior;
use crate::lease::{LeaseClient, LeaseConfig};
use crate::mesh::{Election, Health, Timing};
use crate::push::Pusher;
use crate::t3::{LaunchError, Secrets, T3Hub};
use chrono::Utc;
use rocky_prism::{
    ACTION_FIX, AlertActionOutcome, AlertActionView, Notification, PrismClient, PrismError,
    check_action, label_fingerprint, parse_time,
};
use serde::Deserialize;
use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::watch;

/// A request claimed this long ago and never finished is claimed again: a
/// T3 launch gives up after 150 seconds.
pub const CLAIM_TIMEOUT_SECS: i64 = 5 * 60;
/// How long finished requests and closed questions stay.
const PHASE3_KEEP_SECS: i64 = 7 * 24 * 60 * 60;
/// What an app from before the direct calls shows for its request.
const OLD_APP: &str =
    "This Prism app is too old to reach T3. Update it, then look in T3 before you send this again.";
const TICK: Duration = Duration::from_secs(2);
const RECONCILE_EVERY: Duration = Duration::from_secs(60);
const SCAN_EVERY: Duration = Duration::from_secs(30);
/// Settings of the integrations ADR 0004 removed: the QuickMe session and
/// its access token, the mail accounts' passwords and the Moodle tokens.
/// Nothing reads them any more, so the leader deletes them rather than keep
/// replicating secrets to every replica and device.
const RETIRED_SETTINGS: [&str; 4] = [
    "quickme.session",
    "quickme.access",
    "mail.accounts",
    "moodle.sites",
];

pub type Clock = Arc<dyn Fn() -> i64 + Send + Sync>;

/// The tables a new request from the owner arrives in: a change to one
/// wakes the leader's and a host's request loops at once ([`Wake`]).
pub(crate) const REQUEST_TABLES: [&str; 4] = [
    "agent_requests",
    "agent_messages",
    "alert_actions",
    "question_answers",
];
/// The least time between two runs a change woke, so a run whose own
/// writes wake it again can't spin.
const WAKE_GAP: Duration = Duration::from_millis(100);

/// Why a [`Wake`] woke.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Woke {
    /// The interval passed.
    Tick,
    /// One of its tables changed: written here or arrived by sync.
    Change,
}

/// A loop's next turn: every `every`, and at once when the replica's
/// `tables` change (Rocky's observe; written here or synced). The phone's
/// request reaches the leader or its host within moments instead of at the
/// next two-second tick. Without a change stream (it failed, or the replica
/// closed) it ticks only.
pub(crate) struct Wake {
    events: Option<rocky_sdk::TableEvents>,
    ticker: tokio::time::Interval,
    last_change: Option<tokio::time::Instant>,
}

impl Wake {
    pub(crate) async fn new(client: &PrismClient, tables: &[&str], every: Duration) -> Self {
        let mut ticker = tokio::time::interval(every);
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        let events = match client
            .observe(Some(tables.iter().map(|t| (*t).to_string()).collect()))
            .await
        {
            Ok(events) => Some(events),
            Err(err) => {
                eprintln!(
                    "prism-worker: watching {tables:?} failed; polling every {every:?}: {err}"
                );
                None
            }
        };
        Self {
            events,
            ticker,
            last_change: None,
        }
    }

    /// Waits for the next turn. The first one is at once.
    pub(crate) async fn wait(&mut self) -> Woke {
        let woke = match self.events.as_mut() {
            None => {
                self.ticker.tick().await;
                Woke::Tick
            }
            Some(events) => tokio::select! {
                _ = self.ticker.tick() => Woke::Tick,
                change = events.next() => match change {
                    Ok(_) => Woke::Change,
                    Err(_) => {
                        self.events = None;
                        Woke::Change
                    }
                },
            },
        };
        if woke == Woke::Change {
            if let Some(at) = self.last_change {
                tokio::time::sleep_until(at + WAKE_GAP).await;
            }
            // The ticker keeps its own time: changes coming steadily (the
            // loop's own writes among them) must not put off the tick's
            // other work.
            self.last_change = Some(tokio::time::Instant::now());
        }
        woke
    }
}

pub struct LeaderWork {
    pub client: Arc<PrismClient>,
    pub cfg: Arc<Config>,
    /// This worker's name, which its claims carry.
    pub worker: String,
    pub pusher: Pusher,
    pub t3: T3Hub,
    pub secrets: Secrets,
    pub http: reqwest::Client,
    pub now: Clock,
    /// Signing key (`PRISM_EVENT_KEY`) used to verify staged attachment references.
    pub event_key: Option<Vec<u8>>,
    /// When each request whose launch waits is tried again.
    retries: crate::launches::Retries,
    pub(crate) host: bool,
    last_mark_write: std::sync::Mutex<Option<tokio::time::Instant>>,
    /// Whether this process deleted what is retired already ([`LeaderWork::forget_retired`]).
    retired_gone: std::sync::atomic::AtomicBool,
    pub agent_watch: crate::agents::AgentWatchState,
}

impl LeaderWork {
    pub fn new(
        client: Arc<PrismClient>,
        cfg: Arc<Config>,
        worker: String,
        secrets: Secrets,
    ) -> Self {
        Self {
            pusher: Pusher::new(&cfg.push.url, &cfg.push.topic, Arc::clone(&secrets)),
            t3: T3Hub::new(Arc::clone(&cfg), Arc::clone(&secrets)),
            secrets,
            http: reqwest::Client::builder()
                .timeout(Duration::from_secs(30))
                .build()
                .expect("reqwest client"),
            client,
            cfg,
            worker,
            now: Arc::new(|| Utc::now().timestamp()),
            event_key: None,
            retries: Default::default(),
            host: false,
            last_mark_write: std::sync::Mutex::new(None),
            retired_gone: std::sync::atomic::AtomicBool::new(false),
            agent_watch: crate::agents::AgentWatchState::default(),
        }
    }

    pub fn for_host(
        client: Arc<PrismClient>,
        mut cfg: Arc<Config>,
        machine: String,
        secrets: Secrets,
    ) -> Self {
        Arc::make_mut(&mut cfg).text_generation.requires_key = true;
        let mut work = Self::new(client, cfg, machine, secrets);
        work.host = true;
        work.pusher.require_token();
        work
    }

    /// One pass, including the alert work that runs on a separate timer in production.
    pub async fn tick(&self) -> Result<(), String> {
        self.tick_alerts().await?;
        self.tick_requests().await?;
        self.tick_alerts().await
    }

    async fn tick_alerts(&self) -> Result<(), String> {
        if let Err(err) = self.client.assign_alert_numbers((self.now)()).await {
            eprintln!("prism-worker: numbering alerts failed; retrying: {err}");
        }
        self.deliver_alert_pushes().await
    }

    async fn tick_requests(&self) -> Result<(), String> {
        let now = (self.now)();
        // The leader's mark (`prism.leader`), written on change only and
        // with a cooldown so two briefly concurrent leaders cannot oscillate
        // its writes.
        self.maybe_mark_leader(now).await;
        // A down host's requests come back first (replica reads, and writes
        // only when one does), so this tick runs them.
        crate::host::lead_hosts(&self.client, now).await;
        // The owner's requests next: one waits for nothing else the tick
        // does (the device config, pushes over HTTP).
        self.owner_requests().await?;
        self.publish_device_config(now).await;
        self.forget_retired().await;
        if let Err(err) = self.pusher.deliver_pending(&self.client, now).await {
            eprintln!("prism-worker: hosts' pending pushes failed; retrying: {err}");
        }
        self.deliver_release_pushes()
            .await
            .map_err(|err| format!("release push: {err}"))?;
        self.deliver_settings_pushes()
            .await
            .map_err(|err| format!("settings push: {err}"))?;
        // Every tick, so a Mac going away sends what it held at once.
        // Its failing must not hold up the alerts' pushes below.
        if let Err(err) =
            crate::threads::deliver_thread_finishes(&self.client, &self.pusher, (self.now)()).await
        {
            eprintln!("prism-worker: finished threads failed; retrying: {err}");
        }
        Ok(())
    }

    /// The owner's fixes, and an answer for the apps that still write their
    /// T3 requests here ([`REQUEST_TABLES`]). What a tick runs first, and all
    /// that a change to those tables wakes ([`Self::lead_requests`]).
    async fn owner_requests(&self) -> Result<(), String> {
        if let Ok(sessions) = self.client.list_t3_sessions().await {
            self.t3.load_paired_sessions(&sessions);
        }
        let ended = self
            .client
            .end_stored_thread_requests(OLD_APP, (self.now)())
            .await
            .map_err(|err| format!("an older app's requests: {err}"))?;
        if ended > 0 {
            eprintln!("prism-worker: ended {ended} request(s) of an older app");
        }
        self.run_requests()
            .await
            .map_err(|err| format!("requests: {err}"))?;
        Ok(())
    }

    async fn maybe_mark_leader(&self, now: i64) {
        const MARK_COOLDOWN: Duration = Duration::from_secs(60);
        let own_node = match self.client.node().await {
            Ok(node) => node,
            Err(err) => {
                eprintln!("prism-worker: reading own Rocky node failed: {err}");
                return;
            }
        };
        let current = match self.client.leader_mark().await {
            Ok(mark) => mark,
            Err(err) => {
                eprintln!("prism-worker: reading the leader mark failed: {err}");
                return;
            }
        };
        if current
            .as_ref()
            .is_some_and(|m| m.worker == self.worker && m.node.eq_ignore_ascii_case(&own_node))
        {
            return;
        }
        let recently_wrote = self
            .last_mark_write
            .lock()
            .expect("last_mark_write")
            .is_some_and(|at| at.elapsed() < MARK_COOLDOWN);
        if recently_wrote {
            return;
        }
        if let Err(err) = self.client.mark_leader(&self.worker, now).await {
            eprintln!("prism-worker: marking the leader failed: {err}");
        } else {
            *self.last_mark_write.lock().expect("last_mark_write") =
                Some(tokio::time::Instant::now());
        }
    }

    /// Deletes the [`RETIRED_SETTINGS`] and the chats, once per process once it worked.
    async fn forget_retired(&self) {
        use std::sync::atomic::Ordering;
        if self.retired_gone.load(Ordering::Relaxed) {
            return;
        }
        let mut all = true;
        for key in RETIRED_SETTINGS {
            if let Err(err) = self.client.delete_setting(key).await {
                eprintln!(
                    "prism-worker: deleting the retired setting {key} failed; retrying: {err}"
                );
                all = false;
            }
        }
        match self.client.forget_assistant_conversations().await {
            Ok(0) => {}
            Ok(rows) => eprintln!("prism-worker: deleted {rows} row(s) of chats left in Rocky"),
            Err(err) => {
                eprintln!("prism-worker: deleting the chats left in Rocky failed; retrying: {err}");
                all = false;
            }
        }
        if all {
            self.retired_gone.store(true, Ordering::Relaxed);
        }
    }

    /// Keeps the config the devices run their own requests with
    /// (`crate::direct`) in the replica, written once per change.
    async fn publish_device_config(&self, now: i64) {
        let node = match self.client.node().await {
            Ok(node) => node,
            Err(err) => {
                eprintln!("prism-worker: reading this replica's node failed: {err}");
                return;
            }
        };
        let wanted = crate::direct::leader_config(&self.cfg, &self.worker, &node);
        match self.client.get_setting(crate::direct::CONFIG_SETTING).await {
            Ok(Some(current)) if current == wanted => {}
            Ok(_) => {
                if let Err(err) = self
                    .client
                    .set_setting(crate::direct::CONFIG_SETTING, &wanted, now)
                    .await
                {
                    eprintln!("prism-worker: publishing the devices' T3 config failed: {err}");
                }
            }
            Err(err) => eprintln!("prism-worker: reading the devices' T3 config failed: {err}"),
        }
    }

    /// Pushes app.release once per published Android version (Go's
    /// `PublishAndroid` notify). Any worker takes uploads; only the leader pushes.
    async fn deliver_release_pushes(&self) -> Result<(), String> {
        let releases = self
            .client
            .list_android_releases()
            .await
            .map_err(|e| e.to_string())?;
        let pending: Vec<Notification> = releases
            .into_iter()
            .map(|rel| Notification {
                kind: "app.release".into(),
                key: format!("app.release:{}:{}", rel.package, rel.version_code),
                time: rel.uploaded_at,
                title: format!("Prism {}", rel.version_name),
                body: "A new version of Prism for Android is published.".into(),
                version_code: rel.version_code,
                package: rel.package,
                ..Notification::default()
            })
            .collect();
        self.pusher
            .deliver(&self.client, &pending, (self.now)())
            .await
            .map(|_| ())
            .map_err(|e| e.to_string())
    }

    /// Pushes app.settings once per change of a device's settings (Go's
    /// `PublishAndroidSettings` notify). Any worker takes them; only the leader pushes.
    async fn deliver_settings_pushes(&self) -> Result<(), String> {
        let now = (self.now)();
        let rows = self
            .client
            .list_settings()
            .await
            .map_err(|e| e.to_string())?;
        let pending = crate::android_settings::settings_pushes(&rows, now);
        if pending.is_empty() {
            return Ok(());
        }
        self.pusher
            .deliver(&self.client, &pending, now)
            .await
            .map(|_| ())
            .map_err(|e| e.to_string())
    }

    /// The T3 scans for every T3 no `prism host` scans itself. A host
    /// scans its own when its last answer to this replica's probes says so
    /// ([`rocky_prism::PrismClient::host_scans`], from its `/health`, never
    /// from the replica) and it isn't down (its probes failed for
    /// [`rocky_prism::HOST_STALE_SECS`] and Rocky heard nothing from it in
    /// that time). A host rolled back to an older binary answers without
    /// them, so the leader scans its T3 again from its next probe.
    ///
    /// Ownership is per T3, not per session: the leader still lists the
    /// links of a host that scans itself, so a legacy T3 reached only
    /// through that host's T3 link stays scanned, and an agent counts by the
    /// T3 it runs on (`host`), not the one Prism called it through.
    /// The machines (and aliases) whose own `prism host` scans its T3 now:
    /// the leader leaves their T3 to them ([`Self::tick_scans`]).
    pub(crate) async fn hosts_scanning_t3(&self, now: i64) -> BTreeSet<String> {
        let Ok(hosts) = self.client.hosts().await else {
            return BTreeSet::new();
        };
        hosts
            .iter()
            .filter(|h| self.client.host_state(&h.machine, now) != rocky_prism::HostState::Down)
            .filter(|h| self.client.host_scans(&h.machine, rocky_prism::SCAN_T3))
            .flat_map(|h| std::iter::once(h.machine.clone()).chain(h.aliases.clone()))
            .collect()
    }

    pub async fn tick_scans(&self) {
        let now = (self.now)();
        let hosts = match self.client.hosts().await {
            Ok(hosts) => hosts,
            Err(err) => {
                eprintln!("prism-worker: reading T3 scan ownership failed: {err}");
                return;
            }
        };
        let rocky = if hosts
            .iter()
            .any(|h| self.client.host_state(&h.machine, now) == rocky_prism::HostState::Down)
        {
            self.client.paced_rocky_view(now).await.ok()
        } else {
            None
        };
        let available = |h: &&rocky_prism::HostEntry| {
            self.client.host_state(&h.machine, now) != rocky_prism::HostState::Down
                || rocky
                    .as_ref()
                    .is_none_or(|v| v.seen_since(&h.node, now - rocky_prism::HOST_STALE_SECS))
        };
        let names = |h: &rocky_prism::HostEntry| {
            std::iter::once(h.machine.clone()).chain(h.aliases.clone())
        };
        let owned: BTreeSet<String> = hosts
            .iter()
            .filter(available)
            .filter(|h| self.client.host_scans(&h.machine, rocky_prism::SCAN_T3))
            .flat_map(names)
            .collect();
        let t3 = &self.t3;
        if let Ok(sessions) = self.client.list_t3_sessions().await {
            t3.load_paired_sessions(&sessions);
        }
        let listing = crate::threads::list_active_except(t3, &owned).await;
        // The hosts' T3 client sessions: the running threads' favicons.
        let sessions = self
            .client
            .list_t3_client_sessions(now)
            .await
            .unwrap_or_default();
        scan_threads(&self.client, t3, &self.pusher, &listing, &sessions, now).await;
        if let Err(err) = self
            .agent_watch
            .scan(&self.client, t3, &sessions, now, |a| {
                !owned.contains(crate::agents::agent_host(a))
            })
            .await
        {
            eprintln!("prism-worker: agent watcher failed: {err}");
        }
        for machine in self.cfg.machines.keys().filter(|m| !owned.contains(*m)) {
            if let Err(err) =
                crate::agents::refresh_machine(&self.client, &self.cfg, machine, now).await
            {
                eprintln!("prism-worker: machine refresh failed: {err}");
            }
        }
        for machine in t3
            .direct_machines()
            .await
            .into_iter()
            .filter(|m| !owned.contains(m))
        {
            if let Err(err) =
                crate::agents::refresh_machine_projects(&self.client, t3, &machine, now).await
            {
                eprintln!("prism-worker: project refresh failed: {err}");
            }
        }
        // The apps' agent screen launches on the cluster machine by default.
        if !self.cfg.cluster_machine.is_empty()
            && let Err(err) = self
                .client
                .set_setting("cluster_machine", &self.cfg.cluster_machine, now)
                .await
        {
            eprintln!("prism-worker: publishing the cluster machine failed: {err}");
        }
        if let Err(err) = crate::agents::expiry_reminders(
            &self.client,
            &self.cfg,
            &self.pusher,
            &self.secrets,
            now,
        )
        .await
        {
            eprintln!("prism-worker: expiry reminders failed: {err}");
        }
        prune_scans(&self.client, now).await;
    }

    async fn deliver_alert_pushes(&self) -> Result<(), String> {
        let now = (self.now)();
        let pending = self
            .client
            .pending_alert_pushes(now)
            .await
            .map_err(|e| e.to_string())?;
        self.pusher
            .deliver(&self.client, &pending, now)
            .await
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    /// Claims every request no worker finished and runs it. A fix whose
    /// launch started is never handed to a host other than the one that
    /// started it; one waiting for the owner is left alone, and one whose
    /// launch waits is tried again after a backoff, with no new claim.
    pub async fn run_requests(&self) -> Result<(), PrismError> {
        let now = (self.now)();
        // Not before this leader has probed every host: the one before it
        // may have handed an unclaimed fix to a host already.
        let unjudged = self.client.hosts_unjudged().await?;
        let mut items = self
            .client
            .claimable_alert_actions(now - CLAIM_TIMEOUT_SECS)
            .await?;
        // Its own claims whose launch waits, before their claim goes stale:
        // `retries` paces them.
        for own in self.client.held_alert_actions(&self.worker).await? {
            let waits = self.retries.waiting(&crate::launches::retry_key(
                rocky_prism::RequestTable::AlertActions,
                &own.request_id,
            ));
            if !items.iter().any(|r| r.request_id == own.request_id)
                && (waits
                    || self
                        .client
                        .launch_record(rocky_prism::RequestTable::AlertActions, &own.request_id)
                        .await?
                        .is_some())
            {
                items.push(own);
            }
        }
        for req in items {
            if unjudged && req.claimed_by.is_none() {
                continue;
            }
            let key = crate::launches::retry_key(
                rocky_prism::RequestTable::AlertActions,
                &req.request_id,
            );
            if !self.retries.due(&key, now) {
                continue;
            }
            // A request can replicate before its alert does: wait for it.
            let Some(row) = self.client.alert_by_key(&req.alert).await? else {
                continue;
            };
            let record = self
                .client
                .launch_record(rocky_prism::RequestTable::AlertActions, &req.request_id)
                .await?;
            if record
                .as_ref()
                .is_some_and(|r| r.state == rocky_prism::LaunchState::Uncertain)
            {
                continue;
            }
            if req.claimed_by.is_none() {
                let host = match &record {
                    None => self.client.alert_action_host(&row, now).await?,
                    // Back to the host that started it, if it runs fixes
                    // again; else the leader looks for it itself.
                    Some(r) => match r.runner.strip_prefix(rocky_prism::HOST_CLAIM_PREFIX) {
                        Some(machine) => self
                            .client
                            .host_for_target(machine)
                            .await?
                            .filter(|h| self.client.host_runs_fixes(h, now)),
                        None => None,
                    },
                };
                if let Some(host) = host {
                    self.client
                        .handoff_unclaimed(
                            rocky_prism::RequestTable::AlertActions,
                            &req.request_id,
                            &host.machine,
                        )
                        .await?;
                    continue;
                }
            }
            let now = (self.now)();
            // An older app's stale claim: the owner decides, recorded before
            // it is claimed ([`crate::launches::hold_for_owner`]).
            if record.is_none()
                && let Some(device) = crate::launches::device_claim(req.claimed_by.as_deref())
            {
                let held = rocky_prism::LaunchRecord {
                    table: "alert_actions".into(),
                    request_id: req.request_id.clone(),
                    runner: self.worker.clone(),
                    title: format!("Fix for #{} {}", row.number, row.alert().name()),
                    started_at: now,
                    attempt: 1,
                    key: crate::t3::fix_key(&req.instruction, &req.requested_by, &req.request_id),
                    ..rocky_prism::LaunchRecord::default()
                };
                let why = crate::launches::hold_for_owner(&self.client, &held, device, now).await;
                eprintln!("prism-worker: fix {} waits: {why}", req.request_id);
                self.retries.wait(&key, now);
                continue;
            }
            let own = (record.is_some() || self.retries.waiting(&key))
                && req.claimed_by.as_deref() == Some(self.worker.as_str());
            if !own
                && !self
                    .client
                    .claim_alert_action(
                        &req.request_id,
                        &self.worker,
                        now,
                        now - CLAIM_TIMEOUT_SECS,
                    )
                    .await?
            {
                continue;
            }
            match self.run(&req).await {
                Ok(outcome) => {
                    self.retries.done(&key);
                    self.client
                        .finish_alert_action(&req.request_id, &self.worker, (self.now)(), outcome)
                        .await?;
                }
                Err(why) => {
                    eprintln!("prism-worker: fix {} waits: {why}", req.request_id);
                    self.retries.wait(&key, now);
                }
            }
        }
        Ok(())
    }

    async fn run(&self, req: &AlertActionView) -> Result<AlertActionOutcome, String> {
        run_alert_action(
            &self.client,
            &self.t3,
            &self.pusher,
            &self.now,
            &self.worker,
            req,
        )
        .await
    }

    pub async fn reconcile(&self) -> Result<(), String> {
        let base = self.cfg.alertmanager_url.trim_end_matches('/');
        if base.is_empty() {
            return Ok(());
        }
        #[derive(Deserialize)]
        struct Status {
            #[serde(default)]
            uptime: String,
        }
        #[derive(Deserialize)]
        struct Current {
            #[serde(default)]
            labels: BTreeMap<String, String>,
        }
        let status: Status = self
            .get_json(&format!("{base}/api/v2/status"))
            .await
            .map_err(|err| format!("alertmanager status: {err}"))?;
        let current: Vec<Current> = self
            .get_json(&format!("{base}/api/v2/alerts"))
            .await
            .map_err(|err| format!("alertmanager alerts: {err}"))?;
        let present: BTreeSet<String> = current
            .iter()
            .map(|a| label_fingerprint(&a.labels))
            .collect();
        let now = (self.now)();
        let trusted = parse_time(&status.uptime)
            .is_some_and(|up| now - up >= self.cfg.reconcile_uptime_seconds);
        let ended = self
            .client
            .reconcile_alerts(&present, trusted, self.cfg.reconcile_grace_seconds, now)
            .await
            .map_err(|e| e.to_string())?;
        for key in ended {
            eprintln!("prism-worker: alert {key} no longer in Alertmanager; ended it");
        }
        Ok(())
    }

    async fn lead_reconciliation(&self) {
        if self.cfg.alertmanager_url.trim().is_empty() {
            return;
        }
        let mut ticker = tokio::time::interval(RECONCILE_EVERY);
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            ticker.tick().await;
            if let Err(err) = self.reconcile().await {
                eprintln!("prism-worker: alert reconciliation failed; retrying: {err}");
            }
        }
    }

    async fn lead_alerts(&self) {
        let mut ticker = tokio::time::interval(TICK);
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            ticker.tick().await;
            if let Err(err) = self.tick_alerts().await {
                eprintln!("prism-worker: alert work failed; retrying: {err}");
            }
        }
    }

    /// From the alerts API, which may want a token (PRISM_ALERTS_READ_TOKEN).
    async fn get_json<T: serde::de::DeserializeOwned>(&self, url: &str) -> Result<T, String> {
        let mut request = self.http.get(url);
        if let Some(token) = (self.secrets)("PRISM_ALERTS_READ_TOKEN").filter(|t| !t.is_empty()) {
            request = request.bearer_auth(token);
        }
        let resp = request.send().await.map_err(|e| e.to_string())?;
        if !resp.status().is_success() {
            return Err(format!("HTTP {}", resp.status().as_u16()));
        }
        resp.json().await.map_err(|e| e.to_string())
    }

    /// Works while `leading` is true; stops at once when it turns false.
    pub async fn run_while_leading(self, mut health: Health, idle: watch::Sender<bool>) {
        loop {
            if health.leading(true).await.is_err() {
                return;
            }
            idle.send_replace(false);
            tokio::select! {
                _ = self.lead() => {}
                _ = health.leading(false) => {}
            }
            idle.send_replace(true);
        }
    }

    /// Works while the Kubernetes Lease `leading` channel is
    /// `Some(generation)`; stops at once when it turns `None` or changes
    /// generation.
    async fn run_while_lease_leading(
        self,
        mut leading: watch::Receiver<Option<u64>>,
        idle: watch::Sender<bool>,
    ) {
        loop {
            if leading.wait_for(|l| l.is_some()).await.is_err() {
                return;
            }
            let generation = *leading.borrow();
            idle.send_replace(false);
            tokio::select! {
                _ = self.lead() => {}
                _ = leading.wait_for(|l| *l != generation) => {}
            }
            idle.send_replace(true);
        }
    }

    async fn lead(&self) {
        // Bypass the 60 s anti-oscillation cooldown on a genuine leadership
        // acquisition so the new leader publishes its mark immediately.
        *self.last_mark_write.lock().expect("last_mark_write") = None;
        // The scans call every T3 and may wait on an offline one for
        // minutes; they run beside the requests and pushes, never before them
        // (Go runs each on its own timer).
        // The owner's subscriptions run their scripts, each up to 30 s, on
        // their own timers too.
        #[cfg(feature = "scripts")]
        let subscriptions = crate::subscriptions::lead(self);
        #[cfg(not(feature = "scripts"))]
        let subscriptions = std::future::pending::<()>();
        tokio::join!(
            self.lead_requests(),
            self.lead_alerts(),
            self.lead_reconciliation(),
            self.lead_scans(),
            crate::fork_kit::lead(self),
            crate::ci_watch::lead(self),
            crate::live_watch::lead(self),
            subscriptions,
        );
    }

    /// Every [`TICK`] the whole tick; at once, the owner's requests alone,
    /// when one arrives ([`Wake`]): a new agent is claimed, picked and
    /// handed to its host within moments of reaching this replica.
    pub(crate) async fn lead_requests(&self) {
        let mut wake = Wake::new(&self.client, &REQUEST_TABLES, TICK).await;
        loop {
            let result = match wake.wait().await {
                Woke::Tick => self.tick_requests().await,
                Woke::Change => self.owner_requests().await,
            };
            if let Err(err) = result {
                eprintln!("prism-worker: leader work failed; retrying: {err}");
            }
        }
    }

    pub(crate) async fn lead_scans(&self) {
        let mut ticker = tokio::time::interval(SCAN_EVERY);
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            ticker.tick().await;
            self.tick_scans().await;
        }
    }
}

pub(crate) async fn scan_threads(
    client: &PrismClient,
    t3: &T3Hub,
    pusher: &Pusher,
    listing: &[crate::threads::SourceThreads],
    sessions: &[rocky_prism::T3ClientSessionRow],
    now: i64,
) {
    if let Err(err) =
        crate::questions::scan_listed_questions(client, t3, pusher, listing, now).await
    {
        eprintln!("prism-worker: question scanner failed: {err}");
    }
    if let Err(err) = crate::threads::track_thread_finishes(client, t3, listing, now).await {
        eprintln!("prism-worker: finished-thread tracker failed: {err}");
    }
    if let Err(err) =
        crate::threads::track_running_threads(client, t3, listing, sessions, now).await
    {
        eprintln!("prism-worker: running-thread tracker failed: {err}");
    }
}

pub(crate) async fn prune_scans(client: &PrismClient, now: i64) {
    if let Err(err) = crate::threads::prune_thread_finishes(client, now).await {
        eprintln!("prism-worker: pruning finished threads failed: {err}");
    }
    if let Err(err) = client.prune_phase3(now, PHASE3_KEEP_SECS).await {
        eprintln!("prism-worker: pruning finished requests failed: {err}");
    }
    if let Err(err) = client.prune_launches(now - PHASE3_KEEP_SECS).await {
        eprintln!("prism-worker: pruning launch records failed: {err}");
    }
}

/// Runs one claimed alert action (fix): the leader's, and a host's.
/// `req` is the row as `runner` read it before it claimed it. Its launch
/// record comes first (`crate::launches::prior`), as for agents: a known
/// launch is reused, an unknown one is looked for and left to the owner
/// when it isn't found, and every further attempt goes out with the
/// recorded route and arguments. `Err` keeps the request pending (why):
/// the runner tries it again later.
pub async fn run_alert_action(
    client: &PrismClient,
    t3: &T3Hub,
    pusher: &Pusher,
    clock: &Clock,
    runner: &str,
    req: &AlertActionView,
) -> Result<AlertActionOutcome, String> {
    let failed = |error: String| AlertActionOutcome {
        error,
        ..AlertActionOutcome::default()
    };
    let row = match client.alert_by_key(&req.alert).await {
        Ok(Some(row)) => row,
        Ok(None) => return Ok(failed("The alert is gone.".into())),
        Err(err) => return Ok(failed(storage_failure(err))),
    };
    let Some(_launching) =
        client.launch_guard(rocky_prism::RequestTable::AlertActions, &req.request_id)
    else {
        return Err("another runner of this process launches it".into());
    };
    // The launch record comes before the alert's checks: a fix that has
    // launched its thread, or may have, is recorded or waited for however
    // the alert went on (resolved meanwhile, say), never discarded with an
    // error. Only a launch still to send checks the alert.
    let prior = crate::launches::prior(
        client,
        t3,
        rocky_prism::RequestTable::AlertActions,
        &req.request_id,
        clock(),
    )
    .await?;
    if matches!(prior, Prior::Fresh | Prior::Again(_)) {
        if let Err(err) = check_action(&row, &req.kind, &req.instruction) {
            return Ok(failed(err.to_string()));
        }
        if req.kind != ACTION_FIX {
            return Ok(failed(rocky_prism::unknown_action(&req.kind)));
        }
    }
    let launched = match prior {
        Prior::Wait(why) => return Err(why),
        Prior::Abandoned(record) => {
            return Ok(failed(crate::launches::declined_error(&record)));
        }
        Prior::Launched(launch, r) => Ok((launch, r)),
        // The owner said to launch again, or it never reached T3: the
        // recorded route and arguments, never resolved again.
        Prior::Again(record) if !record.args.is_null() => {
            // Its hand-over didn't get through ([`crate::launches::hand_over`]).
            if record.client == record.host && !t3.reaches(&record.client) {
                client
                    .hand_over(
                        rocky_prism::RequestTable::AlertActions,
                        &req.request_id,
                        runner,
                        &record.host,
                    )
                    .await
                    .map_err(|e| e.to_string())?;
                return Err(format!("handed to {}", record.host));
            }
            crate::launches::launch_again(client, t3, &record, runner, clock()).await
        }
        // Round 2 of P10 step 6 recorded no launch arguments: they are
        // planned again, and sent as the record's next attempt.
        Prior::Again(record) => match plan_fix_attempt(t3, &row, req, runner, clock()).await {
            Ok(planned) => {
                let from = crate::launches::again_with(&record, planned);
                crate::launches::launch_again_from(client, t3, &record, &from, runner, clock())
                    .await
            }
            Err(err) => Err(err),
        },
        Prior::Fresh => {
            match plan_fix_attempt(t3, &row, req, runner, clock()).await {
                Err(err) => Err(err),
                Ok(first) => {
                    // Without a record, a runner that kept none (an older
                    // binary) may have launched it: look first. An older
                    // app (a stale `device:` claim) launched without the
                    // marker it is looked for by: the owner decides.
                    let earlier = match crate::t3::retry_since(
                        req.requested_at,
                        req.claimed_by.as_deref(),
                        req.claimed_at,
                        runner,
                        clock(),
                    ) {
                        Some(since) => t3.find_earlier(&first, since).await,
                        None => Ok(None),
                    };
                    match earlier {
                        Ok(Some(launch)) => Ok((launch, first)),
                        Ok(None) => {
                            let mut first = first;
                            if let Some(there) =
                                place_fix_attempt(client, t3, &row, req, &first, clock()).await
                            {
                                if there.host != first.host
                                    && runner != rocky_prism::host_claim(&there.host)
                                {
                                    let host = there.host.clone();
                                    crate::launches::hand_over(client, there, runner, clock())
                                        .await?;
                                    return Err(format!("handed to {host}"));
                                }
                                first = there;
                            }
                            match crate::launches::device_claim(req.claimed_by.as_deref()) {
                                Some(device) => Err(crate::launches::ask_before_launch(
                                    client,
                                    &first,
                                    device,
                                    clock(),
                                )
                                .await),
                                None => t3.launch_recorded(client, None, first, clock()).await,
                            }
                        }
                        Err(err) => Err(err),
                    }
                }
            }
        }
    };
    match launched {
        Ok((launch, r)) => {
            let target = crate::t3::Target {
                name: r.machine.clone(),
                client: r.client.clone(),
                environment_id: r.environment_id.clone(),
                host: r.host.clone(),
                ..crate::t3::Target::default()
            };
            Ok(fix_launched(client, pusher, clock, req, &row, launch, r.title, &target).await)
        }
        Err(LaunchError::Failed(err)) => {
            eprintln!(
                "prism-worker: fix launch for {} failed: {}",
                req.request_id,
                err.for_log()
            );
            Ok(failed(err.for_owner()))
        }
        Err(err) => Err(err.to_string()),
    }
}

/// A fix's first attempt for `runner`, planned ([`T3Hub::plan_fix`]), not
/// sent.
async fn plan_fix_attempt(
    t3: &T3Hub,
    row: &rocky_prism::AlertRow,
    req: &AlertActionView,
    runner: &str,
    now: i64,
) -> Result<rocky_prism::LaunchRecord, LaunchError> {
    let mut first = t3
        .plan_fix(row, &req.instruction, &req.requested_by, &req.request_id)
        .await?;
    first.table = "alert_actions".into();
    first.request_id = req.request_id.clone();
    first.runner = runner.to_string();
    first.started_at = now;
    Ok(first)
}

/// `first` on the machine T3's Auto picks among those that can take the fix
/// now, None to leave it as planned: only its own runners reach the machine
/// it is about, or T3 picked none of them.
async fn place_fix_attempt(
    client: &PrismClient,
    t3: &T3Hub,
    row: &rocky_prism::AlertRow,
    req: &AlertActionView,
    first: &rocky_prism::LaunchRecord,
    now: i64,
) -> Option<rocky_prism::LaunchRecord> {
    let machines = client.fix_anywhere_hosts(row, now).await.ok()?;
    if machines.is_empty() || !t3.reaches(&first.client) {
        return None;
    }
    let placed = t3
        .place_fix(
            first,
            &machines,
            row,
            &req.instruction,
            &req.requested_by,
            &req.request_id,
        )
        .await;
    match placed {
        Ok(there) => there.map(|there| rocky_prism::LaunchRecord {
            table: first.table.clone(),
            request_id: first.request_id.clone(),
            runner: first.runner.clone(),
            started_at: first.started_at,
            ..there
        }),
        Err(err) => {
            eprintln!(
                "prism-worker: T3 picked no machine for fix {}: {}",
                req.request_id,
                err.for_log()
            );
            None
        }
    }
}

/// Records a fix's launched agent (unless it is there already), posts
/// "Agent started" and returns the outcome that finishes the request.
#[allow(clippy::too_many_arguments)]
async fn fix_launched(
    client: &PrismClient,
    pusher: &Pusher,
    clock: &Clock,
    req: &AlertActionView,
    row: &rocky_prism::AlertRow,
    launch: crate::t3::Launch,
    title: String,
    target: &crate::t3::Target,
) -> AlertActionOutcome {
    let now = clock();
    if client
        .get_agent(&launch.thread_id)
        .await
        .ok()
        .flatten()
        .is_none()
    {
        let _ = client
            .save_agent(&rocky_prism::AgentRow {
                thread_id: launch.thread_id.clone(),
                kind: if req.instruction.trim().is_empty() {
                    "investigate".into()
                } else {
                    "instruct".into()
                },
                title: title.clone(),
                alert_id: row.number,
                target: target.name.clone(),
                client: target.client.clone(),
                environment_id: target.environment_id.clone(),
                host: target.host.clone(),
                link: launch.link.clone(),
                request_text: req.instruction.clone(),
                state: "active".into(),
                run_status: "running".into(),
                question_pending: false,
                last_message: String::new(),
                requested_by: req.requested_by.clone(),
                created_at: now,
                updated_at: now,
                next_check: now + 10,
                reported_run: String::new(),
                terminal_run: String::new(),
                terminal_seen: 0,
            })
            .await;
    }
    let started = Notification {
        kind: "agent.started".into(),
        key: format!("agent.started:{}", launch.thread_id),
        time: clock(),
        title: format!("Agent started: {title}"),
        alert_id: row.number,
        agent_id: launch.thread_id.clone(),
        thread_id: launch.thread_id.clone(),
        environment_id: target.environment_id.clone(),
        host: target.host.clone(),
        ..Notification::default()
    };
    if let Err(err) = pusher.deliver(client, &[started], clock()).await {
        eprintln!("prism-worker: could not post the agent's push: {err}");
    }
    AlertActionOutcome {
        thread_id: launch.thread_id,
        link: launch.link,
        error: String::new(),
    }
}

fn storage_failure(err: PrismError) -> String {
    eprintln!("prism-worker: request failed: {err}");
    "The worker could not run this request. Try again.".into()
}

/// The running election, leader duties and this node's replica probe.
pub struct Leader {
    stop: watch::Sender<bool>,
    tasks: Vec<tokio::task::JoinHandle<()>>,
    pub eligible: watch::Receiver<Eligibility>,
    pub health: Health,
}

impl Leader {
    /// Starts campaigning for the Kubernetes Lease (or leads at once outside
    /// a cluster) when `mesh_leader` is false.
    pub fn start_lease(work: LeaderWork, lease: Option<LeaseConfig>) -> Result<Self, String> {
        let (stop, stop_rx) = watch::channel(false);
        let mut tasks = Vec::new();
        let (eligible_tx, eligible) = watch::channel(Eligibility::Unknown);
        let probed = Arc::clone(&work.client);
        let (candidate, health) = Health::new();
        tasks.push(tokio::spawn(crate::health::watch_replica(
            move || {
                let client = Arc::clone(&probed);
                async move { client.leader_ready().await }
            },
            eligible_tx,
            crate::health::PROBE_EVERY,
            stop_rx.clone(),
        )));
        let (idle_tx, mut idle_rx) = watch::channel(true);
        let leading_rx = match lease {
            Some(cfg) => {
                let client = LeaseClient::new(cfg)?;
                let (leading_tx, leading_rx) = watch::channel(None);
                tasks.push(tokio::spawn(crate::lease::campaign_with_mesh_switch(
                    client,
                    Some(Arc::clone(&work.client)),
                    Some(idle_rx),
                    leading_tx,
                    eligible.clone(),
                    stop_rx.clone(),
                )));
                leading_rx
            }
            None => {
                eprintln!("prism-worker: not in a cluster; leading without a lease");
                let (leading_tx, leading_rx) = watch::channel(None);
                let mut stop_rx = stop_rx.clone();
                let prism = Arc::clone(&work.client);
                let identity = work.worker.clone();
                tasks.push(tokio::spawn(async move {
                    let mut ticker = tokio::time::interval(Duration::from_secs(5));
                    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
                    loop {
                        tokio::select! {
                            _ = async { let _ = stop_rx.wait_for(|s| *s).await; } => {
                                leading_tx.send_replace(None);
                                break;
                            }
                            _ = ticker.tick() => {
                                match prism.mesh_leader_state().await {
                                    Ok(state) if state.leader == rocky_prism::MESH_LEADER_LEASE => {
                                        // Outside a cluster there is no Lease: generation 1.
                                        let want = state.epoch_acked().then_some(1);
                                        if *leading_tx.borrow() != want {
                                            leading_tx.send_replace(want);
                                        }
                                    }
                                    Ok(state) => {
                                        if leading_tx.borrow().is_some() {
                                            leading_tx.send_replace(None);
                                        }
                                        // Only a handoff away from the Lease is ours to ack.
                                        if !state.should_ack(rocky_prism::MESH_LEADER_LEASE) {
                                            continue;
                                        }
                                        tokio::select! {
                                            _ = idle_rx.wait_for(|&is_idle| is_idle) => {}
                                            _ = stop_rx.wait_for(|s| *s) => {
                                                leading_tx.send_replace(None);
                                                break;
                                            }
                                        }
                                        if let Err(err) = prism
                                            .ack_mesh_idle(
                                                state.epoch,
                                                &identity,
                                                Utc::now().timestamp(),
                                            )
                                            .await
                                        {
                                            eprintln!(
                                                "prism-worker: could not write mesh.idle ack for epoch {}: {err}",
                                                state.epoch
                                            );
                                        }
                                    }
                                    Err(_) => {
                                        if leading_tx.borrow().is_some() {
                                            leading_tx.send_replace(None);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }));
                leading_rx
            }
        };
        let mut health_leading = leading_rx.clone();
        let mut health_stop = stop_rx.clone();
        tasks.push(tokio::spawn(async move {
            loop {
                let is_leading = health_leading.borrow_and_update().is_some();
                candidate.send_replace(crate::mesh::Candidacy::from_leading(is_leading));
                tokio::select! {
                    biased;
                    _ = async { let _ = health_stop.wait_for(|s| *s).await; } => break,
                    changed = health_leading.changed() => {
                        if changed.is_err() {
                            break;
                        }
                    }
                }
            }
            candidate.send_replace(crate::mesh::Candidacy::default());
        }));
        tasks.push(tokio::spawn(
            work.run_while_lease_leading(leading_rx, idle_tx),
        ));
        Ok(Self {
            stop,
            tasks,
            eligible,
            health,
        })
    }

    pub fn start(work: LeaderWork) -> Self {
        Self::start_probing(work, crate::health::PROBE_EVERY, Timing::default())
    }

    pub(crate) fn start_probing(work: LeaderWork, probe_every: Duration, timing: Timing) -> Self {
        let (stop, stop_rx) = watch::channel(false);
        let (eligible_tx, eligible) = watch::channel(Eligibility::Unknown);
        let (idle_tx, idle_rx) = watch::channel(true);
        let probed = Arc::clone(&work.client);
        let (candidate, health) = Health::new();
        let election = Election {
            client: Arc::clone(&work.client),
            own: work.worker.clone(),
            timing,
        };
        let mut tasks = vec![
            tokio::spawn(crate::health::watch_replica(
                move || {
                    let client = Arc::clone(&probed);
                    async move { client.leader_ready().await }
                },
                eligible_tx,
                probe_every,
                stop_rx.clone(),
            )),
            tokio::spawn(election.run(candidate, eligible.clone(), idle_rx, stop_rx.clone())),
        ];
        tasks.push(tokio::spawn(
            work.run_while_leading(health.clone(), idle_tx),
        ));
        Self {
            stop,
            tasks,
            eligible,
            health,
        }
    }

    pub async fn shutdown(self) {
        self.stop.send_replace(true);
        for task in self.tasks {
            let _ = task.await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::t3::launch_key;
    use crate::testutil::{FakeNtfy, FakeT3, serve};
    use rocky_prism::{AlertActionRequest, AlertFilter, sha256_hex};
    use serde_json::{Value, json};
    use std::sync::atomic::{AtomicI64, Ordering};

    const NOW: i64 = 1_795_255_300;

    struct Rig {
        client: Arc<PrismClient>,
        ntfy: FakeNtfy,
        t3: FakeT3,
        cfg: Arc<Config>,
        clock: Arc<AtomicI64>,
        _dir: tempfile::TempDir,
    }

    async fn rig() -> Rig {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        let ntfy = FakeNtfy::default();
        let t3 = FakeT3::default();
        let ntfy_url = serve(ntfy.router()).await;
        let t3_url = serve(t3.router()).await;
        let cfg = Arc::new(
            Config::parse(
                &json!({
                    "push": {"url": ntfy_url, "topic": "prism-test"},
                    "cluster_machine": "demo-server",
                    "machines": {"demo-server": {"t3_url": t3_url}},
                    "t3_workspace": "/srv/selfhosted-platform",
                })
                .to_string(),
            )
            .expect("config"),
        );
        Rig {
            client,
            ntfy,
            t3,
            cfg,
            clock: Arc::new(AtomicI64::new(NOW)),
            _dir: dir,
        }
    }

    impl Rig {
        fn work(&self, worker: &str) -> LeaderWork {
            let secrets: Secrets = Arc::new(|name: &str| match name {
                "PRISM_PUSH_TOKEN" => Some("push-token".into()),
                "PRISM_ALERTS_READ_TOKEN" => Some("alerts-token".into()),
                "T3_ACCESS_TOKEN" => Some("t3-token".into()),
                _ => None,
            });
            let mut work = LeaderWork::new(
                Arc::clone(&self.client),
                Arc::clone(&self.cfg),
                worker.into(),
                secrets,
            );
            let clock = Arc::clone(&self.clock);
            work.now = Arc::new(move || clock.load(Ordering::SeqCst));
            work
        }

        async fn fire(&self, alertname: &str) {
            self.webhook("firing", alertname).await;
        }

        /// The alert's rule recovered.
        async fn recover(&self, alertname: &str) {
            self.webhook("resolved", alertname).await;
        }

        async fn webhook(&self, status: &str, alertname: &str) {
            let body = json!({"status": status, "alerts": [{
                "labels": {"alertname": alertname, "severity": "critical"},
                "annotations": {"summary": format!("{alertname} fired")},
                "startsAt": "2026-11-21T10:00:00Z",
                "endsAt": if status == "resolved" { "2026-11-21T11:00:00Z" } else { "0001-01-01T00:00:00Z" },
            }]});
            self.client
                .record_alert_webhook(
                    body.to_string().as_bytes(),
                    self.clock.load(Ordering::SeqCst),
                )
                .await
                .expect("webhook");
        }

        fn posts(&self) -> Vec<(String, Value)> {
            self.ntfy.posts.lock().expect("posts").clone()
        }

        /// Asks for work on the newest alert that is none of Prism's own.
        async fn request(&self, id: &str, kind: &str, instruction: &str) {
            let alerts = self.client.list_alerts(AlertFilter::All).await;
            let alerts = alerts.expect("list");
            let own = |a: &&rocky_prism::AlertView| a.check == crate::host::REQUESTS_CHECK;
            let key = alerts.iter().find(|a| !own(a)).expect("one").key.clone();
            self.client
                .request_alert_action(
                    AlertActionRequest {
                        request_id: id.into(),
                        alert: key,
                        kind: kind.into(),
                        instruction: instruction.into(),
                        requested_by: "demo-phone".into(),
                    },
                    self.clock.load(Ordering::SeqCst),
                )
                .await
                .expect("request");
        }
    }

    /// Round-3 finding 5: a fix whose thread started before its alert
    /// resolved is recorded with that thread once its runner finds it, not
    /// discarded because the alert is no longer open.
    #[tokio::test]
    async fn a_launched_fix_is_recorded_after_its_alert_resolves() {
        let rig = rig().await;
        let work = rig.work("prism-worker-0");
        rig.fire("NodeNotReady").await;
        work.tick().await.expect("tick");
        rig.request("r1", "fix", "").await;
        // The launch starts its thread, but its reply is lost.
        rig.t3.lose_launch_reply.store(true, Ordering::SeqCst);
        work.tick().await.expect("tick");
        rig.t3.lose_launch_reply.store(false, Ordering::SeqCst);
        assert_eq!(rig.t3.launch_calls(), 1);
        let pending = rig
            .client
            .alert_action("r1")
            .await
            .expect("get")
            .expect("r1");
        assert_eq!(pending.done_at, None);
        // Meanwhile the alert's rule recovers.
        rig.recover("NodeNotReady").await;
        rig.clock.fetch_add(60, Ordering::SeqCst);
        work.tick().await.expect("tick");
        assert!(
            rig.client
                .list_alerts(AlertFilter::Open)
                .await
                .expect("open")
                .is_empty()
        );
        rig.clock.fetch_add(600, Ordering::SeqCst);
        work.tick().await.expect("tick");
        let done = rig
            .client
            .alert_action("r1")
            .await
            .expect("get")
            .expect("r1");
        assert!(done.done_at.is_some(), "the request ends");
        assert!(done.error.is_empty(), "{}", done.error);
        assert!(!done.thread_id.is_empty(), "with its thread");
        assert_eq!(rig.t3.launch_calls(), 1);
        assert!(
            rig.client
                .get_agent(&done.thread_id)
                .await
                .expect("get")
                .is_some()
        );
    }

    impl Rig {
        /// A tick by a runner that has just started, `after` seconds later:
        /// a new MCP session, so T3's own dedupe never helps, and no wait
        /// left in memory.
        async fn restarted(&self, after: i64) {
            self.clock.fetch_add(after, Ordering::SeqCst);
            self.work("prism-worker-0").tick().await.expect("tick");
        }

        async fn fix(&self, id: &str) -> AlertActionView {
            let fix = self.client.alert_action(id).await.expect("get");
            fix.expect("the fix")
        }

        async fn launch(&self, id: &str) -> rocky_prism::LaunchRecord {
            let table = rocky_prism::RequestTable::AlertActions;
            let record = self.client.launch_record(table, id).await.expect("read");
            record.expect("its record")
        }

        async fn asked(&self) -> Vec<String> {
            let open = self.client.list_open_questions().await.expect("questions");
            open.into_iter().map(|q| q.question_id).collect()
        }

        fn fail(&self, tool: &str, code: &str) {
            self.t3.failing_tools.lock().expect("failing").insert(
                tool.to_string(),
                (code.to_string(), format!("{tool} failed")),
            );
        }

        fn heal(&self) {
            self.t3.failing_tools.lock().expect("failing").clear();
        }
    }

    /// A launch whose outcome is unknown is never sent again by itself: its
    /// thread is looked for, and when T3 doesn't list it the owner decides,
    /// once. Their yes sends the recorded arguments under a key of its own,
    /// their no ends the fix. Waiting writes nothing.
    #[tokio::test]
    async fn a_launch_that_never_reported_back_is_found_or_left_to_the_owner() {
        use rocky_prism::LaunchState;
        let rig = rig().await;
        rig.fire("NodeNotReady").await;
        rig.restarted(0).await;

        // The reply is lost, and the next run finds the thread.
        rig.t3.lose_launch_reply.store(true, Ordering::SeqCst);
        rig.request("r1", "fix", "").await;
        rig.restarted(0).await;
        assert_eq!(rig.launch("r1").await.state, LaunchState::Started);
        rig.t3.lose_launch_reply.store(false, Ordering::SeqCst);
        rig.restarted(60).await;
        assert_eq!(rig.fix("r1").await.thread_id, "thread-1");
        assert_eq!(rig.t3.launch_calls(), 1);

        // T3 doesn't list the next one. While it answers no lookup, nothing
        // is asked or written.
        rig.t3.lose_launch_reply.store(true, Ordering::SeqCst);
        rig.t3.hide_new_threads.store(true, Ordering::SeqCst);
        rig.request("r2", "fix", "").await;
        rig.restarted(0).await;
        rig.t3.lose_launch_reply.store(false, Ordering::SeqCst);
        rig.t3.list_down.store(true, Ordering::SeqCst);
        rig.restarted(60).await;
        let (record, fix) = (rig.launch("r2").await, rig.fix("r2").await);
        rig.restarted(600).await;
        assert_eq!((rig.launch("r2").await, rig.fix("r2").await), (record, fix));
        assert!(rig.asked().await.is_empty());

        // It answers: the owner is asked once.
        rig.t3.list_down.store(false, Ordering::SeqCst);
        for _ in 0..3 {
            rig.restarted(600).await;
            assert_eq!(rig.asked().await, ["prism.relaunch.alert_actions.r2.1"]);
        }
        assert_eq!(rig.launch("r2").await.state, LaunchState::Uncertain);
        assert_eq!(rig.t3.launch_calls(), 2);
        let now = rig.clock.load(Ordering::SeqCst);
        rig.client
            .answer_relaunch("prism.relaunch.alert_actions.r2.1", true, now)
            .await
            .expect("yes");
        rig.restarted(60).await;
        assert!(!rig.fix("r2").await.thread_id.is_empty());
        assert_eq!(rig.launch("r2").await.attempt, 2);
        let calls = rig.t3.launches.lock().expect("launches").clone();
        assert_eq!(calls.len(), 3);
        assert_eq!(calls[2]["projectId"], calls[1]["projectId"]);
        let first = calls[1]["clientRequestId"].as_str().expect("key");
        assert_eq!(calls[2]["clientRequestId"], format!("{first}:attempt-2"));

        // Their no ends it.
        rig.t3.lose_launch_reply.store(true, Ordering::SeqCst);
        rig.request("r3", "fix", "").await;
        rig.restarted(0).await;
        rig.t3.lose_launch_reply.store(false, Ordering::SeqCst);
        rig.restarted(60).await;
        let now = rig.clock.load(Ordering::SeqCst);
        rig.client
            .answer_relaunch("prism.relaunch.alert_actions.r3.1", false, now)
            .await
            .expect("no");
        rig.restarted(60).await;
        let ended = rig.fix("r3").await;
        assert!(ended.error.contains("Not launched again"), "{ended:?}");
        assert_eq!(rig.t3.launch_calls(), 4);
    }

    /// A proxy's 408 (or 499) can come after T3 ran the launch: an unknown
    /// outcome, never "unsent".
    #[tokio::test]
    async fn a_launch_answered_408_is_never_sent_again_unasked() {
        use rocky_prism::LaunchState;
        let rig = rig().await;
        rig.fire("NodeNotReady").await;
        rig.restarted(0).await;
        rig.t3.hide_new_threads.store(true, Ordering::SeqCst);
        for (n, (id, status)) in [("r1", 408_u16), ("r2", 499)].into_iter().enumerate() {
            rig.request(id, "fix", "").await;
            rig.t3.launch_reply_status.store(status, Ordering::SeqCst);
            rig.restarted(0).await;
            rig.t3.launch_reply_status.store(0, Ordering::SeqCst);
            assert_ne!(rig.launch(id).await.state, LaunchState::Unsent, "{status}");
            for _ in 0..3 {
                rig.restarted(600).await;
            }
            assert_eq!(rig.t3.launch_calls(), n + 1, "{status}: sent again");
            assert_eq!(rig.launch(id).await.state, LaunchState::Uncertain);
            assert_eq!(rig.asked().await.len(), n + 1, "{status}: asked");
        }
    }

    /// Two runs of one fix in one process launch once: the guard keeps the
    /// second out while the first runs.
    #[tokio::test]
    async fn concurrent_runs_of_one_fix_launch_once() {
        let rig = rig().await;
        rig.fire("NodeNotReady").await;
        rig.restarted(0).await;
        rig.request("r1", "fix", "").await;
        let now = rig.clock.load(Ordering::SeqCst);
        let claimed = rig.client.claim_alert_action("r1", "w0", now, now - 300);
        assert!(claimed.await.expect("claim"));
        let fix = rig.fix("r1").await;
        let (one, two) = (rig.work("w0"), rig.work("w0"));
        let (a, b) = tokio::join!(
            run_alert_action(&one.client, &one.t3, &one.pusher, &one.now, "w0", &fix),
            run_alert_action(&two.client, &two.t3, &two.pusher, &two.now, "w0", &fix),
        );
        assert_eq!([&a, &b].iter().filter(|r| r.is_ok()).count(), 1);
        assert_eq!(rig.t3.launch_calls(), 1);
        // A later run reuses the thread.
        run_alert_action(&two.client, &two.t3, &two.pusher, &two.now, "w0", &fix)
            .await
            .expect("reused");
        assert_eq!(rig.t3.launch_calls(), 1);
    }

    /// Only a refusal ends a fix. A T3 failure that may pass leaves it
    /// pending, and a thread T3 fails to read is no thread "not found".
    #[tokio::test]
    async fn only_a_refusal_ends_a_fix_and_other_t3_failures_are_retried() {
        use rocky_prism::LaunchState;
        let rig = rig().await;
        rig.fire("NodeNotReady").await;
        rig.restarted(0).await;
        // T3 has a thread to look through.
        rig.request("r1", "fix", "").await;
        rig.restarted(0).await;
        assert!(rig.fix("r1").await.done_at.is_some());

        rig.request("r2", "fix", "").await;
        rig.fail("t3_thread_launch", "orchestration_error");
        rig.restarted(0).await;
        assert_eq!(rig.launch("r2").await.state, LaunchState::Started);
        rig.heal();
        rig.fail("t3_thread_read", "orchestration_error");
        rig.restarted(60).await;
        assert!(rig.asked().await.is_empty());
        rig.heal();
        rig.restarted(60).await;
        assert_eq!(rig.asked().await.len(), 1);
        assert!(rig.fix("r2").await.done_at.is_none());

        rig.request("r3", "fix", "").await;
        rig.fail("t3_thread_launch", "capability_denied");
        rig.restarted(0).await;
        let refused = rig.fix("r3").await;
        assert!(refused.done_at.is_some() && !refused.error.is_empty());
    }

    /// The retired integrations' settings (secrets nobody reads) leave the
    /// replica on the leader's first tick; other settings stay.
    #[tokio::test]
    async fn the_leader_deletes_the_retired_integrations_settings() {
        let rig = rig().await;
        for key in RETIRED_SETTINGS {
            rig.client
                .set_setting(key, "{\"secret\":\"x\"}", 1)
                .await
                .expect("set");
        }
        rig.client
            .set_setting("assistant.labels", "{}", 1)
            .await
            .expect("set");
        let work = rig.work("prism-worker-0");
        work.tick().await.expect("tick");
        for key in RETIRED_SETTINGS {
            assert_eq!(
                rig.client.get_setting(key).await.expect("get"),
                None,
                "{key} deleted"
            );
        }
        assert!(
            rig.client
                .get_setting("assistant.labels")
                .await
                .expect("get")
                .is_some(),
            "others stay"
        );
    }

    /// Round-4 finding: a fix an older app held (a stale `device:` claim) is
    /// recorded for the owner before it is claimed, so neither T3 failing
    /// while the fix would be planned nor a restart turns it into a launch
    /// nobody asked for. Their yes launches it once, as attempt 2.
    #[tokio::test]
    async fn a_fix_an_older_app_held_waits_for_the_owner_whatever_t3_does() {
        let rig = rig().await;
        let work = rig.work("prism-worker-0");
        rig.fire("NodeNotReady").await;
        work.tick().await.expect("tick");
        rig.request("r1", "fix", "").await;
        let now = rig.clock.load(Ordering::SeqCst);
        assert!(
            rig.client
                .claim_alert_action("r1", "device:demo-phone", now, now - CLAIM_TIMEOUT_SECS)
                .await
                .expect("claim")
        );
        rig.clock
            .fetch_add(CLAIM_TIMEOUT_SECS + 1, Ordering::SeqCst);
        rig.t3.failing_tools.lock().expect("failing").insert(
            "t3_environment_links".into(),
            ("orchestration_error".into(), "busy".into()),
        );
        work.tick().await.expect("tick");
        rig.t3.failing_tools.lock().expect("failing").clear();
        // A restart: the same worker, nothing in memory.
        drop(work);
        let work = rig.work("prism-worker-0");
        rig.clock.fetch_add(600, Ordering::SeqCst);
        work.tick().await.expect("tick");
        assert_eq!(rig.t3.launch_calls(), 0, "nothing launched unasked");
        let record = rig
            .client
            .launch_record(rocky_prism::RequestTable::AlertActions, "r1")
            .await
            .expect("read")
            .expect("record");
        assert_eq!(record.state, rocky_prism::LaunchState::Uncertain);
        let questions = rig.client.list_open_questions().await.expect("questions");
        assert_eq!(questions.len(), 1);
        assert_eq!(
            questions[0].question_id,
            "prism.relaunch.alert_actions.r1.1"
        );
        let payload = &questions[0].payload;
        assert!(payload.contains("demo-phone"), "{payload}");
        assert!(payload.contains("Fix for #1 NodeNotReady"), "{payload}");
        assert!(!payload.contains("running on"), "{payload}");
        // Their yes launches it, once.
        let now = rig.clock.load(Ordering::SeqCst);
        rig.client
            .answer_relaunch("prism.relaunch.alert_actions.r1.1", true, now)
            .await
            .expect("answer");
        rig.clock.fetch_add(60, Ordering::SeqCst);
        work.tick().await.expect("tick");
        assert_eq!(rig.t3.launch_calls(), 1);
        let done = rig
            .client
            .alert_action("r1")
            .await
            .expect("get")
            .expect("r1");
        assert!(done.done_at.is_some());
        assert!(done.error.is_empty(), "{}", done.error);
        assert!(!done.thread_id.is_empty());
        let record = rig
            .client
            .launch_record(rocky_prism::RequestTable::AlertActions, "r1")
            .await
            .expect("read")
            .expect("record");
        assert_eq!(record.attempt, 2);
        assert_eq!(record.state, rocky_prism::LaunchState::Launched);
        rig.clock.fetch_add(600, Ordering::SeqCst);
        work.tick().await.expect("tick");
        assert_eq!(rig.t3.launch_calls(), 1);
    }

    /// Round-3 finding 4: a fix planned on a machine whose T3 doesn't answer
    /// the link lookup for a moment stays pending and runs once it does; it
    /// never ends as the owner's error.
    #[tokio::test]
    async fn a_fix_whose_t3_link_lookup_fails_for_a_moment_stays_pending() {
        let rig = rig().await;
        let work = rig.work("prism-worker-0");
        let body = json!({"status": "firing", "alerts": [{
            "labels": {"alertname": "DiskFull", "severity": "critical", "machine": "demo-server"},
            "annotations": {"summary": "DiskFull fired"},
            "startsAt": "2026-11-21T10:00:00Z",
            "endsAt": "0001-01-01T00:00:00Z",
        }]});
        rig.client
            .record_alert_webhook(body.to_string().as_bytes(), NOW)
            .await
            .expect("webhook");
        work.tick().await.expect("tick");
        rig.request("r1", "fix", "").await;
        rig.t3.failing_tools.lock().expect("failing").insert(
            "t3_environment_links".into(),
            ("orchestration_error".into(), "busy".into()),
        );
        work.tick().await.expect("tick");
        let pending = rig
            .client
            .alert_action("r1")
            .await
            .expect("get")
            .expect("r1");
        assert_eq!(pending.done_at, None, "{}", pending.error);
        assert!(pending.error.is_empty(), "{}", pending.error);
        assert_eq!(rig.t3.launch_calls(), 0);
        rig.t3.failing_tools.lock().expect("failing").clear();
        rig.clock.fetch_add(600, Ordering::SeqCst);
        work.tick().await.expect("tick");
        let done = rig
            .client
            .alert_action("r1")
            .await
            .expect("get")
            .expect("r1");
        assert!(done.done_at.is_some());
        assert!(done.error.is_empty(), "{}", done.error);
        assert_eq!(rig.t3.launch_calls(), 1);
    }

    #[tokio::test]
    async fn leader_numbers_wakes_the_phone_and_runs_requests() {
        let rig = rig().await;
        let work = rig.work("prism-worker-0");
        rig.fire("NodeNotReady").await;

        work.tick().await.expect("tick");
        let posts = rig.posts();
        assert_eq!(posts.len(), 1);
        let (auth, body) = &posts[0];
        assert_eq!(auth, "Bearer push-token");
        assert_eq!(body["topic"], "prism-test");
        assert_eq!(body["title"], "#1 NodeNotReady");
        assert_eq!(body["priority"], 5);
        assert_eq!(body["tags"], json!(["prism", "alert-firing"]));
        let message: Value =
            serde_json::from_str(body["message"].as_str().expect("message")).expect("json");
        assert_eq!(message["v"], 1);
        assert_eq!(message["alertId"], 1);
        assert_eq!(message["body"], "NodeNotReady fired");
        work.tick().await.expect("tick");
        assert_eq!(rig.posts().len(), 1, "a push is posted once");

        // fix without instruction: an investigation, placed by T3's default.
        rig.request("r1", "fix", "").await;
        work.tick().await.expect("tick");
        let launches = rig.t3.launches.lock().expect("launches").clone();
        assert_eq!(launches.len(), 1);
        let launch = &launches[0];
        let expected_id = format!(
            "prism:{}",
            sha256_hex(&launch_key("investigate", "demo-phone", "r1"))
        );
        assert_eq!(launch["clientRequestId"], expected_id);
        assert!(launch.get("placementProfile").is_none(), "{launch}");
        assert_eq!(launch["projectId"], "project-platform");
        assert_eq!(
            launch["workspaceStrategy"],
            json!({"type": "worktree", "baseRef": "origin/HEAD", "startFromOrigin": true})
        );
        let prompt = launch["message"].as_str().expect("prompt");
        assert!(prompt.starts_with("/prism\n"));
        assert!(prompt.contains(
            "Task: investigate\nTarget: the cluster (selfhosted-platform on demo-server)."
        ));
        assert!(prompt.contains("The alert is #1, a cluster alert."));
        let done = rig
            .client
            .alert_action("r1")
            .await
            .expect("get")
            .expect("r1");
        assert_eq!(done.thread_id, "thread-1");
        assert_eq!(done.link, "t3-thread://v2/env/thread-1");
        assert_eq!(done.claimed_by.as_deref(), Some("prism-worker-0"));
        assert!(done.done_at.is_some());
        let posts = rig.posts();
        assert_eq!(posts.len(), 2);
        assert_eq!(
            posts[1].1["title"],
            "Agent started: Investigate: #1 NodeNotReady"
        );
        assert_eq!(posts[1].1["priority"], 1);

        // A leader launched r2 and died before recording it. The next leader
        // re-claims it after the timeout on its own T3 session, finds the
        // thread by the request's marker and adopts it: no second launch.
        rig.request("r2", "fix", "restart the node").await;
        let row = rig
            .client
            .alert_by_number(1)
            .await
            .expect("get")
            .expect("#1");
        let now = rig.clock.load(Ordering::SeqCst);
        assert!(
            rig.client
                .claim_alert_action("r2", "prism-worker-0", now, now - CLAIM_TIMEOUT_SECS)
                .await
                .expect("claim")
        );
        let planned = work
            .t3
            .plan_fix(&row, "restart the node", "demo-phone", "r2")
            .await
            .expect("plan");
        let first = work.t3.launch_unrecorded(&planned).await.expect("launch");
        let next = rig.work("prism-worker-1");
        next.tick().await.expect("tick");
        assert_eq!(
            rig.client
                .alert_action("r2")
                .await
                .expect("get")
                .expect("r2")
                .done_at,
            None,
            "claim still fresh"
        );
        rig.clock
            .fetch_add(CLAIM_TIMEOUT_SECS + 1, Ordering::SeqCst);
        next.tick().await.expect("tick");
        let done = rig
            .client
            .alert_action("r2")
            .await
            .expect("get")
            .expect("r2");
        assert_eq!(done.claimed_by.as_deref(), Some("prism-worker-1"));
        assert_eq!(
            done.thread_id, first.thread_id,
            "the retried launch is the same thread"
        );
        assert_eq!(rig.t3.launch_calls(), 2);
        assert_eq!(rig.t3.distinct_threads(), 2);

        // Only its rule recovering ends the episode; that wakes the phone
        // quietly.
        rig.recover("NodeNotReady").await;
        next.tick().await.expect("tick");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::All)
                .await
                .expect("list")[0]
                .state,
            "resolved"
        );
        let last = rig.posts().pop().expect("post");
        assert_eq!(last.1["title"], "#1 NodeNotReady resolved");
        assert_eq!(last.1["tags"], json!(["prism", "alert-ended"]));
    }

    #[tokio::test]
    async fn the_leader_pushes_each_android_release_once() {
        let rig = rig().await;
        let work = rig.work("prism-worker-0");
        rig.client
            .put_android_release(&rocky_prism::AndroidReleaseRow {
                package: "at.quickme.prism".into(),
                version_code: 42,
                version_name: "1.4.2".into(),
                sha256: "0".repeat(64),
                size: 10,
                uploaded_at: NOW - 5,
                uploaded_by: "builder".into(),
                stored_on: "prism-worker-1".into(),
            })
            .await
            .expect("release");
        work.tick().await.expect("tick");
        work.tick().await.expect("tick");
        let posts = rig.posts();
        assert_eq!(posts.len(), 1, "{posts:?}");
        let (_, body) = &posts[0];
        assert_eq!(body["title"], "Prism 1.4.2");
        assert_eq!(body["tags"], json!(["prism", "app-release"]));
        let message: Value =
            serde_json::from_str(body["message"].as_str().expect("message")).expect("json");
        assert_eq!(message["type"], "app.release");
        assert_eq!(message["versionCode"], 42);
        assert_eq!(message["package"], "at.quickme.prism");
    }

    #[tokio::test]
    async fn host_to_host_fenced_handoff() {
        let rig = rig().await;
        let host_a = "demo-server";
        let host_b = "demo-mb";
        // Register both hosts on the local Rocky node (same rig client in test).
        let node = rig.client.node().await.expect("node");
        for name in [host_a, host_b] {
            let entry = rocky_prism::HostEntry {
                machine: name.into(),
                contact: format!("rocky://peer/{name}"),
                node: node.clone(),
                registered_at: NOW,
                ..Default::default()
            };
            rig.client
                .set_setting(
                    &format!("{}{name}", rocky_prism::HOST_SETTING_PREFIX),
                    &serde_json::to_string(&entry).expect("json"),
                    NOW,
                )
                .await
                .expect("register host");
        }
        rig.client
            .set_mesh_leader(host_a, true, NOW)
            .await
            .expect("set initial mesh leader");
        let start = |name| {
            Leader::start_probing(
                rig.work(name),
                Duration::from_millis(75),
                Timing {
                    every: Duration::from_millis(50),
                },
            )
        };
        let leader_a = start(host_a);
        let leader_b = start(host_b);
        async fn leads(leader: &Leader, want: bool) {
            tokio::time::timeout(Duration::from_secs(5), leader.health.clone().leading(want))
                .await
                .expect("leader state")
                .expect("election running");
        }
        async fn marked(client: &PrismClient, want: &str) {
            tokio::time::timeout(Duration::from_secs(5), async {
                loop {
                    if client
                        .leader_mark()
                        .await
                        .unwrap()
                        .is_some_and(|mark| mark.worker == want)
                    {
                        break;
                    }
                    tokio::time::sleep(Duration::from_millis(50)).await;
                }
            })
            .await
            .expect("leader mark");
        }
        leads(&leader_a, true).await;
        marked(&rig.client, host_a).await;
        assert!(!leader_b.health.answer(String::new()).leading);
        // Graceful handoff host A -> host B: host A stops and acks, then host B starts.
        rig.client
            .set_mesh_leader(host_b, false, NOW + 10)
            .await
            .expect("switch to host B");
        leads(&leader_a, false).await;
        leads(&leader_b, true).await;
        marked(&rig.client, host_b).await;

        leader_a.shutdown().await;
        leader_b.shutdown().await;
    }

    #[tokio::test]
    async fn an_unreachable_t3_does_not_hold_up_alert_pushes() {
        let rig = rig().await;
        let now = Utc::now().timestamp();
        rig.clock.store(now, Ordering::SeqCst);
        let entry = rocky_prism::HostEntry {
            machine: "local".into(),
            contact: "rocky://peer/local".into(),
            node: rig.client.node().await.expect("node"),
            registered_at: now,
            ..Default::default()
        };
        rig.client
            .set_setting(
                &format!("{}local", rocky_prism::HOST_SETTING_PREFIX),
                &serde_json::to_string(&entry).expect("json"),
                now,
            )
            .await
            .expect("register local host");
        rig.client
            .set_mesh_leader("local", true, now)
            .await
            .expect("mesh leader set");
        rig.t3.stalled.store(true, Ordering::SeqCst);
        let work = rig.work("local");
        let leader = Leader::start(work);
        // Let the first scan reach the stalled T3, then an alert fires.
        tokio::time::sleep(Duration::from_millis(500)).await;
        rig.fire("NodeNotReady").await;
        let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
        while rig.posts().is_empty() {
            assert!(
                tokio::time::Instant::now() < deadline,
                "the alert waited for the T3 scans"
            );
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        leader.shutdown().await;
    }

    #[tokio::test]
    async fn reconciliation_asks_alertmanager() {
        use axum::{Json, Router, routing::get};
        let mut rig = rig().await;
        let am = serve(
            Router::new()
                .route(
                    "/api/v2/status",
                    get(|| async { Json(json!({"uptime": "2026-11-01T00:00:00Z"})) }),
                )
                .route(
                    "/api/v2/alerts",
                    get(|headers: axum::http::HeaderMap| async move {
                        assert_eq!(headers["authorization"], "Bearer alerts-token");
                        Json(json!([]))
                    }),
                ),
        )
        .await;
        let mut cfg = (*rig.cfg).clone();
        cfg.alertmanager_url = am;
        rig.cfg = Arc::new(cfg);
        let work = rig.work("prism-worker-0");
        rig.fire("NodeNotReady").await;
        work.reconcile().await.expect("mark missing");
        rig.clock.fetch_add(600, Ordering::SeqCst);
        work.reconcile().await.expect("end");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::All)
                .await
                .expect("list")[0]
                .state,
            "gone"
        );
    }
    // --- The `prism host` mesh --------------------------------------------

    /// demo-server runs `prism host` with the rig's T3 (the same T3 the
    /// leader reaches): registered once, with a `/health` the test switches
    /// up and down, and probed once at the rig's clock ([`probe_hosts`]).
    async fn register_host(rig: &Rig) -> crate::testutil::FakeHealth {
        register_machine(rig, "demo-server").await
    }

    /// Registers `machine` as a host with a `/health` the test switches,
    /// and probes every host once.
    async fn register_machine(rig: &Rig, machine: &str) -> crate::testutil::FakeHealth {
        let health = crate::testutil::FakeHealth::start(machine).await;
        set_host_health(rig, machine, &health.url).await;
        probe_hosts(rig).await;
        health
    }

    /// Writes `machine`'s registration with `health` as its URL. The rig's
    /// replica has no network, so no contact of its own: the entry as a
    /// host's registration leaves it.
    async fn set_host_health(rig: &Rig, machine: &str, health: &str) {
        let entry = rocky_prism::HostEntry {
            machine: machine.into(),
            contact: "rocky://peer/test".into(),
            health: health.into(),
            runs_requests: true,
            registered_at: NOW,
            ..Default::default()
        };
        rig.client
            .set_setting(
                &format!("{}{machine}", rocky_prism::HOST_SETTING_PREFIX),
                &serde_json::to_string(&entry).expect("json"),
                NOW,
            )
            .await
            .expect("register");
    }

    /// What every worker's `watch_hosts` does every 30 s: probe each host's
    /// `/health` at the rig's clock (in memory only).
    async fn probe_hosts(rig: &Rig) -> usize {
        crate::host::probe_hosts(
            &rig.client,
            &reqwest::Client::new(),
            "",
            crate::host::NetbirdRoute::Node,
            rig.clock.load(Ordering::SeqCst),
        )
        .await
    }

    fn host_work(rig: &Rig) -> crate::host::HostWork {
        let mut work = crate::host::HostWork::new(
            Arc::clone(&rig.client),
            "demo-server",
            crate::host::HostT3 {
                origin: rig.cfg.machines["demo-server"].t3_url.clone(),
                mcp_token: Some("t3-token".into()),
                ..Default::default()
            },
        );
        let clock = Arc::clone(&rig.clock);
        work.now = Arc::new(move || clock.load(Ordering::SeqCst));
        work
    }

    /// A fix that demo-server's host holds.
    async fn held_fix(rig: &Rig, id: &str) {
        let known = rig.client.list_alerts(AlertFilter::All).await;
        if known.expect("alerts").is_empty() {
            rig.fire("NodeNotReady").await;
        }
        rig.request(id, "fix", "").await;
        let table = rocky_prism::RequestTable::AlertActions;
        let held = rig.client.handoff_unclaimed(table, id, "demo-server");
        held.await.expect("hand off");
    }

    #[tokio::test]
    async fn a_missing_netbird_route_counts_as_down_only_with_a_working_netbird_route() {
        use crate::host::{Reach, note_round};
        use rocky_prism::{HOST_STALE_SECS, HostState, Probe};
        let rig = rig().await;
        let work = rig.work("prism-worker-0");
        let _health = register_host(&rig).await;
        let _other = register_machine(&rig, "demo-mm").await;
        held_fix(&rig, "removed").await;
        let no_route = ("demo-server".into(), Reach::NoRoute { netbird: true });
        let answered = ("demo-mm".into(), Reach::Probe(Probe::Answered));
        let at = |secs: i64| rig.clock.store(NOW + secs, Ordering::SeqCst);
        let first = HOST_STALE_SECS + 1;
        at(first);
        note_round(
            &rig.client,
            std::slice::from_ref(&no_route),
            true,
            NOW + first,
        );
        assert_eq!(rig.client.host_failing_since("demo-server"), None);

        let next = first + HOST_STALE_SECS;
        at(next);
        note_round(
            &rig.client,
            &[no_route.clone(), answered.clone()],
            false,
            NOW + next,
        );
        work.tick()
            .await
            .expect("local NetBird interface has no address");
        assert_eq!(
            rig.client.host_state("demo-server", NOW + next),
            HostState::Unknown
        );
        assert_eq!(
            rig.fix("removed").await.claimed_by.as_deref(),
            Some("host:demo-server")
        );

        // The interface comes up and the other peer answers. Later a
        // reply from the previous round also suffices.
        let restored = next + 30;
        at(restored);
        note_round(
            &rig.client,
            std::slice::from_ref(&no_route),
            true,
            NOW + restored,
        );
        assert_eq!(
            rig.client.host_failing_since("demo-server"),
            Some(NOW + restored)
        );
        at(restored + HOST_STALE_SECS);
        note_round(
            &rig.client,
            &[no_route, answered],
            true,
            NOW + restored + HOST_STALE_SECS,
        );
        work.tick()
            .await
            .expect("take back the removed host's request");
        let finished = rig.fix("removed").await;
        assert!(
            finished.done_at.is_some() && finished.error.is_empty(),
            "{finished:?}"
        );
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 1);
    }

    fn pushed_kinds(rig: &Rig) -> Vec<String> {
        rig.posts()
            .iter()
            .filter_map(|(_, body)| {
                let message: Value = serde_json::from_str(body["message"].as_str()?).ok()?;
                Some(format!(
                    "{}:{}",
                    message["type"].as_str()?,
                    message["agentId"].as_str().unwrap_or("")
                ))
            })
            .collect()
    }

    /// A host's pushes (here "Agent started" for its launches) reach the
    /// phone through the leader: with the cluster healthy at its next tick,
    /// and after an outage once it is back. Each goes out once; one whose
    /// condition ended doesn't go out at all.
    #[tokio::test]
    async fn a_hosts_pushes_go_out_through_the_leader_during_and_after_an_outage() {
        let rig = rig().await;
        let work = rig.work("prism-worker-0");
        rig.fire("NodeNotReady").await;
        work.tick().await.expect("tick");
        let _health = register_host(&rig).await;
        let host = host_work(&rig);

        // The cluster is healthy: the host runs a fix of its own (as it
        // always does) and leaves the push for the leader.
        let pushed = rig.client.pushed_keys().await.expect("keys");
        held_fix(&rig, "p1").await;
        assert_eq!(host.run_held().await.expect("host"), 1);
        let p1 = rig.fix("p1").await;
        assert_eq!(rig.client.pushed_keys().await.expect("keys"), pushed);
        assert_eq!(rig.client.pending_pushes().await.expect("pending").len(), 1);
        let before = rig.posts().len();
        work.tick().await.expect("tick");
        assert_eq!(rig.posts().len(), before + 1);
        assert_eq!(
            pushed_kinds(&rig).last().map(String::as_str),
            Some(format!("agent.started:{}", p1.thread_id).as_str())
        );
        assert!(
            rig.client
                .pending_pushes()
                .await
                .expect("pending")
                .is_empty()
        );
        work.tick().await.expect("tick");
        assert_eq!(rig.posts().len(), before + 1, "posted once");

        // An outage: the host runs another; no leader ticks for two hours.
        held_fix(&rig, "p2").await;
        rig.clock.fetch_add(60, Ordering::SeqCst);
        assert_eq!(host.run_held().await.expect("host"), 1);
        let p2 = rig.fix("p2").await;
        // Meanwhile a host from before Prism dropped approvals announced one:
        // that push no longer holds.
        host.client
            .queue_push(
                &rocky_prism::Notification {
                    kind: "approval.pending".into(),
                    key: "approval.pending:old".into(),
                    time: NOW + 60,
                    title: "Approval".into(),
                    ..Default::default()
                },
                NOW + 60,
            )
            .await
            .expect("queue");
        rig.clock.fetch_add(2 * 3600, Ordering::SeqCst);
        work.tick().await.expect("tick");
        assert_eq!(rig.posts().len(), before + 2, "{:?}", pushed_kinds(&rig));
        assert_eq!(
            pushed_kinds(&rig).last().map(String::as_str),
            Some(format!("agent.started:{}", p2.thread_id).as_str())
        );
        let keys = rig.client.pushed_keys().await.expect("keys");
        assert!(keys.contains("approval.pending:old"), "recorded unposted");
        assert!(
            rig.client
                .pending_pushes()
                .await
                .expect("pending")
                .is_empty()
        );
    }

    /// A host that stops: requests that wait for it raise its
    /// `prism-host-requests` check (a condition, not an event); once it
    /// hasn't answered the leader's probes for `HOST_STALE_SECS` the leader
    /// takes them back and runs them, and the check resolves by itself.
    /// Down for an hour, it is marked down (one write); a month after that
    /// mark it is forgotten, but only while another host answers: with
    /// every host down at once, nobody is forgotten.
    #[tokio::test]
    async fn the_leader_takes_back_a_stopped_hosts_requests_and_alerts_while_they_wait() {
        let rig = rig().await;
        let work = rig.work("prism-worker-0");
        let at = |secs: i64| {
            rig.clock.store(NOW + secs, Ordering::SeqCst);
        };
        let health = register_host(&rig).await;
        held_fix(&rig, "w1").await;
        let open = || async {
            rig.client
                .list_alerts(AlertFilter::Open)
                .await
                .expect("alerts")
                .into_iter()
                .filter(|a| a.check == crate::host::REQUESTS_CHECK)
                .collect::<Vec<_>>()
        };
        work.tick().await.expect("tick");
        assert!(open().await.is_empty());
        assert_eq!(
            rig.fix("w1").await.claimed_by.as_deref(),
            Some("host:demo-server")
        );

        // Ten minutes on, the host is alive but hasn't run it: a warning.
        at(rocky_prism::HOST_WAIT_ALERT_SECS);
        assert_eq!(probe_hosts(&rig).await, 1);
        work.tick().await.expect("tick");
        let alerts = open().await;
        assert_eq!(alerts.len(), 1, "{alerts:?}");
        assert_eq!(alerts[0].host, "demo-server");
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 0);

        // The alert's text doesn't count minutes, so the next tick writes
        // nothing new.
        let text = |alerts: Vec<rocky_prism::AlertView>| {
            alerts
                .into_iter()
                .map(|a| (a.key, a.summary, a.updated_at))
                .collect::<Vec<_>>()
        };
        let settled = text(open().await);
        at(rocky_prism::HOST_WAIT_ALERT_SECS + 60);
        work.tick().await.expect("tick");
        assert_eq!(text(open().await), settled);

        // It stopped: once it hasn't answered for HOST_STALE_SECS the
        // leader takes the request back and runs it through its own config,
        // and the check ends by itself.
        health.set(false);
        let stopped = rocky_prism::HOST_WAIT_ALERT_SECS + 90;
        at(stopped);
        assert_eq!(probe_hosts(&rig).await, 0);
        work.tick().await.expect("tick");
        assert_eq!(
            rig.fix("w1").await.claimed_by.as_deref(),
            Some("host:demo-server"),
            "not down yet"
        );
        // Down counts from the first failed probe after the last answer.
        at(stopped + rocky_prism::HOST_STALE_SECS - 1);
        probe_hosts(&rig).await;
        work.tick().await.expect("tick");
        assert_eq!(
            rig.fix("w1").await.claimed_by.as_deref(),
            Some("host:demo-server"),
            "failing for less than HOST_STALE_SECS"
        );
        at(stopped + rocky_prism::HOST_STALE_SECS);
        probe_hosts(&rig).await;
        work.tick().await.expect("tick");
        let w1 = rig.fix("w1").await;
        assert_eq!(w1.claimed_by.as_deref(), Some("prism-worker-0"));
        assert!(w1.done_at.is_some());
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 1);
        work.tick().await.expect("tick");
        assert!(open().await.is_empty(), "resolved");
        // New requests for it are the leader's from the start.
        rig.request("w2", "fix", "").await;
        assert_eq!(rig.fix("w2").await.claimed_by, None);

        // Down for an hour: the leader marks it down, once.
        assert_eq!(
            rig.client
                .host_down_since("demo-server")
                .await
                .expect("mark"),
            None
        );
        at(stopped + 3600);
        probe_hosts(&rig).await;
        work.tick().await.expect("tick");
        assert_eq!(
            rig.client
                .host_down_since("demo-server")
                .await
                .expect("mark"),
            Some(NOW + stopped)
        );
        let settings = rig.client.list_settings().await.expect("settings");
        at(stopped + 7200);
        probe_hosts(&rig).await;
        work.tick().await.expect("tick");
        assert_eq!(
            rig.client.list_settings().await.expect("settings"),
            settings,
            "nothing written while it stays down"
        );

        // Down for a month, but it is the only host and every host is
        // down: this replica may be the one cut off, so nobody is forgotten.
        at(stopped + crate::host::HOST_FORGET_SECS + 1);
        probe_hosts(&rig).await;
        work.tick().await.expect("tick");
        assert_eq!(rig.client.hosts().await.expect("hosts").len(), 1);
        // Another host answers: this replica's view works, and demo-server
        // alone is gone. Forgotten, no longer a mesh peer.
        let _other = register_machine(&rig, "demo-mm").await;
        work.tick().await.expect("tick");
        let hosts: Vec<String> = rig
            .client
            .hosts()
            .await
            .expect("hosts")
            .into_iter()
            .map(|h| h.machine)
            .collect();
        assert_eq!(hosts, ["demo-mm"]);
        assert_eq!(
            rig.client
                .host_down_since("demo-server")
                .await
                .expect("mark"),
            None
        );
    }

    #[tokio::test]
    async fn an_unknown_host_is_forgotten_after_thirty_days_if_another_answers() {
        let rig = rig().await;
        let work = rig.work("prism-worker-0");
        let at = |secs: i64| rig.clock.store(NOW + secs, Ordering::SeqCst);
        let _health = register_host(&rig).await;
        let other = register_machine(&rig, "demo-mm").await;
        held_fix(&rig, "u1").await;
        set_host_health(
            &rig,
            "demo-server",
            "http://demo-server.invalid:7412/health",
        )
        .await;
        for secs in [60, 121, 7200] {
            at(secs);
            assert_eq!(probe_hosts(&rig).await, 1);
            work.tick().await.expect("tick");
            let state = rig.client.host_state("demo-server", NOW + secs);
            assert_ne!(state, rocky_prism::HostState::Down, "at {secs}");
            assert_eq!(
                rig.fix("u1").await.claimed_by.as_deref(),
                Some("host:demo-server"),
            );
        }
        assert_eq!(
            rig.client
                .host_down_since("demo-server")
                .await
                .expect("mark"),
            Some(NOW + 60)
        );
        let before = crate::host::HOST_FORGET_SECS + 59;
        at(before);
        assert_eq!(probe_hosts(&rig).await, 1);
        work.tick().await.expect("tick before thirty days");
        assert_eq!(rig.client.hosts().await.expect("hosts").len(), 2);

        // An outage affecting all peers cannot retire anything.
        other.set(false);
        at(before + rocky_prism::HOST_STALE_SECS + 1);
        assert_eq!(probe_hosts(&rig).await, 0);
        work.tick().await.expect("tick without a live host");
        assert_eq!(rig.client.hosts().await.expect("hosts").len(), 2);
        let alerts = rig
            .client
            .list_alerts(AlertFilter::Open)
            .await
            .expect("alerts");
        let warning = alerts
            .iter()
            .find(|a| a.check == crate::host::REQUESTS_CHECK)
            .expect("request still waiting");
        assert!(warning.output.contains("still assigned"));
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 0);

        other.set(true);
        assert_eq!(probe_hosts(&rig).await, 1);
        work.tick().await.expect("retire");
        work.tick().await.expect("tick again");
        assert_eq!(
            rig.client.host_state(
                "demo-server",
                NOW + before + rocky_prism::HOST_STALE_SECS + 1
            ),
            rocky_prism::HostState::Unknown
        );
        let hosts = rig.client.hosts().await.expect("hosts");
        assert_eq!(hosts.len(), 1);
        assert_eq!(hosts[0].machine, "demo-mm");
        assert_eq!(
            rig.client
                .host_down_since("demo-server")
                .await
                .expect("mark"),
            None
        );
        let finished = rig.fix("u1").await;
        assert!(
            finished.done_at.is_some() && finished.error.is_empty(),
            "{finished:?}"
        );
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 1);
    }
}
