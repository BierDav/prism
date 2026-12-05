package at.quickme.prism.build.android.natives

import org.jetbrains.amper.plugins.Configurable

@Configurable
interface Settings {
    /** The Rust crate's cargo package (`cargo rustc -p`), in the workspace at the project's root. */
    val crate: String

    /** Its library's name, without `lib` and extension: `rocky_prism_ffi` for librocky_prism_ffi.so. */
    val library: String

    /** The ABIs the APK packages (keep `settings.android.abiFilters` the same). */
    val abis: List<String> get() = listOf("arm64-v8a", "armeabi-v7a")

    /**
     * The ABIs [crate] is built for, some of [abis]: only the devices that load it need it, and each one is a
     * fat-LTO build of minutes.
     */
    val rustAbis: List<String> get() = listOf("arm64-v8a", "armeabi-v7a")

    /**
     * More crates' cdylibs, each as `<directory> <library>`: a crate with a cargo workspace of its own in that
     * directory (relative to the project's root), and its library's name without `lib` and extension. Built like
     * [crate], but for every one of [abis] (libraries every device loads), and never from PRISM_ANDROID_NATIVES_CACHE.
     */
    val crates: List<String> get() = emptyList()

    /** The API level the NDK's clang targets: the app's minSdk. */
    val minSdk: Int get() = 31

    /** The NDK, from the Android SDK the Kotlin Toolchain uses. */
    val ndkVersion: String get() = "29.0.14206865"

    /**
     * Zip archives with lib/<abi>/ libraries (.so) and java/ sources, each as `<sha256> <url>`, fetched once and checked by
     * their SHA-256 (hex).
     */
    val prebuilts: List<String> get() = emptyList()
}
