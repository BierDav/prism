//! One run of a subscription's script in QuickJS (docs/prism-api.md, "The
//! script"): plain JavaScript with `state`, `first`, `now`, `fetch`,
//! `notify` and `log`, and for automations (docs/automations.md) `config`,
//! `tools.read`, `propose`, `action`, `time` and `fresh`, all synchronous.
//! The script gets nothing else: no modules, files, processes or timers. A run has a
//! deadline (the interrupt handler stops the script, the host calls wait at
//! most until it), a memory limit and a stack limit.
//!
//! The host's calls take and return JSON (`{"value": …}` or `{"error": …}`),
//! and the prelude turns them into the script's API, so the Rust side stays
//! small.

use chrono::{DateTime, Datelike, Days, NaiveDate, NaiveDateTime, TimeDelta, TimeZone};
use rocky_prism::{ACTION_RING, ACTION_TOOL, MAX_ACTIONS, ProposedAction};
use rquickjs::{Context, Ctx, Function, Runtime, Value};
use serde::{Deserialize, Serialize};
use serde_json::{Value as Json, json};
use std::cell::RefCell;
use std::collections::{BTreeMap, BTreeSet};
use std::rc::Rc;
use std::sync::Arc;
use std::time::{Duration, Instant};

/// How long one run may take.
pub const RUN_TIMEOUT: Duration = Duration::from_secs(30);
const MEMORY_LIMIT: usize = 64 * 1024 * 1024;
const STACK_LIMIT: usize = 1024 * 1024;
/// The most `fetch` calls one run may make.
pub const MAX_FETCHES: usize = 20;
/// The most `tools.read` calls one run may make.
pub const MAX_TOOL_READS: usize = 40;
/// Texts one run may have written.
pub const MAX_WRITES: usize = 5;
/// What `write` takes and gives, in characters.
const MAX_WRITE_CHARS: usize = 16_000;
const MAX_WRITTEN_CHARS: usize = 4_000;
/// The most notifications one run may send.
pub const MAX_NOTIFICATIONS: usize = 5;
/// The log lines a run keeps (the last ones), and how long each may be.
const MAX_LOG_LINES: usize = 50;
const MAX_LOG_LINE_CHARS: usize = 500;

/// What the host does for a script. Its calls block (the run is on a
/// blocking thread) and must give up by `deadline`.
pub trait Host: Send + Sync {
    fn fetch(&self, request: FetchRequest, deadline: Instant) -> Result<FetchResponse, String>;

    /// Reads with a tool of the owner's tool gateway; refuses one the
    /// subscription may not read with.
    fn read_tool(&self, tool: &str, arguments: Json, deadline: Instant) -> Result<Json, String>;

    /// Has the text model write something: `instructions` say what, `about`
    /// is what it goes by.
    fn write(&self, instructions: &str, about: &str, deadline: Instant) -> Result<String, String>;
}

#[derive(Clone, Debug, Default, Deserialize)]
pub struct FetchRequest {
    pub url: String,
    #[serde(default)]
    pub method: String,
    #[serde(default)]
    pub headers: BTreeMap<String, String>,
    #[serde(default)]
    pub body: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct FetchResponse {
    pub status: u16,
    pub url: String,
    pub headers: BTreeMap<String, String>,
    pub text: String,
}

/// A notification the script sent.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Notice {
    pub title: String,
    pub body: String,
    pub url: String,
    /// What the script asked for: "" or one of the urgencies.
    pub urgency: String,
    /// Names what it is about: a key is notified about once. "" always sends.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub key: String,
}

#[derive(Clone, Debug)]
pub struct RunInput {
    pub script: String,
    /// A JSON object.
    pub state_json: String,
    pub first: bool,
    pub now: i64,
    /// The script's `config`: a JSON object.
    pub config: Json,
    /// The IANA time zone `time` works in.
    pub timezone: String,
    /// What `action(key)` answers, by key.
    pub actions: BTreeMap<String, Json>,
    /// The keys already notified about: naming one again costs nothing.
    pub notified: BTreeSet<String>,
}

impl Default for RunInput {
    fn default() -> Self {
        Self {
            script: String::new(),
            state_json: "{}".into(),
            first: true,
            now: 0,
            config: json!({}),
            timezone: "UTC".into(),
            actions: BTreeMap::new(),
            notified: BTreeSet::new(),
        }
    }
}

