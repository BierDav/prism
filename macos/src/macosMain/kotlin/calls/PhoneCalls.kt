// The phone's calls on this Mac (docs/calls.md, "The connection (v2)"). The
// phone's call bridge (shell/CallBridge.kt of the Android app) links to Prism
// while a call rings or goes on, over Bluetooth LE when it can and TCP
// otherwise. Prism follows the call and sends what the owner decides. The
// newest link that proved itself wins, and the audio moves with it.

package at.quickme.prism.mac.calls

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.prism.mac.Files
import at.quickme.prism.mac.Problem
import at.quickme.prism.mac.SerialQueue
import at.quickme.prism.mac.hexBytes
import at.quickme.prism.mac.log
import at.quickme.prism.mac.mainScope
import at.quickme.prism.mac.onMain
import at.quickme.prism.mac.text
import at.quickme.prism.mac.uptimeMillis
import at.quickme.prism.mac.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import platform.AppKit.NSSound
import platform.Foundation.NSLock
import kotlin.math.log10
import kotlin.math.roundToInt

/** @property since when it began, in seconds since 1970 */
data class Call(
    val state: State,
    val number: String? = null,
    val name: String? = null,
    val isAudioOnMac: Boolean = false,
    val since: Long? = null,
    val error: String? = null,
) {
    enum class State { RINGING, ACTIVE, ENDED }

    val title: String get() = name ?: number ?: if (state == State.RINGING) "Unknown caller" else "Phone call"
}

/** @param hotspotAdvertises the call's Bluetooth advertisement steps aside for the hotspot's */
@Stable
class PhoneCalls(private val keyFile: String?, private val hotspotAdvertises: () -> Boolean) {
    /** The phone's call, and for a moment the one that ended. */
    var call by mutableStateOf<Call?>(null)
        private set
    var isConnected by mutableStateOf(false)
        private set

    /** What keeps calls from working on this Mac. */
    var problem by mutableStateOf<String?>(null)
        private set

    /** How much later than on the phone the owner or the caller hears the other, in ms. */
    var delay by mutableStateOf<Int?>(null)
        private set
    private var isMutedNow by mutableStateOf(false)
    var isMuted: Boolean
        get() = isMutedNow
        set(value) {
            isMutedNow = value
            audio?.isMuted = value
        }

    /** Called when a call comes, goes or changes its state. */
    var onChange: () -> Unit = {}

    private val queue = SerialQueue("prism.calls")
    private var listener: CallListener? = null
    private var bluetooth: CallBluetooth? = null
    private var link: CallLink? = null
    private var audio: CallAudio? = null

    /** Frames go between the link and the audio without the main thread. */
    private val route = Route()
    private var clearing: Job? = null
    private var ringing: Job? = null
    private var pinging: Job? = null
    private var pongs = 0
    private var slowPongs = 0
    private var recentDelays = emptyList<Int>()

    private class Route {
        private val lock = NSLock()
        private var linkNow: CallLink? = null
        private var audioNow: CallAudio? = null
        var link: CallLink?
            get() = lock.withLock { linkNow }
            set(value) = lock.withLock { linkNow = value }
        var audio: CallAudio?
            get() = lock.withLock { audioNow }
            set(value) = lock.withLock { audioNow = value }
    }

    fun start() {
        if (keyFile == null) return log("calls: not set up (no calls with a hotspotKeyFile in the configuration)")
        if (key() == null) {
            problem = "No key in $keyFile."
            return log("calls: $problem")
        }
        bluetooth = CallBluetooth(::key, hotspotAdvertises) { accept(it) }.also { it.start() }
        listen()
    }

    private fun key(): ByteArray? =
        Files.text(keyFile.orEmpty())?.trim()?.let(::hexBytes)?.takeIf { it.size == 32 }?.let(CallProtocol::callKey)

    private fun listen() {
        listener = CallListener(queue, onState = { problem -> onMain { listenerChanged(problem) } }) { onMain { accept(it) } }
    }

    private fun listenerChanged(failure: String?) {
        problem = failure?.let { "Not listening for the phone: $it" }
        log("calls: ${problem ?: "listening on port ${CallProtocol.PORT}"}")
        if (failure == null) return
        listener?.cancel()
        listener = null
        mainScope.launch {
            delay(10_000)
            if (listener == null) listen()
        }
    }

    /** The hotspot started or stopped advertising. */
    fun hotspotChanged() = bluetooth?.update() ?: Unit

