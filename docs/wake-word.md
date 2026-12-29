# Wake word: "Sarah" opens the assistant

With the wake word on (Phone tab › Wake word), saying "Sarah" anywhere
opens Prism's assistant hands-free, as a touch and hold on Pixel Buds does
(`docs/pixel-buds.md`): the overlay listens at once, with Prism's mic sound,
and reads the answers aloud. If nothing is said it only stops listening and
stays open (the buds' hold closes it). The word is heard on the phone; no
audio is kept or leaves it.

| Part | Where |
|---|---|
| The switch, the threshold, the recent detections | `android/src/at/quickme/prism/wake/WakeWord.kt` |
| The listening: a microphone foreground service | `wake/WakeWordService.kt` |
| The model: features, classifier, LiteRT | `wake/WakeModel.kt` |
| The page, from the Phone tab | `wake/WakeWordActivity.kt` |
| Opening the assistant, or having it listen again | `PrismAssistantService.wake` (`FROM_WAKE`, `Relisten`), `AssistActivity` (`fromWake`, `relisten`) |
| The mic shared with the dictation, from where the word ended | `core/MicShare.kt` (`MicShare`, `WakeSpeech`), `ClaudeVoice` |
| The models | `android/assets/wake/` |
| How the classifier is made, and tested | `android/wake-word/` |

## Why a model of its own

The word was "Prism", heard by sherpa-onnx's open-vocabulary keyword
spotter: any word written as the tokens of a general speech model, no
training. In use it fired on what was said around the phone and missed the
word in a crowd. For "Sarah" (two common syllables, said the English and
the German way) the same spotter is far worse: on the test below it fires
53 to 98 times an hour of ordinary speech. So "Sarah" has a model trained
for the word alone, as [openWakeWord](https://github.com/dscripka/openWakeWord)
makes them: trained on thousands of synthesized voices saying it, in rooms
and in noise, against thousands of hours of everything else.

## The model

Three parts, every 80 ms (`WakeModel.kt`):

1. **Mel spectrogram** of the last 110 ms (`assets/wake/melspectrogram.tflite`,
   openWakeWord's, Apache 2.0).
2. **Speech embedding** of the last 0.76 s of it
   (`assets/wake/embedding_model.tflite`): Google's
   [speech_embedding](https://tfhub.dev/google/speech_embedding/1)
   (Apache 2.0), as openWakeWord ships it. Trained on a great deal of
   speech, it is what makes a small classifier trained on synthesized
   voices hear real ones.
3. **The classifier** (`assets/wake/sarah.bin`, ours): the last 16
   embeddings (1.28 s) to a score, how sure it is that they end in
   "Sarah". Two dense layers with layer norms, about 200 000 weights, in
   plain Kotlin (`WordClassifier`).

The first two run in [LiteRT](https://ai.google.dev/edge/litert) 1.4
(4.5 MB, the phone's APK alone: `android/variants.py`). Not LiteRT 2.x:
it depends on Play's ai-delivery, whose WorkManager starts with the app,
and in the minified release its database didn't, so Prism crashed at once.

The classifier learned "Sarah" from about 26 000 clips of some 1 300
synthesized voices (Piper): English "Sarah", German "Sarah" from German
voices, and German-sounding "Sahra" and "Zahra" from the English ones, as
accented speakers say it; against near misses, sentences, noise and 2 000
hours of ACAV100M (`android/wake-word/README.md`).

## Tuning

On the wake word's page, applied at once:

- **Threshold**: how sure the model must be. Lower hears "Sarah" more
  easily, in noise too, and also what only sounds like it. The default,
  0.96, comes from the tests below: about 2 false detections an hour in
  openWakeWord's 11 hours of dinner parties, conversations and music. Each detection on the page shows
  its score, which tells how far from the threshold it was.

## Tests

`android/wake-word/` has the pipeline that made `sarah.bin` and the tests
it was chosen by. The test set is of voices it never heard: macOS `say`'s
English and German voices (28 of them, 8 phrases each, "Sarah, what's the
weather tomorrow?", "Sarah, mach das Licht an", …), 32 minutes of
sentences without the word (with "sorry", "Sahara", "Sierra", "Lara",
"Saturday", "sehr gut", "Salat", …), in quiet and in a crowd (six other
voices talking at once) at 10, 5 and 0 dB, at a phone microphone's noise
floor, streamed as the phone streams it. And openWakeWord's 11 hours of
dinner parties, conversations and music for the false detections an hour.

Words heard, by threshold, for the 9 natural voices (Samantha, Daniel,
Karen, Moira, Tessa, Anna, Rishi, Aman, Tara), and false detections an
hour; the other 19 are old formant synthesizers (Eddy, Flo, Rocko, …),
which it hears less well (all 28: 63 % in quiet at 0.96):

| | quiet | crowd, 10 dB | 5 dB | 0 dB | false/h, the test's speech | false/h, 11 h |
|---|---|---|---|---|---|---|
| "Sarah", model, 0.95 | 82 % | 50 % | 36 % | 14 % | 11 | 3.0 |
| "Sarah", model, **0.96** | 81 % | 47 % | 32 % | 10 % | 8 | 2.2 |
| "Sarah", model, 0.97 | 79 % | 46 % | 26 % | 7 % | 6 | 1.4 |
| "Sarah", keyword spotter, best tunings | 75–78 % | 60 % | 44–56 % | 15–21 % | 53–98 | – |
| "Prism", keyword spotter (before) | 100 % | 94 % | 57 % | 22 % | 3 | – |

"Prism" did well in this test though not in use: synthesized voices speak
clearly, and a synthesized crowd is no real one. The test tells the tunings
and models apart; the phone's detections (with their scores, on the page)
tell how one does.

## When it listens

Android lets an app start a microphone foreground service only while it is
in front. The listening starts when the switch is turned on and whenever
Prism comes to the front (`MainActivity.onResume`, the page); after a boot
or an update it tries from `BootReceiver` and when Android binds the
assistant service. Where Android refuses, it starts the next time Prism
opens. Once running it listens in the background and with the screen off,
with an ongoing notification and Android's green dot.

The notification can't go from Prism's side: Android keeps a microphone
service only with one, and raises its channel to "low" when the app made
it "min" or "none" (`NotificationManagerService`, for foreground services).
The owner can hide it: the page's **Hide** opens Android's page for the
"Wake word" channel, and with the channel off the notification goes while
the listening goes on (the green dot stays; from Android 13 Quick Settings lists Prism
under active apps). Android keeps a channel off only once it has shown a
service's notification, so the service shows its notification at once
(`FOREGROUND_SERVICE_IMMEDIATE`) rather than after Android's 10 s. **Show**
opens the same page (Prism's own while all of its notifications are off,
which the page also counts as hidden). Turned on again, Android doesn't
post the running service's notification again: the page, back from
Android's page, has the service post it (`reshowNotification`), its
listening going on as it was; only then, as from Android 14 the owner may
swipe it away.

With the assistant's overlay open it keeps listening: "Sarah" said again
has the overlay listen again, as the mic button would (and holding the power
button or the buds over the open overlay does the same; the power button only
then, since the hold that opens the overlay doesn't listen). It ignores the word
while the overlay listens and while an answer is read aloud, and for 0.4 s
after (a word said then ended before); with no overlay open it stops
recording while an answer is read aloud. After a detection the next counts
2 s later. While another app records (a call, a voice note), Android gives
it silence, and the page says so. A detection opens the assistant only
while Prism is the phone's digital assistant; otherwise the page says
that, and the detection is listed as such.

## Other apps and the microphone

Android gives the microphone to one recorder at a time: the app in front,
else the one that started recording last; the others record silence (its
audio policy, `AudioPolicyService::updateUidStates_l`; Prism, though the
digital assistant, is no privileged assistant there). Listening all the
time, the wake word won against everything not in front, whenever Prism
was in front or had started last: Gboard's voice typing, given silence,
gave up within 16 ms, tried again a second later, and got silence again,
ten times over.

So the listening leaves the microphone to any other app that records
(`MicYield.kt`): Android tells it of every recording
(`AudioManager.AudioRecordingCallback`), and while one of another session
records the microphone (not another assistant's hotword, not a screen
recording's submix), and for 10 s after, it stops recording, and the page
says so. An app given silence at first finds the microphone free when it
tries again. Meanwhile "Sarah" isn't heard.

With "Share the microphone" on, in the wake word's page, the listening
records alongside other apps instead (`MicAccess.kt`). The audio policy
makes an exception for apps with a bound accessibility service: their
recordings count neither as in front nor as last, so they never silence
another app, and they hear the microphone too, except during a call or a
privacy-sensitive recording (a VoIP call, the camera's video), when they
get silence. `MicAccessService` is such a service and nothing more: no
events, no window content. Prism's shell writes Android's setting
(`enabled_accessibility_services`); with no shell, the switch opens
Android's accessibility settings, where Android may first ask to allow
restricted settings for Prism. Some banking apps warn about, or refuse to
run with, an accessibility service on that they don't know.

Google's "Hey Google" never takes the microphone, by other means no
third-party app has: it listens on the phone's sound trigger chip (the
Pixel's Sound Trigger HAL), or records with the `HOTWORD` source, which
Android never counts as in front or last and silences whenever another app
records. Both take privileged permissions (`CAPTURE_AUDIO_HOTWORD`,
`MANAGE_HOTWORD_DETECTION`), and the chip runs only Google's models. The
Pixel runs "Hey Google" only while Google's app is the digital assistant;
with Prism the assistant, no model is loaded on the chip.

## No gap between the word and the dictation

The service shares what it records (`WakeWord.audio`,
`core/MicShare.kt`): it keeps the last 10 seconds of the mic in a ring, at
48 kHz for the [recordings](recordings.md) (the model and the recognizer get
16 kHz of it, `core/Narrow.kt`), and
the assistant's dictation (`ClaudeVoice`, with the gateway's key) reads from
that ring instead of opening the mic a second time. After "Sarah" the
dictation starts where the word ended, so "Sarah, what's on today?" said
in one breath reaches Claude whole, though the overlay took a moment to
open. The model is surest of the word right after its end, and a detection
comes from 0.5 s before to 0.3 s after it (`lag.py`); the dictation starts
`WakeSpeech.LAG_MS` before the detection, rather early than late: the
recognizer is told the word, and should the start catch it, it is taken
off the request (`WakeSpeech.withoutWord`). With the overlay opened another
way, the dictation reads the ring from that moment.

Starting mid-speech, the dictation can't learn the room's noise from its
first frame as it otherwise does (`ClaudeSpeech.Endpointer`): taken for the
room, quiet speech would never stand out of it, and "Prism, weather
tomorrow" (the word was "Prism" then) was heard as nothing. The room comes from the ring instead: the
quietest 100 ms of the 3 s before the start (`Endpointer.floorOf`).

Google's recognizer (no gateway key) records the mic itself: the service
pauses while it listens, and hears only what comes.

## No gap between the press and the dictation

The owner presses (the buds, a swipe from the corner, the overlay's mic) and
talks at once. Before, the dictation started only once the overlay had opened:
held buds → `onShow` → the overlay's activity starts and composes →
its first `LaunchedEffect` → the dictation's thread opens the mic
(`AudioRecord` built and started) or taps the ring at *now*. Whatever was
said meanwhile, typically the activity's start and the mic's (a few hundred
ms), was never recorded, and on top of that only the last 300 ms before the
endpointer took the audio for speech went up with the utterance, so a soft
first word could be cut too.

Now the press itself starts it (`PressMic.kt`, `core/PressAudio.kt`). Not a
hold of the power button: that opens the overlay with the mic closed, and only
a second hold, over the open overlay, listens.

- With the service recording, `onShow` marks where in the ring the
  dictation starts: `PressAudio.PRE_ROLL_MS` (300 ms) before the press. The
  overlay's mic button does the same from the tap. Prism's own voice
  (an answer read aloud that the press cut off) is left out of the
  pre-roll (`PressAudio.preRollMs`).
- Without it, `onShow` opens the mic at once into a ring of its own, and
  the dictation reads that ring from its start. Unclaimed for
  `PressAudio.KEEP_MS` (the overlay didn't listen), the mic closes and
  what it heard is dropped, never sent.
- Until speech is detected, everything since the start waits (up to
  `PressAudio.LEAD_MS`, 2 s) and goes up as the utterance's first piece.
  The gateway's voice session is only opened at speech anyway, so
  nothing is lost to its connection either: the audio waits on the
  phone until the piece goes.

logcat's `PrismLatency` says how long after the press the mic recorded
and the dictation took it.
