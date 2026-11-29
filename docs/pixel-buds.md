# Pixel Buds: touch and hold opens Prism

With Prism as the phone's digital assistant, touch and hold on Pixel Buds
(Touch controls › Digital assistant) opens Prism's overlay, as a long press
on the power button does, instead of Gemini. No root, no firmware and no
setting on the buds is needed (`android/src/at/quickme/prism/BudsAssistant.kt`,
the protocol in `core/Gsound.kt`).

As in Gemini on headphones, the buds' own chime opens the mic (Prism plays
no sound over it), and if nothing is said the overlay goes again by itself,
after Gemini's declining sound (`Earcons.kt`).

## How the hold reaches the phone

The buds don't send a standard Bluetooth voice command (HFP `AT+BVRA`) and
don't pick an assistant themselves. They send the hold over Google's
assistant protocol for headphones ("GSound", "Bisto" in the Google app) to
whichever app is connected to their two RFCOMM services:

| UUID | What |
|---|---|
| `f8d1fbe4-7966-4334-8024-ff96c9330e15` | Control: the session and the gestures |
| `81c2e72a-0591-443e-a1ff-05f988593351` | Voice: the buds' microphone, streamed from the touch on |

The Google app connects to both whenever the buds connect. When it is not the
digital assistant, it disconnects again within half a second, and on a hold
the buds, finding nobody, play a declining chime. Prism's assistant service,
which Android binds only while Prism is the digital assistant, takes the
channels then: on every headset that offers both and connects, or is
connected when Prism becomes the assistant.

## The protocol, as far as Prism needs it

Every message is a group byte, a command byte, a 16-bit big-endian length and
a protobuf. Nothing is encrypted or signed. Prism replays the Google app's
opening (`Gsound.opening`): queries for what the buds are, the phone's
uptime and time zone (`0301`), the voice stream's format (`0107`), and the
pick of `500o` of the four values the buds list (`020b`); without that pick
the buds don't send the hold.

A hold on the control channel:

| Buds → phone | Phone → buds |
|---|---|
| `0109` gesture `03`: touched (the voice stream starts) | |
| `0109` gesture `01`: held | `0811`: taken, the buds play their green chime |
| `0109` gesture `21` | |
| | `0806 08001001`: end the voice stream |

The Google app ends the stream when Gemini stops listening; Prism, which
listens with its own microphone path (`Voice.kt`), ends it three seconds
after the hold. Without the end, the next hold only ends the stream.

## How it was found

On a Pixel 11 Pro (Android 17) with Pixel Buds Pro 2 (firmware
`release_6.144`), 2026-11-29: logcat with Prism as the assistant (no
`AT+BVRA`, no app started, the buds' declining chime), the Bluetooth HCI
snoop log (Developer options) of the Google app's session with Gemini as the
assistant, and a probe run as the shell user that replayed the opening while
Prism stayed the assistant: every hold arrived, with the green chime.

Still open: the buds' voice stream (16 kHz, an unknown codec) could give
Prism the buds' microphone; other GSound headphones (Bose, Sony) may expect
another opening.
