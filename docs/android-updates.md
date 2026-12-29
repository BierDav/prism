# Android releases

The [Android APK workflow](../.github/workflows/android.yaml) builds one
Android target with the [Overdub Gradle plugin](https://github.com/BierDav/overdub).
The phone, TV, watch and universal APKs share the same Kotlin code. Their
native libraries and assets differ.

## What ships

- At 01:17 UTC every night and on manual runs, Gradle builds a complete
  release APK and saves its matching Overdub manifest and library list.
  The build time in seconds provides a new version code even if the commit
  is unchanged. The first push after enabling Overdub also
  builds an APK because installed versions have no Overdub runtime.
- Each push to `main` first tries a cumulative patch against the current signed
  APK. Devices can skip intermediate patches. Returning to the original
  Kotlin code publishes an empty signed patch to clear the previous one.
- An update is compiled from the whole app, and `overdub publish` keeps only what
  a build needs. So a class that can't be in an update at all blocks every
  update, until its file is in `keep` in `android/build.gradle.kts`.
- If the [native inputs](../.github/android-inputs.sh) differ from the
  published APK or Overdub explicitly refuses the update, the same run
  builds a full APK with a fresh version code. The run summary explains why.
  The APK and native library build in parallel. The next run checks the new
  base after publication. A failed download, compiler error or missing output
  fails the run. Test these decisions with `.github/test-android-update.sh`.
- A publishing pause skips push delivery. Scheduled and manual runs can
  still produce unsigned APKs for enrollment.

The release job uploads the four signed APKs and `overdub-<versionCode>.tar.gz`
(Overdub's manifests and the UniFFI bindings for [live previews](client-updates.md#two-agents-on-one-device))
to the `android-updates` GitHub release before replacing `updates.json`.
Unsigned APKs for enrollment stay on `android-latest`. A patch replaces
`overdub-<versionCode>.ovd` for one native release. A separate signing job
uses the Overdub CLI. The asset label records the workflow run number and the
digest of the unsigned payload. Slower builds cannot overwrite newer ones.
An identical patch keeps its signature and sequence number so it stays
rejected on devices that rolled it back.

## On the device

Prism checks for a patch at startup and in the regular update check. Overdub
verifies the signature, host ID and sequence number, then applies the patch
at the next process start. It rolls back after a failed launch. Background
starts do not count as UI launches. Prism marks a launch successful five
seconds after an activity resumes. A bar above the app says when an update is
ready. Under **Phone**, tap the arrow beside **Updates** to open
[Overdub's page](../overdub-ui/README.md) and [choose a track](client-updates.md#choosing-a-track).
An APK update replaces the native host. Release builds also support
[live previews](client-updates.md#two-agents-on-one-device) from dev servers
registered over adb and selected on the device.
Check logcat under `PrismUpdate` for download and rollback messages.

The `android-release` environment is restricted to `main`. It holds the APK
keystore and password and a separate `OVERDUB_KEY` from `overdub keygen`.
The public key in `shared/` also verifies updates on the [other clients](client-updates.md).
Rotating it requires new native builds. The repository variable `ANDROID_PUBLISH_PAUSED=true` pauses both
signed channels while allowing unsigned native builds.

## Check a change locally

Use a fresh version number for each host. The manifest is kept under
`android/overdub/<versionCode>`, which Git ignores.

```sh
python3 -I android/build.py --overdub --version-code 101
# After changing a Kotlin function in android/src
./gradlew :android:overdubUpdate -Poverdub.mode=patch -Poverdub.release=101
overdub inspect android/build/overdub/patch/android/update.ovd
```

The [Overdub CLI](https://github.com/BierDav/overdub/releases/tag/v0.1.0-beta.6)
must match `gradle/overdub.settings.gradle.kts`. Overdub is experimental.
The signed release APK remains the recovery path.
