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
# - `android-publish` and `phone-enroll`: publish.py and enroll.py, with
#   the APK CI built: the `android-latest` release
#   (.github/workflows/android.yaml), checked against its published
#   SHA-256. They take the latest one, not the pinned commit's: publish.py
#   publishes only a newer version than the server's. CI itself signs and
#   publishes every push to main (publish.py --dist); fleet uploads the
#   phone's settings with `android-publish --settings-only --device NAME
#   --setting… --setting-file…`, which needs no release key and ignores
#   --release. phone-enroll (david-mb) installs from the release.
#
# `pkgs` must allow the Android SDK's licence (android_sdk.accept_license).
{ pkgs }:
let
  release = "https://github.com/BierDav/prism/releases/download/android-latest";
  # apksigner, which signs the APK with the release key.
  buildTools = "37.0.0";
  sdk =
    (pkgs.androidenv.composeAndroidPackages {
      buildToolsVersions = [ buildTools ];
      platformVersions = [ ];
      includeEmulator = false;
      includeSystemImages = false;
      includeNDK = false;
    }).androidsdk;
  tools = "${sdk}/libexec/android-sdk/build-tools/${buildTools}";
  jdk = pkgs.jdk21_headless;
  # publish.py and enroll.py import release.py, variants.py (and build.py,
  # with home_sdk.py) from their own directory.
  scripts = pkgs.runCommand "prism-android-scripts" { } ''
    mkdir $out
    cp ${./publish.py} $out/publish.py
    cp ${./enroll.py} $out/enroll.py
    cp ${./release.py} $out/release.py
    cp ${./variants.py} $out/variants.py
    cp ${./build.py} $out/build.py
    cp ${./home_sdk.py} $out/home_sdk.py
  '';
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

  # Signs the APKs and uploads them to the Prism server, which the phone
  # updates itself from, or with --settings-only uploads only a device's
  # settings (publish.py).
  android-publish = pkgs.writeShellApplication {
    name = "android-publish";
    runtimeInputs = [ jdk ];
    text = ''
      PATH=${tools}:$PATH
      exec ${pkgs.python3}/bin/python3 -I ${scripts}/publish.py --release ${release} "$@"
    '';
  };

  # Enrolls the phone over USB: installs Prism, makes it the Device Owner and
  # writes its settings (enroll.py); fleet wraps it as prism-phone-enroll.
  phone-enroll = pkgs.writeShellApplication {
    name = "phone-enroll";
    runtimeInputs = [
      jdk
      pkgs.sops
      pkgs.ssh-to-age
    ];
    # The adb already on PATH first: two adb versions kill each other's
    # server, and with it every other adb session on this Mac.
    text = ''
      PATH=${tools}:$PATH:${pkgs.android-tools}/bin
      exec ${pkgs.python3}/bin/python3 -I ${scripts}/enroll.py --release ${release} "$@"
    '';
  };
}
