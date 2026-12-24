// What a tool did, as the overlay's transcript shows it: one card per tool
// result, as Gemini renders its action cards (the Google app's robin action
// cards: a header with the app or kind and a subtitle "x • y", the content,
// and its buttons). Plain data, serializable, so a conversation reopened
// within the resume window shows the same cards; no Android here (tested on a
// plain JVM: android/tests/AssistantTest.kt).

package at.quickme.prism.assistant.core

import at.quickme.prism.shared.ModelChoice
import at.quickme.prism.shared.ProfileChoice
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface Card

/** Current weather and the forecast for [place] (Open-Meteo), in °C. */
@Serializable
@SerialName("weather")
data class WeatherCard(
    val place: String,
    val temperature: Double,
    val feelsLike: Double? = null,
    /** WMO weather code (Weather.condition). */
    val code: Int,
    val day: Boolean = true,
    val high: Double? = null,
    val low: Double? = null,
    val precipitationChance: Int? = null,
    val wind: Double? = null,
    val hours: List<HourForecast> = emptyList(),
    val days: List<DayForecast> = emptyList(),
) : Card

/** An hour of the forecast: "14:00", its temperature and weather code; its chance of rain and wind (km/h) where known. */
@Serializable
data class HourForecast(
    val time: String,
    val temperature: Double,
    val code: Int,
    val day: Boolean = true,
    val precipitationChance: Int? = null,
    val wind: Double? = null,
)

/** A day of the forecast: its short name ("Tue"), high, low, weather code. */
@Serializable
data class DayForecast(val day: String, val high: Double, val low: Double, val code: Int, val precipitationChance: Int? = null)

/** A phone call placed to [name] at [number]. */
@Serializable
@SerialName("call")
data class CallCard(val name: String, val number: String, val label: String = "") : Card

/**
 * A message sent: by SMS (to a number) or Matrix (to a room). A Matrix
 * message stays editable ([eventId], m.replace); an SMS can't be changed once
 * sent, only followed by a correction.
 */
@Serializable
@SerialName("message")
data class MessageCard(
    val channel: String,
    /** Who it went to, as shown: a contact's or room's name. */
    val to: String,
    /** The number (SMS) or room ID (Matrix). */
    val address: String,
    val text: String,
    /** The Matrix event of the original message, which edits replace. */
    val eventId: String = "",
    val edited: Boolean = false,
    val at: Long = 0,
    /** The radio hadn't confirmed it as sent (an SMS that may still go out). */
    val unconfirmed: Boolean = false,
) : Card {
    val editable: Boolean get() = channel == MATRIX && eventId.isNotEmpty()

    companion object {
        const val SMS = "sms"
        const val MATRIX = "matrix"
    }
}

/** Messages read from a conversation (SMS thread or Matrix room). */
@Serializable
@SerialName("thread")
data class ThreadCard(
    val channel: String,
    val title: String,
    val messages: List<ThreadMessage>,
    /** Where a reply goes: the number (SMS) or the room ID (Matrix). */
    val address: String = "",
) : Card

@Serializable
data class ThreadMessage(
    val from: String,
    val text: String,
    val at: Long,
    val mine: Boolean = false,
    val address: String = "",
)

/** Several conversations at a glance: the latest line of each. */
@Serializable
@SerialName("threads")
data class ThreadListCard(val channel: String, val threads: List<ThreadMessage>) : Card

/** An alarm set in the clock app; [days] are 1 (Sunday) … 7 (Saturday), empty for once. */
@Serializable
@SerialName("alarm")
data class AlarmCard(val hour: Int, val minute: Int, val label: String = "", val days: List<Int> = emptyList()) : Card

/** A timer of [seconds] started at [startedAt] (epoch ms). */
@Serializable
@SerialName("timer")
data class TimerCard(val seconds: Int, val label: String = "", val startedAt: Long = 0) : Card

/**
 * A device setting or action, as Gemini's "Settings • Flashlight" card: what
 * ([kind]: flashlight, dnd, volume, media, app, link, navigation, home), a
 * title, a subtitle, and its state where it has one; [ref] names what it is
 * about where the title can't (a Google Home device's ID).
 */
@Serializable
@SerialName("setting")
data class SettingCard(val kind: String, val title: String, val subtitle: String = "", val on: Boolean? = null, val ref: String = "") : Card

/** Contacts found. */
@Serializable
@SerialName("contacts")
data class ContactsCard(val contacts: List<ContactEntry>) : Card

@Serializable
data class ContactEntry(val name: String, val number: String, val label: String = "")

/** Calendar events. */
@Serializable
@SerialName("events")
data class EventsCard(val events: List<EventEntry>) : Card

@Serializable
data class EventEntry(
    val title: String,
    val start: Long,
    val end: Long,
    val allDay: Boolean = false,
    val location: String = "",
    /** The calendar's event ID, which opens it (0: unknown). */
    val id: Long = 0,
)

/**
 * A new T3 thread a chat started, as the chat shows it (ADR 0007): its
 * title, a line with its state and Open in T3. Its [agentId] once the
 * leading worker started it (empty until then: the phone asks again with
 * [requestId]). The chat stays the assistant's; the thread's live status
 * shows in the chat's status pager when [status] (StatusThreads).
 */
@Serializable
@SerialName("handoff")
data class HandoffCard(
    val request: String,
    val requestId: String,
    val agentId: String = "",
    val project: String = "auto",
    val title: String = "",
    /** A follow-up into an existing thread rather than a new agent. */
    val followUp: Boolean = false,
    /** Why the start failed; empty while it starts or once it runs. */
    val failed: String = "",
    /** The machine the owner named for the agent; empty: T3 picks one. */
    val machine: String = "",
    /** The T3 placement profile (id or label) the owner named for the agent; empty: T3's own default. */
    val profile: String = "",
    /** Pictures from the initial request still need to be sent once [agentId] is bound. */
    val pendingPictures: Boolean = false,
    /** Attach the thread's live status to the chat once it starts (the start tools' `status`). */
    val status: Boolean = false,
    /** The leader already has the request queued (start_t3_agent's answer): no need to wait to know it. */
    val queued: Boolean = false,
) : Card

/** T3 agents listed. */
@Serializable
@SerialName("agents")
data class AgentsCard(val agents: List<AgentEntry>) : Card

@Serializable
data class AgentEntry(val id: String, val title: String, val state: String, val target: String = "")

/** A screenshot the assistant took of the phone's screen. */
@Serializable
@SerialName("screenshot")
data class ScreenshotCard(val name: String = "Screenshot") : Card

/**
 * A subscription saved or deleted (create_subscription, delete_subscription):
 * what it watches, its cron [schedule] in [timezone], and its urgency
 * (shared/'s Urgency); Open shows it on the Subscriptions tab.
 */
@Serializable
@SerialName("subscription")
data class SubscriptionCard(
    /** The subscription's ID (not `id`: a component's own). */
    val subscriptionId: String,
    val title: String,
    val description: String = "",
    val schedule: String = "",
    val timezone: String = "",
    val urgency: String = "normal",
    val enabled: Boolean = true,
    /** It replaced the subscription of the same id. */
    val replaced: Boolean = false,
    val deleted: Boolean = false,
) : Card

/**
 * The launch's model for T3 placement profile [profile] (its ID or label, as
 * T3 resolves it), or null for none: T3 then places the agent with its own
 * default.
 */
fun t3ProfileModel(profile: String?): ModelChoice? =
    profile?.trim()?.takeIf { it.isNotEmpty() }?.let { ProfileChoice(it).model }
