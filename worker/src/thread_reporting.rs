//! Machine-authenticated T3 reports and steer answers (docs/prism-api.md).

use crate::admin::error;
use crate::authorize::MachineIdentity;
use crate::http::AppState;
use axum::{
    Extension, Json,
    extract::{Path, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use chrono::Utc;
use rocky_prism::{
    AgentRow, PrismClient, PrismError, RECENT_THREAD_ANSWER_MS, RunningThreadRow, ThreadAnswer,
    ThreadAnswerRow, ThreadReport,
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::{BTreeMap, BTreeSet};

pub(crate) const MAX_REPORT_BYTES: usize = 128 * 1024;
pub(crate) const MAX_ANSWER_BYTES: usize = 64 * 1024;

pub(crate) async fn get_threads(State(state): State<AppState>) -> Response {
    match thread_list(&state.client, Utc::now().timestamp_millis()).await {
        Ok(list) => Json(list).into_response(),
        Err(e) => storage_error(e),
    }
}

pub(crate) async fn post_report(
    State(state): State<AppState>,
    Extension(MachineIdentity(host)): Extension<MachineIdentity>,
    Path(id): Path<String>,
    Json(patch): Json<ThreadReport>,
) -> Response {
    if !valid_thread_id(&id) {
        return invalid("Invalid thread ID.");
    }
    if let Err(message) = validate_report(&patch) {
        return invalid(message);
    }
    match thread_target(&state, &id).await {
        Ok(Some(thread)) if thread.host != host => return wrong_host(),
        Err(e) => return storage_error(e),
        _ => {}
    }
    match state
        .client
        .update_thread_report(&host, &id, patch, Utc::now().timestamp_millis())
        .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(e) => storage_error(e),
    }
}

#[derive(Deserialize)]
pub(crate) struct AnswerRequest {
    answer_text: String,
}

pub(crate) async fn post_answer(
    State(state): State<AppState>,
    Extension(MachineIdentity(host)): Extension<MachineIdentity>,
    Path(id): Path<String>,
    Json(body): Json<AnswerRequest>,
) -> Response {
    let text = body.answer_text.trim();
    if !valid_thread_id(&id) {
        return invalid("Invalid thread ID.");
    }
    if text.is_empty() || text.len() > 10_000 {
        return invalid("answer_text must contain 1–10,000 bytes.");
    }
    let thread = match thread_target(&state, &id).await {
        Ok(Some(thread)) if thread.host != host => return wrong_host(),
        Ok(Some(thread)) => thread,
        Ok(None) => {
            return error(
                StatusCode::NOT_FOUND,
                "Thread hasn't been seen by Prism.",
                "not_found",
            );
        }
        Err(e) => return storage_error(e),
    };
    let row = ThreadAnswerRow {
        thread,
        answer: ThreadAnswer {
            answer_text: text.to_string(),
            answered_at_ms: Utc::now().timestamp_millis(),
        },
    };
    match state.client.save_thread_answer(&row).await {
        Ok(()) => Json(row.answer).into_response(),
        Err(e) => storage_error(e),
    }
}

/// Prefer metadata from the running-thread scan. A Prism agent can post
/// before its first scan and a watched thread can answer after its last one.
async fn thread_target(state: &AppState, id: &str) -> Result<Option<RunningThreadRow>, PrismError> {
    let client = &state.client;
    if let Some(thread) = client.get_running_thread_row(id).await? {
        return Ok(Some(thread));
    }
    if let Some(agent) = client.get_agent(id).await? {
        let host = agent_host(&agent, &state.cfg.cluster_machine).to_owned();
        let environment = crate::threads::environment_from_link(&agent.link);
        return Ok(Some(RunningThreadRow {
            thread_id: agent.thread_id,
            host,
            environment_id: if environment.is_empty() {
                agent.environment_id
            } else {
                environment
            },
            title: agent.title,
            created_at: agent.created_at,
            updated_at: agent.updated_at,
            ..Default::default()
        }));
    }
    Ok(client
        .get_thread_finish(id)
        .await?
        .map(|thread| RunningThreadRow {
            thread_id: thread.thread_id,
            host: thread.host,
            environment_id: thread.environment_id,
            title: thread.title,
            updated_at: thread.updated_at,
            ..Default::default()
        }))
}

/// The machine running an agent, including rows from before the host was recorded.
pub fn agent_host<'a>(agent: &'a AgentRow, cluster_machine: &'a str) -> &'a str {
    if !agent.host.is_empty() {
        &agent.host
    } else if !agent.environment_id.is_empty()
        && !agent.target.is_empty()
        && agent.target != crate::config::CLUSTER_TARGET
    {
        &agent.target
    } else if !agent.client.is_empty() {
        &agent.client
    } else {
        cluster_machine
    }
}

fn valid_thread_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 512 && !id.chars().any(|c| c.is_control() || c.is_whitespace())
}

fn invalid(message: &str) -> Response {
    error(StatusCode::BAD_REQUEST, message, "invalid")
}

fn wrong_host() -> Response {
    error(
        StatusCode::FORBIDDEN,
        "Only the thread's host can update it.",
        "forbidden",
    )
}

fn storage_error(e: PrismError) -> Response {
    eprintln!("prism-worker: thread reporting: {e}");
    error(
        StatusCode::SERVICE_UNAVAILABLE,
        "Thread reporting storage unavailable.",
        "unavailable",
    )
}

fn validate_report(patch: &ThreadReport) -> Result<(), &'static str> {
    if *patch == ThreadReport::default() {
        return Err("Supply at least one widget.");
    }
    if patch.task_list.as_ref().is_some_and(|tasks| {
        tasks.len() > 30 || tasks.iter().any(|task| !valid_label(&task.label, 180))
    }) {
        return Err("Supply up to 30 tasks with labels of 1–180 bytes.");
    }
    if patch.metrics.as_ref().is_some_and(|metrics| {
        metrics.len() > 20
            || metrics
                .iter()
                .any(|m| !valid_label(&m.name, 80) || m.unit.as_ref().is_some_and(|u| u.len() > 24))
    }) {
        return Err(
            "Supply up to 20 metrics with names of 1–80 bytes and units of up to 24 bytes.",
        );
    }
    if patch.screenshots.as_ref().is_some_and(|screens| {
        screens.len() > 4
            || screens.iter().any(|s| {
                !valid_image(&s.url_or_data) || s.caption.as_ref().is_some_and(|c| c.len() > 240)
            })
    }) {
        return Err(
            "Supply up to four HTTPS image URLs or base64 PNG, JPEG or WebP data URIs with captions of up to 240 bytes.",
        );
    }
    if patch.status.as_ref().is_some_and(|s| s.len() > 800) {
        return Err("status must be at most 800 bytes.");
    }
    Ok(())
}

