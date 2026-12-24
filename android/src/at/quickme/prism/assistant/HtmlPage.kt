// A page a T3 thread showed with html_render (a chart, a diagram, a mockup),
// in the thread's transcript (ThreadView) as T3 Code shows it: a card with
// its title and a preview of the page, which opens full screen. The page is
// untrusted (the worker read it from T3, worker/src/html_embeds.rs) and runs
// in a WebView sandboxed as T3's frame is (core/PageSandbox.kt): its
// scripts, but no storage, file or content access, no bridge to the app, no
// navigation, no fetch, and resources only over https from public hosts. A
// page the worker couldn't carry (too large, unreadable) says so instead.

package at.quickme.prism.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.PageSandbox
import at.quickme.prism.shared.HtmlEmbed
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.cutoutSides
import java.io.ByteArrayInputStream
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request

/** [e] as a card: its title, the page's preview (at most PageSandbox.MAX_PREVIEW_DP tall), tapped full screen. */
@Composable
internal fun PageCard(e: Entry.Page, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val shown = e.state == HtmlEmbed.OK && e.html.isNotEmpty()
    var full by rememberSaveable(e.id) { mutableStateOf(false) }
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceContainerHigh)
            .then(if (shown) Modifier.clickable(onClickLabel = "Open full screen", role = Role.Button) { full = true } else Modifier)
            .semantics { contentDescription = "Page: ${e.title}" },
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(PrismIcons.Page, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            Text(
                e.title, style = MaterialTheme.typography.titleSmall, color = colors.onSurface,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 10.dp, top = 10.dp, bottom = 10.dp),
            )
            if (shown) IconButton(onClick = { full = true }) {
                Icon(PrismIcons.Expand, "Open full screen", Modifier.size(20.dp), tint = colors.onSurfaceVariant)
            }
        }
        if (shown) {
            val height = minOf(e.height, PageSandbox.MAX_PREVIEW_DP)
            Box(Modifier.fillMaxWidth().height(height.dp).padding(start = 6.dp, end = 6.dp, bottom = 6.dp).clip(RoundedCornerShape(12.dp))) {
                // A preview: the list keeps its touches, a tap opens the page (the cover above it).
                PageView(e.html, interactive = false, Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize().clickable(onClickLabel = "Open full screen", role = Role.Button) { full = true })
            }
        } else {
            Text(
                PageSandbox.unavailableText(e.state), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                modifier = Modifier.padding(start = 42.dp, end = 14.dp, bottom = 14.dp),
            )
        }
    }
    if (full) PageScreen(e) { full = false }
}

/** [e] full screen: its title and close above the page, which takes touches and scrolls. */
@Composable
private fun PageScreen(e: Entry.Page, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().windowInsetsPadding(WindowInsets.cutoutSides)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, "Close") }
                    Text(
                        e.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(end = 16.dp),
                    )
                }
                PageView(e.html, interactive = true, Modifier.fillMaxSize())
            }
        }
    }
}

/** The page in a sandboxed WebView ([sandboxed]); [interactive] only full screen. */
@Composable
private fun PageView(html: String, interactive: Boolean, modifier: Modifier) {
    val uriHandler = LocalUriHandler.current
    val open by rememberUpdatedState { url: String -> AssistantLinks.web(url)?.let { runCatching { uriHandler.openUri(it) } }; Unit }
    val background = MaterialTheme.colorScheme.surface.toArgb()
    key(html, interactive) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                sandboxed(context, interactive) { open(it) }.apply {
                    setBackgroundColor(background)
                    loadDataWithBaseURL(null, PageSandbox.document(html), "text/html", "utf-8", null)
                }
            },
            onRelease = { view -> view.destroy() },
        )
    }
}

/**
 * A WebView for an untrusted page: JavaScript (T3's frame allows scripts),
 * and nothing else of the app's or the phone's: no files, content URIs,
 * storage, cookies across sites, geolocation, popups or navigation, no
 * JavaScript interface; requests only those PageSandbox allows. A link the
 * owner taps ([onLink]) opens outside, when [interactive].
 */
