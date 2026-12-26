// The NetBird adb endpoint's parsers on a plain JVM (shell/adb/AdbWire.kt,
// AdbKeys.kt, AdbAddress.kt): where it listens and for whom, packets, the handshake before TLS, service names, shell_v2
// and sync framing, the key allowlist; and a seeded fuzz of the handshake
// and the framing: whatever bytes come, the parser either accepts a valid
// handshake or throws AdbProtocolException/EOFException, and never reads
// past the host's STLS or allocates more than its limit.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.shell.adb.AdbAddress
import at.quickme.prism.shell.adb.AdbKeys
import at.quickme.prism.shell.adb.AdbPacket
import at.quickme.prism.shell.adb.AdbProtocolException
import at.quickme.prism.shell.adb.AdbService
import at.quickme.prism.shell.adb.AdbSocketSpec
import at.quickme.prism.shell.adb.AdbWire
import at.quickme.prism.shell.adb.ShellFrames
import at.quickme.prism.shell.adb.SyncWire
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.util.Base64
import kotlin.random.Random

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

private fun packet(command: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) = AdbWire.encode(AdbPacket(command, arg0, arg1, data))

private val HOST_CNXN = packet(AdbWire.A_CNXN, 0x01000001, 1024 * 1024, "host::features=shell_v2,cmd,stat_v2,ls_v2,abb_exec\u0000".toByteArray())
private val HOST_STLS = packet(AdbWire.A_STLS, 0x01000000, 0)

/** The handshake's outcome on [bytes]: "ok", "protocol", "eof", or another exception's name (a bug). */
private fun handshake(bytes: ByteArray, out: ByteArrayOutputStream = ByteArrayOutputStream()): String = try {
    AdbWire.handshake(ByteArrayInputStream(bytes), out)
    "ok"
} catch (e: AdbProtocolException) {
    "protocol"
} catch (e: EOFException) {
    "eof"
} catch (e: Throwable) {
    e.javaClass.name + ": " + e.message
}

private fun refused(bytes: ByteArray) = handshake(bytes).let { it == "protocol" || it == "eof" }

