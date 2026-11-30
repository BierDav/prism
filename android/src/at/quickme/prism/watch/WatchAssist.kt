// The watch's assistant: a long press of the watch's button (VOICE_ASSIST,
// which Prism handles in Gemini's place once it is the preferred activity,
// enroll-watch.py) or "Ask Prism" opens it. It listens at once, while
// Gemini's watch animation plays (WatchGlow.kt): the watch's mic goes to the
// phone, which writes it down as it does its own speech (WatchVoice.kt:
// Claude's dictation, German too), then the phone's assistant
// (Watch.ASSIST) does the work with all of its tools,
// and shows the answer as it comes (Watch.ASSIST_UPDATE), reading it aloud
// as Gemini does (WatchSpeech.kt). Tap the mic to go on; a new opening within
// a minute goes on with the same conversation.
//
// It is an overlay as Gemini's is (its MainActivity; neg.k, neg.l, kfm 18):
// the window is see-through (Theme.Prism.WatchAssist) and opens and closes
// without a window animation, so the glow rises over the watch face. Once
// the answer takes the screen, black fades in under it (500 ms, qlq.a) and
// the window turns opaque.

package at.quickme.prism.watch

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.dynamicColorScheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

class WatchAssistActivity : ComponentActivity() {
    private companion object {
        const val TAG = "PrismWatchAssist"
        /** Within this, a new opening goes on with the last conversation. */
        const val RESUME_MS = 60_000L
        var lastClosed = 0L
    }

    /** Where the overlay is: what WatchGlow draws. */
    enum class Phase { LISTENING, THINKING, ANSWERING, DONE }

