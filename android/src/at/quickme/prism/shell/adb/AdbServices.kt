// The services of the NetBird adb endpoint (AdbEndpoint.kt), as adbd runs
// them for the shell user: shell (v1 and shell_v2, with a PTY or raw), exec,
// sync, forward to the phone's sockets, and reverse. Everything runs as this
// process does (uid 2000, u:r:shell:s0), in "/", with adbd's environment
// variables, in a session of its own (toybox setsid) that a closed stream
// hangs up. Not offered: jdwp, abb, root, remount, reboot, sideload,
// incremental install and the rest; their OPENs are refused.

package at.quickme.prism.shell.adb

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import at.quickme.prism.Log
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal object AdbServices {
    private const val TAG = "PrismAdb"
    private const val SH = "/system/bin/sh"
    private const val SETSID = "/system/bin/setsid"
    private const val STTY = "/system/bin/stty"
    private const val BUFFER = 64 * 1024

    fun describe(s: AdbService): String = when (s) {
        is AdbService.Shell -> "shell" + (if (s.v2) " v2" else "") + (if (s.pty) " pty" else " raw")
        is AdbService.Exec -> "exec"
        AdbService.Sync -> "sync"
        is AdbService.Forward -> "forward to " + s.target.text
        is AdbService.Reverse -> "reverse"
        is AdbService.Unsupported -> "unsupported service " + s.name
    }

    fun thread(name: String, body: () -> Unit): Thread =
        Thread(body, name).apply {
            isDaemon = true
            start()
        }

    /**
     * Opens [service] on [stream]: what then runs on the stream's own thread
     * (after our OKAY), or null to refuse it (CLSE). Throws if it can't start.
     */
    fun open(conn: AdbConnection, stream: AdbStream, service: AdbService): (() -> Unit)? = when (service) {
        is AdbService.Shell -> if (service.pty) pty(stream, service) else raw(stream, service.command, service.term, service.v2)
        is AdbService.Exec -> raw(stream, service.command, null, false)
        AdbService.Sync -> {
            { AdbSync(stream, conn.maxOut).run() }
        }
        is AdbService.Forward -> forward(stream, service.target)
        is AdbService.Reverse -> {
            { conn.reverse.handle(stream, service) }
        }
        is AdbService.Unsupported -> {
            Log.i(TAG, "${conn.peer}: refused ${describe(service)}")
            null
        }
    }

    // --- Processes ---

    private fun spawn(argv: List<String>, term: String?, mergeStderr: Boolean): Process {
        val pb = ProcessBuilder(argv).directory(File("/")).redirectErrorStream(mergeStderr)
        val env = pb.environment()
        env.remove("CLASSPATH")
        env["HOME"] = "/"
        env["LOGNAME"] = "shell"
        env["USER"] = "shell"
        env["SHELL"] = SH
        env["TMPDIR"] = "/data/local/tmp"
        if (term != null) env["TERM"] = term else env.remove("TERM")
        return pb.start()
    }

    /** The shell's argv for [command]: an interactive shell when empty. */
    private fun shellArgv(command: String) = if (command.isEmpty()) listOf(SH, "-") else listOf(SH, "-c", command)

    private fun pid(p: Process): Int = try {
        p.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(p)
    } catch (e: Exception) {
        0
    }

    /**
     * The stream closed: after [graceS] seconds (a command still reading
     * what the host sent, as `adb exec-in`), SIGHUP to the process's session
     * (its own group), and SIGKILL if it lingers 3 s more.
     */
    private fun hangup(p: Process, graceS: Long = 0) {
        val pid = pid(p)
        if (pid <= 1 || !p.isAlive) return
        thread("adb-hangup") {
            try {
                if (graceS > 0 && p.waitFor(graceS, TimeUnit.SECONDS)) return@thread
                Os.kill(-pid, OsConstants.SIGHUP)
                if (!p.waitFor(3, TimeUnit.SECONDS)) Os.kill(-pid, OsConstants.SIGKILL)
            } catch (e: Exception) {
                // Gone already.
            }
        }
    }

    /** Raw: pipes, stderr apart only with shell_v2. exec and shell v1 merge it into stdout and report no exit status. */
    private fun raw(stream: AdbStream, command: String, term: String?, v2: Boolean): () -> Unit {
        val p = spawn(listOf(SETSID) + shellArgv(command), term, mergeStderr = !v2)
        stream.onClose(Closeable {
            closeQuietly(p.outputStream) // EOF on stdin
            hangup(p, graceS = 3)
        })
        return {
            val stdin = p.outputStream
            if (v2) {
                val frames = Frames(stream)
                val outs = listOf(
                    thread("adb-stdout") { frames.copy(ShellFrames.STDOUT, p.inputStream) },
                    thread("adb-stderr") { frames.copy(ShellFrames.STDERR, p.errorStream) },
                )
                thread("adb-exit") {
                    outs.forEach { it.join() }
                    val code = p.waitFor()
                    frames.exit(code)
                    stream.close()
                }
                frames.pump(stdin, closeStdin = { closeQuietly(stdin) }, window = { _, _ -> })
            } else {
                thread("adb-stdout") {
                    copy(p.inputStream, stream.output)
                    p.waitFor()
                    stream.close()
                }
                pumpRaw(stream, stdin)
            }
        }
    }

    /** A PTY: the shell's controlling terminal (setsid -c), as adbd's `adb shell` without a command or with -t. */
    private fun pty(stream: AdbStream, s: AdbService.Shell): () -> Unit {
        val (master, pts) = Pty.open()
        val closeMaster = Pty.closer(master)
        val p = try {
            // The PTY's slave is opened by the child, not here: this process
            // leads its own session and would take it as its terminal.
            val script = "exec 0<>\"\$0\" 1>&0 2>&0 || exit 126\n" +
                (if (s.v2) "" else "$STTY raw -echo\n") + // adbd's raw mode for the old protocol
                "exec $SETSID -c \"\$@\""
            spawn(listOf(SH, "-c", script, pts) + shellArgv(s.command), s.term, mergeStderr = true)
        } catch (e: IOException) {
            closeMaster.close()
            throw e
        }
        closeQuietly(p.outputStream)
        closeQuietly(p.inputStream)
        stream.onClose(Closeable {
            closeMaster.close() // the session's terminal hangs up: SIGHUP
            hangup(p)
        })
        val fromPty = FileInputStream(master)
        val toPty = FileOutputStream(master)
        return {
            if (s.v2) {
                val frames = Frames(stream)
                thread("adb-pty") {
                    frames.copy(ShellFrames.STDOUT, fromPty)
                    val code = p.waitFor()
                    frames.exit(code)
                    stream.close()
                }
                frames.pump(toPty, closeStdin = {}, window = { rows, cols -> Pty.resize(pts, rows, cols) })
            } else {
                thread("adb-pty") {
                    copy(fromPty, stream.output)
                    p.waitFor()
                    stream.close()
                }
                pumpRaw(stream, toPty)
            }
        }
    }

    /** The host's data into [sink] until the stream closes; after a broken sink the rest is dropped. */
    private fun pumpRaw(stream: AdbStream, sink: OutputStream) {
        var ok = true
        while (true) {
            val data = stream.read() ?: break
            if (!ok) continue
            try {
                sink.write(data)
                sink.flush()
            } catch (e: IOException) {
                ok = false
            }
        }
        closeQuietly(sink)
    }

    /** Copies until EOF or an error (a PTY reports its end as EIO). */
    private fun copy(from: InputStream, to: OutputStream) {
        val buf = ByteArray(BUFFER)
        try {
            while (true) {
                val n = from.read(buf)
                if (n < 0) break
                if (n > 0) to.write(buf, 0, n)
            }
        } catch (e: IOException) {
            // EOF, EIO or the stream closed.
        }
    }

    /** shell_v2's frames on a stream. */
    private class Frames(private val stream: AdbStream) {
        private val lock = Any()

        fun send(id: Int, b: ByteArray, n: Int) {
            val frame = ShellFrames.header(id, n) + b.copyOf(n)
            synchronized(lock) { stream.write(frame, 0, frame.size) }
        }

        fun copy(id: Int, from: InputStream) {
            val buf = ByteArray(BUFFER)
            try {
                while (true) {
                    val n = from.read(buf)
                    if (n < 0) break
                    if (n > 0) send(id, buf, n)
                }
            } catch (e: IOException) {
                // EOF, EIO or the stream closed.
            }
        }

        fun exit(code: Int) {
            try {
                send(ShellFrames.EXIT, byteArrayOf(code.toByte()), 1)
            } catch (e: IOException) {
                // The host left.
            }
        }

        /** The host's frames: stdin into [stdin], close-stdin, window sizes; until the stream closes. */
        fun pump(stdin: OutputStream, closeStdin: () -> Unit, window: (Int, Int) -> Unit) {
            val input = stream.input
            var ok = true
            val buf = ByteArray(BUFFER)
            try {
                while (true) {
                    val (id, length) = ShellFrames.next(input) ?: break
                    when (id) {
                        ShellFrames.STDIN -> {
                            var left = length
                            while (left > 0) {
                                val n = input.read(buf, 0, minOf(left, buf.size))
                                if (n < 0) throw AdbProtocolException("stream ended inside a frame")
                                left -= n
                                if (!ok) continue
                                try {
                                    stdin.write(buf, 0, n)
                                    stdin.flush()
                                } catch (e: IOException) {
                                    ok = false
                                }
                            }
                        }
                        ShellFrames.CLOSE_STDIN -> {
                            AdbWire.readFully(input, buf, 0, length)
                            closeStdin()
                        }
                        ShellFrames.WINDOW_SIZE -> {
                            AdbWire.readFully(input, buf, 0, length)
                            ShellFrames.windowSize(String(buf, 0, length, Charsets.US_ASCII))?.let { (r, c) -> window(r, c) }
                        }
                    }
                }
            } finally {
                closeQuietly(stdin)
            }
        }
    }

    // --- forward: a stream to one of the phone's sockets ---

    private fun forward(stream: AdbStream, target: AdbSocketSpec): () -> Unit {
        val (input, output, close) = connect(target)
        stream.onClose(close)
        return { splice(stream, input, output, close) }
    }

    /** Opens a phone-side socket: TCP on loopback only, or a Unix socket. */
    private fun connect(target: AdbSocketSpec): Triple<InputStream, OutputStream, Closeable> = when (target) {
        is AdbSocketSpec.Tcp -> {
            var last: IOException? = null
            var sock: Socket? = null
            for (a in listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), InetAddress.getByName("::1"))) {
                val s = Socket()
                try {
                    s.connect(InetSocketAddress(a, target.port), 5_000)
                    sock = s
                    break
                } catch (e: IOException) {
                    closeQuietly(s)
                    last = e
                }
            }
            val s = sock ?: throw last ?: IOException("connect")
            s.tcpNoDelay = true
            Triple(s.getInputStream(), s.getOutputStream(), s)
        }
        is AdbSocketSpec.Local -> {
            val ns = when (target.namespace) {
                "localabstract" -> LocalSocketAddress.Namespace.ABSTRACT
                "localreserved" -> LocalSocketAddress.Namespace.RESERVED
                else -> LocalSocketAddress.Namespace.FILESYSTEM
            }
            val s = LocalSocket()
            try {
                s.connect(LocalSocketAddress(target.name, ns))
            } catch (e: IOException) {
                closeQuietly(s)
                throw e
            }
            Triple(s.inputStream, s.outputStream, s)
        }
    }

    /** Copies both ways between a stream and a socket until either ends. */
    fun splice(stream: AdbStream, input: InputStream, output: OutputStream, close: Closeable) {
        thread("adb-splice") {
            copy(input, stream.output)
            stream.close()
        }
        try {
            while (true) {
                val data = stream.read() ?: break
                output.write(data)
                output.flush()
            }
        } catch (e: IOException) {
            // The socket closed.
        } finally {
            closeQuietly(close)
        }
    }

    /** Opens [spec] on the phone for a reverse forward; the bound TCP port, or 0, with the listener. */
    fun listen(spec: AdbSocketSpec): Pair<Int, Closeable> = when (spec) {
        is AdbSocketSpec.Tcp -> {
            // Loopback only (adbd listens on every interface): a reverse
            // forward must not open the cluster to the phone's networks.
            val s = ServerSocket()
            try {
                s.reuseAddress = true
                s.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), spec.port), 16)
            } catch (e: IOException) {
                closeQuietly(s)
                throw e
            }
            s.localPort to s
        }
        is AdbSocketSpec.Local -> 0 to LocalServerSocket(spec.name)
    }

    /** The next connection to a reverse listener, as (input, output, close); throws once it is closed. */
    fun accept(listener: Closeable): Triple<InputStream, OutputStream, Closeable> = when (listener) {
        is ServerSocket -> listener.accept().let {
            it.tcpNoDelay = true
            Triple(it.getInputStream(), it.getOutputStream(), it)
        }
        is LocalServerSocket -> listener.accept().let { Triple(it.inputStream, it.outputStream, it) }
        else -> throw IOException("not a listener")
    }
}