#[derive(Clone, Debug, Default, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RunOutput {
    pub ok: bool,
    pub error: String,
    pub logs: Vec<String>,
    pub notifications: Vec<Notice>,
    /// What the script wants done as of this run.
    #[serde(skip)]
    pub actions: Vec<ProposedAction>,
    /// The state the script left (a JSON object); the input's after a failure.
    #[serde(skip)]
    pub state_json: String,
    pub duration_ms: u64,
}

impl RunOutput {
    /// The dry run's answer (`SubscriptionTest` in shared/).
    pub fn test_json(&self) -> Json {
        let mut v = serde_json::to_value(self).unwrap_or_else(|_| json!({}));
        v["state"] = serde_json::from_str(&self.state_json).unwrap_or(Json::Null);
        v
    }
}

const PRELUDE: &str = r#"
(() => {
  const g = globalThis;
  const F = g.__fetch, N = g.__notify, L = g.__log, R = g.__read, W = g.__write, P = g.__propose, A = g.__action, T = g.__time;
  for (const k of ["__fetch", "__notify", "__log", "__read", "__write", "__propose", "__action", "__time"]) delete g[k];
  const call = (fn, arg) => {
    const r = JSON.parse(fn(JSON.stringify(arg)));
    if (r.error) throw new Error(r.error);
    return r.value;
  };
  const show = (a) => {
    if (typeof a === "string") return a;
    if (a instanceof Error) return String(a);
    try { const s = JSON.stringify(a); return s === undefined ? String(a) : s; } catch (e) { return String(a); }
  };
  g.log = (...args) => { L(args.map(show).join(" ")); };
  g.console = { log: g.log, info: g.log, warn: g.log, error: g.log, debug: g.log };
  g.fetch = (url, opts) => {
    opts = opts || {};
    const headers = Object.assign({}, opts.headers || {});
    let body = opts.body;
    if (body !== undefined && body !== null && typeof body !== "string") {
      body = JSON.stringify(body);
      if (!Object.keys(headers).some((k) => k.toLowerCase() === "content-type")) headers["content-type"] = "application/json";
    }
    for (const k of Object.keys(headers)) headers[k] = String(headers[k]);
    const r = call(F, { url: String(url), method: String(opts.method || "GET").toUpperCase(), headers, body: body == null ? null : body });
    return {
      status: r.status, ok: r.status >= 200 && r.status < 300, url: r.url, headers: r.headers, text: r.text,
      json() { return JSON.parse(r.text); },
    };
  };
  g.notify = (n, body) => {
    if (typeof n === "string") n = { title: n, body };
    if (!n || typeof n !== "object") throw new Error("notify takes {title, body, url, urgency}");
    const s = (v) => (v == null ? "" : String(v));
    call(N, { title: s(n.title), body: s(n.body), url: s(n.url), urgency: s(n.urgency), key: s(n.key) });
  };
  g.write = (w) => call(W, { instructions: String((w && w.instructions) || ""), about: String((w && w.about) || "") });
  g.tools = Object.freeze({ read: (tool, args) => call(R, { tool: String(tool), arguments: args || {} }) });
  const unix = (t) => (typeof t === "number" ? Math.floor(t) : call(T, { op: "at", text: String(t) }));
  const span = (d) => {
    const known = ["days", "hours", "minutes"];
    for (const k of Object.keys(d || {})) if (!known.includes(k)) throw new Error("time: " + k + " is not one of " + known.join(", "));
    return { days: 0, hours: 0, minutes: 0, ...d };
  };
  const shift = (t, d, sign) => {
    const s = span(d);
    return call(T, { op: "shift", at: unix(t), days: sign * s.days, seconds: sign * (s.hours * 3600 + s.minutes * 60) });
  };
  g.time = Object.freeze({
    at: unix,
    local: (t) => call(T, { op: "local", at: unix(t) }),
    after: (t, d) => shift(t, d, 1),
    before: (t, d) => shift(t, d, -1),
  });
  g.fresh = (t, maxAge, what) => {
    what = what || "The data";
    if (t === undefined || t === null || t === "") throw new Error(what + " doesn't say how old it is.");
    const at = unix(t);
    if (at < shift(g.now, maxAge, -1)) throw new Error(what + " is stale: from " + g.time.local(at).iso + ".");
    if (at > g.now + 3600) throw new Error(what + " is from the future: " + g.time.local(at).iso + ".");
    return at;
  };
  g.propose = (p) => {
    if (!p || typeof p !== "object") throw new Error("propose takes {key, title, detail, tool, arguments, ring, at, expires}");
    const s = (v) => (v == null ? "" : String(v));
    return call(P, {
      key: s(p.key), title: s(p.title), detail: s(p.detail), tool: s(p.tool), arguments: p.arguments || {},
      ring: p.ring === true, at: p.at == null ? 0 : unix(p.at), expires: p.expires == null ? 0 : unix(p.expires),
    });
  };
  g.action = (key) => call(A, { key: String(key) });
})();
"#;

