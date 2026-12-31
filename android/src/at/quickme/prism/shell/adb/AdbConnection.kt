// One authenticated host on the NetBird adb endpoint (AdbEndpoint.kt), after
// TLS: adb's streams (OPEN, OKAY, WRTE, CLSE) without delayed acks, as adbd
// runs them. Each stream may have one WRTE in flight each way: we send the
// next only after the host's OKAY, and we OKAY the host's only once the
// service took it, so a slow service holds back only its own stream. A host
// that sends a second WRTE before our OKAY, or anything but stream packets,
// breaks the protocol and loses the connection.

package at.quickme.prism.shell.adb

import at.quickme.prism.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class AdbConnection(
    private val socket: Socket,
    hello: AdbHello,
    val peer: String,
    val key: AdbKey,
    private val banner: String,
) : Closeable {
    companion object {
        private const val TAG = "PrismAdb"

        /** Streams open at once per connection (shells, syncs, forwarded sockets). */
        const val MAX_STREAMS = 64
    }

    /** The largest payload we send: the host's maximum and ours. */
    val maxOut: Int = hello.maxData
    private val input = BufferedInputStream(socket.getInputStream(), 64 * 1024)
    private val output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
    private val writeLock = Any()
    private val streams = HashMap<Int, AdbStream>() // guarded by itself
    private var nextId = 1 // guarded by streams
    @Volatile var closed = false
        private set
    val reverse = AdbReverse(this)

    /** Reads packets until the host leaves or breaks the protocol. */
    fun run() {
        try {
            send(AdbPacket(AdbWire.A_CNXN, AdbWire.VERSION, AdbWire.MAX_PAYLOAD, (banner + "\u0000").toByteArray()))
            while (!closed) handle(AdbWire.read(input, AdbWire.MAX_PAYLOAD))
        } catch (e: AdbProtocolException) {
            Log.w(TAG, "$peer broke the protocol: ${e.message}")
        } catch (e: IOException) {
            if (!closed) Log.i(TAG, "$peer: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            close()
        }
    }

    private fun handle(p: AdbPacket) {
        when (p.command) {
            AdbWire.A_OPEN -> {
                if (p.arg0 == 0 || p.arg1 != 0) throw AdbProtocolException("OPEN(${p.arg0}, ${p.arg1})")
                val service = AdbService.parse(AdbWire.text(p.data))
                val stream = register(p.arg0, writable = true)
                if (stream == null) {
                    Log.w(TAG, "$peer: more than $MAX_STREAMS streams; refused one")
                    send(AdbPacket(AdbWire.A_CLSE, 0, p.arg0))
                    return
                }
                val run = try {
                    AdbServices.open(this, stream, service)
                } catch (e: Exception) {
                    Log.w(TAG, "$peer: ${AdbServices.describe(service)}: ${e.message}")
                    null
                }
                if (run == null) {
                    stream.drop()
                    send(AdbPacket(AdbWire.A_CLSE, 0, p.arg0))
                    return
                }
                send(AdbPacket(AdbWire.A_OKAY, stream.id, p.arg0))
                AdbServices.thread("adb-" + stream.id) {
                    try {
                        run()
                    } catch (e: Exception) {
                        if (!stream.closed) Log.w(TAG, "$peer: ${AdbServices.describe(service)}: $e")
                    } finally {
                        stream.close()
                    }
                }
            }
            AdbWire.A_OKAY -> {
                if (p.data.isNotEmpty() || p.arg0 == 0) throw AdbProtocolException("OKAY(${p.arg0}, ${p.arg1})")
                val s = stream(p.arg1) ?: return // closed meanwhile
                if (!s.okay(p.arg0)) throw AdbProtocolException("OKAY for stream ${p.arg1} from ${p.arg0}")
            }
            AdbWire.A_WRTE -> {
                if (p.arg0 == 0 || p.data.isEmpty()) throw AdbProtocolException("WRTE(${p.arg0}, ${p.arg1}, ${p.data.size})")
                val s = stream(p.arg1) ?: return // closed meanwhile: our CLSE is on its way
                if (!s.deliver(p.arg0, p.data)) throw AdbProtocolException("WRTE to stream ${p.arg1} before our OKAY")
            }
            AdbWire.A_CLSE -> {
                if (p.data.isNotEmpty()) throw AdbProtocolException("CLSE with data")
                val s = stream(p.arg1) ?: return
                if (p.arg0 == 0 || p.arg0 == s.remote) s.remoteClosed()
            }
            else -> throw AdbProtocolException("${AdbWire.name(p.command)} after the handshake")
        }
    }

    private fun stream(id: Int): AdbStream? = synchronized(streams) { streams[id] }

    /** A new stream; [remote] 0 for one we open (a reverse forward). Null when there are too many. */
    fun register(remote: Int, writable: Boolean): AdbStream? = synchronized(streams) {
        if (closed || streams.size >= MAX_STREAMS) return null
        while (nextId == 0 || streams.containsKey(nextId)) nextId++
        val s = AdbStream(this, nextId++, remote, writable)
        streams[s.id] = s
        s
    }

    fun unregister(id: Int) {
        synchronized(streams) { streams.remove(id) }
    }

    fun send(p: AdbPacket) {
        val bytes = AdbWire.encode(p)
        try {
            synchronized(writeLock) {
                output.write(bytes)
                output.flush()
            }
        } catch (e: IOException) {
            close()
            throw e
        }
    }

    /** Sends, ignoring a connection that just ended (for CLSE and OKAY from service threads). */
    fun sendQuietly(p: AdbPacket) {
        try {
            if (!closed) send(p)
        } catch (e: IOException) {
            // The connection is gone; close() ends every stream.
        }
    }

    override fun close() {
        val all = synchronized(streams) {
            if (closed) return
            closed = true
            ArrayList(streams.values).also { streams.clear() }
        }
        try {
            socket.close()
        } catch (e: IOException) {
            // Closed already.
        }
        reverse.closeAll()
        for (s in all) s.remoteClosed()
        Log.i(TAG, "$peer disconnected")
    }
}

/** One adb stream: the service's ends of it are [input] and [output]. */
internal class AdbStream(private val conn: AdbConnection, val id: Int, @Volatile var remote: Int, writable: Boolean) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var canWrite = writable // guarded by lock
    private var inbound: ByteArray? = null // guarded by lock
    private var unacked = false // guarded by lock: we took a WRTE and owe its OKAY
    @Volatile var closed = false
        private set
    private val cleanups = ArrayList<Closeable>() // guarded by lock

    /** Closed with the stream, from either side: what a service blocks on (a process's pipes, a socket). */
    fun onClose(c: Closeable) {
        val now = lock.withLock {
            if (!closed) cleanups.add(c)
            closed
        }
        if (now) closeQuietly(c)
    }

    /** The host's OKAY: the next WRTE may go; for a stream we opened, it also names the host's end. */
    fun okay(from: Int): Boolean = lock.withLock {
        if (remote == 0) remote = from else if (from != remote) return false
        canWrite = true
        changed.signalAll()
        true
    }

    /** The host's WRTE; false if it broke the one-in-flight rule. */
    fun deliver(from: Int, data: ByteArray): Boolean = lock.withLock {
        if (from != remote || inbound != null || unacked) return false
        inbound = data
        changed.signalAll()
        true
    }

    /** The next data from the host, null once the stream closed; acknowledges the one before. */
    fun read(): ByteArray? {
        val ack = lock.withLock {
            val owe = unacked
            unacked = false
            owe
        }
        if (ack) conn.sendQuietly(AdbPacket(AdbWire.A_OKAY, id, remote))
        lock.withLock {
            while (inbound == null && !closed) changed.await()
            val data = inbound ?: return null
            inbound = null
            unacked = true
            return data
        }
    }

    /** Sends to the host in packets of at most the connection's maximum, each after the previous one's OKAY. */
    fun write(b: ByteArray, off: Int, len: Int) {
        var at = off
        val end = off + len
        while (at < end) {
            val n = minOf(conn.maxOut, end - at)
            lock.withLock {
                while (!canWrite && !closed) changed.await()
                if (closed) throw IOException("stream closed")
                canWrite = false
            }
            conn.send(AdbPacket(AdbWire.A_WRTE, id, remote, b.copyOfRange(at, at + n)))
            at += n
        }
    }

    /** Waits for the host to accept a stream we opened; false if it refused or the time ran out. */
    fun awaitOpen(timeoutMs: Long): Boolean = lock.withLock {
        val until = System.currentTimeMillis() + timeoutMs
        while (remote == 0 && !closed) {
            val left = until - System.currentTimeMillis()
            if (left <= 0) break
            changed.await(left, TimeUnit.MILLISECONDS)
        }
        remote != 0 && !closed
    }

    /** We end it: CLSE to the host. */
    fun close() {
        val r = end() ?: return
        if (r != 0) conn.sendQuietly(AdbPacket(AdbWire.A_CLSE, id, r))
    }

    /** The host ended it (or the connection did): no CLSE back. */
    fun remoteClosed() {
        end()
    }

    /** Registered but never used (a refused OPEN). */
    fun drop() {
        end()
    }

    /** Closes once; returns the host's id the first time, null after. */
    private fun end(): Int? {
        val todo = lock.withLock {
            if (closed) return null
            closed = true
            changed.signalAll()
            ArrayList(cleanups).also { cleanups.clear() }
        }
        conn.unregister(id)
        todo.forEach(::closeQuietly)
        return remote
    }

    val input: InputStream = object : InputStream() {
        private var buf: ByteArray? = null
        private var pos = 0

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            var cur = buf
            while (cur == null || pos >= cur.size) {
                cur = this@AdbStream.read() ?: return -1
                buf = cur
                pos = 0
            }
            val n = minOf(len, cur.size - pos)
            System.arraycopy(cur, pos, b, off, n)
            pos += n
            return n
        }
    }

    val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) = this@AdbStream.write(b, off, len)
    }
}

internal fun closeQuietly(c: Closeable?) {
    try {
        c?.close()
    } catch (e: Exception) {
        // Closed already, or the other side is gone.
    }
}
