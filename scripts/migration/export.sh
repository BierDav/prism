#!/usr/bin/env bash
# Run against a disposable copy of a stopped replica. Never open the original.
set -euo pipefail
umask 077
if [[ $# != 2 ]]; then echo 'usage: export.sh REPLICA_COPY OUTPUT_FILE' >&2; exit 2; fi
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
