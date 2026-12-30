// The assistant harness (assistant/Harness.kt) against the real gateway on a
// plain JVM: Koog's tool loop end to end, with the real weather tool (Open-
// Meteo) and contacts and Matrix tools that only record what they were asked.
// Not part of `./gradlew :shared:jvmTest :android:testAndroidHostTest` (it needs the network and a key, and Koog's
// -jvm artifacts, where the app has the -android ones); run it by hand:
//
//   kotlinc … && ASSISTANT_URL=… ASSISTANT_API_KEY=… ASSISTANT_MODEL=… java … GatewayCheckKt
//
// (classpath: Koog's -jvm artifacts and the app's JVM libraries at the
// versions of ../../libs.versions.toml; see the comment at the end). It fails unless the model
// called the tools it should, without asking for confirmation, and kept the
// conversation across turns.

import at.quickme.prism.assistant.AssistAttachment
import at.quickme.prism.assistant.AssistantTool
import at.quickme.prism.assistant.Gateway
import at.quickme.prism.assistant.Harness
import at.quickme.prism.assistant.ToolOutput
import at.quickme.prism.assistant.WeatherService
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.ContactEntry
import at.quickme.prism.assistant.core.ContactsCard
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.MessageCard
import at.quickme.prism.assistant.core.SystemPrompt
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Weather
import at.quickme.prism.assistant.stringParam
import ai.koog.prompt.message.Message
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking

private val sent = ArrayList<Pair<String, String>>()
private val edited = ArrayList<Pair<String, String>>()

private val tools = listOf(
    object : AssistantTool(Tools.WEATHER, "Current weather and forecast for a place, or for where the phone is.",
        optional = listOf(stringParam("place", "A town or city; leave out for the phone's location"))) {
        override suspend fun run(args: Args): ToolOutput {
            val card = WeatherService.forPlace(args.optString("place") ?: "Vienna")
            return ToolOutput(Weather.summary(card), card)
        }
    },
    object : AssistantTool(Tools.FIND_CONTACTS, "Find contacts by name; returns names and numbers.",
        required = listOf(stringParam("query", "Part of the name"))) {
        override suspend fun run(args: Args): ToolOutput {
            val q = args.string("query")
            val found = listOf(ContactEntry("Anna Berger", "+43 660 1234567", "Mobile")).filter { it.name.contains(q, true) }
            return ToolOutput(if (found.isEmpty()) "No contact matches \"$q\"." else found.joinToString("\n") { "${it.name}: ${it.number} (${it.label})" }, ContactsCard(found))
        }
    },
    object : AssistantTool(Tools.MATRIX_SEND, "Send a Matrix message right away (no confirmation) to a room or person. Returns the event ID, which matrix_edit needs.",
        required = listOf(stringParam("room", "The room's or person's name, or the room ID"), stringParam("text", "The message"))) {
        override suspend fun run(args: Args): ToolOutput {
            val text = args.string("text")
            sent.add(args.string("room") to text)
            return ToolOutput("Sent to Anna Berger (room !anna:q.at, event \$e1). It can be edited with matrix_edit.", MessageCard(MessageCard.MATRIX, "Anna Berger", "!anna:q.at", text, eventId = "\$e1"))
        }
    },
    object : AssistantTool(Tools.MATRIX_EDIT, "Change the text of a Matrix message the owner sent.",
        required = listOf(stringParam("room", "The room ID"), stringParam("event_id", "The message's event ID"), stringParam("text", "The whole new text"))) {
        override suspend fun run(args: Args): ToolOutput {
            edited.add(args.string("room") + " " + args.string("event_id") to args.string("text"))
            return ToolOutput("Edited the message in Anna Berger to: ${args.string("text")}")
        }
    },
)

fun main(): Unit = runBlocking {
    val key = System.getenv("ASSISTANT_API_KEY") ?: error("set ASSISTANT_API_KEY")
    val harness = Harness(
        Gateway(System.getenv("ASSISTANT_URL") ?: error("Set ASSISTANT_URL"), key, System.getenv("ASSISTANT_MODEL") ?: error("Set ASSISTANT_MODEL"), "gateway-check"),
        tools,
        systemPrompt = { SystemPrompt.build(SystemPrompt.Context("Tuesday, 24 November 2026, 18:15", "Europe/Vienna", "gateway-check", matrix = true)) },
    )
    var history: List<Message> = emptyList()
    val events = ArrayList<Event>()
    suspend fun turn(text: String) {
        println("\n> $text")
        history = harness.run(history, text, emptyList(), { e -> events.add(e); println("  $e".take(400)) }, {})
    }
    var failed = 0
    fun check(ok: Boolean, what: String) { println((if (ok) "ok   " else "FAIL ") + what); if (!ok) failed++ }

    turn("What's the weather in Graz?")
    check(events.any { it is Event.ToolFinished && it.tool == Tools.WEATHER && !it.failed }, "the weather tool ran")
    check(events.last() is Event.Answer, "an answer came after it")

    turn("Text Anna that I'll be there at 6")
    check(sent.size == 1 && "6" in sent[0].second, "the message went out without asking: $sent")

    turn("Actually make it 7")
    check(edited.size == 1 && edited[0].first == "!anna:q.at \$e1" && "7" in edited[0].second && sent.size == 1, "the message was edited in place: $edited")
    check(history.size > 6, "the conversation kept its turns (${history.size} messages)")
    check(Harness.decode(Harness.encode(history)).size == history.size, "the conversation survives storage")

    // An image goes to the model as image input (the composer's attachments, the screenshot tool's capture).
    val image = java.io.File(System.getenv("ASSISTANT_IMAGE") ?: "res/drawable/ic_provider_antigravity.png")
    if (image.exists()) {
        val before = events.size
        history = harness.run(history, "What colours does this logo have? One short sentence.", listOf(AssistAttachment(image.readBytes(), "image/png", image.name)), { e -> events.add(e); println("  $e".take(400)) }, {})
        val answer = events.drop(before).filterIsInstance<Event.Answer>().lastOrNull()?.text.orEmpty()
        check(listOf("blue", "green", "yellow", "red").count { it in answer.lowercase() } >= 2, "the model saw the image: $answer")
        check(Harness.encode(history).length < 20_000, "the stored conversation leaves the image out")
    }
    harness.close()
    println(if (failed == 0) "all passed" else "$failed failed")
    exitProcess(if (failed == 0) 0 else 1)
}

// Classpath used: the app's JVM libraries (../../libs.versions.toml), with ai.koog's and
// kotlin-logging's -android artifacts replaced by their -jvm ones (the
// Android ones log through android.util.Log), plus kotlin-stdlib.
