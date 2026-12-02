//! The leader watches GitHub Actions workflows whose failures block nothing,
//! such as the Android tests that run after the APK is released, and keeps
//! one `CiWorkflowFailed` alert per workflow open from a failed run on `main`
//! until a later run succeeds.

use crate::leader::LeaderWork;
use reqwest::{Client, Url};
use rocky_prism::PrismClient;
use serde::Deserialize;
use std::time::Duration;

const POLL: Duration = Duration::from_secs(5 * 60);
const BRANCH: &str = "main";
/// Runs to look back through for one that passed or failed: a cancelled or
/// skipped run says nothing about the code.
const LOOKBACK: &str = "10";

/// A workflow to watch: `owner/repo/workflow-file`, as `PRISM_CI_WATCH` lists
/// them (comma-separated).
#[derive(Clone, Debug, PartialEq)]
struct Watched {
    repo: String,
    workflow: String,
}

fn parse_watched(list: &str) -> Result<Vec<Watched>, String> {
    let mut watched: Vec<_> = list
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|entry| {
            let mut parts = entry.splitn(3, '/');
            match (parts.next(), parts.next(), parts.next()) {
                (Some(owner), Some(name), Some(workflow))
                    if [owner, name, workflow].iter().all(|p| safe_part(p)) =>
                {
                    Ok(Watched {
                        repo: format!("{owner}/{name}"),
                        workflow: workflow.into(),
                    })
                }
                _ => Err(format!(
                    "PRISM_CI_WATCH entries are owner/repo/workflow-file, not {entry:?}"
                )),
            }
        })
        .collect::<Result<_, _>>()?;
    watched.dedup();
    Ok(watched)
}

fn safe_part(part: &str) -> bool {
    !part.is_empty()
        && part != "."
        && part != ".."
        && part
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
}

pub(crate) async fn lead(work: &LeaderWork) {
    let list = if work.cfg.ci_watch.is_empty() {
        std::env::var("PRISM_CI_WATCH").unwrap_or_default()
    } else {
        work.cfg.ci_watch.join(",")
    };
    let watched = match parse_watched(&list) {
        Ok(watched) if !watched.is_empty() => watched,
        Ok(_) => return,
        Err(err) => {
            eprintln!("prism-worker: {err}");
            return;
        }
    };
    let http = Client::builder()
        .timeout(Duration::from_secs(20))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .expect("CI watch HTTP client");
    let api = Url::parse("https://api.github.com/").expect("GitHub API URL");
    let mut ticker = tokio::time::interval(POLL);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        ticker.tick().await;
        // The watched repositories are public; the token (read again on each
        // pass) only lifts the anonymous rate limit.
        let token = (work.secrets)("PRISM_FORK_KIT_TOKEN");
        if work.host && token.is_none() {
            continue;
        }
        let github = GitHub {
            http: &http,
            api: &api,
            token: token.as_deref(),
        };
        for watched in &watched {
            if let Err(err) = check(&work.client, &github, watched, (work.now)()).await {
                eprintln!(
                    "prism-worker: CI watch of {}/{} failed: {err}",
                    watched.repo, watched.workflow
                );
            }
        }
    }
}

#[derive(Deserialize)]
struct Runs {
    workflow_runs: Vec<Run>,
}

#[derive(Deserialize)]
struct Run {
    id: u64,
    #[serde(default)]
    name: String,
    run_number: u64,
    head_sha: String,
    conclusion: Option<String>,
    html_url: String,
}

#[derive(Deserialize)]
struct Jobs {
    jobs: Vec<Job>,
}

#[derive(Deserialize)]
struct Job {
    name: String,
    conclusion: Option<String>,
    #[serde(default)]
    steps: Vec<Step>,
}

#[derive(Deserialize)]
struct Step {
    name: String,
    conclusion: Option<String>,
}

fn failed(conclusion: Option<&str>) -> bool {
    matches!(
        conclusion,
        Some("failure" | "timed_out" | "startup_failure")
    )
}

