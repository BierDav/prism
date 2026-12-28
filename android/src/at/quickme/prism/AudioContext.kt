// The phone's calls and audio as the assistant needs to know them, kept
// current for the whole process: whether the owner is on a call and where
// they hear it, whether one rings, whether the call is on the Mac, and where
// Prism's own sound goes. It follows
//
// - the call state: the PHONE_STATE broadcast (every SIM; a TelephonyCallback
//   sees one), and TelecomManager.isInCall, which knows VoIP apps' own
//   (self-managed) calls too;
// - the audio mode (addOnModeChangedListener): in call, in communication,
//   ringtone, call screening, call redirect (the Mac's bridge, Calls.kt);
// - the communication device (its listener): earpiece, speaker, a headset, a
//   watch or a car, told apart by their Bluetooth class;
// - whether some app plays or records a voice-communication stream, which is
//   what tells a VoIP call from a mode an app forgot to reset;
// - VoIP apps' call notifications (PrismNotificationListener), for their names;
// - Prism's own output (USAGE_ASSISTANT's devices, the device callback, and
//   ACTION_AUDIO_BECOMING_NOISY).
//
// What it all means is core/AudioState.kt's, tested on a JVM. The call state
// takes READ_PHONE_STATE and the Bluetooth class BLUETOOTH_CONNECT, both of
// which the Device Owner grants itself (Dpc.setUp); without them the state
// knows less, never more.

