// The phone's call in the upper right corner: who calls, where the audio is,
// and the buttons for the moment. It takes neither the keyboard nor the focus.
// The caller's name and number are the phone's text.

package at.quickme.prism.mac.calls

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import at.quickme.prism.mac.compose.ContentPanel
import at.quickme.prism.mac.popout.clock
import at.quickme.prism.mac.ui.Label
import at.quickme.prism.mac.ui.PillButton
import at.quickme.prism.mac.ui.Symbol
import at.quickme.prism.mac.ui.SymbolLabel
import at.quickme.prism.mac.ui.Type
import at.quickme.prism.mac.ui.colors
import at.quickme.prism.mac.ui.now
import at.quickme.prism.mac.ui.tabular
import at.quickme.prism.mac.ui.tip
import at.quickme.prism.mac.visible
import kotlinx.cinterop.useContents
import platform.AppKit.NSFloatingWindowLevel
import platform.AppKit.NSPanel
import platform.AppKit.NSScreen
import platform.Foundation.NSMakePoint

const val CALL_WIDTH = 340

class CallPanel(private val calls: PhoneCalls) {
    private var panel: ContentPanel? = null

    fun update() {
        if (calls.call == null) {
            panel?.close()
            panel = null
            return
        }
        val panel = panel ?: ContentPanel(CALL_WIDTH, NSFloatingWindowLevel, takesKeyboard = false, place = ::placeInCorner) { CallView(calls) }
        this.panel = panel
        panel.show()
    }

    private fun placeInCorner(window: NSPanel) {
        val (right, top) = NSScreen.mainScreen?.visibleFrame?.useContents { origin.x + size.width to origin.y + size.height } ?: return
        window.setFrameTopLeftPoint(NSMakePoint(right - CALL_WIDTH - 16, top - 16))
    }
}

@Composable
fun CallView(calls: PhoneCalls) {
    val call = calls.call ?: return
    Column(Modifier.width(CALL_WIDTH.dp).padding(16.dp), Arrangement.spacedBy(12.dp)) {
        Row(Modifier, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            val symbol = if (call.state == Call.State.RINGING) "phone.arrow.down.left.fill" else "phone.fill"
            Box(Modifier.width(28.dp), Alignment.Center) { Symbol(symbol, 20.dp, if (call.state == Call.State.ENDED) colors.secondary else colors.green) }
            Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                Label(visible(call.title), Type.headline, maxLines = 1)
                if (call.name != null && call.number != null) Label(visible(call.number), Type.subheadline, colors.secondary, maxLines = 1)
                Status(calls, call)
            }
        }
        call.error?.let { Label(visible(it), Type.caption, colors.red) }
        when (call.state) {
            Call.State.RINGING -> Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
                CallButton(calls, "Decline", "phone.down.fill", Modifier.weight(1f), fill = colors.red, run = calls::decline)
                CallButton(calls, "Answer", "phone.fill", Modifier.weight(1f), fill = colors.green, run = calls::answer)
            }
            Call.State.ACTIVE -> ActiveButtons(calls, call)
            Call.State.ENDED -> {}
        }
    }
}

@Composable
private fun Status(calls: PhoneCalls, call: Call) {
    val reconnecting = if (calls.isConnected) "" else " · reconnecting…"
    val now = now(1)
    val text = when (call.state) {
        Call.State.RINGING -> "Incoming call$reconnecting"
        Call.State.ENDED -> "Call ended"
        Call.State.ACTIVE -> (if (call.isAudioOnMac) "On this Mac" else "On the phone") + call.since?.let { " · ${clock(now - it)}" }.orEmpty() + reconnecting
    }
    Row(Modifier, Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Label(text, Type.caption.tabular, colors.secondary, maxLines = 1)
        val delay = calls.delay ?: 0
        if (call.isAudioOnMac && delay >= PhoneCalls.NOTICEABLE_DELAY) {
            SymbolLabel(
                "+$delay ms", "clock.badge.exclamationmark", Type.caption.tabular, colors.orange,
                Modifier.tip("The call's audio reaches you and the caller about $delay ms later than on the phone."),
            )
        }
    }
}

/** Hang up is where Decline was, so that a second click on Answer doesn't end the call. */
@Composable
private fun ActiveButtons(calls: PhoneCalls, call: Call) {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
        CallButton(calls, "Hang up", "phone.down.fill", fill = colors.red, run = calls::hangUp)
        Box(Modifier.weight(1f))
        if (call.isAudioOnMac) {
            val (text, symbol) = if (calls.isMuted) "Unmute" to "mic.slash.fill" else "Mute" to "mic.fill"
            CallButton(calls, text, symbol, fill = if (calls.isMuted) colors.orange else null) { calls.isMuted = !calls.isMuted }
            CallButton(calls, "To phone", "iphone", run = calls::moveToPhone)
        } else {
            CallButton(calls, "Take on Mac", "laptopcomputer", run = calls::moveToMac)
        }
    }
}

@Composable
private fun CallButton(calls: PhoneCalls, text: String, symbol: String, modifier: Modifier = Modifier, fill: Color? = null, run: () -> Unit) =
    PillButton(run, text, modifier, symbol, isCompact = true, isEnabled = calls.isConnected, tint = if (fill == null) null else Color.White, fill = fill)
