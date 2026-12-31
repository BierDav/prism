// GPT-Live over WebRTC: the gateway (CLIProxyAPI) relays one peer
// connection to ChatGPT's Live: the microphone as Opus, the camera as H.264
// constrained baseline (relayed as is, never transcoded), Live's voice back,
// and its events on the "oai-events" data channel. The session starts with
// one POST of the offer (/v1/live/sessions); there is no renegotiation, so
// the video sender is there from the start and the camera only sets its track.
//
// Fast to start: the answer is ChatGPT's ICE-lite media server, on public
// addresses, so the offer goes out with this phone's host candidates as soon
// as they are there: no STUN, no waiting for a gathering that, through the
// phone's VPN, took its full 3 s limit. The factory (WebRTC's threads, its
// audio device and audio processing) is made once per process, off the main
// thread, ahead of the first session ([prewarm]); a session's teardown runs
// off the main thread too (it blocks on WebRTC's threads for a while).
// What the owner said before the stream ran goes out first ([hear],
// LiveBacklog.kt).

package at.quickme.prism.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaRecorder
import android.os.SystemClock
import at.quickme.prism.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.prism.assistant.core.VoiceFilter
import at.quickme.prism.assistant.core.VoiceSound
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.webrtc.AudioTrack
import org.webrtc.AudioTrackSink
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.ExternalAudioProcessingFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStats
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoFrame
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule

