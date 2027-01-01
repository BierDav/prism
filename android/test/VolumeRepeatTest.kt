import at.quickme.prism.shell.VolumeKeys
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VolumeRepeatTest {
    private val up = "/dev/input/event4: EV_KEY       KEY_VOLUMEUP         DOWN    "
    private val down = "/dev/input/event4: EV_KEY       KEY_VOLUMEDOWN       DOWN"
    private val released = "/dev/input/event4: EV_KEY       KEY_VOLUMEDOWN       UP"
    private val steps = LinkedBlockingQueue<Int>()

    /** One step may already be under way when the hold ends. */
    private fun assertStopped() {
        Thread.sleep(50)
        steps.clear()
        assertNull(steps.poll(150, TimeUnit.MILLISECONDS))
    }

    @Test fun onlyHeldVolumeRepeats() {
        VolumeKeys(steps::add).use { keys ->
            keys.event(down)
            keys.event(released)
            keys.event("/dev/input/event4: EV_KEY KEY_TV DOWN")
            assertNull(steps.poll(550, TimeUnit.MILLISECONDS))
            keys.event(down)
            keys.event("/dev/input/event4: EV_SYN SYN_REPORT 00000000")
            assertNull(steps.poll(250, TimeUnit.MILLISECONDS))
            assertEquals(25, steps.poll(2, TimeUnit.SECONDS))
            assertEquals(25, steps.poll(2, TimeUnit.SECONDS))
            keys.event(released)
            assertStopped()
            keys.event(up)
            assertEquals(24, steps.poll(2, TimeUnit.SECONDS))
            keys.event("remove device 1: /dev/input/event4")
            assertStopped()
        }
    }

    @Test fun failedStepCancelsOnlyThisHold() {
        VolumeKeys { steps.add(it); false }.use { keys ->
            keys.event(up)
            assertEquals(24, steps.poll(2, TimeUnit.SECONDS))
            assertNull(steps.poll(150, TimeUnit.MILLISECONDS))
            keys.event(down)
            assertEquals(25, steps.poll(2, TimeUnit.SECONDS))
        }
    }
}
