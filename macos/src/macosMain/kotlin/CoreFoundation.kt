package at.quickme.prism.mac

import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.CFTypeRef
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain

/** Lends [value] (a string, a map, …) to a function of Core Foundation. */
@Suppress("UNCHECKED_CAST")
fun <Ref : CFTypeRef, T> lend(value: Any, use: (Ref) -> T): T {
    val reference = CFBridgingRetain(value)!!
    return try {
        use(reference as Ref)
    } finally {
        CFRelease(reference)
    }
}

/** What a function of Core Foundation with Copy or Create in its name returned. */
fun taken(reference: CFTypeRef?): Any? = CFBridgingRelease(reference)

/** A constant such as kSecClass, for a map. */
fun constant(reference: CFTypeRef?): Any? = CFBridgingRelease(CFRetain(reference))
