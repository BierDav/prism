// Files, times and the log that the rest of the app uses.

package at.quickme.prism.mac

import at.quickme.prism.shared.PrismClient
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import platform.CoreGraphics.CGEventSourceSecondsSinceLastEventType
import platform.CoreGraphics.kCGEventSourceStateCombinedSessionState
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSDateFormatterMediumStyle
import platform.Foundation.NSDateFormatterNoStyle
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSFilePosixPermissions
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSLock
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSRelativeDateTimeFormatter
import platform.Foundation.NSRelativeDateTimeFormatterStyleNamed
import platform.Foundation.NSRelativeDateTimeFormatterStyleNumeric
import platform.Foundation.NSRelativeDateTimeFormatterUnitsStyle
import platform.Foundation.NSRelativeDateTimeFormatterUnitsStyleAbbreviated
import platform.Foundation.NSRelativeDateTimeFormatterUnitsStyleFull
import platform.Foundation.NSRelativeDateTimeFormatterUnitsStyleShort
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToFile
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_after
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_queue_t
import platform.darwin.dispatch_sync
import platform.darwin.dispatch_time
import platform.posix.chmod
import platform.posix.errno
import platform.posix.fflush
import platform.posix.fputs
import platform.posix.memcpy
import platform.posix.stderr
import platform.posix.strerror

/** The app's state and its coroutines belong to the main thread. */
val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

fun onMain(action: () -> Unit) = NSOperationQueue.mainQueue.addOperationWithBlock(action)

fun epochNow(): Long = NSDate().timeIntervalSince1970.toLong()

/** Seconds since 1970 with fractions. */
fun secondsNow(): Double = NSDate().timeIntervalSince1970

/** launchd keeps standard error in the app's log. Sentry gets the line too. */
fun log(text: String) {
    fputs("${NSDate()} prism: $text\n", stderr)
    fflush(stderr)
    SentrySupport.log(text)
}

class Problem(message: String) : Exception(message)

/** For the popout: the server's text, safe to show. */
val Throwable.text: String get() = visible(message ?: toString())

object Files {
    val support = NSHomeDirectory() + "/Library/Application Support/Prism"
    val client = "$support/client"

    /** Makes a directory that only the owner can enter. */
    fun makePrivateDirectory(path: String) {
        NSFileManager.defaultManager.createDirectoryAtPath(path, true, mapOf<Any?, Any?>(NSFilePosixPermissions to 0x1C0), null)
        if (chmod(path, 0x1C0u) != 0) throw Problem("chmod $path: ${strerror(errno)?.toKString()}")
    }

    fun text(path: String): String? = NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)

    fun bytes(path: String): ByteArray? = NSData.dataWithContentsOfFile(path)?.toByteArray()

    /** Replaces the file as a whole. */
    fun write(path: String, bytes: ByteArray): Boolean = bytes.toNSData().writeToFile(path, atomically = true)
}

fun NSData.toByteArray(): ByteArray {
    val out = ByteArray(length.toInt())
    if (out.isNotEmpty()) out.usePinned { memcpy(it.addressOf(0), bytes, length) }
    return out
}

fun ByteArray.toNSData(): NSData =
    if (isEmpty()) NSData() else usePinned { NSData.create(bytes = it.addressOf(0), length = size.toULong()) }

/** Of an even number of hex digits, else null. */
fun hexBytes(text: String): ByteArray? {
    if (text.length % 2 != 0) return null
    return ByteArray(text.length / 2) { (text.substring(it * 2, it * 2 + 2).toIntOrNull(16) ?: return null).toByte() }
}

fun url(text: String?): NSURL? = text?.let { NSURL.URLWithString(it) }

/** A link that a notification may open: only the web. */
fun webUrl(text: String): NSURL? = url(text)?.takeIf { it.scheme?.lowercase() in setOf("http", "https") && it.host != null }

