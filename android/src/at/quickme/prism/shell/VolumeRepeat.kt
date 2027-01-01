package at.quickme.prism.shell

import java.io.File
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * With an accessibility key filter, Android TV sends volume directly to audio
 * before InputDispatcher can start its repeat timer. The service never sees
 * these keys. Observe the physical edges here as uid 2000. Android handles
 * the first step, and our additional presses never feed back into getevent.
 */
internal class VolumeRepeat(private val warn: (String) -> Unit) {
    private var reader: Thread? = null
    private var source: Process? = null

    @Synchronized
    fun enable(on: Boolean) {
        if (on == (reader != null)) return
        if (on) {
            reader = thread(name = "prism-volume", isDaemon = true) { watch() }
        } else {
            reader = null
            source?.destroy()
            source = null
        }
    }

    private fun watch() {
        while (true) {
            val reason = try {
                val input = synchronized(this) {
                    if (reader !== Thread.currentThread()) return
                    ProcessBuilder("getevent", "-l").redirectError(File("/dev/null")).start().also { source = it }
                }
                try {
                    input.inputStream.bufferedReader().useLines { lines ->
                        VolumeKeys(::press).use { keys ->
                            for (line in lines) keys.event(line)
                        }
                    }
                } finally {
                    input.destroy()
                }
                "end of stream"
            } catch (e: IOException) {
                e.message
            }
            synchronized(this) {
                if (reader !== Thread.currentThread()) return
                source = null
            }
            warn("volume input ended ($reason), retrying")
            Thread.sleep(5_000)
        }
    }

    private fun press(code: Int): Boolean = try {
        val key = ProcessBuilder("cmd", "input", "keyevent", code.toString()).start()
        try {
            key.waitFor(1, TimeUnit.SECONDS) && key.exitValue() == 0
        } finally {
            key.destroy()
        }
    } catch (e: IOException) {
        warn("volume step: ${e.message}")
        false
    }
}

/** Only volume directions and cancellation leave the reader. A slow command
 * must not delay reading the release or queue up steps to play afterwards. */
internal class VolumeKeys(private val press: (Int) -> Boolean) : AutoCloseable {
    private val changes = LinkedBlockingQueue<Int>()
    private val timer = thread(name = "prism-volume-repeat", isDaemon = true) {
        try {
            var code = 0
            var steps = 0
            while (true) {
                val change = if (code == 0) changes.take()
                    else changes.poll(if (steps == 0) 400L else 20L, TimeUnit.MILLISECONDS)
                if (change != null) {
                    code = change
                    steps = 0
                } else {
                    // One full volume range at most if the driver loses a release.
                    if (!press(code) || ++steps >= 100) code = 0
                }
            }
        } catch (_: InterruptedException) {
            // The input device stream closed.
        }
    }

    fun event(line: String) {
        when {
            line.startsWith("remove device ") || "SYN_DROPPED" in line -> changes.add(0)
            "EV_KEY" in line -> changes.add(when {
                "KEY_VOLUMEUP " in line && line.trimEnd().endsWith(" DOWN") -> 24
                "KEY_VOLUMEDOWN " in line && line.trimEnd().endsWith(" DOWN") -> 25
                else -> 0
            })
        }
    }

    override fun close() = timer.interrupt()
}
