//! The pages a T3 thread shows with T3's `html_render` tool (a chart, a
//! diagram, a mockup), carried to the apps with the thread's activity
//! (`agent_activity`, crate::agents): each such step gets an [`HtmlEmbed`]
//! with the page's title, height and HTML, which the phone shows as a
//! preview card that opens full screen, in a WebView sandboxed as T3's own
//! frame is (docs/prism-api.md).
//!
//! The page: T3's stored copy (its local images inlined), through the host's
//! T3 client session (`assets.createUrl`, then the file), or else the inline
//! `html` the tool was called with, read from the step's full text
//! (`t3_thread_read` by `itemId`, page by page). Bounded: a page over
//! [`MAX_HTML_BYTES`] is `too_large` (the phone says so and points at T3),
//! one Prism can't read `unavailable`, and only the newest
//! [`MAX_PAGES_PER_THREAD`] pages of a thread carry their HTML.

use crate::approvals::T3Rpc;
use crate::t3::T3Hub;
use rocky_prism::T3ClientSessionRow;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

/// The largest page carried, in bytes of UTF-8.
pub const MAX_HTML_BYTES: usize = 64 * 1024;
/// How many pages of one thread carry their HTML (the newest).
pub const MAX_PAGES_PER_THREAD: usize = 3;
/// The longest title kept (T3's own limit).
const MAX_TITLE_CHARS: usize = 200;
/// T3's limits for the frame's height (`HTML_RENDER_MIN_HEIGHT`, `…_MAX_HEIGHT`).
const MIN_HEIGHT: i64 = 80;
const MAX_HEIGHT: i64 = 2000;
/// The most `t3_thread_read` answers per item text (T3's `maxCharsPerItem`).
const READ_PAGE_CHARS: usize = 20_000;
/// The longest step text read for a page: the page with JSON's escaping, and
/// the tool's call and answer around it.
const MAX_STEP_TEXT_CHARS: usize = 2 * MAX_HTML_BYTES + 16 * 1024;

/// What the apps get of an `html_render` step.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HtmlEmbed {
    pub title: String,
    /// The frame's height T3 was asked for, in CSS pixels (80 to 2000).
    pub height: i64,
    /// `ok` (with `html`), `too_large` (over [`MAX_HTML_BYTES`]) or
    /// `unavailable` (Prism couldn't read it, or an older page of the thread).
    pub state: String,
    /// The page, untrusted; empty unless `state` is `ok`.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub html: String,
}

pub const OK: &str = "ok";
pub const TOO_LARGE: &str = "too_large";
pub const UNAVAILABLE: &str = "unavailable";

/// Whether a T3 tool name (`html_render`, `mcp__t3-code__html_render`,
/// `t3-code.html_render`…) is T3's `html_render`.
pub fn is_html_render(tool: &str) -> bool {
    let tool = tool.trim();
    tool == "html_render"
        || ["__", ".", "/", ":"]
            .iter()
            .any(|sep| tool.ends_with(&format!("{sep}html_render")))
}

/// Whether an activity step with this (cut) text is a finished
/// `html_render` call: T3 writes a tool step as `{"toolName": …, "input":
/// …, "output": …}`.
pub fn looks_like_html_render(kind: &str, status: &str, text: &str) -> bool {
    if status != "completed" || !matches!(kind, "dynamic_tool" | "mcp_tool_call") {
        return false;
    }
    // T3 writes `toolName` first; anywhere in the (cut) text will do.
    let Some(at) = text.find("\"toolName\"") else {
        return false;
    };
    let rest = text[at + "\"toolName\"".len()..].trim_start();
    let Some(rest) = rest.strip_prefix(':') else {
        return false;
    };
    let rest = rest.trim_start();
    let Some(rest) = rest.strip_prefix('"') else {
        return false;
    };
    rest.split('"').next().is_some_and(is_html_render)
}

