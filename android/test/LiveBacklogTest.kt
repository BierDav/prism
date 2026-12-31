import at.quickme.prism.assistant.LiveBacklog
import at.quickme.prism.assistant.LiveCatchUp
import at.quickme.prism.assistant.LiveSpeedUp
import at.quickme.prism.assistant.core.VoiceFilter
import at.quickme.prism.assistant.core.VoiceNetwork
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveBacklogTest {
    private val rate = LiveBacklog.RATE

    private fun tone(hz: Int, seconds: Double, at: Int = rate) =
        ShortArray((seconds * at).toInt()) { (8_000 * sin(2 * PI * hz * it / at)).toInt().toShort() }

    private fun room(seconds: Double) = Random(1).let { r -> ShortArray((seconds * rate).toInt()) { r.nextInt(-90, 91).toShort() } }

    /** Its pitch, from how often it rises through zero. */
    private fun pitch(pcm: List<Float>, at: Int) = pcm.zipWithNext().count { (a, b) -> a < 0 && b >= 0 } * at / pcm.size

    /** What WebRTC sends for [mic], 10 ms frames at 48 kHz. */
    private fun LiveCatchUp.sends(mic: ShortArray): List<Float> = mic.toList().chunked(480).flatMap { part ->
        val frame = FloatBuffer.wrap(FloatArray(480) { part[it].toFloat() })
        process(frame, 480)
        frame.array().toList()
    }

    @Test
    fun pauses_are_cut_short_and_words_are_not() {
        val backlog = LiveBacklog()
        listOf(room(2.0), tone(200, 0.6), room(3.0), tone(200, 0.4), room(1.0)).forEach(backlog::add)
        assertTrue(backlog.trim())
        // Each sound with 240 ms around it, and the last 240 ms.
        assertEquals((0.24 + 0.6 + 0.48 + 0.4 + 0.48) * rate, backlog.size.toDouble(), rate * 0.05)
        val left = ShortArray(backlog.size).also(backlog::take)
        assertEquals(1.0 * rate, left.count { abs(it.toInt()) > 90 } * 1.0, rate * 0.02)
    }

    @Test
    fun a_room_in_which_no_one_spoke_leaves_nothing_to_say() {
        val backlog = LiveBacklog()
        backlog.add(room(4.0))
        assertFalse(backlog.trim())
        assertTrue(backlog.size <= rate / 4)
    }

    @Test
    fun lives_start_sound_alone_is_not_taken_for_words() {
        val backlog = LiveBacklog()
        backlog.add(tone(500, 0.8), chime = true)
        assertTrue(backlog.onlyChime())
        // Silence in the microphone's place, then the room: still no one spoke.
        backlog.add(ShortArray(rate / 5))
        backlog.add(room(1.0))
        assertTrue(backlog.onlyChime())
        backlog.trim()
        assertTrue(backlog.onlyChime())
        backlog.dropChime()
        assertFalse(backlog.onlyChime())
        val left = ShortArray(backlog.size).also(backlog::take)
        assertTrue(left.all { abs(it.toInt()) <= 90 })
    }

    @Test
    fun words_that_go_on_after_lives_start_sound_keep_their_beginning() {
        val backlog = LiveBacklog()
        backlog.add(room(1.0), chime = true)
        backlog.add(tone(500, 0.8), chime = true)
        backlog.add(tone(200, 0.3))
        backlog.add(room(0.4))
        assertFalse(backlog.onlyChime())
        backlog.trim()
        assertFalse(backlog.onlyChime())
        val left = ShortArray(backlog.size).also(backlog::take)
        val said = (tone(500, 0.8) + tone(200, 0.3)).count { abs(it.toInt()) > 90 }
        assertEquals(said, left.count { abs(it.toInt()) > 90 })
    }

    @Test
    fun words_that_end_right_after_lives_start_sound_keep_their_beginning() {
        val backlog = LiveBacklog()
        backlog.add(tone(500, 0.8), chime = true)
        backlog.add(tone(200, 0.05))
        backlog.add(room(0.4))
        assertFalse(backlog.onlyChime())
    }

    @Test
    fun a_recorder_that_hears_less_of_the_room_is_not_taken_for_words() {
        fun suppressed(seconds: Double) = room(seconds).map { (it / 3).toShort() }.toShortArray()
        val backlog = LiveBacklog()
        backlog.add(tone(500, 0.8), chime = true)
        backlog.add(room(0.5))
        backlog.takenOver()
        backlog.add(suppressed(0.5))
        assertTrue(backlog.onlyChime())
        // Words across the change are still words, whole.
        backlog.add(tone(200, 0.4))
        assertFalse(backlog.onlyChime())
        backlog.takenOver()
        backlog.add(suppressed(0.5))
        assertFalse(backlog.onlyChime())
    }

    @Test
    fun a_mute_right_after_lives_start_sound_is_not_taken_for_words_either() {
        val backlog = LiveBacklog()
        backlog.add(tone(500, 0.8), chime = true)
        backlog.add(room(0.4))
        // As LiveConversation marks the mute's and the unmute's chime.
        repeat(2) {
            tone(700, 0.8).toList().chunked(LiveBacklog.FRAME).forEach { backlog.add(it.toShortArray(), chime = backlog.wordless()) }
            backlog.add(room(0.4))
            backlog.trim()
        }
        assertTrue(backlog.onlyChime())
    }

    @Test
    fun what_was_said_before_a_mute_or_an_unmute_stays_said() {
        val backlog = LiveBacklog()
        backlog.add(tone(500, 0.8), chime = true)
        listOf(tone(200, 0.6), room(0.5)).forEach(backlog::add)
        repeat(2) {
            tone(700, 0.8).toList().chunked(LiveBacklog.FRAME).forEach { backlog.add(it.toShortArray(), chime = backlog.wordless()) }
            backlog.add(room(1.0))
            backlog.trim()
        }
        assertFalse(backlog.onlyChime())
    }

    @Test
    fun lives_start_sound_is_told_apart_in_what_waits_again_too() {
        val backlog = LiveBacklog()
        backlog.add(tone(500, 0.8), chime = true)
        backlog.add(room(1.0))
        // GPT-Live got it, but is lost: gpt-realtime hears it next.
        backlog.take(ShortArray(backlog.size))
        assertFalse(backlog.onlyChime())
        backlog.rewind(newSession = true)
        assertTrue(backlog.onlyChime())
        backlog.trim()
        assertTrue(backlog.onlyChime())
        // Dropped, it doesn't come back.
        backlog.dropChime()
        backlog.rewind(newSession = true)
        val left = ShortArray(backlog.size).also(backlog::take)
        assertTrue(left.all { abs(it.toInt()) <= 90 })
    }

    @Test
    fun a_mute_after_words_live_already_got_drops_only_its_sound() {
        val backlog = LiveBacklog()
        backlog.add(tone(200, 0.6))
        backlog.add(room(0.5))
        backlog.skip(backlog.size)
        backlog.add(tone(700, 0.4), chime = true)
        backlog.add(room(0.4))
        assertTrue(backlog.onlyChime())
        // The network was gone: the words wait again, and count.
        backlog.rewind(newSession = true)
        assertFalse(backlog.onlyChime())
        backlog.trim()
        assertFalse(backlog.onlyChime())
        // Dropped without that, the sound is gone and the words still wait again.
        val other = LiveBacklog()
        other.add(tone(200, 0.6))
        other.skip(other.size)
        other.add(tone(700, 0.4), chime = true)
        other.add(room(0.4))
        other.dropChime()
        assertEquals(0.4 * rate, other.size.toDouble(), 1.0)
        other.rewind(newSession = true)
        val said = tone(200, 0.6).count { abs(it.toInt()) > 90 }
        val left = ShortArray(other.size).also(other::take)
        assertEquals(said, left.count { abs(it.toInt()) > 90 })
        assertEquals(1.0 * rate, left.size.toDouble(), 1.0)
    }

    @Test
    fun someone_who_speaks_right_now_is_told_from_a_quiet_room_and_from_words_before() {
        val backlog = LiveBacklog()
        backlog.add(room(2.0))
        assertFalse(backlog.speaking())
        backlog.add(tone(200, 0.2))
        assertTrue(backlog.speaking())
        // What Live already got counts too.
        backlog.skip(backlog.size)
        assertTrue(backlog.speaking())
        backlog.add(room(0.5))
        assertFalse(backlog.speaking())
    }

    @Test
    fun one_word_between_an_unmute_and_a_mute_counts_and_the_sounds_do_not() {
        val backlog = LiveBacklog()
        backlog.add(room(1.0))
        backlog.skip(backlog.size)
        backlog.add(tone(700, 0.7), chime = true)
        assertFalse(backlog.speaking())
        // The word began under the unmute's sound; the mute comes before it ends.
        backlog.add(tone(200, 0.2))
        assertTrue(backlog.speaking())
        // After a long mute, the room is heard only under the sound.
        val parked = LiveBacklog()
        listOf(room(0.1), tone(700, 0.4), room(0.2)).forEach { parked.add(it, chime = true) }
        assertFalse(parked.speaking())
        parked.add(tone(200, 0.2))
        assertTrue(parked.speaking())
        // Right after a reply, there is hardly any room to compare it with.
        val after = LiveBacklog()
        after.add(ShortArray(rate))
        after.add(room(0.1))
        after.add(tone(200, 0.2))
        assertTrue(after.speaking())
    }

    @Test
    fun a_room_that_waits_is_no_word() {
        val backlog = LiveBacklog()
        assertTrue(backlog.wordless())
        backlog.add(room(2.0))
        assertTrue(backlog.wordless())
        backlog.add(tone(700, 0.4), chime = true)
        backlog.add(room(0.3))
        assertTrue(backlog.wordless())
        backlog.add(tone(200, 0.3))
        assertFalse(backlog.wordless())
    }

    @Test
    fun without_lives_start_sound_nothing_waits() {
        val backlog = LiveBacklog()
        assertFalse(backlog.onlyChime())
        backlog.add(room(0.5))
        assertFalse(backlog.onlyChime())
        // What is taken or dropped takes the mark with it.
        backlog.add(room(0.5), chime = true)
        backlog.clear()
        backlog.add(room(3.0))
        assertFalse(backlog.onlyChime())
    }

    @Test
    fun only_the_last_part_of_a_long_wait_is_kept() {
        val backlog = LiveBacklog(seconds = 2)
        repeat(5) { second -> backlog.add(ShortArray(rate) { second.toShort() }) }
        val left = ShortArray(backlog.size).also(backlog::take)
        assertEquals(listOf<Short>(3, 4), left.toSet().toList())
        assertEquals(2 * rate, left.size)
    }

    @Test
    fun sped_up_speech_keeps_its_pitch() {
        val backlog = LiveBacklog()
        backlog.add(tone(150, 3.0))
        val speedUp = LiveSpeedUp(backlog)
        val out = ArrayList<Float>()
        val slice = ShortArray(LiveSpeedUp.SLICE)
        while (speedUp.read(slice) || speedUp.rest(slice)) slice.forEach { out += it.toFloat() }
        assertEquals(2.0 * rate, out.size.toDouble(), rate * 0.05)
        assertEquals(150.0, pitch(out, rate).toDouble(), 3.0)
    }

    @Test
    fun the_microphone_follows_what_was_said_before_it_and_ends_up_live() {
        val backlog = LiveBacklog()
        backlog.add(tone(150, 1.0))
        lateinit var catchUp: LiveCatchUp
        catchUp = LiveCatchUp(backlog, onFirst = { catchUp.live = true }, onDone = {})
        catchUp.open = true
        val mic = tone(400, 4.0, at = 48_000)
        val sent = catchUp.sends(mic)
        assertEquals(150.0, pitch(sent.subList(0, 28_800), 48_000).toDouble(), 5.0)
        assertEquals(400.0, pitch(sent.subList(48_000, 86_400), 48_000).toDouble(), 5.0)
        // A second of speech at half a second gained per second: caught up after two.
        assertEquals(mic.toList().subList(106_000, 192_000).map { it.toFloat() }, sent.subList(106_000, 192_000))
    }

    /** A sentence is under way, half a second of quiet before it; then the network is gone for a second. */
    private fun cutInTheMiddle(): Pair<LiveBacklog, LiveCatchUp> {
        val backlog = LiveBacklog()
        lateinit var catchUp: LiveCatchUp
        catchUp = LiveCatchUp(backlog, onFirst = { catchUp.live = true }, onDone = {})
        catchUp.open = true
        catchUp.sends(tone(150, 3.0, at = 48_000))
        backlog.forget(unsure = rate / 2)
        catchUp.sends(tone(200, 1.0, at = 48_000))
        // What is still on its way as the network goes may be lost, too.
        backlog.arrived(unsure = rate / 10)
        catchUp.sends(tone(400, 1.0, at = 48_000))
        assertEquals(0, backlog.size)
        return backlog to catchUp
    }

    @Test
    fun the_same_session_hears_only_what_never_arrived() {
        val (backlog, catchUp) = cutInTheMiddle()
        backlog.rewind(newSession = false)
        assertEquals(1.1 * rate, backlog.size.toDouble(), rate * 0.05)
        val sent = catchUp.sends(tone(250, 5.0, at = 48_000))
        assertEquals(400.0, pitch(sent.subList(5_000, 34_000), 48_000).toDouble(), 10.0)
        assertEquals(250.0, pitch(sent.takeLast(48_000), 48_000).toDouble(), 5.0)
        assertEquals(0, backlog.size)
        // Gone again before Live was done: the sentence is whole for a new session.
        backlog.rewind(newSession = true)
        assertEquals((0.5 + 1 + 1 + 5) * rate, backlog.size.toDouble(), rate * 0.05)
    }

    @Test
    fun a_new_session_hears_all_that_live_wasnt_done_with() {
        val (backlog, catchUp) = cutInTheMiddle()
        backlog.rewind(newSession = true)
        assertEquals(2.5 * rate, backlog.size.toDouble(), rate * 0.05)
        val sent = catchUp.sends(tone(250, 8.0, at = 48_000))
        assertEquals(150.0, pitch(sent.subList(0, 15_000), 48_000).toDouble(), 10.0)
        assertEquals(200.0, pitch(sent.subList(17_000, 46_000), 48_000).toDouble(), 10.0)
        assertEquals(400.0, pitch(sent.subList(49_000, 78_000), 48_000).toDouble(), 10.0)
        assertEquals(250.0, pitch(sent.takeLast(48_000), 48_000).toDouble(), 5.0)
    }

    @Test
    fun muted_again_live_still_hears_what_was_said_and_nothing_after_it() {
        val backlog = LiveBacklog()
        backlog.add(tone(150, 1.0))
        var done = false
        val catchUp = LiveCatchUp(backlog, onFirst = {}, onDone = { done = true })
        val sent = catchUp.sends(tone(400, 5.5, at = 48_000))
        assertEquals(150.0, pitch(sent.subList(0, 28_800), 48_000).toDouble(), 5.0)
        // Then the silence that ends the turn, before WebRTC's microphone stops.
        assertTrue(sent.drop(38_400).all { it == 0f })
        assertFalse(done)
        catchUp.sends(tone(400, 0.5, at = 48_000))
        assertTrue(done)
    }

    @Test
    fun with_no_turn_under_way_the_microphone_is_free_half_a_second_after_the_last_words() {
        var done = 0
        val catchUp = LiveCatchUp(LiveBacklog(), onFirst = {}, onDone = { done++ })
        catchUp.ending = LiveCatchUp.NO_TURN
        assertTrue(catchUp.sends(tone(400, 0.49, at = 48_000)).all { it == 0f })
        assertEquals(0, done)
        catchUp.sends(tone(400, 5.0, at = 48_000))
        assertEquals(1, done)
    }

    @Test
    fun live_is_owed_the_end_of_what_was_said_until_it_is_done_with_it() {
        val backlog = LiveBacklog()
        backlog.add(room(3.0))
        assertFalse(backlog.owesWords(), "only the room")
        backlog.add(tone(500, 0.8), chime = true)
        backlog.add(room(0.5))
        assertFalse(backlog.owesWords(), "Prism's own sound")
        backlog.add(tone(200, 0.6))
        backlog.skip(backlog.size)
        // Sent, but Live hasn't answered it yet.
        assertTrue(backlog.owesWords())
        backlog.forget(unsure = 0)
        backlog.add(room(1.0))
        assertFalse(backlog.owesWords())
    }

    @Test
    fun with_the_voice_filter_the_microphone_itself_never_goes_out() {
        // A network that lets no one through.
        val filter = VoiceFilter(object : VoiceNetwork {
            override fun run(wav: FloatArray) = FloatArray(VoiceFilter.CHUNK / VoiceFilter.HOP * VoiceFilter.WINDOW)
        }, { it.run() }) { error(it) }
        val backlog = LiveBacklog()
        lateinit var catchUp: LiveCatchUp
        catchUp = LiveCatchUp(backlog, onFirst = { catchUp.live = true }, onDone = {}, filter = filter)
        catchUp.open = true
        assertTrue(catchUp.sends(tone(400, 3.0, at = 48_000)).all { abs(it) < 1f })
    }
}
