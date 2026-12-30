//! Sends local file bytes through CLIProxy MCP from the machine that has them.

use crate::{client::Env, token};
use base64::{Engine as _, engine::general_purpose::STANDARD};
use reqwest::{blocking::Client, redirect::Policy};
use serde_json::{Value, json};
use std::{fs::File, io::Read, path::Path, time::Duration};

const PROTOCOL: &str = "2026-07-28";
const TOOL: &str = "matrix__send_file_bytes";
// CLIProxy uses the Go MCP SDK's 4 MiB limit for the full JSON-RPC request.
const MAX_REQUEST_BYTES: usize = 4 * 1024 * 1024;
const MAX_FILE_BYTES: u64 = (MAX_REQUEST_BYTES as u64 / 4) * 3;
const TOO_LARGE: &str =
    "attachment exceeds the Matrix gateway's request size limit (about 3 MiB of file data)";
const UNCONFIRMED: &str = "Matrix delivery is unconfirmed";

pub fn send_command(args: &[String], env: Env) -> Result<String, String> {
    let (room, path, caption) = match args {
        [room, path] => (room, path, None),
        [room, path, caption] => (room, path, Some(caption.as_str())),
        _ => return Err("usage: prism matrix-send-file <room-id> <path> [caption]".into()),
    };
    let key = token::secret("CLIPROXY_CLIENT_KEY", env);
    if key.trim().is_empty() {
        return Err(
            "matrix-send-file needs CLIPROXY_CLIENT_KEY or CLIPROXY_CLIENT_KEY_FILE".into(),
        );
    }
    let gateway = env("CLIPROXY_MCP_URL").unwrap_or_default();
    if gateway.trim().is_empty() {
        return Err("matrix-send-file needs CLIPROXY_MCP_URL (including /mcp)".into());
    }
    send_file(gateway.trim(), key.trim(), room, Path::new(path), caption)
}

pub(super) fn send_file(
    gateway: &str,
    key: &str,
    room_id: &str,
    path: &Path,
    caption: Option<&str>,
) -> Result<String, String> {
    let filename = path
        .file_name()
        .and_then(|name| name.to_str())
        .ok_or("expected a local file with a UTF-8 name")?;
    let metadata = path
        .metadata()
        .map_err(|err| format!("{}: {err}", path.display()))?;
    if !metadata.is_file() {
        return Err(format!("{} is not a regular file", path.display()));
    }
    if metadata.len() > MAX_FILE_BYTES {
        return Err(TOO_LARGE.into());
    }
    let mut bytes = Vec::new();
    File::open(path)
        .and_then(|file| file.take(MAX_FILE_BYTES + 1).read_to_end(&mut bytes))
        .map_err(|err| format!("{}: {err}", path.display()))?;
    if bytes.len() as u64 > MAX_FILE_BYTES {
        return Err(TOO_LARGE.into());
    }
    if bytes.is_empty() {
        return Err("attachment is empty".into());
    }
    let extension = path
        .extension()
        .and_then(|ext| ext.to_str())
        .unwrap_or_default();
    let mime_type = match extension.to_ascii_lowercase().as_str() {
        "pdf" => "application/pdf",
        "vcf" => "text/vcard",
        _ => "application/octet-stream",
    };
    let request = json!({
        "jsonrpc": "2.0",
        "id": 1,
        "method": "tools/call",
        "params": {
            "name": TOOL,
            "arguments": {
                "room_id": room_id,
                "filename": filename,
                "mime_type": mime_type,
                "body_base64": STANDARD.encode(bytes),
                "caption": caption
            },
            "_meta": {
                "io.modelcontextprotocol/protocolVersion": PROTOCOL,
                "io.modelcontextprotocol/clientInfo": {"name": "prism-cli", "version": "1"},
                "io.modelcontextprotocol/clientCapabilities": {}
            }
        }
    })
    .to_string();
    if request.len() > MAX_REQUEST_BYTES {
        return Err(TOO_LARGE.into());
    }
    let response = Client::builder()
        .user_agent("prism-client")
        .redirect(Policy::none())
        .retry(reqwest::retry::never())
        .timeout(Duration::from_secs(90))
        .build()
        .map_err(|err| err.to_string())?
        .post(gateway)
        .bearer_auth(key)
        .header("Accept", "application/json, text/event-stream")
        .header("Content-Type", "application/json")
        .header("Mcp-Protocol-Version", PROTOCOL)
        .header("Mcp-Method", "tools/call")
        .header("Mcp-Name", TOOL)
        .body(request)
        .send()
        .map_err(|err| format!("{UNCONFIRMED}: {err}"))?;
    let status = response.status();
    if !status.is_success() {
        return Err(if status.is_client_error() {
            format!("the Matrix gateway refused the attachment (HTTP {status})")
        } else {
            format!("{UNCONFIRMED} (HTTP {status})")
        });
    }
    let body = response
        .text()
        .map_err(|err| format!("{UNCONFIRMED}: {err}"))?;
    parse_result(&body)
}

fn parse_result(body: &str) -> Result<String, String> {
    let parse = |message: &str| {
        serde_json::from_str::<Value>(message)
            .ok()
            .filter(|value| value["id"] == 1)
    };
    let answer = parse(body)
        .or_else(|| {
            body.lines()
                .filter_map(|line| line.strip_prefix("data:"))
                .find_map(parse)
        })
        .ok_or_else(|| format!("{UNCONFIRMED}: unreadable gateway response"))?;
    if let Some(message) = answer["error"]["message"].as_str() {
        return Err(message.into());
    }
    let result = &answer["result"];
    if result["isError"] == true {
        let detail = result["content"][0]["text"]
            .as_str()
            .unwrap_or("the Matrix tool failed");
        return Err(detail.into());
    }
    result["structuredContent"]["event_id"]
        .as_str()
        .filter(|id| id.starts_with('$'))
        .map(str::to_owned)
        .ok_or_else(|| format!("{UNCONFIRMED}: no Matrix event ID in the response"))
}
