//! Pending T3 user questions scanner and answer dispatcher, ported from
//! the Go server's `questions.go`.

use crate::push::Pusher;
use crate::t3::T3Hub;
use crate::threads::SourceThreads;
use rocky_prism::{Notification, PrismClient, QuestionRow};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::BTreeSet;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PendingListResp {
    #[serde(default)]
    request_ids: Vec<String>,
}

fn extract_env_from_link(link: &str) -> String {
    // e.g. https://.../threads/<env>/<thread> or t3code://threads/<env>/<thread>
    let Some(pos) = link.find("/threads/") else {
        return String::new();
    };
    let rest = &link[pos + "/threads/".len()..];
    rest.split('/').next().unwrap_or("").to_string()
}

/// Scans every reachable T3 (direct + linked) for pending user questions,
/// records new ones in Rocky, pushes `agent.question`, and closes disappeared ones.
pub async fn scan_questions(
    client: &PrismClient,
    t3: &T3Hub,
    pusher: &Pusher,
    now: i64,
) -> Result<(), String> {
    let listing = crate::threads::list_active(t3).await;
    scan_listed_questions(client, t3, pusher, &listing, now).await
}

/// [`scan_questions`] on the active threads already listed
/// (`crate::threads::list_active`), which the finished-thread tracker reads too.
pub async fn scan_listed_questions(
    client: &PrismClient,
    t3: &T3Hub,
    pusher: &Pusher,
    listing: &[SourceThreads],
    now: i64,
) -> Result<(), String> {
    let mut seen_questions = BTreeSet::new();
    let mut covered_sources = BTreeSet::new();
    // Threads listed whose questions could not be read: theirs stay open.
    let mut unread_threads = BTreeSet::new();

    for src in listing {
        let Some(threads) = &src.threads else {
            continue;
        };
        let (src_client, via, host) = (&src.client, &src.via, &src.host);
        covered_sources.insert(format!("{src_client}\x00{via}"));

        for t in threads {
            // Only a running or waiting thread can ask (an empty status: an
            // older T3 that listed only those).
            if t.thread_id.is_empty() || !matches!(t.status.as_str(), "waiting" | "running" | "") {
                continue;
            }
            let env_id = {
                let e = extract_env_from_link(&t.link);
                if e.is_empty() { via.clone() } else { e }
            };
            let list_val = match t3
                .call(
                    src_client,
                    via,
                    "t3_pending_request",
                    json!({"action": "list", "threadId": t.thread_id}),
                )
                .await
            {
                Ok(v) => v,
                Err(_) => {
                    unread_threads.insert(t.thread_id.clone());
                    continue;
                }
            };
            let list: PendingListResp =
                serde_json::from_value(list_val).unwrap_or(PendingListResp {
                    request_ids: Vec::new(),
                });
            for req_id in list.request_ids {
                seen_questions.insert(req_id.clone());
                if client.has_open_question(&req_id).await.unwrap_or(false) {
                    continue;
                }
                let raw = match t3
                    .call(
                        src_client,
                        via,
                        "t3_pending_request",
                        json!({"action": "read", "threadId": t.thread_id, "requestId": req_id}),
                    )
                    .await
                {
                    Ok(v) => v,
                    Err(_) => continue,
                };
                let payload = serde_json::to_string(&raw).unwrap_or_default();
                let opened = client
                    .upsert_open_question(&QuestionRow {
                        question_id: req_id.clone(),
                        thread_id: t.thread_id.clone(),
                        environment_id: env_id.clone(),
                        host: host.clone(),
                        client: src_client.clone(),
                        via: via.clone(),
                        title: t.title.clone(),
                        payload,
                        state: "open".into(),
                        created_at: now,
                        updated_at: now,
                    })
                    .await
                    .map_err(|e| e.to_string())?;
                if opened {
                    let body = summarize_questions(&raw);
                    let n = Notification {
                        kind: "agent.question".into(),
                        key: format!("agent.question:{req_id}"),
                        time: now,
                        title: format!("Agent asks: {}", t.title),
                        body,
                        question_id: req_id,
                        agent_id: t.thread_id.clone(),
                        host: host.clone(),
                        environment_id: env_id.clone(),
                        thread_id: t.thread_id.clone(),
                        ..Notification::default()
                    };
                    let _ = pusher.deliver(client, &[n], now).await;
                }
            }
        }
    }

    // Close questions from covered sources that are no longer pending.
    let open = client
        .list_open_questions()
        .await
        .map_err(|e| e.to_string())?;
    for q in open {
        let (source, via) = t3.thread_route(&q.host, &q.client, &q.via);
        let src_key = format!("{source}\x00{via}");
        if covered_sources.contains(&src_key)
            && !seen_questions.contains(&q.question_id)
            && !unread_threads.contains(&q.thread_id)
        {
            client
                .close_question(&q.question_id, "closed", now)
                .await
                .map_err(|e| e.to_string())?;
            let n = Notification {
                kind: "question.closed".into(),
                key: format!("question.closed:{}", q.question_id),
                time: now,
                title: "Question closed".into(),
                question_id: q.question_id,
                host: q.host,
                environment_id: q.environment_id,
                thread_id: q.thread_id,
                ..Notification::default()
            };
            let _ = pusher.deliver(client, &[n], now).await;
        }
    }
    Ok(())
}

