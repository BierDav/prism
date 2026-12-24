// A chat's list kept at its end while the chat grows, the same in the
// overlay's panel and the full-screen chat: new rows, and answers whose words
// come one by one, glide into view. The owner scrolling up stops it, and it
// goes on once they are back at the end or send something; what they hear or
// say in Live never moves what they read.

package at.quickme.prism.assistant

import android.os.SystemClock
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Transcript
import kotlin.math.exp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged

/** Whether [list] follows its end now; [scrolls] goes on the list and sees the owner scroll away. */
internal class TranscriptFollow(private val list: LazyListState) {
    var following by mutableStateOf(true)

    val scrolls = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (TranscriptAutoFollow.disablesOnPreScroll(source == NestedScrollSource.UserInput, available.y, list.canScrollBackward)) following = false
            return Offset.Zero
        }

        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            if (TranscriptAutoFollow.disablesOnPostScroll(source == NestedScrollSource.UserInput, consumed.y)) following = false
            return Offset.Zero
        }
    }

    fun tail(): TranscriptTail {
        val info = list.layoutInfo
        val last = info.visibleItemsInfo.lastOrNull()
        return TranscriptTail(
            totalItems = info.totalItemsCount,
            lastVisibleIndex = last?.index ?: -1,
            lastVisibleOffset = last?.offset ?: 0,
            lastVisibleSize = last?.size ?: 0,
            viewportEndOffset = info.viewportEndOffset,
            afterContentPadding = info.afterContentPadding,
            canScrollForward = list.canScrollForward,
        )
    }

    /**
     * To the end, which may move on meanwhile (a line more): each frame takes
     * a part of what is left, so nothing restarts. At once with animations
     * off, or when [now].
     */
    suspend fun glide(now: Boolean) {
        val still = now || currentCoroutineContext()[MotionDurationScale]?.scaleFactor == 0f
        list.scroll {
            var last = 0L
            while (following) {
                val left = (TranscriptAutoFollow.scrollTarget(tail()) as? TranscriptScrollTarget.ByPixels)?.pixels?.toFloat() ?: break
                val step = if (still) left else {
                    val frame = withFrameNanos { it }
                    val ms = if (last == 0L) FRAME_MS else ((frame - last) / 1e6f).coerceIn(1f, 3 * FRAME_MS)
                    last = frame
                    (left * (1 - exp(-ms / GLIDE_MS))).coerceIn(1f, left.coerceAtLeast(1f))
                }
                if (scrollBy(step) == 0f) break
            }
        }
    }

    private companion object {
        const val FRAME_MS = 16f
        /** Two thirds of the way in this time; a line is in place after about 300 ms. */
        const val GLIDE_MS = 90f
    }
}

/**
 * [list]'s follower for the conversation [chatKey], whose [transcript] and
 * [waiting] sends it shows. For its first [opening] ms the list goes to its
 * end at once: answers render a frame or more after they are laid out.
 */
@Composable
internal fun rememberTranscriptFollow(
    list: LazyListState,
    chatKey: String?,
    transcript: Transcript,
    waiting: List<Entry.User>,
    opening: Long = 0,
): TranscriptFollow {
    val follow = remember(list, chatKey) { TranscriptFollow(list) }
    val dragging by list.interactionSource.collectIsDraggedAsState()
    val state = TranscriptConversationState(chatKey, TranscriptAutoFollow.lastSent(transcript.entries, waiting))
    var seen by remember(chatKey) { mutableStateOf(state) }
    LaunchedEffect(state) {
        if (TranscriptAutoFollow.shouldResetOnChange(seen, state)) follow.following = true
        seen = state
    }
    LaunchedEffect(follow) {
        val opened = SystemClock.uptimeMillis()
        // New rows, and rows that grow as their Markdown lands.
        snapshotFlow {
            TranscriptLayoutState(
                tail = follow.tail(),
                visibleSizeHash = list.layoutInfo.visibleItemsInfo.fold(0) { hash, item -> 31 * (31 * hash + item.index) + item.size },
                isScrollInProgress = list.isScrollInProgress,
                userDragging = dragging,
                autoFollow = follow.following,
            )
        }.distinctUntilChanged().conflate().collect { now ->
            if (TranscriptAutoFollow.shouldReenable(now.autoFollow, now.userDragging, now.isScrollInProgress, now.tail)) {
                follow.following = true
                return@collect
            }
            if (!now.autoFollow || now.userDragging) return@collect
            val target = TranscriptAutoFollow.scrollTarget(now.tail)
            if (target == TranscriptScrollTarget.None) return@collect
            val atOnce = SystemClock.uptimeMillis() - opened < opening
            try {
                if (target is TranscriptScrollTarget.ToItem) {
                    if (atOnce) list.scrollToItem(target.index) else list.animateScrollToItem(target.index)
                }
                follow.glide(atOnce)
            } catch (e: CancellationException) {
                // The owner's finger took the list; the follower itself goes on.
                currentCoroutineContext().ensureActive()
            }
        }
    }
    return follow
}

