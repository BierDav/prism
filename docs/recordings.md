# Voice recordings

**Phone → Keep voice recordings** controls new dictations and Live calls.
It defaults to on for a phone provisioned with the upload token. Switching it
off closes the current Live file and stops capture. Switching it back on takes
effect for the next call. Completed files already in the queue still upload.

## What's in a recording

Files are FLAC, 16-bit at 48 kHz. Recordings made before FLAC are Ogg Opus
(dictation mono, Live stereo, encoded from 16 and 24 kHz). `codec` in the
description tells them apart.

- **Dictation** is mono. The description contains the recognizer's text before
  cleanup and translation. Failed recognition can leave the text empty.
  Cancelled dictations, idle wake-word listening and typed messages are excluded.
- **Live** is stereo. The left channel is the owner's microphone, the right is
  Prism's voice: the WebRTC voice track or the reply handed to Android playback.
  Prism's voice arrives before the speaker plays it, by a delay that depends
  on the output. Align it with the microphone before using it as a reference.
  Interruptions can leave a small amount of queued audio in the file. No
  camera or screen data is saved.

### The microphone

A second recorder at 48 kHz runs next to the one dictation or Live listens to
and is used for nothing else ([RawMic](../android/src/at/quickme/prism/recordings/RawMic.kt)).

- **Next to Live** it takes Android's `UNPROCESSED` source where the phone has
  one. So the file has the echo of Prism's voice and the room's noise, which
  Live itself doesn't get. Muting Live, a phone call and the end of the call
  close it at once.
- **Next to dictation** it takes `VOICE_RECOGNITION`, dictation's own source.
  Both share one stream on a Pixel, so `UNPROCESSED` could change what
  dictation hears. Android asks phones to leave noise suppression and automatic
  gain off for this source.

The description says what Android really gave, not what Prism asked for:

| Field | Meaning |
|---|---|
| `capture` | The source the owner's channel was tuned for: `unprocessed`, `voice_recognition`, `voice_call` (Live's own audio, with echo and noise reduced) or `other` |
| `device_rate` | The rate Android recorded it at, if known. The file has nothing above half of it, for example with a Bluetooth headset |
| `raw_from_ms` | The owner's channel is the second recorder's from here on. Before that it is what dictation or Live heard, brought to 48 kHz, because the second one opens later. Absent: all of it is |
| `input` | `builtin`, `bluetooth`, `wired`, `usb` or `other` |
| `sample_rate` | The file's rate |

Where the phone doesn't give two recorders at once, or gives the second one
silence, the file has what dictation or Live heard. A dictation then stays at
16 kHz, as does one from the watch. Live starts a new part if it loses the second
recorder mid-call, and after each mute. The two differ in level and tone, so cut the beginning
before `raw_from_ms` off for training.

### Live's parts

A part covers about five minutes at most. A gap of more than ten seconds
between audio buffers and an unmute also start a new part. Group by `call_id`, then sort by
`part` starting at zero. `conversation_id` identifies the chat. The `said`
entries are the chat's available transcripts. Their optional `at_ms` offsets
mark when text arrived within that file. Transcription can arrive late or be
absent. Review labels against the audio before training.

### Use for training

Raw Live audio is a real mixture without a clean copy of the owner in it. It
serves as a test set or for training on mixtures. For supervised separation,
mix quiet dictations with noise and with Prism's channel, so that each target
is known. An hour of dictation is estimated at 140 to 175 MB, an hour of Live at
180 to 230 MB. Extract the microphone for a 16 kHz model with
`ffmpeg -i part.flac -af 'pan=mono|c0=c0' -ar 16000 mic.wav`.
[ADR 0013](decisions/0013-voice-archive.md) covers the trade-offs.

## Delivery and recovery

The phone stages completed files under `noBackupFilesDir/recordings`. Renaming
the description to `.json` makes the pair eligible for a job that waits for an
unmetered network. New capture pauses when the queue reaches 2 GiB. An app crash can lose an
unfinished part. Check the Phone tab for pending uploads and refusals.
HTTP 413, or 400 for three days, leaves a `.json.refused` file and its audio
on the device. The app can be newer than the host for a while, so a 400 is
retried at first.
Other failures retry with backoff.

The phone authenticates with its device upload token. It repeats the same
two PUTs with the same ID after a lost response.

1. `PUT /v1/recordings/{id}/audio` sends the FLAC or Ogg Opus file (up to 64 MiB).
2. `PUT /v1/recordings/{id}` sends the [description](../worker/src/recordings/phone-recording.json)
   (up to 4 MiB). The host checks the audio length with HEAD, stores the JSON,
   then inserts the reference and returns its S3 URI. A 409 asks for the
   audio again. There is no recording download route.

Rocky schema 17 adds `recordings`. Each row contains `recording_id`, `kind`,
`device`, `conversation_id`, `started_ms`, `duration_ms`, `object` and `bytes`.
Find rows with `PrismClient::recordings(from_ms, to_ms, limit)`. The start
is inclusive and the end exclusive. The object URI ends in
`<device>/YYYY/MM/DD/YYYYMMDDTHHMMSSZ-<12 hex digits>.flac` in UTC (`.ogg` for
Opus). The description has the same name with `.json`. The host adds `id`,
`device` and `audio` so the index can be recovered from the bucket.
A partial upload can leave objects without a row.

## Deployment

Follow the [schema rollout](worker.md#schema-changes). Configure the serving
host with a private path-style S3 endpoint, a bucket and the names of devices
allowed to upload. For example, the corresponding worker configuration is

```json
{
  "recordings": {
    "s3_url": "https://s3.example.org",
    "bucket": "prism-recordings",
    "devices": ["phone"]
  }
}
```

Set `PRISM_RECORDINGS_S3_KEY_ID_FILE` and `PRISM_RECORDINGS_S3_SECRET_FILE`
on that host. Give the identity read and write access to this bucket only.
The phone never receives S3 credentials. Forward both PUT routes over HTTPS.
The server rejects uploads if the device or storage is unconfigured.

There is no automatic expiration. The owner's continuous off-site mirror
copies new objects and deletions to Google Drive. Removing a chat or toggling
recording off leaves archived objects and Rocky references in place.
