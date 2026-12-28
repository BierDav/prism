use super::*;
use crate::auth::{device_upload_token, machine_token};
use crate::config::Config;
use crate::{http::router, testutil::serve};
use axum::{
    Router,
    body::Body,
    http::{HeaderMap, Method, Request, Uri, header},
};
use http_body_util::BodyExt;
use rocky_prism::PrismClient;
use serde_json::Value;
use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};
use tower::ServiceExt;

const KEY: &[u8] = b"prism-test-event-key-0123456789abcdef";
// Start of an Ogg page with one 19-byte Opus identification packet.
const OPUS: &str = concat!(
    "OggS\0\x02",
    "\0\0\0\0\0\0\0\0",
    "\0\0\0\0",
    "\0\0\0\0",
    "\0\0\0\0",
    "\x01\x13OpusHead\x01\x02\0\0\0\0\0\0\0\0\0"
);
// `fLaC` and its 34-byte STREAMINFO block.
const FLAC: &str = concat!(
    "fLaC\0\0\0\x22",
    "\x10\0\x10\0\0\0\0\0\0\0\x0b\x77\x02\x70\0\0\0\0",
    "\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0"
);
const ID: &str = "20261228T191500Z-0123456789ab";
const AT: &str = "test-phone/2026/12/28/20261228T191500Z-0123456789ab";
/// What the phone sends: android/test/RecordingsTest.kt writes the same.
const PHONE: &str = include_str!("phone-recording.json");

type Objects = Arc<Mutex<BTreeMap<String, Vec<u8>>>>;

/// A bucket in memory that wants signed requests.
async fn s3(objects: Objects) -> String {
    serve(Router::new().fallback(
        move |method: Method, uri: Uri, headers: HeaderMap, body: Bytes| {
            let objects = Arc::clone(&objects);
            async move {
                let auth = headers[header::AUTHORIZATION].to_str().unwrap();
                assert!(
                    auth.starts_with("AWS4-HMAC-SHA256 Credential=id/"),
                    "{auth}"
                );
                assert_eq!(
                    headers["x-amz-content-sha256"],
                    crate::s3::hex_sha256(&body).as_str()
                );
                let mut objects = objects.lock().unwrap();
                match method {
                    Method::PUT => {
                        objects.insert(uri.path().into(), body.to_vec());
                        StatusCode::OK.into_response()
                    }
                    _ => match objects.get(uri.path()) {
                        Some(object) => object.clone().into_response(),
                        None => StatusCode::NOT_FOUND.into_response(),
                    },
                }
            }
        },
    ))
    .await
}

struct App {
    router: Router,
    client: Arc<PrismClient>,
    _dir: tempfile::TempDir,
}

async fn app(url: &str) -> App {
    let dir = tempfile::tempdir().unwrap();
    let client = PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
        .await
        .unwrap();
    let client = Arc::new(client);
    let cfg = json!({
        "devices": {"test-phone": {"key": "k"}, "test-tablet": {"key": "k"}},
        "dev_hosts": {"test-host": "100.64.0.10"},
        "recordings": {"s3_url": url, "bucket": "voice", "devices": ["test-phone"]},
    });
    let state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()))
        .with_secrets(Arc::new(|name| match name {
            KEY_ID_SECRET => Some("id".into()),
            KEY_SECRET => Some("secret".into()),
            _ => None,
        }))
        .with_config(Arc::new(Config::parse(&cfg.to_string()).unwrap()));
    App {
        router: router(state),
        client,
        _dir: dir,
    }
}

async fn put(app: &App, path: &str, token: &str, body: impl Into<Body>) -> (StatusCode, Value) {
    let request = Request::put(format!("/v1/recordings/{path}"))
        .header(header::AUTHORIZATION, format!("Bearer {token}"))
        .body(body.into())
        .unwrap();
    let answer = app.router.clone().oneshot(request).await.unwrap();
    let status = answer.status();
    let bytes = answer.into_body().collect().await.unwrap().to_bytes();
    (
        status,
        serde_json::from_slice(&bytes).unwrap_or(Value::Null),
    )
}

fn phone() -> String {
    device_upload_token(KEY, "test-phone").unwrap()
}

