//! Reaching the owner's T3 threads on every machine: by ID ([`read`],
//! [`route`]) and by what they say ([`search_threads`], `GET
//! /v1/threads/search`).
//!
//! Prism's own rows (`running_threads`, `thread_finishes`) name the machine
//! of a thread the scans saw lately, and that machine is asked first. They
//! are only a shortcut: a thread the scans never saw or have forgotten, a
//! machine this process has no session with, or a replica that refuses reads
//! for a while must not hide a thread T3 still has. Then every T3 is asked,
//! this host's own first and the others through their paired sessions or the
//! links the reachable T3s have to them. A `prism host` needs nothing from
//! the replica for that.
//!
//! Searching is T3's (`t3_thread_search`: titles, branches, pull requests,
//! projects and messages). What was searched and found is the owner's: the
//! logs only say which machine didn't answer.

use crate::admin::error;
use crate::authorize::DeviceIdentity;
use crate::config::Config;
use crate::http::AppState;
use crate::t3::{Secrets, T3Error, T3Hub, THREAD_NOT_FOUND};
use axum::{
    Extension, Json,
    extract::{Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use futures_util::future::join_all;
use futures_util::stream::{FuturesUnordered, StreamExt};
use rocky_prism::{PrismError, T3SessionRow};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::sync::Arc;
use std::time::Duration;
use tokio::time::timeout;

/// The phone gives a request 25 s. A busy replica, a machine that sleeps and
/// the machines after it have to fit in it.
const STORAGE_WAIT: Duration = Duration::from_secs(2);
const LINKS_WAIT: Duration = Duration::from_secs(4);
const CALL_WAIT: Duration = Duration::from_secs(6);
const WORDS_WAIT: Duration = Duration::from_secs(6);

/// Threads one T3 lists per search, and what a search answers by default.
const SEARCH_LIMIT: usize = 20;
/// The words of a query searched one by one, at most.
const SEARCH_WORDS: usize = 5;
/// T3's own bounds for a query, in characters.
const QUERY_CHARS: std::ops::RangeInclusive<usize> = 2..=200;

/// The secret name this host's own T3 token goes by in [`Reach`]'s hubs.
const LOCAL_SECRET: &str = "PRISM_HOST_T3_MCP";

/// Where a thread runs, and the T3 (and its link) Prism calls for it.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub(crate) struct ThreadRoute {
    pub host: String,
    pub client: String,
    pub via: String,
    pub title: String,
}

/// Why a thread couldn't be reached.
#[derive(Debug)]
pub(crate) enum Unreached {
    /// Two machines claim it: Prism doesn't pick one.
    Conflict(String),
    /// Every T3 answered, and none has it.
    Missing,
    /// None that answered has it; these machines didn't answer.
    Silent(Vec<String>),
}

impl Unreached {
    pub(crate) fn status(&self) -> (StatusCode, String, &'static str) {
        match self {
            Self::Conflict(message) => (StatusCode::CONFLICT, message.clone(), "conflict"),
            Self::Missing => (
                StatusCode::NOT_FOUND,
                "No T3 has that thread.".into(),
                "not_found",
            ),
            Self::Silent(hosts) if hosts.is_empty() => (
                StatusCode::BAD_GATEWAY,
                "Prism reaches no T3 right now.".into(),
                "unavailable",
            ),
            Self::Silent(hosts) => (
                StatusCode::BAD_GATEWAY,
                format!(
                    "No T3 that answered has that thread; no answer from {}.",
                    hosts.join(", ")
                ),
                "unavailable",
            ),
        }
    }
}

impl IntoResponse for Unreached {
    fn into_response(self) -> Response {
        let (status, message, code) = self.status();
        error(status, message, code)
    }
}

/// One machine, and the ways to its T3 (the T3 to call, the link to call it
/// through), best first. None: a machine some T3 links, but not reachably.
#[derive(Debug)]
struct Machine {
    host: String,
    routes: Vec<(String, String)>,
}

enum Asked {
    Answer {
        client: String,
        via: String,
        value: Value,
    },
    NoThread,
    Silent,
}

/// What it takes to call every T3 this process reaches.
pub(crate) struct Reach {
    cfg: Arc<Config>,
    secrets: Secrets,
    sessions: Vec<T3SessionRow>,
    /// This host's own machine, when it has a session with its T3.
    local: Option<String>,
}

impl Reach {
    /// The local T3 (on a `prism host`), the configured ones and the paired
    /// ones. The paired sessions are in the replica; without it the local
    /// T3's links still reach the other machines.
    pub(crate) async fn of(state: &AppState) -> Self {
        let mut sessions = match timeout(STORAGE_WAIT, state.client.list_t3_sessions()).await {
            Ok(Ok(rows)) => rows,
            Ok(Err(err)) => {
                eprintln!("prism-worker: reaching T3 without the paired sessions: {err}");
                Vec::new()
            }
            Err(_) => {
                eprintln!(
                    "prism-worker: reaching T3 without the paired sessions: the replica didn't answer"
                );
                Vec::new()
            }
        };
        let mut cfg = (*state.cfg).clone();
        let mut secrets = Arc::clone(&state.secrets);
        let mut local = None;
        if let Some((machine, t3)) = &state.local_t3
            && let Some(token) = t3.mcp_token.clone()
        {
            let own = cfg.machines.entry(machine.clone()).or_default();
            own.t3 = None;
            own.via.clear();
            own.t3_url = t3.origin.clone();
            own.t3_token = LOCAL_SECRET.into();
            sessions.retain(|s| !s.machine.eq_ignore_ascii_case(machine));
            let others = secrets;
            secrets = Arc::new(move |name: &str| {
                if name == LOCAL_SECRET {
                    Some(token.clone())
                } else {
                    others(name)
                }
            });
            local = Some(machine.clone());
        }
        Self {
            cfg: Arc::new(cfg),
            secrets,
            sessions,
            local,
        }
    }

    /// A hub with connections of its own: a hub makes its calls to one T3 one
    /// after the other, and a machine behind a dead link must not hold up the
    /// others linked by the same T3.
    pub(crate) fn hub(&self) -> T3Hub {
        let hub = T3Hub::new(Arc::clone(&self.cfg), Arc::clone(&self.secrets));
        hub.load_paired_sessions(&self.sessions);
        hub
    }

    /// Every machine whose T3 Prism calls itself or through a link.
    async fn machines(&self) -> Vec<Machine> {
        let hub = self.hub();
        let mut direct = hub.direct_machines().await;
        direct.sort_by_key(|m| self.local.as_ref() != Some(m));
        let links = join_all(direct.iter().map(|m| async move {
            match timeout(LINKS_WAIT, self.hub().environment_links(m)).await {
                Ok(Ok(links)) => links,
                _ => Vec::new(),
            }
        }))
        .await;
        let mut out: Vec<Machine> = direct
            .iter()
            .map(|m| Machine {
                host: m.clone(),
                routes: vec![(m.clone(), String::new())],
            })
            .collect();
        for (client, links) in direct.iter().zip(links) {
            for link in links.into_iter().filter(|l| !l.environment_id.is_empty()) {
                let host = hub.link_host(&link.label);
                let at = match out.iter().position(|m| m.host.eq_ignore_ascii_case(&host)) {
                    Some(at) => at,
                    None => {
                        out.push(Machine {
                            host,
                            routes: Vec::new(),
                        });
                        out.len() - 1
                    }
                };
                if link.status.is_empty() || link.status == "reachable" {
                    out[at].routes.push((client.clone(), link.environment_id));
                }
            }
        }
        out
    }

    /// Asks one machine's T3, by its routes in turn until one answers.
    async fn ask(&self, machine: &Machine, tool: &str, args: &Value) -> Asked {
        for (client, via) in &machine.routes {
            let hub = self.hub();
            let why = match timeout(CALL_WAIT, hub.call(client, via, tool, args.clone())).await {
                Ok(Ok(value)) => {
                    return Asked::Answer {
                        client: client.clone(),
                        via: via.clone(),
                        value,
                    };
                }
                Ok(Err(err)) if err.code() == THREAD_NOT_FOUND => return Asked::NoThread,
                // A tool's message may quote what it was asked.
                Ok(Err(T3Error::Tool { code, .. })) => format!("T3 refused it ({code})"),
                Ok(Err(err)) => err.to_string(),
                Err(_) => "no answer in time".into(),
            };
            eprintln!(
                "prism-worker: {tool} on {} through {client} failed: {why}",
                machine.host
            );
        }
        Asked::Silent
    }

    /// Reads the thread wherever it is: the first T3 that has it.
    async fn find(&self, args: &Value) -> Result<(ThreadRoute, Value), Unreached> {
        let machines = self.machines().await;
        let mut asked: FuturesUnordered<_> = machines
            .iter()
            .map(|m| async move { (m, self.ask(m, "t3_thread_read", args).await) })
            .collect();
        let mut silent = Vec::new();
        while let Some((machine, answer)) = asked.next().await {
            match answer {
                Asked::Answer { client, via, value } => {
                    return Ok((route_of(machine, client, via, &value), value));
                }
                Asked::NoThread => {}
                Asked::Silent => silent.push(machine.host.clone()),
            }
        }
        Err(nowhere(&machines, silent))
    }

    /// The one machine that has the thread, asking all of them: a message
    /// must not go to a copy another machine left behind.
    async fn find_only(&self, id: &str) -> Result<ThreadRoute, Unreached> {
        let args = json!({"threadId": id, "view": "messages", "limit": 1, "maxCharsPerItem": 1});
        let machines = self.machines().await;
        let answers = join_all(
            machines
                .iter()
                .map(|m| self.ask(m, "t3_thread_read", &args)),
        )
        .await;
        let mut found = Vec::new();
        let mut silent = Vec::new();
        for (machine, answer) in machines.iter().zip(answers) {
            match answer {
                Asked::Answer { client, via, value } => {
                    found.push(route_of(machine, client, via, &value));
                }
                Asked::NoThread => {}
                Asked::Silent => silent.push(machine.host.clone()),
            }
        }
        if found.len() > 1 {
            let hosts: Vec<&str> = found.iter().map(|r| r.host.as_str()).collect();
            return Err(Unreached::Conflict(format!(
                "Multiple hosts have thread {id}: {}.",
                hosts.join(", ")
            )));
        }
        found.pop().ok_or_else(|| nowhere(&machines, silent))
    }
}

fn nowhere(machines: &[Machine], mut silent: Vec<String>) -> Unreached {
    if silent.is_empty() && !machines.is_empty() {
        return Unreached::Missing;
    }
    silent.sort();
    Unreached::Silent(silent)
}

fn route_of(machine: &Machine, client: String, via: String, read: &Value) -> ThreadRoute {
    ThreadRoute {
        host: machine.host.clone(),
        client,
        via,
        title: text(&read["thread"], "title"),
    }
}

fn text(value: &Value, key: &str) -> String {
    value[key].as_str().unwrap_or_default().to_string()
}

/// Where the thread runs from what Prism's scans saw; None when they didn't,
/// or when the replica can't say right now.
async fn recorded(state: &AppState, id: &str) -> Result<Option<ThreadRoute>, Unreached> {
    let lookup = async {
        if let Some(t) = state
            .client
            .running_thread_for_owner(id, (state.now_fn)())
            .await?
        {
            return Ok(Some(ThreadRoute {
                host: t.host,
                client: t.client,
                via: t.via,
                title: t.title,
            }));
        }
        Ok(state
            .client
            .list_thread_finishes(&[])
            .await?
            .into_iter()
            .find(|r| r.thread_id == id)
            .map(|r| ThreadRoute {
                host: r.host,
                client: r.client,
                via: r.via,
                title: r.title,
            }))
    };
    match timeout(STORAGE_WAIT, lookup).await {
        Ok(Ok(route)) => Ok(route),
        Ok(Err(PrismError::Conflict(message))) => Err(Unreached::Conflict(message)),
        Ok(Err(err)) => {
            eprintln!("prism-worker: asking every T3 for a thread: {err}");
            Ok(None)
        }
        Err(_) => {
            eprintln!("prism-worker: asking every T3 for a thread: the replica didn't answer");
            Ok(None)
        }
    }
}

/// [`recorded`], as this process calls it: a `prism host`'s own threads go
/// to its own T3 whatever T3 the row was seen through. None when it has no
/// session with the T3 the row names.
async fn recorded_route(
    state: &AppState,
    reach: &Reach,
    id: &str,
) -> Result<Option<ThreadRoute>, Unreached> {
    let Some(mut route) = recorded(state, id).await? else {
        return Ok(None);
    };
    if let Some(local) = &reach.local
        && local.eq_ignore_ascii_case(&route.host)
    {
        route.client.clone_from(local);
        route.via.clear();
    }
    Ok(reach.hub().has_client(&route.client).then_some(route))
}

/// `t3_thread_read` with `args` (whose `threadId` is `id`) on the T3 that has
/// the thread.
pub(crate) async fn read(
    state: &AppState,
    id: &str,
    args: Value,
) -> Result<(ThreadRoute, Value), Unreached> {
    let reach = Reach::of(state).await;
    if let Some(route) = recorded_route(state, &reach, id).await? {
        let machine = Machine {
            host: route.host.clone(),
            routes: vec![(route.client.clone(), route.via.clone())],
        };
        if let Asked::Answer { value, .. } = reach.ask(&machine, "t3_thread_read", &args).await {
            return Ok((route, value));
        }
    }
    reach.find(&args).await
}

/// The route a message to the thread takes, and the hub to send it with. The
/// caller sends once: only a read is repeated elsewhere.
pub(crate) async fn route(state: &AppState, id: &str) -> Result<(ThreadRoute, T3Hub), Unreached> {
    let reach = Reach::of(state).await;
    let route = match recorded_route(state, &reach, id).await? {
        Some(route) => route,
        None => reach.find_only(id).await?,
    };
    Ok((route, reach.hub()))
}

// --- Search ----------------------------------------------------------------

#[derive(Deserialize)]
pub(crate) struct SearchQuery {
    #[serde(default)]
    q: String,
    #[serde(default)]
    limit: Option<usize>,
}

/// A thread a search found.
#[derive(Debug, Default)]
struct Hit {
    host: String,
    /// T3's match: `{threadId, title, link, source, snippet?, messageCreatedAt?}`.
    found: Value,
    /// The whole query matched, not only some of its words.
    whole: bool,
    words: Vec<String>,
    /// How telling its words are: one that few threads have counts more.
    weight: f64,
}

/// The words of `query` worth searching alone, when it has more than one.
fn words(query: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for word in query.split(|c: char| !c.is_alphanumeric()) {
        let word = word.to_lowercase();
        if word.chars().count() >= 3 && !out.contains(&word) {
            out.push(word);
        }
    }
    // The longest say the most; "the" and "about" go first when there are many.
    out.sort_by_key(|w| std::cmp::Reverse(w.chars().count()));
    out.truncate(SEARCH_WORDS);
    if out.len() < 2 { Vec::new() } else { out }
}

fn matches(value: &Value) -> impl Iterator<Item = &Value> {
    value["matches"]
        .as_array()
        .into_iter()
        .flatten()
        .filter(|m| m["threadId"].as_str().is_some_and(|id| !id.is_empty()))
}

/// The threads the whole query matched, in T3's order per machine (titles
/// before messages), then those with only some of its words.
fn rank(whole: Vec<(String, Value)>, by_word: Vec<(String, String, Value)>) -> Vec<Hit> {
    let mut hits: Vec<Hit> = Vec::new();
    let mut at: BTreeMap<String, usize> = BTreeMap::new();
    let mut add = |host: &str, found: &Value| {
        *at.entry(text(found, "threadId")).or_insert_with(|| {
            hits.push(Hit {
                host: host.into(),
                found: found.clone(),
                ..Hit::default()
            });
            hits.len() - 1
        })
    };
    let whole: Vec<usize> = whole
        .iter()
        .flat_map(|(host, v)| matches(v).map(move |m| (host, m)))
        .map(|(host, m)| add(host, m))
        .collect();
    let mut threads_with: BTreeMap<String, Vec<usize>> = BTreeMap::new();
    for (host, word, value) in &by_word {
        for m in matches(value) {
            let hit = add(host, m);
            threads_with.entry(word.clone()).or_default().push(hit);
        }
    }
    for hit in whole {
        hits[hit].whole = true;
    }
    for (word, found) in threads_with {
        let weight = 1.0 / found.len() as f64;
        for hit in found {
            hits[hit].words.push(word.clone());
            hits[hit].weight += weight;
        }
    }
    let title = |h: &Hit| h.found["source"] == "title";
    hits.sort_by(|a, b| {
        b.whole
            .cmp(&a.whole)
            .then_with(|| {
                if a.whole {
                    std::cmp::Ordering::Equal
                } else {
                    b.weight.total_cmp(&a.weight)
                }
            })
            .then_with(|| title(b).cmp(&title(a)))
    });
    hits
}

/// `GET /v1/threads/search?q=&limit=`: the owner's threads on every machine
/// that match by title, branch, pull request, project or message, archived
/// and subagent threads left out. A query of several words also finds the
/// threads with only some of them (`words` says which), after the full
/// matches. `unanswered` names the machines that weren't searched.
pub(crate) async fn search_threads(
    State(state): State<AppState>,
    device: Option<Extension<DeviceIdentity>>,
    Query(q): Query<SearchQuery>,
) -> Response {
    if device.is_none() {
        return error(
            StatusCode::FORBIDDEN,
            "A configured Prism device is required.",
            "forbidden",
        );
    }
    let query = q.q.trim();
    if !QUERY_CHARS.contains(&query.chars().count()) {
        return error(
            StatusCode::BAD_REQUEST,
            "Search for 2 to 200 characters.",
            "invalid",
        );
    }
    let limit = q.limit.unwrap_or(SEARCH_LIMIT).clamp(1, 50);
    let reach = Reach::of(&state).await;
    let machines = reach.machines().await;
    let args = |query: &str| json!({"query": query, "limit": SEARCH_LIMIT});
    let whole_args = args(query);
    let answers = join_all(
        machines
            .iter()
            .map(|m| reach.ask(m, "t3_thread_search", &whole_args)),
    )
    .await;
    let mut whole = Vec::new();
    let mut answered = Vec::new();
    let mut unanswered = Vec::new();
    for (machine, answer) in machines.iter().zip(answers) {
        match answer {
            Asked::Answer { client, via, value } => {
                whole.push((machine.host.clone(), value));
                answered.push((machine.host.as_str(), client, via));
            }
            _ => unanswered.push(machine.host.clone()),
        }
    }
    if answered.is_empty() {
        return Unreached::Silent(unanswered).into_response();
    }
    let found: usize = whole.iter().map(|(_, v)| matches(v).count()).sum();
    let words = if found >= limit {
        Vec::new()
    } else {
        words(query)
    };
    let by_word = join_all(answered.iter().map(|(host, client, via)| {
        let (reach, words, args) = (&reach, &words, &args);
        async move {
            let hub = reach.hub();
            let mut found = Vec::new();
            let _ = timeout(WORDS_WAIT, async {
                for word in words {
                    if let Ok(v) = hub.call(client, via, "t3_thread_search", args(word)).await {
                        found.push((host.to_string(), word.clone(), v));
                    }
                }
            })
            .await;
            found
        }
    }))
    .await
    .into_iter()
    .flatten()
    .collect();
    let threads: Vec<Value> = rank(whole, by_word)
        .into_iter()
        .take(limit)
        .map(|h| {
            json!({
                "id": h.found["threadId"],
                "environmentId": crate::threads::environment_from_link(&text(&h.found, "link")),
                "host": h.host,
                "title": h.found["title"],
                "source": h.found["source"],
                "snippet": h.found["snippet"],
                "at": h.found["messageCreatedAt"],
                "words": if h.whole { Value::Null } else { json!(h.words) },
            })
        })
        .collect();
    unanswered.sort();
    Json(json!({"threads": threads, "unanswered": unanswered})).into_response()
}

#[cfg(test)]
mod tests;
