// Speech to text for the assistant. With the gateway's key (assistant_api_key)
// it is Claude's dictation on the gateway (ClaudeVoice.kt: Claude Code's
// dictation on the owner's Claude accounts, streamed as it is said, which
// takes German and expects the contacts' names), cleaned up before it goes
// (Dictation.kt: hesitations, self-corrections, spoken punctuation, the
// names' spelling); without a key, Google's recognizer. Gemini
// itself streams to Google's private speech service (S3), which no other app
// can reach; the public way to Google's recognition is Android's
// SpeechRecognizer with Speech Services by Google (com.google.android.tts),
// or the Google app's own GoogleRecognitionService where it is still enabled
// (it is off from Android 13). Prism, as the digital assistant app, is the
// system's default recognizer itself (PrismRecognitionService, which takes no
// speech), so it names Google's service explicitly; failing that it uses
// Android's on-device recognizer, then any other.
//
// RECORD_AUDIO is a runtime permission; as the Device Owner Prism grants it
// to itself (Dpc.setUp).

package at.quickme.prism

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** The recognizers to prefer, best first: Speech Services by Google, then the Google app's. */
private val PreferredRecognizers = listOf("com.google.android.tts", "com.google.android.googlequicksearchbox")

/**
 * Google's recognizer (Speech Services by Google, else the Google app's),
 * failing that Android's on-device one; never Prism's own, which takes no
 * speech. The assistant listens with it.
 */
internal fun createSpeechRecognizer(context: Context): SpeechRecognizer? {
    val services = context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
        .mapNotNull { it.serviceInfo }
        .filter { it.packageName != context.packageName }
    val best = services.minByOrNull { PreferredRecognizers.indexOf(it.packageName).let { i -> if (i < 0) Int.MAX_VALUE else i } }
    if (best != null) return SpeechRecognizer.createSpeechRecognizer(context, ComponentName(best.packageName, best.name))
    if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
    return null
}

internal class VoiceInput(private val context: Context) {
    enum class State { Idle, Starting, Listening, Thinking }

    /** Gemini's sounds for the mic and the request (Earcons.kt). */
    val earcons = Earcons(context)

    private var current by mutableStateOf(State.Idle)
    var state: State
        get() = current
        private set(value) {
            val was = current
            current = value
            if (value == State.Listening && was != State.Listening && !chimed) earcons.micOpen()
            if (was == State.Listening && value != State.Listening) earcons.micClose()
        }

    /** What has been heard so far in this utterance. */
    var heard by mutableStateOf("")
        private set

    /** The voice's loudness, 0 (silence) to 1, as last sampled (at most every 50 ms, as Gemini samples it). */
    var level by mutableFloatStateOf(0f)
        private set

    /** Counts the samples of [level], so a repeated value still counts as new. */
    var samples by mutableIntStateOf(0)
        private set
    private var sampledAt = 0L

    var error by mutableStateOf<String?>(null)
        private set

    /** The error was shown and dismissed (Gemini's snackbar timed out or was closed). */
    fun clearError() {
        error = null
    }

    /**
     * Whether speech has begun in this utterance. Until it does, Gemini only
     * pulses its mic; once it does, the voice's bars take the text's place.
     */
    var speaking by mutableStateOf(false)
        private set

    val active: Boolean get() = state != State.Idle

    private var recognizer: SpeechRecognizer? = null
    private var claude: ClaudeVoice? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var onFinal: ((String) -> Unit)? = null
    private var onNothing: (() -> Unit)? = null

    /** Something else chimed as this listening began (the buds' hold): no sound of Prism's over it. */
    private var chimed = false

    /** This listening began right after "Sarah" (from its end): the word, if heard, is no part of the request. */
    private var afterWake = false

    /** Google's recognizer records the mic itself: the wake word's recording pauses meanwhile (core/MicShare.kt). */
    private var micHold: java.io.Closeable? = null

    // For logcat's PrismLatency: when listening was asked for, and when
    // speech ended (the recognizer heard silence, or the mic was tapped).
    private var startedAt = 0L
    private var endedAt = 0L

