// What is open under the overlay (assistant/core/ScreenContext.kt): a
// browser's page URL (stripped of query and fragment in describe()), an
// Element chat's title, and the one-line description handed to the model.

import at.quickme.prism.assistant.core.ScreenContext
import at.quickme.prism.assistant.core.ScreenContext.Node

fun screenContextChecks() {
    var ok = 0
    var fail = 0
    fun check(cond: Boolean, name: String) {
        if (cond) { println("  ok   $name"); ok++ }
        else { println("  FAIL $name"); fail++ }
    }

    // Browsers: Android's webUri wins, else the URL bar (a domain, not a search), else the web view's domain.
    val firefox = ScreenContext.read("Firefox", "org.mozilla.firefox", "https://example.com/a?b=1&token=secret#frag", emptyList())
    check(firefox.url == "https://example.com/a?b=1&token=secret#frag", "webUri from Firefox")
    val bar = ScreenContext.read("Firefox", "org.mozilla.firefox", null, listOf(Node("mozac_browser_toolbar_url_view", "example.com/news")))
    check(bar.url == "https://example.com/news", "URL from Firefox's bar")
    val chrome = ScreenContext.read("Chrome", "com.android.chrome", null, listOf(Node("url_bar", "https://orf.at/")))
    check(chrome.url == "https://orf.at/", "URL from Chrome's bar")
    val search = ScreenContext.read("Firefox", "org.mozilla.firefox", null, listOf(Node("mozac_browser_toolbar_url_view", "weather graz")))
    check(search.url.isEmpty(), "a search in the bar is not a URL")
    val web = ScreenContext.read("Firefox", "org.mozilla.firefox", "content://x", listOf(Node(webDomain = "news.ycombinator.com")))
    check(web.url == "https://news.ycombinator.com", "webDomain when webUri isn't http(s)")
    val other = ScreenContext.read("Maps", "com.google.android.apps.maps", "https://maps.app", listOf(Node("url_bar", "x.com")))
    check(other.url == "https://maps.app", "an app's own web page, no URL bar guessing outside browsers")
    check(ScreenContext.url("http://a.b") == "http://a.b" && ScreenContext.url("localhost") == null, "URLs from a bar's text")

    // Element: the toolbar's title, and Element X's note that only a screenshot sees the room.
    val element = ScreenContext.read("Element", "im.vector.app", null, listOf(Node("roomToolbarTitleView", "Familie Bieregger "), Node("composerEditText", "hi")))
    check(element.chat == "Familie Bieregger", "chat title from Element")
    val elementX = ScreenContext.read("Element X", "io.element.android.x", null, emptyList())
    check(elementX.chat.isEmpty(), "Element X exposes no chat title")

    // URL sanitization strips query and fragment so tokens/search params don't reach Koog or T3.
    check(ScreenContext.stripUrlQueryAndFragment("https://example.com/a?b=1&token=secret#frag") == "https://example.com/a", "strip query and fragment")
    check(ScreenContext.stripUrlQueryAndFragment("https://example.com/page#section") == "https://example.com/page", "strip fragment only")
    check(ScreenContext.stripUrlQueryAndFragment("https://example.com/clean") == "https://example.com/clean", "keep clean URL")
    check(ScreenContext.stripUrlQueryAndFragment("https://alice:hunter2@intranet.example/x?a=1") == "https://intranet.example/x", "drop user:password")
    check(ScreenContext.stripUrlQueryAndFragment("http://bob@host.example:8080/p#f") == "http://host.example:8080/p", "drop user, keep port")
    check(ScreenContext.stripUrlQueryAndFragment("not a url") == "", "unparseable URL dropped")
    check(ScreenContext.stripUrlQueryAndFragment("https://shop.example/cart;jsessionid=ABC123DEF456/view") == "https://shop.example/cart/view", "drop ;matrix params")
    check(ScreenContext.stripUrlQueryAndFragment("https://drive.example/s/8f14e45fceea167a5a36dedd4bea2543/edit") == "https://drive.example/s/…/edit", "redact an opaque segment")
    check(ScreenContext.stripUrlQueryAndFragment("https://a.example/reset/550e8400-e29b-41d4-a716-446655440000") == "https://a.example/reset/…", "redact a UUID")
    check(ScreenContext.stripUrlQueryAndFragment("https://blog.example/2024/05/how-to-install-nix-on-macos") == "https://blog.example/2024/05/how-to-install-nix-on-macos", "keep readable segments")
    val creds = ScreenContext.describe(ScreenContext.read("Firefox", "org.mozilla.firefox", "https://alice:hunter2@intranet.example/x", emptyList()))
    check("hunter2" !in creds && "alice" !in creds && "https://intranet.example/x" in creds, "a page drops its credentials: $creds")

    // Descriptions.
    check(
        ScreenContext.describe(firefox) == "Under the overlay the owner has Firefox open, showing https://example.com/a. \"This page\", \"this chat\" or \"this\" mean it.",
        "a page strips query and fragment: ${ScreenContext.describe(firefox)}",
    )
    val fragPage = ScreenContext.read("Chrome", "com.android.chrome", "https://docs.example.org/guide#secret-token", emptyList())
    check(
        ScreenContext.describe(fragPage) == "Under the overlay the owner has Chrome open, showing https://docs.example.org/guide. \"This page\", \"this chat\" or \"this\" mean it.",
        "a page strips fragment: ${ScreenContext.describe(fragPage)}",
    )
    check(
        ScreenContext.describe(element.copy(roomId = "!fam:q.at")) ==
            "Under the overlay the owner has Element open, in the chat \"Familie Bieregger\" (Matrix room !fam:q.at). \"This page\", \"this chat\" or \"this\" mean it.",
        "a Matrix chat with room ID",
    )
    check("take_screenshot shows it" in ScreenContext.describe(elementX), "Element X: the screenshot shows the chat")
    check(ScreenContext.describe(ScreenContext.Under("", "com.example")).startsWith("Under the overlay the owner has com.example open."), "an app without a name")

    println("screen context: $ok passed, $fail failed")
    check(fail == 0) { "$fail screen-context check(s) failed" }
}
