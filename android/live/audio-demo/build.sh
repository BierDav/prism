#!/bin/sh
set -eu

demo=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$demo/../../.." && pwd)
project="$root/build/live-audio-demo"
app="$project/app"
sources="$root/android/src/at/quickme/prism/assistant"
mkdir -p "$app/src" "$app/assets" "$app/jniLibs/arm64-v8a"
if [ ! -f "$root/android/build/native/jniLibs/arm64-v8a/libprism_echo.so" ] ||
    [ "$root/android/live/echo/src/lib.rs" -nt "$root/android/build/native/jniLibs/arm64-v8a/libprism_echo.so" ] ||
    [ "$root/android/live/echo/Cargo.lock" -nt "$root/android/build/native/jniLibs/arm64-v8a/libprism_echo.so" ]; then
    (cd "$root" && ./gradlew :android:natives) >&2
fi
cp "$root/android/build/native/jniLibs/arm64-v8a/libprism_echo.so" "$app/jniLibs/arm64-v8a/"
cp "$demo/AndroidManifest.xml" "$demo/AudioDemo.kt" "$demo/Stubs.kt" "$app/src/"
cp "$sources/core/AnswerPace.kt" "$sources/LiveMicGate.kt" "$sources/LiveEcho.kt" "$sources/LivePlayback.kt" "$sources/LiveConversationProtocol.kt" "$app/src/"
sample() {
    say -v "$2" -o "$project/$1.aiff" "$3"
    afconvert -f WAVE -d LEI16@24000 -c 1 "$project/$1.aiff" "$project/$1.wav"
    python3 - "$project/$1.wav" "$app/assets/$1.pcm" <<'PY'
import sys
import wave

with wave.open(sys.argv[1]) as wav, open(sys.argv[2], "wb") as pcm:
    assert (wav.getframerate(), wav.getnchannels(), wav.getsampwidth()) == (24000, 1, 2)
    pcm.write(wav.readframes(wav.getnframes()))
PY
}
sample reply Samantha 'Here is what I found for tomorrow. The morning starts cloudy with a light breeze from the west, and temperatures stay around four degrees until noon. In the afternoon the clouds break up, and you can expect some sunshine between two and five. Your calendar has the social dance at the Tanzbogen from four to a quarter to six, so you might want to leave a little early. I also checked your watches: the build for the Prism app finished, and the review thread is waiting for your answer about the echo test.'
sample interruption Daniel 'Wait, stop. I want to ask you something else instead.'

cd "$root"
./gradlew :audio-demo:assembleDebug >&2
set -- "$demo/build/outputs/apk/debug/"*.apk
test "$#" -eq 1 && test -f "$1"
printf '%s\n' "$1"
