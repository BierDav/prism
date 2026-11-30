// The assistant's browser (assistant/Browser.kt, assistant/BrowserTools.kt)
// without Android: which URLs it may load, the user agent it shows sites, the
// element refs the model passes back, the page as the model reads it, and
// the JavaScript the browser runs in the page to read it and act on it.
//
// A read numbers the page's interactive elements (links, buttons, inputs,
// selects, checkboxes, ARIA widgets, clickable elements) in document order,
// same-origin frames and open shadow roots included; each gets
// data-prism-ref="<n>" and the top window keeps them in __prismRefs, so an
// action finds the element by its number until the next read numbers them
// anew. A password field's value never leaves the page ("filled" only).

package at.quickme.prism.assistant.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** Which URLs the browser opens and loads. */
object BrowserUrls {
    private val scheme = Regex("""^([a-zA-Z][a-zA-Z0-9+.\-]*):""")

    /**
     * Whether the browser may go to [url]: web pages (http, https) and
     * about:blank in the page itself; frames may also hold about:srcdoc,
     * data: and blob: documents. Never file:, content:, intent:, market:,
     * javascript: or another app's scheme.
     */
    fun allowed(url: String, mainFrame: Boolean = true): Boolean {
        val u = url.trim()
        val s = scheme.find(u)?.groupValues?.get(1)?.lowercase() ?: return false
        return when (s) {
            "http", "https" -> u.length > s.length + 3 && u.substring(s.length + 1).startsWith("//")
            "about" -> u.equals("about:blank", ignoreCase = true) || (!mainFrame && u.equals("about:srcdoc", ignoreCase = true))
            "data", "blob" -> !mainFrame
            else -> false
        }
    }

    /**
     * What browser_open loads for the model's [input]: an http(s) URL as is,
     * a bare host or host/path ("account.live.com/names/Manage") over
     * https; null for anything else.
     */
    fun normalize(input: String): String? {
        val t = input.trim()
        if (t.isEmpty() || t.any { it.isWhitespace() }) return null
        if (t.startsWith("//")) return normalize("https:$t")
        val m = scheme.find(t)
        if (m != null) {
            val rest = t.substring(m.value.length)
            // host:port isn't a scheme.
            val port = rest.takeWhile { it.isDigit() }
            if (port.isEmpty() || !(rest.length == port.length || rest[port.length] == '/')) {
                return if (allowed(t)) m.groupValues[1].lowercase() + t.substring(m.groupValues[1].length) else null
            }
        }
        val host = t.substringBefore('/').substringBefore('?').substringBefore('#')
        if (!host.contains('.') && !host.startsWith("localhost")) return null
        return "https://$t"
    }

    /** A URL for the transcript and notes: without its query, at most [max] characters. */
    fun short(url: String, max: Int = 80): String {
        val u = url.substringBefore('?').substringBefore('#')
        return if (u.length > max) u.take(max - 1) + "…" else u
    }
}

/** The user agent the browser shows sites. */
object BrowserAgent {
    /**
     * Mobile Chrome's reduced user agent with the WebView's Chrome version:
     * no "; wv", no "Version/4.0", no device or build, so sites treat the
     * browser as Chrome on a phone (Microsoft's and Google's sign-in refuse
     * or degrade embedded views).
     */
    fun chromeLike(webView: String): String {
        val major = Regex("""Chrome/(\d+)""").find(webView)?.groupValues?.get(1) ?: "140"
        return "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$major.0.0.0 Mobile Safari/537.36"
    }

    /** The Chrome major version in [userAgent], if any. */
    fun chromeMajor(userAgent: String): String? = Regex("""Chrome/(\d+)""").find(userAgent)?.groupValues?.get(1)
}

/** The refs the model passes back: 12, "12", "[12]", "#12", "e12", "ref 12". */
object BrowserRefs {
    private val pattern = Regex("""^\s*[\[#(]?\s*(?:ref\s*|e)?(\d{1,6})\s*[\])]?\s*$""", RegexOption.IGNORE_CASE)

    fun parse(raw: String?): Int? = raw?.let { pattern.matchEntire(it) }?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }
}

