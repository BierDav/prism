//! Prism's own MCP server (`/mcp`, docs/prism-mcp.md).
//!
//! Served by both `prism-worker` pods and `prism host` over `api_routes`
//! (`SurfacePermission::Mcp`). Exposes Prism's unique capabilities:
//!
//! - **Subscriptions ("notify me when"):** `subscriptions_list`,
//!   `subscriptions_test`, `subscriptions_save`, `subscriptions_delete`
//! - **Notifications:** `notify` (`silent`, `normal`, `urgent`, `ring`)
//! - **Thread status:** `status_set` (dev hosts only), `status_get`,
//!   `status_clear` (dev hosts only)
//! - **Live reports:** `report` (dev hosts only): a watched thread's typed
//!   report on a Live watch (`crate::live_watch`)
//! - **Health data:** `health_overview`, `health_query`, only for the callers
//!   `health_data` names (`crate::health_data`)
//! - **Shared memory:** `memory_search`, `memory_get`, `memory_save`,
//!   `memory_delete`
//!
//! Supports both MCP Streamable HTTP (`initialize`, `notifications/initialized`,
//! `ping`, `tools/list`, `tools/call`, `DELETE /mcp`, `GET /mcp` -> 405) for
//! T3 Code / Claude / Codex / Antigravity and stateless MCP `2026-07-28`
//! (direct `tools/list` / `tools/call` without prior `initialize`) for the
//! Android phone assistant (`McpGateway.kt`).

use crate::agent_status::{
    OwnedThreadError, check_owned_thread, status_json, status_surface_from_summary,
    valid_thread_id, validate_surface,
};
use crate::authorize::{DeviceIdentity, MachineIdentity};
use crate::http::{AppState, NotifyRequest, record_notification};
use crate::memories::{memory_json, source as memory_source};
use axum::{
    Extension, Json,
    body::Bytes,
    extract::State,
    http::{HeaderMap, HeaderValue, StatusCode, header},
    response::{IntoResponse, Response},
};
use prism_state::{
    AGENT_STATUS_MIN_INTERVAL_SECS, Access, AgentStatusRow, MAX_SCRIPT_BYTES, MAX_STATE_BYTES,
    PrismError, StatusWrite, SubscriptionActionRow, SubscriptionRow, SubscriptionView,
    check_options, check_subscription, retry_unavailable, sha256_hex,
};
use serde_json::{Map, Value, json};
use std::sync::atomic::{AtomicU64, Ordering};

/// Maximum JSON-RPC request body accepted on `/mcp`.
pub(crate) const MAX_MCP_BODY_BYTES: usize = 256 << 10;

pub(crate) fn default_timezone() -> String {
    std::env::var("PRISM_TIMEZONE")
        .ok()
        .filter(|zone| !zone.trim().is_empty())
        .unwrap_or_else(|| "UTC".into())
}

const SUPPORTED_PROTOCOL_VERSIONS: &[&str] = &[
    "2024-11-05",
    "2025-03-26",
    "2025-06-18",
    "2025-11-25",
    "2026-07-28",
];
const DEFAULT_PROTOCOL_VERSION: &str = "2025-11-25";
/// How long `subscriptions_list` still shows an action that is over.
const ACTION_LIST_SECS: i64 = 7 * 24 * 60 * 60;

const SCRIPT_API_SUMMARY: &str = "Plain synchronous JavaScript (QuickJS, ES2023; no await, promises, timers, or modules). \
Globals: `state` (persistent JSON object <= 64 KiB, starts as `{}`), \
`fetch(url, {method, headers, body})` -> `{status, ok, headers, text, json()}` (public http/https only, max 20/run), \
`notify({title, body, url, urgency, key})` or `notify(title, body)` (max 5/run; a key is notified about once), \
`log(...)`/`console.log(...)`, `now` (unix seconds), `first` (true on first run). \
For automations: `config` (the subscription's config object), \
`tools.read(tool, args)` (a read-only tool of the owner's gateway the subscription has `read` access to), \
`write({instructions, about})` -> text by Prism's text model (max 5/run; different each time, so keep it in `state`), \
`propose({key, title, detail, tool, arguments, at, expires})` (a tool call for the owner to approve; the key names the thing to do, so propose \
everything that should be done on every run: it is asked and done once, and withdrawn when a run no longer proposes it) or \
`propose({key, title, detail, ring: true, at})` (rings the phone at `at`), \
`action(key)` -> `{state, result, arguments}` or null, \
`time.at(text)`/`time.local(t)` -> `{date, time, weekday, iso}`/`time.before(t, {days, hours, minutes})`/`time.after(...)` in the subscription's time zone, \
`fresh(t, {hours}, what)` (throws when t is missing or older). \
Max 30 s per run; throwing fails the run, keeps old state and changes no proposal: throw on missing or stale data.";

const SERVER_INSTRUCTIONS: &str = "Prism MCP server for the owner's personal infrastructure: \
`subscriptions_*` manage scheduled 'notify me when' QuickJS watchers, \
`notify` sends notifications or rings the owner's phone, \
`status_*` publishes a T3 thread's live A2UI status card for the phone overlay (dev hosts only), \
`report` answers a Prism Live watch a Prism message asked this thread to report on (dev hosts only), \
and `memory_*` reads/writes shared cross-machine verify-first memory.";

static SUB_COUNTER: AtomicU64 = AtomicU64::new(1);

#[derive(Clone, Debug)]
enum Caller {
    DevHost(String),
    Device(String),
}

impl Caller {
    fn source_name(&self) -> &str {
        match self {
            Caller::DevHost(m) | Caller::Device(m) => m,
        }
    }

    fn may_query_health(&self, state: &AppState) -> bool {
        crate::health_data::may_query(state, self.dev_host().is_some(), self.source_name())
    }

    fn dev_host(&self) -> Option<&str> {
        match self {
            Caller::DevHost(m) => Some(m),
            Caller::Device(_) => None,
        }
    }
}

/// `GET /mcp`: Streamable HTTP servers without server-initiated SSE streams
/// answer `405 Method Not Allowed`.
pub(crate) async fn handle_get() -> Response {
    let mut headers = HeaderMap::new();
    headers.insert(header::ALLOW, HeaderValue::from_static("POST, DELETE"));
    (StatusCode::METHOD_NOT_ALLOWED, headers).into_response()
}

/// `DELETE /mcp`: stateless server acknowledges session teardown.
pub(crate) async fn handle_delete() -> Response {
    StatusCode::NO_CONTENT.into_response()
}

/// `POST /mcp`: JSON-RPC 2.0 MCP endpoint.
pub(crate) async fn handle_post(
    State(state): State<AppState>,
    headers: HeaderMap,
    machine: Option<Extension<MachineIdentity>>,
    device: Option<Extension<DeviceIdentity>>,
    body: Bytes,
) -> Response {
    let caller = match (machine, device) {
        (Some(Extension(MachineIdentity(m))), _) => Caller::DevHost(m),
        (_, Some(Extension(DeviceIdentity(d)))) => Caller::Device(d),
        (None, None) => {
            return (
                StatusCode::UNAUTHORIZED,
                Json(jsonrpc_error(Value::Null, -32000, "unauthorized")),
            )
                .into_response();
        }
    };
    if body.len() > MAX_MCP_BODY_BYTES {
        return (
            StatusCode::PAYLOAD_TOO_LARGE,
            Json(jsonrpc_error(
                Value::Null,
                -32600,
                format!("request body exceeds {MAX_MCP_BODY_BYTES} bytes"),
            )),
        )
            .into_response();
    }
    let req: Value = match serde_json::from_slice(&body) {
        Ok(v) => v,
        Err(err) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(jsonrpc_error(
                    Value::Null,
                    -32700,
                    format!("Parse error: {err}"),
                )),
            )
                .into_response();
        }
    };
    let Some(obj) = req.as_object() else {
        return (
            StatusCode::BAD_REQUEST,
            Json(jsonrpc_error(
                Value::Null,
                -32600,
                "Invalid Request: expected a JSON-RPC 2.0 object",
            )),
        )
            .into_response();
    };
    let id = match obj.get("id") {
        None => None,
        Some(raw) if is_valid_jsonrpc_id(raw) => Some(raw.clone()),
        Some(_) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(jsonrpc_error(
                    Value::Null,
                    -32600,
                    "Invalid Request: id must be a string or integer",
                )),
            )
                .into_response();
        }
    };
    let err_id = || id.clone().unwrap_or(Value::Null);

    if obj.get("jsonrpc").and_then(Value::as_str) != Some("2.0") {
        return (
            StatusCode::BAD_REQUEST,
            Json(jsonrpc_error(
                err_id(),
                -32600,
                "Invalid Request: jsonrpc must be \"2.0\"",
            )),
        )
            .into_response();
    }
    let Some(method) = obj
        .get("method")
        .and_then(Value::as_str)
        .filter(|m| !m.is_empty())
    else {
        return (
            StatusCode::BAD_REQUEST,
            Json(jsonrpc_error(
                err_id(),
                -32600,
                "Invalid Request: missing method",
            )),
        )
            .into_response();
    };

    let params = obj.get("params").cloned().unwrap_or_else(|| json!({}));
    if let Err(msg) = validate_mcp_headers(&headers, method, &params) {
        return (
            StatusCode::BAD_REQUEST,
            Json(jsonrpc_error(err_id(), -32600, msg)),
        )
            .into_response();
    }

    // JSON-RPC notifications (no `id`) get 202 Accepted with empty body per
    // MCP Streamable HTTP.
    let Some(id) = id else {
        return StatusCode::ACCEPTED.into_response();
    };

    // Discovery and health queries work even when the job owner is offline.
    if !state.owner.is_local()
        && method == "tools/call"
        && let Some(name) = params.get("name").and_then(Value::as_str)
        && (name.starts_with("subscriptions_")
            || name.starts_with("memory_")
            || name.starts_with("status_")
            || matches!(name, "notify" | "report"))
    {
        return crate::owner::forward(&state, axum::http::Method::POST, "/mcp", &headers, body)
            .await;
    }

    let response = match method {
        "initialize" => {
            let requested = params
                .get("protocolVersion")
                .and_then(Value::as_str)
                .unwrap_or(DEFAULT_PROTOCOL_VERSION);
            let protocol_version = if SUPPORTED_PROTOCOL_VERSIONS.contains(&requested) {
                requested
            } else {
                DEFAULT_PROTOCOL_VERSION
            };
            jsonrpc_result(
                id,
                json!({
                    "protocolVersion": protocol_version,
                    "capabilities": {
                        "tools": {}
                    },
                    "serverInfo": {
                        "name": "prism",
                        "version": env!("CARGO_PKG_VERSION"),
                    },
                    "instructions": SERVER_INSTRUCTIONS,
                }),
            )
        }
        "ping" => jsonrpc_result(id, json!({})),
        "tools/list" => {
            let mut tools = tool_definitions(&caller);
            if caller.may_query_health(&state) {
                tools.extend(crate::health_data::tool_definitions());
            }
            jsonrpc_result(id, json!({ "tools": tools }))
        }
        "tools/call" => handle_tool_call(&state, &caller, id, &params).await,
        other if other.starts_with("notifications/") => {
            return (
                StatusCode::BAD_REQUEST,
                Json(jsonrpc_error(
                    id,
                    -32600,
                    format!("Invalid Request: notification {other} must not include an id"),
                )),
            )
                .into_response();
        }
        other => jsonrpc_error(id, -32601, format!("Method not found: {other}")),
    };
    Json(response).into_response()
}

