//! Named mesh leadership with fenced epoch handoffs.
//!
//! One replicated setting (`mesh.leader`) names who leads: `"lease"` (cluster
//! workers via the Kubernetes Lease) or a registered `prism host`'s machine
//! name. A monotonically increasing `mesh.epoch` is bumped on every change.
//! The previous leader stops all leader work and writes `mesh.idle = {epoch,
//! by}` before the new leader starts. Any read error fails closed (no leader
//! work).

use rocky_prism::PrismClient;
use serde::{Deserialize, Serialize};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::watch;
use tokio::time::Instant;

pub(crate) const PROBE_TIMEOUT: Duration = Duration::from_secs(5);

#[derive(Clone, Copy)]
pub(crate) struct Timing {
    pub every: Duration,
}

impl Default for Timing {
    fn default() -> Self {
        Self {
            every: Duration::from_secs(10),
        }
    }
}

#[derive(Clone, Debug, Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Answer {
    pub machine: String,
    #[serde(default)]
    pub leading: bool,
    #[serde(default)]
    pub eligible_for_seconds: Option<u64>,
}

#[derive(Clone, Copy, Default)]
pub(crate) struct Candidacy {
    since: Option<Instant>,
    leading: bool,
}

impl Candidacy {
    pub(crate) fn from_leading(leading: bool) -> Self {
        Self {
            since: leading.then(Instant::now),
            leading,
        }
    }

    fn answer(self, machine: String) -> Answer {
        Answer {
            machine,
            leading: self.leading,
            eligible_for_seconds: self.since.map(|since| since.elapsed().as_secs()),
        }
    }
}

#[derive(Clone)]
pub struct Health(watch::Receiver<Candidacy>);

impl Default for Health {
    fn default() -> Self {
        Self::new().1
    }
}

impl Health {
    pub(crate) fn new() -> (watch::Sender<Candidacy>, Self) {
        let (sender, receiver) = watch::channel(Candidacy::default());
        (sender, Self(receiver))
    }

    pub fn answer(&self, machine: String) -> Answer {
        self.0.borrow().answer(machine)
    }

    pub(crate) async fn leading(&mut self, want: bool) -> Result<(), watch::error::RecvError> {
        self.0
            .wait_for(|candidate| candidate.leading == want)
            .await?;
        Ok(())
    }
}

pub(crate) struct Election {
    pub client: Arc<PrismClient>,
    pub own: String,
    pub timing: Timing,
}

