// A subscription's cron schedule (docs/prism-api.md, "Subscriptions": five
// fields, minute hour day-of-month month day-of-week) in words for the
// Subscriptions tab: the common forms ("every 15 minutes", "weekdays at
// 8:00"), and the expression itself for anything else. And how far away a
// run is ("in 12 min"). No Android here (android/test/SubscriptionsTest.kt).

package at.quickme.prism.core

object Schedule {
    private val DAYS = listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")
    private val DAY_NAMES = listOf("sun", "mon", "tue", "wed", "thu", "fri", "sat")
    private val MONTHS = listOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December",
    )

    /** [cron] in words, or the expression as it is when it isn't a common form. */
    fun describe(cron: String): String {
        val raw = cron.trim().replace(Regex("\\s+"), " ")
        val f = raw.split(" ")
        if (f.size != 5) return raw
        val (minute, hour, dom, month, dow) = f
        val days = days(dow) ?: return raw
        val dates = dates(dom, month) ?: return raw
        if (days.isNotEmpty() && dates.isNotEmpty()) return raw
        val on = days.ifEmpty { dates }
        val time = times(minute, hour) ?: return raw
        return listOf(time, on).filter { it.isNotEmpty() }.joinToString(" ")
            .replaceFirstChar { it.uppercase() }
    }

    /**
     * The minute and hour fields in words: "every 15 minutes", "every hour
     * at :05", "at 8:00 and 18:00", "every 15 minutes from 8:00 to 18:59";
     * null when they aren't a common form.
     */
    private fun times(minute: String, hour: String): String? {
        val m = number(minute, 59)
        val mStep = step(minute, 59)
        val hours = list(hour, 23)
        val hStep = step(hour, 23)
        val hRange = range(hour, 23)
        return when {
            minute == "*" && hour == "*" -> "every minute"
            mStep != null && hour == "*" -> every(mStep, "minute")
            m != null && hour == "*" -> if (m == 0) "every hour" else "every hour at :%02d".format(m)
            m != null && hStep != null -> every(hStep, "hour") + if (m == 0) "" else " at :%02d".format(m)
            m != null && hours != null -> "at " + and(hours.map { clock(it, m) })
            (mStep != null || minute == "*") && hRange != null ->
                every(mStep ?: 1, "minute") + " from ${clock(hRange.first, 0)} to ${clock(hRange.last, 59)}"
            minute == "*" && hours != null && hours.size == 1 -> "every minute from ${clock(hours[0], 0)} to ${clock(hours[0], 59)}"
            else -> null
        }
    }

    /** The day-of-week field: "" for every day, "on weekdays", "on Mondays and Fridays"; null if unusual. */
    private fun days(field: String): String? {
        if (field == "*" || field == "?") return ""
        val set = sortedSetOf<Int>()
        for (part in field.lowercase().split(",")) {
            val bounds = part.split("-")
            val ends = bounds.map { dayNumber(it) ?: return null }
            when (ends.size) {
                1 -> set.add(ends[0])
                2 -> {
                    val (a, b) = ends
                    // 5-7 is Friday to Sunday; 7 is Sunday as 0 is.
                    val end = if (b == 0 && a > 0) 7 else b
                    if (end < a) return null
                    for (d in a..end) set.add(d % 7)
                }
                else -> return null
            }
        }
        return when (set.toSet()) {
            (0..6).toSet() -> ""
            (1..5).toSet() -> "on weekdays"
            setOf(0, 6) -> "on weekends"
            else -> "on " + and(set.sortedBy { if (it == 0) 7 else it }.map { DAYS[it] + "s" })
        }
    }

    private fun dayNumber(s: String): Int? =
        s.toIntOrNull()?.takeIf { it in 0..7 }?.let { it % 7 } ?: DAY_NAMES.indexOf(s.take(3)).takeIf { it >= 0 && s.length == 3 }

    /** The day-of-month and month fields: "" for every day, "on the 1st", "on 24 December"; null if unusual. */
    private fun dates(dom: String, month: String): String? {
        if (dom == "*" || dom == "?") return if (month == "*") "" else null
        val days = list(dom, 31, from = 1) ?: return null
        val m = if (month == "*") null else number(month, 12, from = 1) ?: return null
        val day = and(days.map { if (m == null) ordinal(it) else "$it" })
        return if (m == null) "on the $day of every month" else "on $day ${MONTHS[m - 1]}"
    }

    private fun every(n: Int, unit: String) = if (n == 1) "every $unit" else "every $n ${unit}s"

    private fun number(s: String, max: Int, from: Int = 0): Int? = s.toIntOrNull()?.takeIf { it in from..max }

    /** "*\/n" or "0/n" (every n), null otherwise. */
    private fun step(s: String, max: Int): Int? {
        val (base, n) = s.split("/").takeIf { it.size == 2 } ?: return null
        if (base != "*" && base != "0") return null
        return n.toIntOrNull()?.takeIf { it in 1..max }
    }

    /** "8-18" as a range. */
    private fun range(s: String, max: Int): IntRange? {
        val (a, b) = s.split("-").takeIf { it.size == 2 }?.map { number(it, max) ?: return null } ?: return null
        return if (a <= b) a..b else null
    }

    /** "8" or "8,12,18": the values in order. */
    private fun list(s: String, max: Int, from: Int = 0): List<Int>? =
        s.split(",").map { number(it, max, from) ?: return null }.distinct().sorted().takeIf { it.size in 1..6 }

    private fun clock(hour: Int, minute: Int) = "%d:%02d".format(hour, minute)

    private fun ordinal(n: Int) = "$n" + when {
        n % 100 in 11..13 -> "th"
        n % 10 == 1 -> "st"
        n % 10 == 2 -> "nd"
        n % 10 == 3 -> "rd"
        else -> "th"
    }

    private fun and(items: List<String>): String = when (items.size) {
        0 -> ""
        1 -> items[0]
        else -> items.dropLast(1).joinToString(", ") + " and " + items.last()
    }

    /** How long until [unix]: "now", "in 12 min", "in 3 h", "in 2 days"; "" for 0 (unknown). */
    fun until(unix: Long, now: Long): String {
        if (unix <= 0) return ""
        val s = unix - now
        return when {
            s < 45 -> "now"
            s < 5400 -> "in ${(s + 30) / 60} min"
            s < 172800 -> "in ${(s + 1800) / 3600} h"
            else -> "in ${(s + 43200) / 86400} days"
        }
    }
}
