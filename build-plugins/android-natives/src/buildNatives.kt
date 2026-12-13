package at.quickme.prism.build.android.natives

import at.quickme.prism.build.support.androidNdk
import at.quickme.prism.build.support.androidTarget
import at.quickme.prism.build.support.cargoTargetDir
import at.quickme.prism.build.support.check16kAligned
import at.quickme.prism.build.support.findTool
import at.quickme.prism.build.support.ndkToolchain
import at.quickme.prism.build.support.output
import at.quickme.prism.build.support.run
import at.quickme.prism.build.support.sha256
import at.quickme.prism.build.support.syncTree
import at.quickme.prism.build.support.deleteTree
import org.jetbrains.amper.plugins.ExecutionAvoidance
import org.jetbrains.amper.plugins.Output
import org.jetbrains.amper.plugins.TaskAction
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.ZipInputStream
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.div
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes

/**
 * Writes [jniLibs] (`<abi>/libNAME.so`) and [javaSources]:
 *
 * - [crate]'s cdylib for each of [rustAbis] (some of [abis]), built by cargo with the workspace's `android` profile (small: opt-level s,
 *   fat LTO, stripped, as the library is stored uncompressed in the APK) and linked by the NDK's clang for 16 KB
 *   pages.
 * - each of [crates] (`<directory> <library>`: a crate with a workspace of its own, in that directory of the
 *   repository) the same way, for every one of [abis], always by cargo: PRISM_ANDROID_NATIVES_CACHE (below) is
 *   [crate]'s alone.
 *   Rust's standard library for each target comes from rustup (`rustup target add`); without rustup it must
 *   already be installed.
 * - every one of [prebuilts] (`<sha256> <url> [<abi>,…]`): downloaded into [downloads] unless it is there with its
 *   hash, its `lib/<abi>/` libraries (an AAR's `jni/<abi>/`) for [abis], or only for the ABIs it names, and its
 *   `java/` sources.
 *
 * It runs on every build that compiles the module: cargo decides what to rebuild, and an output file is only
 * written when it changed, so nothing downstream reruns for an unchanged library.
 *
 * With `PRISM_ANDROID_NATIVES_CACHE` set (CI), that directory holds `<abi>/libNAME.so` from an earlier build of the
 * same Rust sources: when every ABI's library is there it is used and cargo doesn't run, which saves the fat-LTO
 * builds (minutes each); otherwise the libraries cargo builds are put there too. Whoever sets it keys the directory
 * by everything the libraries are built from (.github/workflows/android.yaml).
 */
@TaskAction(executionAvoidance = ExecutionAvoidance.Disabled)
fun buildNatives(
    workspace: String,
    crate: String,
    library: String,
    abis: List<String>,
    rustAbis: List<String>,
    crates: List<String>,
    minSdk: Int,
    ndkVersion: String,
    prebuilts: List<String>,
    @Output downloads: Path,
    @Output jniLibs: Path,
    @Output javaSources: Path,
) {
    val root = Path(workspace)
    val staging = downloads.resolveSibling("staging")
    deleteTree(staging)
    for (prebuilt in prebuilts) {
        val only = prebuilt.trim().split(Regex("\\s+")).getOrNull(2)?.split(',')?.filter { it.isNotEmpty() }
        check(only == null || abis.containsAll(only)) { "prebuilt ABIs $only are not all in abis $abis" }
        unpack(fetch(prebuilt, downloads), staging, only ?: abis)
    }
    check(abis.containsAll(rustAbis)) { "rustAbis $rustAbis are not all in abis $abis" }
    buildRust(root, listOf("-p", crate), library, rustAbis, minSdk, ndkVersion, staging / "lib", cached = true)
    for (extra in crates) {
        val (directory, extraLibrary) = extra.trim().split(Regex("\\s+")).also {
            check(it.size == 2) { "a crate is `<directory> <library>`, not `$extra`" }
        }
        val dir = root.resolve(directory).normalize()
        check(dir.startsWith(root) && (dir / "Cargo.toml").isRegularFile()) { "$directory has no Cargo.toml in $root" }
        buildRust(dir, emptyList(), extraLibrary, abis, minSdk, ndkVersion, staging / "lib", cached = false)
    }
    // Every ABI's directory, even one without a prebuilt, so syncTree has something to compare against.
    abis.forEach { (staging / "lib" / it).createDirectories() }
    (staging / "java").createDirectories()
    syncTree(staging / "lib", jniLibs)
    syncTree(staging / "java", javaSources)
    deleteTree(staging)
}

/**
 * [library]'s cdylib for [abis], built by cargo in [root] (a workspace) for the package [select] picks (none: the
 * workspace's own), into `[into]/<abi>/`. Only a [cached] one is taken from and put into PRISM_ANDROID_NATIVES_CACHE,
 * which CI keys by Rocky's sources.
 */
