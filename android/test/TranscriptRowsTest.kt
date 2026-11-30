// A turn's tools folded as the transcript shows them
// (assistant/core/TranscriptRows.kt), tools' cards hidden until the model
// shows them (Transcript.kt, show_ui's ToolResult), and the tool lines'
// icons as the bundled font has them.
//
//   ./kotlin test -m android (AppTest.kt)

import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.SettingCard
import at.quickme.prism.assistant.core.ShowUi
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.TranscriptRows
import at.quickme.prism.assistant.core.UiError
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

fun transcriptRowsChecks() {
    failed = 0

    // A tool's card is hidden, and the model is told its name.
    var t = Transcript()
        .after(Event.Said("Torch on and the weather"))
        .after(Event.ToolStarted("a", Tools.FLASHLIGHT, "Switching the flashlight"))
    val live = TranscriptRows.of(t.entries, running = true)
    val liveWork = live.last() as? TranscriptRows.Work
    check(liveWork != null && liveWork.live && liveWork.now?.label == "Switching the flashlight", "while a tool runs, the fold is live and says what runs")
    t = t.after(Event.ToolFinished("a", Tools.FLASHLIGHT, "Flashlight on.", SettingCard("flashlight", "Flashlight", "On", true)))
    val card = t.entries.last() as Entry.Ui
    check(card.hidden && card.trusted && card.label == "Switching the flashlight", "a tool's card is kept hidden, with its line's words")
    val ref = Transcript.cardRef(card.id)
    check(ref.startsWith("c") && ref.length <= 8 && t.cardEntry(ref)?.id == card.id, "the card is found by its short name")
    check(ref in Transcript.cardNote(card.id) && "ToolResult" in Transcript.cardNote(card.id), "the model is told how to show it")
    val thinking = TranscriptRows.of(t.entries, running = true).last() as TranscriptRows.Work
    check(thinking.live && thinking.now == null && thinking.key == live.last().key, "between tools it thinks, in the same row")

    // Done: the fold says what was done; a failure stays out.
    t = t.after(Event.ToolStarted("b", Tools.SEND_SMS, "Texting Anna"))
        .after(Event.ToolFinished("b", Tools.SEND_SMS, "no SIM", failed = true))
        .after(Event.ToolStarted("c", Tools.WEATHER, "Checking the weather here"))
        .after(Event.ToolFinished("c", Tools.WEATHER, "Sunny."))
        .after(Event.Answer("It's on; sunny."))
    val rows = TranscriptRows.of(t.entries, running = false)
    val kinds = rows.map { if (it is TranscriptRows.Work) "work" else (it as TranscriptRows.One).entry::class.simpleName }
    check(kinds == listOf("User", "work", "Step", "work", "Answer"), "folds around the failed tool, which stays out ($kinds)")
    val first = rows[1] as TranscriptRows.Work
    check(!first.live && first.summary == "Flashlight" && first.key == live.last().key, "the live row becomes the fold, under one key")
    check(TranscriptRows.title(first).startsWith("Worked"), "its title says it worked")
    check((rows[3] as TranscriptRows.Work).summary == "Weather", "the next fold says what it did")

    // Nothing ran: "Thinking…" until the answer, then nothing.
    val plain = Transcript().after(Event.Said("hi"))
    check((TranscriptRows.of(plain.entries, running = true).last() as? TranscriptRows.Work)?.lines?.isEmpty() == true, "a turn without tools thinks")
    check(TranscriptRows.of(plain.after(Event.Answer("Hi!")).entries, running = false).none { it is TranscriptRows.Work }, "and leaves no fold")

    // Old cards (shown before) still show.
    val old = Entry.Ui("tool:x", Tools.WEATHER, card.surface, trusted = true)
    check(TranscriptRows.of(listOf(old), running = false).single() is TranscriptRows.One, "a card stored before shows as it did")

    // Times and summaries.
    check(TranscriptRows.duration(4_200) == "4s" && TranscriptRows.duration(72_000) == "1m 12s" && TranscriptRows.duration(300) == "<1s", "durations")
    val many = listOf(Tools.MAIL_SEND, Tools.MATRIX_SEND, Tools.WEATHER, Tools.CALENDAR, Tools.ALARM).map { TranscriptRows.Line(it, it, it, false) }
    check(TranscriptRows.summary(many) == "Mail, Matrix, Weather +2", "at most three nouns, then a count")
    val timed = Transcript(listOf(Entry.User("e0", "x", at = 1_000), Entry.Step("s", Tools.ALARM, "Setting an alarm", running = false), Entry.Answer("e1", "Set.", at = 5_500)))
    check((TranscriptRows.of(timed.entries, false)[1] as TranscriptRows.Work).ms == 4_500L, "a fold's time runs from the request to the answer")
    val shownFirst = Transcript(timed.entries.take(2) + Entry.Ui("u", Tools.SHOW_UI, card.surface) + timed.entries.last())
    check((TranscriptRows.of(shownFirst.entries, false)[1] as TranscriptRows.Work).ms == 4_500L, "also when the model showed a surface before answering")

    // show_ui's ToolResult.
    val surface = """{"messages":[{"createSurface":{"surfaceId":"s1","catalogId":"https://prism.quickme.at/a2ui/catalog/v1","components":[{"id":"root","component":"ToolResult","call":"$ref"}]}}]}"""
    val args = Json.parseToJsonElement(surface) as JsonObject
    check(runCatching { ShowUi.plan(args, { null }, card = { t.cardEntry(it) != null }) }.isSuccess, "a ToolResult naming a card is shown")
    val wrong = Json.parseToJsonElement(surface.replace(ref, "cnope")) as JsonObject
    val why = try { ShowUi.plan(wrong, { null }, card = { t.cardEntry(it) != null }); null } catch (e: UiError) { e.message }
    check(why?.contains("no tool's card") == true, "a ToolResult naming no card is an error the model can fix")

    // Every tool's icon is in the font.
    val names = File("assets/material_symbols.txt").readLines().map { it.trim() }.toSet()
    val tools = Tools::class.java.declaredFields.filter { it.type == String::class.java && java.lang.reflect.Modifier.isStatic(it.modifiers) }
        .map { it.isAccessible = true; it.get(null) as String }
    val missing = (tools.map { Tools.symbol(it) } + listOf("psychology", "chevron_right")).filter { it !in names }
    check(tools.size > 30 && missing.isEmpty(), "every tool's icon is a Material Symbol ($missing)")

    println(if (failed == 0) "all passed" else "$failed failed")
    kotlin.check(failed == 0) { "TranscriptRows: $failed failed" }
}
