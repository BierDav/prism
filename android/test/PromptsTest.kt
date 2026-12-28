// Every prompt the assistant sends, rendered with example inputs into
// android/prompts/ (README.md there), so they can be read in one place. The
// test fails when the code and the folder differ: after changing a prompt,
// write the folder again with
//
//   PRISM_WRITE_PROMPTS=1 ./gradlew :android:testAndroidHostTest --tests '*PromptsTest'
//
// and commit both. android/prompts/eval/eval-router.py sends the router
// request written here to System One.

package at.quickme.prism.assistant

import at.quickme.prism.assistant.core.AttachmentSummary
import at.quickme.prism.assistant.core.ChatLabel
import at.quickme.prism.assistant.core.ChatLabels
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.JevProtocol
import at.quickme.prism.assistant.core.JevQuestion
import at.quickme.prism.assistant.core.Matrix
import at.quickme.prism.assistant.core.ProjectPick
import at.quickme.prism.assistant.core.SystemPrompt
import at.quickme.prism.assistant.core.T3AssistantPrompt
import at.quickme.prism.assistant.core.ThreadEnglish
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.shared.CatalogProject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class PromptsTest {
    private val pretty = Json { prettyPrint = true }

    private fun json(e: JsonElement) = pretty.encodeToString(JsonElement.serializer(), e) + "\n"

    private fun request(state: String, questions: List<JevQuestion>): JsonElement =
        buildJsonObject { put("request", Json.parseToJsonElement(JevProtocol.encodeRequest(state, questions))) }

    private fun md(title: String, about: String, vararg sections: Pair<String, String>): String = buildString {
        append("<!-- Written by android/test/PromptsTest.kt from the code: edit the code, then write this folder again (README.md). -->\n\n")
        append("# ").append(title).append("\n\n").append(about.trim()).append("\n")
        for ((heading, body) in sections) {
            append("\n## ").append(heading).append("\n\n")
            append("````text\n").append(body.trimEnd()).append("\n````\n")
        }
    }

    private val sample = SystemPrompt.Context(
        now = "Saturday, 19 December 2026, 13:05",
        timeZone = "Europe/Vienna",
        device = "david-pixel",
        battery = "64%, not charging",
        matrix = true,
        screen = "Under the overlay the owner has Chrome open (orf.at).",
        appActions = true,
    )

    private val earlier = "Owner: Turn all the lights on.\nPrism: Done: Dresser, Bedroom Light, Table Led on."

    /** Each file of android/prompts/ (but README.md and eval/), by its path there. */
    private fun files(): Map<String, String> {
        val states = listOf(
            Triple("Was ist der Mindestlohn in Österreich?", "", 0),
            Triple("And off again.", earlier, 0),
            Triple("Löse diese Prüfung", "", 1),
            Triple("Exam t3", "Owner: Test\nPrism: I can see a laptop screen.", 2),
        )
        val stateExamples = buildJsonArray {
            for ((utterance, before, attachments) in states) add(buildJsonObject {
                put("utterance", utterance)
                if (before.isNotEmpty()) put("earlier", before)
                if (attachments > 0) put("attachments", attachments)
                put("state", JevProtocol.state(utterance, before, attachments))
            })
        }
        val transcript = listOf(
            Event.Said("Check if the photo made it through"),
            Event.Answer("I can see the photo on your screen, but I can't tell whether it made it through."),
        ).fold(Transcript()) { t, e -> t.after(e) }
        val handoff = T3AssistantPrompt.format(
            "T3",
            "Under the overlay the owner has Google Photos open.",
            listOf(AttachmentSummary("Photo 2026-12-18 07.57.40.jpg", "image/jpeg", ByteArray(0), size = 3_145_728)),
        ) + AssistantLevelCoordinator.earlierConversation(transcript)
        val rooms = listOf(
            Matrix.Room("!papa:quickme.at", "Papa (WA)", direct = true) to listOf(
                Matrix.Message("\$1", "@papa:quickme.at", "Papa", "Kommst du morgen?", 0),
                Matrix.Message("\$2", "@owner:quickme.at", "David", "Weiß ich noch nicht", 0),
            ),
        )
        return linkedMapOf(
            "level1/router.json" to json(request(JevProtocol.state(states[0].first), JevProtocol.ROUTER_QUESTIONS)),
            "level1/state.json" to json(stateExamples),
            "level1/multi.json" to json(request(JevProtocol.state("Mach das Licht an und ruf Mama an"), JevProtocol.MULTI_QUESTIONS)),
            "level1/smart-home.json" to json(request(
                JevProtocol.state("Dimm die Lampe", earlier),
                JevProtocol.smartHomeQuestions(listOf("Bedroom", "Living Room", "Bedroom Light", "Table Led", "Dresser")),
            )),
            "level1/device-setting.json" to json(request(JevProtocol.state("Ton wieder an"), JevProtocol.DEVICE_SETTING_QUESTIONS)),
            "level1/message-plan.md" to md(
                "Level 1: writing a message",
                "A message Level 1 sends itself (\"Schreib Papa, dass ich morgen komme\") is written by one tool-less call " +
                    "to the text model picked on the Phone tab (else dictation's), with the rooms Level 1 found and their " +
                    "last 8 messages. It answers with JSON only.",
                "User message" to JevProtocol.messagePlan("Schreib Papa, dass ich morgen komme", rooms, "@owner:quickme.at"),
            ),
            "level2/quick.md" to md(
                "Level 2: Koog, the quick tier",
                "What Koog is told on every turn the owner starts (overlay, watch, buds): Level 1 didn't do it itself and " +
                    "didn't send it to a T3 thread. Its tools: `prism_run` (the phone's lookups and phone management, the " +
                    "smart home, the web, the owner's accounts), `take_screenshot` when the screen may be read, the T3 " +
                    "thread tools (ThreadTools: read, message and watch the owner's threads), `escalate_to_t3` (a new thread, " +
                    "the chat staying Koog's), `show_thread_status` (a thread's live status in the chat, or not), " +
                    "`live_mode` (Live on or off) and `set_microphone_mute` (its microphone). " +
                    "The last lines change with the phone (time, battery, screen, a call).",
                "System prompt" to SystemPrompt.quickAnswer(sample),
                "escalate_to_t3 (tool description)" to SystemPrompt.ESCALATE_T3,
                "status (the start tools' parameter)" to SystemPrompt.STATUS_PARAM,
                "live_mode (tool description)" to SystemPrompt.LIVE_MODE,
                "muted (live_mode's parameter)" to SystemPrompt.LIVE_MODE_MUTED,
                "set_microphone_mute (tool description)" to SystemPrompt.MIC_MUTE,
            ),
            "level2/background.md" to md(
                "Level 2: Koog in the background",
                "What Koog is told when a wait it set is met (Waiter) and it runs with no one looking, with every phone, " +
                    "Matrix, T3 (the thread tools among them), browser, wait and subscription tool.",
                "System prompt" to SystemPrompt.build(sample.copy(background = true)),
            ),
            "level3/t3-thread.md" to md(
                "Level 3: what a new T3 thread gets",
                "A thread Level 1 starts (the owner named T3, or the router said `agent`) gets the owner's words " +
                    "in English (level3/english.md), the screen under the overlay, the files (the screenshot, what was " +
                    "attached, what was attached earlier in the conversation), and the conversation's last 8 lines; its live status is attached to the chat. " +
                    "One Koog starts with `escalate_to_t3` gets the request Koog wrote instead of the owner's words. " +
                    "Either way the chat stays the assistant's: the thread gets a card in it, nothing more is sent into it.",
                "First message" to handoff,
            ),
            "level3/english.md" to md(
                "Level 3: the owner's words in English",
                "T3 threads are written to in English, whatever language the owner speaks. Where the assistant's model " +
                    "writes to one, its own prompt says so. A thread Level 1 starts gets the owner's words as they are, so " +
                    "a fast model translates them first: the message and what the owner said in the lines before it, each " +
                    "in a call of its own, for at most ten seconds. Without an answer the thread gets them untranslated.",
                "System prompt" to ThreadEnglish.SYSTEM,
                "User message" to "Mach im Prism-Repo die Schrift im Chat größer",
            ),
            "chat-labels.md" to md(
                "Chat labels",
                "Each chat in the recent-chats strip gets an icon and a word from one call to the text model. The real " +
                    "prompt ends with every Material Symbols icon name; here three stand in for them.",
                "System prompt" to ChatLabels.system(listOf("call", "partly_cloudy_day", "badge")),
                "User message" to ChatLabels.user(
                    "Was ist der Mindestlohn in Österreich?",
                    listOf("web_search"),
                    listOf(ChatLabel("partly_cloudy_day", "Linz")),
                ),
            ),
            "level3/project-pick.md" to md(
                "Level 3: which project a new thread is about",
                "Before a thread starts, the phone asks a fast model which of the owner's T3 projects the request is " +
                    "about (the same prompt as the leader's, worker/src/magic.rs), for at most two seconds.",
                "System prompt" to ProjectPick.SYSTEM,
                "User message" to checkNotNull(ProjectPick.prompt(
                    listOf(
                        CatalogProject("prism", "Prism", machines = listOf("david-mm-linz", "david-server")),
                        CatalogProject("quay", "Quay", machines = listOf("david-mm-linz")),
                    ),
                    "Change the wake word in Prism",
                )),
            ),
        )
    }

    @Test
    fun theFolderShowsEveryPromptAsTheCodeSendsIt() {
        val root = File("prompts")
        assertTrue(File(root, "README.md").isFile, "android/prompts/README.md is missing (the test runs in android/)")
        val write = System.getenv("PRISM_WRITE_PROMPTS") == "1" || System.getProperty("prism.writePrompts") == "true"
        val stale = ArrayList<String>()
        for ((path, text) in files()) {
            val file = File(root, path)
            if (write) {
                file.parentFile?.mkdirs()
                file.writeText(text)
            } else if (!file.isFile || file.readText() != text) {
                stale.add(path)
            }
        }
        assertEquals(
            emptyList(), stale,
            "android/prompts/ differs from the code; write it again: PRISM_WRITE_PROMPTS=1 ./gradlew :android:testAndroidHostTest --tests '*PromptsTest'",
        )
    }
}
