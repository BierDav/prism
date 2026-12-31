//! Finished T3 threads for the phone (`thread.finished`), sent only while the
//! owner is away from their Macs (rocky-prism's `presence.rs`).
//!
//! Every scan lists the active threads on every T3 Prism reaches (the
//! question scanner reads the same listing) and keeps a `thread_finishes`
//! row per thread it may tell about: top-level threads that are not Prism's
//! own agents (those push `agent.finished`), not subagents or delegated
//! work. A watched thread no longer listed active has ended its turn; so has
//! one among the last threads to end that the scans never saw running (a
//! turn shorter than a scan). The leader reads the turn's end and final
//! message from T3 and holds it; every tick then asks
//! [`rocky_prism::finish_decision`] whether to send it now, keep holding it
//! while the owner is at a Mac, or drop it because they used a Mac after it
//! ended.
//!
//! A turn the phone was told about is taken back (`thread.cleared`) once it no
//! longer matters: the thread runs again, or T3 shows the owner dealt with it
//! (read it after it ended, settled, snoozed or archived it).

use crate::push::Pusher;
use crate::t3::T3Hub;
use rocky_prism::{
    FinishDecision, Notification, PROJECT_ICON_CHECK_SECS, PROJECT_ICON_MAX_BYTES, PrismClient,
    ProjectIconRow, RUNNING_THREAD_REFRESH_SECS, RunningThreadRow, T3ClientSessionRow,
    THREAD_ACTIVE, THREAD_CLEARED, THREAD_HELD, THREAD_SEEN, THREAD_SENT, THREAD_SKIPPED,
    ThreadFinishRow, finish_decision, truncate,
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::{BTreeMap, BTreeSet};

/// A thread T3 lists as active: running, about to, or waiting for an answer.
pub(crate) const ACTIVE_STATUSES: [&str; 5] =
    ["preparing", "queued", "starting", "running", "waiting"];
/// How a turn that is worth telling about ends.
const ENDED_STATUSES: [&str; 3] = ["idle", "completed", "failed"];
/// How many of the threads that ended last a scan looks at for turns it never
/// saw running.
const RECENT_LIMIT: usize = 20;
/// A turn the scans never saw running counts when it ended this recently.
const RECENT_SECS: i64 = 5 * 60;
/// A watched thread T3 can't read for this long is forgotten.
const GIVE_UP_SECS: i64 = 24 * 60 * 60;
/// How long ended threads' rows stay.
const KEEP_SECS: i64 = 7 * 24 * 60 * 60;
const MAX_BODY: usize = 1000;

/// T3 sends `null` for a field it has no value for.
fn null_default<'de, D, T>(d: D) -> Result<T, D::Error>
where
    D: serde::Deserializer<'de>,
    T: Default + Deserialize<'de>,
{
    Ok(Option::<T>::deserialize(d)?.unwrap_or_default())
}

/// One thread of `t3_thread_list`.
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ListedThread {
    #[serde(default, deserialize_with = "null_default")]
    pub thread_id: String,
    #[serde(default, deserialize_with = "null_default")]
    pub title: String,
    #[serde(default, deserialize_with = "null_default")]
    pub link: String,
    #[serde(default, deserialize_with = "null_default")]
    pub status: String,
    #[serde(default, deserialize_with = "null_default")]
    pub latest_run_id: String,
    #[serde(default, deserialize_with = "null_default")]
    pub parent_thread_id: String,
    /// T3's ID of the thread's project (empty: none).
    #[serde(default, deserialize_with = "null_default")]
    pub project_id: String,
    #[serde(default)]
    pub delegated_from: Option<Value>,
    #[serde(default, deserialize_with = "null_default")]
    pub waiting_for_input: bool,
    #[serde(default, deserialize_with = "null_default")]
    pub updated_at: String,
    #[serde(default, deserialize_with = "null_default")]
    pub created_at: String,
}

impl ListedThread {
    /// It asks the owner something, as far as its T3 says.
    pub(crate) fn asks(&self) -> bool {
        self.waiting_for_input || self.status == "waiting"
    }

    /// A thread of its own, which the owner started or an agent made as a
    /// new top-level thread, not a subagent or delegated work.
    pub(crate) fn top_level(&self) -> bool {
        self.parent_thread_id.is_empty() && self.delegated_from.as_ref().is_none_or(Value::is_null)
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ThreadListPage {
    #[serde(default, deserialize_with = "null_default")]
    threads: Vec<ListedThread>,
    next_cursor: Option<i64>,
}

/// One T3 Prism reaches, and what it listed (None: it didn't answer).
#[derive(Clone, Debug, Default)]
pub struct SourceThreads {
    /// The machine whose T3 Prism calls, and the link it calls through.
    pub client: String,
    pub via: String,
    /// The machine the threads run on.
    pub host: String,
    pub threads: Option<Vec<ListedThread>>,
}

impl SourceThreads {
    pub(crate) fn key(&self) -> String {
        format!("{}\x00{}", self.client, self.via)
    }

    /// The thread's environment: from its link, else the link Prism calls through.
    pub fn environment_of(&self, t: &ListedThread) -> String {
        let e = environment_from_link(&t.link);
        if e.is_empty() { self.via.clone() } else { e }
    }
}

/// The environment ID in a thread's link (`t3-thread://v2/<env>/<thread>`,
/// `…/threads/<env>/<thread>`, possibly inside a Markdown link).
pub fn environment_from_link(link: &str) -> String {
    for marker in ["t3-thread://v2/", "/threads/"] {
        if let Some(pos) = link.find(marker) {
            let rest = &link[pos + marker.len()..];
            let env = rest.split(['/', ')']).next().unwrap_or("");
            // `/threads/` names the env only when a thread follows it.
            if !env.is_empty() && rest.len() > env.len() + 1 {
                return env.to_string();
            }
        }
    }
    String::new()
}

/// Every T3 Prism reaches: each machine it has a session with, and each
/// reachable environment those link.
pub async fn sources(t3: &T3Hub) -> Vec<SourceThreads> {
    sources_except(t3, &BTreeSet::new()).await
}

/// [`sources`] but the T3s in `owned` (their own `prism host` scans them).
/// An owned machine's session is still asked for its links: a legacy T3
/// reached only through it stays a source.
async fn sources_except(t3: &T3Hub, owned: &BTreeSet<String>) -> Vec<SourceThreads> {
    let direct = t3.direct_machines().await;
    let mut out: Vec<SourceThreads> = direct
        .iter()
        .filter(|m| !owned.contains(*m))
        .map(|m| SourceThreads {
            client: m.clone(),
            host: m.clone(),
            ..SourceThreads::default()
        })
        .collect();
    let mut seen_envs = BTreeSet::new();
    for m in &direct {
        if let Ok(links) = t3.environment_links(m).await {
            for link in links {
                let host = t3.link_host(&link.label);
                if owned.contains(&host)
                    || link.environment_id.is_empty()
                    || !seen_envs.insert(link.environment_id.clone())
                    || (!link.status.is_empty() && link.status != "reachable")
                {
                    continue;
                }
                out.push(SourceThreads {
                    client: m.clone(),
                    host,
                    via: link.environment_id,
                    threads: None,
                });
            }
        }
    }
    out
}

/// Lists `statuses` on one T3, newest change first: all pages, or the
/// first `limit` threads only.
async fn list(
    t3: &T3Hub,
    src: &SourceThreads,
    statuses: &[&str],
    limit: Option<usize>,
) -> Option<Vec<ListedThread>> {
    let mut cursor: Option<i64> = None;
    let mut threads = Vec::new();
    for _ in 0..20 {
        let mut args = json!({
            "allProjects": true,
            "statuses": statuses,
            "includeSubagents": true,
            "limit": limit.unwrap_or(100),
        });
        if let Some(c) = cursor {
            args["cursor"] = json!(c);
        }
        let val = t3
            .call(&src.client, &src.via, "t3_thread_list", args)
            .await
            .ok()?;
        let page: ThreadListPage = serde_json::from_value(val).unwrap_or(ThreadListPage {
            threads: Vec::new(),
            next_cursor: None,
        });
        threads.extend(page.threads);
        if limit.is_some() || page.next_cursor.is_none() || page.next_cursor == cursor {
            break;
        }
        cursor = page.next_cursor;
    }
    Some(threads)
}

/// The threads on `machine`'s own T3 whose turn ended, the `limit` that
/// changed last (None: it didn't answer).
pub(crate) async fn list_ended_on(
    t3: &T3Hub,
    machine: &str,
    limit: usize,
) -> Option<Vec<ListedThread>> {
    let src = SourceThreads {
        client: machine.into(),
        host: machine.into(),
        ..SourceThreads::default()
    };
    list(
        t3,
        &src,
        &["idle", "completed", "failed", "interrupted", "cancelled"],
        Some(limit),
    )
    .await
}

/// The active threads on every T3 Prism reaches.
pub async fn list_active(t3: &T3Hub) -> Vec<SourceThreads> {
    list_active_sources(t3, sources(t3).await).await
}

pub(crate) async fn list_active_except(t3: &T3Hub, owned: &BTreeSet<String>) -> Vec<SourceThreads> {
    list_active_sources(t3, sources_except(t3, owned).await).await
}

pub(crate) async fn list_active_on(t3: &T3Hub, machine: &str) -> Vec<SourceThreads> {
    list_active_sources(
        t3,
        vec![SourceThreads {
            client: machine.into(),
            host: machine.into(),
            ..SourceThreads::default()
        }],
    )
    .await
}

async fn list_active_sources(t3: &T3Hub, mut out: Vec<SourceThreads>) -> Vec<SourceThreads> {
    for src in &mut out {
        src.threads = list(t3, src, &ACTIVE_STATUSES, None).await;
    }
    out
}

fn parse_time(text: &str) -> Option<i64> {
    chrono::DateTime::parse_from_rfc3339(text)
        .ok()
        .map(|t| t.timestamp())
}

/// Whether the phone may hear of this thread: top-level, and not one of
/// Prism's own agents (they push `agent.finished`).
async fn watched(client: &PrismClient, t: &ListedThread) -> bool {
    t.top_level()
        && !t.thread_id.is_empty()
        && !matches!(client.get_agent(&t.thread_id).await, Ok(Some(_)))
}

/// Follows every reachable T3's threads in `listing` and holds the turns
/// that ended for [`deliver_thread_finishes`].
pub async fn track_thread_finishes(
    client: &PrismClient,
    t3: &T3Hub,
    listing: &[SourceThreads],
    now: i64,
) -> Result<(), String> {
    let rows: BTreeMap<String, ThreadFinishRow> = client
        .list_thread_finishes(&[])
        .await
        .map_err(|e| e.to_string())?
        .into_iter()
        .map(|r| (r.thread_id.clone(), r))
        .collect();
    let mut active = BTreeSet::new();
    let mut covered = BTreeSet::new();

    // Collapse the listing to one entry per thread, preferring the direct route
    // (`via` empty) over a relayed one so a thread visible over two routes does
    // not fight over `client`/`via` on every scan.
    let mut collapsed: BTreeMap<&str, (&SourceThreads, &ListedThread)> = BTreeMap::new();
    // Every route (`client\0via`) that lists each thread in this scan.
    let mut listed_on: BTreeMap<&str, BTreeSet<String>> = BTreeMap::new();
    for src in listing {
        let Some(threads) = &src.threads else {
            continue;
        };
        covered.insert(src.key());
        for t in threads {
            if t.thread_id.is_empty() {
                continue;
            }
            listed_on
                .entry(t.thread_id.as_str())
                .or_default()
                .insert(src.key());
            match collapsed.get(t.thread_id.as_str()) {
                Some((existing_src, _)) if existing_src.via.is_empty() || !src.via.is_empty() => {}
                _ => {
                    collapsed.insert(t.thread_id.as_str(), (src, t));
                }
            }
        }
    }

    for (src, t) in collapsed.into_values() {
        if !watched(client, t).await {
            continue;
        }
        active.insert(t.thread_id.clone());
        let environment_id = src.environment_of(t);
        // Don't rewrite a row only because its route (`client`/`via`/`environment_id`)
        // changed, as long as its stored route still lists the thread: that route
        // is the one that must notice the turn end below. Once it stops listing
        // the thread, move the row to the live route.
        if let Some(r) = rows.get(&t.thread_id)
            && r.state == THREAD_ACTIVE
            && r.run_id == t.latest_run_id
            && r.title == t.title
            && listed_on
                .get(t.thread_id.as_str())
                .is_some_and(|routes| routes.contains(&format!("{}\x00{}", r.client, r.via)))
        {
            continue;
        }
        // Running again: a turn still held from before is superseded,
        // its successor's end is what matters, and the phone drops the last one's.
        let row = ThreadFinishRow {
            thread_id: t.thread_id.clone(),
            environment_id,
            host: src.host.clone(),
            client: src.client.clone(),
            via: src.via.clone(),
            title: t.title.clone(),
            run_id: t.latest_run_id.clone(),
            state: THREAD_ACTIVE.into(),
            updated_at: now,
            ..ThreadFinishRow::default()
        };
        replace_finish(client, rows.get(&t.thread_id), &row, now).await?;
    }

    // Watched threads no longer active on a T3 that answered: their turn ended.
    for row in rows.values() {
        let (source, via) = t3.thread_route(&row.host, &row.client, &row.via);
        if row.state != THREAD_ACTIVE
            || active.contains(&row.thread_id)
            || !covered.contains(&format!("{source}\x00{via}"))
        {
            continue;
        }
        let mut row = row.clone();
        // Prism's agent, moved here before its row reached this replica.
        if matches!(client.get_agent(&row.thread_id).await, Ok(Some(_))) {
            row.state = THREAD_SKIPPED.into();
            row.updated_at = now;
            replace_finish(client, None, &row, now).await?;
            continue;
        }
        row.client = source.into();
        row.via = via.into();
        conclude(client, t3, row, None, false, now).await?;
    }

    // Turns that started and ended between two scans (direct routes first, once per thread).
    let mut ended_sources: Vec<&SourceThreads> =
        listing.iter().filter(|s| s.threads.is_some()).collect();
    ended_sources.sort_by_key(|s| !s.via.is_empty());
    let mut seen_ended = BTreeSet::new();
    for src in ended_sources {
        let Some(recent) = list(t3, src, &ENDED_STATUSES, Some(RECENT_LIMIT)).await else {
            continue;
        };
        for t in recent {
            // Newest change first: the rest is older.
            if parse_time(&t.updated_at).is_some_and(|at| now - at > RECENT_SECS) {
                break;
            }
            if t.latest_run_id.is_empty()
                || active.contains(&t.thread_id)
                || !seen_ended.insert(t.thread_id.clone())
            {
                continue;
            }
            if let Some(r) = rows.get(&t.thread_id)
                && (r.state == THREAD_ACTIVE || r.run_id == t.latest_run_id)
            {
                continue;
            }
            if !watched(client, &t).await {
                continue;
            }
            let row = ThreadFinishRow {
                thread_id: t.thread_id.clone(),
                environment_id: src.environment_of(&t),
                host: src.host.clone(),
                client: src.client.clone(),
                via: src.via.clone(),
                title: t.title.clone(),
                run_id: t.latest_run_id.clone(),
                state: THREAD_ACTIVE.into(),
                updated_at: now,
                ..ThreadFinishRow::default()
            };
            conclude(client, t3, row, rows.get(&t.thread_id), true, now).await?;
        }
    }

    clear_dealt_with(client, t3, &covered, now).await
}

/// Saves `row` over `prior`. When the phone was told about `prior`'s turn
/// and `row` is a later one, the same write takes that notification back.
async fn replace_finish(
    client: &PrismClient,
    prior: Option<&ThreadFinishRow>,
    row: &ThreadFinishRow,
    now: i64,
) -> Result<(), String> {
    match prior {
        Some(p) if p.state == THREAD_SENT && turn(p) != turn(row) => {
            client
                .save_thread_finish_with_push(row, &cleared_notification(p, now), now)
                .await
        }
        _ => client.save_thread_finish(row).await,
    }
    .map_err(|e| e.to_string())
}

/// Takes back the notifications of turns the owner dealt with in T3 since:
/// the thread was read after the turn ended (`lastVisitedAt`, from T3s that
/// report it), settled, snoozed or archived, or ran again between two scans.
/// A turn the phone was told about a day ago is left alone, and so is one
/// whose T3 didn't answer this scan (`covered`).
async fn clear_dealt_with(
    client: &PrismClient,
    t3: &T3Hub,
    covered: &BTreeSet<String>,
    now: i64,
) -> Result<(), String> {
    let sent = client
        .list_thread_finishes(&[THREAD_SENT])
        .await
        .map_err(|e| e.to_string())?;
    for mut row in sent {
        if now - row.updated_at > GIVE_UP_SECS {
            continue;
        }
        let (source, via) = t3.thread_route(&row.host, &row.client, &row.via);
        if !covered.contains(&format!("{source}\x00{via}")) {
            continue;
        }
        let Ok(raw) = t3
            .call(
                source,
                via,
                "t3_thread_read",
                json!({"threadId": row.thread_id, "view": "messages", "limit": 1, "runLimit": 1, "maxCharsPerItem": 1}),
            )
            .await
        else {
            // Try again next scan.
            continue;
        };
        let read: ThreadRead = serde_json::from_value(raw).unwrap_or_default();
        if !dealt_with(&row, &read.thread) {
            continue;
        }
        let n = cleared_notification(&row, now);
        row.state = THREAD_CLEARED.into();
        row.updated_at = now;
        client
            .save_thread_finish_with_push(&row, &n, now)
            .await
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}

/// Whether T3's `thread` shows the owner no longer needs `row`'s notification.
fn dealt_with(row: &ThreadFinishRow, thread: &ReadMeta) -> bool {
    let ran_again = !thread.latest_run_id.is_empty() && thread.latest_run_id != row.run_id;
    let read = parse_time(&thread.last_visited_at).is_some_and(|at| at >= row.finished_at);
    ran_again || read || thread.settled || thread.snoozed || thread.archived
}

/// Tells the phone to drop the notification of `row`'s turn.
pub fn cleared_notification(row: &ThreadFinishRow, now: i64) -> Notification {
    Notification {
        kind: "thread.cleared".into(),
        key: format!("thread.cleared:{}", turn(row)),
        time: now,
        host: row.host.clone(),
        environment_id: row.environment_id.clone(),
        thread_id: row.thread_id.clone(),
        ..Notification::default()
    }
}

/// A T3 project as the phone's assistant overlay shows it.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub(crate) struct ProjectInfo {
    /// Prism's project ID: `repo:<canonical key>`, else `host:<machine>/<T3 ID>`.
    pub id: String,
    pub name: String,
    /// The icon chosen in T3 (`projectIcon`, JSON), empty: none.
    pub icon: String,
    /// Where T3 looks for its favicon, and the file it found (empty: none).
    pub workspace_root: String,
    pub favicon_path: String,
}

/// A T3's projects, per T3 project ID.
pub(crate) type ProjectNames = BTreeMap<String, ProjectInfo>;

/// [`ProjectNames`] of `src`'s T3; None when it doesn't answer.
pub(crate) async fn project_names(t3: &T3Hub, src: &SourceThreads) -> Option<ProjectNames> {
    let mut out = ProjectNames::new();
    let mut cursor: Option<u64> = None;
    for _ in 0..10 {
        let mut args = json!({"limit": 100});
        if let Some(c) = cursor {
            args["cursor"] = json!(c);
        }
        let list = t3
            .call(&src.client, &src.via, "t3_project_list", args)
            .await
            .ok()?;
        for p in list["projects"].as_array().into_iter().flatten() {
            let id = p["id"].as_str().unwrap_or_default();
            if id.is_empty() {
                continue;
            }
            let name = p["title"]
                .as_str()
                .or_else(|| p["name"].as_str())
                .unwrap_or_default();
            let prism_id = match p
                .pointer("/repositoryIdentity/canonicalKey")
                .and_then(Value::as_str)
                .filter(|k| !k.is_empty())
            {
                Some(key) => format!("repo:{key}"),
                None => format!("host:{}/{id}", src.host),
            };
            let icon = p
                .get("projectIcon")
                .filter(|v| v.is_object())
                .map(Value::to_string)
                .unwrap_or_default();
            let text = |k: &str| p[k].as_str().unwrap_or_default().to_string();
            out.insert(
                id.to_string(),
                ProjectInfo {
                    id: prism_id,
                    name: name.to_string(),
                    icon,
                    workspace_root: text("workspaceRoot"),
                    favicon_path: text("faviconPath"),
                },
            );
        }
        let next = list["nextCursor"].as_u64();
        if next.is_none() || next <= cursor {
            break;
        }
        cursor = next;
    }
    Some(out)
}

/// What a scan changes in `running_threads`: the rows to write and the
/// threads to forget. `existing` is every row (`list_running_thread_rows`),
/// `projects` the project names per route (`client\0via`) that answered.
///
/// One row per top-level thread listed active, through the route its row
/// already names while that route still lists it (a thread two routes see
/// doesn't flap between them), else preferring the direct one. A row is
/// written only when what the apps show changed or it was last confirmed
/// [`RUNNING_THREAD_REFRESH_SECS`] ago. A row whose route answered without
/// listing it is forgotten.
pub(crate) fn plan_running_threads(
    existing: &[RunningThreadRow],
    listing: &[SourceThreads],
    projects: &BTreeMap<String, ProjectNames>,
    now: i64,
) -> (Vec<RunningThreadRow>, Vec<String>) {
    let existing: BTreeMap<&str, &RunningThreadRow> =
        existing.iter().map(|r| (r.thread_id.as_str(), r)).collect();
    let mut covered = BTreeSet::new();
    let mut collapsed: BTreeMap<&str, (&SourceThreads, &ListedThread)> = BTreeMap::new();
    let mut listed_on: BTreeMap<&str, BTreeMap<String, &SourceThreads>> = BTreeMap::new();
    for src in listing {
        let Some(threads) = &src.threads else {
            continue;
        };
        covered.insert(src.key());
        for t in threads {
            if t.thread_id.is_empty() || !t.top_level() {
                continue;
            }
            listed_on
                .entry(t.thread_id.as_str())
                .or_default()
                .insert(src.key(), src);
            match collapsed.get(t.thread_id.as_str()) {
                Some((have, _)) if have.via.is_empty() || !src.via.is_empty() => {}
                _ => {
                    collapsed.insert(t.thread_id.as_str(), (src, t));
                }
            }
        }
    }

    let mut save = Vec::new();
    for (id, (mut src, t)) in collapsed.iter().map(|(id, v)| (*id, *v)) {
        let old = existing.get(id).copied();
        if let Some(stay) = old.and_then(|o| listed_on[id].get(&o.route())) {
            src = stay;
        }
        let names = projects.get(&src.key());
        let (project_id, project_name, project_icon) = if t.project_id.is_empty() {
            Default::default()
        } else if let Some(found) = names.and_then(|n| n.get(&t.project_id)) {
            (found.id.clone(), found.name.clone(), found.icon.clone())
        } else if let Some(o) = old.filter(|o| names.is_none() && !o.project_id.is_empty()) {
            // The project list didn't answer this time: keep what we knew.
            (
                o.project_id.clone(),
                o.project_name.clone(),
                o.project_icon.clone(),
            )
        } else {
            (
                format!("host:{}/{}", src.host, t.project_id),
                String::new(),
                String::new(),
            )
        };
        let row = RunningThreadRow {
            thread_id: id.to_string(),
            environment_id: src.environment_of(t),
            host: src.host.clone(),
            client: src.client.clone(),
            via: src.via.clone(),
            project_id,
            project_name,
            project_icon,
            title: t.title.clone(),
            status: t.status.clone(),
            created_at: parse_time(&t.created_at).unwrap_or(0),
            updated_at: parse_time(&t.updated_at).unwrap_or(0),
            seen_at: now,
        };
        if old.is_some_and(|o| {
            o.route() == row.route()
                && o.same_view(&row)
                && now - o.seen_at < RUNNING_THREAD_REFRESH_SECS
        }) {
            continue;
        }
        save.push(row);
    }
    let remove = existing
        .values()
        .filter(|r| covered.contains(&r.route()) && !collapsed.contains_key(r.thread_id.as_str()))
        .map(|r| r.thread_id.clone())
        .collect();
    (save, remove)
}

/// Keeps `running_threads` to the top-level threads `listing` shows running
/// ([`plan_running_threads`]), with their projects' names and icons from each
/// T3, and their favicons in `project_icons` ([`refresh_project_icons`])
/// through the T3 client `sessions` of the hosts they run on.
pub async fn track_running_threads(
    client: &PrismClient,
    t3: &T3Hub,
    listing: &[SourceThreads],
    sessions: &[T3ClientSessionRow],
    now: i64,
) -> Result<(), String> {
    let mut projects = BTreeMap::new();
    for src in listing {
        let with_project = src
            .threads
            .as_ref()
            .is_some_and(|ts| ts.iter().any(|t| t.top_level() && !t.project_id.is_empty()));
        if with_project && let Some(names) = project_names(t3, src).await {
            projects.insert(src.key(), names);
        }
    }
    let existing = client
        .list_running_thread_rows()
        .await
        .map_err(|e| e.to_string())?;
    let (save, remove) = plan_running_threads(&existing, listing, &projects, now);
    client
        .apply_running_threads(&save, &remove)
        .await
        .map_err(|e| e.to_string())?;
    // The projects of the threads listed now, on the host each runs on.
    let mut shown = BTreeMap::new();
    for src in listing {
        let (Some(threads), Some(names)) = (&src.threads, projects.get(&src.key())) else {
            continue;
        };
        for t in threads.iter().filter(|t| t.top_level()) {
            if let Some(p) = names.get(&t.project_id) {
                shown
                    .entry(p.id.clone())
                    .or_insert((src.host.clone(), p.clone()));
            }
        }
    }
    refresh_project_icons(client, shown.into_values().collect(), sessions, now).await
}

/// Fetches the favicon T3 shows for each of `projects` (on the host named
/// with it) that has none chosen in T3, through T3's client API: a signed
/// URL from `assets.createUrl` (`project-favicon`), then the file. Asked
/// again only [`PROJECT_ICON_CHECK_SECS`] after the last check, downloaded
/// only when T3's `fileRevision` changed; a failure keeps what was there
/// until the next check.
pub(crate) async fn refresh_project_icons(
    client: &PrismClient,
    projects: Vec<(String, ProjectInfo)>,
    sessions: &[T3ClientSessionRow],
    now: i64,
) -> Result<(), String> {
    let wanted: Vec<_> = projects
        .into_iter()
        .filter(|(_, p)| {
            p.icon.is_empty() && !p.workspace_root.is_empty() && !p.favicon_path.is_empty()
        })
        .collect();
    if wanted.is_empty() {
        return Ok(());
    }
    let have: BTreeMap<String, ProjectIconRow> = client
        .list_project_icons()
        .await
        .map_err(|e| e.to_string())?
        .into_iter()
        .map(|r| (r.project_id.clone(), r))
        .collect();
    for (host, p) in wanted {
        let old = have.get(&p.id);
        if old.is_some_and(|o| now - o.checked_at < PROJECT_ICON_CHECK_SECS) {
            continue;
        }
        let Some(session) = sessions.iter().find(|s| s.machine == host) else {
            continue;
        };
        let mut row = old.cloned().unwrap_or_else(|| ProjectIconRow {
            project_id: p.id.clone(),
            ..ProjectIconRow::default()
        });
        row.checked_at = now;
        if let Ok((revision, mime, data)) = fetch_favicon(session, &p, old).await {
            row.revision = revision;
            if let Some((mime, data)) = mime.zip(data) {
                row.mime = mime;
                row.data = data;
            }
        }
        client
            .save_project_icon(&row)
            .await
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}

/// T3's revision of `p`'s favicon and, when it differs from `old`'s, its
/// media type and bytes (base64; empty when over [`PROJECT_ICON_MAX_BYTES`]).
async fn fetch_favicon(
    session: &T3ClientSessionRow,
    p: &ProjectInfo,
    old: Option<&ProjectIconRow>,
) -> Result<(String, Option<String>, Option<String>), String> {
    use data_encoding::BASE64;
    let rpc = crate::t3_rpc::T3Rpc::new(&session.origin, &session.token);
    let minted = rpc
        .call(
            "assets.createUrl",
            json!({"resource": {
                "_tag": "project-favicon",
                "cwd": p.workspace_root,
                "path": p.favicon_path,
            }}),
        )
        .await?;
    let url = minted["relativeUrl"].as_str().unwrap_or_default();
    if !url.starts_with("/api/assets/") {
        return Err("T3 gave no favicon URL".into());
    }
    let revision = minted["fileRevision"]
        .as_str()
        .filter(|r| !r.is_empty())
        .unwrap_or(url)
        .to_string();
    if old.is_some_and(|o| o.revision == revision) {
        return Ok((revision, None, None));
    }
    let (mime, bytes) = rpc.get_bytes(url, PROJECT_ICON_MAX_BYTES).await?;
    let data = bytes.map(|b| BASE64.encode(&b)).unwrap_or_default();
    Ok((revision, Some(mime), Some(data)))
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ReadMeta {
    #[serde(default, deserialize_with = "null_default")]
    status: String,
    #[serde(default, deserialize_with = "null_default")]
    latest_run_id: String,
    #[serde(default, deserialize_with = "null_default")]
    title: String,
    #[serde(default, deserialize_with = "null_default")]
    snoozed: bool,
    #[serde(default, deserialize_with = "null_default")]
    settled: bool,
    #[serde(default, deserialize_with = "null_default")]
    archived: bool,
    /// When the owner last looked at the thread (T3s that report it).
    #[serde(default, deserialize_with = "null_default")]
    last_visited_at: String,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ReadRun {
    #[serde(default, deserialize_with = "null_default")]
    run_id: String,
    #[serde(default)]
    ordinal: i64,
    #[serde(default, deserialize_with = "null_default")]
    status: String,
    #[serde(default, deserialize_with = "null_default")]
    started_at: String,
    #[serde(default, deserialize_with = "null_default")]
    completed_at: String,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ReadItem {
    #[serde(default, rename = "type", deserialize_with = "null_default")]
    kind: String,
    #[serde(default, deserialize_with = "null_default")]
    run_id: String,
    #[serde(default, deserialize_with = "null_default")]
    text: String,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ThreadRead {
    #[serde(default, deserialize_with = "null_default")]
    thread: ReadMeta,
    #[serde(default, deserialize_with = "null_default")]
    recent_runs: Vec<ReadRun>,
    #[serde(default, deserialize_with = "null_default")]
    items: Vec<ReadItem>,
}

type ConversationError = (axum::http::StatusCode, String);
type ConversationReply = Result<axum::Json<Value>, ConversationError>;

/// The thread ID a conversation request names, checked.
fn conversation_id(id: &str) -> Result<(), ConversationError> {
    if crate::agent_status::valid_thread_id(id) {
        Ok(())
    } else {
        Err((
            axum::http::StatusCode::BAD_REQUEST,
            "Invalid thread ID.".into(),
        ))
    }
}

fn unreached(err: crate::thread_reach::Unreached) -> ConversationError {
    let (status, message, _) = err.status();
    (status, message)
}

pub(crate) async fn read_conversation(
    axum::extract::State(state): axum::extract::State<crate::http::AppState>,
    axum::extract::Path(id): axum::extract::Path<String>,
    device: Option<axum::Extension<crate::authorize::DeviceIdentity>>,
) -> ConversationReply {
    use axum::http::StatusCode;
    if device.is_none() {
        return Err((
            StatusCode::FORBIDDEN,
            "A configured Prism device is required.".into(),
        ));
    }
    conversation_id(&id)?;
    let id = crate::thread_reach::current_id(&state, id).await;
    let args = json!({
        "threadId": id, "view": "messages", "limit": 8, "maxCharsPerItem": 1500,
    });
    let (_, raw) = crate::thread_reach::read(&state, &id, args)
        .await
        .map_err(unreached)?;
    let read: ThreadRead = serde_json::from_value(raw).map_err(|_| {
        (
            StatusCode::BAD_GATEWAY,
            "T3 returned an invalid conversation.".into(),
        )
    })?;
    let messages: Vec<_> = read
        .items
        .into_iter()
        .filter(|item| matches!(item.kind.as_str(), "user_message" | "assistant_message"))
        .map(|item| json!({"type": item.kind, "text": item.text}))
        .collect();
    Ok(axum::Json(
        json!({"title": read.thread.title, "status": read.thread.status, "items": messages}),
    ))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ConversationMessage {
    text: String,
    request_id: String,
    /// How T3 takes it: `queue` (a new turn after the running one), `steer`
    /// (into the running turn), `restart` (interrupts it) or `auto`, the
    /// default for older apps. Live sends `queue` unless the owner said
    /// otherwise.
    #[serde(default)]
    mode: Option<String>,
}

pub(crate) async fn send_conversation_message(
    axum::extract::State(state): axum::extract::State<crate::http::AppState>,
    axum::extract::Path(id): axum::extract::Path<String>,
    device: Option<axum::Extension<crate::authorize::DeviceIdentity>>,
    axum::Json(message): axum::Json<ConversationMessage>,
) -> ConversationReply {
    use axum::http::StatusCode;
    let Some(axum::Extension(crate::authorize::DeviceIdentity(device))) = device else {
        return Err((
            StatusCode::FORBIDDEN,
            "A configured Prism device is required.".into(),
        ));
    };
    let text = message.text.trim();
    let request_id = &message.request_id;
    if text.is_empty() || text.chars().count() > 10_000 || !valid_request_id(request_id) {
        return Err((
            StatusCode::BAD_REQUEST,
            "A message and request ID are required.".into(),
        ));
    }
    let mode = message.mode.as_deref().unwrap_or("auto");
    if !matches!(mode, "auto" | "queue" | "steer" | "restart") {
        return Err((
            StatusCode::BAD_REQUEST,
            "mode is queue, steer, restart or auto.".into(),
        ));
    }
    conversation_id(&id)?;
    let id = crate::thread_reach::current_id(&state, id).await;
    let (route, hub) = crate::thread_reach::route(&state, &id)
        .await
        .map_err(unreached)?;
    let sent = hub
        .call(
            &route.client,
            &route.via,
            "t3_thread_send",
            json!({
                "threadId": id, "message": text, "mode": mode,
                "clientRequestId": format!("prism:conversation:{device}:{request_id}"),
            }),
        )
        .await
        .map_err(conversation_error)?;
    // What T3 did with it: started, queued, steered or restarted.
    let delivery = sent.get("delivery").and_then(Value::as_str).unwrap_or("");
    Ok(axum::Json(json!({"ok": true, "delivery": delivery})))
}

fn valid_request_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 100 && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct RetryRequest {
    request_id: String,
}

/// `POST /v1/threads/{id}/retry`: has T3 prepare the thread's workspace
/// again after that failed or was stopped, as the Retry button in T3 does
/// (the same command, `prepared-run.retry`, through T3's client API: its MCP
/// has no tool for it). T3 decides whether the run can be retried.
pub(crate) async fn retry_preparation(
    axum::extract::State(state): axum::extract::State<crate::http::AppState>,
    axum::extract::Path(id): axum::extract::Path<String>,
    device: Option<axum::Extension<crate::authorize::DeviceIdentity>>,
    axum::Json(request): axum::Json<RetryRequest>,
) -> Result<axum::Json<Value>, (axum::http::StatusCode, axum::Json<Value>)> {
    // The phone shows the owner why.
    prepare_again(&state, id, device, request)
        .await
        .map_err(|(status, error)| (status, axum::Json(json!({"error": error}))))
}

async fn prepare_again(
    state: &crate::http::AppState,
    id: String,
    device: Option<axum::Extension<crate::authorize::DeviceIdentity>>,
    request: RetryRequest,
) -> ConversationReply {
    use axum::http::StatusCode;
    let nothing = || {
        (
            StatusCode::CONFLICT,
            "This thread has no failed workspace preparation to retry now.".to_string(),
        )
    };
    let Some(axum::Extension(crate::authorize::DeviceIdentity(device))) = device else {
        return Err((
            StatusCode::FORBIDDEN,
            "A configured Prism device is required.".into(),
        ));
    };
    if !crate::agent_status::valid_thread_id(&id) || !valid_request_id(&request.request_id) {
        return Err((
            StatusCode::BAD_REQUEST,
            "A thread ID and request ID are required.".into(),
        ));
    }
    let now = (state.now_fn)();
    let unavailable = |err: rocky_prism::PrismError| {
        eprintln!("prism-worker: retrying thread {id}: storage failed: {err}");
        (
            StatusCode::SERVICE_UNAVAILABLE,
            "Prism's storage is unavailable; try again.".into(),
        )
    };
    // Prism's own agents first: once ended, no scan lists them.
    let agent = state.client.get_agent(&id).await.map_err(unavailable)?;
    // T3 may have moved it since: its ID is another one there.
    let id = agent
        .as_ref()
        .map_or_else(|| id.clone(), |a| a.thread_id.clone());
    let (host, machine, via, hub) = match &agent {
        Some(a) => {
            let hub = crate::agent_attachments::hub_for_thread(state, &a.host, &a.client).await;
            (
                a.host.clone(),
                a.client.clone(),
                a.environment_id.clone(),
                hub,
            )
        }
        None => {
            let (route, hub) = crate::thread_reach::route(state, &id)
                .await
                .map_err(unreached)?;
            (route.host, route.client, route.via, hub)
        }
    };
    let (source, environment) = hub.thread_route(&host, &machine, &via);
    let raw = hub
        .call(
            source,
            environment,
            "t3_thread_read",
            json!({"threadId": id, "view": "messages", "limit": 1, "runLimit": 50}),
        )
        .await
        .map_err(conversation_error)?;
    let read: ThreadRead = serde_json::from_value(raw).map_err(|_| {
        (
            StatusCode::BAD_GATEWAY,
            "T3 returned an invalid conversation.".into(),
        )
    })?;
    // Messages sent since wait behind the failed run, so it needn't be the
    // latest. Once a later one ran, the thread went on without it.
    let Some(run) = read
        .recent_runs
        .iter()
        .filter(|r| {
            matches!(r.status.as_str(), "failed" | "interrupted") || !r.started_at.is_empty()
        })
        .max_by_key(|r| r.ordinal)
        .filter(|r| r.started_at.is_empty())
    else {
        return Err(nothing());
    };
    let runs_on = if host.is_empty() { &machine } else { &host };
    let Some(session) = state
        .t3_client_session(runs_on, now)
        .await
        .map_err(unavailable)?
    else {
        return Err((
            StatusCode::SERVICE_UNAVAILABLE,
            "Prism has no T3 client session for the thread's machine now.".into(),
        ));
    };
    if let Err(err) = crate::t3_rpc::T3Rpc::new(&session.origin, &session.token)
        .call(
            "orchestration.dispatchCommand",
            json!({
                "type": "prepared-run.retry",
                "commandId": format!("prism:retry:{device}:{}", request.request_id),
                "threadId": id,
                "runId": run.run_id,
            }),
        )
        .await
    {
        eprintln!("prism-worker: retrying thread {id} on {runs_on} failed: {err}");
        return Err(if err == crate::t3_rpc::T3_REFUSED {
            nothing()
        } else {
            (
                StatusCode::BAD_GATEWAY,
                "T3 couldn't confirm the retry. Check the thread before trying again.".into(),
            )
        });
    }
    // T3 is at it: a failure to note that here only delays what Prism shows.
    let noted = match agent {
        Some(agent) => crate::agents::finish_retry(&state.client, agent, now).await,
        None => follow_again(&state.client, &id, &run.run_id, now).await,
    };
    if let Err(err) = noted {
        eprintln!("prism-worker: noting the retry of {id} failed: {err}");
    }
    Ok(axum::Json(json!({"ok": true})))
}

/// T3 runs `run` of thread `id` again, after its end was dealt with: the
/// next scan follows it, or concludes it if it has ended by then.
async fn follow_again(client: &PrismClient, id: &str, run: &str, now: i64) -> Result<(), String> {
    let rows = client
        .list_thread_finishes(&[])
        .await
        .map_err(|e| e.to_string())?;
    let Some(prior) = rows.iter().find(|r| r.thread_id == id) else {
        return Ok(());
    };
    let row = ThreadFinishRow {
        run_id: run.into(),
        state: THREAD_ACTIVE.into(),
        status: String::new(),
        body: String::new(),
        finished_at: 0,
        updated_at: now,
        ..prior.clone()
    };
    replace_finish(client, Some(prior), &row, now).await
}

fn conversation_error(error: crate::t3::T3Error) -> ConversationError {
    use axum::http::StatusCode;
    if error.code() == crate::t3::THREAD_NOT_FOUND {
        (
            StatusCode::NOT_FOUND,
            "T3 couldn't find that thread.".into(),
        )
    } else {
        (
            StatusCode::BAD_GATEWAY,
            "T3 couldn't confirm the request.".into(),
        )
    }
}

/// Reads how `row`'s thread ended and holds the turn, or skips it.
/// `unseen`: the scans never saw it running, so only a recent end counts.
/// `prior`: the thread's row before, whose notification goes if the phone has it.
async fn conclude(
    client: &PrismClient,
    t3: &T3Hub,
    mut row: ThreadFinishRow,
    prior: Option<&ThreadFinishRow>,
    unseen: bool,
    now: i64,
) -> Result<(), String> {
    let raw = match t3
        .call(
            &row.client,
            &row.via,
            "t3_thread_read",
            json!({
                "threadId": row.thread_id,
                "view": "messages",
                "limit": 10,
                "maxCharsPerItem": MAX_BODY * 2,
            }),
        )
        .await
    {
        Ok(v) => v,
        Err(_) if !unseen && now - row.updated_at > GIVE_UP_SECS => {
            row.state = THREAD_SKIPPED.into();
            row.updated_at = now;
            return replace_finish(client, prior, &row, now).await;
        }
        // Try again next scan.
        Err(_) => return Ok(()),
    };
    let read: ThreadRead = serde_json::from_value(raw).unwrap_or_default();
    let status = read.thread.status.as_str();
    if !crate::agents::is_terminal_status(status) {
        // Between turns, or listed late: the next scan sees.
        return Ok(());
    }
    if !read.thread.latest_run_id.is_empty() {
        row.run_id = read.thread.latest_run_id.clone();
    }
    if !read.thread.title.is_empty() {
        row.title = read.thread.title.clone();
    }
    row.finished_at = read
        .recent_runs
        .iter()
        .find(|r| r.run_id == row.run_id)
        .and_then(|r| parse_time(&r.completed_at))
        .map_or(now, |at| at.min(now));
    row.body = read
        .items
        .iter()
        .rev()
        .find(|i| i.kind == "assistant_message" && i.run_id == row.run_id)
        .map(|i| truncate(i.text.trim(), MAX_BODY))
        .unwrap_or_default();
    row.status = status.to_string();
    row.updated_at = now;
    let stopped = matches!(status, "interrupted" | "cancelled" | "rolled_back");
    let old = unseen && now - row.finished_at > RECENT_SECS;
    row.state = if stopped || old || read.thread.snoozed || row.run_id.is_empty() {
        THREAD_SKIPPED.into()
    } else {
        THREAD_HELD.into()
    };
    replace_finish(client, prior, &row, now).await
}

/// The turn `row`'s pushes name in their keys. A key is pushed once, and T3's
/// Retry runs a failed run again under its ID, so a failure carries its time.
pub fn turn(row: &ThreadFinishRow) -> String {
    let run = format!("{}:{}", row.thread_id, row.run_id);
    if row.status == "failed" {
        format!("{run}:{}", row.finished_at)
    } else {
        run
    }
}

/// The phone's notification of a turn that ended.
pub fn finished_notification(row: &ThreadFinishRow, now: i64) -> Notification {
    let title = if row.title.trim().is_empty() {
        "T3 thread"
    } else {
        row.title.trim()
    };
    let failed = row.status == "failed";
    let mut heading = if failed {
        format!("Failed: {title}")
    } else {
        format!("Finished: {title}")
    };
    if !row.host.is_empty() {
        heading = format!("{heading} · {}", row.host);
    }
    let body = if row.body.is_empty() {
        "The thread ended without a final message.".to_string()
    } else {
        row.body.clone()
    };
    Notification {
        kind: "thread.finished".into(),
        key: format!("thread.finished:{}", turn(row)),
        time: now,
        title: heading,
        body,
        state: if failed {
            "failed".into()
        } else {
            "finished".into()
        },
        host: row.host.clone(),
        environment_id: row.environment_id.clone(),
        thread_id: row.thread_id.clone(),
        ..Notification::default()
    }
}

/// Sends, keeps or drops every held turn by the Macs' presence. The leader
/// runs it every tick, so a Mac going away sends what it held at once.
pub async fn deliver_thread_finishes(
    client: &PrismClient,
    pusher: &Pusher,
    now: i64,
) -> Result<(), String> {
    let held = client
        .list_thread_finishes(&[THREAD_HELD])
        .await
        .map_err(|e| e.to_string())?;
    if held.is_empty() {
        return Ok(());
    }
    let presence = client.list_presence().await.map_err(|e| e.to_string())?;
    for mut row in held {
        let state = match finish_decision(row.finished_at, &presence, now) {
            FinishDecision::Hold => continue,
            FinishDecision::Seen => THREAD_SEEN,
            FinishDecision::Send => THREAD_SENT,
        };
        row.state = state.into();
        row.updated_at = now;
        if state == THREAD_SENT {
            // Sent and its push in one write; the outbox posts it once.
            client
                .save_thread_finish_with_push(&row, &finished_notification(&row, now), now)
                .await
                .map_err(|e| e.to_string())?;
            continue;
        }
        client
            .save_thread_finish(&row)
            .await
            .map_err(|e| e.to_string())?;
    }
    // Post what is due at once rather than on the next tick.
    pusher
        .deliver_pending(client, now)
        .await
        .map_err(|e| e.to_string())?;
    Ok(())
}

/// Forgets threads that ended, or stopped changing, a week ago, and running
/// threads nobody confirmed for [`rocky_prism::RUNNING_THREAD_STALE_SECS`].
pub async fn prune_thread_finishes(client: &PrismClient, now: i64) -> Result<(), String> {
    client
        .prune_thread_finishes(now - KEEP_SECS)
        .await
        .map_err(|e| e.to_string())?;
    client
        .prune_running_threads(now - rocky_prism::RUNNING_THREAD_STALE_SECS)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::Config;
    use crate::testutil::{FakeNtfy, FakeT3, serve};
    use rocky_prism::{AgentRow, PRESENCE_IDLE_SECS};
    use std::sync::Arc;

    const NOW: i64 = 1_800_000_000;

    fn iso(at: i64) -> String {
        chrono::DateTime::from_timestamp(at, 0)
            .unwrap()
            .to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
    }

    struct Rig {
        client: PrismClient,
        t3: FakeT3,
        hub: T3Hub,
        ntfy: FakeNtfy,
        pusher: Pusher,
        _dir: tempfile::TempDir,
    }

    async fn rig() -> Rig {
        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        let t3 = FakeT3::default();
        let ntfy = FakeNtfy::default();
        let t3_url = serve(t3.router()).await;
        let ntfy_url = serve(ntfy.router()).await;
        let cfg = Arc::new(
            Config::parse(
                &json!({"cluster_machine": "demo-server",
                        "machines": {"demo-server": {"t3_url": t3_url}}})
                .to_string(),
            )
            .unwrap(),
        );
        let secrets: crate::t3::Secrets = Arc::new(|name: &str| match name {
            "T3_ACCESS_TOKEN" => Some("t3-token".into()),
            "PRISM_PUSH_TOKEN" => Some("push-token".into()),
            _ => None,
        });
        let hub = T3Hub::new(cfg, Arc::clone(&secrets));
        let pusher = Pusher::new(&ntfy_url, "prism-test", secrets);
        Rig {
            client,
            t3,
            hub,
            ntfy,
            pusher,
            _dir: dir,
        }
    }

    impl Rig {
        /// Lists `thread` with `status` and run `run`, changed at `updated`.
        fn list(&self, thread: &str, status: &str, run: &str, updated: i64, extra: Value) {
            let mut entry = json!({
                "threadId": thread, "title": format!("Title {thread}"),
                "link": format!("[Title](t3-thread://v2/env-mb/{thread})"),
                "status": status, "latestRunId": run, "parentThreadId": null,
                "updatedAt": iso(updated),
            });
            for (k, v) in extra.as_object().cloned().unwrap_or_default() {
                entry[k] = v;
            }
            let mut listed = self.t3.listed.lock().unwrap();
            listed.retain(|t| t["threadId"] != thread);
            listed.insert(0, entry);
        }

        /// T3's read of `thread`: its run `run` ended `status` at `ended`.
        fn ended(&self, thread: &str, status: &str, run: &str, ended: i64, message: &str) {
            self.list(thread, status, run, ended, json!({}));
            self.t3.reads.lock().unwrap().insert(
                thread.into(),
                json!({
                    "thread": {"threadId": thread, "title": format!("Title {thread}"),
                               "status": status, "latestRunId": run, "snoozed": false},
                    "recentRuns": [{"runId": run, "status": status, "completedAt": iso(ended)}],
                    "items": [
                        {"type": "user_message", "runId": run, "text": "go"},
                        {"type": "assistant_message", "runId": run, "text": message},
                    ],
                }),
            );
        }

        async fn scan(&self, now: i64) {
            let listing = list_active(&self.hub).await;
            track_thread_finishes(&self.client, &self.hub, &listing, now)
                .await
                .unwrap();
            deliver_thread_finishes(&self.client, &self.pusher, now)
                .await
                .unwrap();
            // The leader's tick posts every pending push (`thread.cleared` too).
            self.pusher
                .deliver_pending(&self.client, now)
                .await
                .unwrap();
        }

        async fn tick(&self, now: i64) {
            deliver_thread_finishes(&self.client, &self.pusher, now)
                .await
                .unwrap();
        }

        async fn mac(&self, present: bool, last_input: i64, now: i64) {
            let reason = if present { "input" } else { "idle" };
            self.client
                .report_presence("demo-mb", present, reason, last_input, now)
                .await
                .unwrap();
        }

        fn sent(&self) -> Vec<Value> {
            self.ntfy
                .posts
                .lock()
                .unwrap()
                .iter()
                .map(|(_, body)| serde_json::from_str(body["message"].as_str().unwrap()).unwrap())
                .filter(|m: &Value| m["type"] == "thread.finished")
                .collect()
        }

        /// The `thread.cleared` pushes posted.
        fn cleared(&self) -> Vec<Value> {
            self.ntfy
                .posts
                .lock()
                .unwrap()
                .iter()
                .map(|(_, body)| serde_json::from_str(body["message"].as_str().unwrap()).unwrap())
                .filter(|m: &Value| m["type"] == "thread.cleared")
                .collect()
        }

        /// Changes T3's read of `thread` (its `thread` object).
        fn set_read(&self, thread: &str, field: &str, value: Value) {
            self.t3.reads.lock().unwrap().get_mut(thread).unwrap()["thread"][field] = value;
        }

        async fn state(&self, thread: &str) -> String {
            self.client
                .list_thread_finishes(&[])
                .await
                .unwrap()
                .into_iter()
                .find(|r| r.thread_id == thread)
                .map(|r| r.state)
                .unwrap_or_default()
        }
    }

    #[tokio::test]
    async fn away_from_every_mac_the_phone_hears_at_once() {
        let r = rig().await;
        r.list("t1", "running", "run-1", NOW, json!({}));
        r.scan(NOW).await;
        assert_eq!(r.state("t1").await, THREAD_ACTIVE);
        assert!(r.sent().is_empty());

        r.ended("t1", "completed", "run-1", NOW + 20, "All done.");
        r.scan(NOW + 30).await;
        let sent = r.sent();
        assert_eq!(sent.len(), 1, "{sent:?}");
        assert_eq!(sent[0]["title"], "Finished: Title t1 · demo-server");
        assert_eq!(sent[0]["body"], "All done.");
        assert_eq!(sent[0]["threadId"], "t1");
        assert_eq!(sent[0]["environmentId"], "env-mb");
        assert_eq!(sent[0]["host"], "demo-server");
        assert_eq!(r.state("t1").await, THREAD_SENT);

        // Once only.
        r.scan(NOW + 60).await;
        assert_eq!(r.sent().len(), 1);
    }

    /// `t1`'s turn `run-1` ended at NOW + 20 and the phone was told.
    async fn sent_rig() -> Rig {
        let r = rig().await;
        r.list("t1", "running", "run-1", NOW, json!({}));
        r.scan(NOW).await;
        r.ended("t1", "completed", "run-1", NOW + 20, "All done.");
        r.scan(NOW + 30).await;
        assert_eq!(r.state("t1").await, THREAD_SENT);
        assert!(r.cleared().is_empty());
        r
    }

    #[tokio::test]
    async fn running_again_takes_the_last_turns_notification_back() {
        let r = sent_rig().await;
        r.list("t1", "running", "run-2", NOW + 40, json!({}));
        r.scan(NOW + 60).await;
        let cleared = r.cleared();
        assert_eq!(cleared.len(), 1, "{cleared:?}");
        assert_eq!(cleared[0]["key"], "thread.cleared:t1:run-1");
        assert_eq!(cleared[0]["threadId"], "t1");
        assert_eq!(r.state("t1").await, THREAD_ACTIVE);

        // Its own end notifies again, and clears nothing more.
        r.ended("t1", "completed", "run-2", NOW + 70, "Again.");
        r.scan(NOW + 90).await;
        assert_eq!(r.sent().len(), 2);
        assert_eq!(r.cleared().len(), 1);
    }

    #[tokio::test]
    async fn a_failed_turn_retried_as_the_same_run_notifies_again() {
        let r = rig().await;
        r.list("t1", "running", "run-1", NOW, json!({}));
        r.scan(NOW).await;
        r.ended("t1", "failed", "run-1", NOW + 20, "");
        r.scan(NOW + 30).await;

        // Prism's Retry: it fails again before a scan sees it running.
        follow_again(&r.client, "t1", "run-1", NOW + 40)
            .await
            .unwrap();
        r.ended("t1", "failed", "run-1", NOW + 50, "");
        r.scan(NOW + 60).await;

        // T3's own.
        r.list("t1", "running", "run-1", NOW + 70, json!({}));
        r.scan(NOW + 90).await;
        r.ended("t1", "completed", "run-1", NOW + 100, "Done.");
        r.scan(NOW + 120).await;

        let keys = |pushes: Vec<Value>| -> Vec<String> {
            pushes
                .iter()
                .map(|m| m["key"].as_str().unwrap().to_string())
                .collect()
        };
        let failures = [NOW + 20, NOW + 50].map(|at| format!("t1:run-1:{at}"));
        let finished = failures
            .clone()
            .map(|turn| format!("thread.finished:{turn}"));
        assert_eq!(keys(r.sent())[..2], finished);
        assert_eq!(keys(r.sent())[2..], ["thread.finished:t1:run-1"]);
        // Each failure is taken back by its own turn once it runs again.
        let cleared = failures.map(|turn| format!("thread.cleared:{turn}"));
        assert_eq!(keys(r.cleared()), cleared);
    }

    #[tokio::test]
    async fn a_turn_between_scans_takes_the_last_ones_back_even_when_seen() {
        let r = sent_rig().await;
        // Back at the Mac: the next short turn is seen there, not sent.
        r.mac(true, NOW + 55, NOW + 55).await;
        r.ended("t1", "completed", "run-2", NOW + 50, "Quick.");
        r.scan(NOW + 60).await;
        assert_eq!(r.state("t1").await, THREAD_SEEN);
        assert_eq!(r.sent().len(), 1);
        let cleared = r.cleared();
        assert_eq!(cleared.len(), 1, "{cleared:?}");
        assert_eq!(cleared[0]["key"], "thread.cleared:t1:run-1");
    }

    #[tokio::test]
    async fn reading_it_after_the_end_takes_it_back() {
        let r = sent_rig().await;
        // Looked at before the turn ended: still news.
        r.set_read("t1", "lastVisitedAt", json!(iso(NOW + 10)));
        r.scan(NOW + 60).await;
        assert!(r.cleared().is_empty());
        assert_eq!(r.state("t1").await, THREAD_SENT);

        r.set_read("t1", "lastVisitedAt", json!(iso(NOW + 80)));
        r.scan(NOW + 90).await;
        assert_eq!(r.cleared().len(), 1);
        assert_eq!(r.state("t1").await, THREAD_CLEARED);
        // Once only.
        r.scan(NOW + 120).await;
        assert_eq!(r.cleared().len(), 1);
    }

    #[tokio::test]
    async fn settling_snoozing_or_archiving_takes_it_back() {
        for field in ["settled", "snoozed", "archived"] {
            let r = sent_rig().await;
            r.set_read("t1", field, json!(true));
            r.scan(NOW + 60).await;
            assert_eq!(r.cleared().len(), 1, "{field}");
            assert_eq!(r.state("t1").await, THREAD_CLEARED, "{field}");
        }
    }

    #[tokio::test]
    async fn a_finished_push_still_pending_once_cleared_is_not_posted() {
        let r = sent_rig().await;
        let row = r
            .client
            .list_thread_finishes(&[THREAD_SENT])
            .await
            .unwrap()
            .remove(0);
        let finished = finished_notification(&row, NOW + 30);
        assert!(
            crate::push::still_current(&r.client, &finished, NOW + 40)
                .await
                .unwrap()
        );
        r.set_read("t1", "settled", json!(true));
        r.scan(NOW + 60).await;
        assert!(
            !crate::push::still_current(&r.client, &finished, NOW + 70)
                .await
                .unwrap()
        );
    }

    #[tokio::test]
    async fn a_t3_that_did_not_answer_the_scan_is_not_read() {
        let r = sent_rig().await;
        r.set_read("t1", "settled", json!(true));
        let mut listing = list_active(&r.hub).await;
        for s in &mut listing {
            s.threads = None;
        }
        track_thread_finishes(&r.client, &r.hub, &listing, NOW + 60)
            .await
            .unwrap();
        assert_eq!(r.state("t1").await, THREAD_SENT);
    }

    #[tokio::test]
    async fn a_day_old_notification_is_left_alone() {
        let r = sent_rig().await;
        r.set_read("t1", "settled", json!(true));
        r.scan(NOW + 30 + GIVE_UP_SECS + 1).await;
        assert!(r.cleared().is_empty());
        assert_eq!(r.state("t1").await, THREAD_SENT);
    }

    #[tokio::test]
    async fn at_the_mac_it_waits_and_the_idle_minute_sends_it_retroactively() {
        let r = rig().await;
        r.mac(true, NOW - 5, NOW).await;
        r.list("t1", "running", "run-1", NOW, json!({}));
        r.scan(NOW).await;
        r.ended("t1", "completed", "run-1", NOW + 20, "Done.");
        r.scan(NOW + 30).await;
        assert!(r.sent().is_empty());
        assert_eq!(r.state("t1").await, THREAD_HELD);

        // A heartbeat without input since: still held.
        r.mac(true, NOW + 10, NOW + 40).await;
        r.tick(NOW + 42).await;
        assert!(r.sent().is_empty());

        // The idle minute runs out with no input after the end: sent now.
        r.mac(false, NOW + 10, NOW + 10 + PRESENCE_IDLE_SECS).await;
        r.tick(NOW + 72).await;
        assert_eq!(r.sent().len(), 1);
        assert_eq!(r.state("t1").await, THREAD_SENT);
    }

    #[tokio::test]
    async fn input_after_the_end_means_the_owner_saw_it() {
        let r = rig().await;
        r.mac(true, NOW - 5, NOW).await;
        r.list("t1", "running", "run-1", NOW, json!({}));
        r.scan(NOW).await;
        r.ended("t1", "completed", "run-1", NOW + 20, "Done.");
        r.scan(NOW + 30).await;
        assert_eq!(r.state("t1").await, THREAD_HELD);

        let hb = NOW + rocky_prism::PRESENCE_HEARTBEAT_SECS;
        r.mac(true, NOW + 25, hb).await;
        r.tick(hb + 1).await;
        assert_eq!(r.state("t1").await, THREAD_SEEN);
        // Leaving afterwards sends nothing.
        r.mac(false, NOW + 25, hb + 50).await;
        r.tick(hb + 55).await;
        assert!(r.sent().is_empty());
    }

    #[tokio::test]
    async fn a_mac_that_stops_reporting_counts_as_away() {
        let r = rig().await;
        r.mac(true, NOW - 5, NOW).await;
        r.list("t1", "running", "run-1", NOW, json!({}));
        r.scan(NOW).await;
        r.ended("t1", "failed", "run-1", NOW + 20, "");
        r.scan(NOW + 30).await;
        assert!(r.sent().is_empty());
        // The lid closed and the Mac slept before its last write synced.
        r.tick(NOW + 30 + rocky_prism::PRESENCE_FRESH_SECS).await;
        let sent = r.sent();
        assert_eq!(sent.len(), 1);
        assert_eq!(sent[0]["title"], "Failed: Title t1 · demo-server");
        assert_eq!(sent[0]["body"], "The thread ended without a final message.");
    }

    #[tokio::test]
    async fn a_turn_shorter_than_a_scan_counts_and_old_ones_dont() {
        let r = rig().await;
        r.ended("quick", "completed", "run-3", NOW - 10, "Quick answer.");
        r.scan(NOW).await;
        assert_eq!(r.sent().len(), 1);
        assert_eq!(r.sent()[0]["threadId"], "quick");

        // Changed lately (settled, renamed), but its turn ended long ago.
        r.ended("old", "completed", "run-9", NOW - 3600, "Old.");
        r.list("old", "completed", "run-9", NOW + 25, json!({}));
        r.scan(NOW + 30).await;
        assert_eq!(r.sent().len(), 1);
        assert_eq!(r.state("old").await, THREAD_SKIPPED);

        // The quick thread's next short turn counts again.
        r.ended("quick", "completed", "run-4", NOW + 50, "Again.");
        r.scan(NOW + 60).await;
        let sent = r.sent();
        assert_eq!(sent.len(), 2);
        assert_eq!(sent[1]["body"], "Again.");
    }

    #[tokio::test]
    async fn subagents_delegated_work_prism_agents_and_stops_are_left_out() {
        let r = rig().await;
        r.client
            .save_agent(&AgentRow {
                thread_id: "prism-agent".into(),
                client: "demo-server".into(),
                state: "active".into(),
                ..AgentRow::default()
            })
            .await
            .unwrap();
        r.list("child", "running", "r", NOW, json!({"parentThreadId": "p"}));
        r.list(
            "delegated",
            "running",
            "r",
            NOW,
            json!({"delegatedFrom": {"threadId": "x"}}),
        );
        r.list("prism-agent", "running", "r", NOW, json!({}));
        r.list("stopped", "running", "r", NOW, json!({}));
        r.scan(NOW).await;
        assert_eq!(r.state("child").await, "");
        assert_eq!(r.state("delegated").await, "");
        assert_eq!(r.state("prism-agent").await, "");
        assert_eq!(r.state("stopped").await, THREAD_ACTIVE);

        r.ended("stopped", "interrupted", "r", NOW + 10, "");
        r.scan(NOW + 30).await;
        assert_eq!(r.state("stopped").await, THREAD_SKIPPED);
        assert!(r.sent().is_empty());
    }

    #[tokio::test]
    async fn a_relay_route_dropping_out_moves_the_row_to_the_direct_route() {
        let r = rig().await;
        // `listing(direct, relay)`: the direct T3 and a relay to the same
        // threads, each either answering (true) or not (None listed).
        let listing = |direct: bool, relay: bool| {
            let r = &r;
            async move {
                let mut out = list_active(&r.hub).await;
                let live = out
                    .iter()
                    .find(|s| s.client == "demo-server" && s.via.is_empty())
                    .cloned()
                    .expect("direct source");
                out.push(SourceThreads {
                    via: "env-relay".into(),
                    host: "relay-host".into(),
                    threads: if relay { live.threads.clone() } else { None },
                    ..live
                });
                if !direct {
                    for s in out.iter_mut().filter(|s| s.via.is_empty()) {
                        s.threads = None;
                    }
                }
                out
            }
        };
        async fn route(r: &Rig) -> (String, String) {
            r.client
                .list_thread_finishes(&[])
                .await
                .unwrap()
                .into_iter()
                .find(|row| row.thread_id == "t1")
                .map(|row| (row.state, row.via))
                .unwrap_or_default()
        }
        let track = |l: Vec<SourceThreads>, now: i64| {
            let r = &r;
            async move {
                track_thread_finishes(&r.client, &r.hub, &l, now)
                    .await
                    .unwrap();
                deliver_thread_finishes(&r.client, &r.pusher, now)
                    .await
                    .unwrap();
            }
        };

        r.list("t1", "running", "run-1", NOW, json!({}));
        // Only the relay answers: the row is stored on it.
        track(listing(false, true).await, NOW).await;
        assert_eq!(route(&r).await, (THREAD_ACTIVE.into(), "env-relay".into()));
        // Both list it: a route change alone does not rewrite the row.
        track(listing(true, true).await, NOW + 30).await;
        assert_eq!(route(&r).await, (THREAD_ACTIVE.into(), "env-relay".into()));
        // The relay drops out while the direct route still lists it: the row
        // moves to the route that will see the turn end.
        track(listing(true, false).await, NOW + 60).await;
        assert_eq!(route(&r).await, (THREAD_ACTIVE.into(), String::new()));

        r.ended(
            "t1",
            "completed",
            "run-1",
            NOW + 70,
            "Done over the direct route.",
        );
        track(listing(true, false).await, NOW + 90).await;
        let sent = r.sent();
        assert_eq!(sent.len(), 1, "{sent:?}");
        assert_eq!(sent[0]["body"], "Done over the direct route.");
        assert_eq!(r.state("t1").await, THREAD_SENT);
    }

    #[tokio::test]
    async fn running_threads_list_every_top_level_thread_with_its_project() {
        let r = rig().await;
        r.client
            .save_agent(&AgentRow {
                thread_id: "prism-agent".into(),
                client: "demo-server".into(),
                state: "active".into(),
                ..AgentRow::default()
            })
            .await
            .unwrap();
        r.list(
            "owner",
            "running",
            "r1",
            NOW,
            json!({"projectId": "project-platform", "createdAt": iso(NOW - 60)}),
        );
        r.list(
            "prism-agent",
            "waiting",
            "r2",
            NOW,
            json!({"createdAt": iso(NOW - 30)}),
        );
        r.list(
            "child",
            "running",
            "r",
            NOW,
            json!({"parentThreadId": "owner"}),
        );
        r.list(
            "delegated",
            "running",
            "r",
            NOW,
            json!({"delegatedFrom": {"threadId": "owner"}}),
        );
        let track = |now: i64| {
            let r = &r;
            async move {
                let listing = list_active(&r.hub).await;
                track_running_threads(&r.client, &r.hub, &listing, &[], now)
                    .await
                    .unwrap();
            }
        };
        track(NOW).await;
        let shown = r.client.list_running_threads(NOW).await.unwrap();
        let ids: Vec<&str> = shown.iter().map(|t| t.thread_id.as_str()).collect();
        // Prism's own agents are threads of their own too; subagents and
        // delegated work are not. Newest first.
        assert_eq!(ids, ["prism-agent", "owner"]);
        let owner = &shown[1];
        assert_eq!(owner.host, "demo-server");
        assert_eq!(owner.environment_id, "env-mb");
        assert_eq!(owner.status, "running");
        assert_eq!(owner.title, "Title owner");
        assert_eq!(
            owner.project_id,
            "repo:gitea.example.org/x/selfhosted-platform"
        );
        assert_eq!(owner.project_name, "selfhosted-platform");
        assert_eq!(owner.project_icon, "");
        assert_eq!(shown[0].project_id, "");

        // Its turn ended: gone at the next scan.
        r.list("owner", "completed", "r1", NOW + 20, json!({}));
        track(NOW + 30).await;
        let ids: Vec<String> = r
            .client
            .list_running_threads(NOW + 30)
            .await
            .unwrap()
            .into_iter()
            .map(|t| t.thread_id)
            .collect();
        assert_eq!(ids, ["prism-agent"]);

        // A T3 that doesn't answer forgets nothing; its rows go stale.
        r.t3.list_down
            .store(true, std::sync::atomic::Ordering::SeqCst);
        track(NOW + 60).await;
        assert_eq!(
            r.client.list_running_threads(NOW + 60).await.unwrap().len(),
            1
        );
        let later = NOW + rocky_prism::RUNNING_THREAD_STALE_SECS + 1;
        assert!(
            r.client
                .list_running_threads(later)
                .await
                .unwrap()
                .is_empty()
        );
    }

    /// T3's client API for favicons: `assets.createUrl` over the WebSocket
    /// and the signed file; counts both, the file `favicon` at `revision`.
    #[derive(Clone, Default)]
    struct FaviconT3 {
        mints: Arc<std::sync::atomic::AtomicUsize>,
        downloads: Arc<std::sync::atomic::AtomicUsize>,
        revision: Arc<std::sync::Mutex<String>>,
        favicon: Arc<std::sync::Mutex<Vec<u8>>>,
    }

    async fn favicon_t3(t3: FaviconT3) -> String {
        use axum::extract::ws::{Message as WsMessage, WebSocketUpgrade};
        use axum::response::IntoResponse;
        use std::sync::atomic::Ordering::SeqCst;
        let app = axum::Router::new()
            .route(
                "/ws",
                axum::routing::get(
                    |axum::extract::State(t3): axum::extract::State<FaviconT3>, ws: WebSocketUpgrade| async move {
                        ws.on_upgrade(move |mut socket| async move {
                            if let Some(Ok(WsMessage::Text(raw))) = socket.recv().await {
                                let v: Value = serde_json::from_str(&raw).unwrap();
                                assert_eq!(v["tag"], "assets.createUrl");
                                assert_eq!(v["payload"]["resource"]["_tag"], "project-favicon");
                                assert_eq!(v["payload"]["resource"]["cwd"], "/srv/selfhosted-platform");
                                t3.mints.fetch_add(1, SeqCst);
                                let revision = t3.revision.lock().unwrap().clone();
                                let reply = json!({"_tag": "Exit", "requestId": "1", "exit": {"_tag": "Success",
                                    "value": {"relativeUrl": "/api/assets/signed-token/favicon.png",
                                              "expiresAt": 1, "fileRevision": revision}}});
                                let _ = socket.send(WsMessage::Text(reply.to_string().into())).await;
                            }
                        })
                    },
                ),
            )
            .route(
                "/api/assets/signed-token/favicon.png",
                axum::routing::get(|axum::extract::State(t3): axum::extract::State<FaviconT3>| async move {
                    t3.downloads.fetch_add(1, SeqCst);
                    let body = t3.favicon.lock().unwrap().clone();
                    ([(axum::http::header::CONTENT_TYPE, "image/png")], body).into_response()
                }),
            )
            .with_state(t3);
        serve(app).await
    }

    #[tokio::test]
    async fn favicons_come_from_t3_and_only_again_when_they_changed() {
        use std::sync::atomic::Ordering::SeqCst;
        let r = rig().await;
        let t3 = FaviconT3::default();
        *t3.revision.lock().unwrap() = "rev-1".into();
        *t3.favicon.lock().unwrap() = b"\x89PNG first".to_vec();
        let origin = favicon_t3(t3.clone()).await;
        let sessions = [T3ClientSessionRow {
            machine: "demo-mb".into(),
            origin,
            token: "client-token".into(),
            environment_id: "env-mb".into(),
            expires_at: NOW + 3600,
        }];
        let platform = ProjectInfo {
            id: "repo:gitea.example.org/x/selfhosted-platform".into(),
            name: "selfhosted-platform".into(),
            workspace_root: "/srv/selfhosted-platform".into(),
            favicon_path: "/srv/selfhosted-platform/favicon.png".into(),
            ..ProjectInfo::default()
        };
        // One with an icon chosen in T3, one without a favicon, one on a
        // host without a session: none of them is asked for.
        let chosen = ProjectInfo {
            id: "repo:x/chosen".into(),
            icon: r#"{"kind":"emoji","emoji":"🚀"}"#.into(),
            ..platform.clone()
        };
        let plain = ProjectInfo {
            id: "repo:x/plain".into(),
            favicon_path: String::new(),
            ..platform.clone()
        };
        let projects = |at: &str| {
            vec![
                (at.to_string(), platform.clone()),
                ("demo-mb".to_string(), chosen.clone()),
                ("demo-mb".to_string(), plain.clone()),
                (
                    "demo-tp".to_string(),
                    ProjectInfo {
                        id: "repo:x/elsewhere".into(),
                        ..platform.clone()
                    },
                ),
            ]
        };
        refresh_project_icons(&r.client, projects("demo-mb"), &sessions, NOW)
            .await
            .unwrap();
        let icon = r
            .client
            .project_icon(&platform.id)
            .await
            .unwrap()
            .expect("favicon kept");
        assert_eq!(icon.mime, "image/png");
        assert_eq!(icon.revision, "rev-1");
        assert_eq!(
            data_encoding::BASE64.decode(icon.data.as_bytes()).unwrap(),
            b"\x89PNG first"
        );
        assert_eq!(r.client.list_project_icons().await.unwrap().len(), 1);
        assert_eq!((t3.mints.load(SeqCst), t3.downloads.load(SeqCst)), (1, 1));

        // Within the hour: not asked again.
        refresh_project_icons(&r.client, projects("demo-mb"), &sessions, NOW + 60)
            .await
            .unwrap();
        assert_eq!(t3.mints.load(SeqCst), 1);
        // An hour later, unchanged: asked, not downloaded.
        let later = NOW + PROJECT_ICON_CHECK_SECS;
        refresh_project_icons(&r.client, projects("demo-mb"), &sessions, later)
            .await
            .unwrap();
        assert_eq!((t3.mints.load(SeqCst), t3.downloads.load(SeqCst)), (2, 1));
        // Changed, and too large to keep: no picture, so the apps draw T3's other icon.
        *t3.revision.lock().unwrap() = "rev-2".into();
        *t3.favicon.lock().unwrap() = vec![0; PROJECT_ICON_MAX_BYTES + 1];
        let again = later + PROJECT_ICON_CHECK_SECS;
        refresh_project_icons(&r.client, projects("demo-mb"), &sessions, again)
            .await
            .unwrap();
        assert_eq!(t3.downloads.load(SeqCst), 2);
        assert_eq!(r.client.project_icon(&platform.id).await.unwrap(), None);
    }

    #[test]
    fn running_threads_are_written_only_when_they_change_or_need_confirming() {
        let listed = |status: &str, via: &str| SourceThreads {
            client: "demo-server".into(),
            via: via.into(),
            host: "demo-mb".into(),
            threads: Some(vec![ListedThread {
                thread_id: "t1".into(),
                title: "Fix the build".into(),
                status: status.into(),
                link: "[T](t3-thread://v2/env-mb/t1)".into(),
                updated_at: iso(NOW),
                ..ListedThread::default()
            }]),
        };
        let none = BTreeMap::new();
        let (save, remove) = plan_running_threads(&[], &[listed("running", "")], &none, NOW);
        assert_eq!(save.len(), 1);
        assert!(remove.is_empty());
        let row = save[0].clone();
        assert_eq!(
            (row.host.as_str(), row.environment_id.as_str()),
            ("demo-mb", "env-mb")
        );

        // Unchanged, and T3's own update time moving on: nothing to write.
        let mut busier = listed("running", "");
        busier.threads.as_mut().unwrap()[0].updated_at = iso(NOW + 25);
        let existing = std::slice::from_ref(&row);
        assert!(
            plan_running_threads(existing, &[busier.clone()], &none, NOW + 30)
                .0
                .is_empty()
        );
        // A second route listing it too doesn't move it.
        let both = [listed("running", "env-relay"), busier.clone()];
        assert!(
            plan_running_threads(existing, &both, &none, NOW + 30)
                .0
                .is_empty()
        );
        // Confirmed again after the refresh interval.
        let due = NOW + RUNNING_THREAD_REFRESH_SECS;
        assert_eq!(
            plan_running_threads(existing, &[busier], &none, due)
                .0
                .len(),
            1
        );
        // A change the apps show is written at once.
        let waiting = plan_running_threads(existing, &[listed("waiting", "")], &none, NOW + 30).0;
        assert_eq!(waiting[0].status, "waiting");
        // Another route answering without it leaves it alone; its own route
        // answering without it forgets it.
        let other = SourceThreads {
            threads: Some(Vec::new()),
            ..listed("running", "env-relay")
        };
        assert!(
            plan_running_threads(existing, &[other], &none, NOW + 30)
                .1
                .is_empty()
        );
        let empty = SourceThreads {
            threads: Some(Vec::new()),
            ..listed("running", "")
        };
        assert_eq!(
            plan_running_threads(existing, &[empty], &none, NOW + 30).1,
            ["t1"]
        );
    }

    #[test]
    fn environments_come_from_the_link() {
        assert_eq!(
            environment_from_link("[T](t3-thread://v2/b35c/mcp:launch:abc)"),
            "b35c"
        );
        assert_eq!(environment_from_link("https://x/threads/env/t"), "env");
        assert_eq!(environment_from_link("https://x/threads/"), "");
        assert_eq!(environment_from_link(""), "");
    }
}
