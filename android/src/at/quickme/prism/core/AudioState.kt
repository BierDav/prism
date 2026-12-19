// What the phone's audio is doing, for the assistant: whether the owner is
// on a call (and where they hear it), whether a call rings, or whether the
// call is on the Mac (docs/calls.md), and where Prism's own sound goes.
// AudioContext.kt gathers what Android says (the call state, the audio mode,
// the communication device, the active voice streams, VoIP apps' call
// notifications) into [AudioInputs]; this decides what it means. No Android
// here (tested on a plain JVM: android/test/AudioTest.kt).

package at.quickme.prism.core

/** A kind of audio device, as the assistant tells them apart. */
enum class AudioOut {
    EARPIECE,
    SPEAKER,
    /** Something worn on or in the ears: wired, USB, Bluetooth or LE headsets and headphones, hearing aids. */
    HEADSET,
    /** A Bluetooth (or LE) speaker in the room: not on anyone's ears. */
    BT_SPEAKER,
    /** A car's audio (its Bluetooth hands-free or car-audio class, or Android Auto's bus). */
    CAR,
    /** A watch taking the call (Bluetooth, the wearable class). */
    WATCH,
    /** Anything else: HDMI, a dock, a TV, the telephony line itself. */
    OTHER,
    ;

    /** Prism's sounds play close to the ear here (Gemini's headphone earcons). */
    val onEars: Boolean get() = this == HEADSET

    companion object {
        // android.bluetooth.BluetoothClass's values, which a JVM doesn't have.
        const val BT_HEADSET = 0x0404
        const val BT_HANDSFREE = 0x0408
        const val BT_LOUDSPEAKER = 0x0414
        const val BT_HEADPHONES = 0x0418
        const val BT_PORTABLE_AUDIO = 0x041C
        const val BT_CAR_AUDIO = 0x0420
        const val BT_HIFI_AUDIO = 0x0428
        const val BT_WRIST_WATCH = 0x0704

        /**
         * A Bluetooth device by its class ([deviceClass]: BluetoothClass's
         * device class, major included; null when unknown). Without a
         * class it counts as a headset, as Android itself treats an A2DP
         * route; hands-free units are cars far more often than not (a
         * headset says it is one).
         */
        fun bluetooth(deviceClass: Int?): AudioOut {
            val c = deviceClass ?: return HEADSET
            return when {
                c == BT_CAR_AUDIO || c == BT_HANDSFREE -> CAR
                c == BT_WRIST_WATCH -> WATCH
                c == BT_LOUDSPEAKER || c == BT_PORTABLE_AUDIO || c == BT_HIFI_AUDIO -> BT_SPEAKER
                else -> HEADSET
            }
        }
    }
}

/** What Android says right now, as AudioContext.kt read it. */
data class AudioInputs(
    /** The telephony call state, any SIM: TelephonyManager's CALL_STATE_* (0 idle, 1 ringing, 2 off-hook). */
    val callState: Int = 0,
    /** TelecomManager.isInCall: a call of any app's, self-managed VoIP included, dialing, ringing, active or held. */
    val telecomInCall: Boolean = false,
    /** AudioManager.getMode(): MODE_* (0 normal, 1 ringtone, 2 in call, 3 in communication, 4 call screening, 5 call redirect, 6 communication redirect). */
    val mode: Int = 0,
    /** Where the call's audio goes (getCommunicationDevice), when there is one. */
    val communicationDevice: AudioOut? = null,
    /** Some app plays or records USAGE_VOICE_COMMUNICATION / VOICE_COMMUNICATION right now. */
    val voiceStreamActive: Boolean = false,
    /** A call app's call notification (CallStyle or CATEGORY_CALL), as the notification listener saw it last. */
    val callNotification: CallNotice? = null,
    /** Where Prism's own sound would play now (USAGE_ASSISTANT's devices). */
    val assistantOut: AudioOut = AudioOut.SPEAKER,
)

/** A call app's notification about a call: the app's name and whether it rings. */
data class CallNotice(val app: String, val incoming: Boolean)

/** Tracks Live's reply through Android playback snapshots with stable player identities. */
internal class LivePlaybackStreams<T> {
    private var beforeStart: Set<T>? = null
    private var current: T? = null
    private val released = mutableMapOf<T, Long>()

    fun starting(snapshot: Set<T>, now: Long) {
        pruneReleased(snapshot, now)
        beforeStart = snapshot
    }

    fun stopped(snapshot: Set<T>, now: Long, releaseUntil: Long) {
        // A newly observed player is only a candidate. If the snapshot has
        // competing players, do not carry the candidate over after teardown.
        if (!hasForeign(snapshot, now)) {
            current?.takeIf { it in snapshot }?.let { released[it] = releaseUntil }
        }
        current = null
        beforeStart = null
    }

    fun hasForeign(snapshot: Set<T>, now: Long): Boolean {
        pruneReleased(snapshot, now)
        val remaining = snapshot - released.keys
        val before = beforeStart
        if (before != null) {
            val newStreams = remaining - before
            if (newStreams.size == 1) {
                current = newStreams.single()
                beforeStart = null
            } else if (newStreams.size > 1) {
                return true
            }
        }
        return remaining.any { it != current }
    }

    private fun pruneReleased(snapshot: Set<T>, now: Long) {
        released.entries.removeAll { (player, until) -> player !in snapshot || until <= now }
    }
}

