# Voice recordings

**Phone → Voice recordings** has a switch for dictations and one for Live
calls, and shows what still waits on the phone. Both default to on for a phone
provisioned with the upload token. Switching Live off closes the current file
and stops capture. Switching it back on takes effect for the next call.
Completed files already in the queue still upload.

## What's in a recording

Files are FLAC, 16-bit at 48 kHz. Recordings made before FLAC are Ogg Opus
(dictation mono, Live stereo, encoded from 16 and 24 kHz). `codec` in the
description tells them apart.

- **Dictation** is mono. The description contains the recognizer's text before
  cleanup and translation. `model` says which wrote it: Gemini
  (`gcp/gemini-transcribe-1`) leaves out filler words, `claude-voice` keeps them. Failed recognition can leave the text empty.
  Cancelled dictations, idle wake-word listening and typed messages are excluded.
- **Live** is stereo. The left channel is the owner's microphone, the right is
  Prism's voice: the WebRTC voice track or the reply handed to Android playback.
  Prism's voice arrives before the speaker plays it, by a delay that depends
  on the output. Align it with the microphone before using it as a reference.
  Interruptions can leave a small amount of queued audio in the file. No
  camera or screen data is saved.

### The microphone

**Dictation** and the recording share one recorder at 48 kHz, with Android's
`VOICE_RECOGNITION` source. Android asks phones to leave noise suppression and
automatic gain off for it. The recording has all of it, the recognizer gets it
at 16 kHz ([Narrow](../android/src/at/quickme/prism/core/Narrow.kt)). So does
the wake word, whose last seconds a dictation can start in
([MicShare](../android/src/at/quickme/prism/core/MicShare.kt)). The watch sends
its dictations at 16 kHz, and the file stays at that.

**Live** needs a second recorder for its recording
([RawMic](../android/src/at/quickme/prism/recordings/RawMic.kt)). Its own takes
`VOICE_COMMUNICATION`, from which Android has removed Prism's voice and the
room's noise before Prism gets it, and nothing brings them back. The second one
takes `UNPROCESSED` where the phone has it, else `VOICE_RECOGNITION`. Muting
Live, a phone call and the end of the call close it at once. Where the phone
doesn't give two recorders at once, or gives the second one silence, the file
has what Live heard, with the [voice filter](voice-filter.md) only the owner. Live starts a new part if it loses the second recorder
mid-call, and after each mute.

The description says what Android really gave, not what Prism asked for:

| Field | Meaning |
|---|---|
| `capture` | The source the owner's channel was tuned for: `unprocessed`, `voice_recognition`, `voice_call` (Live's own audio, with echo and noise reduced) or `other` |
| `device_rate` | The rate Android recorded it at, if known. The file has nothing above half of it, for example with a Bluetooth headset |
| `raw_from_ms` | Live only: the owner's channel is the second recorder's from here on. Before that it is what Live heard, because the second one opens later. Absent: all of it is |
| `input` | `builtin`, `bluetooth`, `wired`, `usb` or `other` |
| `sample_rate` | The file's rate |

Live's audio before `raw_from_ms` differs in level and tone, so cut it off for
training. Dictations from the first days of FLAC can have a `raw_from_ms` too.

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
unmetered network. New capture pauses when the queue reaches 5 GB. An app crash can lose an
unfinished part. Check the page for pending uploads and what keeps them.
**Upload now** skips the wait after a failure, not the one for Wi-Fi.

The phone stores each recording in the bucket itself
([S3](../android/src/at/quickme/prism/recordings/S3.kt)) and deletes it only
after the last step. Each step may be repeated, and failures retry with backoff.

1. `PUT <device>/YYYY/MM/DD/<id>.flac`, the audio (`.ogg` for Opus). The
   request's signature covers the SHA-256, so S3 refuses damaged audio.
2. `PUT <device>/YYYY/MM/DD/<id>.json`, the description with `id`, `device` and
   `audio` added, so the index can be written again from the bucket alone.
3. `PUT /v1/recordings/{id}` on the phone's own replica of Prism's database
   inserts the reference, which syncs to the hosts.

An ID is `YYYYMMDDTHHMMSSZ-<12 hex digits>` in UTC. Rocky schema 17 adds
`recordings`. Each row contains `recording_id`, `kind`, `device`,
`conversation_id`, `started_ms`, `duration_ms`, `object` and `bytes`.
Find rows with `PrismClient::recordings(from_ms, to_ms, limit)`. The start
is inclusive and the end exclusive. `object` is the audio's
`s3://<bucket>/<key>`. A partial upload can leave objects without a row.

## Deployment

Give the phone these [settings](prism-api.md):

| Setting | Value |
|---|---|
| `recordings_url` | The bucket, path-style and over HTTPS: `https://s3.example.org/voice` |
| `recordings_key_id`, `recordings_secret` | An S3 key of this phone's own |

Limit the key to writing below `<device>/` and reading below `voice-filter/`
(the [voice filter](voice-filter.md)). Then a lost phone can't read the archive
or touch another device's recordings. Writing includes overwriting and, on most
servers, deleting its own. Without these settings recordings wait on the phone.

There is no automatic expiration. The owner's continuous off-site mirror
copies new objects and deletions to Google Drive. Removing a chat or toggling
recording off leaves archived objects and Rocky references in place.
