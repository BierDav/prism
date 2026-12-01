//! Mesh leadership from health observations held in memory. An isolated
//! eligible node can lead only when higher-ranked candidates are confirmed
//! down (not merely Unknown). The replicated mark is for readers, not a lock.

use crate::config::{Config, WORKER_NAMES};
use crate::health::Eligibility;
use crate::host::{NetbirdRoute, judge_no_route, no_route};
use crate::http::PeerHttp;
use rocky_prism::{HostEntry, PrismClient, Probe};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::time::Duration;
use tokio::sync::watch;
use tokio::time::Instant;

pub(crate) const PROBE_TIMEOUT: Duration = Duration::from_secs(5);

#[derive(Clone, Copy)]
pub(crate) struct Timing {
    pub every: Duration,
    /// How long a positive HTTP health answer stays fresh.
    pub stale: Duration,
    /// How long consecutive failed probes + Rocky silence confirm a peer down.
    pub down: Duration,
    /// How long a candidate may stay Unknown while this node has a working
    /// NetBird route (proven by another answer or Rocky traffic) before it is
    /// treated as down.
    pub unknown_down: Duration,
    pub preempt_after: Duration,
}

impl Default for Timing {
    fn default() -> Self {
        Self {
            every: Duration::from_secs(10),
            stale: Duration::from_secs(60),
            down: Duration::from_secs(120),
            unknown_down: Duration::from_secs(10 * 60),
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

#[derive(Default)]
struct PeerState {
    last_answer: Option<(Answer, Instant)>,
    failed_since: Option<Instant>,
    unknown_since: Option<Instant>,
    confirmed_down: bool,
}

impl PeerState {
    fn fresh_answer(&self, stale: Duration) -> Option<&Answer> {
        self.last_answer
            .as_ref()
            .filter(|(_, seen)| seen.elapsed() < stale)
            .map(|(answer, _)| answer)
    }
}

enum PeerReach {
    Answered(Answer),
    Failed,
    NoRoute { netbird: bool },
    Unknown,
}

fn in_netbird_range(ip: std::net::Ipv4Addr) -> bool {
    let o = ip.octets();
    o[0] == 100 && (64..128).contains(&o[1])
}

async fn probe(http: &reqwest::Client, name: &str, raw_url: &str) -> PeerReach {
    let deadline = Instant::now() + PROBE_TIMEOUT;
    let Ok(url) = url::Url::parse(raw_url) else {
        return PeerReach::Unknown;
    };
    if !matches!(url.scheme(), "http" | "https") || !url.has_host() {
        return PeerReach::Unknown;
    }
    let netbird = matches!(url.host(), Some(url::Host::Ipv4(ip)) if in_netbird_range(ip));
    if let Some(url::Host::Domain(host)) = url.host() {
        let port = url.port_or_known_default().unwrap_or(80);
        let Ok(Ok(mut addrs)) =
            tokio::time::timeout_at(deadline, tokio::net::lookup_host((host, port))).await
        else {
            return PeerReach::Unknown;
        };
        if addrs.next().is_none() {
            return PeerReach::Unknown;
        }
    }
    let left = deadline.saturating_duration_since(Instant::now());
    let resp = match http.get(url).timeout(left).send().await {
        Ok(resp) => resp,
        Err(err) if no_route(&err) => return PeerReach::NoRoute { netbird },
        Err(_) => return PeerReach::Failed,
    };
    if !resp.status().is_success() {
        return PeerReach::Failed;
    }
    let Ok(bytes) = resp.bytes().await else {
        return PeerReach::Failed;
    };
    match serde_json::from_slice::<Answer>(&bytes) {
        Ok(answer) if answer.machine == name => PeerReach::Answered(answer),
        _ => PeerReach::Failed,
    }
}

/// Decides whether `own` should lead this round given the current peer states.
///
/// - A node only claims leadership over a higher-ranked candidate it has
///   confirmed down (failed probes + Rocky silence) or that explicitly
///   answered ineligible over a working route — never over an `Unknown` peer.
/// - A leader only yields to a higher-ranked candidate it has fresh positive
///   evidence of over a working route (either already leading or continuously
///   eligible for `preempt_after`).
/// - When not yet leading, a node waits for any lower-ranked incumbent with
///   fresh positive evidence of `leading: true` to step down first.
fn decide(
    roster: &[&str],
    own: &str,
    local: Candidacy,
    peers: &BTreeMap<String, PeerState>,
    timing: Timing,
) -> bool {
    let Some(own_idx) = roster.iter().position(|&n| n == own) else {
        return false;
    };
    if roster.len() == 1 {
        return true;
    }
    let discovered_mesh = local
        .since
        .is_some_and(|since| since.elapsed() >= timing.every);

    for (idx, &name) in roster.iter().enumerate() {
        if idx == own_idx {
            continue;
        }
        let state = peers.get(name);
        let fresh = state.and_then(|s| s.fresh_answer(timing.stale));

        if idx < own_idx {
            if local.leading {
                // Only yield to a higher-ranked candidate with fresh positive
                // evidence over a working route.
                if let Some(ans) = fresh
                    && let Some(age) = ans.eligible_for_seconds
                    && (ans.leading || age >= timing.preempt_after.as_secs())
                {
                    return false;
                }
            } else {
                // Only claim leadership over a higher-ranked candidate if it
                // explicitly answered ineligible or is confirmed down.
                let explicitly_ineligible =
                    fresh.is_some_and(|ans| ans.eligible_for_seconds.is_none());
                let confirmed_down = state.is_some_and(|s| s.confirmed_down);
                if !explicitly_ineligible && !confirmed_down {
                    return false;
                }
            }
        } else if !local.leading {
            // Orderly preemption: a returning higher-ranked challenger starts
            // duties only after observing the lower-ranked candidate's /health
            // say `leading: false`, or confirming it down.
            let explicitly_not_leading = fresh.is_some_and(|ans| !ans.leading);
            let confirmed_down = state.is_some_and(|s| s.confirmed_down);
            if !explicitly_not_leading && !confirmed_down {
                return false;
            }
        }
    }

    local.leading || discovered_mesh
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
    pub route: NetbirdRoute,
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
        let mut peers: BTreeMap<String, PeerState> = BTreeMap::new();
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
                    let enabled = tokio::select! {
                        biased;
                        _ = stop.wait_for(|s| *s) => break,
                        _ = eligible.changed() => {
                            ticker.reset_immediately();
                            continue;
                        }
                        res = tokio::time::timeout(PROBE_TIMEOUT, self.client.mesh_leader_enabled()) => {
                            res.ok().and_then(Result::ok)
                        }
                    };
                    let Some(true) = enabled else {
                        if local.leading || local.since.is_some() {
                            if local.leading {
                                eprintln!("prism-worker: {} stopped leading (mesh leadership disabled)", self.own);
                            }
                            local = Candidacy::default();
                            health.send_replace(local);
                        }
                        continue;
                    };
                    let active_roster = tokio::select! {
                        biased;
                        _ = stop.wait_for(|s| *s) => break,
                        _ = eligible.changed() => {
                            ticker.reset_immediately();
                            continue;
                        }
                        res = self.observe(&roster, &http, &mut hosts, &mut peers) => res,
                    };
                    let still_ready = *eligible.borrow_and_update() == Eligibility::Ready && participates;
                    let leading = still_ready
                        && active_roster.as_ref().is_some_and(|active| {
                            decide(active, &self.own, local, &peers, self.timing)
                        });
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

    /// Probes every currently registered candidate in `roster` and updates
    /// `peers`. Returns `None` if this node cannot reach its own required
    /// dependencies (e.g. replica unreadable or NetBird interface down when
    /// probing NetBird peers). Unregistered/retired hosts are excluded from
    /// the returned active roster.
    async fn observe<'a>(
        &self,
        roster: &[&'a str],
        http: &reqwest::Client,
        hosts: &mut BTreeMap<String, HostEntry>,
        peers: &mut BTreeMap<String, PeerState>,
    ) -> Option<Vec<&'a str>> {
        match tokio::time::timeout(PROBE_TIMEOUT, self.client.hosts()).await {
            Ok(Ok(entries)) => {
                *hosts = entries
                    .into_iter()
                    .map(|h| (h.machine.clone(), h))
                    .collect();
            }
            _ => return None,
        }
        // Only registered hosts (or explicit test health overrides) and self
        // participate in mesh leadership; retired/forgotten hosts are excluded.
        let active_roster: Vec<&'a str> = roster
            .iter()
            .copied()
            .filter(|&name| {
                name == self.own
                    || hosts.contains_key(name)
                    || self.cfg.mesh_worker_health.contains_key(name)
            })
            .collect();
        peers.retain(|name, _| active_roster.contains(&name.as_str()));
        if active_roster.len() <= 1 {
            return Some(active_roster);
        }
        let probes = active_roster
            .iter()
            .filter(|&&name| name != self.own)
            .map(|&name| {
                let url = worker_health_url(&self.cfg, name, &self.worker_url)
                    .or_else(|| hosts.get(name).map(|h| h.health.clone()));
                async move {
                    let reach = match url {
                        Some(url) => probe(http, name, &url).await,
                        None => PeerReach::Unknown,
                    };
                    (name, reach)
                }
            });

        let results = futures_util::future::join_all(probes).await;
        let now_instant = Instant::now();
        let mut others_answered = 0usize;
        let mut any_netbird_no_route = false;

        for &(name, ref reach) in &results {
            let state = peers.entry(name.to_owned()).or_default();
            match reach {
                PeerReach::Answered(answer) => {
                    state.last_answer = Some((answer.clone(), now_instant));
                    state.failed_since = None;
                    state.unknown_since = None;
                    state.confirmed_down = false;
                    others_answered += 1;
                }
                PeerReach::Failed => {
                    state.failed_since.get_or_insert(now_instant);
                    state.unknown_since = None;
                }
                PeerReach::Unknown => {
                    state.failed_since = None;
                    state.unknown_since.get_or_insert(now_instant);
                    state.confirmed_down = false;
                }
                PeerReach::NoRoute { netbird } => {
                    if *netbird {
                        any_netbird_no_route = true;
                    }
                }
            }
        }

        let route_up = any_netbird_no_route && self.route.up();
        for &(name, ref reach) in &results {
            if let PeerReach::NoRoute { netbird } = reach {
                let state = peers.entry(name.to_owned()).or_default();
                match judge_no_route(*netbird, route_up, others_answered > 0) {
                    Probe::Failed => {
                        state.failed_since.get_or_insert(now_instant);
                        state.unknown_since = None;
                    }
                    Probe::Unknown | Probe::Answered => {
                        state.failed_since = None;
                        state.unknown_since.get_or_insert(now_instant);
                        state.confirmed_down = false;
                    }
                }
            }
        }

        // If a host's own NetBird interface is down while it has NetBird peers
        // it cannot route to, it cannot reach its mesh dependencies.
        if any_netbird_no_route && !route_up && others_answered == 0 {
            return None;
        }

        // Confirm down when:
        // 1. Consecutive Failed probes have lasted at least `timing.down`, OR
        // 2. A candidate has stayed Unknown for at least `timing.unknown_down`
        //    while this node has a working NetBird route (proven by another
        //    answer or recent Rocky traffic),
        // AND Rocky has heard nothing from that peer's node in the window.
        let candidates_for_down: Vec<(&str, bool)> = active_roster
            .iter()
            .copied()
            .filter_map(|name| {
                if name == self.own {
                    return None;
                }
                let s = peers.get(name)?;
                let failed_long = s
                    .failed_since
                    .is_some_and(|since| since.elapsed() >= self.timing.down);
                let unknown_long = s
                    .unknown_since
                    .is_some_and(|since| since.elapsed() >= self.timing.unknown_down);
                if failed_long || unknown_long {
                    Some((name, unknown_long && !failed_long))
                } else {
                    None
                }
            })
            .collect();

        if !candidates_for_down.is_empty() {
            let now = chrono::Utc::now().timestamp();
            let cutoff = now - self.timing.down.as_secs() as i64;
            let evidence = tokio::time::timeout(PROBE_TIMEOUT, async {
                let view = self.client.rocky_view(now).await.ok()?;
                let mark = self.client.leader_mark().await.ok().flatten();
                Some((view, mark))
            })
            .await
            .ok()
            .flatten();

            if let Some((view, mark)) = evidence {
                let route_proven = others_answered > 0 || view.any_heard_since(cutoff);
                for (name, needs_route_proof) in candidates_for_down {
                    if needs_route_proof && !route_proven {
                        continue;
                    }
                    let node = hosts.get(name).map(|h| h.node.as_str()).or_else(|| {
                        mark.as_ref()
                            .filter(|m| m.worker == name)
                            .map(|m| m.node.as_str())
                    });
                    let heard = node.is_some_and(|node| view.heard_since(node, cutoff));
                    if let Some(state) = peers.get_mut(name) {
                        state.confirmed_down = !heard;
                    }
                }
            }
        }

        Some(active_roster)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn timing() -> Timing {
        Timing {
            every: Duration::from_secs(10),
            stale: Duration::from_secs(60),
            down: Duration::from_secs(120),
            unknown_down: Duration::from_secs(600),
            preempt_after: Duration::from_secs(120),
        }
    }

    #[test]
    fn unknown_higher_candidate_blocks_claim_until_confirmed_down() {
        let roster = ["david-server", "david-mb"];
        let local = Candidacy {
            since: Some(Instant::now() - Duration::from_secs(30)),
            leading: false,
        };
        // Higher candidate has never been seen (Unknown): must NOT claim.
        let mut peers = BTreeMap::new();
        assert!(!decide(&roster, "david-mb", local, &peers, timing()));

        // Higher candidate failed probes, but not yet confirmed down: must NOT claim.
        peers.insert(
            "david-server".into(),
            PeerState {
                last_answer: None,
                failed_since: Some(Instant::now() - Duration::from_secs(30)),
                unknown_since: None,
                confirmed_down: false,
            },
        );
        assert!(!decide(&roster, "david-mb", local, &peers, timing()));

        // Once confirmed down (failed probes + Rocky silence), lower node claims.
        peers.get_mut("david-server").unwrap().confirmed_down = true;
        assert!(decide(&roster, "david-mb", local, &peers, timing()));
    }

    #[test]
    fn leader_only_yields_to_fresh_positive_evidence() {
        let roster = ["david-server", "david-mb"];
        let local = Candidacy {
            since: Some(Instant::now() - Duration::from_secs(300)),
            leading: true,
        };
        // Stale cached leading=true from higher candidate must NOT force a yield.
        let mut peers = BTreeMap::new();
        peers.insert(
            "david-server".into(),
            PeerState {
                last_answer: Some((
                    Answer {
                        machine: "david-server".into(),
                        leading: true,
                        eligible_for_seconds: Some(300),
                    },
                    Instant::now() - Duration::from_secs(90),
                )),
                failed_since: None,
                unknown_since: None,
                confirmed_down: false,
            },
        );
        assert!(decide(&roster, "david-mb", local, &peers, timing()));

        // Fresh positive evidence of a higher-ranked eligible challenger >= preempt_after forces yield.
        peers.get_mut("david-server").unwrap().last_answer = Some((
            Answer {
                machine: "david-server".into(),
                leading: false,
                eligible_for_seconds: Some(125),
            },
            Instant::now(),
        ));
        assert!(!decide(&roster, "david-mb", local, &peers, timing()));
    }

    #[test]
    fn returning_higher_challenger_waits_for_incumbent_to_step_down() {
        let roster = ["david-server", "david-mb"];
        let local = Candidacy {
            since: Some(Instant::now() - Duration::from_secs(180)),
            leading: false,
        };
        // Lower-ranked peer has not been observed yet (Unknown): challenger must wait.
        let mut peers = BTreeMap::new();
        assert!(!decide(&roster, "david-server", local, &peers, timing()));

        // Lower-ranked incumbent still reports leading=true: challenger must wait.
        peers.insert(
            "david-mb".into(),
            PeerState {
                last_answer: Some((
                    Answer {
                        machine: "david-mb".into(),
                        leading: true,
                        eligible_for_seconds: Some(300),
                    },
                    Instant::now(),
                )),
                failed_since: None,
                unknown_since: None,
                confirmed_down: false,
            },
        );
        assert!(!decide(&roster, "david-server", local, &peers, timing()));

        // Once incumbent steps down (fresh leading=false), challenger takes over.
        peers.get_mut("david-mb").unwrap().last_answer = Some((
            Answer {
                machine: "david-mb".into(),
                leading: false,
                eligible_for_seconds: Some(300),
            },
            Instant::now(),
        ));
        assert!(decide(&roster, "david-server", local, &peers, timing()));
    }
}
