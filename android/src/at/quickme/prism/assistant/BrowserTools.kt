// The browser_* tools: the model drives the assistant's own browser
// (Browser.kt) through multi-step tasks on websites where the owner is, or
// gets, signed in ("switch my Microsoft account's email to my Gmail"). Every
// action returns the page as it is after it settled: title, URL, text and
// the numbered interactive elements the next action refers to.
// browser_show hands the page to the owner (a CAPTCHA, a passkey, a password
// the model doesn't know) and waits for them.

package at.quickme.prism.assistant

import android.content.Context
import android.os.SystemClock
import android.webkit.WebView
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.BrowserRefs
import at.quickme.prism.assistant.core.BrowserUrls
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Tools
import kotlinx.coroutines.delay

/** Text of the page after an action, in characters (browser_read shows more). */
private const val ACTION_TEXT = 3_000
private const val READ_TEXT = 8_000
private const val MAX_TEXT = 30_000

private fun ref(args: Args): Int {
    val raw = args.optString("ref") ?: throw ToolArgumentException("\"ref\" is required: an element's number from the page state")
    return BrowserRefs.parse(raw) ?: throw ToolArgumentException("\"ref\" must be an element's number from the page state, e.g. 12")
}

private const val CLOSED = "The browser isn't open: browser_open a page first."

/** [block] with the open browser; its text and the page's state after it. */
private suspend fun act(block: suspend (WebView) -> String): ToolOutput {
    val text = Browser.ifOpen { v ->
        val did = block(v)
        did + "\n\n" + Browser.state(v, ACTION_TEXT)
    } ?: throw BrowserException(CLOSED)
    return ToolOutput(text)
}

/**
 * The browser tools; [from] is the screen the assistant runs on (the overlay
 * while it shows, else the app), which browser_show starts the page from.
 */
