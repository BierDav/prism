// The assistant's voice, on a plain JVM: what the speaker reads of an answer
// and the requests that turn it into speech. The voice is Gemini 3.8 Flash
// TTS's en-gb-csagent-7 (a Winchester English speaker from its voice
// catalog) with a warm, conversational style, on the owner's free Gemini keys
// behind the gateway (CLIProxyAPI's Gemini Free provider, pool gcp): the
// phone posts Gemini's generateContent to {assistant_url}/v1beta/models/
// gcp/gemini-3.8-flash-tts:generateContent and gets 24 kHz mono 16-bit WAV.
//
// An answer is read in pieces, asked for [AHEAD] at a time and played in
// order: the first sentence alone, so speech starts after one quick request,
// then a sentence or two each. Every request takes about two seconds
// whatever its length, and a long one more (266 characters: 5.6 s), so a
// first sentence followed by one long piece left 1.6 s of silence between
// them; short pieces, made together, follow one another without a gap
// (measured through the gateway). The model reads its text word for word,
// so Markdown is taken out first. Its audio has a faint noise floor between
// words (about -65 dBFS); [gate] silences what is quieter than speech.

package at.quickme.prism.core

import at.quickme.prism.assistant.core.Markdown
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Base64
import kotlin.math.sqrt

object Speech {
    /** The gateway's model (the Gemini Free pool's gemini-3.8-flash-tts). */
    const val MODEL = "gcp/gemini-3.8-flash-tts"

    /** Gemini's catalog voice: a Winchester English speaker. */
    const val VOICE = "en-gb-csagent-7"

    /** How it is said (Gemini TTS's speech_metadata.style). */
    const val STYLE = "warm, relaxed and conversational, like a friendly personal assistant"

    const val SAMPLE_RATE = 24_000

    /** The first piece ends after its first sentence, if that comes before this many characters. */
    const val FIRST_CHARS = 180

    /** The later pieces: sentences together up to this many characters (a sentence or two). */
    const val PIECE_CHARS = 250

    /** How many pieces are asked for at once, ahead of the one playing. */
    const val AHEAD = 3

    /** At most this much of an answer is read; a longer one is cut at a sentence. */
    const val MAX_CHARS = 4_000

    /** The path of the request, after the gateway's base URL. */
    const val PATH = "/v1beta/models/$MODEL:generateContent"

    /** The words of [markdown] as they are said: no Markdown, links by their text, no code blocks. */
    fun spoken(markdown: String): String {
        val parts = Markdown.parse(markdown).mapNotNull { b ->
            when (b) {
                is Markdown.Block.Paragraph -> words(b.spans)
                is Markdown.Block.Heading -> words(b.spans)?.let { if (it.last() in ".!?:") it else "$it." }
                is Markdown.Block.Item -> words(b.spans)?.let { if (it.last() in ".!?:;,") it else "$it." }
                is Markdown.Block.Code -> null
            }
        }
        return parts.joinToString(" ").replace(Regex("""\s+"""), " ").trim()
    }

    private fun words(spans: List<Markdown.Span>): String? =
        spans.joinToString("") { s -> if (s.link != null && s.text.startsWith("http")) "the link" else s.text }
            .replace(Regex("""https?://\S+"""), "the link")
            .trim().takeIf { it.isNotEmpty() }

    private val sentenceEnd = Regex("""(?<=[.!?…])\s+""")

    /**
     * [text] in the pieces it is read in: the first sentence alone (when it is
     * short), then sentences together up to [PIECE_CHARS]; a sentence longer
     * than that is a piece of its own. At most [MAX_CHARS] in all.
     */
    fun pieces(text: String): List<String> {
        val sentences = text.trim().split(sentenceEnd).map { it.trim() }.filter { it.isNotEmpty() }
        val out = ArrayList<String>()
        val piece = StringBuilder()
        var total = 0
        for ((i, s) in sentences.withIndex()) {
            if (total + s.length > MAX_CHARS && total > 0) break
            total += s.length + 1
            if (i == 0 && s.length <= FIRST_CHARS) {
                out.add(s)
                continue
            }
            if (piece.isNotEmpty() && piece.length + 1 + s.length > PIECE_CHARS) {
                out.add(piece.toString())
                piece.clear()
            }
            if (piece.isNotEmpty()) piece.append(' ')
            piece.append(s)
        }
        if (piece.isNotEmpty()) out.add(piece.toString())
        return out
    }