package at.quickme.prism

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import at.quickme.prism.assistant.core.CallDump
import at.quickme.prism.assistant.core.CallTalk
import at.quickme.prism.assistant.core.Ear
import at.quickme.prism.assistant.core.FocusDump
import at.quickme.prism.assistant.core.LineState
import at.quickme.prism.core.AudioInputs
import at.quickme.prism.core.AudioOut
import at.quickme.prism.core.AudioState
import at.quickme.prism.core.CallNotice
import at.quickme.prism.shell.Shell
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object AudioContext {
    private const val TAG = "PrismAudio"
    private const val STREAM_RELEASE_MS = 500L

    /** What Prism's own sound is: the assistant's earcons, and the attributes it takes audio focus with. */
    val ASSISTANT: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    /** A short signal over whatever plays, at the media's volume. */
    val ASSISTANT_SIGNAL: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /**
     * A signal for the owner alone while a call is on: Android plays it where
     * the call is heard, at the call's volume, never into its uplink.
     */
    val CALL_SIGNAL: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    // Audio service snapshots can still contain released streams. Long.MAX_VALUE means active.
    @Volatile private var liveRecordings = emptyMap<Int, Long>()
    /** Serializes changes to [liveRecordings]; not this object's lock, which [start] holds through calls into Android. */
    private val recordingsLock = Any()
    @Volatile internal var liveCommunication = false
    /**
     * Live's own call is in Telecom (assistant/LiveTelecom.kt): Telecom's
     * isInCall then counts it, so only a managed call (the phone's) is
     * another call.
     */
    @Volatile internal var liveTelecomCall = false

    /**
     * Until when GPT-Live's WebRTC records (Long.MAX_VALUE while it does): one
     * voice recording whose session this app doesn't learn, counted as Live's.
     */
    @Volatile private var webRtcRecordingUntil = 0L

    /** GPT-Live's WebRTC microphone starts or stops. Any thread. */
    internal fun liveWebRtcRecording(c: Context, active: Boolean) {
        webRtcRecordingUntil = if (active) Long.MAX_VALUE else SystemClock.uptimeMillis() + STREAM_RELEASE_MS
        if (!active) worker.postDelayed({ refresh(c.applicationContext) }, STREAM_RELEASE_MS)
    }

    /** One of Live's recorders ([session]) starts or stops; two overlap while one takes over from the other. Any thread. */
    internal fun liveRecording(c: Context, session: Int, active: Boolean) {
        val now = SystemClock.uptimeMillis()
        val until = if (active) Long.MAX_VALUE else now + STREAM_RELEASE_MS
        synchronized(recordingsLock) { liveRecordings = liveRecordings.filterValues { it > now } + (session to until) }
        if (!active) worker.postDelayed({ refresh(c.applicationContext) }, STREAM_RELEASE_MS)
    }

    private val current = MutableStateFlow(AudioState())

    /** The state as last seen; [now] reads it fresh. */
    val state: StateFlow<AudioState> = current.asStateFlow()

    private var app: Context? = null // guarded by this
    private var phoneStateFollowed = false // guarded by this
    /**
     * Where Android's audio and call callbacks come and the state is read
     * again: never the main thread. While Live's call switches the audio mode,
     * AudioService holds its locks for up to a second, and every one of these
     * reads (getMode, getCommunicationDevice) waits for them: on the main
     * thread that froze the overlay mid-animation.
     */
    private val worker: Handler by lazy { Handler(HandlerThread("prism-audio-context").apply { start() }.looper) }
    private val onWorker = java.util.concurrent.Executor { worker.post(it) }
    /** A refresh is posted and hasn't run yet: a burst of callbacks reads the state once. */
    private val refreshPosted = java.util.concurrent.atomic.AtomicBoolean(false)

    /** VoIP apps' call notifications by their key, from PrismNotificationListener. */
    private val notices = LinkedHashMap<String, CallNotice>() // guarded by notices

    /**
     * The state as last seen, kept current by Android's callbacks, without
     * asking Android again: for the main thread. Before [start], [now].
     */
    @JvmStatic
    fun latest(c: Context): AudioState = if (synchronized(this) { app != null }) current.value else now(c)

    /** The state now, read fresh from Android (and kept for [state]). Any thread, but it can block (see [worker]). */
    @JvmStatic
    fun now(c: Context): AudioState {
        start(c)
        return refresh(c.applicationContext)
    }

    /**
     * Starts following the calls and the audio; once per process, again for
     * the call state once READ_PHONE_STATE is granted.
     */
    @JvmStatic
    @Synchronized
    fun start(c: Context) {
        val a = c.applicationContext
        if (app == null) {
            app = a
            val audio = a.getSystemService(AudioManager::class.java)
            audio.addOnModeChangedListener(onWorker) { refreshSoon(a) }
            audio.addOnCommunicationDeviceChangedListener(onWorker) { refreshSoon(a) }
            audio.registerAudioDeviceCallback(object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) { refreshSoon(a) }
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) { refreshSoon(a) }
            }, worker)
            audio.registerAudioPlaybackCallback(object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) { refreshSoon(a) }
            }, worker)
            audio.registerAudioRecordingCallback(object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) { refreshSoon(a) }
            }, worker)
            a.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { refreshSoon(a) }
            }, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), null, worker, Context.RECEIVER_EXPORTED)
        }
        if (!phoneStateFollowed && a.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            phoneStateFollowed = true
            a.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { refreshSoon(a) }
            }, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED), null, worker, Context.RECEIVER_EXPORTED)
        }
    }

    /** The notification under [key] is a call app's call notification ([notice]), or isn't (null: not a call, or gone). */
    internal fun notice(c: Context, key: String, notice: CallNotice?) {
        val changed = synchronized(notices) {
            if (notice == null) notices.remove(key) != null else notices.put(key, notice) != notice
        }
        if (changed) refreshSoon(c.applicationContext)
    }

    /** The notification listener disconnected: what it saw is no longer known. */
    internal fun forgetNotices(c: Context) {
        synchronized(notices) { notices.clear() }
        refreshSoon(c.applicationContext)
    }

    /** Reads the state again on [worker], once for a burst of callbacks. */
    private fun refreshSoon(a: Context) {
        if (refreshPosted.compareAndSet(false, true)) worker.post {
            refreshPosted.set(false)
            refresh(a)
        }
    }

    private fun refresh(a: Context): AudioState {
        val next = try {
            AudioState.of(inputs(a))
        } catch (e: RuntimeException) {
            Log.w(TAG, "reading the audio state: $e")
            current.value
        }
        val was = current.value
        current.value = next
        if (next.call != was.call || next.where != was.where) Log.i(TAG, "call: ${next.call} ${next.where ?: ""} ${next.app ?: ""}".trim())
        return next
    }

    private fun inputs(a: Context): AudioInputs {
        val audio = a.getSystemService(AudioManager::class.java)
        val foreignPlayback = audio.activePlaybackConfigurations.any {
            it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
        }
        val recordings = audio.activeRecordingConfigurations.filter {
            it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION
        }
        // Read after Android's list: a recorder of Live's own is known here before
        // it starts, so one that is in the list is never taken for another app's.
        val now = SystemClock.uptimeMillis()
        val ownRecordings = liveRecordings.filterValues { it > now }
        val webRtc = if (webRtcRecordingUntil > now) 1 else 0
        val foreignRecording = recordings.count { it.clientAudioSessionId > 0 && it.clientAudioSessionId !in ownRecordings } > webRtc ||
            recordings.size > ownRecordings.size + webRtc
        val notice = synchronized(notices) { notices.values.lastOrNull { it.incoming } ?: notices.values.lastOrNull() }
        val telecomInCall = telecomInCall(a)
        return AudioInputs(
            callState = callState(a).let {
                // TelephonyManager's call state counts every ConnectionService's
                // call, Live's own too: while that is up, off hook is a phone
                // call only when Telecom has a managed (a SIM's) call.
                if (liveTelecomCall && it == AudioState.CALL_STATE_OFFHOOK && !telecomInCall) AudioState.CALL_STATE_IDLE else it
            },
            telecomInCall = telecomInCall,
            mode = audio.mode,
            communicationDevice = audio.communicationDevice?.let { kind(a, it) },
            voiceStreamActive = foreignPlayback || foreignRecording,
            liveCommunication = liveCommunication,
            foreignVoiceRecording = foreignRecording,
            callNotification = notice,
            assistantOut = assistantOut(a, audio),
        )
    }

    @Suppress("DEPRECATION") // getCallState covers every SIM; the per-subscription one only its own
    private fun callState(a: Context): Int {
        if (a.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return AudioState.CALL_STATE_IDLE
        return try {
            a.getSystemService(TelephonyManager::class.java)?.callState ?: AudioState.CALL_STATE_IDLE
        } catch (e: SecurityException) {
            AudioState.CALL_STATE_IDLE
        }
    }

    @SuppressLint("MissingPermission")
    private fun telecomInCall(a: Context): Boolean = try {
        val telecom = a.getSystemService(TelecomManager::class.java)
        // Another VoIP app's call beside Live's still shows in its voice
        // streams and call notification (AudioState.of).
        if (liveTelecomCall) telecom?.isInManagedCall == true else telecom?.isInCall == true
    } catch (e: SecurityException) {
        false
    }

    /**
     * What the phone's line does now. The audio mode is a call's from its
     * connecting on; Telecom and the call state have it only once it dials.
     * Any thread, but it can block (see [worker]).
     */
    internal fun line(c: Context): LineState {
        val a = c.applicationContext
        if (!now(a).busy) return LineState.Idle
        // Not allowed to read the call state: the audio mode is all there is.
        val blind = a.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED
        return if (blind || telecomInCall(a) || callState(a) != AudioState.CALL_STATE_IDLE) LineState.Calling else LineState.Connecting
    }

    /** Who has the audio focus, and who took it; null without Prism's shell. Blocks; not on the main thread. */
    internal fun focus(): FocusDump? = dump("audio")?.let(FocusDump::parse)

    /** Whether the owner's calls are talked on. Blocks; not on the main thread. */
    internal fun callTalk(c: Context): CallTalk = dump("telecom")?.let { CallDump.talk(it, c.packageName) } ?: CallTalk.Unknown

    // Only the shell may read them: on Android 17 an app's own dumpsys gets no output (Metrics.kt).
    private fun dump(service: String): String? = try {
        if (Shell.available()) Shell.run(3_000, "dumpsys", "-t", "2", service).takeIf { it.ok() }?.stdout else null
    } catch (e: IOException) {
        Log.w(TAG, "dumpsys $service: ${e.message}")
        null
    }

    /** Who hears the owner's call now, and who would hear a signal of Prism's own played into it. Blocks. */
    internal fun callEars(c: Context): Pair<Ear, List<Ear>> {
        val a = c.applicationContext
        val audio = a.getSystemService(AudioManager::class.java)
        val tone = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) audio.getAudioDevicesForAttributes(CALL_SIGNAL).map { ear(a, it) } else emptyList()
        return (audio.communicationDevice?.let { ear(a, it) } ?: Ear.Unknown) to tone
    }

    internal fun ear(c: Context, d: AudioDeviceInfo): Ear = Ear.of(d.type, bluetoothClass(c, d))

    /** Whether anything records a voice call's microphone now, Live included. Any thread, but it can block. */
    internal fun voiceRecording(c: Context): Boolean =
        c.applicationContext.getSystemService(AudioManager::class.java).activeRecordingConfigurations
            .any { it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION }

    /** Where Prism's own sound goes now (the earcons': Earcons.kt). Any thread. */
    @JvmStatic
    fun assistantOut(c: Context): AudioOut {
        val a = c.applicationContext
        return assistantOut(a, a.getSystemService(AudioManager::class.java))
    }

    /** Where Prism's own sound goes now: the first device Android routes the assistant's usage to. */
    private fun assistantOut(a: Context, audio: AudioManager): AudioOut {
        val devices = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            audio.getAudioDevicesForAttributes(ASSISTANT)
        } else {
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        }
        return devices.map { kind(a, it) }.let { kinds ->
            kinds.firstOrNull { it != AudioOut.SPEAKER && it != AudioOut.EARPIECE && it != AudioOut.OTHER } ?: kinds.firstOrNull() ?: AudioOut.SPEAKER
        }
    }

    /** What kind of device [d] is; a Bluetooth one by its class (a car, a watch, a speaker, or a headset). */
    @JvmStatic
    fun kind(a: Context, d: AudioDeviceInfo): AudioOut = when (d.type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioOut.EARPIECE
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> AudioOut.SPEAKER
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_HEARING_AID -> AudioOut.HEADSET
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> AudioOut.BT_SPEAKER
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET ->
            AudioOut.bluetooth(bluetoothClass(a, d))
        AudioDeviceInfo.TYPE_BUS -> AudioOut.CAR
        else -> AudioOut.OTHER
    }

    /** A dedicated car kit. The generic hands-free class is also used by headsets. */
    internal fun isBluetoothCarKit(c: Context, device: AudioDeviceInfo): Boolean =
        bluetoothClass(c, device) == AudioOut.BT_CAR_AUDIO

    /** Whether a call can use only the phone's own earpiece and speaker: no headset, car or other device. */
    internal fun handsetOnly(devices: List<AudioDeviceInfo>): Boolean = devices.all {
        when (it.type) {
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> true
            else -> false
        }
    }

    /** The Bluetooth class of the bonded device behind [d], by its address (or, anonymized, its name); null when unknown. */
    @SuppressLint("MissingPermission")
    private fun bluetoothClass(a: Context, d: AudioDeviceInfo): Int? {
        if (a.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return null
        return try {
            val bonded = a.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices ?: return null
            val name = d.productName?.toString()
            val device = bonded.firstOrNull { it.address.equals(d.address, ignoreCase = true) }
                ?: bonded.firstOrNull { name != null && it.name == name }
            device?.bluetoothClass?.deviceClass
        } catch (e: SecurityException) {
            null
        }
    }
}