/** A pseudo-terminal from /dev/ptmx, without native code (Os, and its hidden ioctlInt). */
internal object Pty {
    // <asm-generic/ioctls.h>, the same on arm and arm64.
    private const val TIOCGPTN = 0x80045430.toInt()
    private const val TIOCSPTLCK = 0x40045431
    private const val STTY_PATH = "/system/bin/stty"

    /** The master, and the slave's path. */
    fun open(): Pair<FileDescriptor, String> {
        val fd = Os.open("/dev/ptmx", OsConstants.O_RDWR or OsConstants.O_NOCTTY or OsConstants.O_CLOEXEC, 0)
        try {
            ioctl(fd, TIOCSPTLCK, 0) // unlockpt
            val n = ioctl(fd, TIOCGPTN, 0) // ptsname
            return fd to "/dev/pts/$n"
        } catch (e: Exception) {
            Os.close(fd)
            throw IOException("no PTY: $e")
        }
    }

    /** ioctl with a pointer to an int that starts as [value]; returns the int after. */
    private fun ioctl(fd: FileDescriptor, cmd: Int, value: Int): Int {
        val os = Os::class.java
        // Android 12+: ioctlInt(fd, cmd), the int starting at 0.
        try {
            val m = os.getMethod("ioctlInt", FileDescriptor::class.java, Int::class.javaPrimitiveType)
            check(value == 0)
            return m.invoke(null, fd, cmd) as Int
        } catch (e: NoSuchMethodException) {
            // Older: ioctlInt(fd, cmd, Int32Ref).
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
        }
        val refClass = Class.forName("android.system.Int32Ref") // hidden
        val ref = refClass.getConstructor(Int::class.javaPrimitiveType).newInstance(value)
        try {
            os.getMethod("ioctlInt", FileDescriptor::class.java, Int::class.javaPrimitiveType, refClass).invoke(null, fd, cmd, ref)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
        }
        return refClass.getField("value").getInt(ref)
    }

