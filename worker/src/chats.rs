//! The owner's chats with the phone's assistant (docs/chats.md). The phone
//! has them, and this keeps a copy of each in ClickHouse's `chats` database
//! that a newly installed phone gets back.
//!
//! What keeps them private, and a change here must not weaken it:
//!
//! - **Off until named.** Only a device in `chats.devices` stores, reads and
//!   deletes chats, with its upload token.
//! - **A ClickHouse user of its own**, which sees `chats.chats` only. Its
//!   password is the hosts' (PRISM_CHATS_PASSWORD), never the phone's.
//! - **Nothing of a chat in a log.** A failure logs a status and ClickHouse's
//!   exception code, never a body or an error text.

use crate::admin::error;
use crate::authorize::DeviceIdentity;
use crate::clickhouse::{self, exception_code, failure};
use crate::http::AppState;
use axum::{
    Extension, Json,
    body::Bytes,
    extract::{Path, Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use rocky_prism::is_valid_conversation_id;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

pub(crate) const PASSWORD_SECRET: &str = "PRISM_CHATS_PASSWORD";
/// The app cuts long texts: the largest chat so far is under 100 KiB.
pub(crate) const MAX_BODY: usize = 16 << 20;
const INSERT: &str = "INSERT INTO chats.chats FORMAT JSONEachRow";
/// FINAL: the latest version of each chat, and none that was deleted.
const LIST: &str = "SELECT chat_id AS id, version FROM chats.chats FINAL ORDER BY version DESC \
     FORMAT JSONEachRow SETTINGS output_format_json_quote_64bit_integers = 0";
const READ: &str = "SELECT chat_id AS id, version, title, toUnixTimestamp(created_at) AS createdAt, \
     toUnixTimestamp(updated_at) AS updatedAt, entry_id, entry, history \
     FROM chats.chats FINAL WHERE chat_id = {id:String} \
     FORMAT JSONEachRow SETTINGS output_format_json_quote_64bit_integers = 0";

/// A chat as the phone keeps it (android/.../assistant/ConversationStore.kt).
#[derive(Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct Chat {
    id: String,
    version: u64,
    #[serde(default)]
    title: String,
    created_at: u32,
    updated_at: u32,
    entries: Vec<Entry>,
    history: Vec<String>,
}

#[derive(Debug, Deserialize, Serialize)]
struct Entry {
    id: String,
    body: String,
}

/// `chats.chats`' row (deploy/clickhouse/chats.sql). What it leaves out is
/// ClickHouse's default: a deletion is only an ID, a version and a device.
#[derive(Default, Serialize)]
struct Row<'a> {
    chat_id: &'a str,
    version: u64,
    is_deleted: u8,
    device: &'a str,
    title: &'a str,
    created_at: u32,
    updated_at: u32,
    entry_id: Vec<&'a str>,
    entry: Vec<&'a str>,
    history: &'a [String],
}

/// What [`READ`] answers.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Stored {
    id: String,
    version: u64,
    title: String,
    created_at: u32,
    updated_at: u32,
    #[serde(rename = "entry_id")]
    entry_id: Vec<String>,
    entry: Vec<String>,
    history: Vec<String>,
}

#[derive(Deserialize)]
pub(crate) struct Deletion {
    version: u64,
}

fn invalid(message: impl Into<String>) -> Response {
    error(StatusCode::BAD_REQUEST, message, "invalid_chat")
}

/// Runs `query` with `body`, as the chats user; its answer's text. `chat` is
/// the one it is about.
#[allow(clippy::result_large_err)]
async fn run(
    state: &AppState,
    what: &str,
    chat: Option<&str>,
    query: &[(&str, &str)],
    body: Vec<u8>,
) -> Result<String, Response> {
    let cfg = &state.cfg.chats;
    let password = (state.secrets)(PASSWORD_SECRET)
        .filter(|_| cfg.on())
        .ok_or_else(|| {
            error(
                StatusCode::SERVICE_UNAVAILABLE,
                "Chats are not configured on this host.",
                "unavailable",
            )
        })?;
    let sent = clickhouse::request(&cfg.clickhouse_url, &cfg.user, &password)
        .query(query)
        .body(body)
        .send()
        .await;
    let why = match sent {
        Ok(resp) if resp.status().is_success() => match resp.text().await {
            Ok(text) => return Ok(text),
            Err(err) => failure(&err).to_string(),
        },
        Ok(resp) => format!(
            "HTTP {}, ClickHouse code {}",
            resp.status().as_u16(),
            exception_code(&resp)
        ),
        Err(err) => failure(&err).to_string(),
    };
    crate::log::line(chat, format!("prism-worker: {what} a chat failed: {why}"));
    Err(error(
        StatusCode::BAD_GATEWAY,
        "ClickHouse didn't take the request.",
        "upstream",
    ))
}