    // --- What the owner decides ---

    fun answer() = send("type" to "answer")
    fun decline() = send("type" to "decline")
    fun hangUp() = send("type" to "hangup")
    fun moveToMac() = send("type" to "audio", "to" to "mac")
    fun moveToPhone() = send("type" to "audio", "to" to "phone")

    private fun send(vararg parts: Pair<String, Any>) {
        call = call?.copy(error = if (link == null) "The phone isn't connected." else null)
        link?.send(message(*parts))
    }

    // --- The link ---

    private fun accept(transport: CallTransport) {
        val key = key() ?: return transport.cancel("no key")
        val candidate = CallLink(transport, key, queue)
        candidate.onReady = { onMain { ready(candidate) } }
        candidate.onMessage = { onMain { if (link === candidate) received(it) } }
        candidate.onAudio = { if (route.link === candidate) route.audio?.play(it) }
        candidate.onClose = { onMain { if (link === candidate) closed(it) } }
        candidate.start()
    }

    private fun ready(candidate: CallLink) {
        val old = link
        link = candidate
        route.link = candidate
        old?.cancel("replaced by a newer link")
        isConnected = true
        clearing?.cancel()
        slowPongs = 0
        pinging?.cancel()
        pinging = mainScope.launch {
            while (true) {
                delay(2000)
                link?.send(message("type" to "ping", "t" to uptimeMillis()))
            }
        }
        val kind = if (candidate.transport.isBluetooth) "Bluetooth" else "TCP"
        log("calls: the phone connected over $kind (${candidate.transport.peer})${if (old != null) ", replacing the earlier link" else ""}")
    }

    private fun closed(reason: String) {
        link = null
        route.link = null
        isConnected = false
        pinging?.cancel()
        log("calls: the phone's connection closed ($reason)")
        stopAudio()
        val call = call?.takeIf { it.state != Call.State.ENDED } ?: return
        // The phone comes back within seconds while the call goes on.
        this.call = call.copy(isAudioOnMac = false)
        clearAfter(15_000) { !isConnected }
    }

    private fun clearAfter(millis: Long, condition: () -> Boolean) {
        clearing?.cancel()
        clearing = mainScope.launch {
            delay(millis)
            if (condition()) show(null)
        }
    }

    private fun received(message: JsonObject) {
        if (message.text("type") == "pong") return pong(message)
        val state = Call.State.entries.firstOrNull { it.name.lowercase() == message.text("state") }
        if (message.text("type") != "call" || state == null) return log("calls: a message that isn't a call's state")
        val next = Call(
            state, message.text("number"), message.text("name"), isAudioOnMac = message.text("audio") == "mac",
            since = (message["since"] as? JsonPrimitive)?.longOrNull?.let { it / 1000 }, error = message.text("error"),
        )
        next.error?.let { log("calls: the phone says: $it") }
        if (next.isAudioOnMac) startAudio() else stopAudio()
        show(next)
        if (state == Call.State.ENDED) {
            // The phone waits for this. If it closed the link itself, "ended" could get lost.
            link?.cancel("the call ended")
            clearAfter(3000) { call?.state == Call.State.ENDED }
        }
    }

    private fun show(next: Call?) {
        val hasChanged = call?.state != next?.state
        if (hasChanged && next?.state == Call.State.RINGING) log("calls: ringing")
        call = next
        if (next == null) isMuted = false
        if (!hasChanged) return
        ringing?.cancel()
        if (next?.state == Call.State.RINGING) {
            ringing = mainScope.launch {
                while (true) {
                    NSSound.soundNamed("Glass")?.play()
                    delay(3000)
                }
            }
        }
        onChange()
    }

    /** For `prism preview`. */
    fun preview(call: Call, delay: Int?) {
        this.call = call
        this.delay = delay
        isConnected = true
    }

    // --- The delay ---

