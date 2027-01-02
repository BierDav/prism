use crate::admin::error;
use crate::auth::{verify_admin_token, verify_device_upload_token, verify_machine_token};
use crate::http::{AppState, Replays, dedupe_replays};
use crate::telemetry::PASSWORD_SECRET;
use axum::{
    Router,
    extract::{Request, State},
    http::{HeaderMap, StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::MethodRouter,
};
use data_encoding::BASE64;
use sha2::{Digest, Sha256};
use std::sync::Arc;

pub(crate) const PROXY_TOKEN_SECRET: &str = "PRISM_PROXY_TOKEN";

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum SurfacePermission {
    None,
    Machine,
    DevHost,
    HostSync,
    ReleasePublisher,
    SettingsPublisher,
    SettingsReader,
    Admin,
    ProxyFetch,
    MemoryRead,
    MemoryWrite,
    ClusterAlerts,
    TelemetryWrite,
    /// Staging an image for an agent's thread (`agent_attachments.rs`): a
    /// machine's token (scoped to that machine's agents) or a per-device
    /// upload token (`device:<name>.<sig>`). It attaches nothing by itself;
    /// the returned worker-signed reference binds it to the agent.
    DeviceUpload,
    /// Storing health records (`health_data.rs`): the upload token of a
    /// device that is configured and named in `health_data.export_devices`.
    HealthWrite,
    /// Storing, reading and deleting the assistant's chats (`chats.rs`): the
    /// upload token of a device that is configured and named in `chats.devices`.
    Chats,
    /// Prism's MCP endpoint (`/mcp`, `mcp.rs`): a dev host's machine token
    /// (`dev_hosts`, full tool set including `status_set`/`status_clear`) or a
    /// configured device token (`devices`, scoped to notifications,
    /// subscriptions, shared memory, and read-only status).
    Mcp,
}

pub(crate) struct AuthorizationContext<'a> {
    state: &'a AppState,
    headers: &'a HeaderMap,
}

#[derive(Clone, Debug)]
pub(crate) struct MachineIdentity(pub String);

#[derive(Clone, Debug)]
pub(crate) struct DeviceIdentity(pub String);

#[derive(Clone, Debug)]
pub(crate) struct TelemetryCredential(pub String);

#[derive(Debug)]
pub(crate) enum Grant {
    Allowed,
    Machine(MachineIdentity),
    Device(DeviceIdentity),
    Telemetry(TelemetryCredential),
}

