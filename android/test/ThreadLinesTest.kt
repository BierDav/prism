// A T3 thread's status page, as the chat's status pager shows it
// (assistant/core/ThreadLines.kt): the thread's surface, checked, or the
// fallback (state, title and latest line).
//
//   ./gradlew :android:testAndroidHostTest

package at.quickme.prism

import androidx.a2ui.compose.ui.A2uiCatalog
import androidx.a2ui.model.catalog.A2uiFunctionCollection
import at.quickme.prism.assistant.a2ui.BodyText
import at.quickme.prism.assistant.a2ui.TextUi
import at.quickme.prism.assistant.a2ui.catalogComponents
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.PrismCatalog
import at.quickme.prism.assistant.core.ThreadLines
import at.quickme.prism.assistant.core.ThreadStatus
import at.quickme.prism.shared.ActivityItem
import at.quickme.prism.shared.Agent
import at.quickme.prism.shared.AgentActivity
import at.quickme.prism.shared.HtmlEmbed
import at.quickme.prism.shared.RunningThread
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

    /** Retry shows only for a thread whose workspace T3 couldn't prepare, and goes once T3 is at it again. */
    @Test
    fun onlyAFailedSetupCanBeRetried() {
        val setup = item("1", "command_execution", "$ Preparing workspace", "failed", "Workspace preparation failed")
        val why = item("2", "error", "Git command timed out.", "failed", "Workspace preparation failed")
        val waiting = item("3", "user_message", "go on").copy(runId = "run2")
        fun activity(state: String, vararg items: ActivityItem) = AgentActivity(Agent("a", state = state), items = items.toList())
        assertEquals(why, activity("failed", setup, why, waiting).failedSetup)
        assertNull(activity("finished", setup, why, waiting, item("4", "assistant_message", "Done.").copy(runId = "run2")).failedSetup, "the thread went on")
        val stopped = item("1", "command_execution", "$ Preparing workspace", "interrupted", "Workspace preparation interrupted")
        assertEquals(stopped, activity("failed", stopped).failedSetup)
        // Retried: T3 renames the step and cancels the error.
        val again = item("1", "command_execution", "$ Preparing workspace", "running", "Preparing workspace")
        assertNull(activity("failed", again, item("2", "error", "Git command timed out.", "cancelled", "Workspace preparation failed")).failedSetup)
        assertNull(activity("running", setup, why).failedSetup, "the agent works again, its steps lag")
        assertNull(activity("failed", item("1", "command_execution", "$ restic check", "failed", "restic check")).failedSetup)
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

    /** A thread Prism didn't start: its state as T3's scans saw it, its project for a line. */
    @Test
    fun aScannedThreadsFallbackSaysItsStateFromTheScans() {
        val waiting = RunningThread("t1", title = "Rotate keys", project = "fleet", status = "waiting")
        assertEquals(ThreadStatus.Fallback(ThreadStatus.State.WAITING, "Rotate keys", "fleet"), ThreadStatus.scanned(waiting, "attached as"))
        assertEquals(ThreadStatus.State.WORKING, ThreadStatus.scanned(waiting.copy(status = "starting"), "").state)
        assertEquals("attached as", ThreadStatus.scanned(waiting.copy(title = ""), "attached as").title)
        // Done only when a scan says so; listed by none after the page stopped asking: not found, never done.
        assertEquals(ThreadStatus.State.DONE, ThreadStatus.scanned(waiting.copy(status = "idle"), "").state)
        assertEquals(
            ThreadStatus.Fallback(ThreadStatus.State.MISSING, "Rotate keys", "Prism can't find this thread now."),
            ThreadStatus.scanned(null, "Rotate keys"),
        )
        assertEquals("T3 thread", ThreadStatus.scanned(null, "").title)
        // Until then (a launch whose agent row hasn't come): starting, not done.
        assertEquals(ThreadStatus.Fallback(ThreadStatus.State.WORKING, "Rotate keys", "Starting…"), ThreadStatus.fallback(null, "Rotate keys"))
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
