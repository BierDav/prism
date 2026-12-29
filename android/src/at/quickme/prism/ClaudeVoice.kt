// Speech to text with Claude's dictation, through the owner's gateway
// (core/ClaudeSpeech.kt has the requests and the endpointing): the mic recorded
// with AudioRecord at 48 kHz, brought to 16 kHz (core/Narrow.kt; the archive
// gets all of it, docs/recordings.md) and each utterance streamed to the gateway's model
// claude-voice as it is said, in pieces of a voice session, so Claude's
// dictation (on whichever Claude subscription account is free) writes it
// down while the user is still talking. The phone ends an utterance after a
// moment of quiet, and the transcript is there about a third of a second
// later. If a session breaks (the gateway lost it, a piece failed), the whole
// utterance goes up in one request instead. The owner can have Gemini write it
// down (Settings.speechModel); that one request is Claude's then too. The assistant (Voice.kt) takes
// one utterance.
//
// The recognizer is told the names the owner is likely to say: the contacts,
// starred and frequent ones first (Contacts.names).
//
// The audio is the phone's own mic, or another's: the watch streams its mic
// to the phone (watch/WatchVoice.kt), which writes it down here the same way.
// While the wake word's service records the phone's mic, it is read from
// there (WakeWord.audio, core/MicShare.kt) and not opened twice; after
// "Sarah" from where the word ended, so the words said while the overlay
// opened are in the utterance and none is lost. Opened by a press (the power
// button, the buds), from the press, or a little before it (PressMic.kt,
// core/PressAudio.kt); the mic button in the overlay, the ring from a little
// before the tap. Until speech is detected, everything since the start
// waits (up to PressAudio.LEAD_MS) and goes up with the utterance.

package at.quickme.prism

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import at.quickme.prism.core.ClaudeSpeech
import at.quickme.prism.core.Cleanup
import at.quickme.prism.core.Lead
import at.quickme.prism.core.MIC_RATE
import at.quickme.prism.core.MicInfo
import at.quickme.prism.core.MicShare
import at.quickme.prism.core.Narrow
import at.quickme.prism.core.PressAudio
import at.quickme.prism.recordings.Recordings
import at.quickme.prism.recordings.micInfo
import at.quickme.prism.wake.WakeWord
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Listening for one utterance, until it ends, [stop] or [cancel]. Every
 * callback is on the main thread, and [Events.closed] comes after the
 * utterance.
 */
