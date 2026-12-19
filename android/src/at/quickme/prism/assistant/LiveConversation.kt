package at.quickme.prism.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import at.quickme.prism.AssistFocus
import at.quickme.prism.AudioContext
import at.quickme.prism.Earcons
import at.quickme.prism.Settings
import at.quickme.prism.assistant.LiveConversationProtocol.string
import at.quickme.prism.wake.WakeWord
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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

/** One foreground voice session. Socket events and playback state are consumed on Main. */
internal class LiveConversation(
    private val context: Context,
    private val scope: CoroutineScope,
    private val tools: LiveThreadTools,
    private val onUser: (String) -> Unit,
    private val onAnswer: (String) -> Unit,
    private val onEnd: (String?) -> Unit,
) {
    enum class Phase { Connecting, Listening, Thinking, Speaking, OnHold }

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
    /** The microphone stays open but nothing it hears is sent. */
    var muted by mutableStateOf(false)
        private set
    /** When the session began (wall clock), for the call notification's timer. */
    val startedAt = System.currentTimeMillis()

    private var socket: WebSocket? = null
    private var deadline: Job? = null
    private var recording: Job? = null
    private var playing: Job? = null
    private var toolCall: Job? = null
    private var waiting: Job? = null
    /** Gemini Live's sounds (Earcons.kt). */
    private val earcons = Earcons(context)
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var communicationMode = false
    private var requestedRoute: Int? = null
    private val communicationRouteChanged = AudioManager.OnCommunicationDeviceChangedListener { device ->
        if (communicationMode) track?.setPreferredDevice(device)
    }
    private val routeChanges = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = updateCommunicationRoute()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = updateCommunicationRoute()
    }
    private var ended = false
    private var ready = false
    private var held = false
    private var needsResponse = false
    private var responseRequested = false
    /** The turn the response asked for answers; a later turn supersedes it. */
    private var requestedTurn = 0
    private var responseActive = false
    private var discardAudio = false
    private var turnVersion = 0
    private var track: AudioTrack? = null
    private var playbackEndedAt = Long.MIN_VALUE
    private val audio = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var offset = 0
    private var writtenFrames = 0
    private var audioItem = ""
    private var contentIndex = 0
    private var outputDone = false
    private var answer = ""
    /**
     * The chat's lines in the order they happened, each going out once it
     * and all before it are known: what the owner said waits for its
     * transcript (by Realtime item), and an answer waits for what came
     * before it, so it follows it in the chat.
     */
    private val transcript = ArrayDeque<Line>()

    private class Line(val user: Boolean, val item: String?, var text: String?)
    private val handledCalls = HashSet<String>()

    fun start(instructions: String, history: List<Pair<String, String>>) {
        val url = Settings.assistantUrl(context).trimEnd('/').removeSuffix("/v1").toHttpUrlOrNull()
        val key = Settings.assistantApiKey(context)
        if (url == null || !url.isHttps || key.isBlank()) {
            end(NO_GATEWAY)
            return
        }
        if (!takeFocus()) return
        val request = Request.Builder()
            .url(url.newBuilder().addPathSegments("v1/realtime").addQueryParameter("model", LiveConversationProtocol.MODEL).build())
            .header("Authorization", "Bearer $key")
            .build()
        deadline = scope.launch {
            delay(15_000)
            end("Live couldn't connect. Try again.")
        }
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                scope.launch {
                    if (socket !== webSocket) return@launch
                    val event = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return@launch
                    when (event.string("type")) {
                        "session.created" -> send(LiveConversationProtocol.configure(instructions, tools.schemas))
                        "session.updated" -> if (!ready) {
                            deadline?.cancel()
                            ready = true
                            history.forEach { (role, text) -> send(LiveConversationProtocol.text(role, text)) }
                            if (!ended) {
                                earcons.liveStart()
                                listen()
                                waiting = scope.launch { snapshotFlow { phase }.collectLatest { if (it == Phase.Thinking) waitSounds() } }
                            }
                        }
                        else -> receive(event)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val message = when (response?.code) {
                    401, 403 -> "The assistant gateway didn't authorize Live."
                    404, 501 -> "The assistant gateway doesn't offer Live audio."
                    else -> "Live lost its connection. Try again."
                }
                response?.close()
                scope.launch { if (socket === webSocket) end(message) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                scope.launch { if (socket === webSocket) end("The Live connection ended.") }
            }
        })
    }

    private fun takeFocus(): Boolean {
        val unavailable = AudioContext.now(context).voiceOff()
        if (unavailable != null) {
            end(unavailable)
            return false
        }
        if (AssistFocus.take(context, onLoss = { end("Live stopped when another app took audio focus.") })) return true
        end("Live couldn't take audio focus.")
        return false
    }

    fun hold() {
        if (!ready || ended) return
        if (held) {
            if (!takeFocus()) return
            held = false
            listen()
            respondWhenReady()
            return
        }
        held = true
        turnVersion++
        recording?.cancel()
        level = 0f
        send(LiveConversationProtocol.event("input_audio_buffer.clear"))
        interrupt(cancel = true)
        phase = Phase.OnHold
        releaseCommunicationAudio()
        AssistFocus.release()
    }

    fun toggleMute() {
        if (ended) return
        muted = !muted
        if (muted) earcons.liveMute() else earcons.liveUnmute()
        if (muted) {
            level = 0f
            if (phase != Phase.Speaking) audioLevel = 0f
            // Before the session is set up nothing was sent yet.
            if (ready) send(LiveConversationProtocol.event("input_audio_buffer.clear"))
        }
    }

    /**
     * Sends what was typed, with [files] (the composer's attachments): images
     * go to the model as images, text files as their text, anything else by
     * name only (Live can't read it).
     */
    fun sendText(text: String, files: List<AssistAttachment> = emptyList()): Boolean {
        if (!ready || ended || held || (text.isBlank() && files.isEmpty())) return false
        turnVersion++
        interrupt(cancel = true)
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
        if (!send(LiveConversationProtocol.userMessage(parts))) return false
        val names = files.map { if (it.screenshot) "screenshot" else it.name.ifBlank { "attachment" } }
        transcript.addLast(Line(user = true, item = null,
            text = listOf(text.trim()).filter { it.isNotEmpty() }.plus(names.map { "[$it]" }).joinToString(" ")))
        flushTranscript()
        needsResponse = true
        phase = Phase.Thinking
        respondWhenReady()
        return true
    }

    /**
     * Gemini Live's waiting sounds while an answer takes long (a T3 thread's
     * tool call, say): one after another, [WAIT_PERIOD_MS] apart, until it is
     * cancelled (the phase moves on), which stops the one playing.
     */
    private suspend fun waitSounds() {
        delay(WAIT_START_MS)
        var player: android.media.MediaPlayer? = null
        var last = -1
        try {
            while (true) {
                earcons.stop(player)
                earcons.liveWaiting(last).let { (i, p) -> last = i; player = p }
                delay(WAIT_PERIOD_MS)
            }
        } finally {
            earcons.stop(player)
        }
    }

    private fun respondWhenReady() {
        if (needsResponse && !held && !responseRequested && !responseActive && toolCall?.isActive != true) {
            needsResponse = false
            requestedTurn = turnVersion
            responseRequested = send(LiveConversationProtocol.event("response.create"))
        }
    }

    private fun receive(event: JsonObject) {
        val value = event.string("transcript").trim()
        when (event.string("type")) {
            "input_audio_buffer.speech_started" -> if (!held) {
                turnVersion++
                needsResponse = false
                interrupt(cancel = false)
                phase = Phase.Listening
            }
            "input_audio_buffer.speech_stopped" -> if (!held) phase = Phase.Thinking
            "input_audio_buffer.committed" -> if (!held) {
                val line = Line(user = true, item = event.string("item_id"), text = null)
                transcript.addLast(line)
                // No transcript in time (the gateway may not transcribe):
                // the lines after it don't wait on it any longer.
                scope.launch {
                    delay(TRANSCRIPT_WAIT_MS)
                    if (!ended && line.text == null) {
                        line.text = ""
                        flushTranscript()
                    }
                }
                needsResponse = true
                respondWhenReady()
            }
            "conversation.item.input_audio_transcription.completed",
            "conversation.item.input_audio_transcription.failed" -> {
                val item = event.string("item_id")
                val line = transcript.firstOrNull { it.user && it.text == null && it.item == item }
                    // Without an id the oldest one waiting.
                    ?: transcript.firstOrNull { it.user && it.text == null }.takeIf { item.isEmpty() }
                line?.text = value
                flushTranscript()
            }
            "response.created" -> {
                responseRequested = false
                responseActive = true
                // Held, or a later turn (speech, a typed message) came while it was asked for: not this one.
                val stale = held || requestedTurn != turnVersion
                discardAudio = stale
                if (stale) send(LiveConversationProtocol.event("response.cancel"))
                if (!stale) phase = Phase.Thinking
            }
            "response.output_audio.delta",
            "response.audio.delta" -> if (!discardAudio && !held) enqueueAudio(event)
            "response.output_audio_transcript.done",
            "response.audio_transcript.done" -> if (!discardAudio && !held) answer = value
            "response.output_audio.done",
            "response.audio.done" -> outputDone = true
            "response.done" -> {
                responseActive = false
                val response = event["response"] as? JsonObject
                if (response?.string("status") == "completed" && !held && !discardAudio) {
                    // Chat completion follows the response, independently of when the speaker drains.
                    val spoken = LiveConversationProtocol.spokenTranscript(response).ifBlank { answer }
                    answer = ""
                    if (spoken.isNotEmpty()) {
                        transcript.addLast(Line(user = false, item = null, text = spoken))
                        flushTranscript()
                    }
                    if (playing?.isActive == true) outputDone = true else finishPlayback()
                    runTools(response)
                } else if (!held && playing?.isActive != true) phase = Phase.Listening
                respondWhenReady()
            }
            "error" -> {
                val error = event["error"] as? JsonObject
                val code = error?.string("code")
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

    private fun runTools(response: JsonObject) {
        val calls = tools.completedCalls(response).filter { handledCalls.add(it.id) }
        if (calls.isEmpty()) return
        val version = turnVersion
        phase = Phase.Thinking
        toolCall = scope.launch {
            try {
                for (call in calls) {
                    val result = if (version == turnVersion && !held) tools.run(call) { version == turnVersion && !held && !ended }
                    else "The owner interrupted this request."
                    if (!send(LiveConversationProtocol.toolOutput(call.id, result))) return@launch
                }
                if (version == turnVersion) needsResponse = true
            } finally {
                toolCall = null
                if (!ended) respondWhenReady()
            }
        }
    }

    private fun startCommunicationAudio() {
        communicationMode = true
        AudioContext.liveCommunication = true
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.addOnCommunicationDeviceChangedListener(context.mainExecutor, communicationRouteChanged)
        audioManager.registerAudioDeviceCallback(routeChanges, Handler(Looper.getMainLooper()))
        updateCommunicationRoute()
    }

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
        val handsetOnly = devices.all {
            when (it.type) {
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> true
                else -> false
            }
        }
        val route = headset ?: devices.firstOrNull { handsetOnly && it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        if (route?.id == requestedRoute) return
        if (route != null && runCatching { audioManager.setCommunicationDevice(route) }.getOrDefault(false)) {
            requestedRoute = route.id
        } else if (requestedRoute != null) {
            audioManager.clearCommunicationDevice()
            requestedRoute = null
        }
    }

    private fun releaseCommunicationAudio() {
        if (!communicationMode) return
        communicationMode = false
        audioManager.removeOnCommunicationDeviceChangedListener(communicationRouteChanged)
        audioManager.unregisterAudioDeviceCallback(routeChanges)
        if (requestedRoute != null) {
            runCatching { audioManager.clearCommunicationDevice() }
            requestedRoute = null
        }
        runCatching { audioManager.mode = AudioManager.MODE_NORMAL }
        AudioContext.liveCommunication = false
    }

    private fun listen() {
        phase = Phase.Listening
        recording = scope.launch {
            recordingLock.withLock {
                val ws = socket ?: return@withLock
                record(ws)
            }
        }
    }

    @SuppressLint("MissingPermission") // The overlay checks RECORD_AUDIO before opening Live.
    private suspend fun record(ws: WebSocket) {
        try {
            startCommunicationAudio()
            withContext(Dispatchers.IO) {
                WakeWord.audio.hold().use {
                    val rate = LiveConversationProtocol.SAMPLE_RATE
                    val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                    check(minimum > 0)
                    val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, FRAME_BYTES * 4))
                    val session = mic.audioSessionId
                    val micRoute = AudioRouting.OnRoutingChangedListener {
                        Log.d("PrismLive", "Microphone audio device type: ${it.routedDevice?.type}")
                    }
                    var echo: AcousticEchoCanceler? = null
                    try {
                        check(mic.state == AudioRecord.STATE_INITIALIZED)
                        if (AcousticEchoCanceler.isAvailable()) {
                            echo = runCatching { AcousticEchoCanceler.create(session) }.getOrNull()
                            runCatching { echo?.setEnabled(true) }
                        }
                        if (echo == null) Log.w("PrismLive", "Pausing microphone input during playback: acoustic echo cancellation unavailable")
                        AudioContext.liveRecording(context, session, active = true)
                        mic.addOnRoutingChangedListener(micRoute, Handler(Looper.getMainLooper()))
                        mic.startRecording()
                        val bytes = ByteArray(FRAME_BYTES)
                        while (isActive) {
                            val count = mic.read(bytes, 0, bytes.size, AudioRecord.READ_NON_BLOCKING)
                            check(count >= 0)
                            if (count > 0) {
                                val encoded = Base64.encodeToString(bytes, 0, count, Base64.NO_WRAP)
                                val rms = pcmRms(bytes, 0, count)
                                withContext(Dispatchers.Main) {
                                    if (!held && !muted && socket === ws &&
                                        (!mayBeAudible() || runCatching { echo?.enabled == true }.getOrDefault(false))
                                    ) {
                                        level = (rms / 32768f * 5f).coerceIn(0f, 1f)
                                        if (phase != Phase.Speaking) audioLevel = rms
                                        send(LiveConversationProtocol.event("input_audio_buffer.append") { put("audio", encoded) })
                                    }
                                }
                            }
                            delay(20)
                        }
                    } finally {
                        mic.removeOnRoutingChangedListener(micRoute)
                        runCatching { mic.stop() }
                        echo?.release()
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

    private fun enqueueAudio(event: JsonObject) {
        val id = event.string("item_id")
        if (id.isEmpty()) return
        val bytes = runCatching { Base64.decode(event.string("delta"), Base64.DEFAULT) }.getOrNull() ?: return
        if (bytes.isEmpty()) return
        if (id != audioItem) {
            if (audioItem.isNotEmpty()) interrupt(cancel = false)
            discardAudio = false
            audioItem = id
            contentIndex = (event["content_index"] as? JsonPrimitive)?.intOrNull ?: 0
        }
        if (queuedBytes + bytes.size > MAX_AUDIO_BYTES) {
            end("Live audio fell behind. Try again.")
            return
        }
        audio.addLast(bytes)
        queuedBytes += bytes.size
        if (playing?.isActive == true) return
        playing = scope.launch {
            try {
                val rate = LiveConversationProtocol.SAMPLE_RATE
                val minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                check(minimum > 0)
                val player = AudioTrack.Builder().setAudioAttributes(VOICE_PLAYBACK)
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(maxOf(minimum, FRAME_BYTES * 2)).setTransferMode(AudioTrack.MODE_STREAM).build()
                if (player.state != AudioTrack.STATE_INITIALIZED) {
                    player.release()
                    error("Live audio track was not initialized")
                }
                track = player
                player.setPreferredDevice(audioManager.communicationDevice)
                player.play()
                phase = Phase.Speaking
                while (isActive) {
                    val next = audio.firstOrNull()
                    if (next != null) {
                        val count = player.write(next, offset, next.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                        check(count >= 0)
                        if (count > 0) audioLevel = pcmRms(next, offset, count)
                        writtenFrames += count / 2
                        offset += count
                        queuedBytes -= count
                        if (offset == next.size) {
                            audio.removeFirst()
                            offset = 0
                        }
                        if (count > 0) continue
                    } else if (outputDone && player.playbackHeadPosition >= writtenFrames) {
                        if (!responseActive) {
                            clearPlayback()
                            finishPlayback()
                            break
                        }
                    }
                    delay(10)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                end("Live couldn't play the response.")
            }
        }
    }

    private fun finishPlayback() {
        if (!held) phase = if (toolCall?.isActive == true) Phase.Thinking else Phase.Listening
    }

    private fun mayBeAudible(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (track?.let { it.playbackHeadPosition < writtenFrames } == true) {
            playbackEndedAt = now
            return true
        }
        return now < playbackEndedAt + ECHO_TAIL_MS || earcons.mayBeAudible(now, ECHO_TAIL_MS)
    }

    /** Passes on the lines whose turn it is; with [all], also past any still waiting (dropped). */
    private fun flushTranscript(all: Boolean = false) {
        while (transcript.isNotEmpty()) {
            val line = transcript.first()
            val text = line.text ?: if (all) "" else return
            transcript.removeFirst()
            if (text.isEmpty()) continue
            if (line.user) onUser(text) else onAnswer(text)
        }
    }

    private fun interrupt(cancel: Boolean) {
        if (cancel && responseActive) send(LiveConversationProtocol.event("response.cancel"))
        val item = audioItem
        val index = contentIndex
        val frames = track?.playbackHeadPosition?.coerceIn(0, writtenFrames) ?: 0
        playing?.cancel()
        clearPlayback()
        answer = ""
        discardAudio = true
        if (item.isNotEmpty()) send(LiveConversationProtocol.truncate(item, index, frames * 1000 / LiveConversationProtocol.SAMPLE_RATE))
    }

    private fun clearPlayback() {
        track?.let { player ->
            runCatching { player.pause(); player.flush() }
            player.release()
            playbackEndedAt = SystemClock.elapsedRealtime()
        }
        track = null
        audioLevel = 0f
        audio.clear()
        queuedBytes = 0
        offset = 0
        writtenFrames = 0
        audioItem = ""
        outputDone = false
    }

    private fun send(message: String): Boolean {
        val ws = socket ?: return false
        if (ws.queueSize() < MAX_AUDIO_BYTES && ws.send(message)) return true
        end("Live lost its connection. Try again.")
        return false
    }

    fun end(message: String? = null) {
        if (ended) return
        ended = true
        waiting?.cancel()
        // Gemini's end sounds only for a session that began (its start played).
        if (ready) if (message == null) earcons.liveEnd() else earcons.liveError()
        deadline?.cancel()
        recording?.cancel()
        playing?.cancel()
        toolCall?.cancel()
        clearPlayback()
        releaseCommunicationAudio()
        socket?.cancel()
        socket = null
        AssistFocus.release()
        flushTranscript(all = true)
        onEnd(message)
    }

    companion object {
        private val recordingLock = Mutex()
        private const val NO_GATEWAY = "Set up an HTTPS assistant gateway to go Live."
        private val VOICE_PLAYBACK = AudioAttributes.Builder()
            // Android routes signalling on the communication path in call mode.
            // A distinct usage keeps Live replies out of the call guard's voice playback signal.
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        /** Why Live can't start with these settings, or null. */
        fun setupProblem(context: Context): String? {
            val url = Settings.assistantUrl(context).trimEnd('/').removeSuffix("/v1").toHttpUrlOrNull()
            return if (url == null || !url.isHttps || Settings.assistantApiKey(context).isBlank()) NO_GATEWAY else null
        }

        /** How long the chat waits for what the owner said to be written down. */
        private const val TRANSCRIPT_WAIT_MS = 15_000L

        private const val FRAME_BYTES = 960
        private const val ECHO_TAIL_MS = 150L
        private const val MAX_AUDIO_BYTES = 1_000_000L
        /**
         * Waiting this long for an answer brings Gemini's waiting sounds; one
         * every [WAIT_PERIOD_MS]. (Gemini's own period is a server flag, its
         * value not in the app; these sounds are 4.6 to 4.9 s long.)
         */
        private const val WAIT_START_MS = 3_000L
        private const val WAIT_PERIOD_MS = 5_000L
        private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()

        /** How much of an attached text file goes to the model. */
        private const val MAX_FILE_CHARS = 20_000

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
