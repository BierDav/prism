//! What a T3 thread publishes through Prism MCP (docs/prism-mcp.md) or the
//! REST status endpoint, on the dev hosts' `prism host` and the workers, with
//! the dev host's machine token (`SurfacePermission::DevHost` / `Mcp`):
//!
//! - `PUT /v1/threads/{id}/status` `{surface}` (and MCP `status_set`): the
//!   thread's own status, an A2UI v1.0 surface in Prism's catalog,
//!   display-only ([`validate_surface`]). The apps show it on the agent's
//!   activity (`GET /v1/agents/{id}/activity`, `statusSurface`). `GET`
//!   (`status_get`) reads it back, `DELETE` (`status_clear`) clears it. Only
//!   the host that runs the thread may change it.

use crate::admin::error;
use crate::authorize::MachineIdentity;
use crate::http::AppState;
use axum::{
    Extension, Json,
    body::Bytes,
    extract::{Path, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use prism_state::{
    AGENT_STATUS_MAX_BYTES, AGENT_STATUS_MIN_INTERVAL_SECS, AGENT_STATUS_THREAD_MAX,
    AgentStatusRow, PrismError, StatusWrite,
};
use serde_json::{Map, Value, json};
use std::collections::{HashMap, HashSet};

/// What threads Prism starts on dev hosts are told about Prism and CLIProxy
/// MCP tools, after the first line of their prompt (crate::agents,
/// crate::t3::T3Hub::agent_prompt).
pub const MCP_PROMPT_NOTE: &str = "The owner follows you on their phone. If the `prism` MCP server is available, \
call `status_set` with your T3 thread ID (a summary with title, detail, progress, metrics, steps, or an A2UI surface) \
when you start and whenever your task or progress changes; you can also use `notify`, `subscriptions_*`, and `memory_*`. \
If the `cliproxy` MCP server is available, use `matrix__send_text_message` for Matrix text, \
`matrix__send_contact` for an importable vCard, and `prism matrix-send-file <room-id> <path> [caption]` for a file on this host. \
Before sending on the owner's behalf, ask the owner with a T3 question showing the recipients and what you will send, unless the owner asked for that exact send.";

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

/// Builds an A2UI v1.0 status surface in Prism's catalog from high-level
/// summary fields (`title`, optional `detail`, `progress`, `progressLabel`,
/// `metrics`, `steps`). The returned surface is still validated with
/// [`validate_surface`] before storage.
pub(crate) fn status_surface_from_summary(
    summary: &Value,
    surface_id: &str,
) -> Result<Value, String> {
    let Some(obj) = summary.as_object() else {
        return Err("status summary must be an object".into());
    };
    let title = obj
        .get("title")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "\"title\" must be a non-empty string".to_string())?;
    let mut components: Vec<Value> = Vec::new();
    let mut children: Vec<String> = Vec::new();
    let add =
        |children: &mut Vec<String>, components: &mut Vec<Value>, id: &str, component: Value| {
            children.push(id.to_owned());
            components.push(component);
        };
    add(
        &mut children,
        &mut components,
        "title",
        json!({"id": "title", "component": "Text", "text": title, "variant": "h3"}),
    );
    if let Some(detail) = obj
        .get("detail")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        add(
            &mut children,
            &mut components,
            "detail",
            json!({"id": "detail", "component": "Text", "text": detail}),
        );
    }
    if let Some(progress_val) = obj.get("progress")
        && !progress_val.is_null()
    {
        let raw = progress_val
            .as_f64()
            .filter(|n| n.is_finite())
            .ok_or_else(|| "\"progress\" must be a finite number between 0 and 1".to_string())?;
        let value = raw.clamp(0.0, 1.0);
        let mut comp = Map::new();
        comp.insert("id".into(), json!("progress"));
        comp.insert("component".into(), json!("Progress"));
        comp.insert("value".into(), json!(value));
        if let Some(label) = obj
            .get("progressLabel")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            comp.insert("label".into(), json!(label));
        }
        add(
            &mut children,
            &mut components,
            "progress",
            Value::Object(comp),
        );
    }
    if let Some(metrics_val) = obj.get("metrics")
        && !metrics_val.is_null()
    {
        let list = metrics_val.as_array().ok_or_else(|| {
            "\"metrics\" must be an array of {label, value, unit?, caption?, tone?}".to_string()
        })?;
        if !list.is_empty() {
            let mut tile_ids = Vec::with_capacity(list.len());
            let mut tiles = Vec::with_capacity(list.len());
            for (i, item) in list.iter().enumerate() {
                let Some(m) = item.as_object() else {
                    return Err(format!("metrics[{i}] must be an object"));
                };
                let label = m
                    .get("label")
                    .and_then(Value::as_str)
                    .filter(|s| !s.trim().is_empty())
                    .ok_or_else(|| format!("metrics[{i}] needs a non-empty \"label\""))?;
                let value = m
                    .get("value")
                    .filter(|v| v.is_string() || v.as_f64().is_some_and(f64::is_finite))
                    .ok_or_else(|| format!("metrics[{i}] needs a string or numeric \"value\""))?;
                let id = format!("metric{i}");
                let mut tile = Map::new();
                tile.insert("id".into(), json!(id));
                tile.insert("component".into(), json!("Metric"));
                tile.insert("label".into(), json!(label));
                tile.insert("value".into(), value.clone());
                for opt in ["unit", "caption", "tone"] {
                    if let Some(v) = m.get(opt)
                        && !v.is_null()
                    {
                        tile.insert(opt.into(), v.clone());
                    }
                }
                tile_ids.push(id);
                tiles.push(Value::Object(tile));
            }
            add(
                &mut children,
                &mut components,
                "metrics",
                json!({"id": "metrics", "component": "Row", "children": tile_ids}),
            );
            components.extend(tiles);
        }
    }
    if let Some(steps_val) = obj.get("steps")
        && !steps_val.is_null()
    {
        let list = steps_val
            .as_array()
            .ok_or_else(|| "\"steps\" must be an array of {label, state}".to_string())?;
        if !list.is_empty() {
            let mut items = Vec::with_capacity(list.len());
            for (i, item) in list.iter().enumerate() {
                let Some(s) = item.as_object() else {
                    return Err(format!("steps[{i}] must be an object {{label, state}}"));
                };
                let label = s
                    .get("label")
                    .cloned()
                    .ok_or_else(|| format!("steps[{i}] needs \"label\""))?;
                let state = s
                    .get("state")
                    .cloned()
                    .ok_or_else(|| format!("steps[{i}] needs \"state\""))?;
                items.push(json!({"label": label, "state": state}));
            }
            add(
                &mut children,
                &mut components,
                "steps",
                json!({"id": "steps", "component": "Checklist", "items": items}),
            );
        }
    }
    let mut all = Vec::with_capacity(components.len() + 1);
    all.push(json!({"id": "root", "component": "Column", "children": children}));
    all.extend(components);
    Ok(json!({
        "surfaceId": if surface_id.trim().is_empty() { "status" } else { surface_id.trim() },
        "catalogId": PRISM_CATALOG_ID,
        "components": all,
        "dataModel": {},
    }))
}

