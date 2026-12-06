package at.quickme.prism.shared

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/**
 * The replica through the bindings, end to end: rocky-prism-ffi opens a
 * Rocky database in [directory] (empty), a setting written through it reads
 * back, an edit wakes a change watcher, rocky-prism's validation arrives as
 * an error, and the data is still there after reopening.
 * Throws on the first failure.
 */
suspend fun replicaTests(directory: String) {
    var replica = PrismReplica.open(directory)
    // The Prism API on the replica, through the client the apps use.
    val api = replica.client("david-pixel", waitSeconds = 0)
    // A fresh replica has no default model, and Prism no model catalog (T3 owns it).
    val empty = api.modelSettings()
    check(empty.model == ModelChoice() && empty.models.isEmpty()) { "fresh model settings: $empty" }
    val opus = ModelChoice("claudeAgent", "Claude", "claude-1/claude-opus-5-5")
    val saved = coroutineScope {
        val changed = async { withTimeout(10_000) { replica.changes(listOf("settings")).first() } }
        // Let the watcher subscribe before the write it waits for.
        kotlinx.coroutines.delay(200)
        val saved = api.setModel(opus)
        check("settings" in changed.await()) { "change watcher missed the settings write" }
        saved
    }
    check(saved.model == opus) { "saved model: ${saved.model}" }

    val refused = try {
        api.setModel(ModelChoice("claudeAgent", "Claude", ""))
        null
    } catch (e: PrismError) {
        e
    }
    check(refused?.status == 400) { "a model without its ID was accepted: ${refused?.status}" }

    check(api.alerts("open").isEmpty()) { "alerts on an empty replica" }
    check(api.agents("active").isEmpty()) { "agents on an empty replica" }
    val missing = try {
        api.alert(999)
        null
    } catch (e: PrismError) {
        e
    }
    check(missing?.status == 404 && missing.code == "not_found") { "missing alert: ${missing?.status} ${missing?.code}" }
    // No worker leads: the start is queued, and answers with no thread yet.
    val queued = api.startAgent("do", null, "update brew", PrismClient.requestId())
    check(queued.id.isEmpty() && queued.state == "running") { "queued start: $queued" }
    val invalid = try {
        api.startAgent("paint", null, "x", PrismClient.requestId())
        null
    } catch (e: PrismError) {
        e
    }
    check(invalid?.status == 400) { "an unknown task was accepted" }
    check(PrismReplica.peers("wss://a\n wss://b ,\n") == listOf("wss://a", "wss://b")) { "peers" }
    // Publications: none yet, and a stop of one that isn't there is a 404.
    check(api.publications().isEmpty()) { "publications on an empty replica" }
    val noPublication = try {
        api.stopPublication("p-9")
        null
    } catch (e: PrismError) {
        e
    }
    check(noPublication?.status == 404) { "stopping a missing publication: ${noPublication?.status}" }
    // A link's QR code, from the bindings (version 2 at level M: 25 modules).
    val qr = QrCode.of("https://demo.quickme.at/")
    check(qr != null && qr.size == 25 && qr.dark(0, 0) && !qr.dark(7, 0)) { "QR code: ${qr?.size}" }
    // A Mac's presence lands in its row (PUT /v1/presence).
    coroutineScope {
        val changed = async { withTimeout(10_000) { replica.changes(listOf("presence")).first() } }
        kotlinx.coroutines.delay(200)
        api.reportPresence(present = true, reason = "input", lastInputAt = 100)
        check("presence" in changed.await()) { "the presence write changed no presence row" }
    }

    // The assistant's conversations: stored, read back, listed, deleted.
    val stored = api.saveAssistantConversation(
        "c-1", 0, "s-1", "Weather?", 100, 200,
        listOf(StoredEntry("e0", """{"type":"user","text":"Weather?"}"""), StoredEntry("tool:1", "{}")),
        listOf("""{"m":1}""", """{"m":2}"""),
    )
    check(stored == 1L) { "stored: $stored" }
    // Its answer lost, the identical save again: the same answer.
    val retried = api.saveAssistantConversation(
        "c-1", 0, "s-1", "Weather?", 100, 200,
        listOf(StoredEntry("e0", """{"type":"user","text":"Weather?"}"""), StoredEntry("tool:1", "{}")),
        listOf("""{"m":1}""", """{"m":2}"""),
    )
    check(retried == 1L) { "the retry of a committed save: $retried" }
    val stale = try {
        api.saveAssistantConversation("c-1", 0, "s-other", "x", 1, 1, emptyList(), emptyList())
        null
    } catch (e: PrismError) {
        e
    }
    check(stale?.status == 409) { "a save on an old revision: ${stale?.status}" }
    val read = api.assistantConversation("c-1")
    check(read.conversation == AssistantConversation("c-1", "david-pixel", "Weather?", 100, 200, 1)) { "read: ${read.conversation}" }
    check(read.entries.map { it.id } == listOf("e0", "tool:1") && read.history == listOf("""{"m":1}""", """{"m":2}""")) { "read: $read" }
    check(api.assistantConversations().map { it.id } == listOf("c-1")) { "conversation list" }
    api.deleteAssistantConversation("c-1")
    val gone = try {
        api.assistantConversation("c-1")
        null
    } catch (e: PrismError) {
        e
    }
    check(gone?.status == 404) { "a deleted conversation still read: ${gone?.status}" }
    val savedAgain = try {
        api.saveAssistantConversation("c-1", 1, "s-back", "back", 1, 1, emptyList(), emptyList())
        null
    } catch (e: PrismError) {
        e
    }
    check(savedAgain?.status == 410 && savedAgain.code == "gone") { "a deleted conversation saved again: ${savedAgain?.status}" }

    replica.close()
    val closed = try {
        replica.client("david-pixel", waitSeconds = 0).modelSettings()
        null
    } catch (e: Exception) {
        e
    }
    check(closed != null) { "a closed replica still answered" }

    replica = PrismReplica.open(directory)
    try {
        val reopened = replica.client("david-pixel", waitSeconds = 0).modelSettings()
        check(reopened.model == opus) { "reopened: ${reopened.model}" }
    } finally {
        replica.close()
    }
}
