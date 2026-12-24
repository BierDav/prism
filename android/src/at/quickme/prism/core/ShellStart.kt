// How the shell server (shell/Server.kt) starts: the command the dev hosts run
// over adb (android/shizuku/README.md, "Start"; `starter_command` in
// worker/src/shizuku.rs), and the same one run by a server whose APK an update
// replaced, so that the new version's server needs no host, no adb and no Wi-Fi.
//
// Plain JVM, so android/test/ShellStartTest.kt can run both against stand-ins
// for `pm`, `unzip` and `pidof`.

package at.quickme.prism.core

object ShellStart {
    /** Where the starter and its lock go: the shell user's own folder. */
    const val DIR = "/data/local/tmp"

    /** How long a successor waits for the old server to end, in tenths of a second. */
    private const val OLD_ENDS = 100

    /**
     * The hosts' command, without its `sh -c '…'`: takes the lock, so that of
     * several that start at once one runs the starter, and prints `running`
     * or `busy` when there is nothing to do.
     */
    fun command(pkg: String, abi: String, dir: String = DIR): String {
        val lib = if (abi.startsWith("armeabi")) "armeabi-v7a" else "arm64-v8a"
        return "l=$dir/prism-start.lock; " +
            "if ! mkdir \"\$l\" 2>/dev/null; then " +
            "if [ \$(( \$(date +%s) - \$(stat -c %Y \"\$l\" 2>/dev/null || echo 0) )) -lt 120 ]; then echo busy; exit 0; fi; " +
            "rmdir \"\$l\"; mkdir \"\$l\" || exit 1; " +
            "fi; " +
            "if pidof prism_shell >/dev/null; then rmdir \"\$l\"; echo running; exit 0; fi; " +
            "p=\$(pm path $pkg | sed -n \"s/^package:\\(.*\\/base\\.apk\\)\$/\\1/p\"); " +
            "unzip -o -p \"\$p\" lib/$lib/libprism_starter.so > $dir/libprism_starter.so " +
            "&& chmod 700 $dir/libprism_starter.so " +
            "&& $dir/libprism_starter.so; r=\$?; rmdir \"\$l\"; exit \$r"
    }

    /**
     * What a server with the process id [pid] leaves running when its APK is
     * gone: waits until that server has ended ([command] would find it
     * `running`), then starts the new version's. Nothing when Prism was
     * removed. Its last line goes to the log.
     */
    fun successor(pid: Int, pkg: String, abi: String, dir: String = DIR): String =
        "i=0; while kill -0 $pid 2>/dev/null && [ \$i -lt $OLD_ENDS ]; do i=\$((i+1)); sleep 0.1; done; " +
            "if [ -z \"\$(pm path $pkg)\" ]; then exit 0; fi; " +
            "o=\$( (${command(pkg, abi, dir)}) 2>&1 | tail -n 1); " +
            "log -t PrismShell \"the next server, after an update: \$o\""
}
