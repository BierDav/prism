package at.quickme.prism.build.support

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo
import kotlin.io.path.writeBytes

/** Runs [command] in [dir] with [env] added, its output in the build log; fails the task on a non-zero exit. */
fun run(command: List<String>, dir: Path, env: Map<String, String> = emptyMap()) {
    println("$ ${command.joinToString(" ")}")
    val process = ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).apply {
        environment().putAll(env)
    }.start()
    process.inputStream.bufferedReader().forEachLine { println(it) }
    val status = process.waitFor()
    check(status == 0) { "${command.first()} failed (exit $status): ${command.joinToString(" ")}" }
}

/** Like [run], returning the output (stdout only). */
fun output(command: List<String>, dir: Path, env: Map<String, String> = emptyMap()): String {
    val process = ProcessBuilder(command).directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).apply {
        environment().putAll(env)
    }.start()
    val text = process.inputStream.bufferedReader().readText()
    val status = process.waitFor()
    check(status == 0) { "${command.first()} failed (exit $status): ${command.joinToString(" ")}" }
    return text
}

/** [name] on PATH, or in ~/.cargo/bin (rustup's default), or null. */
fun findTool(name: String): String? {
    val dirs = System.getenv("PATH").orEmpty().split(File.pathSeparator) + "${System.getProperty("user.home")}/.cargo/bin"
    return dirs.map { Path(it, name) }.firstOrNull { Files.isExecutable(it) }?.toString()
}

/** Writes [bytes] to [file] unless it already has them, so an unchanged output keeps its timestamp
 *  (the Kotlin Toolchain compares timestamps, and a touched source recompiles its module). */
fun writeIfChanged(file: Path, bytes: ByteArray) {
    if (file.isRegularFile() && file.readBytes().contentEquals(bytes)) return
    file.parent.createDirectories()
    file.writeBytes(bytes)
}

/** Copies every file under [from] to the same place under [to], skipping files that are already the same. */
fun copyTree(from: Path, to: Path) {
    Files.walk(from).use { files ->
        files.filter { it.isRegularFile() }.forEach { writeIfChanged(to.resolve(it.relativeTo(from).toString()), it.readBytes()) }
    }
}

/** Makes [to] hold exactly [from]'s files: changed ones are written, missing ones deleted, the same ones left alone. */
fun syncTree(from: Path, to: Path) {
    copyTree(from, to)
    if (!to.exists()) return
    Files.walk(to).use { files ->
        files.filter { it.isRegularFile() && !from.resolve(it.relativeTo(to).toString()).exists() }.toList()
    }.forEach(Files::delete)
}

/** Copies [from] to [to] unless [to] already has the same bytes. */
fun copyFile(from: Path, to: Path) = writeIfChanged(to, from.readBytes())

fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** Deletes [dir] and everything below it. */
fun deleteTree(dir: Path) {
    if (!dir.exists()) return
    if (dir.isDirectory()) Files.walk(dir).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) } else Files.delete(dir)
}

/** The workspace's target directory, wherever cargo's configuration puts it. */
fun cargoTargetDir(cargo: String, root: Path): Path {
    val metadata = output(listOf(cargo, "metadata", "--format-version", "1", "--no-deps"), root)
    val dir = Regex("\"target_directory\":\"((?:[^\"\\\\]|\\\\.)*)\"").find(metadata)?.groupValues?.get(1)
        ?: error("cargo metadata names no target directory")
    return Path(dir.replace("\\\\", "\\"))
}