impl Election {
    pub async fn run(
        self,
        health: watch::Sender<Candidacy>,
        mut eligible: watch::Receiver<crate::health::Eligibility>,
        mut leader_idle: watch::Receiver<bool>,
        mut stop: watch::Receiver<bool>,
    ) {
        let mut ticker = tokio::time::interval(self.timing.every);
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        let mut local = Candidacy::default();
        let mut led_epoch: Option<u64> = None;
        loop {
            let ready = *eligible.borrow_and_update() == crate::health::Eligibility::Ready;
            if ready {
                if local.since.is_none() {
                    local.since = Some(Instant::now());
                    health.send_replace(local);
                    ticker.reset_immediately();
                }
            } else if local.since.is_some() {
                local = Candidacy::default();
                health.send_replace(local);
                eprintln!("prism-worker: {} is no longer eligible to lead", self.own);
            }
            tokio::select! {
                biased;
                _ = async { let _ = stop.wait_for(|s| *s).await; } => break,
                changed = eligible.changed() => {
                    if changed.is_err() { break; }
                    ticker.reset_immediately();
                }
                _ = ticker.tick() => {
                    let state = tokio::select! {
                        biased;
                        _ = async { let _ = stop.wait_for(|s| *s).await; } => break,
                        res = tokio::time::timeout(PROBE_TIMEOUT, self.client.mesh_leader_state()) => {
                            res.ok().and_then(Result::ok)
                        }
                    };
                    // Fail closed on any read error: do no leader work.
                    let Some(state) = state else {
                        if local.leading {
                            eprintln!("prism-worker: {} stopped leading (failed to read mesh.leader)", self.own);
                            local.leading = false;
                            health.send_replace(local);
                        }
                        continue;
                    };
                    if state.leader != self.own {
                        if local.leading {
                            eprintln!(
                                "prism-worker: {} stopped leading (mesh.leader is {} at epoch {})",
                                self.own, state.leader, state.epoch
                            );
                            local.leading = false;
                            health.send_replace(local);
                        }
                        if led_epoch.is_some_and(|e| state.epoch > e) {
                            let _ = leader_idle.wait_for(|&idle| idle).await;
                            let now = chrono::Utc::now().timestamp();
                            match self.client.ack_mesh_idle(state.epoch, &self.own, now).await {
                                Ok(_) => led_epoch = None,
                                Err(err) => eprintln!(
                                    "prism-worker: {} could not write mesh.idle ack for epoch {}: {err}",
                                    self.own, state.epoch
                                ),
                            }
                        }
                        continue;
                    }
                    let still_ready = *eligible.borrow_and_update() == crate::health::Eligibility::Ready;
                    let registered = tokio::time::timeout(
                        PROBE_TIMEOUT,
                        self.client.is_registered_local_host(&self.own),
                    )
                    .await
                    .ok()
                    .and_then(Result::ok)
                    .unwrap_or(false);
                    let want = still_ready && registered && state.epoch_acked();
                    if want != local.leading {
                        eprintln!(
                            "prism-worker: {} {} the mesh (epoch {})",
                            self.own,
                            if want { "leads" } else { "stopped leading" },
                            state.epoch
                        );
                        local.leading = want;
                        if want {
                            led_epoch = Some(state.epoch);
                        }
                        health.send_replace(local);
                    }
                }
            }
        }
        health.send_replace(Candidacy::default());
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::health::Eligibility;
    use rocky_prism::HostEntry;

    async fn open_host(dir: &tempfile::TempDir, machine: &str, register: bool) -> Arc<PrismClient> {
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        if register {
            let node = client.node().await.expect("node");
            let entry = HostEntry {
                machine: machine.into(),
                node,
                contact: "rocky://peer/test".into(),
                health: "http://100.64.0.1:7412/health".into(),
                runs_requests: true,
                registered_at: 1000,
                ..Default::default()
            };
            client
                .set_setting(
                    &format!("{}{machine}", rocky_prism::HOST_SETTING_PREFIX),
                    &serde_json::to_string(&entry).expect("json"),
                    1000,
                )
                .await
                .expect("register");
        }
        client
    }

    #[tokio::test]
    async fn named_host_waits_for_ack_and_force_skips_it() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = open_host(&dir, "david-server", true).await;
        client
            .set_mesh_leader("david-server", false, 1000)
            .await
            .expect("switch");

        let (health_tx, mut health) = Health::new();
        let (_elig_tx, elig_rx) = watch::channel(Eligibility::Ready);
        let (_idle_tx, idle_rx) = watch::channel(true);
        let (stop_tx, stop_rx) = watch::channel(false);
        let task = tokio::spawn(
            Election {
                client: Arc::clone(&client),
                own: "david-server".into(),
                timing: Timing {
                    every: Duration::from_millis(50),
                },
            }
            .run(health_tx, elig_rx, idle_rx, stop_rx),
        );

        // Without ack for epoch 1, host must NOT start leading.
        tokio::time::sleep(Duration::from_millis(200)).await;
        assert!(!health.answer("david-server".into()).leading);

        // Once force=true is written (epoch 2 with ack), host starts leading.
        client
            .set_mesh_leader("david-server", true, 1001)
            .await
            .expect("force");
        tokio::time::timeout(Duration::from_secs(2), health.leading(true))
            .await
            .expect("host leads after force")
            .expect("channel");

        stop_tx.send_replace(true);
        task.await.expect("stopped");
    }

    #[tokio::test]
    async fn unregistered_named_host_does_not_lead() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = open_host(&dir, "david-server", false).await;
        client
            .set_mesh_leader("david-server", true, 1000)
            .await
            .expect("switch");

        let (health_tx, health) = Health::new();
        let (_elig_tx, elig_rx) = watch::channel(Eligibility::Ready);
        let (_idle_tx, idle_rx) = watch::channel(true);
        let (stop_tx, stop_rx) = watch::channel(false);
        let task = tokio::spawn(
            Election {
                client: Arc::clone(&client),
                own: "david-server".into(),
                timing: Timing {
                    every: Duration::from_millis(50),
                },
            }
            .run(health_tx, elig_rx, idle_rx, stop_rx),
        );

        tokio::time::sleep(Duration::from_millis(200)).await;
        assert!(!health.answer("david-server".into()).leading);

        stop_tx.send_replace(true);
        task.await.expect("stopped");
    }

    #[tokio::test]
    async fn read_error_on_switch_fails_closed() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = open_host(&dir, "david-server", true).await;
        client
            .set_mesh_leader("david-server", true, 1000)
            .await
            .expect("switch");
        // Corrupt mesh.epoch so mesh_leader_state() returns Err.
        client
            .set_setting(rocky_prism::MESH_EPOCH_SETTING, "not-a-number", 1001)
            .await
            .expect("corrupt");

        let (health_tx, health) = Health::new();
        let (_elig_tx, elig_rx) = watch::channel(Eligibility::Ready);
        let (_idle_tx, idle_rx) = watch::channel(true);
        let (stop_tx, stop_rx) = watch::channel(false);
        let task = tokio::spawn(
            Election {
                client: Arc::clone(&client),
                own: "david-server".into(),
                timing: Timing {
                    every: Duration::from_millis(50),
                },
            }
            .run(health_tx, elig_rx, idle_rx, stop_rx),
        );

        tokio::time::sleep(Duration::from_millis(200)).await;
        assert!(!health.answer("david-server".into()).leading);

        stop_tx.send_replace(true);
        task.await.expect("stopped");
    }
}
