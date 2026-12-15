// "Prism" said anywhere opens Prism's assistant (docs/wake-word.md): the
// owner's switch and tuning, the listening service's state for the pages,
// and the recent detections. The listening itself is WakeWordService.
//
// Everything stays on the phone: the keyword spotter (sherpa-onnx, its
// English zipformer model in assets/kws/) hears the word on the device, and
// nothing of the audio is kept or sent.

package at.quickme.prism.wake

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Process
import android.provider.Settings
import android.util.Log
import at.quickme.prism.watch.Watch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One time the spotter heard the word, and what came of it. */
data class Detection(val atMillis: Long, val outcome: String)

/** The owner's tuning, in the wake word's page. */
data class WakeTuning(
    /**
     * sherpa-onnx's keyword threshold: lower fires more easily (and on more
     * that isn't "Prism").
     */
    val threshold: Float = DEFAULT_THRESHOLD,
    /** sherpa-onnx's keyword boost: higher favours the word's path in the search. */
    val boost: Float = DEFAULT_BOOST,
    /** A short vibration on every detection. */
    val vibrate: Boolean = true,
) {
    val isDefault: Boolean get() = threshold == DEFAULT_THRESHOLD && boost == DEFAULT_BOOST

    companion object {
        /**
         * 1.5 and 0.25: in tests with synthesized speech they heard "Prism"
         * (English voices, a German one after a lead-in) and nothing in
         * "prison", "price" or "Prisma", which 2.0 and 0.20 fired on.
         */
        const val DEFAULT_THRESHOLD = 0.25f
        const val DEFAULT_BOOST = 1.5f
        val THRESHOLDS = 0.05f..0.50f
        val BOOSTS = 0.5f..4.0f
    }
}

object WakeWord {
    private const val TAG = "PrismWake"
    private const val MAX_DETECTIONS = 30

    /**
     * The spellings the English model may hear for "Prism", as its BPE tokens
     * (sentencepiece with the model's bpe.model): "PRISM", and "PRIZM" as it
     * is said (/ˈprɪzəm/).
     */
    private val SPELLINGS = listOf("▁P RI S M", "▁P RI Z M")

    /** The spotter's keywords with [t]'s tuning, for KeywordSpotter.createStream. */
    fun keywords(t: WakeTuning): String = SPELLINGS.joinToString("/") { "$it :${t.boost} #${t.threshold} @PRISM" }

    /**
     * The listening service's microphone, shared (core/MicShare.kt): its
     * last 10 seconds, which the assistant's dictation reads instead of
     * opening the mic itself, from where "Prism" ended.
     */
    val audio = at.quickme.prism.core.MicShare(16_000 * 10)

    /** What the listening service is doing. */
    enum class Listening { Off, Starting, On }

    private val _listening = MutableStateFlow(Listening.Off)
    val listening: StateFlow<Listening> = _listening.asStateFlow()

    /** The microphone's level, 0..1, while listening. */
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    /**
     * Android gives the service silence: another app records, or the
     * service started where Android doesn't let it use the microphone.
     */
    private val _silenced = MutableStateFlow(false)
    val silenced: StateFlow<Boolean> = _silenced.asStateFlow()

    /** Why listening stopped or couldn't start. */
    private val _problem = MutableStateFlow<String?>(null)
    val problem: StateFlow<String?> = _problem.asStateFlow()

    private val _detections = MutableStateFlow<List<Detection>>(emptyList())
    val detections: StateFlow<List<Detection>> = _detections.asStateFlow()

    private val _tuning = MutableStateFlow(WakeTuning())
    val tuning: StateFlow<WakeTuning> = _tuning.asStateFlow()

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    @Volatile private var prefs: SharedPreferences? = null

    /** The channel of the listening's ongoing notification (WakeWordService). */
    internal const val CHANNEL = "wake_word"

