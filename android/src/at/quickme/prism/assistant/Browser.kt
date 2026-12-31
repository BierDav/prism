// The assistant's web browser: one WebView in the app's process that the
// model drives with the browser_* tools (BrowserTools.kt) and that the owner
// takes over when only a person can go on (BrowserActivity).
//
// Where it lives: on a private virtual display of the app's own (an
// ImageReader's surface, the phone's size and density), in a Presentation,
// so it is a real window nobody sees. Pages lay out at the phone's width,
// animation frames and timers run as in a visible tab, taps can be
// dispatched to it as real touch events (sites that ignore scripted clicks),
// and the latest frame is its screenshot; all while the assistant overlay
// covers the screen, and in the background (a wait's turn, Waiter.kt), where
// no Activity exists to host it. browser_show moves the same WebView into
// BrowserActivity, which shows it to the owner, and back to the display when
// they close it; a MutableContextWrapper gives it the Activity as its
// context meanwhile (the page's dialogs and pickers). Should the virtual
// display fail, the WebView runs unattached, laid out at the phone's size by
// hand, and clicks go as scripted events.
//
// Cookies and site storage are the app's WebView profile's (CookieManager,
// flushed after each load), so a sign-in survives closing the browser and
// restarts. The user agent is mobile Chrome's (core/Browse.kt), without the
// X-Requested-With header WebView sends otherwise. Only http(s) pages load:
// links to files, intents and other apps are blocked and noted; downloads,
// permission prompts and file pickers are refused and noted; new windows
// open in the same view. A page's alert is acknowledged, a confirm answered
// OK, a prompt cancelled, each noted for the model, except while the owner
// looks, when they answer them.
//
// The browser closes itself after IDLE_MS without use; the cookies stay.

package at.quickme.prism.assistant

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import at.quickme.prism.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import at.quickme.prism.BrowserActivity
import at.quickme.prism.assistant.core.BrowserAgent
import at.quickme.prism.assistant.core.BrowserPage
import at.quickme.prism.assistant.core.BrowserScripts
import at.quickme.prism.assistant.core.BrowserUrls
import at.quickme.prism.assistant.core.ElementResult
import at.quickme.prism.assistant.core.SettleState
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A browser action the model can correct (a stale ref, the wrong kind of element): its message goes back to it. */
internal class BrowserException(message: String) : IllegalStateException(message)

internal object Browser {
    private const val TAG = "PrismBrowser"
    /** Unused this long, the browser closes (its cookies stay). */
    private const val IDLE_MS = 15 * 60_000L
    /** At most this long for a page to settle after an action. */
    private const val SETTLE_MS = 12_000L
    private const val MAX_ELEMENTS = 150

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val lock = Mutex()

    // All below on the main thread.
    private var view: WebView? = null
    private var wrapper: MutableContextWrapper? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var presentation: Presentation? = null
    /** The presentation's content, where the WebView is while no one looks. */
    private var holder: FrameLayout? = null
    private var appContext: Context? = null
    private var width = 0
    private var height = 0
    /** The display's latest frame (the page as it looks). */
    private var frame: Image? = null
    private var loading = false
    private var progress = 100
    private var loadedAt = 0L
    /** What happened since the model last saw the page (dialogs, blocked links, downloads, errors). */
    private val notes = ArrayList<String>()
    private var idle: Job? = null

    /** The owner looks at the page (BrowserActivity): why, and the wait for them to close it. */
    class Showing(val reason: String) {
        val done = CompletableDeferred<Unit>()
        var activity: Activity? = null
    }

    @Volatile
    private var showing: Showing? = null

    /** Whether the owner has the browser in front (the overlay stays meanwhile: AssistActivity.onStop). */
    val shown: Boolean get() = showing != null

    /** Why the owner is shown the page, while browser_show waits for them; null otherwise. */
    fun reason(): String? = showing?.reason

    /** Whether the browser is open (a page is loaded or loading). */
    val open: Boolean get() = view != null

    /**
     * Runs [block] with the browser (opened when it isn't), one action at a
     * time, on the main thread.
     */
    suspend fun <T> use(app: Context, block: suspend (WebView) -> T): T = lock.withLock {
        withContext(Dispatchers.Main) {
            idle?.cancel()
            try {
                block(ensure(app.applicationContext))
            } finally {
                closeWhenIdle()
            }
        }
    }

