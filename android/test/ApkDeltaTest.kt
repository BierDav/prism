// The delta download of an update (ApkDelta.kt), on a plain JVM: the new
// APK, written from the installed one and byte ranges of the published one,
// is exactly the published one, and what is the same isn't downloaded. The
// ranges also come over HTTP, from a server that answers them as the
// workers do (worker/src/android.rs) and from one that doesn't.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)
//
// With PRISM_DELTA_OLD and PRISM_DELTA_NEW naming two real APKs (an
// installed version and the next), it also updates the one to the other
// over HTTP and prints what it downloaded.

import at.quickme.prism.ApkDelta
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

/** One entry: stored (with [padding] bytes of extra field, as zipalign pads) or deflated. */
private class Item(val name: String, val data: ByteArray, val stored: Boolean, val padding: Int = 0)

private fun zip(items: List<Item>): ByteArray {
    val bytes = ByteArrayOutputStream()
    ZipOutputStream(bytes).use { z ->
        for (item in items) {
            val e = ZipEntry(item.name)
            e.time = 0
            if (item.stored) {
                e.method = ZipEntry.STORED
                e.size = item.data.size.toLong()
                e.compressedSize = item.data.size.toLong()
                e.crc = CRC32().apply { update(item.data) }.value
            }
            // An extra field of an unknown id, as zipalign's padding is.
            if (item.padding > 0) e.extra = byteArrayOf(0x35, 0xD9.toByte(), (item.padding - 4).toByte(), 0) + ByteArray(item.padding - 4)
            z.putNextEntry(e)
            z.write(item.data)
            z.closeEntry()
        }
    }
    return bytes.toByteArray()
}

private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

/** Ranges of [published], counting the requests. */
private class Server(val published: ByteArray) : ApkDelta.Ranges {
    var requests = 0

    override fun read(start: Long, end: Long, out: java.io.OutputStream) {
        requests++
        require(start in 0..end && end <= published.size) { "range $start-$end of ${published.size}" }
        out.write(published, start.toInt(), (end - start).toInt())
    }
}

/**
 * [published] over HTTP on localhost: one byte range answered with 206 as
 * the workers answer it, or, with [ranges] false, always the whole file
 * with 200, as a worker from before ranges does. Counts the requests.
 */
private class HttpApk(val published: ByteArray, ranges: Boolean = true) : AutoCloseable {
    var requests = 0
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/v1/android/release.apk") { x ->
            requests++
            val m = Regex("bytes=(\\d+)-(\\d+)").matchEntire(x.requestHeaders.getFirst("Range").orEmpty())
            if (ranges && m != null) {
                val start = m.groupValues[1].toInt()
                val end = minOf(m.groupValues[2].toInt(), published.size - 1)
                x.responseHeaders.add("Content-Range", "bytes $start-$end/${published.size}")
                x.sendResponseHeaders(206, (end - start + 1).toLong())
                x.responseBody.use { it.write(published, start, end - start + 1) }
            } else {
                x.sendResponseHeaders(200, published.size.toLong())
                x.responseBody.use { it.write(published) }
            }
        }
        start()
    }
    val ranges = ApkDelta.http {
        URI("http://127.0.0.1:${server.address.port}/v1/android/release.apk?versionCode=1").toURL()
            .openConnection() as HttpURLConnection
    }

    override fun close() = server.stop(0)
}

