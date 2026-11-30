// An update without downloading what the device already has (Updater). An
// APK is a zip archive. Between two versions most of its entries are the
// same bytes: the native libraries, stored uncompressed and the largest part
// by far, change only with NetBird or Rocky (android/variants.py). So the new
// APK is written front to back from two sources:
//
//  - an entry that the installed APK has too (same name, CRC, method and
//    sizes) has its data copied from there;
//  - everything else (headers, changed entries, the signing block, the
//    central directory) comes from the published APK as HTTP byte ranges
//    (GET /v1/android/release.apk with Range, worker/src/android.rs).
//
// Only entries of at least COPY_MIN bytes are copied: each costs two more
// range requests (its local header, then the alignment padding after it).
// The caller checks the whole file's SHA-256 against the published one: an
// entry that matched in name and CRC but not in bytes (another zlib, say)
// makes the result wrong, and the update falls back to a full download.
//
// Plain java.io, no Android: the tests run it on the JVM.

package at.quickme.prism

import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.security.MessageDigest

internal object ApkDelta {
    /** The smallest entry worth copying instead of downloading. */
    const val COPY_MIN = 64L shl 10

    /** The end of central directory record and the longest comment after it. */
    private const val EOCD_SIZE = 22
    private const val EOCD_MAX = EOCD_SIZE + 0xFFFF

    /** Bytes [start, end) of the published APK, written to [out] (exactly that many, or IOException). */
    fun interface Ranges {
        fun read(start: Long, end: Long, out: OutputStream)
    }

    /** An entry of the central directory: where its local header is, and what its data is. */
    class Entry(
        val name: String,
        val crc: Long,
        val method: Int,
        val compressedSize: Long,
        val size: Long,
        val headerOffset: Long,
    ) {
        fun same(o: Entry) =
            name == o.name && crc == o.crc && method == o.method && compressedSize == o.compressedSize && size == o.size
    }