    fun permitted(): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * Starts listening; [onText] gets the whole utterance once speech ends,
     * [onNothing] the end of listening when nothing was said (not a cancel,
     * not an error). [chimed]: something else already sounded the mic opening.
     * [from]: where in the wake word's shared recording to start, "Sarah"
     * just said (WakeWord.audio); Claude's dictation then hears what was said
     * since, Google's recognizer only what comes.
     */
    fun start(onText: (String) -> Unit, onNothing: (() -> Unit)? = null, chimed: Boolean = false, from: Long? = null) {
        if (active) return
        this.onNothing = onNothing
        this.chimed = chimed
        afterWake = from != null
        error = null
        heard = ""
        level = 0f
        speaking = false
        if (Settings.assistantApiKey(context).isNotEmpty()) {
            startClaude(onText, from)
            return
        }
        val r = create() ?: run {
            error = "No speech recognizer on this phone."
            return
        }
        recognizer = r
        onFinal = onText
        r.setRecognitionListener(listener)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // No language named: the recognizer detects it (Android 14+), also
            // when it changes mid-utterance, so German works as well as the
            // phone's own language without picking one.
            .putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
            .putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, RecognizerIntent.LANGUAGE_SWITCH_BALANCED)
        state = State.Starting
        startedAt = SystemClock.elapsedRealtime()
        endedAt = 0L
        // It records the mic itself: a mic the press opened for Claude's dictation closes.
        PressMic.discard()
        micHold = at.quickme.prism.wake.WakeWord.audio.hold()
        try {
            r.startListening(intent)
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not start listening", e)
            error = "Could not listen."
            release()
        }
    }

    /** One utterance with Claude's dictation: it ends after a moment of quiet, or at [stop]. */
    private fun startClaude(onText: (String) -> Unit, from: Long?) {
        onFinal = onText
        state = State.Starting
        startedAt = SystemClock.elapsedRealtime()
        endedAt = 0L
        var said = ""
        val events = object : ClaudeVoice.Events {
            lateinit var voice: ClaudeVoice
            override fun ready() {
                if (claude === voice && state == State.Starting) state = State.Listening
                Log.i(LATENCY, "Claude mic ready after ${SystemClock.elapsedRealtime() - startedAt}ms")
            }
            override fun level(level: Float) {
                this@VoiceInput.level = level
                samples++
            }
            override fun speech() {
                speaking = true
            }
            override fun partial(text: String) {
                if (claude === voice) {
                    heard = spoken(if (said.isEmpty()) text else "$said $text")
                    speaking = true
                }
            }
            override fun writing() {
                state = State.Thinking
                level = 0f
                if (endedAt == 0L) endedAt = SystemClock.elapsedRealtime()
            }
            override fun utterance(text: String) {
                said = if (said.isEmpty()) text else "$said $text"
                heard = spoken(said)
            }
            override fun failed(message: String) {
                error = message
            }
            override fun closed() {
                if (claude !== voice) return
                if (endedAt > 0) Log.i(LATENCY, "Claude's text ${SystemClock.elapsedRealtime() - endedAt}ms after the end of speech")
                val deliver = onFinal
                val request = spoken(said)
                if (request.isEmpty()) {
                    val nothing = onNothing.takeIf { error == null }
                    release()
                    nothing?.invoke()
                    return
                }
                // Cleaned up as dictation (Dictation.kt) before it goes; cancelling meanwhile drops it.
                state = State.Thinking
                Thread({
                    val text = Dictation.tidy(context, request)
                    main.post {
                        if (claude !== voice) return@post
                        if (endedAt > 0) Log.i(LATENCY, "the message ${SystemClock.elapsedRealtime() - endedAt}ms after the end of speech")
                        heard = text
                        release()
                        deliver?.invoke(text)
                    }
                }, "assistant-dictation").start()
            }
        }
        val voice = ClaudeVoice(context, events)
        events.voice = voice
        claude = voice
        voice.start(Settings.dictationLanguage(context), from)
    }

    /** What was [said] as the request: after "Sarah", without the word should the start have caught it. */
    private fun spoken(said: String): String =
        if (afterWake) at.quickme.prism.core.WakeSpeech.withoutWord(said).trim() else said

    /** Stops listening and takes what was heard. */
    fun stop() {
        // Stopped by hand (the mic or the bars tapped): someone is there, so nothing heard closes nothing.
        onNothing = null
        if (state == State.Listening || state == State.Starting) {
            state = State.Thinking
            if (endedAt == 0L) endedAt = SystemClock.elapsedRealtime()
            claude?.stop() ?: recognizer?.stopListening()
        }
    }

    /** Stops listening and drops what was heard. */
    fun cancel() {
        claude?.cancel()
        recognizer?.cancel()
        heard = ""
        release()
    }

    private fun release() {
        micHold?.close()
        micHold = null
        afterWake = false
        claude = null
        recognizer?.destroy()
        recognizer = null
        onFinal = null
        onNothing = null
        state = State.Idle
        chimed = false
        level = 0f
        speaking = false
    }

    private fun create(): SpeechRecognizer? = createSpeechRecognizer(context)

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            state = State.Listening
            Log.i(LATENCY, "recognizer ready after ${SystemClock.elapsedRealtime() - startedAt}ms")
        }

        override fun onBeginningOfSpeech() {
            speaking = true
        }

        override fun onRmsChanged(rmsdB: Float) {
            val now = SystemClock.uptimeMillis()
            if (now - sampledAt < 50) return
            sampledAt = now
            // Recognizers report about -2 dB (silence) to 10 dB (loud speech).
            level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            samples++
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            if (endedAt == 0L) endedAt = SystemClock.elapsedRealtime()
            state = State.Thinking
            level = 0f
        }

        override fun onError(code: Int) {
            error = when (code) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> null // heard nothing
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Prism may not use the microphone."
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition needs the network."
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The recognizer is busy. Try again."
                SpeechRecognizer.ERROR_CLIENT -> null // cancelled
                else -> "Speech recognition failed ($code)."
            }
            val partial = heard.trim()
            val deliver = onFinal
            val nothing = onNothing.takeIf { error == null && code != SpeechRecognizer.ERROR_CLIENT }
            release()
            // A cut-off utterance still counts.
            if (partial.isNotEmpty() && code != SpeechRecognizer.ERROR_CLIENT) deliver?.invoke(partial)
            else if (partial.isEmpty()) nothing?.invoke()
        }

        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                ?: heard.trim()
            heard = text
            if (endedAt > 0) Log.i(LATENCY, "text ${SystemClock.elapsedRealtime() - endedAt}ms after the end of speech")
            val deliver = onFinal
            val nothing = onNothing
            release()
            if (text.isNotEmpty()) deliver?.invoke(text) else nothing?.invoke()
        }

        override fun onPartialResults(partial: Bundle?) {
            partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                ?.takeIf { it.isNotBlank() }?.let {
                    heard = it
                    speaking = true
                }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private companion object {
        const val TAG = "PrismVoice"
        const val LATENCY = at.quickme.prism.assistant.AssistantSession.LATENCY
    }
}
