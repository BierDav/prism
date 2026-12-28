//! The owner's recordings (docs/recordings.md): the audio of what they dictate
//! and of their Live conversations, from their phone into their own S3 bucket,
//! with a row in Prism's database that says where it is.
//!
//! The phone sends a recording in two steps, each safe to repeat:
//!
//! 1. `PUT /v1/recordings/{id}/audio`: the Ogg Opus file.
//! 2. `PUT /v1/recordings/{id}`: what it is and what was said ([`Recording`]),
//!    stored next to the audio as JSON. Only then the row is written, so a row
//!    never points to audio that isn't there.
//!
//! The bucket alone is complete: its keys and JSON files are enough to write
//! the rows again. Only a device in `recordings.devices` may store, nothing
//! here reads a recording back, and nothing of one is ever logged.

use crate::authorize::DeviceIdentity;
use crate::config::RecordingsConfig;
use crate::http::AppState;
use crate::s3::{Bucket, S3Error};
use axum::{
    Extension, Json,
    body::Bytes,
    extract::{Path, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use rocky_prism::RecordingRow;
use serde::{Deserialize, Serialize};
use serde_json::json;

pub(crate) const KEY_ID_SECRET: &str = "PRISM_RECORDINGS_S3_KEY_ID";
pub(crate) const KEY_SECRET: &str = "PRISM_RECORDINGS_S3_SECRET";
/// The phone starts a new file every 10 minutes, which is about 5 MB.
pub(crate) const MAX_AUDIO: usize = 32 << 20;
pub(crate) const MAX_BODY: usize = 4 << 20;
const MAX_DURATION_MS: i64 = 6 * 60 * 60 * 1000;

/// Something said in a recording.
#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Line {
    /// `owner` or `prism`.
    who: String,
    text: String,
    /// When it was written down, from the recording's start.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    at_ms: Option<i64>,
}

/// What the phone says of a recording (android/.../recordings/Recordings.kt).
#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Recording {
    /// `dictation`, or `live`.
    kind: String,
    /// The microphone it was said into: `phone` or `watch`.
    source: String,
    started_ms: i64,
    duration_ms: i64,
    /// What each channel holds: `["owner"]` or `["owner", "prism"]`.
    channels: Vec<String>,
    /// The size of the audio, so half an upload is noticed.
    bytes: u64,
    #[serde(default)]
    language: String,
    /// The model that wrote it down.
    #[serde(default)]
    model: String,
    #[serde(default)]
    conversation_id: String,
    /// The Live call it is a piece of, and which one, from 0.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    call_id: String,
    #[serde(default)]
    part: u32,
    #[serde(default)]
    said: Vec<Line>,
}

impl Recording {
    fn check(&self) -> Result<(), &'static str> {
        let owner_and_prism = self.channels == ["owner", "prism"];
        if !matches!(self.kind.as_str(), "dictation" | "live") {
            return Err("kind must be dictation or live");
        }
        if !matches!(self.source.as_str(), "phone" | "watch") {
            return Err("source must be phone or watch");
        }
        if self.kind == "dictation" && self.channels != ["owner"] {
            return Err("dictation needs a single owner channel");
        }
        if self.kind == "live" && (!owner_and_prism || self.call_id.is_empty()) {
            return Err("live needs two channels and a call ID");
        }
        if !(1..=MAX_AUDIO as u64).contains(&self.bytes) {
            return Err("bytes is out of range");
        }
        if self.started_ms <= 0 || !(1..=MAX_DURATION_MS).contains(&self.duration_ms) {
            return Err("started_ms or duration_ms is out of range");
        }
        if self.said.iter().any(|l| !self.channels.contains(&l.who)) {
            return Err("who must be owner or prism");
        }
        if [
            &self.language,
            &self.model,
            &self.conversation_id,
            &self.call_id,
        ]
        .iter()
        .any(|v| v.len() > 200)
        {
            return Err("a name is too long");
        }
        Ok(())
    }
}

/// Where a recording is in the bucket, without its extension. IDs are
/// `YYYYMMDDTHHMMSSZ-<12 hex digits>`, so the day comes from the ID.
fn object_key(device: &str, id: &str) -> Option<String> {
    let (at, random) = id.split_once('-')?;
    let digits = |s: &str| s.bytes().all(|b| b.is_ascii_digit());
    let plain = |s: &str| {
        s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    };
    let shaped = at.is_ascii()
        && at.len() == 16
        && digits(&at[..8])
        && &at[8..9] == "T"
        && digits(&at[9..15])
        && &at[15..] == "Z"
        && random.len() == 12
        && random
            .bytes()
            .all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'));
    (shaped && !device.is_empty() && plain(device))
        .then(|| format!("{device}/{}/{}/{}/{id}", &at[..4], &at[4..6], &at[6..8]))
}

fn refuse(status: StatusCode, message: impl Into<String>, code: &'static str) -> Response {
    crate::admin::error(status, message.into(), code)
}

