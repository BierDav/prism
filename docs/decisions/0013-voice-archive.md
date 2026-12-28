# ADR 0013 — Keep voice recordings in the owner's object storage

- **Status** proposed
- **Date** 2026-12-28

## Context

The owner wants to compare recognizers on real dictation and Live conversations,
and to collect audio now for uses that come later. The first is separating their
voice from noise and from Prism's own voice (the Voice Lab project), without
recording guided sessions for it. Transcript mistakes, failed recognition and
overlapping speech are especially useful. A Rocky replica on every device would
be expensive for audio.

## Decision

The phone archives dictations and Live calls as 16-bit FLAC at 48 kHz. The
owner's side comes from a second recorder. Next to Live it takes the microphone
without Android's processing, next to dictation it takes dictation's own source.
What dictation and Live listen to doesn't change. A Live recording has the microphone on the left and Prism on the right.

The Prism host accepts uploads from the configured phone. It writes the audio
and a JSON description to private S3 storage, verifies the audio size before
writing the description and adds a small reference in Rocky. The phone only
deletes the pair after the host acknowledges that reference.

## Alternatives

- **Ogg Opus at 32 kbit/s per channel** was the first version. It is 6 to 12
  times smaller and enough for speech recognition. It changes the waveform, so
  a mixture is no longer the sum of its parts.
- **Archiving what Live hears** saves the second recorder. Its echo and noise
  are already reduced, which is what a separation model is to learn.
- **One raw recorder for everything** would replace the phone's echo
  cancellation in calls and change what the wake word was tuned on.

## Consequences

- The archive contains private speech, including nearby voices the microphone
  picks up. The owner can stop capture in the Phone tab. Storage does not
  grant access to assistant tools or start any training.
- An hour a day is estimated at 50 to 85 GB a year, and as much in the off-site
  mirror. Uploads wait for an unmetered network.
- Android decides whether two recorders of one app both get sound. Each
  description says what the file really has.
- The [file and upload format](../recordings.md) and Rocky table are durable
  contracts. A process killed mid-recording can lose the current part.
