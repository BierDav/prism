# Prism client updates

Overdub signs a cumulative update for each native build. A compatible push to
`main` changes the Kotlin functions in the table. The client checks at startup
and every six hours, verifies the signature, host and sequence, then applies
the patch at the next process start. Overdub can roll back a failed launch.
The app stays usable without GitHub.

| Client | Kotlin in an update | Native delivery |
| --- | --- | --- |
| Android phone, TV, watch, universal | `:android` and `:shared` | [Signed APKs](android-updates.md) |
| Apple Silicon Mac | `:macos` and `:shared` | Fleet signs and installs the menu bar app |
| Samsung Tizen TV | NetBird reconnect decisions and status in [Device.kt](../embedded/app/Device.kt) | [Samsung-signed TPK](tizen-tv.md) |
| Kindle | Alert order and machine percentages from [Display.kt](../shared/src/at/quickme/prism/shared/Display.kt) | [KOReader plugin and daemon](ereader.md) |

## Releases

At 01:17 UTC the Android, Mac and ARM workflows rebuild native code. Android also
builds an APK when a push cannot ship as a patch. Mac and
ARM builds also run when their inputs change. Rocky, the generated
UniFFI bindings, [Overdub's own page](../overdub-ui/README.md), the Tizen launcher and the Rust and Lua parts of the reader
need native delivery. The watch checks while charging. The Mac app runs for
weeks, so it shows a bar when an update is ready. By default Prism restarts
after five minutes without input, with the popout closed and no call, ringing
alert, Ferry download or live preview. Turn off **Restart for updates** under **Updates**
to restart manually instead.

[Mac programs](../.github/workflows/mac-programs.yaml) and
[Tizen and Kindle libraries](../.github/workflows/embedded.yaml) publish
content-addressed archives in `host-programs`. The hashes in
[host-programs.json](../host-programs.json) tie each binary to the Overdub
manifests that produced it. The ARM archive includes the matching DotKt
compiler package. The workflow's `native-clients` artifact contains the
unsigned TPK and the reader's daemon and KOReader plugin. The first release on each device needs a native install.
Samsung still requires the TV's certificate profile to install a TPK. The
Kindle needs the updated plugin directory copied while awake. Publishing
libraries alone does not replace either installation.

On each push, [Client updates](../.github/workflows/client-updates.yaml)
checks the pinned archives and builds a patch per host. The
[signing script](../.github/sign-update.sh) uses the main-only
`android-release` environment and `OVERDUB_KEY`. Only the public key goes in
[OverdubKey.kt](../shared/src/at/quickme/prism/shared/OverdubKey.kt).
Mac and ARM clients get `mac-<host>.ovd` and `arm-<host>.ovd` from the
`overdub` release. The two ARM calling conventions run the same Kotlin host.
Android keeps its versioned assets in `android-updates`. The ARM archive retains the manifests of
previously published builds. Each push produces cumulative patches for those
hosts as well, so sideloaded devices can skip nightly installs.

## Choosing a track

Open **Phone → Updates** on Android or **… → Updates** on the Mac.
**Main** runs the installed app with its usual signed updates. The picker
lists alternative tracks from the assets of the corresponding GitHub
release. Today CI publishes only Main. A publisher can add these assets
for a compatible build.

| Release | Main | Example preview |
| --- | --- | --- |
| `android-updates` | `overdub-<versionCode>.ovd` | `overdub-<versionCode>-pr-42.ovd` |
| `overdub` | `mac-<host>.ovd` | `mac-<host>-pr-42.ovd` |

A track name has 1–48 lowercase letters, digits or hyphens, beginning
with a letter or digit. The picker displays `pr-42` as **PR #42**.
Selecting a track downloads the file from the fixed release path and checks
its signature, host and sequence. A removed, invalid or incompatible update
leaves the current choice in place. Select the track again to fetch a new
revision. Only changes that Overdub can switch while running are eligible.
**Back to Main** or ending the process leaves the preview. Main keeps its
own pending update and rollback history.

### Two agents on one device

Release and debug builds both support live previews. Keep the signed app
installed. In each checkout, start a server with access to the device.
On Android the launcher downloads what CI kept of the installed version and
compares the checkout with that, so neither the app nor Rocky is built first.
After Prism updates itself on the device, start the launcher again. CI keeps
the last two versions. For any other build, and on a Mac, the launcher
prepares a local reference build.

```sh
# In the first checkout
scripts/prism-dev.py --serial david-pixel --name voice-tuning
# In the second checkout
scripts/prism-dev.py --serial david-pixel --name focus-mode
```

With a single adb device, omit `--serial`. The launcher starts the pinned
Overdub CLI and registers its public key through Prism's provisioning
provider. The provider checks Android's calling UID and accepts only the
adb shell or root. The provider itself ships in the native APK. No link,
network message or build-time key registers a server. Registration is
idempotent and keeps the current selection.

Choose a checkout under **Dev servers**. Overdub authenticates it with the
registered key. After registration the connection can also use the network.
The key belongs to a checkout. Launching two servers in the same checkout
would reuse the same key and port. One app follows one checkout at a
time. Take a snapshot before switching to keep a particular revision
available while both agents continue editing.

Overdub's [parallel scenes](https://github.com/BierDav/overdub/blob/ba6712425179193f8ac70ba80f86fa7c83b825eb/docs/agent-tools.md)
run separate desktop fixtures. The picker controls the app on the device.

On a Mac run `scripts/prism-dev.py --mac --name voice-tuning`. The installed
app imports keys from the owner's private Prism application support directory.
A selected server can run code with the app's permissions. Return to Main
and use × to forget it and its snapshots. Registration lasts until removed.
Every process starts on Main. Live changes and snapshots stay in memory,
separate from signed updates on disk.

## Local checks

With Xcode, Rust and JDK 21 on a Mac, build a release, edit a shared function,
then build an update against that release. Use a fresh release name for each
new host.

```sh
./gradlew -Pprism.target=macosArm64 -Poverdub.release=local :macos:overdubReleaseMacosArm64 :macos:linkReleaseExecutableMacosArm64
PROGRAM="$PWD/macos/build/bin/macosArm64/releaseExecutable/Prism.kexe" BUILD_ONLY=1 bash macos/install.sh "$PWD/build/manual"
./gradlew -Pprism.target=macosArm64 -Poverdub.release=local -Poverdub.mode=patch :macos:overdubUpdateMacosArm64
```

On x86-64 Linux, use the toolchain in the ARM workflow. Run
`embedded/build.sh`, edit Kotlin, then run `embedded/build.sh patch`.
The first command cross-compiles with Quay's Tizen NativeAOT pack and a
Debian armhf sysroot, then calls the exported functions under QEMU for both
ABIs. The second writes `embedded/build/updates/arm-<host>.ovd` for each compatible host. The first
command's archive contains the native libraries to ship. The patch build's
assembly is only a compiler output.
