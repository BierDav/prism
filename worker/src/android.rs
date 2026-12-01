//! Android self-update (`GET /v1/android/release(.apk)`, `PUT
//! /v1/android/release`), ported from the Go server's `android.go`.
//!
//! The release row replicates through Rocky; the APK (up to 200 MiB) stays
//! on the data volume of the worker that took the upload and is streamed,
//! never held in memory: the pod's limit is 256 MiB.

use crate::http::{AppState, require_machine_token};
use axum::{
    Json,
    body::Body,
    extract::{Query, State},
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use futures_util::StreamExt;
use rocky_prism::AndroidReleaseRow;
use serde_json::json;
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};

pub const MAX_ANDROID_APK_BYTES: u64 = 200 << 20;
const DEFAULT_ANDROID_PACKAGE: &str = "at.quickme.prism";
const READ_CHUNK: usize = 64 << 10;

/// Where an APK a publisher uploads is kept.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum ApkStore {
    /// On this server's data volume, `stored_on` naming it: a worker pod,
    /// or a `prism host` once every serving worker can fetch from hosts.
    #[default]
    Local,
    /// A `prism host` during the rollout (`PRISM_HOST_APK_STORE`, default
    /// `relay`): the upload goes on to the workers (`PRISM_HOST_CLUSTER_URL`)
    /// as it came, so `stored_on` names a pod. A worker older than the host
    /// relay resolves `stored_on` only as a pod and would answer a phone
    /// 404 for an APK stored on a host.
    Relay,
}

impl ApkStore {
    pub fn from_env(env: impl Fn(&str) -> Option<String>) -> Result<Self, String> {
        match env("PRISM_HOST_APK_STORE").as_deref().map(str::trim) {
            None | Some("" | "relay") => Ok(Self::Relay),
            Some("local") => Ok(Self::Local),
            Some(other) => Err(format!(
                "PRISM_HOST_APK_STORE is relay or local, not {other:?}"
            )),
        }
    }
}

impl std::fmt::Display for ApkStore {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::Local => "APK uploads stored here",
            Self::Relay => "APK uploads passed on to the workers",
        })
    }
}

fn error(status: StatusCode, message: impl Into<String>, code: &str) -> Response {
    (
        status,
        Json(json!({ "error": message.into(), "code": code })),
    )
        .into_response()
}

fn invalid(message: impl Into<String>) -> Response {
    error(StatusCode::BAD_REQUEST, message, "invalid")
}

fn unavailable(err: impl std::fmt::Display) -> Response {
    eprintln!("prism-worker: android release failed: {err}");
    error(
        StatusCode::SERVICE_UNAVAILABLE,
        "Something went wrong. Try again.",
        "unavailable",
    )
}

/// Go's `androidPackageName`: `^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$`, at most 200 bytes.
pub fn valid_android_package(pkg: &str) -> bool {
    if pkg.len() > 200 || !pkg.contains('.') {
        return false;
    }
    pkg.split('.').all(|seg| {
        let b = seg.as_bytes();
        !b.is_empty()
            && b[0].is_ascii_lowercase()
            && b.iter()
                .all(|&c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'_')
    })
}

/// The request's `?package=`, the release app's by default.
#[allow(clippy::result_large_err)]
fn request_package(q: &BTreeMap<String, String>) -> Result<String, Response> {
    match q.get("package").map(String::as_str) {
        None | Some("") => Ok(DEFAULT_ANDROID_PACKAGE.into()),
        Some(p) if valid_android_package(p) => Ok(p.into()),
        Some(_) => Err(invalid("package must be an Android package name.")),
    }
}

fn package_dir(data_dir: &Path, package: &str) -> PathBuf {
    // `package` passed valid_android_package: no separators, no dots-only segments.
    data_dir.join("android").join(package)
}

pub fn apk_path(data_dir: &Path, package: &str, version_code: i64) -> PathBuf {
    package_dir(data_dir, package).join(format!("{version_code}.apk"))
}

/// A temporary file next to the APK, unique per upload or fetch.
pub fn temp_path(data_dir: &Path, package: &str, version_code: i64) -> PathBuf {
    static NEXT: AtomicU64 = AtomicU64::new(0);
    let n = NEXT.fetch_add(1, Ordering::Relaxed);
    package_dir(data_dir, package)
        .join(format!("{version_code}.apk.{}-{n}.tmp", std::process::id()))
}

/// Removes every stored APK of `package` but `keep`, so the volume holds one
/// version per package (Go drops the older chunks the same way).
pub async fn prune_apks(data_dir: &Path, package: &str, keep: i64) {
    let Ok(mut dir) = tokio::fs::read_dir(package_dir(data_dir, package)).await else {
        return;
    };
    let keep = format!("{keep}.apk");
    while let Ok(Some(entry)) = dir.next_entry().await {
        let name = entry.file_name();
        let name = name.to_string_lossy();
        if name.ends_with(".apk") && name != keep {
            let _ = tokio::fs::remove_file(entry.path()).await;
        }
    }
}

/// The stored APK of `rel`, if this worker has it complete.
pub async fn open_local_apk(data_dir: &Path, rel: &AndroidReleaseRow) -> Option<tokio::fs::File> {
    let file = tokio::fs::File::open(apk_path(data_dir, &rel.package, rel.version_code))
        .await
        .ok()?;
    let len = file.metadata().await.ok()?.len();
    (len == rel.size as u64).then_some(file)
}

/// A file (or a slice of one, see `ranged_response`) as a response body,
/// read in chunks.
pub fn file_body<R>(file: R) -> Body
where
    R: tokio::io::AsyncRead + Unpin + Send + 'static,
{
    let stream = futures_util::stream::unfold(Some(file), |file| async move {
        let mut file = file?;
        let mut buf = vec![0u8; READ_CHUNK];
        match file.read(&mut buf).await {
            Ok(0) => None,
            Ok(n) => {
                buf.truncate(n);
                Some((
                    Ok::<_, std::io::Error>(axum::body::Bytes::from(buf)),
                    Some(file),
                ))
            }
            Err(err) => Some((Err(err), None)),
        }
    });
    Body::from_stream(stream)
}

