//! What a T3 thread publishes through the Prism SDK (docs/prism-sdk.md),
//! on the dev hosts' `prism host` and the workers, with the dev host's
//! machine token (`SurfacePermission::DevHost`):
//!
//! - `PUT /v1/threads/{id}/status` `{surface}`: the thread's own status, an
//!   A2UI v1.0 surface in Prism's catalog, display-only
//!   ([`validate_surface`]). The apps show it on the agent's activity
//!   (`GET /v1/agents/{id}/activity`, `statusSurface`). `GET` reads it back,
//!   `DELETE` clears it. Only the host that runs the thread may change it.
//! - `POST /v1/outbound-messages` `{to, text, network?, threadId?,
//!   requestId?}`: a message to send as the owner. It waits for the owner's
//!   signed approval (an `approvals` row `message:<id>`, answered like T3's:
//!   [`answer_message_approval`]); then the phone sends it with its Matrix
//!   session and records the outcome (rocky-prism-ffi's
//!   `/v1/outbound-messages/deliverable`). `GET /v1/outbound-messages/{id}`
//!   says how far it got.

use crate::admin::error;
use crate::approvals::{ApprovalDetail, ApprovalOption, ApprovalThread, ApprovalView};
use crate::authorize::MachineIdentity;
use crate::http::AppState;
use crate::push::Pusher;
use axum::{
    Extension, Json,
    body::Bytes,
    extract::{Path, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use rocky_prism::{
    AGENT_STATUS_MAX_BYTES, AGENT_STATUS_THREAD_MAX, AgentStatusRow, ApprovalRow,
    MESSAGE_APPROVAL_SECS, MESSAGE_NETWORKS, MESSAGE_TEXT_MAX_CHARS, MESSAGE_TO_MAX_CHARS,
    Notification, OutboundMessageRow, PrismClient, PrismError, sha256_hex, truncate,
};
use serde::Deserialize;
use serde_json::{Map, Value, json};
use std::collections::{HashMap, HashSet};

/// What every thread Prism starts is told about the SDK, after the first
/// line of its prompt (crate::agents, crate::t3::T3Hub::agent_prompt).
pub const SDK_PROMPT_NOTE: &str = "The owner follows you on their phone. Publish your status there with the Prism SDK \
(`import { prism } from \"@prism/sdk\"` in a Bun script): call `prism.status.set(surface)` with an A2UI surface \
(progress, metrics, a checklist, text) when you start, and again whenever your task or progress changes. \
`prism.messages.send({ to, text })` sends a message as the owner once they approve it. \
`prism.docs.search(\"status\")` explains both.";

/// Prism's A2UI catalog (android/…/assistant/core/PrismCatalog.kt).
pub const PRISM_CATALOG_ID: &str = "https://prism.quickme.at/a2ui/catalog/v1";
/// The most components a status surface may have.
pub const MAX_STATUS_COMPONENTS: usize = 100;
/// A component's or the surface's ID at most, in bytes.
const MAX_ID_BYTES: usize = 128;

/// What a property of a status component takes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Kind {
    /// A string, number or boolean literal, or a binding.
    DynString,
    /// A number literal or a binding.
    DynNumber,
    /// A string or number literal, or a binding.
    DynScalar,
    /// Anything; an object in it must be a valid binding.
    DynAny,
    Number,
    Enum(&'static [&'static str]),
    Icon,
    Component,
    Children,
    Tabs,
    Checklist,
}

struct Prop {
    name: &'static str,
    kind: Kind,
    required: bool,
}

const fn p(name: &'static str, kind: Kind) -> Prop {
    Prop {
        name,
        kind,
        required: false,
    }
}

const fn req(name: &'static str, kind: Kind) -> Prop {
    Prop {
        name,
        kind,
        required: true,
    }
}

const JUSTIFY: &[&str] = &[
    "start",
    "center",
    "end",
    "spaceBetween",
    "spaceAround",
    "spaceEvenly",
    "stretch",
];
const ALIGN: &[&str] = &["start", "center", "end", "stretch"];
/// Where a checklist item stands.
pub const CHECKLIST_STATES: &[&str] = &["pending", "active", "done", "failed", "skipped"];
/// How a metric reads.
pub const METRIC_TONES: &[&str] = &["neutral", "good", "warning", "bad"];

