//! This device's direct line to the Prism hosts (`worker/src/device_api.rs`,
//! docs/prism-api.md, "Direct requests"): starting a thread, messages, stops
//! and answers go to a host over HTTP, and the host's answer is T3's.
//!
//! **The queue.** Every request is a file here before it goes out, and stays
//! until a host gave its final answer, so one made offline goes out later
//! and none is lost when the app stops. While the replica is open the queue
//! retries by itself. The answer is kept too: asking again with the same
//! request ID gives it, which is how the apps follow a request.
//!
//! **Live.** While the replica is open, [`HostLink::follow`] has a host tell it
//! what T3 runs now (`worker/src/live_threads.rs`) and each change of it.
//!
//! **One host.** The file names the host before the request goes to it. When
//! that try shows the host did nothing, the next one is asked; otherwise, also
//! when the app stops meanwhile, the request stays with this host until its
//! final answer: only it can tell a repeat from a new request.

use crate::{ApiResponse, ClientError, now_unix};
use prism_worker::live_threads::Live;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::{Duration, Instant};
use tokio::sync::watch;

/// How long an answer stays, and a request keeps trying. A host keeps its
/// side longer, so it knows every repeat.
const KEEP_SECS: i64 = 6 * 24 * 60 * 60;
const PROBE: Duration = Duration::from_millis(1500);
const CONNECT: Duration = Duration::from_secs(5);
/// T3 prepares a new thread's workspace before it answers.
const ANSWER: Duration = Duration::from_secs(160);
const RETRY_FIRST: Duration = Duration::from_secs(3);
const RETRY_MAX: Duration = Duration::from_secs(60);

/// How long a host may take over the first snapshot, or a change of it.
const LIVE_WAIT_SECS: u64 = 25;
const LIVE_ANSWER: Duration = Duration::from_secs(50);
/// A snapshot no host confirmed for this long is not shown any more.
const LIVE_FOR: Duration = Duration::from_secs(60);
/// How long a screen waits for the first snapshot.
const LIVE_FIRST: Duration = Duration::from_millis(1500);
const STEPS_ANSWER: Duration = Duration::from_secs(8);

/// Where a host starts a thread.
pub(crate) const START: &str = "/v1/threads/start";

/// A request on its way.
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default)]
struct Queued {
    path: String,
    body: Value,
    at: i64,
    /// The host that may have acted on it.
    host: String,
    /// An older version of this app gave it to the replica instead: it never
    /// goes to a host.
    in_replica: bool,
    /// The final answer: its status and body.
    answer: Option<(i32, String)>,
}

/// What came of a request for now.
#[derive(Clone, Debug, PartialEq)]
pub(crate) enum Sent {
    Answer(ApiResponse),
    /// It waits, for the reason given.
    Waits(String),
}

pub(crate) struct HostLink {
    hosts: Vec<String>,
    token: String,
    http: reqwest::Client,
    dir: PathBuf,
    /// The requests going out now, and what came of each try.
    trying: Mutex<HashMap<String, watch::Receiver<Option<Sent>>>>,
    /// What T3 runs, and when a host last said so.
    live: watch::Sender<Option<(Instant, Arc<Live>)>>,
    /// Counts the changes of `live`.
    changed: watch::Sender<u64>,
    /// The questions answered here, as their paths name them: a host's
    /// snapshot may still have them for some seconds.
    answered: Mutex<HashSet<String>>,
    /// No host answers, or none knows: nobody waits for a first snapshot.
    blind: watch::Sender<bool>,
}

