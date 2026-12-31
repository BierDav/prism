// What phone and watch keep in sync: a few documents (Watch.kt), which the
// phone writes whole when they change and the watch reads. The link carries
// each (Link.kt), and keeps the latest until the watch has it.
//
// Every change of a document wakes the watch, so they hold only what it
// shows: no levels, no clocks, and of the agents only which run, wait or
// ended (WatchAgents.kt).

package at.quickme.prism.watch

import android.content.Context
import at.quickme.prism.Log
import at.quickme.prism.shared.PairDocument
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** Where the link keeps the documents, by name. */
private const val DOCUMENTS = "/prism/"

/** The phone's end: says what the watch should know. */
object PhoneSync {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** What the documents say by now, as far as this process knows. */
    private val said = ConcurrentHashMap<PairDocument<*>, String>()
    private val writing = Mutex()

    /** [document] says [value] now: written, which wakes the watch, unless it said so already. */
    fun <T> say(c: Context, document: PairDocument<T>, value: T) {
        val text = document.encode(value)
        if (said.put(document, text) != text) write(c.applicationContext, document)
    }

    /** Writes them all once more, in case the watch lost them: what it has already doesn't wake it. */
    fun again(c: Context) = said.keys.forEach { write(c.applicationContext, it) }

    private fun write(app: Context, document: PairDocument<*>) = scope.launch {
        // One at a time, and each as it is by then, so an older one never comes last.
        writing.withLock {
            val now = said[document] ?: return@withLock
            // It didn't go (no Play services, as on a TV): the next time it is said, it is tried again.
            if (!Link.write(app, DOCUMENTS + document.name, now.toByteArray())) said.remove(document, now)
        }
    }
}

/** The watch's end: shows what the phone says. */
object WatchSync {
    private const val TAG = "PrismWatchSync"

    /**
     * Prism started here: what the phone wrote before. Play services tells
     * only of changes, so what an older Prism here couldn't read wouldn't
     * come again after its update.
     */
    fun start(c: Context) = synchronized(this) {
        for ((path, data) in runBlocking { Link.documents(c) }) onDocument(c, path, data)
    }

    /** The phone wrote the document at [path]. One at a time, so what is shown last is what it says last. */
    @Synchronized
    fun onDocument(c: Context, path: String, data: ByteArray) {
        val app = c.applicationContext
        val text = String(data)
        when (path.removePrefix(DOCUMENTS)) {
            Watch.SETTINGS.name -> read(Watch.SETTINGS, text)?.let { WatchSide.settings(app, it) }
            Watch.INBOX.name -> read(Watch.INBOX, text)?.let { WatchSide.received(app, it) }
            Watch.AGENTS.name -> read(Watch.AGENTS, text)?.let { WatchSide.received(app, it) }
        }
    }

    private fun <T> read(document: PairDocument<T>, text: String): T? =
        document.decode(text).also { if (it == null) Log.w(TAG, "the phone's ${document.name} doesn't parse") }
}