/** One interactive element of a read, as the page script reports it. */
@Serializable
data class PageElement(
    val ref: Int,
    /** link, button, input, textarea, select, checkbox, radio, an ARIA role, or clickable. */
    val kind: String,
    val name: String = "",
    /** An input's type (email, password, tel, …). */
    val type: String = "",
    val placeholder: String = "",
    val value: String = "",
    val href: String = "",
    val options: List<String> = emptyList(),
    /** checked, unchecked, expanded, disabled, required, focused, filled, … */
    val state: List<String> = emptyList(),
    /** In a (same-origin) frame. */
    val frame: Boolean = false,
)

/** What a read found on the page. */
@Serializable
data class PageSnapshot(
    val title: String = "",
    val url: String = "",
    val text: String = "",
    val elements: List<PageElement> = emptyList(),
    /** Interactive elements found, listed or not. */
    val total: Int = 0,
    /** Frames from other origins, which the page script can't see into. */
    val frames: List<String> = emptyList(),
    val scrollTop: Double = 0.0,
    val scrollHeight: Double = 0.0,
    val viewHeight: Double = 0.0,
)

/** The page for the model. */
object BrowserPage {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** What WebView's evaluateJavascript hands back as text: a JSON string's content, or null for null/undefined. */
    fun unwrap(raw: String?): String? {
        if (raw == null) return null
        val e = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return raw
        return when {
            e is JsonNull -> null
            e is JsonPrimitive && e.isString -> e.content
            else -> raw
        }
    }

    /** The page script's snapshot (BrowserScripts.snapshot), or null when it didn't run (a page between loads). */
    fun parse(raw: String?): PageSnapshot? {
        val text = unwrap(raw) ?: return null
        return runCatching { json.decodeFromString(PageSnapshot.serializer(), text) }.getOrNull()
    }

    /** [href] as short as it stays clear: a path on the page's own site, else the URL; at most 100 characters. */
    fun shortHref(href: String, pageUrl: String): String {
        fun origin(u: String): String? {
            val m = Regex("""^(https?://[^/?#]+)""", RegexOption.IGNORE_CASE).find(u) ?: return null
            return m.groupValues[1].lowercase()
        }
        val o = origin(href)
        val shown = if (o != null && o == origin(pageUrl)) href.substring(o.length).ifEmpty { "/" } else href
        return if (shown.length > 100) shown.take(99) + "…" else shown
    }

    /** One element as a line: `[3] input email "Email" = "a@b.c" (required)`. */
    fun element(e: PageElement, pageUrl: String = ""): String = buildString {
        append('[').append(e.ref).append("] ").append(e.kind)
        if (e.type.isNotEmpty() && e.type != "text") append(' ').append(e.type)
        if (e.name.isNotEmpty()) append(" \"").append(quote(e.name)).append('"')
        if (e.placeholder.isNotEmpty()) append(" placeholder \"").append(quote(e.placeholder)).append('"')
        if (e.value.isNotEmpty()) append(" = \"").append(quote(e.value)).append('"')
        if (e.href.isNotEmpty()) append(" → ").append(shortHref(e.href, pageUrl))
        if (e.options.isNotEmpty()) {
            append(" options: ").append(e.options.take(MAX_OPTIONS).joinToString(" | ") { quote(it) })
            if (e.options.size > MAX_OPTIONS) append(" … (+").append(e.options.size - MAX_OPTIONS).append(" more)")
        }
        val state = e.state + listOfNotNull("in a frame".takeIf { e.frame })
        if (state.isNotEmpty()) append(" (").append(state.joinToString(", ")).append(')')
    }

    private fun quote(s: String) = s.replace('"', '\'').replace('\n', ' ')

    /** The visible text, blank runs folded, cut at [max] characters with a word on what was left out. */
    fun text(raw: String, max: Int): String {
        val folded = raw.lines().joinToString("\n") { it.trimEnd() }
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
        if (folded.length <= max) return folded
        return folded.take(max).trimEnd() + "\n… (${folded.length - max} more characters; browser_read with a larger max_characters shows more)"
    }

    /** Where the page is scrolled, when it scrolls: "top, more below", "62%, more below", "bottom". */
    fun scroll(s: PageSnapshot): String? {
        if (s.scrollHeight <= 0 || s.viewHeight <= 0 || s.scrollHeight <= s.viewHeight + 4) return null
        val max = s.scrollHeight - s.viewHeight
        return when {
            s.scrollTop <= 4 -> "at the top, more below"
            s.scrollTop >= max - 4 -> "at the bottom"
            else -> "${(s.scrollTop / max * 100).toInt()}% down, more below"
        }
    }