impl HostLink {
    /// `hosts` are origins in order of preference, `ca` the PEM certificate
    /// their TLS is checked against (empty: the public ones). The token goes
    /// only to these hosts, and in the clear only within this machine and
    /// NetBird's own encryption.
    pub(crate) fn new(
        hosts: Vec<String>,
        token: String,
        ca: &str,
        dir: PathBuf,
    ) -> Result<Self, ClientError> {
        let hosts: Vec<String> = hosts
            .iter()
            .map(|h| h.trim().trim_end_matches('/').to_string())
            .filter(|h| !h.is_empty())
            .collect();
        if let Some(bad) = hosts.iter().find(|h| !private(h)) {
            return Err(ClientError::InvalidInput(format!(
                "{bad} is no private Prism host."
            )));
        }
        let mut http = reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(CONNECT)
            .timeout(ANSWER);
        if !ca.trim().is_empty() {
            let ca = reqwest::Certificate::from_pem(ca.as_bytes())
                .map_err(|err| ClientError::InvalidInput(format!("prism_ca: {err}")))?;
            http = http.tls_built_in_root_certs(false).add_root_certificate(ca);
        }
        Ok(Self {
            hosts,
            token,
            http: http
                .build()
                .map_err(|err| ClientError::Storage(format!("the HTTP client: {err}")))?,
            dir,
            trying: Mutex::default(),
            live: watch::channel(None).0,
            changed: watch::channel(0).0,
            answered: Mutex::default(),
            blind: watch::channel(false).0,
        })
    }

    fn file(&self, key: &str) -> PathBuf {
        self.dir.join(format!("{key}.json"))
    }

    fn read(&self, key: &str) -> Option<Queued> {
        serde_json::from_str(&std::fs::read_to_string(self.file(key)).ok()?).ok()
    }

    fn write(&self, key: &str, queued: &Queued) -> std::io::Result<()> {
        let text = serde_json::to_string(queued)?;
        prism_worker::device_api::write_private(&self.file(key), &text)
    }

    /// Posts `body` to `path` on a host and waits up to `wait` for the
    /// answer; a request that takes longer goes on by itself. `request_id`
    /// names it: the same one again asks for the same request's answer.
    pub(crate) async fn post(
        self: &Arc<Self>,
        path: &str,
        request_id: &str,
        body: Value,
        wait: Duration,
    ) -> Sent {
        let key = prism_state::sha256_hex(&format!("{path}\0{request_id}"));
        if self.read(&key).is_none() {
            let queued = Queued {
                path: path.into(),
                body,
                at: now_unix(),
                ..Queued::default()
            };
            if let Err(err) = self.write(&key, &queued) {
                return Sent::Waits(format!("This device can't keep the request: {err}"));
            }
        }
        let mut tried = self.attempt(&key);
        let waits = || Sent::Waits("Prism hasn't answered yet; the request goes on.".into());
        match tokio::time::timeout(wait, tried.wait_for(Option::is_some)).await {
            Ok(Ok(sent)) => sent.clone().unwrap_or_else(waits),
            _ => waits(),
        }
    }

    fn forget(&self, key: &str) {
        let _ = std::fs::remove_file(self.file(key));
    }

    /// One try of the request, joined when one already runs.
    fn attempt(self: &Arc<Self>, key: &str) -> watch::Receiver<Option<Sent>> {
        let mut trying = self.trying.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some(running) = trying.get(key) {
            return running.clone();
        }
        let (tell, told) = watch::channel(None);
        trying.insert(key.to_string(), told.clone());
        let (link, key) = (Arc::clone(self), key.to_string());
        tokio::spawn(async move {
            let sent = link.try_hosts(&key).await;
            link.trying
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .remove(&key);
            let _ = tell.send(Some(sent));
        });
        told
    }

