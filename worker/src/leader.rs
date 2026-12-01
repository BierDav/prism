//! The leader's once-only work: numbering new alert episodes, posting their
//! ntfy wake-ups, claiming and running the owner's requests, and reconciling
//! with Alertmanager. It runs only while this worker leads and stops as soon
//! as leadership ends.

use crate::config::Config;
use crate::health::Eligibility;
use crate::http::PeerHttp;
use crate::lease::{LeaseClient, LeaseConfig};
use crate::mesh::{Election, Health, Timing};
use crate::push::Pusher;
use crate::t3::{Secrets, T3Hub};
use chrono::Utc;
use rocky_prism::{
    ACTION_FIX, AlertActionOutcome, AlertActionView, AmAlert, Notification, PrismClient,
    PrismError, check_action, label_fingerprint, parse_time,
};
use serde::Deserialize;
use std::collections::BTreeMap;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::watch;

/// A request claimed this long ago and never finished is claimed again: a
/// T3 launch gives up after 150 seconds.
pub const CLAIM_TIMEOUT_SECS: i64 = 5 * 60;
/// How long finished requests and closed approvals and questions stay.
const PHASE3_KEEP_SECS: i64 = 7 * 24 * 60 * 60;
const TICK: Duration = Duration::from_secs(2);
const RECONCILE_EVERY: Duration = Duration::from_secs(15);
const SCAN_EVERY: Duration = Duration::from_secs(30);

/// How long a worker leads before it trims the profiles' stored padding, so
/// its replica has caught up with the profiles first.
const TRIM_AFTER: Duration = Duration::from_secs(120);

