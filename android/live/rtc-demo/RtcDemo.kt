package at.quickme.prism.assistant

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.TextView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * GPT-Live's session as Live opens it (LiveRtc.kt, LivePreroll.kt), on the
 * phone, against the real gateway: how long it takes to open, and whether
 * what was said before it opened reaches GPT-Live. Each session gets a
 * sentence (an asset, 48 kHz PCM) into its preroll at the start, as if said
 * right after the tap, and the microphone's own preroll runs too; GPT-Live's
 * transcript of the owner's turn must have the sentence's words. Two
 * sessions, one right after the other: the second on the factory the first
 * made, waiting for its teardown.
 *
 * With `--ez listen true` nothing is put into the preroll: Live's start
 * sound plays, and "What is the capital of France?" must be said as it does
 * (the log's "tap"), by someone or into an emulator's microphone.
 * With `--es noise <file>` (48 kHz PCM in the app's files) that goes into the
 * preroll, and GPT-Live must not take it for a turn: the start sound itself,
 * as if no echo canceller had taken it out.
 *
 * With `--ez room true` no session opens: it logs how loud the room is to
 * Live's microphone (levels only), for LivePreroll's limits of silence.
 *
 * GPT-Live's voice stays off: its transcript says what it answered.
 *
 *   adb shell am start -n at.quickme.prism.liverecdemo/at.quickme.prism.assistant.RtcDemo \
 *       --es url https://ai.quickme.at --es key "$(cat key)"
 *
 * Results go to logcat (tag PrismRtcDemo) and the screen.
 */
class RtcDemo : Activity() {
    private val scope = MainScope()
    private lateinit var view: TextView
    private var listen = false
    private var noise: String? = null

    /** Live's start sound, as Prism plays it (Earcons.kt). */
    private fun startSound() {
        at.quickme.prism.Earcons(this).liveStart()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Asleep, the phone takes the network from a locked screen's app.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = TextView(this).apply { setPadding(32, 96, 32, 32) }
        setContentView(view)
        val url = intent.getStringExtra("url")?.toHttpUrl()
        val key = intent.getStringExtra("key").orEmpty()
        if (url == null || key.isBlank()) return say("needs --es url and --es key")
        listen = intent.getBooleanExtra("listen", false)
        noise = intent.getStringExtra("noise")
        if (intent.getBooleanExtra("room", false)) {
            scope.launch { room() }
            return
        }
        LiveRtc.prewarm(this)
        scope.launch {
            delay(1_500) // as the overlay does: WebRTC loads while it is open
            if (listen) return@launch say("DONE " + session(url, key, "france.pcm", listOf("capital of france")))
            val a = session(url, key, "four.pcm", listOf("two plus two", "2 plus 2", "2+2", "2 + 2"))
            val b = session(url, key, "france.pcm", listOf("capital of france"))
            say("DONE first=${a} second=${b}")
        }
    }

    private fun say(line: String) {
        Log.i(TAG, line)
        view.append(line + "\n")
    }

    /** Eight seconds of the room, as levels (RMS of 16-bit samples) of 10 ms frames and of 100 ms. */
    private suspend fun room() {
        val preroll = LivePreroll()
        preroll.start()
        val pcm = try {
            delay(8_000)
            preroll.take()
        } finally {
            preroll.stop()
        }
        if (pcm.size < LivePreroll.RATE / 2) return say("DONE: the microphone heard nothing")
        fun levels(ms: Int) = pcm.asList().chunked(LivePreroll.RATE / 2 * ms / 1_000)
            .map { frame -> kotlin.math.sqrt(frame.sumOf { it.toDouble() * it } / frame.size).toInt() }.sorted()
        for (ms in listOf(10, 100)) levels(ms).let { l ->
            say("room ${ms}ms: min=${l.first()} p10=${l[l.size / 10]} p50=${l[l.size / 2]} p90=${l[l.size * 9 / 10]} p99=${l[l.size * 99 / 100]} max=${l.last()}")
        }
        say("DONE")
    }

    private suspend fun session(url: okhttp3.HttpUrl, key: String, asset: String, expect: List<String>): String {
        val tap = SystemClock.elapsedRealtime()
        val preroll = LivePreroll()
        preroll.start()
        say("tap")
        val noise = noise
        val bytes = if (noise != null) filesDir.resolve(noise).readBytes() else assets.open(asset).use { it.readBytes() }
        if (listen) startSound()
        else preroll.inject(ShortArray(bytes.size / 2) { ((bytes[2 * it].toInt() and 255) or (bytes[2 * it + 1].toInt() shl 8)).toShort() })
        val heard = CompletableDeferred<String>()
        val answered = CompletableDeferred<String>()
        val rtc = LiveRtc(this, scope,
            onEvent = { event ->
                val type = (event["type"] as? JsonPrimitive)?.content
                if (type == "turn.done") {
                    val turn = event["turn"] as? JsonObject
                    val role = (turn?.get("role") as? JsonPrimitive)?.content
                    val text = (turn?.get("transcript") as? JsonPrimitive)?.content.orEmpty()
                    say("turn $role: $text")
                    if (role == "user" && !heard.isCompleted) heard.complete(text)
                    if (role != "user" && !answered.isCompleted) answered.complete(text)
                }
            },
            onLost = { say("lost: $it") },
        )
        rtc.preroll = preroll
        var catchingUp: kotlinx.coroutines.Job? = null
        return try {
            rtc.connect(url, key, LiveConversationProtocol.liveSession(
                "You are a test. Answer what you are asked in a few words.", emptyList()))
            val open = SystemClock.elapsedRealtime() - tap
            say("$asset: open ${open} ms after the tap; backlog ${preroll.backlogMs} ms")
            rtc.voiceEnabled(false)
            rtc.micEnabled(true)
            val sending = SystemClock.elapsedRealtime()
            // To what the last squeeze leaves: only silence takes that.
            catchingUp = scope.launch {
                while (preroll.backlogMs > 40) delay(20)
                say("$asset: caught up ${SystemClock.elapsedRealtime() - sending} ms after the stream opened")
            }
            val text = withTimeoutOrNull(if (noise != null) 8_000 else 25_000) { heard.await() }
            if (noise == null) withTimeoutOrNull(10_000) { answered.await() }
            val ok = if (noise != null) text == null else text != null && expect.any { text.lowercase().contains(it) }
            say("$asset: user turn '${text}' ok=$ok heardMs=${preroll.prerolledMs} skippedMs=${preroll.skippedMs} handedOver=${preroll.handedOver} backlog=${preroll.backlogMs}")
            "open=${open}ms ok=$ok"
        } catch (e: Exception) {
            say("$asset: failed $e")
            "failed"
        } finally {
            catchingUp?.cancel()
            val closing = SystemClock.elapsedRealtime()
            rtc.close()
            say("close took ${SystemClock.elapsedRealtime() - closing} ms on the main thread")
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "PrismRtcDemo"
    }
}