    private var phase by mutableStateOf(Phase.LISTENING)
    /** Gemini's glow's own phase (WatchGlowMotion.kt): its welcome first, its answer swell once words come. */
    private var glowPhase by mutableStateOf(WatchGlowPhase.Invoke)
    /** The mic level as Gemini measures it, 0..100 (WatchSpeechLevel). */
    private var level by mutableIntStateOf(0)
    private var heard by mutableStateOf("")
    /** The mic records for the phone (WatchVoice); before that the glow shows Gemini's connecting look. */
    private var ready by mutableStateOf(false)
    private var lines by mutableStateOf<List<AssistLine>>(emptyList())
    private var notice by mutableStateOf<String?>(null)
    /** The listening under way, its mic streamed to the phone. */
    private var voice: WatchVoice? = null
    private var request: String? = null
    private var fresh = true
    private var timeout: Job? = null
    /** The window is opaque: the answer took the screen (it stays so until the overlay closes). */
    private var opaque = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        noWindowAnimation()
        WatchSide.start(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        fresh = SystemClock.elapsedRealtime() - lastClosed > RESUME_MS || lastClosed == 0L
        lifecycleScope.launch {
            WatchSide.voiceEvents.collect { e -> if (e.id == voice?.id) heard(e) }
        }
        lifecycleScope.launch {
            WatchSide.assistUpdates.collect { u ->
                if (u.id != request) return@collect
                lines = u.lines.filter { it.kind != "user" }
                phase = if (u.running) {
                    if (lines.any { it.kind == "answer" }) Phase.ANSWERING else Phase.THINKING
                } else {
                    Phase.DONE
                }
                if (lines.any { it.kind == "answer" }) glowPhase = WatchGlowPhase.Answer
                if (!u.running) timeout?.cancel()
            }
        }
        setContent {
            val state = rememberScalingLazyListState()
            // The watch's own colours, as Gemini themed does (qlp: the
            // watch's dynamic scheme, the glow's colours from it); Gemini's
            // blue ones where the watch has none.
            val scheme = remember { dynamicColorScheme(this) }
            val glowColors = remember(scheme) { scheme?.let { WatchGlowColors.themed(it) } ?: WatchGlowColors() }
            MaterialTheme(colorScheme = scheme ?: MaterialTheme.colorScheme) {
                CompositionLocalProvider(GeminiText.LocalColor provides (scheme?.onSurface ?: GeminiText.LocalColor.current)) {
                    // Gemini's response screen takes over once words come; the
                    // listening content fades out under it (WatchGlowPhase.Answer).
                    val answering = glowPhase == WatchGlowPhase.Answer && lines.any { it.kind == "answer" }
                    // Black over the watch face once the answer takes the screen
                    // (kfm 18: 500 ms, qlq.a), then an opaque window (neg.l).
                    val backdrop = remember { Animatable(if (opaque) 1f else 0f) }
                    LaunchedEffect(answering) {
                        if (answering && !opaque) {
                            backdrop.animateTo(1f, tween(500, easing = EaseQa))
                            opaque = true
                            if (Build.VERSION.SDK_INT >= 30) setTranslucent(false)
                        }
                    }
                    Box(Modifier.fillMaxSize().drawBehind { drawRect(Color.Black, alpha = backdrop.value) }) {
                        // Gemini's look before its listening screen is up (no screen
                        // data yet): the glow open, the dots on it, nothing else. Prism
                        // keeps it until the mic records and the opening has played.
                        val opening = phase == Phase.LISTENING && heard.isEmpty() &&
                            (!ready || glowPhase == WatchGlowPhase.Invoke)
                        val query = heard.ifEmpty { null }.takeIf { notice == null }
                        if (Build.VERSION.SDK_INT >= 33) {
                            val motion = rememberWatchGlowMotion(glowPhase) { done ->
                                if (done == WatchGlowPhase.Invoke && glowPhase == WatchGlowPhase.Invoke) glowPhase = WatchGlowPhase.Idle
                            }
                            WatchAssistantGlow(
                                phase = glowPhase,
                                micState = when (phase) {
                                    Phase.LISTENING -> if (opening) WatchMicState.ClosedNoTransition else WatchMicState.Listening
                                    Phase.THINKING -> WatchMicState.Processing
                                    Phase.ANSWERING, Phase.DONE -> WatchMicState.Closed
                                },
                                level = { level },
                                // Waiting for a tap: Gemini's glow stays open and calm.
                                micButtonVisible = phase == Phase.DONE,
                                systemText = query == null,
                                modifier = Modifier.fillMaxSize(),
                                colors = glowColors,
                                theming = scheme != null,
                                motion = motion,
                            )
                            if (!opening && (!answering || motion.contentAlpha.value > 0f)) {
                                WatchListeningContent(
                                    motion = motion,
                                    micButtonVisible = phase == Phase.DONE,
                                    query = query,
                                    system = notice,
                                    detail = lines.lastOrNull { it.kind == "step" && it.running }?.text?.takeIf { phase == Phase.THINKING },
                                    onMic = { listen() },
                                )
                            }
                            if (answering) {
                                Answer(state, Modifier.graphicsLayer {
                                    alpha = motion.answerAlpha.value
                                    translationY = motion.answerTranslationY.value
                                })
                            }
                        } else {
                            Answer(state, Modifier)
                        }
                    }
                }
            }
        }
        listen()
    }

    /** The answer as it comes: the owner's words, the assistant's steps and words, the mic when it's done. */
    @Composable
    private fun Answer(state: ScalingLazyListState, modifier: Modifier) {
        val small = LocalConfiguration.current.screenHeightDp <= 226
        AppScaffold {
            ScreenScaffold(scrollState = state) { padding ->
                ScalingLazyColumn(state = state, contentPadding = padding, modifier = modifier.fillMaxSize()) {
                    if (heard.isNotEmpty()) item {
                        Text(
                            heard,
                            style = GeminiText.query(small),
                            color = GeminiText.color.copy(alpha = 0.7f),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        )
                    }
                    for ((i, l) in lines.withIndex()) item(key = i) {
                        Text(
                            when (l.kind) {
                                "step" -> (if (l.running) "… " else if (l.failed) "✕ " else "✓ ") + l.text
                                "card" -> "▢ " + l.text
                                else -> l.text
                            },
                            style = if (l.kind == "answer") MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                            color = if (l.kind == "problem") MaterialTheme.colorScheme.error else GeminiText.color,
                            textAlign = if (l.kind == "answer") TextAlign.Start else TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                        )
                    }
                    notice?.let { n ->
                        item {
                            Text(n, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                        }
                    }
                    if (phase == Phase.DONE) item {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            MicButton(onClick = { listen() })
                        }
                    }
                }
            }
        }
    }

