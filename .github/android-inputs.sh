#!/usr/bin/env bash
# The Overdub plugin checks Kotlin, Java and libraries. It cannot see Rust,
# the APK module, or resources outside the conventional androidMain folder.
set -euo pipefail
git ls-files -s -- Cargo.toml Cargo.lock worker rocky-prism rocky-prism-ffi uniffi-bindgen \
  gradle gradle.properties settings.gradle.kts build.gradle.kts buildSrc libs.versions.toml \
  shared/{bindings,build.gradle.kts} shared/src/at/quickme/prism/shared/Overdub{Key,Tracks}.kt \
  android/{apk,assets,res,live/echo,proguard-rules.pro,build.gradle.kts,src/androidMain/AndroidManifest.xml} \
  android/src/at/quickme/prism/{PrismApplication,ProvisionProvider,Updater,shell/Server,shell/VolumeRepeat}.kt vendor/enriched-markdown \
  overdub-ui/build.gradle.kts overdub-ui/src/{commonMain,androidMain,jvmAndAndroidMain} |
  sha256sum
