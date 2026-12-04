// Notification routing for T3 asks (ThreadChatIndex) and foreground holder
// counting for approval notifications (FrontHolders).
//
//   ./kotlin test -m android

package at.quickme.prism

import at.quickme.prism.assistant.core.ChatState
import at.quickme.prism.assistant.core.TapRoute
import at.quickme.prism.assistant.core.ThreadBinding
import at.quickme.prism.assistant.core.ThreadChatIndex
import at.quickme.prism.core.FrontHolders
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ThreadAskRoutingTest {
    @Test
    fun reHandoffDropsOlderThreadIdsForTheChat() {
        val index = ThreadChatIndex()
        assertTrue(index.note("chat-1", "agent-A", "thread-A"))
        // Saving the same chat without threadId (AssistantSession.store) keeps thread-A.
        assertFalse(index.note("chat-1", "agent-A"))
        assertEquals(ThreadBinding("agent-A", "thread-A"), index.binding("chat-1"))
        assertEquals("chat-1", index.routeNotification(listOf("thread-A")))
        assertEquals("chat-1", index.routeNotification(listOf("agent-A")))

        // Chat now hands off to thread B: thread A (both agentId and threadId) is dropped.
        assertTrue(index.note("chat-1", "agent-B"))
        assertEquals(ThreadBinding("agent-B", null), index.binding("chat-1"))
        assertNull(index.routeNotification(listOf("agent-A")))
        assertNull(index.routeNotification(listOf("thread-A")))
        assertNull(index.routeNotification(listOf("agent-A", "thread-A")))
        assertEquals("chat-1", index.routeNotification(listOf("agent-B")))

        // A stale notification posted before the second hand-off falls back on tap.
        assertEquals(TapRoute.FALLBACK, index.routeTap("chat-1", listOf("thread-A"), ChatState.NotLoaded))
        assertEquals(TapRoute.FALLBACK, index.routeTap("chat-1", listOf("agent-A", "thread-A"), ChatState.Current("agent-B")))
        assertEquals(TapRoute.OPEN_CHAT, index.routeTap("chat-1", listOf("agent-B"), ChatState.Current("agent-B")))
    }

    @Test
    fun deletedOrFailedChatsFallBackInsteadOfOpeningChat() {
        val index = ThreadChatIndex()
        index.note("chat-1", "agent-A", "thread-A")

        // Load failure or tombstone falls back even if the index still has the binding.
        assertNull(index.routeNotification(listOf("thread-A")) { ChatState.Unavailable })
        assertEquals(TapRoute.FALLBACK, index.routeTap("chat-1", listOf("thread-A"), ChatState.Unavailable))

        // Deleting a chat removes its entry completely.
        assertTrue(index.forget("chat-1"))
        assertFalse(index.forget("chat-1"))
        assertNull(index.binding("chat-1"))
        assertNull(index.routeNotification(listOf("agent-A", "thread-A")))
        assertEquals(TapRoute.FALLBACK, index.routeTap("chat-1", listOf("thread-A"), ChatState.NotLoaded))
    }

    @Test
    fun liveOrLoadedChatStateOverridesStaleIndex() {
        val index = ThreadChatIndex()
        index.note("chat-1", "agent-A", "thread-A")

        // Still following agent-A: approval carrying only T3's thread-A still opens the chat.
        assertEquals("chat-1", index.routeNotification(listOf("thread-A")) { ChatState.Current("agent-A") })
        assertEquals(TapRoute.OPEN_CHAT, index.routeTap("chat-1", listOf("thread-A"), ChatState.Current("agent-A")))

        // Loaded from Rocky after another device handed it off to agent-B: falls back.
        assertNull(index.routeNotification(listOf("thread-A")) { ChatState.Current("agent-B") })
        assertEquals(TapRoute.FALLBACK, index.routeTap("chat-1", listOf("thread-A"), ChatState.Current("agent-B")))
        assertEquals(TapRoute.FALLBACK, index.routeTap("chat-1", listOf("agent-A", "thread-A"), ChatState.Current("agent-B")))

        // Chat has no followed thread at all: falls back.
        assertNull(index.routeNotification(listOf("agent-A")) { ChatState.Current(null) })
        assertEquals(TapRoute.FALLBACK, index.routeTap("chat-1", listOf("agent-A"), ChatState.Current(null)))
    }

    @Test
    fun picksNewestActiveChatAndRoundTripsEncoding() {
        val index = ThreadChatIndex(max = 2)
        index.note("chat-1", "agent-A", "thread-A")
        index.note("chat-2", "agent-A", "thread-A")
        assertEquals("chat-2", index.routeNotification(listOf("thread-A")))
        // If newest chat is unavailable, another active chat following the thread is picked.
        assertEquals("chat-1", index.routeNotification(listOf("thread-A")) { if (it == "chat-2") ChatState.Unavailable else ChatState.NotLoaded })

        // Capacity bound evicts the oldest noted chat.
        index.note("chat-3", "agent-C", "thread-C")
        assertEquals(2, index.size)
        assertNull(index.binding("chat-1"))

        val decoded = ThreadChatIndex.decode(index.encode())
        assertEquals(ThreadBinding("agent-A", "thread-A"), decoded.binding("chat-2"))
        assertEquals(ThreadBinding("agent-C", "thread-C"), decoded.binding("chat-3"))
        assertEquals(0, ThreadChatIndex.decode("not json").size)
    }

    @Test
    fun frontHoldersScopesInlineApprovalsAndCountsOverlappingScreens() {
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
