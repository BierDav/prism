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
 * sessions, one after the other: the second on the factory the first made.
 *
 *   adb shell am start -n at.quickme.prism.liverecdemo/at.quickme.prism.assistant.RtcDemo \
 *       --es url https://ai.quickme.at --es key "$(cat key)"
 *
 * Results go to logcat (tag PrismRtcDemo) and the screen.
 */
class RtcDemo : Activity() {
    private val scope = MainScope()
    private lateinit var view: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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

    private suspend fun session(url: okhttp3.HttpUrl, key: String, asset: String, expect: List<String>): String {
        val tap = SystemClock.elapsedRealtime()
        val preroll = LivePreroll()
        preroll.start()
        val bytes = assets.open(asset).use { it.readBytes() }
        preroll.inject(ShortArray(bytes.size / 2) { ((bytes[2 * it].toInt() and 255) or (bytes[2 * it + 1].toInt() shl 8)).toShort() })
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
        return try {
            rtc.connect(url, key, LiveConversationProtocol.liveSession(
                "You are a test. Answer what you are asked in a few words.", emptyList()))
            val open = SystemClock.elapsedRealtime() - tap
            say("$asset: open ${open} ms after the tap; backlog ${preroll.backlogMs} ms")
            rtc.micEnabled(true)
            val text = withTimeoutOrNull(25_000) { heard.await() }
            withTimeoutOrNull(10_000) { answered.await() }
            val ok = text != null && expect.any { text.lowercase().contains(it) }
            say("$asset: user turn '${text}' ok=$ok heardMs=${preroll.prerolledMs} skippedMs=${preroll.skippedMs} handedOver=${preroll.handedOver} backlog=${preroll.backlogMs}")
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
