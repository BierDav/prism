package at.quickme.prism.build.uniffi

import org.jetbrains.amper.plugins.Configurable

@Configurable
interface Settings {
    /** The UniFFI crate's cargo package (`cargo build -p`), in the workspace at the project's root. */
    val crate: String

    /** Its library's name, without `lib` and extension: `rocky_prism_ffi` for librocky_prism_ffi. */
    val library: String

    /** The cargo package of gobley's bindgen; its binary is `uniffi-bindgen LIBRARY OUT_DIR CONFIG`. */
    val bindgen: String get() = "prism-uniffi-bindgen"

    /** The crate's uniffi.toml, relative to the module. */
    val config: String

    /** What the static library needs from macOS when Kotlin/Native links it (`rustc --print native-static-libs`). */
    val linkerOptions: List<String> get() = listOf("-liconv", "-framework", "CoreFoundation")
}
