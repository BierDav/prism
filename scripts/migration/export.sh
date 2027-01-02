#!/usr/bin/env bash
# Run against a disposable copy of a stopped replica. Never open the original.
set -euo pipefail
umask 077
if [[ $# != 2 ]]; then echo 'usage: export.sh REPLICA_COPY OUTPUT_FILE' >&2; exit 2; fi
# Check the disposable copy before opening it with the legacy reader.
if [[ ! -s "$1/rocky.sqlite" || ! -s "$1/prism-identity.key" || ! -d "$1/secrets" ]]; then
  echo 'Incomplete backup. Include the SQLite snapshot, installation identity and reader keys.' >&2
  exit 1
fi
if ! find "$1/secrets" -type f -size +0c -print -quit | grep -q .; then
  echo 'The backup contains no reader keys.' >&2
  exit 1
fi
if [[ -e "$2" || -L "$2" ]]; then
  echo 'Export destination already exists. Choose a new file.' >&2
  exit 1
fi
root=$(git rev-parse --show-toplevel)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
revision=f7a3ffa27b0e6d32915bea01fce9be35cdf7d9a5
git -C "$root" archive "$revision" | tar -x -C "$work"
mkdir -p "$work/rocky-prism/examples"
cp "$root/scripts/migration/export.rs" "$work/rocky-prism/examples/export.rs"
cp "$root/prism-state/src/schema.sql" "$work/rocky-prism/examples/schema.sql"
# Only the archived crate exposes this helper to its one-off example.
sed -i.bak 's/pub(crate) fn load_identity/pub fn load_identity/' "$work/rocky-prism/src/enroll.rs"
cargo run --locked --manifest-path "$work/Cargo.toml" -p rocky-prism --example export -- "$1" "$2"
