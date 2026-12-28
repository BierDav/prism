// Downloads for Ferry that only a person's browser gets (its README, "Browser
// downloads"; docs/click-n-load.md). Some file servers ask for a browser check
// (Cloudflare) and let in the browser that passed it. Ferry queues such a file;
// Prism long-polls GET /api/browser-downloads and opens the address in a web
// view of its own:
//
// - The check usually passes by itself, as in any browser, or was passed
//   before: the file then comes and no window opens.
// - A check still there after 20 s wants the owner, who answers it in the
//   window. The window opens by itself for a package just added or resumed on
//   Ferry's page; later a notification comes first. Prism never answers a check.
// - The download then goes to Ferry in pieces while it arrives here. The copy
//   on this Mac is deleted at the end. Ferry says from which byte it wants the
//   file, so a restart of Ferry costs nothing that was sent.
//
// The web view's cookies are its own (a separate data store), stay on this Mac
// and are kept, so the next file usually needs no check.

package at.quickme.prism.mac.ferry

import at.quickme.prism.mac.Notifications
import at.quickme.prism.mac.Problem
import at.quickme.prism.mac.log
import at.quickme.prism.mac.mainScope
import at.quickme.prism.mac.reportSelfTest
import at.quickme.prism.mac.requestId
import at.quickme.prism.mac.secondsNow
import at.quickme.prism.mac.text
import at.quickme.prism.mac.toByteArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import platform.AppKit.NSApplication
import platform.AppKit.NSWindowDelegateProtocol
import platform.AppKit.NSWorkspace
import platform.Foundation.NSActivityAutomaticTerminationDisabled
import platform.Foundation.NSActivityIdleSystemSleepDisabled
import platform.Foundation.NSCharacterSet
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMakeRect
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSNotification
import platform.Foundation.NSNumber
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorCancelled
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLVolumeAvailableCapacityForImportantUsageKey
import platform.Foundation.NSUUID
import platform.Foundation.beginActivityWithOptions
import platform.Foundation.closeFile
import platform.Foundation.endActivity
import platform.Foundation.fileHandleForReadingAtPath
import platform.Foundation.readDataOfLength
import platform.Foundation.seekToFileOffset
import platform.Foundation.setValue
import platform.Foundation.stringByAddingPercentEncodingWithAllowedCharacters
import platform.WebKit.WKDownload
import platform.WebKit.WKDownloadDelegateProtocol
import platform.WebKit.WKNavigation
import platform.WebKit.WKNavigationAction
import platform.WebKit.WKNavigationActionPolicy
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKNavigationResponse
import platform.WebKit.WKNavigationResponsePolicy
import platform.WebKit.WKNavigationTypeLinkActivated
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.WebKit.WKWebsiteDataStore
import platform.darwin.NSObject
import platform.darwin.NSObjectProtocol
import platform.posix.getpid
import platform.posix.kill

/** @property hosts where the file may come from */
@Serializable
data class FerryDownload(
    val id: String,
    val url: String,
    val referer: String? = null,
    val hosts: List<String>,
    val filename: String,
    val interactive: Boolean,
)

class FerryDownloads(config: FerryConfig?) {
    @Serializable
    private class Downloads(val downloads: List<FerryDownload>)

    private val client = FerryClient.of(config)

    /** This run of Prism, for Ferry: one Mac at a time sends a file. */
    private val name = requestId()
    private var known = emptyList<String>()
    private val jobs = mutableMapOf<String, BrowserDownload>()

    /** A restart would discard the file even while it is being sent to Ferry. */
    val isDownloading: Boolean get() = jobs.values.any { it.isDownloading }

    /** Given up here, and Ferry has not heard it yet. */
    private val cancelling = mutableSetOf<String>()

    fun start() {
        val client = client ?: return
        removeLeftovers()
        log("ferry downloads: watching ${client.base}")
        mainScope.launch {
            client.poll("api/browser-downloads", "ferry downloads", { known }) {
                update(client, FerryClient.json.decodeFromString<Downloads>(it.decodeToString()).downloads)
            }
        }
    }

