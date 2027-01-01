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
microphone is recorded once at that rate for dictation and the wake word, which
take 16 kHz of it. Only Live has a second recorder for the archive, without
Android's processing, and what Live listens to doesn't change. A Live recording
has the microphone on the left and Prism on the right.

The phone writes the audio and then a JSON description to private S3 storage
itself, with a key of its own that can't read them back, and adds a small
reference to its replica of Rocky. Only then it deletes the pair.

## Alternatives

- **Ogg Opus at 32 kbit/s per channel** was the first version. It is 6 to 12
  times smaller and enough for speech recognition. It changes the waveform, so
  a mixture is no longer the sum of its parts.
- **Archiving what Live hears** saves the second recorder. Its echo and noise
  are already reduced, which is what a separation model is to learn.
- **One raw recorder for Live too** would replace the phone's echo cancellation
  with software of ours, and Live could take its own voice for an interruption.
- **A second recorder next to dictation** was the first FLAC version. Its audio
  had to be laid over dictation's afterwards, and it began later than the words.

- **Uploading through a Prism host** was the first version. It kept the S3 key
  off the phone, but every file crossed the network twice and waited for a host.
  A key limited to the phone's own folder protects the archive as well.

## Consequences

- The archive contains private speech, including nearby voices the microphone
  picks up. The owner can stop capture on the Phone tab's page for it. Storage does not
  grant access to assistant tools or start any training.
- An hour a day is estimated at 50 to 85 GB a year, and as much in the off-site
  mirror. Uploads wait for an unmetered network.
- Android decides whether two recorders of one app both get sound. Each
  description says what the file really has.
- The [file and upload format](../recordings.md) and Rocky table are durable
  contracts. A process killed mid-recording can lose the current part.
