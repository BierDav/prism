//! Assistant magic picks: `"auto"` target (T3's Auto, asked of a T3) and
//! `"auto"` project (OpenAI-compatible chat completion, ported from the Go
//! server's `magic.go`).

use crate::config::{CLUSTER_TARGET, Config};
use crate::t3::{Secrets, T3Hub};
pub use prism_state::host_project;
use prism_state::{HostState, PrismClient, ProjectRow};
use serde::Deserialize;
use serde_json::{Map, Value, json};
use std::collections::BTreeSet;
use std::time::Duration;

pub const AUTO_CHOICE: &str = "auto";
/// The caller omitted the project; an explicit empty ID means scratch.
pub const DEFAULT_PROJECT: &str = "default";

/// Where a new agent starts.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Placed {
    /// `cluster` or a machine.
    pub machine: String,
    pub project_id: String,
    /// T3's Auto picked the machine, so it may move the thread on later.
    pub auto: bool,
    /// What the launch there says besides: the model or profile T3 picked
    /// the machine for, and the workspace its project gets.
    pub launch: Map<String, Value>,
}

/// The machine T3's Auto picks for an `auto` request: the rule, weights and
/// machines are T3's own (`t3_thread_place`), as for a thread started in
/// its apps. Any T3 with the project can say, so when the one the project
/// was picked on is off, another that has a project of that name is asked.
/// With no answer the agent starts where its project is, as picked.
#[allow(clippy::too_many_arguments)]
pub async fn pick_machine(
    client: &PrismClient,
    cfg: &Config,
    t3: &T3Hub,
    catalog: &[ProjectRow],
    project_id: &str,
    request: &str,
    model: Option<&Value>,
    now: i64,
) -> Placed {
    let mut launch = Map::new();
    let ask: Vec<(String, String)> = match host_project(project_id) {
        Some((host, id)) => {
            let host = if host.is_empty() {
                &cfg.cluster_machine
            } else {
                host
            };
            let name = catalog.iter().find(|p| p.project_id == project_id);
            let same = catalog.iter().filter(|p| {
                p.project_id != project_id && name.is_some_and(|named| named.name == p.name)
            });
            std::iter::once((host.to_string(), id.to_string()))
                .chain(same.filter_map(|p| {
                    let (host, id) = host_project(&p.project_id)?;
                    Some((host.to_string(), id.to_string()))
                }))
                .collect()
        }
        None => match t3.cluster_project(project_id).await {
            Ok((id, workspace)) => {
                launch.extend(workspace.map(|w| ("workspaceStrategy".to_string(), w)));
                vec![(cfg.cluster_machine.clone(), id)]
            }
            // Starting it there says what is wrong with the project.
            Err(_) => Vec::new(),
        },
    };
    for (machine, project) in ask {
        if !t3.reaches(&machine) || client.host_state(&machine, now) == HostState::Down {
            continue;
        }
        match t3.place(&machine, &project, request, model).await {
            // It starts on the cluster's machine as ever, in its worktree.
            Ok(placed) if !placed.auto && host_project(project_id).is_none() => break,
            Ok(mut placed) => {
                placed.launch.append(&mut launch);
                return placed;
            }
            Err(err) => eprintln!(
                "prism-worker: {machine}'s T3 picked no machine: {}",
                err.for_log()
            ),
        }
    }
    project_machine(project_id)
}

/// An `auto` request where its project is, for when T3 can't pick.
pub fn project_machine(project_id: &str) -> Placed {
    Placed {
        machine: match host_project(project_id) {
            Some((host, _)) if !host.is_empty() => host.into(),
            _ => CLUSTER_TARGET.into(),
        },
        project_id: project_id.into(),
        ..Placed::default()
    }
}

#[derive(Deserialize)]
struct ChatResponse {
    #[serde(default)]
    choices: Vec<ChatChoice>,
}

#[derive(Deserialize)]
struct ChatChoice {
    #[serde(default)]
    message: ChatMessage,
}

#[derive(Default, Deserialize)]
struct ChatMessage {
    #[serde(default)]
    content: String,
}

/// Has the configured OpenAI-compatible text-generation model answer `user`
/// as `system` says. `None`: it isn't configured. An error is for the log or
/// the owner: it holds no part of the texts or the answer.
pub(crate) async fn generate(
    cfg: &Config,
    secrets: &Secrets,
    system: &str,
    user: &str,
    timeout: Duration,
) -> Option<Result<String, String>> {
    let tg = &cfg.text_generation;
    if tg.url.is_empty() || tg.model.is_empty() {
        return None;
    }
    let ask = async {
        let http = reqwest::Client::builder().timeout(timeout).build()?;
        let mut req = http
            .post(format!("{}/chat/completions", tg.url.trim_end_matches('/')))
            .json(&json!({
                "model": tg.model,
                "messages": [
                    {"role": "system", "content": system},
                    {"role": "user", "content": user},
                ],
            }));
        if let Some(key) = secrets("PRISM_TEXT_GENERATION_KEY").filter(|key| !key.is_empty()) {
            req = req.bearer_auth(key);
        }
        req.send().await?.error_for_status()?.json().await
    };
    let answer: Result<ChatResponse, reqwest::Error> = ask.await;
    Some(match answer {
        Ok(out) => Ok(out
            .choices
            .into_iter()
            .next()
            .map(|c| c.message.content)
            .unwrap_or_default()),
        Err(e) => Err(match e.status() {
            Some(status) => format!("The text model answered HTTP {}.", status.as_u16()),
            None if e.is_timeout() => "The text model did not answer in time.".into(),
            None => "The text model could not be reached.".into(),
        }),
    })
}