internal fun apkDeltaChecks() {
    val random = Random(7)
    val lib = random.nextBytes(300_000)
    val otherLib = random.nextBytes(120_000)
    val code = ByteArray(200_000) { (it % 251).toByte() }
    val old = zip(listOf(
        Item("AndroidManifest.xml", "manifest v1".toByteArray(), stored = false),
        Item("classes.dex", code, stored = false),
        Item("lib/arm64-v8a/libbig.so", lib, stored = true, padding = 0),
        Item("lib/arm64-v8a/libother.so", otherLib, stored = true, padding = 9),
        Item("resources.arsc", random.nextBytes(80_000), stored = true),
    ))
    val newCode = code.copyOf().also { it[1000] = 1; it[150_000] = 2 }
    val published = zip(listOf(
        Item("AndroidManifest.xml", "manifest v2".toByteArray(), stored = false),
        Item("classes.dex", newCode, stored = false),
        // The same library, now padded differently: copied all the same.
        Item("lib/arm64-v8a/libbig.so", lib, stored = true, padding = 21),
        // A library that changed.
        Item("lib/arm64-v8a/libother.so", random.nextBytes(120_000), stored = true, padding = 9),
        Item("assets/new.txt", "new".toByteArray(), stored = false),
        Item("resources.arsc", random.nextBytes(80_000), stored = true),
    ))
    val dir = File.createTempFile("apkdelta", "").also { it.delete(); it.mkdirs() }
    val installed = File(dir, "base.apk").also { it.writeBytes(old) }
    val out = File(dir, "update.apk")

    val server = Server(published)
    val r = ApkDelta.build(installed, published.size.toLong(), server, out)
    check(out.readBytes().contentEquals(published), "the new APK is the published one, byte for byte")
    check(r.sha256 == sha(published), "its SHA-256 is the published one's")
    check(r.downloaded <= published.size - lib.size, "the unchanged library isn't downloaded (${r.downloaded} of ${published.size})")
    check(server.requests <= 5, "a handful of requests (${server.requests})")

    // Nothing in common: all of it downloaded, still right.
    val stranger = File(dir, "other.apk").also { it.writeBytes(zip(listOf(Item("x", ByteArray(10), stored = true)))) }
    val all = ApkDelta.build(stranger, published.size.toLong(), Server(published), out)
    check(out.readBytes().contentEquals(published) && all.downloaded == published.size.toLong(), "without a match, the whole APK")

    // The same APK installed: only the small rest is downloaded.
    val same = File(dir, "same.apk").also { it.writeBytes(published) }
    val none = ApkDelta.build(same, published.size.toLong(), Server(published), out)
    check(out.readBytes().contentEquals(published) && none.downloaded < published.size / 4, "the same version: little to download (${none.downloaded})")

    // Over HTTP, as Updater fetches them.
    HttpApk(published).use { http ->
        val viaHttp = ApkDelta.build(installed, published.size.toLong(), http.ranges, out)
        check(out.readBytes().contentEquals(published) && viaHttp.sha256 == sha(published) &&
            viaHttp.downloaded == r.downloaded, "over HTTP: the same APK, the same bytes downloaded (${http.requests} requests)")
    }
    HttpApk(published, ranges = false).use { http ->
        val old = runCatching { ApkDelta.build(installed, published.size.toLong(), http.ranges, out) }
        check(old.exceptionOrNull() is java.io.IOException && http.requests == 1,
            "a worker without ranges: an IOException at the first request, so the update downloads it whole")
    }

    // A published APK that isn't one.
    val broken = runCatching { ApkDelta.build(installed, 1000, Server(ByteArray(1000)), out) }
    check(broken.exceptionOrNull() is java.io.IOException, "no zip: an IOException, so the update downloads it whole")

    // Two real APKs, when named.
    val realOld = System.getenv("PRISM_DELTA_OLD")
    val realNew = System.getenv("PRISM_DELTA_NEW")
    if (realOld != null && realNew != null) {
        val next = File(realNew).readBytes()
        HttpApk(next).use { http ->
            val real = ApkDelta.build(File(realOld), next.size.toLong(), http.ranges, out)
            check(out.readBytes().contentEquals(next) && real.sha256 == sha(next),
                "real APKs: ${File(realNew).name} from ${File(realOld).name}, downloaded ${real.downloaded} of ${next.size} bytes in ${http.requests} requests")
        }
    }

    dir.deleteRecursively()
    check(failed == 0, "apkDelta: all checks")
    if (failed > 0) throw AssertionError("$failed apkDelta checks failed")
}
