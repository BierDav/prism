//! What the devices get from the workers to address their requests, and
//! the devices' T3 sessions the hosts register.
//!
//! The devices (the phone and the Macs) never run a request themselves
//! (P10 step 6, round 3): they only route it. A request for a machine
//! running a live `prism host` is written pre-claimed `host:<machine>`
//! (`rocky_prism::hosts`, after a probe of that host when the device has no
//! answer from it yet); anything else is written unclaimed for the leader.
//! A `device:<name>` claim an older app wrote is released to the leader
//! once it is a claim timeout old.
//!
//! The leader publishes the part of its config that decides targets and
//! routing (`t3.config`, [`device_config`], [`leader_config`]). Each T3
//! host still mints a client and an MCP session per device
//! (`prism register-t3-devices`) and hands them to the workers
//! (`PUT /v1/t3/device-session`), which keep them in the replicated
//! `settings` table as `t3.device.<device>.<machine>.<kind>`: the Macs and
//! the phone use them for T3's own UI, not to run Prism's requests.

use crate::config::Config;
use rocky_prism::{PrismClient, PrismError};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// The `settings` key of the config the leader publishes for hosts and devices.
pub const CONFIG_SETTING: &str = "t3.config";
const SESSION_PREFIX: &str = "t3.device.";
/// A T3 client API session: reads and operates threads.
pub const KIND_CLIENT: &str = "client";
/// A T3 MCP session with full access: what the workers launch with.
pub const KIND_MCP: &str = "mcp";
pub const KINDS: [&str; 2] = [KIND_CLIENT, KIND_MCP];

/// One of a device's T3 sessions, as `settings` keeps it.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeviceSession {
    /// Where the device reaches this T3, e.g. `http://demo-mb.netbird.cloud:3773`.
    pub origin: String,
    pub token: String,
    #[serde(default)]
    pub environment_id: String,
    pub expires_at: i64,
}

/// The `settings` key of `device`'s `kind` session with `machine`'s T3.
pub fn session_key(device: &str, machine: &str, kind: &str) -> String {
    format!("{SESSION_PREFIX}{device}.{machine}.{kind}")
}

/// `(device, machine, kind)` of a session key. Device and machine names are
/// DNS labels, so they hold no dots.
pub fn parse_session_key(key: &str) -> Option<(&str, &str, &str)> {
    let mut parts = key.strip_prefix(SESSION_PREFIX)?.split('.');
    let (device, machine, kind) = (parts.next()?, parts.next()?, parts.next()?);
    (parts.next().is_none() && KINDS.contains(&kind) && !device.is_empty() && !machine.is_empty())
        .then_some((device, machine, kind))
}

/// The leader's config as the devices run requests with it: the machines,
/// the cluster's workspace, the instructions and the devices' public keys,
/// without the workers' T3 URLs, credentials and server-only settings.
pub fn device_config(cfg: &Config) -> String {
    let mut c = cfg.clone();
    c.t3_url.clear();
    for m in c.machines.values_mut() {
        m.t3_url.clear();
        m.t3_token.clear();
    }
    c.alertmanager_url.clear();
    c.secret_files.clear();
    c.proxy_integrations.clear();
    c.fork_kit_forks.clear();
    c.ci_watch.clear();
    c.placement_log_url.clear();
    c.run_records_url.clear();
    c.telemetry_url.clear();
    c.metrics_url.clear();
    c.metrics_user.clear();
    c.health_data = Default::default();
    c.recordings = Default::default();
    c.chats = Default::default();
    c.tool_gateway = Default::default();
    c.text_generation = Default::default();
    c.android_publishers.clear();
    c.host_scans_by.clear();
    serde_json::to_string(&c).unwrap_or_default()
}

/// [`device_config`] as the leader `worker` on Rocky node `node` publishes
/// it: it hands each host its own T3's scans ([`Config::host_scans_by`]).
pub fn leader_config(cfg: &Config, worker: &str, node: &str) -> String {
    let mut c = cfg.clone();
    c.host_scans_by = scans_handed_by(worker, node);
    let mut out: Config = serde_json::from_str(&device_config(&c)).unwrap_or_default();
    out.host_scans_by = c.host_scans_by;
    serde_json::to_string(&out).unwrap_or_default()
}

/// The identity a leader hands the hosts their scans under.
pub fn scans_handed_by(worker: &str, node: &str) -> String {
    format!("{worker}@{}", node.to_ascii_lowercase())
}

// --- Registering the devices' sessions (the T3 hosts) -------------------

/// What `PUT /v1/t3/device-session` takes from a T3 host.
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeviceSessionPayload {
    #[serde(default)]
    pub device: String,
    #[serde(default)]
    pub kind: String,
    #[serde(default)]
    pub origin: String,
    #[serde(default)]
    pub token: String,
    #[serde(default)]
    pub expires_at: i64,
}

/// When each device's sessions with `machine` expire (0: none), so the
/// host mints only what is missing or due (`GET /v1/t3/device-sessions`).
pub async fn device_session_expiries(
    client: &PrismClient,
    cfg: &Config,
    machine: &str,
    now: i64,
) -> Result<serde_json::Value, PrismError> {
    let settings: BTreeMap<String, String> = client
        .list_settings()
        .await?
        .into_iter()
        .map(|r| (r.key, r.value))
        .collect();
    let mut out = Vec::new();
    for device in cfg.devices.keys() {
        for kind in KINDS {
            let expires = settings
                .get(&session_key(device, machine, kind))
                .and_then(|v| serde_json::from_str::<DeviceSession>(v).ok())
                .map(|s| s.expires_at)
                .filter(|at| *at > now)
                .unwrap_or(0);
            out.push(serde_json::json!({"device": device, "kind": kind, "expiresAt": expires}));
        }
    }
    Ok(serde_json::json!({"sessions": out}))
}