#[allow(clippy::result_large_err)]
pub(crate) fn authorize(
    ctx: AuthorizationContext<'_>,
    permission: SurfacePermission,
) -> Result<Grant, Response> {
    use SurfacePermission as Permission;
    let AuthorizationContext { state, headers } = ctx;
    let key = state.event_key.as_deref().filter(|key| !key.is_empty());
    let bearer = headers
        .get(header::AUTHORIZATION)
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.strip_prefix("Bearer "))
        .map(str::trim);
    match permission {
        Permission::None => Ok(Grant::Allowed),
        Permission::HostSync => {
            let verified = key.zip(bearer).and_then(|(key, token)| {
                let (node, _) = token.strip_prefix("host-sync:")?.split_once('.')?;
                let expected = crate::auth::host_sync_token(key, node)?;
                (same_secret(token, &expected) && state.cfg.dev_hosts.contains_key(node))
                    .then(|| MachineIdentity(node.to_owned()))
            });
            verified.map(Grant::Machine).ok_or_else(|| {
                error(
                    StatusCode::UNAUTHORIZED,
                    "A configured Prism host is required.",
                    "unauthorized",
                )
            })
        }
        Permission::Machine | Permission::DevHost => {
            let name = machine_bearer(state, key, bearer)?;
            if permission == Permission::DevHost && !state.cfg.dev_hosts.contains_key(&name) {
                return Err(error(
                    StatusCode::FORBIDDEN,
                    format!("{name} may not use this API: only dev hosts (dev_hosts) may"),
                    "forbidden",
                ));
            }
            Ok(Grant::Machine(MachineIdentity(name)))
        }
        Permission::ReleasePublisher | Permission::SettingsPublisher => {
            if let Some(name) = key
                .zip(bearer)
                .and_then(|(key, token)| verify_machine_token(key, token))
                .filter(|name| state.cfg.android_publishers.contains(name))
            {
                return Ok(Grant::Machine(MachineIdentity(name)));
            }
            let message = if permission == Permission::ReleasePublisher {
                "Only a publisher machine may upload."
            } else {
                "Only a publisher machine may set a device's settings."
            };
            Err(error(StatusCode::UNAUTHORIZED, message, "unauthorized"))
        }
        Permission::Admin => {
            let key = key.ok_or_else(|| {
                error(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "The admin API needs the worker's PRISM_EVENT_KEY.",
                    "unavailable",
                )
            })?;
            if bearer.is_some_and(|token| verify_admin_token(key, token)) {
                return Ok(Grant::Allowed);
            }
            Err(error(
                StatusCode::UNAUTHORIZED,
                "This needs Prism's admin token; run prism where PRISM_EVENT_KEY is, in a prism-worker pod.",
                "unauthorized",
            ))
        }
        Permission::MemoryRead | Permission::MemoryWrite => {
            let name = machine_bearer(state, key, bearer)?;
            if !state.cfg.dev_hosts.contains_key(&name) {
                return Err(error(
                    StatusCode::FORBIDDEN,
                    format!("{name} may not use this API: only dev hosts (dev_hosts) may"),
                    "forbidden",
                ));
            }
            Ok(Grant::Machine(MachineIdentity(name)))
        }
        Permission::ProxyFetch => {
            let Some(expected) =
                (state.secrets)(PROXY_TOKEN_SECRET).filter(|secret| !secret.is_empty())
            else {
                return Err(error(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "The credential proxy is unavailable.",
                    "unavailable",
                ));
            };
            require_bearer(bearer, &expected, || {
                error(
                    StatusCode::UNAUTHORIZED,
                    "The credential proxy requires a valid bearer token.",
                    "unauthorized",
                )
            })
        }
        Permission::ClusterAlerts => match state.alerts_token.as_deref() {
            Some(expected) => require_bearer(bearer, expected, || {
                StatusCode::UNAUTHORIZED.into_response()
            }),
            None => Ok(Grant::Allowed),
        },
        Permission::TelemetryWrite => {
            let Some(password) = (state.secrets)(PASSWORD_SECRET)
                .filter(|_| !state.cfg.telemetry_url.trim().is_empty())
            else {
                return Err(error(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "Telemetry is not configured on this worker.",
                    "unavailable",
                ));
            };
            let basic = headers
                .get(header::AUTHORIZATION)
                .and_then(|value| value.to_str().ok())
                .and_then(|value| value.strip_prefix("Basic "))
                .and_then(|value| BASE64.decode(value.trim().as_bytes()).ok())
                .and_then(|value| String::from_utf8(value).ok());
            if basic
                .as_deref()
                .and_then(|value| value.split_once(':'))
                .is_some_and(|(user, given)| {
                    user == state.cfg.telemetry_user && same_secret(given, &password)
                })
            {
                return Ok(Grant::Telemetry(TelemetryCredential(password)));
            }
            eprintln!("prism-worker: rejected a telemetry write");
            Err(error(
                StatusCode::UNAUTHORIZED,
                "The telemetry credential is wrong.",
                "unauthorized",
            ))
        }
        Permission::SettingsReader => {
            let device = key
                .zip(bearer)
                .and_then(|(key, token)| verify_device_upload_token(key, token))
                .ok_or_else(|| {
                    error(
                        StatusCode::UNAUTHORIZED,
                        "A device token is required.",
                        "unauthorized",
                    )
                })?;
            if !state.cfg.devices.contains_key(&device) {
                return Err(error(
                    StatusCode::FORBIDDEN,
                    "This device has no access.",
                    "forbidden",
                ));
            }
            Ok(Grant::Device(DeviceIdentity(device)))
        }
        Permission::DeviceUpload => {
            let key = key.ok_or_else(|| {
                error(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "Attachment uploads need PRISM_EVENT_KEY.",
                    "unavailable",
                )
            })?;
            if let Some(device) = bearer.and_then(|token| verify_device_upload_token(key, token)) {
                // Only a configured device uploads: removing it from
                // `devices` revokes its token (none passes while none is).
                if !state.cfg.devices.contains_key(&device) {
                    return Err(error(
                        StatusCode::FORBIDDEN,
                        format!("{device} is not a configured Prism device."),
                        "forbidden",
                    ));
                }
                return Ok(Grant::Device(DeviceIdentity(device)));
            }
            if let Some(name) = bearer.and_then(|token| verify_machine_token(key, token)) {
                return Ok(Grant::Machine(MachineIdentity(name)));
            }
            Err(error(
                StatusCode::UNAUTHORIZED,
                "Uploading a picture needs a device upload token or the agent machine's token.",
                "unauthorized",
            ))
        }
        Permission::HealthWrite => named_device(
            state,
            bearer,
            "health records",
            "health_data.export_devices",
            &state.cfg.health_data.export_devices,
        ),
        Permission::Chats => named_device(
            state,
            bearer,
            "chats",
            "chats.devices",
            &state.cfg.chats.devices,
        ),
        Permission::Mcp => {
            if let Some(own) = state.host_token.as_deref()
                && bearer.is_some_and(|given| same_secret(given, own))
            {
                let name = state.node.clone();
                if !state.cfg.dev_hosts.contains_key(&name) {
                    return Err(error(
                        StatusCode::FORBIDDEN,
                        format!("{name} may not use this API: only dev hosts (dev_hosts) may"),
                        "forbidden",
                    ));
                }
                return Ok(Grant::Machine(MachineIdentity(name)));
            }
            let Some(key) = key else {
                if state.host_token.is_some() {
                    return Err(error(
                        StatusCode::UNAUTHORIZED,
                        "Prism MCP requires a dev-host machine token or a configured device token.",
                        "unauthorized",
                    ));
                }
                return Err(error(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "Prism MCP is not configured on this worker.",
                    "unavailable",
                ));
            };
            if let Some(device) = bearer.and_then(|token| verify_device_upload_token(key, token)) {
                if !state.cfg.devices.contains_key(&device) {
                    return Err(error(
                        StatusCode::FORBIDDEN,
                        format!("{device} is not a configured Prism device."),
                        "forbidden",
                    ));
                }
                return Ok(Grant::Device(DeviceIdentity(device)));
            }
            if let Some(name) = bearer.and_then(|token| verify_machine_token(key, token)) {
                if !state.cfg.dev_hosts.contains_key(&name) {
                    return Err(error(
                        StatusCode::FORBIDDEN,
                        format!("{name} may not use this API: only dev hosts (dev_hosts) may"),
                        "forbidden",
                    ));
                }
                return Ok(Grant::Machine(MachineIdentity(name)));
            }
            Err(error(
                StatusCode::UNAUTHORIZED,
                "Prism MCP requires a dev-host machine token or a configured device token.",
                "unauthorized",
            ))
        }
    }
}

