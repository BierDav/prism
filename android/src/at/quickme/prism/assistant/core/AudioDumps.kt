// What Android tells only the shell user (Dumps.kt reads it through Prism's
// shell server), from `dumpsys audio` and `dumpsys telecom`:
//
// - which app has the audio focus, and who took it from whom. Android tells an
//   app only of its own focus, so a player that paused for another app looks
//   like one the owner paused (core/MediaWatch.kt);
// - whether the calls on the phone are talked on, or still dial, ring or are on
//   hold (core/UpdateTone.kt).
//
// The formats are Android's own (AOSP: FocusRequester.dump,
// MediaFocusControl.requestAudioFocus, Call.toString), checked against Android
// 17's output. One that can't be read says "unknown", never a guess.
//
// No Android here (tested on a plain JVM: android/test/AudioDumpsTest.kt).

package at.quickme.prism.assistant.core

import java.time.Duration
import java.time.LocalDateTime

/** The audio focus as `dumpsys audio` has it. */
class FocusDump private constructor(private val stack: List<Entry>, private val requests: List<Request>) {
    /** An app's request for the focus, from Android's short log. [gain] is AudioManager's AUDIOFOCUS_GAIN and what follows it. */
    class Request(val time: String, val pkg: String, private val gain: Int) {
        val forGood: Boolean get() = gain == 1
        /** What plays may go on, turned down. */
        val ducks: Boolean get() = gain == 3

        /** How long before [now] it was; null when Android's time can't be read. It has no year. */
        fun agoMs(now: LocalDateTime): Long? = runCatching {
            val then = LocalDateTime.parse("${now.year}-${time.substring(0, 5)}T${time.substring(6, 14)}.${time.substring(15)}")
            Duration.between(if (then > now.plusDays(1)) then.minusYears(1) else then, now).toMillis()
        }.getOrNull()
    }

    private class Entry(val pkg: String, val gain: String, val loss: String, val notified: Boolean)

    /** What became of [pkg]'s focus. [own] is Prism's package, whose sounds take none that matters here. */
    fun fate(pkg: String, own: String): FocusFate {
        val at = stack.indexOfLast { it.pkg == pkg }
        val over = stack.drop(at + 1).filter { it.pkg != own }
        if (at < 0) {
            // It gave its focus up itself, or lost it for good: then who took it is here.
            return if (over.any { it.gain != DUCKING }) FocusFate.Lost else FocusFate.Kept
        }
        val mine = stack[at]
        return when {
            mine.loss == "LOSS" -> FocusFate.Lost
            // Android turned it down for a notification's sound, without telling it.
            mine.loss == "LOSS_TRANSIENT_CAN_DUCK" && !mine.notified -> FocusFate.Kept
            mine.loss != "none" || over.any { it.gain != DUCKING } -> FocusFate.Lent
            else -> FocusFate.Kept
        }
    }

    /** [pkg]'s last request for focus, by its time; null when it isn't in Android's short log. */
    fun lastAsked(pkg: String): String? = requests.lastOrNull { it.pkg == pkg }?.time

    /**
     * Whether [pkg] has asked for the focus for good since [own] last took it:
     * someone pressed play there, whatever Android answered.
     */
    fun askedSince(pkg: String, own: String): Boolean = requests.takeLastWhile { it.pkg != own || it.ducks }.any { it.pkg == pkg && it.forGood }

    /** The last request of another app that stops what [pkg] plays. Given up again since, [fate] doesn't show it any more. */
    fun lastTaken(pkg: String, own: String): Request? = requests.lastOrNull { it.pkg != pkg && it.pkg != own && !it.ducks }

    /** The last request of anything but [pkg], also a chime's or Prism's own. */
    fun lastOther(pkg: String): Request? = requests.lastOrNull { it.pkg != pkg }

    companion object {
        private const val DUCKING = "GAIN_TRANSIENT_MAY_DUCK"
        private val ENTRY = Regex("""source:.* -- pack: (\S+) -- client: .* -- gain: (\S+) -- flags: .* -- loss: (\S+) -- notified: (true|false)""")
        private val REQUEST = Regex("""^\s*(\d\d-\d\d \d\d:\d\d:\d\d[:.]\d{3}) requestAudioFocus\(\) from .* callingPack=(\S+) req=(\d+)""")

        /** Null when [text] isn't Android's focus dump. */
        fun parse(text: String): FocusDump? {
            val lines = text.lines()
            val from = lines.indexOfFirst { it.trimStart().startsWith("Audio Focus stack entries") }
            if (from < 0) return null
            val entries = lines.drop(from + 1).dropWhile { it.isBlank() }.takeWhile { "source:" in it }
            val stack = entries.map { line ->
                val (pkg, gain, loss, notified) = ENTRY.find(line)?.destructured ?: return null
                Entry(pkg, gain, loss, notified == "true")
            }
            return FocusDump(stack, lines.mapNotNull { REQUEST.find(it)?.destructured?.let { (time, pkg, gain) -> Request(time, pkg, gain.toInt()) } })
        }
    }
}

/** What the calls on the phone do, all of them together. */
enum class CallTalk {
    /** One is talked on, and none rings, dials or connects. */
    Talking,
    Ringing,
    Dialing,
    OnHold,
    /** No call, or Prism couldn't read it. */
    Unknown,
}

object CallDump {
    private val STATE = Regex("""\[Call id=[^,]*, (?:tId=\d+, )?state=([A-Z_]+), tpac=(.*?), cmgr=""")

    /** What `dumpsys telecom` ([text]) says of the phone's calls; Live's own ([own], Prism's package) is none. */
    fun talk(text: String, own: String): CallTalk {
        val states = STATE.findAll(text.substringAfter("mCalls:", "").substringBefore("mCallAudioManager:"))
            .filterNot { own in it.groupValues[2] }.map { it.groupValues[1] }.filterNot { it == "DISCONNECTED" }.toSet()
        return when {
            states.isEmpty() -> CallTalk.Unknown
            states.any { it == "RINGING" || it == "SIMULATED_RINGING" || it == "ANSWERED" } -> CallTalk.Ringing
            states.any { it != "ACTIVE" && it != "ON_HOLD" } -> CallTalk.Dialing
            "ACTIVE" in states -> CallTalk.Talking
            else -> CallTalk.OnHold
        }
    }
}
