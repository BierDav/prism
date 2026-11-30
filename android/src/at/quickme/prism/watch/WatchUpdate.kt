// The watch's updates from the phone: the phone's installed APK is the
// watch's too (same package, same key), so the watch takes it over the Data
// Layer (Bluetooth, or Wi-Fi when Play services picks it) rather than from
// the Prism workers. Neither the workers nor Wi-Fi on the watch are needed.
//
// The watch opens a channel (Watch.APK). The phone writes its version code,
// version name and the APK's size; the watch answers with how many bytes of
// that version it already has, or -1 when it doesn't want it, and the phone
// sends the rest; the watch says when it has all of it, and only then does
// the phone close the channel (closing drops what is still under way). A
// transfer cut off (its job stopped after Android's
// 10 minutes, Bluetooth gone) goes on from there next time. The watch then
// checks and installs it as one from the workers (Updater: this package,
// that version, signed with this app's key; Prism is its own installer, so
// no tap).
//
// Updater.check asks the phone first, on the watch only while it charges.
// The phone names its version in the watch's settings (WatchSettings), so a
// phone that updated has the watch check at its next charge.

package at.quickme.prism.watch

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

object WatchUpdate {
    private const val TAG = "PrismWatchUpdate"

    /** The phone's answer when it has no single APK to give (split APKs). */
    private const val NONE = 0L

    /** The phone's version, as it would hand it to the watch. */
    @JvmStatic
    fun ownVersion(c: Context): Long = try {
        c.packageManager.getPackageInfo(c.packageName, 0).longVersionCode
    } catch (e: Exception) {
        0L
    }

    // --- The phone's end ---

    /** The watch opened [Watch.APK] (HubService): the header, then what it asks for of the APK. */
    fun serve(c: Context, channel: ChannelClient.Channel) {
        val app = c.applicationContext
        Thread({ send(app, channel) }, "prism-watch-apk").apply { isDaemon = true }.start()
    }

    private fun send(app: Context, channel: ChannelClient.Channel) {
        val channels = Wearable.getChannelClient(app)
        try {
            val (input, output) = runBlocking {
                channels.getInputStream(channel).await() to channels.getOutputStream(channel).await()
            }
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            val appInfo = info.applicationInfo ?: throw IOException("no application info")
            val apk = File(appInfo.sourceDir)
            val single = appInfo.splitSourceDirs.isNullOrEmpty()
            val out = DataOutputStream(output.buffered(1 shl 16))
            out.writeLong(if (single) info.longVersionCode else NONE)
            out.writeUTF(info.versionName ?: info.longVersionCode.toString())
            out.writeLong(if (single) apk.length() else 0L)
            out.flush()
            val answers = DataInputStream(input)
            val from = answers.readLong()
            if (!single || from < 0) return
            if (from > apk.length()) throw IOException("the watch has more than the APK ($from bytes)")
            Log.i(TAG, "to the watch: ${info.versionName}, ${apk.length() - from} of ${apk.length()} bytes")
            FileInputStream(apk).use { file ->
                var skip = from
                while (skip > 0) {
                    val n = file.skip(skip)
                    if (n <= 0) throw IOException("can't skip to $from")
                    skip -= n
                }
                file.copyTo(out, 1 shl 16)
            }
            out.flush()
            // Closing the channel now would drop what Play services still
            // carries: the watch says when it has it all (or goes away).
            val got = answers.read()
            Log.i(TAG, if (got == 1) "to the watch: done" else "to the watch: it went before saying it has it all")
        } catch (e: Exception) {
            Log.w(TAG, "to the watch: ${e.message}")
        } finally {
            runCatching { runBlocking { channels.close(channel).await() } }
        }
    }

    // --- The watch's end ---

    /** The phone's APK, whole on the watch: [file] of version [code] (named [name]). */
    class Fetched(val file: File, val code: Long, val name: String)

    /**
     * The phone's APK if it is newer than [own] and at most [max] bytes,
     * fetched into [file] (going on from what a cut-off transfer left there);
     * null when there is no phone or its version is no newer. Blocks, for
     * minutes over Bluetooth. Throws IOException when the transfer breaks.
     */
    fun fetch(c: Context, own: Long, file: File, max: Long): Fetched? {
        val app = c.applicationContext
        val channels = Wearable.getChannelClient(app)
        val node = runBlocking { WatchSide.phone(app) } ?: return null
        val channel = try {
            runBlocking { channels.openChannel(node, Watch.APK).await() }
        } catch (e: Exception) {
            throw IOException("no channel to the phone: ${e.message}", e)
        }
        try {
            val (input, output) = runBlocking {
                channels.getInputStream(channel).await() to channels.getOutputStream(channel).await()
            }
            val read = DataInputStream(input.buffered(1 shl 16))
            val write = DataOutputStream(output)
            val code = read.readLong()
            val name = read.readUTF()
            val size = read.readLong()
            if (code <= own || code == NONE) {
                write.writeLong(-1)
                write.flush()
                return null
            }
            if (size !in 1..max) {
                write.writeLong(-1)
                write.flush()
                throw IOException("the phone's APK has an implausible size $size")
            }
            // What a cut-off transfer of this version left, if anything.
            val part = partOf(file)
            val have = if (part.exists() && File(part.path + ".version").readTextOrNull() == "$code $size") part.length() else 0L
            if (have == 0L) {
                part.delete()
                File(part.path + ".version").writeText("$code $size")
            }
            Log.i(TAG, "from the phone: $name, ${size - have} of $size bytes")
            write.writeLong(have)
            write.flush()
            FileOutputStream(part, have > 0).use { out ->
                val buf = ByteArray(1 shl 16)
                var total = have
                while (total < size) {
                    val n = read.read(buf, 0, minOf(buf.size.toLong(), size - total).toInt())
                    if (n < 0) throw EOFException("the phone's APK ended early ($total of $size bytes)")
                    out.write(buf, 0, n)
                    total += n
                }
                out.fd.sync()
            }
            // All of it here: the phone may close the channel.
            try {
                write.writeByte(1)
                write.flush()
            } catch (e: IOException) {
                // The phone went first: the APK is whole all the same.
            }
            File(part.path + ".version").delete()
            if (!part.renameTo(file)) throw IOException("can't move the APK into place")
            return Fetched(file, code, name)
        } finally {
            runCatching { runBlocking { channels.close(channel).await() } }
        }
    }

    private fun partOf(file: File) = File(file.path + ".part")

    private fun File.readTextOrNull(): String? = try {
        readText()
    } catch (e: IOException) {
        null
    }
}
