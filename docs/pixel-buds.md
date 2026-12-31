# Pixel Buds: touch and hold opens Prism

With Prism as the phone's digital assistant, touch and hold on Pixel Buds
(Touch controls › Digital assistant) opens Prism's overlay, as a long press
on the power button does, instead of Gemini, and listens at once (the power
button only opens it). No root, no firmware and no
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

## Tap to mute in Live

The Pixel Buds app's "Tap to mute and unmute" (Pixel Buds Pro 2: during a
call, a single tap on either bud mutes or unmutes) works in Live too, because
Live is a call Android knows (`assistant/LiveTelecom.kt`): a self-managed,
transactional call in Telecom (Android 14 and later), added with androidx
core-telecom and its local call silence extension, for as long as Live
listens or speaks ("While muted" below).
Live's audio, notification and foreground service stay its own
(`LiveConversation.kt`, `LiveCall.kt`); the call carries its state.

How the tap gets there, as found on the Pixel 11 Pro with Pixel Buds Pro 2
over LE Audio (2026-12-21 and 22, logcat, the HCI snoop log and the apps'
code):

- Pixel's `com.google.android.apps.pixel.dcservice` has an InCallService
  (`DcInCallService`) that includes self-managed calls. While a call is on,
  the Pixel Buds app (`maestro.companion`) asks it to observe the call's mute
  (`ObserveCallMuteState`): muted, and whether the mute is controllable.
- The Pixel Buds app sends both to the buds on its RFCOMM channel
  (`25e97ff7-…`; a protobuf: 1 controllable, 2 muted, 3 why). Only with
  controllable set does a tap come back as a mute message, which the app
  turns into `SetCallMuteState`; without it the buds send nothing, whatever
  they play.
- dcservice's controllable: a managed (SIM) call's always is; a
  self-managed call's only with the local call silence extension (then the
  app's `canUserUpdateSilence`). A self-managed call without it, as Live's
  first was with the platform's `TelecomManager.addCall`, is never
  controllable: the tap did nothing.
- With the extension, dcservice mutes the call through it: Live gets the
  call silence and mutes (and, quiet for 10 s, closes its session:
  docs/assistant-audio.md). That request only asks: the call's silence
  changes when Live reports it back (`updateIsLocallySilenced`). Without
  the report dcservice and the buds kept Live unmuted, so every tap asked
  to mute again and none unmuted. Live's own mute (its button, the notification)
  updates the call silence, so the buds follow it. Telecom's own mute, set
  by a surface without the extension, still reaches Live.
- Without a call (Live before this, MODE_IN_COMMUNICATION alone), the tap is
  LE Audio's media play/pause: it resumed the last player (Quay), whose audio
  focus ended Live.

**While muted** and quiet, Live is no call, or Gboard couldn't take dictation
(docs/assistant-audio.md, "Voice typing while muted"). The tap is then a media
play/pause again. Android gives that key to the app that last made a sound and
has a media session: Prism, whose mute sound was the last, with a session that
exists only for this (`assistant/LiveTap.kt`). Its play unmutes Live, which is a
call again. On an emulator with Android 17 the key arrives there
(`adb shell cmd media_session dispatch play-pause`); with the buds themselves it
is yet to be tried. If another app has made a sound since the mute, the key is
that app's.

The setting says it is limited to the Phone and Google Meet apps; dcservice
has no allowlist for calls, only for apps that bind its SDK. While Live's
call is up, Telecom holds the call's audio focus (Live's own focus hold
gives way to it), and `AudioContext` counts only managed calls as another
call. TelephonyManager's call state goes off hook for Live's call too (it
counts every ConnectionService's calls): while Live's call is up, off hook is
a phone call only with a managed call in Telecom, or Live would end itself as
"On a call" as it starts (`AudioContext`; `Calls.kt` likewise doesn't bridge
it to the Mac). Another call, or a hang up from a car or watch, ends Live. Telecom
doesn't dial while Live's call is up, and lets no player have the audio, so for
a call you ask Prism for, or media, Live's call ends first, and a new one starts
after it (docs/assistant-audio.md, "Phone calls from Live" and "Media from
Live"). A tap on the buds while that media plays is then the usual pause, which
brings Live back.
Live that ends while its call is still coming up ends the call once it is
there: core-telecom doesn't when its coroutine is cancelled, and the call left
dialing kept the phone from placing any other.