pub type Clock = Arc<dyn Fn() -> i64 + Send + Sync>;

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
    pub usage: Option<Arc<crate::usage::UsageSource>>,
    pub(crate) host: bool,
    last_mark_write: std::sync::Mutex<Option<tokio::time::Instant>>,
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
            usage: None,
            host: false,
            last_mark_write: std::sync::Mutex::new(None),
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
        work.usage = crate::usage::UsageSource::for_host(&work.cfg, &work.secrets);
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
        // On change only, with a cooldown and precedence check so two briefly
        // concurrent leaders cannot oscillate `mesh.leader` writes.
        self.maybe_mark_leader(now).await;
        if let Ok(sessions) = self.client.list_t3_sessions().await {
            self.t3.load_paired_sessions(&sessions);
        }
        self.publish_device_config(now).await;
        crate::host::lead_hosts(&self.client, now).await;
        if let Err(err) = self.pusher.deliver_pending(&self.client, now).await {
            eprintln!("prism-worker: hosts' pending pushes failed; retrying: {err}");
        }
        self.run_requests()
            .await
            .map_err(|err| format!("requests: {err}"))?;
        crate::approvals::run_approval_answers(
            &self.client,
            &self.cfg,
            &self.pusher,
            &self.worker,
            (self.now)(),
            CLAIM_TIMEOUT_SECS,
        )
        .await?;
        crate::questions::run_question_answers(
            &self.client,
            &self.t3,
            &self.pusher,
            &self.worker,
            (self.now)(),
            CLAIM_TIMEOUT_SECS,
        )
        .await?;
        crate::agents::run_agent_requests(
            &self.client,
            &self.cfg,
            &self.t3,
            &self.pusher,
            &self.secrets,
            &self.worker,
            (self.now)(),
            CLAIM_TIMEOUT_SECS,
        )
        .await?;
        crate::agents::run_agent_messages(
            &self.client,
            &self.t3,
            &self.worker,
            (self.now)(),
            CLAIM_TIMEOUT_SECS,
        )
        .await?;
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
        // Publications that went live or ended; failing must not hold up
        // the alerts' pushes below.
        if let Err(err) = crate::publications::tick(
            &self.client,
            &self.cfg,
            &self.pusher,
            &self.worker,
            (self.now)(),
        )
        .await
        {
            eprintln!("prism-worker: publications failed; retrying: {err}");
        }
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

    /// Keeps the config the devices run their own requests with
    /// (`crate::direct`) in the replica, written once per change.
    async fn publish_device_config(&self, now: i64) {
        let wanted = crate::direct::device_config(&self.cfg);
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

    /// Periodic Phase 3 scans (agents, questions, approvals, machines, expiry).
    pub async fn tick_scans(&self) {
        let now = (self.now)();
        if let Err(err) =
            crate::agents::watch_agents(&self.client, &self.t3, &self.pusher, now).await
        {
            eprintln!("prism-worker: agent watcher failed: {err}");
        }
        // One listing of the active threads for questions and finished threads.
        let listing = crate::threads::list_active(&self.t3).await;
        if let Err(err) = crate::questions::scan_listed_questions(
            &self.client,
            &self.t3,
            &self.pusher,
            &listing,
            now,
        )
        .await
        {
            eprintln!("prism-worker: question scanner failed: {err}");
        }
        if let Err(err) =
            crate::threads::track_thread_finishes(&self.client, &self.t3, &listing, now).await
        {
            eprintln!("prism-worker: finished-thread tracker failed: {err}");
        }
        if let Err(err) = crate::threads::prune_thread_finishes(&self.client, now).await {
            eprintln!("prism-worker: pruning finished threads failed: {err}");
        }
        if let Err(err) = crate::approvals::scan_approvals(&self.client, &self.pusher, now).await {
            eprintln!("prism-worker: approval scanner failed: {err}");
        }
        if let Err(err) = crate::agents::refresh_machines_and_projects(
            &self.client,
            &self.cfg,
            &self.t3,
            &self.secrets,
            now,
        )
        .await
        {
            eprintln!("prism-worker: machine/project refresh failed: {err}");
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
        if let Err(err) = self.client.prune_phase3(now, PHASE3_KEEP_SECS).await {
            eprintln!("prism-worker: pruning finished requests failed: {err}");
        }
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

    /// Claims every request no worker finished and runs it.
    pub async fn run_requests(&self) -> Result<(), PrismError> {
        let now = (self.now)();
        for req in self
            .client
            .claimable_alert_actions(now - CLAIM_TIMEOUT_SECS)
            .await?
        {
            // A request can replicate before its alert does: wait for it.
            if self.client.alert_by_key(&req.alert).await?.is_none() {
                continue;
            }
            let now = (self.now)();
            if !self
                .client
                .claim_alert_action(&req.request_id, &self.worker, now, now - CLAIM_TIMEOUT_SECS)
                .await?
            {
                continue;
            }
            let outcome = self.run(&req).await;
            self.client
                .finish_alert_action(&req.request_id, &self.worker, (self.now)(), outcome)
                .await?;
        }
        Ok(())
    }

    async fn run(&self, req: &AlertActionView) -> AlertActionOutcome {
        run_alert_action(&self.client, &self.t3, &self.pusher, &self.now, req).await
    }

    /// Pulls alerts from every configured Alertmanager replica, pairs each
    /// replica's `/api/v2/alerts` (active, silenced, and inhibited) with its
    /// own `/api/v2/status` uptime and `cluster.name` identity, unions active
    /// alerts to open new episodes and all present alerts to keep existing open
    /// episodes open, and reconciles missing episodes only with verified
    /// coverage across >=2 distinct replicas. Any failure invalidates coverage
    /// and resets `missing_since`.
    pub async fn reconcile(&self) -> Result<(), String> {
        let urls = self.cfg.alertmanager_urls();
        if urls.is_empty() {
            return Ok(());
        }
        #[derive(Deserialize, Default)]
        struct ClusterStatus {
            #[serde(default)]
            name: String,
        }
        #[derive(Deserialize)]
        struct Status {
            #[serde(default)]
            uptime: String,
            #[serde(default)]
            cluster: ClusterStatus,
        }
        #[derive(Deserialize, Default)]
        struct AlertStatus {
            #[serde(default)]
            state: String,
        }
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Current {
            labels: BTreeMap<String, String>,
            #[serde(default)]
            annotations: BTreeMap<String, String>,
            starts_at: String,
            #[serde(default)]
            ends_at: String,
            #[serde(default)]
            status: AlertStatus,
        }
        let now = (self.now)();
        let mut active_union: BTreeMap<String, AmAlert> = BTreeMap::new();
        let mut present_fingerprints: std::collections::BTreeSet<String> =
            std::collections::BTreeSet::new();
        let mut seen_identities: std::collections::BTreeSet<String> =
            std::collections::BTreeSet::new();
        let mut answered = 0usize;
        let mut all_answered = true;
        let mut all_trusted = true;
        let mut all_distinct_identities = true;
        let mut last_err = String::new();

        for base in &urls {
            let current: Vec<Current> = match self
                .get_json(&format!(
                    "{base}/api/v2/alerts?active=true&silenced=true&inhibited=true"
                ))
                .await
            {
                Ok(c) => c,
                Err(err) => {
                    eprintln!("prism-worker: alertmanager alerts ({base}): {err}");
                    last_err = format!("alertmanager alerts ({base}): {err}");
                    all_answered = false;
                    continue;
                }
            };
            let status: Status = match self.get_json(&format!("{base}/api/v2/status")).await {
                Ok(s) => s,
                Err(err) => {
                    eprintln!("prism-worker: alertmanager status ({base}): {err}");
                    last_err = format!("alertmanager status ({base}): {err}");
                    all_answered = false;
                    continue;
                }
            };
            answered += 1;
            let replica_trusted = parse_time(&status.uptime)
                .is_some_and(|up| now - up >= self.cfg.reconcile_uptime_seconds);
            if !replica_trusted {
                all_trusted = false;
            }
            let identity = status.cluster.name.trim().to_string();
            if identity.is_empty() || !seen_identities.insert(identity) {
                all_distinct_identities = false;
            }
            for alert in current {
                if alert.labels.is_empty() || parse_time(&alert.starts_at).is_none() {
                    let _ = self.client.invalidate_alert_coverage().await;
                    return Err(
                        "Alertmanager returned an alert without labels or a valid startsAt".into(),
                    );
                }
                let fp = label_fingerprint(&alert.labels);
                present_fingerprints.insert(fp.clone());
                let is_active = alert.status.state.is_empty()
                    || alert.status.state.eq_ignore_ascii_case("active");
                if is_active {
                    active_union.entry(fp).or_insert_with(|| AmAlert {
                        labels: Some(alert.labels),
                        annotations: alert.annotations,
                        starts_at: alert.starts_at,
                        ends_at: alert.ends_at,
                        status: "firing".into(),
                    });
                }
            }
        }
        if answered == 0 {
            let _ = self.client.invalidate_alert_coverage().await;
            return Err(last_err);
        }
        let alerts: Vec<AmAlert> = active_union.into_values().collect();
        // Pull may end episodes only when at least two distinct per-replica
        // URLs are configured, every listed replica answered with trusted
        // uptime and distinct `cluster.name` identity in this same round.
        let trusted = urls.len() >= 2 && all_answered && all_trusted && all_distinct_identities;
        let ended = self
            .client
            .record_alert_snapshot(
                &alerts,
                &present_fingerprints,
                trusted,
                self.cfg.reconcile_grace_seconds,
                now,
            )
            .await
            .map_err(|e| e.to_string())?;
        for key in ended {
            eprintln!("prism-worker: alert {key} no longer in Alertmanager; ended it");
        }
        Ok(())
    }

    async fn lead_reconciliation(&self) {
        if self.cfg.alertmanager_urls().is_empty() {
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

    async fn get_json<T: serde::de::DeserializeOwned>(&self, url: &str) -> Result<T, String> {
        let resp = self.http.get(url).send().await.map_err(|e| e.to_string())?;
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

    /// Works while the Kubernetes Lease `leading` channel is true.
    async fn run_while_lease_leading(
        self,
        mut leading: watch::Receiver<bool>,
        idle: watch::Sender<bool>,
    ) {
        loop {
            if leading.wait_for(|v| *v).await.is_err() {
                return;
            }
            idle.send_replace(false);
            tokio::select! {
                _ = self.lead() => {}
                _ = leading.wait_for(|v| !*v) => {}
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
        // Prompting accounts waits on the AI gateway, so it runs on its own
        // timer too.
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
            self.lead_weekly_activations(),
            async {
                if self.host
                    && let Some(source) = &self.usage
                {
                    source.observe().await;
                }
            },
            crate::fork_kit::lead(self),
            crate::ci_watch::lead(self),
            subscriptions,
        );
    }

    async fn lead_weekly_activations(&self) {
        let Some(source) = &self.usage else {
            return;
        };
        let mut ticker = tokio::time::interval(crate::activate::ACTIVATE_EVERY);
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            ticker.tick().await;
            if self.host && (self.secrets)("PRISM_TEXT_GENERATION_KEY").is_none() {
                continue;
            }
            let usage = source.latest();
            if let Err(err) = crate::activate::activate_weekly_windows(
                &self.client,
                &self.cfg,
                &self.secrets,
                &usage,
                (self.now)(),
            )
            .await
            {
                eprintln!("prism-worker: starting weekly windows failed; retrying: {err}");
            }
        }
    }

    pub(crate) async fn lead_requests(&self) {
        let mut ticker = tokio::time::interval(TICK);
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        let leading_since = tokio::time::Instant::now();
        let mut trimmed = false;
        loop {
            ticker.tick().await;
            if !trimmed && leading_since.elapsed() >= TRIM_AFTER {
                let now = (self.now)();
                match rocky_prism::retry_unavailable(|| self.client.trim_profile_padding(now)).await
                {
                    Ok(ids) => {
                        trimmed = true;
                        if !ids.is_empty() {
                            eprintln!("prism-worker: trimmed padding from profiles {ids:?}");
                        }
                    }
                    Err(err) => {
                        eprintln!("prism-worker: trimming profiles failed; retrying: {err}")
                    }
                }
            }
            if let Err(err) = self.tick_requests().await {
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

/// Runs one claimed alert action (fix): the leader's, and
/// a device's own when the workers are unreachable (`crate::direct`).
pub async fn run_alert_action(
    client: &PrismClient,
    t3: &T3Hub,
    pusher: &Pusher,
    clock: &Clock,
    req: &AlertActionView,
) -> AlertActionOutcome {
    let failed = |error: String| AlertActionOutcome {
        error,
        ..AlertActionOutcome::default()
    };
    let row = match client.alert_by_key(&req.alert).await {
        Ok(Some(row)) => row,
        Ok(None) => return failed("The alert is gone.".into()),
        Err(err) => return failed(storage_failure(err)),
    };
    if let Err(err) = check_action(&row, &req.kind, &req.instruction) {
        return failed(err.to_string());
    }
    match req.kind.as_str() {
        ACTION_FIX => {
            let profile = match client.alert_fix_profile().await {
                Ok(p) => p,
                Err(err) => return failed(storage_failure(err)),
            };
            match t3
                .fix_alert(
                    &row,
                    &req.instruction,
                    &req.requested_by,
                    &req.request_id,
                    &profile,
                )
                .await
            {
                Ok((launch, title, target)) => {
                    let now = clock();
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
                Err(err) => {
                    eprintln!(
                        "prism-worker: fix launch for {} failed: {err}",
                        req.request_id
                    );
                    failed(err.for_owner())
                }
            }
        }
        other => failed(rocky_prism::unknown_action(other)),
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
                let (leading_tx, leading_rx) = watch::channel(false);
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
                let (leading_tx, leading_rx) = watch::channel(false);
                let mut stop_rx = stop_rx.clone();
                let prism = Arc::clone(&work.client);
                let identity = work.worker.clone();
                tasks.push(tokio::spawn(async move {
                    let mut ticker = tokio::time::interval(Duration::from_secs(5));
                    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
                    loop {
                        tokio::select! {
                            _ = async { let _ = stop_rx.wait_for(|s| *s).await; } => {
                                leading_tx.send_replace(false);
                                break;
                            }
                            _ = ticker.tick() => {
                                match prism.mesh_leader_state().await {
                                    Ok(state) if state.leader == rocky_prism::MESH_LEADER_LEASE => {
                                        let want = state.epoch_acked();
                                        if *leading_tx.borrow() != want {
                                            leading_tx.send_replace(want);
                                        }
                                    }
                                    Ok(state) => {
                                        if *leading_tx.borrow() {
                                            leading_tx.send_replace(false);
                                        }
                                        let _ = idle_rx.wait_for(|&is_idle| is_idle).await;
                                        let _ = prism
                                            .ack_mesh_idle(
                                                state.epoch,
                                                &identity,
                                                Utc::now().timestamp(),
                                            )
                                            .await;
                                    }
                                    Err(_) => {
                                        if *leading_tx.borrow() {
                                            leading_tx.send_replace(false);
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
        if work.cfg.refreshes_quickme(&work.worker) {
            let client = Arc::clone(&work.client);
            let now = Arc::clone(&work.now);
            let quickme = crate::quickme::QuickMe::from_config(&work.cfg);
            tasks.push(tokio::spawn(crate::quickme::run(
                client,
                quickme,
                now,
                eligible.clone(),
                stop_rx.clone(),
            )));
        }
        let mut health_leading = leading_rx.clone();
        let mut health_stop = stop_rx.clone();
        tasks.push(tokio::spawn(async move {
            loop {
                let is_leading = *health_leading.borrow_and_update();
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

    pub fn start(work: LeaderWork, worker_url: PeerHttp) -> Self {
        Self::start_probing(
            work,
            worker_url,
            crate::health::PROBE_EVERY,
            Timing::default(),
        )
    }

    pub(crate) fn start_probing(
        work: LeaderWork,
        _worker_url: PeerHttp,
        probe_every: Duration,
        timing: Timing,
    ) -> Self {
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
        if work.cfg.refreshes_quickme(&work.worker) {
            let client = Arc::clone(&work.client);
            let now = Arc::clone(&work.now);
            let quickme = crate::quickme::QuickMe::from_config(&work.cfg);
            tasks.push(tokio::spawn(crate::quickme::run(
                client,
                quickme,
                now,
                eligible.clone(),
                stop_rx,
            )));
        }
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
        // Nothing is built in: the owner's own alert-fix profile.
        client
            .put_placement_profile(
                "fixes".into(),
                rocky_prism::PutPlacementProfileRequest {
                    label: "Fixes".into(),
                    entries: Vec::new(),
                },
                0,
            )
            .await
            .expect("profile");
        client
            .set_placement_actions(rocky_prism::SetPlacementActionsRequest {
                alert_fix: Some("fixes".into()),
                text_generation: None,
                role_profiles: None,
            })
            .await
            .expect("alert-fix profile");
        let t3 = FakeT3::default();
        t3.profiles.lock().expect("profiles").push("fixes".into());
        let ntfy_url = serve(ntfy.router()).await;
        let t3_url = serve(t3.router()).await;
        let cfg = Arc::new(
            Config::parse(
                &json!({
                    "push": {"url": ntfy_url, "topic": "prism-test"},
                    "cluster_machine": "david-server",
                    "machines": {"david-server": {"t3_url": t3_url}},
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

        async fn request(&self, id: &str, kind: &str, instruction: &str) {
            let key = self
                .client
                .list_alerts(AlertFilter::All)
                .await
                .expect("list")[0]
                .key
                .clone();
            self.client
                .request_alert_action(
                    AlertActionRequest {
                        request_id: id.into(),
                        alert: key,
                        kind: kind.into(),
                        instruction: instruction.into(),
                        requested_by: "david-phone".into(),
                    },
                    self.clock.load(Ordering::SeqCst),
                )
                .await
                .expect("request");
        }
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

        // fix without instruction: an investigation in the alert-fix profile.
        rig.request("r1", "fix", "").await;
        work.tick().await.expect("tick");
        let launches = rig.t3.launches.lock().expect("launches").clone();
        assert_eq!(launches.len(), 1);
        let launch = &launches[0];
        let expected_id = format!(
            "prism:{}",
            sha256_hex(&launch_key("investigate", "david-phone", "r1"))
        );
        assert_eq!(launch["clientRequestId"], expected_id);
        assert_eq!(launch["placementProfile"], "fixes");
        assert_eq!(launch["projectId"], "project-platform");
        assert_eq!(
            launch["workspaceStrategy"],
            json!({"type": "worktree", "baseRef": "origin/HEAD", "startFromOrigin": true})
        );
        let prompt = launch["message"].as_str().expect("prompt");
        assert!(prompt.starts_with("/prism\n"));
        assert!(prompt.contains(
            "Task: investigate\nTarget: the cluster (selfhosted-platform on david-server)."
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
        // re-claims it after the timeout, and T3 returns the same thread.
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
        let (first, _, _) = work
            .t3
            .fix_alert(&row, "restart the node", "david-phone", "r2", "fixes")
            .await
            .expect("launch");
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
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 3);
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

        // A fix on a profile T3 does not offer fails with the owner's text.
        rig.t3.profiles.lock().expect("profiles").clear();
        rig.request("r4", "fix", "anyway").await;
        next.tick().await.expect("tick");
        let failed = rig
            .client
            .alert_action("r4")
            .await
            .expect("get")
            .expect("r4");
        assert_eq!(
            failed.error,
            "The profile fixes is not available on david-server. Choose another profile."
        );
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
    async fn host_to_host_fenced_handoff_and_quickme_refresher() {
        use axum::{Json, Router, routing::get};
        let rig = rig().await;
        let host_a = "david-server";
        let host_b = "david-mb";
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
        let refreshes = Arc::new(AtomicI64::new(0));
        let quickme = serve(Router::new()
            .route("/oidc/token", axum::routing::post({
                let refreshes = Arc::clone(&refreshes);
                move || async move {
                    refreshes.fetch_add(1, Ordering::SeqCst);
                    Json(json!({"access_token":"fake-access","refresh_token":"fake-rotated","expires_in":86400}))
                }
            }))
            .route("/oidc/me", get(|| async { Json(json!({"sub":"owner"})) })))
            .await;
        let mut cfg = (*rig.cfg).clone();
        cfg.quickme_refresher = host_b.into();
        cfg.quickme_url = quickme;
        rig.client
            .set_mesh_leader(host_a, true, NOW)
            .await
            .expect("set initial mesh leader");
        rig.client
            .set_setting(
                crate::quickme::SESSION_SETTING,
                r#"{"refreshToken":"fake-refresh","subject":"owner"}"#,
                NOW,
            )
            .await
            .expect("QuickMe session");
        let cfg = Arc::new(cfg);
        let start = |name| {
            let mut work = rig.work(name);
            work.cfg = Arc::clone(&cfg);
            Leader::start_probing(
                work,
                Arc::new(|_| None),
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
        // Named QuickMe refresher (host_b) refreshes independently even while not leading.
        tokio::time::timeout(Duration::from_secs(5), async {
            while refreshes.load(Ordering::SeqCst) != 1 {
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
        })
        .await
        .expect("named refresher runs independently");

        // Graceful handoff host A -> host B: host A stops and acks, then host B starts.
        rig.client
            .set_mesh_leader(host_b, false, NOW + 10)
            .await
            .expect("switch to host B");
        leads(&leader_a, false).await;
        leads(&leader_b, true).await;
        marked(&rig.client, host_b).await;
        assert_eq!(refreshes.load(Ordering::SeqCst), 1);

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
        let leader = Leader::start(work, Arc::new(|_| None));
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
    async fn polling_and_webhooks_share_episodes_and_restarts_do_not_end_alerts() {
        use axum::{Json, Router, extract::OriginalUri, routing::get};
        use std::sync::Mutex;
        let mut rig = rig().await;
        let make_alert = |name| {
            json!({
                "labels": {"alertname": name, "severity": "critical"},
                "annotations": {"summary": "test alert"},
                "startsAt": "2026-11-21T10:00:00+00:00",
                "endsAt": "2026-11-21T10:05:00Z",
                "status": {"state": "active"},
            })
        };
        let active = Arc::new(Mutex::new(vec![
            make_alert("Pulled"),
            make_alert("WebhookFirst"),
        ]));
        let uptime = Arc::new(Mutex::new("2026-11-01T00:00:00Z".to_string()));
        let serve_am = |cluster_name: &'static str,
                        uptime: Arc<Mutex<String>>,
                        active: Arc<Mutex<Vec<Value>>>| async move {
            serve(
                Router::new()
                    .route(
                        "/api/v2/status",
                        get({
                            let uptime = Arc::clone(&uptime);
                            move || async move {
                                Json(json!({
                                    "uptime": uptime.lock().unwrap().as_str(),
                                    "cluster": {"name": cluster_name},
                                }))
                            }
                        }),
                    )
                    .route(
                        "/api/v2/alerts",
                        get({
                            let active = Arc::clone(&active);
                            move |OriginalUri(uri): OriginalUri| async move {
                                assert_eq!(
                                    uri.query(),
                                    Some("active=true&silenced=true&inhibited=true")
                                );
                                Json(active.lock().unwrap().clone())
                            }
                        }),
                    ),
            )
            .await
        };
        let am1 = serve_am("am-0", Arc::clone(&uptime), Arc::clone(&active)).await;
        let am2 = serve_am("am-1", Arc::clone(&uptime), Arc::clone(&active)).await;
        Arc::make_mut(&mut rig.cfg).alertmanager_urls = vec![am1, am2];
        let work = rig.work("prism-worker-0");
        rig.fire("WebhookFirst").await;
        work.reconcile().await.expect("initial pull");
        work.tick_alerts().await.expect("number and push");
        let alerts = rig
            .client
            .list_alerts(AlertFilter::Open)
            .await
            .expect("list");
        assert_eq!(alerts.len(), 2);
        assert!(alerts.iter().all(|a| a.id > 0));
        assert_eq!(rig.posts().len(), 2);
        async fn pulled_payload(client: &PrismClient) -> String {
            client
                .alert_rows()
                .await
                .expect("rows")
                .into_iter()
                .find(|row| row.alert().name() == "Pulled")
                .expect("pulled episode")
                .payload
        }
        let before = pulled_payload(&rig.client).await;
        active.lock().unwrap()[0]["endsAt"] = json!("2026-11-21T10:10:00Z");
        work.reconcile().await.expect("repeat pull");
        assert_eq!(pulled_payload(&rig.client).await, before);
        rig.fire("Pulled").await;
        work.tick_alerts().await.expect("skip duplicate pushes");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::All)
                .await
                .expect("list")
                .len(),
            2
        );
        assert_eq!(rig.posts().len(), 2);

        let previous = std::mem::take(&mut *active.lock().unwrap());
        *uptime.lock().unwrap() = chrono::DateTime::from_timestamp(NOW, 0)
            .unwrap()
            .to_rfc3339();
        work.reconcile().await.expect("mark missing during restart");
        rig.clock.fetch_add(600, Ordering::SeqCst);
        work.reconcile().await.expect("restart still untrusted");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::Open)
                .await
                .expect("open")
                .len(),
            2
        );
        let mut repopulated = previous.clone();
        repopulated[0]["startsAt"] = json!("2026-11-21T10:06:00Z");
        *active.lock().unwrap() = repopulated;
        work.reconcile()
            .await
            .expect("untrusted restart repopulates");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::All)
                .await
                .expect("list")
                .len(),
            2,
            "a repost during an Alertmanager restart keeps its existing open episode"
        );
        // Keep the new startsAt through the trust transition: once uptime
        // recovers, the ongoing episode must NOT split into a new one.
        rig.clock.fetch_add(3600, Ordering::SeqCst);
        work.reconcile()
            .await
            .expect("trusted after restart keeps episode");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::All)
                .await
                .expect("list")
                .len(),
            2,
            "recovering trust after a restart must not split an ongoing episode"
        );
        active.lock().unwrap().remove(0);
        work.reconcile().await.expect("mark missing after expiry");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::Open)
                .await
                .expect("grace")
                .len(),
            2
        );
        rig.clock.fetch_add(600, Ordering::SeqCst);
        work.reconcile().await.expect("end expired");
        work.tick_alerts().await.expect("push the end");
        let rows = rig
            .client
            .list_alerts(AlertFilter::All)
            .await
            .expect("list");
        assert_eq!(
            rows.iter().find(|r| r.name == "Pulled").unwrap().state,
            "gone"
        );
        assert_eq!(
            rows.iter()
                .find(|r| r.name == "WebhookFirst")
                .unwrap()
                .state,
            "open"
        );
        assert_eq!(rig.posts().len(), 3);
    }

    #[tokio::test]
    async fn per_replica_alertmanager_unions_and_guards_resolution() {
        use axum::{Json, Router, routing::get};
        use std::sync::Mutex;
        let mut rig = rig().await;
        let a1 = Arc::new(Mutex::new(vec![json!({
            "labels": {"alertname": "OnlyOnA", "severity": "warning"},
            "annotations": {"summary": "from replica A"},
            "startsAt": "2026-11-21T10:00:00.123Z",
            "endsAt": "2026-11-21T10:05:00Z",
            "status": {"state": "active"},
        })]));
        let a2 = Arc::new(Mutex::new(vec![json!({
            "labels": {"alertname": "OnlyOnB", "severity": "warning"},
            "annotations": {"summary": "from replica B"},
            "startsAt": "2026-11-21T10:00:00.123987654+00:00",
            "endsAt": "2026-11-21T10:05:00Z",
            "status": {"state": "active"},
        })]));
        let up1 = Arc::new(Mutex::new("2026-11-01T00:00:00Z".to_string()));
        let up2 = Arc::new(Mutex::new("2026-11-01T00:00:00Z".to_string()));
        let make_am = |cluster_name: &'static str,
                       alerts: Arc<Mutex<Vec<Value>>>,
                       uptime: Arc<Mutex<String>>| {
            Router::new()
                .route(
                    "/api/v2/status",
                    get(move || async move {
                        Json(json!({
                            "uptime": uptime.lock().unwrap().as_str(),
                            "cluster": {"name": cluster_name},
                        }))
                    }),
                )
                .route(
                    "/api/v2/alerts",
                    get(move || async move { Json(alerts.lock().unwrap().clone()) }),
                )
        };
        let url1 = serve(make_am("am-0", Arc::clone(&a1), Arc::clone(&up1))).await;
        let url2 = serve(make_am("am-1", Arc::clone(&a2), Arc::clone(&up2))).await;
        Arc::make_mut(&mut rig.cfg).alertmanager_urls = vec![url1, url2];
        let work = rig.work("prism-worker-0");
        work.reconcile().await.expect("union pull");
        let open = rig
            .client
            .list_alerts(AlertFilter::Open)
            .await
            .expect("open");
        assert_eq!(open.len(), 2, "unions alerts from both replicas");

        // Webhook with nanosecond precision for OnlyOnA must match the ms pull key.
        let wh = json!({"status": "firing", "alerts": [{
            "labels": {"alertname": "OnlyOnA", "severity": "warning"},
            "annotations": {"summary": "from replica A"},
            "startsAt": "2026-11-21T10:00:00.123456789+00:00",
            "endsAt": "0001-01-01T00:00:00Z",
        }]});
        rig.client
            .record_alert_webhook(wh.to_string().as_bytes(), NOW)
            .await
            .expect("webhook");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::All)
                .await
                .expect("all")
                .len(),
            2,
            "canonical startsAt deduplicates pull (ms) and webhook (ns)"
        );

        // If replica 2 is untrusted (restarted) and alerts disappear, end nothing.
        a1.lock().unwrap().clear();
        a2.lock().unwrap().clear();
        *up2.lock().unwrap() = chrono::DateTime::from_timestamp(NOW, 0)
            .unwrap()
            .to_rfc3339();
        work.reconcile().await.expect("mark missing");
        rig.clock.fetch_add(600, Ordering::SeqCst);
        work.reconcile()
            .await
            .expect("untrusted replica blocks end");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::Open)
                .await
                .expect("open")
                .len(),
            2,
            "an untrusted replica prevents ending any alert"
        );

        // Once both replicas are trusted, the absence grace period starts fresh
        // (incomplete/untrusted polls never count toward grace) and ends after grace.
        rig.clock.fetch_add(3600, Ordering::SeqCst);
        work.reconcile().await.expect("all trusted -> mark missing");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::Open)
                .await
                .expect("open")
                .len(),
            2,
            "grace period starts only once all replicas are trusted"
        );
        rig.clock.fetch_add(600, Ordering::SeqCst);
        work.reconcile().await.expect("all trusted -> end");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::Open)
                .await
                .expect("open")
                .len(),
            0
        );
    }

    #[tokio::test]
    async fn alertmanager_findings_5_6_7_8() {
        use axum::{Json, Router, http::StatusCode, routing::get};
        use std::sync::Mutex;
        let mut rig = rig().await;
        let alerts = Arc::new(Mutex::new(vec![json!({
            "labels": {"alertname": "DiskFull", "severity": "warning"},
            "annotations": {"summary": "disk full"},
            "startsAt": "2026-11-21T10:00:00Z",
            "endsAt": "2026-11-21T10:05:00Z",
            "status": {"state": "active"},
        })]));
        let fail = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let id2 = Arc::new(Mutex::new("am-1".to_string()));
        let make_am = |id: Arc<Mutex<String>>,
                       alerts: Arc<Mutex<Vec<Value>>>,
                       fail: Arc<std::sync::atomic::AtomicBool>| {
            Router::new()
                .route(
                    "/api/v2/status",
                    get({
                        let fail = Arc::clone(&fail);
                        move || {
                            let id = Arc::clone(&id);
                            let fail = Arc::clone(&fail);
                            async move {
                                if fail.load(Ordering::SeqCst) {
                                    return Err(StatusCode::INTERNAL_SERVER_ERROR);
                                }
                                Ok(Json(json!({
                                    "uptime": "2026-11-01T00:00:00Z",
                                    "cluster": {"name": id.lock().unwrap().as_str()},
                                })))
                            }
                        }
                    }),
                )
                .route(
                    "/api/v2/alerts",
                    get({
                        let fail = Arc::clone(&fail);
                        move || {
                            let alerts = Arc::clone(&alerts);
                            let fail = Arc::clone(&fail);
                            async move {
                                if fail.load(Ordering::SeqCst) {
                                    return Err(StatusCode::INTERNAL_SERVER_ERROR);
                                }
                                Ok(Json(alerts.lock().unwrap().clone()))
                            }
                        }
                    }),
                )
        };
        let url1 = serve(make_am(
            Arc::new(Mutex::new("am-0".into())),
            Arc::clone(&alerts),
            Arc::clone(&fail),
        ))
        .await;
        let url2 = serve(make_am(
            Arc::clone(&id2),
            Arc::clone(&alerts),
            Arc::clone(&fail),
        ))
        .await;
        Arc::make_mut(&mut rig.cfg).alertmanager_urls = vec![url1, url2];
        let work = rig.work("prism-worker-0");
        work.reconcile().await.expect("open DiskFull");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::Open)
                .await
                .unwrap()
                .len(),
            1
        );

        // Finding 5: resolved webhook is ignored when multi-replica pull is configured.
        let resolved_wh = json!({"status": "resolved", "alerts": [{
            "labels": {"alertname": "DiskFull", "severity": "warning"},
            "startsAt": "2026-11-21T10:00:00Z",
        }]});
        rig.client
            .record_alert_webhook_with_options(resolved_wh.to_string().as_bytes(), NOW + 10, true)
            .await
            .expect("webhook ignored");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::Open)
                .await
                .unwrap()
                .len(),
            1
        );

        // Finding 8: silenced alert keeps existing open episode open without opening a new one.
        *alerts.lock().unwrap() = vec![
            json!({
                "labels": {"alertname": "DiskFull", "severity": "warning"},
                "startsAt": "2026-11-21T10:00:00Z",
                "status": {"state": "suppressed"},
            }),
            json!({
                "labels": {"alertname": "SilencedNew", "severity": "warning"},
                "startsAt": "2026-11-21T10:01:00Z",
                "status": {"state": "suppressed"},
            }),
        ];
        work.reconcile().await.expect("silenced presence");
        rig.clock.fetch_add(600, Ordering::SeqCst);
        work.reconcile().await.expect("silenced stays open");
        let open = rig.client.list_alerts(AlertFilter::Open).await.unwrap();
        assert_eq!(open.len(), 1);
        assert_eq!(open[0].name, "DiskFull");

        // Finding 7: duplicate cluster.name prevents ending alerts.
        alerts.lock().unwrap().clear();
        *id2.lock().unwrap() = "am-0".into();
        work.reconcile().await.expect("dup id 1");
        rig.clock.fetch_add(600, Ordering::SeqCst);
        work.reconcile().await.expect("dup id 2");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::Open)
                .await
                .unwrap()
                .len(),
            1
        );

        // Finding 6: total failure resets missing_since so grace restarts fresh.
        *id2.lock().unwrap() = "am-1".into();
        work.reconcile().await.expect("mark missing");
        fail.store(true, Ordering::SeqCst);
        assert!(work.reconcile().await.is_err());
        fail.store(false, Ordering::SeqCst);
        rig.clock.fetch_add(600, Ordering::SeqCst);
        work.reconcile()
            .await
            .expect("grace restarted after total failure");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::Open)
                .await
                .unwrap()
                .len(),
            1
        );
        rig.clock.fetch_add(600, Ordering::SeqCst);
        work.reconcile().await.expect("ends after fresh grace");
        assert_eq!(
            rig.client
                .list_alerts(AlertFilter::Open)
                .await
                .unwrap()
                .len(),
            0
        );
    }

    /// The workers are gone: the phone runs its own requests in T3 with its
    /// own session, the config the leader published and the leader's code,
    /// and no worker runs them again once it is back.
    #[tokio::test]
    async fn a_device_runs_its_own_requests_while_the_workers_are_unreachable() {
        use crate::direct::{CONFIG_SETTING, DeviceSession, Direct, KIND_MCP, session_key};
        let rig = rig().await;
        let work = rig.work("prism-worker-0");
        rig.fire("NodeNotReady").await;
        work.tick().await.expect("tick");
        let posts = rig.posts().len();

        // The leader published the config without the workers' T3 URL.
        let t3_url = rig.cfg.machines["david-server"].t3_url.clone();
        let published = rig
            .client
            .get_setting(CONFIG_SETTING)
            .await
            .expect("get")
            .expect("published");
        assert!(!published.contains(&t3_url));
        assert!(published.contains("/srv/selfhosted-platform"));

        let clock = Arc::clone(&rig.clock);
        let now: Clock = Arc::new(move || clock.load(Ordering::SeqCst));
        // Without a session of its own the phone can't run anything.
        let refused = Direct::open(Arc::clone(&rig.client), "david-phone", Arc::clone(&now)).await;
        assert!(
            refused
                .err()
                .expect("no sessions")
                .contains("no T3 sessions")
        );

        // david-server registered the phone's MCP session.
        let session = DeviceSession {
            origin: t3_url.clone(),
            token: "t3-token".into(),
            environment_id: "env".into(),
            expires_at: NOW + 3600,
        };
        rig.client
            .set_setting(
                &session_key("david-phone", "david-server", KIND_MCP),
                &serde_json::to_string(&session).expect("json"),
                NOW,
            )
            .await
            .expect("session");
        let direct = Direct::open(Arc::clone(&rig.client), "david-phone", Arc::clone(&now))
            .await
            .expect("open");
        assert_eq!(direct.machines(), ["david-server"]);

        // A fix: the leader's launch, in full access, claimed by the phone.
        rig.request("r9", "fix", "").await;
        assert!(direct.alert_action("r9").await.expect("fix"));
        let launches = rig.t3.launches.lock().expect("launches").clone();
        assert_eq!(launches.len(), 1);
        assert_eq!(launches[0]["runtimeMode"], "full-access");
        assert_eq!(launches[0]["placementProfile"], "fixes");
        assert_eq!(launches[0]["projectId"], "project-platform");
        assert_eq!(
            launches[0]["clientRequestId"],
            format!(
                "prism:{}",
                sha256_hex(&launch_key("investigate", "david-phone", "r9"))
            )
        );
        let done = rig
            .client
            .alert_action("r9")
            .await
            .expect("get")
            .expect("r9");
        assert_eq!(done.claimed_by.as_deref(), Some("device:david-phone"));
        assert!(done.done_at.is_some());
        assert!(done.error.is_empty(), "{}", done.error);
        let agent = rig
            .client
            .get_agent(&done.thread_id)
            .await
            .expect("get")
            .expect("agent");
        assert_eq!(agent.host, "david-server");
        assert_eq!(agent.requested_by, "david-phone");
        assert!(
            !direct.alert_action("r9").await.expect("again"),
            "done once"
        );

        // An agent of its own, and stopping it.
        rig.client
            .request_agent("a1", "do", "", "clean up", "", "", "david-phone", NOW)
            .await
            .expect("request");
        assert!(direct.agent_request("a1").await.expect("agent"));
        let started = rig
            .client
            .request_outcome(rocky_prism::RequestTable::AgentRequests, "a1")
            .await
            .expect("get")
            .expect("a1");
        assert!(started.error.is_empty(), "{}", started.error);
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 2);
        rig.client
            .request_agent_stop("s1", &started.thread_id, "david-phone", NOW)
            .await
            .expect("stop");
        assert!(direct.agent_message("s1").await.expect("stop"));
        assert_eq!(rig.t3.interrupts.lock().expect("interrupts").len(), 1);

        // The device posted nothing; once the workers are back, their leader
        // runs none of it again, not even after the claim timeout.
        assert_eq!(rig.posts().len(), posts);
        rig.clock
            .fetch_add(CLAIM_TIMEOUT_SECS + 60, Ordering::SeqCst);
        work.tick().await.expect("tick");
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 2);
        assert_eq!(rig.t3.interrupts.lock().expect("interrupts").len(), 1);
        // A request the phone claimed but never finished stays its own.
        rig.request("r10", "fix", "").await;
        let at = rig.clock.load(Ordering::SeqCst);
        assert!(
            rig.client
                .claim_alert_action("r10", "device:david-phone", at, at - CLAIM_TIMEOUT_SECS)
                .await
                .expect("claim")
        );
        rig.clock
            .fetch_add(CLAIM_TIMEOUT_SECS + 60, Ordering::SeqCst);
        work.tick().await.expect("tick");
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 2);
    }

    /// The overlay's default is project "auto", which the leader picks with
    /// its text generation. A device has none (the published config leaves
    /// it out), so it must not claim such a request: claimed as
    /// `device:<name>` it ended in an error at best, and at worst stayed the
    /// device's own and never ran, since no worker takes a device's claim.
    #[tokio::test]
    async fn a_device_leaves_a_request_for_an_auto_project_to_the_workers() {
        use crate::direct::{DeviceSession, Direct, KIND_MCP, session_key};
        let rig = rig().await;
        let work = rig.work("prism-worker-0");
        work.tick().await.expect("tick");
        let t3_url = rig.cfg.machines["david-server"].t3_url.clone();
        let session = DeviceSession {
            origin: t3_url,
            token: "t3-token".into(),
            environment_id: "env".into(),
            expires_at: NOW + 3600,
        };
        rig.client
            .set_setting(
                &session_key("david-phone", "david-server", KIND_MCP),
                &serde_json::to_string(&session).expect("json"),
                NOW,
            )
            .await
            .expect("session");
        let clock = Arc::clone(&rig.clock);
        let now: Clock = Arc::new(move || clock.load(Ordering::SeqCst));
        let direct = Direct::open(Arc::clone(&rig.client), "david-phone", now)
            .await
            .expect("open");

        rig.client
            .request_agent(
                "a1",
                "do",
                "auto",
                "what is the uptime of david-server",
                "",
                "auto",
                "david-phone",
                NOW,
            )
            .await
            .expect("request");
        let why = direct
            .agent_request("a1")
            .await
            .expect_err("left to the workers");
        assert!(why.contains("waits for them"), "{why}");
        let waiting = rig
            .client
            .request_outcome(rocky_prism::RequestTable::AgentRequests, "a1")
            .await
            .expect("get")
            .expect("a1");
        assert_eq!(waiting.claimed_by, None, "the device did not claim it");
        assert_eq!(waiting.done_at, None);

        // The leader takes it on its next pass.
        work.tick().await.expect("tick");
        let ran = rig
            .client
            .request_outcome(rocky_prism::RequestTable::AgentRequests, "a1")
            .await
            .expect("get")
            .expect("a1");
        assert_eq!(ran.claimed_by.as_deref(), Some("prism-worker-0"));
        assert!(ran.done_at.is_some());

        // A request naming its project still runs on the device.
        rig.client
            .request_agent("a2", "do", "", "clean up", "", "", "david-phone", NOW)
            .await
            .expect("request");
        assert!(direct.agent_request("a2").await.expect("agent"));
    }

    // --- The `prism host` mesh --------------------------------------------

    /// david-server runs `prism host` with the rig's T3 (the same T3 the
    /// leader reaches): registered once, with a `/health` the test switches
    /// up and down, and probed once at the rig's clock ([`probe_hosts`]).
    async fn register_host(rig: &Rig) -> crate::testutil::FakeHealth {
        register_machine(rig, "david-server").await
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
            "david-server",
            crate::host::HostT3 {
                origin: rig.cfg.machines["david-server"].t3_url.clone(),
                mcp_token: Some("t3-token".into()),
                ..Default::default()
            },
        );
        let clock = Arc::clone(&rig.clock);
        work.now = Arc::new(move || clock.load(Ordering::SeqCst));
        work
    }

    async fn phone(rig: &Rig, grace: Duration) -> crate::direct::Direct {
        use crate::direct::{DeviceSession, Direct, KIND_MCP, session_key};
        let session = DeviceSession {
            origin: rig.cfg.machines["david-server"].t3_url.clone(),
            token: "t3-token".into(),
            environment_id: "env".into(),
            expires_at: NOW + 30 * 86_400,
        };
        rig.client
            .set_setting(
                &session_key("david-phone", "david-server", KIND_MCP),
                &serde_json::to_string(&session).expect("json"),
                NOW,
            )
            .await
            .expect("session");
        let clock = Arc::clone(&rig.clock);
        let now: Clock = Arc::new(move || clock.load(Ordering::SeqCst));
        Direct::open(Arc::clone(&rig.client), "david-phone", now)
            .await
            .expect("open")
            .with_host_grace(grace)
    }

    fn outcome(
        rig: &Rig,
        id: &str,
    ) -> impl std::future::Future<Output = rocky_prism::RequestOutcome> {
        let client = Arc::clone(&rig.client);
        let id = id.to_string();
        async move {
            client
                .request_outcome(rocky_prism::RequestTable::AgentRequests, &id)
                .await
                .expect("get")
                .expect("written")
        }
    }

    /// During an outage the phone reaches neither the workers nor the hosts
    /// (it syncs with the cluster only). A request it writes for a host
    /// machine is claimed `host:<machine>`; the phone runs it itself once
    /// the host didn't acknowledge it within the grace, at once when the
    /// host is down, and never when the host picked it up. Each runs once.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_phone_runs_a_hosts_request_during_an_outage_with_the_host_up_or_down() {
        let rig = rig().await;
        // The leader published its config, then the cluster went away.
        rig.work("prism-worker-0").tick().await.expect("tick");
        let health = register_host(&rig).await;
        let host = host_work(&rig);
        let request = |id: &'static str| {
            let client = Arc::clone(&rig.client);
            let at = rig.clock.load(Ordering::SeqCst);
            async move {
                client
                    .request_agent(
                        id,
                        "do",
                        "david-server",
                        "build it",
                        "",
                        "",
                        "david-phone",
                        at,
                    )
                    .await
                    .expect("request");
            }
        };

        // The host is up but never sees the row: the phone waits out the
        // grace, then runs it.
        let direct = phone(&rig, Duration::from_millis(600)).await;
        request("h1").await;
        assert_eq!(
            outcome(&rig, "h1").await.claimed_by.as_deref(),
            Some("host:david-server")
        );
        let started = std::time::Instant::now();
        assert!(direct.agent_request("h1").await.expect("taken over"));
        assert!(
            started.elapsed() >= Duration::from_millis(500),
            "it waited for the host"
        );
        let h1 = outcome(&rig, "h1").await;
        assert_eq!(h1.claimed_by.as_deref(), Some("device:david-phone"));
        assert!(h1.done_at.is_some() && h1.error.is_empty(), "{}", h1.error);
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 1);
        // The host sees it later: nothing left to run.
        assert_eq!(host.run_held().await.expect("host"), 0);

        // The host is up and picks it up within the grace: the phone leaves
        // it alone.
        let direct = phone(&rig, Duration::from_secs(20)).await;
        request("h2").await;
        // The host's request loop picks it up (acknowledges, then runs it)
        // while the phone waits.
        let racing = tokio::spawn({
            let host = host_work(&rig);
            async move {
                tokio::time::sleep(Duration::from_millis(300)).await;
                host.run_held().await.expect("host")
            }
        });
        assert!(!direct.agent_request("h2").await.expect("left to the host"));
        assert_eq!(racing.await.expect("ran"), 1);
        // Acknowledged and finished: nothing to run again.
        assert_eq!(host.run_held().await.expect("host"), 0);
        let h2 = outcome(&rig, "h2").await;
        assert_eq!(h2.claimed_by.as_deref(), Some("host:david-server"));
        assert!(h2.done_at.is_some());
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 2);

        // The host acknowledged h3, then went down before it finished: it
        // no longer answers the phone's probe, and the phone runs it
        // without waiting.
        request("h3").await;
        assert!(
            rig.client
                .acknowledge_held(
                    rocky_prism::RequestTable::AgentRequests,
                    "h3",
                    "host:david-server",
                    NOW,
                    NOW - CLAIM_TIMEOUT_SECS,
                )
                .await
                .expect("ack")
        );
        let direct = phone(&rig, Duration::from_secs(3600)).await;
        health.set(false);
        rig.clock
            .fetch_add(rocky_prism::HOST_STALE_SECS + 1, Ordering::SeqCst);
        let started = std::time::Instant::now();
        assert!(direct.agent_request("h3").await.expect("taken over"));
        assert!(
            started.elapsed() < Duration::from_secs(60),
            "it didn't wait out the grace"
        );
        let h3 = outcome(&rig, "h3").await;
        assert_eq!(h3.claimed_by.as_deref(), Some("device:david-phone"));
        assert!(h3.done_at.is_some());
        // One thread per request, three in all.
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 3);
        assert_eq!(rig.t3.distinct_threads(), 3);

        // A phone without a session with that machine leaves it waiting.
        health.set(true);
        assert_eq!(probe_hosts(&rig).await, 1);
        request("h4").await;
        rig.client
            .delete_setting(&crate::direct::session_key(
                "david-phone",
                "david-server",
                crate::direct::KIND_MCP,
            ))
            .await
            .expect("forget the session");
        rig.client
            .set_setting(
                &crate::direct::session_key("david-phone", "david-mm", crate::direct::KIND_MCP),
                &serde_json::to_string(&crate::direct::DeviceSession {
                    origin: "http://127.0.0.1:9".into(),
                    token: "t".into(),
                    environment_id: String::new(),
                    expires_at: NOW + 30 * 86_400,
                })
                .expect("json"),
                NOW,
            )
            .await
            .expect("session");
        let clock = Arc::clone(&rig.clock);
        let direct = crate::direct::Direct::open(
            Arc::clone(&rig.client),
            "david-phone",
            Arc::new(move || clock.load(Ordering::SeqCst)),
        )
        .await
        .expect("open")
        .with_host_grace(Duration::ZERO);
        let why = direct.agent_request("h4").await.expect_err("waits");
        assert!(why.contains("no T3 session with david-server"), "{why}");
        assert_eq!(
            outcome(&rig, "h4").await.claimed_by.as_deref(),
            Some("host:david-server")
        );
    }

    #[tokio::test]
    async fn a_phone_needs_failed_probes_and_rocky_silence_for_an_acknowledged_host_claim() {
        use rocky_prism::{HOST_STALE_SECS, RequestTable, host_claim};
        let rig = rig().await;
        rig.work("prism-worker-0")
            .tick()
            .await
            .expect("publish config");
        let health = register_host(&rig).await;
        let direct = phone(&rig, Duration::ZERO).await;
        let holder = host_claim("david-server");
        rig.client
            .request_agent(
                "acked",
                "do",
                "david-server",
                "x",
                "",
                "",
                "david-phone",
                NOW,
            )
            .await
            .expect("request");
        assert!(
            rig.client
                .acknowledge_held(RequestTable::AgentRequests, "acked", &holder, NOW + 1, NOW)
                .await
                .expect("host acknowledges before T3 launch")
        );
        rig.clock.store(NOW + HOST_STALE_SECS + 1, Ordering::SeqCst);
        set_host_health(
            &rig,
            "david-server",
            "http://david-server.invalid:7412/health",
        )
        .await;
        assert!(!direct.agent_request("acked").await.expect("unknown health"));
        let held = outcome(&rig, "acked").await;
        assert_eq!(held.claimed_by.as_deref(), Some(holder.as_str()));
        assert!(held.done_at.is_none());
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 0);

        health.set(false);
        set_host_health(&rig, "david-server", &health.url).await;
        assert!(
            direct
                .agent_request("acked")
                .await
                .expect("failed probes, Rocky silence")
        );
        let finished = outcome(&rig, "acked").await;
        assert_eq!(finished.claimed_by.as_deref(), Some("device:david-phone"));
        assert!(
            finished.done_at.is_some() && finished.error.is_empty(),
            "{finished:?}"
        );
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 1);
    }

    #[tokio::test]
    async fn a_missing_netbird_route_counts_as_down_only_with_a_working_netbird_route() {
        use crate::host::{Reach, note_round};
        use rocky_prism::{HOST_STALE_SECS, HostState, Probe};
        let rig = rig().await;
        let work = rig.work("prism-worker-0");
        let _health = register_host(&rig).await;
        let _other = register_machine(&rig, "david-mm").await;
        rig.client
            .request_agent(
                "removed",
                "do",
                "david-server",
                "x",
                "",
                "",
                "david-phone",
                NOW,
            )
            .await
            .expect("request");
        let no_route = ("david-server".into(), Reach::NoRoute { netbird: true });
        let answered = ("david-mm".into(), Reach::Probe(Probe::Answered));
        let at = |secs: i64| rig.clock.store(NOW + secs, Ordering::SeqCst);
        let first = HOST_STALE_SECS + 1;
        at(first);
        note_round(
            &rig.client,
            std::slice::from_ref(&no_route),
            true,
            NOW + first,
        );
        assert_eq!(rig.client.host_failing_since("david-server"), None);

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
            rig.client.host_state("david-server", NOW + next),
            HostState::Unknown
        );
        assert_eq!(
            outcome(&rig, "removed").await.claimed_by.as_deref(),
            Some("host:david-server")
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
            rig.client.host_failing_since("david-server"),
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
        let finished = outcome(&rig, "removed").await;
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
        work.tick().await.expect("tick");
        let _health = register_host(&rig).await;
        let host = host_work(&rig);

        // The cluster is healthy: the host runs a request of its own (as it
        // always does) and leaves the push for the leader.
        rig.client
            .request_agent("p1", "do", "david-server", "x", "", "", "david-phone", NOW)
            .await
            .expect("request");
        assert_eq!(host.run_held().await.expect("host"), 1);
        let p1 = outcome(&rig, "p1").await;
        assert!(rig.client.pushed_keys().await.expect("keys").is_empty());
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
        rig.client
            .request_agent(
                "p2",
                "do",
                "david-server",
                "y",
                "",
                "",
                "david-phone",
                NOW + 60,
            )
            .await
            .expect("request");
        rig.clock.fetch_add(60, Ordering::SeqCst);
        assert_eq!(host.run_held().await.expect("host"), 1);
        let p2 = outcome(&rig, "p2").await;
        // Meanwhile the host found an approval that closed again before the
        // leader was back: that push no longer holds.
        host.client
            .queue_push(
                &rocky_prism::Notification {
                    kind: "approval.pending".into(),
                    key: "approval.pending:gone".into(),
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
        assert!(keys.contains("approval.pending:gone"), "recorded unposted");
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
        rig.client
            .request_agent("w1", "do", "david-server", "x", "", "", "david-phone", NOW)
            .await
            .expect("request");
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
            outcome(&rig, "w1").await.claimed_by.as_deref(),
            Some("host:david-server")
        );

        // Ten minutes on, the host is alive but hasn't run it: a warning.
        at(rocky_prism::HOST_WAIT_ALERT_SECS);
        assert_eq!(probe_hosts(&rig).await, 1);
        work.tick().await.expect("tick");
        let alerts = open().await;
        assert_eq!(alerts.len(), 1, "{alerts:?}");
        assert_eq!(alerts[0].host, "david-server");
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
            outcome(&rig, "w1").await.claimed_by.as_deref(),
            Some("host:david-server"),
            "not down yet"
        );
        // Down counts from the first failed probe after the last answer.
        at(stopped + rocky_prism::HOST_STALE_SECS - 1);
        probe_hosts(&rig).await;
        work.tick().await.expect("tick");
        assert_eq!(
            outcome(&rig, "w1").await.claimed_by.as_deref(),
            Some("host:david-server"),
            "failing for less than HOST_STALE_SECS"
        );
        at(stopped + rocky_prism::HOST_STALE_SECS);
        probe_hosts(&rig).await;
        work.tick().await.expect("tick");
        let w1 = outcome(&rig, "w1").await;
        assert_eq!(w1.claimed_by.as_deref(), Some("prism-worker-0"));
        assert!(w1.done_at.is_some());
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 1);
        work.tick().await.expect("tick");
        assert!(open().await.is_empty(), "resolved");
        // New requests for it are the leader's from the start.
        rig.client
            .request_agent(
                "w2",
                "do",
                "david-server",
                "x",
                "",
                "",
                "david-phone",
                NOW + 2000,
            )
            .await
            .expect("request");
        assert_eq!(outcome(&rig, "w2").await.claimed_by, None);

        // Down for an hour: the leader marks it down, once.
        assert_eq!(
            rig.client
                .host_down_since("david-server")
                .await
                .expect("mark"),
            None
        );
        at(stopped + 3600);
        probe_hosts(&rig).await;
        work.tick().await.expect("tick");
        assert_eq!(
            rig.client
                .host_down_since("david-server")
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
        // Another host answers: this replica's view works, and david-server
        // alone is gone. Forgotten, no longer a mesh peer.
        let _other = register_machine(&rig, "david-mm").await;
        work.tick().await.expect("tick");
        let hosts: Vec<String> = rig
            .client
            .hosts()
            .await
            .expect("hosts")
            .into_iter()
            .map(|h| h.machine)
            .collect();
        assert_eq!(hosts, ["david-mm"]);
        assert_eq!(
            rig.client
                .host_down_since("david-server")
                .await
                .expect("mark"),
            None
        );
    }

    /// A held request whose run keeps failing (a storage error, say) is
    /// tried again each claim timeout, then finished as failed with the
    /// error after HOST_RUN_RETRIES retries, so the host stops rewriting it.
    #[tokio::test]
    async fn a_held_request_that_keeps_failing_is_finished_as_failed() {
        use crate::host::HOST_RUN_RETRIES;
        use rocky_prism::{RequestTable, host_claim};
        let rig = rig().await;
        let _health = register_host(&rig).await;
        let host = host_work(&rig);
        rig.client
            .request_agent("f1", "do", "david-server", "x", "", "", "david-phone", NOW)
            .await
            .expect("request");
        let claim = host_claim("david-server");
        for _ in 0..HOST_RUN_RETRIES {
            let line = host
                .run_failed(RequestTable::AgentRequests, "f1", &claim, NOW, "disk full")
                .await;
            assert_eq!(line, "request:f1: disk full");
            let o = outcome(&rig, "f1").await;
            assert_eq!(o.done_at, None);
            assert_eq!(o.claimed_by.as_deref(), Some(claim.as_str()));
        }
        let line = host
            .run_failed(
                RequestTable::AgentRequests,
                "f1",
                &claim,
                NOW + 60,
                "disk full",
            )
            .await;
        assert_eq!(line, "request:f1: disk full; gave up after 7 tries");
        let o = outcome(&rig, "f1").await;
        assert_eq!(o.done_at, Some(NOW + 60));
        assert_eq!(
            o.error,
            "disk full (prism host on david-server gave up after 7 tries)"
        );
        assert!(
            rig.client
                .held_requests(RequestTable::AgentRequests, &claim)
                .await
                .expect("held")
                .is_empty()
        );
        assert_eq!(host.run_held().await.expect("run"), 0);
    }

    #[tokio::test]
    async fn an_unknown_host_is_forgotten_after_thirty_days_if_another_answers() {
        let rig = rig().await;
        let work = rig.work("prism-worker-0");
        let at = |secs: i64| rig.clock.store(NOW + secs, Ordering::SeqCst);
        let _health = register_host(&rig).await;
        let other = register_machine(&rig, "david-mm").await;
        rig.client
            .request_agent("u1", "do", "david-server", "x", "", "", "david-phone", NOW)
            .await
            .expect("request");
        set_host_health(
            &rig,
            "david-server",
            "http://david-server.invalid:7412/health",
        )
        .await;
        for secs in [60, 121, 7200] {
            at(secs);
            assert_eq!(probe_hosts(&rig).await, 1);
            work.tick().await.expect("tick");
            let state = rig.client.host_state("david-server", NOW + secs);
            assert_ne!(state, rocky_prism::HostState::Down, "at {secs}");
            assert_eq!(
                outcome(&rig, "u1").await.claimed_by.as_deref(),
                Some("host:david-server"),
            );
        }
        assert_eq!(
            rig.client
                .host_down_since("david-server")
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
                "david-server",
                NOW + before + rocky_prism::HOST_STALE_SECS + 1
            ),
            rocky_prism::HostState::Unknown
        );
        let hosts = rig.client.hosts().await.expect("hosts");
        assert_eq!(hosts.len(), 1);
        assert_eq!(hosts[0].machine, "david-mm");
        assert_eq!(
            rig.client
                .host_down_since("david-server")
                .await
                .expect("mark"),
            None
        );
        let finished = outcome(&rig, "u1").await;
        assert!(
            finished.done_at.is_some() && finished.error.is_empty(),
            "{finished:?}"
        );
        assert_eq!(rig.t3.launches.lock().expect("launches").len(), 1);
    }
}