    /** Gemini's overridePendingTransition(0, 0): no window animation in or out. */
    @Suppress("DEPRECATION")
    private fun noWindowAnimation() {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
    }

    override fun onDestroy() {
        voice?.cancel()
        voice = null
        // Closed: it stops reading the answer aloud (WatchSpeech).
        if (isFinishing) WatchSpeech.stop()
        lastClosed = SystemClock.elapsedRealtime()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // The button again: listen again.
        listen()
    }

    private fun listen() {
        voice?.cancel()
        voice = null
        // The owner speaks: the answer stops being read aloud.
        WatchSpeech.stop()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            notice = "Prism needs the microphone."
            phase = Phase.DONE
            return
        }
        notice = null
        heard = ""
        ready = false
        lines = emptyList()
        phase = Phase.LISTENING
        level = 0
        if (glowPhase != WatchGlowPhase.Invoke) glowPhase = WatchGlowPhase.Idle
        val v = WatchVoice(this, object : WatchVoice.Listener {
            override fun ready() {
                ready = true
            }
            override fun level(level: Int) {
                this@WatchAssistActivity.level = level
            }
            override fun failed(message: String) {
                stopped(message)
            }
        })
        voice = v
        v.start()
        // The phone gone quiet mid-listening: say so rather than wait for ever.
        timeout?.cancel()
        timeout = lifecycleScope.launch {
            delay(WatchVoice.MAX_MS + 30_000)
            if (voice === v) stopped("The phone hasn't answered.")
        }
    }

    /** The phone's dictation of the current listening (PhoneVoice). */
    private fun heard(e: VoiceEvent) {
        when (e.kind) {
            // The utterance ended: the phone writes it down.
            "writing" -> {
                voice?.stop()
                level = 0
                phase = Phase.THINKING
            }
            "heard" -> heard = e.text
            "text" -> {
                voice = null
                if (e.text.isBlank()) {
                    stopped("I didn't hear anything.")
                } else {
                    heard = e.text
                    send(e.text)
                }
            }
            "nothing" -> stopped("I didn't hear anything.")
            "failed" -> stopped(e.text.ifEmpty { "The phone couldn't write it down." })
        }
    }

    /** Listening ended without words: [why], and the mic to try again. */
    private fun stopped(why: String) {
        voice?.cancel()
        voice = null
        level = 0
        if (heard.isEmpty()) {
            notice = why
            phase = Phase.DONE
        } else {
            // Words came before it broke off: they still go.
            send(heard)
        }
    }

    private fun send(text: String) {
        val id = UUID.randomUUID().toString()
        request = id
        phase = Phase.THINKING
        lines = emptyList()
        val r = AssistRequest(id, text, fresh)
        fresh = false
        lifecycleScope.launch {
            if (!WatchSide.send(this@WatchAssistActivity, Watch.ASSIST, WireJson.encodeToString(AssistRequest.serializer(), r).toByteArray())) {
                notice = "The phone isn't connected."
                phase = Phase.DONE
            }
        }
        timeout?.cancel()
        timeout = lifecycleScope.launch {
            delay(30_000)
            if (request == id && lines.isEmpty()) {
                notice = "The phone hasn't answered."
                phase = Phase.DONE
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Left while listening: the mic stops, and nothing goes.
        voice?.cancel()
        voice = null
        if (phase == Phase.LISTENING) {
            notice = null
            phase = Phase.DONE
        }
        // Left: the phone's turn stops too, unless it is answering already.
        val id = request
        if (id != null && phase == Phase.THINKING) {
            lifecycleScope.launch { WatchSide.send(applicationContext, Watch.ASSIST_STOP, id.toByteArray()) }
        }
    }
}