    /** Closes the master once. */
    fun closer(fd: FileDescriptor): Closeable {
        val done = AtomicBoolean()
        return Closeable {
            if (done.compareAndSet(false, true)) {
                try {
                    Os.close(fd)
                } catch (e: ErrnoException) {
                    // Closed already.
                }
            }
        }
    }

    /** The window size, as `stty -F` sets it (TIOCSWINSZ; the foreground group gets SIGWINCH). */
    fun resize(pts: String, rows: Int, cols: Int) {
        try {
            val p = ProcessBuilder(STTY_PATH, "-F", pts, "rows", rows.toString(), "cols", cols.toString())
                .redirectErrorStream(true).start()
            closeQuietly(p.outputStream)
            if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroy()
        } catch (e: Exception) {
            // The size stays.
        }
    }
}

/** adb's sync protocol (file_sync_service.cpp) on one stream, as the shell user. */
internal class AdbSync(private val stream: AdbStream, maxOut: Int) {
    private val input = stream.input
    private val out = BufferedOutputStream(stream.output, maxOut)

    fun run() {
        try {
            while (true) {
                val (id, path) = SyncWire.request(input) ?: return
                val keep = when (id) {
                    SyncWire.STAT -> statV1(path)
                    SyncWire.STA2 -> statV2(SyncWire.STA2, path, follow = true)
                    SyncWire.LST2 -> statV2(SyncWire.LST2, path, follow = false)
                    SyncWire.LIST -> list(path, v2 = false)
                    SyncWire.LIS2 -> list(path, v2 = true)
                    SyncWire.SEND -> send(path)
                    SyncWire.RECV -> recv(path)
                    else -> false // QUIT
                }
                out.flush()
                if (!keep) return
            }
        } finally {
            try {
                out.flush()
            } catch (e: IOException) {
                // The host left.
            }
        }
    }

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun lstat(path: String): StructStat? = try {
        Os.lstat(path)
    } catch (e: ErrnoException) {
        null
    }