#[allow(clippy::result_large_err)]
async fn current_release(state: &AppState, pkg: &str) -> Result<AndroidReleaseRow, Response> {
    match state.client.get_android_release(pkg).await {
        Ok(Some(rel)) => Ok(rel),
        Ok(None) => Err(error(
            StatusCode::NOT_FOUND,
            format!("No version of {pkg} is published."),
            "not_found",
        )),
        Err(err) => Err(unavailable(err)),
    }
}

/// `GET /v1/android/release`: the published version of a package.
pub async fn get_release(
    State(state): State<AppState>,
    Query(q): Query<BTreeMap<String, String>>,
) -> Response {
    let pkg = match request_package(&q) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    match current_release(&state, &pkg).await {
        Ok(rel) => (StatusCode::OK, Json(rel)).into_response(),
        Err(resp) => resp,
    }
}

/// `GET /v1/android/release.apk`: the published APK, whole or a byte range of
/// it. A device updates incrementally: it reads the new APK's zip central
/// directory, copies the entries it already has from its installed APK and
/// fetches only the ranges it lacks, then checks the whole file's SHA-256
/// against the release row. `?versionCode=N` pins the request to the version
/// the device expects: if another one is published by now, it answers 409 and
/// the device starts over.
pub async fn get_release_apk(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<BTreeMap<String, String>>,
) -> Response {
    let pkg = match request_package(&q) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    let rel = match current_release(&state, &pkg).await {
        Ok(rel) => rel,
        Err(resp) => return resp,
    };
    if let Some(raw) = q.get("versionCode") {
        match raw.parse::<i64>() {
            Ok(code) if code == rel.version_code => {}
            Ok(_) => {
                return error(
                    StatusCode::CONFLICT,
                    format!("Version {} is published now.", rel.version_code),
                    "conflict",
                );
            }
            Err(_) => return invalid("versionCode must be an integer."),
        }
    }
    let file = match open_local_apk(&state.data_dir, &rel).await {
        Some(file) => Some(file),
        // Uploaded to another worker: fetch it from there once, unless this
        // request is itself such a fetch.
        None if !headers.contains_key(PEER_FETCH_HEADER)
            && !(headers.contains_key(CLUSTER_FETCH_HEADER)
                && state.host_cluster_url.is_some()) =>
        {
            match fetch_from_peer(&state, &rel).await {
                Ok(file) => Some(file),
                Err(err) => {
                    eprintln!(
                        "prism-worker: could not fetch {} {} from {}: {err}",
                        rel.package, rel.version_code, rel.stored_on
                    );
                    None
                }
            }
        }
        None => None,
    };
    let Some(file) = file else {
        return error(
            StatusCode::NOT_FOUND,
            "The APK is not available on this worker.",
            "not_found",
        );
    };
    // A peer fetch copies the whole file; it never asks for a range.
    if headers.contains_key(PEER_FETCH_HEADER) {
        return apk_response(&rel, file);
    }
    match requested_range(&headers, &rel) {
        Range::Whole => apk_response(&rel, file),
        Range::Slice { start, end } => ranged_response(&rel, file, start, end).await,
        Range::Unsatisfiable => (
            StatusCode::RANGE_NOT_SATISFIABLE,
            [
                (header::CONTENT_RANGE, format!("bytes */{}", rel.size)),
                (header::ACCEPT_RANGES, "bytes".to_string()),
                (header::CACHE_CONTROL, "no-store".to_string()),
            ],
        )
            .into_response(),
    }
}

/// What a request's `Range` asks of the APK.
#[derive(Debug, PartialEq)]
enum Range {
    /// No range, or one this worker answers with the whole file.
    Whole,
    /// Bytes `start..=end`, both within the file.
    Slice { start: u64, end: u64 },
    /// A malformed byte range, or one that starts past the end.
    Unsatisfiable,
}

/// Parses a single `Range: bytes=a-b`, `bytes=a-` or `bytes=-n` against the
/// release. The device asks for one range per request, so a request for
/// several (`bytes=0-1,5-6`) gets the whole file with 200, which RFC 9110
/// allows a server to do instead of a multipart answer. So does a range in a
/// unit other than bytes, which the RFC says to ignore, and a range sent with
/// an `If-Range` that doesn't name this version's ETag (its SHA-256): the
/// file changed since the device read the rest of it.
fn requested_range(headers: &HeaderMap, rel: &AndroidReleaseRow) -> Range {
    let Some(value) = headers.get(header::RANGE) else {
        return Range::Whole;
    };
    if let Some(if_range) = headers.get(header::IF_RANGE)
        && if_range.as_bytes() != etag(rel).as_bytes()
    {
        return Range::Whole;
    }
    let Ok(value) = value.to_str() else {
        return Range::Unsatisfiable;
    };
    let Some((unit, spec)) = value.trim().split_once('=') else {
        return Range::Unsatisfiable;
    };
    if !unit.trim().eq_ignore_ascii_case("bytes") {
        return Range::Whole;
    }
    if spec.contains(',') {
        return Range::Whole;
    }
    let Some((first, last)) = spec.trim().split_once('-') else {
        return Range::Unsatisfiable;
    };
    let size = rel.size as u64;
    let number = |s: &str| {
        (!s.is_empty() && s.bytes().all(|b| b.is_ascii_digit()))
            .then(|| s.parse::<u64>().ok())
            .flatten()
    };
    let (first, last) = (first.trim(), last.trim());
    let (start, end) = if first.is_empty() {
        // `bytes=-n`: the last n bytes, all of them if the file is shorter.
        match number(last) {
            Some(n) if n > 0 && size > 0 => (size.saturating_sub(n), size - 1),
            _ => return Range::Unsatisfiable,
        }
    } else {
        let Some(start) = number(first) else {
            return Range::Unsatisfiable;
        };
        let end = if last.is_empty() {
            u64::MAX
        } else {
            match number(last) {
                Some(end) if end >= start => end,
                _ => return Range::Unsatisfiable,
            }
        };
        (start, end.min(size.saturating_sub(1)))
    };
    if start >= size {
        return Range::Unsatisfiable;
    }
    Range::Slice { start, end }
}

/// The APK's ETag: its SHA-256, which names the content exactly.
fn etag(rel: &AndroidReleaseRow) -> String {
    format!("\"{}\"", rel.sha256)
}

const PEER_FETCH_HEADER: &str = "x-prism-peer-fetch";