fn valid_label(text: &str, max_bytes: usize) -> bool {
    !text.trim().is_empty() && text.len() <= max_bytes
}

fn valid_image(image: &str) -> bool {
    if image.len() <= 2048
        && let Ok(url) = url::Url::parse(image)
        && url.scheme() == "https"
        && url.has_host()
        && url.username().is_empty()
        && url.password().is_none()
    {
        return true;
    }
    image.len() <= 24 * 1024
        && image.split_once(',').is_some_and(|(header, data)| {
            matches!(
                header,
                "data:image/png;base64" | "data:image/jpeg;base64" | "data:image/webp;base64"
            ) && !data.is_empty()
                && data_encoding::BASE64.decode(data.as_bytes()).is_ok()
        })
}

/// The same list for the HTTP API and the apps' local Rocky replica.
pub async fn thread_list(client: &PrismClient, now_ms: i64) -> Result<Value, PrismError> {
    let running = client.list_running_threads(now_ms / 1000).await?;
    let mut reports = client.list_active_thread_reports(now_ms).await?;
    let mut answers = client.list_thread_answers(now_ms).await?;
    let favicons: BTreeMap<_, _> = client
        .list_project_icons()
        .await?
        .into_iter()
        .filter(|i| !i.data.is_empty())
        .map(|i| (i.project_id, i.revision))
        .collect();
    let mut out = Vec::with_capacity(running.len());
    let mut shown = BTreeSet::new();
    for thread in running {
        let key = (thread.host.clone(), thread.thread_id.clone());
        let report = reports.remove(&key);
        let answer = answers.remove(&key).map(|row| row.answer);
        shown.insert(thread.thread_id.clone());
        out.push(thread_view(client, &thread, &favicons, true, report, answer).await?);
    }
    let mut recent: Vec<_> = answers
        .into_values()
        .filter(|row| row.answer.answered_at_ms >= now_ms - RECENT_THREAD_ANSWER_MS)
        .collect();
    recent.sort_by(|a, b| {
        b.answer
            .answered_at_ms
            .cmp(&a.answer.answered_at_ms)
            .then_with(|| a.thread.thread_id.cmp(&b.thread.thread_id))
    });
    for row in recent {
        if shown.insert(row.thread.thread_id.clone()) {
            out.push(
                thread_view(
                    client,
                    &row.thread,
                    &favicons,
                    false,
                    None,
                    Some(row.answer),
                )
                .await?,
            );
        }
    }
    Ok(json!({"threads": out}))
}

