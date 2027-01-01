package at.quickme.prism.build.uniffi

import at.quickme.prism.build.support.copyFile
import at.quickme.prism.build.support.cargoTargetDir
import at.quickme.prism.build.support.deleteTree
import at.quickme.prism.build.support.findTool
import at.quickme.prism.build.support.output
import at.quickme.prism.build.support.run
import at.quickme.prism.build.support.syncTree
import at.quickme.prism.build.support.writeIfChanged
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.Path
import kotlin.io.path.div
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val isMac = System.getProperty("os.name").startsWith("Mac")

/**
 * Builds [crate] for this machine with cargo (release) together with the [bindgen], runs the bindgen on the
 * library, and writes:
 *
 * - [commonSources], [jvmSources], [nativeSources]: gobley's commonMain, jvmMain (JNA) and nativeMain;
 * - [jvmResources]: the library under JNA's resource prefix for this machine (`darwin-aarch64/…`), which JNA
 *   unpacks and loads on a JVM;
 * - [defFile]: the cinterop definition of the bindings' C header, and on a Mac the static library next to it,
 *   which cinterop puts into the klib.
 *
 * It runs on every build that needs the bindings: cargo decides what to rebuild, and every output is only written
 * when it changed, so an unchanged crate recompiles nothing downstream.
 *
 * On Linux with `PRISM_UNIFFI_CACHE` set (CI), that directory holds the library and the bindgen from an earlier
 * build of the same Rust sources: when both are there they are used and cargo doesn't run; otherwise the ones cargo
 * builds are put there too. Whoever sets it keys the directory by everything they are built from
 * (.github/workflows/android.yaml).
 *
 * With `PRISM_UNIFFI_BINDINGS` set (scripts/prism-dev.py), the Kotlin for Android comes from that directory and
 * nothing else is written: a live preview runs against the library in the installed app, whatever the Rust here says.
 */
fun generateBindings(
    workspace: String,
    crate: String,
    library: String,
    bindgen: String,
    config: Path,
    linkerOptions: List<String>,
    commonSources: Path,
    jvmSources: Path,
    nativeSources: Path,
    jvmResources: Path,
    defFile: Path,
) {
    System.getenv("PRISM_UNIFFI_BINDINGS")?.takeIf { it.isNotBlank() }?.let(::Path)?.let { released ->
        syncTree(released / "common", commonSources)
        syncTree(released / "jvm", jvmSources)
        return
    }
    val root = Path(workspace)
    val dylibName = if (isMac) "lib$library.dylib" else "lib$library.so"
    // The Mac also needs the static library, so it always builds.
    val cache = System.getenv("PRISM_UNIFFI_CACHE")?.takeIf { it.isNotBlank() && !isMac }?.let(::Path)
    val release = if (cache != null && (cache / dylibName).isRegularFile() && (cache / "uniffi-bindgen").isRegularFile()) {
        println("uniffi: $dylibName and uniffi-bindgen from $cache")
        cache
    } else {
        val cargo = findTool("cargo") ?: error("cargo is not on PATH: install Rust (rustup.rs)")
        // Build SQLite for the target instead of linking a host system library.
        val env = mapOf("LIBSQLITE3_SYS_USE_PKG_CONFIG" to "0")
        run(listOf(cargo, "build", "--release", "-p", crate, "-p", bindgen), root, env)
        val built = cargoTargetDir(cargo, root) / "release"
        check((built / dylibName).isRegularFile()) { "cargo built no ${built / dylibName}: is $crate's crate-type cdylib?" }
        if (cache != null) {
            Files.createDirectories(cache)
            for (name in listOf(dylibName, "uniffi-bindgen")) {
                Files.copy(built / name, cache / name, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            }
        }
        built
    }
    val dylib = release / dylibName

    val generated = defFile.parent.resolveSibling("tmp-bindings")
    deleteTree(generated)
    run(listOf((release / "uniffi-bindgen").toString(), dylib.toString(), generated.toString(), config.toString()), root)
    // The generated code's own warnings, which allWarningsAsErrors would fail on.
    Files.walk(generated).use { files -> files.filter { it.toString().endsWith(".kt") }.toList() }.forEach { file ->
        file.writeText(
            file.readText().replace(
                "@file:Suppress(\"RemoveRedundantBackticks\")\n",
                "@file:Suppress(\"RemoveRedundantBackticks\", \"UNUSED_EXPRESSION\", \"UNUSED_PARAMETER\", " +
                    "\"UNUSED_VARIABLE\", \"NOTHING_TO_INLINE\", \"DEPRECATION\")\n",
            )
        )
    }
    syncTree(generated / "commonMain/kotlin", commonSources)
    syncTree(generated / "jvmMain/kotlin", jvmSources)
    syncTree(generated / "nativeMain/kotlin", nativeSources)

    syncTree(generated.resolve("nativeInterop/cinterop/headers/$library"), defFile.parent / "headers")
    val staticLibrary = defFile.parent / "lib" / "lib$library.a"
    if (isMac && System.getProperty("os.arch") == "aarch64") copyFile(release / "lib$library.a", staticLibrary)
    writeIfChanged(
        defFile,
        """
        package = $library.cinterop
        headers = $library.h
        compilerOpts = -I${defFile.parent / "headers"}
        staticLibraries = lib$library.a
        libraryPaths = ${staticLibrary.parent}
        linkerOpts = ${linkerOptions.joinToString(" ")}
        """.trimIndent().plus("\n").toByteArray(),
    )
    deleteTree(generated)

    val jnaLibrary = jvmResources / jnaResourcePrefix() / dylib.fileName.toString()
    Files.walk(jvmResources.also { Files.createDirectories(it) }).use { files ->
        files.filter { it.isRegularFile() && it != jnaLibrary }.toList()
    }.forEach(Files::delete)
    copyFile(dylib, jnaLibrary)
}

/** JNA's Platform.RESOURCE_PREFIX for this machine. */
private fun jnaResourcePrefix(): String {
    val os = System.getProperty("os.name")
    val arch = when (val a = System.getProperty("os.arch")) {
        "amd64", "x86_64" -> "x86-64"
        else -> a
    }
    return when {
        os.startsWith("Mac") -> "darwin-$arch"
        os.startsWith("Linux") -> "linux-$arch"
        else -> error("No JNA resource prefix for $os")
    }
}
