// Which chats the overlay offers as chips, and for how long (ADR 0016).

import at.quickme.prism.assistant.RecentChats
import at.quickme.prism.assistant.RecentChats.Live
import at.quickme.prism.assistant.RecentChats.Stored
import kotlin.test.Test
import kotlin.test.assertEquals

class RecentChatsTest {
    private val hour = 3600L
    private val now = 1_000_000L

    private fun chat(id: String, hoursAgo: Long) = Stored(id, id, now - hoursAgo * hour, now - hoursAgo * hour)

    /** 2026-12-31: the chips were gone after 15 minutes, before the owner came back to the chat. */
    @Test
    fun aChatStaysForADayAfterItWasLastInUse() {
        val chats = listOf(chat("lately", 1), chat("evening", 23), chat("old", 25), chat("reopened", 30))
        val used = mapOf("reopened" to now - 2 * hour)
        fun pick(windowMs: Long = RecentChats.WINDOW_MS) =
            RecentChats.pick(emptyList(), chats, null, now, windowMs, used = { used[it] ?: 0L }).map { it.id }
        assertEquals(listOf("lately", "evening", "reopened"), pick())
        assertEquals(emptyList(), RecentChats.pick(emptyList(), chats, null, now, RecentChats.LOCKED_WINDOW_MS).map { it.id })
    }

    @Test
    fun aChatWhoseThreadWorksStaysHoweverLong() {
        val picked = RecentChats.pick(emptyList(), listOf(chat("works", 100), chat("idle", 100)), null, now, used = { if (it == "works") Long.MAX_VALUE else 0L })
        assertEquals(listOf("works"), picked.map { it.id })
    }

    @Test
    fun aHiddenChatShowsOnlyWhileItIsOpen() {
        val live = listOf(Live("answering", "", now, now, running = true))
        fun pick(shown: String?) = RecentChats.pick(live, listOf(chat("a", 1)), shown, now, hidden = { true }).map { it.id }
        assertEquals(emptyList(), pick(null))
        assertEquals(listOf("a"), pick("a"))
    }
}
