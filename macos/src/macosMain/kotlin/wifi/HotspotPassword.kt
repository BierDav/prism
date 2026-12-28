package at.quickme.prism.mac.wifi

import at.quickme.prism.mac.constant
import at.quickme.prism.mac.lend
import at.quickme.prism.mac.taken
import at.quickme.prism.mac.toByteArray
import at.quickme.prism.mac.toNSData
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.Foundation.NSData
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrLabel
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecReturnData
import platform.Security.kSecValueData

/**
 * The password of the phone's hotspot, for when macOS can't join it as a network that it knows:
 * Prism's item in the login keychain, one per network name. Never logged.
 */
object HotspotPassword {
    private const val SERVICE = "at.quickme.fleet.prism.wifi-hotspot"

    private fun item(ssid: String): Map<Any?, Any?> = mapOf(
        constant(kSecClass) to constant(kSecClassGenericPassword),
        constant(kSecAttrService) to SERVICE,
        constant(kSecAttrAccount) to ssid,
    )

    fun get(ssid: String): String? = memScoped {
        val result = alloc<CFTypeRefVar>()
        val query = item(ssid) + (constant(kSecReturnData) to constant(kCFBooleanTrue))
        val status = lend<CFDictionaryRef, _>(query) { SecItemCopyMatching(it, result.ptr) }
        if (status != errSecSuccess) return null
        (taken(result.value) as? NSData)?.toByteArray()?.decodeToString()
    }

    fun has(ssid: String): Boolean = get(ssid) != null

    /** Null removes it. False if the keychain refused. */
    fun set(ssid: String, password: String?): Boolean {
        lend<CFDictionaryRef, _>(item(ssid)) { SecItemDelete(it) }
        if (password.isNullOrEmpty()) return true
        val added = item(ssid) + mapOf(
            constant(kSecValueData) to password.encodeToByteArray().toNSData(),
            constant(kSecAttrLabel) to "Prism: Wi-Fi hotspot $ssid",
        )
        return lend<CFDictionaryRef, _>(added) { SecItemAdd(it, null) } == errSecSuccess
    }
}
