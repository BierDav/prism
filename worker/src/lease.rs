//! Leader election through a Kubernetes `coordination.k8s.io/v1` Lease, the
//! pattern of the Go elector (`leader.go`) without Postgres.
//!
//! The leader renews every `renew`; another worker takes over once the
//! lease is `ttl` old. The leader stops leading when it has not renewed for
//! `ttl - margin` by its own monotonic clock, so it has stopped before anyone
//! else can take over. Outside a cluster (no service-account token) the
//! worker always leads.
//!
//! Only a worker whose replica can serve the leader's work campaigns
//! (`Eligibility`): an incomplete replica (one still importing, or a node
//! whose author log forked) gives the lease up and never takes it, and one
//! whose state isn't known yet takes it only after it has been left for
//! `ttl` beyond its expiry, so a worker known to be ready wins it first.

use chrono::{DateTime, SecondsFormat, Utc};
use serde_json::{Value, json};
use std::time::Duration;
use tokio::sync::watch;
use tokio::time::Instant;

const SA_DIR: &str = "/var/run/secrets/kubernetes.io/serviceaccount";

pub use crate::health::Eligibility;

#[derive(Clone, Debug)]
pub struct LeaseConfig {
    /// e.g. https://kubernetes.default.svc:443
    pub api: String,
    pub namespace: String,
    pub name: String,
    pub identity: String,
    /// Read on every request: projected tokens rotate.
    pub token_path: String,
    /// The cluster CA; None for plain HTTP (tests).
    pub ca_path: Option<String>,
    pub ttl: Duration,
    pub renew: Duration,
    pub margin: Duration,
}

impl LeaseConfig {
    /// The in-cluster lease, or None outside a cluster. `PRISM_LEADER_LEASE`
    /// names it (default prism-worker-leader) and `PRISM_LEADER_NAMESPACE`
    /// its namespace (default: the pod's own).
    pub fn from_env(identity: &str) -> Option<Self> {
        let host = std::env::var("KUBERNETES_SERVICE_HOST").ok()?;
        let token_path = format!("{SA_DIR}/token");
        if !std::path::Path::new(&token_path).exists() {
            return None;
        }
        let port = std::env::var("KUBERNETES_SERVICE_PORT").unwrap_or_else(|_| "443".into());
        let host = if host.contains(':') {
            format!("[{host}]")
        } else {
            host
        };
        let namespace = std::env::var("PRISM_LEADER_NAMESPACE")
            .ok()
            .filter(|n| !n.is_empty())
            .or_else(|| {
                std::fs::read_to_string(format!("{SA_DIR}/namespace"))
                    .ok()
                    .map(|n| n.trim().to_string())
            })
            .unwrap_or_else(|| "default".into());
        Some(Self {
            api: format!("https://{host}:{port}"),
            namespace,
            name: std::env::var("PRISM_LEADER_LEASE")
                .ok()
                .filter(|n| !n.is_empty())
                .unwrap_or_else(|| "prism-worker-leader".into()),
            identity: identity.to_string(),
            token_path,
            ca_path: Some(format!("{SA_DIR}/ca.crt")),
            ttl: Duration::from_secs(15),
            renew: Duration::from_secs(3),
            margin: Duration::from_secs(5),
        })
    }
}

pub struct LeaseClient {
    cfg: LeaseConfig,
    http: reqwest::Client,
}

fn micro_time(t: DateTime<Utc>) -> String {
    t.to_rfc3339_opts(SecondsFormat::Micros, true)
}

impl LeaseClient {
    pub fn new(cfg: LeaseConfig) -> Result<Self, String> {
        let mut builder = reqwest::Client::builder();
        if let Some(ca) = &cfg.ca_path {
            let pem = std::fs::read(ca).map_err(|err| format!("{ca}: {err}"))?;
            let cert = reqwest::Certificate::from_pem(&pem).map_err(|err| err.to_string())?;
            builder = builder.add_root_certificate(cert);
        }
        Ok(Self {
            http: builder.build().map_err(|err| err.to_string())?,
            cfg,
        })
    }

