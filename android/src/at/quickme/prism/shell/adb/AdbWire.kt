// The adb wire protocol as adbd speaks it to the host, for the shell
// server's NetBird endpoint (AdbEndpoint.kt): packets, the handshake up to
// TLS, service names, and the shell and sync sub-protocols. Pure JVM, no
// Android, so android/test/AdbWireTest.kt checks and fuzzes it on a plain JVM.
//
// From AOSP's packages/modules/adb (protocol.txt, SERVICES.TXT, SYNC.TXT,
// adb.h, shell_protocol.h, file_sync_protocol.h, daemon/shell_service.cpp,
// daemon/file_sync_service.cpp, socket_spec.cpp; Apache-2.0): the formats
// only, written anew. Everything a peer sends is checked against the limits
// below before anything is allocated for it; a violation throws
// AdbProtocolException, and the connection ends.

package at.quickme.prism.shell.adb

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The peer broke the protocol: the connection ends. */
internal class AdbProtocolException(message: String) : IOException(message)

internal class AdbPacket(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray = EMPTY) {
    override fun toString(): String = AdbWire.name(command) + "(" + arg0 + ", " + arg1 + ", " + data.size + " bytes)"

    companion object {
        val EMPTY = ByteArray(0)
    }
}

/** What the host said in its CNXN. */
internal class AdbHello(val version: Int, val maxData: Int, val features: Set<String>)

internal object AdbWire {
    const val A_SYNC = 0x434e5953
    const val A_CNXN = 0x4e584e43
    const val A_OPEN = 0x4e45504f
    const val A_OKAY = 0x59414b4f
    const val A_CLSE = 0x45534c43
    const val A_WRTE = 0x45545257
    const val A_AUTH = 0x48545541
    const val A_STLS = 0x534c5453

    const val VERSION = 0x01000001
    const val VERSION_MIN = 0x01000000
    const val STLS_VERSION = 0x01000000

    const val HEADER_SIZE = 24

    /** The largest packet we take or send after TLS (adbd: 1 MiB); the host learns it from our CNXN. */
    const val MAX_PAYLOAD = 256 * 1024

    /** The host's CNXN before TLS: "host::features=…", a few hundred bytes. */
    const val MAX_HELLO = 4096

    /** The smallest packet size a host may ask for (adb's legacy minimum). */
    const val MIN_HOST_PAYLOAD = 4096

    /** What this endpoint implements, advertised in its CNXN. */
    val FEATURES: List<String> = listOf("shell_v2", "cmd", "stat_v2", "ls_v2", "fixed_push_mkdir")

    private val COMMANDS = setOf(A_SYNC, A_CNXN, A_OPEN, A_OKAY, A_CLSE, A_WRTE, A_AUTH, A_STLS)

    fun name(command: Int): String =
        String(ByteArray(4) { (command ushr (8 * it)).toByte() }, Charsets.ISO_8859_1).takeIf { command in COMMANDS }
            ?: "0x" + Integer.toHexString(command)

    /** Reads one packet; its payload may be at most [maxData] bytes. */
    fun read(input: InputStream, maxData: Int): AdbPacket {
        val header = ByteArray(HEADER_SIZE)
        readFully(input, header, 0, HEADER_SIZE)
        val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val command = b.int
        val arg0 = b.int
        val arg1 = b.int
        val length = b.int
        b.int // the checksum: unused since VERSION (0x01000001)
        val magic = b.int
        if (command !in COMMANDS) throw AdbProtocolException("unknown command 0x" + Integer.toHexString(command))
        if (magic != command.inv()) throw AdbProtocolException("bad magic")
        if (length < 0 || length > maxData) throw AdbProtocolException(name(command) + " with " + (length.toLong() and 0xffffffffL) + " bytes")
        val data = if (length == 0) AdbPacket.EMPTY else ByteArray(length).also { readFully(input, it, 0, length) }
        return AdbPacket(command, arg0, arg1, data)
    }

    fun encode(p: AdbPacket): ByteArray {
        val out = ByteBuffer.allocate(HEADER_SIZE + p.data.size).order(ByteOrder.LITTLE_ENDIAN)
        var sum = 0
        for (x in p.data) sum += x.toInt() and 0xff
        out.putInt(p.command).putInt(p.arg0).putInt(p.arg1).putInt(p.data.size).putInt(sum).putInt(p.command.inv())
        out.put(p.data)
        return out.array()
    }

    fun write(output: OutputStream, p: AdbPacket) {
        output.write(encode(p))
        output.flush()
    }

