# The assistant, calls and audio

What Prism's phone assistant does about the owner's calls, music and
audio devices. The code is in `android/src/at/quickme/prism/`; the parts
with no Android in them are tested on a plain JVM (`./gradlew :android:testAndroidHostTest`).

## Live

Tap the waveform beside the composer to start Live in a Prism chat.
On a phone set up for it, Live hears only the owner: [the voice filter](voice-filter.md).
You can interrupt a spoken reply by speaking. On a headset, the microphone
goes straight to the gateway. On the speaker, Live feeds the microphone and
its own playback to WebRTC AEC3 (Sonora, `android/live/echo`), like Gemini's
two-input echo canceller. Only sustained speech in the cleaned signal
reaches the gateway, starting from its onset, while the reply plays and for
250 ms after it stops. Otherwise Live sends silence. Speech pauses the reply
at once. When the gateway also detects speech, the reply stops. When it
doesn't, the reply resumes once the speech has been quiet for 1.5 s.

The canceller works only while its reference matches the speaker
(`LivePlayback.kt`, `LiveEcho.kt`). Live plays every reply through one
AudioTrack for the whole call. Between and within replies, the track plays
silence rather than running dry. The reference takes every sample written to
the track, starting at the sample the speaker plays first. Each new track
starts with a different output delay, 165 to 185 ms on a Pixel speaker, and
a rebuilt track gets a fresh canceller. Without these steps, Pixel speaker
recordings passed the reply's own voice through almost unreduced: when a
streamed reply ran dry, and at the start of each new reply. `android/live/audio-demo/build.sh` builds the
lab app that made those recordings. It records the raw microphone, the
reference and the cleaned signal, and runs Live's detector during playback.
Once its session is up, Live also suppresses microphone audio during local
announcements and chimes, except the mute's and the unmute's while it listens.
Live's spoken replies are in English. You can type into the same session,
attach photos, files or the screen with the + (images go to the model as
images, text files as their text), or mute the microphone, whose button
stays where the mic was. Prism streams voice through the configured
assistant gateway and saves the transcribed conversation in chat history.

The chat shows a reply word by word as Live says it, the same in the overlay
and full screen (`assistant/core/AnswerPace.kt`, `LiveLines.kt`,
`AnswerReveals.kt`). How it knows where the voice is depends on the model:

- **GPT-Live** sends its words one by one, a little before the voice says
  them. The first word shows when the voice begins to sound, the others
  0.65 s after they arrived (later when the voice began late, on a slow
  network). They have times on the session's clock too, but the voice shifts
  against those with every pause. While the voice is late or stops, the words
  wait for it, at most 1.5 s.
- **gpt-realtime** sends the text without times, seconds before the audio
  that says it. The words go by how much of the reply's audio the speaker has
  played, and punctuation counts for the pause it takes. If no audio comes
  within 1.5 s, the text goes on without it.

A reply you speak over ends in the chat at the last word you heard, and the
model knows it that way too. A tool shows in the chat as soon as the model
names it, in the same line that then says what it does and that it is done,
and "Thinking…" shows while Live is at a task and no tool runs.
gpt-realtime's tools still *run* only once what it said before them was
heard. Typed chats show text and tools as the model writes them, without
waiting for any voice. The list follows the end smoothly, unless you
scrolled up: then it stays where you are until you scroll back down or send
something. With Android's animations off, nothing fades or glides.

