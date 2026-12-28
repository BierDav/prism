package at.quickme.prism.mac.store

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import at.quickme.prism.mac.Config
import at.quickme.prism.mac.Files
import at.quickme.prism.mac.Notifications
import at.quickme.prism.mac.epochNow
import at.quickme.prism.mac.log
import at.quickme.prism.mac.mainScope
import at.quickme.prism.mac.text
import at.quickme.prism.mac.visible
import at.quickme.prism.mac.visibleLines
import at.quickme.prism.mac.visibleShort
import at.quickme.prism.shared.PushMessage
import at.quickme.prism.shared.RelayStream
import at.quickme.prism.shared.SeenKeys
import at.quickme.prism.shared.Severity
import at.quickme.prism.shared.T3Links
import at.quickme.prism.shared.Urgency
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.AppKit.NSSound
import platform.AppKit.NSWorkspace
import platform.AppKit.NSWorkspaceDidWakeNotification
import platform.AppKit.NSWorkspaceSessionDidBecomeActiveNotification
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSUserDefaults

/**
 * prism-events on the relay. A message refreshes the store and may notify; the stream resumes after
 * the last message seen, across restarts.
 */
internal class Push(private val config: Config, private val store: PrismStore) {
    private val defaults = NSUserDefaults.standardUserDefaults
    private val relay = RelayStream(
        base = { config.relayUrl },
        token = { Files.text(config.relayTokenFile)?.trim() },
        since = defaults.stringForKey(SINCE).orEmpty(),
        onSince = { defaults.setObject(it, SINCE) },
    )
    private val seen = SeenKeys(
        initial = defaults.stringArrayForKey(SEEN).orEmpty().filterIsInstance<String>(), limit = 500,
        onChange = { defaults.setObject(it, SEEN) },
    )

    fun start() {
        if (config.relayUrl.isEmpty() || config.relayTokenFile.isEmpty()) return
        // Both run for the app's life: the stream reconnects by itself.
        mainScope.launch {
            try {
                relay.messages.collect { if (seen.firstTime(it.key)) receive(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("push: ${e.text}")
            }
        }
        mainScope.launch {
            var isConnected = false
            relay.status.collect { status ->
                log("push: ${status.text}")
                // Whatever came while the stream was down.
                if (status.connected && !isConnected) store.refresh()
                isConnected = status.connected
            }
        }
        // After sleep, or back in the session, the old stream is likely dead.
        for (name in listOf(NSWorkspaceDidWakeNotification, NSWorkspaceSessionDidBecomeActiveNotification)) {
            NSWorkspace.sharedWorkspace.notificationCenter.addObserverForName(name, null, NSOperationQueue.mainQueue) { relay.reconnect() }
        }
    }

    private fun receive(message: PushMessage) {
        // Old news from the catch-up refreshes the list but notifies nobody.
        val isFresh = message.fresh(epochNow())
        when (message.type) {
            "alert.ended", "question.closed" -> Notifications.remove(listOf(message.notificationTag))
            "alert.firing" -> if (isFresh) notify(message, isLoud = Severity.of(message.severity) == Severity.CRITICAL)
            "agent.question", "agent.finished" -> if (isFresh) {
                notify(message, isLoud = message.type == "agent.question", T3Links.app(message.environmentId, message.threadId))
            }
            "notice" -> if (isFresh) notify(message, isLoud = false)
            "subscription.fired" -> if (isFresh) notifySubscription(message)
        }
        store.refresh()
    }

    private fun notify(message: PushMessage, isLoud: Boolean, link: String? = null) = Notifications.show(
        id = message.notificationTag, title = visible(message.title), body = visibleShort(message.body, 300), thread = "prism",
        loudness = if (isLoud) Notifications.Loudness.ACTIVE else Notifications.Loudness.PASSIVE, hasSound = isLoud,
        info = if (link == null) emptyMap<Any?, Any?>() else mapOf("link" to link),
    )

    /**
     * By urgency: silent without sound, normal as usual, urgent time-sensitive with sound, ring
     * time-sensitive with its sound repeated until the owner clicks it or opens the popout.
     */
    private fun notifySubscription(message: PushMessage) {
        val urgency = message.urgency.ifEmpty { Urgency.NORMAL }
        val isRing = urgency == Urgency.RING
        if (isRing) store.ringer.start()
        Notifications.show(
            id = message.notificationTag, title = visible(message.title), body = visibleLines(message.body).take(300),
            // Of `prism notify` or `prism ring` on a machine.
            subtitle = if (message.subscriptionId.isEmpty() && message.host.isNotEmpty()) "from ${visible(message.host)}" else null,
            thread = "prism-subscriptions",
            loudness = when (urgency) {
                Urgency.SILENT -> Notifications.Loudness.PASSIVE
                Urgency.URGENT, Urgency.RING -> Notifications.Loudness.URGENT
                else -> Notifications.Loudness.ACTIVE
            },
            hasSound = urgency != Urgency.SILENT, category = if (isRing) Notifications.RING else null,
            info = mapOf("subscription" to message.subscriptionId, "url" to message.url),
        )
    }

    private companion object {
        const val SINCE = "prismEventsSince"
        const val SEEN = "prismEventsSeen"
    }
}

/** Repeats a sound every 4 seconds, for at most 5 minutes, until the owner looks. */
@Stable
class Ringer {
    var isRinging by mutableStateOf(false)
        private set
    private var job: Job? = null

    fun start() {
        stop()
        val sound = NSSound.soundNamed("Sosumi") ?: NSSound.soundNamed("Glass") ?: return
        isRinging = true
        job = mainScope.launch {
            repeat(5 * 60 / 4) {
                delay(4000)
                sound.stop()
                sound.play()
            }
            stop()
        }
        job?.invokeOnCompletion { sound.stop() }
    }

    fun stop() {
        isRinging = false
        job?.cancel()
        job = null
    }
}
