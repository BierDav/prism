//! The owner's recordings (docs/recordings.md): the audio of what they dictate
//! and of their Live conversations, from their phone into their own S3 bucket,
//! with a row in Prism's database that says where it is.
//!
//! The phone sends a recording in two steps, each safe to repeat:
//!
//! 1. `PUT /v1/recordings/{id}/audio`: the FLAC file, or Ogg Opus from an app
//!    that recorded before FLAC.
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
/// The phone starts a new file every 5 minutes or 40 MiB; one is about 20 MB.
pub(crate) const MAX_AUDIO: usize = 64 << 20;
pub(crate) const MAX_BODY: usize = 4 << 20;
const MAX_DURATION_MS: i64 = 6 * 60 * 60 * 1000;

/// What the audio is written in.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
enum Codec {
    /// Of the first recordings, whose descriptions don't say so.
    #[default]
    Opus,
    Flac,
}

impl Codec {
    /// By how the file begins: the first packet on the first Ogg page must be
    /// `OpusHead`, the first block of a FLAC file its 34 byte STREAMINFO.
    fn of(audio: &[u8]) -> Option<Self> {
        let first_packet = 27 + audio.get(26).copied().unwrap_or_default() as usize;
        if audio.starts_with(b"OggS\x00")
            && audio.get(first_packet..first_packet + 8) == Some(b"OpusHead")
        {
            return Some(Self::Opus);
        }
        let block = audio.get(4..8)?;
        (audio.starts_with(b"fLaC") && block[0] & 127 == 0 && block[1..] == [0, 0, 34])
            .then_some(Self::Flac)
    }

    fn file(self, key: &str) -> String {
        match self {
            Self::Opus => format!("{key}.ogg"),
            Self::Flac => format!("{key}.flac"),
        }
    }

    fn mime(self) -> &'static str {
        match self {
            Self::Opus => "audio/ogg",
            Self::Flac => "audio/flac",
        }
    }
}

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
    codec: Codec,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    sample_rate: Option<u32>,
    /// The rate Android recorded the owner's channel at.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    device_rate: Option<u32>,
    /// What Android tuned it for: `unprocessed`, `voice_recognition`,
    /// `voice_call` or `other` (docs/recordings.md).
    #[serde(default, skip_serializing_if = "String::is_empty")]
    capture: String,
    /// Which microphone: `builtin`, `bluetooth`, `wired`, `usb` or `other`.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    input: String,
    /// Where the recording's own microphone begins in the owner's channel.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    raw_from_ms: Option<i64>,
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
        if self
            .sample_rate
            .is_some_and(|rate| !(8_000..=192_000).contains(&rate))
        {
            return Err("sample_rate is out of range");
        }
        if self
            .raw_from_ms
            .is_some_and(|from| !(0..=self.duration_ms).contains(&from))
        {
            return Err("raw_from_ms is out of range");
        }
        if [
            &self.capture,
            &self.input,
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

/// `PUT /v1/recordings/{id}/audio`: the FLAC or Ogg Opus file.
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
    let Some(codec) = Codec::of(&body) else {
        return invalid("Not a FLAC or Ogg Opus file.");
    };
    let bytes = body.len();
    match keys
        .bucket(&state.cfg.recordings)
        .put(&codec.file(&key), codec.mime(), body.into())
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
    let audio = recording.codec.file(&key);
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
    let mut described = json!({ "id": id, "device": device, "audio": audio });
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