    /**
     * Android keeps a microphone service only with a notification, and
     * raises its channel to "low" when the app made it "min" or "none": Prism
     * can't hide it. The owner can, by turning the channel off (the page's
     * Hide), once it has shown: the listening goes on, with the green dot
     * (and, from Android 13, under Quick Settings' active apps).
     */
    internal fun createChannel(c: Context) {
        val channel = NotificationChannel(CHANNEL, "Wake word", NotificationManager.IMPORTANCE_MIN)
        channel.description = "Shows while Prism listens for its name. Turn it off to hide it; Prism listens on."
        channel.setShowBadge(false)
        c.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /** The owner turned the listening's notification off: its channel, or Prism's notifications. */
    fun notificationHidden(c: Context): Boolean {
        val nm = c.getSystemService(NotificationManager::class.java)
        return !nm.areNotificationsEnabled() || nm.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
    }

    /**
     * Android's page for the listening's notification, its switch on top;
     * with all of Prism's notifications off, Prism's page (the channel's
     * can't turn them on).
     */
    fun notificationSettings(c: Context): Intent {
        createChannel(c)
        if (!c.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
            return Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName)
        }
        return Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL)
    }

    /**
     * The channel turned on again while listening: Android doesn't post the
     * running service's notification again by itself, so the service does
     * (its listening goes on as it was). From the page, Prism in front.
     */
    fun reshowNotification(c: Context) {
        if (!supported(c) || !enabled(c) || _listening.value != Listening.On || notificationHidden(c)) return
        start(c)
    }

    /** The phone only: the engine is in the arm64 APK alone (module.yaml), and a TV or the watch has no use for it. */
    fun supported(c: Context): Boolean =
        Process.is64Bit() && !Watch.on(c) && !c.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    private fun load(c: Context): SharedPreferences {
        prefs?.let { return it }
        synchronized(this) {
            prefs?.let { return it }
            val p = c.applicationContext.getSharedPreferences("wake_word", Context.MODE_PRIVATE)
            _enabled.value = p.getBoolean("enabled", false)
            _tuning.value = WakeTuning(
                threshold = p.getFloat("threshold", WakeTuning.DEFAULT_THRESHOLD),
                boost = p.getFloat("boost", WakeTuning.DEFAULT_BOOST),
                vibrate = p.getBoolean("vibrate", true),
            )
            _detections.value = p.getString("detections", "").orEmpty().lineSequence().mapNotNull { line ->
                val parts = line.split('\t', limit = 2)
                val at = parts.firstOrNull()?.toLongOrNull() ?: return@mapNotNull null
                Detection(at, parts.getOrElse(1) { "" })
            }.toList()
            prefs = p
            return p
        }
    }

    /** Reads the stored switch, tuning and detections (once). */
    fun init(c: Context) {
        load(c)
    }

    fun enabled(c: Context): Boolean {
        load(c)
        return _enabled.value
    }

    /**
     * The owner's switch, from the page (Prism in front, so Android lets the
     * microphone service start).
     */
    fun setEnabled(c: Context, on: Boolean) {
        load(c).edit().putBoolean("enabled", on).apply()
        _enabled.value = on
        _problem.value = null
        if (on) start(c) else WakeWordService.stop(c)
    }

    fun setTuning(c: Context, t: WakeTuning) {
        load(c).edit()
            .putFloat("threshold", t.threshold)
            .putFloat("boost", t.boost)
            .putBoolean("vibrate", t.vibrate)
            .apply()
        _tuning.value = t
    }

    /**
     * Starts listening again where it should run and doesn't (or hears only
     * silence): after a boot or an update, or when Prism comes to the front.
     * Android lets a microphone service start only while Prism is in front
     * (or in a few exempt cases), so this may fail from the background; the
     * next time Prism opens, it starts.
     */
    fun resume(c: Context) {
        if (!supported(c) || !enabled(c)) return
        if (_listening.value == Listening.On && !_silenced.value) return
        start(c)
    }

    private fun start(c: Context) {
        if (!supported(c)) return
        try {
            WakeWordService.start(c)
        } catch (e: RuntimeException) {
            // ForegroundServiceStartNotAllowedException, from the background.
            Log.i(TAG, "can't start listening now: ${e.message}")
            _problem.value = "Starts when Prism next opens"
        }
    }

    internal fun setListening(state: Listening) {
        _listening.value = state
        if (state != Listening.On) {
            _level.value = 0f
            _silenced.value = false
        }
    }

    internal fun setLevel(level: Float) {
        _level.value = level
    }

    internal fun setSilenced(silenced: Boolean) {
        _silenced.value = silenced
    }

    internal fun setProblem(problem: String?) {
        _problem.value = problem
    }

    internal fun detected(c: Context, detection: Detection) {
        _detections.update { (listOf(detection) + it).take(MAX_DETECTIONS) }
        saveDetections(c)
    }

    fun clearDetections(c: Context) {
        _detections.value = emptyList()
        saveDetections(c)
    }

    private fun saveDetections(c: Context) {
        load(c).edit()
            .putString("detections", _detections.value.joinToString("\n") { "${it.atMillis}\t${it.outcome}" })
            .apply()
    }
}
