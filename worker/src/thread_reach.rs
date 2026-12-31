//! Reaching the owner's T3 threads on every machine: by ID ([`read`],
//! [`route`]), by what they say and by who has to act on them
//! ([`search_threads`], `GET /v1/threads/search`).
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
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::sync::Arc;
use std::time::Duration;
use tokio::time::timeout;

/// The phone gives a request 25 s. A busy replica, a machine that sleeps and
/// the machines after it have to fit in it.
pub(crate) const STORAGE_WAIT: Duration = Duration::from_secs(2);
/// T3 tries each link for up to 3 s before it answers.
const LINKS_WAIT: Duration = Duration::from_secs(5);
/// For one machine, whatever ways lead to it.
const CALL_WAIT: Duration = Duration::from_secs(6);
const WORDS_WAIT: Duration = Duration::from_secs(6);
const EXCERPTS_WAIT: Duration = Duration::from_secs(6);

/// Threads one T3 lists per search, and what a search answers by default.
const SEARCH_LIMIT: usize = 20;
/// The words of a query searched one by one, at most.
const SEARCH_WORDS: usize = 5;
/// T3's own bounds for a query, in characters.
const QUERY_CHARS: std::ops::RangeInclusive<usize> = 2..=200;

/// T3 statuses of a thread that needs nobody now: a turn runs, or background
/// work or a watched pull request it waits for will start the next one.
const WORKING: [&str; 5] = ["preparing", "queued", "starting", "running", "waiting"];
/// Threads whose last message an open listing quotes, and reads at a time.
const EXCERPTS: usize = 40;
const EXCERPT_READS: usize = 8;
/// How much of that message: its start says what came of it, its end what
/// the thread wants from the owner.
const EXCERPT_START: usize = 200;
const EXCERPT_END: usize = 450;

/// The secret name this host's own T3 token goes by in [`Reach`]'s hubs.
const LOCAL_SECRET: &str = "PRISM_HOST_T3_MCP";

/// This process's copy of the paired sessions, for when its replica refuses
/// reads. Only its user reads it: it holds T3 tokens, as the replica does.
const SESSIONS_FILE: &str = "t3-sessions.json";

/// The paired T3 sessions, as the replica has them, or as they were kept here
/// when it doesn't answer.
pub(crate) async fn paired_sessions(state: &AppState) -> Vec<T3SessionRow> {
    kept(state, SESSIONS_FILE, state.client.list_t3_sessions())
        .await
        .unwrap_or_default()
}

/// What `read` has from the replica, or its last answer, kept in `file` of
/// the data directory, when the replica doesn't answer. None without both.
pub(crate) async fn kept<T: Serialize + DeserializeOwned + PartialEq>(
    state: &AppState,
    file: &str,
    read: impl Future<Output = Result<T, PrismError>>,
) -> Option<T> {
    let path = state.data_dir.join(file);
    let last = || -> Option<T> { serde_json::from_str(&std::fs::read_to_string(&path).ok()?).ok() };
    let why = match timeout(STORAGE_WAIT, read).await {
        Ok(Ok(now)) => {
            if last().as_ref() != Some(&now)
                && let Err(err) = crate::device_api::write_private(&path, &json!(now).to_string())
            {
                eprintln!("prism-worker: keeping {file} failed: {err}");
            }
            return Some(now);
        }
        Ok(Err(err)) => err.to_string(),
        Err(_) => "the replica didn't answer".into(),
    };
    eprintln!("prism-worker: using {file} as it was kept here: {why}");
    last()
}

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

