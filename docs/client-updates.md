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

At 01:17 UTC the Android, Mac and ARM workflows rebuild native code. Mac and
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