fn failed(err: S3Error) -> Response {
    eprintln!("prism-worker: storing a recording failed: {err}");
    refuse(
        StatusCode::BAD_GATEWAY,
        "The recording could not be stored.",
        "storage_failed",
    )
}

struct Keys {
    id: String,
    secret: String,
}

impl Keys {
    fn of(state: &AppState) -> Option<Self> {
        let secret = |name| (state.secrets)(name).filter(|v| !v.is_empty());
        match (
            state.cfg.recordings.on(),
            secret(KEY_ID_SECRET),
            secret(KEY_SECRET),
        ) {
            (true, Some(id), Some(secret)) => Some(Self { id, secret }),
            _ => None,
        }
    }

    fn bucket<'a>(&'a self, cfg: &'a RecordingsConfig) -> Bucket<'a> {
        Bucket {
            url: cfg.s3_url.trim(),
            name: &cfg.bucket,
            key_id: &self.id,
            secret: &self.secret,
        }
    }
}

fn invalid(message: impl Into<String>) -> Response {
    refuse(StatusCode::BAD_REQUEST, message, "invalid_recording")
}

/// `PUT /v1/recordings/{id}/audio`: the Ogg Opus file.
pub(crate) async fn put_audio(
    State(state): State<AppState>,
    Extension(DeviceIdentity(device)): Extension<DeviceIdentity>,
    Path(id): Path<String>,
    body: Bytes,
) -> Response {
    let Some(keys) = Keys::of(&state) else {
        return refuse(
            StatusCode::SERVICE_UNAVAILABLE,
            "Recordings are not configured on this worker.",
            "unavailable",
        );
    };
    let Some(key) = object_key(&device, &id) else {
        return invalid("Not a recording's ID.");
    };
    // The first packet on the first Ogg page must be OpusHead.
    let first_packet = 27 + body.get(26).copied().unwrap_or_default() as usize;
    if !body.starts_with(b"OggS\x00")
        || body.get(first_packet..first_packet + 8) != Some(b"OpusHead")
    {
        return invalid("Not an Ogg Opus file.");
    }
    let bytes = body.len();
    match keys
        .bucket(&state.cfg.recordings)
        .put(&format!("{key}.ogg"), "audio/ogg", body.into())
        .await
    {
        Ok(()) => Json(json!({ "bytes": bytes })).into_response(),
        Err(err) => failed(err),
    }
}

/// `PUT /v1/recordings/{id}`: what the recording is ([`Recording`]), once its
/// audio is there. 409 means the audio is missing or incomplete: send it again.
pub(crate) async fn put_recording(
    State(state): State<AppState>,
    Extension(DeviceIdentity(device)): Extension<DeviceIdentity>,
    Path(id): Path<String>,
    body: Bytes,
) -> Response {
    let Some(keys) = Keys::of(&state) else {
        return refuse(
            StatusCode::SERVICE_UNAVAILABLE,
            "Recordings are not configured on this worker.",
            "unavailable",
        );
    };
    let Some(key) = object_key(&device, &id) else {
        return invalid("Not a recording's ID.");
    };
    // serde_json's error can quote the input, so only where it is goes back.
    let recording: Recording = match serde_json::from_slice(&body) {
        Ok(recording) => recording,
        Err(err) => {
            return invalid(format!(
                "Not a recording's description (line {}, column {}).",
                err.line(),
                err.column()
            ));
        }
    };
    if let Err(why) = recording.check() {
        return invalid(format!("Invalid recording: {why}."));
    }
    let bucket = keys.bucket(&state.cfg.recordings);
    let audio = format!("{key}.ogg");
    match bucket.size(&audio).await {
        Ok(Some(size)) if size == recording.bytes => {}
        Ok(_) => {
            return refuse(
                StatusCode::CONFLICT,
                "The recording's audio is missing or incomplete.",
                "audio_missing",
            );
        }
        Err(err) => return failed(err),
    }
    let mut described = json!({ "id": id, "device": device, "audio": audio, "codec": "opus" });
    if let (Some(all), Ok(serde_json::Value::Object(own))) =
        (described.as_object_mut(), serde_json::to_value(&recording))
    {
        all.extend(own);
    }
    if let Err(err) = bucket
        .put(
            &format!("{key}.json"),
            "application/json",
            described.to_string().into_bytes(),
        )
        .await
    {
        return failed(err);
    }
    let row = RecordingRow {
        recording_id: id,
        kind: recording.kind,
        device,
        conversation_id: recording.conversation_id,
        started_ms: recording.started_ms,
        duration_ms: recording.duration_ms,
        object: format!("s3://{}/{audio}", state.cfg.recordings.bucket),
        bytes: recording.bytes as i64,
    };
    match state.client.add_recording(&row).await {
        Ok(_) => Json(json!({ "object": row.object })).into_response(),
        Err(err) => {
            eprintln!("prism-worker: writing a recording's row failed: {err}");
            refuse(
                StatusCode::SERVICE_UNAVAILABLE,
                "The recording's row could not be written.",
                "unavailable",
            )
        }
    }
}

#[cfg(test)]
#[path = "recordings/tests.rs"]
mod tests;
