package at.quickme.prism.mac.popout

/** A cron schedule in words for its common forms ("every 15 minutes", "weekdays at 07:00"). Others stay as they are. */
object CronText {
    fun describe(schedule: String): String {
        val fields = schedule.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (fields.size != 5 || fields[3] != "*") return schedule
        val (minute, hour, day, _, weekday) = fields
        val isEveryDay = day == "*" && weekday == "*"
        if (isEveryDay && hour == "*") return byMinute(minute) ?: schedule
        val at = number(minute, 0..59) ?: return schedule
        val step = step(hour)
        if (isEveryDay && step != null) {
            val every = if (step == 1) "every hour" else "every $step hours"
            return if (at == 0) every else "$every at :${two(at)}"
        }
        val hours = hour.split(',').map { number(it, 0..23) ?: return schedule }
        if (hours.size > 4) return schedule
        val times = hours.joinToString(prefix = "at ") { "${two(it)}:${two(at)}" }
        return when {
            isEveryDay -> "daily $times"
            day == "*" -> weekdays(weekday)?.let { "$it $times" }
            weekday == "*" -> number(day, 1..31)?.let { "monthly on the ${ordinal(it)} $times" }
            else -> null
        } ?: schedule
    }

    private fun byMinute(minute: String): String? {
        val step = if (minute == "*") 1 else step(minute)
        val at = number(minute, 0..59)
        return when {
            step == 1 -> "every minute"
            step != null -> "every $step minutes"
            at == 0 -> "hourly"
            at != null -> "hourly at :${two(at)}"
            else -> null
        }
    }

    private fun step(field: String): Int? = if (field.startsWith("*/")) field.drop(2).toIntOrNull()?.takeIf { it > 0 } else null

    private fun number(field: String, range: IntRange): Int? = field.toIntOrNull()?.takeIf { it in range }

    private val DAYS = listOf("Sundays", "Mondays", "Tuesdays", "Wednesdays", "Thursdays", "Fridays", "Saturdays")

    /** `1-5`, `0,6`, `1`, `1,3,5`. */
    private fun weekdays(field: String): String? {
        val days = field.split(',').flatMap { part ->
            val ends = part.split('-').map { number(it, 0..7) ?: return null }
            if (ends.size > 2 || ends.first() > ends.last()) return null
            (ends.first()..ends.last()).map { it % 7 }
        }.toSet()
        // Monday first.
        val sorted = days.sortedBy { (it + 6) % 7 }
        return when {
            days.size == 7 -> "daily"
            days == setOf(1, 2, 3, 4, 5) -> "weekdays"
            days == setOf(0, 6) -> "weekends"
            sorted.size == 1 -> "on ${DAYS[sorted.single()]}"
            else -> sorted.joinToString(prefix = "on ") { DAYS[it].take(3) }
        }
    }

    private fun two(number: Int): String = number.toString().padStart(2, '0')

    private fun ordinal(number: Int): String = when {
        number in 11..13 -> "${number}th"
        number % 10 == 1 -> "${number}st"
        number % 10 == 2 -> "${number}nd"
        number % 10 == 3 -> "${number}rd"
        else -> "${number}th"
    }
}