While Live runs, the composer shows Gemini Live's "Borealis"
(`assistant/LiveBorealis.kt`, from the Google app 17.84): the composer plate
fills with a band of colour from the bottom whose top edge follows the audio
level (the microphone, or the answer while it plays), under a lit rim, with a
soft glow round the plate. Its colours are Gemini's blues turned to the
Material You primary (tone kept), except the thinking rainbow. It starts calm, turns paler and livelier once you
speak, runs a wave with a rainbow rim while the model thinks, and follows the
voice while it answers. Muted, the band sinks and the glow dims, and the mic
shows in a filled circle. The older "gel" (`assistant/LiveGel.kt`) is kept
for reference and deprecated. The plate and its glow fade in and out
over 250 ms, as Gemini's do, over Borealis's own slower fade, starting as
the finger lands on Live's button. The whole field crossfades with them, and
nothing in it moves: the plain field's hint fades out where it is while Live's
fades in, centred in Live's field, the camera button fades in where the hint
began, the mic turns into the mute toggle and the waveform into × in their
places. Borealis draws a first, invisible frame a second after the field
appears (WebRTC loads then too, off the main thread), so its shaders are
compiled before the press and the fade runs whole. Nothing Live does as it
starts or ends runs on the main thread (the audio mode and route, Android's
audio state, the sounds, WebRTC's set-up and teardown): while Live's call
changes the audio mode, Android's audio service holds its locks for up to a
second, and every call into it waits for them. In Live, ×
(end Live) takes the slot of the waveform and the send button; once
something is typed, send takes it. Its buttons, × included, move between the
overlay and the full-screen chat as one element each.

Live plays Gemini Live's phone sounds from the Google app (`Earcons.kt`):
its start and end sounds, its mute and unmute sounds, an error sound when Live
ends on an error, and its processing sounds when an answer takes more than
3 s (a T3 thread's tool call, say). The start and end sounds go with what you
see, not with the session: the start as Live's button is tapped, the end as
× is. Gemini's sounds for glasses and cars and
for its proactive sessions have no counterpart in Prism.

The microphone records from the tap, as from an unmute (`assistant/LiveBacklog.kt`,
below), so what you say before the session is up isn't lost. The session opens fast because the offer goes out with the phone's host candidates at once
(ChatGPT's media server is ICE-lite on public addresses: no STUN, no waiting
for a gathering that took its full 3 s through the phone's VPN), the gateway's
connection opens as the finger lands, and WebRTC's factory is made ahead,
once per process. `sh android/live/rtc-demo/build.sh` builds a test app that
opens two sessions on the phone with Live's own code, each with a question
spoken before it was up, and checks that GPT-Live heard it.

You can also ask for Live: "Start live mode", "Go live", "Live-Modus an".
Level 1 recognizes it (`live_on`, `live_off`), and what it leaves to the
assistant, the assistant does with its `live_mode` tool. Both ask
`LiveCall.ask`, and the overlay then starts Live as its button does, once the
answer is in the chat. If the overlay isn't open (you asked on the watch or in
the app), it opens on that chat; a locked phone asks to be unlocked first. So
that the microphone never goes on unexpectedly, a request is dropped two minutes
after you made it, and when you close the overlay, go to another chat or stop
the turn, on the watch too. That holds as well for a turn that asks for Live only
after you left.

"Stop Live" ends it, said in Live too: Live finishes its sentence first. GPT-Live
hands that on as a task, which waits for the one before it (the field's × doesn't);
gpt-realtime calls `live_mode` itself. A new session
often takes up the chat's last request, so a call in which you haven't said
anything yet can't be ended that way, and a "Start live mode" that Level 1
answered with "Starting Live." isn't in what the session gets of the chat
(`core/LiveMode.kt`). One that the assistant answered, or that was dropped, is;
if the session takes it up, `live_mode` tells it that Live is on already.

Holding the power button over the open overlay mutes or unmutes Live too
(`PowerHold` in `core/LiveMode.kt`). With the overlay hidden the hold only
shows it. It does nothing without Live, or while Live is paused for a call or
media.

You can mute and unmute the microphone in words too: "Mute the microphone",
"Mute Live". Level 1 leaves that to the assistant, which calls
`set_microphone_mute` (`LiveCall.askMute`), as do Live's tasks and
gpt-realtime (`LiveConversation.muteAsked`). GPT-Live hands on
a spoken "mute" but only goes quiet at a typed one, so Live does that itself
(`LiveMode.asksMute`). It does what the button does, so
Live goes on speaking ("Muting" below). "Start Live and mute it" starts Live
muted, in one call (`live_mode` with `muted`), so that a turn that fails halfway
opens no microphone: no session and no microphone until you unmute. A muted Live can't hear
"Unmute": type it, or use the button, the notification or the buds. As with
starting Live, a request to unmute made to the assistant, not to Live itself, is
dropped two minutes after you made it and when you close the overlay. A mute or unmute that you asked for before you last
changed the microphone does nothing, because a new session may take it up again
from the chat.

Live runs as a call (`assistant/LiveCall.kt`). Closing the overlay keeps it
listening behind a call-style notification with a timer, its state, Hang up
and Mute; while media pauses it, it is no call, and has an ordinary one with
Hang up and Resume. On Android 16 and later it is a Live Update: a status bar chip shows
how long Live has run. Tapping the notification opens Live's chat full screen;
opening the assistant again returns to its chat. It ends with the
field's ×, Hang up, your word, or a call that comes in; a call you ask Prism for only
pauses it ("Phone calls from Live" below), and so does media that the assistant
or you start ("Media from Live"). A T3 thread started from the chat
doesn't end it: the chat stays the assistant's
([ADR 0007](decisions/0007-chat-stays-the-assistants.md)). On Android 14 and later it
is also a call in Telecom (`assistant/LiveTelecom.kt`), so headsets treat it
as one: the Pixel Buds' tap mutes and unmutes it (docs/pixel-buds.md, "Tap
to mute in Live"), and a car's or watch's hang up ends it. While it is muted
and quiet it is no call ("Voice typing while muted" below).
With no headset connected, Telecom starts an audio call on the earpiece and a
video call on the speaker, and on Android 17 its choice outranks
`AudioManager.setCommunicationDevice`. Live's call is therefore a video call to
Telecom, though it has no video, so it plays through the speaker from its first
moment. If it lands on the earpiece all the same, Live asks Telecom for the
speaker, as long as the phone has only its own earpiece and speaker for calls.

Muting stops the microphone, not Prism. The phone's microphone is free again,
and Android's indicator goes, about a second after a mute on gpt-realtime. On
GPT-Live it takes half a second more, or about 6 s if you had just said something:
WebRTC sends the silence that ends your turn only
while its recorder runs, though nothing the microphone hears is sent any more.
An unmute turns it on again; what you say until it runs waits in memory, as it
does before a session is up. Muted, Live keeps its session only
while something still needs it (a reply playing, a line being written down, a
tool that gpt-realtime called). Once it has been quiet for 10 s it closes the
session and every stream with it: GPT-Live's WebRTC connection or
gpt-realtime's socket, the microphone, the camera. A session that drops while
muted isn't replaced, unless something you said before the mute has yet to be
heard or answered. A long mute costs no voice minutes or tokens. Live's
notification stays.

**Voice typing while muted.** Gboard doesn't start dictation without the audio
focus, and Telecom keeps that locked for as long as a call is up, also one on
hold: the microphone key did nothing. So once a muted Live has let go of the
microphone and said what it had to, it is no call to Android any more
(`LiveConversation.idle`, `LiveCall.settle`), and an unmute makes it one again.
Meanwhile Live holds the focus itself, so the music it paused stays paused, and
lends it (`AssistFocus`): whoever asks for it for a moment gets it, and Android
gives it back afterwards. Prism says nothing while it is lent; what tasks come
to waits until it is back. An app that takes it for good, a player you start,
doesn't end a muted Live, which makes way for it as ever ("Media from Live").
The focus is asked for before the call ends, and Android grants it as the call
lets go, so no player starts in between.

Without a session, Prism speaks itself, with the microphone off
(`assistant/LiveMuted.kt`). It uses the voice that reads the assistant's answers
aloud, Gemini's TTS on the gateway (`core/Speech.kt`, `assistant/LiveVoice.kt`).
What the gateway can't say within 15 s, Android's own voice says:

- **What tasks come to.** A task GPT-Live handed on goes on without the session.
  Its result shows in the chat and is said a sentence or two at a time.
- **Answers to what you type.** The assistant model answers, as it does
  GPT-Live's tasks. Opening a session for it would open the microphone, too,
  although nothing of it would be sent.
- **Updates of watched threads,** by the same rules as ever
  ([Live watches](live-watches.md#attention)). Focus and Do Not Disturb keep
  these silent. They don't silence answers to what you asked for, as they don't
  with a session either.

Unmuting stops that voice at once, so the microphone hears only you, and opens
a new session with the chat as context. Live then says what was left, from the
piece that was cut off on. A result that comes while the session opens is
Live's to say, too, and Live is told of a task still under way, so that it
doesn't answer the same thing itself. If neither voice works, the result is
in the chat, and Live says it after the unmute.

The session takes seconds to open, longer on a bad network. Live listens from
the unmute on all the same (`assistant/LiveBacklog.kt`): the notification says
"Listening, connecting…", and what you say is kept in memory, up to the last
minute, never on disk. Once the session is up it hears that first, with long
pauses cut short, and then the microphone. gpt-realtime takes it in one burst.
GPT-Live listens in real time and loses most of a burst, so WebRTC sends it at
1.5 times its speed, pitch kept, in the microphone's place until it has caught
up. Muting again before the session is up doesn't take back what you said: Live
still hears and answers it, unless no session comes within a minute, which it
says in the chat. On the speaker, Prism's own sounds (Live's start, the mute and
the unmute) are in the recording too. Both models understand words over them,
and GPT-Live doesn't answer one alone. gpt-realtime often does: it took the
start sound for "Oh", and more than half of the mutes for "you" or "Thank you."
So unless you were speaking as it began, the sound waits until something is said
after it, and is dropped if nothing is said for a second once the session is up
and the sound is over. After every mute, Live listens for one more second,
because the mute often comes a little before the last word ends, chime included.
Then it sends 5 s of silence, which tells the model that you are done: a muted
WebRTC sends nothing, and GPT-Live then sometimes kept waiting for more.

Live keeps its call and chat open with the screen locked or when the gateway
connection drops. The call
notification shows reconnecting while Prism opens a fresh session and restores
recent messages from the chat. Near session expiry Prism renews the connection
between turns when it can. Interrupted tool calls are never automatically
retried.

What you say while the network is gone isn't lost, and Live hears it only once.
WebRTC gives up on a dead network only after about 17 s, and until then what you
say goes nowhere. So Live keeps what it sends in the same memory until it no
longer needs it (`LiveBacklog.kt`):

- **What has arrived:** on GPT-Live, WebRTC checks the connection four times a
  second. Each answer proves that what was sent before the check got there. Only
  the way that the audio really takes counts: when Wi-Fi goes, mobile data
  answers at once, while the audio still goes to Wi-Fi. Once WebRTC takes the
  other way, the network is back. No answer and no packet
  for a second means that the network is gone (GPT-Live sends 50 packets a
  second, even while it is silent).
- **What Live is done with:** the turns that it has written down. gpt-realtime
  says where in the audio each turn ended. GPT-Live doesn't in a usable way (its
  times run on through gaps), but says that a turn is done 1.4 s after its last
  word at the earliest, so all but the last second is done then.

If the network is back before WebRTC gives up, or WebRTC goes on over mobile data,
the same session hears only what never arrived, with at most a word twice. A new
session hears the whole sentence that was under way, and what you say until it is
up. It knows what came before from the chat.

An answer that falls into the gap comes again. GPT-Live's events for it arrive
late, without its voice having been heard: Live is asked to say it again, and only
that is in the chat. A new session answers the chat's last line by itself, and
gpt-realtime is asked to, unless that turn ran a tool.

A result that Live had but didn't get to say before its session dropped is said
by the next one, or by Prism while Live is muted (`assistant/LiveGiven.kt`).
Nothing tells what a reply was about, so each counts for one result, and only for
one that Live had as it began. The others count as said once Live has been silent
for 5 s.

A new GPT-Live session also hands on the chat's last task again. In a test it did
so in five of seven cases, although it was told not to. Prism recognizes it: the
same words as a task of this call, which aren't what you said last in the new
session. It gets the first one's result, and nothing is done twice.

Muted, gpt-realtime's session closes only after a round trip: Prism asks for
something of no effect, and the answer comes behind everything else. Without an
answer, the socket's pings fail within 20 s, and the next session hears what you
said before the mute.

Reply audio plays on a background worker. It keeps unplayed audio until Android
reports playback progress, so a stalled output track can be rebuilt and resume
from that position. If the output still fails after recovery, Prism plays the
error sound and leaves the call open for the next turn.

Before a series of remote tools, Live says briefly what it will do and
waits for the notice to finish playing before dispatching the first call.
It uses Android speech as a fallback when the model omits the notice.
Once the tools return, the model tells the owner what happened.

On a Mac, run `sh android/live/audio-demo/build.sh` to build the standalone
speaker test APK. Install it, open **Prism Live Audio Demo**, and tap
**Run speaker test**. It measures echo from the phone's speaker and checks
interruption by mixing a second test voice into the recorded mic samples.

For a long-call test, start `phone-adb logcat -v threadtime -s PrismLive:V`
before opening Live and keep the capture running through the issue. The log
groups events by call and connection attempt and records setup and outage
timings, route types, stalls, rebuilds, and reply buffer sizes. These events
contain no audio, transcripts, or credentials. With `sentry_dsn` set they are
in Sentry too (Explore → Logs), under the chat's `chat.id`, most with the
call's `live.call`.

**When the voice breaks up.** What of GPT-Live's voice doesn't arrive in time
WebRTC makes up, fading to silence. Each gap of 40 ms or more that is heard is
logged as `gpt-live voice broke up`, with the packets lost, the jitter, whether
the microphone was muted and the output's device type, and measured as
`live.voice.gap` (Explore → Metrics). At its end each session logs all it lost
(`LiveLoss.kt`). Without such a line, the voice arrived whole: then it was
broken as Live made it, or on the way to the headphones. Android's underruns
don't show gaps in the network, as WebRTC always has something to play.

For a code walk, ask for a T3 thread by title or project, discuss its messages, or
ask Prism to forward a decision or answer a pending question. Those actions
keep the chat in Prism, and so does starting a new thread: it gets a card in
the chat, and Live goes on.

### Updates and restarts

Live goes on after an update, a reinstall over the app, or Android ending
Prism's process (`assistant/LiveKeep.kt`). From its start to its end the phone
keeps what that takes: the chat, when Live began, whether it is muted, and what
tasks have yet to say. The session to the gateway dies with the process, so Live
opens a new one with the chat as context, as after a lost network. Audio is
never kept, so a sentence you were in the middle of is lost.

- **Muted, it comes back muted:** no session, no microphone, no sound. Updates
  and answers to typed text are said as before.
- **Unmuted, it comes back listening,** with the unmute's sound, because the
  microphone opens.
- **A task cut off by the restart isn't run again.** It may have done what you
  asked already. Prism says that it was cut off and asks whether to check or try
  again. A result that you hadn't heard yet is said, a reply cut off in the
  middle from that piece on.
- **Paused for media, it comes back paused,** without a sound, and still waits for
  you to pause that app, also if it only loads just then. If the media stopped
  while Prism was gone, Live stays paused until you tap Resume: nobody saw what
  stopped it. Paused for something you started yourself, it waits for no pause
  then either.
- **A question Live was still answering is answered again,** also one that you
  asked while a task ran. Muted, that waits for the unmute, or for what you type
  instead.

After an update, Android's `MY_PACKAGE_REPLACED` brings Live back
(`BootReceiver.kt`), else Android's restart of Prism's services. The wake lock
and the notification ("Coming back…", with Hang up and Mute) hold meanwhile.
Tapped, it opens Live as soon as it is back. A phone call that is on by then
comes first.

Live stays ended after you ended it, a force stop, a reboot, more than 10 minutes
without the process (a microphone that opens by itself would be a surprise), or a
crash within 2 minutes of coming back. Android may refuse to start a microphone
service from the background. It allows that to the Device Owner and to the
assistant app, and Prism is both on the enrolled phone. Elsewhere, a
notification asks you to tap, and the same Live goes on, muted if it was.

Uninstalling Prism deletes all of this with the app's data. A fresh install has no
Live to go back to, and has to be enrolled again
([android-enrollment.md](android-enrollment.md)). The chats are Prism's, so they
are back once it is, and Live can be started in one again.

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

## Phone calls from Live (`core/PhoneHandoff.kt`)

Live is itself a call in Android's Telecom, one that can't be held, and
Telecom doesn't dial while it is up. It shows a dialog asking whether the new
call may end Live's, and until that is answered it refuses every further call
("Call cannot be placed due to your at.quickme.prism call"). The app that asked
hears of neither. So Live makes way for a call you ask Prism for (`LiveCall.handOver`), whether the
assistant places it, you tap a card's call button, or your Mac asks for it:

1. Live pauses: it stops listening and talking at once, closes its session,
   microphone and camera, and gives up the audio mode and focus. The
   conversation, its chat and its notification stay; the notification says
   "Paused for your call", the field "Live is paused".
2. Live's own call in Telecom ends, and Prism waits until Telecom, the audio
   mode and the microphone are free (3 s at most; if another call still holds
   the line, the phone isn't asked at all).
3. The phone dials (`PhoneCalls.kt`, Telecom's `placeCall`, which needs no
   window in front). The call counts as placed only once it dials. If it
   fails before that (no service, airplane mode) or nothing has happened after
   6 s, the assistant says it didn't go through.
4. Once the phone has been out of any call for a second, the same Live comes
   back with its unmute sound and listens. That is also so when the call was
   refused, canceled or never answered. The new session knows that the call was
   made, so it neither places it again nor says "Calling Anna" after it.

Mute and Hang up in Live's notification work during the call, without a sound:
a Live you muted, before or during the call, comes back muted (it still says
that a call didn't go through), and one you ended stays ended. The confirmation for a call during a call is unchanged.

A call you dial in the phone app while Live runs still brings up that dialog:
Prism isn't asked. Confirming it ends Live.

## Media from Live (`core/MediaHandoff.kt`, `core/MediaWatch.kt`)

Live's call in Telecom also holds the audio focus locked: a player that asks for
it then is refused, or queued until Live is over. So Live makes way for media
that the assistant starts, in any app. Everything that asks an app to play goes
through one entry point (`MediaPlaybacks.kt`):

```kotlin
suspend fun MediaPlaybacks.play(context: Context, app: String?, elsewhere: Boolean = false, ask: suspend () -> Unit): PlayOutcome
```

`app` is the app's package (null: whichever app starts), and `ask` asks it to
play. `media_control` uses it for play, next, previous and toggle, and for
playing something by name (`query`, below). Without a Live it only asks and
waits until the app plays.

1. Live pauses as for a phone call, its call in Telecom ends, and Prism holds
   the audio focus until the app takes it, so nothing Live had paused plays
   meanwhile.
2. The app is asked, once what it played before Live is quiet again (Android lets
   that fade out for 2 s). It has a minute to answer, then 12 s to play (30 s while it
   says that it loads). If it doesn't play, or refuses, Live is back at once and
   the assistant says so. A Live that already stayed paused stays so. Asked for
   something else while it plays, the app may play on while it searches and be
   silent as it loads: it counts as playing only once the old item has stopped
   or changed, or after those 12 s.
3. While it plays, Live is "Paused while Spotify plays". A watched thread's
   update gives a short tone and nothing else (docs/live-watches.md, "The tone").
   In a phone call the tone plays only at your ear. Wired and USB headsets count as
   that by the type Android gives them. A USB speakerphone may report the same type
   as a USB headset, and then the other side may hear the tone through it.
4. When you pause it, with your headphones, the notification, the app or any
   other control, the same Live is back with its unmute sound and listens. A Live
   you muted comes back muted, and one you ended stays ended. The media stays
   paused until you ask for it: Live takes the audio focus for good then, so no
   player goes on by itself when Live ends. Asking Live to go on with it starts at
   1 again.

Live comes back only for your pause of the playback that the assistant started.
Android tells nobody who paused a media session. So Prism looks at what else
happened, and takes the pause for yours only when nothing explains it. When in
doubt, Live stays paused: its notification has "Resume", and the field's mic
brings it back too.

| What stops it | How Prism tells | Then |
| --- | --- | --- |
| You, with any control | nothing below fits, for 0.8 s; for 2.5 s when anything chimed as it stopped, since podcasts pause for that and go on | Live is back |
| Buffering, a seek, the next track | the session says so, or it plays again at once; 3 s after the last move of the seek bar | nothing |
| You, and you play it again at once | it goes on where it was paused 0.25 s or more before, and nothing below explains the pause (needs the shell; not on another device) | it is yours: Live stays paused |
| The assistant, asked to in a background turn or another chat | `media_control` paused or stopped it within 10 s, or an app action that may pause runs in the app or did so within 10 s (`MediaPlaybacks.stopping`); your tap on its card is yours | Live stays paused |
| A call comes in or is made | the call state, within 2 s | waited for, and 20 s longer; when the app goes on by itself, it is still the assistant's; else Live stays paused |
| Another app's sound for a moment | the audio focus is lent, or was within 2 s (`dumpsys audio`, through Prism's shell) | the same |
| Another app plays | the audio focus is gone, or was taken within 4 s (Android fades a player out for 2 s first); without the shell, another app plays | Live stays paused |
| Headphones off or disconnected | Android's "becoming noisy", or the device is gone, within 2 s | Live stays paused |
| The phone is locked, and the app pauses with it | the screen went off, within 2 s | Live stays paused |
| The track or film ends | within 1.5 s of its end, or stopped there | the next one that starts within 20 s is still the assistant's; else Live stays paused |
| Stopped, failed, or the app closed | the session says so, or is gone | Live stays paused |

If you play it again yourself, it is yours: pausing it no longer brings Live
back. After a call, Prism tells your play from the app's own going on by the
app's requests for audio focus, since only pressing play makes a new one.

What it can't tell from your pause: headphones that send a pause as you take them
out of your ears, an app's sleep timer, and an app that pauses as it goes to
the background with the screen on.

**What you start yourself** (`core/OwnerPlay.kt`): press play while Live
listens, on what your pause has just brought it back from or on anything else,
and Live makes way within about a second. It is yours, so Live stays "Paused"
from the start and no pause brings it back, only "Resume" or the field's mic.
That goes for play in the app, its notification or Android's media controls. While
Live listens, Android sends a headset's button and other media keys to Live's
call, as it does during any call, so they start nothing.
Updates give the short tone and stay unread. A task that Live had under way goes
on, and Live says what came of it once it is back. A muted Live comes back
muted.

Prism itself starts, pauses and resumes nothing here, and doesn't take the audio
focus in between. A player that Android has queued (a current media3 player, which
plays without a sound until then) gets the focus as Live's call lets go of it.
One that Android refused stays paused, as it does during any call. Its session
never says that it plays, so Live doesn't notice, and goes on.

| What says that it plays | How Prism tells | Then |
| --- | --- | --- |
| Something you pressed play on | its app has asked for the audio focus for good since Live took it (`dumpsys audio`, through Prism's shell; read 0.2, 1 and 3 s after it began, and again once it has loaded) | Live makes way and stays paused |
| What the assistant started | asked for through `MediaPlaybacks.play` | as above: your pause brings Live back |
| What Live paused as it began or came back, while it fades out | no new request | Live goes on |
| A muted clip, a short sound, a voice message | no request, or one for a moment | Live goes on |
| Anything on a TV or another device | the session says so | Live goes on, until it plays on this phone |

Without the shell nobody can read the requests. Then whatever has begun since Live
listens and still plays after 3 s counts as yours. Prism follows the media
sessions by Android's callbacks, with no timer, and only while Live listens.

**On another device** (`elsewhere`): asked to play on a TV, say, Live goes on, and
the entry point returns as soon as the app has answered. If the app then has a
media session on this phone that shows it playing, within 10 s, Live makes way,
and your pause brings it back as above. Music that Live had paused on the phone
stays paused. Without a session Live couldn't hear of a pause, so it stays.

**Playing by name** (`MediaSearch.kt`): `media_control`'s play takes a `query`
("jazz", "Yesterday by The Beatles") and hands it to the app the way Android
offers it to assistants: its media session, else its media browser service,
which needs no window, else its activity for `MEDIA_PLAY_FROM_SEARCH`. Some
apps take a search only from the phone's assistant app, which Prism has to be
then. During a phone call the owner's tap is needed as for any play, and it
counts for that query only.

Before Prism asks an app for anything, it binds the app's media service for a
moment (`MediaSessions.introduce`). Android hides apps from each other, and a
media3 player with default settings drops, without a word, what a controller it
can't look up asks for.

`phone-adb logcat -s PrismLive PrismMedia` shows each pause with what was going
on around it, and why Live stayed paused.

## Audio focus (`AssistFocus.kt`)

While the overlay listens, and through the turn that the voice started,
Prism holds audio focus as Gemini does: transient and exclusive, for
`USAGE_ASSISTANT` speech. Music pauses and resumes itself once Prism lets
go. Prism never sends a play key to bring it back. Focus is released, with
the same request object, when the turn ends, when listening ends with
nothing to send or is cancelled, and when the overlay closes, stops or is
destroyed. A Live that runs keeps its own; one that makes way for media holds
none, so the overlay lets go of what it took then too. After two minutes it is
released regardless. Typed turns take no focus. When another app takes focus (a call coming in), listening stops.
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
The listener is used for two things only (the first is why a pause can bring
Live back, "Media from Live" above):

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