const ICONS: &[&str] = &[
    "accountCircle",
    "add",
    "arrowBack",
    "arrowForward",
    "attachFile",
    "calendarToday",
    "call",
    "camera",
    "check",
    "close",
    "delete",
    "download",
    "edit",
    "error",
    "event",
    "fastForward",
    "favorite",
    "favoriteOff",
    "folder",
    "help",
    "home",
    "info",
    "locationOn",
    "lock",
    "lockOpen",
    "mail",
    "menu",
    "moreHoriz",
    "moreVert",
    "notifications",
    "notificationsOff",
    "pause",
    "payment",
    "person",
    "phone",
    "photo",
    "play",
    "print",
    "refresh",
    "rewind",
    "search",
    "send",
    "settings",
    "share",
    "shoppingCart",
    "skipNext",
    "skipPrevious",
    "star",
    "starHalf",
    "starOff",
    "stop",
    "upload",
    "visibility",
    "visibilityOff",
    "volumeDown",
    "volumeMute",
    "volumeOff",
    "volumeUp",
    "warning",
];

/// The functions a binding may call: those that only compute
/// (PrismCatalog.FUNCTIONS). Nothing in a status surface acts.
const FUNCTIONS: &[&str] = &[
    "required",
    "regex",
    "length",
    "numeric",
    "email",
    "formatString",
    "formatNumber",
    "formatCurrency",
    "formatDate",
    "pluralize",
    "and",
    "or",
    "not",
];

/// The components a status surface may use: the basic catalog's that only
/// show something, and the status components (`Progress`, `Metric`,
/// `Checklist`). No Button, input, Modal or card with buttons: a status
/// never asks the owner to act, and nothing in it runs a tool.
fn spec(component: &str) -> Option<&'static [Prop]> {
    use Kind::*;
    Some(match component {
        "Text" => {
            const {
                &[
                    req("text", DynString),
                    p(
                        "variant",
                        Enum(&["h1", "h2", "h3", "h4", "h5", "caption", "body"]),
                    ),
                ]
            }
        }
        "Image" => {
            const {
                &[
                    req("url", DynString),
                    p("description", DynString),
                    p(
                        "fit",
                        Enum(&["contain", "cover", "fill", "none", "scaleDown"]),
                    ),
                    p(
                        "variant",
                        Enum(&[
                            "icon",
                            "avatar",
                            "smallFeature",
                            "mediumFeature",
                            "largeFeature",
                            "header",
                        ]),
                    ),
                ]
            }
        }
        "Icon" => const { &[req("name", Icon)] },
        "Row" | "Column" => {
            const {
                &[
                    req("children", Children),
                    p("justify", Enum(JUSTIFY)),
                    p("align", Enum(ALIGN)),
                ]
            }
        }
        "List" => {
            const {
                &[
                    req("children", Children),
                    p("direction", Enum(&["vertical", "horizontal"])),
                    p("align", Enum(ALIGN)),
                ]
            }
        }
        "Card" => const { &[req("child", Component)] },
        "Tabs" => const { &[req("tabs", Tabs)] },
        "Divider" => const { &[p("axis", Enum(&["horizontal", "vertical"]))] },
        // How far along: `value` from 0 to 1, none while it can't tell.
        "Progress" => const { &[p("value", DynNumber), p("label", DynString)] },
        // One figure, a tile: "Tests 412/415", "Coverage 81 %".
        "Metric" => {
            const {
                &[
                    req("label", DynString),
                    req("value", DynScalar),
                    p("unit", DynString),
                    p("caption", DynString),
                    p("tone", Enum(METRIC_TONES)),
                ]
            }
        }
        // Steps with where each stands.
        "Checklist" => const { &[p("title", DynString), req("items", Checklist)] },
        _ => return None,
    })
}

const COMPONENTS: &[&str] = &[
    "Text",
    "Image",
    "Icon",
    "Row",
    "Column",
    "List",
    "Card",
    "Tabs",
    "Divider",
    "Progress",
    "Metric",
    "Checklist",
];

/// Properties every component takes.
fn common(name: &str) -> Option<Kind> {
    match name {
        "weight" => Some(Kind::Number),
        "@accessibility" | "accessibility" => Some(Kind::DynAny),
        _ => None,
    }
}

struct Checker<'a> {
    ids: &'a HashSet<String>,
    errors: Vec<String>,
    refs: Vec<String>,
}