    fn url(&self, named: bool) -> String {
        let base = format!(
            "{}/apis/coordination.k8s.io/v1/namespaces/{}/leases",
            self.cfg.api.trim_end_matches('/'),
            self.cfg.namespace
        );
        if named {
            format!("{base}/{}", self.cfg.name)
        } else {
            base
        }
    }

    fn token(&self) -> Result<String, String> {
        std::fs::read_to_string(&self.cfg.token_path)
            .map(|t| t.trim().to_string())
            .map_err(|err| format!("service account token: {err}"))
    }

    async fn send(&self, req: reqwest::RequestBuilder) -> Result<(u16, Value), String> {
        let resp = req
            .bearer_auth(self.token()?)
            .timeout(self.cfg.renew)
            .send()
            .await
            .map_err(|err| err.to_string())?;
        let status = resp.status().as_u16();
        let body = resp.json::<Value>().await.unwrap_or(Value::Null);
        Ok((status, body))
    }

    /// Takes or renews the lease. `Ok(Some(generation))` when this worker
    /// holds it now (`generation = leaseTransitions + 1`), `Ok(None)` when
    /// another worker holds it.
    pub async fn acquire(&self) -> Result<Option<u64>, String> {
        self.acquire_with_patience(Duration::ZERO).await
    }

    /// Like `acquire`, but someone else's lease, or a released one, counts
    /// as held until `patience` past its expiry.
    pub async fn acquire_with_patience(&self, patience: Duration) -> Result<Option<u64>, String> {
        let now = Utc::now();
        let ttl_secs = self.cfg.ttl.as_secs().max(1) as i64;
        let (status, mut lease) = self.send(self.http.get(self.url(true))).await?;
        if status == 404 {
            let body = json!({
                "apiVersion": "coordination.k8s.io/v1",
                "kind": "Lease",
                "metadata": {"name": self.cfg.name, "namespace": self.cfg.namespace},
                "spec": {
                    "holderIdentity": self.cfg.identity,
                    "leaseDurationSeconds": ttl_secs,
                    "acquireTime": micro_time(now),
                    "renewTime": micro_time(now),
                    "leaseTransitions": 0,
                },
            });
            let (status, _) = self
                .send(self.http.post(self.url(false)).json(&body))
                .await?;
            return match status {
                200..=299 => Ok(Some(1)),
                409 => Ok(None), // Another worker created it first.
                s => Err(format!("creating the lease: HTTP {s}")),
            };
        }
        if !(200..300).contains(&status) {
            return Err(format!("reading the lease: HTTP {status}"));
        }
        let spec = lease.get("spec").cloned().unwrap_or(Value::Null);
        let holder = spec
            .get("holderIdentity")
            .and_then(Value::as_str)
            .unwrap_or("");
        let duration = spec
            .get("leaseDurationSeconds")
            .and_then(Value::as_i64)
            .unwrap_or(ttl_secs);
        let renewed = spec
            .get("renewTime")
            .and_then(Value::as_str)
            .and_then(|t| DateTime::parse_from_rfc3339(t).ok())
            .map(|t| t.with_timezone(&Utc));
        let ours = holder == self.cfg.identity;
        let patience = chrono::Duration::from_std(patience).unwrap_or(chrono::Duration::MAX);
        let live = |extra: chrono::Duration| {
            renewed.is_some_and(|t| t + chrono::Duration::seconds(duration) + extra > now)
        };
        if !ours && !holder.is_empty() && live(chrono::Duration::zero()) {
            return Ok(None);
        }
        if !ours && !patience.is_zero() && live(patience) {
            return Ok(None);
        }
        let transitions = spec
            .get("leaseTransitions")
            .and_then(Value::as_i64)
            .unwrap_or(0)
            .max(0);
        let next_transitions = if ours { transitions } else { transitions + 1 };
        let generation = (next_transitions + 1) as u64;
        let mut new_spec = spec.as_object().cloned().unwrap_or_default();
        new_spec.insert("holderIdentity".into(), self.cfg.identity.clone().into());
        new_spec.insert("leaseDurationSeconds".into(), ttl_secs.into());
        new_spec.insert("renewTime".into(), micro_time(now).into());
        if !ours {
            new_spec.insert("acquireTime".into(), micro_time(now).into());
            new_spec.insert("leaseTransitions".into(), next_transitions.into());
        }
        lease["spec"] = Value::Object(new_spec);
        // metadata.resourceVersion stays: a concurrent update answers 409.
        let (status, _) = self
            .send(self.http.put(self.url(true)).json(&lease))
            .await?;
        match status {
            200..=299 => Ok(Some(generation)),
            409 => Ok(None),
            s => Err(format!("updating the lease: HTTP {s}")),
        }
    }