internal fun adbWireChecks() {
    // Packets.
    val p = AdbPacket(AdbWire.A_WRTE, 7, 9, "hello".toByteArray())
    val back = AdbWire.read(ByteArrayInputStream(AdbWire.encode(p)), AdbWire.MAX_PAYLOAD)
    check(back.command == AdbWire.A_WRTE && back.arg0 == 7 && back.arg1 == 9 && String(back.data) == "hello", "a packet round-trips")
    val bad = AdbWire.encode(p).also { it[20] = 0 }
    check(runCatching { AdbWire.read(ByteArrayInputStream(bad), 100) }.exceptionOrNull() is AdbProtocolException, "bad magic refused")
    val big = packet(AdbWire.A_WRTE, 1, 1).also { AdbWire.putLe32(it, 12, Int.MAX_VALUE) }
    check(runCatching { AdbWire.read(ByteArrayInputStream(big), AdbWire.MAX_PAYLOAD) }.exceptionOrNull() is AdbProtocolException, "a 2 GiB length refused before allocating")
    val unknown = packet(AdbWire.A_WRTE, 1, 1).also { AdbWire.putLe32(it, 0, 0x41414141); AdbWire.putLe32(it, 20, 0x41414141.inv()) }
    check(runCatching { AdbWire.read(ByteArrayInputStream(unknown), 10) }.exceptionOrNull() is AdbProtocolException, "unknown command refused")

    // The handshake before TLS.
    val trailing = "\u0016\u0003\u0001TLS".toByteArray() // the ClientHello that follows
    val input = ByteArrayInputStream(HOST_CNXN + HOST_STLS + trailing)
    val out = ByteArrayOutputStream()
    val hello = AdbWire.handshake(input, out)
    check(hello.maxData == AdbWire.MAX_PAYLOAD && "shell_v2" in hello.features && "abb_exec" in hello.features, "CNXN parsed, payload capped at ours")
    val sent = AdbWire.read(ByteArrayInputStream(out.toByteArray()), 0)
    check(sent.command == AdbWire.A_STLS && sent.arg0 == AdbWire.STLS_VERSION && out.size() == 24, "answered with STLS, nothing else")
    check(input.available() == trailing.size, "nothing read past the host's STLS")
    check(refused(HOST_STLS), "STLS first refused")
    check(refused(HOST_CNXN + packet(AdbWire.A_AUTH, 3, 0, ByteArray(256))), "AUTH instead of STLS refused (no RSA auth without TLS)")
    check(refused(HOST_CNXN + packet(AdbWire.A_OPEN, 1, 0, "shell:id\u0000".toByteArray())), "OPEN before TLS refused")
    check(refused(packet(AdbWire.A_OPEN, 1, 0, "shell:id\u0000".toByteArray())), "OPEN first refused")
    check(refused(packet(AdbWire.A_CNXN, 0x01000001, 1 shl 20, "device::\u0000".toByteArray()) + HOST_STLS), "a device's CNXN refused")
    check(refused(packet(AdbWire.A_CNXN, 0x00ffffff, 1 shl 20, "host::\u0000".toByteArray()) + HOST_STLS), "an old protocol version refused")
    check(refused(packet(AdbWire.A_CNXN, 0x01000001, 100, "host::\u0000".toByteArray()) + HOST_STLS), "a tiny max payload refused")
    check(refused(packet(AdbWire.A_CNXN, 0x01000001, 1 shl 20, ByteArray(AdbWire.MAX_HELLO + 1) { 'h'.code.toByte() }) + HOST_STLS), "an oversized CNXN refused")
    check(refused(HOST_CNXN + packet(AdbWire.A_STLS, 0x01000000, 0, "x".toByteArray())), "STLS with a payload refused")
    check(refused(HOST_CNXN), "a host that stops after CNXN gets EOF")

    // Fuzz: random bytes, and mutations of a valid handshake.
    val rnd = Random(0x5eed)
    val valid = HOST_CNXN + HOST_STLS
    var bugs = 0
    var accepted = 0
    repeat(20_000) { i ->
        val bytes = if (i % 2 == 0) {
            Random(i).nextBytes(rnd.nextInt(0, 200))
        } else {
            valid.copyOf().also { b -> repeat(rnd.nextInt(1, 4)) { b[rnd.nextInt(b.size)] = rnd.nextInt(256).toByte() } }
        }
        when (val r = handshake(bytes)) {
            "protocol", "eof" -> {}
            "ok" -> accepted++
            else -> {
                if (bugs++ < 3) println("     fuzz case $i: $r")
            }
        }
    }
    check(bugs == 0, "fuzz: 20000 handshakes end in AdbProtocolException or EOF ($accepted mutations still valid)")

    // Services.
    check(AdbService.parse("shell:") == AdbService.Shell(false, true, "dumb", ""), "shell: is an interactive PTY")
    check(AdbService.parse("shell:ls -l") == AdbService.Shell(false, false, "dumb", "ls -l"), "shell:cmd is raw")
    check(AdbService.parse("shell,v2,TERM=xterm-256color,pty:top") == AdbService.Shell(true, true, "xterm-256color", "top"), "shell_v2 with PTY and TERM")
    check(AdbService.parse("shell,v2,raw:echo a:b") == AdbService.Shell(true, false, "dumb", "echo a:b"), "shell_v2 raw, colons in the command")
    check(AdbService.parse("shell,v2,TERM=,raw:id") == AdbService.Shell(true, false, "dumb", "id"), "an empty TERM is dumb")
    check(AdbService.parse("shell,v2,TERM=\$(x):id") is AdbService.Unsupported, "a TERM with shell characters refused")
    check(AdbService.parse("exec:cmd package 'install' -S 42") == AdbService.Exec("cmd package 'install' -S 42"), "exec")
    check(AdbService.parse("exec:") is AdbService.Unsupported, "exec without a command refused")
    check(AdbService.parse("sync:") == AdbService.Sync, "sync")
    check(AdbService.parse("tcp:8080") == AdbService.Forward(AdbSocketSpec.Tcp(8080)), "forward to tcp:port")
    check(AdbService.parse("tcp:localhost:8080") == AdbService.Forward(AdbSocketSpec.Tcp(8080)), "forward to tcp:localhost:port")
    check(AdbService.parse("tcp:10.0.0.1:80") is AdbService.Unsupported, "forward to another host refused (as adbd)")
    check(AdbService.parse("tcp:0") is AdbService.Unsupported && AdbService.parse("tcp:65536") is AdbService.Unsupported, "bad forward ports refused")
    check(AdbService.parse("localabstract:chrome_devtools_remote") == AdbService.Forward(AdbSocketSpec.Local("localabstract", "chrome_devtools_remote")), "forward to localabstract")
    check(AdbService.parse("localreserved:x") is AdbService.Forward && AdbService.parse("localfilesystem:/x") is AdbService.Forward, "forward to localreserved, localfilesystem")
    check(AdbService.parse("reverse:forward:tcp:0;tcp:9000") == AdbService.Reverse.Add(AdbSocketSpec.Tcp(0), "tcp:9000", false), "reverse forward, any port")
    check(AdbService.parse("reverse:forward:norebind:tcp:1;tcp:2") == AdbService.Reverse.Add(AdbSocketSpec.Tcp(1), "tcp:2", true), "reverse norebind")
    check(AdbService.parse("reverse:forward:tcp:1;*smartsocket*") is AdbService.Unsupported, "reverse to * refused")
    check(AdbService.parse("reverse:forward:localfilesystem:/x;tcp:2") is AdbService.Unsupported, "reverse on a filesystem socket refused")
    check(AdbService.parse("reverse:killforward:tcp:1") == AdbService.Reverse.Remove(AdbSocketSpec.Tcp(1)), "reverse remove")
    check(AdbService.parse("reverse:killforward-all") == AdbService.Reverse.RemoveAll && AdbService.parse("reverse:list-forward") == AdbService.Reverse.List, "reverse remove-all, list")
    for (s in listOf("jdwp:123", "track-jdwp", "track-app", "root:", "unroot:", "remount:", "reboot:", "sideload:1", "abb_exec:package\u0000install", "abb:x", "tcpip:5555", "usb:", "framebuffer:", "dev:/dev/null", "")) {
        check(AdbService.parse(s) is AdbService.Unsupported, "unsupported: '" + s.replace("\u0000", "\\0") + "'")
    }

    // shell_v2 frames.
    fun frames(vararg parts: ByteArray) = ByteArrayInputStream(parts.fold(ByteArray(0)) { a, b -> a + b })
    check(ShellFrames.next(frames(ShellFrames.header(0, 3), "abc".toByteArray())) == (0 to 3), "stdin frame")
    check(ShellFrames.next(frames()) == null, "clean end")
    check(runCatching { ShellFrames.next(frames(ShellFrames.header(1, 3))) }.exceptionOrNull() is AdbProtocolException, "stdout from the host refused")
    check(runCatching { ShellFrames.next(frames(ShellFrames.header(5, 1000))) }.exceptionOrNull() is AdbProtocolException, "a huge window-size frame refused")
    check(runCatching { ShellFrames.next(frames(ShellFrames.header(0, -1))) }.exceptionOrNull() is AdbProtocolException, "a negative length refused")
    check(ShellFrames.windowSize("24x80,0x0") == (24 to 80) && ShellFrames.windowSize("24x80") == null && ShellFrames.windowSize("99999999x1,0x0") == null, "window sizes")

    // sync.
    fun req(id: Int, path: String): ByteArray = ByteArray(8).also { AdbWire.putLe32(it, 0, id); AdbWire.putLe32(it, 4, path.toByteArray().size) } + path.toByteArray()
    check(SyncWire.request(ByteArrayInputStream(req(SyncWire.STA2, "/sdcard"))) == (SyncWire.STA2 to "/sdcard"), "sync STA2")
    check(runCatching { SyncWire.request(ByteArrayInputStream(req(SyncWire.SEND, "/" + "a".repeat(2000)))) }.exceptionOrNull() is AdbProtocolException, "a 2000-byte path refused")
    check(runCatching { SyncWire.request(ByteArrayInputStream(req(0x4b4b4b4b, "/x"))) }.exceptionOrNull() is AdbProtocolException, "an unknown sync request refused")
    check(runCatching { SyncWire.request(ByteArrayInputStream(req(SyncWire.RECV, "/a\u0000b"))) }.exceptionOrNull() is AdbProtocolException, "a NUL in a path refused")
    val tooMuch = ByteArray(8).also { AdbWire.putLe32(it, 0, SyncWire.DATA); AdbWire.putLe32(it, 4, SyncWire.MAX_DATA + 1) }
    check(runCatching { SyncWire.chunk(ByteArrayInputStream(tooMuch)) }.exceptionOrNull() is AdbProtocolException, "a DATA chunk over 64 KiB refused")
    check(SyncWire.sendSpec("/data/local/tmp/a,b,33188") == ("/data/local/tmp/a,b" to 33188) && SyncWire.sendSpec("/x") == null, "SEND path,mode")

    // Fuzz the framing too.
    bugs = 0
    repeat(20_000) { i ->
        val bytes = Random(i + 1_000_000).nextBytes(rnd.nextInt(0, 64))
        for (parse in listOf<(ByteArrayInputStream) -> Unit>({ ShellFrames.next(it) }, { SyncWire.request(it) }, { SyncWire.chunk(it) })) {
            try {
                parse(ByteArrayInputStream(bytes))
            } catch (e: AdbProtocolException) {
            } catch (e: EOFException) {
            } catch (e: Throwable) {
                if (bugs++ < 3) println("     fuzz case $i: $e")
            }
        }
    }
    check(bugs == 0, "fuzz: 20000 shell and sync frames end in AdbProtocolException or EOF")
    bugs = 0
    repeat(5_000) { i ->
        val s = String(Random(i + 2_000_000).nextBytes(rnd.nextInt(0, 80)), Charsets.ISO_8859_1)
        for (t in listOf(s, "shell" + s, "reverse:" + s, "tcp:" + s, "reverse:forward:" + s)) {
            try {
                AdbService.parse(t)
            } catch (e: Throwable) {
                if (bugs++ < 3) println("     fuzz case $i: $e")
            }
        }
        try {
            AdbKeys.parse(s)
        } catch (e: Throwable) {
            if (bugs++ < 3) println("     key fuzz case $i: $e")
        }
    }
    check(bugs == 0, "fuzz: service names and key lines never throw")

    // Keys.
    val gen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
    val mine = gen.generateKeyPair()
    val other = gen.generateKeyPair()
    val line = Base64.getEncoder().encodeToString(AdbKeys.encode(mine.public)!!) + " cluster@shizuku-bootstrap"
    val (keys, badLines) = AdbKeys.parse("# the cluster\n$line\n\nnot-a-key\n$line\n")
    check(keys.size == 1 && badLines == 1, "adb_keys: one key, a bad line counted, the duplicate dropped")
    check(keys[0].matches(mine.public) && !keys[0].matches(other.public), "the key matches itself only")
    check(Regex("([0-9A-F]{2}:){15}[0-9A-F]{2}").matches(keys[0].fingerprint), "adb's MD5 fingerprint format")
    val tampered = AdbKeys.encode(mine.public)!!.also { it[300] = (it[300] + 1).toByte() }
    check(AdbKeys.decode(tampered) == null, "a struct whose rr doesn't fit n refused")
    check(AdbKeys.decode(ByteArray(100)) == null, "a short struct refused")
    check(AdbKeys.describe(other.public).startsWith("adb key "), "an unknown RSA key is logged by fingerprint")
    val ec = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    check(AdbKeys.describe(ec.public).startsWith("EC key sha256:"), "a non-RSA key is logged by SHA-256")

    // The cluster's key (shizuku-bootstrap's adbkey.pub, public), as adb wrote it: the
    // struct check must take adb's own encoding, and the fingerprint is the one adb shows.
    val cluster = AdbKeys.parse(
        "QAAAAHG7LGpvWoULE2YffuFTYOE+GENEj47poQM7u6200DjCVcv98+8o2lO4HUiqnT5fiFhzEwYlWnT5LHgCqk7oqaSysCGWaFKf" +
        "UGGUdYD6Vi/Em6zNNWUC1wOrgnVI9AAiGuKK1aEf7muBUHjAKHK5Ib/WB2NbjT4ofSNMlB2WeIwLwGQsSMtLQqhJ9KYa49V5f2h7" +
        "uWgfii6+2YzO/vzBRpvBjWBJX19TcZfnOn26OZvOhnld/Kt009vNeHDfQdfSuMPaZasKcwYbatppGX8oyZ0M4mEy1V29tbI8Uy0c" +
        "RyJY8IyDSa4Rj+oeMiDwrjIObE8YKwD+QTxQ2wQsa9Q62+ICK5GzP/UyfuX/fa74E/B3f/vc1qqlgTNn/RdHwY/5h2En6kidWRoy" +
        "SBVfdr6eWP1UyKRF3vAgl8Ao59XihxBPSJ6aPFcquf45Igcy693x65W0G4Myzn6C8aQvJptxleDYs/dRBd90tdt4D+rvnh4NkhnU" +
        "nQH8iOxDPckoQgrmGHTZKVaiFMp6yrYuK9j77F0lMg1Pi/d/Fa3t8eYEqIXo5UXFD1Enfs1YIfThU52es7oXemkJs1276oPbiQqK" +
        "ShJF2CkxRhFdvwP1bsrQUT6XtDumlq2DtVq3n8anZIz/3pcQRQHpV3M4o4uKQNDLDD/KZDRzXvByFnKFRUstkEPdVXJKNQEAAQA=" + " shizuku-bootstrap",
    ).first
    check(cluster.size == 1 && cluster[0].fingerprint == "5F:ED:60:C5:81:23:E1:B4:4A:BC:D9:4A:98:CA:A1:FA", "the cluster's adbkey.pub: fingerprint 5F:ED:60:C5:…")

    // The endpoint's certificate.
    val (kp, cert) = AdbKeys.serverIdentity()
    check(runCatching { cert.verify(kp.public) }.isSuccess && cert.publicKey == kp.public, "a self-signed P-256 certificate")
    check(runCatching { cert.checkValidity() }.isSuccess, "valid now")
    // The certificate's serial as encoded: SEQUENCE, SEQUENCE (long lengths), [0] version, INTEGER of 9 bytes.
    val serials = List(32) {
        val tbs = AdbKeys.serverIdentity().second.tbsCertificate
        val at = tbs.indexOfFirst { b -> b == 0xa0.toByte() } + 5
        tbs.copyOfRange(at, at + 4)
    }
    check(serials.all { it[0] == 2.toByte() && it[1] == 9.toByte() && it[2] == 0.toByte() && it[3] < 0 }, "the serial is minimal DER, every time")

    // Where it listens: a NetBird address or the watch's loopback, never a wildcard or another network.
    check(AdbAddress.listen("100.123.37.9")?.hostAddress == "100.123.37.9", "listens on a NetBird address")
    check(AdbAddress.listen(AdbAddress.LOOPBACK)?.isLoopbackAddress == true, "listens on the watch's loopback")
    val nowhere = listOf("", "0.0.0.0", "::", "::1", "localhost", "127.0.0.2", "192.168.1.5", "100.63.255.255", "100.128.0.1", "100.64.0.256", "100.123.37.9 ")
    check(nowhere.all { AdbAddress.listen(it) == null }, "listens nowhere else: ${nowhere.filter { AdbAddress.listen(it) != null }}")
    // Who may connect there: each address only from its own side.
    val loopback = InetAddress.getByName("127.0.0.1")
    val phone = InetAddress.getByName("100.123.37.9")
    val host = InetAddress.getByName("100.123.145.13")
    val wifi = InetAddress.getByName("192.168.1.7")
    check(AdbAddress.mayConnect(loopback, loopback) && AdbAddress.mayConnect(phone, host), "loopback from loopback, NetBird from NetBird")
    check(listOf(host, wifi).none { AdbAddress.mayConnect(loopback, it) }, "no other device on the watch's loopback")
    check(listOf(loopback, wifi).none { AdbAddress.mayConnect(phone, it) }, "neither loopback nor Wi-Fi on NetBird's address")

    // The banner.
    val banner = AdbWire.banner("oriole", "Pixel 6", "oriole;features=root")
    check(banner == "device::ro.product.name=oriole;ro.product.model=Pixel 6;ro.product.device=oriolefeaturesroot;features=shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir", "the banner, properties can't add features")

    if (failed > 0) throw AssertionError("$failed adb wire checks failed")
}