impl Checker<'_> {
    fn bad(&mut self, at: &str, what: &str, v: &Value) {
        let mut got = v.to_string();
        got.truncate(80);
        self.errors.push(format!("{at} must be {what} (got {got})"));
    }

    /// Whether `v` is a binding (`{"@path"}` or `{"@call"}`), checking it.
    fn binding(&mut self, v: &Value, at: &str) -> bool {
        let Some(o) = v.as_object() else {
            return false;
        };
        if let Some(path) = o.get("@path") {
            if !path
                .as_str()
                .is_some_and(|p| p.is_empty() || p.starts_with('/'))
            {
                self.errors.push(format!(
                    "{at}: \"@path\" must be a JSON Pointer such as \"/done\""
                ));
            }
            return true;
        }
        if let Some(call) = o.get("@call") {
            if !call.as_str().is_some_and(|c| FUNCTIONS.contains(&c)) {
                self.errors.push(format!(
                    "{at}: \"@call\" must be one of {} (got {call})",
                    FUNCTIONS.join(", ")
                ));
            }
            if let Some(args) = o.get("args") {
                self.any(args, &format!("{at}.args"));
            }
            return true;
        }
        if o.contains_key("path") || o.contains_key("call") {
            self.errors.push(format!(
                "{at}: A2UI v1.0 binds with {{\"@path\": …}} and calls with {{\"@call\": …}}"
            ));
            return true;
        }
        false
    }

    fn any(&mut self, v: &Value, at: &str) {
        match v {
            Value::Object(o) => {
                if !self.binding(v, at) {
                    for (k, inner) in o {
                        self.any(inner, &format!("{at}.{k}"));
                    }
                }
            }
            Value::Array(a) => {
                for (i, inner) in a.iter().enumerate() {
                    self.any(inner, &format!("{at}[{i}]"));
                }
            }
            _ => {}
        }
    }

    fn reference(&mut self, v: &Value, at: &str) {
        match v.as_str() {
            Some(id) => {
                if !self.ids.contains(id) {
                    self.errors
                        .push(format!("{at} refers to \"{id}\", which no component has"));
                }
                self.refs.push(id.to_owned());
            }
            None => self.bad(at, "a component's id", v),
        }
    }

    fn check(&mut self, kind: Kind, v: &Value, at: &str) {
        match kind {
            Kind::DynString => {
                if !(v.is_string() || v.is_number() || v.is_boolean()) && !self.binding(v, at) {
                    self.bad(at, "a string or a binding {\"@path\": \"/…\"}", v);
                }
            }
            Kind::DynNumber => {
                if !v.is_number() && !self.binding(v, at) {
                    self.bad(at, "a number or a binding", v);
                }
            }
            Kind::DynScalar => {
                if !(v.is_string() || v.is_number()) && !self.binding(v, at) {
                    self.bad(at, "a string, a number or a binding", v);
                }
            }
            Kind::DynAny => self.any(v, at),
            Kind::Number => {
                if !v.as_f64().is_some_and(f64::is_finite) {
                    self.bad(at, "a finite number", v);
                }
            }
            Kind::Enum(values) => {
                if !v.as_str().is_some_and(|s| values.contains(&s)) {
                    self.bad(at, &format!("one of {}", values.join(", ")), v);
                }
            }
            Kind::Icon => match v.as_str() {
                Some(name) if ICONS.contains(&name) => {}
                Some(_) => self.bad(at, "one of the built-in icons", v),
                None if self.binding(v, at) => {}
                None => self.bad(at, "an icon's name", v),
            },
            Kind::Component => self.reference(v, at),
            Kind::Children => match v {
                Value::Array(list) => {
                    for (i, child) in list.iter().enumerate() {
                        self.reference(child, &format!("{at}[{i}]"));
                    }
                }
                Value::Object(o) => {
                    self.reference(
                        o.get("componentId").unwrap_or(&Value::Null),
                        &format!("{at}.componentId"),
                    );
                    if !o.get("path").is_some_and(Value::is_string) {
                        self.errors.push(format!(
                            "{at}, a template, needs \"path\": the data-model list it repeats for"
                        ));
                    }
                }
                _ => self.bad(
                    at,
                    "a list of component ids or a template {\"componentId\", \"path\"}",
                    v,
                ),
            },
            Kind::Tabs => match v.as_array() {
                Some(tabs) => {
                    for (i, tab) in tabs.iter().enumerate() {
                        let at = format!("{at}[{i}]");
                        match tab.as_object() {
                            Some(t) if t.contains_key("title") => {
                                self.check(Kind::DynString, &t["title"], &format!("{at}.title"));
                                self.reference(
                                    t.get("child").unwrap_or(&Value::Null),
                                    &format!("{at}.child"),
                                );
                            }
                            _ => self.bad(&at, "{\"title\": …, \"child\": \"id\"}", tab),
                        }
                    }
                }
                None => self.bad(at, "a list of {\"title\", \"child\"}", v),
            },
            Kind::Checklist => match v {
                Value::Array(items) => {
                    for (i, item) in items.iter().enumerate() {
                        let at = format!("{at}[{i}]");
                        let Some(o) = item.as_object() else {
                            self.bad(&at, "{\"label\": …, \"state\": \"done\"}", item);
                            continue;
                        };
                        for key in o.keys() {
                            if key != "label" && key != "state" {
                                self.errors.push(format!(
                                    "{at} has no \"{key}\"; an item is {{label, state}}"
                                ));
                            }
                        }
                        match o.get("label") {
                            Some(label) => {
                                self.check(Kind::DynString, label, &format!("{at}.label"))
                            }
                            None => self.errors.push(format!("{at} needs a \"label\"")),
                        }
                        match o.get("state") {
                            Some(state) if !self.binding(state, &format!("{at}.state")) => self
                                .check(Kind::Enum(CHECKLIST_STATES), state, &format!("{at}.state")),
                            Some(_) => {}
                            None => self.errors.push(format!(
                                "{at} needs a \"state\": {}",
                                CHECKLIST_STATES.join(", ")
                            )),
                        }
                    }
                }
                _ if self.binding(v, at) => {}
                _ => self.bad(at, "a list of {label, state} or a binding", v),
            },
        }
    }
}

