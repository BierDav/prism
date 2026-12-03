use crate::admin::error;
use crate::auth::{verify_admin_token, verify_automation_token, verify_machine_token};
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
    SavedTools,
    ReleasePublisher,
    SettingsPublisher,
    Admin,
    #[allow(dead_code)]
    ToolsRun,
    ProxyFetch,
    ToolProxy,
    MemoryRead,
    MemoryWrite,
    ClusterAlerts,
    TelemetryWrite,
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
pub(crate) struct TelemetryCredential(pub String);

pub(crate) enum Grant {
    Allowed,
    Machine(MachineIdentity),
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
        Permission::Machine | Permission::DevHost | Permission::SavedTools => {
            let key = key.ok_or_else(|| {
                if permission == Permission::SavedTools {
                    error(
                        StatusCode::SERVICE_UNAVAILABLE,
                        "The event API is unavailable.",
                        "unavailable",
                    )
                } else {
                    (StatusCode::SERVICE_UNAVAILABLE, "event API not configured").into_response()
                }
            })?;
            let name = bearer
                .and_then(|token| verify_machine_token(key, token))
                .ok_or_else(|| {
                    if permission == Permission::SavedTools {
                        error(
                            StatusCode::UNAUTHORIZED,
                            "Saved tools require a dev host bearer token.",
                            "unauthorized",
                        )
                    } else {
                        (StatusCode::UNAUTHORIZED, "invalid token").into_response()
                    }
                })?;
            if permission != Permission::Machine && !state.cfg.publish.machines.contains_key(&name)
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
        Permission::ToolsRun | Permission::MemoryRead | Permission::MemoryWrite => {
            let key = key.ok_or_else(|| {
                (StatusCode::SERVICE_UNAVAILABLE, "event API not configured").into_response()
            })?;
            if let Some(id) = bearer.and_then(|token| verify_automation_token(key, token)) {
                return Ok(Grant::Machine(MachineIdentity(format!("automation:{id}"))));
            }
            let name = bearer
                .and_then(|token| verify_machine_token(key, token))
                .ok_or_else(|| (StatusCode::UNAUTHORIZED, "invalid token").into_response())?;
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
        Permission::ToolProxy => {
            let denied = || {
                error(
                    StatusCode::UNAUTHORIZED,
                    "This proxy requires the active tool run's token.",
                    "unauthorized",
                )
            };
            let run = state.tool_run.as_ref().ok_or_else(denied)?;
            require_bearer(bearer, &run.token, denied)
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

/// Intersect the machine's permissions with the integrations on this server.
pub(crate) fn allows_tool_scope(state: &AppState, machine: &MachineIdentity, scope: &str) -> bool {
    scope.strip_prefix("proxy:").is_some_and(|integration| {
        state
            .cfg
            .tool_scopes
            .get(&machine.0)
            .is_some_and(|granted| granted.iter().any(|grant| grant == scope))
            && state
                .cfg
                .proxy_integrations
                .iter()
                .any(|config| config.name == integration)
    })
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
        for sdk_perm in [P::ToolsRun, P::MemoryRead, P::MemoryWrite] {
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
            P::EdgeConfig,
        ] {
            assert!(
                matches!(check(denied, &auto), Err(StatusCode::UNAUTHORIZED)),
                "automation token must be rejected on {denied:?}"
            );
        }
    }
}
