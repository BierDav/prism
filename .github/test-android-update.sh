#!/usr/bin/env bash
# Exercise the release decision without GitHub credentials, Gradle or an Android SDK.
set -euo pipefail
script="$PWD/.github/android-update.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
export PATH="$work:$PATH" GITHUB_REPOSITORY=example/app GITHUB_RUN_ID=123 GITHUB_RUN_ATTEMPT=1
export GITHUB_EVENT_NAME=push GITHUB_OUTPUT="$work/output" GITHUB_STEP_SUMMARY="$work/summary"
export BASE=42 ANDROID_PUBLISH_PAUSED=false
mkdir -p .github manifest
echo old > manifest/native.sha256
cat > curl <<'SH'
#!/usr/bin/env bash
default='{"versionCode":42,"overdub":true}'
echo "${INDEX:-$default}" > updates.json
echo "${HTTP:-200}"
SH
cat > gh <<'SH'
#!/usr/bin/env bash
[[ $* == *overdub-42.tar.gz* ]] || exit 1
tar -czf - -C manifest .
SH
cat > .github/android-inputs.sh <<'SH'
#!/usr/bin/env bash
echo "${INPUTS:-old}"
SH
cat > .github/maven-retry.sh <<'SH'
#!/usr/bin/env bash
exec "$@"
SH
cat > gradlew <<'SH'
#!/usr/bin/env bash
[[ $* == *-Poverdub.release=42* ]] || exit 1
out=android/build/overdub/patch/android
mkdir -p "$out"
case "$RESULT" in
    patch) echo update > "$out/update.ovd" ;;
    refused) echo "new classes" > "$out/refused.txt" ;;
    failed) exit 1 ;;
esac
SH
chmod +x curl gh .github/*.sh gradlew

expect() {
    : > "$GITHUB_OUTPUT"
    : > "$GITHUB_STEP_SUMMARY"
    rm -rf android
    local status=0
    "$script" "$1" >messages 2>&1 || status=$?
    case $2 in
        error) [[ $status != 0 && ! -s $GITHUB_OUTPUT ]] ;;
        host) [[ $status == 0 ]] && grep -qx mode=host output && grep -Eq '^code=[0-9]{10}$' output ;;
        *) [[ $status == 0 && $(cat output) == "$2" ]] ;;
    esac
}
expect plan base=42
INPUTS=new expect plan host
RESULT=refused expect patch host
grep -q 'new classes' summary
RESULT="patch" expect patch $'mode=patch\ncode=42'
RESULT=failed expect patch error
RESULT=missing expect patch error
HTTP=503 expect plan error
INDEX=invalid expect plan error
HTTP=404 expect plan host
INDEX='{"versionCode":42}' expect plan host
ANDROID_PUBLISH_PAUSED=true expect plan mode=paused
GITHUB_EVENT_NAME=schedule expect plan host
GITHUB_EVENT_NAME=workflow_dispatch expect plan host
rm manifest/native.sha256
expect plan error
echo "Android release decisions passed"
