// Captchas for Ferry (its README, "Accounts"; docs/click-n-load.md). Ferry
// signs in to hosters itself, but some sign-in forms carry a captcha that only
// a person can solve. Ferry queues them; Prism long-polls GET /api/captchas
// and shows each one in a small window, the way JDownloader's solver does:
//
// - The widget is rendered on the hoster's own origin (the page is loaded with
//   the hoster's URL as its base), so the sitekey accepts it. If the widget
//   still refuses, the window loads the hoster's real page instead and takes
//   the token from its form, which it keeps from being sent.
// - The token goes to POST /api/captchas/<id>; Ferry submits the hoster's form
//   with it from its own address. Closing the window tells Ferry to give up.
// - A captcha that the owner asked for on Ferry's page opens at once; one for a
//   download in the background comes as a notification first.

package at.quickme.prism.mac.ferry

import at.quickme.prism.mac.Notifications
import at.quickme.prism.mac.log
import at.quickme.prism.mac.mainScope
import at.quickme.prism.mac.requestId
import at.quickme.prism.mac.text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import platform.AppKit.NSApplication
import platform.AppKit.NSBackingStoreBuffered
import platform.AppKit.NSFloatingWindowLevel
import platform.AppKit.NSWindow
import platform.AppKit.NSWindowDelegateProtocol
import platform.AppKit.NSWindowStyleMaskClosable
import platform.AppKit.NSWindowStyleMaskResizable
import platform.AppKit.NSWindowStyleMaskTitled
import platform.AppKit.NSWorkspace
import platform.Foundation.NSMakeRect
import platform.Foundation.NSNotification
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.WebKit.WKNavigationAction
import platform.WebKit.WKNavigationActionPolicy
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKNavigationTypeLinkActivated
import platform.WebKit.WKScriptMessage
import platform.WebKit.WKScriptMessageHandlerProtocol
import platform.WebKit.WKUserContentController
import platform.WebKit.WKUserScript
import platform.WebKit.WKUserScriptInjectionTime
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.WebKit.WKWebsiteDataStore
import platform.darwin.NSObject
import kotlin.native.ref.WeakReference

@Serializable
data class FerryCaptcha(
    val id: String,
    val kind: String,
    val sitekey: String,
    val pageUrl: String,
    val title: String,
    val interactive: Boolean,
)

class FerryCaptchas(config: FerryConfig?) {
    @Serializable
    private class Captchas(val captchas: List<FerryCaptcha>)

    private val client = FerryClient.of(config)
    private var known = emptyList<FerryCaptcha>()
    private val windows = mutableMapOf<String, CaptchaWindow>()

    /** Shown once each: a closed window doesn't come back. */
    private val shown = mutableSetOf<String>()

    fun start() {
        val client = client ?: return log("ferry captchas: not set up (no ferry in the configuration)")
        log("ferry captchas: watching ${client.base}")
        mainScope.launch {
            client.poll("api/captchas", "ferry captchas", { known.map { it.id } }) {
                update(FerryClient.json.decodeFromString<Captchas>(it.decodeToString()).captchas)
            }
        }
    }

    private fun update(list: List<FerryCaptcha>) {
        val ids = list.map { it.id }.toSet()
        // Solved on another Mac, withdrawn, or expired.
        (windows.keys - ids).forEach { windows.remove(it)?.dismiss() }
        val gone = known.map { it.id } - ids
        if (gone.isNotEmpty()) Notifications.remove(gone.map { "ferry-captcha-$it" })
        known = list
        for (captcha in list) {
            if (!shown.add(captcha.id)) continue
            if (captcha.interactive) {
                open(captcha)
            } else {
                Notifications.show(
                    id = "ferry-captcha-${captcha.id}", title = "Ferry needs a captcha",
                    body = "${captcha.title}: click to solve it, then Ferry signs in and downloads.", thread = "ferry",
                    hasSound = true, info = mapOf("ferryCaptcha" to captcha.id),
                )
            }
        }
    }