async fn check(
    client: &PrismClient,
    github: &GitHub<'_>,
    watched: &Watched,
    now: i64,
) -> Result<(), String> {
    let runs: Runs = github
        .get(
            &format!(
                "repos/{}/actions/workflows/{}/runs",
                watched.repo, watched.workflow
            ),
            &[
                ("branch", BRANCH),
                ("status", "completed"),
                ("exclude_pull_requests", "true"),
                ("per_page", LOOKBACK),
            ],
        )
        .await?;
    // GitHub lists the newest run first.
    let Some(run) = runs.workflow_runs.into_iter().find(|run| {
        run.conclusion.as_deref() == Some("success") || failed(run.conclusion.as_deref())
    }) else {
        return Ok(());
    };
    if run.conclusion.as_deref() == Some("success") {
        return client
            .record_ci_result(&watched.repo, &watched.workflow, None, now)
            .await
            .map_err(|err| err.to_string());
    }
    let jobs: Jobs = github
        .get(
            &format!("repos/{}/actions/runs/{}/jobs", watched.repo, run.id),
            &[("filter", "latest"), ("per_page", "100")],
        )
        .await?;
    let failures: Vec<String> = jobs
        .jobs
        .iter()
        .filter(|job| failed(job.conclusion.as_deref()))
        .map(|job| {
            let steps: Vec<&str> = job
                .steps
                .iter()
                .filter(|step| failed(step.conclusion.as_deref()))
                .map(|step| step.name.as_str())
                .collect();
            if steps.is_empty() {
                job.name.clone()
            } else {
                format!("{} ({})", job.name, steps.join(", "))
            }
        })
        .collect();
    let name = if run.name.is_empty() {
        watched.workflow.as_str()
    } else {
        run.name.as_str()
    };
    let commit = run.head_sha.get(..7).unwrap_or(&run.head_sha);
    let failed_at = if failures.is_empty() {
        String::new()
    } else {
        format!(" in {}", failures.join("; "))
    };
    let description = format!(
        "{name} run #{} for {commit} ended {}{failed_at}. GitHub Actions run: {}",
        run.run_number,
        run.conclusion.as_deref().unwrap_or("failure"),
        run.html_url,
    );
    client
        .record_ci_result(&watched.repo, &watched.workflow, Some(&description), now)
        .await
        .map_err(|err| err.to_string())
}

struct GitHub<'a> {
    http: &'a Client,
    api: &'a Url,
    token: Option<&'a str>,
}

