// The link between the owner's phone and watch, and the only code that knows
// what it is made of: Play services' Data Layer, over Bluetooth, or through
// Google's servers while the two are out of its range and the watch is on
// Wi-Fi. Only apps of one package and signature share it. It carries
//
//  - documents (PairSync.kt): the latest of each, which Play services keeps
//    until the other device has it;
//  - messages: the work the watch hands to the phone (PhoneTasks.kt), the
//    assistant, pairing;
//  - pipes: adb (AdbBridge.kt, Tunnel.kt) and the assistant's voice
//    (WatchVoice.kt, WatchSpeech.kt).

package at.quickme.prism.watch

import android.content.Context
import at.quickme.prism.Log
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A stream each way between the two devices, until either closes it. */
interface Pipe {
    /** What it is for (Watch.kt), as the side that opened it said. */
    val path: String

    suspend fun input(): InputStream
    suspend fun output(): OutputStream

    /** Closes it both ways; never throws. */
    suspend fun close()
}

/** What arrives over the link: PhoneHub on the phone, WatchSide on the watch. */
interface LinkEnd {
    fun onMessage(c: Context, path: String, data: ByteArray)

    /** The other device opened [pipe]. */
    fun onPipe(c: Context, pipe: Pipe)

    /** The other device wrote the document at [path]. */
    fun onDocument(c: Context, path: String, data: ByteArray) {}
}

object Link {
    private const val TAG = "PrismLink"

    /** The other device (the owner has one watch) while it is connected, or null; [near]: only while it is in Bluetooth's range. */
    suspend fun other(c: Context, near: Boolean = false): String? = attempt("looking for the other device") {
        val nodes = Wearable.getNodeClient(c).connectedNodes.await()
        (nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull().takeUnless { near })?.id
    }

    /** Sends [data] to the [other] device, which wakes Prism there; false when it isn't connected or it didn't go. */
    suspend fun send(c: Context, path: String, data: ByteArray = ByteArray(0), near: Boolean = false): Boolean {
        val node = other(c, near) ?: return false
        return attempt("sending $path") { Wearable.getMessageClient(c).sendMessage(node, path, data).await() } != null
    }

    /** Opens a pipe to the other device, which wakes Prism there. */
    suspend fun open(c: Context, path: String): Pipe {
        val node = other(c) ?: throw IOException("the other device isn't connected")
        return ChannelPipe(c, Wearable.getChannelClient(c).openChannel(node, path).await())
    }

    /** Writes the document at [path], which wakes Prism on the other device if it says something new; false when it can't. */
    suspend fun write(c: Context, path: String, data: ByteArray): Boolean = attempt("writing $path") {
        Wearable.getDataClient(c).putDataItem(PutDataRequest.create(path).setData(data).setUrgent()).await()
    } != null

    /** The documents as the [other] device last wrote them (path and content), while it is connected. */
    suspend fun documents(c: Context): List<Pair<String, ByteArray>> = attempt("reading the documents") {
        val node = other(c)
        val items = Wearable.getDataClient(c).dataItems.await()
        try {
            items.filter { it.uri.host == node }.mapNotNull(::document)
        } finally {
            items.release()
        }
    }.orEmpty()

    internal fun document(item: DataItem): Pair<String, ByteArray>? = item.data?.let { (item.uri.path ?: return null) to it }

    /** [block], or null when it fails: no Play services (a TV), or the other device went away. */
    private suspend fun <T> attempt(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "$what: ${e.message}")
        null
    }
}

private class ChannelPipe(c: Context, private val channel: ChannelClient.Channel) : Pipe {
    private val channels = Wearable.getChannelClient(c)

    override val path: String get() = channel.path

    override suspend fun input(): InputStream = channels.getInputStream(channel).await()
    override suspend fun output(): OutputStream = channels.getOutputStream(channel).await()

    override suspend fun close() = withContext(NonCancellable) {
        try {
            channels.close(channel).await()
        } catch (e: Exception) {
            // Closed already, by either side.
        }
        Unit
    }
}

/** Play services' callbacks for Prism's paths (/prism/…), on the phone and the watch. */
class HubService : WearableListenerService() {
    private val end: LinkEnd get() = if (Watch.on(this)) WatchSide else PhoneHub

    override fun onMessageReceived(m: MessageEvent) = end.onMessage(this, m.path, m.data)

    override fun onChannelOpened(channel: ChannelClient.Channel) = end.onPipe(this, ChannelPipe(this, channel))

    override fun onDataChanged(events: DataEventBuffer) {
        for (e in events) {
            if (e.type != DataEvent.TYPE_CHANGED) continue
            val (path, data) = Link.document(e.dataItem) ?: continue
            end.onDocument(this, path, data)
        }
    }
}