    /** From the notification. */
    fun open(id: String) {
        known.firstOrNull { it.id == id }?.let(::open)
    }

    private fun open(captcha: FerryCaptcha) {
        val window = windows.getOrPut(captcha.id) {
            log("ferry captchas: ${captcha.title}")
            CaptchaWindow(captcha) { token ->
                windows.remove(captcha.id)
                mainScope.launch { answer(captcha, token) }
            }
        }
        window.show()
    }

    private suspend fun answer(captcha: FerryCaptcha, token: String?) {
        val client = client ?: return
        val path = "api/captchas/${captcha.id}"
        try {
            val answer = if (token == null) {
                client.send("DELETE", path)
            } else {
                client.send("POST", path, body = buildJsonObject { put("token", token) }.toString().encodeToByteArray())
            }
            log("ferry captchas: ${if (token == null) "closed" else "solved"} ${captcha.title}: HTTP ${answer.status}")
            if (token != null && answer.status == 409) {
                Notifications.show(
                    id = "ferry-${requestId()}", title = "Ferry: captcha too late", thread = "ferry",
                    body = "${captcha.title} had already timed out. Sign in again on Ferry's Accounts page.",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("ferry captchas: can't reach Ferry: ${e.text}")
        }
    }
}

/** A floating window for a web page that the owner has to answer. */
internal fun webWindow(web: WKWebView, title: String): NSWindow {
    val style = NSWindowStyleMaskTitled or NSWindowStyleMaskClosable or NSWindowStyleMaskResizable
    return NSWindow(web.frame, style, NSBackingStoreBuffered, false).apply {
        this.title = title
        contentView = web
        releasedWhenClosed = false
        level = NSFloatingWindowLevel
        center()
    }
}

/** One captcha: the widget on the hoster's origin, or the hoster's page. */
private class CaptchaWindow(private val captcha: FerryCaptcha, private val done: (String?) -> Unit) :
    NSObject(), NSWindowDelegateProtocol, WKNavigationDelegateProtocol {
    private val scripts = WKUserContentController()
    private val web = WKWebView(
        NSMakeRect(0.0, 0.0, 460.0, 560.0),
        WKWebViewConfiguration().apply {
            websiteDataStore = WKWebsiteDataStore.nonPersistentDataStore()
            userContentController = scripts
        },
    )
    private val window = webWindow(web, "Ferry · ${captcha.title}")
    private var isFinished = false
    private var isOnPage = false

    init {
        scripts.addScriptMessageHandler(MessageProxy(WeakReference(this)), "ferry")
        web.navigationDelegate = this
        window.delegate = this
        loadWidget()
    }

    fun show() {
        NSApplication.sharedApplication.activateIgnoringOtherApps(true)
        window.makeKeyAndOrderFront(null)
    }

    /** Solved elsewhere or gone: closes without telling Ferry anything. */
    fun dismiss() {
        isFinished = true
        window.close()
    }

    private fun loadWidget() {
        val base = NSURL.URLWithString(captcha.pageUrl)
        if (base?.scheme != "https" || !Regex("[A-Za-z0-9_-]{8,100}").matches(captcha.sitekey)) return loadPage()
        web.loadHTMLString(widgetPage(captcha, base.host.orEmpty()), base)
    }

    /** The hoster's own page: takes the token from its form and keeps the form from being sent. */
    private fun loadPage() {
        val url = NSURL.URLWithString(captcha.pageUrl)
        if (url?.scheme != "https") return finish(null)
        isOnPage = true
        scripts.addUserScript(WKUserScript(HARVEST, WKUserScriptInjectionTime.WKUserScriptInjectionTimeAtDocumentEnd, true))
        web.loadRequest(NSURLRequest(url))
    }

    fun received(body: Any?) {
        val message = body as? Map<*, *> ?: return
        val token = message["token"] as? String
        if (token != null && token.length in 1..8191) {
            finish(token)
        } else if (message["error"] != null) {
            log("ferry captchas: the widget failed (${message["error"]}); loading ${captcha.pageUrl}")
            if (!isOnPage) loadPage()
        }
    }

    private fun finish(token: String?) {
        if (isFinished) return
        isFinished = true
        done(token)
        window.close()
    }

    override fun windowWillClose(notification: NSNotification) {
        if (isFinished) return
        isFinished = true
        done(null)
    }

    // Links in the widget (the provider's privacy terms) open in the browser.
    override fun webView(webView: WKWebView, decidePolicyForNavigationAction: WKNavigationAction, decisionHandler: (WKNavigationActionPolicy) -> Unit) {
        val action = decidePolicyForNavigationAction
        val url = action.request.URL
        if (action.navigationType == WKNavigationTypeLinkActivated && url != null && action.targetFrame?.mainFrame != false) {
            NSWorkspace.sharedWorkspace.openURL(url)
            decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyCancel)
        } else {
            decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyAllow)
        }
    }
}

