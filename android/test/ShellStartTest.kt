// How a shell server starts after an update of Prism (core/ShellStart.kt), run
// by a real `sh` with stand-ins for Android's `pm`, `unzip`, `pidof`, `stat` and `log`.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.core.ShellStart
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

private const val PRISM = "at.quickme.prism"

/** The shell user's folder and the commands the script calls; what they did is in [log]. */
private class FakeDevice : AutoCloseable {
    val dir: File = Files.createTempDirectory("shell-start").toFile()
    val bin = File(dir, "bin").apply { mkdir() }
    private val out = File(dir, "log")
    val lock = File(dir, "prism-start.lock")
    val log: List<String> get() = if (out.exists()) out.readLines() else emptyList()

    init {
        installed(true)
        // The starter it "unzips" notes that it ran, and whether the old server still did.
        tool("unzip", "echo \"unzip \$3 \$4\" >> $out; echo '#!/bin/sh'; echo 'echo \"starter, old: \$(cat $dir/old)\" >> $out; echo \"info: prism_shell pid is 4711\"'")
        server(false)
        tool("log", "shift 2; echo \"log \$*\" >> $out")
        locked(0)
        File(dir, "old").writeText("gone")
    }

    fun tool(name: String, script: String) = File(bin, name).run {
        writeText("#!/bin/sh\n$script\n")
        setExecutable(true)
    }

    fun installed(yes: Boolean) = tool("pm", if (yes) "echo package:/data/app/~~x==/$PRISM-y==/base.apk; echo package:/data/app/~~x==/$PRISM-y==/split_a.apk" else "exit 1")

    /** The lock was taken [seconds] ago, as `stat -c %Y` tells it (a Mac's has no -c). */
    fun locked(seconds: Long) = tool("stat", "echo ${System.currentTimeMillis() / 1000 - seconds}")

    fun server(runs: Boolean) = tool("pidof", if (runs) "echo 4711" else "exit 1")

    fun run(script: String): Process = ProcessBuilder("sh", "-c", script).redirectErrorStream(true)
        .apply { environment()["PATH"] = "$bin:" + System.getenv("PATH") }.start()

    override fun close() {
        dir.deleteRecursively()
    }

    fun output(script: String): String = run(script).run {
        val text = inputStream.bufferedReader().readText().trim()
        check(waitFor(20, TimeUnit.SECONDS)) { "the script doesn't end" }
        text
    }
}

internal fun shellStartChecks() {
    // The README's command, which the hosts run (`starter_command` in worker/src/shizuku.rs), is this one.
    val readme = File("shizuku/README.md").readLines().single { it.startsWith("sh -c 'l=") }
    check(readme == "sh -c '" + ShellStart.command(PRISM, "arm64-v8a") + "'") { "the start command and android/shizuku/README.md differ" }
    check("lib/armeabi-v7a/" in ShellStart.command(PRISM, "armeabi-v7a")) { "the watch's 32-bit starter" }
    check('\'' !in ShellStart.command(PRISM, "arm64-v8a")) { "a quote would end the hosts' sh -c '…'" }

    // An update: the successor waits for the old server, then starts the new version's.
    FakeDevice().use { it.run {
        File(dir, "old").writeText("running")
        val old = run("echo \$\$; sleep 1; echo gone > $dir/old")
        val pid = old.inputStream.bufferedReader().readLine().toInt() // Android's Process, which this compiles against, has no pid()
        val began = System.nanoTime()
        output(ShellStart.successor(pid, PRISM, "armeabi-v7a", dir.path))
        val ms = (System.nanoTime() - began) / 1_000_000
        check(
            log == listOf(
                "unzip /data/app/~~x==/$PRISM-y==/base.apk lib/armeabi-v7a/libprism_starter.so",
                "starter, old: gone",
                "log the next server, after an update: info: prism_shell pid is 4711",
            ),
        ) { "after an update: $log" }
        check(ms >= 900) { "it didn't wait for the old server: $ms ms" }
        check(!lock.exists()) { "the lock stays" }
    } }

    // Prism was removed: nothing is started.
    FakeDevice().use { it.run {
        installed(false)
        output(ShellStart.successor(Int.MAX_VALUE, PRISM, "arm64-v8a", dir.path))
        check(log.isEmpty()) { "after a removal: $log" }
    } }

    // A host was faster: its server stays (the starter would kill it), and so does a start under way.
    FakeDevice().use { it.run {
        server(true)
        output(ShellStart.successor(Int.MAX_VALUE, PRISM, "arm64-v8a", dir.path))
        check(log == listOf("log the next server, after an update: running") && !lock.exists()) { "a server runs: $log" }
        server(false)
        lock.mkdir()
        check(output(ShellStart.command(PRISM, "arm64-v8a", dir.path)) == "busy" && lock.exists()) { "another start is under way" }
        locked(130)
        check(output(ShellStart.command(PRISM, "arm64-v8a", dir.path)) == "info: prism_shell pid is 4711" && !lock.exists()) { "a stale lock" }
    } }
    println("all shell start checks passed")
}