    /** Runs [block] with the open browser, or returns null when it is closed (nothing to act on). */
    suspend fun <T> ifOpen(block: suspend (WebView) -> T): T? = lock.withLock {
        withContext(Dispatchers.Main) {
            val v = view ?: return@withContext null
            idle?.cancel()
            try {
                block(v)
            } finally {
                closeWhenIdle()
            }
        }
    }

    /** Closes the browser [IDLE_MS] after the last action (every action, browser_show's wait included, starts it over). */
    private fun closeWhenIdle() {
        idle = scope.launch {
            delay(IDLE_MS)
            lock.withLock { if (showing == null) closeNow() }
        }
    }

    private fun ensure(app: Context): WebView {
        view?.let { return it }
        appContext = app
        val metrics = app.resources.displayMetrics
        width = minOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(320)
        height = maxOf(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(480)
        var host: Context = app
        try {
            val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
            r.setOnImageAvailableListener({ source ->
                val image = try {
                    source.acquireLatestImage()
                } catch (_: IllegalStateException) {
                    null
                }
                if (image != null) {
                    frame?.close()
                    frame = image
                }
            }, main)
            reader = r
            val d = app.getSystemService(DisplayManager::class.java)
                .createVirtualDisplay("prism-browser", width, height, metrics.densityDpi, r.surface, 0)
                ?: throw IllegalStateException("no virtual display")
            display = d
            val p = Presentation(app, d.display)
            val box = FrameLayout(p.context)
            p.setContentView(box)
            p.show()
            presentation = p
            holder = box
            host = p.context
        } catch (e: Exception) {
            // Unattached instead: pages load and scripts run; taps go as scripted clicks.
            Log.w(TAG, "no virtual display for the browser", e)
            releaseDisplay()
        }
        val w = MutableContextWrapper(host)
        val v = WebView(w)
        configure(app, v)
        wrapper = w
        view = v
        park(v)
        return v
    }

    /** The WebView where it is while no one looks: the presentation, or laid out unattached. */
    private fun park(v: WebView) {
        val box = holder
        if (box != null) {
            wrapper?.baseContext = box.context
            box.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            v.requestFocus()
        } else {
            wrapper?.baseContext = appContext
            v.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            v.layout(0, 0, width, height)
        }
    }

    private fun configure(app: Context, v: WebView) {
        v.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = true
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            userAgentString = BrowserAgent.chromeLike(WebSettings.getDefaultUserAgent(app))
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(v.settings, emptySet())
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            // Sign-ins hop between sites (login.live.com and account.live.com).
            setAcceptThirdPartyCookies(v, true)
        }
        v.webViewClient = Client()
        v.webChromeClient = Chrome()
        v.setDownloadListener { url, _, disposition, mime, _ ->
            note("A download was ignored (${disposition.takeIf { it.isNotBlank() } ?: mime}, ${BrowserUrls.short(url)}).")
        }
    }

    private fun note(text: String) {
        if (notes.size < 20) notes += text
    }

    private fun takeNotes(): List<String> = notes.toList().also { notes.clear() }

