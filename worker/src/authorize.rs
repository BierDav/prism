use crate::admin::error;
use crate::auth::{
    verify_admin_token, verify_automation_token, verify_device_upload_token, verify_machine_token,
};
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
    ReleasePublisher,
    SettingsPublisher,
    Admin,
    ProxyFetch,
    MemoryRead,
    MemoryWrite,
    MailRead,
    MailWrite,
    ClusterAlerts,
    TelemetryWrite,
    /// Staging an image for an agent's thread (`agent_attachments.rs`): a
    /// machine's token (scoped to that machine's agents) or a per-device
    /// upload token (`device:<name>.<sig>`). It attaches nothing by itself;
    /// the returned worker-signed reference binds it to the agent.
    DeviceUpload,
    EdgeConfig,
}

pub(crate) struct AuthorizationContext<'a> {
    state: &'a AppState,
    headers: &'a HeaderMap,
    edge_token: Option<&'a str>,
}

#[derive(Clone)]
pub(crate) struct MachineIdentity(pub String);

#[derive(Clone)]
pub(crate) struct DeviceIdentity(pub String);

#[derive(Clone)]
pub(crate) struct TelemetryCredential(pub String);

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
    let AuthorizationContext {
        state,
        headers,
        edge_token,
    } = ctx;
    let key = state.event_key.as_deref().filter(|key| !key.is_empty());
    let bearer = headers
        .get(header::AUTHORIZATION)
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.strip_prefix("Bearer "))
        .map(str::trim);
    match permission {
        Permission::None => Ok(Grant::Allowed),
        Permission::Machine | Permission::DevHost | Permission::MailWrite => {
            let name = machine_bearer(state, key, bearer)?;
            if matches!(permission, Permission::DevHost | Permission::MailWrite)
                && !state.cfg.publish.machines.contains_key(&name)
            {
                return Err(error(
                    StatusCode::FORBIDDEN,
                    format!("{name} may not use this API: only dev hosts (publish.machines) may"),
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
        Permission::MemoryRead | Permission::MemoryWrite | Permission::MailRead => {
            if let Some(id) = key
                .zip(bearer)
                .and_then(|(key, token)| verify_automation_token(key, token))
            {
                return Ok(Grant::Machine(MachineIdentity(format!("automation:{id}"))));
            }
            let name = machine_bearer(state, key, bearer)?;
            if !state.cfg.publish.machines.contains_key(&name) {
                return Err(error(
                    StatusCode::FORBIDDEN,
                    format!("{name} may not use this API: only dev hosts (publish.machines) may"),
                    "forbidden",
                ));
            }
            Ok(Grant::Machine(MachineIdentity(name)))
        }
        Permission::ProxyFetch => {
            let expected = (state.secrets)(PROXY_TOKEN_SECRET).filter(|secret| !secret.is_empty());
            if expected.is_none() && key.is_none() {
                return Err(error(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "The credential proxy is unavailable.",
                    "unavailable",
                ));
            }
            if let Some(id) = key
                .zip(bearer)
                .and_then(|(key, token)| verify_automation_token(key, token))
            {
                let _ = id;
                return Ok(Grant::Allowed);
            }
            if let Some(expected) = expected {
                return require_bearer(bearer, &expected, || {
                    error(
                        StatusCode::UNAUTHORIZED,
                        "The credential proxy requires a valid bearer token.",
                        "unauthorized",
                    )
                });
            }
            Err(error(
                StatusCode::UNAUTHORIZED,
                "The credential proxy requires a valid bearer token.",
                "unauthorized",
            ))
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
        Permission::EdgeConfig => {
            let denied = || {
                error(
                    StatusCode::UNAUTHORIZED,
                    "GET /traefik needs the edge's token (PRISM_HOST_TRAEFIK_TOKEN).",
                    "traefik_token",
                )
            };
            let expected = edge_token.ok_or_else(denied)?;
            require_bearer(bearer, expected, denied)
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
    edge_token: Option<Arc<str>>,
    replays: Option<Replays>,
}

impl HttpRoutes {
    pub(crate) fn new(state: AppState) -> Self {
        Self {
            router: Router::new(),
            state: Arc::new(state),
            edge_token: None,
            replays: None,
        }
    }

    pub(crate) fn with_edge_token(mut self, token: Option<Arc<str>>) -> Self {
        self.edge_token = token;
        self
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
        let state = (Arc::clone(&self.state), permission, self.edge_token.clone());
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
    State((state, permission, edge_token)): State<(
        Arc<AppState>,
        SurfacePermission,
        Option<Arc<str>>,
    )>,
    mut request: Request,
    next: Next,
) -> Response {
    let ctx = AuthorizationContext {
        state: &state,
        headers: request.headers(),
        edge_token: edge_token.as_deref(),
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
    next.run(request).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::{admin_token, machine_token};
    use rocky_prism::PrismClient;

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
                    edge_token: None,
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
    async fn automation_tokens_grant_sdk_permissions_and_never_admin() {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .unwrap(),
        );
        let key = b"prism-test-event-key-0123456789abcdef";
        let auto = crate::auth::automation_token(key, "nightly-sync").unwrap();
        let state = AppState::new(client, Some(key.to_vec())).with_secrets(Arc::new(|_| None));

        let check = |permission, token: &str| {
            let mut headers = HeaderMap::new();
            headers.insert(
                header::AUTHORIZATION,
                format!("Bearer {token}").parse().unwrap(),
            );
            authorize(
                AuthorizationContext {
                    state: &state,
                    headers: &headers,
                    edge_token: Some("edge-secret"),
                },
                permission,
            )
            .map_err(|response| response.status())
        };

        use SurfacePermission as P;
        for sdk_perm in [P::MemoryRead, P::MemoryWrite] {
            let Ok(Grant::Machine(MachineIdentity(id))) = check(sdk_perm, &auto) else {
                panic!("automation token must be allowed for {sdk_perm:?}");
            };
            assert_eq!(id, "automation:nightly-sync");
        }
        assert!(matches!(check(P::ProxyFetch, &auto), Ok(Grant::Allowed)));

        for denied in [
            P::Admin,
            P::Machine,
            P::DevHost,
            P::ReleasePublisher,
            P::SettingsPublisher,
            P::DeviceUpload,
            P::EdgeConfig,
        ] {
            assert!(
                matches!(check(denied, &auto), Err(StatusCode::UNAUTHORIZED)),
                "automation token must be rejected on {denied:?}"
            );
        }
    }

    #[tokio::test]
    async fn device_upload_tokens_are_scoped_to_uploads_and_reject_telemetry_basic_auth() {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .unwrap(),
        );
        let key = b"prism-test-event-key-0123456789abcdef";
        let phone = crate::auth::device_upload_token(key, "david-pixel").unwrap();
        let unknown = crate::auth::device_upload_token(key, "stranger-phone").unwrap();
        let cfg = crate::config::Config::parse(
            &serde_json::json!({
                "devices": {"david-pixel": {"key": "k"}},
                "telemetry_url": "http://127.0.0.1:1/write",
            })
            .to_string(),
        )
        .unwrap();
        let state = AppState::new(client.clone(), Some(key.to_vec()))
            .with_secrets(Arc::new(|name| {
                (name == PASSWORD_SECRET).then(|| "telemetry-secret".to_string())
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
                    edge_token: Some("edge-secret"),
                },
                permission,
            )
            .map_err(|response| response.status())
        };

        use SurfacePermission as P;
        // Device upload token is accepted for DeviceUpload and yields DeviceIdentity.
        let bearer_phone = format!("Bearer {phone}");
        let Ok(Grant::Device(DeviceIdentity(dev))) =
            check_header(&state, P::DeviceUpload, Some(&bearer_phone))
        else {
            panic!("configured device upload token must grant DeviceIdentity");
        };
        assert_eq!(dev, "david-pixel");

        // Unknown device rejected when cfg.devices is populated.
        let bearer_unknown = format!("Bearer {unknown}");
        assert!(matches!(
            check_header(&state, P::DeviceUpload, Some(&bearer_unknown)),
            Err(StatusCode::FORBIDDEN)
        ));

        // A worker without configured devices refuses every device token.
        assert!(matches!(
            check_header(&no_devices, P::DeviceUpload, Some(&bearer_phone)),
            Err(StatusCode::FORBIDDEN)
        ));

        // Shared telemetry Basic auth must NEVER be accepted for DeviceUpload.
        let telemetry_basic = format!("Basic {}", BASE64.encode(b"prism_phone:telemetry-secret"));
        assert!(matches!(
            check_header(&state, P::DeviceUpload, Some(&telemetry_basic)),
            Err(StatusCode::UNAUTHORIZED)
        ));

        // Unconfigured worker (no PRISM_EVENT_KEY) answers 503.
        assert!(matches!(
            check_header(&unconfigured, P::DeviceUpload, Some(&bearer_phone)),
            Err(StatusCode::SERVICE_UNAVAILABLE)
        ));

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
            P::EdgeConfig,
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