    /**
     * The plaintext part, as adbd does it with wireless debugging: the host's
     * CNXN, our STLS, the host's STLS. Nothing else is accepted before TLS,
     * and nothing is read past the host's STLS (its TLS ClientHello follows).
     */
    fun handshake(input: InputStream, output: OutputStream): AdbHello {
        val cnxn = read(input, MAX_HELLO)
        if (cnxn.command != A_CNXN) throw AdbProtocolException("expected CNXN, got " + name(cnxn.command))
        val hello = parseHello(cnxn)
        write(output, AdbPacket(A_STLS, STLS_VERSION, 0))
        val stls = read(input, 0)
        if (stls.command != A_STLS) throw AdbProtocolException("expected STLS, got " + name(stls.command))
        if (stls.arg0 < STLS_VERSION) throw AdbProtocolException("STLS version 0x" + Integer.toHexString(stls.arg0))
        return hello
    }

    fun parseHello(cnxn: AdbPacket): AdbHello {
        if (cnxn.arg0 < VERSION_MIN) throw AdbProtocolException("protocol version 0x" + Integer.toHexString(cnxn.arg0))
        if (cnxn.arg1 < MIN_HOST_PAYLOAD) throw AdbProtocolException("max payload " + cnxn.arg1)
        val banner = text(cnxn.data)
        // "host::features=a,b,c" (older hosts: "host::" and more fields).
        if (!banner.startsWith("host:")) throw AdbProtocolException("not a host")
        val features = banner.substringAfter("features=", "").substringBefore(';').split(',').filter { it.isNotEmpty() }.toSet()
        return AdbHello(minOf(cnxn.arg0, VERSION), minOf(cnxn.arg1, MAX_PAYLOAD), features)
    }

    /** Our CNXN's banner. */
    fun banner(name: String, model: String, device: String): String =
        "device::ro.product.name=" + clean(name) + ";ro.product.model=" + clean(model) + ";ro.product.device=" + clean(device) +
            ";features=" + FEATURES.joinToString(",")

    private fun clean(s: String) = s.filter { it in ' '..'~' && it != ';' && it != '=' }.take(92)

    /** A payload as text: adb's strings may end in NULs; one inside is refused. */
    fun text(data: ByteArray): String {
        var end = data.size
        while (end > 0 && data[end - 1].toInt() == 0) end--
        val s = String(data, 0, end, Charsets.UTF_8)
        if (s.contains('\u0000')) throw AdbProtocolException("NUL inside a string")
        return s
    }

    fun readFully(input: InputStream, b: ByteArray, off: Int, len: Int) {
        var n = 0
        while (n < len) {
            val r = input.read(b, off + n, len - n)
            if (r < 0) throw EOFException()
            n += r
        }
    }

    fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8) or ((b[off + 2].toInt() and 0xff) shl 16) or ((b[off + 3].toInt() and 0xff) shl 24)

    fun putLe32(b: ByteArray, off: Int, v: Int) {
        b[off] = v.toByte()
        b[off + 1] = (v ushr 8).toByte()
        b[off + 2] = (v ushr 16).toByte()
        b[off + 3] = (v ushr 24).toByte()
    }
}

// --- Services (OPEN's destination) ---

/** A local socket on the phone, as adb's socket specs name them. */
internal sealed class AdbSocketSpec {
    abstract val text: String

    data class Tcp(val port: Int) : AdbSocketSpec() {
        override val text get() = "tcp:$port"
    }

    /** [namespace]: "localabstract", "localreserved" or "localfilesystem". */
    data class Local(val namespace: String, val name: String) : AdbSocketSpec() {
        override val text get() = "$namespace:$name"
    }

    companion object {
        /**
         * "tcp:<port>" (or "tcp:localhost:<port>", "tcp:127.0.0.1:<port>"),
         * "localabstract:", "localreserved:", "localfilesystem:", "local:";
         * null for anything else. As adbd, never a TCP host other than
         * loopback. Port 0 only where [port0] (a reverse listener: any port).
         */
        fun parse(s: String, port0: Boolean): AdbSocketSpec? {
            if (s.startsWith("tcp:")) {
                var rest = s.substring(4)
                for (host in listOf("localhost:", "127.0.0.1:")) if (rest.startsWith(host)) rest = rest.substring(host.length)
                if (rest.isEmpty() || rest.length > 5 || !rest.all { it in '0'..'9' }) return null
                val port = rest.toInt()
                return if (port in (if (port0) 0 else 1)..65535) Tcp(port) else null
            }
            val colon = s.indexOf(':')
            if (colon < 0) return null
            val ns = when (val kind = s.substring(0, colon)) {
                "local" -> "localfilesystem"
                "localabstract", "localreserved", "localfilesystem" -> kind
                else -> return null
            }
            val name = s.substring(colon + 1)
            if (name.isEmpty() || name.length > 107 || name.contains('\u0000')) return null
            return Local(ns, name)
        }
    }
}

