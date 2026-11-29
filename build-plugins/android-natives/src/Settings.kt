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