    /** The round trip gives the link's part of the delay, and the buffers on both sides the rest. */
    private fun pong(message: JsonObject) {
        val asked = (message["t"] as? JsonPrimitive)?.longOrNull ?: return
        val link = link ?: return
        val roundTrip = (uptimeMillis() - asked).toInt()
        // A link this far behind has seconds of audio in its buffers. A new one starts empty.
        slowPongs = if (roundTrip > SLOW_MILLIS) slowPongs + 1 else 0
        if (slowPongs >= 2) {
            slowPongs = 0
            return link.cancel("it fell $roundTrip ms behind")
        }
        val audio = audio
        if (audio == null || call?.isAudioOnMac != true) {
            delay = null
            recentDelays = emptyList()
            return
        }
        val mac = audio.takeStats()
        val phoneQueued = message.int("queued") ?: 0
        val base = roundTrip / 2 + 2 * CallProtocol.FRAME_MILLIS
        val hear = base + mac.queued * CallProtocol.FRAME_MILLIS + mac.outputLatency
        val speak = base + phoneQueued * CallProtocol.FRAME_MILLIS + mac.inputLatency
        recentDelays = (recentDelays + maxOf(hear, speak)).takeLast(5)
        delay = recentDelays.sorted()[recentDelays.size / 2]
        if (pongs++ % 5 == 0) logAudio(message, mac, link.takeSkipped(), "delay about $delay ms (hear $hear, speak $speak, round trip $roundTrip ms)")
    }

    private fun logAudio(phone: JsonObject, mac: CallAudio.Stats, skipped: Int, delay: String) {
        fun level(peak: Int?) = if (peak == null || peak <= 0) "silent" else "peak ${(20 * log10(peak / 32768.0)).roundToInt()} dBFS"
        fun its(key: String) = phone.text(key) ?: "?"
        log(
            "calls: audio: $delay; from the phone ${mac.frames.received} frames (${level(mac.receivedPeak)}), dropped ${mac.frames.dropped}, " +
                "shed ${mac.frames.trimmed}, gaps ${mac.frames.concealed}, buffer ${mac.queued}/${mac.target}, paced out $skipped of ours, " +
                "${its("skipped")} of the phone's; to the phone ${mac.sent} frames (${level(mac.sentPeak)}); the phone recorded ${its("recorded")} " +
                "(${level(phone.int("recordedPeak"))}) and played ${its("played")} (${level(phone.int("playedPeak"))}), queued ${its("queued")}/" +
                "${its("target")}, gaps ${its("gaps")}, shed ${its("trimmed")}, mode ${its("mode")}",
        )
    }

    // --- The audio ---

    private fun fail(problem: String) {
        call = call?.copy(error = problem)
    }

    private fun startAudio() {
        if (audio != null || link == null) return
        val audio = CallAudio { route.link?.sendAudio(it) }
        audio.isMuted = isMuted
        audio.onRestart = { what, hasEchoCancellation ->
            onMain {
                log("calls: audio: $what")
                if (!hasEchoCancellation && this.audio === audio) {
                    fail("Echo cancellation stopped working on this Mac, so the caller may hear themselves. Headphones help.")
                }
            }
        }
        this.audio = audio
        route.audio = audio
        mainScope.launch {
            val isAllowed = CallAudio.isMicrophoneAllowed()
            if (this@PhoneCalls.audio !== audio) return@launch
            if (!isAllowed) fail("Allow the microphone for Prism (System Settings → Privacy & Security → Microphone).")
            try {
                val (output, input) = withContext(Dispatchers.IO) {
                    audio.start()
                    audio.outputName to audio.inputName
                }
                // Moved away while it started.
                if (this@PhoneCalls.audio !== audio) return@launch withContext(Dispatchers.IO) { audio.stop() }
                log("calls: the call's audio is on this Mac (playing to $output, recording from $input)")
                delay(3000)
                if (this@PhoneCalls.audio === audio && audio.isOutputStalled) {
                    log("calls: $output plays nothing")
                    fail("$output plays nothing; it may be busy with another device. Choose another output in Sound settings, or move the call to the phone.")
                }
            } catch (e: Problem) {
                if (this@PhoneCalls.audio !== audio) return@launch
                log("calls: audio failed: ${e.text}")
                this@PhoneCalls.audio = null
                route.audio = null
                moveToPhone()
                fail("The Mac's audio failed: ${e.text}")
            }
        }
    }

    private fun stopAudio() {
        val audio = audio ?: return
        this.audio = null
        route.audio = null
        delay = null
        recentDelays = emptyList()
        mainScope.launch(Dispatchers.IO) { audio.stop() }
        log("calls: the call's audio left this Mac")
    }

    companion object {
        private const val SLOW_MILLIS = 1500

        /**
         * From here the panel shows the delay, in ms: past 150 ms a conversation starts to feel it (ITU-T
         * G.114).
         */
        const val NOTICEABLE_DELAY = 150
    }
}
