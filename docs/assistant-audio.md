# The assistant, calls and audio

What Prism's phone assistant does about the owner's calls, music and
audio devices. The code is in `android/src/at/quickme/prism/`; the parts
with no Android in them are tested on a plain JVM (`./kotlin test -m android`).

## What Prism knows (`AudioContext.kt`, `core/AudioState.kt`)

One process-wide view, kept current from Android's own signals:

- the cellular call state (the `PHONE_STATE` broadcast, any SIM) and
  `TelecomManager.isInCall`, which also counts VoIP apps' self-managed
  calls;
- the audio mode: in call, in communication (VoIP), ringtone, call
  screening, and call redirect, which is the call bridge's while a call is
  on the Mac (docs/calls.md);
- the communication device: the earpiece, the speaker, a headset, the
  watch or the car. Bluetooth devices are told apart by their Bluetooth
  class, so a car kit or a speaker isn't taken for headphones;
- whether some app plays or records a voice-communication stream, which
  tells a live VoIP call from a mode an app forgot to reset;
- VoIP apps' call notifications (below), which name the app ("a WhatsApp
  call") and say when one rings.

From these, `AudioState.of` decides: no call, ringing, on a call (and where
the owner hears it), or on a call elsewhere (the Mac). The rules and their
order are in `core/AudioState.kt`, checked in `android/test/AudioTest.kt`.

## During a call (`core/CallGuard.kt`)

- The overlay doesn't start listening by itself while the owner is on a call
  or one rings. It shows "On a call: voice is off" in its place. Tapping the
  mic still works.
- The system prompt says the owner is on a call, and where, and asks for
  short answers.
- `call_phone`, and `media_control`'s play, next, previous and toggle,
  refuse during a call until the owner confirms. The model is told to show
  a `show_ui` confirmation whose button sends the event
  `confirm_during_call` with the tool and its target. Only the owner's tap
  on that button confirms: the session records the tap when the owner
  touches the surface, and the tool checks that record, not the
  conversation, so nothing the model writes can fake one. A tap confirms
  one action, for that tool and that target (and app). Card buttons and
  switches the owner taps themselves aren't asked again.
- `set_volume` with no stream named changes the call's volume during a
  call, and the ringer's while one rings; otherwise media's.

## Audio focus (`AssistFocus.kt`)

While the overlay listens, and through the turn that the voice started,
Prism holds audio focus as Gemini does: transient and exclusive, for
`USAGE_ASSISTANT` speech. Music pauses and resumes itself once Prism lets
go. Prism never sends a play key to bring it back. Focus is released, with
the same request object, when the turn ends, when listening ends with
nothing to send or is cancelled, and when the overlay closes, stops or is
destroyed. After two minutes it is released regardless. Typed turns take
no focus. When another app takes focus (a call coming in), listening stops.
Playback the model asks for (play, next, previous, toggle) waits until Prism
has let go, so the player's own focus request doesn't cut the turn short.

## Turns with no screen (`PushService.kt`)

Android 17 holds back what a background app may do with audio (volume
changes among it). While a watch turn (`watch/PhoneHub.kt`) or a waiting
subscription's turn (`assistant/Waiter.kt`) runs, Prism keeps its
foreground service up ("Prism is answering"). `set_volume` reads the level
back and reports what Android actually did, including when Android kept the
level as it was.

## The notification listener (`PrismNotificationListener.kt`, `MediaSessions.kt`)

Prism's shell allows Prism's notification listener
(`cmd notification allow_listener`), as it allows Do Not Disturb access.
The listener is used for two things only:

- **Media sessions.** With the listener allowed, Prism can read other apps'
  media sessions (`MediaSessionManager.getActiveSessions`).
  `media_control` can then act on a named app ("pause Spotify"), and its
  `status` action says what plays where. `set_volume`'s `cast` stream sets
  the volume of what an app casts to another device, and the level is read
  back afterwards. Choosing the session is `core/MediaPick.kt`'s job.
- **VoIP calls.** A call notification (CallStyle, or category `call`)
  tells Prism that a WhatsApp or Signal call rings or is going on, and from
  which app.

Every other notification is ignored. Nothing is stored: a call notification
is reduced to its app's name and whether it rings, and that is forgotten when
the notification goes or the listener disconnects. Without the listener,
`media_control` falls back to media keys, and VoIP calls are still detected
from the audio mode and Telecom, just without the app's name.

## Earcons (`Earcons.kt`)

Gemini's headphone sounds play only when Prism's sound goes to something on
the owner's ears. A Bluetooth speaker or a car also plays A2DP, but it is
heard like the phone, so it gets the phone's sounds.
