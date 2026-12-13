# Wake word: "Prism" opens the assistant

With the wake word on (Phone tab › Wake word), saying "Prism" anywhere opens
Prism's assistant hands-free, as a touch and hold on Pixel Buds does
(`docs/pixel-buds.md`): the overlay listens at once, with Prism's mic sound,
goes again if nothing is said, and reads the answers aloud. The word is
heard on the phone; no audio is kept or leaves it.

| Part | Where |
|---|---|
| The switch, the tuning, the recent detections | `android/src/at/quickme/prism/wake/WakeWord.kt` |
| The listening: a microphone foreground service | `wake/WakeWordService.kt` |
| The page, from the Phone tab | `wake/WakeWordActivity.kt` |
| Opening the assistant | `PrismAssistantService.wake` (`FROM_WAKE`), `AssistActivity` (`fromWake`) |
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

It pauses while the assistant's overlay is open (the overlay listens itself)
and ignores the word while an answer is read aloud. While another app
records (a call, a voice note), Android gives it silence, and the page says
so. A detection opens the assistant only while Prism is the phone's digital
assistant; otherwise the page says that, and the detection is listed as
such.
