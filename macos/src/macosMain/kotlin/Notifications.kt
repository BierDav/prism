package at.quickme.prism.mac

import platform.UserNotifications.UNAuthorizationOptionAlert
import platform.UserNotifications.UNAuthorizationOptionSound
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationCategory
import platform.UserNotifications.UNNotificationCategoryOptionCustomDismissAction
import platform.UserNotifications.UNNotificationInterruptionLevel
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNNotificationSound
import platform.UserNotifications.UNUserNotificationCenter
import platform.CoreFoundation.CFBooleanGetValue
import platform.CoreFoundation.CFBooleanRef
import platform.CoreFoundation.CFRelease
import platform.Foundation.CFBridgingRetain
import platform.Security.SecTaskCopyValueForEntitlement
import platform.Security.SecTaskCreateFromSelf

/** What Prism shows in macOS's notification centre. */
object Notifications {
    enum class Loudness { PASSIVE, ACTIVE, URGENT }

    /** A category that tells when it is dismissed, so that dismissing stops the ringing. */
    const val RING = "prism-subscription-ring"

    private val center get() = UNUserNotificationCenter.currentNotificationCenter()

    fun askPermission() = center.requestAuthorizationWithOptions(UNAuthorizationOptionAlert or UNAuthorizationOptionSound) { _, _ -> }

    fun registerCategories() = center.setNotificationCategories(
        setOf(
            UNNotificationCategory.categoryWithIdentifier(
                RING, emptyList<Any>(), emptyList<Any>(), UNNotificationCategoryOptionCustomDismissAction,
            ),
        ),
    )

    fun show(
        id: String,
        title: String,
        body: String,
        thread: String,
        loudness: Loudness = Loudness.ACTIVE,
        hasSound: Boolean = false,
        subtitle: String? = null,
        category: String? = null,
        info: Map<Any?, *> = emptyMap<Any?, Any?>(),
    ) {
        val content = UNMutableNotificationContent().apply {
            setTitle(title)
            setBody(body)
            subtitle?.let(::setSubtitle)
            category?.let(::setCategoryIdentifier)
            setThreadIdentifier(thread)
            setUserInfo(info)
            if (hasSound) setSound(UNNotificationSound.defaultSound)
            setInterruptionLevel(
                when (loudness) {
                    Loudness.PASSIVE -> UNNotificationInterruptionLevel.UNNotificationInterruptionLevelPassive
                    Loudness.ACTIVE -> UNNotificationInterruptionLevel.UNNotificationInterruptionLevelActive
                    Loudness.URGENT ->
                        if (isTimeSensitive) UNNotificationInterruptionLevel.UNNotificationInterruptionLevelTimeSensitive
                        else UNNotificationInterruptionLevel.UNNotificationInterruptionLevelActive
                },
            )
        }
        center.addNotificationRequest(UNNotificationRequest.requestWithIdentifier(id, content, null)) { error ->
            error?.let { log("notification $id: ${it.localizedDescription}") }
        }
    }

    fun remove(ids: List<String>) {
        center.removeDeliveredNotificationsWithIdentifiers(ids)
        center.removePendingNotificationRequestsWithIdentifiers(ids)
    }

    /** Needs an entitlement, which an app signed by install.sh doesn't have. */
    private val isTimeSensitive: Boolean by lazy {
        val task = SecTaskCreateFromSelf(null) ?: return@lazy false
        val name = CFBridgingRetain("com.apple.developer.usernotifications.time-sensitive")
        @Suppress("UNCHECKED_CAST")
        val value = SecTaskCopyValueForEntitlement(task, name as platform.CoreFoundation.CFStringRef, null) as CFBooleanRef?
        val isAllowed = value != null && CFBooleanGetValue(value)
        value?.let { CFRelease(it) }
        CFRelease(name)
        CFRelease(task)
        isAllowed
    }
}
