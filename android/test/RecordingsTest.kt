// What a recording is made of (recordings/): the two sides of a Live
// conversation on one clock, and what the server is told of it.

package at.quickme.prism

import at.quickme.prism.core.Narrow
import at.quickme.prism.recordings.FlacHeader
import at.quickme.prism.recordings.RecordingInfo
import at.quickme.prism.recordings.SaidLine
import at.quickme.prism.recordings.SaidLines
import at.quickme.prism.recordings.ToRate
import at.quickme.prism.recordings.TwoTracks
import at.quickme.prism.recordings.uploadRecording
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

class RecordingsTest {
    /** One sample a millisecond keeps the numbers readable. */
    private val tracks = TwoTracks(rate = 1_000)
    private val out = ArrayList<Short>()

    private fun add(track: Int, value: Int, count: Int, now: Long) {
        tracks.add(track, ShortArray(count) { value.toShort() }, count, now)
        out += tracks.take().toList()
    }

    private fun side(track: Int) = out.filterIndexed { i, _ -> i % 2 == track }.map { it.toInt() }

    private fun rest() {
        out += tracks.take(all = true).toList()
    }

    @Test fun whatWasHeardTogetherIsTogether() {
        // The owner talks for 3 s; Prism answers from 1 s to 1.5 s and again from 2.4 s to 2.5 s.
        for (ms in 20L..3_000L step 20) {
            add(TwoTracks.OWNER, 1, 20, now = 5_000 + ms)
            if (ms in 1_020..1_500 || ms in 2_420..2_500) add(TwoTracks.PRISM, 2, 20, now = 5_000 + ms)
        }
        rest()
        assertEquals(List(3_000) { 1 }, side(TwoTracks.OWNER))
        assertEquals(List(3_000) { if (it in 1_000..<1_500 || it in 2_400..<2_500) 2 else 0 }, side(TwoTracks.PRISM))
        assertEquals(3_000, tracks.lengthMs)
    }

    @Test fun aLateThreadLosesNothing() {
        for (ms in 20L..1_000L step 20) add(TwoTracks.OWNER, 1, 20, now = ms)
        // Stalled for 600 ms, then all of it at once.
        repeat(30) { add(TwoTracks.OWNER, 2, 20, now = 1_600) }
        rest()
        assertEquals(List(1_000) { 1 } + List(600) { 2 }, side(TwoTracks.OWNER))
    }

    @Test fun aMuteIsSilenceAndASecondRecorderIsHeardOnce() {
        add(TwoTracks.OWNER, 1, 100, now = 100)
        add(TwoTracks.OWNER, 3, 100, now = 5_000)
        // Two seconds that another recorder has given already.
        add(TwoTracks.OWNER, 4, 2_000, now = 5_000)
        rest()
        val owner = side(TwoTracks.OWNER)
        assertEquals(List(100) { 1 } + List(4_800) { 0 } + List(100) { 3 }, owner)
    }

    @Test fun itSaysWhereWhatIsAddedBegins() {
        assertEquals(0, tracks.add(TwoTracks.OWNER, ShortArray(100), 100, 100))
        assertEquals(100, tracks.add(TwoTracks.OWNER, ShortArray(50), 50, 150))
        assertEquals(4_900, tracks.add(TwoTracks.OWNER, ShortArray(100), 100, 5_000))
    }

    /** [ms] of a tone that is [hz] high at [rate]. */
    private fun tone(hz: Double, rate: Int, ms: Int) =
        ShortArray(rate * ms / 1_000) { (8_000 * sin(2 * PI * hz * it / rate)).roundToInt().toShort() }

    /** How far [got] is from [should], as a part of it, away from the edges. */
    private fun off(should: ShortArray, got: ShortArray): Double {
        assertEquals(should.size, got.size)
        var error = 0.0
        var power = 0.0
        for (i in 2_000 until should.size - 2_000) {
            error += (should[i] - got[i]).toDouble().pow(2)
            power += should[i].toDouble().pow(2)
        }
        return sqrt(error / power)
    }

    @Test fun wideAudioIsTheSameToneAndNothingElse() {
        for ((from, hz) in listOf(16_000 to 440.0, 16_000 to 5_000.0, 24_000 to 8_000.0)) {
            // It comes out 16 samples late.
            val wide = ToRate(from, 48_000).of(tone(hz, from, 500) + ShortArray(16)).drop(16 * (48_000 / from)).toShortArray()
            val off = off(tone(hz, 48_000, 500), wide)
            assertTrue(off < 0.01, "$from Hz, $hz: $off")
        }
        assertContentEquals(shortArrayOf(1, 2), ToRate(48_000, 48_000).of(shortArrayOf(1, 2)))
        assertEquals(480, ToRate(44_100, 48_000).of(ShortArray(441)).size)
    }

    @Test fun piecesLeaveNoSeams() {
        val pcm = tone(1_000.0, 24_000, 200)
        val pieces = ToRate(24_000, 48_000)
        val joined = pcm.toList().chunked(480).flatMap { pieces.of(it.toShortArray()).toList() }
        assertEquals(ToRate(24_000, 48_000).of(pcm).toList(), joined)
    }

