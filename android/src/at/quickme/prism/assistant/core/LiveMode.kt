// Live mode turned on and off in words ("Start live mode"): by Level 1
// (LocalActionExecutor) or by the live_mode tool, both through LiveCall.ask
// and LiveCall.turnOff; its microphone muted and unmuted by the
// set_microphone_mute tool (LiveCall.askMute, LiveConversation.muteAsked).
// What the owner and the model hear of it, without Android
// (android/test/LiveModeTest.kt).

package at.quickme.prism.assistant.core

object LiveMode {
    // What the owner reads.
    const val STARTING = "Starting Live."
    const val ON_ALREADY = "Live is on already."
    const val BACK = "Live is back on."
    const val OFF = "Live is off."
    const val NOT_ON = "Live isn't on."
    const val TOO_LATE = "Live didn't start: you left the chat meanwhile, or it took too long. Ask again to start it."
    const val NOT_ASSISTANT = "Live opens in Prism's overlay, which needs Prism as the phone's digital assistant."

    // What the model gets of live_mode, where that is more.
    /** The turn that asked still runs, and Live needs the chat to itself. */
    const val STARTS_AFTER = "Live starts by itself as soon as you have answered. Say only that you're starting it, in a few words."
    const val ENDS_NOW = "Live ends now. Say nothing more."
    /** For a session that takes up a request of the chat it began with. */
    const val STAYS_ON = "Live is on, and nothing is left to do. Answer only: \"I'm listening.\""

    // What the model gets of set_microphone_mute.
    const val MUTE_NOT_ON = "Live isn't on, so there is no microphone to mute or unmute. " +
        "To start Live muted, call live_mode with on true and muted true."
    const val UNMUTE_TOO_LATE = "The microphone stays muted: the owner left the chat meanwhile, or it took too long. They can ask again."
    /** Asked for before the microphone was last muted or unmuted, as when a new session takes up a request of the chat. */
    const val MUTE_OUTDATED = "The microphone stays as the owner last set it, and nothing is left to do. Answer only: \"Okay.\""

    private val MUTE = Regex(
        """(?:(?:okay|ok|please|now|bitte)[\s,]+)*(?:mute(?:\s+(?:yourself|me|it|live|(?:the|your|my)\s+mic(?:rophone)?))?|""" +
            """(?:(?:schalte?|stelle?|mach)\s+)?(?:dich\s+|(?:(?:das|dein|mein)\s+)?mi[kc]ro(?:f|ph)?(?:on)?\s+)?stumm(?:schalten)?)""" +
            """(?:[\s,]+(?:again|now|please|wieder|jetzt|bitte))*[\s.!]*""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * All that the owner typed asks Live to mute its microphone. Live does it
     * by itself: said, GPT-Live hands that on, but typed it only goes quiet,
     * and no instruction changes that.
     */
    fun asksMute(text: String): Boolean = MUTE.matches(text.trim())

    fun muteDone(muted: Boolean) =
        if (muted) "The microphone is muted. Live stays on and still says updates and answers. The owner unmutes it with its microphone button, or by typing that they want to."
        else "The microphone is on, and Live listens."

    fun muteAlready(muted: Boolean) = if (muted) "The microphone is muted already." else "The microphone is on already."

    /** Live makes way for a phone call or media. */
    fun muteAfterPause(muted: Boolean) = "Live is paused. It comes back with the microphone ${if (muted) "muted" else "on"}."

    /** Live was asked for in the same turn, and hasn't started yet. */
    fun muteAtStart(muted: Boolean) = "Live starts with the microphone ${if (muted) "muted" else "on"}, as soon as you have answered."

    /** How long after the owner's words Live may still start: later, they no longer expect the microphone to go on. */
    const val WAIT_MS = 120_000L

    /** Live asked for in chat [conversation], in what the owner sent at [saidAt] (elapsed realtime, ms); [muted]: to start with its microphone muted. */
    data class Asked(val conversation: String, val saidAt: Long, val muted: Boolean = false) {
        /** Whether it may start [now]: not once the owner left the chat ([leftAt]) after those words. */
        fun holds(now: Long, leftAt: Long): Boolean = saidAt > leftAt && now - saidAt < WAIT_MS
    }

    /**
     * The chat's [lines] (role to text) as Live's session gets them: without
     * the exchanges that only started Live, which it would take up as a task.
     */
    fun forSession(lines: List<Pair<String, String>>): List<Pair<String, String>> = lines.filterIndexed { i, (role, text) ->
        val started = if (role == "user") lines.getOrNull(i + 1) else role to text
        started != "assistant" to STARTING
    }
}

/** What a hold on the power button does (PrismAssistantService). It never opens the microphone for dictation. */
internal enum class PowerHold {
    /** The overlay was hidden: it shows, and the microphone stays as it is. */
    SHOW,
    /** The overlay shows and Live is on: its microphone is muted, or unmuted. */
    TOGGLE_MUTE,
    /** The overlay shows without Live, or with one that is paused for a call or media: nothing changes. */
    NOTHING;

    companion object {
        fun of(shown: Boolean, live: Boolean, paused: Boolean): PowerHold = when {
            !shown -> SHOW
            live && !paused -> TOGGLE_MUTE
            else -> NOTHING
        }
    }
}
