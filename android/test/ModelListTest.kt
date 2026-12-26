// The gateway's model list for the Phone tab's model fields (assistant/core/ModelList.kt),
// on a plain JVM:
//
//   ./gradlew :android:testAndroidHostTest

import at.quickme.prism.assistant.core.ModelList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ModelListTest {
    @Test
    fun readsTheGatewaysModelIds() {
        val body = """{"object":"list","data":[
            {"id":"gemini-3-pro","object":"model","owned_by":"google"},
            {"id":"claude-opus-5-5","object":"model","owned_by":"anthropic"},
            {"id":" claude-opus-5-5 "},{"id":""},{"object":"model"},"x",
            {"id":"Claude-Haiku-5-5"}]}"""
        assertEquals(listOf("Claude-Haiku-5-5", "claude-opus-5-5", "gemini-3-pro"), ModelList.ids(body))
        assertEquals(emptyList(), ModelList.ids("""{"data":[]}"""))
        assertFailsWith<IllegalArgumentException> { ModelList.ids("<html>") }
        assertFailsWith<IllegalArgumentException> { ModelList.ids("""{"error":"unauthorized"}""") }
    }

    @Test
    fun findsModelsByEveryWordTyped() {
        val ids = listOf("claude-haiku-5-5", "claude-opus-5-5", "copilot/claude-opus-4", "gemini-3-pro", "opus-mini")
        assertEquals(listOf("opus-mini", "claude-opus-5-5", "copilot/claude-opus-4"), ModelList.search(ids, "opus"))
        assertEquals(listOf("claude-opus-5-5"), ModelList.search(ids, "opus 5-5"))
        assertEquals(listOf("gemini-3-pro"), ModelList.search(ids, "GEMINI"))
        assertEquals(ids, ModelList.search(ids, "  "))
        assertEquals(emptyList(), ModelList.search(ids, "gpt"))
    }
}