    @Test fun theRecognizerHearsTheSameSpeechAndNothingAboveIt() {
        val narrow = Narrow()
        // In pieces as the microphone gives them, 24 samples late.
        fun of(hz: Double) = tone(hz, 48_000, 500).toList().chunked(2_400).flatMap { narrow.of(it.toShortArray()).toList() }.toShortArray()
        for (hz in listOf(200.0, 3_000.0, 6_500.0)) {
            val should = tone(hz, 16_000, 500)
            val off = off(ShortArray(should.size) { if (it < 24) 0 else should[it - 24] }, of(hz))
            assertTrue(off < 0.01, "$hz: $off")
        }
        // Otherwise it would come back as a tone of 6 or 1 kHz.
        for (hz in listOf(10_000.0, 15_000.0)) assertTrue(of(hz).drop(100).all { abs(it.toInt()) < 20 }, "$hz")
        val pcm = byteArrayOf(9, 9) + tone(500.0, 48_000, 10).flatMap { listOf(it.toByte(), (it.toInt() shr 8).toByte()) }
        val bytes = Narrow().of(pcm, 2)
        assertEquals(Narrow().of(tone(500.0, 48_000, 10)).toList(), List(bytes.size / 2) { ((bytes[it * 2].toInt() and 255) or (bytes[it * 2 + 1].toInt() shl 8)).toShort() })
    }

    @Test fun aFlacFileSaysHowLongItIs() {
        val header = "fLaC".encodeToByteArray() + byteArrayOf(0, 0, 0, 34) + ByteArray(34) { -1 }
        assertTrue(FlacHeader.valid(header))
        assertFalse(FlacHeader.valid(header.copyOf(41)))
        FlacHeader.setLength(header, 0x3_0000_0102)
        assertContentEquals(byteArrayOf(-1, 0xF3.toByte(), 0, 0, 1, 2, -1), header.copyOfRange(20, 27))
    }

    @Test fun aReplyCutOffIsWrittenOnce() {
        val said = SaidLines()
        said.add("owner", " Wie spät ist es? ", 1_200)
        said.add("prism", "It is a quarter past eight, and", 3_400, "r1")
        said.add("prism", "It is a quarter past eight.", 5_000, "r1")
        said.add("prism", "Lost", 6_000, "r2")
        said.add("prism", "", 6_500, "r2")
        assertEquals(PHONE.said, said.all())
    }

    @Test fun theServerTakesWhatThePhoneSays() {
        // worker/src/recordings/tests.rs stores this very file.
        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "worker/src/recordings/phone-recording.json") }.first { it.exists() }
        val json = Json
        assertEquals(json.parseToJsonElement(file.readText()), json.parseToJsonElement(json.encodeToString(RecordingInfo.serializer(), PHONE)))
        // The server files it by the day in its ID.
        assertTrue(Regex("20261228T191500Z-[0-9a-f]{12}").matches(RecordingInfo.id(PHONE.startedMs)))
    }

    @Test fun onlyAnAcknowledgedRowRemovesTheLocalPair() = runBlocking {
        val dir = createTempDirectory().toFile()
        try {
            val meta = File(dir, "test.json").apply { writeText("{}") }
            val flac = File(dir, "test.flac").apply { writeText("fLaC") }
            val size = """{"bytes":4}"""
            for (reply in listOf(null, "OK", """{"object":"s3://voice/another.ogg"}""")) {
                assertFailsWith<IOException> {
                    uploadRecording(meta) { path, _, _ ->
                        if (path == "test/audio") size else reply ?: throw IOException("lost reply")
                    }
                }
                assertTrue(meta.exists() && flac.exists())
            }
            val sent = mutableListOf<String>()
            uploadRecording(meta) { path, data, type ->
                sent += "$path $type ${data.decodeToString()}"
                if (path == "test/audio") size else """{"object":"s3://voice/test.flac"}"""
            }
            assertEquals(listOf("test/audio audio/flac fLaC", "test application/json {}"), sent)
            assertFalse(meta.exists() || flac.exists())

            // From before FLAC, still waiting.
            meta.writeText("{}")
            File(dir, "test.ogg").writeText("OggS")
            sent.clear()
            uploadRecording(meta) { path, _, type ->
                sent += type
                if (path == "test/audio") size else """{"object":"s3://voice/test.ogg"}"""
            }
            assertEquals(listOf("audio/ogg", "application/json"), sent)
        } finally {
            dir.deleteRecursively()
        }
    }

    private companion object {
        val PHONE = RecordingInfo(
            kind = "live", source = "phone", startedMs = 1_798_485_300_000, durationMs = 61_500, channels = listOf("owner", "prism"),
            bytes = 42, sampleRate = 48_000, capture = "unprocessed", input = "builtin", deviceRate = 48_000, rawFromMs = 240, model = "gpt-live", conversationId = "chat-1", callId = "call-1", part = 1,
            said = listOf(SaidLine("owner", "Wie spät ist es?", 1_200), SaidLine("prism", "It is a quarter past eight.", 3_400)),
        )
    }
}
