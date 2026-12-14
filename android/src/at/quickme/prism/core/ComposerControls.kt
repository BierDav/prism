// The assistant composer's trailing controls (AssistActivity.kt) on a plain JVM:
// when the voice button shows, and whether the send/stop slot is stop (plain),
// progress, or send/steer (with the circular highlight).

package at.quickme.prism.core

object ComposerControls {
    enum class Action { Stop, Progress, Send }

    /** Voice input hides as soon as there is text in the box or the soft keyboard is shown. */
    fun showVoice(hasMic: Boolean, sending: Boolean, canStop: Boolean, text: String, imeVisible: Boolean): Boolean =
        hasMic && (!sending || canStop) && text.isEmpty() && !imeVisible

    /** What the send/stop slot shows when visible: stop while running with nothing to send, else send (or steer). */
    fun action(sending: Boolean, canStop: Boolean, canSend: Boolean): Action = when {
        sending && canStop && !canSend -> Action.Stop
        sending && !canStop -> Action.Progress
        else -> Action.Send
    }

    /** Send and steer carry the circular background highlight; stop does not. */
    fun highlighted(action: Action): Boolean = action == Action.Send
}