internal fun browserTools(app: Context, from: () -> Context): List<AssistantTool> = listOf(
    object : AssistantTool(
        Tools.BROWSER_OPEN,
        "Open a web page in your own browser: a real mobile Chrome-like browser on the phone, hidden from the owner, " +
            "that keeps sign-ins (cookies) between tasks. Use it for tasks on websites (account settings, sign-ins, forms); " +
            "web_fetch is enough to just read a public page. Returns the page: title, URL, visible text and the numbered " +
            "interactive elements (links, buttons, inputs, selects, checkboxes) that browser_click, browser_type and browser_select take.",
        required = listOf(stringParam("url", "The http(s) URL, e.g. https://account.live.com/names/Manage")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val raw = args.string("url")
            val url = BrowserUrls.normalize(raw) ?: throw ToolArgumentException("\"url\" must be an http(s) web address; the browser opens no files, intents or app links")
            return ToolOutput(Browser.use(app) { v ->
                Browser.open(v, url)
                Browser.state(v, READ_TEXT)
            })
        }
    },
    object : AssistantTool(
        Tools.BROWSER_READ,
        "Read the browser's current page again: title, URL, visible text and the numbered interactive elements (numbers change with every read). " +
            "With screenshot, you also see the page as it looks (for a picture, a layout, or to tell whether a CAPTCHA shows).",
        optional = listOf(
            intParam("max_characters", "How much of the page's text (1000 to 30000, default 8000)"),
            boolParam("screenshot", "Also look at the page as it looks (default false)"),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val max = (args.optInt("max_characters") ?: READ_TEXT).coerceIn(1_000, MAX_TEXT)
            val look = args.optBoolean("screenshot") == true
            var image: AssistAttachment? = null
            val text = Browser.ifOpen { v ->
                val state = Browser.state(v, max)
                if (look) {
                    Browser.screenshot(v)?.let { bitmap ->
                        try {
                            image = AttachmentReader.screenshot(bitmap).attachment
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
                state
            } ?: throw BrowserException(CLOSED)
            return ToolOutput(if (look && image == null) "$text\n\n(No screenshot: the page couldn't be captured.)" else text, image = image)
        }
    },
    object : AssistantTool(
        Tools.BROWSER_CLICK,
        "Click an element of the browser's page (a link, button, checkbox, tab, menu item) by its number from the latest page state. Returns the page after it settled.",
        required = listOf(intParam("ref", "The element's number, e.g. 12")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val ref = ref(args)
            return act { v -> Browser.click(v, ref) }
        }
    },
    object : AssistantTool(
        Tools.BROWSER_TYPE,
        "Type text into a field of the browser's page (by its number), replacing what is there, as the page sees typing; " +
            "with submit, press Enter / submit its form afterwards. Returns the page after it settled.",
        required = listOf(
            intParam("ref", "The field's number, e.g. 3"),
            stringParam("text", "What to type (\"\" clears the field)"),
        ),
        optional = listOf(boolParam("submit", "Press Enter and submit the form afterwards (default false)")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val ref = ref(args)
            val text = args.optString("text") ?: throw ToolArgumentException("\"text\" is required")
            val submit = args.optBoolean("submit") == true
            return act { v ->
                val r = Browser.type(v, ref, text, submit)
                buildString {
                    append("Typed into [$ref]")
                    if (r.value.isNotEmpty() && r.value != text) append("; the field now holds \"${r.value}\"")
                    if (submit) append(if (r.submitted) "; submitted its form" else "; pressed Enter")
                    append('.')
                }
            }
        }
    },
    object : AssistantTool(
        Tools.BROWSER_SELECT,
        "Pick an option of a dropdown (<select>) on the browser's page by its text or value. For other dropdowns (a combobox), click it, then click the option.",
        required = listOf(
            intParam("ref", "The dropdown's number"),
            stringParam("option", "The option's text (or value), e.g. \"Austria\""),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val ref = ref(args)
            val option = args.string("option")
            return act { v -> "Picked \"${Browser.select(v, ref, option).picked.trim()}\" in [$ref]." }
        }
    },
    object : AssistantTool(
        Tools.BROWSER_SCROLL,
        "Scroll the browser's page (to load more of a long page or a list). The page state lists elements beyond the screen too, so scroll only when something is missing.",
        required = listOf(choiceParam("direction", "Where to", "down", "up", "top", "bottom")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val direction = args.choice("direction", listOf("down", "up", "top", "bottom"))
            return act { v -> if (Browser.scroll(v, direction)) "Scrolled $direction." else "The page didn't scroll ($direction): it's already there or doesn't scroll." }
        }
    },
    object : AssistantTool(
        Tools.BROWSER_BACK,
        "Go back to the browser's previous page.",
    ) {
        override suspend fun run(args: Args): ToolOutput = act { v ->
            if (v.canGoBack()) {
                v.goBack()
                "Went back."
            } else {
                "There is no previous page."
            }
        }
    },
    object : AssistantTool(
        Tools.BROWSER_WAIT,
        "Wait until the browser's page shows a text, or its URL contains a fragment (a redirect after a sign-in, a confirmation), at most `seconds`. Returns the page then.",
        optional = listOf(
            stringParam("text", "Text to wait for on the page (case-insensitive)"),
            stringParam("url", "A part of the URL to wait for, e.g. \"account.live.com/names\""),
            intParam("seconds", "At most this long (1 to 120, default 20)"),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val text = args.optString("text")?.trim()?.takeIf { it.isNotEmpty() }
            val url = args.optString("url")?.trim()?.takeIf { it.isNotEmpty() }
            if (text == null && url == null) throw ToolArgumentException("Give \"text\" or \"url\" to wait for")
            val seconds = (args.optInt("seconds") ?: 20).coerceIn(1, 120)
            return act { v ->
                val end = SystemClock.elapsedRealtime() + seconds * 1_000L
                var met = false
                while (true) {
                    met = (url != null && v.url?.contains(url, ignoreCase = true) == true) ||
                        (text != null && Browser.contains(v, text))
                    if (met || SystemClock.elapsedRealtime() >= end) break
                    delay(1_000)
                }
                val what = listOfNotNull(text?.let { "\"$it\"" }, url?.let { "a URL with \"$it\"" }).joinToString(" or ")
                if (met) "The page shows $what." else "Not after $seconds s: the page doesn't show $what."
            }
        }
    },
    object : AssistantTool(
        Tools.BROWSER_SHOW,
        "Show the browser's page to the owner on the screen and wait until they close it (or `minutes` pass), for what only they can do: " +
            "a CAPTCHA, approving a sign-in on their phone or with a passkey, a password you don't know, a choice only they can make. " +
            "Say in `reason` exactly what they should do. Returns the page as they left it.",
        required = listOf(stringParam("reason", "What the owner should do there, in their language, e.g. \"Solve the puzzle, then tap Done\"")),
        optional = listOf(intParam("minutes", "How long to wait for them (1 to 15, default 5)")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val reason = args.string("reason").trim()
            val minutes = (args.optInt("minutes") ?: 5).coerceIn(1, 15)
            return act { v ->
                if (Browser.show(from(), reason, minutes * 60_000L)) "The owner closed the page."
                else "The owner didn't close the page within $minutes min; it's hidden again."
            }
        }
    },
    object : AssistantTool(
        Tools.BROWSER_CLOSE,
        "Close the browser when the task is done. Sign-ins (cookies) stay for next time.",
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val was = Browser.open
            Browser.close()
            return ToolOutput(if (was) "Closed the browser." else "The browser was already closed.")
        }
    },
)