    /**
     * The page for the model: title, URL, [notes] (what happened since the
     * last state: dialogs, blocked links, downloads), the text (at most
     * [maxText] characters) and the numbered elements.
     */
    fun format(s: PageSnapshot, maxText: Int, notes: List<String> = emptyList(), loading: Boolean = false): String = buildString {
        appendLine("Page: ${s.title.ifBlank { "(no title)" }}")
        appendLine("URL: ${s.url}")
        if (loading) appendLine("Note: the page was still loading; browser_wait or browser_read again if something is missing.")
        notes.forEach { appendLine("Note: $it") }
        scroll(s)?.let { appendLine("Scrolled: $it") }
        appendLine()
        val body = text(s.text, maxText)
        appendLine("Text:")
        appendLine(body.ifEmpty { "(none)" })
        appendLine()
        if (s.elements.isEmpty()) {
            appendLine("Elements: none")
        } else {
            appendLine("Elements (use the numbers with browser_click, browser_type, browser_select; they change with every page state):")
            s.elements.forEach { appendLine(element(it, s.url)) }
            if (s.total > s.elements.size) appendLine("… ${s.total - s.elements.size} more elements not listed (scroll or act on what is listed)")
        }
        if (s.frames.isNotEmpty()) {
            appendLine()
            appendLine("Frames from other sites, which you can't read or use (a CAPTCHA or a sign-in widget, often; browser_show lets the owner act):")
            s.frames.take(5).forEach { appendLine("- ${BrowserUrls.short(it)}") }
        }
    }.trimEnd()

    private const val MAX_OPTIONS = 25
}

/** The JavaScript the browser runs in the page; every script returns JSON as a string. */
object BrowserScripts {
    private fun lit(s: String) = JsonPrimitive(s).toString()

    /** Elements found by any of these are interactive. */
    private const val SELECTOR = "a[href],button,input,select,textarea,summary,[role=button],[role=link],[role=checkbox],[role=radio]," +
        "[role=switch],[role=tab],[role=menuitem],[role=menuitemcheckbox],[role=menuitemradio],[role=option],[role=combobox]," +
        "[role=textbox],[role=searchbox],[role=slider],[contenteditable=''],[contenteditable=true],[onclick],[tabindex]"
    private const val NATIVE = "a[href],button,input,select,textarea"

