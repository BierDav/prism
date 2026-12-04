//! The owner's admin API: what `prism pair`, `machines` and `account-limit`
//! call. The Go server ran these in its pod against PostgreSQL; the worker
//! serves them over HTTP to the admin token, which `prism` derives from the
//! event key (`auth::verify_admin_token`), so only where the key is (the
//! worker pod) can call them.
//!
//! - `POST /v1/t3/pair` `{machine, link, access?}` → `{paired, answer}`
//! - `GET /v1/machines` → the machines view (`machines.rs`)
//! - `PUT /v1/placement/account-limits/{account}` `{sessionPercent?,
//!   weeklyPercent?, until?}` → the account's limits; `DELETE` removes it
//! - `GET /v1/rocky/members` → `{members}`, every Rocky member's devices
//! - `GET /v1/rocky/sync` → `{pass, peers}`: one sync pass now, what it
//!   moved with each peer, and when each peer last exchanged with this one
//! - `GET /v1/rocky/status[?sync=1]` → `{status, sync?}`: Rocky's own
//!   status of this replica (blockers, generation, imports, peers) and, with
//!   `sync=1`, one sync pass's full report, for Rocky's maintainers
//! - `POST /v1/rocky/unlink` `{nodes}` → `{unlinked, unknown}`, ends the
//!   devices of replaced or deleted pods
//! - `GET /v1/rocky/admins` → this device's standing, the members who
//!   should be admins and aren't, and the gone ones who still are;
//!   `POST /v1/rocky/admins` `{root, people?, demote?}` → `{promotions,
//!   demotions}`: the root holder makes every live worker pod and `prism
//!   host` a Rocky admin and ends the standing of those gone, or of exactly
//!   the persons in `demote` (`prism-worker make-admins`). Served on the
//!   internal edge port only
//!   ([`internal_router`]), never through the public ingress.
//! - `POST /v1/rocky/rejoined` `{name, person}` → `{person, outcome,
//!   former?}`: a worker pod that set its broken replica aside and joined
//!   again gets back the admin standing its former person had, with the
//!   root key pod 0 holds; nobody is demoted. Internal edge port only.
//! - `GET /v1/rocky/link-requests` and `POST /v1/rocky/approve-link`
//!   `{device, code}`: a new device of this worker's person (the owner's
//!   worker moving to a new replica file)
//!
//! The `prism_` device tokens (`prism device-token`) are gone: the apps read
//! everything from their own replica and never used them.

use crate::authorize::{HttpRoutes, SurfacePermission};
use crate::http::AppState;
use axum::{
    Json,
    body::Bytes,
    extract::{Path, State},
    http::{StatusCode, header},
    response::{IntoResponse, Response},
};
use serde::Deserialize;
use serde_json::json;

const MAX_ADMIN_BODY: usize = 64 << 10;

pub(crate) fn error(status: StatusCode, message: impl Into<String>, code: &str) -> Response {
    (
        status,
        Json(json!({ "error": message.into(), "code": code })),
    )
        .into_response()
}

pub(crate) fn unavailable(what: &str, err: impl std::fmt::Display) -> Response {
    eprintln!("prism-worker: {what} failed: {err}");
    error(
        StatusCode::SERVICE_UNAVAILABLE,
        "Something went wrong. Try again.",
        "unavailable",
    )
}

#[derive(Deserialize)]
struct PairBody {
    #[serde(default)]
    machine: String,
    #[serde(default)]
    link: String,
    #[serde(default)]
    access: String,
}

/// `POST /v1/t3/pair`: pairs the worker with a machine's T3. Refusals are
/// 200 with `paired: false`, so `prism pair` prints T3's answer as Go did.
pub async fn post_pair(State(state): State<AppState>, body: Bytes) -> Response {
    if body.len() > MAX_ADMIN_BODY {
        return error(
            StatusCode::PAYLOAD_TOO_LARGE,
            "The request body is too large.",
            "invalid",
        );
    }
    let Ok(req) = serde_json::from_slice::<PairBody>(&body) else {
        return error(
            StatusCode::BAD_REQUEST,
            "The request body is not valid JSON.",
            "invalid",
        );
    };
    // The argument Go's `prism pair` handed `PairArgument`.
    let mut argument = format!("@{} {}", req.machine, req.link);
    if !req.access.is_empty() {
        argument = format!("{argument} {}", req.access);
    }
    match crate::pairing::pair_argument(&state.client, &state.cfg, &argument, (state.now_fn)())
        .await
    {
        Ok(outcome) => (
            StatusCode::OK,
            Json(json!({ "paired": outcome.paired, "answer": outcome.answer })),
        )
            .into_response(),
        Err(err) => unavailable("pairing", err),
    }
}

/// `GET /v1/rocky/contact`: returns this worker's Rocky node ID and contact string.
pub async fn get_rocky_contact(State(state): State<AppState>) -> Response {
    let node = match state.client.node().await {
        Ok(node) => node,
        Err(err) => return unavailable("rocky node", err),
    };
    let contact = match state.client.contact().await {
        Ok(contact) => contact,
        Err(err) => return unavailable("rocky contact", err),
    };
    (
        StatusCode::OK,
        Json(json!({ "node": node, "contact": contact })),
    )
        .into_response()
}

#[derive(Deserialize, Default)]
struct InviteBody {
    #[serde(default)]
    name: Option<String>,
    /// How long the code stays redeemable, 60 s to 30 days; Rocky's
    /// default (ten minutes) when absent. Fleet keeps a device's code until
    /// that device deploys, so it asks for days.
    #[serde(default, rename = "validForSeconds")]
    valid_for_seconds: Option<u64>,
}

/// `POST /v1/rocky/invite`: creates an online Rocky invitation and returns it
/// along with this worker's contact string.
pub async fn post_rocky_invite(State(state): State<AppState>, body: Bytes) -> Response {
    if body.len() > MAX_ADMIN_BODY {
        return error(
            StatusCode::PAYLOAD_TOO_LARGE,
            "The request body is too large.",
            "invalid",
        );
    }
    let req: InviteBody = if body.is_empty() {
        InviteBody::default()
    } else {
        let Ok(parsed) = serde_json::from_slice(&body) else {
            return error(
                StatusCode::BAD_REQUEST,
                "The request body is not valid JSON.",
                "invalid",
            );
        };
        parsed
    };
    if req
        .valid_for_seconds
        .is_some_and(|secs| !(60..=30 * 24 * 60 * 60).contains(&secs))
    {
        return error(
            StatusCode::BAD_REQUEST,
            "validForSeconds must be between 60 seconds and 30 days.",
            "invalid",
        );
    }
    let valid_for = req.valid_for_seconds.map(std::time::Duration::from_secs);
    let invitation = match state
        .client
        .invite_for(req.name.as_deref(), valid_for)
        .await
    {
        Ok(inv) => inv,
        Err(err) if err.to_string().contains("only an admin does this") => {
            let body = json!({ "name": req.name, "validForSeconds": req.valid_for_seconds });
            if let Some(proxied) = proxy_to_bootstrap(
                &state,
                reqwest::Method::POST,
                "/v1/rocky/invite",
                Some(body),
            )
            .await
            {
                return proxied;
            }
            return unavailable("rocky invite", err);
        }
        Err(err) => return unavailable("rocky invite", err),
    };
    let contact = match state.client.contact().await {
        Ok(contact) => contact,
        Err(err) => return unavailable("rocky contact", err),
    };
    (
        StatusCode::OK,
        Json(json!({ "invitation": invitation, "contact": contact })),
    )
        .into_response()
}

/// Sends an admin call this worker may not make to pod 0, which created the
/// database and so is its admin and issuer. `None` on pod 0 itself, or when
/// the pod's name or peer domain is unknown.
async fn proxy_to_bootstrap(
    state: &AppState,
    method: reqwest::Method,
    path: &str,
    body: Option<serde_json::Value>,
) -> Option<Response> {
    let node = std::env::var("PRISM_WORKER_NODE").ok()?;
    let peer_domain = std::env::var("PRISM_WORKER_PEER_DOMAIN").ok()?;
    let (prefix, ordinal) = node.rsplit_once('-')?;
    if ordinal == "0" || peer_domain.is_empty() {
        return None;
    }
    let key = state.event_key.as_deref()?;
    let token = crate::auth::admin_token(key)?;
    let url = format!("http://{prefix}-0.{peer_domain}:8080{path}");
    let http = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(15))
        .build()
        .ok()?;
    let mut request = http.request(method, &url).bearer_auth(token);
    if let Some(body) = body {
        request = request.json(&body);
    }
    let resp = match request.send().await {
        Ok(r) => r,
        Err(err) => return Some(unavailable(&format!("proxy of {path} to pod 0"), err)),
    };
    let status =
        StatusCode::from_u16(resp.status().as_u16()).unwrap_or(StatusCode::SERVICE_UNAVAILABLE);
    let body = resp.bytes().await.unwrap_or_default();
    Some((status, [(header::CONTENT_TYPE, "application/json")], body).into_response())
}

#[derive(Deserialize)]
struct PeersBody {
    peers: Vec<String>,
}

/// `POST /v1/rocky/peers`: adds Rocky peer contact strings to this worker.
pub async fn post_rocky_peers(State(state): State<AppState>, body: Bytes) -> Response {
    if body.len() > MAX_ADMIN_BODY {
        return error(
            StatusCode::PAYLOAD_TOO_LARGE,
            "The request body is too large.",
            "invalid",
        );
    }
    let Ok(req) = serde_json::from_slice::<PeersBody>(&body) else {
        return error(
            StatusCode::BAD_REQUEST,
            "The request body is not valid JSON.",
            "invalid",
        );
    };
    match state.client.add_peers(req.peers).await {
        Ok(added) => (StatusCode::OK, Json(json!({ "added": added }))).into_response(),
        Err(err) => unavailable("rocky add_peers", err),
    }
}

/// `GET /v1/rocky/members`: every Rocky member and their devices, to find the
/// nodes of replaced or deleted pods. Only an admin lists them, so another
/// worker asks pod 0.
pub async fn get_rocky_members(State(state): State<AppState>) -> Response {
    match state.client.members().await {
        Ok(rocky_prism::Members::Listed(members)) => {
            (StatusCode::OK, Json(json!({ "members": members }))).into_response()
        }
        Ok(rocky_prism::Members::NotAdmin) => {
            match proxy_to_bootstrap(&state, reqwest::Method::GET, "/v1/rocky/members", None).await
            {
                Some(proxied) => proxied,
                None => error(
                    StatusCode::FORBIDDEN,
                    "This worker's device is not a Rocky admin; ask the worker that created the database.",
                    "not_admin",
                ),
            }
        }
        Err(err) => unavailable("rocky members", err),
    }
}

