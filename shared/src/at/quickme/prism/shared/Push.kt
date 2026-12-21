package at.quickme.prism.shared

import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Prism's push (docs/prism-api.md, "Push"): the ntfy topic prism-events on
// the owner's relay, read with the device's relay token. A push only
// notifies; the API stays the source of truth, so a lost message is repaired
// by the next list call.

/** One prism-events message (the ntfy message's `message` field). */
@Serializable
data class PushMessage(
    val v: Int = 0,
    /** `alert.firing`, `alert.ended`, `agent.started`, `agent.question`, `question.closed`,
     *  `agent.finished`, `thread.finished`, `thread.cleared`, `notice`,
     *  `app.release`, `app.settings`, `subscription.fired`,
     *  or something newer. */
    val type: String = "",
    /** Drop a message whose key was handled ([SeenKeys]). */
    val key: String = "",
    val time: Long = 0,
    /** Plain text. */
    val title: String = "",
    val body: String = "",
    val severity: String = "",
    val alertId: Long = 0,
    val agentId: String = "",
    val questionId: String = "",
    val host: String = "",
    val environmentId: String = "",
    val threadId: String = "",
    val state: String = "",
    @SerialName("package") val packageName: String = "",
    val versionCode: Long = 0,
    val device: String = "",
    /** subscription.fired: the link to open. */
    val url: String = "",
    /** subscription.fired: the subscription and the notification's [Urgency]. */
    val subscriptionId: String = "",
    val urgency: String = "",
) {
    /** Recent enough to notify: old news from a catch-up only refreshes. */
    fun fresh(now: Long): Boolean = time == 0L || now - time < 15 * 60

    /** The tag to show or remove its notification by: one per alert, per
     *  thread for agents (a question and its answer), per key otherwise. */
    val notificationTag: String
        get() = when (type) {
            "alert.firing", "alert.ended" -> "alert-$alertId"
            "agent.question", "agent.finished", "question.closed" -> "agent-" + agentId.ifEmpty { threadId }.ifEmpty { key }
            // One per thread: its next turn's replaces the last, and
            // thread.cleared takes it back.
            "thread.finished", "thread.cleared" -> "thread-" + threadId.ifEmpty { key }
            // One per notification, the event's id.
            "subscription.fired" -> "subscription-$key"
            else -> key
        }

    /** thread.finished and thread.cleared: the turn they are about, the same in both. */
    val turn: String
        get() = key.removePrefix("$type:")

    /**
     * thread.cleared: whether it takes back the thread's notification showing
     * [shownTurn] (null: posted by an app too old to record it), posted at
     * [shownAt] (milliseconds). A later turn's notification stays.
     */
    fun clears(shownTurn: String?, shownAt: Long): Boolean =
        if (shownTurn != null) shownTurn == turn else shownAt <= time * 1000

    companion object {
        /** The message in an ntfy message's body, or null when it is not one of version 1. */
        fun parse(body: String): PushMessage? = try {
            PrismClient.json.decodeFromString(serializer(), body).takeIf { it.v == 1 && it.type.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
    }
}


/**
 * The [PushMessage.notificationTag] of the push that announced notification [eventId]
 * (`subscription.fired`, whose key the leader makes `subscription.fired:<eventId>`): dismissing
 * the notification in the Inbox removes it from the shade too.
 */
fun subscriptionNotificationTag(eventId: String): String =
    PushMessage(type = "subscription.fired", key = "subscription.fired:$eventId").notificationTag

/** The keys of the messages already handled, at most [limit]; [onChange]
 *  keeps them (newest last) across restarts. */
class SeenKeys(initial: List<String>, private val limit: Int, private val onChange: (List<String>) -> Unit) {
    private val keys = ArrayDeque(initial.filter { it.isNotEmpty() }.takeLast(limit))

    /** Whether [key] is new, remembering it; an empty key is always new. */
    fun firstTime(key: String): Boolean {
        if (key.isEmpty()) return true
        if (key in keys) return false
        keys.addLast(key)
        while (keys.size > limit) keys.removeFirst()
        onChange(keys.toList())
        return true
    }
}

/** The stream's state, for a status line. */
data class RelayStatus(val connected: Boolean, val text: String)

/**
 * Reads prism-events on the relay at [base] with [token] (null or empty: not
 * configured, tried again every minute). [messages] runs while collected:
 * it reconnects with backoff and resumes [since] the last message seen
 * ([onSince] keeps it), or `1h` on first start. [reconnect] drops the
 * current connection at once (new network, wake, new settings).
 *
 * [extraTopics] are read in the same subscription (ntfy's
 * `prism-events,a,b/json`, one connection, one `since`); their messages go
 * to [onOther], not to [messages]. If the relay refuses the subscription
 * (403) while it has extra topics, it reads prism-events alone for
 * [extrasRetrySeconds] (15 minutes), so a missing ACL entry for an extra
 * topic never costs Prism's push; then it reconnects with them, even if
 * prism-events' connection is still up. A reconnect resumes [since] the last
 * message seen, whatever its topic (ntfy looks the id up across topics), so
 * no message of prism-events is lost and those of the extra topics sent
 * meanwhile come then.
 */
class RelayStream(
    private val base: () -> String,
    private val token: () -> String?,
    since: String,
    private val onSince: (String) -> Unit,
) {
    private val _status = MutableStateFlow(RelayStatus(false, "not started"))
    val status: StateFlow<RelayStatus> = _status.asStateFlow()
    fun watchStatus(): Watchable<RelayStatus> = Watchable(status)

    private var since = since.ifEmpty { "1h" }
    private var current: Job? = null

    /** More topics to read with prism-events (Android: the Google Messages bridge's); asked at every connect. */
    var extraTopics: () -> List<String> = { emptyList() }

    /** A message of one of [extraTopics]: its topic and the ntfy message's text. Runs on the stream's coroutine: keep it short. */
    var onOther: (topic: String, message: String) -> Unit = { _, _ -> }

    /** Until when (Unix seconds) the extra topics are left out after the relay refused them. */
    private var extrasRefusedUntil = 0L

    /** How long the extra topics are left out after the relay refused them. */
    var extrasRetrySeconds = 15 * 60L

    fun reconnect() {
        current?.cancel()
    }

    val messages: Flow<PushMessage> = channelFlow {
        // A wait that reconnect() cuts short, like a connection.
        suspend fun pause(ms: Long) {
            val job = launch { delay(ms) }
            current = job
            job.join()
            current = null
        }
        var backoff = 2_000L
        while (true) {
            val url = base().trimEnd('/')
            val token = token()
            if (url.isEmpty() || token.isNullOrEmpty()) {
                _status.value = RelayStatus(false, "not configured (relay URL and token)")
                pause(60_000)
                continue
            }
            val started = epochSeconds()
            var wait: Long? = null
            val wanted = extraTopics().map { it.trim() }.filter { it.isNotEmpty() && it != TOPIC && it.none { c -> c == ',' || c == '/' } }.distinct()
            val suppressed = wanted.isNotEmpty() && started < extrasRefusedUntil
            val extras = if (suppressed) emptyList() else wanted
            val topics = (listOf(TOPIC) + extras).joinToString(",")
            val job = launch {
                try {
                    client.prepareGet("$url/$topics/json?since=${T3Links.encode(this@RelayStream.since)}") {
                        bearerAuth(token)
                    }.execute { response ->
                        val code = response.status.value
                        if (code == 403 && extras.isNotEmpty()) {
                            // An extra topic's ACL, most likely: prism-events alone, at once.
                            extrasRefusedUntil = epochSeconds() + extrasRetrySeconds
                            _status.value = RelayStatus(false, "not allowed to read $topics (relay ACL); reading $TOPIC alone")
                            wait = 0L
                            return@execute
                        }
                        if (code == 403) {
                            _status.value = RelayStatus(false, "not allowed to read $TOPIC (relay ACL)")
                            wait = 15 * 60_000L
                            return@execute
                        }
                        if (code != 200) throw IllegalStateException("HTTP $code from the relay")
                        _status.value = RelayStatus(true, "connected")
                        val input = response.bodyAsChannel()
                        while (true) {
                            val line = input.readLine() ?: break
                            val event = try {
                                PrismClient.json.parseToJsonElement(line).jsonObject
                            } catch (e: Exception) {
                                continue
                            }
                            if (event["event"]?.jsonPrimitive?.contentOrNull != "message") continue
                            val topic = event["topic"]?.jsonPrimitive?.contentOrNull ?: TOPIC
                            val text = event["message"]?.jsonPrimitive?.contentOrNull
                            if (topic == TOPIC) {
                                text?.let(PushMessage::parse)?.let { send(it) }
                            } else if (text != null && topic in extras) {
                                try {
                                    onOther(topic, text)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    // The handler's own problem: the stream goes on.
                                }
                            }
                            event["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }?.let {
                                this@RelayStream.since = it
                                onSince(it)
                            }
                        }
                        _status.value = RelayStatus(false, "reconnecting: the relay closed the stream")
                    }
                } catch (e: CancellationException) {
                    _status.value = RelayStatus(false, "reconnecting")
                    throw e
                } catch (e: Exception) {
                    _status.value = RelayStatus(false, "reconnecting: ${e.message ?: e::class.simpleName}")
                }
            }
            current = job
            // Reading prism-events alone: the extra topics again once their time is up.
            var retryExtras = false
            val timer = if (!suppressed) null else launch {
                delay(maxOf(0L, extrasRefusedUntil - epochSeconds()) * 1000)
                retryExtras = true
                job.cancel()
            }
            job.join()
            timer?.cancel()
            current = null
            if (retryExtras) wait = 0L
            wait?.let {
                pause(it)
                continue
            }
            if (epochSeconds() - started > 60) backoff = 2_000
            pause(backoff)
            backoff = minOf(backoff * 2, 120_000)
        }
    }

    /** [messages] for Swift. */
    fun watch(): Watchable<PushMessage> = Watchable(messages)

    companion object {
        const val TOPIC = "prism-events"

        // ntfy sends a keepalive every 45 s; longer silence means a dead link.
        private val client by lazy {
            platformHttpClient {
                expectSuccess = false
                install(HttpTimeout) {
                    connectTimeoutMillis = 15_000
                    socketTimeoutMillis = 120_000
                }
            }
        }
    }
}