/// What a machine's T3 answered, and the way it was asked.
pub(crate) struct Answered {
    pub host: String,
    pub client: String,
    pub via: String,
    pub value: Value,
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
        let mut sessions = paired_sessions(state).await;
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
                Ok(Ok(links)) => Some(links),
                _ => None,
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
        // Nobody could say which machines there are: they must not pass for asked.
        if !direct.is_empty() && links.iter().all(Option::is_none) {
            out.push(Machine {
                host: "the linked machines".into(),
                routes: Vec::new(),
            });
        }
        for (client, links) in direct.iter().zip(links) {
            for link in links
                .unwrap_or_default()
                .into_iter()
                .filter(|l| !l.environment_id.is_empty())
            {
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

    /// Asks one machine's T3, by its routes in turn. They share one wait, as a
    /// machine that hangs mostly does so on every route: only a route that
    /// fails at once leaves time for the next.
    async fn ask(&self, machine: &Machine, tool: &str, args: &Value) -> Asked {
        let failed = |client: &str, why: &str| {
            eprintln!(
                "prism-worker: {tool} on {} through {client} failed: {why}",
                machine.host
            );
        };
        let tries = async {
            for (client, via) in &machine.routes {
                match self.hub().call(client, via, tool, args.clone()).await {
                    Ok(value) => {
                        return Asked::Answer {
                            client: client.clone(),
                            via: via.clone(),
                            value,
                        };
                    }
                    Err(err) if err.code() == THREAD_NOT_FOUND => return Asked::NoThread,
                    // T3's messages may quote what it was asked.
                    Err(T3Error::Tool { code, .. }) => {
                        failed(client, &format!("T3 refused it ({code})"));
                    }
                    Err(T3Error::Other(_)) => failed(client, "no usable answer"),
                    Err(err) => failed(client, &err.to_string()),
                }
            }
            Asked::Silent
        };
        timeout(CALL_WAIT, tries).await.unwrap_or_else(|_| {
            failed("its T3s", "no answer in time");
            Asked::Silent
        })
    }

    /// Asks every machine's T3 at once; also the machines that didn't answer.
    pub(crate) async fn ask_all(&self, tool: &str, args: &Value) -> (Vec<Answered>, Vec<String>) {
        let machines = self.machines().await;
        let answers = join_all(machines.iter().map(|m| self.ask(m, tool, args))).await;
        Self::sorted(machines, answers)
    }

    /// [`Reach::ask_all`] for the threads `args` lists, every page of them.
    pub(crate) async fn list_all(&self, args: &Value) -> (Vec<Answered>, Vec<String>) {
        let machines = self.machines().await;
        let answers = join_all(machines.iter().map(|m| self.list(m, args))).await;
        Self::sorted(machines, answers)
    }

    /// The threads one machine's T3 lists, every page of them: half a list
    /// is no answer. T3 cuts a page by size too.
    async fn list(&self, machine: &Machine, args: &Value) -> Asked {
        let mut args = args.clone();
        let mut threads = Vec::new();
        loop {
            let Asked::Answer { client, via, value } =
                self.ask(machine, "t3_thread_list", &args).await
            else {
                return Asked::Silent;
            };
            threads.extend(value["threads"].as_array().into_iter().flatten().cloned());
            match value["nextCursor"].as_i64() {
                Some(next) if Some(next) > args["cursor"].as_i64() => args["cursor"] = json!(next),
                _ => {
                    let value = json!({"threads": threads});
                    return Asked::Answer { client, via, value };
                }
            }
        }
    }

    fn sorted(machines: Vec<Machine>, answers: Vec<Asked>) -> (Vec<Answered>, Vec<String>) {
        let (mut answered, mut silent) = (Vec::new(), Vec::new());
        for (machine, answer) in machines.into_iter().zip(answers) {
            match answer {
                Asked::Answer { client, via, value } => answered.push(Answered {
                    host: machine.host,
                    client,
                    via,
                    value,
                }),
                _ => silent.push(machine.host),
            }
        }
        (answered, silent)
    }

    /// Reads the thread wherever it is: the first T3 that has it.
    pub(crate) async fn find(&self, args: &Value) -> Result<(ThreadRoute, Value), Unreached> {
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

/// The ID a thread has now: T3 may have moved one of Prism's agents since.
pub(crate) async fn current_id(state: &AppState, id: String) -> String {
    match timeout(STORAGE_WAIT, state.client.get_agent(&id)).await {
        Ok(Ok(Some(agent))) => agent.thread_id,
        _ => id,
    }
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
    read_through(state, &Reach::of(state).await, id, args).await
}

/// [`read`] with a [`Reach`] the caller has.
pub(crate) async fn read_through(
    state: &AppState,
    reach: &Reach,
    id: &str,
    args: Value,
) -> Result<(ThreadRoute, Value), Unreached> {
    if let Some(route) = recorded_route(state, reach, id).await? {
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
        None => {
            let args =
                json!({"threadId": id, "view": "messages", "limit": 1, "maxCharsPerItem": 1});
            reach.find(&args).await?.0
        }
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
    /// Without a query: the threads put away so, instead of the open ones.
    #[serde(default)]
    state: String,
}

/// What a thread can be put away as, by `t3_thread_list`'s filters.
const PUT_AWAY: [&str; 3] = ["snoozed", "settled", "archived"];

/// A thread a search found.
#[derive(Debug, Default)]
struct Hit {
    host: String,
    /// T3's match: `{threadId, title, link, source, snippet?, messageCreatedAt?}`.
    found: Value,
    /// Its place in its machine's answer.
    rank: usize,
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

/// The threads the whole query matched, then those with only some of its
/// words, the rarer ones first. Among equals titles come before messages, and
/// the machines take turns, each in its T3's order.
fn rank(whole: Vec<(String, Value)>, by_word: Vec<(String, String, Value)>) -> Vec<Hit> {
    let mut hits: Vec<Hit> = Vec::new();
    let mut at: BTreeMap<String, usize> = BTreeMap::new();
    let mut add = |host: &str, rank: usize, found: &Value| {
        *at.entry(text(found, "threadId")).or_insert_with(|| {
            hits.push(Hit {
                host: host.into(),
                found: found.clone(),
                rank,
                ..Hit::default()
            });
            hits.len() - 1
        })
    };
    let whole: Vec<usize> = whole
        .iter()
        .flat_map(|(host, v)| matches(v).enumerate().map(move |(rank, m)| (host, rank, m)))
        .map(|(host, rank, m)| add(host, rank, m))
        .collect();
    let mut threads_with: BTreeMap<String, Vec<usize>> = BTreeMap::new();
    for (host, word, value) in &by_word {
        for (rank, m) in matches(value).enumerate() {
            let hit = add(host, rank, m);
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
            .then_with(|| a.rank.cmp(&b.rank))
    });
    hits
}

/// `GET /v1/threads/search?q=&limit=`: the owner's threads on every machine
/// that match by title, branch, pull request, project or message, archived
/// and subagent threads left out. A query of several words also finds the
/// threads with only some of them (`words` says which), after the full
/// matches. `more` says that others match too, `unanswered` names the
/// machines that weren't searched. Without a query, every open thread
/// ([`open_threads`]), or with `state` those put away ([`put_away_threads`]).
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
    if query.is_empty() && !q.state.is_empty() {
        if !PUT_AWAY.contains(&q.state.as_str()) {
            return error(
                StatusCode::BAD_REQUEST,
                "state is snoozed, settled or archived.",
                "invalid",
            );
        }
        let limit = q.limit.unwrap_or(SEARCH_LIMIT).clamp(1, 50);
        return put_away_threads(&Reach::of(&state).await, &q.state, limit).await;
    }
    if query.is_empty() {
        return open_threads(&Reach::of(&state).await).await;
    }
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
    .collect::<Vec<_>>();
    let cut = whole
        .iter()
        .map(|(_, v)| v)
        .chain(by_word.iter().map(|(_, _, v)| v))
        .any(|v| matches(v).count() >= SEARCH_LIMIT);
    let hits = rank(whole, by_word);
    let more = cut || hits.len() > limit;
    let threads: Vec<Value> = hits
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
    Json(json!({"threads": threads, "more": more, "unanswered": unanswered})).into_response()
}

// --- Open threads ----------------------------------------------------------

/// A thread the owner has neither settled, snoozed nor archived.
struct Open {
    host: String,
    client: String,
    via: String,
    /// `asks` (a question or an approval), `ended` (its turn is over: the
    /// owner's move) or `working`.
    state: &'static str,
    /// T3's row of it (`t3_thread_list`).
    listed: Value,
    /// Its last message's start and end.
    said: Option<(String, String)>,
}

impl Reach {
    /// The machine's open threads; None when its T3 didn't answer. A copy
    /// left behind when a thread moved to another machine isn't one.
    async fn open_on(&self, machine: &Machine) -> Option<Vec<Open>> {
        let args = json!({"allProjects": true, "settled": false, "snoozed": false,
                          "includeSubagents": false, "limit": 100});
        let Asked::Answer { client, via, value } = self.list(machine, &args).await else {
            return None;
        };
        let listed = value["threads"].as_array().into_iter().flatten();
        let here = listed.filter(|t| t["movedTo"].is_null());
        Some(
            here.map(|t| Open {
                host: machine.host.clone(),
                client: client.clone(),
                via: via.clone(),
                state: if t["waitingForInput"] == true {
                    "asks"
                } else if WORKING.contains(&t["status"].as_str().unwrap_or_default()) {
                    "working"
                } else {
                    "ended"
                },
                listed: t.clone(),
                said: None,
            })
            .collect(),
        )
    }

    /// The start and end of what the thread last said.
    async fn last_said(&self, t: &Open) -> Option<(String, String)> {
        let args = json!({"threadId": t.listed["threadId"], "view": "messages", "limit": 3,
                          "maxCharsPerItem": 20_000});
        let read = self
            .hub()
            .call(&t.client, &t.via, "t3_thread_read", args)
            .await
            .ok()?;
        let last = read["items"]
            .as_array()?
            .iter()
            .filter(|i| i["type"] == "assistant_message")
            .max_by_key(|i| i["position"].as_i64())?;
        Some(excerpt(last["text"].as_str()?))
    }
}

/// `text`'s start, and its end when that leaves something out.
fn excerpt(text: &str) -> (String, String) {
    let text: Vec<char> = text.trim().chars().collect();
    if text.len() <= EXCERPT_START + EXCERPT_END {
        return (text.into_iter().collect(), String::new());
    }
    (
        text[..EXCERPT_START].iter().collect(),
        text[text.len() - EXCERPT_END..].iter().collect(),
    )
}

/// Every open thread on every machine: those that need the owner first (they
/// ask, or their turn ended) with what they last said, then those working,
/// each newest change first.
async fn open_threads(reach: &Reach) -> Response {
    let machines = reach.machines().await;
    let answers = join_all(
        machines
            .iter()
            .map(|m| async move { timeout(CALL_WAIT, reach.open_on(m)).await.ok().flatten() }),
    )
    .await;
    let mut threads = Vec::new();
    let mut unanswered = Vec::new();
    for (machine, answer) in machines.iter().zip(answers) {
        match answer {
            Some(open) => threads.extend(open),
            None => unanswered.push(machine.host.clone()),
        }
    }
    if unanswered.len() == machines.len() {
        return Unreached::Silent(unanswered).into_response();
    }
    // The times are T3's, all in UTC and of one form.
    threads.sort_by_key(|t| std::cmp::Reverse(text(&t.listed, "updatedAt")));
    threads.sort_by_key(|t| {
        ["asks", "ended", "working"]
            .iter()
            .position(|s| *s == t.state)
    });
    let reads: Vec<_> = threads
        .iter()
        .enumerate()
        .filter(|(_, t)| t.state != "working")
        .take(EXCERPTS)
        .map(|(at, t)| async move { (at, reach.last_said(t).await) })
        .collect();
    let mut reads = futures_util::stream::iter(reads).buffer_unordered(EXCERPT_READS);
    let mut said = BTreeMap::new();
    let _ = timeout(EXCERPTS_WAIT, async {
        while let Some((at, words)) = reads.next().await {
            said.insert(at, words);
        }
    })
    .await;
    drop(reads);
    for (at, words) in said {
        threads[at].said = words;
    }
    let threads: Vec<Value> = threads
        .into_iter()
        .map(|t| {
            let (starts, ends) = t.said.unwrap_or_default();
            json!({
                "id": t.listed["threadId"],
                "environmentId": crate::threads::environment_from_link(&text(&t.listed, "link")),
                "host": t.host,
                "title": t.listed["title"],
                "state": t.state,
                "status": t.listed["status"],
                "updatedAt": t.listed["updatedAt"],
                "starts": starts,
                "ends": ends,
            })
        })
        .collect();
    unanswered.sort();
    Json(json!({"threads": threads, "unanswered": unanswered})).into_response()
}

/// The threads the owner snoozed, settled or archived (`state`) on every
/// machine, newest change first: to find one that no search or open listing
/// has.
async fn put_away_threads(reach: &Reach, state: &str, limit: usize) -> Response {
    let mut args = json!({"allProjects": true, "includeSubagents": false, "limit": limit});
    args[state] = json!(true);
    let (answers, mut unanswered) = reach.ask_all("t3_thread_list", &args).await;
    if answers.is_empty() {
        return Unreached::Silent(unanswered).into_response();
    }
    let mut more = false;
    let mut threads = Vec::new();
    for answer in answers {
        more |= !answer.value["nextCursor"].is_null();
        let listed = answer.value["threads"].as_array().into_iter().flatten();
        threads.extend(listed.filter(|t| t["movedTo"].is_null()).map(|t| {
            json!({
                "id": t["threadId"],
                "environmentId": crate::threads::environment_from_link(&text(t, "link")),
                "host": answer.host,
                "title": t["title"],
                "status": t["status"],
                "updatedAt": t["updatedAt"],
                "snoozedUntil": t["snoozedUntil"],
            })
        }));
    }
    threads.sort_by_key(|t| std::cmp::Reverse(text(t, "updatedAt")));
    more |= threads.len() > limit;
    threads.truncate(limit);
    unanswered.sort();
    Json(json!({"threads": threads, "more": more, "unanswered": unanswered})).into_response()
}

#[cfg(test)]
mod tests;
