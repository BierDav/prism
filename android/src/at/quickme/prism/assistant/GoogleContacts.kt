// The owner's Google Contacts on the phone (core/GooglePeople.kt): read
// through the MCP gateway's Google server (core/GatewayContacts.kt, with the
// assistant's key), kept in a file so a turn never waits for Google, and
// changed by the assistant's contact_save. The phone's own contact list isn't
// read.

package at.quickme.prism.assistant

import android.content.Context
import android.util.Log
import at.quickme.prism.assistant.core.GatewayContacts
import at.quickme.prism.assistant.core.GooglePeople
import at.quickme.prism.assistant.core.McpGateway
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal object GoogleContacts {
    private const val TAG = "PrismContacts"

    private fun file(c: Context) = File(c.applicationContext.noBackupFilesDir, "google-contacts.json")

    /** The gateway's [name] tool for contacts; says why when there is none. */
    private suspend fun tool(c: Context, name: String): McpGateway.Tool {
        val tools = try {
            Integrations.tools(c)
        } catch (e: IllegalStateException) {
            throw IllegalStateException("Google Contacts aren't reachable: ${e.message}")
        }
        val tool = GatewayContacts.find(tools, name)
            ?: throw IllegalStateException("Google Contacts aren't connected: the integrations gateway has no $name tool.")
        if (GatewayContacts.wantsEmail(tool)) {
            throw IllegalStateException("The gateway's Google server asks for the owner's address (user_google_email); it should fill it in itself.")
        }
        return tool
    }

    private suspend fun call(c: Context, name: String, arguments: JsonObject): String =
        Integrations.call(c, tool(c, name).name, arguments)

    /** The contacts as last read (from the file after a restart), with the wall-clock time; null when never read. */
    fun kept(c: Context): Pair<List<JsonObject>, Long>? =
        file(c).takeIf { it.exists() }?.let { f -> runCatching { GooglePeople.decode(f.readText()) }.getOrNull() }

    /** Keeps [all] in the file, as read at [at]. */
    fun keep(c: Context, all: List<JsonObject>, at: Long) {
        runCatching { file(c).writeText(GooglePeople.encode(all, at)) }
            .onFailure { Log.w(TAG, "contacts not kept (${it.javaClass.simpleName})") }
    }

    /** Reads every contact from Google (the caller keeps them). */
    suspend fun read(c: Context): List<JsonObject> {
        val all = ArrayList<JsonObject>()
        var page: String? = null
        do {
            val (people, next) = GatewayContacts.page(call(c, GatewayContacts.LIST, GatewayContacts.listArguments(page)))
            all += people
            page = next
        } while (page != null && all.size < 50_000)
        return all
    }

    private fun one(text: String, what: String): JsonObject =
        GatewayContacts.people(text).firstOrNull() ?: throw IllegalStateException("Google Contacts didn't say the $what contact: ${text.take(300)}")

    /** One contact as Google has it now. */
    suspend fun get(c: Context, id: String): JsonObject =
        one(call(c, GatewayContacts.GET, buildJsonObject { put("contact_id", id) }), "requested")

    /** Adds a contact ([GatewayContacts.create]'s arguments): it as Google has it. */
    suspend fun create(c: Context, arguments: JsonObject): JsonObject =
        one(call(c, GatewayContacts.MANAGE, arguments), "new")

    /** Makes [change] to the contact [id]: it as Google has it after. */
    suspend fun update(c: Context, id: String, change: GooglePeople.Change): JsonObject =
        one(call(c, GatewayContacts.MANAGE, GatewayContacts.update(id, change)), "changed")
}
