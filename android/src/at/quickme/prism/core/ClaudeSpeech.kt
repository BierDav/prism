// Speech to text through the owner's gateway with Claude's dictation: the
// gateway's Claude Voice plugin (cliproxyapi-plugins, claude-voice) takes an
// utterance as input_audio on Chat Completions, as the model claude-voice,
// and streams it to the dictation Claude Code uses, on whichever Claude
// subscription account the gateway has free. Unlike Google's recognizer on
// the phone, it takes German (language=de also writes English and mixed
// speech well), punctuates, writes numbers as digits, and expects the names
// it is given (keyterms: the owner's contacts).
//
// The phone records 16 kHz mono PCM and streams each utterance as it is
// said, in pieces of a voice session (piece), so it is written down while
// the speaker talks; it ends the utterance itself (Endpointer) after a moment
// of quiet, and the last piece's answer is the transcript. If a session
// breaks, the whole utterance goes in one request (body).
//
// The gateway's Gemini Free plugin takes the same requests as the model GEMINI
// (Settings.speechModel). It writes down nothing before the last piece.
//
// What's here has no Android: the request, the WAV it carries and the
// endpointing.

package at.quickme.prism.core

import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Base64
import kotlin.math.log10
import kotlin.math.sqrt

object ClaudeSpeech {
    /** The gateway's model for Claude's dictation. */
    const val MODEL = "claude-voice"

    /** Google's speech to text, on the owner's Gemini Free accounts. */
    const val GEMINI = "gcp/gemini-transcribe-1"

    const val SAMPLE_RATE = 16_000

    /** One frame of audio as the endpointer sees it: 100 ms of 16-bit samples. */
    const val FRAME_BYTES = SAMPLE_RATE / 10 * 2

    /**
     * The quiet that ends an utterance. One second cut the owner off when
     * they paused to think mid-sentence; 1.5 s waits that pause out.
     */
    const val SILENCE_MS = 1500

