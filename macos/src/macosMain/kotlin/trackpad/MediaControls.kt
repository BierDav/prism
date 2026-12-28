// The volume, the media keys and the player.

package at.quickme.prism.mac.trackpad

import at.quickme.prism.mac.Problem
import at.quickme.prism.mac.SerialQueue
import at.quickme.prism.mac.log
import at.quickme.prism.mac.onMain
import at.quickme.prism.mac.text
import at.quickme.prism.mac.toByteArray
import at.quickme.prism.mac.uptimeMillis
import kotlinx.cinterop.BooleanVar
import kotlinx.cinterop.CVariable
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.AppKit.NSEvent
import platform.AppKit.NSEventTypeSystemDefined
import platform.AppKit.NSWorkspace
import platform.AppKit.NSWorkspaceOpenConfiguration
import platform.CoreAudio.AudioObjectGetPropertyData
import platform.CoreAudio.AudioObjectIsPropertySettable
import platform.CoreAudio.AudioObjectPropertyAddress
import platform.CoreAudio.AudioObjectSetPropertyData
import platform.CoreAudio.kAudioDevicePropertyMute
import platform.CoreAudio.kAudioDevicePropertyScopeOutput
import platform.CoreAudio.kAudioHardwarePropertyDefaultOutputDevice
import platform.CoreAudio.kAudioObjectPropertyElementMain
import platform.CoreAudio.kAudioObjectPropertyScopeGlobal
import platform.CoreAudio.kAudioObjectSystemObject
import platform.CoreGraphics.CGEventPost
import platform.CoreGraphics.kCGHIDEventTap
import platform.Foundation.NSBundle
import platform.Foundation.NSMakePoint
import platform.Foundation.NSPipe
import platform.Foundation.NSTask
import platform.Foundation.NSURL
import platform.Foundation.launch
import platform.Foundation.readDataToEndOfFile
import platform.Foundation.waitUntilExit
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** @property code NX_KEYTYPE_* */
enum class MediaKey(private val code: Int) {
    SOUND_UP(0), SOUND_DOWN(1), NEXT(17), PREVIOUS(18);

    /** Down and up, as the keyboard sends it: a system event of subtype 8. */
    fun press() {
        for (state in listOf(0xA, 0xB)) {
            val event = NSEvent.otherEventWithType(
                NSEventTypeSystemDefined, NSMakePoint(0.0, 0.0), modifierFlags = (state shl 8).toULong(), timestamp = uptimeMillis() / 1000.0,
                windowNumber = 0, context = null, subtype = 8, data1 = ((code shl 16) or (state shl 8)).toLong(), data2 = -1,
            )
            CGEventPost(kCGHIDEventTap, event?.CGEvent())
        }
    }
}

/** Of the default output device, from 0 to 1. */
class OutputVolume private constructor(private val device: UInt, val level: Double, val isMuted: Boolean) {
    /**
     * Moves by [delta] onto the grid of its size, so that steps land on round values.
     *
     * @return the new level, or null if the device doesn't let its volume be set
     */
    fun step(delta: Double): Double? {
        val size = abs(delta)
        val grid = (level / size).roundToInt() * size
        // From between two values, the first step goes to the next one.
        val from = if (abs(grid - level) < size / 4) grid else (if (delta > 0) floor(level / size) else ceil(level / size)) * size
        val target = (from + delta).coerceIn(0.0, 1.0)
        val isSet = memScoped {
            val isSettable = alloc<BooleanVar>()
            AudioObjectIsPropertySettable(device, address(VOLUME).ptr, isSettable.ptr) == 0 && isSettable.value &&
                set(device, VOLUME, alloc<FloatVar> { value = target.toFloat() })
        }
        if (!isSet) return null
        if (delta > 0 && isMuted) memScoped { set(device, kAudioDevicePropertyMute, alloc<UIntVar> { value = 0u }) }
        return target
    }

    companion object {
        /** `vmvc`, the virtual main volume that the keys and Control Center set. */
        private const val VOLUME = 0x766D7663u

        private fun MemScope.address(property: UInt, scope: UInt = kAudioDevicePropertyScopeOutput): AudioObjectPropertyAddress = alloc {
            mSelector = property
            mScope = scope
            mElement = kAudioObjectPropertyElementMain
        }

        private inline fun <reified T : CVariable> MemScope.get(device: UInt, address: AudioObjectPropertyAddress): T? {
            val result = alloc<T>()
            val size = alloc<UIntVar> { value = sizeOf<T>().toUInt() }
            return result.takeIf { AudioObjectGetPropertyData(device, address.ptr, 0u, null, size.ptr, it.ptr) == 0 }
        }

        private inline fun <reified T : CVariable> MemScope.set(device: UInt, property: UInt, value: T): Boolean =
            AudioObjectSetPropertyData(device, address(property).ptr, 0u, null, sizeOf<T>().toUInt(), value.ptr) == 0

        /** Null for one without a volume, such as a display. */
        fun now(): OutputVolume? = memScoped {
            val default = address(kAudioHardwarePropertyDefaultOutputDevice, kAudioObjectPropertyScopeGlobal)
            val device = get<UIntVar>(kAudioObjectSystemObject.toUInt(), default)?.value?.takeIf { it != 0u } ?: return null
            val level = get<FloatVar>(device, address(VOLUME))?.value ?: return null
            OutputVolume(device, level.toDouble(), (get<UIntVar>(device, address(kAudioDevicePropertyMute))?.value ?: 0u) != 0u)
        }
    }
}

/** What plays now, through the media-control tool in the app. */
object Playback {
    private const val METROLIST = "com.metrolist.desktop"
    private val queue = SerialQueue("at.quickme.fleet.prism.trackpad.playback")

    /** Plays or pauses, and opens Metrolist when nothing is there to play. */
    fun toggleOrOpen() = queue.async {
        try {
            if (run("get", "--no-artwork", "--allow-missing-title").trim() == "null") onMain(::openMetrolist) else run("toggle-play-pause")
        } catch (e: Exception) {
            log("trackpad: could not handle the four-finger tap: ${e.text}")
        }
    }

    private fun run(vararg arguments: String): String {
        val tool = "${NSBundle.mainBundle.resourcePath}/media-control/bin/media-control"
        val output = NSPipe()
        val task = NSTask()
        task.executableURL = NSURL.fileURLWithPath(tool)
        task.arguments = arguments.toList()
        task.standardOutput = output
        if (!platform.Foundation.NSFileManager.defaultManager.isExecutableFileAtPath(tool)) throw Problem("$tool is missing")
        task.launch()
        val data = output.fileHandleForReading.readDataToEndOfFile()
        task.waitUntilExit()
        if (task.terminationStatus != 0) throw Problem("media-control exited with status ${task.terminationStatus}")
        return data.toByteArray().decodeToString()
    }

    private fun openMetrolist() {
        val workspace = NSWorkspace.sharedWorkspace
        val app = workspace.URLForApplicationWithBundleIdentifier(METROLIST) ?: return log("trackpad: Metrolist is not installed")
        workspace.openApplicationAtURL(app, NSWorkspaceOpenConfiguration()) { _, error ->
            error?.let { log("trackpad: could not open Metrolist: ${it.localizedDescription}") }
        }
    }
}
