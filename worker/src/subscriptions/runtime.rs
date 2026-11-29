//! One run of a subscription's script in QuickJS (docs/prism-api.md, "The
//! script"): plain JavaScript with `state`, `first`, `now`, `fetch`,
//! `mail.search`, `notify` and `log`, all synchronous. The script gets
//! nothing else: no modules, files, processes or timers. A run has a
//! deadline (the interrupt handler stops the script, the host calls wait at
//! most until it), a memory limit and a stack limit.
//!
//! The host's calls take and return JSON (`{"value": …}` or `{"error": …}`),
//! and the prelude turns them into the script's API, so the Rust side stays
//! small.

use rquickjs::{Context, Ctx, Function, Runtime, Value};
use serde::{Deserialize, Serialize};
use serde_json::{Value as Json, json};
use std::cell::RefCell;
use std::rc::Rc;
use std::sync::Arc;
use std::time::{Duration, Instant};

/// How long one run may take.
pub const RUN_TIMEOUT: Duration = Duration::from_secs(30);
const MEMORY_LIMIT: usize = 64 * 1024 * 1024;
const STACK_LIMIT: usize = 1024 * 1024;
/// The most `fetch` calls one run may make.
pub const MAX_FETCHES: usize = 20;
/// The most `mail.search` calls one run may make.
const MAX_MAIL_SEARCHES: usize = 10;
/// The most notifications one run may send.
pub const MAX_NOTIFICATIONS: usize = 5;
/// The log lines a run keeps (the last ones), and how long each may be.
const MAX_LOG_LINES: usize = 50;
const MAX_LOG_LINE_CHARS: usize = 500;

/// What the host does for a script. Its calls block (the run is on a
/// blocking thread) and must give up by `deadline`.
pub trait Host: Send + Sync {
    fn fetch(&self, request: FetchRequest, deadline: Instant) -> Result<FetchResponse, String>;
    fn mail_search(&self, query: MailQuery, deadline: Instant) -> Result<Vec<MailItem>, String>;
}

#[derive(Clone, Debug, Default, Deserialize)]
pub struct FetchRequest {
    pub url: String,
    #[serde(default)]
    pub method: String,
    #[serde(default)]
    pub headers: std::collections::BTreeMap<String, String>,
    #[serde(default)]
    pub body: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize)]
pub struct FetchResponse {
    pub status: u16,
    pub url: String,
    pub headers: std::collections::BTreeMap<String, String>,
    pub text: String,
}

#[derive(Clone, Debug, Default, Deserialize)]
pub struct MailQuery {
    #[serde(default)]
    pub from: Option<String>,
    #[serde(default)]
    pub to: Option<String>,
    #[serde(default)]
    pub subject: Option<String>,
    #[serde(default)]
    pub text: Option<String>,
    /// Seconds since 1970.
    #[serde(default)]
    pub since: Option<f64>,
    #[serde(default)]
    pub unseen: Option<bool>,
    #[serde(default)]
    pub account: Option<String>,
    #[serde(default)]
    pub limit: Option<f64>,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize)]
pub struct MailItem {
    /// The Message-ID, or the account and the server's id when it has none.
    pub id: String,
    pub account: String,
    pub from: String,
    pub to: String,
    pub subject: String,
    /// ISO 8601, UTC.
    pub date: String,
    pub unseen: bool,
}

/// A notification the script sent.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Notice {
    pub title: String,
    pub body: String,
    pub url: String,
    /// What the script asked for: "" or one of the urgencies.
    pub urgency: String,
}

