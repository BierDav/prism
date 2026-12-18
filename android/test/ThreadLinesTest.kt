// A T3 thread after a hand-off, as the chat shows it (assistant/core/ThreadLines.kt):
// the thread's items as transcript rows, follow-ups still sending, and the
// overlay's status (the thread's surface, checked, or the fallback).
//
//   ./kotlin test -m android

package at.quickme.prism

import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.model.catalog.A2uiFunctionCollection
import at.quickme.prism.assistant.a2ui.BodyText
import at.quickme.prism.assistant.a2ui.TextUi
import at.quickme.prism.assistant.a2ui.catalogComponents
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.PrismCatalog
import at.quickme.prism.assistant.core.ThreadAskPoll
import at.quickme.prism.assistant.core.ThreadLines
import at.quickme.prism.assistant.core.ThreadStatus
import at.quickme.prism.shared.ActivityItem
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.AgentActivity
import at.quickme.prism.shared.HtmlEmbed
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ThreadLinesTest {
    private fun item(id: String, type: String, text: String = "", status: String = "completed", title: String = "", truncated: Boolean = false) =
        ActivityItem(id, type = type, status = status, title = title, text = text, truncated = truncated)

    @Test
    fun itemsBecomeTheTranscriptsOwnRows() {
        val rows = ThreadLines.entries(
            listOf(
                item("1", "user_message", "Fix the backup"),
                item("2", "command_execution", "$ du -sh /var\n4G", title = ""),
                item("3", "file_change", status = "running", title = "Edit backup.sh"),
                item("4", "mcp_tool_call", "permission denied\nmore", status = "failed", title = "restic snapshots"),
                item("5", "assistant_message", "**Done.** The lock was stale.", truncated = true),
                item("6", "plan"),
            ),
        )
        assertEquals(
            listOf(
                Entry.User("t3:1", "Fix the backup"),
                Entry.Step("t3:2", "command_execution", "du -sh /var", running = false, failed = false),
                Entry.Step("t3:3", "file_change", "Edit backup.sh", running = true, failed = false),
                Entry.Step("t3:4", "mcp_tool_call", "restic snapshots", running = false, failed = true, detail = "permission denied"),
                Entry.Answer("t3:5", "**Done.** The lock was stale.…"),
                Entry.Step("t3:6", "plan", "plan", running = false, failed = false),
            ),
            rows,
        )
    }

    /** A page a thread showed (html_render, worker/src/html_embeds.rs) is a card, bounded; any other step stays a line. */
    @Test
    fun aPageTheThreadShowedIsACard() {
        val page = "<!doctype html><h1>Chart</h1>"
        val rows = ThreadLines.entries(
            listOf(
                item("1", "dynamic_tool", "{\"toolName\": \"html_render\"", title = "Render HTML")
                    .copy(embed = HtmlEmbed(title = " Sales ", height = 5000, state = HtmlEmbed.OK, html = page)),
                item("2", "dynamic_tool", title = "Render HTML").copy(embed = HtmlEmbed(title = "Huge", height = 10, state = HtmlEmbed.TOO_LARGE)),
                item("3", "dynamic_tool", title = "Render HTML").copy(embed = HtmlEmbed(title = "", state = "something new")),
                item("4", "dynamic_tool", title = "Render HTML")
                    .copy(embed = HtmlEmbed(title = "Over", height = 300, state = HtmlEmbed.OK, html = "x".repeat(ThreadLines.MAX_PAGE_CHARS + 1))),
                item("5", "dynamic_tool", title = "Other tool"),
            ),
        )
        assertEquals(
            listOf(
                Entry.Page("t3:1", "Sales", page, height = 2000, state = HtmlEmbed.OK),
                Entry.Page("t3:2", "Huge", "", height = 80, state = HtmlEmbed.TOO_LARGE),
                Entry.Page("t3:3", "HTML", "", height = 80, state = HtmlEmbed.UNAVAILABLE),
                Entry.Page("t3:4", "Over", "", height = 300, state = HtmlEmbed.TOO_LARGE),
                Entry.Step("t3:5", "dynamic_tool", "Other tool", running = false, failed = false),
            ),
            rows,
        )
    }

    /** Old workers send no `embed`; an old app ignores it (ignoreUnknownKeys, as PrismClient reads). */
    @Test
    fun theEmbedIsOptionalBothWays() {
        val json = Json { ignoreUnknownKeys = true }
        val old = json.decodeFromString(ActivityItem.serializer(), """{"id":"1","type":"dynamic_tool","status":"completed"}""")
        assertNull(old.embed)
        val new = json.decodeFromString(
            ActivityItem.serializer(),
            """{"id":"1","type":"dynamic_tool","embed":{"title":"T","height":300,"state":"ok","html":"<p>x</p>"}}""",
        )
        assertEquals(HtmlEmbed("T", 300, "ok", "<p>x</p>"), new.embed)
        assertEquals(HtmlEmbed("T", 100, "too_large"), json.decodeFromString(HtmlEmbed.serializer(), """{"title":"T","height":100,"state":"too_large"}"""))
    }

    @Test
    fun onlyTheLastAnswerOfARunningThreadStreams() {
        val running = item("2", "assistant_message", "Half **an", status = "running")
        assertEquals("t3:2", ThreadLines.streamingAnswer(listOf(item("1", "user_message", "Hi"), running), active = true))
        assertEquals(null, ThreadLines.streamingAnswer(listOf(running), active = false), "not once the thread stopped")
        assertEquals(null, ThreadLines.streamingAnswer(listOf(running, item("3", "command_execution", status = "running")), active = true), "not once a step follows it")
        assertEquals(null, ThreadLines.streamingAnswer(listOf(item("2", "assistant_message", "Done.")), active = true), "not a finished answer")
        assertEquals(null, ThreadLines.streamingAnswer(emptyList(), active = true))
    }

    @Test
    fun theLaunchRequestIsLeftOutAndAppendedContextCut() {
        val request = "Fix the backup\n\n[Earlier conversation]\nOwner: hi"
        val rows = ThreadLines.entries(
            listOf(
                item("1", "user_message", request),
                item("2", "assistant_message", "On it"),
                item("3", "user_message", "and the logs too\n\n[Screen context]\nSettings app"),
                item("4", "user_message", "   "),
                item("5", "assistant_message", "  "),
            ),
            launch = request,
        )
        assertEquals(listOf(Entry.Answer("t3:2", "On it"), Entry.User("t3:3", "and the logs too")), rows)
        // A request the server cut still counts as the launch.
        assertTrue(ThreadLines.isLaunch(item("1", "user_message", "Fix the", truncated = true), "Fix the backup"))
        assertTrue(!ThreadLines.isLaunch(item("1", "user_message", "Fix the"), "Fix the backup"))
        // A follow-up thread (no launch given) shows every message.
        assertEquals(2, ThreadLines.entries(listOf(item("1", "user_message", request), item("2", "user_message", "x"))).size)
        assertEquals("", ThreadLines.ownerWords("[Attachments]\n- a.png"))
    }

    @Test
    fun aFollowUpOfOnlyFilesStillShows() {
        val onlyFiles = "[Screen context]\nHome screen\n\n[Attachments]\n- Screenshot.jpg (image/jpeg, 10 bytes, screenshot)\n" +
            "- notes (draft).txt (text/plain, 12 bytes)\n```\n- not a file (x)\n```\n[not a block]\n```\n```\n- IMG_1.jpg (image/jpeg, 99 bytes)"
        assertEquals(listOf("notes (draft).txt", "IMG_1.jpg"), ThreadLines.attachedNames(onlyFiles))
        assertEquals(
            listOf(Entry.User("t3:1", "", attachments = listOf("notes (draft).txt", "IMG_1.jpg"))),
            ThreadLines.entries(listOf(item("1", "user_message", onlyFiles))),
        )
        // Only the screen as Prism sent it: no row.
        assertEquals(emptyList(), ThreadLines.entries(listOf(item("1", "user_message", "[Attachments]\n- s.jpg (image/jpeg, 1 bytes, screenshot)"))))
        // Words and files: the words, with the files' chips.
        assertEquals(listOf("a.pdf"), (ThreadLines.entries(listOf(item("1", "user_message", "see\n\n[Attachments]\n- a.pdf (application/pdf, 5 bytes)"))).single() as Entry.User).attachments)
    }

    @Test
    fun followUpsSendUntilTheThreadHasThem() {
        val before = listOf(item("1", "user_message", "first"), item("2", "assistant_message", "ok"))
        val known = ThreadLines.userMessages(before)
        val a = ThreadLines.Pending("check the logs", 1_000, known)
        val b = ThreadLines.Pending("and restart it", 2_000, known)
        assertEquals(listOf(a, b), ThreadLines.unsent(listOf(a, b), before, 3_000))
        // The thread has the second one first: it matches by its words.
        val one = before + item("3", "user_message", "and restart it\n\n[Screen context]\nx")
        assertEquals(listOf(a), ThreadLines.unsent(listOf(a, b), one, 3_000))
        // Words it changed: the next new message counts for the oldest.
        val two = one + item("4", "user_message", "Check the logs please")
        assertEquals(emptyList(), ThreadLines.unsent(listOf(a, b), two, 3_000))
        // One that never shows up goes after a while.
        assertEquals(emptyList(), ThreadLines.unsent(listOf(a), before, 1_000 + ThreadLines.PENDING_MS + 1))
    }

    @Test
    fun workingShowsOnlyWhenNothingElseRuns() {
        val running = Agent("a", state = "running")
        assertTrue(ThreadLines.working(null))
        assertTrue(ThreadLines.working(AgentActivity(running, items = listOf(item("1", "assistant_message", "x")))))
        assertTrue(!ThreadLines.working(AgentActivity(running, items = listOf(item("1", "command_execution", status = "running")))))
        assertTrue(ThreadLines.working(AgentActivity(running, items = listOf(item("1", "command_execution", status = "running"))), pending = 1))
        assertTrue(!ThreadLines.working(AgentActivity(Agent("a", state = "finished"))))
        assertTrue(!ThreadLines.working(AgentActivity(Agent("a", questionPending = true))))
        // Workers keep questionPending false: an open question still stops "Working…" and puts fallback into Waiting.
        assertFalse(ThreadLines.working(AgentActivity(running, items = listOf(item("1", "assistant_message", "x"))), asking = true))
        assertFalse(ThreadLines.working(null, asking = true))
    }

    @Test
    fun openQuestionWithQuestionPendingFalseStaysWaitingAndPersistsAcrossPolls() {
        val running = Agent("a", title = "Deploy", state = "running", questionPending = false)
        val activity = AgentActivity(running, items = listOf(item("1", "assistant_message", "Which cluster?")))

        // Waiting signal feeds both ThreadStatus.fallback and ThreadLines.working.
        assertTrue(ThreadStatus.waiting(running, hasQuestions = true))
        assertFalse(ThreadStatus.waiting(running, hasQuestions = false))
        assertEquals(ThreadStatus.State.WAITING, ThreadStatus.state(running, asking = true))
        assertEquals(ThreadStatus.State.WAITING, ThreadStatus.fallback(activity, "Deploy", asking = true).state)
        assertEquals(ThreadStatus.State.WORKING, ThreadStatus.fallback(activity, "Deploy", asking = false).state)
        assertFalse(ThreadLines.working(activity, asking = true))
        assertTrue(ThreadLines.working(activity, asking = false))
        // An ended agent stays Done/Failed even if an ask flag lags.
        assertEquals(ThreadStatus.State.FAILED, ThreadStatus.state(Agent("a", state = "failed"), asking = true))
        assertEquals(ThreadStatus.State.DONE, ThreadStatus.state(Agent("a", state = "finished"), asking = true))

        // Polling with questionPending = false: fetch on read 1, keep the open question across 1.5 s polls,
        // re-read after ASK_MS while active, and clear only when a fresh read no longer returns it.
        val poll = ThreadAskPoll(askIntervalMs = 10_000L)
        var openQuestions = emptyList<String>()

        // t = 0: first read fetches questions and finds q1.
        assertTrue(poll.shouldFetch(running, openQuestions.isNotEmpty(), nowMs = 0L))
        openQuestions = listOf("q1")
        poll.saw(running, openQuestions.isNotEmpty())

        // t = 1500 ms .. 9000 ms: no re-fetch yet, and q1 is NOT cleared.
        for (t in listOf(1_500L, 3_000L, 6_000L, 9_000L)) {
            assertFalse(poll.shouldFetch(running, openQuestions.isNotEmpty(), nowMs = t))
            assertEquals(listOf("q1"), openQuestions)
        }

        // t = 10_500 ms: ASK_MS elapsed while active -> fresh read runs; if still open, q1 stays.
        assertTrue(poll.shouldFetch(running, openQuestions.isNotEmpty(), nowMs = 10_500L))
        poll.saw(running, openQuestions.isNotEmpty())
        assertEquals(listOf("q1"), openQuestions)

        // t = 20_500 ms: fresh read returns empty -> q1 clears.
        assertTrue(poll.shouldFetch(running, openQuestions.isNotEmpty(), nowMs = 20_500L))
        openQuestions = emptyList()
        poll.saw(running, openQuestions.isNotEmpty())
        assertEquals(emptyList(), openQuestions)

        // While active with no open questions, still re-reads every ASK_MS to pick up newly opened questions.
        assertFalse(poll.shouldFetch(running, hasQuestions = false, nowMs = 25_000L))
        assertTrue(poll.shouldFetch(running, hasQuestions = false, nowMs = 30_500L))
        openQuestions = listOf("q2")
        poll.saw(running, openQuestions.isNotEmpty())

        // When the thread finishes while a question is still shown, trigger a fresh read immediately.
        val finished = Agent("a", state = "finished", questionPending = false)
        assertTrue(poll.shouldFetch(finished, openQuestions.isNotEmpty(), nowMs = 32_000L))
        openQuestions = emptyList()
        poll.saw(finished, openQuestions.isNotEmpty())
        assertFalse(poll.shouldFetch(finished, hasQuestions = false, nowMs = 50_000L))
    }

    @Test
    fun statusFallbackSaysStateTitleAndLatestLine() {
        assertEquals(ThreadStatus.Fallback(ThreadStatus.State.WORKING, "Fix the backup", "Starting…"), ThreadStatus.fallback(null, "Fix the backup"))
        val steps = AgentActivity(
            Agent("a", title = "Paperless backup", state = "running"),
            items = listOf(item("1", "assistant_message", "## Looking\nat it"), item("2", "command_execution", "$ restic check"), item("3", "user_message", "go on")),
        )
        assertEquals(ThreadStatus.Fallback(ThreadStatus.State.WORKING, "Paperless backup", "restic check"), ThreadStatus.fallback(steps, "x"))
        val answered = AgentActivity(Agent("a", state = "finished"), items = listOf(item("1", "assistant_message", "**Fixed**: the lock\nmore")))
        assertEquals(ThreadStatus.Fallback(ThreadStatus.State.DONE, "Hand-off", "Fixed: the lock"), ThreadStatus.fallback(answered, "Hand-off"))
        assertEquals(ThreadStatus.State.WAITING, ThreadStatus.fallback(AgentActivity(Agent("a", questionPending = true)), "").state)
        assertEquals(ThreadStatus.State.FAILED, ThreadStatus.state(Agent("a", state = "failed")))
        assertEquals(ThreadStatus.State.DONE, ThreadStatus.state(Agent("a", state = "stale")))
        assertEquals("T3 thread", ThreadStatus.fallback(AgentActivity(Agent("a", lastMessage = "Earlier answer")), "").title)
        assertEquals("Earlier answer", ThreadStatus.fallback(AgentActivity(Agent("a", lastMessage = "Earlier answer")), "").line)
        assertEquals("Edited backup_script.sh in docs", ThreadLines.plainLine("\n- Edited `backup_script.sh` in __[docs](https://x)__"))
    }

    private fun surface(components: String, catalog: String = PrismCatalog.ID) = Json.parseToJsonElement(
        """{"surfaceId":"theirs","catalogId":"$catalog","components":$components,"dataModel":{"step":"3 of 5"}}""",
    ) as JsonObject

    @Test
    fun statusSurfaceIsDisplayOnly() {
        val ok = ThreadStatus.surface(
            surface("""[{"id":"root","component":"Column","children":["t","d"]},{"id":"t","component":"Text","text":{"@path":"/step"}},{"id":"d","component":"Divider"}]"""),
            "t3-status:a",
        )
        assertNotNull(ok)
        assertEquals("t3-status:a", ok.surfaceId)
        assertTrue(!ok.sendDataModel)
        assertNull(ThreadStatus.surface(null, "s"))
        // The previews' surface (android/previews/Thread.kt): a heading, a bound line, a divider, an icon in a row.
        assertNotNull(
            ThreadStatus.surface(
                surface(
                    """[{"id":"root","component":"Column","children":["h","s","l","r"]},{"id":"h","component":"Text","text":"Backup","variant":"h4"},""" +
                        """{"id":"s","component":"Text","text":{"@path":"/step"}},{"id":"l","component":"Divider"},""" +
                        """{"id":"r","component":"Row","children":["i","t"],"align":"center"},{"id":"i","component":"Icon","name":"check"},""" +
                        """{"id":"t","component":"Text","text":"Lock removed","variant":"caption"}]""",
                ),
                "s",
            ),
        )
        // Components that act, fetch or accept input fall back.
        assertNull(ThreadStatus.surface(surface("""[{"id":"root","component":"Icon","name":"https://example.com/icon.svg"}]"""), "s"))
        assertNull(ThreadStatus.surface(surface("""[{"id":"root","component":"Icon","name":"check","url":"https://example.com/icon.svg"}]"""), "s"))
        assertNull(ThreadStatus.surface(surface("""[{"id":"root","component":"Button","child":"l","action":{"event":{"name":"run"}}},{"id":"l","component":"Text","text":"Run"}]"""), "s"))
        assertNull(ThreadStatus.surface(surface("""[{"id":"root","component":"Setting","name":"Wi-Fi","on":true}]"""), "s"))
        assertNull(ThreadStatus.surface(surface("""[{"id":"root","component":"Image","url":"https://example.com/x.png"}]"""), "s"))
        assertNull(ThreadStatus.surface(surface("""[{"id":"root","component":"TextField","label":"x"}]"""), "s"))
        // Not drawable: no root, another catalog, not a surface at all.
        assertNull(ThreadStatus.surface(surface("""[{"id":"top","component":"Text","text":"x"}]"""), "s"))
        assertNull(ThreadStatus.surface(surface("""[{"id":"root","component":"Text","text":"x"}]""", catalog = "https://example.com/c"), "s"))
        assertNull(ThreadStatus.surface(Json.parseToJsonElement("""{"components":"nope"}""") as JsonObject, "s"))
        assertNull(ThreadStatus.surface(surface("[]"), "s"))
    }

    @Test
    fun statusSurfaceAllowsUpToMaxComponents() {
        assertEquals(100, ThreadStatus.MAX_COMPONENTS)
        fun sized(count: Int): JsonObject {
            val children = (1 until count).map { "\"t$it\"" }.joinToString(",")
            val leaves = (1 until count).joinToString(",") { """{"id":"t$it","component":"Text","text":"line $it"}""" }
            return surface("""[{"id":"root","component":"Column","children":[$children]},$leaves]""")
        }
        assertNotNull(ThreadStatus.surface(sized(ThreadStatus.MAX_COMPONENTS), "s"))
        assertNull(ThreadStatus.surface(sized(ThreadStatus.MAX_COMPONENTS + 1), "s"))
    }

    @Test
    fun displayOnlyCatalogMatchesConstantAndRendersPlainBody() {
        val displayComponents = catalogComponents(displayOnly = true)
        assertEquals(ThreadStatus.DISPLAY_ONLY, displayComponents.map { it.name }.toSet())
        assertFalse("Image" in displayComponents.map { it.name })
        assertFalse("Button" in displayComponents.map { it.name })
        assertFalse("Tabs" in displayComponents.map { it.name })
        assertFalse("TextField" in displayComponents.map { it.name })

        val sample = "See [the failing run](https://ci.example/run/9) and https://ci.example/logs."
        val statusText = displayComponents.filterIsInstance<TextUi>().single()
        assertTrue(statusText.displayOnly)
        val rendered = assertIs<BodyText.Plain>(statusText.body(sample))
        assertEquals("See the failing run and https://ci.example/logs.", rendered.text.text)
        assertTrue(rendered.text.getLinkAnnotations(0, rendered.text.length).isEmpty())
        assertTrue(rendered.text.getStringAnnotations(0, rendered.text.length).isEmpty())

        val chatText = catalogComponents(displayOnly = false).filterIsInstance<TextUi>().single()
        assertFalse(chatText.displayOnly)
        assertEquals(BodyText.Markdown(sample), chatText.body(sample))
    }

    /** The renderer's catalog reads every component's properties: none may be null (PRISM-ANDROID-1). */
    @Test
    fun catalogBuildsWithEveryComponentsProperties() {
        for (displayOnly in listOf(false, true)) {
            val components = catalogComponents(displayOnly)
            for (component in components) {
                @Suppress("SENSELESS_COMPARISON")
                assertTrue(component.properties.none { it == null }, "${component.name} has a null property")
            }
            A2uiCatalog(catalogId = PrismCatalog.ID, components = components, functions = A2uiFunctionCollection(emptyList()))
        }
    }
}
