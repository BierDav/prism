# Voice recordings

**Phone → Keep voice recordings** controls new dictations and Live calls.
It defaults to on for a phone provisioned with the upload token. Switching it
off closes the current Live file and stops capture. Switching it back on takes
effect for the next call. Completed files already in the queue still upload.

## What's in a recording

- A phone or watch dictation is a mono Ogg Opus file, encoded from the 16 kHz
  input on the phone. The JSON file contains the recognizer's text before
  cleanup and translation. Failed recognition can leave the text empty.
  Cancelled dictations, idle wake-word listening and typed messages are excluded.
- Live uses stereo Opus encoded from 24 kHz samples. The left channel contains
  microphone audio as it enters Live's backlog. Muting excludes microphone
  input. The right channel contains the WebRTC voice track or the reply
  handed to Android playback. Timing is approximate. Interruptions can leave
  a small amount of queued audio in the file. No camera or screen data is saved.
- Each Live part covers about ten minutes at most. A gap of more than ten
  seconds between audio buffers also starts a new part. Group by `call_id`,
  then sort by `part` starting at zero. `conversation_id` identifies the chat.
  The `said` entries are the chat's available transcripts. Their optional
  `at_ms` offsets mark when text arrived within that file. Transcription can
  arrive late or be absent. Review labels against the audio before training.
- A 32 kbit/s target per channel works out to roughly 14.4 MB/hour for
  dictation and 28.8 MB/hour for Live. Actual sizes vary with speech and Ogg
  overhead. For ASR evaluation decode once and resample to the model's rate.
  For example, extract the Live microphone with
  `ffmpeg -i part.ogg -af 'pan=mono|c0=c0' -ar 16000 mic.wav`.
  [ADR 0013](decisions/0013-voice-archive.md) covers the trade-offs.

## Delivery and recovery

The phone stages completed files under `noBackupFilesDir/recordings`. Renaming
the description to `.json` makes the pair eligible for a network job. New
capture pauses when the queue reaches 512 MiB. An app crash can lose an
unfinished part. Check the Phone tab for pending uploads and refusals.
HTTP 400 and 413 leave a `.json.refused` file and its audio on the device.
Other failures retry with backoff.

The phone authenticates with its device upload token. It repeats the same
two PUTs with the same ID after a lost response.

1. `PUT /v1/recordings/{id}/audio` sends the Ogg Opus file (up to 32 MiB).
2. `PUT /v1/recordings/{id}` sends the [description](../worker/src/recordings/phone-recording.json)
   (up to 4 MiB). The host checks the audio length with HEAD, stores the JSON,
   then inserts the reference and returns its S3 URI. A 409 asks for the
   audio again. There is no recording download route.

Rocky schema 17 adds `recordings`. Each row contains `recording_id`, `kind`,
`device`, `conversation_id`, `started_ms`, `duration_ms`, `object` and `bytes`.
Find rows with `PrismClient::recordings(from_ms, to_ms, limit)`. The start
is inclusive and the end exclusive. The object URI ends in
`<device>/YYYY/MM/DD/YYYYMMDDTHHMMSSZ-<12 hex digits>.ogg` in UTC.
Replace `.ogg` with `.json` for the description. The host adds `id`, `device`,
`audio` and `codec` so the index can be recovered from the bucket.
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