fn cycle(edges: &HashMap<String, Vec<String>>) -> Option<Vec<String>> {
    fn visit(
        n: &str,
        edges: &HashMap<String, Vec<String>>,
        state: &mut HashMap<String, u8>,
        stack: &mut Vec<String>,
    ) -> Option<Vec<String>> {
        match state.get(n) {
            Some(1) => {
                let start = stack.iter().position(|s| s == n).unwrap_or(0);
                let mut found = stack[start..].to_vec();
                found.push(n.to_owned());
                return Some(found);
            }
            Some(2) => return None,
            _ => {}
        }
        state.insert(n.to_owned(), 1);
        stack.push(n.to_owned());
        for m in edges.get(n).into_iter().flatten() {
            if let Some(found) = visit(m, edges, state, stack) {
                return Some(found);
            }
        }
        stack.pop();
        state.insert(n.to_owned(), 2);
        None
    }
    let mut state = HashMap::new();
    let mut keys: Vec<&String> = edges.keys().collect();
    keys.sort();
    for n in keys {
        if let Some(found) = visit(n, edges, &mut state, &mut Vec::new()) {
            return Some(found);
        }
    }
    None
}

/// Checks a status surface, `{surfaceId, catalogId?, components,
/// dataModel?}` (A2UI v1.0 `createSurface`), and returns it as stored
/// (`catalogId` and `dataModel` filled in), or what is wrong with it, as
/// the agent can fix it.
pub fn validate_surface(surface: &Value) -> Result<Value, Vec<String>> {
    let Some(o) = surface.as_object() else {
        return Err(vec![
            "the surface must be an object {surfaceId, catalogId, components, dataModel}".into(),
        ]);
    };
    let mut errors = Vec::new();
    for key in o.keys() {
        if !matches!(
            key.as_str(),
            "surfaceId" | "catalogId" | "components" | "dataModel"
        ) {
            errors.push(match key.as_str() {
                "sendDataModel" => {
                    "\"sendDataModel\" is not allowed: a status surface only shows".to_owned()
                }
                _ => format!(
                    "the surface has no \"{key}\"; it takes surfaceId, catalogId, components and dataModel"
                ),
            });
        }
    }
    let surface_id = o.get("surfaceId").and_then(Value::as_str).unwrap_or("");
    if surface_id.trim().is_empty() || surface_id.len() > MAX_ID_BYTES {
        errors.push(format!(
            "\"surfaceId\" must be a non-empty string of at most {MAX_ID_BYTES} bytes"
        ));
    }
    let catalog = match o.get("catalogId") {
        None => PRISM_CATALOG_ID,
        Some(v) => v.as_str().unwrap_or(""),
    };
    if catalog != PRISM_CATALOG_ID {
        errors.push(format!("\"catalogId\" must be \"{PRISM_CATALOG_ID}\""));
    }
    let data_model = o
        .get("dataModel")
        .cloned()
        .unwrap_or_else(|| Value::Object(Map::new()));
    if !data_model.is_object() {
        errors.push("\"dataModel\" must be an object".into());
    }
    let empty = Vec::new();
    let components = match o.get("components") {
        Some(Value::Array(list)) => list,
        _ => {
            errors.push("\"components\" must be a list".into());
            &empty
        }
    };
    if components.is_empty() {
        errors.push("the surface has no components; one must have the id \"root\"".into());
    }
    if components.len() > MAX_STATUS_COMPONENTS {
        errors.push(format!(
            "too many components ({}, at most {MAX_STATUS_COMPONENTS})",
            components.len()
        ));
    }
    let mut ids = HashSet::new();
    for (i, c) in components.iter().enumerate() {
        match c.get("id").and_then(Value::as_str) {
            Some(id) if !id.trim().is_empty() && id.len() <= MAX_ID_BYTES => {
                if !ids.insert(id.to_owned()) {
                    errors.push(format!("two components have the id \"{id}\""));
                }
            }
            _ => errors.push(format!("components[{i}] needs an \"id\"")),
        }
    }
    if !components.is_empty() && !ids.contains("root") {
        errors.push("no component has the id \"root\", which is the one drawn".into());
    }
    let mut edges = HashMap::new();
    for (i, c) in components.iter().enumerate() {
        let Some(c) = c.as_object() else {
            errors.push(format!("components[{i}] must be an object"));
            continue;
        };
        let Some(id) = c.get("id").and_then(Value::as_str) else {
            continue;
        };
        let kind = c.get("component").and_then(Value::as_str);
        let Some(props) = kind.and_then(spec) else {
            errors.push(match kind {
                None => format!("\"{id}\" has no \"component\" type"),
                Some(other) => format!(
                    "\"{id}\": \"{other}\" can't be in a status surface; use {}",
                    COMPONENTS.join(", ")
                ),
            });
            continue;
        };
        let kind = kind.unwrap_or_default();
        let mut checker = Checker {
            ids: &ids,
            errors: Vec::new(),
            refs: Vec::new(),
        };
        for (key, v) in c {
            if matches!(
                key.as_str(),
                "id" | "component" | "@catalogId" | "@metadata"
            ) {
                continue;
            }
            let at = format!("\"{id}\".{key}");
            if let Some(prop) = props.iter().find(|p| p.name == key) {
                checker.check(prop.kind, v, &at);
            } else if let Some(common) = common(key) {
                checker.check(common, v, &at);
            } else if matches!(key.as_str(), "action" | "checks" | "@checks") {
                checker.errors.push(format!(
                    "\"{id}\" ({kind}): \"{key}\" is not allowed; a status surface only shows"
                ));
            } else {
                let names: Vec<&str> = props.iter().map(|p| p.name).collect();
                checker.errors.push(format!(
                    "\"{id}\" ({kind}) has no property \"{key}\"; it takes {}",
                    names.join(", ")
                ));
            }
        }
        for prop in props.iter().filter(|p| p.required) {
            if !c.contains_key(prop.name) {
                checker
                    .errors
                    .push(format!("\"{id}\" ({kind}) needs \"{}\"", prop.name));
            }
        }
        if kind == "Progress"
            && let Some(v) = c.get("value").and_then(Value::as_f64)
            && !(0.0..=1.0).contains(&v)
        {
            checker
                .errors
                .push(format!("\"{id}\" (Progress): value must be from 0 to 1"));
        }
        errors.append(&mut checker.errors);
        edges.insert(id.to_owned(), checker.refs);
    }
    if let Some(found) = cycle(&edges) {
        errors.push(format!(
            "components refer to each other in a circle: {}",
            found.join(" → ")
        ));
    }
    let stored = json!({
        "surfaceId": surface_id,
        "catalogId": PRISM_CATALOG_ID,
        "components": components,
        "dataModel": data_model,
    });
    let size = stored.to_string().len();
    if size > AGENT_STATUS_MAX_BYTES {
        errors.push(format!(
            "the surface is {size} bytes; it may have at most {AGENT_STATUS_MAX_BYTES}"
        ));
    }
    let mut seen = HashSet::new();
    errors.retain(|e| seen.insert(e.clone()));
    if errors.is_empty() {
        Ok(stored)
    } else {
        Err(errors)
    }
}

