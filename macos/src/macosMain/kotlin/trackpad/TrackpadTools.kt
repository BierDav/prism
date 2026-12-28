// `prism trackpad-…`: to record hands, see what the recognizer makes of them,
// fit the intent model and choose haptics.

package at.quickme.prism.mac.trackpad

import at.quickme.prism.mac.Files
import at.quickme.prism.mac.Problem
import kotlinx.cinterop.toKString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import platform.ApplicationServices.AXIsProcessTrusted
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import platform.posix.errno
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.strerror
import kotlin.math.pow
import kotlin.math.roundToLong

private fun wait(seconds: Double) = NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(seconds))

private fun Double.format(digits: Int): String {
    val scale = 10.0.pow(digits).toLong()
    val rounded = (kotlin.math.abs(this) * scale).roundToLong()
    val sign = if (this < 0 && rounded > 0) "-" else ""
    return if (digits == 0) "$sign$rounded" else "$sign${rounded / scale}.${(rounded % scale).toString().padStart(digits, '0')}"
}

/** @property clicks the built-in trackpad's haptics to play: waveform and the actuator's two parameters */
class Click(val waveform: Int, val a: Float, val b: Float)

object TrackpadTools {
    /**
     * A line of a recording: first the size of each trackpad, then its frames.
     *
     * @property d the trackpad's index
     */
    @Serializable
    private class Line(val d: Int, val t: Double? = null, val contacts: List<TouchContact>? = null, val width: Double? = null, val height: Double? = null)

    private val json = Json { ignoreUnknownKeys = true }

    fun status() {
        println("MultitouchSupport: ${if (Multitouch.isAvailable) "loaded" else "unavailable"}")
        Trackpads.open()
        val trackpads = Trackpads.all
        Trackpads.close()
        for (it in trackpads) println("trackpad ${it.id}: ${if (it.isBuiltIn) "built-in" else "external"}, ${it.width} × ${it.height} mm")
        if (trackpads.isEmpty()) println("no trackpads")
        println("Accessibility (scroll capture, media keys): ${if (AXIsProcessTrusted()) "granted" else "not granted"}")
        println("tuning: ${if (NSFileManager.defaultManager.fileExistsAtPath(TrackpadSettings.TUNING)) TrackpadSettings.TUNING else "defaults"}")
        println("intent model: ${TrackpadSettings.load().model.source}")
        OutputVolume.now()?.let { println("output volume: ${(it.level * 100).format(0)}%${if (it.isMuted) ", muted" else ""}") }
    }

    /** Writes every frame with contacts, and the empty one after them. */
    fun record(path: String, seconds: Double) {
        val file = fopen(path, "w") ?: throw Problem("cannot write $path: ${strerror(errno)?.toKString()}")
        val indexes = mutableMapOf<ULong, Int>()
        val touching = mutableMapOf<Int, Int>()
        fun write(line: Line) = fputs(json.encodeToString(line) + "\n", file)
        Trackpads.onFrame = onFrame@{ trackpad, frame ->
            val index = indexes.getOrPut(trackpad.id) { indexes.size.also { write(Line(it, width = trackpad.width, height = trackpad.height)) } }
            val before = touching[index] ?: 0
            if (frame.contacts.isEmpty() && before == 0) return@onFrame
            val fingers = frame.contacts.filter { it.isTouching }
            if (fingers.size != before) println("${frame.t.format(3)}  ${fingers.size} finger(s)  ${fingers.joinToString(" ") { "${it.major.format(0)}×${it.minor.format(0)}" }}")
            touching[index] = if (frame.contacts.isEmpty()) 0 else maxOf(fingers.size, 1)
            write(Line(index, frame.t, frame.contacts))
        }
        val count = Trackpads.open()
        if (count == 0) throw Problem("no trackpads")
        println("recording $count trackpad(s) for ${seconds.format(0)} s to $path")
        wait(seconds)
        Trackpads.close()
        fclose(file)
        println("done")
    }

    /** By trackpad. */
    private fun load(path: String): Map<Int, List<TouchFrame>> = (Files.text(path) ?: throw Problem("cannot read $path")).lineSequence()
        .mapNotNull { runCatching { json.decodeFromString<Line>(it) }.getOrNull() }.filter { it.t != null }
        .groupBy({ it.d }) { TouchFrame(it.t!!, it.contacts.orEmpty()) }