    private class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            if (BrowserUrls.allowed(url, request.isForMainFrame)) return false
            val scheme = request.url.scheme ?: "?"
            note("Blocked a link to $scheme: (${BrowserUrls.short(url, 60)}): the browser opens web pages only, not files, intents or other apps.")
            return true
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            loading = true
        }

        override fun onPageFinished(view: WebView, url: String?) {
            loading = false
            loadedAt = SystemClock.elapsedRealtime()
            CookieManager.getInstance().flush()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) note("The page didn't load: ${error.description}.")
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame) note("The site answered HTTP ${response.statusCode}.")
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            // Without this the app would go down with the page.
            Log.w(TAG, "the browser's renderer is gone (crashed: ${detail.didCrash()})")
            if (view === Browser.view) {
                closeNow()
                note("The page crashed and the browser closed; browser_open to start again.")
            }
            return true
        }
    }

    private class Chrome : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            progress = newProgress
        }

        override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            if (showing != null) return false
            note("The page showed a message: \"${message.orEmpty().take(300)}\" (acknowledged).")
            result.confirm()
            return true
        }

        override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            if (showing != null) return false
            note("The page asked \"${message.orEmpty().take(300)}\" and the browser answered OK.")
            result.confirm()
            return true
        }

        override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult): Boolean {
            if (showing != null) return false
            note("The page asked for text (\"${message.orEmpty().take(200)}\"); the browser cancelled it.")
            result.cancel()
            return true
        }

        override fun onJsBeforeUnload(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            result.confirm()
            return true
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            note("The page asked for ${request.resources.joinToString { it.substringAfterLast('.').lowercase().replace('_', ' ') }}; refused.")
            request.deny()
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback) {
            callback.invoke(origin, false, false)
        }

        override fun onShowFileChooser(webView: WebView, filePathCallback: ValueCallback<Array<Uri>>, fileChooserParams: FileChooserParams): Boolean {
            note("The page asked for a file to upload, which the browser can't give.")
            filePathCallback.onReceiveValue(null)
            return true
        }
    }

    /** Runs [js] in the page; its result as WebView gives it (JSON), null if it didn't come in time. */
    private suspend fun eval(v: WebView, js: String, timeoutMs: Long = 8_000): String? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { done -> v.evaluateJavascript(js) { if (done.isActive) done.resume(it) } }
    }

    /**
     * Waits for the page to settle: loaded, and its DOM quiet for half a
     * second (or three seconds after the load, for pages that never stop
     * animating). False when it didn't within SETTLE_MS.
     */
    private suspend fun settle(v: WebView): Boolean {
        delay(300)
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < SETTLE_MS) {
            if (view !== v) return true
            if (!loading && progress >= 100) {
                val s = SettleState.parse(eval(v, BrowserScripts.SETTLE, 2_000))
                val sinceLoad = SystemClock.elapsedRealtime() - loadedAt
                if (s != null && s.ready == "complete" && (s.quiet >= 500 || sinceLoad >= 3_000)) return true
            }
            delay(200)
        }
        return false
    }

    /** The page for the model once it settled: text up to [maxText] characters and its numbered elements. */
    suspend fun state(v: WebView, maxText: Int): String {
        val settled = settle(v)
        if (view !== v) return "The browser closed. " + takeNotes().joinToString(" ")
        val snapshot = BrowserPage.parse(eval(v, BrowserScripts.snapshot(maxText, MAX_ELEMENTS)))
        val notes = takeNotes()
        if (snapshot == null) {
            return buildString {
                appendLine("Page: ${v.title.orEmpty()}")
                appendLine("URL: ${v.url.orEmpty()}")
                notes.forEach { appendLine("Note: $it") }
                append("Its content couldn't be read yet (still loading?); browser_read again in a moment.")
            }
        }
        return BrowserPage.format(snapshot, maxText, notes, loading = !settled)
    }

    fun open(v: WebView, url: String) {
        notes.clear()
        v.loadUrl(url)
    }

    /** Clicks [ref]: a tap where it is when one lands on it, else scripted events. */
    suspend fun click(v: WebView, ref: Int): String {
        val at = element(v, BrowserScripts.locate(ref), ref)
        if (at.tag == "select") throw BrowserException("[$ref] is a dropdown: pick an option with browser_select.")
        if (at.hit && v.isAttachedToWindow && at.x >= 0 && at.y >= 0 && at.x < v.width && at.y < v.height) {
            tap(v, at.x.toFloat(), at.y.toFloat())
            return "Tapped [$ref]."
        }
        element(v, BrowserScripts.click(ref), ref)
        return "Clicked [$ref]."
    }

    private suspend fun tap(v: WebView, x: Float, y: Float) {
        val downAt = SystemClock.uptimeMillis()
        fun send(action: Int, at: Long) {
            val e = MotionEvent.obtain(downAt, at, action, x, y, 0)
            e.source = InputDevice.SOURCE_TOUCHSCREEN
            v.dispatchTouchEvent(e)
            e.recycle()
        }
        send(MotionEvent.ACTION_DOWN, downAt)
        delay(60)
        send(MotionEvent.ACTION_UP, SystemClock.uptimeMillis())
    }

    suspend fun type(v: WebView, ref: Int, text: String, submit: Boolean): ElementResult {
        val r = element(v, BrowserScripts.type(ref, text, submit), ref)
        if (r.error == "not-text") throw BrowserException("[$ref] (${r.type}) doesn't take text: click it, or type into a text field.")
        return r
    }

    suspend fun select(v: WebView, ref: Int, option: String): ElementResult {
        val r = element(v, BrowserScripts.select(ref, option), ref)
        when (r.error) {
            "not-select" -> throw BrowserException("[$ref] isn't a <select>: click it to open it, then click the option.")
            "no-option" -> throw BrowserException("[$ref] has no option \"$option\". Its options: ${r.options.joinToString(" | ")}")
        }
        return r
    }

    suspend fun scroll(v: WebView, direction: String): Boolean =
        ElementResult.parse(eval(v, BrowserScripts.scroll(direction)))?.moved ?: false

    /** Whether the page's text contains [text]. */
    suspend fun contains(v: WebView, text: String): Boolean = BrowserPage.unwrap(eval(v, BrowserScripts.contains(text), 3_000)) == "yes"

    private suspend fun element(v: WebView, js: String, ref: Int): ElementResult {
        val r = ElementResult.parse(eval(v, js))
            ?: throw BrowserException("The page didn't answer (it may be loading); browser_read and try again.")
        if (r.error == "stale") throw BrowserException("[$ref] isn't on the page any more (it changed or reloaded): browser_read, then use the new numbers.")
        return r
    }

    /** The page as it looks: the display's latest frame, else drawn by hand. */
    fun screenshot(v: WebView): Bitmap? {
        frame?.let { image ->
            try {
                val plane = image.planes[0]
                val padded = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, image.height, Bitmap.Config.ARGB_8888)
                plane.buffer.rewind()
                padded.copyPixelsFromBuffer(plane.buffer)
                if (padded.width == image.width) return padded
                return Bitmap.createBitmap(padded, 0, 0, image.width, image.height).also { padded.recycle() }
            } catch (e: RuntimeException) {
                Log.w(TAG, "browser frame", e)
            }
        }
        if (v.width <= 0 || v.height <= 0) return null
        return try {
            Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888).also { v.draw(Canvas(it)) }
        } catch (_: RuntimeException) {
            null
        }
    }

    /**
     * Shows the page to the owner (BrowserActivity, started from [from]: the
     * overlay when it is up, so it stays under the page) and waits until
     * they close it or [timeoutMs] passed. True when they closed it.
     */
    suspend fun show(from: Context, reason: String, timeoutMs: Long): Boolean {
        val s = Showing(reason)
        showing = s
        try {
            val intent = Intent(from, BrowserActivity::class.java)
            if (from !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            from.startActivity(intent)
            val back = withTimeoutOrNull(timeoutMs) { s.done.await() } != null
            if (!back) {
                s.activity?.finish()
                withTimeoutOrNull(3_000) { s.done.await() }
            }
            return back
        } finally {
            showing = null
        }
    }

    /** BrowserActivity takes the WebView into [into]; false when there is nothing to show. */
    fun attach(activity: Activity, into: ViewGroup): Boolean {
        val v = view ?: return false
        val s = showing ?: return false
        s.activity = activity
        (v.parent as? ViewGroup)?.removeView(v)
        wrapper?.baseContext = activity
        into.addView(v, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        v.requestFocus()
        return true
    }

    /** BrowserActivity is gone: the WebView goes back where it lives; [finished]: the owner closed it. */
    fun detach(activity: Activity, finished: Boolean) {
        val s = showing
        val v = view
        if (v != null && v.context.let { (it as? MutableContextWrapper)?.baseContext } === activity) {
            (v.parent as? ViewGroup)?.removeView(v)
            park(v)
        }
        if (s != null && s.activity === activity) {
            s.activity = null
            if (finished) s.done.complete(Unit)
        }
    }

    /** The URL the browser shows, if it is open. */
    fun url(): String? = view?.url

    /** Closes the browser now: the page is gone, cookies and site data stay. */
    fun closeNow() {
        val v = view ?: return
        view = null
        showing?.activity?.finish()
        (v.parent as? ViewGroup)?.removeView(v)
        v.stopLoading()
        v.destroy()
        wrapper = null
        CookieManager.getInstance().flush()
        releaseDisplay()
        loading = false
        progress = 100
    }

    private fun releaseDisplay() {
        try {
            presentation?.dismiss()
        } catch (e: RuntimeException) {
            Log.w(TAG, "presentation", e)
        }
        presentation = null
        holder = null
        display?.release()
        display = null
        frame?.close()
        frame = null
        reader?.close()
        reader = null
    }

    /** Closes the browser (browser_close), waiting for an action that runs. */
    suspend fun close() = lock.withLock { withContext(Dispatchers.Main) { closeNow() } }
}
