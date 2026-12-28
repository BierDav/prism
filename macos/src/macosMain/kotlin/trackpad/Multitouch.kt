// MultitouchSupport.framework, which is private and loaded at run time: every
// trackpad's raw frames, about 90 a second, and its haptic engine.

package at.quickme.prism.mac.trackpad

import at.quickme.prism.mac.withLock
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
import platform.CoreFoundation.CFArrayGetCount
import platform.CoreFoundation.CFArrayGetValueAtIndex
import platform.CoreFoundation.CFArrayRef
import platform.CoreFoundation.CFTypeRef
import platform.Foundation.NSLock
import platform.posix.RTLD_NOW
import platform.posix.dlopen
import platform.posix.dlsym

typealias TrackpadPointer = COpaquePointer
private typealias FrameCallback = CFunction<(TrackpadPointer?, COpaquePointer?, Int, Double, Int) -> Int>

object Multitouch {
    private val library = dlopen("/System/Library/PrivateFrameworks/MultitouchSupport.framework/MultitouchSupport", RTLD_NOW)

    private fun <T : Function<*>> symbol(name: String): CPointer<CFunction<T>>? = library?.let { dlsym(it, name) }?.reinterpret()

    val createList = symbol<() -> CFArrayRef?>("MTDeviceCreateList")
    val register = symbol<(TrackpadPointer, CPointer<FrameCallback>) -> Unit>("MTRegisterContactFrameCallback")
    val unregister = symbol<(TrackpadPointer, CPointer<FrameCallback>) -> Unit>("MTUnregisterContactFrameCallback")
    val start = symbol<(TrackpadPointer, Int) -> Int>("MTDeviceStart")
    val dimensions = symbol<(TrackpadPointer, CPointer<IntVar>, CPointer<IntVar>) -> Int>("MTDeviceGetSensorSurfaceDimensions")
    val deviceId = symbol<(TrackpadPointer, CPointer<ULongVar>) -> Int>("MTDeviceGetDeviceID")
    val isBuiltIn = symbol<(TrackpadPointer) -> Boolean>("MTDeviceIsBuiltIn")
    val createActuator = symbol<(ULong) -> CFTypeRef?>("MTActuatorCreateFromDeviceID")
    val openActuator = symbol<(CFTypeRef) -> Int>("MTActuatorOpen")
    val closeActuator = symbol<(CFTypeRef) -> Int>("MTActuatorClose")
    val actuate = symbol<(CFTypeRef, Int, UInt, Float, Float) -> Int>("MTActuatorActuate")

    val isAvailable: Boolean get() = createList != null && register != null && start != null && dimensions != null

    /** @param touches of 96 bytes each. Positions are from 0 to 1 of the trackpad's [width] and [height]. */
    fun contacts(touches: COpaquePointer?, count: Int, width: Double, height: Double): List<TouchContact> {
        val first: CPointer<ByteVar> = touches?.reinterpret() ?: return emptyList()
        return List(count) { index ->
            fun int(offset: Int) = (first + (index * 96L + offset))!!.reinterpret<IntVar>().pointed.value
            fun float(offset: Int) = (first + (index * 96L + offset))!!.reinterpret<FloatVar>().pointed.value.toDouble()
            TouchContact(id = int(16), state = int(20), x = float(32) * width, y = float(36) * height, size = float(48), major = float(60), minor = float(64))
        }
    }
}

/**
 * @property width in mm, like [height]
 * @property id the hardware's
 */
class Trackpad(val width: Double, val height: Double, val id: ULong, val isBuiltIn: Boolean, val recognizer: GestureRecognizer?)

/** The open trackpads. The framework's callback carries no context, so there is only one of this. */
object Trackpads {
    private class Known(val device: TrackpadPointer, val list: CFArrayRef)

    val lock = NSLock()
    private var open = emptyMap<TrackpadPointer, Trackpad>()

    /**
     * Every device object so far with the list that keeps it. Opening again uses the same object,
     * because each new one keeps a thread of its own. (MTDeviceStop would end it, but then no frames
     * came any more on macOS 27.)
     */
    private var known = emptyMap<ULong, Known>()

    /** Gets every frame, on the framework's thread and with the [lock] held. */
    var onFrame: (Trackpad, TouchFrame) -> Unit = { _, _ -> }

    val all: List<Trackpad> get() = lock.withLock { open.values.toList() }

    /** With the [lock] held. */
    fun isAnyBlocking(): Boolean = open.values.any { it.recognizer?.blocksScroll == true }

    private val callback: CPointer<FrameCallback> = staticCFunction { device, touches, count, timestamp, _ ->
        lock.withLock {
            open[device]?.let { onFrame(it, TouchFrame(timestamp, Multitouch.contacts(touches, count, it.width, it.height))) }
        }
        0
    }

    /** Opens every trackpad that there is now. */
    fun open(recognizer: () -> GestureRecognizer? = { null }): Int {
        close()
        if (!Multitouch.isAvailable) return 0
        // Never released, because the devices live as long as their list.
        val list = Multitouch.createList?.invoke() ?: return 0
        val present = (0 until CFArrayGetCount(list)).mapNotNull { CFArrayGetValueAtIndex(list, it) }.associate { device ->
            val id = memScoped { alloc<ULongVar>().also { Multitouch.deviceId?.invoke(device, it.ptr) }.value }
            id to (known[id]?.takeIf { id != 0uL } ?: Known(device, list))
        }
        known = present
        val opened = present.entries.mapNotNull { (id, known) -> describe(known.device, id, recognizer)?.let { known.device to it } }.toMap()
        lock.withLock { open = opened }
        // Starting a started one again does nothing, and after a wake it makes sure that frames come.
        for (device in opened.keys) {
            Multitouch.register?.invoke(device, callback)
            Multitouch.start?.invoke(device, 0)
        }
        return opened.size
    }

    private fun describe(device: TrackpadPointer, id: ULong, recognizer: () -> GestureRecognizer?): Trackpad? = memScoped {
        val (width, height) = List(2) { alloc<IntVar>() }
        Multitouch.dimensions?.invoke(device, width.ptr, height.ptr)
        if (width.value <= 0 || height.value <= 0) return null
        Trackpad(width.value / 100.0, height.value / 100.0, id, Multitouch.isBuiltIn?.invoke(device) == true, recognizer())
    }

    /**
     * After a trackpad came or went: one that is back under its old ID can be a new service, whose old
     * object stays silent. So the next [open] takes new objects.
     */
    fun forget() {
        known = emptyMap()
    }

    fun close() {
        val devices = lock.withLock { open.keys.also { open = emptyMap() } }
        devices.forEach { Multitouch.unregister?.invoke(it, callback) }
    }
}
