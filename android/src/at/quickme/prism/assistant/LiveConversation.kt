package at.quickme.prism.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import at.quickme.prism.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import at.quickme.prism.AssistFocus
import at.quickme.prism.AudioContext
import at.quickme.prism.Earcons
import at.quickme.prism.Settings
import at.quickme.prism.Speaker
import at.quickme.prism.assistant.LiveConversationProtocol.string
import at.quickme.prism.assistant.core.AnswerPace
import at.quickme.prism.assistant.core.LiveMode
import at.quickme.prism.assistant.core.PlayedPace
import at.quickme.prism.assistant.core.TimedPace
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.VoiceClock
import at.quickme.prism.assistant.core.VoiceFilter
import at.quickme.prism.assistant.core.Waits
import at.quickme.prism.recordings.LiveTape
import at.quickme.prism.shared.LiveInboxItem
import at.quickme.prism.wake.WakeWord
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import io.sentry.Sentry
import io.sentry.metrics.MetricsUnit
import io.sentry.metrics.SentryMetricsParameters

/** Runs a task GPT-Live hands on, or one typed while Live had no session (AssistantSession.liveDelegate). */
internal fun interface LiveDelegate {
    suspend fun run(task: String, files: List<AssistAttachment>, progress: (String) -> Unit): Done

    /** What the task came to: what Live says, and the inbox reports it read, marked read once Live has the result. */
    class Done(val text: String, val read: List<LiveInboxItem> = emptyList())
}

/** What Live makes way for: a phone call the owner asked Prism for, or media the assistant or the owner started. */
internal enum class Away { PhoneCall, Media }