// A host fetches through the worker ingress when the source is a pod. The
// receiving pod may need to fetch from the source pod itself. Older workers
// already do this for normal downloads and ignore this header.
const CLUSTER_FETCH_HEADER: &str = "x-prism-apk-cluster-relay";

/// Copies `rel`'s APK from the server that stores it, checking its version,
/// size and SHA-256 against the replicated release row.
///
/// Where it fetches from comes from this server's own configuration only,
/// never from a replicated row: a host that stores it is reached at its
/// fleet-configured `machines.<name>.prism_url`; otherwise a host asks the
/// workers' ingress (`PRISM_HOST_CLUSTER_URL`), and a worker its peer pod by
/// name. A replica that writes a release row or a host registration can
/// name a server, but cannot point the fetch at an address of its choosing.
async fn fetch_from_peer(
    state: &AppState,
    rel: &AndroidReleaseRow,
) -> Result<tokio::fs::File, String> {
    if rel.stored_on.is_empty() || rel.stored_on == state.node {
        return Err("no other worker stores it".into());
    }
    let configured = state
        .cfg
        .machines
        .get(&rel.stored_on)
        .map(|m| m.prism_url.trim())
        .filter(|url| !url.is_empty());
    let (base, fetch_header) = if let Some(url) = configured {
        (url.to_string(), PEER_FETCH_HEADER)
    } else if let Some(cluster_url) = &state.host_cluster_url {
        (cluster_url.clone(), CLUSTER_FETCH_HEADER)
    } else {
        // A pod's name: one DNS label, so it can't carry another address.
        if !crate::auth::is_valid_machine_name(&rel.stored_on) {
            return Err("it names no server this one knows".into());
        }
        let base = state
            .peer_http
            .as_ref()
            .and_then(|peer| peer(&rel.stored_on))
            .ok_or("no route to the server that stores the APK")?;
        (base, PEER_FETCH_HEADER)
    };
    let url = format!(
        "{}/v1/android/release.apk?package={}&versionCode={}",
        base.trim_end_matches('/'),
        rel.package,
        rel.version_code
    );
    let http = reqwest::Client::builder()
        .connect_timeout(std::time::Duration::from_secs(5))
        .timeout(std::time::Duration::from_secs(30 * 60))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|e| e.to_string())?;
    let mut resp = http
        .get(&url)
        .header(fetch_header, "1")
        .send()
        .await
        .map_err(|e| e.to_string())?;
    let version = resp
        .headers()
        .get("x-version-code")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if resp.status() != reqwest::StatusCode::OK || version != rel.version_code.to_string() {
        return Err(format!(
            "answered {} for version {version:?}",
            resp.status()
        ));
    }
    tokio::fs::create_dir_all(package_dir(&state.data_dir, &rel.package))
        .await
        .map_err(|e| e.to_string())?;
    let tmp = temp_path(&state.data_dir, &rel.package, rel.version_code);
    let result = async {
        let mut file = tokio::fs::File::create(&tmp)
            .await
            .map_err(|e| e.to_string())?;
        let mut hash = Sha256::new();
        let mut total: u64 = 0;
        while let Some(chunk) = resp.chunk().await.map_err(|e| e.to_string())? {
            total += chunk.len() as u64;
            if total > rel.size as u64 {
                return Err("longer than the release".to_string());
            }
            hash.update(&chunk);
            file.write_all(&chunk).await.map_err(|e| e.to_string())?;
        }
        if total != rel.size as u64 || hex::encode(hash.finalize()) != rel.sha256 {
            return Err("not the published APK".to_string());
        }
        file.sync_all().await.map_err(|e| e.to_string())
    }
    .await;
    if let Err(err) = result {
        let _ = tokio::fs::remove_file(&tmp).await;
        return Err(err);
    }
    let path = apk_path(&state.data_dir, &rel.package, rel.version_code);
    tokio::fs::rename(&tmp, &path)
        .await
        .map_err(|e| e.to_string())?;
    prune_apks(&state.data_dir, &rel.package, rel.version_code).await;
    open_local_apk(&state.data_dir, rel)
        .await
        .ok_or_else(|| "stored copy vanished".to_string())
}

/// The headers every answer with APK bytes carries, whole or a range.
fn apk_headers(rel: &AndroidReleaseRow, length: u64) -> [(header::HeaderName, String); 7] {
    [
        (
            header::CONTENT_TYPE,
            "application/vnd.android.package-archive".to_string(),
        ),
        (header::CONTENT_LENGTH, length.to_string()),
        (header::ACCEPT_RANGES, "bytes".to_string()),
        (header::CACHE_CONTROL, "no-store".to_string()),
        (header::ETAG, etag(rel)),
        (
            header::HeaderName::from_static("x-version-code"),
            rel.version_code.to_string(),
        ),
        (
            header::HeaderName::from_static("x-content-sha256"),
            rel.sha256.clone(),
        ),
    ]
}

fn apk_response(rel: &AndroidReleaseRow, file: tokio::fs::File) -> Response {
    (
        StatusCode::OK,
        apk_headers(rel, rel.size as u64),
        file_body(file),
    )
        .into_response()
}

/// Bytes `start..=end` of the APK with 206, streamed from the file like the
/// whole of it.
async fn ranged_response(
    rel: &AndroidReleaseRow,
    mut file: tokio::fs::File,
    start: u64,
    end: u64,
) -> Response {
    if let Err(err) = file.seek(std::io::SeekFrom::Start(start)).await {
        return unavailable(err);
    }
    let length = end - start + 1;
    (
        StatusCode::PARTIAL_CONTENT,
        apk_headers(rel, length),
        [(
            header::CONTENT_RANGE,
            format!("bytes {start}-{end}/{}", rel.size),
        )],
        file_body(file.take(length)),
    )
        .into_response()
}