    /// Gives the lease up at once, so another worker need not wait for it to expire.
    pub async fn release(&self) -> Result<(), String> {
        let (status, mut lease) = self.send(self.http.get(self.url(true))).await?;
        if !(200..300).contains(&status) {
            return Ok(());
        }
        if lease
            .pointer("/spec/holderIdentity")
            .and_then(Value::as_str)
            != Some(self.cfg.identity.as_str())
        {
            return Ok(());
        }
        lease["spec"]["holderIdentity"] = Value::Null;
        lease["spec"]["leaseDurationSeconds"] = 1.into();
        lease["spec"]["renewTime"] = micro_time(Utc::now()).into();
        let (status, _) = self
            .send(self.http.put(self.url(true)).json(&lease))
            .await?;
        if (200..300).contains(&status) || status == 409 {
            Ok(())
        } else {
            Err(format!("releasing the lease: HTTP {status}"))
        }
    }
}

/// Campaigns until `stop` turns true, publishing this worker's active Lease
/// generation (`Some(gen)` while leading, `None` otherwise), while `eligible`
/// allows it and mesh leadership is off.
pub async fn campaign(
    client: LeaseClient,
    leading: watch::Sender<Option<u64>>,
    eligible: watch::Receiver<Eligibility>,
    stop: watch::Receiver<bool>,
) {
    campaign_with_mesh_switch(client, None, None, leading, eligible, stop).await
}

