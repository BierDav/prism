//! Mesh leadership from health observations held in memory. An isolated
//! eligible node can lead. The replicated mark is for readers, not a lock.

use crate::config::{Config, WORKER_NAMES};
use crate::health::Eligibility;
use crate::http::PeerHttp;
use rocky_prism::{HostEntry, PrismClient};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::time::Duration;
use tokio::sync::watch;
use tokio::time::Instant;

pub(crate) const PROBE_TIMEOUT: Duration = Duration::from_secs(5);

#[derive(Clone, Copy)]
pub(crate) struct Timing {
    pub every: Duration,
    pub stale: Duration,
    pub preempt_after: Duration,
}

impl Default for Timing {
    fn default() -> Self {
        Self {
            every: Duration::from_secs(10),
            stale: Duration::from_secs(60),
            preempt_after: Duration::from_secs(120),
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

/// Keep the highest ranked eligible incumbent until someone above it has
/// been ready for two minutes. With no incumbent, the first ready node can
/// immediately take over.
fn choose(candidates: &[Answer], hold: Duration) -> Option<&str> {
    let ready = || {
        candidates
            .iter()
            .filter(|a| a.eligible_for_seconds.is_some())
    };
    let Some(incumbent) = ready().find(|a| a.leading) else {
        return ready().next().map(|a| a.machine.as_str());
    };
    let winner = ready()
        .take_while(|a| a.machine != incumbent.machine)
        .find(|a| {
            a.eligible_for_seconds
                .is_some_and(|age| age >= hold.as_secs())
        })
        .unwrap_or(incumbent);
    Some(&winner.machine)
}

struct Observation {
    answer: Answer,
    seen: Instant,
}

enum Probe {
    Current(Answer),
    LegacyWorker,
}

async fn probe(http: &reqwest::Client, name: &str, url: &str, worker: bool) -> Option<Probe> {
    let bytes = http
        .get(url)
        .send()
        .await
        .ok()?
        .error_for_status()
        .ok()?
        .bytes()
        .await
        .ok()?;
    if worker && bytes.is_empty() {
        return Some(Probe::LegacyWorker);
    }
    let answer: Answer = serde_json::from_slice(&bytes).ok()?;
    (answer.machine == name).then_some(Probe::Current(answer))
}

pub(crate) fn worker_health_url(
    cfg: &Config,
    node: &str,
    worker_origin: &PeerHttp,
) -> Option<String> {
    cfg.mesh_worker_health.get(node).cloned().or_else(|| {
        if WORKER_NAMES.contains(&node) {
            worker_origin(node)
        } else {
            None
        }
    })
}

pub(crate) struct Election {
    pub client: std::sync::Arc<PrismClient>,
    pub cfg: std::sync::Arc<Config>,
    pub own: String,
    /// Full /health URL for each default worker, from this process.
    pub worker_url: PeerHttp,
    pub timing: Timing,
}

impl Election {
    pub async fn run(
        self,
        health: watch::Sender<Candidacy>,
        mut eligible: watch::Receiver<Eligibility>,
        mut stop: watch::Receiver<bool>,
    ) {
        let http = reqwest::Client::builder()
            .timeout(PROBE_TIMEOUT)
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .expect("mesh probe client");
        let roster = self.cfg.mesh_precedence();
        let participates = roster.contains(&self.own.as_str());
        let mut ticker = tokio::time::interval(self.timing.every);
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        let mut hosts = BTreeMap::new();
        let mut observed = BTreeMap::new();
        let mut local = Candidacy::default();
        loop {
            let ready = *eligible.borrow_and_update() == Eligibility::Ready && participates;
            if ready {
                if local.since.is_none() {
                    local.since = Some(Instant::now());
                    health.send_replace(local);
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
                _ = ticker.tick(), if ready => {
                    let candidates = tokio::select! {
                        biased;
                        _ = stop.wait_for(|s| *s) => break,
                        _ = eligible.changed() => {
                            ticker.reset_immediately();
                            continue;
                        }
                        candidates = self.observe(&roster, local, &http, &mut hosts, &mut observed) => candidates,
                    };
                    let chosen = choose(&candidates, self.timing.preempt_after) == Some(self.own.as_str());
                    let discovered_mesh = roster.len() == 1
                        || local.since.is_some_and(|since| since.elapsed() >= self.timing.every);
                    // An orderly preemption waits for the incumbent to see
                    // the higher candidate and step down.
                    let other_leads = candidates.iter().any(|a| a.machine != self.own && a.leading);
                    let leading = chosen && (local.leading || (discovered_mesh && !other_leads));
                    if leading != local.leading {
                        eprintln!(
                            "prism-worker: {} {} the mesh",
                            self.own,
                            if leading { "leads" } else { "stopped leading" }
                        );
                        local.leading = leading;
                        health.send_replace(local);
                    }
                }
            }
        }
        health.send_replace(Candidacy::default());
    }

    async fn observe(
        &self,
        roster: &[&str],
        local: Candidacy,
        http: &reqwest::Client,
        hosts: &mut BTreeMap<String, HostEntry>,
        observed: &mut BTreeMap<String, Observation>,
    ) -> Vec<Answer> {
        if let Ok(Ok(entries)) = tokio::time::timeout(PROBE_TIMEOUT, self.client.hosts()).await {
            *hosts = entries
                .into_iter()
                .map(|h| (h.machine.clone(), h))
                .collect();
        }
        let probes = roster
            .iter()
            .filter(|&&name| name != self.own)
            .map(|&name| {
                let worker_url = worker_health_url(&self.cfg, name, &self.worker_url);
                let worker = worker_url.is_some();
                let url = worker_url.or_else(|| hosts.get(name).map(|h| h.health.clone()));
                async move {
                    let answer = match url {
                        Some(url) => probe(http, name, &url, worker).await,
                        None => None,
                    };
                    (name, answer)
                }
            });

        let mut missing = Vec::new();
        for (name, answer) in futures_util::future::join_all(probes).await {
            match answer {
                // Older workers still run the Lease election until the last
                // old image is rolled out.
                Some(Probe::LegacyWorker) => return Vec::new(),
                Some(Probe::Current(answer)) => {
                    observed.insert(
                        name.to_owned(),
                        Observation {
                            answer,
                            seen: Instant::now(),
                        },
                    );
                }
                None if observed.get(name).is_some_and(|seen| {
                    seen.seen.elapsed() >= self.timing.stale
                        && seen.answer.eligible_for_seconds.is_some()
                }) =>
                {
                    missing.push(name)
                }
                None => {}
            }
        }
        // While a health endpoint is unreachable, keep a previously ready
        // node if Rocky has fresh evidence it is still running. A response
        // from an ineligible replica overrides that evidence immediately.
        if !missing.is_empty() {
            let now = chrono::Utc::now().timestamp();
            let cutoff = now - self.timing.stale.as_secs() as i64;
            let evidence = tokio::time::timeout(PROBE_TIMEOUT, async {
                let view = self.client.rocky_view(now).await.ok()?;
                let mark = self.client.leader_mark().await.ok().flatten();
                Some((view, mark))
            })
            .await
            .ok()
            .flatten();
            for name in missing {
                let heard = evidence.as_ref().is_some_and(|(view, mark)| {
                    let node = hosts.get(name).map(|h| h.node.as_str()).or_else(|| {
                        mark.as_ref()
                            .filter(|m| m.worker == name)
                            .map(|m| m.node.as_str())
                    });
                    node.is_some_and(|node| view.heard_since(node, cutoff))
                });
                if !heard {
                    observed.remove(name);
                }
            }
        }

        roster
            .iter()
            .filter_map(|&node| {
                if node == self.own {
                    Some(local.answer(node.to_owned()))
                } else {
                    observed.get(node).map(|p| p.answer.clone())
                }
            })
            .collect()
    }
}
