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
    val api = replica.client("demo-pixel", waitSeconds = 0)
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
    // A start goes to a host, never into the replica: with none set up it fails.
    val unsent = try {
        api.startAgent("do", null, "update brew", PrismClient.requestId())
        null
    } catch (e: PrismError) {
        e
    }
    check(unsent?.status == 503 && unsent.code == "failed") { "a start with no host: ${unsent?.status} ${unsent?.code}" }
    val invalid = try {
        api.startAgent("paint", null, "x", PrismClient.requestId())
        null
    } catch (e: PrismError) {
        e
    }
    check(invalid?.status == 400) { "an unknown task was accepted" }
    check(PrismReplica.peers("wss://a\n wss://b ,\n") == listOf("wss://a", "wss://b")) { "peers" }
    // A Mac's presence lands in its row (PUT /v1/presence).
    coroutineScope {
        val changed = async { withTimeout(10_000) { replica.changes(listOf("presence")).first() } }
        kotlinx.coroutines.delay(200)
        api.reportPresence(present = true, reason = "input", lastInputAt = 100)
        check("presence" in changed.await()) { "the presence write changed no presence row" }
    }

    replica.close()
    val closed = try {
        replica.client("demo-pixel", waitSeconds = 0).modelSettings()
        null
    } catch (e: Exception) {
        e
    }
    check(closed != null) { "a closed replica still answered" }

    replica = PrismReplica.open(directory)
    try {
        val reopened = replica.client("demo-pixel", waitSeconds = 0).modelSettings()
        check(reopened.model == opus) { "reopened: ${reopened.model}" }
    } finally {
        replica.close()
    }
}