fn is_valid_jsonrpc_id(v: &Value) -> bool {
    match v {
        Value::String(_) => true,
        Value::Number(n) => n.is_i64() || n.is_u64(),
        _ => false,
    }
}

fn single_header<'a>(headers: &'a HeaderMap, name: &str) -> Result<Option<&'a str>, String> {
    let mut iter = headers.get_all(name).iter();
    let Some(first) = iter.next() else {
        return Ok(None);
    };
    if iter.next().is_some() {
        return Err(format!("Duplicate {name} header is not allowed"));
    }
    first
        .to_str()
        .map(|v| Some(v.trim()))
        .map_err(|_| format!("Invalid {name} header"))
}

fn validate_mcp_headers(headers: &HeaderMap, method: &str, params: &Value) -> Result<(), String> {
    if let Some(ver) = single_header(headers, "mcp-protocol-version")?
        && !SUPPORTED_PROTOCOL_VERSIONS.contains(&ver)
    {
        return Err(format!("Unsupported MCP-Protocol-Version: {ver}"));
    }
    if let Some(hdr_method) = single_header(headers, "mcp-method")?
        && hdr_method != method
    {
        return Err(format!(
            "Mcp-Method header ({hdr_method}) does not match JSON-RPC method ({method})"
        ));
    }
    if let Some(hdr_name) = single_header(headers, "mcp-name")? {
        if method != "tools/call" {
            return Err("Mcp-Name header is only valid for tools/call".to_string());
        }
        let body_name = params.get("name").and_then(Value::as_str);
        if hdr_name.is_empty() || body_name != Some(hdr_name) {
            return Err("Mcp-Name header does not match tools/call params.name".to_string());
        }
    }
    Ok(())
}

fn jsonrpc_result(id: Value, result: Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "result": result,
    })
}

fn jsonrpc_error(id: Value, code: i32, message: impl Into<String>) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": {
            "code": code,
            "message": message.into(),
        }
    })
}

struct ToolResult {
    text: String,
    is_error: bool,
}

impl ToolResult {
    fn ok_json(value: &Value) -> Self {
        Self {
            text: serde_json::to_string_pretty(value).unwrap_or_else(|_| value.to_string()),
            is_error: false,
        }
    }

    fn err(msg: impl Into<String>) -> Self {
        Self {
            text: msg.into(),
            is_error: true,
        }
    }

    fn err_json(value: &Value) -> Self {
        Self {
            text: serde_json::to_string_pretty(value).unwrap_or_else(|_| value.to_string()),
            is_error: true,
        }
    }
}

async fn handle_tool_call(state: &AppState, caller: &Caller, id: Value, params: &Value) -> Value {
    let Some(obj) = params.as_object() else {
        return jsonrpc_error(id, -32602, "Invalid params: expected an object");
    };
    let Some(name) = obj.get("name").and_then(Value::as_str) else {
        return jsonrpc_error(id, -32602, "Invalid params: missing tool name");
    };
    let args = match obj.get("arguments") {
        None | Some(Value::Null) => Map::new(),
        Some(Value::Object(map)) => map.clone(),
        Some(_) => {
            return jsonrpc_error(
                id,
                -32602,
                "Invalid params: arguments must be a JSON object",
            );
        }
    };

    let outcome = match name {
        "subscriptions_list" => tool_subscriptions_list(state).await,
        "subscriptions_test" => tool_subscriptions_test(state, &args).await,
        "subscriptions_save" => tool_subscriptions_save(state, caller, &args).await,
        "subscriptions_delete" => tool_subscriptions_delete(state, &args).await,
        "notify" => tool_notify(state, caller, &args).await,
        "status_set" => tool_status_set(state, caller, &args).await,
        "status_get" => tool_status_get(state, &args).await,
        "status_clear" => tool_status_clear(state, caller, &args).await,
        "report" => tool_report(state, caller, &args).await,
        "memory_search" => tool_memory_search(state, &args).await,
        "memory_get" => tool_memory_get(state, &args).await,
        "memory_save" => tool_memory_save(state, caller, &args).await,
        "memory_delete" => tool_memory_delete(state, caller, &args).await,
        "health_overview" | "health_query" if caller.may_query_health(state) => {
            tool_health(state, name, &args).await
        }
        other => ToolResult::err(format!("Unknown tool: {other}")),
    };

    jsonrpc_result(
        id,
        json!({
            "content": [{ "type": "text", "text": outcome.text }],
            "isError": outcome.is_error,
        }),
    )
}

async fn tool_health(state: &AppState, name: &str, args: &Map<String, Value>) -> ToolResult {
    let answer = if name == "health_overview" {
        crate::health_data::overview(state).await
    } else {
        let sql = args.get("sql").and_then(Value::as_str).unwrap_or_default();
        crate::health_data::query(state, sql).await
    };
    match answer {
        // Compact: a year of days is a lot of rows for a model to read.
        Ok(value) => ToolResult {
            text: value.to_string(),
            is_error: false,
        },
        Err(message) => ToolResult::err(message),
    }
}

