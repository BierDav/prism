package at.quickme.prism.shared

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/** Local client fixture. Check cache persistence, change events and handling requests without a host. */
suspend fun hostClientTests(directory: String) {
    var connection = HostClient.open(directory)
    // The Prism API on the connection, through the client the apps use.
    val api = connection.client("demo-pixel", waitSeconds = 0)
    // A fresh connection has no default model, and Prism no model catalog (T3 owns it).
    val empty = api.modelSettings()
    check(empty.model == ModelChoice() && empty.models.isEmpty()) { "fresh model settings: $empty" }
    val opus = ModelChoice("claudeAgent", "Claude", "claude-1/claude-opus-5-5")
    val saved = coroutineScope {
        val changed = async { withTimeout(10_000) { connection.changes(listOf("settings")).first() } }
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

    check(api.alerts("open").isEmpty()) { "alerts on an empty connection" }
    check(api.agents("active").isEmpty()) { "agents on an empty connection" }
    val missing = try {
        api.alert(999)
        null
    } catch (e: PrismError) {
        e
    }
    check(missing?.status == 404 && missing.code == "not_found") { "missing alert: ${missing?.status} ${missing?.code}" }
    // A start goes to a host, never into the connection: with none set up it fails.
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
    // A Mac's presence lands in its row (PUT /v1/presence).
    coroutineScope {
        val changed = async { withTimeout(10_000) { connection.changes(listOf("presence")).first() } }
        kotlinx.coroutines.delay(200)
        api.reportPresence(present = true, reason = "input", lastInputAt = 100)
        check("presence" in changed.await()) { "the presence write changed no presence row" }
    }

    connection.close()
    val closed = try {
        connection.client("demo-pixel", waitSeconds = 0).modelSettings()
        null
    } catch (e: Exception) {
        e
    }
    check(closed != null) { "a closed connection still answered" }

    connection = HostClient.open(directory)
    try {
        val reopened = connection.client("demo-pixel", waitSeconds = 0).modelSettings()
        check(reopened.model == opus) { "reopened: ${reopened.model}" }
    } finally {
        connection.close()
    }
}
