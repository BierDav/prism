// The assistant's browser without Android (core/Browse.kt): which URLs it
// loads, its user agent, the refs the model passes back, the page as the
// model reads it, and the scripts' answers, on a plain JVM.
//
//   ./gradlew :android:testAndroidHostTest (AppTest.kt)

import at.quickme.prism.assistant.core.BrowserAgent
import at.quickme.prism.assistant.core.BrowserPage
import at.quickme.prism.assistant.core.BrowserRefs
import at.quickme.prism.assistant.core.BrowserScripts
import at.quickme.prism.assistant.core.BrowserUrls
import at.quickme.prism.assistant.core.ElementResult
import at.quickme.prism.assistant.core.PageElement
import at.quickme.prism.assistant.core.PageSnapshot
import at.quickme.prism.assistant.core.SettleState
import at.quickme.prism.assistant.core.SystemPrompt
import at.quickme.prism.assistant.core.Tools

private var failed = 0

private fun check(ok: Boolean, what: String) {
    println((if (ok) "ok   " else "FAIL ") + what)
    if (!ok) failed++
}

internal fun browserChecks() {
    // --- What the browser loads ---
    check(BrowserUrls.allowed("https://account.live.com/names/Manage"), "https loads")
    check(BrowserUrls.allowed("http://example.com/"), "http loads")
    check(BrowserUrls.allowed("about:blank"), "about:blank loads")
    check(!BrowserUrls.allowed("file:///sdcard/Download/x.html"), "file: is blocked")
    check(!BrowserUrls.allowed("intent://scan/#Intent;scheme=zxing;package=com.google.zxing.client.android;end"), "intent: is blocked")
    check(!BrowserUrls.allowed("content://media/external/images/1"), "content: is blocked")
    check(!BrowserUrls.allowed("javascript:alert(1)"), "javascript: is blocked")
    check(!BrowserUrls.allowed("market://details?id=com.azure.authenticator"), "market: is blocked")
    check(!BrowserUrls.allowed("msauth://login"), "an app's scheme is blocked")
    check(!BrowserUrls.allowed("https:"), "a scheme alone is no page")
    check(!BrowserUrls.allowed("data:text/html,hi") && BrowserUrls.allowed("data:text/html,hi", mainFrame = false), "data: only in frames")
    check(!BrowserUrls.allowed("about:srcdoc") && BrowserUrls.allowed("about:srcdoc", mainFrame = false), "about:srcdoc only in frames")
    check(BrowserUrls.allowed("HTTPS://EXAMPLE.COM"), "schemes in any case")

    check(BrowserUrls.normalize("https://account.live.com/names/Manage") == "https://account.live.com/names/Manage", "a URL stays")
    check(BrowserUrls.normalize("account.live.com/names/Manage") == "https://account.live.com/names/Manage", "a bare host gets https")
    check(BrowserUrls.normalize("  outlook.com ") == "https://outlook.com", "spaces around are trimmed")
    check(BrowserUrls.normalize("//example.com/x") == "https://example.com/x", "scheme-relative gets https")
    check(BrowserUrls.normalize("HTTP://example.com") == "http://example.com", "the scheme is lowercased")
    check(BrowserUrls.normalize("localhost:8080/x") == "https://localhost:8080/x", "host:port isn't a scheme")
    check(BrowserUrls.normalize("example.com:8443") == "https://example.com:8443", "a host with a port")
    check(BrowserUrls.normalize("file:///etc/passwd") == null, "file: isn't opened")
    check(BrowserUrls.normalize("intent://x#Intent;end") == null, "intent: isn't opened")
    check(BrowserUrls.normalize("javascript:alert(document.cookie)") == null, "javascript: isn't opened")
    check(BrowserUrls.normalize("ms-outlook://emails") == null, "an app link isn't opened")
    check(BrowserUrls.normalize("switch my email") == null && BrowserUrls.normalize("") == null, "words aren't a URL")
    check(BrowserUrls.normalize("microsoft") == null, "a word without a dot isn't a host")
    check(BrowserUrls.short("https://login.live.com/oauth20_authorize.srf?client_id=1&secret=2") == "https://login.live.com/oauth20_authorize.srf", "short drops the query")

    // --- User agent ---
    val wv = "Mozilla/5.0 (Linux; Android 16; Pixel 9 Pro Build/BP2A.250605.031; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/142.0.7444.102 Mobile Safari/537.36"
    val ua = BrowserAgent.chromeLike(wv)
    check(ua == "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142.0.0.0 Mobile Safari/537.36", "mobile Chrome's reduced user agent")
    check("; wv" !in ua && "Version/4.0" !in ua && "Build/" !in ua, "no WebView markers")
    check(BrowserAgent.chromeLike("Mozilla/5.0").contains("Chrome/"), "a Chrome version even when the WebView's is unknown")
    check(BrowserAgent.chromeMajor(wv) == "142", "the Chrome major version")

    // --- Refs ---
    check(BrowserRefs.parse("12") == 12 && BrowserRefs.parse(" 12 ") == 12, "a number")
    check(BrowserRefs.parse("[12]") == 12 && BrowserRefs.parse("#12") == 12 && BrowserRefs.parse("e12") == 12, "as listed or styled")
    check(BrowserRefs.parse("ref 7") == 7 && BrowserRefs.parse("REF7") == 7, "with ref")
    check(BrowserRefs.parse("0") == null && BrowserRefs.parse("-3") == null, "not zero or negative")
    check(BrowserRefs.parse("12abc") == null && BrowserRefs.parse("Next") == null && BrowserRefs.parse("") == null && BrowserRefs.parse(null) == null, "not text")
    check(BrowserRefs.parse("1234567") == null, "not absurdly large")

    // --- What evaluateJavascript hands back ---
    check(BrowserPage.unwrap("\"{\\\"a\\\":1}\"") == "{\"a\":1}", "a JSON string is unwrapped")
    check(BrowserPage.unwrap("null") == null && BrowserPage.unwrap(null) == null, "null is nothing")
    check(BrowserPage.unwrap("\"yes\"") == "yes", "a plain string")
    check(BrowserPage.parse("null") == null && BrowserPage.parse("\"not json\"") == null, "no snapshot from nothing")

    // --- The page for the model ---
    val raw = """{"title":"Manage how you sign in to Microsoft","url":"https://account.live.com/names/Manage?uaid=x",""" +
        """"text":"Account aliases\n\n\n\nEmail\nowner@outlook.com\nPrimary alias","elements":[""" +
        """{"ref":1,"kind":"link","name":"Add email","href":"https://account.live.com/AddAssocId?ru=x"},""" +
        """{"ref":2,"kind":"input","type":"email","name":"Email","placeholder":"someone@example.com","value":"a@b.c","state":["required","focused"]},""" +
        """{"ref":3,"kind":"input","type":"password","name":"Password","state":["filled"]},""" +
        """{"ref":4,"kind":"checkbox","name":"Keep me \"signed\" in","state":["checked"]},""" +
        """{"ref":5,"kind":"select","name":"Country","value":"Austria","options":["Austria","Germany"]},""" +
        """{"ref":6,"kind":"button","name":"Next","frame":true},""" +
        """{"ref":7,"kind":"link","name":"Docs","href":"https://learn.microsoft.com/a"}],""" +
        """"total":9,"frames":["https://iframe.arkoselabs.com/x?token=1"],"scrollTop":0,"scrollHeight":2000,"viewHeight":800,"unknown":1}"""
    val page = BrowserPage.parse("\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
    check(page != null && page.elements.size == 7 && page.total == 9, "a snapshot parses, unknown fields ignored")
    val e = page?.elements.orEmpty()
    check(BrowserPage.element(e[0], page!!.url) == "[1] link \"Add email\" → /AddAssocId?ru=x", "a link on the same site shows its path")
    check(BrowserPage.element(e[6], page.url) == "[7] link \"Docs\" → https://learn.microsoft.com/a", "a link elsewhere shows its URL")
    check(BrowserPage.element(e[1]) == "[2] input email \"Email\" placeholder \"someone@example.com\" = \"a@b.c\" (required, focused)", "an input with its type, value and state")
    check(BrowserPage.element(e[2]) == "[3] input password \"Password\" (filled)", "a password shows filled, never its value")
    check(BrowserPage.element(e[3]) == "[4] checkbox \"Keep me 'signed' in\" (checked)", "quotes in a name don't break the line")
    check(BrowserPage.element(e[4]) == "[5] select \"Country\" = \"Austria\" options: Austria | Germany", "a select with its options")
    check(BrowserPage.element(e[5]) == "[6] button \"Next\" (in a frame)", "an element in a frame")
    check(BrowserPage.element(PageElement(8, "select", options = (1..30).map { "o$it" })).endsWith("o25 … (+5 more)"), "long option lists are cut")
    check(BrowserPage.element(PageElement(9, "input", type = "text", name = "q")) == "[9] input \"q\"", "type text isn't repeated")

    val formatted = BrowserPage.format(page, 1000, notes = listOf("A download was ignored (x.pdf)."))
    check(formatted.startsWith("Page: Manage how you sign in to Microsoft\nURL: https://account.live.com/names/Manage?uaid=x\n"), "title and URL first")
    check("Note: A download was ignored (x.pdf)." in formatted, "notes are shown")
    check("Scrolled: at the top, more below" in formatted, "where it is scrolled")
    check("Account aliases\n\nEmail\nowner@outlook.com" in formatted, "blank runs folded")
    check("[3] input password \"Password\" (filled)" in formatted, "elements listed")
    check("… 2 more elements not listed" in formatted, "elements left out are counted")
    check("https://iframe.arkoselabs.com/x" in formatted && "token=1" !in formatted && "browser_show" in formatted, "foreign frames named, without their query")
    check("still loading" in BrowserPage.format(page, 1000, loading = true), "a page still loading says so")
    check("Elements: none" in BrowserPage.format(PageSnapshot(title = "", url = "about:blank"), 100) && "(no title)" in BrowserPage.format(PageSnapshot(), 100), "an empty page")

    val long = "x".repeat(50) + "\n" + "y".repeat(100)
    val cut = BrowserPage.text(long, 60)
    check(cut.startsWith("x".repeat(50)) && "91 more characters" in cut, "long text is cut with what was left out")
    check(BrowserPage.text("a  \n\n\n\nb ", 100) == "a\n\nb", "text folded and trimmed")

    check(BrowserPage.scroll(PageSnapshot(scrollTop = 0.0, scrollHeight = 800.0, viewHeight = 800.0)) == null, "a page that doesn't scroll")
    check(BrowserPage.scroll(PageSnapshot(scrollTop = 600.0, scrollHeight = 1800.0, viewHeight = 800.0)) == "60% down, more below", "halfway")
    check(BrowserPage.scroll(PageSnapshot(scrollTop = 1000.0, scrollHeight = 1800.0, viewHeight = 800.0)) == "at the bottom", "at the bottom")

    check(BrowserPage.shortHref("https://account.live.com", "https://account.live.com/names/Manage") == "/", "the site's root")
    check(BrowserPage.shortHref("https://ACCOUNT.live.com/x", "https://account.live.com/y") == "/x", "hosts compare in any case")
    check(BrowserPage.shortHref("https://a.example/" + "p".repeat(200), "https://b.example/").length == 100, "long hrefs are cut")

    // --- The scripts' answers ---
    check(ElementResult.parse("\"{\\\"error\\\":\\\"stale\\\"}\"")?.error == "stale", "a stale ref")
    val at = ElementResult.parse("\"{\\\"x\\\":540.5,\\\"y\\\":1200,\\\"hit\\\":true,\\\"tag\\\":\\\"button\\\",\\\"type\\\":\\\"submit\\\"}\"")
    check(at != null && at.hit && at.x == 540.5 && at.y == 1200.0 && at.tag == "button", "where an element is")
    check(ElementResult.parse("\"{\\\"ok\\\":true,\\\"value\\\":\\\"+43 660\\\",\\\"submitted\\\":true}\"")?.let { it.ok && it.submitted && it.value == "+43 660" } == true, "what typing left")
    check(ElementResult.parse("\"{\\\"moved\\\":true}\"")?.moved == true, "a scroll moved")
    check(ElementResult.parse("null") == null && ElementResult.parse("\"<html>\"") == null, "no answer")
    check(SettleState.parse("\"{\\\"ready\\\":\\\"complete\\\",\\\"quiet\\\":812}\"") == SettleState("complete", 812), "the page's settle state")

    // --- The scripts themselves: arguments go in as JS literals ---
    val typed = BrowserScripts.type(3, "pa\"ss'\\word</script>\u2028", submit = true)
    check("var text = \"pa\\\"ss'\\\\word</script>\u2028\", submit = true;" in typed, "typed text is a JSON string literal")
    check("[3 - 1]" in typed && "__prismRefs" in typed, "the ref indexes the read's elements")
    check("insertText" in typed && "requestSubmit" in typed && "getOwnPropertyDescriptor" in typed, "typing as React sees it, then submit")
    check(BrowserScripts.select(2, "Österreich").contains("\"Österreich\""), "the option is a literal")
    check(BrowserScripts.contains("a\"b").contains("(\"a\\\"b\")"), "wait text is a literal")
    check(BrowserScripts.scroll("down").endsWith("(\"down\")"), "scroll direction is a literal")
    val snap = BrowserScripts.snapshot(8000, 150)
    check(snap.contains("data-prism-ref") && snap.contains("(8000, 150, \"a[href],button,"), "the snapshot numbers elements with data-prism-ref")
    check(snap.contains("type === 'password' || type === 'file') return ''"), "the snapshot never reads a password's value")
    check('$' !in snap && '$' !in typed && '$' !in BrowserScripts.SETTLE && '$' !in BrowserScripts.locate(1) && '$' !in BrowserScripts.click(1), "no Kotlin template left in the scripts")

    // --- Tools and prompt ---
    val browserTools = listOf(Tools.BROWSER_OPEN, Tools.BROWSER_READ, Tools.BROWSER_CLICK, Tools.BROWSER_TYPE, Tools.BROWSER_SELECT,
        Tools.BROWSER_SCROLL, Tools.BROWSER_BACK, Tools.BROWSER_WAIT, Tools.BROWSER_SHOW, Tools.BROWSER_CLOSE)
    check(browserTools.all { Tools.isBrowser(it) && Regex("^[a-z_]+$").matches(it) } && browserTools.toSet().size == 10, "ten snake_case browser tools")
    check(!Tools.isBrowser(Tools.WEB_FETCH) && !Tools.isBrowser(Tools.INTEGRATION_CALL), "other tools aren't the browser")
    check(Tools.label(Tools.BROWSER_OPEN, kotlinx.serialization.json.buildJsonObject { put("url", kotlinx.serialization.json.JsonPrimitive("account.live.com/names/Manage")) }) == "Opening account.live.com", "opening names the site")
    check(Tools.label(Tools.BROWSER_TYPE, kotlinx.serialization.json.buildJsonObject { put("text", kotlinx.serialization.json.JsonPrimitive("hunter2")) }).let { "hunter2" !in it }, "typing never shows the text")
    val prompt = SystemPrompt.build(SystemPrompt.Context(now = "Monday, 30 November 2026, 10:00", timeZone = "Europe/Vienna", device = "Pixel"))
    check(Tools.BROWSER_SHOW in prompt && Tools.INTEGRATION_CALL in prompt && Tools.MATRIX_READ in prompt && "Never guess" in prompt, "the prompt says how to do web tasks")

    println(if (failed == 0) "all passed" else "$failed failed")
    kotlin.check(failed == 0) { "Browser: $failed failed" }
}