fn tool_definitions(caller: &Caller) -> Vec<Value> {
    let timezone = default_timezone();
    let mut tools = vec![
        json!({
            "name": "subscriptions_list",
            "description": "List the owner's active Prism subscriptions ('notify me when' scheduled watchers and automations) with their IDs, schedules, timezones, urgency, scripts, config, access and last run status, and the actions they proposed.",
            "inputSchema": {
                "type": "object",
                "properties": {},
                "additionalProperties": false
            }
        }),
        json!({
            "name": "subscriptions_test",
            "description": format!(
                "Dry-run a subscription QuickJS script once without sending real notifications, saving state or doing anything it proposes. Returns ok, error, logs, notifications it would send, the actions it proposes with what a real run would do with each (outcome: asks, automatic, or its state), resulting state, and durationMs. Always test before subscriptions_save. Give script, or id to preview a saved subscription as it stands. {SCRIPT_API_SUMMARY}"
            ),
            "inputSchema": {
                "type": "object",
                "properties": {
                    "script": {
                        "type": "string",
                        "description": "JavaScript source to dry-run in QuickJS."
                    },
                    "id": {
                        "type": "string",
                        "description": "Instead of script: a saved subscription, with its config, access, state and actions."
                    },
                    "state": {
                        "description": "Optional starting state JSON object (or JSON object string); defaults to {} (or the saved one's)."
                    },
                    "config": {
                        "type": "object",
                        "description": "The script's `config` (default {}, or the saved one's)."
                    },
                    "timezone": {
                        "type": "string",
                        "description": format!("IANA timezone `time` works in (default '{timezone}').")
                    },
                    "now": {
                        "type": "integer",
                        "description": "Run as if at this time (unix seconds)."
                    },
                    "fixtures": {
                        "type": "object",
                        "description": "Run on these answers only, reaching neither the internet nor any tool: {tools: {name: [{arguments?, result | error}]}, fetch: {url: {status?, body}}, write: [{contains?, text}]}. For a tool, the first case whose arguments the call includes answers; for write(), the first whose contains is in the instructions or in what they go by."
                    }
                },
                "additionalProperties": false
            }
        }),
        json!({
            "name": "subscriptions_save",
            "description": format!(
                "Create or replace a Prism subscription that runs a QuickJS script on a 5-field cron schedule and notifies the owner when its condition triggers. Test with subscriptions_test first. Provide id to update an existing subscription (keeping its stored state). {SCRIPT_API_SUMMARY}"
            ),
            "inputSchema": {
                "type": "object",
                "properties": {
                    "id": {
                        "type": "string",
                        "description": "Existing subscription ID from subscriptions_list to replace; omit to create a new subscription."
                    },
                    "title": {
                        "type": "string",
                        "description": "Short human-readable name for the subscription."
                    },
                    "description": {
                        "type": "string",
                        "description": "What the subscription watches for, in plain language."
                    },
                    "script": {
                        "type": "string",
                        "description": "Tested QuickJS script source."
                    },
                    "schedule": {
                        "type": "string",
                        "description": "Five-field cron expression (minute hour day month weekday), e.g. '*/15 * * * *' or '0 8 * * 1-5'."
                    },
                    "timezone": {
                        "type": "string",
                        "description": format!("IANA timezone name, e.g. '{timezone}' (default '{timezone}').")
                    },
                    "urgency": {
                        "type": "string",
                        "enum": ["silent", "normal", "urgent", "ring"],
                        "description": "Notification urgency (default 'normal'). 'ring' rings the phone like an alarm."
                    },
                    "enabled": {
                        "type": "boolean",
                        "description": "Whether the subscription is enabled (default true for new; preserves existing value on replace)."
                    },
                    "config": {
                        "type": "object",
                        "description": "What the script reads as `config` (kept on replace when omitted)."
                    },
                    "access": {
                        "type": "array",
                        "description": "What the script asks to do without the owner's tap (kept on replace when omitted): {kind: 'read', tool} to read with a gateway tool, {kind: 'apply', tool, arguments?} to have proposed calls that include these arguments done, {kind: 'ring'} to ring at the times it proposes. Ask for as little as it needs. Only the owner can allow it, on their phone; changing script, config or access takes that back.",
                        "items": {
                            "type": "object",
                            "properties": {
                                "kind": { "type": "string", "enum": ["read", "apply", "ring"] },
                                "tool": { "type": "string" },
                                "arguments": { "type": "object" }
                            },
                            "required": ["kind"],
                            "additionalProperties": false
                        }
                    }
                },
                "required": ["title", "script", "schedule"],
                "additionalProperties": false
            }
        }),
        json!({
            "name": "subscriptions_delete",
            "description": "Delete a Prism subscription by ID so it stops running.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "id": {
                        "type": "string",
                        "description": "Subscription ID from subscriptions_list."
                    }
                },
                "required": ["id"],
                "additionalProperties": false
            }
        }),
        json!({
            "name": "notify",
            "description": "Send a push notification to the owner's phone (and Mac). Use urgency='ring' to ring the phone like an alarm until dismissed.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "title": {
                        "type": "string",
                        "description": "Notification title (up to 200 chars)."
                    },
                    "body": {
                        "type": "string",
                        "description": "Notification body text (up to 1000 chars)."
                    },
                    "url": {
                        "type": "string",
                        "description": "Optional http(s) URL to open when tapped."
                    },
                    "urgency": {
                        "type": "string",
                        "enum": ["silent", "normal", "urgent", "ring"],
                        "description": "Delivery urgency (default 'normal')."
                    },
                    "id": {
                        "type": "string",
                        "description": "Optional idempotency key (alphanumeric, '-', '_', <= 100 chars)."
                    }
                },
                "additionalProperties": false
            }
        }),
    ];

    if caller.dev_host().is_some() {
        tools.push(json!({
            "name": "status_set",
            "description": "Publish a T3 thread's live status card for the owner's phone overlay. Pass either high-level summary fields (title, detail, progress, progressLabel, metrics, steps) or a raw display-only A2UI v1.0 `surface` object in Prism's catalog. Only the dev host running the thread may publish its status (rate-limited to once per 5 seconds when changing).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "threadId": {
                        "type": "string",
                        "description": "T3 thread ID (must be running on this dev host)."
                    },
                    "surface": {
                        "type": "object",
                        "description": "Raw A2UI v1.0 surface `{surfaceId, catalogId?, components, dataModel?}`. Mutually optional with summary fields."
                    },
                    "surfaceId": {
                        "type": "string",
                        "description": "Optional surfaceId when using summary fields (default 'status')."
                    },
                    "title": {
                        "type": "string",
                        "description": "Summary headline (required when `surface` is omitted)."
                    },
                    "detail": {
                        "type": "string",
                        "description": "Optional summary detail text."
                    },
                    "progress": {
                        "type": "number",
                        "description": "Optional progress value from 0.0 to 1.0."
                    },
                    "progressLabel": {
                        "type": "string",
                        "description": "Optional label shown with the progress bar."
                    },
                    "metrics": {
                        "type": "array",
                        "description": "Optional metric tiles: `{label, value, unit?, caption?, tone?}` where tone is neutral|good|warning|bad.",
                        "items": {
                            "type": "object",
                            "properties": {
                                "label": { "type": "string" },
                                "value": { "type": ["string", "number"] },
                                "unit": { "type": "string" },
                                "caption": { "type": "string" },
                                "tone": { "type": "string", "enum": ["neutral", "good", "warning", "bad"] }
                            },
                            "required": ["label", "value"]
                        }
                    },
                    "steps": {
                        "type": "array",
                        "description": "Optional checklist items: `{label, state}` where state is pending|active|done|failed|skipped.",
                        "items": {
                            "type": "object",
                            "properties": {
                                "label": { "type": "string" },
                                "state": { "type": "string", "enum": ["pending", "active", "done", "failed", "skipped"] }
                            },
                            "required": ["label", "state"]
                        }
                    }
                },
                "required": ["threadId"],
                "additionalProperties": false
            }
        }));
    }

    tools.push(json!({
        "name": "status_get",
        "description": "Read the latest published status surface for a T3 thread (returns `{status: null}` if none is published).",
        "inputSchema": {
            "type": "object",
            "properties": {
                "threadId": {
                    "type": "string",
                    "description": "T3 thread ID."
                }
            },
            "required": ["threadId"],
            "additionalProperties": false
        }
    }));

    if caller.dev_host().is_some() {
        tools.push(json!({
            "name": "status_clear",
            "description": "Clear a T3 thread's published status surface (only the dev host running the thread may clear it).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "threadId": {
                        "type": "string",
                        "description": "T3 thread ID."
                    }
                },
                "required": ["threadId"],
                "additionalProperties": false
            }
        }));
    }

    if caller.dev_host().is_some() {
        tools.push(json!({
            "name": "report",
            "description": "Report to the owner on a Prism Live watch: only when a Prism message named a watch ID and asked this thread to report. Not a status card (that is status_set) and not for anything else. `done`/`failed` once, when the watched condition is settled; `blocked` when you need the owner; `progress` only now and then (coalesced, at most every 20 s). A turn that ends without a report tells the owner nothing passed.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "watchId": {"type": "string", "description": "The watch ID from Prism's message."},
                    "threadId": {"type": "string", "description": "Your T3 thread ID (the watched thread)."},
                    "kind": {"type": "string", "enum": ["progress", "blocked", "done", "failed"]},
                    "summary": {"type": "string", "description": "One or two plain sentences, at most 600 characters."},
                    "idempotencyKey": {"type": "string", "description": "New for each report; the same key again is the same report (safe to retry)."}
                },
                "required": ["watchId", "threadId", "kind", "summary", "idempotencyKey"],
                "additionalProperties": false
            }
        }));
    }

    tools.extend([
        json!({
            "name": "memory_search",
            "description": "Search the owner's shared cross-machine memory. Returns memories whose key, content, or tags contain all words in `query` (or all memories when `query` is omitted/empty).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "query": {
                        "type": "string",
                        "description": "Optional whitespace-separated keywords to filter by."
                    }
                },
                "additionalProperties": false
            }
        }),
        json!({
            "name": "memory_get",
            "description": "Fetch a single shared memory by exact key (returns `{memory: null}` if it does not exist).",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "key": {
                        "type": "string",
                        "description": "Memory key, e.g. 'host.demo-mm' or 'prefs.editor'."
                    }
                },
                "required": ["key"],
                "additionalProperties": false
            }
        }),
        json!({
            "name": "memory_save",
            "description": "Create or update a shared memory with verify-first optimistic locking. Omit `expectedVersion` (or pass 0) only when creating a new memory; when updating an existing key, pass the `version` you read and verified. On conflict, returns the current memory so you can verify before retrying.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "key": {
                        "type": "string",
                        "description": "Memory key."
                    },
                    "content": {
                        "type": "string",
                        "description": "Memory content."
                    },
                    "tags": {
                        "type": "array",
                        "items": { "type": "string" },
                        "description": "Optional single-word tags."
                    },
                    "expectedVersion": {
                        "type": "integer",
                        "description": "Version previously read with memory_get/memory_search (omit when creating a new memory)."
                    },
                    "sourceAgent": {
                        "type": "string",
                        "description": "Optional agent identifier appended to the caller's source name."
                    }
                },
                "required": ["key", "content"],
                "additionalProperties": false
            }
        }),
        json!({
            "name": "memory_delete",
            "description": "Delete a shared memory by key. Optionally pass `expectedVersion` to avoid deleting an updated entry.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "key": {
                        "type": "string",
                        "description": "Memory key to delete."
                    },
                    "expectedVersion": {
                        "type": "integer",
                        "description": "Optional version check."
                    },
                    "sourceAgent": {
                        "type": "string",
                        "description": "Optional agent identifier appended to the caller's source name."
                    }
                },
                "required": ["key"],
                "additionalProperties": false
            }
        }),
    ]);

    tools
}

fn opt_str<'a>(args: &'a Map<String, Value>, key: &str) -> Result<Option<&'a str>, String> {
    match args.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(s)) => Ok(Some(s.as_str())),
        Some(_) => Err(format!("\"{key}\" must be a string")),
    }
}

fn req_str<'a>(args: &'a Map<String, Value>, key: &str) -> Result<&'a str, String> {
    opt_str(args, key)?.ok_or_else(|| format!("missing required argument \"{key}\""))
}

fn opt_i64(args: &Map<String, Value>, key: &str) -> Result<Option<i64>, String> {
    match args.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(v) => v
            .as_i64()
            .ok_or_else(|| format!("\"{key}\" must be an integer"))
            .map(Some),
    }
}