/// Like `campaign`, but re-reads `mesh.leader` / `mesh.idle` from `prism`
/// each round:
/// - Keeps holding and renewing the Lease when `mesh.leader` names a host and
///   stops all leader work. When the Lease led the previous epoch, it waits
///   for `leader_idle` and writes `mesh.idle`; any other handoff is acked by
///   the host that led before.
/// - On a newly acquired Lease, waits one round for Rocky sync before
///   re-reading the switch and starting any leader work.
/// - Fails closed on any read error (no leader work).
pub async fn campaign_with_mesh_switch(
    client: LeaseClient,
    prism: Option<std::sync::Arc<rocky_prism::PrismClient>>,
    mut leader_idle: Option<watch::Receiver<bool>>,
    leading: watch::Sender<Option<u64>>,
    mut eligible: watch::Receiver<Eligibility>,
    mut stop: watch::Receiver<bool>,
) {
    let cfg = client.cfg.clone();
    let mut valid_until: Option<Instant> = None;
    // The Lease generation this worker holds, whether or not it leads.
    let mut held: Option<u64> = None;
    let mut synced_for_lease = false;
    let mut ticker = tokio::time::interval(cfg.renew);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let step_down = |leading: &watch::Sender<Option<u64>>, reason: &str| {
        if leading.borrow().is_some() {
            eprintln!("prism-worker: stopped leading ({reason})");
            leading.send_replace(None);
        }
    };
    let lead = |leading: &watch::Sender<Option<u64>>, generation: u64| {
        if *leading.borrow() != Some(generation) {
            eprintln!(
                "prism-worker: leading as {} (generation {generation})",
                cfg.identity
            );
            leading.send_replace(Some(generation));
        }
    };
    let mut watching = true;
    loop {
        let expiry = match valid_until {
            Some(until) if held.is_some() => Some(until),
            _ => None,
        };
        tokio::select! {
            _ = ticker.tick() => {}
            _ = stop.wait_for(|s| *s) => break,
            changed = eligible.changed(), if watching => {
                // Its sender gone, eligibility stays as it last was.
                watching = changed.is_ok();
            }
            // Stop at once when the lease may no longer be ours.
            _ = async { tokio::time::sleep_until(expiry.unwrap_or_else(Instant::now)).await }, if expiry.is_some() => {
                held = None;
                synced_for_lease = false;
                step_down(&leading, "the lease could not be renewed in time");
                continue;
            }
        }
        let eligibility = *eligible.borrow_and_update();
        if eligibility == Eligibility::Incomplete {
            if held.is_some() {
                held = None;
                synced_for_lease = false;
                step_down(&leading, "this replica is incomplete");
                valid_until = None;
                if let Err(err) = client.release().await {
                    eprintln!("prism-worker: could not release the leader lease: {err}");
                }
            }
            continue;
        }
        // Not known to be ready: keep a lease it holds, take a free one only
        // once a ready worker had time to.
        let patience = if eligibility == Eligibility::Unknown && held.is_none() {
            cfg.ttl
        } else {
            Duration::ZERO
        };
        let started = Instant::now();
        // A renewal that would end after the lease could be valid cannot keep it.
        let deadline = match valid_until {
            Some(until) if held.is_some() => {
                until.saturating_duration_since(started).min(cfg.renew)
            }
            _ => cfg.renew,
        };
        match tokio::time::timeout(deadline, client.acquire_with_patience(patience)).await {
            Ok(Ok(Some(generation))) => {
                valid_until = Some(started + cfg.ttl.saturating_sub(cfg.margin));
                if held != Some(generation) {
                    if held.is_some() {
                        // A new generation is a new Lease: leader work of the
                        // old one stops before anything else.
                        step_down(&leading, "the lease changed generation");
                    }
                    held = Some(generation);
                    synced_for_lease = prism.is_none();
                }
            }
            Ok(Ok(None)) => {
                held = None;
                synced_for_lease = false;
                step_down(&leading, "another worker holds the lease");
            }
            Ok(Err(err)) => eprintln!("prism-worker: could not renew the leader lease: {err}"),
            Err(_) => eprintln!("prism-worker: renewing the leader lease timed out"),
        }
        if held.is_some() && valid_until.is_none_or(|until| Instant::now() >= until) {
            held = None;
            synced_for_lease = false;
            step_down(&leading, "the lease could not be renewed in time");
        }
        let Some(generation) = held else {
            continue;
        };
        let Some(prism) = &prism else {
            lead(&leading, generation);
            continue;
        };
        if !synced_for_lease {
            // Newly acquired Lease: complete one sync round with Rocky peers
            // before re-reading the switch and doing any leader work.
            synced_for_lease = true;
            continue;
        }
        match prism.mesh_leader_state().await {
            Ok(state) if state.leader == rocky_prism::MESH_LEADER_LEASE => {
                if state.epoch_acked() {
                    lead(&leading, generation);
                } else {
                    step_down(&leading, "waiting for previous leader idle ack");
                }
            }
            Ok(state) => {
                // Keep holding and renewing the Lease and stop leader work.
                // Only when the Lease led the previous epoch is the handoff
                // ours to acknowledge; a host-to-host switch is the old
                // host's.
                step_down(&leading, "mesh.leader is not lease");
                if !state.should_ack(rocky_prism::MESH_LEADER_LEASE) {
                    continue;
                }
                if let Some(idle) = &mut leader_idle {
                    tokio::select! {
                        _ = idle.wait_for(|&is_idle| is_idle) => {}
                        _ = stop.wait_for(|s| *s) => break,
                    }
                }
                if let Err(err) = prism
                    .ack_mesh_idle(state.epoch, &cfg.identity, Utc::now().timestamp())
                    .await
                {
                    eprintln!(
                        "prism-worker: could not write mesh.idle ack for epoch {}: {err}",
                        state.epoch
                    );
                }
            }
            Err(err) => {
                // Fail closed on any read error: do no leader work.
                eprintln!("prism-worker: reading mesh.leader failed: {err}");
                step_down(&leading, "failed to read mesh.leader");
            }
        }
    }
    if held.is_some() {
        leading.send_replace(None);
        if let Err(err) = client.release().await {
            eprintln!("prism-worker: could not release the leader lease: {err}");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testutil::{FakeLeases, serve};

    fn config(api: &str, token: &std::path::Path, identity: &str) -> LeaseConfig {
        LeaseConfig {
            api: api.into(),
            namespace: "monitoring".into(),
            name: "prism-worker-leader".into(),
            identity: identity.into(),
            token_path: token.display().to_string(),
            ca_path: None,
            ttl: Duration::from_secs(2),
            renew: Duration::from_millis(150),
            margin: Duration::from_millis(500),
        }
    }

    struct Candidate {
        leading: watch::Receiver<Option<u64>>,
        stop: watch::Sender<bool>,
        eligible: watch::Sender<Eligibility>,
        task: tokio::task::JoinHandle<()>,
    }

    fn start(cfg: LeaseConfig) -> Candidate {
        start_as(cfg, Eligibility::Ready)
    }

    fn start_as(cfg: LeaseConfig, eligibility: Eligibility) -> Candidate {
        let (leading_tx, leading) = watch::channel(None);
        let (stop, stop_rx) = watch::channel(false);
        let (eligible, eligible_rx) = watch::channel(eligibility);
        let client = LeaseClient::new(cfg).expect("client");
        let task = tokio::spawn(campaign(client, leading_tx, eligible_rx, stop_rx));
        Candidate {
            leading,
            stop,
            eligible,
            task,
        }
    }

    async fn rig() -> (FakeLeases, String, tempfile::TempDir, std::path::PathBuf) {
        let fake = FakeLeases::default();
        let api = serve(fake.router()).await;
        let dir = tempfile::tempdir().expect("tempdir");
        let token = dir.path().join("token");
        std::fs::write(&token, "sa-token").expect("token");
        (fake, api, dir, token)
    }

    #[tokio::test]
    async fn an_incomplete_worker_never_takes_the_lease() {
        let (fake, api, _dir, token) = rig().await;
        let a = start_as(
            config(&api, &token, "prism-worker-1"),
            Eligibility::Incomplete,
        );
        tokio::time::sleep(Duration::from_millis(800)).await;
        assert!(a.leading.borrow().is_none());
        assert_eq!(fake.holder(), None, "it never created or took the lease");
        a.stop.send_replace(true);
        a.task.await.expect("stopped");
    }

    #[tokio::test]
    async fn a_leader_whose_replica_turns_incomplete_hands_over_at_once() {
        let (fake, api, _dir, token) = rig().await;
        let mut a = start(config(&api, &token, "prism-worker-1"));
        becomes(&mut a.leading, true, Duration::from_secs(2)).await;
        let mut b = start(config(&api, &token, "prism-worker-2"));
        a.eligible.send_replace(Eligibility::Incomplete);
        becomes(&mut a.leading, false, Duration::from_millis(500)).await;
        // Released, not left to expire (2 s): B takes over at its next tick.
        becomes(&mut b.leading, true, Duration::from_millis(1000)).await;
        assert_eq!(fake.holder().as_deref(), Some("prism-worker-2"));
        // Ready again, A doesn't take a live lease back.
        a.eligible.send_replace(Eligibility::Ready);
        tokio::time::sleep(Duration::from_millis(500)).await;
        assert!(a.leading.borrow().is_none());
        for c in [a, b] {
            c.stop.send_replace(true);
            c.task.await.expect("stopped");
        }
    }

    #[tokio::test]
    async fn an_unknown_worker_stands_back_for_a_ready_one() {
        let (fake, api, _dir, token) = rig().await;
        // A ready worker leads, then releases: an unknown one waits while
        // a ready one takes the free lease.
        let mut first = start(config(&api, &token, "prism-worker-0"));
        becomes(&mut first.leading, true, Duration::from_secs(2)).await;
        let unknown = start_as(config(&api, &token, "prism-worker-1"), Eligibility::Unknown);
        first.stop.send_replace(true);
        first.task.await.expect("stopped");
        let mut ready = start(config(&api, &token, "prism-worker-2"));
        becomes(&mut ready.leading, true, Duration::from_secs(1)).await;
        assert!(unknown.leading.borrow().is_none());
        // Alone, the unknown worker takes the lease once it has been left
        // for ttl (2 s) past its expiry.
        ready.stop.send_replace(true);
        ready.task.await.expect("stopped");
        let left = tokio::time::Instant::now();
        let mut unknown = unknown;
        becomes(&mut unknown.leading, true, Duration::from_secs(5)).await;
        assert!(
            left.elapsed() >= Duration::from_millis(1800),
            "took it after {:?}",
            left.elapsed()
        );
        assert_eq!(fake.holder().as_deref(), Some("prism-worker-1"));
        unknown.stop.send_replace(true);
        unknown.task.await.expect("stopped");
    }

    async fn becomes(rx: &mut watch::Receiver<Option<u64>>, want: bool, within: Duration) {
        tokio::time::timeout(within, rx.wait_for(|l| l.is_some() == want))
            .await
            .unwrap_or_else(|_| panic!("leading did not become {want} within {within:?}"))
            .expect("campaign alive");
    }

    #[tokio::test]
    async fn one_worker_leads_and_hands_over_on_release() {
        let fake = FakeLeases::default();
        let api = serve(fake.router()).await;
        let dir = tempfile::tempdir().expect("tempdir");
        let token = dir.path().join("token");
        std::fs::write(&token, "sa-token\n").expect("token");

        let mut a = start(config(&api, &token, "prism-worker-0"));
        becomes(&mut a.leading, true, Duration::from_secs(2)).await;
        let gen_a = *a.leading.borrow();
        let mut b = start(config(&api, &token, "prism-worker-1"));
        tokio::time::sleep(Duration::from_millis(500)).await;
        assert_eq!(gen_a, Some(1));
        assert!(b.leading.borrow().is_none(), "only one worker leads");
        assert_eq!(fake.holder().as_deref(), Some("prism-worker-0"));

        // A shuts down and releases: B takes over well before the lease expires.
        a.stop.send_replace(true);
        a.task.await.expect("a stopped");
        assert!(a.leading.borrow().is_none());
        becomes(&mut b.leading, true, Duration::from_millis(1000)).await;
        assert_eq!(*b.leading.borrow(), Some(2));
        assert_eq!(fake.holder().as_deref(), Some("prism-worker-1"));
        let transitions =
            fake.lease.lock().expect("lease").as_ref().expect("lease")["spec"]["leaseTransitions"]
                .as_i64();
        assert_eq!(transitions, Some(1));
        b.stop.send_replace(true);
        b.task.await.expect("b stopped");
    }

    #[tokio::test]
    async fn losing_the_lease_stops_leading_promptly() {
        let fake = FakeLeases::default();
        let api = serve(fake.router()).await;
        let dir = tempfile::tempdir().expect("tempdir");
        let token = dir.path().join("token");
        std::fs::write(&token, "sa-token").expect("token");

        let mut a = start(config(&api, &token, "prism-worker-0"));
        becomes(&mut a.leading, true, Duration::from_secs(2)).await;
        // Another holder took it: A notices at its next renewal.
        fake.steal("prism-worker-9");
        becomes(&mut a.leading, false, Duration::from_millis(500)).await;
        a.stop.send_replace(true);
        a.task.await.expect("stopped");
        assert_eq!(
            fake.holder().as_deref(),
            Some("prism-worker-9"),
            "a non-holder releases nothing"
        );

        // The API goes away: A stops by its own clock, before the lease expires.
        *fake.lease.lock().expect("lease") = None;
        let mut a = start(config(&api, &token, "prism-worker-0"));
        becomes(&mut a.leading, true, Duration::from_secs(2)).await;
        let lost = tokio::time::Instant::now();
        *fake.broken.lock().expect("broken") = true;
        becomes(&mut a.leading, false, Duration::from_secs(2)).await;
        // It aims to stop `margin` before the lease expires; under a loaded
        // build machine the timers run late, so the test holds it only to the
        // invariant that matters: stopped before the lease (2s) could expire.
        assert!(
            lost.elapsed() < Duration::from_secs(2),
            "stopped after {:?}, the lease lasts 2s",
            lost.elapsed()
        );
        a.stop.send_replace(true);
        a.task.await.expect("stopped");
    }

    /// Review 4: a host A -> host B handoff while the Lease campaign runs.
    /// Only host A, the previous leader, may ack epoch 2; the Lease holder
    /// (which led no earlier than epoch 0) must not, or host B would start
    /// while host A still works.
    #[tokio::test]
    async fn host_to_host_handoff_is_acked_by_the_old_host_not_the_lease() {
        use crate::mesh::{Election, Health, Timing};
        let (_fake, api, _dir, token) = rig().await;
        let prism_dir = tempfile::tempdir().expect("prism_dir");
        let prism = std::sync::Arc::new(
            rocky_prism::PrismClient::open_or_create(prism_dir.path().display().to_string(), None)
                .await
                .expect("prism"),
        );
        let node = prism.node().await.expect("node");
        for machine in ["host-a", "host-b"] {
            let entry = rocky_prism::HostEntry {
                machine: machine.into(),
                node: node.clone(),
                contact: "rocky://peer/test".into(),
                health: "http://100.64.0.1:7412/health".into(),
                runs_requests: true,
                registered_at: 1000,
                ..Default::default()
            };
            prism
                .set_setting(
                    &format!("{}{machine}", rocky_prism::HOST_SETTING_PREFIX),
                    &serde_json::to_string(&entry).expect("json"),
                    1000,
                )
                .await
                .expect("register");
        }

        let (leading_tx, mut lease_leading) = watch::channel(None);
        let (stop, stop_rx) = watch::channel(false);
        let (_eligible, eligible_rx) = watch::channel(Eligibility::Ready);
        let (_lease_idle, lease_idle_rx) = watch::channel(true);
        let client = LeaseClient::new(config(&api, &token, "prism-worker-0")).expect("client");
        let mut tasks = vec![tokio::spawn(campaign_with_mesh_switch(
            client,
            Some(std::sync::Arc::clone(&prism)),
            Some(lease_idle_rx),
            leading_tx,
            eligible_rx.clone(),
            stop_rx.clone(),
        ))];
        becomes(&mut lease_leading, true, Duration::from_secs(2)).await;

        let mut host = |own: &str| {
            let (health_tx, health) = Health::new();
            let (idle_tx, idle_rx) = watch::channel(true);
            tasks.push(tokio::spawn(
                Election {
                    client: std::sync::Arc::clone(&prism),
                    own: own.into(),
                    timing: Timing {
                        every: Duration::from_millis(50),
                    },
                }
                .run(health_tx, eligible_rx.clone(), idle_rx, stop_rx.clone()),
            ));
            (health, idle_tx)
        };
        let (mut a, a_idle) = host("host-a");
        let (mut b, _b_idle) = host("host-b");
        async fn leads(health: &mut Health, want: bool) {
            tokio::time::timeout(Duration::from_secs(2), health.leading(want))
                .await
                .unwrap_or_else(|_| panic!("leading did not become {want}"))
                .expect("election alive");
        }

        // lease -> host-a: the Lease holder stops and acks epoch 1.
        prism
            .set_mesh_leader("host-a", false, 1001)
            .await
            .expect("to host-a");
        becomes(&mut lease_leading, false, Duration::from_secs(2)).await;
        leads(&mut a, true).await;
        a_idle.send_replace(false); // host-a's leader work runs.

        // host-a -> host-b while host-a is still busy: nobody may ack yet.
        prism
            .set_mesh_leader("host-b", false, 1002)
            .await
            .expect("to host-b");
        leads(&mut a, false).await;
        tokio::time::sleep(Duration::from_millis(600)).await;
        let state = prism.mesh_leader_state().await.expect("state");
        assert_eq!(
            (state.epoch, state.previous.as_deref()),
            (2, Some("host-a"))
        );
        assert!(
            !state.epoch_acked(),
            "epoch 2 acked while host-a still works: {state:?}"
        );
        assert!(!b.answer("host-b".into()).leading);
        assert!(lease_leading.borrow().is_none());

        // host-a's work stops: it acks, and host-b starts.
        a_idle.send_replace(true);
        leads(&mut b, true).await;
        let state = prism.mesh_leader_state().await.expect("state");
        assert_eq!(
            state.idle.as_ref().map(|ack| (ack.epoch, ack.by.as_str())),
            Some((2, "host-a"))
        );
        assert!(lease_leading.borrow().is_none());

        stop.send_replace(true);
        for task in tasks {
            task.await.expect("stopped");
        }
    }

    #[tokio::test]
    async fn lease_to_host_and_host_to_lease_fenced_handoff_and_sync_wait() {
        let (fake, api, _dir, token) = rig().await;
        let prism_dir = tempfile::tempdir().expect("prism_dir");
        let prism = std::sync::Arc::new(
            rocky_prism::PrismClient::open_or_create(prism_dir.path().display().to_string(), None)
                .await
                .expect("prism"),
        );
        let (leading_tx, mut leading) = watch::channel(None);
        let (stop, stop_rx) = watch::channel(false);
        let (_eligible, eligible_rx) = watch::channel(Eligibility::Ready);
        let (idle_tx, idle_rx) = watch::channel(true);
        let client = LeaseClient::new(config(&api, &token, "prism-worker-0")).expect("client");
        let task = tokio::spawn(campaign_with_mesh_switch(
            client,
            Some(std::sync::Arc::clone(&prism)),
            Some(idle_rx),
            leading_tx,
            eligible_rx,
            stop_rx,
        ));

        // Newly acquired Lease waits one renew round for Rocky sync before leading.
        let started = Instant::now();
        becomes(&mut leading, true, Duration::from_secs(2)).await;
        assert!(started.elapsed() >= Duration::from_millis(120));
        assert_eq!(fake.holder().as_deref(), Some("prism-worker-0"));

        // Switch lease -> host: worker keeps holding the Lease, stops leader work,
        // and writes mesh.idle for epoch 1.
        idle_tx.send_replace(false);
        prism
            .set_mesh_leader("david-server", false, 1000)
            .await
            .expect("switch to host");
        becomes(&mut leading, false, Duration::from_secs(2)).await;
        idle_tx.send_replace(true);
        tokio::time::timeout(Duration::from_secs(2), async {
            loop {
                let s = prism.mesh_leader_state().await.unwrap();
                if s.epoch == 1 && s.epoch_acked() {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(30)).await;
            }
        })
        .await
        .expect("lease holder wrote mesh.idle ack");
        // Lease is still held by prism-worker-0 so no other worker can take it.
        assert_eq!(fake.holder().as_deref(), Some("prism-worker-0"));

        // Switch host -> lease (epoch 2, no ack yet): worker must NOT resume leading.
        prism
            .set_mesh_leader("lease", false, 1001)
            .await
            .expect("switch back to lease");
        tokio::time::sleep(Duration::from_millis(350)).await;
        assert!(leading.borrow().is_none());

        // Once host writes mesh.idle for epoch 2, worker resumes leading.
        prism
            .ack_mesh_idle(2, "david-server", 1002)
            .await
            .expect("host ack");
        becomes(&mut leading, true, Duration::from_secs(2)).await;

        stop.send_replace(true);
        task.await.expect("stopped");
    }
}