fn invalid(message: impl Into<String>) -> Response {
    error(StatusCode::BAD_REQUEST, message, "invalid")
}

fn storage(err: PrismError) -> Response {
    match err {
        PrismError::InvalidInput(m) => invalid(m),
        PrismError::Conflict(m) => error(StatusCode::CONFLICT, m, "conflict"),
        PrismError::NotFound => error(StatusCode::NOT_FOUND, "Not found.", "not_found"),
        other => {
            eprintln!("prism-worker: SDK storage failed: {other}");
            error(
                StatusCode::SERVICE_UNAVAILABLE,
                "Prism's storage is unavailable; try again.",
                "unavailable",
            )
        }
    }
}

fn valid_thread_id(id: &str) -> bool {
    !id.trim().is_empty()
        && id.len() <= AGENT_STATUS_THREAD_MAX
        && !id.chars().any(char::is_control)
}

/// What Prism knows of a T3 thread: the machine that runs it, its T3
/// environment and its title, from T3's scans (`running_threads`), else
/// from Prism's agents. None: Prism hasn't seen it.
pub(crate) struct KnownThread {
    pub host: String,
    pub environment_id: String,
    pub title: String,
}

pub(crate) async fn known_thread(
    state: &AppState,
    id: &str,
) -> Result<Option<KnownThread>, PrismError> {
    let client = &state.client;
    if let Some(t) = client
        .list_running_thread_rows()
        .await?
        .into_iter()
        .find(|t| t.thread_id == id)
    {
        return Ok(Some(KnownThread {
            host: t.host,
            environment_id: t.environment_id,
            title: t.title,
        }));
    }
    let Some(agent) = client.get_agent(id).await? else {
        return Ok(None);
    };
    let host = if !agent.host.is_empty() {
        agent.host
    } else if agent.target != crate::config::CLUSTER_TARGET && !agent.target.is_empty() {
        agent.target
    } else {
        state.cfg.cluster_machine.clone()
    };
    let environment = crate::threads::environment_from_link(&agent.link);
    Ok(Some(KnownThread {
        host,
        environment_id: if environment.is_empty() {
            agent.environment_id
        } else {
            environment
        },
        title: agent.title,
    }))
}