fn opt_bool(args: &Map<String, Value>, key: &str) -> Result<Option<bool>, String> {
    match args.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::Bool(b)) => Ok(Some(*b)),
        Some(_) => Err(format!("\"{key}\" must be a boolean")),
    }
}

async fn tool_subscriptions_list(state: &AppState) -> ToolResult {
    let subs = match state.client.list_subscriptions(false).await {
        Ok(s) => s,
        Err(err) => return ToolResult::err(format!("Failed to list subscriptions: {err}")),
    };
    let states = match state.client.subscription_states().await {
        Ok(s) => s,
        Err(err) => return ToolResult::err(format!("Failed to load subscription states: {err}")),
    };
    let options = match state.client.subscription_options().await {
        Ok(o) => o,
        Err(err) => return ToolResult::err(format!("Failed to load subscription options: {err}")),
    };
    let now = (state.now_fn)();
    let actions = match state
        .client
        .list_subscription_actions(now - ACTION_LIST_SECS)
        .await
    {
        Ok(a) => a,
        Err(err) => return ToolResult::err(format!("Failed to load subscription actions: {err}")),
    };
    let views: Vec<SubscriptionView> = subs
        .iter()
        .map(|s| {
            SubscriptionView::new(s, states.get(&s.id), now).with_options(s, options.get(&s.id))
        })
        .collect();
    let actions: Vec<Value> = actions
        .iter()
        .filter(|a| subs.iter().any(|s| s.id == a.subscription_id))
        .map(SubscriptionActionRow::json)
        .collect();
    ToolResult::ok_json(&json!({ "subscriptions": views, "actions": actions }))
}

async fn tool_subscriptions_test(state: &AppState, args: &Map<String, Value>) -> ToolResult {
    let id = match opt_str(args, "id") {
        Ok(id) => id.map(str::trim).filter(|id| !id.is_empty()),
        Err(e) => return ToolResult::err(e),
    };
    let saved = match id {
        None => None,
        Some(id) => match state.client.get_subscription(id).await {
            Ok(Some(sub)) if !sub.deleted => Some(sub),
            Ok(_) => return ToolResult::err(format!("No subscription with id \"{id}\".")),
            Err(err) => return ToolResult::err(format!("Failed to load subscription: {err}")),
        },
    };
    let script = match (&saved, opt_str(args, "script")) {
        (_, Err(e)) => return ToolResult::err(e),
        (Some(_), Ok(Some(_))) => {
            return ToolResult::err("Give either \"script\" or \"id\", not both");
        }
        (Some(sub), Ok(None)) => sub.script.clone(),
        (None, Ok(script)) => script.unwrap_or_default().to_string(),
    };
    if script.trim().is_empty() {
        return ToolResult::err("\"script\" must not be empty");
    }
    if script.len() > MAX_SCRIPT_BYTES {
        return ToolResult::err(format!(
            "script is {} bytes; maximum is {MAX_SCRIPT_BYTES}",
            script.len()
        ));
    }
    let state_json = match args.get("state") {
        None | Some(Value::Null) => None,
        Some(Value::Object(_)) => Some(args["state"].to_string()),
        Some(Value::String(s)) => {
            let trimmed = s.trim();
            if trimmed.is_empty() {
                None
            } else {
                match serde_json::from_str::<Value>(trimmed) {
                    Ok(Value::Object(_)) => Some(trimmed.to_string()),
                    _ => return ToolResult::err("\"state\" must be a JSON object"),
                }
            }
        }
        Some(_) => return ToolResult::err("\"state\" must be a JSON object"),
    };
    if let Some(s) = &state_json
        && s.len() > MAX_STATE_BYTES
    {
        return ToolResult::err(format!(
            "state is {} bytes; maximum is {MAX_STATE_BYTES}",
            s.len()
        ));
    }
    let config = match args.get("config") {
        None | Some(Value::Null) => None,
        Some(c) => match check_options(c, &[]) {
            Ok(()) => Some(c.clone()),
            Err(err) => return ToolResult::err(err.to_string()),
        },
    };
    let timezone = match opt_str(args, "timezone") {
        Ok(tz) => tz
            .map(str::trim)
            .filter(|tz| !tz.is_empty())
            .map(str::to_string),
        Err(e) => return ToolResult::err(e),
    };
    let now = match args.get("now") {
        None | Some(Value::Null) => (state.now_fn)(),
        Some(n) => match n.as_i64().filter(|n| *n > 0) {
            Some(n) => n,
            None => return ToolResult::err("\"now\" must be seconds since 1970"),
        },
    };
    #[cfg(feature = "scripts")]
    {
        let dry = DryRun {
            script,
            saved,
            state_json,
            config,
            timezone,
            now,
        };
        match dry_run(state, dry, args.get("fixtures")).await {
            Ok(result) => ToolResult::ok_json(&result),
            Err(err) => ToolResult::err(err),
        }
    }
    #[cfg(not(feature = "scripts"))]
    {
        let _ = (state_json, config, timezone, now);
        ToolResult::err("Subscription script execution is disabled in this build.")
    }
}

/// What `subscriptions_test` runs: a script, or a saved subscription as it
/// stands, with what the caller gave instead.
#[cfg(feature = "scripts")]
struct DryRun {
    script: String,
    saved: Option<SubscriptionRow>,
    state_json: Option<String>,
    config: Option<Value>,
    timezone: Option<String>,
    now: i64,
}

#[cfg(feature = "scripts")]
async fn dry_run(state: &AppState, dry: DryRun, fixtures: Option<&Value>) -> Result<Value, String> {
    use crate::subscriptions::{WorkerHost, actions, run_script, runtime};
    let text = |e: PrismError| e.to_string();
    let mut existing = std::collections::BTreeMap::new();
    let mut options = prism_state::SubscriptionOptions::default();
    let mut state_json = dry.state_json;
    let mut timezone = dry.timezone;
    if let Some(sub) = &dry.saved {
        let client = &state.client;
        existing = client
            .actions_of_subscription(&sub.id)
            .await
            .map_err(text)?;
        options = client
            .subscription_options()
            .await
            .map_err(text)?
            .remove(&sub.id)
            .unwrap_or_default();
        if state_json.is_none() {
            state_json = client
                .subscription_states()
                .await
                .map_err(text)?
                .remove(&sub.id)
                .map(|s| s.state_json)
                .filter(|s| !s.is_empty());
        }
        timezone = timezone.or_else(|| Some(sub.timezone.clone()));
    }
    if let Some(config) = dry.config {
        options.config = config;
    }
    // Only what the owner allowed for exactly this; none for a new script.
    let allowed = options.allowed_access(&dry.script);
    let host: std::sync::Arc<dyn runtime::Host> = match fixtures {
        None | Some(Value::Null) => std::sync::Arc::new(WorkerHost::new(
            std::sync::Arc::clone(&state.cfg),
            std::sync::Arc::clone(&state.secrets),
            &allowed,
        )),
        Some(f) => std::sync::Arc::new(
            serde_json::from_value::<actions::Fixtures>(f.clone())
                .map_err(|e| format!("fixtures: {e}"))?,
        ),
    };
    let state_json = state_json.unwrap_or_else(|| "{}".into());
    let input = runtime::RunInput {
        script: dry.script,
        first: state_json == "{}",
        state_json,
        now: dry.now,
        config: options.config,
        timezone: timezone.unwrap_or_else(default_timezone),
        actions: actions::known(&existing),
        notified: actions::notified(&existing),
    };
    let out = run_script(input, host).await;
    Ok(actions::preview(&out, &existing, &allowed, dry.now))
}

async fn tool_subscriptions_save(
    state: &AppState,
    caller: &Caller,
    args: &Map<String, Value>,
) -> ToolResult {
    let title = match req_str(args, "title") {
        Ok(s) => s.to_owned(),
        Err(e) => return ToolResult::err(e),
    };
    let script = match req_str(args, "script") {
        Ok(s) => s.to_owned(),
        Err(e) => return ToolResult::err(e),
    };
    let schedule = match req_str(args, "schedule") {
        Ok(s) => s.to_owned(),
        Err(e) => return ToolResult::err(e),
    };
    let description = match opt_str(args, "description") {
        Ok(s) => s.unwrap_or("").to_owned(),
        Err(e) => return ToolResult::err(e),
    };
    let timezone = match opt_str(args, "timezone") {
        Ok(Some(s)) if !s.trim().is_empty() => s.to_owned(),
        Ok(_) => default_timezone(),
        Err(e) => return ToolResult::err(e),
    };
    let urgency = match opt_str(args, "urgency") {
        Ok(s) => s.unwrap_or("").to_owned(),
        Err(e) => return ToolResult::err(e),
    };
    let enabled_arg = match opt_bool(args, "enabled") {
        Ok(b) => b,
        Err(e) => return ToolResult::err(e),
    };
    let asked_id = match opt_str(args, "id") {
        Ok(s) => s.map(str::trim).unwrap_or("").to_owned(),
        Err(e) => return ToolResult::err(e),
    };

    let config = args.get("config").filter(|v| !v.is_null()).cloned();
    let access = match args.get("access").filter(|v| !v.is_null()) {
        None => None,
        Some(v) => match serde_json::from_value::<Vec<Access>>(v.clone()) {
            Ok(access) => Some(access),
            Err(err) => return ToolResult::err(format!("access: {err}")),
        },
    };
    if let Err(err) = check_options(
        config.as_ref().unwrap_or(&json!({})),
        access.as_deref().unwrap_or_default(),
    ) {
        return ToolResult::err(err.to_string());
    }

    let now = (state.now_fn)();
    let is_replace = !asked_id.is_empty();
    let mut row = if is_replace {
        match state.client.get_subscription(&asked_id).await {
            Ok(Some(existing)) if !existing.deleted => SubscriptionRow {
                id: existing.id,
                title,
                description,
                script,
                schedule,
                timezone,
                urgency,
                enabled: enabled_arg.unwrap_or(existing.enabled),
                created_by: existing.created_by,
                created_at: existing.created_at,
                updated_at: now,
                run_requested_at: existing.run_requested_at,
                deleted: false,
            },
            Ok(_) => {
                return ToolResult::err(format!(
                    "No subscription with id \"{asked_id}\"; omit id to create a new one."
                ));
            }
            Err(err) => return ToolResult::err(format!("Failed to load subscription: {err}")),
        }
    } else {
        let seq = SUB_COUNTER.fetch_add(1, Ordering::Relaxed);
        let seed = format!("{}\0{title}\0{now}\0{seq}", caller.source_name());
        let id = format!("sub-{}", &sha256_hex(&seed)[..12]);
        SubscriptionRow {
            id,
            title,
            description,
            script,
            schedule,
            timezone,
            urgency,
            enabled: enabled_arg.unwrap_or(true),
            created_by: caller.source_name().to_owned(),
            created_at: now,
            updated_at: now,
            run_requested_at: 0,
            deleted: false,
        }
    };

    if let Err(err) = check_subscription(&mut row) {
        return ToolResult::err(err.to_string());
    }
    let client = &state.client;
    // The options go first: a new script never runs on the old config.
    if let Err(err) = retry_unavailable(|| {
        client.put_subscription_options(&row.id, config.clone(), access.clone(), now)
    })
    .await
    {
        return ToolResult::err(format!("Failed to save the subscription's options: {err}"));
    }
    if let Err(err) = retry_unavailable(|| client.put_subscription(&row)).await {
        return ToolResult::err(format!("Failed to save subscription: {err}"));
    }
    let existing_state = state
        .client
        .subscription_states()
        .await
        .ok()
        .and_then(|mut map| map.remove(&row.id));
    let options = client.subscription_options().await.unwrap_or_default();
    let view = SubscriptionView::new(&row, existing_state.as_ref(), now)
        .with_options(&row, options.get(&row.id));
    ToolResult::ok_json(&json!({
        "subscription": view,
        "replaced": is_replace,
    }))
}

