# ADR 0013 — Keep voice recordings in the owner's object storage

- **Status** proposed
- **Date** 2026-12-28

## Context

The owner wants to compare recognizers on real dictation and Live conversations.
Transcript mistakes, failed recognition and overlapping speech are especially useful.
A Rocky replica on every device would be expensive for audio.

## Decision

The phone archives the speech it already passes to dictation and Live, plus
Live's voice output. It encodes Ogg Opus at a target of 32 kbit/s per channel.
A Live recording has the microphone on the left and Prism on the right so
a recognizer can be tested on just the microphone.

The Prism host accepts uploads from the configured phone. It writes the audio
and a JSON description to private S3 storage, verifies the audio size before
writing the description and adds a small reference in Rocky. The phone only
deletes the pair after the host acknowledges that reference.

## Consequences

- The archive contains private speech, including nearby voices the microphone
  picks up. The owner can stop capture in the Phone tab. Storage does not
  grant access to assistant tools or start any training.
- Compression changes the signal. Measure the effect for the target model
  before using these files as a training corpus. Save separate, consented
  lossless samples when waveform fidelity matters.
- The [file and upload format](../recordings.md) and Rocky table are durable
  contracts. A process killed mid-recording can lose the current part.
