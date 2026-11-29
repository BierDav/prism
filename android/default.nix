# The app's prebuilt native code, which the Kotlin Toolchain's build
# (module.yaml) downloads by hash instead of building: Go and the NDK's
# clang for these are Nix's.
#
# - `netbird`: NetBird's client library (netbird/): lib/<abi>/libgojni.so
#   and its Java bindings, java/.
# - `shellStarter`: the shell starter (shizuku/): lib/<abi>/libprism_starter.so.
# - `prebuilts`: both in one zip (lib/<abi>/*.so, java/), the archive
#   module.yaml's android-natives `prebuilts` names. Publish it as a release
#   asset and put its SHA-256 there when either changes.
#
# `pkgs` must allow the Android SDK's licence (android_sdk.accept_license).
{ pkgs }:
let
  shellStarter = import ./shizuku { inherit pkgs; };
  netbird = import ./netbird {
    inherit pkgs;
    appPackage = "at.quickme.prism";
    minSdk = 31;
  };
  prebuilts =
    pkgs.runCommand "prism-android-prebuilts"
      {
        nativeBuildInputs = [ pkgs.zip ];
      }
      ''
        mkdir -p tree $out
        cp -r ${netbird}/lib ${netbird}/java tree/
        chmod -R u+w tree
        cp -r ${shellStarter}/lib/. tree/lib/
        cd tree
        find . -exec touch -d @315532800 {} +
        find lib java -type f | LC_ALL=C sort | zip -q -X -@ $out/prism-android-prebuilts.zip
        sha256sum $out/prism-android-prebuilts.zip | cut -d' ' -f1 > $out/sha256
      '';
in
{
  inherit netbird shellStarter prebuilts;
}