/** One GPT-Live session. Its callbacks come on [scope] (Main). */
internal class LiveRtc(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onEvent: (JsonObject) -> Unit,
    private val onLost: (String) -> Unit,
    /**
     * The other side answered a check, or WebRTC took another way to it: what
     * was sent until `unsureMs` ago has arrived, unless there was a `gap` just
     * now: then nothing has since the last time.
     */
    private val onArrived: (gap: Boolean, unsureMs: Long) -> Unit,
    /** The camera failed or another app took it. */
    private val onCameraLost: (String) -> Unit = {},
    /** Gets Live's voice as it is played: mono samples and their rate (WebRTC's audio thread). */
    private val onVoice: (ShortArray, Int) -> Unit = { _, _ -> },
    /** Live's voice broke up; after the session's end, all that did ([LiveLoss.close]) and in how many gaps. */
    private val onGap: (gap: LiveLoss.Gap, ended: Int?) -> Unit = { _, _ -> },
) {
    /** The gateway or ChatGPT turned the session down: [code] and what it said. */
    class Refused(val code: Int, val body: String) : Exception("GPT-Live refused the session ($code)") {
        /** ChatGPT's voice limit: Live answers with gpt-realtime until it resets. */
        val usageLimited get() = code == 429 || "usage_limit" in body
        /** When the limit resets, in ms from now, if it said. */
        val resetsInMs: Long? get() = Regex("\"resets_in_seconds\"\\s*:\\s*(\\d+)").find(body)?.groupValues?.get(1)?.toLongOrNull()?.times(1000)
    }

    init {
        if (appContext == null) appContext = context.applicationContext
    }

    /** The microphone's level, in 16-bit sample units (0..32768), as it is sent. */
    @Volatile var micLevel = 0f
        internal set


    /** The shared factory, once [open] has it (made off the main thread). */
    private var factory: PeerConnectionFactory? = null

    // The wake word's recorder pauses while this one runs.
    private val wakeHold = at.quickme.prism.wake.WakeWord.audio.hold()
    private var peer: PeerConnection? = null
    private var channel: DataChannel? = null
    private var mic: AudioTrack? = null
    private var micSource: org.webrtc.AudioSource? = null
    private var voice: AudioTrack? = null
    private var video: RtpTransceiver? = null
    private var stats: Job? = null
    private val loss = LiveLoss { onGap(it, null) }
    private val gathered = CompletableDeferred<Unit>()
    private val opened = CompletableDeferred<Unit>()
    @Volatile private var closed = false

    private var capturer: CameraVideoCapturer? = null
    private var textures: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    /** The camera's track while it is on; previews follow it with [addPreview]. */
    var camera: VideoTrack? = null
        private set
    private val previews = mutableSetOf<VideoSink>()
    /** Live's voice as it is played: the chat's words go by it. */
    val sound = VoiceSound()
    private val listening = AudioTrackSink { data, bits, rate, channels, frames, _ ->
        if (bits != 16) return@AudioTrackSink
        sound.played(rms(data, frames * channels), SystemClock.elapsedRealtime())
        val samples = data.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
        onVoice(ShortArray(minOf(frames, samples.remaining() / channels)) { samples.get(it * channels) }, rate)
    }
    /** Live's voice level, in 16-bit sample units, as getStats last read it. */
    var voiceLevel = 0f
        private set
    /**
     * The network is gone: what is said now doesn't arrive. Noticed within
     * about a second, long before WebRTC gives up on it (17 s). Until the
     * other side answers again: after Wi-Fi was off, packets from Live came
     * back while nothing got through to it.
     */
    var gone = false
        private set
    /**
     * Whether the sender can carry H.264 (the gateway relays nothing else):
     * the camera button's. Known as the session is set up, before it has
     * connected, and the camera can start from then on.
     */
    var canSendVideo by mutableStateOf(false)
        private set

    /** Whether [canSendVideo] is known yet (the session's senders are made). */
    var videoKnown by mutableStateOf(false)
        private set

    /** The coroutine in [connect], cancelled by [close]. */
    private var connecting: Job? = null

    /**
     * Opens the session of [chat] with [session] (Live's settings) and returns ChatGPT's
     * session object. [close] cancels it: after a close it never touches the
     * peer connection again (disposed, it is freed native memory).
     */
    suspend fun connect(base: HttpUrl, key: String, chat: String, session: JsonObject): JsonObject {
        connecting = currentCoroutineContext()[Job]
        try {
            return open(base, key, chat, session)
        } finally {
            connecting = null
        }
    }

    /** Throws once [close] has run (a suspension resumed after it, e.g. a timeout). */
    private fun stillOpen() {
        if (closed) throw CancellationException("Live's session was closed")
    }

    private suspend fun open(base: HttpUrl, key: String, chat: String, session: JsonObject): JsonObject {
        stillOpen()
        val startedAt = android.os.SystemClock.elapsedRealtime()
        fun at() = android.os.SystemClock.elapsedRealtime() - startedAt
        // Its connection to the gateway opens meanwhile (DNS, TCP, TLS), for the POST below.
        warmGateway(base)
        // After the last session's teardown (on [closer] too): they share one
        // audio device, and its capture and what it reports are this one's from here.
        val shared = withContext(closer.asCoroutineDispatcher()) { shared() }
        stillOpen()
        val factory = shared.factory
        this.factory = factory
        current = this
        shared.adm.setMicrophoneMute(false)
        shared.adm.setSpeakerMute(false)
        // WebRTC's microphone is Live's: not another app's call (AudioContext).
        at.quickme.prism.AudioContext.liveWebRtcRecording(context, active = true)
        // No ICE servers: ChatGPT's media server is ICE-lite on public
        // addresses; it answers this phone's checks from wherever they come.
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            // Often: they say what has arrived when the network goes (onArrived).
            stableWritableConnectionPingIntervalMs = CHECK_MS
            // The way in use comes first whenever it is due: were it due each time, WebRTC
            // would never check the others, and drop mobile data, say, after 30 s.
            iceCheckIntervalStrongConnectivityMs = CHECK_MS / 2
        }
        val pc = factory.createPeerConnection(config, observer) ?: error("WebRTC could not create a peer connection")
        peer = pc
        val audioSource = factory.createAudioSource(MediaConstraints()).also { micSource = it }
        // Silent until liveReady says otherwise (muted or held: still silent).
        mic = factory.createAudioTrack("mic", audioSource).also {
            it.setEnabled(false)
            pc.addTransceiver(it, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV, listOf("live")))
        }
        // H.264 constrained baseline, packetization-mode 1, or no video at all.
        val h264 = shared.h264
        if (h264.isNotEmpty()) {
            video = pc.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("live")),
            ).also { it.setCodecPreferences(h264) }
            canSendVideo = true
        } else Log.w(TAG, "No H.264 constrained baseline encoder: Live without video")
        videoKnown = true
        channel = pc.createDataChannel("oai-events", DataChannel.Init().apply { ordered = true }).also {
            it.registerObserver(channelObserver(it))
        }

        val offer = pc.sdp<SessionDescription> { pc.createOffer(it, MediaConstraints()) }
        pc.sdp<Unit> { pc.setLocalDescription(it, offer) }
        // The relay takes the offer whole: no trickled candidates. Host
        // candidates only, so gathering ends at once.
        withTimeoutOrNull(GATHER_MS) { gathered.await() }
        stillOpen()
        val offered = at()
        val sdp = pc.localDescription?.description ?: offer.description
        val body = buildJsonObject {
            put("session", session)
            put("transport", buildJsonObject {
                put("type", "webrtc")
                put("sdp", sdp)
            })
        }
        val (code, text) = withContext(Dispatchers.IO) {
            http.newCall(
                Request.Builder()
                    .url(base.newBuilder().addPathSegments("v1/live/sessions").build())
                    .header("Authorization", "Bearer $key")
                    .header("OpenAI-Alpha", LiveConversationProtocol.LIVE_ALPHA)
                    .header(CHAT_HEADER, chat)
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute().use { it.code to it.body.string() }
        }
        stillOpen()
        val posted = at()
        if (code !in 200..299) throw Refused(code, text.take(2_000))
        val reply = Json.parseToJsonElement(text) as? JsonObject ?: throw Refused(code, "no session")
        val answer = (reply["transport"] as? JsonObject)?.let { (it["sdp"] as? kotlinx.serialization.json.JsonPrimitive)?.content }
            ?: throw Refused(code, "no answer SDP")
        pc.sdp<Unit> { pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }
        val open = withTimeoutOrNull(OPEN_MS) { opened.await() }
        stillOpen()
        if (open == null) error("Live's event channel didn't open")
        Log.i(TAG, "gpt-live session offerMs=$offered postMs=${posted - offered} openMs=${at() - posted} totalMs=${at()}")
        stats = scope.launch { readLevels() }
        return reply["session"] as? JsonObject ?: JsonObject(emptyMap())
    }

    /** Sends [message] (one client event) on the event channel; false once it is gone. */
    fun send(message: String): Boolean {
        val dc = channel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        return dc.send(DataChannel.Buffer(ByteBuffer.wrap(message.encodeToByteArray()), false))
    }

    /** Whether the microphone reaches Live (off while muted, held, or Prism's own voice speaks). */
    fun micEnabled(on: Boolean) {
        val hook = catchUp ?: return // not ready yet: nothing would keep a muted microphone out
        hook.open = on
        if (on) ending = false
        // The track stays on until nothing waits any more, whatever the microphone does.
        mic?.setEnabled(on || ending || waits())
        if (!on) micLevel = 0f
    }

    /** Whether WebRTC's microphone runs, as it does while its track is on; its frames are also the clock of what [backlog] sends. */
    val recording: Boolean get() = mic?.enabled() == true

    /**
     * Muted: Live still hears what was said until now, and that it has ended ([LiveCatchUp] turns the track off then).
     * [midTurn]: the owner said something that Live may wait to hear more of. The recorder runs until all that is
     * sent, and keeps the microphone from every other app.
     */
    fun mute(midTurn: Boolean) {
        catchUp?.ending = if (midTurn) LiveCatchUp.TURN_END else LiveCatchUp.NO_TURN
        catchUp?.open = false
        ending = mic?.enabled() == true
        micLevel = 0f
    }

    /** What Live got never arrived, and waits again. */
    fun hearAgain() {
        if (!waits()) return
        ending = catchUp?.open == false
        mic?.setEnabled(true)
    }

    private var catchUp: LiveCatchUp? = null
    private var backlog: LiveBacklog? = null
    /** Muted, and Live has yet to hear the silence that says so. */
    private var ending = false

    private fun waits() = (backlog?.size ?: 0) > 0

    /**
     * Live hears [backlog] first, sped up, then the microphone if it is [open].
     * [onTakeOver]: this session's microphone runs, and goes on where the
     * backlog ends. The backlog keeps what Live gets from then on. [filter]
     * goes on from what the recorder before this one gave it.
     */
    fun hear(backlog: LiveBacklog, open: Boolean, filter: VoiceFilter?, onTakeOver: () -> Unit) {
        lateinit var next: LiveCatchUp
        next = LiveCatchUp(
            backlog,
            onFirst = {
                scope.launch {
                    if (closed) return@launch
                    onTakeOver()
                    next.live = true
                }
            },
            onDone = {
                scope.launch {
                    if (closed) return@launch
                    if (catchUp !== next) return@launch
                    ending = false
                    micEnabled(next.open)
                }
            },
            filter = filter,
        )
        this.backlog = backlog
        catchUp = next
        capture = next
        ending = !open && waits()
        // The track last: muted, only the hook keeps the microphone out of it.
        micEnabled(open)
    }

    /** Whether Live's voice plays (off while held). */
    fun voiceEnabled(on: Boolean) {
        voice?.setEnabled(on)
    }

    /** Turns the camera on ([back]: the main camera) or off; false if it couldn't start. */
    fun camera(on: Boolean, back: Boolean = true): Boolean {
        if (closed) return false
        val factory = factory ?: return false
        val sender = video?.sender ?: return false
        if (!on) {
            sender.setTrack(null, false)
            stopCamera(wait = false)
            return true
        }
        if (capturer != null) return true
        // The last camera still closing (rapid off and on): this one waits for it.
        cameraStopped()
        val enumerator = Camera2Enumerator(context)
        val name = enumerator.deviceNames.firstOrNull { enumerator.isBackFacing(it) == back }
            ?: enumerator.deviceNames.firstOrNull() ?: return false
        val cam = enumerator.createCapturer(name, cameraEvents(++cameraGeneration)) ?: return false
        val helper = SurfaceTextureHelper.create("live-camera", egl.eglBaseContext)
        val src = factory.createVideoSource(false)
        return try {
            cam.initialize(helper, context, src.capturerObserver)
            cam.startCapture(CAMERA_WIDTH, CAMERA_HEIGHT, CAMERA_FPS)
            val track = factory.createVideoTrack("camera", src)
            previews.forEach(track::addSink)
            if (!sender.setTrack(track, false)) {
                previews.forEach(track::removeSink)
                track.dispose()
                error("the video sender took no track")
            }
            capturer = cam
            textures = helper
            source = src
            camera = track
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "Camera didn't start", e)
            runCatching { cam.dispose() }
            helper.dispose()
            src.dispose()
            false
        }
    }

    /** Which capture is current: a late callback of an earlier one changes nothing. */
    private var cameraGeneration = 0

    private fun cameraEvents(generation: Int) = object : CameraVideoCapturer.CameraEventsHandler {
        override fun onCameraError(error: String?) = lost("error: $error")
        override fun onCameraDisconnected() = lost("disconnected")
        override fun onCameraFreezed(error: String?) {}
        override fun onCameraOpening(cameraName: String?) {}
        override fun onFirstFrameAvailable() {}
        override fun onCameraClosed() {}
        private fun lost(reason: String) {
            scope.launch { if (!closed && capturer != null && generation == cameraGeneration) onCameraLost(reason) }
        }
    }

    /** Switches between the main and the front camera. */
    fun flipCamera() {
        capturer?.switchCamera(null)
    }

    fun addPreview(sink: VideoSink) {
        previews += sink
        camera?.addSink(sink)
    }

    fun removePreview(sink: VideoSink) {
        previews -= sink
        camera?.removeSink(sink)
    }

    /** The camera's next frame as an upright JPEG, for a task Live hands on; null with the camera off or no frame in time. */
    suspend fun snapshot(): ByteArray? {
        val track = camera ?: return null
        val shot = CompletableDeferred<ByteArray?>()
        val sink = VideoSink { frame -> if (!shot.isCompleted) shot.complete(runCatching { jpeg(frame) }.getOrNull()) }
        track.addSink(sink)
        return try {
            withTimeoutOrNull(SNAPSHOT_MS) { shot.await() }
        } finally {
            if (camera === track) track.removeSink(sink)
        }
    }

    /** [frame] as a JPEG, turned upright. Runs on the capture thread, while the frame is valid. */
    private fun jpeg(frame: VideoFrame): ByteArray {
        val i420 = frame.buffer.toI420() ?: error("no I420 frame")
        val bytes = try {
            val width = i420.width
            val height = i420.height
            val chromaWidth = (width + 1) / 2
            val chromaHeight = (height + 1) / 2
            val nv21 = ByteArray(width * height + 2 * chromaWidth * chromaHeight)
            val y = i420.dataY
            for (row in 0 until height) {
                y.position(row * i420.strideY)
                y.get(nv21, row * width, width)
            }
            val u = i420.dataU
            val v = i420.dataV
            var out = width * height
            for (row in 0 until chromaHeight) for (col in 0 until chromaWidth) {
                nv21[out++] = v.get(row * i420.strideV + col)
                nv21[out++] = u.get(row * i420.strideU + col)
            }
            val stream = java.io.ByteArrayOutputStream()
            android.graphics.YuvImage(nv21, android.graphics.ImageFormat.NV21, width, height, null)
                .compressToJpeg(android.graphics.Rect(0, 0, width, height), SNAPSHOT_QUALITY, stream)
            stream.toByteArray()
        } finally {
            i420.release()
        }
        if (frame.rotation == 0) return bytes
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return bytes
        val upright = android.graphics.Bitmap.createBitmap(
            bitmap, 0, 0, bitmap.width, bitmap.height,
            android.graphics.Matrix().apply { postRotate(frame.rotation.toFloat()) }, true,
        )
        return java.io.ByteArrayOutputStream().also { upright.compress(android.graphics.Bitmap.CompressFormat.JPEG, SNAPSHOT_QUALITY, it) }.toByteArray()
    }

    /**
     * Stops the camera: at once as far as the overlay is concerned (no track,
     * no previews), the capture itself on [cameraThread] unless [wait] (Camera2's
     * stopCapture blocks until the device has closed, a few hundred ms that
     * would freeze the overlay).
     */
    private fun stopCamera(wait: Boolean) {
        val cam = capturer ?: return cameraStopped()
        capturer = null
        val track = camera
        camera = null
        previews.forEach { track?.removeSink(it) }
        val src = source
        source = null
        val helper = textures
        textures = null
        val stop = cameraThread.submit {
            runCatching { cam.stopCapture() }
            cam.dispose()
            track?.dispose()
            src?.dispose()
            helper?.dispose()
        }
        stopping = stop
        if (wait) cameraStopped()
    }

    /** The camera's last stop, while it runs on [cameraThread]. */
    private var stopping: java.util.concurrent.Future<*>? = null

    /** Waits for the camera's last stop, if it is still under way. */
    private fun cameraStopped() {
        runCatching { stopping?.get() }
        stopping = null
    }

    /**
     * Ends the session. At once for everyone else: nothing more is sent, no
     * callback comes. The teardown itself (the camera's stop, the peer
     * connection's close, which waits on WebRTC's threads) runs on [closer].
     */
    fun close() {
        if (closed) return
        closed = true
        connecting?.cancel()
        connecting = null
        if (catchUp != null) capture = null
        catchUp = null
        if (stats != null) onGap(loss.close(), loss.gaps)
        stats?.cancel()
        // Until the teardown is through, silence goes out and Live's voice is off (these only set flags).
        val captured = current === this
        if (captured) {
            shared?.adm?.setMicrophoneMute(true)
            shared?.adm?.setSpeakerMute(true)
            current = null
        }
        val cam = capturer
        capturer = null
        val track = camera
        camera = null
        previews.forEach { track?.removeSink(it) }
        val src = source
        source = null
        val helper = textures
        textures = null
        video = null
        val spoken = voice
        voice = null
        val dc = channel
        channel = null
        val pc = peer
        peer = null
        val micTrack = mic
        mic = null
        val audio = micSource
        micSource = null
        closer.execute {
            // Every call into WebRTC waits on its threads: none of them on the main thread.
            micTrack?.setEnabled(false)
            // Before the peer connection goes: the camera's source and track are its factory's.
            runCatching { stopping?.get() }
            if (cam != null) {
                runCatching { cam.stopCapture() }
                cam.dispose()
                track?.dispose()
                src?.dispose()
                helper?.dispose()
            }
            dc?.unregisterObserver()
            dc?.close()
            runCatching { spoken?.removeSink(listening) }
            pc?.close()
            dc?.dispose()
            pc?.dispose()
            micTrack?.dispose()
            audio?.dispose()
            wakeHold.close()
            if (captured) at.quickme.prism.AudioContext.liveWebRtcRecording(context, active = false)
        }
    }

    /** Live's voice level and whether the network works, from WebRTC's stats, a few times a second. */
    private suspend fun readLevels() {
        var packets = 0L
        var packetAt = SystemClock.elapsedRealtime()
        var path = ""
        var answers = 0L
        var answeredAt = packetAt
        while (scope.isActive && !closed) {
            val pc = peer ?: return
            val stats = suspendCancellableCoroutine { cont -> pc.getStats { cont.resume(it.statsMap) } }
            fun number(stat: RTCStats?, name: String) = stat?.members?.get(name) as? Number
            val inbound = stats.values.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "audio" }
            voiceLevel = (number(inbound, "audioLevel")?.toFloat() ?: 0f) * 32768f
            // The report's own times are two clocks, which drift apart as the phone sleeps.
            val now = SystemClock.elapsedRealtime()
            fun count(name: String) = number(inbound, name)?.toLong() ?: 0L
            if (inbound != null && !closed) loss.read(now, LiveLoss.Counts(
                samples = count("totalSamplesReceived"), seconds = number(inbound, "totalSamplesDuration")?.toDouble() ?: 0.0,
                concealed = count("concealedSamples"), silent = count("silentConcealedSamples"),
                packets = count("packetsReceived"), lost = count("packetsLost"),
                jitterMs = ((number(inbound, "jitter")?.toDouble() ?: 0.0) * 1_000).toLong(),
            ))
            val received = number(inbound, "packetsReceived")?.toLong() ?: 0L
            if (received != packets) packetAt = now
            packets = received
            // The way the audio takes: WebRTC changes it, from Wi-Fi to mobile data, say.
            val way = stats.values.firstOrNull { it.type == "transport" }?.members?.get("selectedCandidatePairId") as? String ?: ""
            val pair = stats[way]
            val responses = number(pair, "responsesReceived")?.toLong() ?: 0L
            // Onto a way that works (WebRTC takes no other), off one that had stopped working.
            val switched = way.isNotEmpty() && path.isNotEmpty() && way != path && (gone || now - answeredAt > SWITCH_MS)
            if (switched || way == path && responses > answers) {
                val gap = gone || switched
                gone = false
                answeredAt = now
                onArrived(gap, ((number(pair, "currentRoundTripTime")?.toDouble() ?: 0.0) * 1000).toLong() + LEVEL_MS + SEND_MS)
            }
            if (way.isNotEmpty()) {
                if (way != path) Log.i(TAG, "gpt-live network=${stats[pair?.members?.get("localCandidateId")]?.members?.get("networkType")}")
                path = way
                answers = responses
            }
            // Live sends all the time, also while it says nothing. A few checks alone can get lost.
            if (now - packetAt > GONE_MS && now - answeredAt > GONE_MS) gone = true
            delay(LEVEL_MS)
        }
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
        }
        override fun onIceCandidate(candidate: IceCandidate?) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(channel: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
            (receiver?.track() as? AudioTrack)?.let {
                voice = it
                it.addSink(listening)
            }
        }
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState?) {
            when (state) {
                PeerConnection.PeerConnectionState.FAILED,
                PeerConnection.PeerConnectionState.CLOSED -> if (!closed) scope.launch { if (!closed) onLost("peer connection " + state.name.lowercase()) }
                else -> {}
            }
        }
    }

    private fun channelObserver(dc: DataChannel) = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {
            when (dc.state()) {
                DataChannel.State.OPEN -> opened.complete(Unit)
                DataChannel.State.CLOSED -> if (!closed) scope.launch { if (!closed) onLost("event channel closed") }
                else -> {}
            }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            val bytes = ByteArray(buffer.data.remaining()).also(buffer.data::get)
            val event = runCatching { Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject }.getOrNull() ?: return
            scope.launch { if (!closed) onEvent(event) }
        }
    }

    private suspend fun <T> PeerConnection.sdp(start: (SdpObserver) -> Unit): T = suspendCancellableCoroutine { cont ->
        stillOpen()
        start(object : SdpObserver {
            @Suppress("UNCHECKED_CAST")
            override fun onCreateSuccess(description: SessionDescription?) = cont.resume(description as T)
            @Suppress("UNCHECKED_CAST")
            override fun onSetSuccess() = cont.resume(Unit as T)
            override fun onCreateFailure(error: String?) = cont.resumeWithException(IllegalStateException("SDP: $error"))
            override fun onSetFailure(error: String?) = cont.resumeWithException(IllegalStateException("SDP: $error"))
        })
    }

    companion object {
        private const val TAG = "PrismLive"
        /** Host candidates only: gathering ends in a few ms; this is only a bound. */
        private const val GATHER_MS = 500L
        private const val OPEN_MS = 10_000L
        private const val LEVEL_MS = 100L
        /** How often WebRTC checks the connection; by itself, only every 2.5 s. */
        private const val CHECK_MS = 250
        /** What the microphone heard is on its way within this time. */
        private const val SEND_MS = 100L
        /** Nothing from the other side for this long: the network is gone. */
        private const val GONE_MS = 1_000L
        /** The way the audio took hasn't answered for this long as WebRTC leaves it: it had stopped working. */
        private const val SWITCH_MS = 600L
        private const val CAMERA_WIDTH = 1280
        private const val CAMERA_HEIGHT = 720
        private const val CAMERA_FPS = 24
        private const val SNAPSHOT_MS = 1_500L
        private const val SNAPSHOT_QUALITY = 85

        /** The one EGL context the camera, its encoder and the previews share. */
        val egl: EglBase by lazy {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appContext!!).createInitializationOptions(),
            )
            EglBase.create()
        }
        @Volatile private var appContext: Context? = null

        /** The session the shared audio device records and plays for. */
        @Volatile private var current: LiveRtc? = null

        /** What takes the microphone's place in WebRTC's capture (its audio thread); one session runs at a time. */
        @Volatile private var capture: LiveCatchUp? = null

        /**
         * WebRTC's usual audio processing, and after it [capture]. One for
         * all sessions: natively it is a singleton, which destroying leaves
         * dangling.
         */
        private val processing by lazy {
            ExternalAudioProcessingFactory().apply {
                setCapturePostProcessing(object : ExternalAudioProcessingFactory.AudioProcessing {
                    override fun initialize(sampleRateHz: Int, numChannels: Int) {}
                    override fun reset(newRate: Int) {}
                    override fun process(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
                        capture?.process(buffer.order(ByteOrder.nativeOrder()).asFloatBuffer(), numFrames)
                    }
                })
            }
        }

        /** What one process needs for every session: made once, kept. */
        private class Shared(context: Context) {
            init {
                // Loads WebRTC's library: [processing] is native from its constructor on.
                egl
            }
            val adm: JavaAudioDeviceModule = JavaAudioDeviceModule.builder(context)
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setUseHardwareAcousticEchoCanceler(true)
                    .setUseHardwareNoiseSuppressor(true)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setSamplesReadyCallback { samples -> current?.micLevel = rms(samples.data) }
                    .createAudioDeviceModule()
            val factory: PeerConnectionFactory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(adm)
                .setAudioProcessingFactory(processing)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                .createPeerConnectionFactory()
            /** The video GPT-Live can take from this phone: H.264 constrained baseline, packetization-mode 1. */
            val h264 = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs.filter {
                it.name.equals("H264", ignoreCase = true) &&
                    it.parameters["packetization-mode"] == "1" &&
                    it.parameters["profile-level-id"].orEmpty().lowercase().startsWith("42e0")
            }
        }

        @Volatile private var shared: Shared? = null

        /** Whether this phone can send GPT-Live video, as far as is known (WebRTC loaded: [prewarm]). */
        val mayHaveVideo: Boolean get() = shared?.h264?.isNotEmpty() ?: true

        /** The shared factory; makes it the first time (blocks: off the main thread). */
        @Synchronized
        private fun shared(): Shared = shared ?: Shared(appContext!!).also { shared = it }

        /**
         * Loads WebRTC and makes the factory ahead of the first session, off
         * the main thread: Live's tap then only opens a peer connection.
         */
        fun prewarm(context: Context) {
            if (appContext == null) appContext = context.applicationContext
            if (shared != null) return
            closer.execute { runCatching { shared() }.onFailure { Log.w(TAG, "WebRTC didn't load", it) } }
        }

        /**
         * Opens the connection to the gateway (DNS, TCP, TLS) for the session's
         * POST, ahead of it: Live's button pressed, its session soon asked for.
         */
        fun warmGateway(base: HttpUrl) {
            if (http.connectionPool.connectionCount() > 0) return
            http.newCall(Request.Builder().url(base.newBuilder().addPathSegments("v1/live/sessions").build()).head().build())
                .enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {}
                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) = response.close()
                })
        }

        private val http = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()

        /** Where cameras stop, off the main thread; one at a time, in order. */
        private val cameraThread = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "live-camera-stop") }

        /** Where WebRTC is made and sessions are torn down, off the main thread; in order. */
        private val closer = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "live-rtc") }

        private fun rms(pcm: ByteBuffer, samples: Int): Float {
            val from = pcm.order(ByteOrder.nativeOrder()).asShortBuffer()
            val count = minOf(samples, from.remaining())
            var energy = 0.0
            for (i in 0 until count) from.get(i).toDouble().let { energy += it * it }
            return kotlin.math.sqrt(energy / maxOf(1, count)).toFloat()
        }

        private fun rms(pcm: ByteArray): Float {
            var energy = 0.0
            var i = 0
            while (i + 1 < pcm.size) {
                val sample = ((pcm[i].toInt() and 255) or (pcm[i + 1].toInt() shl 8)).toShort().toDouble()
                energy += sample * sample
                i += 2
            }
            return kotlin.math.sqrt(energy / maxOf(1, pcm.size / 2)).toFloat()
        }
    }
}
