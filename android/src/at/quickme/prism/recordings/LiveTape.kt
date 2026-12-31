// Records one Live call (docs/recordings.md): the owner on the left, Prism on
// the right. The owner's side is the raw microphone (RawMic.kt), open only
// while Live's is ([mic]); until it records, or where it can't, it is what
// goes to Live (LiveBacklog.onAdd). Prism's is what the speaker plays.

package at.quickme.prism.recordings

import android.content.Context
import android.os.SystemClock
import at.quickme.prism.Log
import at.quickme.prism.assistant.LiveBacklog
import at.quickme.prism.assistant.LiveChat
import at.quickme.prism.core.MicInfo
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Any thread may call it; a thread of its own does the work. */
internal class LiveTape private constructor(private val context: Context, private val conversationId: String) {
    /** One file: a long call has several, and so does one with long pauses. */
    private class Part(val file: File, val id: String, val startedMs: Long, val startedAt: Long) {
        val tracks = TwoTracks(RATE)
        val flac = FlacFile(file, RATE, channels = 2)
        val said = SaidLines()
        /** Where the raw microphone begins; null while there is none. */
        var rawFromMs: Long? = null
        /** What Android gave it. */
        var info = MicInfo("voice_call", 0, "")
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
    /** Live hears the owner: neither muted nor on hold. */
    private var open = true
    @Volatile private var raw: RawMic? = null
    /** When it last gave sound (elapsed realtime, ms). */
    private var rawAt = 0L
    /** What Live heard since then: only needed if the raw microphone is gone. */
    private val waiting = ArrayDeque<Pair<ShortArray, Long>>()
    /** Live hears the owner again after a mute: a new file, so the pause between is in none. */
    private var resumed = false
    /** What Live hears, and Prism's voice, at [RATE]. */
    private val heardWide = ToRate(LiveBacklog.RATE, RATE)
    private var voice = ToRate(RATE, RATE)
    private var voiceRate = RATE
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

    /**
     * Whether Live hears the owner now: false when muted, or on hold. At
     * once: nothing more of the microphone is recorded, and it closes.
     */
    @Synchronized fun mic(on: Boolean) {
        if (on && !open) run {
            resumed = true
            rawAt = 0
        }
        open = on
        if (!on) closeRaw()
    }

    private fun closeRaw() {
        raw?.close()
        raw = null
    }

    /**
     * What the owner says, as Live gets it (mono at [LiveBacklog.RATE]). It
     * opens the raw microphone too, so Live's own is always there first.
     */
    fun owner(pcm: ShortArray, count: Int) {
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            if (!open || closed || failed) return
            if (raw == null) raw = RawMic.start(context) { samples, at -> raw(this, samples, at) }
        }
        val heard = pcm.copyOf(count)
        run {
            resume()
            waiting += heardWide.of(heard) to now
            if (now - rawAt < RAW_GONE_MS) return@run
            // Another app took it: a file never goes back from it.
            if (part?.rawFromMs != null) finish()
            while (waiting.isNotEmpty()) waiting.removeFirst().let { (samples, at) -> add(TwoTracks.OWNER, samples, at) }
        }
    }

    /** What the raw microphone hears (its thread). */
    private fun raw(mic: RawMic, pcm: ShortArray, now: Long) {
        // Android gives a recorder it silences zeros.
        if (raw !== mic || pcm.all { it.toInt() == 0 }) return
        run {
            resume()
            rawAt = now
            waiting.clear()
            val from = add(TwoTracks.OWNER, pcm, now) ?: return@run
            part?.let {
                if (it.rawFromMs == null) it.rawFromMs = from
                it.info = mic.info ?: MicInfo("other", 0, "")
            }
        }
    }

    /** On [worker]. */
    private fun resume() {
        if (!resumed) return
        resumed = false
        waiting.clear()
        finish()
    }

    /** What the speaker plays of Prism's voice (mono). */
    fun prism(pcm: ShortArray, rate: Int) {
        val now = SystemClock.elapsedRealtime()
        run {
            if (rate != voiceRate) {
                voice = ToRate(rate, RATE)
                voiceRate = rate
            }
            add(TwoTracks.PRISM, voice.of(pcm), now)
        }
    }

    /** On [worker]; where in the file it begins, in ms. */
    private fun add(track: Int, pcm: ShortArray, now: Long): Long? {
        if (now - heardAt > PAUSE_MS || (part?.tracks?.lengthMs ?: 0) > PART_MS || (part?.flac?.bytes ?: 0) > PART_BYTES) finish()
        heardAt = now
        val open = part ?: begin(now - pcm.size * 1_000L / RATE) ?: return null
        val from = open.tracks.add(track, pcm, pcm.size, now)
        open.tracks.take().let { if (it.isNotEmpty()) open.flac.write(it) }
        return from
    }

    /** [who] said [text]; [key] names a line that may come again, cut short. */
    fun said(who: String, text: String, key: String = "") {
        val now = SystemClock.elapsedRealtime()
        run { part?.let { it.said.add(who, text, now - it.startedAt, key) } }
    }

    @Synchronized fun close() {
        if (closed) return
        closeRaw()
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
                raw?.close()
                Log.w(Recordings.TAG, "Live recording stopped", e)
                part?.let {
                    try {
                        it.flac.close()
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
        if (!Recordings.on(context, Recordings.Kind.LIVE)) {
            offUntil = now + PAUSE_MS
            return null
        }
        // What waited was heard a little earlier.
        val startedMs = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - now)
        val id = RecordingInfo.id(startedMs)
        return Part(Recordings.audio(context, id), id, startedMs, now).also { part = it }
    }

    private fun finish() {
        val done = part ?: return
        done.tracks.take(all = true).let { if (it.isNotEmpty()) done.flac.write(it) }
        done.flac.finish()
        done.flac.close()
        part = null
        Recordings.store(
            context, done.id,
            RecordingInfo(
                kind = "live", source = "phone", startedMs = done.startedMs, durationMs = done.tracks.lengthMs,
                channels = listOf("owner", "prism"), sampleRate = RATE, capture = done.info.capture, input = done.info.input,
                deviceRate = done.info.deviceRate, rawFromMs = done.rawFromMs, model = model, conversationId = conversationId,
                callId = callId, part = parts++, said = done.said.all(),
            ),
        )
    }

    companion object {
        fun open(context: Context, conversationId: String): LiveTape? =
            if (Recordings.available(context) && Recordings.enabled(context, Recordings.Kind.LIVE)) LiveTape(context, conversationId) else null

        const val RATE = RawMic.RATE
        private const val PART_MS = 5 * 60_000L
        /** Noise compresses badly, and a server from before FLAC takes 32 MiB. */
        private const val PART_BYTES = 24L shl 20
        /** Silent for this long, the raw microphone is gone. */
        private const val RAW_GONE_MS = 200L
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