    private fun statV1(path: String): Boolean {
        val st = lstat(path)
        out.write(
            le(16).putInt(SyncWire.STAT).putInt(st?.st_mode ?: 0).putInt((st?.st_size ?: 0).toInt()).putInt((st?.st_mtime ?: 0).toInt()).array(),
        )
        return true
    }

    private fun statV2(id: Int, path: String, follow: Boolean): Boolean {
        var error = 0
        val st = try {
            if (follow) Os.stat(path) else Os.lstat(path)
        } catch (e: ErrnoException) {
            error = e.errno
            null
        }
        val b = le(72).putInt(id).putInt(error)
        putStat(b, st)
        out.write(b.array())
        return true
    }

    /** dev, ino, mode, nlink, uid, gid, size, atime, mtime, ctime (zeros without [st]). */
    private fun putStat(b: ByteBuffer, st: StructStat?) {
        b.putLong(st?.st_dev ?: 0).putLong(st?.st_ino ?: 0).putInt(st?.st_mode ?: 0).putInt((st?.st_nlink ?: 0).toInt())
            .putInt(st?.st_uid ?: 0).putInt(st?.st_gid ?: 0).putLong(st?.st_size ?: 0)
            .putLong(st?.st_atime ?: 0).putLong(st?.st_mtime ?: 0).putLong(st?.st_ctime ?: 0)
    }