/// `GET /v1/rocky/sync` → `{pass: [{node, reconciled, pulled, pushed,
/// refusedScopes, unsyncedScopes}], peers: [{node, connected, lastExchange}]}`:
/// runs one sync pass on this worker and answers what it moved with each
/// peer ([`rocky_prism::PeerSync`]), and every peer this replica knows with
/// when it last exchanged with it (unix seconds). An exchange with node X
/// that completed, synced every scope and pulled nothing means this replica
/// holds everything X held then: the check before a replica is retired
/// (docs/rocky-v73-migration.md). A pass that reached no peer is `503`.
pub async fn get_rocky_sync(State(state): State<AppState>) -> Response {
    let pass = match state.client.sync_pass().await {
        Ok(pass) => pass,
        Err(err) => return unavailable("rocky sync pass", err),
    };
    let peers: Vec<serde_json::Value> = match state.client.rocky_status().await {
        Ok(status) => status
            .peers()
            .into_iter()
            .map(|p| {
                json!({
                    "node": p.device.to_string(),
                    "connected": p.connected,
                    "lastExchange": p.last_exchange.map(|t| t.unix_micros().div_euclid(1_000_000)),
                })
            })
            .collect(),
        Err(err) => return unavailable("rocky status", err),
    };
    (
        StatusCode::OK,
        Json(json!({ "pass": pass, "peers": peers })),
    )
        .into_response()
}

#[derive(Deserialize)]
pub struct StatusQuery {
    #[serde(default)]
    sync: Option<String>,
}

/// How long `GET /v1/rocky/status?sync=1` waits for the sync pass.
const STATUS_SYNC_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(90);

/// `GET /v1/rocky/status[?sync=1]`: Rocky's status of this replica as Rocky
/// serializes it, and with `sync=1` one sync pass's report (or the error, or
/// a timeout after 90 s). Read-only diagnostics: blocker kinds, scope and
/// node ids, counts and timestamps, never row contents.
pub async fn get_rocky_status(
    State(state): State<AppState>,
    axum::extract::Query(query): axum::extract::Query<StatusQuery>,
) -> Response {
    let status = match state.client.rocky_status().await {
        Ok(status) => status,
        Err(err) => return unavailable("rocky status", err),
    };
    let mut body = json!({ "status": status });
    if matches!(query.sync.as_deref(), Some("1" | "true")) {
        body["sync"] =
            match tokio::time::timeout(STATUS_SYNC_TIMEOUT, state.client.rocky_sync_report()).await
            {
                Ok(Ok(report)) => json!({ "report": report }),
                Ok(Err(err)) => json!({ "error": err.to_string() }),
                Err(_) => json!({ "error": "timed out after 90 s" }),
            };
    }
    (StatusCode::OK, Json(body)).into_response()
}

/// `GET /v1/rocky/link-requests` → `{requests: [{device, code, received,
/// approved}]}`: new devices asking to link to this worker's person. Moving
/// the owner's worker to a new replica file links a new owner device
/// (`prism-worker link-owner`) to pod 0, whose person is the owner.
pub async fn get_rocky_link_requests(State(state): State<AppState>) -> Response {
    match state.client.link_requests().await {
        Ok(requests) => (StatusCode::OK, Json(json!({ "requests": requests }))).into_response(),
        Err(err) => unavailable("rocky link requests", err),
    }
}

/// The invitation labels of the devices that should be Rocky admins: every
/// worker pod (`prism-worker-<n>`, as pods ask `POST /v1/rocky/invite`) and
/// every dev host's `prism host` (`prism-host-<machine>`). Owner decision of
/// 2026-12-01: they all seal and compact, so no replica fills up while
/// another is away. The phone and the Macs stay ordinary members.
pub const ADMIN_LABEL_PREFIXES: [&str; 2] = ["prism-worker-", "prism-host-"];

fn should_be_admin(member: &rocky_prism::RockyMember) -> bool {
    let labelled = |label: &Option<String>| {
        label
            .as_deref()
            .is_some_and(|l| ADMIN_LABEL_PREFIXES.iter().any(|p| l.starts_with(p)))
    };
    labelled(&member.label) || member.devices.iter().any(|d| labelled(&d.label))
}

/// The members [`ADMIN_LABEL_PREFIXES`] names that aren't admins yet and
/// have a live (linked) device: a pod or host replaced since (its PVC or
/// data directory rebuilt) has none left, and would only take one of
/// Rocky's 32 admin places. Never one [`superseded`]: a pod or host that
/// joined again as a new person keeps its old device linked until it is
/// unlinked, and that old person must not become an admin.
pub fn admin_candidates(members: &[rocky_prism::RockyMember]) -> Vec<String> {
    let replaced = superseded(members);
    members
        .iter()
        .filter(|m| !m.admin && !m.owner && should_be_admin(m) && !m.devices.is_empty())
        .filter(|m| !replaced.contains(&m.person))
        .map(|m| m.person.clone())
        .collect()
}

/// The members [`ADMIN_LABEL_PREFIXES`] names whose label a member who
/// joined later carries too: a pod or host that joined again (a new replica
/// file, a rebuilt volume) is a new person under the same invitation label,
/// and the old one is replaced, even while its old device is still linked.
/// Same-second rejoins break ties deterministically by person ID, so exactly
/// one person per label is eligible. Never the owner.
pub fn superseded(members: &[rocky_prism::RockyMember]) -> Vec<String> {
    members
        .iter()
        .filter(|m| !m.owner && should_be_admin(m))
        .filter(|m| {
            m.label.as_deref().is_some_and(|label| {
                let m_key = (m.joined, m.person.to_ascii_lowercase());
                members.iter().any(|n| {
                    n.person != m.person
                        && !n.devices.is_empty()
                        && (n.joined, n.person.to_ascii_lowercase()) > m_key
                        && n.label
                            .as_deref()
                            .is_some_and(|l| l.eq_ignore_ascii_case(label))
                })
            })
        })
        .map(|m| m.person.clone())
        .collect()
}

/// The admins [`ADMIN_LABEL_PREFIXES`] names that have no live device left
/// (replaced pods, retired hosts): their admin standing ends, so pod
/// rebuilds don't fill Rocky's 32 admin places. Never the owner or this
/// device's own person.
pub fn stale_admins(members: &[rocky_prism::RockyMember]) -> Vec<String> {
    members
        .iter()
        .filter(|m| m.admin && !m.owner && should_be_admin(m) && m.devices.is_empty())
        .map(|m| m.person.clone())
        .collect()
}

/// The admins among `members` with a device whose node is in `retired`
/// (hex): hosts the leader forgot (`rocky_prism::PrismClient::retire_host`).
/// They are demoted first, since Rocky lets nobody unlink an admin's device,
/// and then unlinked. Never the owner.
pub fn retired_admins(members: &[rocky_prism::RockyMember], retired: &[String]) -> Vec<String> {
    members
        .iter()
        .filter(|m| {
            m.admin
                && !m.owner
                && m.devices
                    .iter()
                    .any(|d| retired.iter().any(|r| r.eq_ignore_ascii_case(&d.node)))
        })
        .map(|m| m.person.clone())
        .collect()
}

/// Finishes the hosts the leader forgot (`PrismClient::retire_host`) once
/// they are demoted: a device no member holds any more is gone (ending an
/// admin ends its identity, devices and all), and one a non-admin still
/// holds is unlinked here. Either way it stops being a peer everywhere and
/// its retired mark is cleared. One still an admin (the demotion hasn't
/// landed yet) waits for the next run. Returns the machines it finished.
pub async fn finish_retired_hosts(client: &rocky_prism::PrismClient) -> Vec<String> {
    let retired = match client.retired_hosts().await {
        Ok(r) => r,
        Err(err) => {
            eprintln!("prism-worker: reading retired hosts failed: {err}");
            return Vec::new();
        }
    };
    let members = match client.members().await {
        Ok(rocky_prism::Members::Listed(m)) => m,
        _ => return Vec::new(),
    };
    let mut done = Vec::new();
    for (machine, node) in retired {
        let holder = members
            .iter()
            .find(|m| m.devices.iter().any(|d| d.node.eq_ignore_ascii_case(&node)));
        let gone = match holder {
            None => true,
            Some(m) if m.admin => false,
            Some(_) => matches!(
                client.unlink_node(&node).await,
                Ok(rocky_prism::Unlink::Unlinked | rocky_prism::Unlink::UnknownDevice)
            ),
        };
        if !gone {
            eprintln!(
                "prism-worker: rocky: retired host {machine} is still an admin; the next run finishes it"
            );
            continue;
        }
        if let Err(err) = client.clear_retired(&machine).await {
            eprintln!("prism-worker: clearing retired host {machine} failed: {err}");
            continue;
        }
        println!("prism-worker: rocky: retired host {machine} ({node}) is gone from the mesh");
        done.push(machine);
    }
    done
}

/// [`admin_candidates`] less the retired hosts' persons, and [`stale_admins`]
/// plus [`retired_admins`]: whom `make-admins` promotes and whom it demotes.
pub(crate) fn promotions_and_demotions(
    members: &[rocky_prism::RockyMember],
    retired: &[String],
) -> (Vec<String>, Vec<String>) {
    let gone_by_retirement = retired_admins(members, retired);
    let retired_people: Vec<&str> = members
        .iter()
        .filter(|m| {
            m.devices
                .iter()
                .any(|d| retired.iter().any(|r| r.eq_ignore_ascii_case(&d.node)))
        })
        .map(|m| m.person.as_str())
        .collect();
    let promote = admin_candidates(members)
        .into_iter()
        .filter(|p| !retired_people.contains(&p.as_str()))
        .collect();
    let mut demote = stale_admins(members);
    for p in gone_by_retirement {
        if !demote.contains(&p) {
            demote.push(p);
        }
    }
    (promote, demote)
}

/// `GET /v1/rocky/mesh-leader` → `{"leader": "...", "epoch": N, "previous":
/// "...", "idle": {"epoch": N, "by": "..."}}`: the replicated mesh leadership
/// state.
pub async fn get_mesh_leader(State(state): State<AppState>) -> Response {
    match state.client.mesh_leader_state().await {
        Ok(mesh) => (StatusCode::OK, Json(mesh)).into_response(),
        Err(err) => (StatusCode::INTERNAL_SERVER_ERROR, err.to_string()).into_response(),
    }
}