internal class ClaudeVoice(
    private val context: Context,
    private val events: Events,
    /** Where the audio comes from: the phone's mic unless given. */
    private val audio: (() -> Audio?)? = null,
) {
    /** Mono 16-bit PCM at [rate] Hz as it is said; [read] returns -1 once there is no more. */
    interface Audio : java.io.Closeable {
        fun read(buf: ByteArray, off: Int, len: Int): Int

        /** A multiple of [ClaudeSpeech.SAMPLE_RATE]. */
        val rate: Int get() = ClaudeSpeech.SAMPLE_RATE

        /** What Android gave its recorder, when known. */
        val info: MicInfo? get() = null

        /** The room's noise in dBFS, when known from before the audio starts (ClaudeSpeech.Endpointer). */
        val floor: Double get() = Double.NaN
    }

    /** The phone's mic, opened here: the wake word's recording pauses meanwhile ([hold]). */
    private class Mic(private val rec: AudioRecord, private val hold: java.io.Closeable) : Audio {
        override val rate get() = MIC_RATE
        override val info get() = micInfo(rec)
        override fun read(buf: ByteArray, off: Int, len: Int): Int = rec.read(buf, off, len).let { if (it < 0) -1 else it }
        override fun close() {
            try {
                rec.stop()
            } catch (_: IllegalStateException) {
            }
            rec.release()
            hold.close()
        }
    }

    /**
     * The phone's mic as the wake word's service records it, and its noise
     * just before; or as the press's recorder ([recorder], closed with it) does.
     */
    private class Shared(
        private val share: MicShare, private val tap: MicShare.Tap, override val floor: Double, private val recorder: java.io.Closeable? = null,
    ) : Audio {
        override val rate get() = share.rate
        override val info get() = share.info

        // The service writes every 100 ms: three seconds without audio, it stalled, and the audio ends.
        override fun read(buf: ByteArray, off: Int, len: Int): Int = tap.read(buf, off, len, waitMs = 3000).let { if (it == 0) -1 else it }
        override fun close() {
            tap.close()
            recorder?.close()
        }
    }

    /** Another device's mic as a stream (the watch's, over the Data Layer). */
    class Stream(private val input: java.io.InputStream) : Audio {
        override fun read(buf: ByteArray, off: Int, len: Int): Int = try {
            input.read(buf, off, len)
        } catch (_: IOException) {
            -1
        }
        override fun close() = try {
            input.close()
        } catch (_: IOException) {
        }
    }

    interface Events {
        fun ready()
        fun level(level: Float)
        /** Speech began. */
        fun speech()
        /** What was heard so far, before the utterance ends. */
        fun partial(text: String) = Unit
        /** The utterance ended and is being written down. */
        fun writing()
        /** What was said in one utterance. */
        fun utterance(text: String)
        fun failed(message: String)
        /** Listening is over and every utterance has come. */
        fun closed()
    }

    /** What writes it down: [ClaudeSpeech.MODEL] or [ClaudeSpeech.GEMINI]. */
    private val model = Settings.speechModel(context)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var recording = false
    @Volatile private var cancelled = false
    private var recorder: Thread? = null
    private var pending = 0
    private var micDone = false
    private var closedSent = false

    /**
     * [from]: where in the wake word's shared recording to begin ("Sarah"
     * just said), when the phone's mic is the audio; null for now.
     */
    fun start(language: String, from: Long? = null) {
        recording = true
        recorder = Thread({ record(language, from) }, "claude-voice-mic").also { it.start() }
    }

    /** No more listening: what was said so far is still written down. */
    fun stop() {
        recording = false
    }

    /** No more listening, and nothing more comes. */
    fun cancel() {
        cancelled = true
        recording = false
        main.removeCallbacksAndMessages(null)
    }

    private fun post(block: () -> Unit) {
        main.post { if (!cancelled) block() }
    }

    /**
     * The phone's mic, recording: the wake word's, from [from], while it
     * records; else opened here. Null (and failed) when Prism may not or it
     * isn't there.
     */
    @SuppressLint("MissingPermission")
    private fun mic(from: Long?): Audio? {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            post { events.failed("Prism may not use the microphone.") }
            return null
        }
        // A press opened the overlay: what was said since is kept (PressMic).
        val pressed = if (from == null) PressMic.take() else null.also { PressMic.discard() }
        pressed?.own?.let { own ->
            val tap = if (own.await(PRESS_WAIT_MS)) own.share.tap(0) else null
            if (tap != null) {
                Log.i(LATENCY, "dictation takes the press's mic ${SystemClock.elapsedRealtime() - pressed.at}ms after the press, " +
                    "${own.share.position * 1000 / own.share.rate}ms of audio kept")
                return Shared(own.share, tap, Double.NaN, own)
            }
            own.close()
        }
        val share = WakeWord.audio
        // A little from before now (the tap, or the press), what Prism's own voice leaves of it.
        val start = from ?: pressed?.ringFrom ?: PressAudio.from(share, PressAudio.preRollMs(Speaker.sinceVoiceMs()))
        share.tap(start)?.let { tap ->
            val begin = tap.position
            // The audio may start mid-speech (after "Sarah", or the owner
            // talking as they pressed), which the endpointer would take for
            // the room: the room from the seconds before.
            val before = share.copy(begin - FLOOR_MS * share.rate / 1000, begin)
            // Whole samples of 16 kHz, 6 bytes each.
            val floor = ClaudeSpeech.Endpointer.floorOf(Narrow().of(before, before.size % 6))
            Log.i(TAG, "dictation from the wake word's recording, ${(share.position - begin) * 1000 / share.rate}ms back, room at ${if (floor.isNaN()) "?" else floor.toInt()} dBFS")
            if (pressed != null) Log.i(LATENCY, "dictation takes the ring ${SystemClock.elapsedRealtime() - pressed.at}ms after the press")
            return Shared(share, tap, floor)
        }
        // Not two recordings of one mic: the wake word's pauses until this one closes.
        val hold = WakeWord.audio.hold()
        val min = AudioRecord.getMinBufferSize(MIC_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, MIC_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, MIC_RATE * 4 / 5))
        } catch (_: RuntimeException) {
            null
        }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release()
            hold.close()
            post { events.failed("The microphone is not available.") }
            return null
        }
        try {
            rec.startRecording()
        } catch (e: IllegalStateException) {
            rec.release()
            hold.close()
            post { events.failed("The microphone is not available.") }
            return null
        }
        return Mic(rec, hold)
    }

    private fun record(language: String, from: Long?) {
        val frame = ClaudeSpeech.FRAME_BYTES
        val rec = (audio ?: { mic(from) })() ?: run {
            micEnded()
            return
        }
        // The names come while the first words are said.
        // After "Sarah" the word may be at its start: the recognizer knows it, so it comes off (WakeSpeech.withoutWord).
        val lookup = java.util.concurrent.FutureTask { (if (from != null) listOf("Sarah") else emptyList()) + names(context) }
        Thread(lookup, "claude-voice-names").start()
        val keyterms = {
            try {
                lookup.get(3, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: Exception) {
                emptyList()
            }
        }
        try {
            post { events.ready() }
            val endpointer = ClaudeSpeech.Endpointer(floor = rec.floor)
            // The audio from before speech was detected (since the start, up
            // to PressAudio.LEAD_MS), so a soft first word isn't cut.
            val lead = Lead.ofMs()
            val utterance = ByteArrayOutputStream()
            // The utterance being streamed as it is said.
            var live: Live? = null
            val buf = ByteArray(frame)
            // As it was heard, and the same moments of it that are in [lead] and [utterance], for the archive.
            val times = rec.rate / ClaudeSpeech.SAMPLE_RATE
            val narrow = if (times > 1) Narrow(times) else null
            val heard = ByteArray(frame * times)
            val heardLead = Lead.ofMs()
            val archive = if (Recordings.on(context, Recordings.Kind.DICTATION)) ByteArrayOutputStream() else null
            // The bars get Gemini's level (ClaudeSpeech.Level) every 50 ms, half a frame.
            val level = ClaudeSpeech.Level()
            val half = frame / 2
            while (recording && !cancelled) {
                var n = 0
                while (n < heard.size) {
                    val upTo = if (n < heard.size / 2) heard.size / 2 else heard.size
                    val r = rec.read(heard, n, upTo - n)
                    // No more audio (the other device stopped, the mic failed): what was said still counts.
                    if (r < 0) recording = false
                    if (r <= 0) break
                    n += r
                    if (n < upTo) continue
                    val at = upTo / times - half
                    if (narrow == null) heard.copyInto(buf, at, at, upTo) else narrow.of(heard, at * times, upTo).copyInto(buf, at)
                    level.of(buf, at, at + half).let { post { events.level(it) } }
                }
                if (n < heard.size) continue
                val chunk = buf.copyOf()
                val db = ClaudeSpeech.dbfs(chunk)
                if (endpointer.speaking) {
                    utterance.write(chunk)
                    live?.add(chunk)
                    archive?.write(heard)
                } else {
                    lead.add(chunk)
                    if (archive != null) heardLead.add(heard.copyOf())
                }
                when (endpointer.feed(db)) {
                    ClaudeSpeech.Endpointer.Event.Speech -> {
                        val started = Live(language, keyterms)
                        lead.drain().forEach {
                            utterance.write(it)
                            started.add(it)
                        }
                        heardLead.drain().forEach { archive?.write(it) }
                        live = started
                        post { events.speech() }
                    }
                    ClaudeSpeech.Endpointer.Event.End, ClaudeSpeech.Endpointer.Event.TooLong -> {
                        end(live, utterance.toByteArray(), language, keyterms, archive, rec)
                        live = null
                        utterance.reset()
                        recording = false
                    }
                    ClaudeSpeech.Endpointer.Event.NothingSaid -> recording = false
                    null -> live?.flush(force = false)
                }
            }
            // Stopped mid-utterance: what was said still counts.
            if (!cancelled && endpointer.speaking && utterance.size() > frame * 3) end(live, utterance.toByteArray(), language, keyterms, archive, rec)
            else live?.abandon()
        } finally {
            rec.close()
            micEnded()
        }
    }

    private fun micEnded() {
        post {
            micDone = true
            maybeClose()
        }
    }

    private fun maybeClose() {
        if (micDone && pending == 0 && !closedSent) {
            closedSent = true
            events.closed()
        }
    }

    /**
     * An utterance ended: the last piece of its session, whose answer is the
     * transcript, or the whole of it in one request if the session broke.
     * After the ones before it.
     */
    private fun end(live: Live?, whole: ByteArray, language: String, keyterms: () -> List<String>, archive: ByteArrayOutputStream?, rec: Audio) {
        val endedMs = System.currentTimeMillis()
        // While it still records.
        val info = rec.info
        val rate = rec.rate
        post {
            pending++
            events.writing()
        }
        live?.flush(force = true, final = true)
        uploads.execute {
            val streamed = live?.result
            val result = try {
                Result.success(streamed ?: transcribe(whole, language, keyterms()).also { if (live != null) Log.i(TAG, "voice session lost, sent the utterance whole") })
            } catch (e: Exception) {
                Log.w(TAG, "transcription failed", e)
                Result.failure(e)
            }
            // Also what couldn't be written down: that is the speech worth having.
            if (archive != null && !cancelled) {
                Recordings.dictation(context, archive.toByteArray(), rate, info, language, if (streamed != null) model else ClaudeSpeech.MODEL, result.getOrDefault(""), if (audio == null) "phone" else "watch", endedMs)
            }
            post {
                pending--
                result.onSuccess { if (it.isNotBlank()) events.utterance(it.trim()) }
                result.onFailure { events.failed(it.message ?: "Claude could not write it down.") }
                maybeClose()
            }
        }
    }

    /**
     * One utterance streamed as it is said: a voice session on the gateway,
     * its pieces sent one after the other on [uploads] (every [PIECE_MS],
     * none while one is still on its way). [result] is the final piece's
     * transcript, null if the session broke.
     */
    private inner class Live(private val language: String, private val keyterms: () -> List<String>) {
        private val id = UUID.randomUUID().toString()
        private val unsent = ByteArrayOutputStream()
        private var seq = -1
        private var flushedAt = 0L
        private val inFlight = AtomicInteger()
        @Volatile private var broken = false
        @Volatile private var cookie: String? = null
        @Volatile var result: String? = null
            private set

        /** More audio of the utterance (the mic's thread). */
        fun add(chunk: ByteArray) = unsent.write(chunk)

        /** The audio since the last piece as the next piece, when it is time (the mic's thread). */
        fun flush(force: Boolean, final: Boolean = false) {
            if (broken) return
            val now = SystemClock.elapsedRealtime()
            if (!force && (now - flushedAt < PIECE_MS || inFlight.get() > 0 || unsent.size() == 0)) return
            flushedAt = now
            val pcm = unsent.toByteArray()
            unsent.reset()
            val n = ++seq
            inFlight.incrementAndGet()
            uploads.execute {
                try {
                    if (!broken) {
                        val terms = if (n == 0) keyterms() else emptyList()
                        // The last piece's answer is the final transcript; earlier pieces show what was heard so far.
                        val text = send(ClaudeSpeech.piece(pcm, id, n, final, language, terms, model), timed = final)
                        if (final) result = text
                        else if (text.isNotBlank()) post { events.partial(text.trim()) }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "voice session piece $n failed", e)
                    broken = true
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }

        /** No more of this utterance: the session idles out on the gateway. */
        fun abandon() {
            broken = true
        }

        private fun send(body: String, timed: Boolean): String {
            val (text, setCookie) = request(body, cookie, timed)
            // The gateway's sticky cookie keeps the session's pieces on one gateway.
            if (setCookie != null) cookie = setCookie
            return text
        }
    }

    /** The utterance [pcm] written down in one request, by Claude's dictation. */
    private fun transcribe(pcm: ByteArray, language: String, keyterms: List<String>): String =
        request(ClaudeSpeech.body(pcm, language, keyterms), null, timed = true).first

    /** One request to the gateway: the answer's text and the gateway's sticky cookie, if it set one. */
    private fun request(body: String, cookie: String?, timed: Boolean): Pair<String, String?> {
        val key = Settings.assistantApiKey(context)
        if (key.isEmpty()) throw IOException("No gateway key (assistant_api_key).")
        val conn = URL(Settings.assistantUrl(context).trimEnd('/') + "/v1/chat/completions").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 60_000
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer $key")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("X-Fleet-Host", Settings.deviceName(context))
            if (cookie != null) conn.setRequestProperty("Cookie", cookie)
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            if (code != 200) {
                val why = conn.errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
                Log.w(TAG, "speech to text answered HTTP $code: ${why.take(300)}")
                throw IOException(if (code == 503) "No Claude account is free to write it down." else "Claude's dictation failed (HTTP $code).")
            }
            val sticky = conn.headerFields["Set-Cookie"]?.firstOrNull { it.startsWith("cliproxy=") }?.substringBefore(';')
            if (timed) Log.i(TAG, "claude-voice timing: ${conn.getHeaderField("X-Claude-Voice-Timing")}")
            return Cleanup.content(conn.inputStream.use { it.readBytes().decodeToString() }) to sticky
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val TAG = "PrismVoice"
        private const val LATENCY = at.quickme.prism.assistant.AssistantSession.LATENCY

        /** How long the dictation waits for the mic the press opened to record, before it opens one itself. */
        private const val PRESS_WAIT_MS = 1000L

        /** How much of the shared recording before the dictation's start tells the room's noise: 3 s. */
        private const val FLOOR_MS = 3000L

        /** How often a piece of the utterance being said goes up. */
        private const val PIECE_MS = 300L

        /** One upload at a time, so pieces and utterances arrive in order. */
        private val uploads = Executors.newSingleThreadExecutor { Thread(it, "claude-voice-upload").apply { isDaemon = true } }

        @Volatile private var cachedNames: Pair<Long, List<String>>? = null

        /**
         * The owner's Google Contacts' names and nicknames, starred ones
         * first, for the recognizer (it takes about 1 KB of them) and the
         * cleanup (assistant/PhoneIndex.kt keeps them; the phone's own
         * contact list isn't read). Taken at most every ten minutes.
         */
        fun names(context: Context): List<String> {
            val now = System.currentTimeMillis()
            cachedNames?.let { (at, list) -> if (now - at < 600_000) return list }
            val names = LinkedHashSet<String>()
            for (p in at.quickme.prism.assistant.PhoneIndex.people(context)) {
                (listOf(p.name) + p.nicknames).map { it.trim() }.filter { it.length in 2..60 }.forEach { names += it }
            }
            return names.toList().also { if (it.isNotEmpty()) cachedNames = now to it }
        }
    }
}