internal sealed class AdbService {
    /** shell[,v2][,pty|,raw][,TERM=…]:command. [pty] by adbd's default: an empty command gets a PTY. */
    data class Shell(val v2: Boolean, val pty: Boolean, val term: String, val command: String) : AdbService()

    /** exec:command, raw, stdout and stderr together, no exit status. */
    data class Exec(val command: String) : AdbService()

    object Sync : AdbService()

    data class Forward(val target: AdbSocketSpec) : AdbService()

    sealed class Reverse : AdbService() {
        data class Add(val local: AdbSocketSpec, val remote: String, val noRebind: Boolean) : Reverse()
        data class Remove(val local: AdbSocketSpec) : Reverse()
        object RemoveAll : Reverse()
        object List : Reverse()
    }

    /** Anything else (jdwp, root, remount, reboot, sideload, abb, …): refused. */
    data class Unsupported(val name: String) : AdbService()

    companion object {
        const val MAX_TERM = 64
        const val MAX_REMOTE = 1024

        fun parse(destination: String): AdbService {
            if (destination.contains('\u0000')) return Unsupported("?")
            val word = destination.substringBefore(':').substringBefore(',')
            return when {
                destination.startsWith("shell:") || destination.startsWith("shell,") -> shell(destination.substring(5)) ?: Unsupported("shell")
                destination.startsWith("exec:") && destination.length > 5 -> Exec(destination.substring(5))
                destination == "sync:" -> Sync
                destination.startsWith("reverse:") -> reverse(destination.substring(8)) ?: Unsupported("reverse")
                else -> AdbSocketSpec.parse(destination, port0 = false)?.let { Forward(it) } ?: Unsupported(word.take(32))
            }
        }

        private fun shell(s: String): Shell? {
            val colon = s.indexOf(':')
            if (colon < 0) return null
            val command = s.substring(colon + 1)
            var pty = command.isEmpty()
            var v2 = false
            var term = "dumb"
            for (arg in s.substring(0, colon).split(',')) {
                when {
                    arg == "raw" -> pty = false
                    arg == "pty" -> pty = true
                    arg == "v2" -> v2 = true
                    // Empty when the host's TERM is set but empty (a script over ssh).
                    arg.startsWith("TERM=") -> term = arg.substring(5).ifEmpty { "dumb" }
                    // adbd ignores what it doesn't know, for later arguments.
                }
            }
            if (term.isEmpty() || term.length > MAX_TERM || !term.all { it.isLetterOrDigit() || it in "-_.+" }) return null
            return Shell(v2, pty, term, command)
        }

        private fun reverse(s: String): Reverse? {
            when (s) {
                "killforward-all" -> return Reverse.RemoveAll
                "list-forward" -> return Reverse.List
            }
            if (s.startsWith("killforward:")) return AdbSocketSpec.parse(s.substring(12), port0 = false)?.let { Reverse.Remove(it) }
            if (!s.startsWith("forward:")) return null
            var rest = s.substring(8)
            val noRebind = rest.startsWith("norebind:")
            if (noRebind) rest = rest.substring(9)
            val parts = rest.split(';')
            if (parts.size != 2) return null
            val (local, remote) = parts
            if (remote.isEmpty() || remote.startsWith("*") || remote.length > MAX_REMOTE) return null
            val spec = AdbSocketSpec.parse(local, port0 = true) ?: return null
            // A reverse listener on the phone: loopback TCP or an abstract socket only.
            if (spec is AdbSocketSpec.Local && spec.namespace != "localabstract") return null
            return Reverse.Add(spec, remote, noRebind)
        }
    }
}

// --- shell_v2's framing (shell_protocol.h): id (1 byte), length (4, LE), data ---

internal object ShellFrames {
    const val STDIN = 0
    const val STDOUT = 1
    const val STDERR = 2
    const val EXIT = 3
    const val CLOSE_STDIN = 4
    const val WINDOW_SIZE = 5

    const val HEADER = 5

    /** stdin from the host may come in packets as large as its own adb's MAX_PAYLOAD (1 MiB); they are streamed, never held whole. */
    const val MAX_STDIN = 1024 * 1024