    private fun list(path: String, v2: Boolean): Boolean {
        val names = File(path).list() ?: emptyArray()
        for (name in names) {
            val st = lstat(if (path.endsWith("/")) path + name else "$path/$name") ?: continue
            val n = name.toByteArray(Charsets.UTF_8)
            if (v2) {
                val b = le(76).putInt(SyncWire.DNT2).putInt(0)
                putStat(b, st)
                b.putInt(n.size)
                out.write(b.array())
            } else {
                out.write(le(20).putInt(SyncWire.DENT).putInt(st.st_mode).putInt(st.st_size.toInt()).putInt(st.st_mtime.toInt()).putInt(n.size).array())
            }
            out.write(n)
        }
        out.write(le(if (v2) 76 else 20).putInt(SyncWire.DONE).array())
        return true
    }

    private fun fail(message: String): Boolean {
        val m = message.toByteArray(Charsets.UTF_8)
        out.write(le(8).putInt(SyncWire.FAIL).putInt(m.size).array())
        out.write(m)
        return false
    }

    private fun failErrno(what: String, e: ErrnoException) = fail(what + ": " + Os.strerror(e.errno))

    private fun send(spec: String): Boolean {
        val (path, requested) = SyncWire.sendSpec(spec) ?: return fail("bad SEND " + spec.take(64))
        val existing = lstat(path)
        val unlink = existing == null || OsConstants.S_ISREG(existing.st_mode) || OsConstants.S_ISLNK(existing.st_mode)
        if (unlink && existing != null) {
            try {
                Os.remove(path)
            } catch (e: ErrnoException) {
                // open says why.
            }
        }
        if (OsConstants.S_ISLNK(requested)) return sendLink(path)
        // adbd copies the owner's bits to group and others.
        var mode = requested and "777".toInt(8)
        mode = mode or ((mode shr 3) and "070".toInt(8))
        mode = mode or ((mode shr 3) and "007".toInt(8))
        val flags = OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_CLOEXEC or (if (unlink) OsConstants.O_EXCL else OsConstants.O_TRUNC)
        val fd = try {
            openMkdirs(path, flags, mode)
        } catch (e: ErrnoException) {
            return failErrno("couldn't create file", e)
        }
        var ok = false
        try {
            Os.fchmod(fd, mode)
            val buf = ByteArray(SyncWire.MAX_DATA)
            while (true) {
                val (id, arg) = SyncWire.chunk(input)
                if (id == SyncWire.DONE) {
                    Os.close(fd)
                    File(path).setLastModified((arg.toLong() and 0xffffffffL) * 1000)
                    ok = true
                    out.write(le(8).putInt(SyncWire.OKAY).putInt(0).array())
                    return true
                }
                AdbWire.readFully(input, buf, 0, arg)
                var at = 0
                while (at < arg) at += Os.write(fd, buf, at, arg - at)
            }
        } catch (e: ErrnoException) {
            return failErrno("write failed", e)
        } finally {
            if (!ok) {
                try {
                    Os.close(fd)
                } catch (e: ErrnoException) {
                    // Closed at DONE.
                }
                if (unlink) File(path).delete()
            }
        }
    }