private fun buildRust(
    root: Path,
    select: List<String>,
    library: String,
    abis: List<String>,
    minSdk: Int,
    ndkVersion: String,
    into: Path,
    cached: Boolean,
) {
    val cache = System.getenv("PRISM_ANDROID_NATIVES_CACHE")?.takeIf { cached && it.isNotBlank() }?.let(::Path)
    val file = "lib$library.so"
    if (cache != null && abis.all { (cache / it / file).isRegularFile() }) {
        for (abi in abis) {
            val copy = into / abi / file
            copy.parent.createDirectories()
            Files.copy(cache / abi / file, copy, StandardCopyOption.REPLACE_EXISTING)
        }
        println("android-natives: $file for ${abis.joinToString()} from $cache")
        return
    }
    val cargo = findTool("cargo") ?: error("cargo is not on PATH: install Rust (rustup.rs)")
    val targets = abis.map(::androidTarget)
    findTool("rustup")?.let { rustup ->
        val installed = output(listOf(rustup, "target", "list", "--installed"), root).lines().toSet()
        val missing = targets.map { it.rust }.filter { it !in installed }
        if (missing.isNotEmpty()) run(listOf(rustup, "target", "add") + missing, root)
    }
    val toolchain = ndkToolchain(androidNdk(ndkVersion))
    val targetDir = cargoTargetDir(cargo, root)
    for (target in targets) {
        val variable = target.rust.replace('-', '_')
        val clang = (toolchain / "bin" / "${target.clang}$minSdk-clang").toString()
        val env = mapOf(
            // Rocky's SQLite is the bundled one, with the preupdate hook it needs.
            "LIBSQLITE3_SYS_USE_PKG_CONFIG" to "0",
            // The NDK's clang compiles the C parts (SQLite, ring) and links.
            "CC_$variable" to clang,
            "AR_$variable" to (toolchain / "bin/llvm-ar").toString(),
            "CARGO_TARGET_${variable.uppercase()}_LINKER" to clang,
            "CARGO_TARGET_${variable.uppercase()}_RUSTFLAGS" to
                "-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384",
            "BINDGEN_EXTRA_CLANG_ARGS_$variable" to "--target=${target.clang}$minSdk --sysroot=${toolchain / "sysroot"}",
        )
        run(
            listOf(cargo, "rustc", "--profile", "android") + select + listOf("--lib", "--crate-type", "cdylib", "--target", target.rust),
            root,
            env,
        )
        val built = targetDir / target.rust / "android" / file
        check(built.isRegularFile()) { "cargo built no $built" }
        check16kAligned(toolchain, built)
        for (dir in listOfNotNull(into, cache)) {
            val copy = dir / target.abi / file
            copy.parent.createDirectories()
            Files.copy(built, copy, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/** The archive `<sha256> <url> [<abi>,…]` in [downloads], fetched first unless it is already there with its hash. */
private fun fetch(prebuilt: String, downloads: Path): Path {
    val (hash, url) = prebuilt.trim().split(Regex("\\s+")).also {
        check(it.size in 2..3 && it[0].matches(Regex("[0-9a-f]{64}"))) { "a prebuilt is `<sha256> <url> [<abi>,…]`, not `$prebuilt`" }
    }
    val file = downloads / "$hash.zip"
    if (file.isRegularFile() && sha256(file.readBytes()) == hash) return file
    downloads.createDirectories()
    println("Downloading $url")
    val partial = downloads / "$hash.zip.part"
    URI(url).toURL().openStream().use { Files.copy(it, partial, StandardCopyOption.REPLACE_EXISTING) }
    val actual = sha256(partial.readBytes())
    check(actual == hash) { "$url has SHA-256 $actual, not $hash" }
    Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING)
    return file
}

/**
 * The archive's lib/<abi>/ (an AAR's jni/<abi>/) for [abis] and its java/ into [staging]; a file in two archives fails
 * the build.
 */
private fun unpack(archive: Path, staging: Path, abis: List<String>) {
    ZipInputStream(Files.newInputStream(archive)).use { zip ->
        generateSequence { zip.nextEntry }.filter { !it.isDirectory }.forEach { entry ->
            val name = entry.name
            check(!name.startsWith("/") && ".." !in name.split('/')) { "$archive: bad entry $name" }
            val parts = name.split('/')
            val library = (parts.first() == "lib" || parts.first() == "jni") && parts.size == 3 && parts[1] in abis &&
                name.endsWith(".so")
            val wanted = library || (parts.first() == "java" && name.endsWith(".java"))
            if (!wanted) return@forEach
            val target = staging / if (library) "lib/${parts[1]}/${parts[2]}" else name
            check(!Files.exists(target)) { "$name is in more than one prebuilt archive" }
            target.parent.createDirectories()
            Files.copy(zip, target)
        }
    }
}
