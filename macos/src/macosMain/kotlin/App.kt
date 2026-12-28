// The app that launchd keeps running: everything it watches and shows, and
// what notifications and phone links open.

package at.quickme.prism.mac

import androidx.compose.runtime.snapshotFlow
import at.quickme.prism.mac.calls.CallPanel
import at.quickme.prism.mac.calls.PhoneCalls
import at.quickme.prism.mac.ferry.ClickNLoad
import at.quickme.prism.mac.ferry.FerryCaptchas
import at.quickme.prism.mac.ferry.FerryDownloads
import at.quickme.prism.mac.popout.Tab
import at.quickme.prism.mac.store.PrismStore
import at.quickme.prism.mac.trackpad.TrackpadGestures
import at.quickme.prism.mac.wifi.Hotspot
import kotlinx.coroutines.launch
import platform.AppKit.NSApplication
import platform.AppKit.NSApplicationActivationPolicy
import platform.AppKit.NSApplicationDelegateProtocol
import platform.AppKit.NSWorkspace
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreServices.LSSetDefaultHandlerForURLScheme
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSBundle
import platform.Foundation.NSNotification
import platform.Foundation.NSURL
import platform.Foundation.stringByRemovingPercentEncoding
import platform.UserNotifications.UNNotification
import platform.UserNotifications.UNNotificationDefaultActionIdentifier
import platform.UserNotifications.UNNotificationPresentationOptionBanner
import platform.UserNotifications.UNNotificationPresentationOptionList
import platform.UserNotifications.UNNotificationPresentationOptionSound
import platform.UserNotifications.UNNotificationPresentationOptions
import platform.UserNotifications.UNNotificationResponse
import platform.UserNotifications.UNUserNotificationCenter
import platform.UserNotifications.UNUserNotificationCenterDelegateProtocol
import platform.darwin.NSObject

private val PHONE_SCHEMES = setOf("tel", "telprompt", "callto")

/** Runs AppKit until the app quits, with [delegate], which AppKit itself doesn't keep. */
fun runApp(delegate: NSApplicationDelegateProtocol? = null) {
    val app = NSApplication.sharedApplication
    app.setActivationPolicy(NSApplicationActivationPolicy.NSApplicationActivationPolicyAccessory)
    app.setDelegate(delegate)
    app.run()
    app.setDelegate(null)
}

class App(private val config: Config) : NSObject(), NSApplicationDelegateProtocol, UNUserNotificationCenterDelegateProtocol {
    private val store = PrismStore(config)
    private val hotspot = Hotspot(config.hotspotKeyFile)
    private val clickNLoad = ClickNLoad(config.ferry)
    private val captchas = FerryCaptchas(config.ferry)
    private val downloads = FerryDownloads(config.ferry)
    private val calls = PhoneCalls(config.hotspotKeyFile.takeIf { config.calls == true }) { hotspot.advertising != null }
    private lateinit var menuBar: MenuBar

    override fun applicationDidFinishLaunching(notification: NSNotification) {
        menuBar = MenuBar(config.host, store, hotspot, MacUpdates.state)
        UNUserNotificationCenter.currentNotificationCenter().setDelegate(this)
        Notifications.registerCategories()
        Notifications.askPermission()
        store.start()
        hotspot.start()
        calls.onChange = CallPanel(calls)::update
        mainScope.launch { snapshotFlow { hotspot.advertising }.collect { calls.hotspotChanged() } }
        calls.start()
        clickNLoad.start()
        captchas.start()
        downloads.start()
        TrackpadGestures().start()
        becomePhoneHandler()
        MacUpdates.shown {
            !menuBar.popout.isVisible && calls.call == null && !store.ringer.isRinging &&
                !downloads.isDownloading && idleSeconds() > 300
        }
    }

    // --- Phone links ---

    private fun becomePhoneHandler() {
        val bundle = CFBridgingRetain(NSBundle.mainBundle.bundleIdentifier ?: return)
        for (scheme in PHONE_SCHEMES) {
            val name = CFBridgingRetain(scheme)
            @Suppress("UNCHECKED_CAST")
            LSSetDefaultHandlerForURLScheme(name as CFStringRef, bundle as CFStringRef)
            CFRelease(name)
        }
        CFRelease(bundle)
    }

    override fun application(application: NSApplication, openURLs: List<*>) =
        openURLs.filterIsInstance<NSURL>().mapNotNull(::phoneNumber).forEach(store::dial)

    // --- Notifications ---

    /**
     * One about an agent opens its thread in T3 Code. A subscription's stops the ringing and opens its
     * link, else the Inbox, which shows what automations sent (ADR 0002).
     */
    override fun userNotificationCenter(
        center: UNUserNotificationCenter, didReceiveNotificationResponse: UNNotificationResponse, withCompletionHandler: () -> Unit,
    ) {
        val info = didReceiveNotificationResponse.notification.request.content.userInfo
        val isOpened = didReceiveNotificationResponse.actionIdentifier == UNNotificationDefaultActionIdentifier
        onMain {
            if (isOpened) {
                (info["ferryCaptcha"] as? String)?.let(captchas::open)
                (info["ferryDownload"] as? String)?.let(downloads::open)
            }
            url(info["link"] as? String)?.takeIf { it.scheme == "t3code" || it.scheme == "https" }?.let(NSWorkspace.sharedWorkspace::openURL)
            if (info["subscription"] is String) {
                store.ringer.stop()
                val link = (info["url"] as? String)?.let(::webUrl)
                if (isOpened) if (link != null) NSWorkspace.sharedWorkspace.openURL(link) else menuBar.open(Tab.INBOX)
            }
        }
        withCompletionHandler()
    }

    /** Shown even while the popout is open. */
    override fun userNotificationCenter(
        center: UNUserNotificationCenter, willPresentNotification: UNNotification, withCompletionHandler: (UNNotificationPresentationOptions) -> Unit,
    ) = withCompletionHandler(UNNotificationPresentationOptionBanner or UNNotificationPresentationOptionList or UNNotificationPresentationOptionSound)
}

/** The number in a phone link, such as `tel:+43%20660;ext=1`. */
internal fun phoneNumber(url: NSURL): String? {
    if (url.scheme?.lowercase() !in PHONE_SCHEMES) return null
    val raw = url.resourceSpecifier.orEmpty().trimStart('/').substringBefore(';').substringBefore('?')
    @Suppress("CAST_NEVER_SUCCEEDS")
    val number = (raw as platform.Foundation.NSString).stringByRemovingPercentEncoding ?: raw
    return number.trim().ifEmpty { null }
}
