// Records one Live call (docs/recordings.md): the owner on the left, Prism on
// the right. What the microphone hears while Live is muted never gets here:
// the owner's side is what goes to Live (LiveBacklog.onAdd), Prism's is what
// the speaker plays.

package at.quickme.prism.recordings

import android.content.Context
import android.os.SystemClock
import android.util.Log
import at.quickme.prism.assistant.LiveChat
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Any thread may call it; a thread of its own does the work. */
internal class LiveTape private constructor(private val context: Context, private val conversationId: String) {
    /** One file: a long call has several, and so does one with long pauses. */
    private class Part(val file: File, val id: String, val startedMs: Long, val startedAt: Long) {
        val tracks = TwoTracks(RATE)
        val opus = OpusFile(file, RATE, channels = 2)
        val said = SaidLines()
    }

    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "live-tape") }
    private val callId = UUID.randomUUID().toString()
    private var part: Part? = null
    private var parts = 0
    private var heardAt = 0L
    /** The encoder or the storage failed: the call goes on without a recording. */
    @Volatile private var failed = false
    @Volatile private var closed = false
    @Volatile private var model = ""
    /** Not recording (switched off, or too much waits): asked again only then. */
    private var offUntil = 0L

    init {
        // Muted for a while, or paused by a phone call: hours of silence are no recording,
        // and what was said is safe before the process may end.
        worker.scheduleWithFixedDelay({ run { if (SystemClock.elapsedRealtime() - heardAt > PAUSE_MS) finish() } }, PAUSE_MS, PAUSE_MS, TimeUnit.MILLISECONDS)
    }

    /** The voice model the call runs on now. */
    fun model(name: String) {
        model = name
    }

    /** What the owner says, as Live gets it (mono at [RATE]). */
    fun owner(pcm: ShortArray, count: Int) = add(TwoTracks.OWNER, pcm.copyOf(count), RATE)

    /** What the speaker plays of Prism's voice (mono). */
    fun prism(pcm: ShortArray, rate: Int) = add(TwoTracks.PRISM, pcm, rate)

    private fun add(track: Int, pcm: ShortArray, rate: Int) {
        val now = SystemClock.elapsedRealtime()
        run {
            if (now - heardAt > PAUSE_MS || (part?.tracks?.lengthMs ?: 0) > PART_MS) finish()
            heardAt = now
            val open = part ?: begin(now) ?: return@run
            val samples = TwoTracks.resample(pcm, rate, RATE)
            open.tracks.add(track, samples, samples.size, now)
            open.tracks.take().let { if (it.isNotEmpty()) open.opus.write(it) }
        }
    }

    /** [who] said [text]; [key] names a line that may come again, cut short. */
    fun said(who: String, text: String, key: String = "") {
        val now = SystemClock.elapsedRealtime()
        run { part?.let { it.said.add(who, text, now - it.startedAt, key) } }
    }

    @Synchronized fun close() {
        if (closed) return
        run { finish() }
        closed = true
        worker.shutdown()
    }

    @Synchronized private fun run(work: () -> Unit) {
        if (closed || failed) return
        worker.execute {
            if (failed) return@execute
            try {
                work()
            } catch (e: Exception) {
                failed = true
                Log.w(Recordings.TAG, "Live recording stopped", e)
                part?.let {
                    try {
                        it.opus.close()
                    } catch (_: Exception) {
                        // Already closing when the encoder failed.
                    }
                    it.file.delete()
                }
                part = null
            }
        }
    }

    private fun begin(now: Long): Part? {
        if (now < offUntil) return null
        if (!Recordings.on(context)) {
            offUntil = now + PAUSE_MS
            return null
        }
        val startedMs = System.currentTimeMillis()
        val id = RecordingInfo.id(startedMs)
        return Part(Recordings.audio(context, id), id, startedMs, now).also { part = it }
    }

    private fun finish() {
        val done = part ?: return
        done.tracks.take(all = true).let { if (it.isNotEmpty()) done.opus.write(it) }
        done.opus.finish()
        done.opus.close()
        part = null
        Recordings.store(
            context, done.id,
            RecordingInfo(
                kind = "live", source = "phone", startedMs = done.startedMs, durationMs = done.tracks.lengthMs,
                channels = listOf("owner", "prism"), model = model, conversationId = conversationId,
                callId = callId, part = parts++, said = done.said.all(),
            ),
        )
    }

    companion object {
        fun open(context: Context, conversationId: String): LiveTape? =
            if (Recordings.available(context) && Recordings.enabled(context)) LiveTape(context, conversationId) else null

        /** Both voice models' rate, and one Opus takes. */
        const val RATE = 24_000
        private const val PART_MS = 10 * 60_000L
        private const val PAUSE_MS = 10_000L
    }
}

/** Live's chat, whose lines also go to the [tape]. */
internal class TapedChat(private val chat: LiveChat, private val tape: LiveTape) : LiveChat by chat {
    override fun said(text: String, before: String, typed: Boolean) {
        if (!typed) tape.said("owner", text)
        chat.said(text, before, typed)
    }

    override fun answered(key: String, text: String) {
        tape.said("prism", text, key)
        chat.answered(key, text)
    }
}
