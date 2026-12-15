# Wake word: "Prism" opens the assistant

With the wake word on (Phone tab › Wake word), saying "Prism" anywhere opens
Prism's assistant hands-free, as a touch and hold on Pixel Buds does
(`docs/pixel-buds.md`): the overlay listens at once, with Prism's mic sound,
and reads the answers aloud. If nothing is said it only stops listening and
stays open (the buds' hold closes it). The word is
heard on the phone; no audio is kept or leaves it.

| Part | Where |
|---|---|
| The switch, the tuning, the recent detections | `android/src/at/quickme/prism/wake/WakeWord.kt` |
| The listening: a microphone foreground service | `wake/WakeWordService.kt` |
| The page, from the Phone tab | `wake/WakeWordActivity.kt` |
| Opening the assistant, or having it listen again | `PrismAssistantService.wake` (`FROM_WAKE`, `Relisten`), `AssistActivity` (`fromWake`, `relisten`) |
| The mic shared with the dictation, from where the word ended | `core/MicShare.kt` (`MicShare`, `WakeSpeech`), `ClaudeVoice` |
| The engine's Kotlin API | `android/src/com/k2fsa/sherpa/onnx/KeywordSpotter.kt` |
| The engine | `libsherpa-onnx-jni.so`, an android-natives prebuilt (`android/module.yaml`) |
| The model | `android/assets/kws/` |

## Engine and model

[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) keyword spotting
(v2.0.3, Apache 2.0, `android/assets/licenses/NOTICE.sherpa-onnx`), its JNI
library with ONNX Runtime linked in (the `static-link-onnxruntime` AAR, about
25 MB, arm64-v8a only: the phone's APK alone has it, `variants.py`), and its
English zipformer keyword model trained on GigaSpeech (3.3M parameters, int8
encoder and joiner, about 6 MB). Not the model's `-mobile` build: its fixed
shapes no longer fit sherpa-onnx, and ONNX Runtime aborts the process at
the first decode.

The model has an open vocabulary: a keyword is written as its BPE tokens
(sentencepiece with the model's `bpe.model`), with no training. "Prism" is
listened for as `▁P RI S M` and as `▁P RI Z M`, as it is said (/ˈprɪzəm/).
A new spelling is a line in `WakeWord.SPELLINGS`.

## Tuning

On the wake word's page, applied while it listens:

- **Threshold** (sherpa-onnx's `keywords_threshold`): lower hears "Prism"
  more easily, and also what only sounds like it.
- **Boost** (`keywords_score`): higher favours "Prism" over other words.

The defaults, 1.5 and 0.25, come from tests with synthesized speech (macOS
`say`, English and German voices) against sherpa-onnx's own keyword spotter:
they heard "Prism" in six of eight phrases and fired on none of "prison",
"price", "Prisma", "Preis", "Prise" or other speech; 2.0 and 0.20 fired on
"prison" and "Prisma". The two misses were a German voice saying "Prism"
as the very first sound of the recording.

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

With the assistant's overlay open it keeps listening: "Prism" said again
has the overlay listen again, as the mic button would (and holding the power
button or the buds over the open overlay does the same). It ignores the word
while the overlay listens and while an answer is read aloud; with no overlay
open it stops recording while an answer is read aloud. While another app
records (a call, a voice note), Android gives it silence, and the page says
so. A detection opens the assistant only while Prism is the phone's digital
assistant; otherwise the page says that, and the detection is listed as
such.

## No gap between the word and the dictation

The service shares what it records (`WakeWord.audio`,
`core/MicShare.kt`): it keeps the last 10 seconds of the mic in a ring, and
the assistant's dictation (`ClaudeVoice`, with the gateway's key) reads from
that ring instead of opening the mic a second time. After "Prism" the
dictation starts where the word ended, so "Prism, what's on today?" said
in one breath reaches Claude whole, though the overlay took a moment to
open. Where the word ended comes from the spotter (`WakeSpeech.wordEndAt`):
its last token's timestamp counts from its last reset, which may be its
own after 1.5 s of silence, unseen by the app. But every reset falls
between two decodes (320 ms of output each, 8 frames of 40 ms), and the
keyword counts on the blank frame after the spotter's `numTrailingBlanks`
(2) following its last token, in the decode that reported it: so the
token's frame follows, as long as the keyword's path was already the
spotter's best on that frame (it rarely overtakes later). The service
counts the decodes and where the samples it fed are in the ring
(`FedRuns`). A decode needs 450 ms of audio, so the word ended 0.19 to
0.57 s before the detection, and the start is kept within that. Without a
usable timestamp it is 0.6 s before the detection, rather early than
late: the recognizer is told the word, and should the start catch it, it
is taken off the request (`WakeSpeech.withoutWord`).
With the overlay opened another way, the dictation reads the ring from that
moment.

Starting mid-speech, the dictation can't learn the room's noise from its
first frame as it otherwise does (`ClaudeSpeech.Endpointer`): taken for the
room, quiet speech would never stand out of it, and "Prism, weather
tomorrow" was heard as nothing. The room comes from the ring instead: the
quietest 100 ms of the 3 s before the start (`Endpointer.floorOf`).

Google's recognizer (no gateway key) records the mic itself: the service
pauses while it listens, and hears only what comes. So does a dictation
that opens the mic itself because the service isn't recording.