    async fn try_hosts(&self, key: &str) -> Sent {
        let Some(mut queued) = self.read(key) else {
            return Sent::Waits("The request is gone.".into());
        };
        if let Some((status, body)) = queued.answer {
            return Sent::Answer(ApiResponse { status, body });
        }
        if queued.in_replica {
            let why = serde_json::json!({
                "error": "An older version of this app sent this. Look whether it was done.",
                "code": "refused",
            });
            return Sent::Answer(ApiResponse {
                status: 409,
                body: why.to_string(),
            });
        }
        let pinned = !queued.host.is_empty();
        let hosts = if pinned {
            vec![queued.host.clone()]
        } else {
            self.ready().await
        };
        let mut why = "No Prism host is reachable; the request waits for one.".to_string();
        for host in hosts {
            queued.host.clone_from(&host);
            if let Err(err) = self.write(key, &queued) {
                return Sent::Waits(format!("This device can't keep the request: {err}"));
            }
            let post = self
                .http
                .post(format!("{host}{}", queued.path))
                .bearer_auth(&self.token)
                .header("Content-Type", "application/json")
                .body(queued.body.to_string());
            let (status, body) = match post.send().await {
                Ok(answer) => {
                    let status = answer.status().as_u16();
                    match answer.text().await {
                        Ok(body) => (status, body),
                        // It acted, and its answer broke off.
                        Err(_) => (504, String::new()),
                    }
                }
                Err(err) if err.is_connect() => continue,
                Err(_) => (504, String::new()),
            };
            let said: Value = serde_json::from_str(&body).unwrap_or_default();
            let code = said["code"].as_str().unwrap_or_default();
            let message = said["error"].as_str().unwrap_or_default();
            match (status, code) {
                // An older host has no such route.
                (404 | 405, "") | (401, _) | (403, "forbidden") | (503, "unavailable") => {
                    why = "No Prism host takes this device's requests.".into();
                    continue;
                }
                (503, "not_started") => {
                    why = message.to_string();
                    continue;
                }
                (408 | 429 | 500.., _) => {
                    // It may have acted: only this host is asked again.
                    return Sent::Waits(if message.is_empty() {
                        "Prism hasn't confirmed it yet; it is asked again.".into()
                    } else {
                        message.to_string()
                    });
                }
                _ => {
                    let status = i32::from(status);
                    queued.answer = Some((status, body.clone()));
                    // Unkept, the next ask gets it from the host again.
                    let _ = self.write(key, &queued);
                    if matches!(status, 200..300 | 404) {
                        self.close_question(&queued.path);
                    }
                    return Sent::Answer(ApiResponse { status, body });
                }
            }
        }
        // One that may have acted before is never given to anyone else.
        if !pinned {
            queued.host.clear();
            let _ = self.write(key, &queued);
        }
        Sent::Waits(why)
    }

    /// The question `path` answered is closed: it leaves the screens now.
    fn close_question(&self, path: &str) {
        let Some((_, question)) = path.split_once("/questions/") else {
            return;
        };
        let question = question.trim_end_matches("/answer").to_string();
        self.answered
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .insert(question);
        let shown = self.live.send_if_modified(|live| {
            let Some((_, live)) = live else {
                return false;
            };
            let open = self.open(Live::clone(live));
            let fewer = open.questions.len() < live.questions.len();
            *live = Arc::new(open);
            fewer
        });
        if shown {
            self.changed.send_modify(|n| *n += 1);
        }
    }

    /// `live` without the questions answered here.
    fn open(&self, mut live: Live) -> Live {
        let answered = self.answered.lock().unwrap_or_else(PoisonError::into_inner);
        live.questions
            .retain(|q| !answered.contains(&crate::api::segment(&q.question_id)));
        live
    }

    pub(crate) fn is_answered(&self, question_id: &str) -> bool {
        self.answered
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .contains(&crate::api::segment(question_id))
    }

    pub(crate) async fn any_host_healthy(&self) -> bool {
        !self.ready().await.is_empty()
    }

    /// Calls `POST /v1/device/api` on the first ready Prism host that serves it.
    /// Returns `None` if no host is reachable or none implements the route.
    pub(crate) async fn device_api(
        &self,
        method: &str,
        path: &str,
        body: Option<&str>,
        cluster_machine: &str,
        wait_seconds: u32,
    ) -> Option<ApiResponse> {
        let payload = serde_json::json!({
            "method": method,
            "path": path,
            "body": body,
            "clusterMachine": cluster_machine,
            "waitSeconds": wait_seconds,
        });
        let timeout = Duration::from_secs(u64::from(wait_seconds).saturating_add(15).clamp(15, 60));
        for host in self.ready().await {
            let resp = match self
                .http
                .post(format!("{host}/v1/device/api"))
                .bearer_auth(&self.token)
                .header("Content-Type", "application/json")
                .timeout(timeout)
                .body(payload.to_string())
                .send()
                .await
            {
                Ok(resp) => resp,
                Err(_) => continue,
            };
            let status = resp.status().as_u16();
            let text = match resp.text().await {
                Ok(text) => text,
                Err(_) => continue,
            };
            if matches!(status, 404 | 405 | 502 | 503 | 504) {
                continue;
            }
            if status == 200
                && let Ok(parsed) = serde_json::from_str::<Value>(&text)
                && let (Some(inner_status), Some(inner_body)) =
                    (parsed["status"].as_i64(), parsed["body"].as_str())
            {
                return Some(ApiResponse {
                    status: inner_status as i32,
                    body: inner_body.to_string(),
                });
            }
            return Some(ApiResponse {
                status: i32::from(status),
                body: text,
            });
        }
        None
    }