/// `PUT /v1/rocky/mesh-leader` `{"leader": "lease" | "<machine>", "force"?: bool}`:
/// switches the named mesh leader, bumping its epoch; naming the current
/// leader changes nothing. When `force: true`, writes `mesh.idle` immediately
/// so the new leader does not wait for a dead previous leader.
pub async fn put_mesh_leader(
    State(state): State<AppState>,
    Json(body): Json<serde_json::Value>,
) -> Response {
    let Some(leader) = body.get("leader").and_then(serde_json::Value::as_str) else {
        return (StatusCode::BAD_REQUEST, "leader (string) is required").into_response();
    };
    if leader != rocky_prism::MESH_LEADER_LEASE && !crate::auth::is_valid_machine_name(leader) {
        return (
            StatusCode::BAD_REQUEST,
            "leader must be \"lease\" or a valid machine name",
        )
            .into_response();
    }
    let force = body
        .get("force")
        .and_then(serde_json::Value::as_bool)
        .unwrap_or(false);
    let now = (state.now_fn)();
    match state.client.set_mesh_leader(leader, force, now).await {
        Ok(mesh) => (StatusCode::OK, Json(mesh)).into_response(),
        Err(err) => (StatusCode::INTERNAL_SERVER_ERROR, err.to_string()).into_response(),
    }
}

/// `GET /v1/rocky/admins` → `{self: {person, node, admin, owner}, pending:
/// [person], stale: [person], superseded: [person]}`: whether this worker is
/// an admin, and (on an admin) the pods and hosts that still wait for the
/// root holder, the gone ones that are still admins, and the replaced ones
/// ([`superseded`]; `make-admins` demotes those only when named in `demote`).
pub async fn get_rocky_admins(State(state): State<AppState>) -> Response {
    let me = match state.client.admin_status().await {
        Ok(me) => me,
        Err(err) => return unavailable("rocky admin status", err),
    };
    let retired: Vec<String> = match state.client.retired_hosts().await {
        Ok(r) => r.into_iter().map(|(_, node)| node).collect(),
        Err(err) => return unavailable("retired hosts", err),
    };
    let null = serde_json::Value::Null;
    let (pending, stale, replaced) = match state.client.members().await {
        Ok(rocky_prism::Members::Listed(members)) => {
            let (promote, demote) = promotions_and_demotions(&members, &retired);
            (json!(promote), json!(demote), json!(superseded(&members)))
        }
        Ok(rocky_prism::Members::NotAdmin) => (null.clone(), null.clone(), null),
        Err(err) => return unavailable("rocky members", err),
    };
    (
        StatusCode::OK,
        Json(json!({ "self": me, "pending": pending, "stale": stale, "superseded": replaced })),
    )
        .into_response()
}

/// The routes served on the workers' internal edge port (8081), which no
/// ingress exposes: the root holder's admin promotion, so the root key
/// never travels through prism.quickme.at.
pub fn internal_router(state: AppState) -> axum::Router {
    HttpRoutes::new(state)
        .route(
            "/v1/rocky/admins",
            SurfacePermission::Admin,
            axum::routing::get(get_rocky_admins).post(post_rocky_admins),
        )
        .route(
            "/v1/rocky/rejoined",
            SurfacePermission::Admin,
            axum::routing::post(post_rocky_rejoined),
        )
        .into_router()
}

#[derive(Deserialize)]
struct AdminsBody {
    /// The database's root key phrase. Lent to Rocky for this call only:
    /// never stored, logged or answered.
    root: String,
    /// Persons (hex) to promote; none: every [`admin_candidates`] member,
    /// and (without `demote`) every [`stale_admins`] member is demoted.
    #[serde(default)]
    people: Vec<String>,
    /// Persons (hex) to demote, first and exactly these: the old persons of
    /// pods and hosts that joined again. When present (even empty), no other
    /// member is demoted and no retired host finished; a person in it is
    /// never promoted in the same call.
    #[serde(default)]
    demote: Option<Vec<String>>,
}

/// `POST /v1/rocky/admins` `{root, people?, demote?}` → `{promotions:
/// [{person, outcome, error?}], demotions: [...]}`: makes live worker pods
/// and `prism host`s Rocky admins with the root key, and (without `people`
/// or `demote`) ends the admin standing of those gone. With `demote` it
/// demotes exactly those persons first, then promotes `people` or every
/// candidate but them. Only an admin replica can (the
/// one that created the database, or any pod or host already promoted);
/// another answers 403 `not_admin`
/// rather than pass the root key on. The admin token (from
/// `PRISM_EVENT_KEY`) lets a caller ask; the root key is the real gate.
pub async fn post_rocky_admins(State(state): State<AppState>, body: Bytes) -> Response {
    if body.len() > MAX_ADMIN_BODY {
        return error(
            StatusCode::PAYLOAD_TOO_LARGE,
            "The request body is too large.",
            "invalid",
        );
    }
    let Ok(req) = serde_json::from_slice::<AdminsBody>(&body) else {
        return error(
            StatusCode::BAD_REQUEST,
            "The request body must be {\"root\": root key phrase, \"people\"?: [person], \
             \"demote\"?: [person]}.",
            "invalid",
        );
    };
    if let Some(demote) = req.demote {
        return demote_then_promote(&state, req.root, req.people, demote).await;
    }
    let members = match state.client.members().await {
        Ok(rocky_prism::Members::Listed(members)) => members,
        Ok(rocky_prism::Members::NotAdmin) => {
            return error(
                StatusCode::FORBIDDEN,
                "This worker is not a Rocky admin; promote on an admin replica.",
                "not_admin",
            );
        }
        Err(err) => return unavailable("rocky members", err),
    };
    let retired = match state.client.retired_hosts().await {
        Ok(r) => r,
        Err(err) => return unavailable("retired hosts", err),
    };
    let retired_nodes: Vec<String> = retired.iter().map(|(_, node)| node.clone()).collect();
    let everyone = req.people.is_empty();
    let (people, gone) = if everyone {
        promotions_and_demotions(&members, &retired_nodes)
    } else {
        let replaced = superseded(&members);
        if let Some(old) = req
            .people
            .iter()
            .find(|p| replaced.iter().any(|r| r.eq_ignore_ascii_case(p.trim())))
        {
            return error(
                StatusCode::BAD_REQUEST,
                format!("{old} is superseded by a newer member with the same label."),
                "invalid",
            );
        }
        (req.people, Vec::new())
    };
    let promotions = match state.client.make_admins(&people, &req.root).await {
        Ok(promotions) => promotions,
        Err(err) => return promotion_error(err),
    };
    let demotions = if gone.is_empty() {
        Vec::new()
    } else {
        match state.client.revoke_admins(&gone, &req.root).await {
            Ok(demotions) => demotions,
            Err(err) => return promotion_error(err),
        }
    };
    for p in promotions.iter().chain(&demotions) {
        println!(
            "prism-worker: rocky: admin standing of {}: {:?}",
            p.person, p.outcome
        );
    }
    // The hosts the leader forgot: demoted above (which ends an admin's
    // identity and its devices with it), or unlinked now.
    let unlinked = if everyone {
        finish_retired_hosts(&state.client).await
    } else {
        Vec::new()
    };
    (
        StatusCode::OK,
        Json(json!({ "promotions": promotions, "demotions": demotions, "unlinked": unlinked })),
    )
        .into_response()
}

/// `POST /v1/rocky/admins` with `demote`: demotes exactly `demote` first
/// (which frees their admin places and ends their identities, their devices
/// with them), then promotes `people`, or every candidate
/// ([`promotions_and_demotions`]) that isn't in `demote`. An explicit empty
/// `demote` list promotes without demoting anyone.
async fn demote_then_promote(
    state: &AppState,
    root: String,
    people_req: Vec<String>,
    demote: Vec<String>,
) -> Response {
    let named =
        |list: &[String], p: &str| list.iter().any(|d| d.trim().eq_ignore_ascii_case(p.trim()));
    if let Some(both) = people_req.iter().find(|p| named(&demote, p)) {
        return error(
            StatusCode::BAD_REQUEST,
            format!("{both} is both to promote and to demote."),
            "invalid",
        );
    }
    let demotions = if demote.is_empty() {
        Vec::new()
    } else {
        match state.client.revoke_admins(&demote, &root).await {
            Ok(demotions) => demotions,
            Err(err) => return promotion_error(err),
        }
    };
    let members = match state.client.members().await {
        Ok(rocky_prism::Members::Listed(members)) => members,
        Ok(rocky_prism::Members::NotAdmin) => {
            return error(
                StatusCode::FORBIDDEN,
                "This worker is not a Rocky admin; promote on an admin replica.",
                "not_admin",
            );
        }
        Err(err) => return unavailable("rocky members", err),
    };
    let people = if people_req.is_empty() {
        let retired: Vec<String> = match state.client.retired_hosts().await {
            Ok(r) => r.into_iter().map(|(_, node)| node).collect(),
            Err(err) => return unavailable("retired hosts", err),
        };
        promotions_and_demotions(&members, &retired)
            .0
            .into_iter()
            .filter(|p| !named(&demote, p))
            .collect()
    } else {
        let replaced = superseded(&members);
        if let Some(old) = people_req
            .iter()
            .find(|p| replaced.iter().any(|r| r.eq_ignore_ascii_case(p.trim())))
        {
            return error(
                StatusCode::BAD_REQUEST,
                format!("{old} is superseded by a newer member with the same label."),
                "invalid",
            );
        }
        people_req
    };
    let promotions = match state.client.make_admins(&people, &root).await {
        Ok(promotions) => promotions,
        Err(err) => return promotion_error(err),
    };
    for p in demotions.iter().chain(&promotions) {
        println!(
            "prism-worker: rocky: admin standing of {}: {:?}",
            p.person, p.outcome
        );
    }
    (
        StatusCode::OK,
        Json(json!({ "promotions": promotions, "demotions": demotions, "unlinked": [] })),
    )
        .into_response()
}

/// What [`rejoined_standing`] found for a worker pod that joined again.
#[derive(Debug, PartialEq, Eq)]
pub(crate) enum Rejoined {
    /// A former person under its label was an admin: promote this one.
    Restore { former: String },
    /// No former person under its label was an admin: nothing to restore.
    NotFormerAdmin,
    /// An admin or the owner already.
    AlreadyAdmin,
    /// Not a member here (yet): the join may still be on its way.
    Unknown,
    /// Refused: not a worker pod's label, another label, or not the newest
    /// person under it.
    Refused(String),
}

