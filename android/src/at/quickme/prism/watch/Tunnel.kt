// TCP connections between phone and watch, which have no network between
// them: each is carried through a pipe of the link (Link.kt). One side hands
// over a connection it accepted ([Tunnel.forward]), the other connects the
// pipe to a port of its own ([Tunnel.connect]). The cluster's adb to the
// watch runs through it (AdbBridge.kt).
//
// Plain java.net and a Pipe: the tests run it on the JVM (TunnelTest.kt).

package at.quickme.prism.watch

import kotlinx.coroutines.runBlocking
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

internal object Tunnel {
    /** How long an accepted connection may stay silent before it is dropped. */
    private const val FIRST_BYTES_MS = 30_000

    /**
     * Carries [s] through a pipe from [open], until either side ends; blocks
     * as long. The other device is woken only once the client has said
     * something, so a probe that only connects costs it nothing. [opened] runs
     * once the pipe stands.
     */
    fun forward(s: Socket, opened: () -> Unit = {}, open: suspend () -> Pipe) {
        var pipe: Pipe? = null
        try {
            val first = ByteArray(16 * 1024)
            s.soTimeout = FIRST_BYTES_MS
            val n = try {
                s.getInputStream().read(first)
            } catch (e: SocketTimeoutException) {
                -1
            }
            if (n <= 0) return
            s.soTimeout = 0
            s.tcpNoDelay = true
            val (input, output) = runBlocking {
                val p = open()
                pipe = p
                p.input() to p.output()
            }
            opened()
            output.write(first, 0, n)
            output.flush()
            splice(s.getInputStream(), s.getOutputStream(), input, output, s, input, output)
        } finally {
            closeQuietly(s)
            pipe?.let { runBlocking { it.close() } }
        }
    }

    /**
     * The other end: carries [pipe] to [port] on this device's loopback until
     * either side ends; blocks as long. [connected] runs once the port took it.
     */
    fun connect(pipe: Pipe, port: Int, connected: () -> Unit = {}) {
        try {
            val (input, output) = runBlocking { pipe.input() to pipe.output() }
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), 5_000)
                s.tcpNoDelay = true
                connected()
                splice(input, output, s.getInputStream(), s.getOutputStream(), s, input, output)
            }
        } finally {
            runBlocking { pipe.close() }
        }
    }

    /**
     * Copies [aIn] to [bOut] and [bIn] to [aOut] until one side ends, then
     * closes [closing] so the other copy ends too.
     */
    private fun splice(aIn: InputStream, aOut: OutputStream, bIn: InputStream, bOut: OutputStream, vararg closing: Closeable) {
        val back = Thread({
            copy(bIn, aOut)
            closing.forEach(::closeQuietly)
        }, "prism-tunnel").apply { isDaemon = true }
        back.start()
        copy(aIn, bOut)
        closing.forEach(::closeQuietly)
        back.join(5_000)
    }

    private fun copy(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        try {
            while (true) {
                val n = from.read(buffer)
                if (n < 0) break
                to.write(buffer, 0, n)
                to.flush()
            }
        } catch (e: IOException) {
            // The other side closed.
        }
    }

    fun closeQuietly(c: Closeable) {
        try {
            c.close()
        } catch (e: IOException) {
            // Already closed.
        }
    }
}
