// The Subscriptions tab's schedules in words (core/Schedule.kt).
//
//   ./kotlin test -m android (AppTest.kt)

import at.quickme.prism.core.Schedule

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

private fun says(cron: String, words: String) {
    val got = Schedule.describe(cron)
    check(got == words, "\"$cron\" is \"$words\"" + if (got != words) " (got \"$got\")" else "")
}

internal fun subscriptionsChecks() {
    // --- Common forms ---
    says("* * * * *", "Every minute")
    says("*/15 * * * *", "Every 15 minutes")
    says("0/5 * * * *", "Every 5 minutes")
    says("*/1 * * * *", "Every minute")
    says("0 * * * *", "Every hour")
    says("5 * * * *", "Every hour at :05")
    says("0 */2 * * *", "Every 2 hours")
    says("30 */6 * * *", "Every 6 hours at :30")
    says("0 8 * * *", "At 8:00")
    says("30 7 * * *", "At 7:30")
    says("0 8,18 * * *", "At 8:00 and 18:00")
    says("0 8 * * 1-5", "At 8:00 on weekdays")
    says("0 10 * * 0,6", "At 10:00 on weekends")
    says("0 10 * * 6,7", "At 10:00 on weekends")
    says("0 9 * * 1", "At 9:00 on Mondays")
    says("0 9 * * mon,fri", "At 9:00 on Mondays and Fridays")
    says("0 9 * * 1,3,5", "At 9:00 on Mondays, Wednesdays and Fridays")
    says("0 9 * * 0", "At 9:00 on Sundays")
    says("0 9 * * 1-7", "At 9:00")
    says("*/5 8-18 * * 1-5", "Every 5 minutes from 8:00 to 18:59 on weekdays")
    says("* 9 * * *", "Every minute from 9:00 to 9:59")
    says("0 9 1 * *", "At 9:00 on the 1st of every month")
    says("0 9 2,22 * *", "At 9:00 on the 2nd and 22nd of every month")
    says("0 9 11 * *", "At 9:00 on the 11th of every month")
    says("0 18 24 12 *", "At 18:00 on 24 December")
    says("  */30   *  * * *  ", "Every 30 minutes")

    // --- Anything else stays as it is ---
    says("0,30 * * * *", "0,30 * * * *")
    says("0 9 1 * 1", "0 9 1 * 1")
    says("0 9 * * 1/2", "0 9 * * 1/2")
    says("61 * * * *", "61 * * * *")
    says("0 25 * * *", "0 25 * * *")
    says("@hourly", "@hourly")
    says("* * * *", "* * * *")
    says("", "")

    // --- How far away a run is ---
    val now = 1_800_000_000L
    check(Schedule.until(0, now) == "", "no next run, no words")
    check(Schedule.until(now + 10, now) == "now" && Schedule.until(now - 60, now) == "now", "due or overdue is now")
    check(Schedule.until(now + 12 * 60, now) == "in 12 min", "minutes")
    check(Schedule.until(now + 3 * 3600, now) == "in 3 h", "hours")
    check(Schedule.until(now + 3 * 86400, now) == "in 3 days", "days")

    println(if (failed == 0) "all passed" else "$failed failed")
    kotlin.check(failed == 0) { "Subscriptions: $failed failed" }
}
