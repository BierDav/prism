// The Subscriptions tab's schedules in words (core/Schedule.kt).
//
//   ./kotlin test -m android (AppTest.kt)

import at.quickme.prism.core.Schedule
import at.quickme.prism.shared.Automation
import at.quickme.prism.shared.MicroApp
import at.quickme.prism.shared.MicroAppCard
import at.quickme.prism.shared.Rule
import at.quickme.prism.shared.Rules
import at.quickme.prism.shared.SpaceOverview
import at.quickme.prism.shared.SpaceThread
import at.quickme.prism.shared.Subscription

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

    // --- Garden: subscriptions and automations are one list of rules (ADR 0002) ---
    val rules = Rules.of(
        listOf(Subscription("s1", title = "Theo's t3skills", urgency = "ring"), Subscription("s2", title = "Zed", enabled = false)),
        listOf(
            Automation("a1", name = "backup", triggerKind = "interval", intervalSecs = 300),
            Automation("a2", name = "Dash", microApp = MicroAppCard(title = "Dashboard")),
        ),
    )
    check(rules.map { it.key } == listOf("a-a1", "a-a2", "s-s1", "s-s2"), "one list, enabled first, by title: ${rules.map { it.key }}")
    check(rules.count { it is Rule.Watch } == 2 && rules.count { it is Rule.Run } == 2, "both kinds in the one list")
    check(rules.first { it.key == "s-s1" }.action == "Ring the phone", "a subscription's action notifies")
    check(Rules.automationTrigger(Automation("a1", triggerKind = "interval", intervalSecs = 300)) == "Every 5 min", "interval trigger")
    check(Rules.automationTrigger(Automation("a2")) == "Always on", "daemon trigger")
    check(rules.first { it.key == "a-a2" }.action == "Run script · serve Dashboard", "automation action names its micro-app")
    val spaces = listOf(SpaceOverview("sp-1", name = "preview", microAppName = "preview-app"))
    val apps = listOf(MicroApp("preview-app"), MicroApp("solo"))
    check(Rules.standaloneApps(apps, spaces).map { it.name } == listOf("solo"), "a Space's own app is not listed again")
    check(SpaceThread("thr-1", environmentId = "env a").appLink == "t3code://threads/env%20a/thr-1", "a Space thread opens in T3")
    check(SpaceThread("thr-1").appLink == null, "no environment, no T3 link")

    println(if (failed == 0) "all passed" else "$failed failed")
    kotlin.check(failed == 0) { "Subscriptions: $failed failed" }
}