/// Whether `person`, a worker pod (`prism-worker-<n>`, its invitation label
/// `name`) that set its replica aside and joined again as a new person,
/// gets back the admin standing its former person had. Only the newest live
/// person under the label ([`superseded`]), and only when an older person
/// under the same label is an admin: pod 0 restores a standing, it never
/// grants a new one.
pub(crate) fn rejoined_standing(
    members: &[rocky_prism::RockyMember],
    name: &str,
    person: &str,
) -> Rejoined {
    let follower = name
        .strip_prefix(ADMIN_LABEL_PREFIXES[0])
        .is_some_and(|ordinal| {
            !ordinal.is_empty()
                && !ordinal.starts_with('0')
                && ordinal.bytes().all(|b| b.is_ascii_digit())
        });
    if !follower {
        return Rejoined::Refused(format!("{name:?} is not a worker pod's name"));
    }
    let same_label = |m: &rocky_prism::RockyMember| {
        m.label
            .as_deref()
            .is_some_and(|l| l.eq_ignore_ascii_case(name))
    };
    let Some(new) = members
        .iter()
        .find(|m| m.person.eq_ignore_ascii_case(person.trim()))
    else {
        return Rejoined::Unknown;
    };
    if !same_label(new) || new.devices.is_empty() {
        return Rejoined::Refused(format!("{} is no live member labelled {name}", new.person));
    }
    if new.admin || new.owner {
        return Rejoined::AlreadyAdmin;
    }
    if superseded(members).contains(&new.person) {
        return Rejoined::Refused(format!(
            "{} is superseded by a newer member labelled {name}",
            new.person
        ));
    }
    let key = |m: &rocky_prism::RockyMember| (m.joined, m.person.to_ascii_lowercase());
    members
        .iter()
        .filter(|m| m.person != new.person && m.admin && !m.owner && same_label(m))
        .filter(|m| key(m) < key(new))
        .max_by_key(|m| key(m))
        .map_or(Rejoined::NotFormerAdmin, |m| Rejoined::Restore {
            former: m.person.clone(),
        })
}

/// The root key phrase this replica holds for [`post_rocky_rejoined`]:
/// `PRISM_ROOT(_FILE)` when set, otherwise the `prism-root.key` generated
/// when pod 0 created the database. A linked owner replacement can leave
/// that key in a set-aside directory on the same volume. Rocky verifies
/// that the key belongs to this database before promoting anyone.
fn held_root(data_dir: &std::path::Path) -> Option<String> {
    let read = |dir: &std::path::Path| {
        let path = dir.join("prism-root.key");
        if !std::fs::symlink_metadata(&path).ok()?.is_file() {
            return None;
        }
        std::fs::read_to_string(path)
            .ok()
            .map(|root| root.trim().to_owned())
            .filter(|root| !root.is_empty())
    };
    crate::auth::secret("PRISM_ROOT")
        .or_else(|| read(data_dir))
        .or_else(|| {
            crate::provision::asides(data_dir)
                .ok()?
                .iter()
                .find_map(|dir| read(dir))
        })
}

#[derive(Deserialize)]
struct RejoinedBody {
    /// The pod's name, its invitation label (`prism-worker-<n>`).
    name: String,
    /// The person (hex) the pod joined as.
    person: String,
}

/// `POST /v1/rocky/rejoined` `{name, person}` → `{person, outcome, error?,
/// former?}`: a worker pod that set its replica aside and joined again
/// (`provision::open`) asks pod 0 for the admin standing its former person
/// had ([`rejoined_standing`]), so nobody has to run `make-admins` after it.
/// Pod 0 promotes it with the root key it holds ([`held_root`]); it never
/// demotes anyone: the former person stays an admin, its device linked,
/// until `make-admins --demote` ends it. `outcome` is `promoted`,
/// `alreadyAdmin`, `notFormerAdmin` (nothing to restore) or `refused`;
/// `404 unknown_person` while the join hasn't reached this replica, `409
/// no_root_key` when this replica holds no root key (run `make-admins`).
/// Served on the internal edge port only, like `/v1/rocky/admins`.
pub async fn post_rocky_rejoined(State(state): State<AppState>, body: Bytes) -> Response {
    if state.node != "prism-worker-0" {
        return error(StatusCode::NOT_FOUND, "Ask pod 0.", "not_bootstrap");
    }
    if body.len() > MAX_ADMIN_BODY {
        return error(
            StatusCode::PAYLOAD_TOO_LARGE,
            "The request body is too large.",
            "invalid",
        );
    }
    let Ok(req) = serde_json::from_slice::<RejoinedBody>(&body) else {
        return error(
            StatusCode::BAD_REQUEST,
            "The request body must be {\"name\": pod name, \"person\": person}.",
            "invalid",
        );
    };
    let members = match state.client.members().await {
        Ok(rocky_prism::Members::Listed(members)) => members,
        Ok(rocky_prism::Members::NotAdmin) => {
            return error(
                StatusCode::FORBIDDEN,
                "This worker is not a Rocky admin; ask pod 0.",
                "not_admin",
            );
        }
        Err(err) => return unavailable("rocky members", err),
    };
    let (person, name) = (req.person.trim().to_ascii_lowercase(), req.name.trim());
    let answer = |outcome: rocky_prism::PromotionOutcome, former: Option<&str>| {
        let mut body = json!(rocky_prism::Promotion {
            person: person.clone(),
            outcome
        });
        if let Some(former) = former {
            body["former"] = json!(former);
        }
        (StatusCode::OK, Json(body)).into_response()
    };
    let former = match rejoined_standing(&members, name, &person) {
        Rejoined::Restore { former } => former,
        Rejoined::AlreadyAdmin => {
            return answer(rocky_prism::PromotionOutcome::AlreadyAdmin, None);
        }
        Rejoined::NotFormerAdmin => {
            println!(
                "prism-worker: rocky: {name} joined again as {person}; no former person under \
                 its name was an admin, so there is no admin standing to restore"
            );
            let body = json!({ "person": person, "outcome": "notFormerAdmin" });
            return (StatusCode::OK, Json(body)).into_response();
        }
        Rejoined::Unknown => {
            return error(
                StatusCode::NOT_FOUND,
                format!("{person} is not a member here yet."),
                "unknown_person",
            );
        }
        Rejoined::Refused(why) => {
            println!("prism-worker: rocky: not restoring the admin standing of {name}: {why}");
            return error(StatusCode::BAD_REQUEST, why, "invalid");
        }
    };
    let Some(root) = held_root(&state.data_dir) else {
        println!(
            "prism-worker: rocky: {name} joined again as {person} and its former person \
             {former} was an admin, but this replica holds no root key: run make-admins"
        );
        return error(
            StatusCode::CONFLICT,
            "This replica holds no root key (PRISM_ROOT_FILE or prism-root.key); run \
             `prism-worker make-admins`.",
            "no_root_key",
        );
    };
    let promotion = match state.client.make_admins(&[person.clone()], &root).await {
        Ok(mut promotions) if !promotions.is_empty() => promotions.remove(0),
        Ok(_) => return unavailable("rocky admin promotion", "no outcome"),
        Err(err) => return promotion_error(err),
    };
    println!(
        "prism-worker: rocky: admin restoration for {name} (person {person}, former admin \
         {former}): {:?}",
        promotion.outcome
    );
    answer(promotion.outcome, Some(&former))
}

fn promotion_error(err: rocky_prism::PrismError) -> Response {
    match err {
        rocky_prism::PrismError::InvalidInput(message) if message.contains("not a Rocky admin") => {
            error(StatusCode::FORBIDDEN, message, "not_admin")
        }
        rocky_prism::PrismError::InvalidInput(message) => {
            error(StatusCode::BAD_REQUEST, message, "invalid")
        }
        err => unavailable("rocky admin promotion", err),
    }
}

/// `make-admins`' arguments after the worker URL: the persons to promote,
/// and those after `--demote` (`--demote <person>` or `--demote=<person>`,
/// repeated) to demote.
pub fn make_admins_args(args: &[&str]) -> Result<(Vec<String>, Vec<String>), String> {
    let (mut people, mut demote) = (Vec::new(), Vec::new());
    let mut args = args.iter();
    while let Some(arg) = args.next() {
        if *arg == "--demote" {
            let person = args.next().ok_or("--demote needs a person")?;
            demote.push((*person).to_owned());
        } else if let Some(person) = arg.strip_prefix("--demote=") {
            demote.push(person.to_owned());
        } else if arg.starts_with("--") {
            return Err(format!("make-admins: unknown option {arg}"));
        } else {
            people.push((*arg).to_owned());
        }
    }
    Ok((people, demote))
}

/// The persons in `text` (as `PRISM_DEMOTE_FILE` holds them): separated by
/// whitespace or commas, `#` starting a comment to the end of the line.
pub fn persons_in(text: &str) -> Vec<String> {
    text.lines()
        .map(|line| line.split('#').next().unwrap_or_default())
        .flat_map(|line| line.split([',', ' ', '\t']))
        .map(str::trim)
        .filter(|p| !p.is_empty())
        .map(str::to_owned)
        .collect()
}

