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
//!   requestId?}`: a message to send as the owner (rocky-prism's
//!   agent_status.rs has its states). The owner's phone resolves `to` to
//!   one Matrix room and opens the approval [`message_approval`], which
//!   names that room's ID, the sending account, the exact text and the
//!   deadline; the owner's signed answer approves it
//!   ([`answer_message_approval`], checked like T3's); the phone sends only
//!   what its own key signed. `GET /v1/outbound-messages/{id}` says how far
//!   it got.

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
    AGENT_STATUS_MAX_BYTES, AGENT_STATUS_MIN_INTERVAL_SECS, AGENT_STATUS_THREAD_MAX,
    AgentStatusRow, ApprovalRow, MESSAGE_APPROVAL_SECS, MESSAGE_NETWORKS, MESSAGE_TEXT_MAX_CHARS,
    MESSAGE_TO_MAX_CHARS, MessageCreated, Notification, OutboundMessageRow, PrismClient,
    PrismError, StatusWrite, sha256_hex, truncate,
};
use serde::Deserialize;
use serde_json::{Map, Value, json};
use std::collections::{HashMap, HashSet};

/// What threads Prism starts on dev hosts are told about the SDK, after the
/// first line of their prompt (crate::agents, crate::t3::T3Hub::agent_prompt).
pub const SDK_PROMPT_NOTE: &str = "The owner follows you on their phone. If `@prism/sdk` is available on this host \
(`import { prism } from \"@prism/sdk\"` in a Bun script), check what this Prism version supports first: \
if `prism.docs.get(\"status.set\")` succeeds, call `prism.status.set(surface)` with an A2UI surface \
(progress, metrics, a checklist, text) when you start, and again whenever your task or progress changes; \
if `prism.docs.get(\"messages.send\")` succeeds, `prism.messages.send({ to, text })` asks to send a Matrix message as the owner once they approve it. \
Use `prism.docs.search(\"status\")` and `prism.docs.search(\"messages\")` for examples.";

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
    /// How deep [`Checker::any`] is in a value now.
    depth: usize,
}

/// How deep a property's value may nest (objects and lists).
const MAX_VALUE_DEPTH: usize = 8;

/// At most `max` characters of `text`, cut on a character boundary.
fn clip(text: &str, max: usize) -> String {
    let mut out: String = text.chars().take(max).collect();
    if out.len() < text.len() {
        out.push('…');
    }
    out
}

