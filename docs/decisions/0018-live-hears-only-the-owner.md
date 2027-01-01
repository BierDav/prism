# ADR 0018: Live hears only the owner, through a network trained on their voice

- **Status:** proposed
- **Date:** 2026-12-31
- **Extends:** [ADR 0013](0013-voice-archive.md) (the archive is what the network learns from)

## Context

Live answers whoever the microphone hears: people at the same table, a television, sometimes the rest of its own voice. Android's noise suppression keeps voices, whoever's they are. The owner asked for the separation tried in the Voice Lab project, with the recordings Prism archives as more to learn from.

The published separator that Voice Lab uses (VoxLock's long-call student, Apache 2.0) takes three samples of a voice and leaves out the others. On the owner's voice it did clearly worse than on other people's (below). Voice Lab made up for that with a second network that checks who speaks, which delayed the first words by up to 1.4 s: too long for a conversation.

## Decision

- **Fine-tune the network on the owner** instead of guarding it. It alone decides, 160 ms at a time.
- **Filter after the echo canceller, in front of both models.** Every recorder of Live goes through the same filter (`core/VoiceFilter.kt`), so the switch from one to the next isn't heard. Mute, interruption and the chat work on what they did before.
- **On the phone's CPU, in LiteRT,** which the wake word already brings. Nothing is sent anywhere for it.
- **The network is private.** It holds what the owner's voice is like, and Prism's source and builds are public. Voice Lab uploads it to the private recordings bucket. The phone verifies the configured SHA-256 before switching to a new file. Prism without it works as before.
- **When in doubt, the microphone.** If the network fails or is too slow, Live hears the microphone unfiltered.

## Results

Recordings and voices that training never saw. Medians; the first three rows are
scenes mixed from them, the last is real calls.

| | Published | Trained on the owner |
|---|---|---|
| Owner and others at once, others 5 dB quieter: SI-SDR (3.4 dB as it comes in) | 5.2 dB | 8.9 dB |
| Of the owner's speech, lost in those scenes | 23 % | 2 % |
| Only others, a room full of them | −10 dB | −41 dB |
| Seconds of the owner cut by over 10 dB in four calls (114) | 3 % | 2 % |

The last round of training was made because the one before it cut 7 % of those
calls, so that row is a little too kind. All of it is the phone's own
microphone, unprocessed. What Live really hears has been through Android's
echo and noise reduction, or comes from a headset, and is not measured yet.

## Alternatives

- **The published network as it is:** it cut the owner off too often to stand in front of every conversation.
- **Voice Lab's guard:** the delay above.
- **Google Tensor's processor:** a build for it can't be shared, and the CPU is fast enough.

## Consequences

- Live hears the owner about 230 ms later. The answer comes later by as much.
- Someone else can't talk to Live while the switch is on. It is under **Phone → Voice recordings**.
- A new microphone or a cold can make it worse. The archive keeps the unfiltered microphone, so the network can be trained again from it.