#[tokio::test]
async fn a_recording_is_stored_with_its_words_and_a_row() {
    let objects = Objects::default();
    let app = app(&s3(Arc::clone(&objects)).await).await;
    let described: Value = serde_json::from_str(PHONE).unwrap();

    // Without its audio, or with half of it, there is no row.
    assert_eq!(put(&app, ID, &phone(), PHONE).await.0, StatusCode::CONFLICT);
    let audio = |body: &'static str| put_audio_as(&app, body);
    assert_eq!(audio("fLaC12").await, StatusCode::BAD_REQUEST);
    assert_eq!(audio(&FLAC[..FLAC.len() - 1]).await, StatusCode::OK);
    assert_eq!(put(&app, ID, &phone(), PHONE).await.0, StatusCode::CONFLICT);
    assert_eq!(app.client.recordings(0, i64::MAX, 10).await.unwrap(), []);

    // Whole, and sent twice because the first answer was lost.
    assert_eq!(audio(FLAC).await, StatusCode::OK);
    for _ in 0..2 {
        let (status, answer) = put(&app, ID, &phone(), PHONE).await;
        assert_eq!(status, StatusCode::OK, "{answer}");
        assert_eq!(answer["object"], format!("s3://voice/{AT}.flac"));
    }
    let rows = app.client.recordings(0, i64::MAX, 10).await.unwrap();
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].object, format!("s3://voice/{AT}.flac"));
    assert_eq!(
        (rows[0].kind.as_str(), rows[0].bytes),
        ("live", FLAC.len() as i64)
    );
    assert_eq!(rows[0].started_ms, described["started_ms"]);

    let objects = objects.lock().unwrap();
    assert_eq!(objects[&format!("/voice/{AT}.flac")], FLAC.as_bytes());
    let words: Value = serde_json::from_slice(&objects[&format!("/voice/{AT}.json")]).unwrap();
    assert_eq!(words["said"], described["said"]);
    assert_eq!(words["device"], "test-phone");
    assert_eq!(words["audio"], format!("{AT}.flac"));
    for field in [
        "codec",
        "sample_rate",
        "device_rate",
        "capture",
        "input",
        "raw_from_ms",
    ] {
        assert_eq!(words[field], described[field], "{field}");
    }
    assert_eq!(objects.len(), 2);
}

async fn put_audio_as(app: &App, body: &'static str) -> StatusCode {
    put(app, &format!("{ID}/audio"), &phone(), body).await.0
}

/// What an app from before FLAC still has waiting: Opus, and a description that doesn't say so.
#[tokio::test]
async fn keeps_watch_dictation_even_when_transcription_failed() {
    let objects = Objects::default();
    let app = app(&s3(Arc::clone(&objects)).await).await;
    let audio = OPUS.replacen("OpusHead\x01\x02", "OpusHead\x01\x01", 1);
    assert_eq!(
        put(&app, &format!("{ID}/audio"), &phone(), audio).await.0,
        StatusCode::OK
    );
    let meta = json!({"kind":"dictation","source":"watch","started_ms":1798485300000_i64,
        "duration_ms":900,"channels":["owner"],"bytes":OPUS.len(),"language":"de"});
    assert_eq!(
        put(&app, ID, &phone(), meta.to_string()).await.0,
        StatusCode::OK
    );
    let objects = objects.lock().unwrap();
    let saved: Value = serde_json::from_slice(&objects[&format!("/voice/{AT}.json")]).unwrap();
    assert_eq!(saved["said"], json!([]));
    assert_eq!(saved["source"], "watch");
    assert_eq!(saved["codec"], "opus");
    assert_eq!(saved["audio"], format!("{AT}.ogg"));
}

#[tokio::test]
async fn only_a_named_device_stores_and_only_recordings() {
    let objects = Objects::default();
    let app = app(&s3(Arc::clone(&objects)).await).await;
    let audio = format!("{ID}/audio");
    let tablet = device_upload_token(KEY, "test-tablet").unwrap();
    let host = machine_token(KEY, "test-host").unwrap();
    assert_eq!(
        put(&app, &audio, &tablet, "OggS").await.0,
        StatusCode::FORBIDDEN
    );
    assert_eq!(
        put(&app, &audio, &host, "OggS").await.0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        put(&app, &audio, "", "OggS").await.0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        put(&app, &audio, &phone(), "RIFF").await.0,
        StatusCode::BAD_REQUEST
    );
    for id in [
        "x",
        "20261228T191500Z-0123456789AB",
        "20261228T191500Z-0123456789ab0",
        "2026122%2FT191500Z-0123456789ab",
        "..%2F..%2Fx",
    ] {
        let status = put(&app, &format!("{id}/audio"), &phone(), "OggS").await.0;
        assert_eq!(status, StatusCode::BAD_REQUEST, "{id}");
    }
    for (field, value) in [
        ("kind", json!("call")),
        ("channels", json!(["prism"])),
        ("duration_ms", json!(0)),
        ("call_id", json!("")),
        ("bytes", json!(0)),
        ("kind", json!("dictation")),
        ("said", json!([{"who": "guest", "text": "hi"}])),
        ("extra", json!(1)),
        ("codec", json!("mp3")),
        ("sample_rate", json!(1)),
        ("raw_from_ms", json!(61_501)),
    ] {
        let mut wrong: Value = serde_json::from_str(PHONE).unwrap();
        wrong[field] = value;
        let status = put(&app, ID, &phone(), wrong.to_string()).await.0;
        assert_eq!(status, StatusCode::BAD_REQUEST, "{field}");
    }
    assert!(objects.lock().unwrap().is_empty());
}

#[tokio::test]
async fn off_until_configured_and_a_dead_bucket_is_an_error() {
    let audio = format!("{ID}/audio");
    let off = app("").await;
    assert_eq!(
        put(&off, &audio, &phone(), "OggS").await.0,
        StatusCode::SERVICE_UNAVAILABLE
    );
    let dead = app("http://127.0.0.1:1").await;
    assert_eq!(
        put(&dead, &audio, &phone(), OPUS).await.0,
        StatusCode::BAD_GATEWAY
    );
}