    /** The Chat Completions request that asks for [pcm] (16 kHz mono 16-bit) to be written down. */
    fun body(pcm: ByteArray, language: String, keyterms: List<String>, model: String = MODEL): String = buildJsonObject {
        put("model", model)
        put("language", language.ifBlank { "de" })
        putJsonArray("keyterms") { keyterms.filter { it.isNotBlank() }.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
        putJsonArray("messages") {
            addJsonObject {
                put("role", "user")
                putJsonArray("content") {
                    addJsonObject {
                        put("type", "input_audio")
                        putJsonObject("input_audio") {
                            put("format", "wav")
                            put("data", Base64.getEncoder().encodeToString(wav(pcm)))
                        }
                    }
                }
            }
        }
    }.toString()

    /**
     * One piece of a voice session (the plugin's voice_session): the audio
     * recorded since the last piece, as raw 16 kHz mono PCM. Piece 0 opens the
     * session's stream, so it alone carries the language and the names;
     * the [final] piece ends it and is answered with the whole transcript.
     */
    fun piece(pcm: ByteArray, session: String, seq: Int, final: Boolean, language: String, keyterms: List<String>, model: String = MODEL): String = buildJsonObject {
        put("model", model)
        if (seq == 0) {
            put("language", language.ifBlank { "de" })
            putJsonArray("keyterms") { keyterms.filter { it.isNotBlank() }.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
        }
        putJsonObject("voice_session") {
            put("id", session)
            put("seq", seq)
            put("final", final)
        }
        putJsonArray("messages") {
            addJsonObject {
                put("role", "user")
                putJsonArray("content") {
                    if (pcm.isNotEmpty()) addJsonObject {
                        put("type", "input_audio")
                        putJsonObject("input_audio") {
                            put("format", "pcm16")
                            put("data", Base64.getEncoder().encodeToString(pcm))
                        }
                    }
                }
            }
        }
    }.toString()

    /** A WAV file of 16 kHz mono 16-bit [pcm]. */
    fun wav(pcm: ByteArray): ByteArray {
        val out = ByteArray(44 + pcm.size)
        fun int(at: Int, v: Int) {
            for (i in 0 until 4) out[at + i] = (v ushr (8 * i)).toByte()
        }
        fun short(at: Int, v: Int) {
            out[at] = v.toByte()
            out[at + 1] = (v ushr 8).toByte()
        }
        "RIFF".toByteArray().copyInto(out, 0)
        int(4, 36 + pcm.size)
        "WAVEfmt ".toByteArray().copyInto(out, 8)
        int(16, 16)
        short(20, 1)
        short(22, 1)
        int(24, SAMPLE_RATE)
        int(28, SAMPLE_RATE * 2)
        short(32, 2)
        short(34, 16)
        "data".toByteArray().copyInto(out, 36)
        int(40, pcm.size)
        pcm.copyInto(out, 44)
        return out
    }

    /**
     * The voice's level for the listening bars, 0 to 1, as Gemini computes it
     * (the Google app's foln and fpfg, which feed its WaveView). It is not
     * the absolute loudness but how far the voice stands above the room: the
     * RMS of a piece of audio (its DC offset removed) against a noise floor.
     * The floor starts at 75 and moves 5 % of the way toward the RMS per
     * piece when the piece is quieter, and only 0.1 % when it is louder.
     * Then 10·log10(rms / floor), from -2 to 10 dB, gives 0 to 100 in whole
     * steps. Android's recognizer reports this same dB as onRmsChanged.
     */
    class Level {
        private var floor = 75f

        fun of(pcm: ByteArray, from: Int = 0, to: Int = pcm.size): Float {
            var sum = 0L
            var squares = 0L
            var n = 0
            var i = from
            while (i + 1 < to) {
                val s = (pcm[i + 1].toInt() shl 8) + (pcm[i].toInt() and 0xff)
                sum += s
                squares += s.toLong() * s
                n++
                i += 2
            }
            if (n == 0) return 0f
            val rms = sqrt(maxOf(0.0, (squares.toDouble() * n - sum.toDouble() * sum) / (n.toDouble() * n))).toFloat()
            floor = if (floor < rms) floor * 0.999f + rms * 0.001f else floor * 0.95f + rms * 0.05f
            val ratio = if (floor > 0f) rms / floor else 0f
            val db = if (ratio > 1e-6f) 10f * log10(ratio) else -120f
            return ((db.coerceIn(-2f, 10f) + 2f) * 100f / 12f).toInt() / 100f
        }
    }

    /** A frame's loudness in dBFS (-90 for silence). */
    fun dbfs(pcm: ByteArray, from: Int = 0, to: Int = pcm.size): Double {
        var sum = 0.0
        var n = 0
        var i = from
        while (i + 1 < to) {
            val s = (pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)
            sum += s.toDouble() * s
            n++
            i += 2
        }
        if (n == 0) return -90.0
        return (20 * log10(maxOf(sqrt(sum / n), 1.0) / 32768.0)).coerceAtLeast(-90.0)
    }

    /**
     * Where an utterance starts and ends, from each frame's loudness: speech
     * is a few frames well above the room's noise floor, which it follows
     * slowly (once speech began, only down); the utterance ends after
     * [silenceMs] of quiet once speech was heard, or gives up after [waitMs]
     * without any.
     *
     * [floor]: the room's noise, when known from before the audio starts
     * (the wake word's recording, [floorOf]); else the first frame's. Audio
     * that starts mid-speech (right after "Sarah") needs it: speech taken
     * for the floor would never stand out of it.
     */
    class Endpointer(
        private val frameMs: Int = 100,
        private val silenceMs: Int = SILENCE_MS,
        private val waitMs: Int = 8000,
        private val maxMs: Int = 120_000,
        floor: Double = Double.NaN,
    ) {
        enum class Event { Speech, End, NothingSaid, TooLong }

        private var floor = minOf(floor, -45.0)
        private var loud = 0
        private var quietMs = 0
        private var elapsed = 0
        var speaking = false
            private set

        /** The next frame's loudness; an event when something changed. */
        fun feed(db: Double): Event? {
            elapsed += frameMs
            // The first frame sets the floor, at most -45 dBFS: a steady room
            // noise is learnt at once, and talking straight away still counts.
            if (floor.isNaN()) floor = minOf(db, -45.0)
            val voiced = db > maxOf(floor + 12, -48.0)
            // The floor follows quiet frames quickly and loud ones hardly. Once
            // speech began it only falls: soft syllables and the dips between
            // words lifted it into the voice, which then counted as quiet and
            // cut the owner off mid-sentence after a few seconds. A room loud
            // enough to count as speech (from the start, or louder since)
            // ends at [maxMs], or with a tap.
            if (!speaking || db < floor) floor = if (voiced) floor + (db - floor) * 0.01 else floor + (db - floor) * 0.2
            if (!speaking) {
                loud = if (voiced) loud + 1 else 0
                if (loud >= 2) {
                    speaking = true
                    quietMs = 0
                    return Event.Speech
                }
                return if (elapsed >= waitMs) Event.NothingSaid else null
            }
            quietMs = if (voiced) 0 else quietMs + frameMs
            if (quietMs >= silenceMs) return Event.End
            return if (elapsed >= maxMs) Event.TooLong else null
        }

        companion object {
            /** The room's noise in [pcm]: its quietest frame of [frameBytes]; NaN without a whole frame. */
            fun floorOf(pcm: ByteArray, frameBytes: Int = FRAME_BYTES): Double {
                var floor = Double.NaN
                var at = 0
                while (at + frameBytes <= pcm.size) {
                    val db = dbfs(pcm, at, at + frameBytes)
                    if (floor.isNaN() || db < floor) floor = db
                    at += frameBytes
                }
                return floor
            }
        }
    }
}
