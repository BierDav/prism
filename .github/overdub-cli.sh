#!/usr/bin/env bash
# Unpacks Overdub's CLI into ./overdub-cli. Updates and manifests only work
# with the version in gradle/overdub.settings.gradle.kts.
set -euo pipefail
version=0.1.0-beta.5
archive=$(mktemp)
trap 'rm -f "$archive"' EXIT
curl -fsSL --retry 3 "https://github.com/BierDav/overdub/releases/download/v$version/overdub-cli-$version.zip" -o "$archive"
echo "d7af5c99290e96753e525a1138ffc812f5775772bf454470e44a25ed0b3f54ee  $archive" | sha256sum -c -
unzip -q "$archive"
mv "overdub-cli-$version" overdub-cli
