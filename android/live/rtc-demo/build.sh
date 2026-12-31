#!/bin/sh
# Builds android/live/rtc-demo (RtcDemo.kt) with Live's own LiveRtc.kt,
# LiveLoss.kt, LiveBacklog.kt and LiveConversationProtocol.kt; prints the APK's path.
# Install it beside Prism (its own package) and start it as RtcDemo.kt says.
set -eu

demo=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$demo/../../.." && pwd)
project="$root/build/live-rtc-demo"
app="$project/app"
sources="$root/android/src/at/quickme/prism/assistant"
mkdir -p "$app/src" "$app/assets"
cp "$demo/AndroidManifest.xml" "$demo/RtcDemo.kt" "$demo/Stubs.kt" "$demo/WakeStub.kt" "$app/src/"
cp "$sources/core/AnswerPace.kt" "$sources/core/VoiceFilter.kt" "$sources/LiveRtc.kt" "$sources/LiveLoss.kt" "$sources/LiveBacklog.kt" "$sources/LiveConversationProtocol.kt" "$app/src/"
sample() {
    say -v Samantha -o "$project/$1.aiff" "$2"
    afconvert -f WAVE -d LEI16@24000 -c 1 "$project/$1.aiff" "$project/$1.wav"
    python3 - "$project/$1.wav" "$app/assets/$1.pcm" <<'PY'
import sys
import wave

with wave.open(sys.argv[1]) as wav, open(sys.argv[2], "wb") as pcm:
    assert (wav.getframerate(), wav.getnchannels(), wav.getsampwidth()) == (24000, 1, 2)
    pcm.write(wav.readframes(wav.getnframes()))
PY
}
sample four 'What is two plus two?'
sample france 'What is the capital of France?'

cd "$root"
./gradlew :rtc-demo:assembleDebug >&2
set -- "$demo/build/outputs/apk/debug/"*.apk
test "$#" -eq 1 && test -f "$1"
printf '%s\n' "$1"