    /** Reads the page and numbers its interactive elements (PageSnapshot's JSON). */
    fun snapshot(maxText: Int, maxElements: Int): String = """
(function (maxText, maxEls, SEL, NATIVE) {
  var top = window;
  var old = top.__prismRefs || [];
  for (var i = 0; i < old.length; i++) { try { old[i].removeAttribute('data-prism-ref'); } catch (e) {} }
  var refs = [];
  top.__prismRefs = refs;
  var out = [], frames = [], texts = [], total = 0, scanned = 0;
  function clean(s) { return (s || '').replace(/\s+/g, ' ').trim(); }
  function cut(s, n) { return s.length > n ? s.slice(0, n - 1) + '…' : s; }
  function shown(el, win) {
    var cs = win.getComputedStyle(el);
    if (!cs || cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse') return false;
    var r = el.getBoundingClientRect();
    if (r.width < 1 || r.height < 1) {
      var t = (el.getAttribute('type') || '').toLowerCase();
      return el.tagName === 'INPUT' && (t === 'checkbox' || t === 'radio') && !!el.labels && el.labels.length > 0;
    }
    return true;
  }
  function byIds(doc, ids) {
    return clean(ids.split(/\s+/).map(function (id) { var e = doc.getElementById(id); return e ? (e.innerText || e.textContent) : ''; }).join(' '));
  }
  function kind(el) {
    var tag = el.tagName, role = (el.getAttribute('role') || '').toLowerCase();
    if (tag === 'A') return role && role !== 'link' && role !== 'presentation' && role !== 'none' ? role : 'link';
    if (tag === 'BUTTON' || tag === 'SUMMARY') return role === 'tab' || role === 'menuitem' || role === 'switch' || role === 'checkbox' || role === 'option' || role === 'link' ? role : 'button';
    if (tag === 'SELECT') return 'select';
    if (tag === 'TEXTAREA') return 'textarea';
    if (tag === 'INPUT') {
      var t = (el.getAttribute('type') || 'text').toLowerCase();
      if (t === 'submit' || t === 'button' || t === 'reset' || t === 'image') return 'button';
      if (t === 'checkbox' || t === 'radio') return role === 'switch' ? 'switch' : t;
      return 'input';
    }
    if (role && role !== 'presentation' && role !== 'none' && role !== 'generic') return role;
    if (el.isContentEditable) return 'textbox';
    return 'clickable';
  }
  function name(el, doc, k) {
    var tag = el.tagName, type = (el.getAttribute('type') || '').toLowerCase();
    var n = clean(el.getAttribute('aria-label'));
    if (!n && el.getAttribute('aria-labelledby')) n = byIds(doc, el.getAttribute('aria-labelledby'));
    if (!n && el.labels && el.labels.length) n = clean(Array.prototype.map.call(el.labels, function (l) { return l.innerText || l.textContent; }).join(' '));
    if (!n && tag === 'INPUT' && (type === 'submit' || type === 'button' || type === 'reset')) n = clean(el.value);
    if (!n && tag !== 'INPUT' && tag !== 'TEXTAREA' && tag !== 'SELECT' && !el.isContentEditable) n = clean(el.innerText || el.textContent);
    if (!n && el.querySelector) { var img = el.querySelector('img[alt]'); if (img) n = clean(img.getAttribute('alt')); }
    if (!n) n = clean(el.getAttribute('title'));
    if (!n && tag === 'INPUT' && type === 'image') n = clean(el.getAttribute('alt'));
    if (!n && (k === 'input' || k === 'textarea' || k === 'select')) n = clean(el.getAttribute('name') || el.getAttribute('id'));
    return cut(n, 120);
  }
  function state(el, k, type) {
    var s = [];
    if (k === 'checkbox' || k === 'radio' || k === 'switch' || k === 'menuitemcheckbox' || k === 'menuitemradio') {
      var c = el.tagName === 'INPUT' ? el.checked : el.getAttribute('aria-checked') === 'true';
      s.push(c ? 'checked' : 'unchecked');
    }
    if (el.getAttribute('aria-pressed') === 'true') s.push('pressed');
    if (el.getAttribute('aria-selected') === 'true') s.push('selected');
    var ex = el.getAttribute('aria-expanded');
    if (ex) s.push(ex === 'true' ? 'expanded' : 'collapsed');
    if (el.disabled || el.getAttribute('aria-disabled') === 'true') s.push('disabled');
    if (el.required || el.getAttribute('aria-required') === 'true') s.push('required');
    if (el.readOnly && (k === 'input' || k === 'textarea')) s.push('read-only');
    if (el.getAttribute('aria-invalid') === 'true') s.push('invalid');
    if (type === 'password' && el.value) s.push('filled');
    var root = el.getRootNode ? el.getRootNode() : el.ownerDocument;
    if (root && root.activeElement === el) s.push('focused');
    return s;
  }
  function value(el, k, type) {
    if (k === 'select') { var o = el.options[el.selectedIndex]; return o ? clean(o.text) : ''; }
    if (k === 'input' || k === 'textarea') {
      if (type === 'password' || type === 'file') return '';
      return cut(el.value || '', 200);
    }
    if (el.isContentEditable) return cut(clean(el.innerText), 200);
    return '';
  }
  function consider(el, doc, win, viaPointer) {
    var type = el.tagName === 'INPUT' ? (el.getAttribute('type') || 'text').toLowerCase() : '';
    if (type === 'hidden') return;
    if (!shown(el, win)) return;
    var k = kind(el);
    var n = name(el, doc, k);
    if (k === 'clickable' && (!n || (el.querySelector && el.querySelector(NATIVE)))) return;
    if (!viaPointer && k === 'clickable' && el.hasAttribute('tabindex') && !el.hasAttribute('onclick') && win.getComputedStyle(el).cursor !== 'pointer') return;
    total++;
    if (out.length >= maxEls) return;
    refs.push(el);
    var ref = refs.length;
    el.setAttribute('data-prism-ref', String(ref));
    var e = { ref: ref, kind: k, name: n };
    if (k === 'input' && type) e.type = type;
    var ph = clean(el.getAttribute('placeholder'));
    if (ph && ph !== n) e.placeholder = cut(ph, 80);
    var v = value(el, k, type);
    if (v) e.value = v;
    if (k === 'link' && el.href && String(el.href).indexOf('javascript:') !== 0) e.href = String(el.href);
    if (k === 'select') e.options = Array.prototype.map.call(el.options, function (o) { return cut(clean(o.text), 60); }).slice(0, 60);
    var st = state(el, k, type);
    if (st.length) e.state = st;
    if (win !== top) e.frame = true;
    out.push(e);
  }
  function pointer(el, win) {
    var cs = win.getComputedStyle(el);
    if (!cs || cs.cursor !== 'pointer') return false;
    var p = el.parentElement;
    return !p || win.getComputedStyle(p).cursor !== 'pointer';
  }
  function collect(root, doc, win) {
    var all = root.querySelectorAll('*');
    for (var i = 0; i < all.length; i++) {
      if (++scanned > 8000) return;
      var el = all[i];
      if (el.matches(SEL)) consider(el, doc, win, false);
      else if (el.tagName !== 'BODY' && el.tagName !== 'HTML' && pointer(el, win)) consider(el, doc, win, true);
      if (el.shadowRoot) collect(el.shadowRoot, doc, win);
    }
  }
  function walk(doc, win) {
    if (!doc || !doc.body) return;
    collect(doc.body, doc, win);
    texts.push(doc.body.innerText || '');
    var fs = doc.querySelectorAll('iframe,frame');
    for (var i = 0; i < fs.length; i++) {
      var f = fs[i];
      if (!shown(f, win)) continue;
      var d = null;
      try { d = f.contentDocument; } catch (e) {}
      if (d && d.body) walk(d, f.contentWindow);
      else if (f.src && String(f.src).indexOf('http') === 0) frames.push(String(f.src));
    }
  }
  walk(document, window);
  var text = texts.join('\n\n');
  if (text.length > maxText + 2000) text = text.slice(0, maxText + 2000);
  var se = document.scrollingElement || document.documentElement;
  return JSON.stringify({
    title: document.title || '', url: location.href, text: text, elements: out, total: total, frames: frames,
    scrollTop: se ? se.scrollTop : 0, scrollHeight: se ? se.scrollHeight : 0, viewHeight: window.innerHeight
  });
})($maxText, $maxElements, ${lit(SELECTOR)}, ${lit(NATIVE)})
""".trimIndent()