    /** The generateContent request that says [text]. */
    fun body(text: String): String = buildJsonObject {
        putJsonArray("contents") {
            add(buildJsonObject {
                put("role", "user")
                putJsonArray("parts") {
                    add(buildJsonObject {
                        put("text", text)
                        putJsonObject("speechMetadata") { put("style", STYLE) }
                    })
                }
            })
        }
        putJsonObject("generationConfig") {
            putJsonArray("responseModalities") { add("AUDIO") }
            putJsonObject("speechConfig") {
                putJsonObject("voiceConfig") {
                    putJsonObject("prebuiltVoiceConfig") { put("voiceName", VOICE) }
                }
            }
        }
    }.toString()

    private val json = Json { ignoreUnknownKeys = true }

    /** The audio of a generateContent answer: its first inline data, decoded (WAV). */
    fun audio(answer: String): ByteArray {
        val root = json.parseToJsonElement(answer).jsonObject
        val parts = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
            ?.get("content")?.jsonObject?.get("parts")?.jsonArray.orEmpty()
        val data = parts.firstNotNullOfOrNull { p -> (p.jsonObject["inlineData"] as? JsonObject)?.get("data")?.jsonPrimitive?.content }
            ?: throw IllegalArgumentException("The answer has no audio")
        return Base64.getDecoder().decode(data)
    }

    /**
     * The samples of a WAV file (16-bit PCM): its data chunk. Bytes that
     * aren't RIFF are taken as samples already (Gemini's raw audio/l16).
     */
    fun pcm(wav: ByteArray): ByteArray {
        if (wav.size < 12 || String(wav, 0, 4, Charsets.US_ASCII) != "RIFF" || String(wav, 8, 4, Charsets.US_ASCII) != "WAVE") return wav
        var at = 12
        while (at + 8 <= wav.size) {
            val id = String(wav, at, 4, Charsets.US_ASCII)
            val size = (wav[at + 4].toInt() and 0xff) or ((wav[at + 5].toInt() and 0xff) shl 8) or
                ((wav[at + 6].toInt() and 0xff) shl 16) or ((wav[at + 7].toInt() and 0xff) shl 24)
            val start = at + 8
            if (id == "data") return wav.copyOfRange(start, minOf(wav.size, start + size.coerceAtLeast(0)).let { it - (it - start) % 2 })
            at = start + size + (size and 1)
        }
        throw IllegalArgumentException("The WAV file has no data")
    }

    /** Below this level (dBFS, per 10 ms) is the TTS's noise floor, not speech. */
    const val GATE_DBFS = -58.0

    /**
     * [pcm] (16-bit little-endian) with the quiet between words silenced:
     * 10 ms frames under [GATE_DBFS] fade to silence and back over a frame,
     * so nothing clicks; speech, quiet consonants included, stays.
     */
    fun gate(pcm: ByteArray, rate: Int = SAMPLE_RATE): ByteArray {
        val n = pcm.size / 2
        val frame = rate / 100
        if (n == 0 || frame == 0) return pcm
        val frames = (n + frame - 1) / frame
        val threshold = 32768.0 * Math.pow(10.0, GATE_DBFS / 20)
        val open = BooleanArray(frames) { f ->
            var sum = 0.0
            val end = minOf(n, (f + 1) * frame)
            for (i in f * frame until end) {
                val s = sample(pcm, i).toDouble()
                sum += s * s
            }
            sqrt(sum / (end - f * frame)) >= threshold
        }
        // A frame either side of speech stays open: soft starts and ends.
        val keep = BooleanArray(frames) { f -> open[f] || (f > 0 && open[f - 1]) || (f + 1 < frames && open[f + 1]) }
        val out = pcm.copyOf()
        for (f in 0 until frames) {
            if (keep[f]) continue
            val start = f * frame
            val end = minOf(n, start + frame)
            // Out of the sound before, back into the sound after.
            val after = f > 0 && keep[f - 1]
            val before = f + 1 < frames && keep[f + 1]
            for (i in start until end) {
                val t = (i - start).toDouble() / (end - start)
                val gain = when {
                    after && before -> kotlin.math.abs(1 - 2 * t)
                    after -> 1 - t
                    before -> t
                    else -> 0.0
                }
                val v = (sample(pcm, i) * gain).toInt()
                out[2 * i] = v.toByte()
                out[2 * i + 1] = (v shr 8).toByte()
            }
        }
        return out
    }

    private fun sample(pcm: ByteArray, i: Int): Int = (pcm[2 * i].toInt() and 0xff) or (pcm[2 * i + 1].toInt() shl 8)
}