@SuppressLint("SetJavaScriptEnabled")
private fun sandboxed(context: Context, interactive: Boolean, onLink: (String) -> Unit): WebView = WebView(context).apply {
    settings.apply {
        javaScriptEnabled = true
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(false)
        allowFileAccess = false
        allowContentAccess = false
        @Suppress("DEPRECATION")
        allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        allowUniversalAccessFromFileURLs = false
        domStorageEnabled = false
        @Suppress("DEPRECATION")
        databaseEnabled = false
        setGeolocationEnabled(false)
        mediaPlaybackRequiresUserGesture = true
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        cacheMode = WebSettings.LOAD_NO_CACHE
        // One CSS pixel to one dp, as T3's frame measures the page.
        useWideViewPort = false
        loadWithOverviewMode = false
        builtInZoomControls = interactive
        displayZoomControls = false
        setSupportZoom(interactive)
    }
    if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
        WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet())
    }
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
    isFocusable = interactive
    isFocusableInTouchMode = interactive
    isVerticalScrollBarEnabled = interactive
    isHorizontalScrollBarEnabled = interactive
    // No WebChromeClient: alerts, prompts and permission requests (camera, microphone) are refused.
    webViewClient = object : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val url = request.url.toString()
            if (!PageSandbox.allowsRequest(url)) return blocked()
            // data: and blob: stay in the page; everything else the app fetches itself (PageFetch).
            if (!url.trim().startsWith("https:", ignoreCase = true)) return null
            if (request.method != "GET") return blocked()
            return PageFetch.load(url, request.requestHeaders) ?: blocked()
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (interactive && request.isForMainFrame && request.hasGesture()) onLink(request.url.toString())
            return true
        }
    }
}

private fun blocked() = WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))

/**
 * A page's https resources, fetched by the app rather than the WebView, so
 * PageSandbox's rule holds for where a request really goes:
 * shouldInterceptRequest sees a public-looking name but not the address it
 * resolves to, and only the first URL of a redirect chain. Here every name
 * resolves through [publicOnly] (no address on the phone's own networks)
 * and every redirect is checked again before it's followed. No cookies.
 */
private object PageFetch {
    private const val MAX_REDIRECTS = 5

    private val publicOnly = Dns { host ->
        Dns.SYSTEM.lookup(host).filter { PageSandbox.isPublicAddress(it.address) }
            .ifEmpty { throw UnknownHostException("$host has no public address") }
    }

    private val client = OkHttpClient.Builder()
        .dns(publicOnly)
        .followRedirects(false)
        .followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    /** Request headers the page may send along: what it accepts, and ranges for media. */
    private val FORWARDED = setOf("accept", "accept-language", "range", "user-agent")

    fun load(url: String, headers: Map<String, String>): WebResourceResponse? {
        val sent = Headers.Builder().apply {
            headers.forEach { (name, value) -> if (name.lowercase() in FORWARDED) add(name, value) }
        }.build()
        var at = url
        repeat(MAX_REDIRECTS + 1) {
            if (!PageSandbox.allowsRequest(at) || !at.startsWith("https:", ignoreCase = true)) return null
            val response = runCatching { client.newCall(Request.Builder().url(at).headers(sent).get().build()).execute() }
                .getOrNull() ?: return null
            if (response.isRedirect) {
                val next = response.header("Location")?.let { response.request.url.resolve(it) }?.toString()
                response.close()
                at = next ?: return null
                return@repeat
            }
            val body = response.body
            val type = body.contentType()
            val out = response.headers.toMultimap()
                .filterKeys { it.lowercase() !in setOf("set-cookie", "content-encoding", "content-length", "transfer-encoding") }
                .mapValues { it.value.joinToString(", ") }
            return WebResourceResponse(
                type?.let { "${it.type}/${it.subtype}" } ?: "application/octet-stream",
                type?.charset()?.name(),
                response.code,
                response.message.ifBlank { "OK" },
                out,
                body.byteStream(),
            )
        }
        return null
    }
}