    /** The element with [ref] in a script's scope as `el`, or the script returns {"error":"stale"}. */
    private fun withElement(ref: Int, body: String) = """
(function () {
  var el = (window.__prismRefs || [])[$ref - 1];
  if (!el || !el.isConnected) return JSON.stringify({ error: 'stale' });
$body
})()
""".trimIndent()

    /**
     * Scrolls [ref] into view and says where its middle is in the WebView's
     * pixels (x, y) and whether a tap there lands on it (hit).
     */
    fun locate(ref: Int) = withElement(ref, """
  try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
  var r = el.getBoundingClientRect();
  var x = r.left + r.width / 2, y = r.top + r.height / 2;
  var root = el.getRootNode ? el.getRootNode() : el.ownerDocument;
  var hit = (root.elementFromPoint ? root : el.ownerDocument).elementFromPoint(x, y);
  var on = !!hit && (hit === el || el.contains(hit));
  if (!on && hit && el.labels) for (var i = 0; i < el.labels.length; i++) if (el.labels[i].contains(hit)) on = true;
  var w = el.ownerDocument.defaultView;
  while (w && w !== window && w.frameElement) {
    var fe = w.frameElement, fr = fe.getBoundingClientRect();
    x += fr.left + fe.clientLeft; y += fr.top + fe.clientTop;
    w = w.parent;
  }
  var inside = x >= 0 && y >= 0 && x < window.innerWidth && y < window.innerHeight;
  var vv = window.visualViewport, s = vv ? vv.scale : 1, ox = vv ? vv.offsetLeft : 0, oy = vv ? vv.offsetTop : 0;
  var dpr = window.devicePixelRatio || 1;
  return JSON.stringify({ x: (x - ox) * s * dpr, y: (y - oy) * s * dpr, hit: on && inside, tag: el.tagName.toLowerCase(),
    type: (el.getAttribute('type') || '').toLowerCase() });
""")

