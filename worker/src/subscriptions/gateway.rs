//! The owner's tool gateway (`tool_gateway` in the config, ADR 0004): an MCP
//! endpoint whose tools subscriptions read with (`tools.read`) and whose
//! writes they propose (docs/automations.md). It speaks the stateless MCP
//! revision 2026-07-28, as the phone does (McpGateway.kt): every call is its
//! own POST. Which tools exist is the gateway's business; nothing here knows
//! any of them.

use crate::config::ToolGatewayConfig;
use crate::t3::Secrets;
use serde_json::{Value, json};
use std::time::Duration;

const PROTOCOL: &str = "2026-07-28";
const TIMEOUT: Duration = Duration::from_secs(60);
const MAX_ANSWER_BYTES: usize = 2 * 1024 * 1024;

/// How a call failed, by what may have happened.
#[derive(Clone, Debug, PartialEq)]
pub enum CallError {
    /// It never reached the gateway: calling again is safe.
    NotSent(String),
    /// The gateway or the tool said no.
    Refused(String),
    /// It went out and no usable answer came back: it may have been done.
    Unknown(String),
}

impl CallError {
    pub fn message(&self) -> &str {
        match self {
            Self::NotSent(m) | Self::Refused(m) | Self::Unknown(m) => m,
        }
    }
}

/// Calls `tool` with `arguments` and returns its structured result, or its
/// text (read as JSON when it is).
pub async fn call(
    cfg: &ToolGatewayConfig,
    secrets: &Secrets,
    tool: &str,
    arguments: &Value,
    timeout: Option<Duration>,
) -> Result<Value, CallError> {
    if !cfg.on() {
        return Err(CallError::NotSent(
            "Prism has no tool gateway configured (tool_gateway).".into(),
        ));
    }
    let key = secrets(&cfg.secret)
        .map(|k| k.trim().to_string())
        .filter(|k| !k.is_empty())
        .ok_or_else(|| CallError::NotSent(format!("The secret {} is missing.", cfg.secret)))?;
    let payload = json!({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "tools/call",
        "params": {
            "name": tool,
            "arguments": arguments,
            "_meta": {
                "io.modelcontextprotocol/protocolVersion": PROTOCOL,
                "io.modelcontextprotocol/clientInfo": {"name": "prism-subscriptions", "version": "1"},
                "io.modelcontextprotocol/clientCapabilities": {},
            },
        },
    });
    let http = reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(10))
        .timeout(timeout.unwrap_or(TIMEOUT).min(TIMEOUT))
        .redirect(reqwest::redirect::Policy::none())
        .retry(reqwest::retry::never())
        .build()
        .map_err(|e| CallError::NotSent(e.to_string()))?;
    let mut resp = http
        .post(&cfg.url)
        .bearer_auth(key)
        .header("Accept", "application/json, text/event-stream")
        .header("MCP-Protocol-Version", PROTOCOL)
        .header("Mcp-Method", "tools/call")
        .header("Mcp-Name", tool)
        .json(&payload)
        .send()
        .await
        .map_err(|e| {
            if e.is_connect() || e.is_builder() {
                CallError::NotSent("The tool gateway is unreachable.".into())
            } else if e.is_timeout() {
                CallError::Unknown("The tool gateway did not answer in time.".into())
            } else {
                CallError::Unknown("The connection to the tool gateway broke.".into())
            }
        })?;
    let status = resp.status().as_u16();
    let mut body = Vec::new();
    loop {
        match resp.chunk().await {
            Ok(Some(chunk)) if body.len() + chunk.len() > MAX_ANSWER_BYTES => {
                return Err(CallError::Unknown("The tool's answer is over 2 MB.".into()));
            }
            Ok(Some(chunk)) => body.extend_from_slice(&chunk),
            Ok(None) => break,
            Err(_) => {
                return Err(CallError::Unknown(
                    "The tool gateway's answer broke off.".into(),
                ));
            }
        }
    }
    read_answer(status, &String::from_utf8_lossy(&body))
}

