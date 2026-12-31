// What the assistant and Live can do to a T3 thread besides reading and
// writing it (organize_thread): T3's own pin, snooze, settle, archive and
// mark unread, by the names T3 gives them. Here: how long a snooze lasts, and
// what to say of what was done. T3 decides whether it can be done now, and
// its reason goes back to the model (docs/live-watches.md).
//
// No Android here (tested on a plain JVM: android/test/ThreadActionsTest.kt).

package at.quickme.prism.assistant.core

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object ThreadActions {
    val ACTIONS = listOf("snooze", "unsnooze", "settle", "unsettle", "pin", "unpin", "archive", "unarchive", "mark_unread")

    /** `until` for a snooze only the owner ends. */
    const val FOREVER = "forever"

    /** When a snoozed thread comes back. */
    sealed interface Wake {
        data class At(val time: Instant) : Wake
        data object Never : Wake
        /** What is wrong with what was asked for. */
        data class Wrong(val why: String) : Wake
    }

    /**
     * The end of a snooze from [now]: [days] later at the same time of day,
     * [hours] later, or [until] (a local date, which is [MORNING], a local
     * time, or [FOREVER]). One of them: a snooze without an end is never a guess.
     */
    fun wake(days: Long?, hours: Long?, until: String, now: ZonedDateTime): Wake {
        if (listOf(days != null, hours != null, until.isNotBlank()).count { it } != 1) {
            return Wake.Wrong("Say how long to snooze it with exactly one of days, hours or until; ask the owner if they didn't say.")
        }
        val at = when {
            days != null -> if (days in 1..MAX_DAYS) now.plusDays(days).toInstant() else return Wake.Wrong("days is 1 to $MAX_DAYS.")
            hours != null -> if (hours in 1..MAX_DAYS * 24) now.plusHours(hours).toInstant() else return Wake.Wrong("hours is 1 to ${MAX_DAYS * 24}.")
            until.trim().equals(FOREVER, ignoreCase = true) -> return Wake.Never
            else -> time(until.trim(), now) ?: return Wake.Wrong("until is a local date or time such as 2027-01-04 or 2027-01-04T09:00, or \"$FOREVER\".")
        }
        return if (at > now.toInstant()) Wake.At(at) else Wake.Wrong("That time has passed: until must be in the future.")
    }

    private fun time(text: String, now: ZonedDateTime): Instant? =
        runCatching { OffsetDateTime.parse(text).toInstant() }.getOrNull()
            ?: runCatching { LocalDateTime.parse(text).atZone(now.zone).toInstant() }.getOrNull()
            ?: runCatching { LocalDate.parse(text).atTime(MORNING, 0).atZone(now.zone).toInstant() }.getOrNull()

    /** What the model hears once T3 did [action] to the thread [title]. */
    fun done(action: String, title: String, wake: Wake?, now: ZonedDateTime): String {
        val name = title.trim().take(120).ifEmpty { "the thread" }.let { if (it == "the thread") it else "\"$it\"" }
        return when (action) {
            "snooze" -> if (wake is Wake.At) "T3 snoozed $name until ${DAY.format(wake.time.atZone(now.zone))}." else "T3 snoozed $name until the owner wakes it."
            "unsnooze" -> "T3 woke $name: it is open again."
            "settle" -> "T3 settled $name."
            "unsettle" -> "T3 reopened $name."
            "pin" -> "T3 pinned $name."
            "unpin" -> "T3 unpinned $name."
            "archive" -> "T3 archived $name."
            "unarchive" -> "T3 took $name out of the archive."
            else -> "T3 marked $name unread."
        }
    }

    private const val MAX_DAYS = 365L

    /** The hour a date alone means, as T3's own presets have it. */
    private const val MORNING = 9
    private val DAY = DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy 'at' HH:mm", Locale.ENGLISH)
}