/** WKUserContentController keeps its handlers: this one keeps the window weakly. */
private class MessageProxy(private val target: WeakReference<CaptchaWindow>) : NSObject(), WKScriptMessageHandlerProtocol {
    override fun userContentController(userContentController: WKUserContentController, didReceiveScriptMessage: WKScriptMessage) {
        target.get()?.received(didReceiveScriptMessage.body)
    }
}

private fun escape(text: String): String =
    text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

private fun widgetPage(captcha: FerryCaptcha, host: String): String {
    val (script, style) = when (captcha.kind) {
        "recaptcha" -> "https://www.google.com/recaptcha/api.js" to "g-recaptcha"
        "hcaptcha" -> "https://js.hcaptcha.com/1/api.js" to "h-captcha"
        else -> "https://challenges.cloudflare.com/turnstile/v0/api.js" to "cf-turnstile"
    }
    return """
        <!doctype html>
        <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
        <style>
        :root { color-scheme: light dark; }
        body { margin: 0; min-height: 100vh; display: flex; flex-direction: column; align-items: center; justify-content: center;
               gap: 14px; font: 14px -apple-system, system-ui; text-align: center; padding: 24px; box-sizing: border-box; }
        h1 { font-size: 18px; margin: 0; }
        p { margin: 0; color: GrayText; max-width: 340px; }
        </style>
        <script>
        function ferryDone(t) { document.getElementById("s").textContent = "Done: Ferry signs in now."; window.webkit.messageHandlers.ferry.postMessage({ token: t }); }
        function ferryFailed(e) { window.webkit.messageHandlers.ferry.postMessage({ error: String(e) }); }
        </script>
        <script src="$script" async defer></script>
        </head><body>
        <h1>${escape(captcha.title)}</h1>
        <p>Solve the captcha for ${escape(host)}. Ferry then signs in with the account saved on its page.</p>
        <div class="$style" data-sitekey="${captcha.sitekey}" data-callback="ferryDone" data-error-callback="ferryFailed"></div>
        <p id="s"></p>
        </body></html>
    """.trimIndent()
}

private val HARVEST = """
    (function () {
      if (window.__ferry) return; window.__ferry = true;
      document.addEventListener("submit", function (e) { e.preventDefault(); e.stopPropagation(); }, true);
      var bar = document.createElement("div");
      bar.textContent = "Ferry: solve only the captcha; Ferry signs in with the account saved on its page.";
      bar.style.cssText = "position:fixed;top:0;left:0;right:0;z-index:2147483647;background:#1d6bf3;color:#fff;font:600 13px -apple-system,system-ui;padding:10px;text-align:center";
      document.documentElement.appendChild(bar);
      var sent = false;
      setInterval(function () {
        var el = document.querySelector('[name="cf-turnstile-response"],[name="g-recaptcha-response"],[name="h-captcha-response"]');
        if (!sent && el && el.value) { sent = true; window.webkit.messageHandlers.ferry.postMessage({ token: el.value }); }
      }, 500);
    })();
""".trimIndent()
