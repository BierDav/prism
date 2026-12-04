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
    fun frontHoldersCountsOverlappingScreensAndReleasesOnPause() {
        val holders = FrontHolders()
        assertFalse(holders.active)

        val (firstActivated, leaveOverlay) = holders.enter()
        assertTrue(firstActivated)
        assertTrue(holders.active)

        // Second screen (fullscreen chat or ApproveActivity) overlaps: stays active, does not re-trigger 0 -> 1.
        val (secondActivated, leaveFullscreen) = holders.enter()
        assertFalse(secondActivated)
        assertTrue(holders.active)

        // Leaving the first screen (or ApproveActivity.onPause) keeps front active for the second.
        leaveOverlay()
        assertTrue(holders.active)
        // Double-release is ignored and never steals the remaining screen's hold.
        leaveOverlay()
        assertTrue(holders.active)

        // Pressing Home pauses the last resumed screen: front clears so later approvals pop up again.
        leaveFullscreen()
        assertFalse(holders.active)
        leaveFullscreen()
        assertFalse(holders.active)

        // Resuming again transitions 0 -> 1 cleanly.
        val (resumedAgain, leaveAgain) = holders.enter()
        assertTrue(resumedAgain)
        assertTrue(holders.active)
        leaveAgain()
        assertFalse(holders.active)
    }
}
