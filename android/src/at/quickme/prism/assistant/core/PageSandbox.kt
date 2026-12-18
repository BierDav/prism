// What a page a T3 thread showed (html_render, Entry.Page) may do in the
// phone's WebView (assistant/HtmlPage.kt), sandboxed as T3's own frame is
// (`sandbox="allow-scripts allow-forms"`, an opaque origin): its scripts
// run, but it has no storage, no file or content access, no bridge to the
// app, and it can't navigate. T3 lets a page load remote resources ("Remote
// URLs load as-is"), and so does this, with less: scripts, styles, images,
// fonts and media only over https, never from a host on the phone's own
// networks (loopback, the LAN, NetBird's 100.64.0.0/10, `.local` and other
// names that aren't public), and no fetch, XHR or WebSocket at all
// ([CONTENT_SECURITY_POLICY]), so a page can't reach the owner's machines
// through the phone. A link the owner taps opens in the browser, when it is
// a web link (AssistantLinks' rule).
// No Android here (tested on a plain JVM: android/test/MarkdownTest.kt).

package at.quickme.prism.assistant.core

import java.net.URI

object PageSandbox {
    /** Hosts that never resolve to a public address. */
    private val PRIVATE_SUFFIXES = listOf(".local", ".localhost", ".internal", ".lan", ".home", ".home.arpa", ".intranet", ".corp", ".netbird.cloud", ".ts.net")

    /** The tallest preview in the thread, in dp; full screen shows all of it. */
    const val MAX_PREVIEW_DP = 320

    /**
     * Whether the page may load [url] (a script, a style, an image, a fetch).
     * `data:` and `blob:` stay inside the page and never reach a network; the
     * page's own document is one (loadDataWithBaseURL serves it as a `data:`
     * URL), and its policy allows them for images, fonts and scripts.
     */
    fun allowsRequest(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.startsWith("data:", ignoreCase = true) || trimmed.startsWith("blob:", ignoreCase = true)) return true
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() != "https") return false
        if (uri.rawUserInfo != null) return false
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return false
        return isPublicHost(host)
    }

    /** Whether [host] (lower case) may be public: a dotted name outside the private suffixes, or a public IPv4 address. */
    fun isPublicHost(host: String): Boolean {
        if (host.isEmpty() || host == "localhost") return false
        if (host.startsWith("[") || host.contains(':')) return false // IPv6 literals: none needed
        ipv4(host)?.let { return isPublicIpv4(it) }
        if (host.all { it.isDigit() || it == '.' }) return false // a number that isn't a valid address
        if (!host.contains('.')) return false // a single label: the LAN's
        return PRIVATE_SUFFIXES.none { host.endsWith(it) }
    }

    private fun ipv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for ((i, p) in parts.withIndex()) {
            if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
            out[i] = p.toInt().takeIf { it <= 255 } ?: return null
        }
        return out
    }

    /**
     * Whether [address] (4 or 16 bytes, as InetAddress gives it) is a
     * public one: what a page's request may connect to once its name is
     * resolved. IPv6 only in the global unicast range (2000::/3), with the
     * IPv4 address inside 6to4 and Teredo forms checked as well.
     */
    fun isPublicAddress(address: ByteArray): Boolean {
        val b = IntArray(address.size) { address[it].toInt() and 0xff }
        return when (b.size) {
            4 -> isPublicIpv4(b)
            16 -> when {
                b[0] and 0xe0 != 0x20 -> false
                b[0] == 0x20 && b[1] == 0x02 -> isPublicIpv4(intArrayOf(b[2], b[3], b[4], b[5])) // 2002::/16, 6to4
                b[0] == 0x20 && b[1] == 0x01 && b[2] == 0 && b[3] == 0 -> false // 2001::/32, Teredo
                b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0d && b[3] == 0xb8 -> false // documentation
                else -> true
            }
            else -> false
        }
    }

    private fun isPublicIpv4(a: IntArray): Boolean = when {
        a[0] == 0 || a[0] == 10 || a[0] == 127 -> false
        a[0] == 100 && a[1] in 64..127 -> false // CGNAT: NetBird, Tailscale
        a[0] == 169 && a[1] == 254 -> false
        a[0] == 172 && a[1] in 16..31 -> false
        a[0] == 192 && a[1] == 168 -> false
        a[0] == 192 && a[1] == 0 && a[2] == 0 -> false
        a[0] == 198 && a[1] in 18..19 -> false
        a[0] >= 224 -> false
        else -> true
    }

    /**
     * The policy the page runs under, ahead of its own (a page can only
     * narrow it): inline and https scripts, styles, images, fonts and media,
     * but no fetch, XHR, WebSocket or beacon (`connect-src 'none'`, which
     * request interception can't see), no frames, forms or `<base>`.
     */
    const val CONTENT_SECURITY_POLICY =
        "default-src 'none'; script-src 'unsafe-inline' 'unsafe-eval' https: data: blob:; " +
            "style-src 'unsafe-inline' https: data:; img-src https: data: blob:; font-src https: data:; " +
            "media-src https: data: blob:; worker-src blob:; connect-src 'none'; frame-src 'none'; " +
            "object-src 'none'; form-action 'none'; base-uri 'none'"

    /**
     * [html] with [CONTENT_SECURITY_POLICY] as its first element: after a
     * doctype that opens the page (before one, the page would lose standards
     * mode), else ahead of everything. Only HTML's own whitespace may come
     * before that doctype, and nothing else (not a comment, whose end the
     * parser may see elsewhere than a pattern does), so nothing of the page
     * can run before the policy applies; a doctype always ends at its first `>`.
     */
    fun document(html: String): String {
        val meta = "<meta http-equiv=\"Content-Security-Policy\" content=\"$CONTENT_SECURITY_POLICY\">"
        val doctype = Regex("""^[ \t\n\u000c\r]*<!doctype[^>]*>""", RegexOption.IGNORE_CASE).find(html)
        return if (doctype != null) html.substring(0, doctype.range.last + 1) + meta + html.substring(doctype.range.last + 1)
        else meta + html
    }

    /** What the card says instead of the page, for an [Entry.Page] without one (its state). */
    fun unavailableText(state: String): String = when (state) {
        "too_large" -> "This page is too large for the phone. Open the thread in T3 Code to see it."
        else -> "This page couldn't be loaded here. Open the thread in T3 Code to see it."
    }
}