/// The machine a bearer token names: this host itself for its own token
/// (`AppState::host_token`, `prism host` only), else the machine whose token
/// the event key verifies. 503 when neither can be checked.
#[allow(clippy::result_large_err)]
fn machine_bearer(
    state: &AppState,
    key: Option<&[u8]>,
    bearer: Option<&str>,
) -> Result<String, Response> {
    if let Some(own) = state.host_token.as_deref()
        && bearer.is_some_and(|given| same_secret(given, own))
    {
        return Ok(state.node.clone());
    }
    let Some(key) = key else {
        if state.host_token.is_some() {
            return Err((StatusCode::UNAUTHORIZED, "invalid token").into_response());
        }
        return Err((StatusCode::SERVICE_UNAVAILABLE, "event API not configured").into_response());
    };
    bearer
        .and_then(|token| verify_machine_token(key, token))
        .ok_or_else(|| (StatusCode::UNAUTHORIZED, "invalid token").into_response())
}

/// The device whose upload token this is, if it is configured and among
/// `allowed`, the list `setting` in the configuration, which gives access to `what`.
#[allow(clippy::result_large_err)]
fn named_device(
    state: &AppState,
    bearer: Option<&str>,
    what: &str,
    setting: &str,
    allowed: &[String],
) -> Result<Grant, Response> {
    let Some(key) = state.event_key.as_deref().filter(|key| !key.is_empty()) else {
        return Err(error(
            StatusCode::SERVICE_UNAVAILABLE,
            format!("Access to {what} needs PRISM_EVENT_KEY."),
            "unavailable",
        ));
    };
    let Some(device) = bearer.and_then(|token| verify_device_upload_token(key, token)) else {
        return Err(error(
            StatusCode::UNAUTHORIZED,
            format!("Access to {what} needs a device's upload token."),
            "unauthorized",
        ));
    };
    if !state.cfg.devices.contains_key(&device) || !allowed.contains(&device) {
        return Err(error(
            StatusCode::FORBIDDEN,
            format!("{device} has no access to {what} ({setting})."),
            "forbidden",
        ));
    }
    Ok(Grant::Device(DeviceIdentity(device)))
}

