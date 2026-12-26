#!/usr/bin/env bash
# Build against exactly the framework or ARM libraries pinned for the fleet.
set -euo pipefail
case $1 in
  mac) platform=aarch64-darwin; package=framework; base=macos/build/overdub/releases/mac; manifest=$base/macosArm64.manifest ;;
  arm) platform=armv7l-linux; package=embedded; base=embedded/build ;;
  *) exit 2 ;;
esac
entry=$(jq -c --arg system "$platform" --arg package "$package" '.[$system][$package]' host-programs.json)
if [[ $entry == null ]]; then echo "Waiting for the first $package build."; exit 0; fi
archive=$RUNNER_TEMP/base.tar.gz
curl -fsSL --retry 3 "$(jq -er .url <<< "$entry")" -o "$archive"
test "sha256-$(openssl dgst -sha256 -binary "$archive" | openssl base64 -A)" = "$(jq -er .hash <<< "$entry")"
mkdir -p "$base"
if [[ $1 == arm ]]; then
    # A fresh DotKt runtime has a different assembly ID even at the same
    # source revision. Keep the host stable between nightly builds.
    tar -xzf "$archive" -C "$base" feed hosts
    if [[ ${2:-} == reuse ]]; then exit 0; fi
    embedded/build.sh patch
    shopt -s nullglob
    updates=("$base"/updates/arm-*.ovd)
    if (( ${#updates[@]} )); then
        assets=$(printf '%s\n' "${updates[@]##*/}" | jq -Rc . | jq -sc .)
        echo "assets=$assets" >> "$GITHUB_OUTPUT"
    fi
    exit 0
fi
if [[ $1 == mac ]]; then
    # Framework archives before the first Overdub build have no manifest.
    tar -tzf "$archive" > "$RUNNER_TEMP/entries"
    if ! grep -q '^overdub/macosArm64.manifest$' "$RUNNER_TEMP/entries"; then
        echo 'Waiting for the first Gradle framework.'
        exit 0
    fi
    tar -xzf "$archive" -C "$base" --strip-components=1 overdub
    ./gradlew :macos:overdubUpdateMacosArm64 -Pprism.target=macosArm64 -Poverdub.mode=patch -Poverdub.refused=ok
    patch=macos/build/overdub/patch/macosArm64
    if [[ -s $patch/refused.txt ]]; then
        cat "$patch/refused.txt" >> "$GITHUB_STEP_SUMMARY"
        exit 0
    fi
fi
host=$(awk 'NR == 1 && $1 == "H" {print $2}' "$manifest")
[[ $host =~ ^[0-9a-f]{16}$ ]]
test -s "$patch/update.ovd"
cp "$patch/update.ovd" update.ovd
echo "asset=$1-$host.ovd" >> "$GITHUB_OUTPUT"
