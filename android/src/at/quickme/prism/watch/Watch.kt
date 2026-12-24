// Prism on the owner's watch (a Pixel Watch, Wear OS): the phone's APK, the
// same package and signature, so the two talk over Play services' Data Layer
// (Bluetooth, or Wi-Fi when the watch is on it), which only apps of one
// package and signature share. On a watch (FEATURE_WATCH) none of the
// phone's services run (no replica, no relay connection, no NetBird): the
// phone is the hub (PhoneHub) and the watch shows what it hands over and
// answers through it (WatchSide):
//
//  - The inbox: the phone's pending approvals and open T3 questions, one
//    DataItem (INBOX) the phone rewrites when they change; the watch shows
//    each as its own notification and screen (WatchInbox, WatchActivity).
//  - Answers: an approval approved on the watch is signed with the watch's
//    own key (DeviceKey on a watch: StrongBox, usable only while the watch is
//    unlocked, which it is only on the wrist), and the phone hands it to the
//    workers as the watch's device (Settings.watchName, default david-watch),
//    whose key they check it against (devices.david-watch.key).
//  - Agents: the server's agents (AGENTS, a DataItem the phone rewrites when
//    one starts, ends or begins to wait), and for one of them its latest
//    steps, a reply or a stop (AGENT, AGENT_RESULT), done by the phone as
//    its own agent screen does them (WatchAgentActivity).
//  - The assistant: the watch's button (VOICE_ASSIST) opens WatchAssistActivity,
//    which streams the watch's mic to the phone (VOICE), whose dictation writes
//    it down as it does the phone's own speech (Claude's, German included;
//    WatchVoice.kt), and has the phone's assistant answer (ASSIST,
//    ASSIST_UPDATE); the phone reads the answers aloud on the watch (SPEECH,
//    WatchSpeech.kt).
//  - Metrics: the watch's battery readings and batterystats, as the phone's
//    Metrics takes them, go to the phone (METRICS), which pushes them with
//    its own credentials, instance david-watch.
//  - adb: the cluster reaches the watch through the phone (AdbBridge),
//    without NetBird on the watch: its adbd while wireless debugging is on
//    (Wi-Fi), else the shell server's own adb endpoint, without Wi-Fi. Pairing
//    it starts on the watch, and the owner types the code on the phone
//    (PAIRING, PhonePairing.kt).
//
// Every message is JSON (WireJson) of the classes below.

package at.quickme.prism.watch

import android.content.Context
import android.content.pm.PackageManager
import at.quickme.prism.shared.Approval
import at.quickme.prism.shared.Question
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object Watch {
    /** Whether this is a watch: Prism's watch half runs, its phone half doesn't. */
    @JvmStatic
    fun on(c: Context): Boolean = c.packageManager.hasSystemFeature(PackageManager.FEATURE_WATCH)

    /** The watch's Prism device unless the phone's watch_name says otherwise. */
    const val DEFAULT_NAME = "david-watch"

    /** Phone → watch, a DataItem: [Inbox]. */
    const val INBOX = "/prism/inbox"

    /** Phone → watch, a DataItem: [WatchSettings]. */
    const val SETTINGS = "/prism/settings"

    /** Watch → phone: [ApprovalAnswer]; the phone replies [RESULT]. */
    const val APPROVAL = "/prism/approval"

    /** Watch → phone: [QuestionAnswer]; the phone replies [RESULT]. */
    const val QUESTION = "/prism/question"

    /** Phone → watch: [Result] of an answer. */
    const val RESULT = "/prism/result"

    /** Watch → phone: write the inbox again (the watch's app started). */
    const val SYNC = "/prism/sync"

    /** Watch → phone: [AssistRequest]. */
    const val ASSIST = "/prism/assist"

    /** Watch → phone: stop the assistant's turn ([AssistRequest.id] as the payload). */
    const val ASSIST_STOP = "/prism/assist/stop"

    /**
     * A channel watch → phone, one per listening: the watch's mic as 16 kHz
     * mono 16-bit PCM, until the watch closes it; the suffix is the
     * listening's id. The phone tells how it goes on [VOICE_EVENT].
     */
    const val VOICE = "/prism/voice/"

    /** Phone → watch: [VoiceEvent] of a [VOICE] listening. */
    const val VOICE_EVENT = "/prism/voice-event"

    /** Phone → watch: [AssistUpdate], while the turn runs and once it ended. */
    const val ASSIST_UPDATE = "/prism/assist/update"

    /**
     * Channels phone → watch, one per answer of an [ASSIST] turn as it comes:
     * the answer read aloud (core/Speech.kt) as 24 kHz mono 16-bit PCM, which
     * the watch plays in the order they open (WatchSpeech). The suffix is the
     * request's id and the answer's number.
     */
    const val SPEECH = "/prism/speech/"

    /** Watch → phone: a Prometheus remote-write body (snappy), as Metrics builds it. */
    const val METRICS = "/prism/metrics"

    /** Phone → watch: [MetricsResult] of a [METRICS] push. */
    const val METRICS_RESULT = "/prism/metrics/result"

    /** Phone → watch, a DataItem: [AgentList]. */
    const val AGENTS = "/prism/agents"

    /** Watch → phone: [AgentRequest]; the phone replies [AGENT_RESULT]. */
    const val AGENT = "/prism/agent"

    /** Phone → watch: [AgentReply] to an [AGENT] request. */
    const val AGENT_RESULT = "/prism/agent/result"

    /** Watch → phone: [WatchPairing], as pairing the watch's adb goes on (PhonePairing shows it and asks for the code). */
    const val PAIRING = "/prism/pairing"

    /** Phone → watch: what the owner typed as the pairing code (the payload; memory only, never logged). */
    const val PAIRING_CODE = "/prism/pairing/code"

    /** Phone → watch: the owner cancelled pairing on the phone. */
    const val PAIRING_CANCEL = "/prism/pairing/cancel"

    /** Channels phone → watch, one per connection to the watch's adb: the suffix is AdbBridge's target. */
    const val ADB = "/prism/adb/"
}

val WireJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/**
 * Pairing the watch's adb (shell/Pairing.kt on the watch): its Phase's name,
 * one line about it, and whether Settings' pairing dialog is [open], so the
 * watch shows a code now.
 */
@Serializable
data class WatchPairing(val phase: String, val text: String = "", val open: Boolean = false)

/** What waits for the owner on the phone, for the watch. */
@Serializable
data class Inbox(
    val approvals: List<Approval> = emptyList(),
    val questions: List<Question> = emptyList(),
)

/**
 * The phone's settings the watch needs itself: the relay, for the shell
 * server's signal (shell/Signal.kt), and the public adb keys its adb endpoint
 * lets in (shell/adb/AdbEndpoint.kt).
 */
@Serializable
data class WatchSettings(
    val relayUrl: String = "",
    val relayToken: String = "",
    val prismUrl: String = "",
    val deviceName: String = "",
    val adbKeys: String = "",
)

/**
 * An approval decided on the watch. [approve]: with [signature], the watch
 * key's SSHSIG over the approval as the inbox had it (Approvals.signedData);
 * else denied.
 */
@Serializable
data class ApprovalAnswer(val id: String, val approve: Boolean, val signature: String? = null)

/** A question answered on the watch: an item's id to the chosen labels or one text. */
@Serializable
data class QuestionAnswer(val id: String, val answers: Map<String, List<String>>)

/** How an answer went: [error] null once it reached the workers (or the item was gone). */
@Serializable
data class Result(val id: String, val error: String? = null)

/**
 * How the phone's dictation of listening [id] goes. [kind]: "speech" (speech
 * began), "writing" (the utterance ended: the watch stops sending),
 * "heard" ([text] as heard), "text" ([text] cleaned up: what was said, the
 * end), "nothing" (nothing was said, the end), "failed" ([text] says why,
 * the end).
 */
@Serializable
data class VoiceEvent(val id: String, val kind: String, val text: String = "")

/** What the owner said to the watch's assistant; [fresh]: a new conversation, else the last one goes on. */
@Serializable
data class AssistRequest(val id: String, val text: String, val fresh: Boolean = false)

/** One line of the assistant's answer, as the watch shows it. */
@Serializable
data class AssistLine(
    /** "user", "answer", "step", "card", "problem". */
    val kind: String,
    val text: String,
    val running: Boolean = false,
    val failed: Boolean = false,
)

/** The assistant's turn for request [id]: the conversation so far, and whether it still runs. */
@Serializable
data class AssistUpdate(val id: String, val lines: List<AssistLine>, val running: Boolean)

/**
 * The phone's push of the watch's metrics: [error] null once the endpoint
 * took them; [code] the endpoint's HTTP status, -1 when it didn't get there.
 */
@Serializable
data class MetricsResult(val error: String? = null, val code: Int = -1)

/**
 * An agent as the watch lists it. Only what changes when it starts, ends or
 * begins to wait, so the DataItem (and the watch's wakeup) changes only then:
 * [since] is when it started while it is active, else when it ended.
 */
@Serializable
data class WatchAgent(
    val id: String,
    val title: String,
    /** `running`, `waiting` (a question is pending), `finished`, `failed` or `stale`. */
    val status: String,
    /** The machine its thread runs on, or its target. */
    val place: String = "",
    /** Epoch seconds. */
    val since: Long = 0,
) {
    val active: Boolean get() = status == "running" || status == "waiting"
}

/** The agents the phone knows: the active ones first, then the latest that ended. */
@Serializable
data class AgentList(val agents: List<WatchAgent> = emptyList())

/** For agent [agent]: [action] `activity` (its latest steps), `send` ([text] into its thread) or `stop`. */
@Serializable
data class AgentRequest(val id: String, val agent: String, val action: String, val text: String = "")

/** One step of an agent's thread, as the watch shows it (ActivityItem, cut short). */
@Serializable
data class AgentStep(
    /** "user", "answer" or "step" (a command, a file change, a tool call…). */
    val kind: String,
    val text: String,
    val running: Boolean = false,
    val failed: Boolean = false,
)

/**
 * The phone's answer to [AgentRequest] [id]: [error] null when it went; the
 * agent as it is now, and its steps. [retry]: with an error, whether it may
 * have gone all the same, so a retry sends the same [id] (the workers do it
 * once); without, the workers said no, and a retry is a new request.
 */
@Serializable
data class AgentReply(
    val id: String,
    val error: String? = null,
    val retry: Boolean = false,
    val agent: WatchAgent? = null,
    val steps: List<AgentStep> = emptyList(),
)