fn summarize_questions(raw: &Value) -> String {
    raw.get("questions")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(|q| q.get("question").and_then(Value::as_str))
                .collect::<Vec<_>>()
                .join("\n")
        })
        .unwrap_or_default()
}

/// Claims and dispatches pending `question_answers` rows.
pub async fn run_question_answers(
    client: &PrismClient,
    t3: &T3Hub,
    pusher: &Pusher,
    worker: &str,
    now: i64,
    claim_timeout: i64,
) -> Result<(), String> {
    let items = client
        .claimable_question_answers(now - claim_timeout)
        .await
        .map_err(|e| e.to_string())?;
    // A leader that hasn't probed every host yet leaves unclaimed requests
    // alone ([`rocky_prism::PrismClient::hosts_unjudged`]).
    let unjudged = client.hosts_unjudged().await.map_err(|e| e.to_string())?;
    for item in items {
        if unjudged && item.claimed_by.is_none() {
            continue;
        }
        if item.claimed_by.is_none()
            && let Some(host) = client
                .question_answer_host(&item.question_id, now)
                .await
                .map_err(|e| e.to_string())?
        {
            client
                .handoff_unclaimed(
                    rocky_prism::RequestTable::QuestionAnswers,
                    &item.request_id,
                    &host.machine,
                )
                .await
                .map_err(|e| e.to_string())?;
            continue;
        }

        if !client
            .claim_question_answer(&item.request_id, worker, now, now - claim_timeout)
            .await
            .map_err(|e| e.to_string())?
        {
            continue;
        }
        let err_msg = match process_question_answer(client, t3, pusher, &item, now).await {
            Ok(()) => String::new(),
            Err(e) => e,
        };
        client
            .finish_question_answer(&item.request_id, worker, now, &err_msg)
            .await
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}

/// T3's words for a request that is no longer pending (Go's `goneMessages`).
const GONE_MESSAGES: [&str; 3] = ["was not found", "already answered", "no longer pending"];

pub(crate) async fn close_question_with_push(
    client: &PrismClient,
    pusher: &Pusher,
    q: &QuestionRow,
    state: &str,
    now: i64,
) -> Result<(), String> {
    client
        .close_question(&q.question_id, state, now)
        .await
        .map_err(|e| e.to_string())?;
    let n = Notification {
        kind: "question.closed".into(),
        key: format!("question.closed:{}", q.question_id),
        time: now,
        title: "Question closed".into(),
        question_id: q.question_id.clone(),
        host: q.host.clone(),
        environment_id: q.environment_id.clone(),
        thread_id: q.thread_id.clone(),
        ..Notification::default()
    };
    let _ = pusher.deliver(client, &[n], now).await;
    Ok(())
}

/// Answers a pending question in T3, on the T3 the scanner found it on, as
/// Go's `AnswerQuestion` does: the app's answers become what T3 takes, a
/// question T3 no longer lists closes, and an unreachable T3 leaves it open.
/// The leader runs it, and a device does when the workers are unreachable.
pub async fn process_question_answer(
    client: &PrismClient,
    t3: &T3Hub,
    pusher: &Pusher,
    req: &rocky_prism::QuestionAnswerRow,
    now: i64,
) -> Result<(), String> {
    let Some(q) = client
        .get_open_question(&req.question_id)
        .await
        .map_err(|e| e.to_string())?
    else {
        return Err("Not found.".into());
    };
    // Prism's own question: whether to launch a request again whose launch
    // never reported back (`rocky_prism::launches`). No T3 asked it.
    if let Some(answer) = rocky_prism::relaunch_answer(&q.question_id, &req.answers_json) {
        return client
            .answer_relaunch(&q.question_id, answer?, now)
            .await
            .map_err(|e| e.to_string());
    }
    let input: serde_json::Map<String, Value> =
        serde_json::from_str(&req.answers_json).map_err(|_| BAD_ANSWERS.to_string())?;
    let place = if !q.host.is_empty() {
        q.host.clone()
    } else if !q.client.is_empty() {
        q.client.clone()
    } else {
        "the cluster machine".into()
    };
    let payload = serde_json::from_str(&q.payload).unwrap_or_default();
    let (source, via) = t3.thread_route(&q.host, &q.client, &q.via);
    let answered = answer_in_t3(
        t3,
        source,
        via,
        &q.thread_id,
        &q.question_id,
        payload,
        &input,
    );
    match answered.await {
        Ok(()) => close_question_with_push(client, pusher, &q, "answered", now).await,
        Err(NotAnswered::Gone) => {
            close_question_with_push(client, pusher, &q, "closed", now).await?;
            Err("Not found.".into())
        }
        Err(NotAnswered::Invalid(message)) => Err(message),
        Err(NotAnswered::T3(err)) => Err(no_answer(&place, &err)),
    }
}

pub(crate) const BAD_ANSWERS: &str = "Answers are strings or lists of strings.";

/// Why a question's answer didn't get to T3.
#[derive(Debug)]
pub(crate) enum NotAnswered {
    /// The answers don't fit the question.
    Invalid(String),
    /// It is no longer pending in T3.
    Gone,
    T3(crate::t3::T3Error),
}

/// What the owner reads when `place`'s T3 took no answer.
pub(crate) fn no_answer(place: &str, err: &crate::t3::T3Error) -> String {
    match err {
        crate::t3::T3Error::User {
            message,
            unavailable: true,
        } => message.clone(),
        _ => format!("T3 on {place} does not answer. Try again, or answer in T3."),
    }
}

/// Answers `question_id` of a thread on the T3 `source` (through link
/// `via`): the app's `input` becomes what T3 takes for the question
/// (`payload`, as T3 reads it; null: read now), once T3 still lists it.
pub(crate) async fn answer_in_t3(
    t3: &T3Hub,
    source: &str,
    via: &str,
    thread_id: &str,
    question_id: &str,
    payload: Value,
    input: &serde_json::Map<String, Value>,
) -> Result<(), NotAnswered> {
    let ask = |mut args: Value| {
        args["threadId"] = thread_id.into();
        t3.call(source, via, "t3_pending_request", args)
    };
    let gone = |err: crate::t3::T3Error| match &err {
        crate::t3::T3Error::Tool { code, message }
            if code == crate::t3::THREAD_NOT_FOUND
                || GONE_MESSAGES.iter().any(|m| message.contains(m)) =>
        {
            NotAnswered::Gone
        }
        _ => NotAnswered::T3(err),
    };
    // Answers that don't fit are refused before T3 is asked anything.
    let mut answers = None;
    if !payload.is_null() {
        let known: PendingRequest = serde_json::from_value(payload).unwrap_or_default();
        answers = Some(t3_answers(&known.questions, input).map_err(NotAnswered::Invalid)?);
    }
    let listed = ask(json!({"action": "list"}))
        .await
        .map_err(NotAnswered::T3)?;
    let listed: PendingListResp = serde_json::from_value(listed).unwrap_or(PendingListResp {
        request_ids: Vec::new(),
    });
    if !listed.request_ids.iter().any(|id| id == question_id) {
        return Err(NotAnswered::Gone);
    }
    let answers = match answers {
        Some(answers) => answers,
        None => {
            let read = ask(json!({"action": "read", "requestId": question_id}))
                .await
                .map_err(gone)?;
            let read: PendingRequest = serde_json::from_value(read).unwrap_or_default();
            t3_answers(&read.questions, input).map_err(NotAnswered::Invalid)?
        }
    };
    ask(json!({"action": "respond", "requestId": question_id, "answers": answers}))
        .await
        .map_err(gone)?;
    Ok(())
}

#[derive(Default, Deserialize)]
struct PendingRequest {
    #[serde(default)]
    questions: Vec<PendingQuestion>,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PendingQuestion {
    #[serde(default)]
    id: String,
    #[serde(default)]
    header: String,
    #[serde(default)]
    multi_select: bool,
    #[serde(default)]
    options: Vec<PendingOption>,
    allow_custom_answer: Option<bool>,
    required: Option<bool>,
}

#[derive(Default, Deserialize)]
struct PendingOption {
    #[serde(default)]
    label: String,
    #[serde(default)]
    value: String,
}

/// Turns the app's answers into what T3 takes (Go's `t3Answers`): per
/// question ID a string (an option's value, which is its label unless the
/// option has its own value, or free text) or, for a multi-select question,
/// a list of option values.
fn t3_answers(
    questions: &[PendingQuestion],
    input: &serde_json::Map<String, Value>,
) -> Result<serde_json::Map<String, Value>, String> {
    let mut out = serde_json::Map::new();
    for q in questions {
        let name = if q.header.is_empty() {
            &q.id
        } else {
            &q.header
        };
        let option_value = |label: &str| -> Option<String> {
            q.options
                .iter()
                .find(|o| !o.value.is_empty() && o.value == label)
                .or_else(|| q.options.iter().find(|o| o.label.trim() == label.trim()))
                .map(|o| {
                    if o.value.is_empty() {
                        o.label.clone()
                    } else {
                        o.value.clone()
                    }
                })
        };
        let text = |s: &str| -> Result<String, String> {
            if let Some(v) = option_value(s) {
                return Ok(v);
            }
            let s = s.trim();
            if s.is_empty() {
                if q.required == Some(false) {
                    return Ok(String::new());
                }
                return Err(format!("Answer {name:?}."));
            }
            if q.allow_custom_answer == Some(false) {
                return Err(format!("{name:?} takes one of its options only."));
            }
            Ok(s.to_string())
        };
        let raw = input.get(&q.id).cloned().unwrap_or(Value::Null);
        let answer = match raw {
            Value::Null => Value::String(text("")?),
            Value::String(v) => Value::String(text(&v)?),
            Value::Array(items) => {
                let labels: Vec<String> = items
                    .into_iter()
                    .map(|i| match i {
                        Value::String(s) => Ok(s),
                        _ => Err("Answers are strings or lists of strings.".to_string()),
                    })
                    .collect::<Result<_, _>>()?;
                if !q.multi_select {
                    if labels.len() != 1 {
                        return Err(format!("{name:?} takes one answer."));
                    }
                    Value::String(text(&labels[0])?)
                } else {
                    let mut values: Vec<String> = Vec::new();
                    for label in &labels {
                        let Some(value) = option_value(label) else {
                            return Err(format!(
                                "{label:?} is not an option of {name:?}. Send free text as a string."
                            ));
                        };
                        if !values.contains(&value) {
                            values.push(value);
                        }
                    }
                    if values.is_empty() {
                        Value::String(text("")?)
                    } else {
                        json!(values)
                    }
                }
            }
            _ => return Err("Answers are strings or lists of strings.".into()),
        };
        out.insert(q.id.clone(), answer);
    }
    if let Some(unknown) = input
        .keys()
        .find(|k| !questions.iter().any(|q| &q.id == *k))
    {
        return Err(format!("The question has no part {unknown:?}."));
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::Config;
    use crate::testutil::{FakeT3, serve};
    use std::sync::Arc;

    const NOW: i64 = 1_800_000_000;

    fn payload() -> Value {
        json!({"requestId": "q-1", "questions": [
            {"id": "color", "header": "Color", "question": "Which color?",
             "options": [{"label": "Red"}, {"label": "Blue", "value": "blue-v"}],
             "allowCustomAnswer": false},
            {"id": "parts", "header": "Parts", "question": "Which parts?", "multiSelect": true,
             "options": [{"label": "A"}, {"label": "B"}]},
            {"id": "note", "header": "Note", "question": "Anything else?"}
        ]})
    }

    struct Rig {
        client: PrismClient,
        t3: FakeT3,
        hub: T3Hub,
        pusher: Pusher,
        _dir: tempfile::TempDir,
    }

    async fn rig() -> Rig {
        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        let t3 = FakeT3::default();
        t3.pending
            .lock()
            .unwrap()
            .insert("l1".into(), vec![("q-1".into(), payload())]);
        let url = serve(t3.router()).await;
        let cfg = Arc::new(
            Config::parse(
                &json!({"cluster_machine": "demo-server",
                        "machines": {"demo-server": {"t3_url": url}}})
                .to_string(),
            )
            .unwrap(),
        );
        let secrets: crate::t3::Secrets =
            Arc::new(|name: &str| (name == "T3_ACCESS_TOKEN").then(|| "t3-token".to_string()));
        let hub = T3Hub::new(cfg, Arc::clone(&secrets));
        let pusher = Pusher::new("http://127.0.0.1:9", "t", Arc::new(|_: &str| None));
        scan_questions(&client, &hub, &pusher, NOW).await.unwrap();
        Rig {
            client,
            t3,
            hub,
            pusher,
            _dir: dir,
        }
    }

    fn answer(answers: Value) -> rocky_prism::QuestionAnswerRow {
        rocky_prism::QuestionAnswerRow {
            request_id: "r".into(),
            question_id: "q-1".into(),
            answers_json: answers.to_string(),
            requested_by: "demo-pixel".into(),
            requested_at: NOW,
            claimed_by: None,
            claimed_at: None,
            done_at: None,
            error: String::new(),
        }
    }

    #[tokio::test]
    async fn answers_are_mapped_to_option_values_and_invalid_ones_never_reach_t3() {
        let r = rig().await;
        assert!(r.client.get_open_question("q-1").await.unwrap().is_some());
        for bad in [
            json!({"color": "Red", "parts": ["A", "C"], "note": "x"}),
            json!({"color": "Green", "parts": ["A"], "note": "x"}),
            json!({"color": "Red", "parts": ["A"]}),
            json!({"color": "Red", "parts": ["A"], "note": "x", "extra": "y"}),
            json!({"color": 3, "parts": ["A"], "note": "x"}),
        ] {
            let err =
                process_question_answer(&r.client, &r.hub, &r.pusher, &answer(bad.clone()), NOW)
                    .await
                    .expect_err(&bad.to_string());
            assert!(!err.contains("does not answer"), "{bad}: {err}");
        }
        assert!(r.t3.responds.lock().unwrap().is_empty());

        process_question_answer(
            &r.client,
            &r.hub,
            &r.pusher,
            &answer(json!({"color": "Blue", "parts": ["B", "A", "B"], "note": "  free words  "})),
            NOW,
        )
        .await
        .expect("answer");
        let responds = r.t3.responds.lock().unwrap().clone();
        assert_eq!(responds.len(), 1);
        assert_eq!(
            responds[0]["answers"],
            json!({"color": "blue-v", "parts": ["B", "A"], "note": "free words"})
        );
        assert!(r.client.get_open_question("q-1").await.unwrap().is_none());
    }

    #[tokio::test]
    async fn a_question_t3_answered_meanwhile_closes() {
        let r = rig().await;
        *r.t3.respond_error.lock().unwrap() =
            Some("The user-input request was already answered.".into());
        let ok = json!({"color": "Red", "parts": ["A"], "note": "ok"});
        let err = process_question_answer(&r.client, &r.hub, &r.pusher, &answer(ok), NOW)
            .await
            .unwrap_err();
        assert_eq!(err, "Not found.");
        assert!(r.client.get_open_question("q-1").await.unwrap().is_none());
    }

    #[tokio::test]
    async fn a_question_whose_thread_could_not_be_read_stays_open() {
        let r = rig().await;
        r.t3.broken_threads.lock().unwrap().push("l1".into());
        scan_questions(&r.client, &r.hub, &r.pusher, NOW + 30)
            .await
            .unwrap();
        assert!(r.client.get_open_question("q-1").await.unwrap().is_some());
        // Readable again and no longer pending: now it closes.
        r.t3.broken_threads.lock().unwrap().clear();
        r.t3.pending.lock().unwrap().get_mut("l1").unwrap().clear();
        scan_questions(&r.client, &r.hub, &r.pusher, NOW + 60)
            .await
            .unwrap();
        assert!(r.client.get_open_question("q-1").await.unwrap().is_none());
    }
}
