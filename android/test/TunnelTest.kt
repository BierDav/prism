// TCP connections through a pipe between two devices (watch/Tunnel.kt) on a
// plain JVM: a client, both ends, and a server behind them that echoes.
//
//   ./kotlin test -m android (AppTest.kt)

import at.quickme.prism.watch.Pipe
import at.quickme.prism.watch.Tunnel
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")

/** One end of a pipe: a socket stands in for the link. */
private class End(private val s: Socket) : Pipe {
    override val path = "/prism/test"
    @Volatile var closed = false
    override suspend fun input(): InputStream = s.getInputStream()
    override suspend fun output(): OutputStream = s.getOutputStream()
    override suspend fun close() {
        closed = true
        s.close()
    }
}

private fun pipe(): Pair<End, End> = ServerSocket(0, 1, loopback).use { server ->
    val a = Socket(loopback, server.localPort)
    End(a) to End(server.accept())
}

internal fun tunnelChecks() {
    val echo = ServerSocket(0, 4, loopback)
    thread(isDaemon = true) {
        while (true) {
            val s = echo.accept()
            thread(isDaemon = true) { s.use { it.getInputStream().copyTo(it.getOutputStream()) } }
        }
    }
    // Where the client connects, as the cluster's adb or the watch's Rocky does.
    val opened = AtomicInteger()
    val connected = AtomicInteger()
    val ends = ArrayList<End>()
    val near = ServerSocket(0, 4, loopback)
    thread(isDaemon = true) {
        while (true) {
            val s = near.accept()
            thread(isDaemon = true) {
                Tunnel.forward(s) {
                    opened.incrementAndGet()
                    val (mine, theirs) = pipe()
                    synchronized(ends) { ends += listOf(mine, theirs) }
                    thread(isDaemon = true) { Tunnel.connect(theirs, echo.localPort) { connected.incrementAndGet() } }
                    mine
                }
            }
        }
    }

    Socket(loopback, near.localPort).use { Thread.sleep(200) }
    check(opened.get() == 0, "a probe that says nothing doesn't wake the other device")

    val data = ByteArray(300_000) { (it * 31).toByte() }
    Socket(loopback, near.localPort).use { s ->
        thread(isDaemon = true) { s.getOutputStream().write(data) }
        val back = ByteArray(data.size)
        var n = 0
        while (n < back.size) {
            val r = s.getInputStream().read(back, n, back.size - n)
            if (r < 0) break
            n += r
        }
        check(n == data.size && back.contentEquals(data), "what the client says comes back whole through both ends ($n bytes)")
    }
    val until = System.nanoTime() + 5_000_000_000
    while (synchronized(ends) { ends.any { !it.closed } } && System.nanoTime() < until) Thread.sleep(10)
    check(synchronized(ends) { ends.size == 2 && ends.all { it.closed } } && connected.get() == 1, "the client left: both ends of the pipe are closed")

    // No device in range: the client is let go, not left waiting.
    ServerSocket(0, 1, loopback).use { server ->
        val client = Socket(loopback, server.localPort)
        client.getOutputStream().write(1)
        val error = runCatching { Tunnel.forward(server.accept()) { throw IOException("not in range") } }.exceptionOrNull()
        client.soTimeout = 2_000
        check(error?.message == "not in range" && runCatching { client.getInputStream().read() }.getOrDefault(-1) == -1, "no pipe: the client is closed")
        client.close()
    }

    println(if (failed == 0) "all tunnel checks passed" else "$failed tunnel check(s) failed")
    kotlin.check(failed == 0) { "Tunnel: $failed failed" }
}