    private fun openMkdirs(path: String, flags: Int, mode: Int): FileDescriptor = try {
        Os.open(path, flags, mode)
    } catch (e: ErrnoException) {
        if (e.errno != OsConstants.ENOENT) throw e
        File(path).parentFile?.mkdirs()
        Os.open(path, flags, mode)
    }

    private fun sendLink(path: String): Boolean {
        val target = java.io.ByteArrayOutputStream()
        while (true) {
            val (id, arg) = SyncWire.chunk(input)
            if (id == SyncWire.DONE) break
            if (target.size() + arg > SyncWire.MAX_LINK) throw AdbProtocolException("symlink target too long")
            val b = ByteArray(arg)
            AdbWire.readFully(input, b, 0, arg)
            target.write(b)
        }
        var t = target.toByteArray()
        if (t.isNotEmpty() && t.last().toInt() == 0) t = t.copyOf(t.size - 1)
        return try {
            try {
                Os.symlink(String(t, Charsets.UTF_8), path)
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.ENOENT) throw e
                File(path).parentFile?.mkdirs()
                Os.symlink(String(t, Charsets.UTF_8), path)
            }
            out.write(le(8).putInt(SyncWire.OKAY).putInt(0).array())
            true
        } catch (e: ErrnoException) {
            failErrno("symlink failed", e)
        }
    }

    private fun recv(path: String): Boolean {
        val fd = try {
            Os.open(path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
        } catch (e: ErrnoException) {
            return failErrno("open failed", e)
        }
        try {
            val buf = ByteArray(8 + SyncWire.MAX_DATA)
            while (true) {
                val n = try {
                    Os.read(fd, buf, 8, SyncWire.MAX_DATA)
                } catch (e: ErrnoException) {
                    return failErrno("read failed", e)
                }
                if (n <= 0) break
                AdbWire.putLe32(buf, 0, SyncWire.DATA)
                AdbWire.putLe32(buf, 4, n)
                out.write(buf, 0, 8 + n)
            }
            out.write(le(8).putInt(SyncWire.DONE).putInt(0).array())
            return true
        } finally {
            try {
                Os.close(fd)
            } catch (e: ErrnoException) {
                // Closed already.
            }
        }
    }
}