/// The `htmlRender` reference in a tool's output, wherever its envelope put
/// it (MCP's `structuredContent`, or JSON text in `content`), or None for a
/// failed call.
fn html_render_reference(output: &Value, depth: usize) -> Option<Value> {
    if depth > 6 {
        return None;
    }
    match output {
        Value::Object(map) => {
            if map.get("isError").and_then(Value::as_bool) == Some(true) {
                return None;
            }
            if let Some(r) = map.get("htmlRender")
                && r.get("attachmentId").and_then(Value::as_str).is_some()
            {
                return Some(r.clone());
            }
            map.values()
                .find_map(|v| html_render_reference(v, depth + 1))
        }
        Value::Array(items) => items
            .iter()
            .find_map(|v| html_render_reference(v, depth + 1)),
        Value::String(text) if text.trim_start().starts_with('{') && depth < 6 => {
            serde_json::from_str::<Value>(text)
                .ok()
                .and_then(|v| html_render_reference(&v, depth + 1))
        }
        _ => None,
    }
}

/// What a finished `html_render` call (its step's whole text) published:
/// the reference T3 answered with, and the inline HTML it was called with
/// (empty for a `path`). None when it published nothing (it failed).
pub struct Published {
    pub attachment_id: String,
    pub title: String,
    pub height: i64,
    pub inline_html: String,
}

pub fn published(step_text: &str) -> Option<Published> {
    let call: Value = serde_json::from_str(step_text).ok()?;
    let reference = html_render_reference(call.get("output")?, 0)?;
    let input = call.get("input").cloned().unwrap_or(Value::Null);
    let input = match input {
        Value::String(s) => serde_json::from_str(&s).unwrap_or(Value::Null),
        v => v,
    };
    let title = reference["title"]
        .as_str()
        .or_else(|| input["title"].as_str())
        .unwrap_or("")
        .trim();
    let title: String = title.chars().take(MAX_TITLE_CHARS).collect();
    let height = reference["height"]
        .as_f64()
        .or_else(|| input["height"].as_f64())
        .map_or(400, |h| h.round() as i64)
        .clamp(MIN_HEIGHT, MAX_HEIGHT);
    Some(Published {
        attachment_id: reference["attachmentId"].as_str()?.to_string(),
        title: if title.is_empty() {
            "HTML".into()
        } else {
            title
        },
        height,
        inline_html: input["html"].as_str().unwrap_or("").to_string(),
    })
}

/// The embed of what [`published`] found, given the page T3 stored
/// (`stored`: Some(None) when it is over [`MAX_HTML_BYTES`], None when
/// Prism couldn't fetch it).
pub fn embed(p: &Published, stored: Option<Option<String>>) -> HtmlEmbed {
    let (state, html) = match stored {
        Some(Some(html)) => (OK, html),
        Some(None) => (TOO_LARGE, String::new()),
        None if p.inline_html.is_empty() => (UNAVAILABLE, String::new()),
        None if p.inline_html.len() > MAX_HTML_BYTES => (TOO_LARGE, String::new()),
        None => (OK, p.inline_html.clone()),
    };
    HtmlEmbed {
        title: p.title.clone(),
        height: p.height,
        state: state.into(),
        html,
    }
}

/// A step's whole text, read page by page; None when it is longer than
/// [`MAX_STEP_TEXT_CHARS`] (a page over the limit), Err when T3 fails.
async fn step_text(
    t3: &T3Hub,
    source: &str,
    via: &str,
    thread_id: &str,
    item_id: &str,
) -> Result<Option<String>, String> {
    let mut text = String::new();
    let mut offset: u64 = 0;
    loop {
        let raw = t3
            .call(
                source,
                via,
                "t3_thread_read",
                json!({
                    "threadId": thread_id,
                    "view": "activity",
                    "itemId": item_id,
                    "textOffset": offset,
                    "maxCharsPerItem": READ_PAGE_CHARS,
                }),
            )
            .await
            .map_err(|e| e.to_string())?;
        let item = raw["items"]
            .as_array()
            .and_then(|items| items.iter().find(|i| i["itemId"].as_str() == Some(item_id)))
            .ok_or("T3 returned another item, or none")?;
        let page = item["text"].as_str().unwrap_or("");
        text.push_str(page);
        if text.chars().count() > MAX_STEP_TEXT_CHARS {
            return Ok(None);
        }
        match item["nextTextOffset"].as_u64() {
            Some(next) if next > offset && !page.is_empty() => offset = next,
            _ => return Ok(Some(text)),
        }
    }
}