#[derive(Deserialize)]
struct WriteCall {
    instructions: String,
    about: String,
}

#[derive(Deserialize)]
struct ReadCall {
    tool: String,
    arguments: Json,
}

#[derive(Deserialize)]
struct ProposeCall {
    key: String,
    title: String,
    detail: String,
    tool: String,
    arguments: Json,
    ring: bool,
    at: i64,
    expires: i64,
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "lowercase")]
enum TimeCall {
    /// A date and time, with an offset or in the subscription's time zone.
    At {
        text: String,
    },
    Local {
        at: i64,
    },
    /// Calendar days in the time zone (the same time of day), then seconds.
    Shift {
        at: i64,
        days: i64,
        seconds: f64,
    },
}

/// The moment a local time names in `tz`: the first of two when the clock
/// is set back, an hour later when it skips that time.
fn local_moment(tz: chrono_tz::Tz, local: NaiveDateTime) -> Result<i64, String> {
    tz.from_local_datetime(&local)
        .earliest()
        .or_else(|| {
            tz.from_local_datetime(&(local + TimeDelta::hours(1)))
                .earliest()
        })
        .map(|t| t.timestamp())
        .ok_or_else(|| format!("{local} is no time in {tz}"))
}

fn time_call(call: TimeCall, tz: chrono_tz::Tz) -> Result<Json, String> {
    let moment = |at: i64| {
        tz.timestamp_opt(at, 0)
            .single()
            .ok_or_else(|| format!("{at} is no time"))
    };
    match call {
        TimeCall::At { text } => {
            let text = text.trim();
            if let Ok(t) = DateTime::parse_from_rfc3339(text) {
                return Ok(json!(t.timestamp()));
            }
            let local = [
                "%Y-%m-%dT%H:%M:%S",
                "%Y-%m-%dT%H:%M",
                "%Y-%m-%d %H:%M:%S",
                "%Y-%m-%d %H:%M",
            ]
            .iter()
            .find_map(|f| NaiveDateTime::parse_from_str(text, f).ok())
            .or_else(|| {
                NaiveDate::parse_from_str(text, "%Y-%m-%d")
                    .ok()?
                    .and_hms_opt(0, 0, 0)
            })
            .ok_or_else(|| format!("{text:?} is not a date and time (2027-01-31T08:00)"))?;
            local_moment(tz, local).map(|t| json!(t))
        }
        TimeCall::Local { at } => {
            let t = moment(at)?;
            Ok(json!({
                "date": t.format("%Y-%m-%d").to_string(),
                "time": t.format("%H:%M").to_string(),
                // 1 is Monday, 7 Sunday.
                "weekday": t.weekday().number_from_monday(),
                "iso": t.format("%Y-%m-%dT%H:%M:%S%:z").to_string(),
            }))
        }
        TimeCall::Shift { at, days, seconds } => {
            let local = moment(at)?.naive_local();
            let shifted = if days == 0 {
                at
            } else {
                let by = Days::new(days.unsigned_abs());
                let day = if days > 0 {
                    local.checked_add_days(by)
                } else {
                    local.checked_sub_days(by)
                };
                local_moment(tz, day.ok_or("that is too far away")?)?
            };
            Ok(json!(shifted + seconds.round() as i64))
        }
    }
}

/// The host functions' answer.
fn answer(result: Result<Json, String>) -> String {
    match result {
        Ok(value) => json!({ "value": value }).to_string(),
        Err(error) => json!({ "error": error }).to_string(),
    }
}