    private fun update(client: FerryClient, list: List<FerryDownload>) {
        val ids = list.map { it.id }
        // Another Mac has it, or it was paused or deleted. One that downloads here is off the list
        // too, and goes on.
        jobs.values.toList().filter { it.ask.id !in ids && !it.isDownloading }.forEach { it.end(End.Quiet) }
        known = ids
        for (ask in list) {
            if (ask.id in jobs || ask.id in cancelling) continue
            jobs[ask.id] = BrowserDownload(ask, client, name) { end ->
                jobs.remove(ask.id)
                when (end) {
                    End.Quiet -> Unit
                    End.Closed -> cancel(client, ask.id, null)
                    is End.Failed -> cancel(client, ask.id, end.reason)
                }
            }
        }
    }

    /**
     * Tells Ferry, which waits for the file until it hears it. After 60 tries in vain, what it still
     * lists starts again.
     */
    private fun cancel(client: FerryClient, id: String, reason: String?) {
        val query = mapOf("client" to name) + if (reason == null) emptyMap() else mapOf("reason" to reason)
        cancelling += id
        mainScope.launch {
            for (attempt in 1..60) {
                val status = try {
                    client.send("DELETE", "api/browser-downloads/$id", query).status
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    500
                }
                if (status < 500) break
                delay(5000)
            }
            cancelling -= id
        }
    }

    /** From the notification. */
    fun open(id: String) {
        jobs[id]?.show()
    }
}

/** How a [BrowserDownload] ended. */
internal sealed interface End {
    /** Nothing to tell Ferry. */
    data object Quiet : End

    data object Closed : End

    class Failed(val reason: String) : End
}

/** What a server answered: the file, a page for a person, or neither. */
internal enum class AnswerKind {
    FILE, PAGE, ERROR;

    companion object {
        fun of(status: Int, type: String?, challenge: String?): AnswerKind = when {
            challenge == "challenge" -> PAGE
            status !in 200..299 -> ERROR
            type == "text/html" || type == "application/xhtml+xml" -> PAGE
            else -> FILE
        }
    }
}

private const val LEGAL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~:/?#@!$&'()*+,;=%"

/**
 * The address as Ferry wrote it, with what NSURL does not take ("[720p]") escaped. NSURL alone would
 * then escape every "%" again.
 */
private fun address(text: String): NSURL? = NSURL.URLWithString(
    @Suppress("CAST_NEVER_SUCCEEDS")
    (text as platform.Foundation.NSString)
        .stringByAddingPercentEncodingWithAllowedCharacters(NSCharacterSet.characterSetWithCharactersInString(LEGAL)) ?: return null,
)

/** https on one of the site's domains, or below one. */
private fun isAllowed(url: NSURL?, hosts: List<String>): Boolean {
    val host = url?.takeIf { it.scheme == "https" }?.host?.lowercase() ?: return false
    return hosts.any { host == it || host.endsWith(".$it") }
}

/** Paused, skipped or deleted in Ferry. */
private const val UNWANTED = "Ferry no longer wants it"

/** The web view's own cookies, kept between downloads. */
private const val STORE = "6E0C1B0A-6A0B-4B0E-9C53-0F2B7D4A91E6"
private const val PIECE = 8 shl 20

/** How long a check may take before the owner is asked. */
private const val PATIENCE = 20_000L
private val ROOT = NSTemporaryDirectory().trimEnd('/') + "/prism-ferry-downloads"

/** One per running Prism: a second one (`ferry-downloads`) has its own. */
private val DIRECTORY = "$ROOT/${getpid()}"

