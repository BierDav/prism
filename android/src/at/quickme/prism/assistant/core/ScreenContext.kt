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
     * What [nodes] (the app's structure) and [webUri] (its AssistContent's
     * page) say is open in [pkg], named [app].
     */
    fun read(app: String, pkg: String, webUri: String?, nodes: List<Node>): Under {
        val browser = pkg in FIREFOX || pkg in CHROME
        val url = when {
            !webUri.isNullOrBlank() && (webUri.startsWith("http://") || webUri.startsWith("https://")) -> webUri
            browser -> nodes.firstOrNull { it.id in URL_BARS && it.text.isNotBlank() }?.text?.let(::url)
                ?: nodes.firstOrNull { it.webDomain.isNotBlank() }?.webDomain?.let(::url).orEmpty()
            else -> ""
        }
        val chat = if (pkg in ELEMENT) nodes.firstOrNull { it.id in ROOM_TITLES && it.text.isNotBlank() }?.text?.trim().orEmpty() else ""
        return Under(app, pkg, url = url, chat = chat)
    }

    /** A URL bar's text as a URL: "example.com/a" → "https://example.com/a"; a search term stays out. */
    fun url(text: String): String? {
        val t = text.trim()
        if (t.startsWith("http://") || t.startsWith("https://")) return t
        if (' ' in t || '.' !in t.substringBefore('/')) return null
        return "https://$t"
    }

    private val DEICTIC_WORD = Regex("\\b(?:this|here|page|screen|chat|hier|bildschirm|seite)\\b", RegexOption.IGNORE_CASE)
    private val DEICTIC_DIES = Regex("\\bdies\\p{L}*", RegexOption.IGNORE_CASE)

    /**
     * Whether [request] refers to what is currently on screen ("this", "here",
     * "page", "screen", "chat", "dies*", "hier", "bildschirm", "seite").
     * Recorded with each Level 1 route (telemetry's `deictic_screen`).
     */
    fun isDeictic(request: String): Boolean {
        if (request.isBlank()) return false
        return DEICTIC_WORD.containsMatchIn(request) || DEICTIC_DIES.containsMatchIn(request)
    }

    /**
     * [url] as `scheme://host[:port]/path`, safe to give a model: no
     * `user:password@`, `?query` or `#fragment`, no `;` matrix parameters in
     * any path segment (`;jsessionid=…`), and each opaque path segment (one
     * that looks like a token, ID or hash, [opaque]) replaced by `…`. Readable
     * segments (`/docs/how-to-install`, `/2024/05`) stay, so "this page" still
     * names the page. Empty when it doesn't parse as a URL with a host.
     */
    fun stripUrlQueryAndFragment(url: String): String {
        val u = try {
            java.net.URI(url.trim())
        } catch (e: java.net.URISyntaxException) {
            return ""
        }
        val scheme = u.scheme ?: return ""
        val host = u.host ?: return ""
        val path = u.rawPath.orEmpty().split('/').joinToString("/") { segment ->
            val plain = segment.substringBefore(';')
            if (opaque(plain)) "…" else plain
        }
        return buildString {
            append(scheme.lowercase()).append("://").append(host)
            if (u.port != -1) append(':').append(u.port)
            append(path)
        }
    }

    /**
     * A path segment that looks like a secret or an ID rather than a word:
     * longer than 40 characters, or at least 16 of `[A-Za-z0-9_%=+.-]` mixing
     * letters and digits (tokens, UUIDs, hashes, base64).
     */
    internal fun opaque(segment: String): Boolean {
        if (segment.length > 40) return true
        if (segment.length < 16) return false
        if (!segment.all { it.isLetterOrDigit() || it in "_%=+.-" }) return false
        return segment.any { it.isDigit() } && segment.any { it.isLetter() }
    }

    /** [u] for the model's context, one line: "Under the overlay the owner has Firefox open, showing https://…" */
    fun describe(u: Under): String = buildString {
        append("Under the overlay the owner has ").append(u.app.ifBlank { u.pkg }).append(" open")
        val safeUrl = stripUrlQueryAndFragment(u.url)
        if (safeUrl.isNotEmpty()) append(", showing ").append(safeUrl)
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
