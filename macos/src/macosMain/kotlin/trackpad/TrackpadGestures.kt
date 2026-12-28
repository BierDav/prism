// Four fingers on the trackpad control the media: tap to play or pause, up and
// down for the volume, left and right for the track. Gestures.kt recognizes
// them. This connects it with the Mac.

package at.quickme.prism.mac.trackpad

import at.quickme.prism.mac.Files
import at.quickme.prism.mac.log
import at.quickme.prism.mac.mainScope
import at.quickme.prism.mac.onMain
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import platform.AppKit.NSWorkspace
import platform.AppKit.NSWorkspaceDidWakeNotification
import platform.ApplicationServices.AXIsProcessTrustedWithOptions
import platform.ApplicationServices.kAXTrustedCheckOptionPrompt
import platform.CoreFoundation.CFDictionaryCreate
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRunLoopAddSource
import platform.CoreFoundation.CFRunLoopGetMain
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFRunLoopDefaultMode
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSOperationQueue
import platform.IOKit.IOIteratorNext
import platform.IOKit.IONotificationPortCreate
import platform.IOKit.IONotificationPortGetRunLoopSource
import platform.IOKit.IOObjectRelease
import platform.IOKit.IOServiceAddMatchingNotification
import platform.IOKit.IOServiceMatching
import platform.IOKit.kIOFirstMatchNotification
import platform.IOKit.kIOMainPortDefault
import platform.IOKit.kIOTerminatedNotification
import kotlin.math.abs

/** The owner's files, or what ships. */
class TrackpadSettings private constructor(val tuning: GestureTuning, val model: IntentModel) {
    companion object {
        val TUNING = "${Files.support}/trackpad.json"

        /** Written by `prism trackpad-train`. */
        val MODEL = "${Files.support}/trackpad-intent.json"
        val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

        private inline fun <reified T> read(path: String): T? =
            Files.text(path)?.let { text -> runCatching { json.decodeFromString<T>(text) }.onFailure { log("trackpad: $path: ${it.message}") }.getOrNull() }

        fun load() = TrackpadSettings(
            read<GestureTuning>(TUNING)?.takeIf { it.isUsable } ?: GestureTuning(),
            read<IntentModel>(MODEL)?.takeIf { it.isUsable } ?: IntentModel.STANDARD,
        )

        /** Another value means that a file has changed. */
        fun stamp(): List<Any?> = listOf(TUNING, MODEL).map { NSFileManager.defaultManager.attributesOfItemAtPath(it, null)?.get(NSFileModificationDate) }
    }
}

class TrackpadGestures {
    private val haptics = TrackpadHaptics()
    private var settings = TrackpadSettings.load()
    private var stamp = TrackpadSettings.stamp()
    private var opening: Job? = null

    fun start() {
        if (!Multitouch.isAvailable) return log("trackpad: MultitouchSupport is unavailable; no gestures")
        Trackpads.onFrame = ::handle
        open()
        NSWorkspace.sharedWorkspace.notificationCenter
            .addObserverForName(NSWorkspaceDidWakeNotification, null, NSOperationQueue.mainQueue) { openAfter(1500) }
        watchTrackpads()
        mainScope.launch { captureScroll() }
        mainScope.launch {
            while (true) {
                delay(5000)
                if (TrackpadSettings.stamp() != stamp) applySettings()
            }
        }
    }

    private fun open() {
        ScrollCapture.logsEvents = settings.tuning.logEvents
        val count = Trackpads.open { GestureRecognizer(settings.tuning, settings.model) }
        // A trackpad that went in the middle of a gesture never sends its end.
        ScrollCapture.isCapturing = false
        haptics.closeAll()
        log("trackpad: gestures on $count trackpad(s), model ${settings.model.source}")
    }

    private fun openAfter(millis: Long) {
        opening?.cancel()
        opening = mainScope.launch {
            delay(millis)
            open()
        }
    }

    private fun applySettings() {
        stamp = TrackpadSettings.stamp()
        settings = TrackpadSettings.load()
        ScrollCapture.logsEvents = settings.tuning.logEvents
        for (trackpad in Trackpads.all) {
            trackpad.recognizer?.tuning = settings.tuning
            trackpad.recognizer?.model = settings.model
        }
        log("trackpad: settings read again, model ${settings.model.source}")
    }

    /** Asks for Accessibility once, and tries until the owner has granted it. */
    private suspend fun captureScroll() {
        if (!ScrollCapture.install()) {
            askForAccessibility()
            log("trackpad: waiting for Accessibility to capture the scroll")
            while (!ScrollCapture.install()) delay(5000)
        }
        log("trackpad: gestures capture the scroll")
    }