    /** Clicks [ref] with script events (when a tap can't reach it). */
    fun click(ref: Int) = withElement(ref, """
  try { el.scrollIntoView({ block: 'center' }); } catch (e) {}
  try { el.focus({ preventScroll: true }); } catch (e) {}
  var w = el.ownerDocument.defaultView, r = el.getBoundingClientRect();
  var o = { bubbles: true, cancelable: true, composed: true, view: w, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, button: 0 };
  ['pointerdown', 'mousedown', 'pointerup', 'mouseup'].forEach(function (t) {
    var E = t.indexOf('pointer') === 0 && w.PointerEvent ? w.PointerEvent : w.MouseEvent;
    try { el.dispatchEvent(new E(t, o)); } catch (e) {}
  });
  el.click();
  return JSON.stringify({ ok: true });
""")

    /**
     * Types [text] into [ref] as a person would look to the page (focus,
     * select what's there, insertText), else with the value's native setter
     * and input/change events (what React and Knockout listen to); with
     * [submit], Enter and the form's submission.
     */
    fun type(ref: Int, text: String, submit: Boolean) = withElement(ref, """
  var text = ${lit(text)}, submit = $submit;
  var w = el.ownerDocument.defaultView, doc = el.ownerDocument, tag = el.tagName;
  var type = (el.getAttribute('type') || 'text').toLowerCase();
  if (tag === 'INPUT' && ['checkbox', 'radio', 'submit', 'button', 'reset', 'image', 'file', 'hidden', 'range', 'color'].indexOf(type) >= 0)
    return JSON.stringify({ error: 'not-text', type: type });
  if (tag !== 'INPUT' && tag !== 'TEXTAREA' && !el.isContentEditable) {
    var inner = el.querySelector && el.querySelector('input:not([type=hidden]),textarea,[contenteditable=""],[contenteditable=true]');
    if (!inner) return JSON.stringify({ error: 'not-text', type: tag.toLowerCase() });
    el = inner; tag = el.tagName; type = (el.getAttribute('type') || 'text').toLowerCase();
  }
  try { el.scrollIntoView({ block: 'center' }); } catch (e) {}
  try { el.focus(); } catch (e) {}
  var done = false;
  if (el.isContentEditable) {
    try { var range = doc.createRange(); range.selectNodeContents(el); var sel = w.getSelection(); sel.removeAllRanges(); sel.addRange(range); } catch (e) {}
    try { done = doc.execCommand('insertText', false, text); } catch (e) {}
    if (!done) { el.textContent = text; el.dispatchEvent(new w.InputEvent('input', { bubbles: true, composed: true, inputType: 'insertText', data: text })); }
  } else {
    try { el.select(); } catch (e) {}
    if (text.length > 0) { try { done = doc.execCommand('insertText', false, text); } catch (e) {} }
    if (!done || (text.length > 0 && !el.value)) {
      var proto = tag === 'INPUT' ? w.HTMLInputElement.prototype : w.HTMLTextAreaElement.prototype;
      var setter = Object.getOwnPropertyDescriptor(proto, 'value').set;
      setter.call(el, text);
      el.dispatchEvent(new w.InputEvent('input', { bubbles: true, composed: true, inputType: 'insertText', data: text }));
    }
    el.dispatchEvent(new w.Event('change', { bubbles: true }));
  }
  var submitted = false;
  if (submit) {
    var k = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true, composed: true };
    var go = el.dispatchEvent(new w.KeyboardEvent('keydown', k));
    el.dispatchEvent(new w.KeyboardEvent('keypress', k));
    el.dispatchEvent(new w.KeyboardEvent('keyup', k));
    if (go && el.form && el.isConnected) {
      var btn = el.form.querySelector('button[type=submit],input[type=submit],button:not([type])');
      try { if (el.form.requestSubmit) el.form.requestSubmit(btn || undefined); else el.form.submit(); submitted = true; } catch (e) { try { el.form.requestSubmit(); submitted = true; } catch (e2) {} }
    }
  }
  return JSON.stringify({ ok: true, value: type === 'password' ? '' : (el.isContentEditable ? el.innerText : el.value).slice(0, 200), submitted: submitted });
""")