/** How long ago, in words. */
object Ago {
    private fun formatter(units: NSRelativeDateTimeFormatterUnitsStyle, isNamed: Boolean) = NSRelativeDateTimeFormatter().apply {
        unitsStyle = units
        dateTimeStyle = if (isNamed) NSRelativeDateTimeFormatterStyleNamed else NSRelativeDateTimeFormatterStyleNumeric
    }

    private val narrow = formatter(NSRelativeDateTimeFormatterUnitsStyleAbbreviated, isNamed = false)
    private val named = formatter(NSRelativeDateTimeFormatterUnitsStyleFull, isNamed = true)
    private val short = formatter(NSRelativeDateTimeFormatterUnitsStyleShort, isNamed = true)

    private fun NSRelativeDateTimeFormatter.text(epoch: Long, now: Long): String =
        localizedStringForDate(NSDate.dateWithTimeIntervalSince1970(epoch.toDouble()), NSDate.dateWithTimeIntervalSince1970(now.toDouble()))

    /** "2h ago" */
    fun narrow(epoch: Long, now: Long): String = narrow.text(epoch, now)

    /** "yesterday", "2 hours ago" */
    fun named(epoch: Long, now: Long): String = named.text(epoch, now)

    /** "in 9 min.", with words for less than a minute. */
    fun short(epoch: Long, now: Long): String = when {
        epoch - now in 1..44 -> "in a moment"
        now - epoch in 0..44 -> "just now"
        else -> short.text(epoch, now)
    }
}

private val timeOfDay = NSDateFormatter().apply { dateStyle = NSDateFormatterNoStyle; timeStyle = NSDateFormatterMediumStyle }
private val dayOfYear = NSDateFormatter().apply { dateStyle = NSDateFormatterMediumStyle; timeStyle = NSDateFormatterNoStyle }

fun timeText(epoch: Long): String = timeOfDay.stringFromDate(NSDate.dateWithTimeIntervalSince1970(epoch.toDouble()))

fun dayText(epoch: Long): String = dayOfYear.stringFromDate(NSDate.dateWithTimeIntervalSince1970(epoch.toDouble()))

fun requestId(): String = PrismClient.requestId()


/** One line per part of `prism self-test`. */
fun reportSelfTest(part: String, failures: List<String>): Boolean {
    println(if (failures.isEmpty()) "self-test passed: $part" else "self-test FAILED: $part: ${failures.joinToString()}")
    return failures.isEmpty()
}

/** Calls something of Apple's that says with an NSError why it failed. */
fun orThrow(call: (error: CPointer<ObjCObjectVar<NSError?>>) -> Boolean) = memScoped {
    val error = alloc<ObjCObjectVar<NSError?>>()
    if (!call(error.ptr)) throw Problem(error.value?.localizedDescription ?: "failed")
}

fun <T> NSLock.withLock(action: () -> T): T {
    lock()
    try {
        return action()
    } finally {
        unlock()
    }
}

/** Runs one block after the other, away from the main thread. */
class SerialQueue(name: String) {
    val queue: dispatch_queue_t = dispatch_queue_create(name, null)

    fun async(action: () -> Unit) = dispatch_async(queue, action)

    fun after(millis: Long, action: () -> Unit) = dispatch_after(dispatch_time(DISPATCH_TIME_NOW, millis * 1_000_000), queue, action)

    /** Never from a block of this queue. */
    fun <T> sync(action: () -> T): T {
        var result: Result<T>? = null
        dispatch_sync(queue) { result = runCatching(action) }
        return result!!.getOrThrow()
    }
}

/** Since the owner last used the keyboard, mouse or trackpad. */
fun idleSeconds(): Double =
    CGEventSourceSecondsSinceLastEventType(kCGEventSourceStateCombinedSessionState, ANY_INPUT)

/** kCGAnyInputEventType, a macro that Kotlin doesn't see. */
private const val ANY_INPUT = UInt.MAX_VALUE

/** Milliseconds of a clock that only goes forward. */
fun uptimeMillis(): Long = (NSProcessInfo.processInfo.systemUptime * 1000).toLong()
