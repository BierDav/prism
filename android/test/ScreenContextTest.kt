// What is open under the overlay (assistant/core/ScreenContext.kt): a
// browser's page from its AssistContent or URL bar, Element's chat, and the
// line the model reads, on a plain JVM.
//
//   ./kotlin test -m android (AppTest.kt)

import at.quickme.prism.assistant.core.ScreenContext
import at.quickme.prism.assistant.core.ScreenContext.Node

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun screenContextChecks() {
    // --- Browsers ---
    val firefox = ScreenContext.read("Firefox", "org.mozilla.firefox", "https://example.com/a?b=1", "Example – Firefox", emptyList())
    check(firefox.url == "https://example.com/a?b=1" && firefox.title == "Example – Firefox", "Firefox's page from its AssistContent")
    val bar = ScreenContext.read("Firefox", "org.mozilla.firefox", null, "", listOf(Node("mozac_browser_toolbar_url_view", "example.com/news")))
    check(bar.url == "https://example.com/news", "else from its URL bar: ${bar.url}")
    val chrome = ScreenContext.read("Chrome", "com.android.chrome", null, "", listOf(Node("url_bar", "https://orf.at/")))
    check(chrome.url == "https://orf.at/", "Chrome's URL bar")
    val search = ScreenContext.read("Firefox", "org.mozilla.firefox", null, "", listOf(Node("mozac_browser_toolbar_url_view", "weather graz")))
    check(search.url.isEmpty(), "a search typed in the bar is no URL")
    val web = ScreenContext.read("Firefox", "org.mozilla.firefox", "content://x", "", listOf(Node(webDomain = "news.ycombinator.com")))
    check(web.url == "https://news.ycombinator.com", "a web view's domain when nothing better; no content:// page")
    val other = ScreenContext.read("Maps", "com.google.android.apps.maps", "https://maps.app", "Maps", listOf(Node("url_bar", "x.com")))
    check(other.url == "https://maps.app" && other.title.isEmpty(), "an app's own web page, no URL bar guessing outside browsers")
    check(ScreenContext.url("http://a.b") == "http://a.b" && ScreenContext.url("localhost") == null, "URLs from a bar's text")

    // --- Element ---
    val element = ScreenContext.read("Element", "im.vector.app", null, "", listOf(Node("roomToolbarTitleView", "Familie Bieregger "), Node("composerEditText", "hi")))
    check(element.chat == "Familie Bieregger", "Element's open chat")
    val elementX = ScreenContext.read("Element X", "io.element.android.x", null, "", emptyList())
    check(elementX.chat.isEmpty(), "Element X says no chat")

    // --- What the model reads ---
    check(
        ScreenContext.describe(firefox) == "Under the overlay the owner has Firefox open, showing https://example.com/a?b=1 (\"Example – Firefox\"). \"This page\", \"this chat\" or \"this\" mean it.",
        "a page: ${ScreenContext.describe(firefox)}",
    )
    check(
        ScreenContext.describe(element.copy(roomId = "!fam:q.at")) ==
            "Under the overlay the owner has Element open, in the chat \"Familie Bieregger\" (Matrix room !fam:q.at). \"This page\", \"this chat\" or \"this\" mean it.",
        "a chat with its room",
    )
    check("take_screenshot shows it" in ScreenContext.describe(elementX), "Element X: the screenshot shows the chat")
    check(ScreenContext.describe(ScreenContext.Under("", "com.example")).startsWith("Under the overlay the owner has com.example open."), "an app without a name")

    check(failed == 0, "screen context: all passed")
    if (failed > 0) error("$failed screen context checks failed")
}
