#!/usr/bin/env bash
# Decide the delivery path before starting either of the two APK build jobs.
# Only a known incompatibility falls back. Network and build errors fail CI.
set -euo pipefail

host() {
    echo "::notice::$1 Building a full APK."
    echo "$1 Building a full APK." >> "$GITHUB_STEP_SUMMARY"
    echo mode=host >> "$GITHUB_OUTPUT"
    echo "code=$(date +%s)" >> "$GITHUB_OUTPUT"
    exit 0
}

case $1 in
    plan)
        [[ $GITHUB_EVENT_NAME == push ]] || host "Scheduled or manual build."
        if [[ ${ANDROID_PUBLISH_PAUSED:-} == true ]]; then
            echo "::notice::Android publishing is paused."
            echo mode=paused >> "$GITHUB_OUTPUT"
            exit 0
        fi

        # A cached redirect can still point at the previous APK just after publication.
        url="https://github.com/$GITHUB_REPOSITORY/releases/download/android-updates/updates.json"
        status=$(curl -sSL --retry 3 -o updates.json -w '%{http_code}' "$url?run=$GITHUB_RUN_ID-$GITHUB_RUN_ATTEMPT")
        case $status in
            200) base=$(jq -er '.versionCode | numbers' updates.json) ;;
            404) host "No signed APK yet." ;;
            *) echo "Reading updates.json failed with HTTP $status" >&2; exit 1 ;;
        esac
        [[ $base =~ ^[0-9]+$ ]]
        jq -e '.overdub == true' updates.json >/dev/null || host "Installed APK lacks Overdub."
        release=android/overdub/$base
        mkdir -p "$release"
        gh release download android-updates -p "overdub-$base.tar.gz" -O - | tar -xz -C "$release"
        inputs=$(.github/android-inputs.sh)
        expected=$(cat "$release/native.sha256")
        [[ $inputs == "$expected" ]] || host "Native inputs changed."
        echo "base=$base" >> "$GITHUB_OUTPUT"
        ;;
    patch)
        .github/maven-retry.sh ./gradlew :android:overdubUpdate -Poverdub.mode=patch \
            -Poverdub.release="${BASE:?}" -Poverdub.refused=ok
        patch=android/build/overdub/patch/android
        if [[ -s $patch/refused.txt ]]; then
            cat "$patch/refused.txt" >> "$GITHUB_STEP_SUMMARY"
            host "Overdub requires a native build."
        fi
        test -s "$patch/update.ovd"
        echo mode=patch >> "$GITHUB_OUTPUT"
        echo "code=$BASE" >> "$GITHUB_OUTPUT"
        ;;
    *) exit 2 ;;
esac