/// Refuses a thread that runs on another host than `machine`.
#[allow(clippy::result_large_err)]
async fn check_owner(state: &AppState, id: &str, machine: &str) -> Result<(), Response> {
    match known_thread(state, id).await {
        Ok(Some(t)) if !t.host.is_empty() && t.host != machine => Err(error(
            StatusCode::FORBIDDEN,
            format!(
                "Thread {id} runs on {}, not {machine}: only its own host may publish its status.",
                t.host
            ),
            "forbidden",
        )),
        Ok(_) => Ok(()),
        Err(e) => Err(storage(e)),
    }
}

fn status_json(row: &AgentStatusRow) -> Value {
    json!({
        "threadId": row.thread_id,
        "machine": row.machine,
        "surface": serde_json::from_str::<Value>(&row.surface_json).unwrap_or(Value::Null),
        "updatedAt": row.updated_at,
    })
}

pub(crate) async fn put_status(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Path(id): Path<String>,
    body: Bytes,
) -> Response {
    if !valid_thread_id(&id) {
        return invalid("Invalid thread ID.");
    }
    let body: Value = match serde_json::from_slice(&body) {
        Ok(v) => v,
        Err(e) => return invalid(format!("invalid JSON: {e}")),
    };
    let Some(surface) = body.get("surface") else {
        return invalid("Send {\"surface\": {surfaceId, catalogId, components, dataModel}}.");
    };
    let surface = match validate_surface(surface) {
        Ok(s) => s,
        Err(problems) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({
                    "error": format!("The status surface is invalid: {}", problems.join("; ")),
                    "code": "invalid",
                    "problems": problems,
                })),
            )
                .into_response();
        }
    };
    if let Err(refused) = check_owner(&state, &id, &machine).await {
        return refused;
    }
    let row = AgentStatusRow {
        thread_id: id,
        machine,
        surface_json: surface.to_string(),
        updated_at: (state.now_fn)(),
    };
    match state.client.set_agent_status(&row).await {
        Ok(()) => Json(json!({"status": status_json(&row)})).into_response(),
        Err(e) => storage(e),
    }
}

pub(crate) async fn get_status(State(state): State<AppState>, Path(id): Path<String>) -> Response {
    match state.client.get_agent_status(&id).await {
        Ok(Some(row)) => Json(json!({"status": status_json(&row)})).into_response(),
        Ok(None) => error(
            StatusCode::NOT_FOUND,
            "This thread has published no status.",
            "not_found",
        ),
        Err(e) => storage(e),
    }
}

pub(crate) async fn delete_status(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Path(id): Path<String>,
) -> Response {
    if !valid_thread_id(&id) {
        return invalid("Invalid thread ID.");
    }
    if let Err(refused) = check_owner(&state, &id, &machine).await {
        return refused;
    }
    match state.client.clear_agent_status(&id).await {
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(e) => storage(e),
    }
}

// --- Outbound messages -------------------------------------------------------