/// Asks the configured OpenAI-compatible text-generation model which project a
/// request is about. Returns `Ok(project_id)`, or `Ok("")` for scratch: `none`,
/// or an answer that names no project in the catalog (a task about no
/// project is answered in many ways, such as "No project fits.").
pub async fn pick_project(
    cfg: &Config,
    secrets: &Secrets,
    catalog: &[ProjectRow],
    request: &str,
) -> Result<String, String> {
    let tg = &cfg.text_generation;
    let key = secrets("PRISM_TEXT_GENERATION_KEY").filter(|key| !key.is_empty());
    let no_projects = catalog.iter().all(|p| p.project_id.is_empty());
    if tg.requires_key && (key.is_none() || no_projects || tg.url.is_empty() || tg.model.is_empty())
    {
        return Ok(DEFAULT_PROJECT.into());
    }
    if no_projects {
        return Ok(String::new());
    }
    let mut list = String::new();
    for p in catalog {
        if p.project_id.is_empty() {
            continue;
        }
        let machines: Vec<String> = serde_json::from_str(&p.machines_json).unwrap_or_default();
        list.push_str(&format!(
            "{}\t{}\t{}\n",
            p.project_id,
            p.name,
            machines.join(", ")
        ));
    }

    let system = "You route a task to the software project it is about. Reply with exactly one project ID (the first column of the list) as written, and nothing else: no name, no machines. Reply none when the task is about no project in the list.";
    let user = format!("Projects (ID, name, machines):\n{list}\nTask:\n{request}");

    let answer = match generate(cfg, secrets, system, &user, Duration::from_secs(10)).await {
        Some(Ok(answer)) => answer,
        None => {
            return Err(
                "Picking the project needs text generation on the Prism server. Choose a project."
                    .into(),
            );
        }
        Some(Err(_)) if tg.requires_key => return Ok(DEFAULT_PROJECT.into()),
        Some(Err(_)) => {
            return Err(
                "The model that picks the project did not answer. Choose a project.".into(),
            );
        }
    };
    let answer = answer.as_str();
    if answer.trim().is_empty() {
        return Err("The request did not tell which project it is about. Choose a project.".into());
    }

    let words: Vec<&str> = answer
        .split([' ', '\t', '\r', '\n', '`', '"', '\'', ',', ';'])
        .filter(|w| !w.is_empty())
        .collect();
    if let Some(first) = words.first()
        && first.trim_matches('.').eq_ignore_ascii_case("none")
    {
        return Ok(String::new());
    }
    let ids: BTreeSet<&str> = catalog
        .iter()
        .filter(|p| !p.project_id.is_empty())
        .map(|p| p.project_id.as_str())
        .collect();
    for w in &words {
        let trimmed = w.trim_end_matches('.');
        if ids.contains(trimmed) {
            return Ok(trimmed.to_string());
        }
    }
    let name = answer
        .trim()
        .trim_matches(|c: char| matches!(c, '`' | '"' | '\'' | ' ' | '.'));
    for p in catalog {
        if !p.project_id.is_empty() && p.name.eq_ignore_ascii_case(name) {
            return Ok(p.project_id.clone());
        }
    }
    Ok(String::new())
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{Router, routing::post};
    use std::sync::Arc;
    use tokio::net::TcpListener;

    /// What `pick_project` makes of the model's `answer`, for a catalog of one.
    async fn pick_with_answer(answer: &'static str) -> Result<String, String> {
        let app = Router::new().route(
            "/chat/completions",
            post(move || async move {
                axum::Json(json!({
                    "choices": [{"message": {"content": answer}}]
                }))
            }),
        );
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let addr = listener.local_addr().expect("addr");
        tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });

        let mut cfg = Config::parse("{}").expect("cfg");
        cfg.text_generation.url = format!("http://{addr}");
        cfg.text_generation.model = "test-model".into();
        let secrets: Secrets = Arc::new(|_| Some("key".into()));
        let catalog = vec![ProjectRow {
            project_id: "repo:gitea.example.org/demo/prism".into(),
            name: "prism".into(),
            icon_json: String::new(),
            machines_json: r#"["demo-mb"]"#.into(),
            repository: true,
            updated_at: 100,
        }];
        pick_project(&cfg, &secrets, &catalog, "fix prism worker").await
    }

    #[tokio::test]
    async fn picks_project_from_fake_llm() {
        assert_eq!(
            pick_with_answer("repo:gitea.example.org/demo/prism").await,
            Ok("repo:gitea.example.org/demo/prism".into())
        );
    }

    #[tokio::test]
    async fn an_answer_naming_no_project_is_scratch() {
        assert_eq!(pick_with_answer("none").await, Ok(String::new()));
        assert_eq!(
            pick_with_answer("No project fits.").await,
            Ok(String::new())
        );
        assert!(
            pick_with_answer(" ").await.is_err(),
            "no answer still fails"
        );
    }
}
