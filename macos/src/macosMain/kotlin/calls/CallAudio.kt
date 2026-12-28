// The call through this Mac's speakers and microphone, with macOS's voice
// processing, which cancels the echo.

package at.quickme.prism.mac.calls

import at.quickme.prism.mac.Problem
import at.quickme.prism.mac.SerialQueue
import at.quickme.prism.mac.orThrow
import at.quickme.prism.mac.text
import at.quickme.prism.mac.uptimeMillis
import at.quickme.prism.mac.withLock
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AVFAudio.AVAudioConverter
import platform.AVFAudio.AVAudioConverterInputStatus_HaveData
import platform.AVFAudio.AVAudioConverterInputStatus_NoDataNow
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatFloat32
import platform.AVFAudio.AVAudioPCMFormatInt16
import platform.AVFAudio.AVAudioPlayerNode
import platform.AVFAudio.AVAudioSinkNode
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVAuthorizationStatusNotDetermined
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.authorizationStatusForMediaType
import platform.AVFoundation.requestAccessForMediaType
import platform.AudioToolbox.AudioUnitGetProperty
import platform.AudioToolbox.kAudioOutputUnitProperty_CurrentDevice
import platform.AudioToolbox.kAudioUnitScope_Global
import platform.CoreAudio.AudioObjectGetPropertyData
import platform.CoreAudio.AudioObjectPropertyAddress
import platform.CoreAudio.kAudioHardwarePropertyDefaultInputDevice
import platform.CoreAudio.kAudioObjectPropertyElementMain
import platform.CoreAudio.kAudioObjectPropertyName
import platform.CoreAudio.kAudioObjectPropertyScopeGlobal
import platform.CoreAudio.kAudioObjectSystemObject
import platform.CoreFoundation.CFStringRefVar
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSLock
import platform.posix.memcpy
import kotlin.coroutines.resume
import kotlin.math.abs

private const val RATE = 16_000.0

/** 5 ms. */
private const val FADE = 80
private const val MAX_RESTARTS = 6

/** @param send gets 20 ms of the microphone at a time, as [CallProtocol.PCM_BYTES] of PCM */
class CallAudio(private val send: (ByteArray) -> Unit) {
    /** @property outputLatency of the device itself, in ms, like [inputLatency] */
    class Stats(
        val frames: JitterBuffer.Counters, val receivedPeak: Int, val sent: Int, val sentPeak: Int, val queued: Int, val target: Int,
        val outputLatency: Int, val inputLatency: Int,
    )

    /** The microphone stopped and the audio started over. Runs on the microphone's queue. */
    var onRestart: (what: String, hasEchoCancellation: Boolean) -> Unit = { _, _ -> }

    private val wire = AVAudioFormat(commonFormat = AVAudioPCMFormatInt16, sampleRate = RATE, channels = 1u, interleaved = true)
    private val playFormat = AVAudioFormat(commonFormat = AVAudioPCMFormatFloat32, sampleRate = RATE, channels = 1u, interleaved = false)

    /** The engine is built and watched here, and the microphone's samples leave the audio thread for it. */
    private val microphone = SerialQueue("at.quickme.prism.calls.mic")
    private var converter: AVAudioConverter? = null
    private var microphoneFormat: AVAudioFormat? = null
    private var pending = ByteArray(0)
    private var restarts = 0
    private var isWatching = false

    // The rest is used from several threads, under the lock.
    private val lock = NSLock()
    private var engine: AVAudioEngine? = null
    private var player: AVAudioPlayerNode? = null

    /** Counts the engines: what an old player still finishes doesn't count. */
    private var generation = 0
    private var isRunning = false
    private var lastInput = 0L
    private val buffer = JitterBuffer<FloatArray>()
    private var lastFrame = FloatArray(0)
    private var isMutedNow = false
    private var receivedTotal = 0
    private var playedTotal = 0
    private var receivedPeak = 0
    private var sent = 0
    private var sentPeak = 0
    private var outputLatency = 0
    private var inputLatency = 0

    var isMuted: Boolean
        get() = lock.withLock { isMutedNow }
        set(value) = lock.withLock { isMutedNow = value }

    /** Doesn't ask the engine, whose answers wait for coreaudiod, which can hang. */
    fun takeStats(): Stats = lock.withLock {
        Stats(buffer.takeCounters(), receivedPeak, sent, sentPeak, buffer.queued, buffer.target, outputLatency, inputLatency).also {
            receivedPeak = 0
            sent = 0
            sentPeak = 0
        }
    }

    /** The output runs no frame, for example because a Bluetooth headset is busy with another device. */
    val isOutputStalled: Boolean get() = lock.withLock { receivedTotal >= 25 && playedTotal == 0 }