/// The approval that asks the owner about message `id`.
pub(crate) const MESSAGE_APPROVAL_PREFIX: &str = "message:";
/// Whose approvals these are (`approvals.machine`): never a T3 machine, so
/// T3's approval scans leave them alone.
const MESSAGE_APPROVAL_MACHINE_PREFIX: &str = "sdk:";

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct SendMessage {
    to: String,
    text: String,
    #[serde(default)]
    network: Option<String>,
    #[serde(default)]
    thread_id: Option<String>,
    #[serde(default)]
    request_id: Option<String>,
}

pub fn message_json(m: &OutboundMessageRow, now: i64) -> Value {
    let mut v = json!({
        "id": m.message_id,
        "network": m.network,
        "to": m.recipient,
        "text": m.text,
        "state": m.state_at(now),
        "threadId": m.thread_id,
        "machine": m.machine,
        "createdAt": m.created_at,
        "updatedAt": m.updated_at,
        "expiresAt": m.expires_at,
    });
    for (key, value) in [
        ("decidedBy", &m.decided_by),
        ("deliveredBy", &m.delivered_by),
        ("room", &m.room),
        ("eventId", &m.event_id),
        ("error", &m.error),
    ] {
        if !value.is_empty() {
            v[key] = json!(value);
        }
    }
    v
}

/// What the owner sees and signs for message `m`.
fn message_approval(m: &OutboundMessageRow, thread: Option<&KnownThread>) -> ApprovalView {
    let network = if m.network == "matrix" {
        "Matrix"
    } else {
        m.network.as_str()
    };
    let mut asked_by = m.machine.clone();
    if let Some(t) = thread.filter(|t| !t.title.is_empty()) {
        asked_by = format!("{} on {}", t.title, m.machine);
    }
    ApprovalView {
        id: m.approval_id.clone(),
        title: truncate(&format!("Send a {network} message to {}", m.recipient), 200),
        source: format!("An agent on {}", m.machine),
        requested_at: m.created_at,
        expires_at: m.expires_at,
        summary: truncate(&m.text, 300),
        details: vec![
            ApprovalDetail {
                label: "To".into(),
                value: m.recipient.clone(),
                code: false,
            },
            ApprovalDetail {
                label: "Message".into(),
                value: m.text.clone(),
                code: false,
            },
            ApprovalDetail {
                label: "Asked by".into(),
                value: asked_by,
                code: false,
            },
            ApprovalDetail {
                label: "Sent as".into(),
                value: format!("You, from your phone's {network} account, once you approve"),
                code: false,
            },
        ],
        thread: thread
            .filter(|t| !t.environment_id.is_empty() && !m.thread_id.is_empty())
            .map(|t| ApprovalThread {
                environment_id: t.environment_id.clone(),
                thread_id: m.thread_id.clone(),
                title: (!t.title.is_empty()).then(|| t.title.clone()),
            }),
        options: vec![
            ApprovalOption {
                decision: "accept".into(),
                label: "Send".into(),
                warning: String::new(),
            },
            ApprovalOption {
                decision: "decline".into(),
                label: "Don't send".into(),
                warning: String::new(),
            },
        ],
        decision: "accept".into(),
    }
}

pub(crate) async fn post_message(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    body: Bytes,
) -> Response {
    let req: SendMessage = match serde_json::from_slice(&body) {
        Ok(r) => r,
        Err(e) => return invalid(format!("invalid request: {e}")),
    };
    let to = req.to.trim();
    let text = req.text.trim();
    if to.is_empty() || to.chars().count() > MESSAGE_TO_MAX_CHARS {
        return invalid(format!(
            "Say whom to send it to (\"to\": a contact's or room's name, or a room ID; at most {MESSAGE_TO_MAX_CHARS} characters)."
        ));
    }
    if text.is_empty() || text.chars().count() > MESSAGE_TEXT_MAX_CHARS {
        return invalid(format!(
            "\"text\" must hold 1 to {MESSAGE_TEXT_MAX_CHARS} characters."
        ));
    }
    let network = req
        .network
        .as_deref()
        .map(str::trim)
        .filter(|n| !n.is_empty())
        .unwrap_or("matrix")
        .to_ascii_lowercase();
    if !MESSAGE_NETWORKS.contains(&network.as_str()) {
        return invalid(format!(
            "Messages go over {} only.",
            MESSAGE_NETWORKS.join(", ")
        ));
    }
    let thread_id = req
        .thread_id
        .as_deref()
        .map(str::trim)
        .unwrap_or("")
        .to_owned();
    if !thread_id.is_empty() && !valid_thread_id(&thread_id) {
        return invalid("Invalid thread ID.");
    }
    let request_id = req.request_id.as_deref().map(str::trim).unwrap_or("");
    if request_id.len() > 200 {
        return invalid("requestId is too long.");
    }
    let now = (state.now_fn)();
    let seed = if request_id.is_empty() {
        format!("{machine}\0{thread_id}\0{to}\0{text}\0{now}")
    } else {
        format!("{machine}\0{request_id}")
    };
    let message_id = format!("msg-{}", &sha256_hex(&seed)[..24]);
    let thread = if thread_id.is_empty() {
        None
    } else {
        match known_thread(&state, &thread_id).await {
            Ok(t) => t,
            Err(e) => return storage(e),
        }
    };
    let row = OutboundMessageRow {
        message_id: message_id.clone(),
        machine: machine.clone(),
        thread_id: thread_id.clone(),
        network,
        recipient: to.to_owned(),
        text: text.to_owned(),
        approval_id: format!("{MESSAGE_APPROVAL_PREFIX}{message_id}"),
        created_at: now,
        updated_at: now,
        expires_at: now + MESSAGE_APPROVAL_SECS,
        ..OutboundMessageRow::default()
    };
    let (stored, created) = match state.client.create_outbound_message(&row).await {
        Ok(r) => r,
        Err(e) => return storage(e),
    };
    if created && let Err(e) = ask_owner(&state.client, &stored, thread.as_ref(), now).await {
        return storage(e);
    }
    (
        StatusCode::ACCEPTED,
        Json(json!({"message": message_json(&stored, now)})),
    )
        .into_response()
}

