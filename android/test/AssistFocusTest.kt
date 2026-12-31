// What a change of the audio focus means to Prism (AssistFocus.kt).

import android.media.AudioManager
import at.quickme.prism.FocusChange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AssistFocusTest {
    @Test
    fun a_keyboard_that_takes_dictation_only_borrows_a_muted_lives_focus() {
        assertEquals(FocusChange.Lent, FocusChange.of(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, lends = true))
        assertEquals(FocusChange.Back, FocusChange.of(AudioManager.AUDIOFOCUS_GAIN, lends = true))
    }

    @Test
    fun whoever_listens_stops_when_another_app_takes_the_focus() {
        assertEquals(FocusChange.Lost, FocusChange.of(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, lends = false))
        assertEquals(FocusChange.Lost, FocusChange.of(AudioManager.AUDIOFOCUS_LOSS, lends = false))
    }

    @Test
    fun a_player_takes_it_for_good_also_from_a_muted_live() {
        assertEquals(FocusChange.Lost, FocusChange.of(AudioManager.AUDIOFOCUS_LOSS, lends = true))
    }

    @Test
    fun a_notification_that_only_ducks_changes_nothing() {
        for (lends in listOf(true, false)) assertNull(FocusChange.of(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, lends))
    }
}