async fn insert(state: &AppState, what: &str, row: &Row<'_>) -> Response {
    let body = serde_json::to_vec(row).expect("a chat's row is JSON");
    match run(state, what, Some(row.chat_id), &[("query", INSERT)], body).await {
        Ok(_) => Json(json!({ "ok": true })).into_response(),
        Err(refused) => refused,
    }
}

/// `PUT /v1/chats/{id}`: the chat as it is now, whole. The one with the
/// highest `version` counts, so the same request again changes nothing.
pub(crate) async fn put_chat(
    State(state): State<AppState>,
    Extension(DeviceIdentity(device)): Extension<DeviceIdentity>,
    Path(id): Path<String>,
    body: Bytes,
) -> Response {
    // serde_json's error can quote the input, so only where it is goes back.
    let chat: Chat = match serde_json::from_slice(&body) {
        Ok(chat) => chat,
        Err(err) => {
            return invalid(format!(
                "Not a chat (line {}, column {}).",
                err.line(),
                err.column()
            ));
        }
    };
    if chat.id != id || !is_valid_conversation_id(&id) || chat.version == 0 {
        return invalid("A chat needs a valid ID, the one in the address, and a version.");
    }
    let row = Row {
        chat_id: &id,
        version: chat.version,
        device: &device,
        title: &chat.title,
        created_at: chat.created_at,
        updated_at: chat.updated_at,
        entry_id: chat.entries.iter().map(|e| e.id.as_str()).collect(),
        entry: chat.entries.iter().map(|e| e.body.as_str()).collect(),
        history: &chat.history,
        ..Row::default()
    };
    insert(&state, "storing", &row).await
}

/// `DELETE /v1/chats/{id}?version=N`: only that there was a chat stays.
pub(crate) async fn delete_chat(
    State(state): State<AppState>,
    Extension(DeviceIdentity(device)): Extension<DeviceIdentity>,
    Path(id): Path<String>,
    Query(Deletion { version }): Query<Deletion>,
) -> Response {
    if !is_valid_conversation_id(&id) || version == 0 {
        return invalid("A deletion needs a valid ID and a version.");
    }
    let row = Row {
        chat_id: &id,
        version,
        is_deleted: 1,
        device: &device,
        ..Row::default()
    };
    insert(&state, "deleting", &row).await
}

/// `GET /v1/chats`: `{"chats": [{"id", "version"}]}`, the latest first.
pub(crate) async fn get_chats(State(state): State<AppState>) -> Response {
    let answer = match run(
        &state,
        "listing",
        None,
        &[("wait_end_of_query", "1")],
        LIST.into(),
    )
    .await
    {
        Ok(answer) => answer,
        Err(refused) => return refused,
    };
    let chats: Result<Vec<Value>, _> = answer.lines().map(serde_json::from_str).collect();
    match chats {
        Ok(chats) => Json(json!({ "chats": chats })).into_response(),
        Err(_) => unreadable(),
    }
}

/// `GET /v1/chats/{id}`: the chat as it was stored, 404 without one.
pub(crate) async fn get_chat(State(state): State<AppState>, Path(id): Path<String>) -> Response {
    let query = [("wait_end_of_query", "1"), ("param_id", id.as_str())];
    let answer = match run(&state, "reading", Some(&id), &query, READ.into()).await {
        Ok(answer) => answer,
        Err(refused) => return refused,
    };
    let Some(line) = answer.lines().next() else {
        return error(StatusCode::NOT_FOUND, "There is no such chat.", "not_found");
    };
    let Ok(s) = serde_json::from_str::<Stored>(line) else {
        return unreadable();
    };
    Json(Chat {
        id: s.id,
        version: s.version,
        title: s.title,
        created_at: s.created_at,
        updated_at: s.updated_at,
        entries: s
            .entry_id
            .into_iter()
            .zip(s.entry)
            .map(|(id, body)| Entry { id, body })
            .collect(),
        history: s.history,
    })
    .into_response()
}

fn unreadable() -> Response {
    error(
        StatusCode::BAD_GATEWAY,
        "ClickHouse's answer is not what was asked for.",
        "upstream",
    )
}

#[cfg(test)]
#[path = "chats/tests.rs"]
mod tests;