pub(crate) fn valid_thread_id(id: &str) -> bool {
    !id.trim().is_empty()
        && id.len() <= AGENT_STATUS_THREAD_MAX
        && !id.chars().any(char::is_control)
}

/// What Prism knows of a T3 thread: the machine that runs it, from T3's
/// scans (`running_threads`), else from Prism's agents, which are registered
/// with their host when Prism launches them. None: Prism hasn't seen it.
pub(crate) struct KnownThread {
    pub host: String,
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
        return Ok(Some(KnownThread { host: t.host }));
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
    Ok(Some(KnownThread { host }))
}

pub(crate) enum OwnedThreadError {
    Forbidden(String),
    NotFound(String),
    Storage(PrismError),
}

/// Checks whether thread `id` affirmatively runs on `machine`; refuses other
/// hosts and threads Prism hasn't seen.
pub(crate) async fn check_owned_thread(
    state: &AppState,
    id: &str,
    machine: &str,
) -> Result<KnownThread, OwnedThreadError> {
    match known_thread(state, id).await {
        Ok(Some(t)) if !t.host.is_empty() && t.host == machine => Ok(t),
        Ok(Some(t)) => Err(OwnedThreadError::Forbidden(format!(
            "Thread {} runs on {}, not {machine}: only its own host may publish for it.",
            clip(id, 80),
            if t.host.is_empty() {
                "an unknown host"
            } else {
                t.host.as_str()
            }
        ))),
        Ok(None) => Err(OwnedThreadError::NotFound(format!(
            "Prism hasn't seen thread {} yet: it knows the threads it launched and, within a minute, every top-level T3 thread. Try again shortly.",
            clip(id, 80)
        ))),
        Err(PrismError::Conflict(msg)) => Err(OwnedThreadError::Forbidden(msg)),
        Err(e) => Err(OwnedThreadError::Storage(e)),
    }
}

/// The thread, when it affirmatively runs on `machine`; a refusal
/// otherwise, also for a thread Prism hasn't seen. Every agent on a host
/// shares that host's token, so the host is the boundary: a thread-scoped
/// credential would need T3 to hand each thread its own.
#[allow(clippy::result_large_err)]
async fn owned_thread(state: &AppState, id: &str, machine: &str) -> Result<KnownThread, Response> {
    check_owned_thread(state, id, machine)
        .await
        .map_err(|err| match err {
            OwnedThreadError::Forbidden(msg) => error(StatusCode::FORBIDDEN, msg, "forbidden"),
            OwnedThreadError::NotFound(msg) => error(StatusCode::NOT_FOUND, msg, "not_found"),
            OwnedThreadError::Storage(e) => storage(e),
        })
}

pub(crate) fn status_json(row: &AgentStatusRow) -> Value {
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

#[cfg(test)]
mod tests;