async fn thread_view(
    client: &PrismClient,
    thread: &RunningThreadRow,
    favicons: &BTreeMap<String, String>,
    active: bool,
    report: Option<ThreadReport>,
    answer: Option<ThreadAnswer>,
) -> Result<Value, PrismError> {
    let agent = client.get_agent(&thread.thread_id).await?.is_some();
    let icon = serde_json::from_str::<Value>(&thread.project_icon)
        .ok()
        .filter(Value::is_object);
    Ok(json!({
        "id": thread.thread_id,
        "environmentId": thread.environment_id,
        "host": thread.host,
        "projectId": thread.project_id,
        "project": thread.project_name,
        "projectIcon": icon,
        "projectFavicon": favicons.get(&thread.project_id).map_or("", String::as_str),
        "title": thread.title,
        "status": if active { thread.status.as_str() } else { "answered" },
        "active": active,
        "agentId": if agent { thread.thread_id.as_str() } else { "" },
        "createdAt": thread.created_at,
        "updatedAt": thread.updated_at,
        "seenAt": thread.seen_at,
        "report": report,
        "lastAnswer": answer,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{auth::machine_token, config::Config};
    use reqwest::Client;
    use std::sync::Arc;

    #[tokio::test]
    async fn reports_merge_across_scans_and_steer_answers_stay_visible_after_finish() {
        let dir = tempfile::tempdir().unwrap();
        let db = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .unwrap(),
        );
        let key = b"thread-report-test-key-0123456789abcdef";
        let mut cfg = Config::default();
        for host in ["dev-a", "dev-b"] {
            cfg.publish
                .machines
                .insert(host.into(), "host.example".into());
        }
        let base = crate::testutil::serve(crate::http::router(
            AppState::new(db.clone(), Some(key.to_vec())).with_config(Arc::new(cfg)),
        ))
        .await;
        let http = Client::new();
        let token = machine_token(key, "dev-a").unwrap();
        let wrong = machine_token(key, "dev-b").unwrap();
        let outsider = machine_token(key, "other").unwrap();
        let report = format!("{base}/v1/threads/mcp%3Alaunch%3Ax%2Fy/report");
        let answer = format!("{base}/v1/threads/mcp%3Alaunch%3Ax%2Fy/answer");
        let list = format!("{base}/v1/threads");
        let checklist = json!({"task_list":[{"label":"Run tests","status":"in_progress"}]});
        assert_eq!(
            http.post(&report)
                .json(&checklist)
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            http.post(&report)
                .bearer_auth(outsider)
                .json(&checklist)
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::FORBIDDEN
        );
        assert_eq!(
            http.post(&report)
                .bearer_auth(&token)
                .json(&checklist)
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::NO_CONTENT,
            "a report can arrive before the first scan"
        );

        let now = Utc::now().timestamp();
        let id = "mcp:launch:x/y";
        let mut running = RunningThreadRow {
            thread_id: id.into(),
            host: "dev-a".into(),
            environment_id: "env".into(),
            title: "Test a change".into(),
            status: "running".into(),
            created_at: now,
            seen_at: now,
            ..Default::default()
        };
        db.apply_running_threads(&[running.clone()], &[])
            .await
            .unwrap();
        assert_eq!(
            http.post(&report)
                .bearer_auth(&wrong)
                .json(&checklist)
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::FORBIDDEN
        );
        assert_eq!(
            http.post(&answer)
                .bearer_auth(&wrong)
                .json(&json!({"answer_text":"wrong"}))
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::FORBIDDEN
        );
        let metrics = json!([{"name":"P95","value":12.5,"unit":"ms","delta":-3.1}]);
        let screenshots = json!([
            {"url_or_data":"https://assets.example/screen.png","caption":"Preview"},
            {"url_or_data":"data:image/png;base64,iVBORw0KGgo="}
        ]);
        assert_eq!(
            http.post(&report).bearer_auth(&token)
                .json(&json!({"benchmark_scores":metrics,"screenshots":screenshots,"note":"Running suite"}))
                .send().await.unwrap().status(),
            StatusCode::NO_CONTENT
        );
        assert_eq!(
            http.post(&report)
                .bearer_auth(&token)
                .json(&json!({"screenshots":[{"url_or_data":"file:///tmp/preview.png"}]}))
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::BAD_REQUEST
        );

        running.title = "Renamed during a scan".into();
        db.apply_running_threads(&[running], &[]).await.unwrap();
        let reply: Value = http
            .post(&answer)
            .bearer_auth(&token)
            .json(&json!({"answer_text":"All tests passed."}))
            .send()
            .await
            .unwrap()
            .error_for_status()
            .unwrap()
            .json()
            .await
            .unwrap();
        let shown: Value = http
            .get(&list)
            .bearer_auth(&token)
            .send()
            .await
            .unwrap()
            .error_for_status()
            .unwrap()
            .json()
            .await
            .unwrap();
        let thread = &shown["threads"][0];
        assert_eq!(thread["title"], "Renamed during a scan");
        assert_eq!(thread["active"], true);
        assert_eq!(thread["lastAnswer"], reply);
        assert_eq!(thread["report"]["task_list"], checklist["task_list"]);
        assert_eq!(thread["report"]["metrics"], metrics);
        assert_eq!(thread["report"]["screenshots"][0], screenshots[0]);
        assert_eq!(thread["report"]["status"], "Running suite");

        assert_eq!(
            http.post(&report)
                .bearer_auth(&token)
                .json(&json!({"screenshots":[],"status":""}))
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::NO_CONTENT
        );
        let now_ms = Utc::now().timestamp_millis();
        let cleared = thread_list(&db, now_ms).await.unwrap();
        assert_eq!(cleared["threads"][0]["report"]["screenshots"], json!([]));
        assert_eq!(cleared["threads"][0]["report"]["status"], "");
        assert_eq!(cleared["threads"][0]["report"]["metrics"], metrics);

        db.apply_running_threads(&[], &[id.into()]).await.unwrap();
        let retained = thread_list(&db, now_ms).await.unwrap();
        assert_eq!(retained["threads"][0]["id"], id);
        assert_eq!(retained["threads"][0]["active"], false);
        assert_eq!(retained["threads"][0]["environmentId"], "env");
        assert!(retained["threads"][0]["report"].is_null());
        assert_eq!(retained["threads"][0]["lastAnswer"], reply);
        let expired = thread_list(&db, now_ms + RECENT_THREAD_ANSWER_MS + 1)
            .await
            .unwrap();
        assert_eq!(expired, json!({"threads":[]}));
    }
}