    /** Picks the option of the <select> [ref] whose text or value is [option] (exactly, else containing it). */
    fun select(ref: Int, option: String) = withElement(ref, """
  var want = ${lit(option)}.trim().toLowerCase();
  if (el.tagName !== 'SELECT') return JSON.stringify({ error: 'not-select' });
  var opts = Array.prototype.slice.call(el.options);
  function t(o) { return (o.text || '').replace(/\s+/g, ' ').trim().toLowerCase(); }
  var o = opts.filter(function (o) { return t(o) === want || (o.value || '').toLowerCase() === want; })[0]
    || opts.filter(function (o) { return t(o).indexOf(want) >= 0; })[0];
  if (!o) return JSON.stringify({ error: 'no-option', options: opts.map(function (o) { return o.text; }).slice(0, 60) });
  var w = el.ownerDocument.defaultView;
  try { el.focus(); } catch (e) {}
  var setter = Object.getOwnPropertyDescriptor(w.HTMLSelectElement.prototype, 'value').set;
  setter.call(el, o.value);
  o.selected = true;
  el.dispatchEvent(new w.Event('input', { bubbles: true }));
  el.dispatchEvent(new w.Event('change', { bubbles: true }));
  return JSON.stringify({ ok: true, picked: o.text });
""")

    /** Scrolls the page (or its main scrolling box) [direction]: up, down, top, bottom. */
    fun scroll(direction: String) = """
(function (dir) {
  var se = document.scrollingElement || document.documentElement;
  function box() {
    if (se.scrollHeight > se.clientHeight + 5) return se;
    var best = null, area = 0, all = document.querySelectorAll('*');
    for (var i = 0; i < all.length && i < 6000; i++) {
      var e = all[i];
      if (e.scrollHeight > e.clientHeight + 20) {
        var oy = getComputedStyle(e).overflowY;
        if (oy === 'auto' || oy === 'scroll') { var a = e.clientWidth * e.clientHeight; if (a > area) { area = a; best = e; } }
      }
    }
    return best || se;
  }
  var s = box(), before = s.scrollTop, step = Math.max(200, (s === se ? window.innerHeight : s.clientHeight) * 0.8);
  if (dir === 'down') s.scrollTop = before + step;
  else if (dir === 'up') s.scrollTop = before - step;
  else if (dir === 'top') s.scrollTop = 0;
  else s.scrollTop = s.scrollHeight;
  return JSON.stringify({ moved: s.scrollTop !== before });
})(${lit(direction)})
""".trimIndent()

    /** Whether the page is loaded and how long since its DOM last changed (ms): {"ready", "quiet"}. */
    const val SETTLE = """
(function () {
  var w = window;
  if (!w.__prismObserver) {
    w.__prismChanged = Date.now();
    try {
      w.__prismObserver = new MutationObserver(function () { w.__prismChanged = Date.now(); });
      w.__prismObserver.observe(document, { subtree: true, childList: true, attributes: true, characterData: true });
    } catch (e) {}
  }
  return JSON.stringify({ ready: document.readyState, quiet: Date.now() - w.__prismChanged });
})()
"""

    /** Whether the page's text (same-origin frames too) contains [text], case-insensitively: "yes" or "no". */
    fun contains(text: String) = """
(function (q) {
  q = q.toLowerCase();
  function has(d) {
    try {
      if (d.body && (d.body.innerText || '').toLowerCase().indexOf(q) >= 0) return true;
      var fs = d.querySelectorAll('iframe,frame');
      for (var i = 0; i < fs.length; i++) { var c = null; try { c = fs[i].contentDocument; } catch (e) {} if (c && has(c)) return true; }
    } catch (e) {}
    return false;
  }
  return has(document) ? 'yes' : 'no';
})(${lit(text)})
""".trimIndent()
}

/** The result of a script that acts on an element ([BrowserScripts.locate], click, type, select). */
@Serializable
data class ElementResult(
    val ok: Boolean = false,
    val error: String = "",
    val x: Double = 0.0,
    val y: Double = 0.0,
    val hit: Boolean = false,
    val tag: String = "",
    val type: String = "",
    val value: String = "",
    val picked: String = "",
    val submitted: Boolean = false,
    /** A scroll moved the page. */
    val moved: Boolean = false,
    val options: List<String> = emptyList(),
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun parse(raw: String?): ElementResult? =
            BrowserPage.unwrap(raw)?.let { runCatching { json.decodeFromString(serializer(), it) }.getOrNull() }
    }
}

/** What [BrowserScripts.SETTLE] reports: the document's readyState and the milliseconds since its DOM last changed. */
@Serializable
data class SettleState(val ready: String = "", val quiet: Long = 0) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun parse(raw: String?): SettleState? =
            BrowserPage.unwrap(raw)?.let { runCatching { json.decodeFromString(serializer(), it) }.getOrNull() }
    }
}