    /** Prints every decision with its features, every action and the shape of each touch. */
    fun replay(paths: List<String>) {
        val settings = TrackpadSettings.load()
        println("model: ${settings.model.source}; features: ${IntentModel.FEATURES.joinToString()}")
        for (path in paths) {
            println("== $path")
            for ((index, frames) in load(path)) replay(index, frames, GestureRecognizer(settings.tuning, settings.model))
        }
    }

    private fun replay(index: Int, frames: List<TouchFrame>, recognizer: GestureRecognizer) {
        fun say(time: Double, text: String) = println("${time.format(3).padStart(8)}  [$index] $text")
        recognizer.onDecision = {
            val features = it.features.joinToString(" ") { feature -> feature.format(2) }
            say(it.time, "decision p=${it.probability.format(3)} ${if (it.isAccepted) "accept" else "reject"}  ($features)")
        }
        var episode = emptyList<TouchFrame>()
        for (frame in frames) {
            val isTouching = frame.contacts.any { it.isTouching }
            if (isTouching) episode += frame
            recognizer.process(frame).forEach { say(frame.t, it.name) }
            if (isTouching || episode.isEmpty()) continue
            val majors = episode.flatMap { it.contacts }.filter { it.isTouching }.map { it.major }.sorted()
            val most = episode.maxOf { touch -> touch.contacts.count { it.isTouching } }
            val start = episode.first().t
            say(start, "touch of ${(frame.t - start).format(2)} s, up to $most contacts, ellipse median ${majors[majors.size / 2].format(1)} max ${majors.last().format(1)}")
            episode = emptyList()
        }
    }

    /** Recordings called `swipe…` are deliberate swipes, and the others are not. */
    fun train(paths: List<String>, writes: Boolean) {
        val tuning = TrackpadSettings.load().tuning
        val samples = paths.flatMap { path ->
            load(path).values.flatMap { intentSamples(it, isSwipe = path.substringAfterLast('/').startsWith("swipe"), path, tuning) }
        }
        val swipes = samples.count { it.isSwipe }
        if (swipes == 0 || swipes == samples.size) {
            throw Problem("need decisions from both swipe* and other recordings (have $swipes swipes, ${samples.size - swipes} others)")
        }
        // Each by a model that never saw it.
        val heldOut = samples.count { it.isRight(fitIntent(samples - it, steps = 1500)) }
        val model = fitIntent(samples)
        println("$swipes swipes, ${samples.size - swipes} other motions")
        println("hand-set model: ${samples.count { it.isRight(IntentModel.STANDARD) }}/${samples.size} right")
        println("trained model: $heldOut/${samples.size} right on held-out samples (leave-one-out)")
        IntentModel.FEATURES.forEachIndexed { i, name ->
            println("  ${name.padEnd(14)} weight ${model.weights[i].format(2)}  (mean ${model.mean[i].format(2)}, sd ${model.scale[i].format(2)})")
        }
        println("  bias ${model.bias.format(2)}")
        for (sample in samples.filterNot { it.isRight(model) }) println("  wrong: ${sample.source} p=${model.probability(sample.features).format(2)}")
        if (!writes) return
        Files.makePrivateDirectory(Files.support)
        if (!Files.write(TrackpadSettings.MODEL, TrackpadSettings.json.encodeToString(model).encodeToByteArray())) throw Problem("cannot write ${TrackpadSettings.MODEL}")
        println("wrote ${TrackpadSettings.MODEL}; the app reads it within 5 s")
    }

    /** The click of the volume with other parameters, then the other waveforms. */
    private val demo = listOf(2f, 0.25f, 1f, 4f, 8f).map { Click(6, 0f, it) } + listOf(1f, 4f).map { Click(6, it, 2f) } +
        listOf(1, 2, 3, 4, 5, 15, 16).map { Click(it, 0f, 2f) }

    fun haptic(clicks: List<Click>) {
        val haptics = TrackpadHaptics()
        Trackpads.open()
        val trackpad = Trackpads.all.sortedByDescending { it.isBuiltIn }.firstOrNull() ?: throw Problem("no trackpads")
        println("rest a finger on the trackpad")
        wait(4.0)
        clicks.ifEmpty { demo }.forEachIndexed { index, click ->
            val isPlayed = haptics.play(click.waveform, click.a, click.b, trackpad.id)
            println("click ${index + 1}: waveform ${click.waveform} a ${click.a} b ${click.b}: ${if (isPlayed) "played" else "failed"}")
            wait(1.8)
        }
        haptics.closeAll()
        Trackpads.close()
    }
}