    /// The hosts that answer, in order of preference. One whose replica is
    /// stuck says `ok: false`, and still reaches T3: it comes after the others.
    async fn ready(&self) -> Vec<String> {
        let probes = self.hosts.iter().map(|host| {
            let probe = self.http.get(format!("{host}/v1/health")).timeout(PROBE);
            tokio::spawn(async move {
                let answer = probe.send().await.ok()?.text().await.ok()?;
                let answer: Value = serde_json::from_str(&answer).ok()?;
                answer["ok"].as_bool()
            })
        });
        let probes: Vec<_> = probes.collect();
        let (mut ready, mut stuck) = (Vec::new(), Vec::new());
        for (host, probe) in self.hosts.iter().zip(probes) {
            match probe.await {
                Ok(Some(true)) => ready.push(host.clone()),
                Ok(Some(false)) => stuck.push(host.clone()),
                _ => {}
            }
        }
        ready.append(&mut stuck);
        ready
    }

    /// The requests that wait, oldest first. Forgets old answers, and gives
    /// up on what no host took in all that time.
    fn waiting(&self) -> Vec<String> {
        let mut waiting = Vec::new();
        let now = now_unix();
        for file in std::fs::read_dir(&self.dir).into_iter().flatten().flatten() {
            let path = file.path();
            let Some(key) = path
                .file_name()
                .and_then(|n| n.to_str())
                .and_then(|n| n.strip_suffix(".json"))
            else {
                continue;
            };
            let Some(mut queued) = self.read(key) else {
                continue;
            };
            let old = now - queued.at > KEEP_SECS;
            match queued.answer {
                _ if queued.in_replica => {
                    if now - queued.at > 2 * KEEP_SECS {
                        self.forget(key);
                    }
                }
                Some(_) if now - queued.at > 2 * KEEP_SECS => self.forget(key),
                Some(_) => {}
                None if old => {
                    let why = serde_json::json!({
                        "error": "No Prism host took this request in time.", "code": "expired",
                    });
                    queued.answer = Some((504, why.to_string()));
                    let _ = self.write(key, &queued);
                }
                None => waiting.push((queued.at, key.to_string())),
            }
        }
        waiting.sort();
        waiting.into_iter().map(|(_, key)| key).collect()
    }

    /// `path` of a host that answers it: its JSON.
    async fn get(&self, host: &str, path: &str, answer: Duration) -> Option<Value> {
        let got = self
            .http
            .get(format!("{host}{path}"))
            .bearer_auth(&self.token)
            .timeout(answer)
            .send();
        let got = got.await.ok()?;
        if !got.status().is_success() {
            return None;
        }
        serde_json::from_str(&got.text().await.ok()?).ok()
    }

    /// Keeps [`HostLink::live`] current while the replica is open.
    pub(crate) async fn follow(self: Arc<Self>) {
        let mut pause = RETRY_FIRST;
        loop {
            for host in self.ready().await {
                while let Some(live) = self.next_live(&host).await {
                    pause = RETRY_FIRST;
                    let new = {
                        let last = self.live.borrow();
                        last.as_ref().map(|(_, l)| &l.revision) != Some(&live.revision)
                    };
                    self.live.send_modify(|shown| {
                        *shown = Some((Instant::now(), Arc::new(self.open(live))));
                    });
                    self.blind.send_replace(false);
                    if new {
                        self.changed.send_modify(|n| *n += 1);
                    }
                }
            }
            self.blind.send_replace(true);
            tokio::time::sleep(pause).await;
            // What was live is stale now: the screens show the replica again.
            let stale = self
                .live
                .borrow()
                .as_ref()
                .is_some_and(|(at, _)| at.elapsed() >= LIVE_FOR);
            if stale {
                self.live.send_replace(None);
                self.changed.send_modify(|n| *n += 1);
            }
            pause = (pause * 2).min(RETRY_MAX);
        }
    }