/// The page T3 stored for `attachment_id`, through `session`: Some(None)
/// when it is over [`MAX_HTML_BYTES`] (or isn't text), Err when it can't be read.
async fn stored_page(
    session: &T3ClientSessionRow,
    attachment_id: &str,
) -> Result<Option<String>, String> {
    let rpc = T3Rpc::new(&session.origin, &session.token);
    let minted = rpc
        .call(
            "assets.createUrl",
            json!({"resource": {
                "_tag": "attachment",
                "attachmentId": attachment_id,
                "mimeType": "text/html",
            }}),
        )
        .await?;
    let url = minted["relativeUrl"].as_str().unwrap_or_default();
    if !url.starts_with("/api/assets/") {
        return Err("T3 gave no page URL".into());
    }
    let (_, bytes) = rpc.get_bytes(url, MAX_HTML_BYTES).await?;
    Ok(bytes.and_then(|b| String::from_utf8(b).ok()))
}

/// What [`fetch`] read: the step's embed (None when the call published no
/// page), and whether that is final. It isn't when the page exists only as
/// T3's attachment and that couldn't be read now (no client session, or
/// T3's assets failed): the embed says `unavailable`, and the watcher reads
/// it again later.
pub struct Fetched {
    pub embed: Option<HtmlEmbed>,
    pub settled: bool,
}

/// The embed of the finished `html_render` step `item_id` of `thread_id`;
/// Err when T3 couldn't be read (tried again on the next check).
pub async fn fetch(
    t3: &T3Hub,
    source: &str,
    via: &str,
    session: Option<&T3ClientSessionRow>,
    thread_id: &str,
    item_id: &str,
) -> Result<Fetched, String> {
    let Some(text) = step_text(t3, source, via, thread_id, item_id).await? else {
        return Ok(Fetched {
            embed: Some(HtmlEmbed {
                title: "HTML".into(),
                height: MIN_HEIGHT,
                state: TOO_LARGE.into(),
                html: String::new(),
            }),
            settled: true,
        });
    };
    let Some(p) = published(&text) else {
        return Ok(Fetched {
            embed: None,
            settled: true,
        });
    };
    let stored = match session {
        Some(s) => stored_page(s, &p.attachment_id).await.ok(),
        None => None,
    };
    let settled = stored.is_some() || !p.inline_html.is_empty();
    Ok(Fetched {
        embed: Some(embed(&p, stored)),
        settled,
    })
}

