// The keyboard under the finger, in the full-screen chat (AssistHistory.kt):
// dragged down over the chat, the keyboard goes down with the finger, as a
// screen does in a predictive Back, and let go it is gone; pushed back up or
// barely moved, it stays. Compose's own Modifier.imeNestedScroll does the
// first half, but it also brings the keyboard up when the chat is scrolled
// past its end, and lets it spring back when let go in its upper half.
//
// The keyboard is moved by Android's WindowInsetsAnimationController, so the
// insets follow each step and everything laid out by them (the field, the
// chat above it) moves along.

package at.quickme.prism.assistant

import android.graphics.Insets
import android.os.CancellationSignal
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsAnimationControlListener
import android.view.WindowInsetsAnimationController
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import at.quickme.prism.assistant.core.KeyboardDrag
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Main thread only. [slack] and [fling]: KeyboardDrag's, in px and px/s. */
internal class KeyboardPull(
    private val view: View,
    private val scope: CoroutineScope,
    private val slack: Float,
    private val fling: Float,
) {
    /** Android gave us the keyboard to move. */
    private var controller: WindowInsetsAnimationController? = null
    /** Asked for it: null once it is ours, or not to be had. */
    private var asking: CancellationSignal? = null
    private var drag = KeyboardDrag(0f)
    /** Let go before it was ours: how fast. */
    private var letGo: Float? = null
    /** Where it goes once let go. */
    private var stays = true
    private var settling: Job? = null
    private var holding: Job? = null

    /**
     * The keyboard's height (px) just after it was let stay, else 0. While
     * it is ours, Android has the window's insets without it, and Compose
     * reads those for a moment as we give it back: the chat and the field
     * would jump, and the field let go of the focus ([LocalKeyboardHeld]).
     */
    var held by mutableIntStateOf(0)
        private set

    /** The drag under way has moved the keyboard: what is left of it scrolls the chat, and does nothing more. */
    var took = false
        private set

    /** The finger moved by [dy] px (down positive): how much of it the keyboard took. */
    fun drag(dy: Float): Float {
        if (controller == null && asking == null) {
            // Once a drag brought it down, the rest of that drag is the chat's.
            if (dy <= 0f || took || !ask()) return 0f
        }
        settling?.cancel()
        settling = null
        letGo = null
        val used = drag.by(dy)
        if (used != 0f) took = true
        place()
        return used
    }

    /** Let go at [velocity] (px/s, down positive): whether the keyboard took it. */
    fun release(velocity: Float): Boolean {
        took = false
        if (controller == null && asking == null) return false
        if (drag.pulled <= 0f) {
            // Back up under the finger: the chat goes on scrolling.
            letGo = velocity
            if (controller != null) finish(shown = true)
            return false
        }
        if (controller == null) letGo = velocity else settle(velocity)
        return true
    }

    /** The chat goes: the keyboard is Android's again. */
    fun dispose() {
        settling?.cancel()
        asking?.cancel()
        if (controller != null) finish(stays)
    }

    /** A finger is on the chat. TalkBack's scrolls come as the owner's too, but nothing is let go after them. */
    private var finger = false

    /** On the chat's list: its drags, the keyboard's first. */
    val drags: Modifier = Modifier
        .pointerInput(this) {
            awaitPointerEventScope {
                while (true) finger = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }
            }
        }
        .nestedScroll(object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
                if (source == NestedScrollSource.UserInput && (finger || took)) Offset(0f, drag(available.y)) else Offset.Zero

            override suspend fun onPreFling(available: Velocity): Velocity =
                if (release(available.y)) available else Velocity.Zero
        })

    /** Asks Android for the keyboard, when it is up. */
    private fun ask(): Boolean {
        val insets = view.rootWindowInsets ?: return false
        val height = insets.getInsets(WindowInsets.Type.ime()).bottom
        if (height <= 0 || !insets.isVisible(WindowInsets.Type.ime())) return false
        val from = view.windowInsetsController ?: return false
        drag = KeyboardDrag(height.toFloat())
        letGo = null
        stays = true
        holding?.cancel()
        held = 0
        val signal = CancellationSignal()
        asking = signal
        // No duration and no curve: the finger sets the pace.
        from.controlWindowInsetsAnimation(WindowInsets.Type.ime(), -1, null, signal, object : WindowInsetsAnimationControlListener {
            override fun onReady(c: WindowInsetsAnimationController, types: Int) {
                controller = c
                asking = null
                val pulled = drag.pulled
                drag = KeyboardDrag((c.shownStateInsets.bottom - c.hiddenStateInsets.bottom).toFloat()).also { it.by(pulled) }
                val velocity = letGo
                if (velocity != null) settle(velocity) else place()
            }

            override fun onFinished(c: WindowInsetsAnimationController) = gone()

            // Android took it back (the field lost the focus, another
            // animation of it began) or never gave it.
            override fun onCancelled(c: WindowInsetsAnimationController?) {
                val hide = letGo?.let { drag.goes(it, slack, fling) } == true
                gone()
                // Not from within the cancelling: Android throws on that.
                if (hide) view.post {
                    if (view.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true) view.windowInsetsController?.hide(WindowInsets.Type.ime())
                }
            }
        })
        return true
    }

    private fun gone() {
        settling?.cancel()
        settling = null
        controller = null
        asking = null
        letGo = null
    }

    /**
     * Puts the keyboard where the drag has it. On its last pixel it is
     * Android's again at once: the field lets go of the focus as the
     * keyboard is gone, which hides it, and would cancel ours halfway.
     */
    private fun place() {
        val c = controller?.takeIf { it.isReady } ?: return
        val shown = c.shownStateInsets
        val bottom = (shown.bottom - drag.pulled).roundToInt()
        c.setInsetsAndAlpha(Insets.of(shown.left, shown.top, shown.right, bottom), 1f, drag.fraction)
        if (bottom <= c.hiddenStateInsets.bottom) finish(shown = false)
    }

    private fun settle(velocity: Float) {
        stays = !drag.goes(velocity, slack, fling)
        letGo = velocity
        settling?.cancel()
        settling = scope.launch {
            animate(
                drag.pulled, if (stays) 0f else drag.height, velocity,
                spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMedium),
            ) { at, _ ->
                drag.by(at - drag.pulled)
                place()
            }
            settling = null
            finish(stays)
        }
    }

    private fun finish(shown: Boolean) {
        stays = shown
        val c = controller ?: return
        controller = null
        if (!c.isReady) return
        if (shown) {
            held = c.shownStateInsets.bottom
            holding?.cancel()
            holding = scope.launch {
                delay(KEYBOARD_SETTLES_MS)
                held = 0
            }
        }
        c.finish(shown)
    }
}

/** [KeyboardPull.held] for the field under the chat: with the insets' own, how high the keyboard is. */
internal val LocalKeyboardHeld = staticCompositionLocalOf<() -> Int> { { 0 } }

@Composable
internal fun rememberKeyboardPull(): KeyboardPull {
    val view = LocalView.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val pull = remember(view, density, scope) {
        with(density) { KeyboardPull(view, scope, slack = KeyboardSlack.toPx(), fling = KeyboardFlingDpPerS.dp.toPx()) }
    }
    DisposableEffect(pull) { onDispose { pull.dispose() } }
    return pull
}

/** How long the insets may say the keyboard is gone when it isn't, as a drag of it ends. */
private const val KEYBOARD_SETTLES_MS = 100L

/** Let go nearer to where it was than this, the keyboard comes back up. */
private val KeyboardSlack = 24.dp

/** Let go faster than this (dp/s), the way it moves decides, not how far it came. */
private const val KeyboardFlingDpPerS = 300f
