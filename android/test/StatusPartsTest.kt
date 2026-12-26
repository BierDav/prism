// The status components of Prism's catalog (PrismCatalog.status: Progress,
// Metric, Checklist): their JSON as docs/prism-mcp.md and the worker's
// validate_surface define it, checked by PrismCatalog.validate and let
// through the overlay's status check; and what they show (StatusParts).
//
//   ./gradlew :android:testAndroidHostTest

package at.quickme.prism

import at.quickme.prism.assistant.core.PrismCatalog
import at.quickme.prism.assistant.core.StatusParts
import at.quickme.prism.assistant.core.StatusParts.Step
import at.quickme.prism.assistant.core.Surface
import at.quickme.prism.assistant.core.ThreadStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StatusPartsTest {
    private fun surface(components: String, data: String = "{}") = Json.parseToJsonElement(
        """{"surfaceId":"status","catalogId":"${PrismCatalog.ID}","components":$components,"dataModel":$data}""",
    ) as JsonObject

    private fun errors(root: String, more: String = ""): List<String> {
        val raw = surface("[$root${if (more.isEmpty()) "" else ",$more"}]")
        return PrismCatalog.validate(Json.decodeFromJsonElement(Surface.serializer(), raw))
    }

    @Test
    fun progressTakesAFractionOrNothing() {
        assertEquals(emptyList(), errors("""{"id":"root","component":"Progress","value":0.4,"label":"2 of 5 steps"}"""))
        assertEquals(emptyList(), errors("""{"id":"root","component":"Progress"}"""), "indeterminate")
        assertEquals(emptyList(), errors("""{"id":"root","component":"Progress","value":{"@path":"/p"},"label":{"@path":"/l"}}"""))
        assertTrue(errors("""{"id":"root","component":"Progress","value":1.5}""").any { "from 0 to 1" in it })
        assertTrue(errors("""{"id":"root","component":"Progress","value":"half"}""").any { "a number or a binding" in it })
        assertTrue(errors("""{"id":"root","component":"Progress","value":0.2,"action":{"event":{"name":"x"}}}""").any { "no property \"action\"" in it })
    }

    @Test
    fun metricTakesAStringOrNumberAndATone() {
        assertEquals(emptyList(), errors("""{"id":"root","component":"Metric","label":"Tests","value":"412/415","tone":"warning"}"""))
        assertEquals(emptyList(), errors("""{"id":"root","component":"Metric","label":"p95","value":41.5,"unit":"ms","caption":"−12% since main","tone":"good"}"""))
        assertEquals(emptyList(), errors("""{"id":"root","component":"Metric","label":"Cost","value":{"@path":"/cost"}}"""))
        assertTrue(errors("""{"id":"root","component":"Metric","label":"x"}""").any { "needs \"value\"" in it })
        assertTrue(errors("""{"id":"root","component":"Metric","value":1}""").any { "needs \"label\"" in it })
        assertTrue(errors("""{"id":"root","component":"Metric","label":"x","value":true}""").any { "a string, a number or a binding" in it })
        assertTrue(errors("""{"id":"root","component":"Metric","label":"x","value":1,"tone":"great"}""").any { "neutral, good, warning, bad" in it })
    }

    @Test
    fun checklistTakesLabelledStatesOrABinding() {
        assertEquals(emptyList(), errors(
            """{"id":"root","component":"Checklist","title":"Plan","items":[{"label":"Reproduce","state":"done"},{"label":"Fix","state":"active"},""" +
                """{"label":{"@path":"/l"},"state":{"@path":"/s"}},{"label":"Docs","state":"skipped"},{"label":"Ship","state":"pending"},{"label":"CI","state":"failed"}]}""",
        ))
        assertEquals(emptyList(), errors("""{"id":"root","component":"Checklist","items":{"@path":"/steps"}}"""))
        assertTrue(errors("""{"id":"root","component":"Checklist","title":"x"}""").any { "needs \"items\"" in it })
        assertTrue(errors("""{"id":"root","component":"Checklist","items":[{"label":"x","state":"started"}]}""").any { "pending, active, done, failed, skipped" in it })
        assertTrue(errors("""{"id":"root","component":"Checklist","items":[{"label":"x"}]}""").any { "needs a \"state\"" in it })
        assertTrue(errors("""{"id":"root","component":"Checklist","items":[{"state":"done"}]}""").any { "needs a \"label\"" in it })
        assertTrue(errors("""{"id":"root","component":"Checklist","items":[{"label":"x","state":"done","onTap":"run"}]}""").any { "has no \"onTap\"" in it })
        assertTrue(errors("""{"id":"root","component":"Checklist","items":"all done"}""").any { "a list of {label, state} or a binding" in it })
    }

    @Test
    fun theOverlayDrawsThemAndStillNoActions() {
        // The SDK's StatusSummary as statusSurface() builds it (sdk/src/client.ts), plus a checklist bound to the data model.
        val mixed = surface(
            """[{"id":"root","component":"Column","children":["title","detail","progress","metrics","steps","more"]},
               {"id":"title","component":"Text","text":"Fixing the flaky upload test","variant":"h3"},
               {"id":"detail","component":"Text","text":"Bisecting the retry change"},
               {"id":"progress","component":"Progress","value":0.4,"label":"2 of 5 steps"},
               {"id":"metrics","component":"Row","children":["metric0","metric1"]},
               {"id":"metric0","component":"Metric","label":"Tests","value":"412/415","tone":"warning"},
               {"id":"metric1","component":"Metric","label":"Coverage","value":81,"unit":"%"},
               {"id":"steps","component":"Checklist","items":[{"label":"Reproduce","state":"done"},{"label":"Find the race","state":"active"}]},
               {"id":"more","component":"Checklist","title":"Later","items":{"@path":"/later"}}]""",
            """{"later":[{"label":"Ship","state":"pending"}]}""",
        )
        assertNotNull(ThreadStatus.surface(mixed, "t3-status:a"))
        val acting = surface(
            """[{"id":"root","component":"Column","children":["p","b"]},{"id":"p","component":"Progress","value":0.5},
               {"id":"b","component":"Button","child":"p","action":{"event":{"name":"run"}}}]""",
        )
        assertNull(ThreadStatus.surface(acting, "s"))
        assertNull(ThreadStatus.surface(surface("""[{"id":"root","component":"Progress","value":0.5,"action":{"event":{"name":"run"}}}]"""), "s"))
        assertNull(ThreadStatus.surface(surface("""[{"id":"root","component":"Metric","label":"x","value":1,"tone":"loud"}]"""), "s"))
    }

    @Test
    fun checklistStepsAndWhereTheyStand() {
        val raw = listOf(
            mapOf("label" to "Reproduce", "state" to "done"),
            mapOf("label" to "Find the race", "state" to "active"),
            mapOf("label" to mapOf("path" to "/x"), "state" to "pending"),
            mapOf("label" to "Fix", "state" to "odd"),
            "not an item",
        )
        val steps = StatusParts.steps(raw)
        assertEquals(listOf(Step("Reproduce", "done"), Step("Find the race", "active"), Step("Fix", "pending")), steps)
        assertEquals(2 to 3, StatusParts.position(steps))
        assertEquals(1 to 2, StatusParts.position(listOf(Step("a", "done"), Step("b", "pending"))))
        assertEquals(3 to 3, StatusParts.position(listOf(Step("a", "done"), Step("b", "skipped"), Step("c", "failed"))))
        assertNull(StatusParts.position(emptyList()))
        assertEquals(emptyList(), StatusParts.steps("nope"))
    }

    @Test
    fun manyStepsShowOnlyWhereItStands() {
        val few = (1..5).map { Step("s$it", "done") }
        assertEquals(few, StatusParts.shown(few))
        val many = (1..8).map { Step("s$it", if (it < 4) "done" else if (it == 4) "active" else "pending") }
        assertEquals(listOf(Step("s4", "active")), StatusParts.shown(many))
        val broken = many.map { if (it.label == "s2") it.copy(state = "failed") else it }
        assertEquals(listOf(Step("s2", "failed"), Step("s4", "active")), StatusParts.shown(broken))
        val waiting = (1..8).map { Step("s$it", if (it < 3) "done" else "pending") }
        assertEquals(listOf(Step("s3", "pending")), StatusParts.shown(waiting))
        val finished = (1..8).map { Step("s$it", "done") }
        assertEquals(listOf(Step("s8", "done")), StatusParts.shown(finished))
    }

    @Test
    fun figuresAndFractions() {
        assertEquals("412", StatusParts.figure(412.0))
        assertEquals("41.5", StatusParts.figure(41.5))
        assertEquals("0.33", StatusParts.figure(1.0 / 3))
        assertEquals("412/415", StatusParts.figure("412/415"))
        assertEquals("", StatusParts.figure(null))
        assertEquals(0.4f, StatusParts.fraction(0.4))
        assertEquals(1f, StatusParts.fraction(3))
        assertEquals(0f, StatusParts.fraction(-1))
        assertEquals(0.25f, StatusParts.fraction("0.25"))
        assertNull(StatusParts.fraction(null))
        assertNull(StatusParts.fraction("half"))
        assertEquals("40%", StatusParts.percent(0.4f))
    }
}
