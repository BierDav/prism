package at.quickme.prism.wakeword

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One time the spotter heard the word. */
data class Detection(val atMillis: Long, val keyword: String)

/** What the owner tunes in the app; the service reads it while it listens. */
data class Tuning(
    /** sherpa-onnx's keyword threshold: lower fires more easily (more false alarms). */
    val threshold: Float = 0.25f,
    /**
     * sherpa-onnx's keyword boost: higher favours the keyword's path in the
     * search. 1.5 with 0.25: no false alarms on "prison", "price", "Prisma"
     * in synthesized tests, where 2.0 with 0.20 fired on them.
     */
    val boost: Float = 1.5f,
    /** Play a short tone on a detection. */
    val sound: Boolean = true,
    /** Open Prism's assistant (its ASSIST activity) on a detection. */
    val openAssistant: Boolean = false,
)

/**
 * The service's state, for the screen, and the owner's tuning, kept in
 * SharedPreferences. One process, so plain StateFlows are enough.
 */
object WakeState {
    private val _listening = MutableStateFlow(false)
    val listening: StateFlow<Boolean> = _listening.asStateFlow()

    /** Microphone level, 0..1 (RMS, scaled). */
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    /** Another app holds the microphone: Android gives this one silence. */
    private val _silenced = MutableStateFlow(false)
    val silenced: StateFlow<Boolean> = _silenced.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _detections = MutableStateFlow<List<Detection>>(emptyList())
    val detections: StateFlow<List<Detection>> = _detections.asStateFlow()

    private val _tuning = MutableStateFlow(Tuning())
    val tuning: StateFlow<Tuning> = _tuning.asStateFlow()

    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences("wake", Context.MODE_PRIVATE)
        prefs = p
        _tuning.value = Tuning(
            threshold = p.getFloat("kws_threshold", Tuning().threshold),
            boost = p.getFloat("kws_boost", Tuning().boost),
            sound = p.getBoolean("sound", Tuning().sound),
            openAssistant = p.getBoolean("open_assistant", Tuning().openAssistant),
        )
        _detections.value = p.getString("detections", "").orEmpty()
            .lineSequence()
            .mapNotNull { line ->
                val (at, kw) = line.split('\t', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
                at.toLongOrNull()?.let { Detection(it, kw) }
            }
            .toList()
    }

    fun setTuning(tuning: Tuning) {
        _tuning.value = tuning
        prefs?.edit()
            ?.putFloat("kws_threshold", tuning.threshold)
            ?.putFloat("kws_boost", tuning.boost)
            ?.putBoolean("sound", tuning.sound)
            ?.putBoolean("open_assistant", tuning.openAssistant)
            ?.apply()
    }

    fun setListening(on: Boolean) {
        _listening.value = on
        if (!on) {
            _level.value = 0f
            _silenced.value = false
        }
    }

    fun setLevel(level: Float) {
        _level.value = level
    }

    fun setSilenced(silenced: Boolean) {
        _silenced.value = silenced
    }

    fun setError(message: String?) {
        _error.value = message
    }

    fun addDetection(detection: Detection) {
        _detections.update { (listOf(detection) + it).take(MAX_DETECTIONS) }
        saveDetections()
    }

    fun clearDetections() {
        _detections.value = emptyList()
        saveDetections()
    }

    private fun saveDetections() {
        prefs?.edit()
            ?.putString("detections", _detections.value.joinToString("\n") { "${it.atMillis}\t${it.keyword}" })
            ?.apply()
    }

    private const val MAX_DETECTIONS = 50
}