async fn tool_subscriptions_delete(state: &AppState, args: &Map<String, Value>) -> ToolResult {
    let id = match req_str(args, "id") {
        Ok(s) => s.trim(),
        Err(e) => return ToolResult::err(e),
    };
    if id.is_empty() {
        return ToolResult::err("\"id\" must not be empty");
    }
    let now = (state.now_fn)();
    let client = &state.client;
    match retry_unavailable(|| client.delete_subscription(id, now)).await {
        Ok(true) => ToolResult::ok_json(&json!({ "deleted": true, "id": id })),
        Ok(false) => ToolResult::err(format!("No subscription with id \"{id}\".")),
        Err(err) => ToolResult::err(format!("Failed to delete subscription: {err}")),
    }
}

async fn tool_notify(state: &AppState, caller: &Caller, args: &Map<String, Value>) -> ToolResult {
    let req = NotifyRequest {
        id: match opt_str(args, "id") {
            Ok(s) => s.unwrap_or("").to_owned(),
            Err(e) => return ToolResult::err(e),
        },
        title: match opt_str(args, "title") {
            Ok(s) => s.unwrap_or("").to_owned(),
            Err(e) => return ToolResult::err(e),
        },
        body: match opt_str(args, "body") {
            Ok(s) => s.unwrap_or("").to_owned(),
            Err(e) => return ToolResult::err(e),
        },
        url: match opt_str(args, "url") {
            Ok(s) => s.unwrap_or("").to_owned(),
            Err(e) => return ToolResult::err(e),
        },
        urgency: match opt_str(args, "urgency") {
            Ok(s) => s.unwrap_or("").to_owned(),
            Err(e) => return ToolResult::err(e),
        },
    };
    let seed = serde_json::to_string(args).unwrap_or_default();
    match record_notification(state, caller.source_name(), req, &seed).await {
        Ok(recorded) => ToolResult::ok_json(&json!({
            "source": caller.source_name(),
            "id": recorded.id,
            "urgency": recorded.urgency,
        })),
        Err((_, msg)) => ToolResult::err(msg),
    }
}

async fn tool_status_set(
    state: &AppState,
    caller: &Caller,
    args: &Map<String, Value>,
) -> ToolResult {
    let Some(machine) = caller.dev_host() else {
        return ToolResult::err("status_set is only available to dev hosts.");
    };
    let thread_id = match req_str(args, "threadId") {
        Ok(s) => s,
        Err(e) => return ToolResult::err(e),
    };
    if !valid_thread_id(thread_id) {
        return ToolResult::err("Invalid threadId.");
    }
    let candidate = if let Some(surface) = args.get("surface").filter(|v| !v.is_null()) {
        surface.clone()
    } else if args.contains_key("title") {
        let surface_id = match opt_str(args, "surfaceId") {
            Ok(s) => s.unwrap_or("status"),
            Err(e) => return ToolResult::err(e),
        };
        match status_surface_from_summary(&Value::Object(args.clone()), surface_id) {
            Ok(built) => built,
            Err(msg) => return ToolResult::err(msg),
        }
    } else {
        return ToolResult::err(
            "Provide either \"surface\" (A2UI v1.0 object) or \"title\" (status summary fields).",
        );
    };
    let surface = match validate_surface(&candidate) {
        Ok(valid) => valid,
        Err(problems) => {
            return ToolResult::err(format!(
                "The status surface is invalid: {}",
                problems.join("; ")
            ));
        }
    };
    if let Err(err) = check_owned_thread(state, thread_id, machine).await {
        return match err {
            OwnedThreadError::Forbidden(msg) | OwnedThreadError::NotFound(msg) => {
                ToolResult::err(msg)
            }
            OwnedThreadError::Storage(e) => {
                ToolResult::err(format!("Prism storage unavailable: {e}"))
            }
        };
    }
    let row = AgentStatusRow {
        thread_id: thread_id.to_owned(),
        machine: machine.to_owned(),
        surface_json: surface.to_string(),
        updated_at: (state.now_fn)(),
    };
    match state.client.set_agent_status(&row).await {
        Ok(StatusWrite::Written | StatusWrite::Unchanged) => {
            ToolResult::ok_json(&json!({ "status": status_json(&row) }))
        }
        Ok(StatusWrite::TooSoon(wait)) => ToolResult::err(format!(
            "A thread changes its status at most once every {AGENT_STATUS_MIN_INTERVAL_SECS} seconds; try again in {wait} s."
        )),
        Err(err) => ToolResult::err(format!("Failed to save thread status: {err}")),
    }
}

async fn tool_status_get(state: &AppState, args: &Map<String, Value>) -> ToolResult {
    let thread_id = match req_str(args, "threadId") {
        Ok(s) => s,
        Err(e) => return ToolResult::err(e),
    };
    if !valid_thread_id(thread_id) {
        return ToolResult::err("Invalid threadId.");
    }
    match state.client.get_agent_status(thread_id).await {
        Ok(Some(row)) => ToolResult::ok_json(&json!({ "status": status_json(&row) })),
        Ok(None) => ToolResult::ok_json(&json!({ "status": Value::Null })),
        Err(err) => ToolResult::err(format!("Failed to read thread status: {err}")),
    }
}

async fn tool_status_clear(
    state: &AppState,
    caller: &Caller,
    args: &Map<String, Value>,
) -> ToolResult {
    let Some(machine) = caller.dev_host() else {
        return ToolResult::err("status_clear is only available to dev hosts.");
    };
    let thread_id = match req_str(args, "threadId") {
        Ok(s) => s,
        Err(e) => return ToolResult::err(e),
    };
    if !valid_thread_id(thread_id) {
        return ToolResult::err("Invalid threadId.");
    }
    if let Err(err) = check_owned_thread(state, thread_id, machine).await {
        return match err {
            OwnedThreadError::Forbidden(msg) | OwnedThreadError::NotFound(msg) => {
                ToolResult::err(msg)
            }
            OwnedThreadError::Storage(e) => {
                ToolResult::err(format!("Prism storage unavailable: {e}"))
            }
        };
    }
    match state.client.clear_agent_status(thread_id).await {
        Ok(cleared) => ToolResult::ok_json(&json!({ "cleared": cleared, "threadId": thread_id })),
        Err(err) => ToolResult::err(format!("Failed to clear thread status: {err}")),
    }
}

async fn tool_report(state: &AppState, caller: &Caller, args: &Map<String, Value>) -> ToolResult {
    let Some(machine) = caller.dev_host() else {
        return ToolResult::err(
            "report is only available to the dev host running the watched thread.",
        );
    };
    const ALLOWED: [&str; 5] = ["watchId", "threadId", "kind", "summary", "idempotencyKey"];
    // A sender can't set how loud a report is or who may act on it.
    if let Some(extra) = args.keys().find(|k| !ALLOWED.contains(&k.as_str())) {
        return ToolResult::err(format!(
            "report takes only {}; \"{extra}\" is not accepted (the owner's watch decides attention).",
            ALLOWED.join(", ")
        ));
    }
    let mut fields = Vec::with_capacity(ALLOWED.len());
    for key in ALLOWED {
        match req_str(args, key) {
            Ok(s) => fields.push(s.to_string()),
            Err(e) => return ToolResult::err(e),
        }
    }
    let [watch_id, thread_id, kind, summary, idempotency_key]: [String; 5] =
        fields.try_into().expect("five fields");
    let (status, body) = crate::live_watch::report(
        state,
        machine,
        crate::live_watch::ReportArgs {
            watch_id,
            thread_id,
            kind,
            summary,
            idempotency_key,
        },
    )
    .await;
    if status.is_success() {
        ToolResult::ok_json(&body)
    } else {
        ToolResult::err_json(&body)
    }
}