/** One file: its web view and window, the download, and its way to Ferry. */
internal class BrowserDownload(
    val ask: FerryDownload,
    private val client: FerryClient,
    private val name: String,
    private val onEnd: (End) -> Unit,
) : NSObject(), NSWindowDelegateProtocol, WKNavigationDelegateProtocol, WKDownloadDelegateProtocol {
    private val web = WKWebView(
        NSMakeRect(0.0, 0.0, 560.0, 620.0),
        WKWebViewConfiguration().apply { websiteDataStore = WKWebsiteDataStore.dataStoreForIdentifier(NSUUID(STORE)) },
    )
    private val window = webWindow(web, "Ferry: please pass this browser check")
    private val file = "$DIRECTORY/${requestId()}"
    private val notification = "ferry-download-${ask.id}"
    var isDownloading = false
        private set
    private var isShown = false
    private var isOver = false
    private var hasArrived = false
    private var checking: Job? = null
    private var sender: Job? = null
    private var download: WKDownload? = null
    private var activity: NSObjectProtocol? = null

    init {
        web.navigationDelegate = this
        window.subtitle = ask.filename
        window.delegate = this
        load()
    }

    private fun load() {
        val url = address(ask.url)
        if (url == null || !isAllowed(url, ask.hosts)) return fail("a bad address")
        val request = NSMutableURLRequest(url)
        ask.referer?.let { request.setValue(it, forHTTPHeaderField = "Referer") }
        web.loadRequest(request)
    }

    // --- The person ---

    /** A page instead of the file: a check that passes by itself, or one that needs a person. */
    private fun waitForCheck() {
        if (checking != null) return
        checking = mainScope.launch {
            delay(PATIENCE)
            if (!isOver && !isDownloading && !isShown) needPerson()
        }
    }

    private fun needPerson() {
        log("ferry downloads: ${ask.filename} needs the owner for its browser check")
        if (ask.interactive) return show()
        Notifications.show(
            id = notification, title = "Ferry needs a browser check", thread = "ferry", hasSound = true,
            body = "${ask.filename}: click to pass it, then it downloads to Ferry.", info = mapOf("ferryDownload" to ask.id),
        )
    }

    fun show() {
        if (isOver || isDownloading) return
        if (!isShown) {
            isShown = true
            // From the notification: the check may have run out by now.
            if (!ask.interactive) load()
        }
        NSApplication.sharedApplication.activateIgnoringOtherApps(true)
        window.makeKeyAndOrderFront(null)
    }

    override fun windowWillClose(notification: NSNotification) {
        if (isOver || isDownloading) return
        log("ferry downloads: ${ask.filename}: window closed")
        end(End.Closed)
    }

    // --- Ending ---

    private fun fail(reason: String) {
        if (isOver) return
        log("ferry downloads: ${ask.filename}: $reason")
        // Not while init runs: the owner has no job to forget yet.
        mainScope.launch { end(End.Failed(reason)) }
    }

    fun end(how: End) {
        if (isOver) return
        isOver = true
        checking?.cancel()
        sender?.cancel()
        download?.cancel { }
        web.stopLoading()
        window.close()
        Notifications.remove(listOf(notification))
        NSFileManager.defaultManager.removeItemAtPath(file, null)
        activity?.let { NSProcessInfo.processInfo.endActivity(it) }
        activity = null
        onEnd(how)
    }

    // --- The page ---

    override fun webView(webView: WKWebView, decidePolicyForNavigationAction: WKNavigationAction, decisionHandler: (WKNavigationActionPolicy) -> Unit) {
        val action = decidePolicyForNavigationAction
        val url = action.request.URL
        // The page stays on the site; its links to elsewhere open in the browser.
        if (action.targetFrame?.mainFrame != false && url != null && !isAllowed(url, ask.hosts) && url.scheme != "about") {
            if (action.navigationType == WKNavigationTypeLinkActivated && url.scheme == "https") NSWorkspace.sharedWorkspace.openURL(url)
            decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyCancel)
        } else {
            decisionHandler(WKNavigationActionPolicy.WKNavigationActionPolicyAllow)
        }
    }

    override fun webView(webView: WKWebView, decidePolicyForNavigationResponse: WKNavigationResponse, decisionHandler: (WKNavigationResponsePolicy) -> Unit) {
        val http = decidePolicyForNavigationResponse.response as? NSHTTPURLResponse
        if (!decidePolicyForNavigationResponse.forMainFrame || http == null) {
            decisionHandler(WKNavigationResponsePolicy.WKNavigationResponsePolicyAllow)
            return
        }
        when (AnswerKind.of(http.statusCode.toInt(), http.MIMEType, http.valueForHTTPHeaderField("cf-mitigated"))) {
            AnswerKind.FILE -> decisionHandler(WKNavigationResponsePolicy.WKNavigationResponsePolicyDownload)
            AnswerKind.PAGE -> {
                decisionHandler(WKNavigationResponsePolicy.WKNavigationResponsePolicyAllow)
                waitForCheck()
            }
            AnswerKind.ERROR -> {
                decisionHandler(WKNavigationResponsePolicy.WKNavigationResponsePolicyCancel)
                fail("HTTP ${http.statusCode}")
            }
        }
    }

    override fun webView(webView: WKWebView, didFailProvisionalNavigation: WKNavigation?, withError: NSError) {
        // Cancelled above, or the page became a download.
        if (withError.code == NSURLErrorCancelled || withError.domain == "WebKitErrorDomain" && withError.code == 102L) return
        fail(withError.localizedDescription)
    }

    // --- The download ---

    override fun webView(webView: WKWebView, navigationResponse: WKNavigationResponse, didBecomeDownload: WKDownload) {
        download = didBecomeDownload
        didBecomeDownload.delegate = this
        isDownloading = true
        window.orderOut(null)
        Notifications.remove(listOf(notification))
        activity = NSProcessInfo.processInfo.beginActivityWithOptions(
            NSActivityIdleSystemSleepDisabled or NSActivityAutomaticTerminationDisabled, "Downloading for Ferry",
        )
    }

    override fun download(download: WKDownload, decideDestinationUsingResponse: NSURLResponse, suggestedFilename: String, completionHandler: (NSURL?) -> Unit) {
        val size = decideDestinationUsingResponse.expectedContentLength
        val problem = if (isOver) null else problemWith(size)
        problem?.let(::fail)
        if (isOver || problem != null) return completionHandler(null)
        log("ferry downloads: ${ask.filename}: downloading $size bytes")
        sender = mainScope.launch { send(size) }
        completionHandler(NSURL.fileURLWithPath(file))
    }

    private fun problemWith(size: Long): String? {
        if (size <= 0) return "the server does not say how large the file is"
        if (!NSFileManager.defaultManager.createDirectoryAtPath(DIRECTORY, true, null, null)) return "can't write to $DIRECTORY"
        val key = NSURLVolumeAvailableCapacityForImportantUsageKey
        val free = NSURL.fileURLWithPath(DIRECTORY).resourceValuesForKeys(listOf(key), null)?.get(key) as? NSNumber
        return if (free != null && free.longLongValue <= size + 2_000_000_000) "not enough free space on the Mac" else null
    }

    override fun downloadDidFinish(download: WKDownload) {
        hasArrived = true
    }

    // Ferry keeps what it has and asks again.
    override fun download(download: WKDownload, didFailWithError: NSError, resumeData: NSData?) = fail(didFailWithError.localizedDescription)

    // --- To Ferry ---

    @Serializable
    private class Answer(val offset: Long? = null, val done: Boolean? = null)

    private fun answer(body: ByteArray): Answer? = runCatching { FerryClient.json.decodeFromString<Answer>(body.decodeToString()) }.getOrNull()

    /** Sends the file as it arrives. */
    private suspend fun send(size: Long) {
        // Where Ferry wants to go on. Null: it has to be asked.
        var offset: Long? = null
        var lastSent = 0.0
        var lost: Double? = null
        while (true) {
            val isComplete = hasArrived
            val here = length()
            if (isComplete && here != size) return fail("the download ended at $here of $size bytes")
            try {
                val from = offset
                if (from == null) {
                    offset = ask(size) ?: return
                    continue
                }
                // Ferry may be ahead of a download that started over.
                val ready = maxOf(0, here - from)
                val quiet = secondsNow() - lastSent
                if (ready < PIECE && !(ready > 0 && (isComplete || quiet > 5)) && quiet <= 20) {
                    delay(500)
                    continue
                }
                val bytes = withContext(Dispatchers.IO) { read(from, minOf(ready, PIECE.toLong())) }
                val answer = client.send(
                    "PUT", path, mapOf("client" to name, "offset" to "$from"), bytes, "application/octet-stream", timeoutSeconds = 120,
                )
                lastSent = secondsNow()
                val reply = answer(answer.body)
                if (answer.status == 200 && reply?.done == true) return finish("Ferry has it")
                if (answer.status == 410) return finish(UNWANTED)
                offset = if (answer.status == 200 || answer.status == 409) reply?.offset else null
                if (offset == null) throw Problem("HTTP ${answer.status}")
                lost = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                offset = null
                if (lost == null) log("ferry downloads: ${ask.filename}: Ferry does not take it (${e.text}); trying again")
                val since = lost ?: secondsNow()
                lost = since
                // Ferry restarts, or can't take the pieces.
                if (secondsNow() - since > 300) return finish("given up")
                delay(5000)
            }
        }
    }

    private val path get() = "api/browser-downloads/${ask.id}"

    /** From which byte Ferry wants the file, or null if it needs nothing more from here. */
    private suspend fun ask(size: Long): Long? {
        val answer = client.send("POST", path, mapOf("client" to name), buildJsonObject { put("size", size) }.toString().encodeToByteArray())
        when (answer.status) {
            200 -> Unit
            409 -> return null.also { finish("another Mac downloads it") }
            410 -> return null.also { finish(UNWANTED) }
            else -> throw Problem("HTTP ${answer.status}")
        }
        val reply = answer(answer.body) ?: throw Problem("a bad answer")
        if (reply.done == true) return null.also { finish("Ferry has it") }
        return reply.offset ?: 0
    }

    private fun finish(why: String) {
        log("ferry downloads: ${ask.filename}: $why")
        end(End.Quiet)
    }

    private fun length(): Long =
        (NSFileManager.defaultManager.attributesOfItemAtPath(file, null)?.get(NSFileSize) as? NSNumber)?.longLongValue ?: 0

    private fun read(from: Long, count: Long): ByteArray {
        if (count <= 0) return ByteArray(0)
        val handle = NSFileHandle.fileHandleForReadingAtPath(file) ?: throw Problem("can't read the download")
        handle.seekToFileOffset(from.toULong())
        return handle.readDataOfLength(count.toULong()).toByteArray().also { handle.closeFile() }
    }
}