pub struct RunInput<'a> {
    pub script: &'a str,
    /// A JSON object.
    pub state_json: &'a str,
    pub first: bool,
    pub now: i64,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RunOutput {
    pub ok: bool,
    pub error: String,
    pub logs: Vec<String>,
    pub notifications: Vec<Notice>,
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
  const F = g.__fetch, M = g.__mail, N = g.__notify, L = g.__log;
  for (const k of ["__fetch", "__mail", "__notify", "__log"]) delete g[k];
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
  const seconds = (v) => {
    if (v === undefined || v === null) return null;
    if (v instanceof Date) return Math.floor(v.getTime() / 1000);
    if (typeof v === "number") return v;
    const t = Date.parse(String(v));
    if (isNaN(t)) throw new Error("mail.search: since is not a date: " + v);
    return Math.floor(t / 1000);
  };
  g.mail = {
    search(q) {
      q = Object.assign({}, q || {});
      q.since = seconds(q.since);
      for (const k of ["from", "to", "subject", "text", "account"]) if (q[k] != null) q[k] = String(q[k]);
      return call(M, q);
    },
  };
  g.notify = (n, body) => {
    if (typeof n === "string") n = { title: n, body };
    if (!n || typeof n !== "object") throw new Error("notify takes {title, body, url, urgency}");
    const s = (v) => (v == null ? "" : String(v));
    call(N, { title: s(n.title), body: s(n.body), url: s(n.url), urgency: s(n.urgency) });
  };
})();
"#;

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
pub fn run(input: &RunInput<'_>, host: Arc<dyn Host>) -> RunOutput {
    let started = Instant::now();
    let deadline = started + RUN_TIMEOUT;
    let mut out = RunOutput {
        state_json: input.state_json.to_string(),
        ..Default::default()
    };
    let finish = |mut out: RunOutput| {
        out.duration_ms = started.elapsed().as_millis() as u64;
        out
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
    let searches = Rc::new(RefCell::new(0usize));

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
            let (h, n) = (Arc::clone(&host), Rc::clone(&searches));
            g.set(
                "__mail",
                Function::new(ctx.clone(), move |q: String| -> String {
                    answer((|| {
                        *n.borrow_mut() += 1;
                        if *n.borrow() > MAX_MAIL_SEARCHES {
                            return Err(format!(
                                "mail.search: at most {MAX_MAIL_SEARCHES} calls a run"
                            ));
                        }
                        let q: MailQuery =
                            serde_json::from_str(&q).map_err(|e| format!("mail.search: {e}"))?;
                        let items = h
                            .mail_search(q, deadline)
                            .map_err(|e| format!("mail.search: {e}"))?;
                        serde_json::to_value(items).map_err(|e| e.to_string())
                    })())
                })?,
            )?;
            let ns = Rc::clone(&notices);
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
                        if all.len() >= MAX_NOTIFICATIONS {
                            return Err(format!(
                                "notify: at most {MAX_NOTIFICATIONS} notifications a run"
                            ));
                        }
                        all.push(n);
                        Ok(Json::Null)
                    })())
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
            let state = ctx.json_parse(input.state_json)?;
            g.set("state", state)?;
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
    // A failed run sends nothing: it runs again on its schedule.
    if !out.ok {
        out.notifications.clear();
    }
    finish(out)
}

#[cfg(test)]
mod tests {
    use super::*;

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
        fn mail_search(&self, q: MailQuery, _: Instant) -> Result<Vec<MailItem>, String> {
            Ok(vec![MailItem {
                id: "<1@x>".into(),
                from: q.from.unwrap_or_default(),
                subject: "Hi".into(),
                ..Default::default()
            }])
        }
    }

    fn go(script: &str, state: &str, first: bool) -> RunOutput {
        run(
            &RunInput {
                script,
                state_json: state,
                first,
                now: 1_800_000_000,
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
                urgency: "urgent".into()
            }]
        );
        // The first run only remembers.
        let out = go(script, "{}", true);
        assert!(out.ok && out.notifications.is_empty());
    }

    #[test]
    fn mail_search_and_early_return() {
        let out = go(
            r#"const m = mail.search({ from: "alexander@example.com", since: new Date(0), unseen: true });
               if (m.length === 0) return;
               notify("Mail from Alexander", m[0].subject);
               state = { seen: [m[0].id] };"#,
            "{}",
            false,
        );
        assert!(out.ok, "{}", out.error);
        assert_eq!(out.notifications[0].title, "Mail from Alexander");
        assert_eq!(out.state_json, r#"{"seen":["<1@x>"]}"#);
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
    }

    #[test]
    fn the_sandbox_has_no_way_out() {
        let out = go(
            "log(typeof require, typeof process, typeof std, typeof os, typeof setTimeout, typeof __fetch)",
            "{}",
            false,
        );
        assert!(out.ok, "{}", out.error);
        assert_eq!(
            out.logs,
            vec!["undefined undefined undefined undefined undefined undefined"]
        );
    }
}