/// What the gateway's HTTP answer says.
fn read_answer(status: u16, body: &str) -> Result<Value, CallError> {
    let body = body.trim();
    let reply = if body.starts_with('{') {
        serde_json::from_str::<Value>(body).ok()
    } else {
        body.lines()
            .filter_map(|line| line.strip_prefix("data:"))
            .filter_map(|data| serde_json::from_str::<Value>(data.trim()).ok())
            .rfind(|v| v.get("result").is_some() || v.get("error").is_some())
    };
    let rpc_error = reply
        .as_ref()
        .and_then(|r| r.get("error"))
        .filter(|e| !e.is_null());
    let said = rpc_error
        .and_then(|e| e["message"].as_str())
        .map(|m| rocky_prism::truncate(m, 1_000))
        .unwrap_or_default();
    if status >= 300 {
        let message = if said.is_empty() {
            format!("The tool gateway answered HTTP {status}.")
        } else {
            format!("The tool gateway answered HTTP {status}: {said}")
        };
        return Err(if (300..500).contains(&status) && status != 408 {
            CallError::Refused(message)
        } else {
            CallError::Unknown(message)
        });
    }
    if let Some(error) = rpc_error {
        let message = format!("The tool gateway refused the call: {said}");
        // Invalid request, unknown method or tool, invalid arguments: it
        // never ran. Any other error may have come from the middle of it.
        return Err(match error["code"].as_i64() {
            Some(-32602..=-32600) => CallError::Refused(message),
            _ => CallError::Unknown(message),
        });
    }
    let Some(result) = reply.as_ref().and_then(|r| r.get("result")) else {
        return Err(CallError::Unknown(
            "The tool gateway's answer wasn't readable.".into(),
        ));
    };
    let text = result["content"]
        .as_array()
        .into_iter()
        .flatten()
        .filter(|c| c["type"] == "text")
        .filter_map(|c| c["text"].as_str())
        .collect::<Vec<_>>()
        .join("\n\n");
    if result["isError"] == json!(true) {
        return Err(CallError::Refused(if text.is_empty() {
            "The tool failed.".into()
        } else {
            rocky_prism::truncate(&text, 1_000)
        }));
    }
    match result.get("structuredContent").filter(|s| !s.is_null()) {
        Some(structured) => Ok(structured.clone()),
        None => Ok(serde_json::from_str(&text).unwrap_or(Value::String(text))),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn answers_say_what_may_have_happened() {
        let ok = |body: &str| read_answer(200, body);
        assert_eq!(
            ok(
                r#"{"id":1,"result":{"content":[{"type":"text","text":"2 items"}],"structuredContent":{"items":2}}}"#
            ),
            Ok(json!({"items": 2}))
        );
        assert_eq!(
            ok(
                "event: message\ndata: {\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"[1]\"}]}}\n"
            ),
            Ok(json!([1]))
        );
        assert_eq!(
            ok(r#"{"id":1,"result":{"content":[{"type":"text","text":"Created."}]}}"#),
            Ok(json!("Created."))
        );
        assert_eq!(
            ok(
                r#"{"id":1,"result":{"isError":true,"content":[{"type":"text","text":"No such room."}]}}"#
            ),
            Err(CallError::Refused("No such room.".into()))
        );
        assert!(matches!(
            ok(r#"{"id":1,"error":{"code":-32602,"message":"unknown tool"}}"#),
            Err(CallError::Refused(_))
        ));
        assert!(matches!(
            ok(r#"{"id":1,"error":{"code":-32603,"message":"upstream closed"}}"#),
            Err(CallError::Unknown(_))
        ));
        assert!(matches!(ok("<html>"), Err(CallError::Unknown(_))));
        assert!(matches!(read_answer(401, ""), Err(CallError::Refused(_))));
        assert!(matches!(
            read_answer(502, "bad gateway"),
            Err(CallError::Unknown(_))
        ));
    }
}
