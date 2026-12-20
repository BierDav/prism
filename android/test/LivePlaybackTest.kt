import at.quickme.prism.assistant.LivePlayback
import at.quickme.prism.assistant.LiveRenderReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LivePlaybackTest {
    @Test
    fun resyncDropsStaleReferenceAudioButKeepsTheSpeakerQueue() {
        val reference = LiveRenderReference()
        val samples = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val frame = ByteArray(2)
        reference.begin()
        reference.write(samples, 0, 8)
        reference.updateHead(2)
        reference.updateHead(6)
        reference.read(frame)
        assertContentEquals(byteArrayOf(3, 4), frame)
        reference.resync()
        reference.read(frame)
        assertContentEquals(byteArrayOf(7, 8), frame)
        reference.resync()
        reference.read(frame)
        assertContentEquals(ByteArray(2), frame)
    }

    @Test
    fun rebuildingTheTrackReplaysOnlyUnheardSamples() {
        val reply = LivePlayback()
        val buffer = ByteArray(4)
        assertTrue(reply.append(byteArrayOf(1, 2, 3, 4)))
        assertTrue(reply.append(byteArrayOf(5, 6)))
        reply.finish()
        assertEquals(4, reply.take(buffer, buffer.size))
        reply.played(2)
        assertEquals(2, reply.take(buffer, buffer.size))
        reply.rewind()
        assertEquals(2, reply.take(buffer, buffer.size))
        assertContentEquals(byteArrayOf(3, 4), buffer.copyOf(2))
        assertEquals(2, reply.take(buffer, buffer.size))
        assertContentEquals(byteArrayOf(5, 6), buffer.copyOf(2))
        assertFalse(reply.done)
        reply.played(6)
        assertTrue(reply.done)
    }

    @Test
    fun referenceTracksPartialWritesAndDiscardsThePreviousTrackOnRestart() {
        val reference = LiveRenderReference()
        val frame = ByteArray(4)
        reference.begin()
        val first = reference.track
        val samples = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        reference.write(samples, 0, 4)
        reference.write(samples, 4, 4)
        reference.read(frame)
        assertContentEquals(ByteArray(4), frame)
        reference.updateHead(2)
        reference.read(frame)
        assertContentEquals(byteArrayOf(3, 4, 5, 6), frame)
        reference.begin()
        assertEquals(first + 1, reference.track)
        reference.write(samples, 0, 2)
        reference.updateHead(0)
        reference.read(frame)
        assertContentEquals(byteArrayOf(1, 2, 0, 0), frame)
    }
}