/// `prism-worker make-admins <worker url> [person...] [--demote <person>...]`:
/// the root holder's one-shot (a Job like `deploy/jobs/rocky-make-admins.yaml`,
/// or a shell with the root from sops). Reads the root key phrase from
/// `PRISM_ROOT_FILE` and the admin token from `PRISM_EVENT_KEY(_FILE)`, and
/// more persons to demote from `PRISM_DEMOTE_FILE` if that file exists. Asks
/// the worker (an admin replica, on its internal port 8081) to promote
/// `people`, or every live pod and host that isn't an admin yet, and to
/// demote exactly `demote` first, or without it the gone ones, and prints
/// the outcome. The root key is sent to that worker for the one call and
/// never printed.
pub async fn make_admins_command(
    worker: &str,
    people: &[String],
    demote: &[String],
) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let mut demote = demote.to_vec();
    let mut explicit_demote = !demote.is_empty();
    if let Ok(path) = std::env::var("PRISM_DEMOTE_FILE")
        && std::path::Path::new(&path).exists()
    {
        explicit_demote = true;
        demote.extend(persons_in(&std::fs::read_to_string(&path)?));
    }
    let root = crate::auth::secret("PRISM_ROOT")
        .ok_or("PRISM_ROOT_FILE must name the file with the root key phrase (prism-root.key)")?;
    rocky_prism::parse_root_key(&root)?;
    let key = crate::auth::secret("PRISM_EVENT_KEY")
        .ok_or("PRISM_EVENT_KEY(_FILE) is needed for the admin token")?;
    let token = crate::auth::admin_token(key.as_bytes()).ok_or("PRISM_EVENT_KEY is too short")?;
    let http = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(120))
        .build()?;
    let url = format!("{}/v1/rocky/admins", worker.trim_end_matches('/'));
    let payload = if explicit_demote {
        json!({ "root": root, "people": people, "demote": demote })
    } else {
        json!({ "root": root, "people": people })
    };
    let resp = http
        .post(&url)
        .bearer_auth(token)
        .json(&payload)
        .send()
        .await?;
    let status = resp.status();
    let body: serde_json::Value = resp.json().await.unwrap_or_default();
    println!("{}", serde_json::to_string_pretty(&body)?);
    if !status.is_success() {
        return Err(format!("{url} answered HTTP {}", status.as_u16()).into());
    }
    let refused = ["promotions", "demotions"]
        .iter()
        .filter_map(|k| body[*k].as_array())
        .flatten()
        .filter(|p| p["outcome"] == "refused")
        .count();
    if refused > 0 {
        return Err(format!("{refused} promotion(s) refused").into());
    }
    Ok(())
}

#[derive(Deserialize)]
struct ApproveLinkBody {
    device: String,
    code: String,
}

/// `POST /v1/rocky/approve-link` `{device, code}`: approves a new device of
/// this worker's person, once its code matches the one the new device shows.
pub async fn post_rocky_approve_link(State(state): State<AppState>, body: Bytes) -> Response {
    if body.len() > MAX_ADMIN_BODY {
        return error(
            StatusCode::PAYLOAD_TOO_LARGE,
            "The request body is too large.",
            "invalid",
        );
    }
    let Ok(req) = serde_json::from_slice::<ApproveLinkBody>(&body) else {
        return error(
            StatusCode::BAD_REQUEST,
            "The request body must be {\"device\": node key, \"code\": link code}.",
            "invalid",
        );
    };
    match state.client.approve_link(&req.device, &req.code).await {
        Ok(()) => {
            println!(
                "prism-worker: rocky: approved the link of device {}",
                req.device.trim()
            );
            (
                StatusCode::OK,
                Json(json!({ "approved": req.device.trim() })),
            )
                .into_response()
        }
        Err(rocky_prism::PrismError::InvalidInput(message)) => {
            error(StatusCode::BAD_REQUEST, message, "invalid")
        }
        Err(err) => unavailable("rocky approve link", err),
    }
}

/// The most nodes one `POST /v1/rocky/unlink` ends.
const MAX_UNLINK_NODES: usize = 64;

#[derive(Deserialize)]
struct UnlinkBody {
    nodes: Vec<String>,
}

/// `POST /v1/rocky/unlink` `{nodes: [hex]}` → `{unlinked, unknown}`: ends the
/// member devices of replaced or deleted pods, so no peer keeps dialing them.
/// Only the database's issuer (the device that created it) ends another
/// person's device, so another worker passes the whole request to pod 0.
pub async fn post_rocky_unlink(State(state): State<AppState>, body: Bytes) -> Response {
    if body.len() > MAX_ADMIN_BODY {
        return error(
            StatusCode::PAYLOAD_TOO_LARGE,
            "The request body is too large.",
            "invalid",
        );
    }
    let Ok(req) = serde_json::from_slice::<UnlinkBody>(&body) else {
        return error(
            StatusCode::BAD_REQUEST,
            "The request body must be {\"nodes\": [node key, ...]}.",
            "invalid",
        );
    };
    let mut nodes: Vec<String> = Vec::new();
    for node in &req.nodes {
        let node = node.trim().to_ascii_lowercase();
        if node.len() != 64 || !node.bytes().all(|b| b.is_ascii_hexdigit()) {
            return error(
                StatusCode::BAD_REQUEST,
                format!("{node:?} is not a node key (64 hex digits)."),
                "invalid",
            );
        }
        if !nodes.contains(&node) {
            nodes.push(node);
        }
    }
    if nodes.is_empty() || nodes.len() > MAX_UNLINK_NODES {
        return error(
            StatusCode::BAD_REQUEST,
            format!("Name between 1 and {MAX_UNLINK_NODES} nodes."),
            "invalid",
        );
    }
    match state.client.node().await {
        Ok(own) if nodes.contains(&own) => {
            return error(
                StatusCode::BAD_REQUEST,
                "That is this worker's own node; unlink it from another device.",
                "invalid",
            );
        }
        Ok(_) => {}
        Err(err) => return unavailable("rocky node", err),
    }
    // Rocky signs and replicates each revocation while the replay saturates
    // its database thread, so a call can outlast the caller's connection.
    // The run finishes and logs every node either way.
    let client = std::sync::Arc::clone(&state.client);
    let run = tokio::spawn(async move { unlink_nodes(&client, nodes).await });
    let outcome = match run.await {
        Ok(outcome) => outcome,
        Err(err) => return unavailable("rocky unlink", err),
    };
    match outcome {
        UnlinkRun::Done { unlinked, unknown } => (
            StatusCode::OK,
            Json(json!({ "unlinked": unlinked, "unknown": unknown })),
        )
            .into_response(),
        UnlinkRun::NotIssuer => {
            let body = json!({ "nodes": req.nodes });
            match proxy_to_bootstrap(
                &state,
                reqwest::Method::POST,
                "/v1/rocky/unlink",
                Some(body),
            )
            .await
            {
                Some(proxied) => proxied,
                None => error(
                    StatusCode::FORBIDDEN,
                    "This worker's device can't end other members' devices; only the one that created the database can.",
                    "not_issuer",
                ),
            }
        }
        UnlinkRun::Invalid(message) => error(StatusCode::BAD_REQUEST, message, "invalid"),
        UnlinkRun::Failed {
            unlinked,
            unknown,
            failed,
            error: message,
        } => (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "error": format!("Ending {failed} failed: {message}"),
                "code": "unavailable",
                "unlinked": unlinked,
                "unknown": unknown,
            })),
        )
            .into_response(),
    }
}

/// How a run of `unlink_nodes` ended.
enum UnlinkRun {
    Done {
        unlinked: Vec<String>,
        unknown: Vec<String>,
    },
    /// This device is not the issuer; nothing was ended.
    NotIssuer,
    /// The first node was refused as input; nothing was ended.
    Invalid(String),
    /// Ending `failed` failed; the nodes before it were handled, the rest
    /// were not tried.
    Failed {
        unlinked: Vec<String>,
        unknown: Vec<String>,
        failed: String,
        error: String,
    },
}

/// Ends `nodes` in order, logging each outcome and the run's end.
async fn unlink_nodes(client: &rocky_prism::PrismClient, nodes: Vec<String>) -> UnlinkRun {
    let (mut unlinked, mut unknown) = (Vec::new(), Vec::new());
    for node in nodes {
        let fail = |unlinked: Vec<String>, unknown: Vec<String>, error: String| {
            eprintln!("prism-worker: rocky: unlinking node {node} failed: {error}");
            UnlinkRun::Failed {
                unlinked,
                unknown,
                failed: node.clone(),
                error,
            }
        };
        match client.unlink_node(&node).await {
            Ok(rocky_prism::Unlink::Unlinked) => {
                println!("prism-worker: rocky: unlinked node {node}");
                unlinked.push(node);
            }
            Ok(rocky_prism::Unlink::UnknownDevice) => {
                println!("prism-worker: rocky: no member has node {node}");
                unknown.push(node);
            }
            // Being the issuer is this device's, not the node's, so the
            // first node tells: nothing is ended yet when it refuses.
            Ok(rocky_prism::Unlink::NotIssuer) if unlinked.is_empty() && unknown.is_empty() => {
                return UnlinkRun::NotIssuer;
            }
            Ok(rocky_prism::Unlink::NotIssuer) => {
                return fail(
                    unlinked,
                    unknown,
                    "this device lost the issuing authority".into(),
                );
            }
            Err(rocky_prism::PrismError::InvalidInput(message))
                if unlinked.is_empty() && unknown.is_empty() =>
            {
                return UnlinkRun::Invalid(message);
            }
            Err(err) => return fail(unlinked, unknown, err.to_string()),
        }
    }
    println!(
        "prism-worker: rocky: unlink finished: {} unlinked, {} unknown",
        unlinked.len(),
        unknown.len()
    );
    UnlinkRun::Done { unlinked, unknown }
}

/// `GET /v1/machines`: how the worker reaches each machine.
pub async fn get_machines(State(state): State<AppState>) -> Response {
    match crate::machines::list_machines(
        &state.client,
        &state.cfg,
        &state.secrets,
        (state.now_fn)(),
    )
    .await
    {
        Ok(view) => (StatusCode::OK, Json(view)).into_response(),
        Err(err) => unavailable("machine list", err),
    }
}

/// `PUT` and `DELETE /v1/placement/account-limits/{account}`: sets or
/// removes an account's temporary placement limit (`prism account-limit`).
pub async fn put_account_limit(
    State(state): State<AppState>,
    Path(account): Path<String>,
    body: Bytes,
) -> Response {
    if body.len() > MAX_ADMIN_BODY {
        return error(StatusCode::PAYLOAD_TOO_LARGE, "Body too large.", "invalid");
    }
    let Ok(limit) = serde_json::from_slice::<rocky_prism::PlacementAccountLimit>(&body) else {
        return error(StatusCode::BAD_REQUEST, "Invalid JSON.", "invalid");
    };
    account_limit(&state, &account, Some(limit)).await
}

pub async fn delete_account_limit(
    State(state): State<AppState>,
    Path(account): Path<String>,
) -> Response {
    account_limit(&state, &account, None).await
}

async fn account_limit(
    state: &AppState,
    account: &str,
    limit: Option<rocky_prism::PlacementAccountLimit>,
) -> Response {
    let now = (state.now_fn)();
    match rocky_prism::retry_unavailable(|| {
        state.client.set_account_limit(account, limit.clone(), now)
    })
    .await
    {
        Ok(()) => {
            println!("prism-worker: account limit for {account}: {limit:?}");
            (
                StatusCode::OK,
                Json(json!({ "account": account, "limit": limit })),
            )
                .into_response()
        }
        Err(rocky_prism::PrismError::InvalidInput(message)) => {
            error(StatusCode::BAD_REQUEST, message, "invalid")
        }
        Err(err) => unavailable("account limit", err),
    }
}