    /**
     * [Ranges] over HTTP, one request each on a connection from [open]: an
     * IOException unless it answers 206 with exactly those bytes (a worker
     * without ranges answers 200 with all of them).
     */
    fun http(open: () -> HttpURLConnection) = Ranges { start, end, out ->
        val http = open()
        try {
            http.setRequestProperty("Range", "bytes=$start-${end - 1}")
            val status = http.responseCode
            if (status != 206) throw IOException("a range of the APK: HTTP $status")
            val from = http.getHeaderField("Content-Range")?.removePrefix("bytes ")?.substringBefore('-')?.toLongOrNull()
            if (from != start) throw IOException("a range of the APK from $from, not $start")
            var left = end - start
            http.inputStream.use { input ->
                val buf = ByteArray(1 shl 16)
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw IOException("a range of the APK ended early")
                    out.write(buf, 0, n)
                    left -= n
                }
            }
        } finally {
            http.disconnect()
        }
    }

    /** What [build] wrote: the SHA-256 (hex) of the new APK and the bytes it downloaded for it. */
    class Result(val sha256: String, val downloaded: Long)

    /**
     * Writes the published APK of [size] bytes to [out], copying what [old]
     * (the installed APK) has and reading the rest through [ranges].
     */
    fun build(old: File, size: Long, ranges: Ranges, out: File): Result {
        val tailStart = maxOf(0L, size - EOCD_MAX)
        val tail = fetch(ranges, tailStart, size)
        val eocd = endRecord(tail) ?: throw IOException("the published APK has no end of central directory")
        val cdSize = u32(tail, eocd + 12)
        val cdOffset = u32(tail, eocd + 16)
        if (cdOffset + cdSize > tailStart + eocd) throw IOException("the published APK's central directory is out of place")
        val directory = if (cdOffset >= tailStart) {
            tail.copyOfRange((cdOffset - tailStart).toInt(), (cdOffset - tailStart + cdSize).toInt())
        } else {
            fetch(ranges, cdOffset, cdOffset + cdSize)
        }
        val wanted = entries(directory)
        val have = RandomAccessFile(old, "r").use { file ->
            val raw = file.length()
            val oldTail = ByteArray(minOf(raw, EOCD_MAX.toLong()).toInt())
            file.seek(raw - oldTail.size)
            file.readFully(oldTail)
            val at = endRecord(oldTail) ?: throw IOException("the installed APK has no end of central directory")
            val dirSize = u32(oldTail, at + 12)
            val dirOffset = u32(oldTail, at + 16)
            val dir = ByteArray(dirSize.toInt())
            file.seek(dirOffset)
            file.readFully(dir)
            entries(dir).associateBy { it.name }
        }
        val copies = wanted
            .filter { it.compressedSize >= COPY_MIN && have[it.name]?.same(it) == true }
            .sortedBy { it.headerOffset }

        val digest = MessageDigest.getInstance("SHA-256")
        var downloaded = 0L
        RandomAccessFile(old, "r").use { from ->
            FileOutputStream(out).use { file ->
                val sink = Hashing(file, digest)
                var pos = 0L
                for (entry in copies) {
                    if (entry.headerOffset < pos) throw IOException("the published APK's entries overlap")
                    // Up to and through its local header's fixed part and name, which say how long its extra field
                    // (zipalign's padding) is; that header is kept aside, the rest goes straight to the file.
                    val nameEnd = entry.headerOffset + 30 + entry.name.toByteArray(Charsets.UTF_8).size
                    val header = Keep(sink, entry.headerOffset - pos, (nameEnd - entry.headerOffset).toInt())
                    ranges.read(pos, nameEnd, header)
                    if (header.written != nameEnd - pos) throw IOException("a range of ${header.written} bytes, not ${nameEnd - pos}")
                    downloaded += nameEnd - pos
                    if (u32(header.kept, 0) != 0x04034b50L) throw IOException("no local header for ${entry.name}")
                    val extra = u16(header.kept, 28)
                    if (extra > 0) {
                        sink.write(fetch(ranges, nameEnd, nameEnd + extra))
                        downloaded += extra
                    }
                    copy(from, dataOffset(from, have.getValue(entry.name)), entry.compressedSize, sink)
                    pos = nameEnd + extra + entry.compressedSize
                }
                if (pos < size) {
                    val before = sink.count
                    ranges.read(pos, size, sink)
                    if (sink.count - before != size - pos) throw IOException("a range of ${sink.count - before} bytes, not ${size - pos}")
                    downloaded += size - pos
                }
                if (sink.count != size) throw IOException("the new APK has ${sink.count} bytes, not $size")
                file.fd.sync()
            }
        }
        return Result(digest.digest().joinToString("") { "%02x".format(it) }, downloaded)
    }

    /** The central directory's entries. */
    fun entries(dir: ByteArray): List<Entry> {
        val out = ArrayList<Entry>()
        var i = 0
        while (i + 46 <= dir.size) {
            if (u32(dir, i) != 0x02014b50L) throw IOException("a broken central directory")
            val method = u16(dir, i + 10)
            val crc = u32(dir, i + 16)
            val compressed = u32(dir, i + 20)
            val size = u32(dir, i + 24)
            val nameLength = u16(dir, i + 28)
            val extra = u16(dir, i + 30)
            val comment = u16(dir, i + 32)
            val offset = u32(dir, i + 42)
            if (compressed == 0xFFFFFFFFL || size == 0xFFFFFFFFL || offset == 0xFFFFFFFFL) {
                throw IOException("a ZIP64 entry")
            }
            if (i + 46 + nameLength > dir.size) throw IOException("a broken central directory")
            val name = String(dir, i + 46, nameLength, Charsets.UTF_8)
            out.add(Entry(name, crc, method, compressed, size, offset))
            i += 46 + nameLength + extra + comment
        }
        return out
    }

    /** Where [entry]'s data starts in [file]: after its local header, whose extra field may differ from the directory's. */
    private fun dataOffset(file: RandomAccessFile, entry: Entry): Long {
        val header = ByteArray(30)
        file.seek(entry.headerOffset)
        file.readFully(header)
        if (u32(header, 0) != 0x04034b50L) throw IOException("no local header for ${entry.name} in the installed APK")
        return entry.headerOffset + 30 + u16(header, 26) + u16(header, 28)
    }

    private fun copy(from: RandomAccessFile, offset: Long, length: Long, to: OutputStream) {
        from.seek(offset)
        val buf = ByteArray(1 shl 16)
        var left = length
        while (left > 0) {
            val n = from.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw EOFException("the installed APK ended early")
            to.write(buf, 0, n)
            left -= n
        }
    }

    private fun fetch(ranges: Ranges, start: Long, end: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream((end - start).toInt())
        ranges.read(start, end, out)
        if (out.size().toLong() != end - start) throw IOException("a range of ${out.size()} bytes, not ${end - start}")
        return out.toByteArray()
    }

    /** The offset of the end of central directory record in [tail], searching back from the end. */
    private fun endRecord(tail: ByteArray): Int? {
        var i = tail.size - EOCD_SIZE
        while (i >= 0) {
            if (u32(tail, i) == 0x06054b50L && i + EOCD_SIZE + u16(tail, i + 20) == tail.size) return i
            i--
        }
        return null
    }

    private fun u16(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, at: Int): Long = u16(b, at).toLong() or (u16(b, at + 2).toLong() shl 16)

    /** Writes through to [out], keeping aside the [length] bytes from [from] on (counted from its first byte). */
    private class Keep(private val out: OutputStream, private val from: Long, length: Int) : OutputStream() {
        val kept = ByteArray(length)
        var written = 0L

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            // The overlap of [written, written + len) with [from, from + kept.size).
            val start = maxOf(written, from)
            val end = minOf(written + len, from + kept.size)
            if (start < end) System.arraycopy(b, off + (start - written).toInt(), kept, (start - from).toInt(), (end - start).toInt())
            written += len
        }
    }

    /** Writes through to [out], hashing and counting. */
    private class Hashing(private val out: OutputStream, private val digest: MessageDigest) : OutputStream() {
        var count = 0L

        override fun write(b: Int) {
            out.write(b)
            digest.update(b.toByte())
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            digest.update(b, off, len)
            count += len
        }
    }
}