/// What a thrown value says: an Error's message and stack, else the value.
fn thrown<'js>(ctx: &Ctx<'js>, value: Value<'js>) -> String {
    if let Some(ex) = value.as_exception() {
        let message = ex.message().unwrap_or_default();
        let stack = ex.stack().unwrap_or_default();
        let name: String = ex.get("name").unwrap_or_else(|_| "Error".into());
        let first = if message.is_empty() {
            name
        } else {
            format!("{name}: {message}")
        };
        let stack = stack.trim();
        return if stack.is_empty() {
            first
        } else {
            format!("{first}\n{stack}")
        };
    }
    if let Some(s) = value.as_string() {
        return s.to_string().unwrap_or_default();
    }
    ctx.json_stringify(value)
        .ok()
        .flatten()
        .and_then(|s| s.to_string().ok())
        .unwrap_or_else(|| "The script threw.".into())
}

/// Runs `input` with `host`. Blocks; call it on a blocking thread.
pub fn run(input: &RunInput, host: Arc<dyn Host>) -> RunOutput {
    let started = Instant::now();
    let deadline = started + RUN_TIMEOUT;
    let mut out = RunOutput {
        state_json: input.state_json.clone(),
        ..Default::default()
    };
    let finish = |mut out: RunOutput| {
        out.duration_ms = started.elapsed().as_millis() as u64;
        out
    };
    let tz = match rocky_prism::parse_timezone(&input.timezone) {
        Ok(tz) => tz,
        Err(err) => {
            out.error = err.to_string();
            return finish(out);
        }
    };
    let rt = match Runtime::new() {
        Ok(rt) => rt,
        Err(err) => {
            out.error = format!("The script engine did not start: {err}");
            return finish(out);
        }
    };
    rt.set_memory_limit(MEMORY_LIMIT);
    rt.set_max_stack_size(STACK_LIMIT);
    rt.set_interrupt_handler(Some(Box::new(move || Instant::now() >= deadline)));
    let ctx = match Context::full(&rt) {
        Ok(ctx) => ctx,
        Err(err) => {
            out.error = format!("The script engine did not start: {err}");
            return finish(out);
        }
    };
    let logs: Rc<RefCell<Vec<String>>> = Rc::default();
    let notices: Rc<RefCell<Vec<Notice>>> = Rc::default();
    let fetches = Rc::new(RefCell::new(0usize));
    let reads = Rc::new(RefCell::new(0usize));
    let proposed: Rc<RefCell<Vec<ProposedAction>>> = Rc::default();

    let result: Result<String, String> = ctx.with(|ctx| {
        let setup = || -> rquickjs::Result<()> {
            let g = ctx.globals();
            let (h, n) = (Arc::clone(&host), Rc::clone(&fetches));
            g.set(
                "__fetch",
                Function::new(ctx.clone(), move |req: String| -> String {
                    answer((|| {
                        *n.borrow_mut() += 1;
                        if *n.borrow() > MAX_FETCHES {
                            return Err(format!("fetch: at most {MAX_FETCHES} calls a run"));
                        }
                        let req: FetchRequest =
                            serde_json::from_str(&req).map_err(|e| format!("fetch: {e}"))?;
                        let resp = h.fetch(req, deadline).map_err(|e| format!("fetch: {e}"))?;
                        serde_json::to_value(resp).map_err(|e| e.to_string())
                    })())
                })?,
            )?;
            let ns = Rc::clone(&notices);
            let notified = input.notified.clone();
            g.set(
                "__notify",
                Function::new(ctx.clone(), move |n: String| -> String {
                    answer((|| {
                        let mut n: Notice =
                            serde_json::from_str(&n).map_err(|e| format!("notify: {e}"))?;
                        n.title = n.title.trim().to_string();
                        n.body = n.body.trim().to_string();
                        n.url = n.url.trim().to_string();
                        n.urgency = n.urgency.trim().to_ascii_lowercase();
                        n.key = n.key.trim().to_string();
                        if n.key.chars().count() > 150 {
                            return Err("notify: key is at most 150 characters".into());
                        }
                        if n.title.is_empty() && n.body.is_empty() {
                            return Err("notify: give a title or a body".into());
                        }
                        if !n.urgency.is_empty()
                            && !rocky_prism::URGENCIES.contains(&n.urgency.as_str())
                        {
                            return Err(format!(
                                "notify: urgency {:?} is not one of {}",
                                n.urgency,
                                rocky_prism::URGENCIES.join(", ")
                            ));
                        }
                        if !n.url.is_empty()
                            && !(n.url.starts_with("https://") || n.url.starts_with("http://"))
                        {
                            return Err("notify: url must be http(s)".into());
                        }
                        let mut all = ns.borrow_mut();
                        let sends = |n: &Notice| !notified.contains(&n.key);
                        if sends(&n) && all.iter().filter(|n| sends(n)).count() >= MAX_NOTIFICATIONS
                        {
                            return Err(format!(
                                "notify: at most {MAX_NOTIFICATIONS} notifications a run"
                            ));
                        }
                        all.push(n);
                        Ok(Json::Null)
                    })())
                })?,
            )?;
            let (h, n) = (Arc::clone(&host), Rc::clone(&reads));
            g.set(
                "__read",
                Function::new(ctx.clone(), move |req: String| -> String {
                    answer((|| {
                        *n.borrow_mut() += 1;
                        if *n.borrow() > MAX_TOOL_READS {
                            return Err(format!(
                                "tools.read: at most {MAX_TOOL_READS} calls a run"
                            ));
                        }
                        let req: ReadCall =
                            serde_json::from_str(&req).map_err(|e| format!("tools.read: {e}"))?;
                        h.read_tool(&req.tool, req.arguments, deadline)
                            .map_err(|e| format!("tools.read {}: {e}", req.tool))
                    })())
                })?,
            )?;
            let (h, n) = (Arc::clone(&host), Rc::new(RefCell::new(0)));
            g.set(
                "__write",
                Function::new(ctx.clone(), move |req: String| -> String {
                    answer((|| {
                        *n.borrow_mut() += 1;
                        if *n.borrow() > MAX_WRITES {
                            return Err(format!("write: at most {MAX_WRITES} texts a run"));
                        }
                        let req: WriteCall =
                            serde_json::from_str(&req).map_err(|e| format!("write: {e}"))?;
                        if req.instructions.trim().is_empty() {
                            return Err("write: say in `instructions` what to write".into());
                        }
                        let chars = req.instructions.chars().count() + req.about.chars().count();
                        if chars > MAX_WRITE_CHARS {
                            return Err(format!(
                                "write: at most {MAX_WRITE_CHARS} characters to go by"
                            ));
                        }
                        let text = h
                            .write(&req.instructions, &req.about, deadline)
                            .map_err(|e| format!("write: {e}"))?;
                        let text = text.trim();
                        if text.is_empty() {
                            return Err("write: the text model answered nothing".into());
                        }
                        if text.chars().count() > MAX_WRITTEN_CHARS {
                            return Err("write: the text model answered too much".into());
                        }
                        Ok(Json::from(text))
                    })())
                })?,
            )?;
            let ps = Rc::clone(&proposed);
            let known = Rc::new(input.actions.clone());
            let earlier = Rc::clone(&known);
            g.set(
                "__propose",
                Function::new(ctx.clone(), move |p: String| -> String {
                    answer((|| {
                        let p: ProposeCall =
                            serde_json::from_str(&p).map_err(|e| format!("propose: {e}"))?;
                        let action = ProposedAction {
                            key: p.key,
                            kind: if p.ring { ACTION_RING } else { ACTION_TOOL }.into(),
                            title: p.title,
                            detail: p.detail,
                            tool: p.tool,
                            arguments: p.arguments,
                            at: p.at,
                            expires_at: p.expires,
                        }
                        .check()
                        .map_err(|e| format!("propose: {e}"))?;
                        let mut all = ps.borrow_mut();
                        if all.iter().any(|a| a.key == action.key) {
                            return Err(format!("propose: {} is proposed twice", action.key));
                        }
                        if all.len() >= MAX_ACTIONS {
                            return Err(format!("propose: at most {MAX_ACTIONS} actions a run"));
                        }
                        let before = earlier.get(&action.key).cloned().unwrap_or(Json::Null);
                        all.push(action);
                        Ok(before)
                    })())
                })?,
            )?;
            g.set(
                "__action",
                Function::new(ctx.clone(), move |q: String| -> String {
                    let q: Json = serde_json::from_str(&q).unwrap_or(Json::Null);
                    let key = q["key"].as_str().unwrap_or_default();
                    answer(Ok(known.get(key).cloned().unwrap_or(Json::Null)))
                })?,
            )?;
            g.set(
                "__time",
                Function::new(ctx.clone(), move |q: String| -> String {
                    answer(
                        serde_json::from_str::<TimeCall>(&q)
                            .map_err(|e| e.to_string())
                            .and_then(|c| time_call(c, tz))
                            .map_err(|e| format!("time: {e}")),
                    )
                })?,
            )?;
            let ls = Rc::clone(&logs);
            g.set(
                "__log",
                Function::new(ctx.clone(), move |line: String| {
                    let mut all = ls.borrow_mut();
                    for l in line.lines() {
                        all.push(l.chars().take(MAX_LOG_LINE_CHARS).collect());
                    }
                    let extra = all.len().saturating_sub(MAX_LOG_LINES);
                    all.drain(..extra);
                })?,
            )?;
            g.set("first", input.first)?;
            g.set("now", input.now as f64)?;
            ctx.eval::<(), _>(PRELUDE)?;
            let state = ctx.json_parse(input.state_json.as_str())?;
            g.set("state", state)?;
            let config = ctx.json_parse(input.config.to_string())?;
            g.set("config", config)?;
            Ok(())
        };
        if let Err(err) = setup() {
            return Err(match err {
                rquickjs::Error::Exception => thrown(&ctx, ctx.catch()),
                other => other.to_string(),
            });
        }
        // A function, so a script may `return` early; on one line with the
        // script's first, so the error lines match the script's.
        let wrapped = format!("(function () {{{}\n}}).call(globalThis);", input.script);
        if let Err(err) = ctx.eval::<(), _>(wrapped) {
            return Err(match err {
                rquickjs::Error::Exception => thrown(&ctx, ctx.catch()),
                other => other.to_string(),
            });
        }
        let state: Value = ctx
            .globals()
            .get("state")
            .unwrap_or_else(|_| Value::new_undefined(ctx.clone()));
        if !state.is_object() || state.is_array() || state.is_function() {
            return Err("state must stay an object".into());
        }
        match ctx.json_stringify(state) {
            Ok(Some(s)) => s.to_string().map_err(|e| e.to_string()),
            Ok(None) => Ok("{}".into()),
            Err(rquickjs::Error::Exception) => Err(format!(
                "state can't be kept: {}",
                thrown(&ctx, ctx.catch())
            )),
            Err(other) => Err(other.to_string()),
        }
    });
    out.logs = logs.borrow().clone();
    out.notifications = notices.borrow().clone();
    out.actions = proposed.borrow().clone();
    match result {
        Ok(state) if state.len() > rocky_prism::MAX_STATE_BYTES => {
            out.error = format!(
                "state is {} bytes as JSON; keep it under {} (remember ids, not whole responses)",
                state.len(),
                rocky_prism::MAX_STATE_BYTES
            );
        }
        Ok(state) => {
            out.ok = true;
            out.state_json = state;
        }
        Err(error) => {
            out.error = if Instant::now() >= deadline {
                format!(
                    "The script ran longer than {} seconds and was stopped.",
                    RUN_TIMEOUT.as_secs()
                )
            } else {
                error
            };
        }
    }
    // A failed run sends and proposes nothing, and withdraws nothing: it
    // runs again on its schedule.
    if !out.ok {
        out.notifications.clear();
        out.actions.clear();
    }
    finish(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    // Friday 15 January 2027, 09:00 in Vienna.
    const NOW: i64 = 1_800_000_000;

    struct Fake;

    impl Host for Fake {
        fn fetch(&self, req: FetchRequest, _: Instant) -> Result<FetchResponse, String> {
            if req.url.contains("down") {
                return Err("connection refused".into());
            }
            Ok(FetchResponse {
                status: 200,
                url: req.url.clone(),
                headers: Default::default(),
                text: json!([{"sha": "abc", "method": req.method, "body": req.body}]).to_string(),
            })
        }

        fn read_tool(&self, tool: &str, arguments: Json, _: Instant) -> Result<Json, String> {
            match tool {
                "list__items" => Ok(json!({"items": [1, 2], "asked": arguments})),
                _ => Err("not allowed".into()),
            }
        }

        fn write(&self, instructions: &str, about: &str, _: Instant) -> Result<String, String> {
            match instructions {
                "nothing" => Ok(" \n".into()),
                "away" => Err("The text model could not be reached.".into()),
                _ => Ok(format!(" {instructions}: {about}\n")),
            }
        }
    }

    #[test]
    fn a_text_is_written_or_the_run_fails() {
        let out = go(
            "log(write({instructions: 'short', about: 'tea'}))",
            "{}",
            false,
        );
        assert_eq!(
            (out.error.as_str(), &out.logs[..]),
            ("", &["short: tea".to_string()][..])
        );
        for (script, why) in [
            ("write({instructions: 'nothing'})", "answered nothing"),
            ("write({instructions: 'away'})", "could not be reached"),
            ("write({about: 'tea'})", "say in `instructions`"),
            ("write()", "say in `instructions`"),
            (
                "write({instructions: 'x', about: 'y'.repeat(16000)})",
                "at most 16000 characters",
            ),
            (
                "write({instructions: 'y'.repeat(4001)})",
                "answered too much",
            ),
            (
                "for (let i = 0; i < 6; i++) write({instructions: 'x'})",
                "at most 5 texts",
            ),
        ] {
            let out = go(script, "{}", false);
            assert!(
                !out.ok && out.error.contains(why),
                "{script}: {}",
                out.error
            );
        }
    }

    fn go(script: &str, state: &str, first: bool) -> RunOutput {
        run(
            &RunInput {
                script: script.into(),
                state_json: state.into(),
                first,
                now: NOW,
                timezone: "Europe/Vienna".into(),
                config: json!({"list": "home"}),
                actions: BTreeMap::from([(
                    "old".to_string(),
                    json!({"state": "applied", "result": {"id": "7"}}),
                )]),
                notified: BTreeSet::from(["said".to_string()]),
            },
            Arc::new(Fake),
        )
    }

    #[test]
    fn a_script_fetches_remembers_and_notifies() {
        let script = r#"
            const r = fetch("https://api.github.com/repos/t3dotgg/t3skills/commits", { method: "post", body: { a: 1 } });
            const sha = r.json()[0].sha;
            log("latest", sha, { n: 1 });
            if (!first && state.sha !== sha) notify({ title: "New commit", body: sha, url: "https://github.com", urgency: "urgent" });
            state.sha = sha;
        "#;
        let out = go(script, r#"{"sha":"old"}"#, false);
        assert!(out.ok, "{}", out.error);
        assert_eq!(out.logs, vec![r#"latest abc {"n":1}"#]);
        assert_eq!(out.state_json, r#"{"sha":"abc"}"#);
        assert_eq!(
            out.notifications,
            vec![Notice {
                title: "New commit".into(),
                body: "abc".into(),
                url: "https://github.com".into(),
                urgency: "urgent".into(),
                key: String::new(),
            }]
        );
        // The first run only remembers.
        let out = go(script, "{}", true);
        assert!(out.ok && out.notifications.is_empty());
    }

    #[test]
    fn early_return() {
        let out = go(
            r#"const r = fetch("https://api.github.com/repos/t3dotgg/t3skills/commits").json();
               if (r.length === 0) return;
               notify("New commit", r[0].sha);
               state = { seen: [r[0].sha] };"#,
            "{}",
            false,
        );
        assert!(out.ok, "{}", out.error);
        assert_eq!(out.notifications[0].body, "abc");
        assert_eq!(out.state_json, r#"{"seen":["abc"]}"#);
    }

    #[test]
    fn a_failure_keeps_the_state_and_sends_nothing() {
        let out = go(
            r#"notify("x"); state.a = 1; fetch("https://down.example");"#,
            r#"{"a":0}"#,
            false,
        );
        assert!(!out.ok);
        assert!(
            out.error.contains("fetch: connection refused"),
            "{}",
            out.error
        );
        assert_eq!(out.state_json, r#"{"a":0}"#);
        assert!(out.notifications.is_empty());

        let out = go("throw new Error('nope')", "{}", false);
        assert!(out.error.starts_with("Error: nope"), "{}", out.error);
        let out = go("this is not js", "{}", false);
        assert!(out.error.contains("SyntaxError"), "{}", out.error);
        let out = go("notify({title: 'x', urgency: 'loud'})", "{}", false);
        assert!(out.error.contains("urgency"), "{}", out.error);
        let out = go("state = [1]", "{}", false);
        assert!(out.error.contains("object"), "{}", out.error);
        let out = go("for (let i = 0; i < 6; i++) notify('n' + i)", "{}", false);
        assert!(out.error.contains("at most 5"), "{}", out.error);
        // What was said before doesn't count.
        let out = go(
            "for (let i = 0; i < 9; i++) notify({title: 'n', key: i < 5 ? 'k' + i : 'said'})",
            "{}",
            false,
        );
        assert!(out.ok, "{}", out.error);
    }

    #[test]
    fn a_script_reads_and_proposes() {
        let out = go(
            r#"
            const r = tools.read("list__items", { list: config.list });
            log(r.items.length, r.asked.list, action("old").result.id, action("new"));
            const before = propose({ key: "new", title: "Add it", tool: "list__add", arguments: { n: 3 } });
            log(before, propose({ key: "old", title: "Again", tool: "list__add" }).state);
            propose({ key: "wake", title: "Get up", ring: true, at: "2027-01-18T06:30" });
            notify({ title: "Once", key: "k" });
            "#,
            "{}",
            false,
        );
        assert!(out.ok, "{}", out.error);
        assert_eq!(out.logs, vec!["2 home 7 null", "null applied"]);
        assert_eq!(out.notifications[0].key, "k");
        assert_eq!(out.actions.len(), 3);
        assert_eq!(out.actions[0].arguments, json!({"n": 3}));
        // 06:30 in Vienna is 05:30 UTC in January.
        assert_eq!(out.actions[2].at, 1_800_250_200);
        assert_eq!(out.actions[2].kind, ACTION_RING);
    }

    #[test]
    fn a_failed_run_proposes_nothing() {
        for (script, why) in [
            ("throw new Error('x')", "x"),
            (
                "tools.read('list__write')",
                "tools.read list__write: not allowed",
            ),
            (
                "propose({key: 'a', title: 'again', tool: 't'})",
                "proposed twice",
            ),
            ("propose({key: 'b', title: 'b'})", "name the tool"),
            (
                "propose({key: 'b', title: 'b', ring: true})",
                "when to ring",
            ),
            (
                "fresh(undefined, {hours: 1}, 'The plan')",
                "The plan doesn't say how old it is",
            ),
            (
                "fresh(now - 7200, {hours: 1}, 'The plan')",
                "The plan is stale: from 2027-01-15T07:00:00+01:00",
            ),
            (
                "fresh(now + 7200, {hours: 1}, 'The plan')",
                "from the future",
            ),
            ("time.at('soon')", "is not a date and time"),
            ("time.before(now, {weeks: 1})", "weeks is not one of"),
        ] {
            let out = go(
                &format!("propose({{key: 'a', title: 'a', tool: 't'}}); {script}"),
                "{}",
                false,
            );
            assert!(
                !out.ok && out.error.contains(why),
                "{script}: {}",
                out.error
            );
            assert!(out.actions.is_empty());
        }
    }

    #[test]
    fn time_is_the_subscriptions() {
        let out = go(
            r#"
            const t = time.local(now);
            log(t.date, t.time, t.weekday, t.iso);
            log(time.at("2027-01-15T08:00:00Z") === now, time.at("2027-01-15 09:00") === now, fresh(now - 60, { minutes: 5 }) === now - 60);
            // Three days before a Monday 07:00 across the change to summer time: still 07:00.
            log(time.local(time.before("2027-03-29T07:00", { days: 3 })).iso);
            log(time.local(time.before("2027-03-28T04:00", { hours: 4 })).iso);
            // A time the clock skips is an hour later.
            log(time.local("2027-03-28T02:30").time, time.local(time.after("2027-01-31", { days: 1 })).date);
            "#,
            "{}",
            false,
        );
        assert!(out.ok, "{}", out.error);
        assert_eq!(
            out.logs,
            vec![
                "2027-01-15 09:00 5 2027-01-15T09:00:00+01:00",
                "true true true",
                "2027-03-26T07:00:00+01:00",
                "2027-03-27T23:00:00+01:00",
                "03:30 2027-02-01",
            ]
        );
    }

    #[test]
    fn the_sandbox_has_no_way_out() {
        let out = go(
            "log(typeof require, typeof process, typeof std, typeof os, typeof setTimeout, typeof __fetch, typeof __read, typeof __write)",
            "{}",
            false,
        );
        assert!(out.ok, "{}", out.error);
        assert_eq!(
            out.logs,
            vec!["undefined undefined undefined undefined undefined undefined undefined undefined"]
        );
    }
}
