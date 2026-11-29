package at.quickme.prism.build.support

import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

/**
 * The Android SDK the Kotlin Toolchain uses (ANDROID_HOME, ANDROID_SDK_ROOT, else the platform's default, as its
 * AndroidSdkDetector), and in it NDK [version], which sdkmanager installs when it is missing.
 */
fun androidNdk(version: String): Path {
    val home = System.getProperty("user.home")
    val sdk = System.getenv("ANDROID_HOME")?.let(::Path)
        ?: System.getenv("ANDROID_SDK_ROOT")?.let(::Path)
        ?: if (System.getProperty("os.name").startsWith("Mac")) Path(home, "Library/Android/sdk") else Path(home, "Android/Sdk")
    val ndk = sdk / "ndk" / version
    if (ndk.isDirectory()) return ndk
    val sdkmanager = listOf("cmdline-tools/latest/bin/sdkmanager", "tools/bin/sdkmanager").map { sdk / it }.firstOrNull { it.exists() }
        ?: error(
            "NDK $version is not in $sdk and there is no sdkmanager to install it: install it with Android Studio's " +
                "SDK Manager, or set ANDROID_HOME to an SDK that has it"
        )
    run(listOf(sdkmanager.toString(), "--install", "ndk;$version"), sdk)
    check(ndk.isDirectory()) { "sdkmanager did not install NDK $version into $ndk" }
    return ndk
}

/** The NDK's LLVM toolchain for this machine (prebuilt/<host>; the macOS one is universal). */
fun ndkToolchain(ndk: Path): Path {
    val host = when {
        System.getProperty("os.name").startsWith("Mac") -> "darwin-x86_64"
        System.getProperty("os.name").startsWith("Linux") -> "linux-x86_64"
        else -> error("The NDK's toolchain runs on macOS and Linux, not ${System.getProperty("os.name")}")
    }
    return ndk / "toolchains/llvm/prebuilt" / host
}

/** Rust's target for an Android ABI, and the NDK clang's (armv7 is named differently). */
data class AndroidTarget(val abi: String, val rust: String, val clang: String)

fun androidTarget(abi: String): AndroidTarget = when (abi) {
    "arm64-v8a" -> AndroidTarget(abi, "aarch64-linux-android", "aarch64-linux-android")
    "armeabi-v7a" -> AndroidTarget(abi, "armv7-linux-androideabi", "armv7a-linux-androideabi")
    "x86_64" -> AndroidTarget(abi, "x86_64-linux-android", "x86_64-linux-android")
    "x86" -> AndroidTarget(abi, "i686-linux-android", "i686-linux-android")
    else -> error("Unknown Android ABI $abi")
}

/** Fails unless every LOAD segment of [library] is aligned to 16 KB (Android 15+ devices with 16 KB pages). */
fun check16kAligned(toolchain: Path, library: Path) {
    val segments = output(listOf((toolchain / "bin/llvm-readelf").toString(), "-lW", library.toString()), library.parent)
    val misaligned = segments.lines().map { it.trim().split(Regex("\\s+")) }.filter { it.first() == "LOAD" && it.last() != "0x4000" }
    check(misaligned.isEmpty()) { "$library: a LOAD segment is not 16 KB aligned:\n$segments" }
}