/// Streams `body` into `tmp`, checking what Go's `PublishAndroid` checks:
/// an APK (zip) of exactly `size` bytes whose SHA-256 is `sha`.
#[allow(clippy::result_large_err)]
async fn receive_apk(body: Body, tmp: &Path, size: u64, sha: &str) -> Result<(), Response> {
    let mut file = tokio::fs::File::create(tmp).await.map_err(unavailable)?;
    let mut stream = body.into_data_stream();
    let mut hash = Sha256::new();
    let mut total: u64 = 0;
    let mut head = Vec::with_capacity(4);
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.map_err(|err| invalid(format!("The upload broke off: {err}")))?;
        if head.len() < 4 {
            let take = (4 - head.len()).min(chunk.len());
            head.extend_from_slice(&chunk[..take]);
            if !b"PK\x03\x04".starts_with(&head) {
                return Err(invalid("The upload is not an APK."));
            }
        }
        total += chunk.len() as u64;
        if total > size {
            return Err(invalid("The upload is larger than its Content-Length."));
        }
        hash.update(&chunk);
        file.write_all(&chunk).await.map_err(unavailable)?;
    }
    if total != size {
        return Err(invalid(format!(
            "The upload ended after {total} of {size} bytes."
        )));
    }
    let got = hex::encode(hash.finalize());
    if got != sha {
        return Err(invalid(format!(
            "The upload's SHA-256 is {got}, not the announced one."
        )));
    }
    file.flush().await.map_err(unavailable)?;
    file.sync_all().await.map_err(unavailable)?;
    Ok(())
}

/// `PUT /v1/android/release?package=&versionCode=&versionName=&sha256=`:
/// a publisher machine uploads a new version.
pub async fn put_release(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<BTreeMap<String, String>>,
    body: Body,
) -> Response {
    let publisher = match require_machine_token(&state, &headers) {
        Ok(m) if state.cfg.android_publishers.iter().any(|p| p == &m) => m,
        _ => {
            eprintln!("prism-worker: rejected an Android upload");
            return error(
                StatusCode::UNAUTHORIZED,
                "Only a publisher machine may upload.",
                "unauthorized",
            );
        }
    };
    let pkg = match request_package(&q) {
        Ok(p) => p,
        Err(resp) => return resp,
    };
    let size = headers
        .get(header::CONTENT_LENGTH)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.parse::<u64>().ok())
        .unwrap_or(0);
    if size == 0 || size > MAX_ANDROID_APK_BYTES {
        return invalid(format!(
            "The upload needs a Content-Length of at most {MAX_ANDROID_APK_BYTES} bytes."
        ));
    }
    if state.apk_store == ApkStore::Relay
        && let Some(cluster) = &state.host_cluster_url
    {
        return relay_upload(cluster, &headers, &q, body, size).await;
    }
    let raw_code = q.get("versionCode").map(String::as_str).unwrap_or("");
    let version_code: i64 = match raw_code.parse() {
        Ok(v) if v > 0 => v,
        _ => return invalid("versionCode must be a positive integer."),
    };
    let sha = q
        .get("sha256")
        .map(|s| s.trim().to_ascii_lowercase())
        .unwrap_or_default();
    if sha.len() != 64 || !sha.bytes().all(|b| b.is_ascii_hexdigit()) {
        return invalid("sha256 (64 hex digits) is required.");
    }
    let mut version_name =
        rocky_prism::truncate(q.get("versionName").map(|s| s.trim()).unwrap_or(""), 100);
    if version_name.is_empty() {
        version_name = raw_code.to_string();
    }
    match state.client.get_android_release(&pkg).await {
        Ok(Some(current)) if version_code <= current.version_code => {
            return error(
                StatusCode::CONFLICT,
                format!(
                    "Version {} is published; an upload needs a higher version code.",
                    current.version_code
                ),
                "conflict",
            );
        }
        Ok(_) => {}
        Err(err) => return unavailable(err),
    }

    if let Err(err) = tokio::fs::create_dir_all(package_dir(&state.data_dir, &pkg)).await {
        return unavailable(err);
    }
    let tmp = temp_path(&state.data_dir, &pkg, version_code);
    if let Err(resp) = receive_apk(body, &tmp, size, &sha).await {
        let _ = tokio::fs::remove_file(&tmp).await;
        return resp;
    }
    let rel = AndroidReleaseRow {
        package: pkg.clone(),
        version_code,
        version_name,
        sha256: sha,
        size: size as i64,
        uploaded_at: (state.now_fn)(),
        uploaded_by: publisher,
        stored_on: state.node.clone(),
    };
    // The row first: an upload that lost a race must not replace the
    // winner's file.
    match state.client.put_android_release(&rel).await {
        Ok(true) => {}
        Ok(false) => {
            let _ = tokio::fs::remove_file(&tmp).await;
            return error(
                StatusCode::CONFLICT,
                "A newer version was published during this upload.",
                "conflict",
            );
        }
        Err(err) => {
            let _ = tokio::fs::remove_file(&tmp).await;
            return unavailable(err);
        }
    }
    let path = apk_path(&state.data_dir, &pkg, version_code);
    if let Err(err) = tokio::fs::rename(&tmp, &path).await {
        let _ = tokio::fs::remove_file(&tmp).await;
        return unavailable(err);
    }
    prune_apks(&state.data_dir, &pkg, version_code).await;
    println!(
        "prism-worker: android app published: {pkg} {version_code} ({size} bytes) by {}",
        rel.uploaded_by
    );
    (StatusCode::CREATED, Json(rel)).into_response()
}

/// The most of the workers' answer to a relayed upload that is passed back:
/// a release row or an error, a few hundred bytes.
const RELAY_ANSWER_MAX: usize = 64 << 10;

