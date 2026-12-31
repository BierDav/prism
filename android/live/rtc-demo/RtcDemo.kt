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
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * GPT-Live's session as Live opens it (LiveRtc.kt, LiveBacklog.kt), on the
 * phone, against the real gateway: how long it takes to open, and whether
 * what was said before it opened reaches GPT-Live. Each session has a
 * question (an asset, 24 kHz PCM) in its backlog, as if said right after the
 * tap; GPT-Live's transcript of the owner's turn must have its words. Two
 * sessions, one right after the other: the second on the factory the first
 * made, waiting for its teardown. GPT-Live's voice stays off: its transcript
 * says what it answered.
 *
 *   adb shell am start -n at.quickme.prism.liverecdemo/at.quickme.prism.assistant.RtcDemo \
 *       --es url https://ai.example.org --es key "$(cat key)"
 *
 * Results go to logcat (tag PrismRtcDemo) and the screen.
 */
class RtcDemo : Activity() {
    private val scope = MainScope()
    private lateinit var view: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Asleep, the phone takes the network from a locked screen's app.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = TextView(this).apply { setPadding(32, 96, 32, 32) }
        setContentView(view)
        val url = intent.getStringExtra("url")?.toHttpUrl()
        val key = intent.getStringExtra("key").orEmpty()
        if (url == null || key.isBlank()) return say("needs --es url and --es key")
        LiveRtc.prewarm(this)
        scope.launch {
            delay(1_500) // as the overlay does: WebRTC loads while it is open
            val a = session(url, key, "four.pcm", listOf("two plus two", "2 plus 2", "2+2", "2 + 2"))
            val b = session(url, key, "france.pcm", listOf("capital of france"))
            say("DONE first=${a} second=${b}")
        }
    }

    private fun say(line: String) {
        Log.i(TAG, line)
        view.append(line + "\n")
    }

    private suspend fun session(url: HttpUrl, key: String, asset: String, expect: List<String>): String {
        val tap = SystemClock.elapsedRealtime()
        val backlog = LiveBacklog()
        val bytes = assets.open(asset).use { it.readBytes() }
        backlog.add(ShortArray(bytes.size / 2) { ((bytes[2 * it].toInt() and 255) or (bytes[2 * it + 1].toInt() shl 8)).toShort() })
        val heard = CompletableDeferred<String>()
        val answered = CompletableDeferred<String>()
        val rtc = LiveRtc(this, scope,
            onArrived = { _, _ -> },
            onEvent = { event ->
                if ((event["type"] as? JsonPrimitive)?.content == "turn.done") {
                    val turn = event["turn"] as? JsonObject
                    val user = (turn?.get("role") as? JsonPrimitive)?.content == "user"
                    val text = (turn?.get("transcript") as? JsonPrimitive)?.content.orEmpty()
                    say("turn ${if (user) "user" else "assistant"}: $text")
                    if (user) heard.complete(text) else answered.complete(text)
                }
            },
            onLost = { say("lost: $it") },
            onGap = { gap, ended -> say(if (ended == null) "voice broke up: $gap" else "voice of the session: gaps=$ended $gap") },
        )
        return try {
            rtc.connect(url, key, "rtc-demo", LiveConversationProtocol.liveSession(
                "You are a test. Answer what you are asked in a few words.", emptyList()))
            val open = SystemClock.elapsedRealtime() - tap
            say("$asset: open $open ms after the tap")
            rtc.voiceEnabled(false)
            backlog.trim()
            rtc.hear(backlog, open = true, filter = null) { say("$asset: WebRTC's microphone runs ${SystemClock.elapsedRealtime() - tap - open} ms later") }
            val text = withTimeoutOrNull(25_000) { heard.await() }
            withTimeoutOrNull(10_000) { answered.await() }
            val ok = text != null && expect.any { text.lowercase().contains(it) }
            say("$asset: user turn '$text' ok=$ok waiting=${backlog.size}")
            "open=${open}ms ok=$ok"
        } catch (e: Exception) {
            say("$asset: failed $e")
            "failed"
        } finally {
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