impl GitHub<'_> {
    async fn get<T: serde::de::DeserializeOwned>(
        &self,
        path: &str,
        query: &[(&str, &str)],
    ) -> Result<T, String> {
        let url = self.api.join(path).map_err(|err| err.to_string())?;
        let mut request = self
            .http
            .get(url)
            .query(query)
            .header("User-Agent", "prism-worker")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2026-03-10");
        if let Some(token) = self.token {
            request = request.bearer_auth(token);
        }
        request
            .send()
            .await
            .and_then(reqwest::Response::error_for_status)
            .map_err(|err| err.to_string())?
            .json()
            .await
            .map_err(|err| err.to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testutil::serve;
    use axum::{
        Json, Router,
        extract::{Request, State},
        response::{IntoResponse, Response},
    };
    use serde_json::json;
    use std::sync::{Arc, Mutex};

    #[test]
    fn parses_the_watch_list() {
        assert_eq!(
            parse_watched(" BierDav/prism/android.yaml, ,BierDav/prism/android.yaml").unwrap(),
            vec![Watched {
                repo: "BierDav/prism".into(),
                workflow: "android.yaml".into(),
            }]
        );
        assert!(parse_watched("").unwrap().is_empty());
        for bad in [
            "BierDav/prism",
            "BierDav/../android.yaml",
            "a/b/c/d",
            "a/b/c?x",
        ] {
            assert!(parse_watched(bad).is_err(), "{bad}");
        }
    }

    /// The runs GitHub lists, newest first: (id, conclusion).
    #[derive(Default)]
    struct Fixture {
        runs: Vec<(u64, &'static str)>,
    }

    async fn mock(State(fixture): State<Arc<Mutex<Fixture>>>, request: Request) -> Response {
        let path = request.uri().path().to_owned();
        let query = request.uri().query().unwrap_or_default().to_owned();
        let fixture = fixture.lock().unwrap();
        if path == "/repos/BierDav/prism/actions/workflows/android.yaml/runs" {
            assert!(query.contains("branch=main"), "{query}");
            assert!(query.contains("status=completed"), "{query}");
            let runs: Vec<_> = fixture
                .runs
                .iter()
                .map(|(id, conclusion)| {
                    json!({
                        "id": id,
                        "name": "Android APK",
                        "run_number": id + 100,
                        "head_sha": "0123456789abcdef",
                        "conclusion": conclusion,
                        "html_url": format!("https://github.com/BierDav/prism/actions/runs/{id}"),
                    })
                })
                .collect();
            return Json(json!({ "workflow_runs": runs })).into_response();
        }
        if let Some(id) = path
            .strip_prefix("/repos/BierDav/prism/actions/runs/")
            .and_then(|rest| rest.strip_suffix("/jobs"))
        {
            assert!(query.contains("filter=latest"), "{query}");
            let conclusion = fixture
                .runs
                .iter()
                .find(|(run, _)| run.to_string() == id)
                .map(|(_, conclusion)| *conclusion)
                .unwrap();
            return Json(json!({"jobs": [{
                "name": "build",
                "conclusion": conclusion,
                "steps": [
                    {"name": "Publish to android-latest release", "conclusion": "success"},
                    {"name": "Test", "conclusion": conclusion},
                ],
            }]}))
            .into_response();
        }
        panic!("unexpected GitHub API call: {path}");
    }

    #[tokio::test]
    async fn opens_one_alert_on_a_failed_run_and_ends_it_on_success() {
        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        let fixture = Arc::new(Mutex::new(Fixture::default()));
        let url = serve(
            Router::new()
                .fallback(mock)
                .with_state(Arc::clone(&fixture)),
        )
        .await;
        let http = Client::new();
        let api = Url::parse(&url).unwrap();
        let github = GitHub {
            http: &http,
            api: &api,
            token: None,
        };
        let watched = &parse_watched("BierDav/prism/android.yaml").unwrap()[0];
        let now = 1_795_255_300;

        // Nothing decisive yet: no alert.
        fixture.lock().unwrap().runs = vec![(1, "cancelled")];
        check(&client, &github, watched, now).await.unwrap();
        assert!(client.alert_rows().await.unwrap().is_empty());

        // A cancelled run after a failure still reports the failure.
        fixture.lock().unwrap().runs = vec![(3, "cancelled"), (2, "failure")];
        check(&client, &github, watched, now + 1).await.unwrap();
        let alerts = client.alert_rows().await.unwrap();
        assert_eq!(alerts.len(), 1);
        assert!(alerts[0].is_open());
        let alert = alerts[0].alert();
        assert_eq!(alert.name(), rocky_prism::CI_ALERT_NAME);
        let description = alert.annotation("description");
        assert!(description.contains("/actions/runs/2"), "{description}");
        assert!(description.contains("build (Test)"), "{description}");
        assert!(description.contains("0123456"), "{description}");

        // The same failure again changes nothing; Alertmanager's
        // reconciliation never ends the worker's own episode.
        check(&client, &github, watched, now + 2).await.unwrap();
        for time in [now + 10, now + 20] {
            client
                .reconcile_alerts(&Default::default(), true, 1, time)
                .await
                .unwrap();
        }
        assert_eq!(client.alert_rows().await.unwrap().len(), 1);
        assert!(client.alert_rows().await.unwrap()[0].is_open());

        // Another failure updates the same episode.
        fixture.lock().unwrap().runs = vec![(4, "failure"), (2, "failure")];
        check(&client, &github, watched, now + 30).await.unwrap();
        let updated = client.alert_rows().await.unwrap();
        assert_eq!(updated.len(), 1);
        assert_eq!(updated[0].key, alerts[0].key);
        assert!(
            updated[0]
                .alert()
                .annotation("description")
                .contains("/actions/runs/4")
        );

        fixture.lock().unwrap().runs = vec![(5, "success"), (4, "failure")];
        check(&client, &github, watched, now + 40).await.unwrap();
        let resolved = client.alert_rows().await.unwrap();
        assert_eq!(resolved.len(), 1);
        assert!(!resolved[0].is_open());
    }
}