    /** Blocks until the audio runs. */
    fun start() {
        microphone.sync { build(hasVoiceProcessing = true) }
        microphone.async {
            isWatching = true
            watch()
        }
    }

    /** The one that is being built stops too. */
    fun stop() = microphone.sync {
        isWatching = false
        onRestart = { _, _ -> }
        stopEngine()
    }

    private fun stopEngine() {
        val (engine, player) = lock.withLock {
            isRunning = false
            // The engine owns a sink whose callback holds this CallAudio.
            val previous = engine to player
            engine = null
            player = null
            previous
        }
        player?.stop()
        engine?.stop()
    }

    private fun build(hasVoiceProcessing: Boolean) {
        val engine = AVAudioEngine()
        val player = AVAudioPlayerNode()
        // Made after voice processing, these two fail to initialize (-10875).
        val output = engine.outputNode
        val mixer = engine.mainMixerNode
        val input = engine.inputNode
        if (hasVoiceProcessing) orThrow { input.setVoiceProcessingEnabled(true, it) }
        engine.attachNode(player)
        engine.connect(player, to = mixer, format = playFormat)
        // Voice processing gives a channel per microphone. The first is the processed voice.
        val format = input.outputFormatForBus(0u)
        if (format.commonFormat != AVAudioPCMFormatFloat32 || format.interleaved) throw Problem("the microphone has the format $format")
        val mono = AVAudioFormat(standardFormatWithSampleRate = format.sampleRate(), channels = 1u)
        // A tap would hand over 100 ms at a time, and all of that is delay.
        val sink = AVAudioSinkNode(receiverBlock = { _, count, buffers ->
            val data = buffers?.pointed?.mBuffers?.get(0)?.mData
            if (data != null && count > 0u) {
                val samples = FloatArray(count.toInt())
                samples.usePinned { memcpy(it.addressOf(0), data, count.toULong() * sizeOf<FloatVar>().toULong()) }
                microphone.async { captured(samples) }
            }
            0
        })
        engine.attachNode(sink)
        engine.connect(input, to = sink, format = format)
        engine.prepare()
        orThrow { engine.startAndReturnError(it) }
        player.play()
        converter = AVAudioConverter(fromFormat = mono, toFormat = wire)
        microphoneFormat = mono
        pending = ByteArray(0)
        val latencies = listOf(output.presentationLatency, input.presentationLatency).map { (it * 1000).toInt() }
        lock.withLock {
            this.engine = engine
            this.player = player
            generation++
            buffer.restart()
            lastInput = uptimeMillis()
            outputLatency = latencies[0]
            inputLatency = latencies[1]
            isRunning = true
        }
    }

    /**
     * macOS's voice processing sometimes starts without running, or stops, and then the speakers are
     * silent too. A new engine usually helps. The third one goes without voice processing.
     */
    private fun watch() {
        if (!isWatching) return
        val isStalled = lock.withLock { isRunning && uptimeMillis() - lastInput > 600 }
        if (isStalled && restarts < MAX_RESTARTS) restart()
        microphone.after(250, ::watch)
    }

    private fun restart() {
        val hasVoiceProcessing = ++restarts < 3
        stopEngine()
        try {
            build(hasVoiceProcessing)
            onRestart("the microphone stopped; started the audio over" + if (hasVoiceProcessing) "" else " without echo cancellation", hasVoiceProcessing)
        } catch (e: Problem) {
            // Tried again when it next looks stalled.
            lock.withLock {
                isRunning = true
                lastInput = uptimeMillis()
            }
            onRestart("the microphone stopped, and the audio didn't start over: ${e.text}", hasVoiceProcessing)
        }
    }

    // --- To the phone ---

    private fun captured(samples: FloatArray) {
        val converter = converter ?: return
        val format = microphoneFormat ?: return
        lock.withLock { lastInput = uptimeMillis() }
        val input = pcmBuffer(samples, format)
        val output = AVAudioPCMBuffer(pCMFormat = wire, frameCapacity = (samples.size * RATE / format.sampleRate()).toUInt() + 32u)
        var isGiven = false
        converter.convertToBuffer(output, error = null) { _, status ->
            status!!.pointed.value = if (isGiven) AVAudioConverterInputStatus_NoDataNow else AVAudioConverterInputStatus_HaveData
            if (isGiven) null else input.also { isGiven = true }
        }
        val count = output.frameLength.toInt()
        val converted = output.int16ChannelData?.get(0) ?: return
        if (count == 0) return
        val bytes = ByteArray(2 * count)
        bytes.usePinned { memcpy(it.addressOf(0), converted, bytes.size.convert()) }
        pending += bytes
        val whole = pending.size / CallProtocol.PCM_BYTES
        val isMuted = lock.withLock {
            if (!isRunning) return@withLock null
            sent += whole
            if (!isMutedNow) sentPeak = maxOf(sentPeak, peak(bytes))
            isMutedNow
        } ?: return
        repeat(whole) { i ->
            val at = i * CallProtocol.PCM_BYTES
            send(if (isMuted) ByteArray(CallProtocol.PCM_BYTES) else pending.copyOfRange(at, at + CallProtocol.PCM_BYTES))
        }
        pending = pending.copyOfRange(whole * CallProtocol.PCM_BYTES, pending.size)
    }

