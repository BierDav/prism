#!/usr/bin/env bash
# Called only from the main-only android-release environment. The build jobs
# have no signing credentials. A missing key must fail before touching a release.
set -euo pipefail
: "${OVERDUB_KEY:?Missing Overdub signing key}"
asset=$ASSET
[[ $asset =~ ^(overdub-[0-9]+|(mac|arm)-[0-9a-f]{16})\.ovd$ ]]
if [[ $asset == arm-* ]]; then mv "$asset" update.ovd; fi
tag=android-updates
if [[ $asset != overdub-* ]]; then
  tag=overdub
  # The Mac and ARM jobs can bootstrap the release simultaneously.
  gh release view "$tag" -R "$GITHUB_REPOSITORY" >/dev/null 2>&1 ||
    gh release create "$tag" -R "$GITHUB_REPOSITORY" --prerelease --latest=false \
      --title 'Prism updates' --notes 'Signed Overdub updates for macOS, Tizen and Kindle.' ||
    gh release view "$tag" -R "$GITHUB_REPOSITORY" >/dev/null
fi
# Preserve rollback decisions. Re-signing identical code would make
# it a new update to a device that has already rejected it.
digest=$(sha256sum update.ovd | cut -d' ' -f1)
label="$GITHUB_RUN_NUMBER:$digest"
release="repos/$GITHUB_REPOSITORY/releases"
# A failed upload can leave an empty "starter" asset with the intended label.
current=$(gh api "$release/tags/$tag" |
  jq -c --arg name "$asset" '.assets[] | select(.name == $name and .state == "uploaded" and .size > 0)')
if [[ -n "$current" ]]; then
  previous=$(jq -er '.label | split(":")[0] | tonumber' <<< "$current")
  if (( previous >= GITHUB_RUN_NUMBER )); then exit 0; fi
  if [[ $(jq -r '.label | split(":")[1]' <<< "$current") == "$digest" ]]; then
    # Advance the run number so a slower, older job cannot overwrite it.
    id=$(jq -er .id <<< "$current")
    gh api -X PATCH "$release/assets/$id" -f label="$label" --silent
    exit 0
  fi
fi
umask 077
key=$(mktemp)
trap 'rm -f "$key"' EXIT
printf '%s' "$OVERDUB_KEY" > "$key"
unset OVERDUB_KEY
overdub-cli/bin/overdub publish update.ovd --key "$key" --to site
# The same file also has a name with its hash.
mv site/*/current.ovd "$asset"
test "$(stat -c %s "$asset")" -le 8388608
gh release upload "$tag" "$asset#$label" --clobber -R "$GITHUB_REPOSITORY"