async fn tool_memory_search(state: &AppState, args: &Map<String, Value>) -> ToolResult {
    let query = match opt_str(args, "query") {
        Ok(q) => q.unwrap_or(""),
        Err(e) => return ToolResult::err(e),
    };
    match state.client.search_memories(query).await {
        Ok(found) => ToolResult::ok_json(&json!({
            "memories": found.iter().map(memory_json).collect::<Vec<_>>(),
        })),
        Err(err) => ToolResult::err(format!("Failed to search memories: {err}")),
    }
}

async fn tool_memory_get(state: &AppState, args: &Map<String, Value>) -> ToolResult {
    let key = match req_str(args, "key") {
        Ok(k) => k,
        Err(e) => return ToolResult::err(e),
    };
    match state.client.get_memory(key).await {
        Ok(Some(m)) => ToolResult::ok_json(&json!({ "memory": memory_json(&m) })),
        Ok(None) => ToolResult::ok_json(&json!({ "memory": Value::Null })),
        Err(err) => ToolResult::err(format!("Failed to read memory: {err}")),
    }
}

async fn tool_memory_save(
    state: &AppState,
    caller: &Caller,
    args: &Map<String, Value>,
) -> ToolResult {
    let key = match req_str(args, "key") {
        Ok(k) => k,
        Err(e) => return ToolResult::err(e),
    };
    let content = match req_str(args, "content") {
        Ok(c) => c,
        Err(e) => return ToolResult::err(e),
    };
    let tags: Vec<String> = match args.get("tags") {
        None | Some(Value::Null) => Vec::new(),
        Some(Value::Array(items)) => {
            let mut out = Vec::with_capacity(items.len());
            for item in items {
                let Some(s) = item.as_str() else {
                    return ToolResult::err("\"tags\" must be an array of strings");
                };
                out.push(s.to_owned());
            }
            out
        }
        Some(_) => return ToolResult::err("\"tags\" must be an array of strings"),
    };
    let expected_version = match opt_i64(args, "expectedVersion") {
        Ok(v) => v,
        Err(e) => return ToolResult::err(e),
    };
    let source_agent = match opt_str(args, "sourceAgent") {
        Ok(s) => s,
        Err(e) => return ToolResult::err(e),
    };
    let by = memory_source(caller.source_name(), source_agent);
    let now = (state.now_fn)();
    let client = &state.client;
    match retry_unavailable(|| {
        client.upsert_memory(key, content, &tags, expected_version, &by, now)
    })
    .await
    {
        Ok(m) => ToolResult::ok_json(&json!({ "memory": memory_json(&m) })),
        Err(PrismError::Conflict(msg)) => {
            let current = state.client.get_memory(key).await.ok().flatten();
            ToolResult::err_json(&json!({
                "error": msg,
                "code": "conflict",
                "current": current.as_ref().map(memory_json),
            }))
        }
        Err(err) => ToolResult::err(err.to_string()),
    }
}