    private fun askForAccessibility() = memScoped {
        val key = alloc<CFTypeRefVar> { value = kAXTrustedCheckOptionPrompt }
        val yes = alloc<CFTypeRefVar> { value = kCFBooleanTrue }
        val options = CFDictionaryCreate(null, key.ptr, yes.ptr, 1, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        AXIsProcessTrustedWithOptions(options)
        CFRelease(options)
    }

    /** One came or went. */
    private fun watchTrackpads() {
        val port = IONotificationPortCreate(kIOMainPortDefault) ?: return
        CFRunLoopAddSource(CFRunLoopGetMain(), IONotificationPortGetRunLoopSource(port), kCFRunLoopDefaultMode)
        val self = StableRef.create(this).asCPointer()
        val callback = staticCFunction { context: COpaquePointer?, services: UInt ->
            drain(services)
            Trackpads.forget()
            context!!.asStableRef<TrackpadGestures>().get().openAfter(1000)
        }
        memScoped {
            for (type in listOf(kIOFirstMatchNotification, kIOTerminatedNotification)) {
                val services = alloc<UIntVar>()
                IOServiceAddMatchingNotification(port, type.cstr.ptr, IOServiceMatching("AppleMultitouchDevice"), callback, self, services.ptr)
                // Without this, no notification comes.
                drain(services.value)
            }
        }
    }

    // --- What the gestures do, on the frames' thread ---

    private fun handle(trackpad: Trackpad, frame: TouchFrame) {
        val recognizer = trackpad.recognizer ?: return
        val before = recognizer.fingerCount to recognizer.phase
        val actions = recognizer.process(frame)
        if (recognizer.tuning.logEvents && before != recognizer.fingerCount to recognizer.phase) {
            log("trackpad: ${recognizer.fingerCount} fingertips of ${frame.contacts.count { it.isTouching }} contacts, ${recognizer.phase}")
        }
        ScrollCapture.isCapturing = Trackpads.isAnyBlocking()
        // A flick steps several times in a frame, and that is one change of the volume.
        val steps = actions.count { it == GestureAction.VOLUME_UP } - actions.count { it == GestureAction.VOLUME_DOWN }
        if (steps != 0) stepVolume(steps, recognizer.tuning.volumeStep, trackpad.id)
        for (action in actions) {
            when (action) {
                GestureAction.PLAY_PAUSE -> Playback.toggleOrOpen()
                GestureAction.NEXT_TRACK -> onMain(MediaKey.NEXT::press)
                GestureAction.PREVIOUS_TRACK -> onMain(MediaKey.PREVIOUS::press)
                GestureAction.SKIP_TICK -> haptics.play(Haptic.Tick(recognizer.skipProgress), trackpad.id)
                GestureAction.SKIP_COMMIT -> haptics.play(Haptic.Commit, trackpad.id)
                GestureAction.SKIP_UNCOMMIT -> haptics.play(Haptic.Uncommit, trackpad.id)
                GestureAction.VOLUME_UP, GestureAction.VOLUME_DOWN -> {}
            }
        }
    }

    /** Sets the volume itself, because the keys know no finer step than their own. Those also serve a device without a volume. */
    private fun stepVolume(steps: Int, size: Double, trackpad: ULong) {
        val volume = OutputVolume.now()
        val level = if (abs(size - KEY_STEP) > 1e-6) volume?.step(steps * size) else null
        if (level != null) {
            val isAtEnd = level <= 0 || level >= 1
            // Pushing on past the end is silent.
            if (!isAtEnd) haptics.play(Haptic.Step(level), trackpad) else if (abs(volume!!.level - level) >= 0.001) haptics.play(Haptic.End, trackpad)
            return
        }
        val isAtEnd = volume != null && if (steps > 0) volume.level >= 0.999 && !volume.isMuted else volume.level <= 0.001
        if (!isAtEnd) haptics.play(Haptic.Step(volume?.let { it.level + steps * KEY_STEP }), trackpad)
        onMain { repeat(abs(steps)) { (if (steps > 0) MediaKey.SOUND_UP else MediaKey.SOUND_DOWN).press() } }
    }

    private companion object {
        const val KEY_STEP = 1.0 / 16
    }
}

private fun drain(services: UInt) {
    while (true) IOObjectRelease(IOIteratorNext(services).takeIf { it != 0u } ?: return)
}