#[allow(clippy::result_large_err)]
fn require_bearer(
    bearer: Option<&str>,
    expected: &str,
    denied: impl FnOnce() -> Response,
) -> Result<Grant, Response> {
    if bearer.is_some_and(|given| same_secret(given, expected)) {
        Ok(Grant::Allowed)
    } else {
        Err(denied())
    }
}

/// Compare digests of the same length even when the supplied credential is shorter.
fn same_secret(given: &str, expected: &str) -> bool {
    let (a, b) = (Sha256::digest(given), Sha256::digest(expected));
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// Every route on these surfaces declares its permission alongside its method.
/// The gate runs before Axum extracts the body or upgrades the connection.
pub(crate) struct HttpRoutes {
    router: Router<AppState>,
    state: Arc<AppState>,
    replays: Option<Replays>,
}

impl HttpRoutes {
    pub(crate) fn new(state: AppState) -> Self {
        Self {
            router: Router::new(),
            state: Arc::new(state),
            replays: None,
        }
    }

    pub(crate) fn dedupe_posts(mut self) -> Self {
        self.replays = Some(Replays::default());
        self
    }

    pub(crate) fn route(
        mut self,
        path: &str,
        permission: SurfacePermission,
        methods: MethodRouter<AppState>,
    ) -> Self {
        let state = (
            Arc::clone(&self.state),
            permission,
            crate::owner::shared_route(path),
        );
        let methods = match &self.replays {
            Some(replays) => methods.route_layer(middleware::from_fn_with_state(
                replays.clone(),
                dedupe_replays,
            )),
            None => methods,
        };
        self.router = self.router.route(
            path,
            methods.route_layer(middleware::from_fn_with_state(state, enforce)),
        );
        self
    }

    pub(crate) fn into_router(self) -> Router {
        self.router.with_state((*self.state).clone())
    }
}

async fn enforce(
    State((state, permission, shared)): State<(Arc<AppState>, SurfacePermission, bool)>,
    mut request: Request,
    next: Next,
) -> Response {
    let ctx = AuthorizationContext {
        state: &state,
        headers: request.headers(),
    };
    match authorize(ctx, permission) {
        Ok(Grant::Allowed) => {}
        Ok(Grant::Machine(machine)) => {
            request.extensions_mut().insert(machine);
        }
        Ok(Grant::Device(device)) => {
            request.extensions_mut().insert(device);
        }
        Ok(Grant::Telemetry(credential)) => {
            request.extensions_mut().insert(credential);
        }
        Err(response) => return response,
    }
    if permission == SurfacePermission::HostSync
        && (!state.owner.is_local()
            || !matches!(state.owner.ready_for_jobs(&state.client).await, Ok(true)))
    {
        return error(
            StatusCode::SERVICE_UNAVAILABLE,
            "The job owner is unavailable.",
            "unavailable",
        );
    }
    if shared && !state.owner.is_local() {
        return crate::owner::forward_shared(&state, request).await;
    }
    next.run(request).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::{admin_token, machine_token};
    use prism_state::PrismClient;

    #[tokio::test]
    async fn permissions_require_their_own_credentials() {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .unwrap(),
        );
        let key = b"prism-test-event-key-0123456789abcdef";
        let machine = machine_token(key, "test-host").unwrap();
        let admin = admin_token(key).unwrap();
        let proxy = "test-proxy-caller-token";
        let unconfigured = AppState::new(client.clone(), None).with_secrets(Arc::new(|_| None));
        let configured =
            AppState::new(client, Some(key.to_vec())).with_secrets(Arc::new(move |name| {
                (name == PROXY_TOKEN_SECRET).then(|| proxy.to_string())
            }));

        let check = |state: &AppState, permission, token: Option<&str>| {
            let mut headers = HeaderMap::new();
            if let Some(token) = token {
                headers.insert(
                    header::AUTHORIZATION,
                    format!("Bearer {token}").parse().unwrap(),
                );
            }
            authorize(
                AuthorizationContext {
                    state,
                    headers: &headers,
                },
                permission,
            )
            .map_err(|response| response.status())
        };
        use SurfacePermission as P;
        assert!(matches!(
            check(&unconfigured, P::None, None),
            Ok(Grant::Allowed)
        ));
        for (permission, correct) in [
            (P::Machine, machine.as_str()),
            (P::Admin, admin.as_str()),
            (P::ProxyFetch, proxy),
        ] {
            assert!(check(&configured, permission, Some(correct)).is_ok());
            for token in [
                None,
                Some("wrong"),
                Some(&machine),
                Some(&admin),
                Some(proxy),
            ] {
                if token != Some(correct) {
                    assert!(matches!(
                        check(&configured, permission, token),
                        Err(StatusCode::UNAUTHORIZED)
                    ));
                }
            }
            assert!(matches!(
                check(&unconfigured, permission, Some(correct)),
                Err(StatusCode::SERVICE_UNAVAILABLE)
            ));
        }
        let Ok(Grant::Machine(MachineIdentity(name))) =
            check(&configured, P::Machine, Some(&machine))
        else {
            panic!("the machine permission must pass the verified identity to the handler");
        };
        assert_eq!(name, "test-host");
    }

    #[tokio::test]
    async fn mcp_permission_accepts_dev_hosts_and_configured_devices_only() {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .unwrap(),
        );
        let key = b"prism-test-event-key-0123456789abcdef";
        let dev = machine_token(key, "demo-mm").unwrap();
        let other = machine_token(key, "some-server").unwrap();
        let phone = crate::auth::device_upload_token(key, "demo-pixel").unwrap();
        let stranger = crate::auth::device_upload_token(key, "stranger-phone").unwrap();
        let admin = admin_token(key).unwrap();
        let cfg = crate::config::Config::parse(
            &serde_json::json!({
                "devices": {"demo-pixel": {"key": "k"}},
                "publish": {"machines": {"demo-mm": "100.64.0.1"}},
                "telemetry_url": "http://127.0.0.1:1/write",
            })
            .to_string(),
        )
        .unwrap();
        let worker_state = AppState::new(client.clone(), Some(key.to_vec()))
            .with_secrets(Arc::new(|name| {
                (name == PASSWORD_SECRET).then(|| "telemetry-secret".to_string())
            }))
            .with_config(Arc::new(cfg.clone()));
        let mut host_state = AppState::new(client.clone(), None)
            .with_node("demo-mm")
            .with_config(Arc::new(cfg));
        host_state.host_token = Some(Arc::from(dev.as_str()));
        let unconfigured = AppState::new(client, None);

        let check = |s: &AppState, auth: Option<&str>| {
            let mut headers = HeaderMap::new();
            if let Some(auth) = auth {
                headers.insert(header::AUTHORIZATION, auth.parse().unwrap());
            }
            authorize(
                AuthorizationContext {
                    state: s,
                    headers: &headers,
                },
                SurfacePermission::Mcp,
            )
            .map_err(|r| r.status())
        };

        // Dev host machine token works on worker and via host_token on `prism host`.
        assert!(matches!(
            check(&worker_state, Some(&format!("Bearer {dev}"))),
            Ok(Grant::Machine(MachineIdentity(ref m))) if m == "demo-mm"
        ));
        assert!(matches!(
            check(&host_state, Some(&format!("Bearer {dev}"))),
            Ok(Grant::Machine(MachineIdentity(ref m))) if m == "demo-mm"
        ));
        // Configured device token works on worker, yielding DeviceIdentity.
        assert!(matches!(
            check(&worker_state, Some(&format!("Bearer {phone}"))),
            Ok(Grant::Device(DeviceIdentity(ref d))) if d == "demo-pixel"
        ));
        // Non-dev-host machine and unconfigured device are 403.
        assert_eq!(
            check(&worker_state, Some(&format!("Bearer {other}"))).unwrap_err(),
            StatusCode::FORBIDDEN
        );
        assert_eq!(
            check(&worker_state, Some(&format!("Bearer {stranger}"))).unwrap_err(),
            StatusCode::FORBIDDEN
        );
        // Admin, missing, wrong, and Basic auth are 401.
        let basic = format!("Basic {}", BASE64.encode(b"prism_phone:telemetry-secret"));
        for bad in [None, Some("Bearer wrong"), Some(basic.as_str())] {
            assert_eq!(
                check(&worker_state, bad).unwrap_err(),
                StatusCode::UNAUTHORIZED
            );
            assert_eq!(
                check(&host_state, bad).unwrap_err(),
                StatusCode::UNAUTHORIZED
            );
        }
        assert_eq!(
            check(&worker_state, Some(&format!("Bearer {admin}"))).unwrap_err(),
            StatusCode::UNAUTHORIZED
        );
        // Unconfigured worker without key or host_token answers 503.
        assert_eq!(
            check(&unconfigured, Some(&format!("Bearer {dev}"))).unwrap_err(),
            StatusCode::SERVICE_UNAVAILABLE
        );
    }

    #[tokio::test]
    async fn device_upload_tokens_are_scoped_to_uploads_and_mcp_and_reject_telemetry_basic_auth() {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .unwrap(),
        );
        let key = b"prism-test-event-key-0123456789abcdef";
        let phone = crate::auth::device_upload_token(key, "demo-pixel").unwrap();
        let unknown = crate::auth::device_upload_token(key, "stranger-phone").unwrap();
        let cfg = crate::config::Config::parse(
            &serde_json::json!({
                "devices": {"demo-pixel": {"key": "k"}},
                "telemetry_url": "http://127.0.0.1:1/write",
            })
            .to_string(),
        )
        .unwrap();
        let state = AppState::new(client.clone(), Some(key.to_vec()))
            .with_secrets(Arc::new(|name| match name {
                PASSWORD_SECRET => Some("telemetry-secret".to_string()),
                PROXY_TOKEN_SECRET => Some("proxy-secret".to_string()),
                _ => None,
            }))
            .with_config(Arc::new(cfg));
        let unconfigured = AppState::new(client.clone(), None);
        // No `devices` configured: no device token passes.
        let no_devices = AppState::new(client, Some(key.to_vec()));

        let check_header = |s: &AppState, permission, auth_header: Option<&str>| {
            let mut headers = HeaderMap::new();
            if let Some(auth) = auth_header {
                headers.insert(header::AUTHORIZATION, auth.parse().unwrap());
            }
            authorize(
                AuthorizationContext {
                    state: s,
                    headers: &headers,
                },
                permission,
            )
            .map_err(|response| response.status())
        };

        use SurfacePermission as P;
        // Device upload token is accepted for DeviceUpload and Mcp and yields DeviceIdentity.
        let bearer_phone = format!("Bearer {phone}");
        for allowed in [P::DeviceUpload, P::Mcp] {
            let Ok(Grant::Device(DeviceIdentity(dev))) =
                check_header(&state, allowed, Some(&bearer_phone))
            else {
                panic!("configured device upload token must grant DeviceIdentity on {allowed:?}");
            };
            assert_eq!(dev, "demo-pixel");
        }

        // Unknown device rejected when cfg.devices is populated.
        let bearer_unknown = format!("Bearer {unknown}");
        for allowed in [P::DeviceUpload, P::Mcp] {
            assert!(matches!(
                check_header(&state, allowed, Some(&bearer_unknown)),
                Err(StatusCode::FORBIDDEN)
            ));
        }

        // A worker without configured devices refuses every device token.
        for allowed in [P::DeviceUpload, P::Mcp] {
            assert!(matches!(
                check_header(&no_devices, allowed, Some(&bearer_phone)),
                Err(StatusCode::FORBIDDEN)
            ));
        }

        // Shared telemetry Basic auth must NEVER be accepted for DeviceUpload or Mcp.
        let telemetry_basic = format!("Basic {}", BASE64.encode(b"prism_phone:telemetry-secret"));
        for allowed in [P::DeviceUpload, P::Mcp] {
            assert!(matches!(
                check_header(&state, allowed, Some(&telemetry_basic)),
                Err(StatusCode::UNAUTHORIZED)
            ));
        }

        // Unconfigured worker (no PRISM_EVENT_KEY) answers 503.
        for allowed in [P::DeviceUpload, P::Mcp] {
            assert!(matches!(
                check_header(&unconfigured, allowed, Some(&bearer_phone)),
                Err(StatusCode::SERVICE_UNAVAILABLE)
            ));
        }

        // Device upload token is rejected on every other permission.
        for denied in [
            P::Admin,
            P::Machine,
            P::DevHost,
            P::ReleasePublisher,
            P::SettingsPublisher,
            P::MemoryRead,
            P::MemoryWrite,
            P::ProxyFetch,
        ] {
            assert!(
                matches!(
                    check_header(&state, denied, Some(&bearer_phone)),
                    Err(StatusCode::UNAUTHORIZED)
                ),
                "device upload token must be rejected on {denied:?}"
            );
        }
    }
}