    /** Window sizes and close-stdin are tiny. */
    const val MAX_CONTROL = 64

    fun header(id: Int, length: Int): ByteArray = ByteArray(HEADER).also {
        it[0] = id.toByte()
        AdbWire.putLe32(it, 1, length)
    }

    /** The next frame's id and length; null at a clean end (EOF before a header). */
    fun next(input: InputStream): Pair<Int, Int>? {
        val first = input.read()
        if (first < 0) return null
        val len = ByteArray(4)
        AdbWire.readFully(input, len, 0, 4)
        val length = AdbWire.le32(len, 0)
        val max = when (first) {
            STDIN -> MAX_STDIN
            CLOSE_STDIN, WINDOW_SIZE -> MAX_CONTROL
            else -> throw AdbProtocolException("shell frame id $first from the host")
        }
        if (length < 0 || length > max) throw AdbProtocolException("shell frame $first with $length bytes")
        return first to length
    }

    /** "rowsxcols,xpixelsxypixels" → rows and cols; null if malformed. */
    fun windowSize(text: String): Pair<Int, Int>? {
        val m = Regex("(\\d{1,5})x(\\d{1,5}),(\\d{1,5})x(\\d{1,5})").matchEntire(text) ?: return null
        val rows = m.groupValues[1].toInt()
        val cols = m.groupValues[2].toInt()
        return if (rows in 0..9999 && cols in 0..9999) rows to cols else null
    }
}

// --- sync (file_sync_protocol.h): requests of id (4 ASCII bytes) + length (4, LE) ---

internal object SyncWire {
    const val STAT = 0x54415453 // "STAT"
    const val STA2 = 0x32415453
    const val LST2 = 0x3254534c
    const val LIST = 0x5453494c
    const val LIS2 = 0x3253494c
    const val SEND = 0x444e4553
    const val RECV = 0x56434552
    const val DENT = 0x544e4544
    const val DNT2 = 0x32544e44
    const val DATA = 0x41544144
    const val DONE = 0x454e4f44
    const val OKAY = 0x59414b4f
    const val FAIL = 0x4c494146
    const val QUIT = 0x54495551

    /** adbd's limit on a request's path. */
    const val MAX_PATH = 1024

    /** SYNC_DATA_MAX: the largest DATA chunk. */
    const val MAX_DATA = 64 * 1024

    /** A symlink's target in SEND. */
    const val MAX_LINK = 4096

    private val REQUESTS = setOf(STAT, STA2, LST2, LIST, LIS2, SEND, RECV, QUIT)

    /** The next request: id and its path; null at a clean end. */
    fun request(input: InputStream): Pair<Int, String>? {
        val head = ByteArray(8)
        val first = input.read()
        if (first < 0) return null
        head[0] = first.toByte()
        AdbWire.readFully(input, head, 1, 7)
        val id = AdbWire.le32(head, 0)
        val length = AdbWire.le32(head, 4)
        if (id !in REQUESTS) throw AdbProtocolException("sync request 0x" + Integer.toHexString(id))
        if (length < 0 || length > MAX_PATH) throw AdbProtocolException("sync path of $length bytes")
        if (id == QUIT) return id to ""
        val path = ByteArray(length)
        AdbWire.readFully(input, path, 0, length)
        val s = String(path, Charsets.UTF_8)
        if (s.isEmpty() || s.contains('\u0000') || s.contains('�')) throw AdbProtocolException("bad sync path")
        return id to s
    }

    /** A chunk header inside SEND: DATA with its length, or DONE with the mtime. */
    fun chunk(input: InputStream): Pair<Int, Int> {
        val head = ByteArray(8)
        AdbWire.readFully(input, head, 0, 8)
        val id = AdbWire.le32(head, 0)
        val arg = AdbWire.le32(head, 4)
        when (id) {
            DATA -> if (arg < 0 || arg > MAX_DATA) throw AdbProtocolException("sync DATA of $arg bytes")
            DONE -> {}
            else -> throw AdbProtocolException("sync chunk 0x" + Integer.toHexString(id))
        }
        return id to arg
    }

    /** SEND's "path,mode" (mode in decimal, as the host sends it). */
    fun sendSpec(spec: String): Pair<String, Int>? {
        val comma = spec.lastIndexOf(',')
        if (comma <= 0) return null
        val mode = spec.substring(comma + 1).toIntOrNull() ?: return null
        if (mode < 0) return null
        return spec.substring(0, comma) to mode
    }
}
