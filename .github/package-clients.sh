#!/usr/bin/env bash
# Package the ARM libraries from this run before the release pin reaches main.
set -euo pipefail
out=$RUNNER_TEMP/clients
mkdir -p "$out/native"
tar -xzf "$RUNNER_TEMP/embedded.tar.gz" -C "$out/native" tizen/libprismdevice.so kindle/libprismdevice.so
package() {
    nix build --no-link --print-out-paths --impure --expr "
        let
          pkgs = (builtins.getFlake (toString ./.)).inputs.nixpkgs.legacyPackages.x86_64-linux;
          embedded = builtins.path { path = $out/native; name = \"prism-embedded\"; };
        in import ./$1 { inherit pkgs embedded; }"
}
cp "$(package tizen)/Prism.tpk" "$out/"
tar -czf "$out/prism-ereader.tar.gz" -C "$(package ereader)" bin share