impl Checker<'_> {
    fn bad(&mut self, at: &str, what: &str, v: &Value) {
        let got = clip(&v.to_string(), 80);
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
                    "{at}: \"@call\" must be one of {} (got {})",
                    FUNCTIONS.join(", "),
                    clip(&call.to_string(), 80)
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
        if self.depth >= MAX_VALUE_DEPTH {
            self.errors
                .push(format!("{at} nests deeper than {MAX_VALUE_DEPTH} levels"));
            return;
        }
        self.depth += 1;
        self.any_inner(v, at);
        self.depth -= 1;
    }

    fn any_inner(&mut self, v: &Value, at: &str) {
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
    // The limits first, before walking anything the agent sent.
    let size = surface.to_string().len();
    if size > AGENT_STATUS_MAX_BYTES {
        return Err(vec![format!(
            "the surface is {size} bytes; it may have at most {AGENT_STATUS_MAX_BYTES}"
        )]);
    }
    if let Some(list) = o.get("components").and_then(Value::as_array)
        && list.len() > MAX_STATUS_COMPONENTS
    {
        return Err(vec![format!(
            "too many components ({}, at most {MAX_STATUS_COMPONENTS})",
            list.len()
        )]);
    }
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
                    "\"{id}\": \"{}\" can't be in a status surface; use {}",
                    clip(other, 40),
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
            depth: 0,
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

/// `429`: try again in `retry_after` seconds.
fn too_many(message: impl Into<String>, retry_after: i64) -> Response {
    let mut response = (
        StatusCode::TOO_MANY_REQUESTS,
        Json(json!({"error": message.into(), "code": "rate_limited", "retryAfter": retry_after})),
    )
        .into_response();
    if let Ok(v) = axum::http::HeaderValue::from_str(&retry_after.to_string()) {
        response
            .headers_mut()
            .insert(axum::http::header::RETRY_AFTER, v);
    }
    response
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
/// from Prism's agents, which are registered with their host when Prism
/// launches them. None: Prism hasn't seen it.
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
        .running_thread_for_owner(id, (state.now_fn)())
        .await?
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

/// The thread, when it affirmatively runs on `machine`; a refusal
/// otherwise, also for a thread Prism hasn't seen. Every agent on a host
/// shares that host's token, so the host is the boundary: a thread-scoped
/// credential would need T3 to hand each thread its own.
#[allow(clippy::result_large_err)]
async fn owned_thread(state: &AppState, id: &str, machine: &str) -> Result<KnownThread, Response> {
    match known_thread(state, id).await {
        Ok(Some(t)) if !t.host.is_empty() && t.host == machine => Ok(t),
        Ok(Some(t)) => Err(error(
            StatusCode::FORBIDDEN,
            format!(
                "Thread {} runs on {}, not {machine}: only its own host may publish for it.",
                clip(id, 80),
                if t.host.is_empty() {
                    "an unknown host"
                } else {
                    t.host.as_str()
                }
            ),
            "forbidden",
        )),
        Ok(None) => Err(error(
            StatusCode::NOT_FOUND,
            format!(
                "Prism hasn't seen thread {} yet: it knows the threads it launched and, within a minute, every top-level T3 thread. Try again shortly.",
                clip(id, 80)
            ),
            "not_found",
        )),
        Err(PrismError::Conflict(msg)) => Err(error(StatusCode::FORBIDDEN, msg, "forbidden")),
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

/// A status request's body at most: the surface's limit and its envelope.
const MAX_STATUS_BODY_BYTES: usize = AGENT_STATUS_MAX_BYTES + 1024;

pub(crate) async fn put_status(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Path(id): Path<String>,
    body: Bytes,
) -> Response {
    if !valid_thread_id(&id) {
        return invalid("Invalid thread ID.");
    }
    if body.len() > MAX_STATUS_BODY_BYTES {
        return invalid(format!(
            "The request is {} bytes; a status surface holds at most {AGENT_STATUS_MAX_BYTES}.",
            body.len()
        ));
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
    if let Err(refused) = owned_thread(&state, &id, &machine).await {
        return refused;
    }
    let row = AgentStatusRow {
        thread_id: id,
        machine,
        surface_json: surface.to_string(),
        updated_at: (state.now_fn)(),
    };
    match state.client.set_agent_status(&row).await {
        Ok(StatusWrite::Written | StatusWrite::Unchanged) => {
            Json(json!({"status": status_json(&row)})).into_response()
        }
        Ok(StatusWrite::TooSoon(wait)) => too_many(
            format!(
                "A thread changes its status at most once every {AGENT_STATUS_MIN_INTERVAL_SECS} seconds; send the latest one in {wait} s."
            ),
            wait,
        ),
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
    if let Err(refused) = owned_thread(&state, &id, &machine).await {
        return refused;
    }
    match state.client.clear_agent_status(&id).await {
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(e) => storage(e),
    }
}

// --- Outbound messages -------------------------------------------------------

/// The approval that asks the owner about message `id`.
pub const MESSAGE_APPROVAL_PREFIX: &str = "message:";
/// Whose approvals these are (`approvals.machine`): never a T3 machine, so
/// T3's approval scans leave them alone.
const MESSAGE_APPROVAL_MACHINE_PREFIX: &str = "sdk:";
/// The push that wakes the phone to resolve a new message's recipient.
pub(crate) const MESSAGE_PENDING_PUSH: &str = "outbound.pending";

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
        ("roomId", m.room_id.clone()),
        ("room", m.room_name.clone()),
        ("account", m.account.clone()),
        ("decidedBy", m.decided_by.clone()),
        ("deliveredBy", m.delivered_by.clone()),
        ("eventId", m.event_id.clone()),
        ("error", m.error_at(now)),
    ] {
        if !value.is_empty() {
            v[key] = json!(value);
        }
    }
    v
}

/// What the owner sees and signs for the resolved message `m`: the one
/// room ID it goes to (never an untrusted display name from the replica),
/// the account that sends it, the exact text and the deadline. The phone
/// sends only what an answer it signed over exactly this view allows
/// (rocky-prism-ffi, `claim`) and only to a joined room it locally resolved.
pub fn message_approval(m: &OutboundMessageRow) -> ApprovalView {
    let network = if m.network == "matrix" {
        "Matrix"
    } else {
        m.network.as_str()
    };
    let asked_by = if m.thread_title.is_empty() {
        format!("An agent on {}", m.machine)
    } else {
        format!("{} on {}", m.thread_title, m.machine)
    };
    let detail = |label: &str, value: &str, code: bool| ApprovalDetail {
        label: label.into(),
        value: value.into(),
        code,
        lines: false,
    };
    ApprovalView {
        id: m.approval_id.clone(),
        title: truncate(&format!("Send a {network} message to {}", m.room_id), 200),
        source: format!("An agent on {}", m.machine),
        requested_at: m.created_at,
        expires_at: m.expires_at,
        summary: truncate(&m.text, 300),
        details: vec![
            detail("Room ID", &m.room_id, true),
            detail("From", &m.account, true),
            detail("Message", &m.text, false),
            detail("Asked for", &m.recipient, false),
            detail("Asked by", &asked_by, false),
            detail("Phone", &m.resolved_by, false),
        ],
        thread: (!m.thread_id.is_empty() && !m.environment_id.is_empty()).then(|| ApprovalThread {
            environment_id: m.environment_id.clone(),
            thread_id: m.thread_id.clone(),
            title: (!m.thread_title.is_empty()).then(|| m.thread_title.clone()),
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

/// Opens (or keeps open) the owner's approval of the resolved message `m`;
/// idempotent, so a phone that stopped between resolving and opening it
/// opens it on its next pass.
pub async fn open_message_approval(
    client: &PrismClient,
    m: &OutboundMessageRow,
    now: i64,
) -> Result<bool, PrismError> {
    let view = message_approval(m);
    let payload = serde_json::to_string(&view).map_err(|e| PrismError::Storage(e.to_string()))?;
    client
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
        .await
}

pub(crate) async fn post_message(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    body: Bytes,
) -> Response {
    if body.len() > 16 << 10 {
        return invalid("The request is too large.");
    }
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
    let asked_thread = req.thread_id.as_deref().map(str::trim).unwrap_or("");
    if !asked_thread.is_empty() && !valid_thread_id(asked_thread) {
        return invalid("Invalid thread ID.");
    }
    let request_id = req.request_id.as_deref().map(str::trim).unwrap_or("");
    if request_id.len() > 200 {
        return invalid("requestId is too long.");
    }
    // The owner sees the asking thread only when it runs on this host; a
    // thread of another host is refused, one Prism hasn't seen is left out.
    let (thread_id, thread_title, environment_id) = if asked_thread.is_empty() {
        Default::default()
    } else {
        match known_thread(&state, asked_thread).await {
            Ok(Some(t)) if t.host == machine => {
                (asked_thread.to_owned(), t.title, t.environment_id)
            }
            Ok(Some(_)) => {
                return error(
                    StatusCode::FORBIDDEN,
                    format!(
                        "Thread {} doesn't run on {machine}.",
                        clip(asked_thread, 80)
                    ),
                    "forbidden",
                );
            }
            Ok(None) => Default::default(),
            Err(PrismError::Conflict(msg)) => {
                return error(StatusCode::FORBIDDEN, msg, "forbidden");
            }
            Err(e) => return storage(e),
        }
    };
    let now = (state.now_fn)();
    let seed = if request_id.is_empty() {
        format!("{machine}\0{asked_thread}\0{to}\0{text}\0{now}")
    } else {
        format!("{machine}\0{request_id}")
    };
    let message_id = format!("msg-{}", &sha256_hex(&seed)[..24]);
    let row = OutboundMessageRow {
        message_id: message_id.clone(),
        machine: machine.clone(),
        thread_id,
        thread_title: truncate(&thread_title, 200),
        environment_id,
        network,
        recipient: to.to_owned(),
        text: text.to_owned(),
        approval_id: format!("{MESSAGE_APPROVAL_PREFIX}{message_id}"),
        created_at: now,
        updated_at: now,
        expires_at: now + MESSAGE_APPROVAL_SECS,
        ..OutboundMessageRow::default()
    };
    let stored = match state.client.create_outbound_message(&row).await {
        Ok(MessageCreated::New(m)) => {
            // Wakes the phone to resolve the recipient; the leader posts it
            // while the message still waits for that (crate::push).
            let push = Notification {
                kind: MESSAGE_PENDING_PUSH.into(),
                key: format!("{MESSAGE_PENDING_PUSH}:{message_id}"),
                time: now,
                title: "An agent asks to send a message".into(),
                host: machine.clone(),
                ..Notification::default()
            };
            if let Err(e) = state.client.queue_push(&push, now).await {
                eprintln!("prism-worker: queueing the push for {message_id} failed: {e}");
            }
            m
        }
        Ok(MessageCreated::Existing(m)) => m,
        Ok(MessageCreated::Limited(why)) => return too_many(why, 60),
        Err(e) => return storage(e),
    };
    (
        StatusCode::ACCEPTED,
        Json(json!({"message": message_json(&stored, now)})),
    )
        .into_response()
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

async fn close_message_approval(
    client: &PrismClient,
    pusher: &Pusher,
    id: &str,
    how: &str,
    now: i64,
) -> Result<(), String> {
    client
        .close_approval(id, how, now)
        .await
        .map_err(|e| e.to_string())?;
    let n = Notification {
        kind: "approval.closed".into(),
        key: format!("approval.closed:{id}"),
        time: now,
        title: "Approval closed".into(),
        ..Notification::default()
    };
    let _ = pusher.deliver(client, &[n], now).await;
    Ok(())
}

/// The owner answered the approval of an outbound message (`stored`, an
/// open `message:` approval), with `decision` signed by `device` when it
/// accepts (crate::approvals checked it against the stored view): the
/// message is approved for that device to send, or declined. The approval
/// closes only once the message moved; a storage failure leaves it open to
/// answer again, and an approval that no longer matches its message (or a
/// message that moved on) closes unanswered.
pub(crate) async fn answer_message_approval(
    client: &PrismClient,
    pusher: &Pusher,
    stored: &ApprovalRow,
    decision: &str,
    device: &str,
    now: i64,
) -> Result<(), String> {
    let message = match client.get_outbound_message(&stored.request_id).await {
        Ok(m) => m,
        Err(e) => return Err(e.to_string()),
    };
    let matches = message.as_ref().is_some_and(|m| {
        serde_json::to_string(&message_approval(m)).ok().as_deref() == Some(stored.payload.as_str())
    });
    if !matches {
        close_message_approval(client, pusher, &stored.approval_id, "closed", now).await?;
        return Err("This approval doesn't match its message any more.".into());
    }
    let approved = decision == "accept";
    if approved && message.is_some_and(|m| m.resolved_by != device) {
        return Err("Approve this message on the phone that resolved its recipient.".into());
    }
    match client
        .decide_outbound_message(&stored.request_id, approved, device, now)
        .await
    {
        Ok(_) => close_message_approval(client, pusher, &stored.approval_id, "answered", now).await,
        Err(PrismError::Conflict(m)) => {
            close_message_approval(client, pusher, &stored.approval_id, "closed", now).await?;
            Err(m)
        }
        Err(PrismError::NotFound) => {
            close_message_approval(client, pusher, &stored.approval_id, "closed", now).await?;
            Err("The message is gone.".into())
        }
        Err(e) => Err(format!("Recording the answer failed ({e}); answer again.")),
    }
}

#[cfg(test)]
mod tests;
