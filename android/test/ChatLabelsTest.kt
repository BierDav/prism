// The recent-chats strip's labels and which chats it shows
// (assistant/core/ChatLabels.kt, assistant/RecentChats.kt): the word as the
// strip shows it, an icon name the model made up mapped to a real one, the
// model's answer read, and which chats (RecentChatsTest.kt: for how long).
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.assistant.RecentChats
import at.quickme.prism.assistant.core.ChatLabel
import at.quickme.prism.assistant.core.ChatLabels
import java.io.File

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

fun chatLabelsChecks() {
    failed = 0
    val names = File("assets/material_symbols.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    check(names.size > 3000 && "partly_cloudy_day" in names && "call" in names, "every Rounded icon name is listed")

    // The word.
    check(ChatLabels.cleanWord("Vienna-Lisbon") == "Vienna", "the first of hyphenated words")
    check(ChatLabels.cleanWord("DADJOKE") == "Dadjoke", "shouting is calmed")
    check(ChatLabels.cleanWord("DemoMB") == "DemoMB", "a capital inside stays")
    check(ChatLabels.cleanWord("6:15") == "6:15", "a time keeps its colon")
    check(ChatLabels.cleanWord("  graz ") == "Graz", "trimmed and capitalised")
    check(ChatLabels.cleanWord("Kaiserschmarrnpfanne") == "Kaiserschmar", "at most 12 characters")
    check(ChatLabels.cleanWord("\"Wäsche!\"") == "Wäsche", "umlauts stay, punctuation goes")

    // The icon.
    check(ChatLabels.repairIcon("call", names) == "call", "a real name stays")
    check(ChatLabels.repairIcon("weather_partly_cloudy", names) == "partly_cloudy_day", "a known near miss")
    check(ChatLabels.repairIcon("phone", names) == "call", "an old Material Icons name")
    check(ChatLabels.repairIcon("timer_25", names) == "timer", "a number it made up goes")
    check(ChatLabels.repairIcon("Restaurant", names) == "restaurant", "case and spaces")
    check(ChatLabels.repairIcon("", names) == ChatLabels.FALLBACK_ICON, "nothing: the fallback")

    // The answer.
    check(
        ChatLabels.parse("{\"subject\": \"weather in Graz\", \"icon\": \"partly_cloudy_day\", \"word\": \"Graz\"}", names) ==
            ChatLabel("partly_cloudy_day", "Graz"),
        "the model's JSON",
    )
    check(
        ChatLabels.parse("Sure!\n```json\n{\"icon\": \"weather\", \"word\": \"Wien-Wetter\"}\n```", names) == ChatLabel("partly_cloudy_day", "Wien"),
        "JSON in a fence, repaired and cleaned",
    )
    check(ChatLabels.parse("no idea", names) == null, "no JSON, no label")
    check(ChatLabels.system(listOf("a", "b")).endsWith("a b"), "the names close the system prompt")
    val user = ChatLabels.user("Call mum", listOf("call_phone", "call_phone"), listOf(ChatLabel("alarm", "6:15")))
    check("call_phone" in user && user.indexOf("call_phone") == user.lastIndexOf("call_phone"), "each tool once")
    check("alarm, 6:15" in user, "the strip's other labels")

    // Which chats.
    val now = 1_000_000L
    val picked = RecentChats.pick(
        live = listOf(
            RecentChats.Live("running", "fix the build", now - 3600, now - 3000, running = true),
            RecentChats.Live("fresh", "weather", now - 120, now - 60, running = false),
        ),
        stored = listOf(
            RecentChats.Stored("fresh", "weather in Graz", now - 130, now - 100),
            RecentChats.Stored("other", "call mum", now - 600, now - 500),
            RecentChats.Stored("old", "taxes", now - 90_200, now - 90_000),
            RecentChats.Stored("shown", "an old chat", now - 99_000, now - 98_000),
        ),
        shown = "shown",
        nowSeconds = now,
    )
    check(picked.map { it.id } == listOf("fresh", "other", "running", "shown"), "the last day's, running and shown, newest first")
    check(picked.first().createdAt == now - 130 && picked.first().request == "weather", "a live chat keeps the earliest start and its own words")

    println(if (failed == 0) "all passed" else "$failed failed")
    kotlin.check(failed == 0) { "ChatLabels: $failed failed" }
}