/// Keeps the HTML of only the newest [`MAX_PAGES_PER_THREAD`] pages in
/// `embeds` (oldest first); older ones are `unavailable`.
pub fn keep_newest<'a>(embeds: impl DoubleEndedIterator<Item = &'a mut HtmlEmbed>) {
    let mut kept = 0;
    for e in embeds.rev() {
        if e.state != OK {
            continue;
        }
        if kept < MAX_PAGES_PER_THREAD {
            kept += 1;
        } else {
            e.state = UNAVAILABLE.into();
            e.html.clear();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn call(input: Value, output: Value) -> String {
        serde_json::to_string_pretty(&json!({
            "toolName": "mcp__t3-code__html_render",
            "input": input,
            "output": output,
        }))
        .unwrap()
    }

    #[test]
    fn html_render_steps_are_known_by_their_tool() {
        let text = call(
            json!({"html": "<p>x</p>", "title": "T", "height": 300}),
            json!({}),
        );
        assert!(looks_like_html_render("dynamic_tool", "completed", &text));
        assert!(!looks_like_html_render("dynamic_tool", "running", &text));
        assert!(!looks_like_html_render(
            "command_execution",
            "completed",
            &text
        ));
        let other = text.replace("html_render", "html_preview");
        assert!(!looks_like_html_render("dynamic_tool", "completed", &other));
        for name in [
            "html_render",
            "t3-code.html_render",
            "t3-code/html_render",
            "mcp__t3-code__html_render",
        ] {
            assert!(is_html_render(name), "{name}");
        }
        assert!(!is_html_render("not_html_render_really"));
        assert!(!is_html_render("myhtml_render"));
    }

    #[test]
    fn a_published_page_carries_its_reference_title_height_and_inline_html() {
        // The MCP envelope: the reference as JSON text in `content`.
        let reference = json!({"htmlRender": {"attachmentId": "a-1-html", "title": "Chart", "height": 2400.4}, "message": "Shown"});
        let text = call(
            json!({"html": "<h1>hi</h1>", "title": "Ignored", "height": 300}),
            json!({"content": [{"type": "text", "text": reference.to_string()}]}),
        );
        let p = published(&text).expect("published");
        assert_eq!(p.attachment_id, "a-1-html");
        assert_eq!(p.title, "Chart");
        assert_eq!(p.height, 2000, "clamped to T3's maximum");
        assert_eq!(p.inline_html, "<h1>hi</h1>");
        // Structured, from a path: nothing inline.
        let text = call(
            json!({"path": "/tmp/a.html", "title": "From file", "height": 10}),
            json!({"structuredContent": {"htmlRender": {"attachmentId": "b"}}}),
        );
        let p = published(&text).expect("published");
        assert_eq!(
            (p.title.as_str(), p.height, p.inline_html.as_str()),
            ("From file", 80, "")
        );
        // A failed call published nothing.
        let failed = call(
            json!({"html": "x", "title": "T", "height": 100}),
            json!({"isError": true, "htmlRender": {"attachmentId": "c"}}),
        );
        assert!(published(&failed).is_none());
        assert!(
            published("{\"toolName\": \"html_render\", \"inp").is_none(),
            "cut text"
        );
    }

    #[test]
    fn embeds_are_bounded() {
        let p = Published {
            attachment_id: "a".into(),
            title: "T".into(),
            height: 300,
            inline_html: "<p>inline</p>".into(),
        };
        assert_eq!(
            embed(&p, Some(Some("<p>stored</p>".into()))).html,
            "<p>stored</p>"
        );
        assert_eq!(embed(&p, Some(None)).state, TOO_LARGE);
        let e = embed(&p, None);
        assert_eq!((e.state.as_str(), e.html.as_str()), (OK, "<p>inline</p>"));
        let big = Published {
            inline_html: "x".repeat(MAX_HTML_BYTES + 1),
            ..p
        };
        let e = embed(&big, None);
        assert_eq!((e.state.as_str(), e.html.is_empty()), (TOO_LARGE, true));
        let none = Published {
            inline_html: String::new(),
            ..big
        };
        assert_eq!(embed(&none, None).state, UNAVAILABLE);

        let mut embeds: Vec<HtmlEmbed> = (0..5)
            .map(|i| HtmlEmbed {
                title: format!("p{i}"),
                height: 100,
                state: OK.into(),
                html: "<p/>".into(),
            })
            .collect();
        keep_newest(embeds.iter_mut());
        let states: Vec<&str> = embeds.iter().map(|e| e.state.as_str()).collect();
        assert_eq!(states, [UNAVAILABLE, UNAVAILABLE, OK, OK, OK]);
        assert!(embeds[0].html.is_empty());
    }

    #[test]
    fn an_embed_without_html_leaves_the_field_out() {
        let e = HtmlEmbed {
            title: "T".into(),
            height: 100,
            state: TOO_LARGE.into(),
            html: String::new(),
        };
        assert_eq!(
            serde_json::to_value(&e).unwrap(),
            json!({"title": "T", "height": 100, "state": "too_large"})
        );
    }
}
