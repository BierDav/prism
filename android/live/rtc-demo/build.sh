#!/bin/sh
# Builds android/live/rtc-demo (RtcDemo.kt) with Live's own LiveRtc.kt,
# LivePreroll.kt, LiveConversationProtocol.kt and Earcons.kt; prints the APK's path.
# Install it beside Prism (its own package) and start it as RtcDemo.kt says.
set -eu

demo=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$demo/../../.." && pwd)
project="$root/build/live-rtc-demo"
app="$project/app"
sources="$root/android/src/at/quickme/prism/assistant"
mkdir -p "$app/src" "$app/assets"
cp "$demo/AndroidManifest.xml" "$demo/RtcDemo.kt" "$demo/Stubs.kt" "$demo/WakeStub.kt" "$app/src/"
cp "$root/android/src/at/quickme/prism/Earcons.kt" "$app/src/"
cp "$sources/LiveRtc.kt" "$sources/LivePreroll.kt" "$sources/LiveConversationProtocol.kt" "$app/src/"
cp "$root/libs.versions.toml" "$project/"

cat > "$project/project.yaml" <<'YAML'
modules:
  - app
YAML
cat > "$app/module.yaml" <<'YAML'
product: android/app
dependencies:
  - $libs.coroutines.android
  - $libs.serialization.json
  - $libs.okhttp
  - $libs.compose.runtime
  - io.getstream:stream-webrtc-android:1.3.8
settings:
  kotlin:
    serialization: enabled
  compose: enabled
  android:
    applicationId: at.quickme.prism.liverecdemo
    namespace: at.quickme.prism.assistant
    compileSdk:
      apiLevel: 37
      minorApiLevel: 1
    targetSdk: 36
    minSdk: 31
YAML

# What is said as Live starts, at WebRTC's capture rate.
sample() {
    say -v Samantha -o "$project/$1.aiff" "$2"
    afconvert -f WAVE -d LEI16@48000 -c 1 "$project/$1.aiff" "$project/$1.wav"
    python3 - "$project/$1.wav" "$app/assets/$1.pcm" <<'PY'
import sys
import wave

with wave.open(sys.argv[1]) as wav, open(sys.argv[2], "wb") as pcm:
    assert (wav.getframerate(), wav.getnchannels(), wav.getsampwidth()) == (48000, 1, 2)
    pcm.write(wav.readframes(wav.getnframes()))
PY
}
sample four 'What is two plus two?'
sample france 'What is the capital of France?'

cd "$project"
"$root/kotlin" build -m app >&2
set -- "$project/build/tasks/_app_buildAndroidDebug/"*.apk
test "$#" -eq 1 && test -f "$1"
printf '%s\n' "$1"
