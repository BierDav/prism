// What a recording is made of (recordings/): the two sides of a Live
// conversation on one clock, and what the server is told of it.

package at.quickme.prism

import at.quickme.prism.recordings.RecordingInfo
import at.quickme.prism.recordings.SaidLine
import at.quickme.prism.recordings.SaidLines
import at.quickme.prism.recordings.TwoTracks
import at.quickme.prism.recordings.uploadRecording
import java.io.File
import java.io.IOException
import kotlin.io.path.createTempDirectory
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

    @Test fun ratesMeet() {
        assertContentEquals(shortArrayOf(2, 6), TwoTracks.resample(shortArrayOf(1, 3, 5, 7), 48_000, 24_000))
        assertContentEquals(shortArrayOf(1, 2), TwoTracks.resample(shortArrayOf(1, 2), 24_000, 24_000))
        assertEquals(240, TwoTracks.resample(ShortArray(441), 44_100, 24_000).size)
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
            val ogg = File(dir, "test.ogg").apply { writeText("OggS") }
            val size = """{"bytes":4}"""
            for (reply in listOf(null, "OK", """{"object":"s3://voice/another.ogg"}""")) {
                assertFailsWith<IOException> {
                    uploadRecording(meta) { path, _, _ ->
                        if (path == "test/audio") size else reply ?: throw IOException("lost reply")
                    }
                }
                assertTrue(meta.exists() && ogg.exists())
            }
            val sent = mutableListOf<String>()
            uploadRecording(meta) { path, data, type ->
                sent += "$path $type ${data.decodeToString()}"
                if (path == "test/audio") size else """{"object":"s3://voice/test.ogg"}"""
            }
            assertEquals(listOf("test/audio audio/ogg OggS", "test application/json {}"), sent)
            assertFalse(meta.exists() || ogg.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    private companion object {
        val PHONE = RecordingInfo(
            kind = "live", source = "phone", startedMs = 1_798_485_300_000, durationMs = 61_500, channels = listOf("owner", "prism"),
            bytes = 47, model = "gpt-live", conversationId = "chat-1", callId = "call-1", part = 1,
            said = listOf(SaidLine("owner", "Wie spät ist es?", 1_200), SaidLine("prism", "It is a quarter past eight.", 3_400)),
        )
    }
}
