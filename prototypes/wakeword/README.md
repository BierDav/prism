# Prism Wake (prototype)

A separate app (`at.quickme.prism.wakeword`, "Prism Wake") that listens in
the background for the word **"Prism"**, to try wake-word detection on the
phone before any of it goes into Prism.

- **Engine:** [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) keyword
  spotting (v2.0.3, Apache 2.0) with its English zipformer model
  (GigaSpeech, 3.3M parameters, int8; not its "-mobile" build, which aborts in current sherpa-onnx). Open vocabulary: the keyword is
  written as the model's BPE tokens, no training. "Prism" is listened for as
  `▁P RI S M` and `▁P RI Z M` (said /ˈprɪzəm/), see `WakeWordService.kt`.
- **On the device only:** no network permission; audio never leaves the
  phone.
- **In the background:** a microphone foreground service (ongoing
  notification, Android's green privacy dot). Android allows starting it only
  from the app in front, so it does not start at boot; once started it keeps
  listening with the screen off until stopped (the notification's "Stopp").
- **On a detection:** a vibration, a short tone (switchable), a heads-up
  notification, an entry in the history and, if switched on, Prism's
  assistant (its `ASSIST` activity; from the background Android needs
  "Display over other apps" for this app).
- **Tuning in the app:** the threshold (lower: more sensitive, more false
  alarms) and the boost, applied live.
- While another app records (a call, Prism's assistant), Android gives this
  app silence; the screen says so.

## Build and install

```sh
python3 -I prototypes/wakeword/fetch.py   # native libraries + model (gitignored), pinned by SHA-256
./kotlin build -m wakeword                # debug APK, signed with the debug key
```

The APK is under `build/tasks/_wakeword_buildAndroidDebug/`. The phone is
reached through the cluster's adb server (`phone-adb install <apk>`, or
`kubectl -n shizuku-bootstrap port-forward deploy/shizuku-bootstrap
15037:5037` and `adb -H 127.0.0.1 -P 15037 -s <phone> install -r <apk>`).

Logs: `adb logcat -s PrismWake`.

## Files

| Path | What |
|---|---|
| `src/at/quickme/prism/wakeword/WakeWordService.kt` | the foreground service: microphone → keyword spotter → detection |
| `src/at/quickme/prism/wakeword/MainActivity.kt` | the screen: start/stop, level, tuning, history |
| `src/at/quickme/prism/wakeword/WakeState.kt` | state shared by both, tuning and history in SharedPreferences |
| `src/com/k2fsa/sherpa/onnx/` | sherpa-onnx's Kotlin API (v2.0.3), only what keyword spotting needs; its JNI reads these classes by field name |
| `assets/kws/keywords.txt` | the default keywords the spotter loads with (the service passes its own per stream) |
| `fetch.py` | fetches `jniLibs/arm64-v8a/` and the model into `assets/kws/` |