    async fn next_live(&self, host: &str) -> Option<Live> {
        let since = match self.live.borrow().as_ref() {
            Some((_, live)) => live.revision.clone(),
            None => String::new(),
        };
        let path = format!("/v1/threads/live?since={since}&wait={LIVE_WAIT_SECS}");
        serde_json::from_value(self.get(host, &path, LIVE_ANSWER).await?).ok()
    }

    /// What T3 runs now, when a host says so.
    pub(crate) async fn live(&self) -> Option<Arc<Live>> {
        let current = || {
            let live = self.live.borrow();
            let (at, live) = live.as_ref()?;
            (at.elapsed() < LIVE_FOR).then(|| Arc::clone(live))
        };
        if let Some(live) = current() {
            return Some(live);
        }
        let (mut live, mut blind) = (self.live.subscribe(), self.blind.subscribe());
        tokio::select! {
            _ = live.wait_for(Option::is_some) => {}
            _ = blind.wait_for(|b| *b) => {}
            _ = tokio::time::sleep(LIVE_FIRST) => {}
        }
        current()
    }

    /// Tells of each change of [`HostLink::live`].
    pub(crate) fn changes(&self) -> watch::Receiver<u64> {
        self.changed.subscribe()
    }

    /// A thread's status and steps from its T3, when a host answers.
    pub(crate) async fn steps(&self, segment: &str) -> Option<Value> {
        let host = self.ready().await.into_iter().next()?;
        let path = format!("/v1/threads/{segment}/activity");
        self.get(&host, &path, STEPS_ANSWER).await
    }

    /// The agents this device started, as the hosts answered.
    pub(crate) fn started(&self) -> Vec<Value> {
        std::fs::read_dir(&self.dir)
            .into_iter()
            .flatten()
            .flatten()
            .filter_map(|f| serde_json::from_str(&std::fs::read_to_string(f.path()).ok()?).ok())
            .filter(|q: &Queued| q.path == START)
            .filter_map(|q| {
                let (_, body) = q.answer.filter(|(status, _)| *status == 201)?;
                let mut body: Value = serde_json::from_str(&body).ok()?;
                Some(body["agent"].take()).filter(|agent| agent["id"].is_string())
            })
            .collect()
    }

    /// Sends what waits, again and again, while the replica is open.
    pub(crate) async fn run(self: Arc<Self>) {
        let mut pause = RETRY_FIRST;
        loop {
            let mut left = false;
            for key in self.waiting() {
                let mut tried = self.attempt(&key);
                let sent = tried.wait_for(Option::is_some).await.ok();
                left |= !matches!(sent.as_deref(), Some(Some(Sent::Answer(_))));
            }
            pause = if left {
                (pause * 2).min(RETRY_MAX)
            } else {
                RETRY_FIRST
            };
            tokio::time::sleep(pause).await;
        }
    }
}

/// Whether `origin` is a host the token may go to: TLS on NetBird's names,
/// or plain HTTP to this machine or a NetBird address.
fn private(origin: &str) -> bool {
    let Ok(url) = reqwest::Url::parse(origin) else {
        return false;
    };
    let host = url.host_str().unwrap_or_default();
    let bare = url.path() == "/"
        && url.query().is_none()
        && url.username().is_empty()
        && url.password().is_none();
    bare && match url.scheme() {
        "https" => host.ends_with(".netbird.cloud"),
        "http" => host
            .parse::<std::net::Ipv4Addr>()
            .is_ok_and(|ip| ip.is_loopback() || prism_worker::host::in_netbird_range(ip)),
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_token_goes_to_private_hosts_only() {
        for ok in [
            "https://demo-server.netbird.cloud:7414",
            "http://127.0.0.1:7412",
            "http://100.64.0.7:7412",
        ] {
            assert!(private(ok), "{ok}");
        }
        for bad in [
            "http://demo-server.netbird.cloud:7412",
            "https://prism.example.org",
            "https://netbird.cloud.example.org",
            "http://192.168.1.4:7412",
            "http://user@127.0.0.1:7412",
            "https://demo.netbird.cloud:7414/x",
            "",
        ] {
            assert!(!private(bad), "{bad}");
        }
    }
}