async fn tool_memory_delete(
    state: &AppState,
    caller: &Caller,
    args: &Map<String, Value>,
) -> ToolResult {
    let key = match req_str(args, "key") {
        Ok(k) => k,
        Err(e) => return ToolResult::err(e),
    };
    let expected_version = match opt_i64(args, "expectedVersion") {
        Ok(v) => v,
        Err(e) => return ToolResult::err(e),
    };
    let source_agent = match opt_str(args, "sourceAgent") {
        Ok(s) => s,
        Err(e) => return ToolResult::err(e),
    };
    let by = memory_source(caller.source_name(), source_agent);
    let now = (state.now_fn)();
    let client = &state.client;
    match retry_unavailable(|| client.delete_memory(key, expected_version, &by, now)).await {
        Ok(_) => ToolResult::ok_json(&json!({ "deleted": true, "key": key })),
        Err(PrismError::Conflict(msg)) => {
            let current = state.client.get_memory(key).await.ok().flatten();
            ToolResult::err_json(&json!({
                "error": msg,
                "code": "conflict",
                "current": current.as_ref().map(memory_json),
            }))
        }
        Err(PrismError::NotFound) => ToolResult::err("No such memory."),
        Err(err) => ToolResult::err(err.to_string()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::{device_upload_token, machine_token};
    use crate::config::Config;
    use axum::Router;
    use axum::body::Body;
    use axum::http::Request;
    use http_body_util::BodyExt;
    use prism_state::PrismClient;
    use std::sync::Arc;
    use std::sync::atomic::AtomicI64;
    use tower::ServiceExt;

    const NOW: i64 = 1_800_000_000;
    const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";

    struct Harness {
        router: Router,
        client: Arc<PrismClient>,
        now: Arc<AtomicI64>,
        _dir: tempfile::TempDir,
    }

    async fn harness() -> Harness {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        let cfg = Config::parse(
            r#"{
                "devices": {"demo-pixel": {"key": "k"}},
                "publish": {"machines": {"demo-mm": "100.64.0.10", "demo-server": "100.64.0.11"}}
            }"#,
        )
        .expect("config");
        let now = Arc::new(AtomicI64::new(NOW));
        let mut state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()));
        state.cfg = Arc::new(cfg);
        let clock = Arc::clone(&now);
        state.now_fn = Arc::new(move || clock.load(Ordering::SeqCst));
        Harness {
            router: crate::http::router(state),
            client,
            now,
            _dir: dir,
        }
    }

    async fn post_mcp(
        h: &Harness,
        token: Option<&str>,
        body: Value,
        extra_headers: &[(&str, &str)],
    ) -> (StatusCode, Value) {
        let mut req = Request::builder()
            .method("POST")
            .uri("/mcp")
            .header("content-type", "application/json");
        if let Some(t) = token {
            req = req.header("authorization", format!("Bearer {t}"));
        }
        for (k, v) in extra_headers {
            req = req.header(*k, *v);
        }
        let res = h
            .router
            .clone()
            .oneshot(req.body(Body::from(body.to_string())).unwrap())
            .await
            .unwrap();
        let status = res.status();
        let bytes = res.into_body().collect().await.unwrap().to_bytes();
        let parsed = if bytes.is_empty() {
            Value::Null
        } else {
            serde_json::from_slice(&bytes).unwrap_or(Value::Null)
        };
        (status, parsed)
    }

    fn tool_json(rpc: &Value) -> (bool, Value) {
        let is_error = rpc["result"]["isError"].as_bool().unwrap_or(false);
        let text = rpc["result"]["content"][0]["text"].as_str().unwrap_or("");
        let parsed = serde_json::from_str(text).unwrap_or_else(|_| Value::String(text.to_owned()));
        (is_error, parsed)
    }

    #[tokio::test]
    async fn streamable_http_and_stateless_2026_protocols_work() {
        let h = harness().await;
        let dev = machine_token(KEY, "demo-mm").unwrap();
        let phone = device_upload_token(KEY, "demo-pixel").unwrap();

        // GET -> 405 with Allow, DELETE -> 204.
        let res = h
            .router
            .clone()
            .oneshot(
                Request::builder()
                    .method("GET")
                    .uri("/mcp")
                    .header("authorization", format!("Bearer {dev}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::METHOD_NOT_ALLOWED);
        assert_eq!(res.headers().get(header::ALLOW).unwrap(), "POST, DELETE");

        let res = h
            .router
            .clone()
            .oneshot(
                Request::builder()
                    .method("DELETE")
                    .uri("/mcp")
                    .header("authorization", format!("Bearer {dev}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::NO_CONTENT);

        // Streamable HTTP initialize + notifications/initialized + ping.
        let (s, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": {"protocolVersion": "2025-11-25", "capabilities": {}, "clientInfo": {"name": "t3"}}
            }),
            &[],
        )
        .await;
        assert_eq!(s, StatusCode::OK);
        assert_eq!(b["result"]["protocolVersion"], "2025-11-25");
        assert_eq!(b["result"]["serverInfo"]["name"], "prism");

        let (s, _) = post_mcp(
            &h,
            Some(&dev),
            json!({"jsonrpc": "2.0", "method": "notifications/initialized"}),
            &[],
        )
        .await;
        assert_eq!(s, StatusCode::ACCEPTED);

        let (s, b) = post_mcp(
            &h,
            Some(&dev),
            json!({"jsonrpc": "2.0", "id": 2, "method": "ping"}),
            &[],
        )
        .await;
        assert_eq!(s, StatusCode::OK);
        assert_eq!(b["result"], json!({}));

        // DevHost sees all 13 tools, including Live reports.
        let (s, b) = post_mcp(
            &h,
            Some(&dev),
            json!({"jsonrpc": "2.0", "id": 3, "method": "tools/list", "params": {}}),
            &[],
        )
        .await;
        assert_eq!(s, StatusCode::OK);
        let dev_names: Vec<&str> = b["result"]["tools"]
            .as_array()
            .unwrap()
            .iter()
            .map(|t| t["name"].as_str().unwrap())
            .collect();
        assert_eq!(dev_names.len(), 13);
        assert!(dev_names.contains(&"status_set"));
        assert!(dev_names.contains(&"status_clear"));
        assert!(dev_names.contains(&"report"));

        // Stateless MCP 2026-07-28 from Android phone (no prior initialize, with _meta).
        let (s, b) = post_mcp(
            &h,
            Some(&phone),
            json!({"jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": {}}),
            &[
                ("MCP-Protocol-Version", "2026-07-28"),
                ("Mcp-Method", "tools/list"),
            ],
        )
        .await;
        assert_eq!(s, StatusCode::OK);
        let phone_names: Vec<&str> = b["result"]["tools"]
            .as_array()
            .unwrap()
            .iter()
            .map(|t| t["name"].as_str().unwrap())
            .collect();
        assert_eq!(phone_names.len(), 10);
        assert!(!phone_names.contains(&"status_set"));
        assert!(!phone_names.contains(&"status_clear"));
        assert!(!phone_names.contains(&"report"));
        assert!(phone_names.contains(&"status_get"));
        assert!(phone_names.contains(&"memory_search"));
        assert!(phone_names.contains(&"notify"));
    }

    #[tokio::test]
    async fn tools_enforce_scope_and_round_trip_memory_notify_status_and_subscriptions() {
        let h = harness().await;
        let dev = machine_token(KEY, "demo-mm").unwrap();
        let other_dev = machine_token(KEY, "demo-server").unwrap();
        let phone = device_upload_token(KEY, "demo-pixel").unwrap();

        // Register a thread owned by demo-mm.
        h.client
            .save_agent(&prism_state::AgentRow {
                thread_id: "thread-mcp".into(),
                kind: "do".into(),
                title: "MCP work".into(),
                target: "demo-mm".into(),
                host: "demo-mm".into(),
                state: "running".into(),
                created_at: NOW,
                updated_at: NOW,
                ..Default::default()
            })
            .await
            .unwrap();

        // Device cannot call status_set or status_clear.
        let (_, b) = post_mcp(
            &h,
            Some(&phone),
            json!({
                "jsonrpc": "2.0", "id": 10, "method": "tools/call",
                "params": {
                    "name": "status_set",
                    "arguments": {"threadId": "thread-mcp", "title": "Spoofed"},
                    "_meta": {"caller": "android"}
                }
            }),
            &[("MCP-Protocol-Version", "2026-07-28")],
        )
        .await;
        let (is_err, _) = tool_json(&b);
        assert!(is_err, "device must not call status_set: {b}");

        // Another dev host cannot set demo-mm's thread status.
        let (_, b) = post_mcp(
            &h,
            Some(&other_dev),
            json!({
                "jsonrpc": "2.0", "id": 11, "method": "tools/call",
                "params": {"name": "status_set", "arguments": {"threadId": "thread-mcp", "title": "Wrong host"}}
            }),
            &[],
        )
        .await;
        assert!(tool_json(&b).0);

        // Owning dev host sets status via summary builder, phone reads it, dev host clears it.
        let (_, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 12, "method": "tools/call",
                "params": {
                    "name": "status_set",
                    "arguments": {
                        "threadId": "thread-mcp",
                        "title": "Building Prism MCP",
                        "progress": 0.5,
                        "steps": [{"label": "Implement", "state": "active"}]
                    }
                }
            }),
            &[],
        )
        .await;
        let (is_err, payload) = tool_json(&b);
        assert!(!is_err, "{payload}");
        assert_eq!(payload["status"]["machine"], "demo-mm");

        let (_, b) = post_mcp(
            &h,
            Some(&phone),
            json!({
                "jsonrpc": "2.0", "id": 13, "method": "tools/call",
                "params": {"name": "status_get", "arguments": {"threadId": "thread-mcp"}}
            }),
            &[],
        )
        .await;
        let (is_err, payload) = tool_json(&b);
        assert!(!is_err, "{payload}");
        assert_eq!(payload["status"]["threadId"], "thread-mcp");

        let (_, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 14, "method": "tools/call",
                "params": {"name": "status_clear", "arguments": {"threadId": "thread-mcp"}}
            }),
            &[],
        )
        .await;
        let (is_err, payload) = tool_json(&b);
        assert!(!is_err, "{payload}");
        assert_eq!(payload["cleared"], true);

        // Notify from dev host and phone.
        let (_, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 20, "method": "tools/call",
                "params": {"name": "notify", "arguments": {"title": "Build done", "body": "All green", "urgency": "ring"}}
            }),
            &[],
        )
        .await;
        let (is_err, payload) = tool_json(&b);
        assert!(!is_err, "{payload}");
        assert_eq!(payload["urgency"], "ring");
        assert_eq!(payload["source"], "demo-mm");

        // Shared memory verify-first round trip across dev host and phone.
        let (_, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 30, "method": "tools/call",
                "params": {"name": "memory_save", "arguments": {"key": "prefs.editor", "content": "Zed", "tags": ["tools"]}}
            }),
            &[],
        )
        .await;
        let (is_err, payload) = tool_json(&b);
        assert!(!is_err, "{payload}");
        assert_eq!(payload["memory"]["version"], 1);

        // Blind overwrite conflicts and returns current.
        let (_, b) = post_mcp(
            &h,
            Some(&phone),
            json!({
                "jsonrpc": "2.0", "id": 31, "method": "tools/call",
                "params": {"name": "memory_save", "arguments": {"key": "prefs.editor", "content": "Neovim"}}
            }),
            &[],
        )
        .await;
        let (is_err, payload) = tool_json(&b);
        assert!(is_err);
        assert_eq!(payload["code"], "conflict");
        assert_eq!(payload["current"]["version"], 1);

        // Update with expectedVersion succeeds and records phone as source.
        let (_, b) = post_mcp(
            &h,
            Some(&phone),
            json!({
                "jsonrpc": "2.0", "id": 32, "method": "tools/call",
                "params": {"name": "memory_save", "arguments": {"key": "prefs.editor", "content": "Zed + Vim", "expectedVersion": 1}}
            }),
            &[],
        )
        .await;
        let (is_err, payload) = tool_json(&b);
        assert!(!is_err, "{payload}");
        assert_eq!(payload["memory"]["version"], 2);
        assert_eq!(payload["memory"]["sourceAgent"], "demo-pixel");

        let (_, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 33, "method": "tools/call",
                "params": {"name": "memory_search", "arguments": {"query": "vim"}}
            }),
            &[],
        )
        .await;
        let (is_err, payload) = tool_json(&b);
        assert!(!is_err, "{payload}");
        assert_eq!(payload["memories"].as_array().unwrap().len(), 1);

        let (_, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 34, "method": "tools/call",
                "params": {"name": "memory_delete", "arguments": {"key": "prefs.editor", "expectedVersion": 2}}
            }),
            &[],
        )
        .await;
        assert!(!tool_json(&b).0);

        // Subscriptions CRUD.
        let (_, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 40, "method": "tools/call",
                "params": {
                    "name": "subscriptions_save",
                    "arguments": {
                        "title": "Check release",
                        "description": "Notify on new tag",
                        "script": "log('tick'); state.seen = true;",
                        "schedule": "*/15 * * * *",
                        "urgency": "normal"
                    }
                }
            }),
            &[],
        )
        .await;
        let (is_err, payload) = tool_json(&b);
        assert!(!is_err, "{payload}");
        let sub_id = payload["subscription"]["id"].as_str().unwrap().to_owned();
        assert_eq!(payload["subscription"]["timezone"], default_timezone());
        assert_eq!(payload["replaced"], false);

        let (_, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 41, "method": "tools/call",
                "params": {"name": "subscriptions_list", "arguments": {}}
            }),
            &[],
        )
        .await;
        let (is_err, payload) = tool_json(&b);
        assert!(!is_err, "{payload}");
        assert_eq!(payload["subscriptions"].as_array().unwrap().len(), 1);

        let (_, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 42, "method": "tools/call",
                "params": {"name": "subscriptions_delete", "arguments": {"id": sub_id}}
            }),
            &[],
        )
        .await;
        let (is_err, payload) = tool_json(&b);
        assert!(!is_err, "{payload}");
        assert_eq!(payload["deleted"], true);

        let _ = h.now;
    }

    #[cfg(feature = "scripts")]
    #[tokio::test]
    async fn subscriptions_test_runs_quickjs_script() {
        let h = harness().await;
        let dev = machine_token(KEY, "demo-mm").unwrap();

        let (_, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 50, "method": "tools/call",
                "params": {
                    "name": "subscriptions_test",
                    "arguments": {
                        "script": "log('hello'); state.count = (state.count || 0) + 1; notify({title: 'Ping', body: 'n=' + state.count});",
                        "state": {"count": 2}
                    }
                }
            }),
            &[],
        )
        .await;
        let (is_err, payload) = tool_json(&b);
        assert!(!is_err, "{payload}");
        assert_eq!(payload["ok"], true);
        assert_eq!(payload["state"]["count"], 3);
        assert_eq!(payload["notifications"][0]["title"], "Ping");
        assert_eq!(payload["notifications"][0]["body"], "n=3");
    }

    #[cfg(feature = "scripts")]
    #[tokio::test]
    async fn agents_preview_and_propose_automations_but_never_approve() {
        let h = harness().await;
        let host = machine_token(KEY, "demo-mm").unwrap();
        let phone = device_upload_token(KEY, "demo-pixel").unwrap();
        let tool = async |token: &str, name: &str, arguments: Value| {
            let body = json!({"jsonrpc": "2.0", "id": 60, "method": "tools/call",
                              "params": {"name": name, "arguments": arguments}});
            tool_json(&post_mcp(&h, Some(token), body, &[]).await.1)
        };
        let script = "for (const i of tools.read('list__items', {list: config.list}).items) \
             propose({key: 'add:' + i, title: 'Add ' + i, tool: 'list__add', arguments: {i}, at: time.after(now, {days: 1})});";
        let fixtures = json!({"tools": {"list__items": [
            {"arguments": {"list": "home"}, "result": {"items": [1, 2]}}, {"error": "no such list"}
        ]}});
        let (err, dry) = tool(&host, "subscriptions_test", json!({
            "script": script, "config": {"list": "home"}, "fixtures": fixtures, "now": 1_800_000_000
        }))
        .await;
        assert!(!err && dry["ok"] == true, "{dry}");
        assert_eq!(dry["actions"].as_array().unwrap().len(), 2);
        assert_eq!(dry["actions"][0]["outcome"], "asks");
        assert_eq!(dry["actions"][0]["at"], 1_800_086_400);
        let (_, dry) = tool(
            &host,
            "subscriptions_test",
            json!({"script": script, "config": {"list": "x"}, "fixtures": fixtures}),
        )
        .await;
        assert!(
            dry["error"].as_str().unwrap().contains("no such list"),
            "{dry}"
        );
        // Without fixtures a script nobody allowed anything reads nothing.
        let (_, dry) = tool(&host, "subscriptions_test", json!({"script": script})).await;
        assert!(
            dry["error"].as_str().unwrap().contains("hasn't allowed"),
            "{dry}"
        );
        let (err, _) = tool(
            &host,
            "subscriptions_test",
            json!({"script": script, "fixtures": {"live": true}}),
        )
        .await;
        assert!(err);

        // Saved with what it asks for: nothing of it is allowed.
        let save = json!({
            "title": "Lists", "script": script, "schedule": "0 8 * * *", "config": {"list": "home"},
            "access": [{"kind": "read", "tool": "list__items"}, {"kind": "apply", "tool": "list__add"}]
        });
        let (err, saved) = tool(&host, "subscriptions_save", save.clone()).await;
        assert!(!err, "{saved}");
        let sub = &saved["subscription"];
        assert_eq!(sub["config"], json!({"list": "home"}));
        assert_eq!(sub["access"].as_array().unwrap().len(), 2);
        assert!(
            sub["access"]
                .as_array()
                .unwrap()
                .iter()
                .all(|a| a["allowed"] == false)
        );
        let mut bad = save.clone();
        bad["access"][0]["allowed"] = json!(true);
        assert!(tool(&host, "subscriptions_save", bad).await.0);

        // Neither a dev host nor the phone's assistant has a tool that
        // approves or allows: that takes the owner's tap (prism-client).
        for token in [&host, &phone] {
            let list = json!({"jsonrpc": "2.0", "id": 61, "method": "tools/list", "params": {}});
            let (_, tools) = post_mcp(&h, Some(token), list, &[]).await;
            let names: Vec<&str> = tools["result"]["tools"]
                .as_array()
                .unwrap()
                .iter()
                .map(|t| t["name"].as_str().unwrap())
                .filter(|n| n.starts_with("subscriptions_"))
                .collect();
            assert_eq!(
                names,
                [
                    "subscriptions_list",
                    "subscriptions_test",
                    "subscriptions_save",
                    "subscriptions_delete"
                ]
            );
        }

        // The saved one, previewed by id, with the owner's opt-in.
        let id = sub["id"].as_str().unwrap().to_string();
        let access: Vec<String> = sub["access"]
            .as_array()
            .unwrap()
            .iter()
            .map(|a| a["id"].as_str().unwrap().into())
            .collect();
        h.client
            .allow_subscription_access(&id, &access, sub["accessDigest"].as_str().unwrap(), 1)
            .await
            .unwrap();
        let (_, dry) = tool(
            &phone,
            "subscriptions_test",
            json!({"id": id, "fixtures": fixtures}),
        )
        .await;
        assert_eq!(dry["actions"][1]["outcome"], "automatic", "{dry}");
        assert!(
            h.client
                .actions_of_subscription(&id)
                .await
                .unwrap()
                .is_empty()
        );
        let (_, listed) = tool(&host, "subscriptions_list", json!({})).await;
        assert_eq!(listed["subscriptions"][0]["access"][0]["allowed"], true);
        assert_eq!(listed["actions"], json!([]));
        // Changed by an agent: the opt-in is gone.
        let mut changed = save;
        (changed["id"], changed["script"]) = (json!(id), json!("notify('x')"));
        let (_, saved) = tool(&host, "subscriptions_save", changed).await;
        assert_eq!(saved["subscription"]["access"][0]["allowed"], false);
        assert_eq!(saved["subscription"]["config"], json!({"list": "home"}));
    }

    #[tokio::test]
    async fn validates_protocol_routing_headers_and_jsonrpc_ids() {
        let h = harness().await;
        let dev = machine_token(KEY, "demo-mm").unwrap();

        // Unsupported MCP-Protocol-Version header is rejected before dispatch.
        let (st, b) = post_mcp(
            &h,
            Some(&dev),
            json!({"jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": {}}),
            &[("MCP-Protocol-Version", "1999-01-01")],
        )
        .await;
        assert_eq!(st, StatusCode::BAD_REQUEST);
        assert_eq!(b["error"]["code"], -32600);

        // Supported MCP-Protocol-Version header succeeds.
        let (st, b) = post_mcp(
            &h,
            Some(&dev),
            json!({"jsonrpc": "2.0", "id": "req-1", "method": "ping", "params": {}}),
            &[
                ("MCP-Protocol-Version", "2026-07-28"),
                ("Mcp-Method", "ping"),
            ],
        )
        .await;
        assert_eq!(st, StatusCode::OK);
        assert_eq!(b["id"], "req-1");

        // Mismatched Mcp-Method header is rejected before dispatch.
        let (st, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 2, "method": "tools/call",
                "params": {"name": "memory_save", "arguments": {"key": "bad.hdr", "content": "nope"}}
            }),
            &[("Mcp-Method", "tools/list")],
        )
        .await;
        assert_eq!(st, StatusCode::BAD_REQUEST);
        assert_eq!(b["error"]["code"], -32600);
        assert!(h.client.get_memory("bad.hdr").await.unwrap().is_none());

        // Mismatched Mcp-Name header on tools/call is rejected without mutating state.
        let (st, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 3, "method": "tools/call",
                "params": {"name": "memory_save", "arguments": {"key": "bad.name", "content": "nope"}}
            }),
            &[("Mcp-Method", "tools/call"), ("Mcp-Name", "memory_get")],
        )
        .await;
        assert_eq!(st, StatusCode::BAD_REQUEST);
        assert_eq!(b["error"]["code"], -32600);
        assert!(h.client.get_memory("bad.name").await.unwrap().is_none());

        // Mcp-Name on a non-tools/call method is rejected.
        let (st, b) = post_mcp(
            &h,
            Some(&dev),
            json!({"jsonrpc": "2.0", "id": 4, "method": "tools/list", "params": {}}),
            &[("Mcp-Method", "tools/list"), ("Mcp-Name", "memory_get")],
        )
        .await;
        assert_eq!(st, StatusCode::BAD_REQUEST);
        assert_eq!(b["error"]["code"], -32600);

        // Invalid JSON-RPC IDs (null, bool, object, array, float) are rejected before dispatch.
        for bad_id in [json!(null), json!(true), json!({}), json!([]), json!(1.5)] {
            let (st, b) = post_mcp(
                &h,
                Some(&dev),
                json!({
                    "jsonrpc": "2.0", "id": bad_id, "method": "tools/call",
                    "params": {"name": "memory_save", "arguments": {"key": "bad.id", "content": "nope"}}
                }),
                &[],
            )
            .await;
            assert_eq!(st, StatusCode::BAD_REQUEST, "id={bad_id}");
            assert_eq!(b["error"]["code"], -32600);
            assert_eq!(b["id"], Value::Null);
        }
        assert!(h.client.get_memory("bad.id").await.unwrap().is_none());

        // Repeated MCP-Protocol-Version, Mcp-Method, or Mcp-Name headers are rejected before dispatch.
        let (st, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 5, "method": "tools/call",
                "params": {"name": "memory_save", "arguments": {"key": "dup.hdr", "content": "nope"}}
            }),
            &[
                ("MCP-Protocol-Version", "2026-07-28"),
                ("MCP-Protocol-Version", "1999-01-01"),
            ],
        )
        .await;
        assert_eq!(st, StatusCode::BAD_REQUEST);
        assert_eq!(b["error"]["code"], -32600);
        let (st, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 6, "method": "tools/call",
                "params": {"name": "memory_save", "arguments": {"key": "dup.hdr", "content": "nope"}}
            }),
            &[("Mcp-Method", "tools/call"), ("Mcp-Method", "tools/list")],
        )
        .await;
        assert_eq!(st, StatusCode::BAD_REQUEST);
        assert_eq!(b["error"]["code"], -32600);
        let (st, b) = post_mcp(
            &h,
            Some(&dev),
            json!({
                "jsonrpc": "2.0", "id": 7, "method": "tools/call",
                "params": {"name": "memory_save", "arguments": {"key": "dup.hdr", "content": "nope"}}
            }),
            &[
                ("Mcp-Method", "tools/call"),
                ("Mcp-Name", "memory_save"),
                ("Mcp-Name", "memory_get"),
            ],
        )
        .await;
        assert_eq!(st, StatusCode::BAD_REQUEST);
        assert_eq!(b["error"]["code"], -32600);
        assert!(h.client.get_memory("dup.hdr").await.unwrap().is_none());

        // Request-shaped notification (with an id) gets a JSON-RPC error echoing id, not empty 202.
        let (st, b) = post_mcp(
            &h,
            Some(&dev),
            json!({"jsonrpc": "2.0", "id": 8, "method": "notifications/initialized"}),
            &[("MCP-Protocol-Version", "2025-11-25")],
        )
        .await;
        assert_eq!(st, StatusCode::BAD_REQUEST);
        assert_eq!(b["id"], 8);
        assert_eq!(b["error"]["code"], -32600);

        // Valid notification (no id) still answers empty HTTP 202.
        let (st, b) = post_mcp(
            &h,
            Some(&dev),
            json!({"jsonrpc": "2.0", "method": "notifications/initialized"}),
            &[("MCP-Protocol-Version", "2025-11-25")],
        )
        .await;
        assert_eq!(st, StatusCode::ACCEPTED);
        assert_eq!(b, Value::Null);
    }
}