/** A connection's reverse forwards: listeners on the phone whose connections open streams to the host. */
internal class AdbReverse(private val conn: AdbConnection) {
    companion object {
        private const val TAG = "PrismAdb"
        const val MAX_LISTENERS = 16
        private const val OPEN_TIMEOUT_MS = 10_000L
    }

    private class Listener(val local: String, @Volatile var remote: String, val socket: Closeable)

    private val listeners = LinkedHashMap<String, Listener>() // guarded by itself

    fun handle(stream: AdbStream, r: AdbService.Reverse) {
        val reply = try {
            when (r) {
                is AdbService.Reverse.Add -> add(r)
                is AdbService.Reverse.Remove -> synchronized(listeners) { listeners.remove(r.local.text) }
                    ?.let { closeQuietly(it.socket); okay() } ?: fail("listener '${r.local.text}' not found")
                AdbService.Reverse.RemoveAll -> {
                    closeAll()
                    okay()
                }
                AdbService.Reverse.List -> protocolString(
                    synchronized(listeners) { listeners.values.joinToString("") { "host ${it.local} ${it.remote}\n" } },
                )
            }
        } catch (e: IOException) {
            fail("cannot bind listener: ${e.message}")
        }
        stream.write(reply, 0, reply.size)
    }

    private fun add(r: AdbService.Reverse.Add): ByteArray {
        synchronized(listeners) {
            listeners[r.local.text]?.let {
                if (r.noRebind) return fail("cannot rebind existing socket")
                it.remote = r.remote
                return okay()
            }
            if (listeners.size >= MAX_LISTENERS) return fail("too many reverse forwards")
        }
        val (port, socket) = AdbServices.listen(r.local)
        val local = if (r.local is AdbSocketSpec.Tcp) "tcp:$port" else r.local.text
        val l = Listener(local, r.remote, socket)
        synchronized(listeners) {
            if (conn.closed || listeners.containsKey(local) || listeners.size >= MAX_LISTENERS) {
                closeQuietly(socket)
                return fail("cannot bind listener")
            }
            listeners[local] = l
        }
        AdbServices.thread("adb-reverse") { accept(l) }
        Log.i(TAG, "${conn.peer}: reverse $local -> ${r.remote}")
        val resolved = if (r.local is AdbSocketSpec.Tcp && r.local.port == 0) protocolString(port.toString()) else ByteArray(0)
        return okay() + resolved
    }

    private fun accept(l: Listener) {
        try {
            while (true) {
                val (input, output, close) = AdbServices.accept(l.socket)
                AdbServices.thread("adb-reverse-conn") { openToHost(l, input, output, close) }
            }
        } catch (e: IOException) {
            // Removed, or the connection ended.
        } finally {
            synchronized(listeners) { if (listeners[l.local] === l) listeners.remove(l.local) }
            closeQuietly(l.socket)
        }
    }

    private fun openToHost(l: Listener, input: InputStream, output: OutputStream, close: Closeable) {
        val stream = conn.register(0, writable = false)
        if (stream == null) {
            closeQuietly(close)
            return
        }
        stream.onClose(close)
        conn.sendQuietly(AdbPacket(AdbWire.A_OPEN, stream.id, 0, (l.remote + "\u0000").toByteArray()))
        if (!stream.awaitOpen(OPEN_TIMEOUT_MS)) {
            stream.drop()
            return
        }
        try {
            AdbServices.splice(stream, input, output, close)
        } finally {
            stream.close()
        }
    }

    fun closeAll() {
        val all = synchronized(listeners) { ArrayList(listeners.values).also { listeners.clear() } }
        all.forEach { closeQuietly(it.socket) }
    }

    private fun okay() = "OKAY".toByteArray()

    private fun fail(message: String) = "FAIL".toByteArray() + protocolString(message)

    private fun protocolString(s: String): ByteArray {
        val b = s.toByteArray(Charsets.UTF_8)
        return "%04x".format(b.size).toByteArray() + b
    }
}