/** What runs that ended left behind. */
private fun removeLeftovers() {
    val files = NSFileManager.defaultManager
    for (name in files.contentsOfDirectoryAtPath(ROOT, null).orEmpty()) {
        val process = name.toString().toIntOrNull()
        if (process != null && process != getpid() && kill(process, 0) == 0) continue
        files.removeItemAtPath("$ROOT/$name", null)
    }
}

/** The rules above, on addresses and answers as such servers have them. */
fun ferryDownloadsSelfTest(): Boolean {
    val hosts = listOf("files.test")
    val file = address("https://public.files.test/A%20Show/A.Show.S01E01[720p][x265].mkv?a=1&b=%5B")
    fun allows(url: String) = isAllowed(NSURL.URLWithString(url), hosts)
    val failures = listOf(
        "address" to (file?.absoluteString == "https://public.files.test/A%20Show/A.Show.S01E01%5B720p%5D%5Bx265%5D.mkv?a=1&b=%5B"),
        "host" to (isAllowed(file, hosts) && allows("https://files.test/")),
        "other host" to (!allows("https://notfiles.test/") && !allows("https://files.test.example/")),
        "plain http" to !allows("http://files.test/"),
        "check" to (AnswerKind.of(403, "text/html", "challenge") == AnswerKind.PAGE),
        "file" to (AnswerKind.of(200, "application/octet-stream", null) == AnswerKind.FILE),
        "page" to (AnswerKind.of(200, "text/html", null) == AnswerKind.PAGE),
        "missing" to (AnswerKind.of(404, "text/html", null) == AnswerKind.ERROR),
    ).filterNot { it.second }.map { it.first }
    return reportSelfTest("Ferry's browser downloads", failures)
}
