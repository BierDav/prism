#!/usr/bin/env bash
# Unpacks Overdub's CLI into ./overdub-cli. Updates and manifests only work
# with the version in gradle/overdub.settings.gradle.kts.
set -euo pipefail
version=0.1.0-beta.6
archive=$(mktemp)
trap 'rm -f "$archive"' EXIT
curl -fsSL --retry 3 "https://github.com/BierDav/overdub/releases/download/v$version/overdub-cli-$version.zip" -o "$archive"
echo "953c8cbae94d349515892203b6a75a0c7fafda1e77356a9e424eec42d01dab75  $archive" | sha256sum -c -
unzip -q "$archive"
mv "overdub-cli-$version" overdub-cli