/** What the phone's calls and audio mean for the assistant. */
data class AudioState(
    val call: Call = Call.IDLE,
    /** Where the owner hears the call (IN_CALL); null when unknown. */
    val where: AudioOut? = null,
    /** The VoIP app the call is in ("WhatsApp"), or null for the phone's own (cellular) call. */
    val app: String? = null,
    /** Where Prism's own sound goes now. */
    val assistantOut: AudioOut = AudioOut.SPEAKER,
) {
    enum class Call {
        IDLE,
        /** A call rings (or is being screened): the owner hasn't taken it. */
        RINGING,
        /** The owner is on a call on this phone, or one of its accessories. */
        IN_CALL,
        /** The owner's call is on the Mac (the call bridge's MODE_CALL_REDIRECT). */
        ELSEWHERE,
    }

    /** A call takes the owner's ears or the phone's microphone: no listening, no surprises. */
    val busy: Boolean get() = call != Call.IDLE

    /**
     * The line the system prompt carries about the call, or "" when there is
     * none: what the owner is in and where they hear it.
     */
    fun describe(): String = when (call) {
        Call.IDLE -> ""
        Call.RINGING -> (if (app != null) "A $app call" else "A phone call") + " is ringing on the phone right now; the owner hasn't taken it."
        Call.ELSEWHERE -> "The owner is on a phone call that is on their Mac right now (Prism's call bridge); the phone itself is silent."
        Call.IN_CALL -> "The owner is on " + (if (app != null) "a $app call" else "a phone call") + " right now" +
            when (where) {
                AudioOut.EARPIECE -> ", holding the phone to their ear."
                AudioOut.SPEAKER -> ", on the phone's speaker."
                AudioOut.HEADSET -> ", on their headset."
                AudioOut.BT_SPEAKER -> ", on a Bluetooth speaker."
                AudioOut.CAR -> ", in the car."
                AudioOut.WATCH -> ", on their watch."
                AudioOut.OTHER, null -> "."
            }
    }

    /** "On a call: voice is off", as the overlay says why it doesn't listen; null when nothing stops it. */
    fun voiceOff(): String? = when (call) {
        Call.IDLE -> null
        Call.RINGING -> "A call is ringing: voice is off"
        Call.IN_CALL, Call.ELSEWHERE -> "On a call: voice is off"
    }

    companion object {
        // AudioManager's modes and TelephonyManager's call states, which a JVM doesn't have.
        const val MODE_NORMAL = 0
        const val MODE_RINGTONE = 1
        const val MODE_IN_CALL = 2
        const val MODE_IN_COMMUNICATION = 3
        const val MODE_CALL_SCREENING = 4
        const val MODE_CALL_REDIRECT = 5
        const val MODE_COMMUNICATION_REDIRECT = 6
        const val CALL_STATE_IDLE = 0
        const val CALL_STATE_RINGING = 1
        const val CALL_STATE_OFFHOOK = 2

        /**
         * What [i] means. A cellular call (the telephony state, MODE_IN_CALL)
         * wins over anything a VoIP app says. MODE_IN_COMMUNICATION alone
         * counts only with something else that says a call goes on (Telecom,
         * a voice stream playing or recording, a call notification): VoIP
         * apps sometimes leave the mode set after their call.
         */
        fun of(i: AudioInputs): AudioState {
            val out = i.assistantOut
            val cellular = i.callState == CALL_STATE_OFFHOOK || i.mode == MODE_IN_CALL
            val ringing = i.callState == CALL_STATE_RINGING
            val notice = i.callNotification
            // The call moved to another device: the Mac (Calls.kt's bridge) or, for VoIP, wherever the app sent it.
            if (i.mode == MODE_CALL_REDIRECT || i.mode == MODE_COMMUNICATION_REDIRECT) {
                return AudioState(Call.ELSEWHERE, app = notice?.app.takeIf { i.mode == MODE_COMMUNICATION_REDIRECT }, assistantOut = out)
            }
            if (cellular) return AudioState(Call.IN_CALL, where = i.communicationDevice ?: AudioOut.EARPIECE, assistantOut = out)
            if (ringing || i.mode == MODE_CALL_SCREENING) return AudioState(Call.RINGING, assistantOut = out)
            val voipEvidence = i.telecomInCall || i.voiceStreamActive || (notice != null && !notice.incoming)
            if (i.mode == MODE_RINGTONE && (i.telecomInCall || notice != null)) {
                return AudioState(Call.RINGING, app = notice?.app, assistantOut = out)
            }
            if (notice != null && notice.incoming) return AudioState(Call.RINGING, app = notice.app, assistantOut = out)
            if (i.mode == MODE_IN_COMMUNICATION && voipEvidence) {
                return AudioState(Call.IN_CALL, where = i.communicationDevice, app = notice?.app ?: "VoIP", assistantOut = out)
            }
            // Telecom knows a call (a self-managed one, about to set its mode), or an app's ongoing call notification
            // has its voice stream running: a call all the same.
            if (i.telecomInCall || (notice != null && i.voiceStreamActive)) {
                return AudioState(Call.IN_CALL, where = i.communicationDevice, app = notice?.app ?: if (i.telecomInCall) null else "VoIP", assistantOut = out)
            }
            return AudioState(assistantOut = out)
        }
    }
}