/// Opens the approval for `m` and wakes the owner's phone for it.
async fn ask_owner(
    client: &PrismClient,
    m: &OutboundMessageRow,
    thread: Option<&KnownThread>,
    now: i64,
) -> Result<(), PrismError> {
    let view = message_approval(m, thread);
    let payload = serde_json::to_string(&view).map_err(|e| PrismError::Storage(e.to_string()))?;
    let opened = client
        .upsert_open_approval(&ApprovalRow {
            approval_id: m.approval_id.clone(),
            machine: format!("{MESSAGE_APPROVAL_MACHINE_PREFIX}{}", m.machine),
            thread_id: m.thread_id.clone(),
            request_id: m.message_id.clone(),
            payload,
            state: "open".into(),
            created_at: now,
            updated_at: now,
        })
        .await?;
    if opened {
        // The leader posts it (crate::push), after checking it is still open.
        client
            .queue_push(
                &Notification {
                    kind: "approval.pending".into(),
                    key: format!("approval.pending:{}", m.approval_id),
                    time: now,
                    title: view.title.clone(),
                    body: view.summary.clone(),
                    host: m.machine.clone(),
                    thread_id: m.thread_id.clone(),
                    environment_id: view
                        .thread
                        .as_ref()
                        .map(|t| t.environment_id.clone())
                        .unwrap_or_default(),
                    ..Notification::default()
                },
                now,
            )
            .await?;
    }
    Ok(())
}

pub(crate) async fn get_message(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Path(id): Path<String>,
) -> Response {
    match state.client.get_outbound_message(&id).await {
        Ok(Some(m)) if m.machine == machine => {
            Json(json!({"message": message_json(&m, (state.now_fn)())})).into_response()
        }
        Ok(_) => error(StatusCode::NOT_FOUND, "No such message.", "not_found"),
        Err(e) => storage(e),
    }
}

/// The owner answered the approval of an outbound message (`stored`, an
/// open `message:` approval), with `decision` signed by `device` when it
/// accepts (crate::approvals checked it): the message is approved for the
/// phone to send, or declined.
pub(crate) async fn answer_message_approval(
    client: &PrismClient,
    pusher: &Pusher,
    stored: &ApprovalRow,
    decision: &str,
    device: &str,
    now: i64,
) -> Result<(), String> {
    let approved = decision.starts_with("accept");
    let outcome = client
        .decide_outbound_message(&stored.request_id, approved, device, now)
        .await;
    client
        .close_approval(&stored.approval_id, "answered", now)
        .await
        .map_err(|e| e.to_string())?;
    let n = Notification {
        kind: "approval.closed".into(),
        key: format!("approval.closed:{}", stored.approval_id),
        time: now,
        title: "Approval closed".into(),
        ..Notification::default()
    };
    let _ = pusher.deliver(client, &[n], now).await;
    match outcome {
        Ok(_) => Ok(()),
        Err(PrismError::NotFound) => Err("The message is gone.".into()),
        Err(PrismError::Conflict(m)) => Err(m),
        Err(e) => Err(e.to_string()),
    }
}

#[cfg(test)]
mod tests;
