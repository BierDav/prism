// What is open under the overlay, as the model reads it: the app, and for a
// few apps what is open in it (a browser's page, Element's chat). Android
// hands the assistant the app's view structure and its AssistContent when
// the overlay opens (PrismAssistantService.kt, onHandleAssist); this reads
// them. No Android here (tested on a plain JVM: android/test/ScreenContextTest.kt).

package at.quickme.prism.assistant.core

object ScreenContext {
    /** A view of the app's structure: its resource ID's name ("roomToolbarTitleView"), text, class and a web view's domain. */
    data class Node(val id: String = "", val text: String = "", val className: String = "", val webDomain: String = "")

    /** What is open: the app (its name and package) and, where known, the page or the chat. */
    data class Under(
        val app: String,
        val pkg: String,
        val url: String = "",
        val title: String = "",
        val chat: String = "",
        val roomId: String = "",
    )

    private val FIREFOX = setOf("org.mozilla.firefox", "org.mozilla.firefox_beta", "org.mozilla.fenix", "org.mozilla.focus", "org.mozilla.klar")
    private val CHROME = setOf("com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.brave.browser", "com.microsoft.emmx")
    private val ELEMENT = setOf("im.vector.app", "io.element.android.x")

    /** The URL bar's views, by browser. */
    private val URL_BARS = setOf("mozac_browser_toolbar_url_view", "url_bar", "url_bar_title", "mozac_browser_toolbar_edit_url_view")

    /** Element's room title: the classic app's toolbar, Element X's test tag. */
    private val ROOM_TITLES = setOf("roomToolbarTitleView", "room_toolbar_title", "timeline_toolbar_title", "room-title")

    /**
     * What [nodes] (the app's structure), [webUri] (its AssistContent's page)
     * and [title] (the window's) say is open in [pkg], named [app].
     */
    fun read(app: String, pkg: String, webUri: String?, title: String, nodes: List<Node>): Under {
        val browser = pkg in FIREFOX || pkg in CHROME
        val url = when {
            !webUri.isNullOrBlank() && (webUri.startsWith("http://") || webUri.startsWith("https://")) -> webUri
            browser -> nodes.firstOrNull { it.id in URL_BARS && it.text.isNotBlank() }?.text?.let(::url)
                ?: nodes.firstOrNull { it.webDomain.isNotBlank() }?.webDomain?.let(::url).orEmpty()
            else -> ""
        }
        val chat = if (pkg in ELEMENT) nodes.firstOrNull { it.id in ROOM_TITLES && it.text.isNotBlank() }?.text?.trim().orEmpty() else ""
        return Under(app, pkg, url = url, title = title.takeIf { browser && it.isNotBlank() && it != app }.orEmpty(), chat = chat)
    }

    /** A URL bar's text as a URL: "example.com/a" → "https://example.com/a"; a search term stays out. */
    fun url(text: String): String? {
        val t = text.trim()
        if (t.startsWith("http://") || t.startsWith("https://")) return t
        if (' ' in t || '.' !in t.substringBefore('/')) return null
        return "https://$t"
    }

    /** [u] for the model's context, one line: "Under the overlay: Firefox, showing https://… ("Title")." */
    fun describe(u: Under): String = buildString {
        append("Under the overlay the owner has ").append(u.app.ifBlank { u.pkg }).append(" open")
        if (u.url.isNotEmpty()) {
            append(", showing ").append(u.url)
            if (u.title.isNotEmpty()) append(" (\"").append(u.title).append("\")")
        }
        if (u.chat.isNotEmpty()) {
            append(", in the chat \"").append(u.chat).append("\"")
            if (u.roomId.isNotEmpty()) append(" (Matrix room ").append(u.roomId).append(")")
        } else if (u.pkg in ELEMENT) {
            // Element X draws with Compose, whose text Android doesn't hand the assistant.
            append(" (which chat Android doesn't say: take_screenshot shows it)")
        }
        append(". \"This page\", \"this chat\" or \"this\" mean it.")
    }
}