    // --- From the phone ---

    fun play(pcm: ByteArray) {
        val frame = FloatArray(pcm.size / 2) { pcm.sample(it) / 32768f }
        if (frame.isEmpty()) return
        val peak = peak(pcm)
        var generation = 0
        var player: AVAudioPlayerNode? = null
        val release = lock.withLock {
            if (!isRunning) return@withLock null
            receivedTotal++
            receivedPeak = maxOf(receivedPeak, peak)
            generation = this.generation
            player = this.player
            buffer.offer(frame)?.also { lastFrame = it.frames.last() }
        } ?: return
        release.frames.forEachIndexed { index, samples ->
            if (index == 0 && release.fadesIn) for (i in 0 until minOf(FADE, samples.size)) samples[i] *= i / FADE.toFloat()
            player?.scheduleBuffer(pcmBuffer(samples, playFormat)) { played(generation) }
        }
    }

    /** At a gap the last frame plays once more and fades out, which hides short ones. */
    private fun played(generation: Int) {
        val (player, last) = lock.withLock {
            if (generation != this.generation) return@withLock null
            playedTotal++
            if (buffer.played() && isRunning) player to lastFrame else null
        } ?: return
        val faded = FloatArray(last.size) { last[it] * 0.6f * (1 - it / last.size.toFloat()) }
        player?.scheduleBuffer(pcmBuffer(faded, playFormat), completionHandler = null)
    }

    private fun pcmBuffer(samples: FloatArray, format: AVAudioFormat): AVAudioPCMBuffer {
        val buffer = AVAudioPCMBuffer(pCMFormat = format, frameCapacity = samples.size.toUInt())
        buffer.frameLength = samples.size.toUInt()
        val channel: CPointer<FloatVar> = buffer.floatChannelData!![0]!!
        samples.usePinned { memcpy(channel, it.addressOf(0), samples.size.toULong() * sizeOf<FloatVar>().toULong()) }
        return buffer
    }

    private fun peak(pcm: ByteArray): Int = (0 until pcm.size / 2).maxOfOrNull { abs(pcm.sample(it)) } ?: 0

    // --- The devices ---

    val outputName: String get() = memScoped {
        val unit = lock.withLock { engine }?.outputNode?.audioUnit ?: return "?"
        val device = alloc<UIntVar>()
        val size = alloc<UIntVar> { value = sizeOf<UIntVar>().toUInt() }
        val status = AudioUnitGetProperty(unit, kAudioOutputUnitProperty_CurrentDevice, kAudioUnitScope_Global, 0u, device.ptr, size.ptr)
        if (status == 0) deviceName(device.value) else "?"
    }

    /** With voice processing, the engine records from the system's default. */
    val inputName: String get() = memScoped {
        val device = alloc<UIntVar>()
        val size = alloc<UIntVar> { value = sizeOf<UIntVar>().toUInt() }
        val address = address(kAudioHardwarePropertyDefaultInputDevice)
        AudioObjectGetPropertyData(kAudioObjectSystemObject.toUInt(), address.ptr, 0u, null, size.ptr, device.ptr)
        deviceName(device.value)
    }

    private fun deviceName(device: UInt): String = memScoped {
        val name = alloc<CFStringRefVar>()
        val size = alloc<UIntVar> { value = sizeOf<CFStringRefVar>().toUInt() }
        val status = AudioObjectGetPropertyData(device, address(kAudioObjectPropertyName).ptr, 0u, null, size.ptr, name.ptr)
        (if (status == 0) CFBridgingRelease(name.value) as? String else null) ?: "device $device"
    }

    private fun kotlinx.cinterop.MemScope.address(property: UInt): AudioObjectPropertyAddress = alloc {
        mSelector = property
        mScope = kAudioObjectPropertyScopeGlobal
        mElement = kAudioObjectPropertyElementMain
    }

    companion object {
        /** Asks the owner the first time. */
        suspend fun isMicrophoneAllowed(): Boolean = when (AVCaptureDevice.authorizationStatusForMediaType(AVMediaTypeAudio)) {
            AVAuthorizationStatusAuthorized -> true
            AVAuthorizationStatusNotDetermined -> suspendCancellableCoroutine { waiting ->
                AVCaptureDevice.requestAccessForMediaType(AVMediaTypeAudio) { waiting.resume(it) }
            }
            else -> false
        }
    }
}
