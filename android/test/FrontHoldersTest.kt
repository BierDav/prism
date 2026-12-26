// Foreground holder counting for approval notifications (FrontHolders):
// a screen showing approvals keeps their notifications from popping up.
//
//   ./gradlew :android:testAndroidHostTest

package at.quickme.prism

import at.quickme.prism.core.FrontHolders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrontHoldersTest {
    @Test
    fun frontHoldersScopeApprovalsAndCountOverlappingScreens() {
        val holders = FrontHolders()
        assertFalse(holders.active)
        assertFalse(holders.holds("ap-A"))
        assertFalse(holders.holds("ap-B"))
        assertFalse(holders.holds("ap-alert"))

        // Chat showing thread A's inline approval silences only ap-A, not thread B or Alerts.
        val (overlayHeld, leaveOverlay) = holders.enter(setOf("ap-A"))
        assertEquals(setOf("ap-A"), overlayHeld)
        assertTrue(holders.holds("ap-A"))
        assertFalse(holders.holds("ap-B"))
        assertFalse(holders.holds("ap-alert"))

        // Fullscreen chat showing the same ap-A overlaps: ap-A is already held, other approvals still alert.
        val (fullscreenHeld, leaveFullscreen) = holders.enter(setOf("ap-A"))
        assertEquals(emptySet(), fullscreenHeld)
        assertTrue(holders.holds("ap-A"))
        assertFalse(holders.holds("ap-B"))

        // Leaving overlay keeps ap-A held for fullscreen; double-release does not steal fullscreen's hold.
        leaveOverlay()
        assertTrue(holders.holds("ap-A"))
        leaveOverlay()
        assertTrue(holders.holds("ap-A"))

        // ApproveActivity holds everything (null = whole queue); releasing it leaves ap-A held for fullscreen
        // while un-silencing ap-B and ap-alert again.
        val (activityHeld, leaveActivity) = holders.enter()
        assertNull(activityHeld)
        assertTrue(holders.holds("ap-A"))
        assertTrue(holders.holds("ap-B"))
        assertTrue(holders.holds("ap-alert"))

        leaveActivity()
        assertTrue(holders.holds("ap-A"))
        assertFalse(holders.holds("ap-B"))
        assertFalse(holders.holds("ap-alert"))

        // Pressing Home pauses fullscreen: ap-A clears so later approvals pop up again.
        leaveFullscreen()
        assertFalse(holders.active)
        assertFalse(holders.holds("ap-A"))
        leaveFullscreen()
        assertFalse(holders.holds("ap-A"))

        // Resuming again transitions ap-A back to newly held.
        val (resumedHeld, leaveAgain) = holders.enter(setOf("ap-A"))
        assertEquals(setOf("ap-A"), resumedHeld)
        assertTrue(holders.holds("ap-A"))
        leaveAgain()
        assertFalse(holders.active)
    }
}