/// A session a T3 host minted for itself, checked against its T3.
pub(crate) struct VerifiedSession {
    /// The host's NetBird origin, as it sent it (without a trailing `/`).
    pub origin: String,
    /// Where the workers reach this T3: the configured `t3_url`, else `origin`.
    pub reach: String,
    pub environment_id: String,
    pub label: String,
}

/// Checks a session a T3 host minted with its own T3, for a device or for
/// the workers. The origin must be the host's NetBird name, which the
/// devices reach; T3 must answer as that machine and accept the token for
/// what its kind needs (`client`: orchestration read and operate; `mcp`: an
/// MCP call).
pub(crate) async fn verify_host_session(
    cfg: &Config,
    machine: &str,
    origin: &str,
    token: &str,
    kind: &str,
) -> Result<VerifiedSession, (axum::http::StatusCode, String)> {
    use axum::http::StatusCode;
    let bad = |m: &str| (StatusCode::BAD_REQUEST, m.to_string());
    let configured = match cfg.machines.get(machine) {
        Some(m) if m.has_t3() => m.clone(),
        _ => return Err(bad("This machine has no T3 in Prism's config.")),
    };
    let parsed = url::Url::parse(origin).map_err(|_| bad("The origin is not a URL."))?;
    let host_ok = parsed
        .host_str()
        .is_some_and(|h| h.eq_ignore_ascii_case(&format!("{machine}.{}", cfg.netbird_domain)));
    if !matches!(parsed.scheme(), "http" | "https") || parsed.path() != "/" || !host_ok {
        return Err(bad("The T3 origin must be this machine's NetBird name."));
    }
    let origin = parsed.as_str().trim_end_matches('/').to_string();
    // The workers check the session where they reach this T3.
    let reach = if configured.t3_url.is_empty() {
        origin.clone()
    } else {
        configured.t3_url.trim_end_matches('/').to_string()
    };
    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct EnvDesc {
        #[serde(default)]
        environment_id: String,
        #[serde(default)]
        label: String,
    }
    let unavailable = || {
        (
            StatusCode::SERVICE_UNAVAILABLE,
            "The machine's T3 did not answer.".to_string(),
        )
    };
    let rpc = crate::t3_rpc::T3Rpc::new(&reach, token);
    let desc: EnvDesc = rpc
        .get("/.well-known/t3/environment")
        .await
        .map_err(|_| unavailable())?;
    if desc.environment_id.is_empty()
        || !desc
            .label
            .eq_ignore_ascii_case(configured.link_label(machine))
    {
        return Err(bad("The T3 environment does not match this machine."));
    }
    if kind == KIND_CLIENT {
        #[derive(Deserialize)]
        struct AuthSession {
            #[serde(default)]
            authenticated: bool,
            #[serde(default)]
            scopes: Vec<String>,
            #[serde(default)]
            permissions: Option<Vec<String>>,
        }
        let auth: AuthSession = rpc
            .get("/api/auth/session")
            .await
            .map_err(|_| bad("T3 refused this client session."))?;
        let perms = auth.permissions.unwrap_or(auth.scopes);
        if !auth.authenticated
            || !perms.iter().any(|s| s == "orchestration:read")
            || !perms.iter().any(|s| s == "orchestration:operate")
        {
            return Err(bad(
                "The client session needs orchestration read and operate permissions.",
            ));
        }
    } else {
        let token = token.to_string();
        let mcp =
            crate::t3::McpClient::new(format!("{reach}/mcp"), Box::new(move || token.clone()));
        if let Err(err) = mcp
            .call("t3_environment_links", serde_json::json!({}))
            .await
        {
            return Err(match err {
                crate::t3::T3Error::Status(401 | 403) | crate::t3::T3Error::Tool { .. } => {
                    bad("T3 refused this MCP session.")
                }
                _ => unavailable(),
            });
        }
    }
    Ok(VerifiedSession {
        origin,
        reach,
        environment_id: desc.environment_id,
        label: desc.label,
    })
}

/// Checks a device session a T3 host minted for itself and stores it.
pub async fn register_device_session(
    client: &PrismClient,
    cfg: &Config,
    machine: &str,
    p: DeviceSessionPayload,
    now: i64,
) -> Result<(), (axum::http::StatusCode, String)> {
    use axum::http::StatusCode;
    let bad = |m: &str| (StatusCode::BAD_REQUEST, m.to_string());
    if !cfg.devices.contains_key(&p.device) {
        return Err(bad("Prism has no such device."));
    }
    if !KINDS.contains(&p.kind.as_str()) {
        return Err(bad("The kind is client or mcp."));
    }
    if p.token.is_empty() || p.expires_at <= now {
        return Err(bad("An unexpired session is required."));
    }
    let verified = verify_host_session(cfg, machine, &p.origin, &p.token, &p.kind).await?;
    let session = DeviceSession {
        origin: verified.origin,
        token: p.token,
        environment_id: verified.environment_id,
        expires_at: p.expires_at,
    };
    let value = serde_json::to_string(&session).unwrap_or_default();
    client
        .set_setting(&session_key(&p.device, machine, &p.kind), &value, now)
        .await
        .map_err(|e| (StatusCode::SERVICE_UNAVAILABLE, e.to_string()))
}