#[cfg(test)]
mod tests {
    use crate::auth::{admin_token, machine_token};
    use crate::config::Config;
    use crate::http::{AppState, router};
    use axum::body::Body;
    use axum::http::{Request, StatusCode};
    use http_body_util::BodyExt;
    use rocky_prism::PrismClient;
    use serde_json::{Value, json};
    use std::sync::Arc;
    use tower::ServiceExt;

    const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";
    const NOW: i64 = 1_800_000_000;

    async fn app(dir: &std::path::Path, cfg: &str) -> (axum::Router, Arc<PrismClient>) {
        let (public, _, client) = apps(dir, cfg).await;
        (public, client)
    }

    /// The public router and the internal edge port's, on one state.
    async fn apps(
        dir: &std::path::Path,
        cfg: &str,
    ) -> (axum::Router, axum::Router, Arc<PrismClient>) {
        let client = Arc::new(
            PrismClient::open_or_create(dir.join("db").display().to_string(), None)
                .await
                .expect("client"),
        );
        let state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()))
            .with_node("prism-worker-0")
            .with_config(Arc::new(Config::parse(cfg).expect("config")))
            .with_secrets(Arc::new(|_: &str| None));
        let state = AppState {
            now_fn: Arc::new(|| NOW),
            ..state
        };
        (
            router(state.clone()),
            crate::publications::edge_router(state),
            client,
        )
    }

    async fn call(
        app: &axum::Router,
        method: &str,
        uri: &str,
        token: &str,
        body: Value,
    ) -> (StatusCode, Value) {
        let mut req = Request::builder().method(method).uri(uri);
        if !token.is_empty() {
            req = req.header("authorization", format!("Bearer {token}"));
        }
        let body = if body.is_null() {
            Body::empty()
        } else {
            Body::from(body.to_string())
        };
        let res = app
            .clone()
            .oneshot(req.body(body).expect("request"))
            .await
            .expect("response");
        let status = res.status();
        let bytes = res.into_body().collect().await.expect("body").to_bytes();
        (status, serde_json::from_slice(&bytes).unwrap_or_default())
    }

    #[tokio::test]
    async fn admin_routes_need_the_admin_token() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, _) = app(dir.path(), "{}").await;
        let machine = machine_token(KEY, "david-mb").expect("token");
        let wrong = admin_token(b"another-key-0123456789abcdef0123456789").expect("token");
        for token in ["", machine.as_str(), wrong.as_str()] {
            for (method, uri) in [("GET", "/v1/machines"), ("POST", "/v1/t3/pair")] {
                let (status, body) = call(&app, method, uri, token, json!({})).await;
                assert_eq!(status, StatusCode::UNAUTHORIZED, "{method} {uri}");
                assert_eq!(body["code"], "unauthorized");
            }
        }
    }

    #[tokio::test]
    async fn invite_refuses_a_validity_outside_one_minute_to_30_days() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, _) = app(dir.path(), "{}").await;
        let admin = admin_token(KEY).expect("token");
        for secs in [59, 30 * 24 * 60 * 60 + 1] {
            let body = json!({"name": "david-pixel", "validForSeconds": secs});
            let (status, body) = call(&app, "POST", "/v1/rocky/invite", &admin, body).await;
            assert_eq!(status, StatusCode::BAD_REQUEST, "{secs} s");
            assert_eq!(body["code"], "invalid");
        }
    }

    #[tokio::test]
    async fn members_lists_the_creator_and_unlink_checks_its_nodes() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, client) = app(dir.path(), "{}").await;
        let admin = admin_token(KEY).expect("token");
        let own = client.node().await.expect("node");

        let (status, body) = call(&app, "GET", "/v1/rocky/members", &admin, Value::Null).await;
        assert_eq!(status, StatusCode::OK, "{body}");
        let members = body["members"].as_array().expect("members");
        assert_eq!(members.len(), 1, "{body}");
        assert_eq!(members[0]["owner"], true);
        assert_eq!(members[0]["devices"][0]["node"], own);
        assert_eq!(members[0]["devices"][0]["thisDevice"], true);

        for bad in [
            json!({}),
            json!({"nodes": []}),
            json!({"nodes": ["abc"]}),
            json!({"nodes": [own.clone()]}),
            json!({"nodes": [own.to_uppercase()]}),
        ] {
            let (status, body) = call(&app, "POST", "/v1/rocky/unlink", &admin, bad.clone()).await;
            assert_eq!(status, StatusCode::BAD_REQUEST, "{bad}: {body}");
            assert_eq!(body["code"], "invalid");
        }

        use rocky_sdk::IdentityProvider;
        let stranger = rocky_sdk::IdentityKey::generate()
            .public_key()
            .expect("key")
            .to_hex();
        let (status, body) = call(
            &app,
            "POST",
            "/v1/rocky/unlink",
            &admin,
            json!({"nodes": [stranger.clone(), stranger.clone()]}),
        )
        .await;
        assert_eq!(status, StatusCode::OK, "{body}");
        assert_eq!(body, json!({"unlinked": [], "unknown": [stranger]}));

        let (status, _) = call(&app, "POST", "/v1/rocky/unlink", "", json!({"nodes": []})).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
    }

    #[tokio::test]
    async fn approve_link_checks_its_input() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, _) = app(dir.path(), "{}").await;
        let admin = admin_token(KEY).expect("token");
        let (status, body) =
            call(&app, "GET", "/v1/rocky/link-requests", &admin, Value::Null).await;
        assert_eq!(status, StatusCode::OK, "{body}");
        assert_eq!(body, json!({"requests": []}));
        for bad in [
            json!({}),
            json!({"device": "abc", "code": "1234"}),
            json!({"device": "0".repeat(63), "code": "1234"}),
        ] {
            let (status, body) =
                call(&app, "POST", "/v1/rocky/approve-link", &admin, bad.clone()).await;
            assert_eq!(status, StatusCode::BAD_REQUEST, "{bad}: {body}");
        }
        use rocky_sdk::IdentityProvider;
        let stranger = rocky_sdk::IdentityKey::generate()
            .public_key()
            .expect("key")
            .to_hex();
        let (status, body) = call(
            &app,
            "POST",
            "/v1/rocky/approve-link",
            &admin,
            json!({"device": stranger, "code": "ABC-123"}),
        )
        .await;
        assert_eq!(status, StatusCode::BAD_REQUEST, "no such request: {body}");
        for (method, uri) in [
            ("GET", "/v1/rocky/link-requests"),
            ("POST", "/v1/rocky/approve-link"),
        ] {
            let (status, _) = call(&app, method, uri, "", json!({})).await;
            assert_eq!(status, StatusCode::UNAUTHORIZED, "{method} {uri}");
        }
    }

    #[tokio::test]
    async fn pair_answers_refusals_as_unpaired() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, client) = app(
            dir.path(),
            r#"{"machines": {"ccs-oracle-1": {"t3": false}}}"#,
        )
        .await;
        let admin = admin_token(KEY).expect("admin");
        let (status, body) = call(
            &app,
            "POST",
            "/v1/t3/pair",
            &admin,
            json!({"machine": "ccs-oracle-1", "link": "one-use-code"}),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(
            body,
            json!({"paired": false, "answer": "ccs-oracle-1 has no T3, so there is nothing to pair: agents for it run on an SSH runner and use SSH."})
        );
        let (_, body) = call(
            &app,
            "POST",
            "/v1/t3/pair",
            &admin,
            json!({"machine": "new", "link": "one-use-code", "access": "admin"}),
        )
        .await;
        assert_eq!(body["paired"], false);
        assert!(
            body["answer"]
                .as_str()
                .unwrap()
                .starts_with("Access must be one of")
        );
        assert!(
            client
                .list_t3_sessions()
                .await
                .expect("sessions")
                .is_empty()
        );
    }

    #[tokio::test]
    async fn machines_lists_the_configured_machines() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, _) = app(
            dir.path(),
            r#"{"machines": {"ccs-oracle-1": {"t3": false}, "david-mb": {}}}"#,
        )
        .await;
        let (status, body) = call(
            &app,
            "GET",
            "/v1/machines",
            &admin_token(KEY).unwrap(),
            Value::Null,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(
            body["cluster"],
            json!({"name": "cluster", "runsOn": "", "workspace": ""})
        );
        let routes: Vec<(&str, &str, &str)> = body["machines"]
            .as_array()
            .unwrap()
            .iter()
            .map(|m| {
                (
                    m["name"].as_str().unwrap(),
                    m["route"].as_str().unwrap(),
                    m["state"].as_str().unwrap(),
                )
            })
            .collect();
        assert_eq!(
            routes,
            vec![
                ("ccs-oracle-1", "none", "no SSH runner answers"),
                ("david-mb", "none", "not paired"),
            ]
        );
    }

    #[tokio::test]
    async fn the_workers_session_routes_take_the_machine_token() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, _) = app(dir.path(), r#"{"machines": {"david-mb": {}}}"#).await;
        let admin = admin_token(KEY).expect("admin");
        for token in ["", admin.as_str()] {
            let (status, _) = call(&app, "GET", "/v1/t3/mcp-session", token, Value::Null).await;
            assert_eq!(status, StatusCode::UNAUTHORIZED);
            let (status, _) = call(&app, "PUT", "/v1/t3/mcp-session", token, json!({})).await;
            assert_eq!(status, StatusCode::UNAUTHORIZED);
        }
        let machine = machine_token(KEY, "david-mb").expect("token");
        let (status, body) = call(&app, "GET", "/v1/t3/mcp-session", &machine, Value::Null).await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(
            body,
            json!({"machine": "david-mb", "wanted": true, "access": "full-access",
                   "paired": false, "expiresAt": 0})
        );
        let (status, body) = call(
            &app,
            "PUT",
            "/v1/t3/mcp-session",
            &machine,
            json!({"origin": "http://david-mb.netbird.cloud:3773", "token": "t", "expiresAt": NOW}),
        )
        .await;
        assert_eq!(status, StatusCode::BAD_REQUEST);
        assert_eq!(body, json!({"error": "An unexpired session is required."}));
    }

    #[tokio::test]
    async fn device_tokens_are_gone() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, _) = app(dir.path(), "{}").await;
        let admin = admin_token(KEY).expect("admin");
        for method in ["POST", "DELETE"] {
            let (status, _) =
                call(&app, method, "/v1/devices/pixel/token", &admin, Value::Null).await;
            assert_eq!(status, StatusCode::NOT_FOUND, "{method}");
        }
        // The apps read their settings from their replica, not over HTTP.
        let (status, _) = call(&app, "GET", "/v1/android/settings", "prism_x", Value::Null).await;
        assert_eq!(status, StatusCode::METHOD_NOT_ALLOWED);
    }

    #[tokio::test]
    async fn android_settings_are_checked_like_go_and_pushed_once_changed() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, client) = app(dir.path(), r#"{"android_publishers": ["builder"]}"#).await;
        let builder = machine_token(KEY, "builder").unwrap();
        let other = machine_token(KEY, "home-mac").unwrap();
        let settings =
            json!({"device": "pixel", "settings": {"relay_url": "https://relay", "t3_url": null}});

        let (status, body) = call(
            &app,
            "PUT",
            "/v1/android/settings",
            &other,
            settings.clone(),
        )
        .await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
        assert_eq!(
            body,
            json!({"error": "Only a publisher machine may set a device's settings.", "code": "unauthorized"})
        );
        let long = "x".repeat(4097);
        for (bad, message) in [
            (
                json!({"device": "Pixel", "settings": {"relay_url": "x"}}),
                "device must be a device name.",
            ),
            (
                json!({"device": "pixel", "settings": {}}),
                "settings must name at least one key.",
            ),
            (
                json!({"device": "pixel", "settings": {"prism_token": "x"}}),
                "The server can't set \"prism_token\".",
            ),
            (
                json!({"device": "pixel", "settings": {"relay_token": long}}),
                "The value of \"relay_token\" is longer than 4096 bytes.",
            ),
        ] {
            let (status, body) = call(&app, "PUT", "/v1/android/settings", &builder, bad).await;
            assert_eq!(status, StatusCode::BAD_REQUEST);
            assert_eq!(body, json!({"error": message, "code": "invalid"}));
        }

        let (status, body) = call(
            &app,
            "PUT",
            "/v1/android/settings",
            &builder,
            settings.clone(),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(body, json!({"device": "pixel", "changed": true}));
        let (_, body) = call(
            &app,
            "PUT",
            "/v1/android/settings",
            &builder,
            settings.clone(),
        )
        .await;
        assert_eq!(body, json!({"device": "pixel", "changed": false}));

        let stored: Value = serde_json::from_str(
            &client
                .get_setting("android.settings.pixel")
                .await
                .unwrap()
                .expect("stored"),
        )
        .unwrap();
        assert_eq!(
            stored,
            json!({"device": "pixel", "settings": {"relay_url": "https://relay", "t3_url": null},
                   "updatedAt": NOW, "updatedBy": "builder"})
        );

        let rows = client.list_settings().await.unwrap();
        let pushes = crate::android_settings::settings_pushes(&rows, NOW + 60);
        assert_eq!(pushes.len(), 1, "{pushes:?}");
        let p = &pushes[0];
        assert_eq!(
            (
                p.kind.as_str(),
                p.key.clone(),
                p.title.as_str(),
                p.body.as_str(),
                p.device.as_str()
            ),
            (
                "app.settings",
                format!("app.settings:pixel:{NOW}"),
                "Prism settings",
                "New settings for pixel.",
                "pixel"
            )
        );
        assert!(p.message().contains(r#""device":"pixel""#));
        assert!(crate::android_settings::settings_pushes(&rows, NOW + 86_400).is_empty());
    }

    #[tokio::test]
    async fn the_root_holder_promotes_through_the_admin_api() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (public, app, client) = apps(dir.path(), "{}").await;
        let root = std::fs::read_to_string(dir.path().join("db").join("prism-root.key"))
            .expect("root key");
        let token = admin_token(KEY).expect("token");
        let me = client.admin_status().await.expect("status");

        // Never through the public ingress: only the internal edge port
        // serves it, even with the admin token.
        for method in ["GET", "POST"] {
            let (status, _) = call(
                &public,
                method,
                "/v1/rocky/admins",
                &token,
                json!({"root": root}),
            )
            .await;
            assert!(
                matches!(
                    status,
                    StatusCode::NOT_FOUND | StatusCode::METHOD_NOT_ALLOWED
                ),
                "{method}: {status}"
            );
        }

        // Only the admin token, and never a machine's.
        let body = json!({"root": root});
        let (status, _) = call(&app, "POST", "/v1/rocky/admins", "", body.clone()).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
        let machine = machine_token(KEY, "david-mb").expect("token");
        let (status, _) = call(&app, "POST", "/v1/rocky/admins", &machine, body.clone()).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);

        // Standing: pod 0 is the owner, nobody waits.
        let (status, view) = call(&app, "GET", "/v1/rocky/admins", &token, json!(null)).await;
        assert_eq!(status, StatusCode::OK, "{view}");
        assert_eq!(view["self"]["admin"], true);
        assert_eq!(view["pending"], json!([]));
        assert_eq!(view["stale"], json!([]));

        // A text that is no root key is refused and never echoed.
        let (status, err) = call(
            &app,
            "POST",
            "/v1/rocky/admins",
            &token,
            json!({"root": "secret words that are no key", "people": [me.person]}),
        )
        .await;
        assert_eq!(status, StatusCode::BAD_REQUEST);
        assert!(!err.to_string().contains("secret words"), "{err}");

        // With the root key: the owner is an admin already, a stranger no member.
        let (status, done) = call(
            &app,
            "POST",
            "/v1/rocky/admins",
            &token,
            json!({"root": root, "people": [me.person, "00".repeat(32)]}),
        )
        .await;
        assert_eq!(status, StatusCode::OK, "{done}");
        assert_eq!(done["promotions"][0]["outcome"], "alreadyAdmin");
        assert_eq!(done["promotions"][1]["outcome"], "unknownPerson");
        assert!(
            !done.to_string().contains(root.trim()),
            "the root key is never answered"
        );
    }

    async fn loopback() -> rocky_sdk::Network {
        let attachment = rocky_tcp::Options::new(([127, 0, 0, 1], 0).into())
            .start()
            .await
            .expect("rocky-tcp on loopback");
        rocky_sdk::Network::Borrowed(attachment.transport())
    }

    async fn members_of(client: &PrismClient) -> Vec<rocky_prism::RockyMember> {
        match client.members().await.expect("members") {
            rocky_prism::Members::Listed(members) => members,
            rocky_prism::Members::NotAdmin => panic!("not an admin"),
        }
    }

    async fn wait_until<F, Fut>(what: &str, mut done: F)
    where
        F: FnMut() -> Fut,
        Fut: std::future::Future<Output = bool>,
    {
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(60);
        while !done().await {
            assert!(std::time::Instant::now() < deadline, "timed out: {what}");
            tokio::time::sleep(std::time::Duration::from_millis(200)).await;
        }
    }

    /// Review 2, finding 4: a pod that joined again (a new replica file)
    /// is a new person under its old label, and its old device stays linked
    /// until it is unlinked. `make-admins` with `demote` demotes exactly the
    /// old person first and promotes the new one, never the old one; ending
    /// the old admin ends its device with it.
    #[tokio::test(flavor = "multi_thread")]
    async fn make_admins_demotes_a_rejoined_pods_old_person_and_promotes_the_new_one() {
        let dir = tempfile::tempdir().expect("tempdir");
        let pod0 = Arc::new(
            PrismClient::open_or_create(
                dir.path().join("pod0").display().to_string(),
                Some(loopback().await),
            )
            .await
            .expect("pod 0"),
        );
        let root = std::fs::read_to_string(dir.path().join("pod0").join("prism-root.key"))
            .expect("root key");
        let contact = pod0.contact().await.expect("contact");
        let join = |name: &'static str| {
            let (pod0, contact, dir) = (Arc::clone(&pod0), contact.clone(), dir.path().join(name));
            async move {
                let invitation = pod0.invite(Some("prism-worker-1")).await.expect("invite");
                let (client, _) = PrismClient::open_invited_with_peers(
                    dir.display().to_string(),
                    invitation,
                    Some(loopback().await),
                    vec![contact],
                )
                .await
                .expect("join");
                let person = client.admin_status().await.expect("status").person;
                wait_until("pod 0 lists the joiner", || async {
                    members_of(&pod0).await.iter().any(|m| m.person == person)
                })
                .await;
                (client, person)
            }
        };
        let (old, old_person) = join("old").await;
        let old_node = old.node().await.expect("node");

        let state = AppState::new(Arc::clone(&pod0), Some(KEY.to_vec()))
            .with_config(Arc::new(Config::parse("{}").expect("config")))
            .with_secrets(Arc::new(|_: &str| None));
        let app = crate::publications::edge_router(state);
        let token = admin_token(KEY).expect("token");

        // Promote the old one before its replacement joins, as the v72 rollout
        // did, so the demotion has an admin to end.
        let (status, done) = call(
            &app,
            "POST",
            "/v1/rocky/admins",
            &token,
            json!({"root": root, "people": [old_person]}),
        )
        .await;
        assert_eq!(status, StatusCode::OK, "{done}");
        assert_eq!(done["promotions"][0]["outcome"], "promoted");

        // `joined` counts seconds: the new person joins in a later one.
        tokio::time::sleep(std::time::Duration::from_millis(1100)).await;
        let (new, new_person) = join("new").await;

        // The old person is superseded and no candidate; the new one is.
        let (status, view) = call(&app, "GET", "/v1/rocky/admins", &token, json!(null)).await;
        assert_eq!(status, StatusCode::OK, "{view}");
        assert_eq!(view["superseded"], json!([old_person]));
        assert_eq!(view["pending"], json!([new_person]));
        // Without `demote`, make-admins doesn't see it as stale: its device
        // is still linked.
        assert_eq!(view["stale"], json!([]));

        // Even an explicit `people` list refuses a superseded person.
        let (status, _) = call(
            &app,
            "POST",
            "/v1/rocky/admins",
            &token,
            json!({"root": root, "people": [old_person]}),
        )
        .await;
        assert_eq!(status, StatusCode::BAD_REQUEST);

        // A person both to promote and to demote is refused.
        let (status, _) = call(
            &app,
            "POST",
            "/v1/rocky/admins",
            &token,
            json!({"root": root, "people": [new_person], "demote": [new_person]}),
        )
        .await;
        assert_eq!(status, StatusCode::BAD_REQUEST);

        // An explicit empty `demote` list promotes without demoting anyone.
        let (status, done) = call(
            &app,
            "POST",
            "/v1/rocky/admins",
            &token,
            json!({"root": root, "demote": []}),
        )
        .await;
        assert_eq!(status, StatusCode::OK, "{done}");
        assert_eq!(done["demotions"], json!([]));
        assert_eq!(
            done["promotions"],
            json!([{"person": new_person, "outcome": "promoted"}])
        );

        let (status, done) = call(
            &app,
            "POST",
            "/v1/rocky/admins",
            &token,
            json!({"root": root, "demote": [old_person]}),
        )
        .await;
        assert_eq!(status, StatusCode::OK, "{done}");
        assert_eq!(
            done["demotions"],
            json!([{"person": old_person, "outcome": "demoted"}])
        );
        assert_eq!(done["promotions"], json!([]));
        let members = members_of(&pod0).await;
        assert!(members.iter().any(|m| m.person == new_person && m.admin));
        assert!(!members.iter().any(|m| m.person == old_person && m.admin));
        // Ending an admin ends its identity, devices and all, once the
        // revocation lands: no member holds the old device any more, so
        // there is nothing left to unlink (and Rocky refuses to unlink a
        // former admin's device by itself).
        wait_until("the demoted old person and its device are gone", || async {
            !members_of(&pod0)
                .await
                .iter()
                .any(|m| m.person == old_person || m.devices.iter().any(|d| d.node == old_node))
        })
        .await;
        // Running it again changes nothing.
        let (status, done) = call(
            &app,
            "POST",
            "/v1/rocky/admins",
            &token,
            json!({"root": root, "demote": [old_person]}),
        )
        .await;
        assert_eq!(status, StatusCode::OK, "{done}");
        assert_ne!(done["demotions"][0]["outcome"], "demoted", "{done}");
        assert!(
            !done["promotions"]
                .as_array()
                .expect("promotions")
                .iter()
                .any(|p| p["outcome"] == "promoted"),
            "{done}"
        );

        for client in [old, new] {
            client.close().await.expect("close");
        }
    }

    #[tokio::test]
    async fn the_sync_route_needs_the_admin_token_and_a_peer() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, _client) = app(dir.path(), "{}").await;
        let (status, _) = call(&app, "GET", "/v1/rocky/sync", "", json!(null)).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
        let token = admin_token(KEY).expect("token");
        let (status, _) = call(&app, "GET", "/v1/rocky/sync", &token, json!(null)).await;
        assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
    }

    #[test]
    fn make_admins_takes_the_persons_to_demote() {
        assert_eq!(
            super::make_admins_args(&["a", "--demote", "b", "--demote=c", "d"]),
            Ok((
                vec!["a".to_string(), "d".into()],
                vec!["b".to_string(), "c".into()]
            ))
        );
        assert!(super::make_admins_args(&["--demote"]).is_err());
        assert!(super::make_admins_args(&["--promote=x"]).is_err());
        assert_eq!(
            super::persons_in("# pods 1 and 2\naa bb, cc  # host\n\n dd\n"),
            ["aa", "bb", "cc", "dd"]
        );
    }

    #[test]
    fn a_pod_that_joined_again_gets_back_only_the_admin_standing_it_had() {
        use super::Rejoined;
        let member = |person: &str, label: &str, admin: bool, joined: i64, live: bool| {
            rocky_prism::RockyMember {
                person: person.into(),
                label: Some(label.into()),
                admin,
                owner: false,
                joined,
                devices: if live {
                    vec![rocky_prism::RockyMemberDevice {
                        node: format!("{person}-node"),
                        label: None,
                        linked: joined,
                        last_seen: None,
                        this_device: false,
                    }]
                } else {
                    Vec::new()
                },
            }
        };
        let mut owner = member("owner", "prism-worker-0", true, 10, true);
        owner.owner = true;
        let members = [
            owner,
            // Pod 1 was an admin twice before (its broken replica's device
            // still linked), and joined again.
            member("old1", "prism-worker-1", true, 100, false),
            member("mid1", "prism-worker-1", true, 150, true),
            member("new1", "prism-worker-1", false, 200, true),
            // Pod 2 was never promoted.
            member("old2", "prism-worker-2", false, 100, true),
            member("new2", "prism-worker-2", false, 200, true),
            // Pod 3's newest person is an admin already.
            member("old3", "prism-worker-3", true, 100, true),
            member("new3", "prism-worker-3", true, 200, true),
            // A host's admin label never makes a worker an admin.
            member("mb", "prism-host-david-mb", true, 100, true),
            member("p1", "david-pixel", false, 100, true),
        ];
        let standing = |name: &str, person: &str| super::rejoined_standing(&members, name, person);
        assert_eq!(
            standing("prism-worker-1", "NEW1"),
            Rejoined::Restore {
                former: "mid1".into()
            }
        );
        assert_eq!(standing("prism-worker-2", "new2"), Rejoined::NotFormerAdmin);
        assert_eq!(standing("prism-worker-3", "new3"), Rejoined::AlreadyAdmin);
        assert_eq!(standing("prism-worker-1", "nobody"), Rejoined::Unknown);
        // Only the newest person under the label, only under its own label,
        // only a worker pod's, and never by way of the owner.
        for (name, person) in [
            ("prism-worker-2", "old2"),
            ("prism-worker-1", "new2"),
            ("prism-worker-1", "old1"),
            ("prism-host-david-mb", "mb"),
            ("david-pixel", "p1"),
            ("prism-worker-", "new1"),
            ("prism-worker-0", "owner"),
            ("prism-worker-other", "new1"),
        ] {
            assert!(
                matches!(standing(name, person), Rejoined::Refused(_)),
                "{name} {person}"
            );
        }
        let mut owner = member("owner", "prism-worker-1", true, 10, true);
        owner.owner = true;
        let under_the_owners_label = [owner, member("new1", "prism-worker-1", false, 200, true)];
        assert_eq!(
            super::rejoined_standing(&under_the_owners_label, "prism-worker-1", "new1"),
            Rejoined::NotFormerAdmin,
            "the owner is never a former admin"
        );
    }

    #[tokio::test]
    async fn the_rejoined_route_is_internal_and_refuses_what_it_does_not_restore() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (public, app, client) = apps(dir.path(), "{}").await;
        let token = admin_token(KEY).expect("token");
        let me = client.admin_status().await.expect("status");
        let body = json!({"name": "prism-worker-1", "person": me.person});
        let (status, _) = call(&public, "POST", "/v1/rocky/rejoined", &token, body.clone()).await;
        assert!(
            matches!(
                status,
                StatusCode::NOT_FOUND | StatusCode::METHOD_NOT_ALLOWED
            ),
            "{status}"
        );
        let (status, _) = call(&app, "POST", "/v1/rocky/rejoined", "", body.clone()).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
        let (status, err) = call(&app, "POST", "/v1/rocky/rejoined", &token, json!({})).await;
        assert_eq!(status, StatusCode::BAD_REQUEST, "{err}");
        // The owner is no rejoined worker pod.
        let (status, err) = call(&app, "POST", "/v1/rocky/rejoined", &token, body).await;
        assert_eq!(status, StatusCode::BAD_REQUEST, "{err}");
        assert_eq!(err["code"], "invalid");
        let (status, err) = call(
            &app,
            "POST",
            "/v1/rocky/rejoined",
            &token,
            json!({"name": "prism-worker-1", "person": "00".repeat(32)}),
        )
        .await;
        assert_eq!(status, StatusCode::NOT_FOUND, "{err}");
        assert_eq!(err["code"], "unknown_person");
    }

    #[test]
    fn a_member_that_joined_again_under_its_label_is_superseded() {
        let member =
            |person: &str, label: &str, admin: bool, joined: i64| rocky_prism::RockyMember {
                person: person.into(),
                label: Some(label.into()),
                admin,
                owner: false,
                joined,
                devices: vec![rocky_prism::RockyMemberDevice {
                    node: format!("{person}-node"),
                    label: None,
                    linked: joined,
                    last_seen: None,
                    this_device: false,
                }],
            };
        let members = [
            // Pod 1 joined again: its old person is no admin (never
            // promoted), the new one waits.
            member("old1", "prism-worker-1", false, 100),
            member("new1", "prism-worker-1", false, 200),
            // Pod 2 joined again: its old person is an admin.
            member("old2", "prism-worker-2", true, 100),
            member("new2", "prism-worker-2", false, 200),
            // Same-second rejoin: tie broken deterministically by person ID,
            // so exactly one person per label is eligible.
            member("tie-a", "prism-worker-3", false, 300),
            member("tie-b", "prism-worker-3", false, 300),
            // A host that never joined again, and the phone, which
            // ADMIN_LABEL_PREFIXES doesn't name.
            member("mb", "prism-host-david-mb", true, 100),
            member("p1", "david-pixel", false, 100),
            member("p2", "david-pixel", false, 200),
        ];
        assert_eq!(super::superseded(&members), ["old1", "old2", "tie-a"]);
        assert_eq!(super::admin_candidates(&members), ["new1", "new2", "tie-b"]);
        // Its device is linked, so it is no stale admin: only `demote` ends it.
        assert!(super::stale_admins(&members).is_empty());
    }

    #[test]
    fn live_pods_and_hosts_are_the_admin_candidates_and_gone_ones_are_demoted() {
        let device = || rocky_prism::RockyMemberDevice {
            node: "n".into(),
            label: None,
            linked: 0,
            last_seen: None,
            this_device: false,
        };
        let member =
            |person: &str, label: &str, admin: bool, live: bool| rocky_prism::RockyMember {
                person: person.into(),
                label: Some(label.into()),
                admin,
                owner: false,
                joined: 0,
                devices: if live { vec![device()] } else { Vec::new() },
            };
        let members = [
            member("a", "prism-worker-1", false, true),
            member("b", "prism-host-david-mb", false, true),
            member("c", "prism-worker-2", true, true),
            member("d", "david-pixel", false, true),
            member("e", "david-mb", false, true),
            // A replaced pod's old person: no device left.
            member("f", "prism-worker-1", false, false),
            member("g", "prism-worker-0", true, false),
            member("h", "prism-host-david-old", true, false),
            // The phone loses its devices too, but was never an admin.
            member("i", "david-pixel", true, false),
        ];
        assert_eq!(super::admin_candidates(&members), ["a", "b"]);
        assert_eq!(super::stale_admins(&members), ["g", "h"]);
        let owner = rocky_prism::RockyMember {
            owner: true,
            ..member("o", "prism-worker-0", true, false)
        };
        assert!(super::stale_admins(&[owner]).is_empty());
    }
}
