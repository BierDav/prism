#!/usr/bin/env bash
# Runs a command (the Gradle build or tests, android.yaml) again
# when Maven Central turned it away: it answers GitHub's runners with HTTP
# 429 (Too Many Requests) when they fetch too much at once, and the build
# fails with a 429 response. What was fetched before the
# 429 stays in Gradle's cache, so each attempt has less to fetch;
# between them the runner waits for Central's limit to ease. Any other
# failure fails at once. Its output passes through unchanged (stdout too,
# which the build step reads).
#
#   .github/maven-retry.sh <command> [<args>]...

set -uo pipefail

waits=(60 180)
log=$(mktemp)
trap 'rm -f "$log"' EXIT

for attempt in 1 2 3; do
  : > "$log"
  "$@" > >(tee -a "$log") 2> >(tee -a "$log" >&2)
  status=$?
  wait # the tees have written all of it
  [ "$status" -eq 0 ] && exit 0
  if [ "$attempt" -eq 3 ] || ! grep -qE "429 Too Many Requests|status code 429" "$log"; then
    exit "$status"
  fi
  pause=${waits[$((attempt - 1))]}
  echo "::warning::Dependencies didn't resolve (Maven Central's 429s, attempt $attempt); trying again in ${pause}s." >&2
  sleep "$pause"
done