/// Passes a publisher's upload on to the workers unchanged (its token, its
/// query, its body as it streams in) and answers what they answered: they
/// check it and store it, as they did before hosts served the API. The
/// caller checked its `Content-Length` (`size`, at most
/// [`MAX_ANDROID_APK_BYTES`]); a body that runs past it is cut off and the
/// relay fails, and at most [`RELAY_ANSWER_MAX`] of the answer is read.
async fn relay_upload(
    cluster: &str,
    headers: &HeaderMap,
    q: &BTreeMap<String, String>,
    body: Body,
    size: u64,
) -> Response {
    use futures_util::StreamExt;
    let query = url::form_urlencoded::Serializer::new(String::new())
        .extend_pairs(q)
        .finish();
    let http = match reqwest::Client::builder()
        .connect_timeout(std::time::Duration::from_secs(10))
        .timeout(std::time::Duration::from_secs(30 * 60))
        .redirect(reqwest::redirect::Policy::none())
        .build()
    {
        Ok(http) => http,
        Err(err) => return unavailable(err),
    };
    let mut sent: u64 = 0;
    let limited = body.into_data_stream().map(move |chunk| {
        let chunk = chunk.map_err(std::io::Error::other)?;
        sent += chunk.len() as u64;
        if sent > size {
            return Err(std::io::Error::other(
                "the upload is larger than its Content-Length",
            ));
        }
        Ok(chunk)
    });
    let mut req = http
        .put(format!("{cluster}/v1/android/release?{query}"))
        .header(header::CONTENT_LENGTH, size)
        .body(reqwest::Body::wrap_stream(limited));
    if let Some(value) = headers.get(header::AUTHORIZATION) {
        req = req.header(header::AUTHORIZATION, value);
    }
    match req.send().await {
        Ok(mut resp) => {
            let status =
                StatusCode::from_u16(resp.status().as_u16()).unwrap_or(StatusCode::BAD_GATEWAY);
            let content_type = resp.headers().get(header::CONTENT_TYPE).cloned();
            let mut bytes = Vec::new();
            while let Ok(Some(chunk)) = resp.chunk().await {
                let room = RELAY_ANSWER_MAX - bytes.len();
                bytes.extend_from_slice(&chunk[..chunk.len().min(room)]);
                if chunk.len() >= room {
                    break;
                }
            }
            println!("prism-worker: passed an Android upload on to the workers: {status}");
            let mut out = (status, bytes).into_response();
            if let Some(content_type) = content_type {
                out.headers_mut().insert(header::CONTENT_TYPE, content_type);
            }
            out
        }
        Err(err) => {
            eprintln!("prism-worker: could not pass an Android upload on to the workers: {err}");
            error(
                StatusCode::BAD_GATEWAY,
                "The workers did not take the upload; try again.",
                "relay_failed",
            )
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::machine_token;
    use crate::config::Config;
    use crate::http::router;
    use axum::http::Request;
    use http_body_util::BodyExt;
    use rocky_prism::PrismClient;
    use std::sync::Arc;
    use tower::ServiceExt;

    const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";

    pub(crate) fn apk(tag: &str) -> Vec<u8> {
        let mut v = b"PK\x03\x04".to_vec();
        v.extend_from_slice(tag.repeat(40_000).as_bytes());
        v
    }

    pub(crate) fn sha(data: &[u8]) -> String {
        hex::encode(Sha256::digest(data))
    }

    pub(crate) async fn state(client: &Arc<PrismClient>, data: &Path, node: &str) -> AppState {
        let cfg = Config {
            android_publishers: vec!["builder".into()],
            ..Default::default()
        };
        AppState::new(Arc::clone(client), Some(KEY.to_vec()))
            .with_config(Arc::new(cfg))
            .with_data_dir(data.to_path_buf())
            .with_node(node)
    }

    pub(crate) async fn put(
        app: &axum::Router,
        machine: &str,
        query: &str,
        body: Vec<u8>,
        content_length: Option<usize>,
    ) -> (StatusCode, serde_json::Value) {
        let token = machine_token(KEY, machine).unwrap();
        let mut req = Request::builder()
            .method("PUT")
            .uri(format!("/v1/android/release?{query}"))
            .header("authorization", format!("Bearer {token}"));
        if let Some(len) = content_length.or(Some(body.len())) {
            req = req.header("content-length", len.to_string());
        }
        let res = app
            .clone()
            .oneshot(req.body(Body::from(body)).unwrap())
            .await
            .unwrap();
        let status = res.status();
        let body = res.into_body().collect().await.unwrap().to_bytes();
        (status, serde_json::from_slice(&body).unwrap_or_default())
    }

    pub(crate) async fn get(app: &axum::Router, uri: &str) -> (StatusCode, HeaderMap, Vec<u8>) {
        let res = app
            .clone()
            .oneshot(Request::builder().uri(uri).body(Body::empty()).unwrap())
            .await
            .unwrap();
        let (status, headers) = (res.status(), res.headers().clone());
        let body = res.into_body().collect().await.unwrap().to_bytes().to_vec();
        (status, headers, body)
    }

    #[tokio::test]
    async fn uploads_are_checked_like_the_go_server_checks_them() {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
                .await
                .unwrap(),
        );
        let data = dir.path().join("data");
        let app = router(state(&client, &data, "prism-worker-0").await);
        let v10 = apk("ten");
        let q10 = format!("versionCode=10&versionName=1.0&sha256={}", sha(&v10));

        let (status, _) = put(&app, "home-mac", &q10, v10.clone(), None).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED, "not a publisher");
        for (query, body, len) in [
            ("versionCode=10".to_string(), v10.clone(), None),
            (
                format!("versionCode=0&sha256={}", sha(&v10)),
                v10.clone(),
                None,
            ),
            (q10.clone(), b"not a zip at all".to_vec(), None),
            (
                format!("versionCode=10&sha256={}", sha(b"other")),
                v10.clone(),
                None,
            ),
            (q10.clone(), v10.clone(), Some(v10.len() + 10)),
            (q10.clone(), v10.clone(), Some(0)),
            (format!("{q10}&package=../../etc"), v10.clone(), None),
            (format!("{q10}&package=At.Quickme"), v10.clone(), None),
        ] {
            let (status, body) = put(&app, "builder", &query, body, len).await;
            assert_eq!(status, StatusCode::BAD_REQUEST, "{query} {body}");
        }
        assert!(
            client
                .get_android_release(DEFAULT_ANDROID_PACKAGE)
                .await
                .unwrap()
                .is_none()
        );

        let (status, rel) = put(&app, "builder", &q10, v10.clone(), None).await;
        assert_eq!(status, StatusCode::CREATED, "{rel}");
        assert_eq!(rel["versionCode"], 10);
        assert_eq!(rel["uploadedBy"], "builder");
        assert!(rel.get("storedOn").is_none());
        let (status, _) = put(&app, "builder", &q10, v10.clone(), None).await;
        assert_eq!(status, StatusCode::CONFLICT);

        let (status, _, body) = get(&app, "/v1/android/release").await;
        assert_eq!(status, StatusCode::OK);
        let meta: serde_json::Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(meta["sha256"], sha(&v10));
        let (status, headers, body) = get(&app, "/v1/android/release.apk").await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(headers["x-version-code"], "10");
        assert_eq!(body, v10);

        // A newer version replaces the stored one; the volume keeps one per package.
        let v11 = apk("eleven");
        let q11 = format!("versionCode=11&sha256={}", sha(&v11));
        let (status, rel) = put(&app, "builder", &q11, v11.clone(), None).await;
        assert_eq!(status, StatusCode::CREATED);
        assert_eq!(rel["versionName"], "11", "defaults to the version code");
        let (_, _, body) = get(&app, "/v1/android/release.apk").await;
        assert_eq!(body, v11);
        let mut files: Vec<String> =
            std::fs::read_dir(data.join("android").join(DEFAULT_ANDROID_PACKAGE))
                .unwrap()
                .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
                .collect();
        files.sort();
        assert_eq!(files, ["11.apk"]);

        // Another package has its own channel.
        let (status, _, _) = get(
            &app,
            "/v1/android/release.apk?package=at.quickme.prism.debug",
        )
        .await;
        assert_eq!(status, StatusCode::NOT_FOUND);
    }

    async fn get_with(
        app: &axum::Router,
        uri: &str,
        headers: &[(&str, &str)],
    ) -> (StatusCode, HeaderMap, Vec<u8>) {
        let mut req = Request::builder().uri(uri);
        for (name, value) in headers {
            req = req.header(*name, *value);
        }
        let res = app
            .clone()
            .oneshot(req.body(Body::empty()).unwrap())
            .await
            .unwrap();
        let (status, headers) = (res.status(), res.headers().clone());
        let body = res.into_body().collect().await.unwrap().to_bytes().to_vec();
        (status, headers, body)
    }

    #[tokio::test]
    async fn a_device_fetches_byte_ranges_of_the_published_apk() {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
                .await
                .unwrap(),
        );
        let app = router(state(&client, &dir.path().join("data"), "prism-worker-0").await);
        let v10 = apk("ten");
        let size = v10.len();
        let q = format!("versionCode=10&sha256={}", sha(&v10));
        assert_eq!(
            put(&app, "builder", &q, v10.clone(), None).await.0,
            StatusCode::CREATED
        );
        let uri = "/v1/android/release.apk?versionCode=10";

        let (status, headers, body) = get(&app, uri).await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(headers["accept-ranges"], "bytes");
        assert_eq!(headers["content-length"], size.to_string());
        assert_eq!(body, v10);

        for (range, start, end) in [
            ("bytes=100-199", 100, 199),
            ("bytes=0-0", 0, 0),
            // An end past the file is cut to it.
            ("bytes=70000-999999999", 70000, size - 1),
            ("bytes=70000-", 70000, size - 1),
            ("bytes=-1000", size - 1000, size - 1),
            ("bytes=-999999999", 0, size - 1),
        ] {
            let (status, headers, body) = get_with(&app, uri, &[("range", range)]).await;
            assert_eq!(status, StatusCode::PARTIAL_CONTENT, "{range}");
            assert_eq!(
                headers["content-range"],
                format!("bytes {start}-{end}/{size}"),
                "{range}"
            );
            assert_eq!(headers["content-length"], (end - start + 1).to_string());
            assert_eq!(headers["accept-ranges"], "bytes");
            assert_eq!(headers["x-version-code"], "10");
            assert_eq!(headers["x-content-sha256"], sha(&v10));
            assert_eq!(headers["cache-control"], "no-store");
            assert_eq!(
                headers["content-type"],
                "application/vnd.android.package-archive"
            );
            assert_eq!(body, &v10[start..=end], "{range}");
        }

        for range in [
            format!("bytes={size}-"),
            format!("bytes={size}-{}", size + 10),
            "bytes=-0".to_string(),
            "bytes=200-100".to_string(),
            "bytes=abc".to_string(),
            "bytes=1-x".to_string(),
            "bytes".to_string(),
        ] {
            let (status, headers, _) = get_with(&app, uri, &[("range", &range)]).await;
            assert_eq!(status, StatusCode::RANGE_NOT_SATISFIABLE, "{range}");
            assert_eq!(headers["content-range"], format!("bytes */{size}"));
        }

        // Several ranges, another unit, or an If-Range naming another
        // version: the whole file.
        for headers in [
            &[("range", "bytes=0-1,5-6")][..],
            &[("range", "items=0-1")][..],
            &[("range", "bytes=0-1"), ("if-range", "\"0000\"")][..],
        ] {
            let (status, _, body) = get_with(&app, uri, headers).await;
            assert_eq!(status, StatusCode::OK, "{headers:?}");
            assert_eq!(body, v10);
        }
        let etag = format!("\"{}\"", sha(&v10));
        let (status, headers, body) =
            get_with(&app, uri, &[("range", "bytes=4-9"), ("if-range", &etag)]).await;
        assert_eq!(status, StatusCode::PARTIAL_CONTENT);
        assert_eq!(headers["etag"], etag.as_str());
        assert_eq!(body, &v10[4..=9]);

        // A device that expects another version starts over.
        for uri in [
            "/v1/android/release.apk?versionCode=9",
            "/v1/android/release.apk?versionCode=11",
        ] {
            let (status, _, body) = get_with(&app, uri, &[("range", "bytes=0-9")]).await;
            assert_eq!(status, StatusCode::CONFLICT, "{uri}");
            let body: serde_json::Value = serde_json::from_slice(&body).unwrap();
            assert_eq!(body["code"], "conflict");
        }
        let (status, _, _) = get(&app, "/v1/android/release.apk?versionCode=9").await;
        assert_eq!(status, StatusCode::CONFLICT);
        let (status, _, _) = get(&app, "/v1/android/release.apk?versionCode=ten").await;
        assert_eq!(status, StatusCode::BAD_REQUEST);
    }

    #[tokio::test]
    async fn a_worker_serves_an_apk_uploaded_to_another_worker() {
        let dir = tempfile::tempdir().unwrap();
        // One database stands in for the replicated one; each worker has its own volume.
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
                .await
                .unwrap(),
        );
        let a = router(state(&client, &dir.path().join("a"), "prism-worker-0").await);
        let a_url = crate::testutil::serve(a.clone()).await;
        let b_state = state(&client, &dir.path().join("b"), "prism-worker-1")
            .await
            .with_peer_http(Arc::new(move |node: &str| {
                (node == "prism-worker-0").then(|| a_url.clone())
            }));
        let b = router(b_state);

        let v10 = apk("ten");
        let q = format!("versionCode=10&sha256={}", sha(&v10));
        assert_eq!(
            put(&a, "builder", &q, v10.clone(), None).await.0,
            StatusCode::CREATED
        );

        // The first request for a range fetches the whole APK from a, then
        // answers the range from b's copy.
        let (status, _, body) = get_with(
            &b,
            "/v1/android/release.apk?versionCode=10",
            &[("range", "bytes=1000-1999")],
        )
        .await;
        assert_eq!(status, StatusCode::PARTIAL_CONTENT);
        assert_eq!(body, &v10[1000..2000]);
        let (status, _, body) = get(&b, "/v1/android/release.apk").await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(body, v10);
        // Cached on b's volume now.
        assert!(
            dir.path()
                .join("b/android/at.quickme.prism/10.apk")
                .exists()
        );

        // A peer fetch always copies the whole file.
        let (status, _, body) = get_with(
            &a,
            "/v1/android/release.apk",
            &[(PEER_FETCH_HEADER, "1"), ("range", "bytes=0-9")],
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(body, v10);

        // A peer fetch is never forwarded again.
        std::fs::remove_file(dir.path().join("a/android/at.quickme.prism/10.apk")).unwrap();
        std::fs::remove_file(dir.path().join("b/android/at.quickme.prism/10.apk")).unwrap();
        let res = b
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/v1/android/release.apk")
                    .header(PEER_FETCH_HEADER, "1")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::NOT_FOUND);
        let (status, _, _) = get(&b, "/v1/android/release.apk").await;
        assert_eq!(status, StatusCode::NOT_FOUND);
    }
    #[tokio::test]
    async fn a_host_storing_apks_and_the_workers_fetch_each_others() {
        let dir = tempfile::tempdir().unwrap();
        let link = rocky_tcp::Options::new(([127, 0, 0, 1], 0).into())
            .start()
            .await
            .unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(
                dir.path().join("db").display().to_string(),
                rocky_sdk::Network::Borrowed(link.transport()).into(),
            )
            .await
            .unwrap(),
        );
        let source = router(state(&client, &dir.path().join("source"), "prism-worker-0").await);
        let source_url = crate::testutil::serve(source.clone()).await;
        // The host's address, known before it serves: the workers' fleet
        // config names it (`machines.david-mm-linz.prism_url`).
        let host_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let host_url = format!("http://{}", host_listener.local_addr().unwrap());
        let fleet = Config {
            android_publishers: vec!["builder".into()],
            machines: [(
                "david-mm-linz".to_string(),
                crate::config::MachineConfig {
                    prism_url: host_url.clone(),
                    ..Default::default()
                },
            )]
            .into(),
            ..Default::default()
        };
        let worker = router(
            state(&client, &dir.path().join("worker"), "prism-worker-1")
                .await
                .with_config(Arc::new(fleet))
                .with_peer_http(Arc::new(move |node| {
                    (node == "prism-worker-0").then(|| source_url.clone())
                })),
        );
        let ingress = crate::testutil::serve(worker.clone()).await;
        // A host that stores what is uploaded to it (PRISM_HOST_APK_STORE=local,
        // once every serving worker fetches from hosts).
        let host = crate::host_api::host_router(
            state(&client, &dir.path().join("host"), "david-mm-linz")
                .await
                .with_host_api(&ingress)
                .with_apk_store(ApkStore::Local),
            crate::host::HealthAnswer {
                machine: "david-mm-linz".into(),
            },
            crate::host_api::TraefikAccess::default(),
        );
        tokio::spawn({
            let host = host.clone();
            async move {
                let _ = axum::serve(host_listener, host).await;
            }
        });
        // Its replicated registration names another address: it is not
        // where the worker fetches from.
        let decoy_hits = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let decoy = crate::testutil::serve(axum::Router::new().fallback({
            let decoy_hits = Arc::clone(&decoy_hits);
            move || async move {
                decoy_hits.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                StatusCode::NOT_FOUND
            }
        }))
        .await;
        client
            .register_host(
                &rocky_prism::HostEntry {
                    machine: "david-mm-linz".into(),
                    contact: client.contact().await.unwrap(),
                    health: format!("{decoy}/health"),
                    ..Default::default()
                },
                1,
            )
            .await
            .unwrap();

        let v10 = apk("worker");
        let q = format!("versionCode=10&sha256={}", sha(&v10));
        assert_eq!(
            put(&source, "builder", &q, v10.clone(), None).await.0,
            StatusCode::CREATED
        );
        let (status, _, bytes) = get(&host, "/v1/android/release.apk").await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(bytes, v10);

        let v11 = apk("host");
        let q = format!("versionCode=11&sha256={}", sha(&v11));
        assert_eq!(
            put(&host, "builder", &q, v11.clone(), None).await.0,
            StatusCode::CREATED
        );
        let (status, _, bytes) = get(&worker, "/v1/android/release.apk").await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(bytes, v11);
        assert_eq!(
            decoy_hits.load(std::sync::atomic::Ordering::SeqCst),
            0,
            "never fetched from the replicated health URL"
        );
    }

    /// Review finding 4 (second round): a release row stored on a host the
    /// worker's fleet config doesn't name, whose replicated registration
    /// points elsewhere, and one whose `stored_on` smuggles an address: the
    /// worker fetches from neither and answers 404.
    #[tokio::test]
    async fn a_replicated_address_never_steers_an_apk_fetch() {
        let dir = tempfile::tempdir().unwrap();
        let link = rocky_tcp::Options::new(([127, 0, 0, 1], 0).into())
            .start()
            .await
            .unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(
                dir.path().join("db").display().to_string(),
                rocky_sdk::Network::Borrowed(link.transport()).into(),
            )
            .await
            .unwrap(),
        );
        let hits = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let elsewhere = crate::testutil::serve(axum::Router::new().fallback({
            let hits = Arc::clone(&hits);
            move || async move {
                hits.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                StatusCode::NOT_FOUND
            }
        }))
        .await;
        let elsewhere_host = elsewhere.trim_start_matches("http://").to_string();
        client
            .register_host(
                &rocky_prism::HostEntry {
                    machine: "david-evil".into(),
                    contact: client.contact().await.unwrap(),
                    health: format!("{elsewhere}/health"),
                    ..Default::default()
                },
                1,
            )
            .await
            .unwrap();
        let worker = router(
            state(&client, &dir.path().join("worker"), "prism-worker-1")
                .await
                .with_peer_http(Arc::new(|_: &str| None)),
        );
        for stored_on in ["david-evil", &format!("{elsewhere_host}/x#")] {
            let data = apk(stored_on);
            let rel = AndroidReleaseRow {
                package: DEFAULT_ANDROID_PACKAGE.into(),
                version_code: 0,
                version_name: "x".into(),
                sha256: sha(&data),
                size: data.len() as i64,
                uploaded_at: 1,
                uploaded_by: "builder".into(),
                stored_on: stored_on.to_string(),
            };
            let current = client
                .get_android_release(DEFAULT_ANDROID_PACKAGE)
                .await
                .unwrap()
                .map_or(0, |r| r.version_code);
            let rel = AndroidReleaseRow {
                version_code: current + 1,
                ..rel
            };
            assert!(client.put_android_release(&rel).await.unwrap());
            let (status, _, _) = get(&worker, "/v1/android/release.apk").await;
            assert_eq!(status, StatusCode::NOT_FOUND, "{stored_on}");
        }
        assert_eq!(hits.load(std::sync::atomic::Ordering::SeqCst), 0);
    }

    /// Review finding 4: during the rollout a host passes an upload on to
    /// the workers, so the release row's `stored_on` names a pod, which a
    /// worker older than the host relay (it resolves `stored_on` only as a
    /// pod, through its peers) still serves; the host serves it through the
    /// workers.
    #[tokio::test]
    async fn a_host_passes_uploads_on_so_older_workers_still_serve_them() {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
                .await
                .unwrap(),
        );
        let ingress_worker =
            router(state(&client, &dir.path().join("worker1"), "prism-worker-1").await);
        let ingress = crate::testutil::serve(ingress_worker.clone()).await;
        let peer = ingress.clone();
        // As an old worker: the pod that stores it, through its peers only.
        let old_worker = router(
            state(&client, &dir.path().join("worker0"), "prism-worker-0")
                .await
                .with_peer_http(Arc::new(move |node| {
                    (node == "prism-worker-1").then(|| peer.clone())
                })),
        );
        let host_state = crate::host_api::host_state(
            Arc::clone(&client),
            "david-mm-linz",
            &dir.path().join("host"),
            crate::config::Config {
                android_publishers: vec!["builder".into()],
                ..Default::default()
            },
            &ingress,
            |k: &str| (k == "PRISM_EVENT_KEY").then(|| String::from_utf8(KEY.to_vec()).unwrap()),
        );
        assert_eq!(
            host_state.apk_store,
            ApkStore::Relay,
            "a host relays by default"
        );
        let host = crate::host_api::host_router(
            host_state,
            crate::host::HealthAnswer {
                machine: "david-mm-linz".into(),
            },
            crate::host_api::TraefikAccess::default(),
        );

        let v10 = apk("from the host");
        let q = format!("versionCode=10&versionName=1.0%20beta&sha256={}", sha(&v10));
        let (status, row) = put(&host, "builder", &q, v10.clone(), None).await;
        assert_eq!(status, StatusCode::CREATED, "{row}");
        assert_eq!(row["versionName"], "1.0 beta", "{row}");
        let rel = client
            .get_android_release(DEFAULT_ANDROID_PACKAGE)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(rel.stored_on, "prism-worker-1");
        assert!(!dir.path().join("host").exists(), "the host keeps no copy");
        for (who, app) in [("the old worker", &old_worker), ("the host", &host)] {
            let (status, _, bytes) = get(app, "/v1/android/release.apk").await;
            assert_eq!(status, StatusCode::OK, "{who}");
            assert_eq!(bytes, v10, "{who}");
        }
        // The workers' answers come back as they are: a refusal, too.
        let (status, _) = put(&host, "builder", &q, v10.clone(), None).await;
        assert_eq!(status, StatusCode::CONFLICT);
        let (status, _) = put(&host, "not-a-publisher", &q, v10, None).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
    }
    /// Review nit 6: a host in relay mode checks the upload's
    /// `Content-Length` before it passes anything on, never sends more than
    /// it, and reads only the start of a huge answer.
    #[tokio::test]
    async fn a_relayed_upload_is_bounded_both_ways() {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
                .await
                .unwrap(),
        );
        let hits = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let cluster = crate::testutil::serve(axum::Router::new().fallback({
            let hits = Arc::clone(&hits);
            move |body: axum::body::Bytes| async move {
                hits.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                (
                    StatusCode::CREATED,
                    format!("{}{}", body.len(), " ".repeat(1 << 20)),
                )
            }
        }))
        .await;
        let host = crate::host_api::host_router(
            crate::host_api::host_state(
                Arc::clone(&client),
                "david-mm-linz",
                &dir.path().join("host"),
                crate::config::Config {
                    android_publishers: vec!["builder".into()],
                    ..Default::default()
                },
                &cluster,
                |k: &str| {
                    (k == "PRISM_EVENT_KEY").then(|| String::from_utf8(KEY.to_vec()).unwrap())
                },
            ),
            crate::host::HealthAnswer {
                machine: "david-mm-linz".into(),
            },
            crate::host_api::TraefikAccess::default(),
        );
        let data = apk("relay");
        let q = format!("versionCode=10&sha256={}", sha(&data));
        let too_big = (MAX_ANDROID_APK_BYTES + 1) as usize;
        let (status, _) = put(&host, "builder", &q, data.clone(), Some(too_big)).await;
        assert_eq!(status, StatusCode::BAD_REQUEST);
        assert_eq!(
            hits.load(std::sync::atomic::Ordering::SeqCst),
            0,
            "nothing passed on"
        );

        let token = machine_token(KEY, "builder").unwrap();
        let res = host
            .clone()
            .oneshot(
                Request::builder()
                    .method("PUT")
                    .uri(format!("/v1/android/release?{q}"))
                    .header("authorization", format!("Bearer {token}"))
                    .header("content-length", data.len().to_string())
                    .body(Body::from(data.clone()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::CREATED);
        let body = res.into_body().collect().await.unwrap().to_bytes();
        assert_eq!(
            body.len(),
            RELAY_ANSWER_MAX,
            "the answer is cut at its bound"
        );
        assert!(body.starts_with(data.len().to_string().as_bytes()));
        assert_eq!(hits.load(std::sync::atomic::Ordering::SeqCst), 1);
    }
}