/** Tail layout measurements of a transcript's LazyColumn. */
internal data class TranscriptTail(
    val totalItems: Int,
    val lastVisibleIndex: Int,
    val lastVisibleOffset: Int,
    val lastVisibleSize: Int,
    val viewportEndOffset: Int,
    val afterContentPadding: Int,
    val canScrollForward: Boolean,
)

private data class TranscriptLayoutState(
    val tail: TranscriptTail,
    /** Changes as a visible row grows. */
    val visibleSizeHash: Int,
    val isScrollInProgress: Boolean,
    val userDragging: Boolean,
    val autoFollow: Boolean,
)

/** Next scroll step needed to keep the bottom of the transcript visible. */
internal sealed interface TranscriptScrollTarget {
    data object None : TranscriptScrollTarget
    data class ByPixels(val pixels: Int) : TranscriptScrollTarget
    data class ToItem(val index: Int) : TranscriptScrollTarget
}

/** Conversation identity and message-send markers tracked for auto-follow resets. */
internal data class TranscriptConversationState(
    val conversationKey: String?,
    val lastUserEntryId: String?,
)

/**
 * Pure auto-follow decisions: keeps the viewport pinned to
 * the bottom as streamed Markdown views grow asynchronously, pauses when the
 * user scrolls up to read earlier messages, and resumes once they return to
 * the bottom.
 */
internal object TranscriptAutoFollow {
    /** Stable key for scroll state and auto-follow: prefers [conversationId] over transcript-local entry IDs. */
    fun conversationKey(conversationId: String?, firstEntryId: String?): String? =
        conversationId?.takeIf { it.isNotEmpty() } ?: firstEntryId

    /**
     * The owner's last message sent from the chat, the same while it waits
     * and once it is read. Not what they say in Live: they may be reading
     * further up while they talk.
     */
    fun lastSent(entries: List<Entry>, waiting: List<Entry.User>): String? =
        waiting.lastOrNull()?.sentId ?: (entries.lastOrNull { it is Entry.User && it.sentId.isNotEmpty() } as Entry.User?)?.sentId

    /** Re-engage auto-follow when switching conversations or when the owner sends a new message. */
    fun shouldResetOnChange(
        previous: TranscriptConversationState,
        current: TranscriptConversationState,
    ): Boolean =
        current.conversationKey != previous.conversationKey ||
            current.lastUserEntryId != previous.lastUserEntryId

    fun overflowPx(
        lastVisibleOffset: Int,
        lastVisibleSize: Int,
        viewportEndOffset: Int,
        afterContentPadding: Int,
    ): Int = (lastVisibleOffset + lastVisibleSize + afterContentPadding - viewportEndOffset).coerceAtLeast(0)

    /** Finger dragging down (`availableY > 0`) scrolls upward toward older messages. */
    fun disablesOnPreScroll(userInput: Boolean, availableY: Float, canScrollBackward: Boolean): Boolean =
        userInput && availableY > 0f && canScrollBackward

    /** Consumed upward scroll (`consumedY > 0`) moved away from the bottom. */
    fun disablesOnPostScroll(userInput: Boolean, consumedY: Float): Boolean =
        userInput && consumedY > 0f

    /** Re-enable auto-follow once a user scroll settles at the bottom of the list. */
    fun shouldReenable(
        autoFollow: Boolean,
        userDragging: Boolean,
        isScrollInProgress: Boolean,
        tail: TranscriptTail,
    ): Boolean = !autoFollow && !userDragging && !isScrollInProgress && !tail.canScrollForward && tail.totalItems > 0

    /** How to reach the bottom of [tail] while auto-following. */
    fun scrollTarget(tail: TranscriptTail): TranscriptScrollTarget {
        if (tail.totalItems <= 0 || !tail.canScrollForward) return TranscriptScrollTarget.None
        val lastIndex = tail.totalItems - 1
        if (tail.lastVisibleIndex < lastIndex) return TranscriptScrollTarget.ToItem(lastIndex)
        val overflow = overflowPx(
            lastVisibleOffset = tail.lastVisibleOffset,
            lastVisibleSize = tail.lastVisibleSize,
            viewportEndOffset = tail.viewportEndOffset,
            afterContentPadding = tail.afterContentPadding,
        )
        return if (overflow > 0) TranscriptScrollTarget.ByPixels(overflow) else TranscriptScrollTarget.None
    }
}