/** One foreground voice call. Socket events and call state are consumed on Main. */
internal class LiveConversation(
    private val context: Context,
    private val scope: CoroutineScope,
    private val tools: ThreadTools,
    private val chat: LiveChat,
    private val onEnd: (String?) -> Unit,
    /** Something of [unfinished] changed: the phone keeps it (LiveKeep.kt). */
    private val onKeep: () -> Unit = {},
    /** When the session began (wall clock), for the call notification's timer. */
    val startedAt: Long = System.currentTimeMillis(),
    /** Who does GPT-Live's tasks: the assistant model, with all of Prism's tools. */
    private val delegate: LiveDelegate,
    /** Records what the owner and Prism say; closed with the call. */
    private val tape: LiveTape? = null,
    /** The chat it is in, for the log. */
    private val chatId: String = "",
) {
    enum class Phase { Connecting, Reconnecting, Listening, Thinking, Speaking, OnHold }

    var phase by mutableStateOf(Phase.Connecting)
        private set
    var level by mutableFloatStateOf(0f)
        private set
    /**
     * The loudness of what is heard now, as the RMS of 16-bit samples: the
     * microphone while it listens, the answer while it plays; 0 while muted.
     * Live's field (LiveBorealis.kt) follows it.
     */
    var audioLevel by mutableFloatStateOf(0f)
        private set
    /**
     * Nothing the microphone hears is sent, once [lastWords] are over; once
     * the conversation has been quiet for [PARK_AFTER_MS], it is [parked].
     */
    var muted: Boolean
        get() = mutedState
        private set(value) {
            mutedState = value
            tapeMic()
        }
    private var mutedState by mutableStateOf(false)
    /**
     * Muted, with the microphone off and nothing being said: Live is no call
     * to Android then (LiveCall.settle), whose focus nobody else gets while
     * it is up, and lends its own. So a keyboard can take dictation. Until
     * the unmute, or until Live makes way.
     */
    var idle by mutableStateOf(false)
        private set
    /** Just muted, Live still listens for [LAST_WORDS_MS]: the owner often mutes before the last word is quite out. */
    private var lastWords: Job? = null
    /** Whether what the microphone hears counts. */
    private val listens get() = !muted || lastWords != null
    /** When the mute's or unmute's chime last began (elapsed realtime, ms). */
    private var muteChimeAt = 0L
    /** Whether the owner was speaking as it began, as far as is known by now: then it goes out with the words. */
    private var muteChimeOverWords = false
    /** As it was muted, the owner had said something that Live may wait to hear more of. */
    private var midTurn = false
    /**
     * Muted and quiet, Live has no session: no WebRTC or socket, no
     * microphone, no camera, so a long mute uses no voice minutes or tokens.
     * The call (its notification, the call's audio route) stays, and so does
     * Prism's voice: what tasks come to, Prism says itself ([replies]), also
     * the answer to what is typed ([askPrism]). Only unmuting connects again,
     * with the chat as context.
     */
    var parked by mutableStateOf(false)
        private set
    /** Live started or was unmuted, and the session isn't up yet: what the owner says waits in [backlog] for it. */
    var hearing by mutableStateOf(false)
        private set
    private var hearingJob: Job? = null
    /**
     * What was said before the session was up, in memory only; it goes out
     * also when muted again since. And what Live got, until it has surely
     * heard it: a network that is gone is noticed only seconds later.
     */
    private val backlog = LiveBacklog().also { it.onAdd = tape?.let { tape -> tape::owner } }
    /** Whether an earlier unmute left words in the [backlog]. */
    private var spoken = false
    /** gpt-realtime gets the [backlog], and what is said meanwhile behind it. */
    private var sending: Job? = null
    /** How many samples gpt-realtime's session got: the clock of its turns' ends. */
    private var sent = 0L
    /** Where in [sent] each turn ended that gpt-realtime has yet to write down, by Realtime item. */
    private val turnEnds = HashMap<String, Long>()
    /** Where the last turn ended, and the last one it was asked to answer. */
    private var turnEnd = 0L
    private var askedEnd = 0L
    /** The last turn that ran a tool: it is never asked again. */
    private var toolTurn = -1
    /** What the owner asked for in it, until the chat has an answer. */
    private var toolAsked: String? = null
    /** Which of the owner's lines that was ([ownerLines]). */
    private var toolLine = 0
    /** The session dropped before Live answered what the chat has: the next one does. */
    private var unanswered = false
    /** What it was as the process ended, muted: for the session the unmute opens. */
    private var unansweredMuted: String? = null
    /** When a muted gpt-realtime was last asked whether all has arrived (elapsed realtime, ms; 0: not since it connected), and whether it said so. */
    private var checkedAt = 0L
    private var inTouch = false
    /** Parks the conversation once a mute has been quiet long enough. */
    private var parking: Job? = null
    /** Whether the parked conversation ran on GPT-Live: waking, it tries that again. */
    private var parkedOnLive = false

    private var socket: WebSocket? = null
    /** GPT-Live's WebRTC session while Live runs on it; null on gpt-realtime's socket. */
    var rtc by mutableStateOf<LiveRtc?>(null)
        private set
    /**
     * Whether the composer keeps the camera button's place: on GPT-Live,
     * unless its session turned out unable to send video.
     */
    val cameraPlace: Boolean get() = rtc?.let { if (it.videoKnown) it.canSendVideo else LiveRtc.mayHaveVideo } ?: false

    /** Whether the camera is on (GPT-Live only), and whether it shows the front one. */
    var videoOn by mutableStateOf(false)
        private set
    var frontCamera by mutableStateOf(false)
        private set
    private var liveRetry = 0
    /** GPT-Live sessions that dropped before [STABLE_SESSION_MS]: the second brings gpt-realtime. */
    private var liveDrops = 0
    /** When the GPT-Live session in use became ready: one that held a while counts no drop against the next. */
    private var liveReadyAt = 0L
    private var liveLevels: Job? = null
    /** GPT-Live's voice hasn't been heard since the network was gone: an answer that ends now was lost. */
    private var unheardVoice = false
    /** What GPT-Live says now may have waited for the network: it is late. */
    private val late get() = unheardVoice || rtc?.gone == true
    /** Asks GPT-Live for a lost answer again. */
    private var askingAgain: Job? = null
    /** Who speaks in GPT-Live's turn under way: the owner (true), Live (false), or no one. */
    private var liveSpeaker: Boolean? = null
    private var gatewayUrl: okhttp3.HttpUrl? = null
    private var gatewayKey = ""
    private var deadline: Job? = null
    private var renewal: Job? = null
    private var reconnecting: Job? = null
    private lateinit var request: Request
    private lateinit var instructions: String
    private lateinit var history: () -> List<Pair<String, String>>
    private var retry = 0
    private val callStartedAt = SystemClock.elapsedRealtime()
    private var disconnectedAt = callStartedAt
    private var connectionAttempt = 0
    private var started = false
    private var speechActive = false
    private var recording: Job? = null
    private var playing: Job? = null
    /** The tools gpt-realtime called. */
    private var toolCall: Job? = null
    /** The tasks under way (GPT-Live's, and those typed while parked), all of them ended with the call. They need no session. */
    private val delegations = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    /** The last of them: each begins after the one before. */
    private var delegation: Job? = null
    private val delegating: Boolean get() = tasks.any { !it.over }
    /** Results that found no session to go to: while parked, Prism says them itself, else the next session does. */
    private val replies: LiveReplies = LiveReplies(object : LiveReplies.Voice {
        override val free get() = parked && muted && !held && !ended && announcing == null && !AssistFocus.lent
        override fun say(text: String, next: List<String>, done: (Boolean) -> Unit) {
            phase = Phase.Speaking
            onKeep()
            speakLocally(text, chime = false, next = next, done = done)
        }
        override fun begins(reply: LiveDelegate.Done) {
            lines.prism(reply.text)
        }
        override fun heard(reply: LiveDelegate.Done) {
            if (reply.read.isNotEmpty()) inbox.delivered(reply.read)
            // The next session may hand the task on again, from the chat.
            tasks.filter { it.done === reply }.forEach { it.done = LiveDelegate.Done(LiveConversationProtocol.alreadyTold(reply.text)) }
            onKeep()
        }
        override fun quiet() {
            if (parked) phase = resting()
        }
    })
    /** Results that Live's session has and may not have said yet. */
    private val given = LiveGiven()
    private var settling: Job? = null
    /** The call's tasks. A new session may hand one on again, from the chat it starts with. */
    private val tasks = ArrayList<Task>()
    /** What the owner last said or typed in GPT-Live's session: a task in other words is one from the chat. */
    private var liveHeard = ""
    /** The words of a task whose turn GPT-Live has yet to write down. */
    private var unwritten: String? = null

    /** A task: what the owner [asked], and its [words]; its result goes to [item] of [session], GPT-Live's that handed it on (null: typed while parked). */
    private inner class Task(val asked: String, val words: String, var session: LiveRtc?, var item: String?) {
        /** When the owner said it. */
        val askedAt = spokeAt
        var done: LiveDelegate.Done? = null
        /** Which of the owner's lines asked for it ([ownerLines]). */
        var line = 0
        var begun = false
        /** It runs no more. */
        var over = false
        /** Its result is old news: said only to a session that hands it on again. */
        var silent = false
        /** The chat went on after that: no session hands it on again. */
        var answered = false
    }
    /** The task that runs now. */
    private var doing: Task? = null
    private var announcedToolTurn: Int? = null
    private var waiting: Job? = null
    /**
     * Leaves only the owner's voice in what Live hears, from whichever
     * recorder runs; null: not set up on this phone, or switched off. From [start] on.
     */
    private var voiceFilter: LiveVoiceFilter? = null
    /** How much later than the microphone Live hears the owner. */
    private val filterDelayMs get() = if (voiceFilter?.filter?.works == true) VoiceFilter.DELAY_MS.toLong() else 0L
    /** Gemini Live's sounds (Earcons.kt). */
    private val earcons = Earcons(context)
    private val audioManager = context.getSystemService(AudioManager::class.java)
    /**
     * The call's audio mode and route are set on [routing], never on the main
     * thread: while the mode changes, AudioService holds its locks for up to
     * a second, and each of these calls waits for them.
     */
    @Volatile private var communicationMode = false
    /** [routing] only. */
    private var requestedRoute: Int? = null
    /** Whether the route's listeners are registered. [routing] only. */
    private var routeFollowed = false
    @Volatile private var headsetRoute: Int? = null
    /** The communication device as [routing] last saw it, for the main thread. */
    @Volatile private var communicationDevice: AudioDeviceInfo? = null
    private val communicationRouteChanged = AudioManager.OnCommunicationDeviceChangedListener { device ->
        if (communicationMode) {
            communicationDevice = device
            output?.route = device
            log("output route type=" + device?.type)
        }
    }
    private val routeChanges = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = updateCommunicationRoute()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = updateCommunicationRoute()
    }
    private var ended = false
    /** When the owner last said or typed something in this call (elapsed realtime, ms; 0: not yet). */
    private var spokeAt = 0L
    /** When the microphone was last muted or unmuted in this call, or that was asked for in words (elapsed realtime, ms; 0: not yet). */
    private var muteSetAt = 0L
    private var ready = false
    private var held = false
        set(value) {
            field = value
            tapeMic()
        }

    /** The recording's own microphone is open only while Live hears the owner. */
    private fun tapeMic() {
        tape?.mic(!mutedState && !held && !ended)
    }

    /**
     * What Live makes way for now (LiveCall.handOver, makeWay): it is held and
     * [parked], with no microphone, voice, audio focus or session, until
     * [comeBack]. Muting still counts, for after it.
     */
    var away by mutableStateOf<Away?>(null)
        private set
    val onPhoneCall get() = away == Away.PhoneCall
    /** How many phone calls and playbacks Live made way for, and for which last. */
    private var phoneCalls = 0
    private var lastAway = Away.PhoneCall
    /** One was made since the last session: the next one hears of it, with [duringCall]. */
    private var afterCall = false
    /** What Live makes way for is media the owner started by hand: no task's doing, and nothing the next session has to know. */
    private var ownersMedia = false
    /** What tasks came to while the call or media they started went on: old news once Live is back. */
    private val duringCall = ArrayList<String>()
    private var needsResponse = false
    private var responseRequested = false
    /** The turn the response asked for answers; a later turn supersedes it. */
    private var requestedTurn = 0
    private var responseActive = false
    private var discardAudio = false
    private var turnVersion = 0
    private var playback: LivePlayback? = null
    /** The call's speaker while communication audio is on; its reference feeds the echo canceller. */
    @Volatile private var output: LiveOutput? = null
    private var outputJob: Job? = null
    @Volatile private var renderReference: LiveRenderReference? = null
    /** Resumes a reply paused for speech the gateway didn't confirm (pauseForSpeech). */
    private var interruptionCheck: Job? = null
    /** When the microphone last heard speech while a reply was paused. */
    private var heardSpeechAt = 0L
    private var playbackSocket: WebSocket? = null
    private var audioItem = ""
    private var contentIndex = 0
    private var answer = ""
    /** How many lines of the owner's the chat got. */
    private var ownerLines = 0
    /** What was said, in the order it was, as the chat gets it. */
    private val lines: LiveLines = LiveLines(object : LiveChat by chat {
        override fun said(text: String, before: String, typed: Boolean) {
            chat.said(text, before, typed)
            // Written down only after the tool it asked for was called.
            if (++ownerLines == toolLine) toolAsked = text
            onKeep()
        }

        override fun words(key: String, text: String, pace: AnswerPace) {
            given.begins(key)
            chat.words(key, text, pace)
        }

        override fun answered(key: String, text: String) {
            chat.answered(key, text)
            given.ends(key, said = text.isNotBlank())
            if (text.isBlank()) return
            for (task in tasks) if (task.done != null) task.answered = true
            toolAsked = null
            onKeep()
            settling?.cancel()
            if (!given.isEmpty) settling = scope.launch {
                while (!quiet() || SystemClock.elapsedRealtime() - lastActivityMs < GOES_ON_MS) delay(500)
                given.silent()
                onKeep()
            }
        }
    }, SystemClock::elapsedRealtime)
    /** When GPT-Live's words are heard. */
    private var voiceClock = VoiceClock()
    /** gpt-realtime's reply under way, by what the speaker has played of it. */
    private var replyPace: PlayedPace? = null
    /** The tools gpt-realtime called that the chat shows at work, by call ID: their names. */
    private val calling = LinkedHashMap<String, String>()
    private val handledCalls = HashSet<String>()

    /** When anything last happened in the conversation (elapsed realtime, ms): Live's quiet interval. */
    private var lastActivityMs = SystemClock.elapsedRealtime()
    /**
     * Watched threads' updates (LiveInbox): read silently, spoken only as one
     * short local sentence when [LiveAttention] allows. Never part of the
     * Realtime conversation.
     */
    val inbox = LiveInbox(context, scope, ::attention, ::announce)
    /** Prism's own voice while Live is muted: the one that reads the assistant's answers aloud. */
    private val voice = LiveVoice(scope,
        make = { withContext(Dispatchers.IO) { Speaker.synthesize(context, it) } },
        play = Speaker::playOver,
        failed = { log("the assistant's voice failed (${it.javaClass.simpleName}): Android's own says it", warning = true) },
    )
    /** Android's on-device voice for the inbox's announcements (not the model), and for what [voice] can't say. */
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    /** The announcement playing, and what to call when it ends (true: played to its end). */
    private var announcing: ((Boolean) -> Unit)? = null
    /** The utterance the announcement plays: a late callback of a stopped one changes nothing. */
    private var announcingId: String? = null

    private fun active() {
        lastActivityMs = SystemClock.elapsedRealtime()
    }

    /** Where the conversation stands, for [LiveAttention]. */
    fun attention() = LiveAttention.Floor(
        // Parked, announcements (Prism's own voice) still play.
        ready = ready || parked,
        ended = ended,
        held = held,
        listening = phase == Phase.Listening,
        // (Whoever borrows the focus takes dictation, most likely.)
        ownerPending = speechActive || needsResponse || lines.ownerPending || liveSpeaker == true || AssistFocus.lent,
        responding = responseRequested || responseActive,
        playing = playing?.isActive == true || playback != null || (rtc != null && phase == Phase.Speaking),
        toolRunning = toolCall?.isActive == true || delegating,
        announcing = announcing != null,
        lastActivityMs = lastActivityMs,
        // (Not yet while the app or the phone is only asked.)
        away = away != null && (afterCall || ownersMedia),
    )

    /**
     * Says [text] itself ([speakLocally]). The mic sends silence until it finishes.
     * [done] says whether it played to its end so interrupted updates stay unread.
     */
    private fun announce(text: String, done: (Boolean) -> Unit) = speakLocally(text, chime = true) { played ->
        done(played)
        // What a task came to meanwhile.
        replies.speak()
    }

    /** Muted, in the assistant's voice, else in Android's own; [next] is said after it. */
    private fun speakLocally(text: String, chime: Boolean, next: List<String> = emptyList(), done: (Boolean) -> Unit) {
        if (ended || announcing != null || (!muted && !ttsReady) || AssistFocus.lent) {
            done(false)
            return
        }
        // Another app may have taken it for good since the mute.
        if (idle && !AssistFocus.held) askFocus()
        val id = "live-inbox-${SystemClock.elapsedRealtime()}"
        announcing = done
        announcingId = id
        sendMicrophone()
        // Muted, without it: the unmute's sound says that the microphone is on.
        if (chime && !muted) earcons.liveUnmute()
        voice.say(text, muted, next, played = { finishAnnouncement(true, id) }) {
            if (!ttsReady || tts?.speak(text, TextToSpeech.QUEUE_FLUSH, android.os.Bundle(), id) != TextToSpeech.SUCCESS) {
                finishAnnouncement(false, id)
            }
        }
    }

    /** Ends the announcement; with [utterance], only if that is the one playing. */
    private fun finishAnnouncement(played: Boolean, utterance: String? = null) {
        if (utterance != null && utterance != announcingId) return
        val done = announcing ?: return
        announcing = null
        announcingId = null
        sendMicrophone()
        announcementGate.outputEnded(SystemClock.elapsedRealtime())
        active()
        done(played)
    }

    /** Whether GPT-Live hears the microphone, as things stand; before its session is ready only the [backlog] does. */
    private fun sendMicrophone() {
        rtc?.micEnabled(ready && listens && !held && announcing == null)
    }

    private fun stopAnnouncement() {
        if (announcing == null) return
        voice.stop()
        runCatching { tts?.stop() }
        finishAnnouncement(false)
    }

    private fun startVoice() {
        if (tts != null) return
        tts = TextToSpeech(context) { status ->
            scope.launch {
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady && (tts?.setLanguage(java.util.Locale.ENGLISH) ?: TextToSpeech.LANG_NOT_SUPPORTED) < TextToSpeech.LANG_AVAILABLE) {
                    log("English TTS unavailable, using the default voice for local notices", warning = true)
                }
                tts?.setAudioAttributes(AudioContext.ASSISTANT)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { scope.launch { finishAnnouncement(true, utteranceId.orEmpty()) } }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { scope.launch { finishAnnouncement(false, utteranceId.orEmpty()) } }
                    override fun onError(utteranceId: String?, errorCode: Int) { scope.launch { finishAnnouncement(false, utteranceId.orEmpty()) } }
                    override fun onStop(utteranceId: String?, interrupted: Boolean) { scope.launch { finishAnnouncement(false, utteranceId.orEmpty()) } }
                })
                if (ttsReady) replies.resume()
            }
        }
    }

    /** The first session is up, or Live is back without one. */
    private fun begun() {
        if (started) return
        started = true
        startVoice()
        inbox.start()
        waiting = scope.launch { snapshotFlow { phase }.collectLatest { if (it == Phase.Thinking) waitSounds() } }
    }

    /** What tasks came to while Live made way: the session after it hears that. */
    val during: List<String> get() = if (away == null) emptyList() else duringCall.toList()

    /** What has yet to reach the owner, should the process end now. */
    fun unfinished(): List<LiveSaved.Task> =
        (given.unsaid() + replies.kept()).map { kept ->
            LiveSaved.Task(tasks.firstOrNull { it.done === kept.done }?.asked.orEmpty(), kept.done.text, kept.next, kept.begun, kept.done.read)
        } + tasks.filterNot { it.over }.map { LiveSaved.Task(it.asked) } +
            // The chat still ends with the request: the next session would hand it on again.
            tasks.filter { it.silent && !it.answered }
                .mapNotNull { task -> task.done?.let { LiveSaved.Task(task.asked, it.text, read = it.read, silent = true) } } +
            listOfNotNull(toolAsked?.let { LiveSaved.Task(it) })

    /**
     * What was unfinished as the process ended. A task that ran then isn't
     * run again: it may have done what was asked. Prism says so, and a session
     * that hands it on again from the chat gets that as its result.
     */
    private fun restore(saved: LiveSaved) {
        for (task in saved.tasks) {
            val done = LiveDelegate.Done(task.result ?: LiveConversationProtocol.cutOff(task.asked), task.read)
            tasks += Task(task.asked, words(task.asked), session = null, item = null).also {
                it.done = done
                it.begun = true
                it.over = true
                it.silent = task.silent
            }
            if (!task.silent) replies.restore(LiveReplies.Kept(done, task.next, task.begun))
        }
    }

    /** [saved]: this Live's process ended, and it goes on as it was. [startMuted]: with no microphone until the owner unmutes. */
    fun start(instructions: String, history: () -> List<Pair<String, String>>, saved: LiveSaved?, startMuted: Boolean) {
        // Ended before it began (a phone call is on): it said so already.
        if (ended) return
        voiceFilter = LiveVoiceFilter.open(context)
        // Live's sound goes with what the owner sees: the field turned Live
        // with the tap, so its sound plays now, not once the session is up.
        // (end() plays the end, as the field turns back.)
        // Back after a restart, only the open microphone is worth a sound.
        val paused = saved?.paused == true
        if (saved == null) earcons.liveStart() else if (!startMuted && !paused) earcons.liveUnmute()
        val url = Settings.assistantUrl(context).trimEnd('/').removeSuffix("/v1").toHttpUrlOrNull()
        val key = Settings.assistantApiKey(context)
        if (url == null || !url.isHttps || key.isBlank()) {
            end(NO_GATEWAY)
            return
        }
        idle = startMuted && !paused
        if (!paused && !takeFocus()) return
        this.instructions = instructions
        this.history = history
        request = Request.Builder()
            .url(url.newBuilder().addPathSegments("v1/realtime").addQueryParameter("model", LiveConversationProtocol.MODEL).build())
            .header("Authorization", "Bearer $key")
            .header(CHAT_HEADER, chatId)
            .build()
        gatewayUrl = url
        gatewayKey = key
        saved?.let(::restore)
        if (paused) {
            // As makeWay left it: nothing of it is heard, or takes the audio, until comeBack.
            muted = startMuted
            held = true
            away = Away.Media
            lastAway = Away.Media
            afterCall = true
            duringCall += saved.during
            begun()
            park()
            return
        }
        // The process ended before Live had answered: the session does, as after a lost one.
        val open = saved?.let { LiveResume.unanswered(it, history().lastOrNull()) }
        // (Asked after the tasks: [askedSince].)
        if (open != null) ownerLines++
        if (startMuted) {
            unansweredMuted = open
            // No session and no microphone until the owner unmutes.
            muted = true
            begun()
            park()
            parkWhenQuiet()
            return
        }
        unanswered = open != null
        val limited = gptLiveBackAt - System.currentTimeMillis()
        if (limited > 0) {
            chat.noted("GPT-Live is out of voice usage for another ${minutes(limited)}: Live uses gpt-realtime, without video.")
            startCommunicationAudio()
            hear()
            connect()
        } else connectLive()
    }

    private fun minutes(ms: Long): String {
        val m = ((ms + 59_999) / 60_000).coerceAtLeast(1)
        return if (m < 90) "$m min" else "${(m + 30) / 60} h"
    }

    /** Starts GPT-Live; if it can't start, Live goes on with gpt-realtime and says so in the chat. */
    private fun connectLive() {
        val url = gatewayUrl ?: return
        connectionAttempt++
        if (!held) phase = if (started) Phase.Reconnecting else Phase.Connecting
        log("gpt-live connecting retry=$liveRetry")
        // The call's mode first: GPT-Live's voice (a voice call's stream) is then Live's, not another app's call.
        if (!held) startCommunicationAudio(output = false)
        // The microphone records from now on; the session hears it once it is up.
        if (listens) hear()
        val session = try {
            LiveRtc(context, scope, onEvent = { receiveLive(it) }, onLost = { liveLost(it) }, onArrived = ::liveArrived, onCameraLost = ::cameraLost,
                onVoice = { pcm, rate -> tape?.prism(pcm, rate) }, onGap = ::voiceBroke)
        } catch (e: RuntimeException) {
            log("gpt-live couldn't start WebRTC $e", warning = true)
            useRealtime("GPT-Live couldn't start on this phone: Live uses gpt-realtime, without video.")
            return
        }
        rtc = session
        tape?.model(LiveConversationProtocol.LIVE_MODEL)
        liveHeard = ""
        voiceClock = VoiceClock()
        // The camera that was on (a session that dropped) or is turned on
        // while this one connects shows as soon as the session can carry it,
        // not once it has connected: the overlay shows its picture at once.
        scope.launch {
            snapshotFlow { session.canSendVideo || rtc !== session }.first { it }
            if (rtc === session && !ended && !held && videoOn && !session.camera(true, back = !frontCamera)) videoOn = false
        }
        scope.launch {
            try {
                session.connect(url, gatewayKey, chatId, LiveConversationProtocol.liveSession(LIVE_INSTRUCTIONS, history()))
                if (rtc !== session || ended) return@launch session.close()
                liveReady(session)
            } catch (e: CancellationException) {
                session.close()
                throw e
            } catch (e: Exception) {
                session.close()
                if (rtc !== session || ended) return@launch
                rtc = null
                log("gpt-live unavailable " + ((e as? LiveRtc.Refused)?.let { "code=${it.code} ${it.body.take(300)}" } ?: e.toString()), warning = true)
                val refused = e as? LiveRtc.Refused
                if (refused?.code == 401 || refused?.code == 403) {
                    end("The assistant gateway didn't authorize Live.")
                    return@launch
                }
                val note = when {
                    refused?.usageLimited == true -> {
                        val wait = refused.resetsInMs ?: 30 * 60_000L
                        gptLiveBackAt = System.currentTimeMillis() + wait
                        "GPT-Live is out of voice usage for another ${minutes(wait)}: Live uses gpt-realtime, without video."
                    }
                    refused != null -> "GPT-Live didn't start (${refused.code}): Live uses gpt-realtime, without video."
                    else -> "GPT-Live couldn't connect: Live uses gpt-realtime, without video."
                }
                useRealtime(note)
            }
        }
    }

    /** GPT-Live's voice broke up on its way here; [ended]: that of a whole session, in so many gaps. */
    private fun voiceBroke(gap: LiveLoss.Gap, ended: Int?) {
        val about = mapOf(
            "live.concealed_ms" to gap.ms, "live.silent_ms" to gap.silentMs, "live.packets_lost" to gap.lost, "live.jitter_ms" to gap.jitterMs,
            "live.muted" to muted, "live.phase" to phase.name, "live.output" to (communicationDevice?.type ?: 0), "live.gaps" to (ended ?: 1),
        )
        val told = "ms=${gap.ms} silentMs=${gap.silentMs} lost=${gap.lost} jitterMs=${gap.jitterMs} muted=$muted output=${communicationDevice?.type}"
        if (ended != null) return log("gpt-live voice of the session: gaps=$ended $told", about = about)
        log("gpt-live voice broke up $told", warning = true, about = about)
        Sentry.metrics().distribution("live.voice.gap", gap.ms.toDouble(), MetricsUnit.Duration.MILLISECOND, SentryMetricsParameters.create(about + (Log.CHAT to chatId)))
    }

    /** Live goes on with gpt-realtime, [note] saying so in the chat. */
    private fun useRealtime(note: String) {
        videoOn = false
        chat.noted(note)
        // gpt-realtime brings its own speaker: the route starts again with it,
        // unless the owner is being heard on it.
        if (hearing) startOutput() else releaseCommunicationAudio()
        connect()
    }

    /** The camera failed or was taken: off, as the composer shows it. */
    private fun cameraLost(reason: String) {
        log("gpt-live camera lost $reason", warning = true)
        rtc?.camera(false)
        videoOn = false
    }

    private fun liveReady(session: LiveRtc) {
        liveReadyAt = SystemClock.elapsedRealtime()
        ready = true
        if (!held) startCommunicationAudio(output = false)
        if (afterCall && session.send(whatWasMade(duringCall))) {
            afterCall = false
            duringCall.clear()
        }
        // Its chat may end with what the owner asked for: the result is on its way already.
        if (!unanswered && (delegating || !replies.isEmpty)) session.send(LiveConversationProtocol.LIVE_TASK_UNDER_WAY)
        if (!replies.isEmpty) scope.launch {
            // Live often asks for them itself first, from the chat (runDelegation).
            delay(ASKS_AGAIN_MS)
            if (rtc === session && ready) give { deliver(session, null, it) }
            onKeep()
        }
        if (unanswered) {
            unanswered = false
            active()
        }
        backlogWaits()
        session.hear(backlog, open = listens && !held && announcing == null, filter = voiceFilter?.filter, onTakeOver = ::stopHearing)
        session.voiceEnabled(!held)
        if (videoOn && (held || !session.camera(true, back = !frontCamera))) videoOn = false
        // Turned on before the session connected: GPT-Live hears of it now.
        if (videoOn) session.send(cameraContext(true))
        log("gpt-live ready video=${session.canSendVideo}")
        begun()
        phase = if (held) Phase.OnHold else Phase.Listening
        liveLevels?.cancel()
        liveLevels = scope.launch {
            var quietSince = 0L
            while (rtc === session) {
                val mic = if (muted || held) 0f else session.micLevel
                val voice = session.voiceLevel
                level = (mic / 32768f * 5f).coerceIn(0f, 1f)
                audioLevel = if (phase == Phase.Speaking) voice else mic
                val now = SystemClock.elapsedRealtime()
                voiceClock.voice(session.sound.sounds(now), session.sound.since)
                if (voice > VOICE_FLOOR) {
                    if (!session.gone) unheardVoice = false
                    quietSince = 0L
                    if (phase == Phase.Listening || phase == Phase.Thinking) phase = Phase.Speaking
                    active()
                } else if (phase == Phase.Speaking) {
                    if (quietSince == 0L) quietSince = now
                    else if (now - quietSince > SPEAKING_TAIL_MS) phase = if (delegating) Phase.Thinking else Phase.Listening
                }
                delay(50)
            }
        }
    }

    /** GPT-Live's network works ([LiveRtc.onArrived]); after a [gap], Live hears what never arrived. */
    private fun liveArrived(gap: Boolean, unsureMs: Long) {
        val session = rtc ?: return
        if (!ready) return
        if (!gap) {
            backlog.arrived((unsureMs * LiveBacklog.RATE / 1000).toInt())
            if (liveSpeaker != true) backlog.forget(UNSURE)
            return
        }
        // Back before WebRTC gave up.
        unheardVoice = true
        backlog.rewind(newSession = false)
        val said = backlog.trim()
        log("gpt-live back after a gap, unheard ms=${if (said) backlog.size * 1000L / LiveBacklog.RATE else 0}")
        if (said) session.hearAgain() else backlog.skip(backlog.size)
        active()
    }

    /** GPT-Live's session dropped: a new one (its context comes from the chat), or gpt-realtime after two tries. */
    private fun liveLost(reason: String) {
        val session = rtc ?: return
        log("gpt-live disconnected reason=$reason", warning = true)
        // A session that held a while dropped by chance; short ones count toward gpt-realtime.
        if (ready && SystemClock.elapsedRealtime() - liveReadyAt >= STABLE_SESSION_MS) liveRetry = 0
        else liveDrops++
        rtc = null
        ready = false
        liveLevels?.cancel()
        unheardVoice = false
        askingAgain?.cancel()
        // A task under way goes on: its result goes to the next session (runDelegation).
        // The next one answers what this one had not finished answering; else what came of the answer stays.
        val unsaid = takeBack()
        val again = when {
            !started -> unanswered
            delegating || !replies.isEmpty -> askedSince
            else -> unwritten != null || history().lastOrNull()?.first == "user"
        }
        if (again || unsaid) lines.drop() else lines.whole()
        unwritten?.let { liveTurn(user = true, it) }
        unwritten = null
        liveSpeaker = null
        // The next session hears what this one may not have, and what is said until then.
        if (!ended && listens) hear()
        session.close()
        if (ended) return
        unheard()
        unanswered = again
        if (!held) phase = if (started) Phase.Reconnecting else Phase.Connecting
        if (parkedInstead()) return
        if (!started || liveDrops >= 2) {
            useRealtime(
                if (started) "GPT-Live dropped: Live goes on with gpt-realtime, without video."
                else "GPT-Live couldn't connect: Live uses gpt-realtime, without video.",
            )
            return
        }
        reconnecting?.cancel()
        reconnecting = scope.launch {
            delay(1_000L shl liveRetry)
            liveRetry++
            connectLive()
        }
    }

    /** The owner asked for something after the last task and tool, which nothing has answered yet: no task's result does. */
    val askedSince: Boolean
        get() = unwritten == null && history().lastOrNull()?.first == "user" && ownerLines > maxOf(tasks.maxOfOrNull { it.line } ?: 0, toolLine)

    /** Gives Live's session what waits for one, by [send], which tells whether it went out. */
    private fun give(send: (LiveDelegate.Done) -> Boolean) {
        val waited = replies.kept()
        replies.give(send)
        for (result in waited) if (replies.left(result.done) == null) {
            // Lost with the session, if a later one failed to go out.
            if (ready) given.add(result) else replies.restore(result)
        }
    }

    /** What tasks came to, and the lost session took but never said, waits again: for the next one, or while muted for Prism itself. */
    private fun takeBack(): Boolean {
        val unsaid = given.takeBack()
        unsaid.forEach(replies::restore)
        return unsaid.isNotEmpty()
    }

    /** Turns the camera on or off; GPT-Live sees it, and the overlay shows it behind the composer. */
    fun toggleVideo() {
        val session = rtc ?: return
        // Also while the session still connects: the camera starts at once,
        // and GPT-Live hears of it once it is ready (liveReady).
        if (ended || held || !session.canSendVideo) return
        val on = !videoOn
        videoOn = if (on) session.camera(true, back = !frontCamera) else { session.camera(false); false }
        if (ready && on == videoOn) session.send(cameraContext(on))
    }

    /** As OpenAI's guide does: GPT-Live knows the view started or ended, without announcing it. */
    private fun cameraContext(on: Boolean) = LiveConversationProtocol.liveContext(
        if (on) "The owner is sharing their camera now. You can't see it yourself: hand anything about what it shows to Prism, which sees the current view. Don't announce this."
        else "The owner stopped sharing the camera. Don't announce this.",
    )

    fun flipCamera() {
        val session = rtc ?: return
        frontCamera = !frontCamera
        if (videoOn) session.flipCamera()
    }

    /** A turn GPT-Live finished, as it transcribed it: a line in the chat. */
    private fun liveTurn(user: Boolean, text: String) {
        if (liveSpeaker == user) liveSpeaker = null
        if (!user) return lines.whole(text)
        val line = text.trim()
        if (line.isEmpty()) return
        lines.owner(line)
    }

    /**
     * GPT-Live answered into a gap in the network: it says that again, and
     * the chat gets it then. (What the gap held back comes at once, so this
     * waits for the last of it. A new session answers the chat's last
     * question by itself.)
     */
    private fun sayAgain(session: LiveRtc) {
        liveSpeaker = null
        lines.drop()
        askingAgain?.cancel()
        askingAgain = scope.launch {
            delay(SAY_AGAIN_MS)
            if (rtc !== session || !ready) return@launch
            log("gpt-live's answer was lost in the gap, asked again")
            // Should it hand the task on again instead, that is no new one.
            liveHeard = ""
            session.send(LiveConversationProtocol.liveUserMessage(listOf(LiveConversationProtocol.Part.Text(SAY_AGAIN))))
            active()
        }
    }

    /** Ends the turn under way (a hold, a park): its words come no more. What was heard of a reply stays in the chat. */
    private fun finishLiveLine() {
        liveSpeaker = null
        lines.cut()
    }

    private fun receiveLive(event: JsonObject) {
        val session = rtc ?: return
        val type = event.string("type")
        if (type != "session.usage.updated") active()
        when (type) {
            // Who speaks now, and the first words; the turn comes whole with turn.done.
            "turn.created" -> if (!held) {
                val turn = event["turn"] as? JsonObject
                val user = turn?.string("role") == "user"
                liveSpeaker = user
                if (user) spokeAt = SystemClock.elapsedRealtime()
                if (user) liveHeard = turn.string("transcript")
                phase = if (user) Phase.Listening else Phase.Speaking
                if (!user) liveWords(event)
            }
            "turn.delta" -> if (liveSpeaker == true) liveHeard += event.string("delta") else if (!held && liveSpeaker == false) liveWords(event)
            "turn.done" -> if (!held) {
                val turn = event["turn"] as? JsonObject ?: return
                val user = turn.string("role") == "user"
                // Late, it says nothing about what was said since.
                if (user && !late) backlog.forget(TURN_DONE)
                if (user) unwritten = null
                // (With a task under way, what matters is still to come.)
                if (!user && late && !delegating) sayAgain(session) else liveTurn(user, turn.string("transcript"))
            }
            "output_transcript.added" -> if (!held && phase != Phase.Speaking) phase = Phase.Speaking
            // A task for Prism: the assistant model does it (runDelegation).
            "delegation.created" -> LiveConversationProtocol.liveDelegation(event)?.let { (item, task) -> runDelegation(session, item, task) }
            "error" -> {
                val error = event["error"] as? JsonObject
                log("gpt-live error code=" + error?.string("code") + " " + error?.string("message")?.take(200), warning = true)
            }
        }
    }

    /** The next words of GPT-Live's reply. Late ones, after a gap, wait for the whole: Live may say it all again (sayAgain). */
    private fun liveWords(event: JsonObject) {
        if (late) return
        val (words, start) = LiveConversationProtocol.liveWords(event)
        lines.words(words, start) { TimedPace(voiceClock) }
    }

    /**
     * Does a task GPT-Live handed on, after the ones before it, on the
     * assistant model (with the camera's view while it is on). Its steps
     * reach GPT-Live as commentary, its result as what to say. A session
     * lost meanwhile gets the result in the next one. That one often hands
     * the task on again as it starts, from the chat: it gets the result of
     * the first, and nothing is done twice.
     */
    private fun runDelegation(session: LiveRtc, item: String, task: String) {
        // A typed task comes without its words.
        val words = words(task.ifBlank { history().lastOrNull { it.first == "user" }?.second.orEmpty() })
        val heard = words(liveHeard)
        val fromChat = heard.isEmpty() || !words.startsWith(heard) && !heard.startsWith(words)
        if (fromChat && words.isNotEmpty()) tasks.lastOrNull { it.words == words }?.let { same ->
            log("gpt-live delegation again, from the chat done=${same.done != null}")
            same.session = session
            same.item = item
            same.done?.let { done ->
                val waited = replies.kept().firstOrNull { it.done === done }
                if (deliver(session, item, replies.left(done) ?: done)) {
                    replies.drop(done)
                    waited?.let(given::add)
                }
            }
            onKeep()
            return
        }
        val asked = Task(task.ifBlank { history().lastOrNull { it.first == "user" }?.second.orEmpty() }, words, session, item)
        tasks += asked
        asked.line = ownerLines
        // (One from the chat, never begun until now, is written down already.)
        if (task.isNotBlank() && liveSpeaker == true) {
            asked.line++
            unwritten = task
            // Another session gets the task from the chat (liveLost), not to hear again.
            if (!late) backlog.forget(TURN_DONE)
        }
        begin(asked, { LiveConversationProtocol.delegationTask(task, history()) }) {
            val camera = if (videoOn && rtc === session) session.snapshot() else null
            listOfNotNull(camera?.let { AssistAttachment(it, "image/jpeg", "camera.jpg") })
        }
    }

    /** Does [asked] after the tasks before it: [prompt] with [files]. Its result is said by Live's session, or without one by Prism itself ([replies]). */
    private fun begin(asked: Task, prompt: () -> String, files: suspend () -> List<AssistAttachment>) {
        val previous = delegation
        onKeep()
        delegation = delegations.launch {
            previous?.join()
            if (ended) return@launch
            asked.begun = true
            doing = asked
            if (!held && !replies.speaking) phase = Phase.Thinking
            log("delegation started typed=${asked.session == null}")
            val callsBefore = phoneCalls
            val done = try {
                delegate.run(prompt(), files()) { step ->
                    val session = asked.session
                    val item = asked.item
                    if (session != null && item != null && rtc === session && !ended) {
                        LiveConversationProtocol.liveDelegationReply(item, step, commentary = true).forEach(session::send)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("delegation failed ${e.javaClass.simpleName}", warning = true)
                LiveDelegate.Done("Prism's assistant couldn't do that.")
            } finally {
                asked.over = true
                doing = null
            }
            if (ended) return@launch
            asked.done = done
            val now = rtc
            if (phoneCalls != callsBefore) {
                // It placed a phone call or started media, over by the time Live can speak: "Calling Anna" isn't said after that,
                // also not to a session that hands the task on again from the chat.
                // Reports it read stay unread: nobody heard them.
                val over = LiveDelegate.Done(if (lastAway == Away.Media) LiveConversationProtocol.mediaOver(done.text) else LiveConversationProtocol.callOver(done.text))
                asked.done = over
                asked.silent = true
                if (now != null && ready && now === asked.session) deliver(now, asked.item, over)
                else if (now != null && ready && !afterCall) now.send(whatWasMade(listOf(done.text)))
                else duringCall += done.text
            } else if (now == null || !ready || !deliver(now, asked.item.takeIf { now === asked.session }, done)) {
                replies.add(done)
                tellRealtime()
            } else given.add(LiveReplies.Kept(done, next = 0, begun = false))
            active()
            onKeep()
            if (parked && !replies.speaking) phase = resting()
        }.also(::works)
    }

    /** The chat shows Live at work while [job], the newest, runs. */
    private fun works(job: Job) {
        chat.working(true)
        job.invokeOnCompletion { scope.launch { if (toolCall?.isActive != true && !delegating) chat.working(false) } }
    }

    /** What a parked Live does while Prism says nothing. */
    private fun resting(): Phase = if (held) Phase.OnHold else if (delegating) Phase.Thinking else Phase.Listening

    /** gpt-realtime says what tasks came to that it didn't run: GPT-Live's from before it, or typed while parked. */
    private fun tellRealtime() {
        if (rtc != null || socket == null || !ready || replies.isEmpty) return
        // The reply under way isn't about them: after it (response.done).
        if (responseRequested || responseActive) return
        var told = false
        give { left ->
            send(LiveConversationProtocol.realtimeResult(left.text)).also {
                if (it) told = true
                if (it && left.read.isNotEmpty()) inbox.delivered(left.read)
            }
        }
        onKeep()
        // Speaking, the owner gets it with the answer to that.
        if (!told || !ready || speechActive) return
        needsResponse = true
        active()
        respondWhenReady()
    }

    /** [text] without what the same words can differ in: case, punctuation, spaces. */
    private fun words(text: String) = text.lowercase().filter { it.isLetterOrDigit() }

    /** Sends [done] to [session]: as [item]'s result, or (null: its session is gone) as a result to say now. */
    private fun deliver(session: LiveRtc, item: String?, done: LiveDelegate.Done): Boolean {
        val messages = if (item != null) LiveConversationProtocol.liveDelegationReply(item, done.text, commentary = false)
        else LiveConversationProtocol.liveLateResult(done.text)
        val sent = messages.map(session::send).all { it }
        if (sent && done.read.isNotEmpty()) inbox.delivered(done.read)
        return sent
    }

    private fun connect() {
        tape?.model(LiveConversationProtocol.MODEL)
        val connectingAt = SystemClock.elapsedRealtime()
        connectionAttempt++
        sent = 0
        turnEnds.clear()
        turnEnd = 0
        askedEnd = 0
        checkedAt = 0
        log("gateway connecting retry=$retry")
        deadline = scope.launch {
            delay(15_000)
            connectionLost("setup timeout")
        }
        socket = client.newWebSocket(request, object : WebSocketListener() {
            private var session: JsonObject? = null

            override fun onMessage(webSocket: WebSocket, text: String) {
                scope.launch {
                    if (socket !== webSocket) return@launch
                    val event = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return@launch
                    when (event.string("type")) {
                        "session.created" -> {
                            session = event["session"] as? JsonObject
                            send(LiveConversationProtocol.configure(instructions, tools.schemas))
                        }
                        "session.updated" -> if (ready) inTouch = true else {
                            val lines = history()
                            for ((role, line) in lines) {
                                if (!send(LiveConversationProtocol.text(role, line))) return@launch
                            }
                            deadline?.cancel()
                            retry = 0
                            ready = true
                            val delayMs = LiveConversationProtocol.renewalDelayMs(session, System.currentTimeMillis() / 1000)
                            val now = SystemClock.elapsedRealtime()
                            log("gateway ready setupMs=" + (now - connectingAt) +
                                " offlineMs=" + (now - disconnectedAt) + " renewInMs=$delayMs")
                            scheduleRenewal(webSocket, delayMs)
                            begun()
                            if (held) phase = Phase.OnHold
                            else if (recording?.isActive != true && listens) listen()
                            else {
                                // Muted, the microphone stays off: this session is for what was said before.
                                startCommunicationAudio()
                                if (playing?.isActive == true) phase = Phase.Speaking else finishPlayback()
                            }
                            if (backlogWaits()) sendBacklog(webSocket)
                            // Said more since, the owner interrupts this and gets one answer to all.
                            // (Not a task of GPT-Live's: it would be done twice.)
                            val asked = lines.lastOrNull()?.takeIf { unanswered && it.first == "user" }?.second
                            unanswered = false
                            if (asked != null && tasks.none { it.words == words(asked) }) {
                                needsResponse = true
                                if (!held) phase = Phase.Thinking
                                respondWhenReady()
                            }
                            tellRealtime()
                        }
                        else -> receive(event)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                response?.close()
                scope.launch {
                    if (socket !== webSocket) return@launch
                    when (code) {
                        401, 403 -> end("The assistant gateway didn't authorize Live.")
                        404, 501 -> end("The assistant gateway doesn't offer Live audio.")
                        else -> connectionLost("socket failure (" + (code ?: t.javaClass.simpleName) + ")")
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                scope.launch { if (socket === webSocket) connectionLost("socket closed ($code)") }
            }
        })
    }

    private fun scheduleRenewal(ws: WebSocket, delayMs: Long) {
        renewal = scope.launch {
            delay(delayMs)
            while (socket === ws && ready) {
                if (!speechActive && !needsResponse && !responseRequested && !responseActive &&
                    playing?.isActive != true && toolCall?.isActive != true && lines.isEmpty
                ) {
                    connectionLost("scheduled session renewal", scheduled = true)
                    break
                }
                delay(1_000)
            }
        }
    }

    private fun connectionLost(reason: String, scheduled: Boolean = false) {
        val old = socket ?: return
        if (ready) {
            disconnectedAt = SystemClock.elapsedRealtime()
            // The next session hears what this one may not have, and what is said until then.
            if (scheduled) backlog.forget(UNSURE)
            unheard()
            // Never one that ran a tool: that would run again.
            unanswered = toolTurn != turnVersion && (needsResponse || responseRequested || responseActive)
        }
        // A reply that is whole says what it was given.
        if (!responseActive) lines.flush(all = true)
        val unsaid = takeBack()
        if (unsaid && !askedSince) unanswered = false
        socket = null
        ready = false
        deadline?.cancel()
        renewal?.cancel()
        if (scheduled) old.close(1000, null) else old.cancel()
        if (started && listens && !held) if (recording?.isActive == true) hearing = true else hear()
        log("gateway disconnected reason=$reason phase=$phase replyActive=$responseActive " +
            "speechActive=$speechActive output=" + playback?.diagnostics())
        if (responseActive) {
            playing?.cancel()
            // The next session answers it; else what came of the answer stays.
            if (unanswered || unsaid) lines.drop() else lines.whole()
            clearPlayback()
            answer = ""
            stopCalls()
        }
        responseActive = false
        responseRequested = false
        needsResponse = false
        speechActive = false
        turnVersion++
        // One that still runs shows as it ends.
        handledCalls.retainAll(calling.keys)
        lines.flush(all = true)
        level = 0f
        if (!started && retry >= 2) {
            end("Live couldn't connect. Try again.")
            return
        }
        if (!held) phase = if (started) Phase.Reconnecting else Phase.Connecting
        if (parkedInstead()) return
        reconnecting?.cancel()
        reconnecting = scope.launch {
            if (!scheduled) {
                delay(1_000L shl retry)
                retry = (retry + 1).coerceAtMost(5)
            }
            connect()
        }
    }

    private fun takeFocus(): Boolean {
        // As last seen (kept current off the main thread): asking Android now would block it.
        val unavailable = AudioContext.latest(context).voiceOff()
        if (unavailable != null) {
            end(unavailable)
            return false
        }
        if (askFocus()) return true
        end("Live couldn't take audio focus.")
        return false
    }

    // As a call in Telecom (LiveTelecom), the call's own focus replaces
    // Live's, and nothing else gets focus while it lasts.
    private fun askFocus(forGood: Boolean = false) =
        AssistFocus.take(context, forLiveCall = true, forGood = forGood, lend = if (idle) ::focusLent else null) {
            when {
                // Media the owner plays, most likely: Live makes way for that (LiveCall.heedOwner).
                idle -> {
                    log("another app took the audio focus while muted")
                    stopAnnouncement()
                }
                AudioContext.liveTelecomCall -> log("audio focus went to Live's call")
                else -> end("Live stopped when another app took audio focus.")
            }
        }

    /** While [idle]: another app borrows the audio focus ([out]), or gives it back. Prism says nothing meanwhile. */
    private fun focusLent(out: Boolean) {
        log("audio focus " + if (out) "lent while muted" else "back")
        if (out) {
            stopAnnouncement()
            // A session would say what a task comes to right into it.
            if (!parked && started && quiet() && allArrived()) park()
        } else {
            active()
            replies.resume()
        }
    }

    /**
     * The owner asked for a phone call or for media, or plays some: Live lets go of everything
     * it could hear or say over it, at once and without a sound, and closes its
     * session. The conversation, its chat and its notification stay.
     */
    fun makeWay(away: Away) {
        if (ended || this.away != null) return
        log("paused for $away muted=$muted parked=$parked")
        this.away = away
        idle = false
        ownersMedia = false
        // First: a send that fails below then can't open the microphone again (connectionLost).
        held = true
        stopAnnouncement()
        lastWords?.cancel()
        lastWords = null
        // The call asked for, if GPT-Live has yet to write it down: the chat has it, as after a lost session.
        unwritten?.let { liveTurn(user = true, it) }
        unwritten = null
        unheardVoice = false
        askingAgain?.cancel()
        // Muted, it would say in the call that a line stayed unanswered.
        parking?.cancel()
        unanswered = false
        sending?.cancel()
        stopHearing()
        speechActive = false
        needsResponse = false
        turnVersion++
        interrupt(cancel = true)
        responseRequested = false
        responseActive = false
        if (parked) backlog.clear() else park()
        spoken = false
        phase = Phase.OnHold
        releaseCommunicationAudio()
        AssistFocus.release()
    }

    /** The phone took the call Live is paused for, or the media plays; [byOwner]: media they started by hand. */
    fun awayBegan(byOwner: Boolean) {
        ownersMedia = byOwner
        if (byOwner) return
        lastAway = away ?: return
        phoneCalls++
        afterCall = true
        onKeep()
    }

    private fun whatWasMade(done: List<String>) =
        if (lastAway == Away.Media) LiveConversationProtocol.liveAfterMedia(done) else LiveConversationProtocol.liveAfterCall(done)

    /**
     * What Live made way for is over, or never was: the same Live goes on as the
     * owner left it, listening, or muted if they muted it before or meanwhile.
     * False, still paused, while Android keeps the audio focus from it.
     */
    fun comeBack(): Boolean {
        val from = away
        if (ended || from == null) return true
        idle = muted
        // The media it takes the focus from stays paused, also once Live is over.
        if (!askFocus(forGood = from == Away.Media)) {
            idle = false
            return false
        }
        log("back after $from muted=$muted")
        away = null
        held = false
        phase = Phase.Listening
        active()
        if (!muted) startCommunicationAudio(output = false)
        if (muted) {
            phase = resting()
            // What a task came to ("couldn't call") is said muted too.
            replies.resume()
            parkWhenQuiet()
        } else {
            // What was said before the call is no word under this sound.
            muteChimeOverWords = false
            earcons.liveUnmute()
            muteChimeAt = SystemClock.elapsedRealtime()
            hear()
            wake()
        }
        return true
    }

    fun hold() {
        if (!started || ended) return
        rtc?.let { session ->
            if (held) {
                if (!takeFocus()) return
                held = false
                startCommunicationAudio(output = false)
                if (!ready && !muted) hear()
                phase = Phase.Listening
            } else {
                stopAnnouncement()
                held = true
                stopHearing()
                finishLiveLine()
                if (videoOn) {
                    session.camera(false)
                    videoOn = false
                }
                phase = Phase.OnHold
                releaseCommunicationAudio()
                AssistFocus.release()
            }
            sendMicrophone()
            session.voiceEnabled(!held)
            return
        }
        if (held) {
            if (!takeFocus()) return
            held = false
            if (ready) listen() else phase = Phase.Reconnecting
            respondWhenReady()
            return
        }
        stopAnnouncement()
        held = true
        stopHearing()
        speechActive = false
        turnVersion++
        recording?.cancel()
        level = 0f
        if (ready) send(LiveConversationProtocol.event("input_audio_buffer.clear"))
        interrupt(cancel = true)
        phase = Phase.OnHold
        releaseCommunicationAudio()
        AssistFocus.release()
    }

    fun toggleMute() = mute(!muted)

    /** Mutes or unmutes, with Gemini's sound for it: from the overlay's button, the notification or the call (the buds' tap). */
    fun mute(on: Boolean) {
        if (ended || on == muted) return
        muteChimeOverWords = listens && (speechActive || backlog.speaking())
        midTurn = muteChimeOverWords || lines.ownerPending || backlog.owesWords()
        muted = on
        muteSetAt = SystemClock.elapsedRealtime()
        log("muted=$on parked=$parked")
        // For after the phone call or the media (comeBack): now nothing listens, and a sound would go into it.
        if (away != null) return
        if (!on && idle) {
            idle = false
            if (!takeFocus()) return
            startCommunicationAudio(output = false)
        }
        // Unmuted, the microphone is the owner's: Prism's own voice stops, and what
        // it had yet to say is the session's (an update of a watched thread stays unread).
        if (!on) stopAnnouncement()
        if (on) earcons.liveMute() else earcons.liveUnmute()
        muteChimeAt = SystemClock.elapsedRealtime()
        active()
        lastWords?.cancel()
        lastWords = null
        if (muted) {
            level = 0f
            if (phase != Phase.Speaking) audioLevel = 0f
            lastWords = scope.launch {
                delay(LAST_WORDS_MS + filterDelayMs)
                lastWords = null
                stopListening()
            }
        } else {
            parking?.cancel()
            parking = null
            // Before the session is up, only the backlog hears.
            if (ready) openMicrophone() else hear()
            wake()
        }
    }

    /** The set_microphone_mute of the task that runs ([byTask]: asked for when that was), or of gpt-realtime itself. */
    fun muteAsked(on: Boolean, byTask: Boolean): String = muteAsked(on, doing?.askedAt.takeIf { byTask } ?: spokeAt)

    /**
     * The owner asked for it in words (set_microphone_mute), at [askedAt]
     * (elapsed realtime, ms). Nothing changes when they muted or unmuted since:
     * a new session may hand on the chat's last task, which is then the "mute
     * the microphone" from before the unmute that opened it. Returns what to
     * tell the model.
     */
    fun muteAsked(on: Boolean, askedAt: Long): String {
        if (ended) return LiveMode.NOT_ON
        if (on == muted) {
            // An earlier "unmute" that still waits its turn is out of date.
            muteSetAt = maxOf(muteSetAt, askedAt)
            return LiveMode.muteAlready(on)
        }
        if (askedAt <= muteSetAt) return LiveMode.MUTE_OUTDATED
        mute(on)
        // What the owner asked for since then still counts ("unmute", then at once "mute again").
        muteSetAt = askedAt
        return if (away != null) LiveMode.muteAfterPause(on) else LiveMode.muteDone(on)
    }

    /**
     * Unmuted with the session still up. Muting turned its microphone off, and
     * that takes a moment to run again: the [backlog] hears the owner meanwhile,
     * as it does before a session is up.
     */
    private fun openMicrophone() {
        val session = rtc
        val socket = socket
        when {
            held -> {}
            // Over a reply, only the session's own microphone, which hears past it.
            phase == Phase.Speaking -> if (session == null && recording?.isActive != true) startRecording(phase) else sendMicrophone()
            session != null && !session.recording -> {
                hear()
                session.hear(backlog, open = true, filter = voiceFilter?.filter, onTakeOver = ::stopHearing)
            }
            session == null && socket != null && recording?.isActive != true -> {
                hear()
                startRecording(phase)
                if (sending == null) sendBacklog(socket)
            }
            else -> sendMicrophone()
        }
    }

    /**
     * Muted, and the [lastWords] are over: Live hears that the owner is done,
     * and the phone's microphone is free, on gpt-realtime at once, on GPT-Live
     * as soon as it has heard so (LiveRtc.record).
     */
    private fun stopListening() {
        // The last words before the mute may have come out of the filter only since.
        if (filterDelayMs > 0) midTurn = midTurn || backlog.owesWords()
        rtc?.mute(midTurn)
        recording?.cancel()
        stopHearing()
        // What was said counts, also when the session isn't up yet.
        if (!ready) {
            spoken = backlog.trim() || spoken
            if (!spoken) backlog.clear()
        } else if (rtc == null && sending == null) endSpeech()
        parkWhenQuiet()
    }

    /** Muted, gpt-realtime hears the pause that ends a turn: what was said until now counts. */
    private fun endSpeech() {
        for (frame in 1..TURN_END_FRAMES) {
            backlog.add(ShortArray(LiveBacklog.FRAME))
            backlog.skip(LiveBacklog.FRAME)
            if (!sendAudio(silenceFrame, LiveBacklog.FRAME)) return
        }
    }

    /** Records into [backlog] until the session's own microphone takes over ([stopHearing]). */
    @SuppressLint("MissingPermission") // The overlay checks RECORD_AUDIO before opening Live.
    private fun hear() {
        if (held) return
        hearing = true
        if (hearingJob?.isActive == true) return
        hearingJob = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    WakeWord.audio.hold().use {
                        val rate = LiveBacklog.RATE
                        val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                        val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, FRAME_BYTES * 25))
                        val session = mic.audioSessionId
                        try {
                            check(mic.state == AudioRecord.STATE_INITIALIZED)
                            AudioContext.liveRecording(context, session, active = true)
                            mic.startRecording()
                            val frame = ShortArray(LiveBacklog.FRAME)
                            while (isActive) {
                                val frameStartedAt = SystemClock.elapsedRealtime()
                                val count = mic.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
                                check(count > 0)
                                withContext(Dispatchers.Main) {
                                    // Prism's own announcement is not the owner, nor is the end of one the unmute cut off.
                                    if (!announcementGate.allowsInput(frameStartedAt, SystemClock.elapsedRealtime(), announcing != null)) frame.fill(0)
                                    // Prism's own sounds may be in it too: the models hear past them, but
                                    // gpt-realtime answers one alone ([sendBacklog]).
                                    val loud = pcmRms(frame, count)
                                    voiceFilter?.filter?.apply(frame, count)
                                    backlog.add(frame, count, chime = onlyChime(frameStartedAt))
                                    if ((!ready || rtc == null) && !muted) {
                                        audioLevel = loud
                                        level = (audioLevel / 32768f * 5f).coerceIn(0f, 1f)
                                    }
                                }
                            }
                        } finally {
                            runCatching { mic.stop() }
                            mic.release()
                            AudioContext.liveRecording(context, session, active = false)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The session's microphone still comes, and says so if it can't.
                log("couldn't hear before the session is up $e", warning = true)
                stopHearing()
            }
        }
    }

    /**
     * Whether the microphone may hear only Prism's own sound then (Live's
     * start, a mute or an unmute), with nothing the owner said waiting before it.
     */
    private fun onlyChime(frameStartedAt: Long): Boolean {
        val delay = filterDelayMs
        val at = frameStartedAt - delay
        // The filter still gives out what was said before the sound.
        if (delay > 0 && at < muteChimeAt) return false
        return earcons.mayBeLoud(at) && !muteChimeOverWords && backlog.wordless()
    }

    /** The session is lost: what it may not have heard waits for the next one. */
    private fun unheard() {
        backlog.rewind(newSession = true)
        // Muted, only words are worth it.
        if (!listens && !backlog.trim()) backlog.clear()
    }

    private fun stopHearing() {
        hearingJob?.cancel()
        hearingJob = null
        hearing = false
    }

    /** As the session comes up: whether it has something to hear before the microphone. */
    private fun backlogWaits(): Boolean {
        if (hearingJob == null && backlog.size == 0) return false
        backlog.trim()
        log("heard before ready ms=${backlog.size * 1000L / LiveBacklog.RATE} muted=$muted")
        spoken = false
        hearing = false
        // The wait for the session was no quiet: its answer comes before the next park.
        active()
        return true
    }

    /**
     * Sends gpt-realtime the [backlog], as fast as the socket takes it. It
     * hears past Prism's own sounds under words, but often takes one alone for
     * words and answers it (GPT-Live doesn't): with nothing said after the
     * sound, that part waits for more, then is dropped.
     */
    private fun sendBacklog(ws: WebSocket) {
        // Set before it runs: with little to send, it ends without ever suspending.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val frame = ShortArray(LiveBacklog.FRAME)
            var chimeAt = SystemClock.elapsedRealtime()
            var words = false
            try {
                while (socket === ws && ready) {
                    if (!words && !muteChimeOverWords && backlog.onlyChime()) {
                        val now = SystemClock.elapsedRealtime()
                        // The second begins once the session's own recorder hears the owner.
                        if (earcons.mayBeLoud(now) || hearingJob != null) chimeAt = now
                        if (now - chimeAt < CHIME_WAIT_MS) {
                            delay(20)
                            continue
                        }
                        log("heard only Prism's own sound")
                        backlog.dropChime()
                    }
                    val count = if (ws.queueSize() < MAX_SEND_QUEUE_BYTES / 2) backlog.take(frame) else 0
                    if (count > 0) {
                        words = true
                        if (!sendAudio(Base64.encodeToString(pcmBytes(frame, count), Base64.NO_WRAP), count)) break
                    } else if (backlog.size == 0 && hearingJob == null) break
                    else delay(20)
                }
            } finally {
                sending = null
            }
            if (!listens && socket === ws && ready) endSpeech()
        }
        sending = job
        job.start()
    }

    /** Sends gpt-realtime [count] samples. */
    private fun sendAudio(encoded: String, count: Int): Boolean {
        sent += count
        return send(LiveConversationProtocol.event("input_audio_buffer.append") { put("audio", encoded) })
    }

    /** gpt-realtime is done with what it got up to [end] (in [sent]). */
    private fun doneUntil(end: Long) = backlog.forget((sent - end).toInt())

    /** While muted: parks the conversation each time it has been quiet for [PARK_AFTER_MS] (after a typed turn, again). */
    private fun parkWhenQuiet() {
        parking?.cancel()
        parking = scope.launch {
            if (!idle) launch { idleWhenQuiet() }
            while (muted && !ended) {
                val quietFor = SystemClock.elapsedRealtime() - lastActivityMs
                if (quietFor >= BACKLOG_WAIT_MS && (backlog.size > 0 || unanswered)) {
                    backlog.clear()
                    spoken = false
                    unanswered = false
                    chat.noted("No connection for a minute: Live couldn't answer what you said before you muted it.")
                    earcons.liveError()
                }
                if (!parked && started && quietFor >= PARK_AFTER_MS && quiet() && allArrived()) park()
                delay(if (parked) PARK_AFTER_MS else (PARK_AFTER_MS - quietFor).coerceIn(250L, PARK_AFTER_MS))
            }
        }
    }

    /** Muted, and the microphone is off, and Live has said all it had to: [idle] from then on. */
    private suspend fun idleWhenQuiet() {
        while (rtc?.recording == true || recording?.isCompleted == false || hearingJob != null || !quiet()) delay(IDLE_CHECK_MS)
        if (held) return
        log("idle while muted parked=$parked")
        idle = true
        // Before the call lets go of it (LiveCall.settle): no player gets it in between.
        askFocus()
        if (parked) releaseCommunicationAudio()
    }

    /** Nothing under way that the session is needed for: no reply, no line still being written down. Tasks go on without it. */
    private fun quiet() = LiveParking.needs(
        LiveParking.State(
            ownerPending = speechActive || !lines.isEmpty || liveSpeaker != null,
            responding = needsResponse || responseRequested || responseActive,
            playing = playback != null || playing?.isActive == true || phase == Phase.Speaking,
            toolRunning = toolCall?.isActive == true,
            taskWaiting = tasks.any { !it.begun },
            unheard = backlog.size > 0,
            unanswered = unanswered,
            networkGone = rtc?.gone == true,
        ),
    ) == null

    /** The session is lost: muted, with nothing to hear or answer, no other one is opened. */
    private fun parkedInstead(): Boolean {
        if (!muted || lastWords != null || !started || held || !quiet()) return false
        park()
        return true
    }

    /**
     * Whether gpt-realtime has got everything, and Live everything from it: it
     * is asked for something of no effect, and its answer comes behind all
     * else. On a network that is gone, none comes, and the socket fails
     * instead ([connectionLost]): the next session hears what was said.
     * GPT-Live's network is watched all the time ([LiveRtc.gone]).
     */
    private fun allArrived(): Boolean {
        if (rtc != null || !ready) return true
        if (checkedAt > lastActivityMs) return inTouch
        checkedAt = SystemClock.elapsedRealtime()
        inTouch = false
        send(LiveConversationProtocol.CHECK)
        return false
    }

    /** Ends the session and every stream with it (microphone, camera, voice); the call stays. */
    private fun park() {
        log("parked: session closed while muted live=${rtc != null}")
        parked = true
        parkedOnLive = rtc != null || (socket == null && gptLiveBackAt <= System.currentTimeMillis())
        deadline?.cancel()
        renewal?.cancel()
        reconnecting?.cancel()
        recording?.cancel()
        liveLevels?.cancel()
        // A task whose turn GPT-Live has yet to write down.
        unwritten?.let { liveTurn(user = true, it) }
        unwritten = null
        finishLiveLine()
        rtc?.let { session ->
            rtc = null
            session.close()
        }
        videoOn = false
        val ws = socket
        socket = null
        ws?.close(1000, null)
        ready = false
        backlog.clear()
        // Prism's own voice needs no call's route.
        if (idle) releaseCommunicationAudio() else stopOutput()
        lines.flush(all = true)
        level = 0f
        audioLevel = 0f
        // The overlay can still be typed into; the notification says "Mic muted".
        phase = resting()
        startVoice()
        takeBack()
        replies.resume()
    }

    /** Unmuted: opens a new session for a parked conversation: GPT-Live if it ran on it (and may again), else gpt-realtime. */
    private fun wake() {
        if (!parked || ended) return
        parked = false
        val open = unansweredMuted
        unansweredMuted = null
        // Prism said something since (a result): then no session takes the question for the chat's last word.
        val passed = history().lastOrNull()?.first != "user"
        if (open != null && !passed) unanswered = true
        log("waking from park live=$parkedOnLive")
        if (parkedOnLive && gptLiveBackAt <= System.currentTimeMillis()) {
            liveRetry = 0
            connectLive()
        } else {
            retry = 0
            phase = Phase.Reconnecting
            connect()
        }
        if (open != null && passed) ask(open, LiveConversationProtocol.delegationTask(open, history()))
    }

    /**
     * Typed while parked: the assistant model answers, as it does GPT-Live's
     * tasks, and Prism says the answer itself. That takes no session, which
     * would open the microphone, muted or not.
     */
    private fun askPrism(text: String, files: List<AssistAttachment>): Boolean {
        // As over a reply of Live's: that one is over, the chat has it.
        replies.interrupt()
        stopAnnouncement()
        active()
        // The owner went on from it.
        unansweredMuted = null
        val before = history()
        val line = typedLine(text, files)
        lines.owner(line, typed = true)
        ask(line, LiveConversationProtocol.delegationTask("", before, typed = text), files)
        return true
    }

    /** Has the assistant model answer the owner's [line], which the chat has, as [prompt] puts it. */
    private fun ask(line: String, prompt: String, files: List<AssistAttachment> = emptyList()): Task {
        val asked = Task(line, words(line), session = null, item = null).also { it.line = ownerLines }
        tasks += asked
        begin(asked, { prompt }) { files }
        return asked
    }

    /**
     * What this chat waited for came ([Waiter], once the floor is free): the
     * assistant model does [task], as one of Live's, and Live says the answer.
     * The chat shows [line] for it. What became of it once it is over; null: Live can't now.
     */
    fun waitMet(line: String, task: String): Deferred<Met>? {
        if (ended || held || away != null || !(ready || parked)) return null
        active()
        lines.owner(line, typed = true)
        // As the chat gives it to the next session, which may hand it on again.
        val asked = ask(Waits.said(line), task)
        val met = CompletableDeferred<Met>()
        // Live's end cancels it, begun or not.
        delegation!!.invokeOnCompletion {
            met.complete(if (asked.done != null) Met.DONE else if (asked.begun) Met.CUT else Met.NOT_BEGUN)
        }
        return met
    }

    /** What became of a task for something a chat waited for: its answer is Live's to say (or in the chat), Live ended during it, or before it. */
    enum class Met { DONE, CUT, NOT_BEGUN }

    /** Says what chat [title] answered meanwhile to something it waited for, once the floor is free. False: Live can't now. */
    fun sayFrom(title: String, answer: String): Boolean {
        if (ended || held || away != null || !(ready || parked)) return false
        active()
        val done = LiveDelegate.Done(LiveConversationProtocol.fromChat(title, answer))
        val session = rtc
        if (session == null || !ready || !deliver(session, null, done)) {
            replies.add(done)
            tellRealtime()
        } else given.add(LiveReplies.Kept(done, next = 0, begun = false))
        onKeep()
        return true
    }

    /** What was typed, as the chat has it: [files] by name. */
    private fun typedLine(text: String, files: List<AssistAttachment>): String {
        val names = files.map { if (it.screenshot) "screenshot" else it.name.ifBlank { "attachment" } }
        return listOf(text.trim()).filter { it.isNotEmpty() }.plus(names.map { "[$it]" }).joinToString(" ")
    }

    /**
     * Sends what was typed, with [files] (the composer's attachments): images
     * go to the model as images, text files as their text, anything else by
     * name only (Live can't read it).
     */
    fun sendText(text: String, files: List<AssistAttachment> = emptyList()): Boolean {
        if (ended || held || (text.isBlank() && files.isEmpty())) return false
        spokeAt = SystemClock.elapsedRealtime()
        // Also parked: it counts at once, before an "unmute" that still waits its turn.
        if (files.isEmpty() && LiveMode.asksMute(text)) {
            lines.owner(text.trim(), typed = true)
            muteAsked(true, spokeAt)
            return true
        }
        if (parked) return askPrism(text, files)
        if (!ready) return false
        stopAnnouncement()
        active()
        turnVersion++
        if (rtc == null) interrupt(cancel = true)
        if (!ready) return false
        val parts = buildList {
            if (text.isNotBlank()) add(LiveConversationProtocol.Part.Text(text))
            files.forEach { file ->
                val name = file.name.ifBlank { "attachment" }
                when {
                    file.isImage -> add(LiveConversationProtocol.Part.Image(file.mimeType, file.bytes))
                    file.mimeType.startsWith("text/") || file.mimeType == "application/json" ->
                        add(LiveConversationProtocol.Part.Text("Attached file $name:\n" + file.bytes.decodeToString().take(MAX_FILE_CHARS)))
                    else -> add(LiveConversationProtocol.Part.Text("(Attached $name, ${file.mimeType}; it can't be read here.)"))
                }
            }
        }
        val message = if (rtc != null) LiveConversationProtocol.liveUserMessage(parts) else LiveConversationProtocol.userMessage(parts)
        if (!send(message)) return false
        // GPT-Live's reply goes on below what was typed.
        liveSpeaker = liveSpeaker.takeIf { it == false }
        val line = typedLine(text, files)
        liveHeard = line
        lines.owner(line, typed = true)
        // GPT-Live answers typed context by itself.
        if (rtc != null) {
            phase = Phase.Thinking
            return true
        }
        needsResponse = true
        phase = Phase.Thinking
        respondWhenReady()
        return true
    }

    /**
     * Gemini Live's waiting sounds while an answer takes long (a T3 thread's
     * tool call, say): one after another, [WAIT_PERIOD_MS] apart, until it is
     * cancelled (the phase moves on), which stops the one playing. Each plays
     * to its end first: headphones are up to 0.3 s behind.
     */
    private suspend fun waitSounds() {
        delay(WAIT_START_MS)
        var player: Earcons.Sound? = null
        var last = -1
        try {
            while (true) {
                val (i, sound) = earcons.liveWaiting(last)
                last = i
                player = sound
                delay(WAIT_PERIOD_MS)
                withTimeoutOrNull(WAIT_END_MS) { while (!sound.finished) delay(20) }
                earcons.stop(sound)
            }
        } finally {
            earcons.stop(player)
        }
    }

    private fun respondWhenReady() {
        if (ready && needsResponse && !held && !responseRequested && !responseActive &&
            playback == null && toolCall?.isActive != true
        ) {
            needsResponse = false
            requestedTurn = turnVersion
            askedEnd = turnEnd
            responseRequested = send(LiveConversationProtocol.event("response.create"))
        }
    }

    private fun receive(event: JsonObject) {
        val value = event.string("transcript").trim()
        val type = event.string("type")
        if (type.startsWith("input_audio_buffer.") || type.startsWith("response.")) active()
        when (type) {
            "input_audio_buffer.speech_started" -> if (!held) {
                stopAnnouncement()
                spokeAt = SystemClock.elapsedRealtime()
                speechActive = true
                // Nothing of a chime that waits was sent: these words began before it.
                muteChimeOverWords = true
                turnVersion++
                needsResponse = false
                interrupt(cancel = false)
                if (ready) phase = Phase.Listening
            }
            "input_audio_buffer.speech_stopped" -> {
                speechActive = false
                (event["audio_end_ms"] as? JsonPrimitive)?.intOrNull?.let {
                    turnEnd = it.toLong() * LiveBacklog.RATE / 1000
                    turnEnds[event.string("item_id")] = turnEnd
                }
                if (!held) phase = Phase.Thinking
            }
            "input_audio_buffer.committed" -> if (!held) {
                speechActive = false
                val line = lines.ownerSpoke(event.string("item_id"))
                // No transcript in time (the gateway may not transcribe):
                // the lines after it don't wait on it any longer.
                scope.launch {
                    delay(TRANSCRIPT_WAIT_MS)
                    if (!ended) lines.wroteDown(line, "")
                }
                needsResponse = true
                respondWhenReady()
            }
            "conversation.item.input_audio_transcription.completed",
            "conversation.item.input_audio_transcription.failed" -> {
                val item = event.string("item_id")
                lines.wroteDown(item, value)
                // In the chat, the next session knows it.
                val end = turnEnds.remove(item)
                if (end != null && value.isNotEmpty()) doneUntil(end)
            }
            "response.created" -> {
                responseRequested = false
                responseActive = true
                // Held, or a later turn (speech, a typed message) came while it was asked for: not this one.
                val stale = held || requestedTurn != turnVersion
                discardAudio = stale
                if (stale) send(LiveConversationProtocol.event("response.cancel"))
                else phase = Phase.Thinking
            }
            "response.output_audio.delta",
            "response.audio.delta" -> if (!discardAudio && !held) enqueueAudio(event)
            "response.output_audio_transcript.delta",
            "response.audio_transcript.delta" -> if (!discardAudio && !held) lines.words(event.string("delta"), null) {
                PlayedPace { playback?.progress() }.also { replyPace = it }
            }
            "response.output_audio_transcript.done",
            "response.audio_transcript.done" -> if (!discardAudio && !held) answer = value
            // A tool shows as the model calls it. It runs once the reply before it was heard (runTools).
            "response.output_item.added",
            "response.output_item.done" -> if (!discardAudio && !held) LiveConversationProtocol.toolCall(event)?.let { (id, name, args) -> calls(id, name, args) }
            "response.done" -> {
                responseActive = false
                // Answered: a lost session mustn't bring the question back.
                doneUntil(askedEnd)
                val response = event["response"] as? JsonObject
                playback?.finish()
                if (response?.string("status") == "completed" && !held && !discardAudio) {
                    // Chat completion follows the response, independently of when the speaker drains.
                    val spoken = LiveConversationProtocol.spokenTranscript(response).ifBlank { answer }
                    answer = ""
                    lines.whole(spoken)
                    if (playback == null) finishPlayback()
                    val started = runTools(response, hasSpokenPreamble = spoken.isNotEmpty() && playback != null)
                    stopCalls(except = started)
                } else {
                    // Broken off by the model: what it said until then plays, and stays.
                    if (!held && !discardAudio) lines.whole()
                    stopCalls()
                    if (!held && playing?.isActive != true) phase = Phase.Listening
                }
                tellRealtime()
                respondWhenReady()
            }
            "error" -> {
                val error = event["error"] as? JsonObject
                val code = error?.string("code")
                if (code == "session_expired" || code == "session_expired_error") {
                    connectionLost("session expired")
                    return
                }
                // Asked while one still ran: asked again once that one is done.
                if (code == "conversation_already_has_active_response" && responseRequested) {
                    responseRequested = false
                    needsResponse = true
                }
                if (code !in setOf("response_cancel_not_active", "conversation_already_has_active_response")) {
                    end(if (ready) "Live hit an audio session error." else "The gateway couldn't start Live audio.")
                }
            }
        }
    }

    /** gpt-realtime calls tool [name]: the chat shows it at work, better labelled once its [args] are there. */
    private fun calls(id: String, name: String, args: JsonObject) {
        if (id in handledCalls) return
        calling[id] = name
        lines.called(id)
        chat.toolStarted(id, name, Tools.label(name, args))
    }

    /** Tool call [id] ended with [result]. */
    private fun called(id: String, result: String, stopped: Boolean = false) {
        val name = calling.remove(id) ?: return
        chat.toolFinished(id, name, result, stopped)
    }

    /** The calls the chat shows at work that never run (but [except]) show as stopped. */
    private fun stopCalls(except: Set<String> = emptySet()) {
        for (id in calling.keys.toList()) if (id !in except && id !in handledCalls) called(id, "Stopped", stopped = true)
    }

    /** Runs the tools [response] calls, once what it said was heard. Their call IDs. */
    private fun runTools(response: JsonObject, hasSpokenPreamble: Boolean): Set<String> {
        val calls = tools.completedCalls(response).filter { it.id !in handledCalls }
        if (calls.isEmpty()) return emptySet()
        for (call in calls) calls(call.id, call.name, call.args ?: JsonObject(emptyMap()))
        handledCalls += calls.map { it.id }
        val version = turnVersion
        toolTurn = version
        toolAsked = history().lastOrNull { it.first == "user" }?.second
        // (It may not be written down yet: then [lines] tells.)
        toolLine = ownerLines + lines.owners
        onKeep()
        val ws = socket
        val replyPlayback = playing
        fun current() = socket === ws && version == turnVersion && !held && !ended
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // A response can contain both audio and a function call. Wait
                // until the notice is heard before dispatching the tool.
                replyPlayback?.join()
                if (current() && announcedToolTurn != version) {
                    val notice = calls.firstNotNullOfOrNull(tools::progressNotice)
                    if (notice != null) {
                        announcedToolTurn = version
                        if (!hasSpokenPreamble) {
                            val finished = CompletableDeferred<Boolean>()
                            speakLocally(notice, chime = false) { finished.complete(it) }
                            // Muted, its voice is made first.
                            if (withTimeoutOrNull(if (muted) 10_000 else 5_000) { finished.await() } == null) stopAnnouncement()
                        }
                    }
                }
                if (current()) phase = Phase.Thinking
                for (call in calls) {
                    if (socket !== ws) return@launch
                    val runs = current()
                    val result = if (runs) tools.run(call, ::current)
                    else "The owner interrupted this request."
                    called(call.id, if (runs) result else "Stopped", stopped = !runs)
                    if (socket !== ws || !send(LiveConversationProtocol.toolOutput(call.id, result))) return@launch
                    // What check_inbox handed the model now reached it: read.
                    tools.delivered(call.id)?.let { inbox.delivered(it) }
                    active()
                }
                if (version == turnVersion) needsResponse = true
            } finally {
                toolCall = null
                for (call in calls) called(call.id, "Stopped", stopped = true)
                if (!ended) {
                    respondWhenReady()
                    if (socket !== ws && ready && playback == null && !responseRequested && !responseActive) {
                        finishPlayback()
                    }
                }
            }
        }
        toolCall = job
        works(job)
        job.start()
        return calls.mapTo(HashSet()) { it.id }
    }

    /** The call's audio mode and route; with [output], this app's own speaker too (WebRTC plays GPT-Live itself). */
    private fun startCommunicationAudio(output: Boolean = true) {
        if (communicationMode) {
            if (output) startOutput()
            return
        }
        communicationMode = true
        AudioContext.liveCommunication = true
        routing.post {
            if (!communicationMode) return@post
            // Again, in order: the last call's release may have run since (it is one flag for every call).
            AudioContext.liveCommunication = true
            runCatching { audioManager.mode = AudioManager.MODE_IN_COMMUNICATION }
            if (!routeFollowed) {
                routeFollowed = true
                audioManager.addOnCommunicationDeviceChangedListener(onRouting, communicationRouteChanged)
                audioManager.registerAudioDeviceCallback(routeChanges, routing)
            }
            updateCommunicationRoute()
        }
        if (output) startOutput()
    }

    /** Starts the call's speaker; it plays silence until a reply comes. */
    private fun startOutput() {
        if (outputJob?.isActive == true) return
        val speaker = LiveOutput(communicationDevice) { pcm, from, count ->
            tape?.prism(pcmShorts(pcm.copyOfRange(from, from + count), count), LiveConversationProtocol.SAMPLE_RATE)
        }
        output = speaker
        renderReference = speaker.reference
        outputJob = scope.launch {
            try {
                speaker.run { reason ->
                    val stats = speaker.diagnostics()
                    scope.launch { log("output track stopped reason=$reason $stats", warning = true) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (output === speaker) {
                    output = null
                    renderReference = null
                    if (playback != null) playbackFailed("audio output failed (" + e.javaClass.simpleName + ")")
                }
            }
        }
    }

    private fun stopOutput() {
        outputJob?.cancel()
        outputJob = null
        output = null
        renderReference = null
    }

    /** [routing] only. */
    private fun updateCommunicationRoute() {
        if (!communicationMode) return
        val devices = audioManager.availableCommunicationDevices
        val headsets = devices.filter {
            when (it.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET -> true
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET ->
                    !AudioContext.isBluetoothCarKit(context, it)
                else -> false
            }
        }
        val current = audioManager.communicationDevice
        // A communication headset selection routes both the reply and the matching microphone.
        val headset = headsets.firstOrNull { it.id == current?.id } ?: headsets.firstOrNull()
        headsetRoute = headset?.id
        val handsetOnly = AudioContext.handsetOnly(devices)
        val route = headset ?: devices.firstOrNull { handsetOnly && it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        if (route?.id != requestedRoute) {
            if (route != null && runCatching { audioManager.setCommunicationDevice(route) }.getOrDefault(false)) {
                requestedRoute = route.id
            } else if (requestedRoute != null) {
                audioManager.clearCommunicationDevice()
                requestedRoute = null
            }
        }
        val now = audioManager.communicationDevice
        communicationDevice = now
        output?.route = now
    }

    private fun releaseCommunicationAudio() {
        stopOutput()
        if (!communicationMode) return
        communicationMode = false
        headsetRoute = null
        communicationDevice = null
        routing.post {
            // Started again meanwhile (a hold let go, a new session): it stays.
            if (communicationMode) return@post
            if (routeFollowed) {
                routeFollowed = false
                audioManager.removeOnCommunicationDeviceChangedListener(communicationRouteChanged)
                audioManager.unregisterAudioDeviceCallback(routeChanges)
            }
            if (requestedRoute != null) {
                runCatching { audioManager.clearCommunicationDevice() }
                requestedRoute = null
            }
            runCatching { audioManager.mode = AudioManager.MODE_NORMAL }
            AudioContext.liveCommunication = false
        }
    }

    private fun listen() = startRecording(Phase.Listening)

    private fun startRecording(now: Phase) {
        phase = now
        recording = scope.launch {
            recordingLock.withLock {
                record()
            }
        }
    }

    @SuppressLint("MissingPermission") // The overlay checks RECORD_AUDIO before opening Live.
    private suspend fun record() {
        try {
            startCommunicationAudio()
            // Below, the microphone is off while a chime plays; the backlog's isn't,
            // so that goes on until Live's start sound has ended.
            while (hearingJob?.isActive == true && earcons.mayBeAudible(SystemClock.elapsedRealtime(), LiveMicGate.TAIL_MS)) delay(20)
            withContext(Dispatchers.IO) {
                WakeWord.audio.hold().use {
                    val rate = LiveConversationProtocol.SAMPLE_RATE
                    val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                    check(minimum > 0)
                    // Room for the main thread's stalls: a dropped mic frame would put the
                    // microphone out of step with the playback reference.
                    val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, FRAME_BYTES * 25))
                    val session = mic.audioSessionId
                    val micRoute = AudioRouting.OnRoutingChangedListener {
                        Log.d("PrismLive", "Microphone audio device type: ${it.routedDevice?.type}")
                    }
                    var echo: AcousticEchoCanceler? = null
                    val softwareEcho = LiveEcho()
                    try {
                        check(mic.state == AudioRecord.STATE_INITIALIZED)
                        if (!softwareEcho.available && AcousticEchoCanceler.isAvailable()) {
                            echo = runCatching { AcousticEchoCanceler.create(session) }.getOrNull()
                            runCatching { echo?.setEnabled(true) }
                        }
                        if (!softwareEcho.available) log("software echo cancellation unavailable", warning = true)
                        AudioContext.liveRecording(context, session, active = true)
                        mic.addOnRoutingChangedListener(micRoute, Handler(Looper.getMainLooper()))
                        mic.startRecording()
                        val bytes = ByteArray(FRAME_BYTES)
                        val reference = ByteArray(FRAME_BYTES)
                        val interruption = LiveInterruption()
                        var previousSource: LiveRenderReference? = null
                        var previousTrack = 0
                        var settled = 0
                        var replyFrames = 0
                        var replyPeak = 0f
                        // Leave two frames of headroom for capture and scheduling jitter.
                        val overrunMs = mic.bufferSizeInFrames * 1_000L / rate - 40L
                        var lastReadAt = SystemClock.elapsedRealtime()
                        while (isActive) {
                            // A long main-thread stall can overflow AudioRecord. Discard its stale
                            // backlog and align the next fresh frame with the current speaker head.
                            if (SystemClock.elapsedRealtime() - lastReadAt >= overrunMs) {
                                var remaining = mic.bufferSizeInFrames * 2
                                while (remaining > 0 && isActive) {
                                    val drained = mic.read(bytes, 0, minOf(bytes.size, remaining), AudioRecord.READ_NON_BLOCKING)
                                    check(drained >= 0)
                                    if (drained == 0) break
                                    remaining -= drained
                                }
                                renderReference?.resync()
                                softwareEcho.reset()
                                settled = 0
                                interruption.reset()
                                log("realigned echo reference after microphone stall")
                            }
                            val frameStartedAt = SystemClock.elapsedRealtime()
                            lastReadAt = frameStartedAt
                            val count = mic.read(bytes, 0, bytes.size, AudioRecord.READ_BLOCKING)
                            check(count >= 0)
                            if (count > 0) {
                                val source = renderReference
                                if (source != null && (source !== previousSource || source.track != previousTrack)) {
                                    // A new speaker track plays with a new output delay.
                                    softwareEcho.reset()
                                    settled = 0
                                    interruption.reset()
                                    previousSource = source
                                    previousTrack = source.track
                                }
                                val fullFrame = count == FRAME_BYTES
                                if (fullFrame && softwareEcho.available) {
                                    if (source == null) reference.fill(0) else source.read(reference)
                                    softwareEcho.process(reference, bytes)
                                }
                                val clean = fullFrame && softwareEcho.available
                                val pcm = if (clean) softwareEcho.clean else bytes
                                val rms = pcmRms(pcm, 0, count)
                                val rawRms = if (clean) pcmRms(bytes, 0, count) else rms
                                val replying = withContext(Dispatchers.Main) {
                                    var audible = false
                                    // The echo canceller's noise suppression starts loud: until it has settled, the room
                                    // would count as words after Live's start sound. The backlog's recorder goes on meanwhile.
                                    val settling = hearingJob != null && settled++ < SETTLE_FRAMES && backlog.onlyChime()
                                    if (settling) interruption.reset()
                                    // Without a session, it is only kept for the next one.
                                    else if ((ready || hearingJob == null) && !held && listens) {
                                        if (hearingJob != null) backlog.takenOver()
                                        if (ready) stopHearing()
                                        val now = SystemClock.elapsedRealtime()
                                        // The owner speaks over the mute's and the unmute's chime, and the model hears past it.
                                        val muteChime = phase == Phase.Listening && now - muteChimeAt < MUTE_CHIME_MS
                                        val localAudio = !announcementGate.allowsInput(frameStartedAt, now, announcing != null) ||
                                            (!muteChime && earcons.mayBeAudible(frameStartedAt, LiveMicGate.TAIL_MS))
                                        val player = playback
                                        // A possible interruption paused the reply: the speaker is quiet.
                                        val paused = player?.paused == true
                                        val speakerAudible = !allowsMicrophone(mic, frameStartedAt)
                                        audible = speakerAudible && !paused
                                        val frames = when {
                                            localAudio -> emptyList()
                                            paused -> {
                                                if (clean) interruption.accept(pcm, softwareEcho.speechScore, rms, rawRms)
                                                if (interruption.voiced) heardSpeechAt = now
                                                listOf(pcm)
                                            }
                                            !speakerAudible -> listOf(pcm)
                                            // Speech over the speaker must stand out from what the
                                            // echo canceller leaves of the reply.
                                            clean -> interruption.accept(pcm, softwareEcho.speechScore, rms, rawRms)
                                            else -> emptyList()
                                        }
                                        if (localAudio || (!speakerAudible && !paused)) interruption.reset()
                                        if (speakerAudible && !paused && frames.isNotEmpty() && player != null && player in liveReplies) {
                                            pauseForSpeech(player)
                                        }
                                        val micLevel = if (frames.isEmpty() || muted) 0f else rms
                                        level = (micLevel / 32768f * 5f).coerceIn(0f, 1f)
                                        if (phase != Phase.Speaking) audioLevel = micLevel
                                        val chime = frames.isNotEmpty() && onlyChime(frameStartedAt)
                                        val filter = voiceFilter?.filter?.takeIf { it.works }
                                        for (heard in frames.ifEmpty { listOf(silence) }) {
                                            val samples = pcmShorts(heard, count)
                                            filter?.apply(samples)
                                            val frame = if (filter == null) heard else pcmBytes(samples, samples.size)
                                            backlog.add(samples, chime = chime)
                                            // It waits for words.
                                            if (chime && sending == null) socket?.takeIf { ready }?.let(::sendBacklog)
                                            // Behind what still waits, or right away.
                                            if (!ready || sending != null) continue
                                            backlog.skip(count / 2)
                                            sendAudio(if (frame === silence && fullFrame) silenceFrame else Base64.encodeToString(frame, 0, count, Base64.NO_WRAP), count / 2)
                                        }
                                    } else interruption.reset()
                                    audible
                                }
                                if (replying) {
                                    replyFrames++
                                    replyPeak = maxOf(replyPeak, rms)
                                } else if (replyFrames > 0) {
                                    logEcho(softwareEcho, replyFrames, replyPeak)
                                    replyFrames = 0
                                    replyPeak = 0f
                                }
                            }
                            if (count == 0) delay(20)
                        }
                    } finally {
                        mic.removeOnRoutingChangedListener(micRoute)
                        runCatching { mic.stop() }
                        echo?.release()
                        softwareEcho.close()
                        mic.release()
                        AudioContext.liveRecording(context, session, active = false)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            end("Live couldn't open the microphone.")
        }
    }

    /** What the echo canceller left of the last speaker reply (speech over it included), for the call log. Recorder thread. */
    private fun logEcho(echo: LiveEcho, frames: Int, peak: Float) {
        val (erl, erle, delayMs) = echo.stats()
        log("reply echo frames=$frames peakCleanRms=${peak.toInt()} erlDb=$erl erleDb=$erle delayMs=$delayMs")
    }

    /**
     * Whether the microphone can go straight to the gateway: no reply audible
     * on the speaker, and none in the last [LiveMicGate.TAIL_MS]. A reply on a
     * headset, or one paused for a possible interruption, leaves it open.
     */
    private fun allowsMicrophone(mic: AudioRecord, frameStartedAt: Long): Boolean {
        val audible = liveReplies.filter { !it.paused }
        val speakerReply = audible.isNotEmpty() && run {
            val output = headsetRoute?.let { id -> communicationDevice?.takeIf { it.id == id } }
            // A preferred device can fall back to the speaker. Require both actual routes.
            output == null || mic.routedDevice?.type != output.type || this.output?.routedDeviceId != output.id
        }
        return micGate.allowsInput(frameStartedAt, SystemClock.elapsedRealtime(), speakerReply)
    }

    /**
     * Speech over a speaker reply, like Gemini's possible interruption: the
     * reply pauses at once and the speech goes to the gateway. The gateway
     * hearing speech too stops the reply (speech_started). Otherwise it
     * resumes once the speech has been quiet for [CONFIRM_MS].
     */
    private fun pauseForSpeech(player: LivePlayback) {
        player.pause()
        heardSpeechAt = SystemClock.elapsedRealtime()
        if (!held) phase = Phase.Listening
        log("possible interruption, reply paused " + player.diagnostics())
        interruptionCheck?.cancel()
        interruptionCheck = scope.launch {
            do {
                delay(CONFIRM_MS - (SystemClock.elapsedRealtime() - heardSpeechAt))
            } while (playback === player && player.paused && SystemClock.elapsedRealtime() - heardSpeechAt < CONFIRM_MS)
            if (playback === player && player.paused) {
                log("interruption not confirmed, reply resumed")
                player.resume()
                if (!held) phase = Phase.Speaking
            }
        }
    }

    private fun enqueueAudio(event: JsonObject) {
        val id = event.string("item_id")
        if (id.isEmpty()) return
        val bytes = runCatching { Base64.decode(event.string("delta"), Base64.DEFAULT) }.getOrNull() ?: return
        if (bytes.isEmpty() || bytes.size % 2 != 0) return
        val index = (event["content_index"] as? JsonPrimitive)?.intOrNull ?: 0
        if (id != audioItem || index != contentIndex) {
            // Another piece of the same reply: its words go on.
            if (audioItem.isNotEmpty()) interrupt(cancel = false) {}
            if (!ready) return
            discardAudio = false
            audioItem = id
            contentIndex = index
        }
        val current = playback
        if (current != null) {
            if (!current.append(bytes)) playbackFailed("reply audio exceeded the playback buffer")
            return
        }
        startOutput()
        val speaker = output ?: return playbackFailed("audio output unavailable")
        val player = LivePlayback()
        playback = player
        playbackSocket = socket
        if (!player.append(bytes)) {
            playbackFailed("reply audio exceeded the playback buffer")
            return
        }
        phase = Phase.Speaking
        playing = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            liveReplies.add(player)
            try {
                speaker.play(player, ::pcmRms) { rms ->
                    scope.launch {
                        if (playback === player) audioLevel = rms
                    }
                }
                if (playback === player) {
                    log("reply played " + player.diagnostics() + " " + speaker.diagnostics())
                    clearPlayback()
                    if (!responseActive) finishPlayback()
                    respondWhenReady()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (playback === player) playbackFailed("audio output failed (" + e.javaClass.simpleName + ")")
            } finally {
                // What the track had queued still plays. A reply paused for speech
                // has been quiet since the pause.
                if (!player.paused) micGate.outputEnded(SystemClock.elapsedRealtime())
                liveReplies.remove(player)
            }
        }
    }

    private fun playbackFailed(reason: String) {
        log("reply playback failed reason=$reason reply=" + playback?.diagnostics() + " output=" + output?.diagnostics(), warning = true)
        earcons.liveError()
        // Not heard to its end, it can still be read.
        interrupt(cancel = true) { lines.whole() }
        finishPlayback()
    }

    private fun finishPlayback() {
        active()
        if (!held) phase = when {
            !ready -> Phase.Reconnecting
            toolCall?.isActive == true || delegating -> Phase.Thinking
            else -> Phase.Listening
        }
    }

    /** Stops the reply's voice; [text] says what becomes of its words (spoken over: what was heard stays). */
    private fun interrupt(cancel: Boolean, text: () -> Unit = lines::interrupted) {
        val ws = socket
        val owner = playbackSocket
        val item = audioItem
        val index = contentIndex
        val played = playback?.playedBytes ?: 0
        interruptionCheck?.cancel()
        playing?.cancel()
        // While it is known what was heard of it.
        text()
        clearPlayback()
        answer = ""
        discardAudio = true
        stopCalls()
        if (cancel && responseActive && !send(LiveConversationProtocol.event("response.cancel"))) return
        if (ws != null && socket === ws && ws === owner && item.isNotEmpty()) {
            val playedMs = (played * 500L / LiveConversationProtocol.SAMPLE_RATE).toInt()
            send(LiveConversationProtocol.truncate(item, index, playedMs))
        }
    }

    private fun clearPlayback() {
        playback = null
        playbackSocket = null
        playing = null
        audioLevel = 0f
        audioItem = ""
        replyPace?.finish()
        replyPace = null
    }

    private fun send(message: String): Boolean {
        rtc?.let { return it.send(message) }
        val ws = socket ?: return false
        val queued = ws.queueSize()
        if (queued < MAX_SEND_QUEUE_BYTES && ws.send(message)) return true
        connectionLost("socket send failed outboundBytes=$queued")
        return false
    }

    private fun log(event: String, warning: Boolean = false, about: Map<String, Any> = emptyMap()) {
        val elapsed = SystemClock.elapsedRealtime() - callStartedAt
        val line = "call=$startedAt elapsedMs=$elapsed connection=$connectionAttempt $event"
        val all = about + mapOf(Log.CHAT to chatId, "live.call" to startedAt)
        if (warning) Log.w("PrismLive", line, about = all) else Log.i("PrismLive", line, all)
    }

    /**
     * The owner asked Live itself to end (live_mode): it does once what it
     * says now is out. False, and it stays on, when they said nothing in this
     * call yet: a new session may hand on the chat's last task, which is then
     * the "Stop Live" that ended the call before.
     */
    fun endAsked(): Boolean {
        if (ended || spokeAt == 0L) return false
        scope.launch {
            // The tool's result reaches the chat first.
            delay(END_PAUSE_MS)
            withTimeoutOrNull(END_WAIT_MS) { snapshotFlow { phase }.first { it != Phase.Speaking } }
            if (ended) return@launch
            // Answered in the chat too, so the next session doesn't take it up.
            lines.prism(LiveMode.OFF)
            end()
        }
        return true
    }

    /** The Phone switch closes this call's recording immediately. */
    fun stopRecording() {
        backlog.onAdd = null
        tape?.close()
    }

    fun end(message: String? = null) {
        if (ended) return
        ended = true
        // First: the rest of the end takes a while.
        tapeMic()
        log("call ended phase=$phase" + (message?.let { " error=$it" } ?: ""))
        waiting?.cancel()
        lastWords?.cancel()
        parking?.cancel()
        stopHearing()
        sending?.cancel()
        backlog.clear()
        // Its start played with the tap (start()): the end plays as the field turns back.
        // In a phone call or over media, neither: it would sound into that.
        if (away == null) if (message == null) earcons.liveEnd() else earcons.liveError()
        deadline?.cancel()
        renewal?.cancel()
        reconnecting?.cancel()
        recording?.cancel()
        interruptionCheck?.cancel()
        playing?.cancel()
        toolCall?.cancel()
        delegations.cancel()
        liveLevels?.cancel()
        stopCalls()
        liveSpeaker = null
        rtc?.close()
        rtc = null
        videoOn = false
        inbox.stop()
        finishAnnouncement(false)
        voice.stop()
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        clearPlayback()
        releaseCommunicationAudio()
        socket?.cancel()
        socket = null
        voiceFilter?.close()
        AssistFocus.release()
        // What a task came to, and nobody said yet, is at least in the chat.
        for (reply in replies.unwritten()) lines.prism(reply.text)
        lines.flush(all = true)
        // (A reply that ends here starts it.)
        settling?.cancel()
        stopRecording()
        onEnd(message)
    }

    companion object {
        private val recordingLock = Mutex()
        /** Where every call's audio mode and route change, in order, off the main thread. */
        private val routing: Handler by lazy { Handler(android.os.HandlerThread("live-audio-route").apply { start() }.looper) }
        private val onRouting = java.util.concurrent.Executor { routing.post(it) }
        // A new call can start while a previous call's playback worker is releasing its track.
        private val liveReplies = mutableSetOf<LivePlayback>()
        private val micGate = LiveMicGate()
        private val announcementGate = LiveMicGate()
        private const val NO_GATEWAY = "Set up an HTTPS assistant gateway to go Live."
        /** Whether the next call has the camera, as far as is known before it starts (the composer keeps its place). */
        val mayHaveVideo: Boolean get() = gptLiveBackAt <= System.currentTimeMillis() && LiveRtc.mayHaveVideo
        /** Until when ChatGPT's voice limit keeps GPT-Live away (ms since the epoch): gpt-realtime till then. */
        @Volatile private var gptLiveBackAt = 0L
        /** A GPT-Live session up this long dropped by chance: its drop doesn't count toward gpt-realtime. */
        private const val STABLE_SESSION_MS = 5 * 60_000L
        /** What GPT-Live is told: talk, and hand everything else to Prism (runDelegation). */
        const val LIVE_INSTRUCTIONS =
            "You are Prism, the owner's voice assistant on their Android phone. Keep spoken replies brief. " +
                "Always speak in English, even when the owner speaks another language; messages the owner asks you to send keep their language. " +
                "Talk and answer what you know yourself. Hand everything else to Prism by delegating: the phone, calls and messages, " +
                "the owner's mail, calendar and other accounts, the smart home, the web and anything current, " +
                "T3 Code threads (finding, reading, sending to, watching), updates from watched threads, muting or unmuting your microphone, ending Live itself when the owner asks to stop it or hang up, and anything about what the owner's camera shows: you can't see it, Prism sees the current view. " +
                "Put everything Prism needs into the task, in the owner's words. While Prism works, say at most one short sentence. " +
                "Then tell the owner what Prism found, confirmed or couldn't do, in your own words; never claim more than it said. " +
                "What a chat waited for (a thread's end, a message) may come at any time: Prism gives it to you to say, once nobody speaks. For other updates from watched threads the owner asks; then delegate."
        /** Asked to end, Live waits for the tool's result, then for its own words, but no longer than this. */
        private const val END_PAUSE_MS = 500L
        private const val END_WAIT_MS = 4_000L
        /** 2 s: Live says only after a while that it hears the owner speak. */
        private const val UNSURE = 2 * LiveBacklog.RATE
        /** 1 s: GPT-Live says that the owner's turn is done 1.4 s after its last word at the earliest. */
        private const val TURN_DONE = LiveBacklog.RATE
        /** What a gap held back comes within this time once the first of it is there. */
        private const val SAY_AGAIN_MS = 500L
        private const val SAY_AGAIN = "(The connection was gone while you answered: the owner didn't hear it. Say that answer again now, without mentioning this.)"
        /** A new GPT-Live session hands a task from the chat on within about 2 s. */
        private const val ASKS_AGAIN_MS = 3_000L
        /** Silent for this long after a reply, Live has said all it had to. */
        private const val GOES_ON_MS = 5_000L
        /** GPT-Live's voice above this (16-bit RMS) counts as speaking. */
        private const val VOICE_FLOOR = 300f
        /** How long Live still listens after a mute. */
        private const val LAST_WORDS_MS = 1_000L
        /** Longer than the mute's and the unmute's chime (0.8 s) and its echo. */
        private const val MUTE_CHIME_MS = 1_500L
        /** How long a muted conversation stays connected with nothing going on before it parks (closes its session). */
        const val PARK_AFTER_MS = 10_000L
        private const val IDLE_CHECK_MS = 100L
        /** How long what was said before muting again waits for a session. */
        private const val BACKLOG_WAIT_MS = 60_000L
        /** 0.5 s. */
        private const val SETTLE_FRAMES = 25
        /** How long gpt-realtime's first words may take, once it is ready and Prism's own sound is over. */
        private const val CHIME_WAIT_MS = 1_000L
        /** 5 s of silence, sent at once: gpt-realtime waits up to 4 s for more of a sentence that seems unfinished. */
        private const val TURN_END_FRAMES = 250
        /** How long GPT-Live's voice is quiet before it counts as done. */
        private const val SPEAKING_TAIL_MS = 1_200L

        /** The gateway Live's sessions go to, if one is set up. */
        fun gateway(context: Context): okhttp3.HttpUrl? =
            Settings.assistantUrl(context).trimEnd('/').removeSuffix("/v1").toHttpUrlOrNull()?.takeIf { it.isHttps }

        /** Why Live can't start with these settings, or null. */
        fun setupProblem(context: Context): String? {
            val url = Settings.assistantUrl(context).trimEnd('/').removeSuffix("/v1").toHttpUrlOrNull()
            return if (url == null || !url.isHttps || Settings.assistantApiKey(context).isBlank()) NO_GATEWAY else null
        }

        /** How long the chat waits for what the owner said to be written down. */
        private const val TRANSCRIPT_WAIT_MS = 15_000L

        private const val FRAME_BYTES = LiveEcho.FRAME_BYTES
        private val silence = ByteArray(FRAME_BYTES)
        private val silenceFrame = Base64.encodeToString(silence, Base64.NO_WRAP)
        private const val MAX_SEND_QUEUE_BYTES = 1_000_000L
        /** How long a reply paused for speech waits for the gateway to confirm it, after the speech. */
        private const val CONFIRM_MS = 1_500L
        /**
         * Waiting this long for an answer brings Gemini's waiting sounds; one
         * every [WAIT_PERIOD_MS]. (Gemini's own period is a server flag, its
         * value not in the app; these sounds are 4.6 to 4.9 s long.)
         */
        private const val WAIT_START_MS = 3_000L
        private const val WAIT_PERIOD_MS = 5_000L
        /** A waiting sound still going after this much longer is stopped. */
        private const val WAIT_END_MS = 1_000L
        /** A dead network is noticed after two of these at the latest. */
        private val client = OkHttpClient.Builder().pingInterval(10, TimeUnit.SECONDS).build()

        /** How much of an attached text file goes to the model. */
        private const val MAX_FILE_CHARS = 20_000

        private fun pcmBytes(samples: ShortArray, count: Int) = ByteArray(count * 2) { i ->
            (samples[i / 2].toInt() shr (i % 2 * 8)).toByte()
        }

        private fun pcmShorts(bytes: ByteArray, count: Int) = ShortArray(count / 2) { i ->
            ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()
        }

        private fun pcmRms(samples: ShortArray, count: Int): Float = pcmRms(pcmBytes(samples, count), 0, count * 2)

        /** The RMS of [count] bytes of 16-bit little-endian PCM from [from], in sample units (0..32768). */
        private fun pcmRms(bytes: ByteArray, from: Int, count: Int): Float {
            var energy = 0.0
            var i = from
            val end = from + count - 1
            while (i < end) {
                val sample = ((bytes[i].toInt() and 255) or (bytes[i + 1].toInt() shl 8)).toDouble()
                energy += sample * sample
                i += 2
            }
            return kotlin.math.sqrt(energy / maxOf(1, count / 2)).toFloat()
        }
    }
}
