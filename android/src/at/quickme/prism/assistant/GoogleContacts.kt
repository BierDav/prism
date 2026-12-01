// The owner's Google Contacts on the phone (core/GooglePeople.kt): read
// through Google's People API with the token of the Gmail account linked in
// QuickMe (QuickMe.providerToken; its connector asks for the contacts
// scope), kept in a file so a turn never waits for Google, and changed by
// the assistant's contact_save. The phone's own contact list isn't read.

package at.quickme.prism.assistant

import android.content.Context
import android.util.Log
import at.quickme.prism.QuickMe
import at.quickme.prism.assistant.core.GooglePeople
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal object GoogleContacts {
    private const val TAG = "PrismContacts"

    private fun file(c: Context) = File(c.applicationContext.noBackupFilesDir, "google-contacts.json")

    private suspend fun headers(c: Context): Map<String, String> = try {
        mapOf("Authorization" to "Bearer " + QuickMe.providerToken(c, "gmail"))
    } catch (e: IllegalStateException) {
        throw IllegalStateException("Google Contacts aren't reachable: ${e.message}")
    }

    /** Google's error for the owner: a missing scope says how to grant it. */
    private fun said(e: HttpException): IllegalStateException = IllegalStateException(
        when (e.status) {
            401, 403 -> "Google refused the Gmail token for contacts. Link Gmail again in QuickMe's Account Center (it now asks for contacts) " +
                "and make sure the People API is on in its Google Cloud project. (${e.message})"
            404 -> "Google has no such contact."
            else -> "Google Contacts failed: ${e.message}"
        },
    )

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
        val h = headers(c)
        val all = ArrayList<JsonObject>()
        var page: String? = null
        do {
            val body = try {
                Http.get(GooglePeople.connectionsUrl(page), h)
            } catch (e: HttpException) {
                throw said(e)
            }
            val (people, next) = GooglePeople.page(body)
            all += people
            page = next
        } while (page != null && all.size < 50_000)
        return all
    }

    /** One contact as Google has it now (with its etag). */
    suspend fun get(c: Context, id: String): JsonObject = try {
        Json.parseToJsonElement(Http.get("${GooglePeople.BASE}/people/$id?personFields=${GooglePeople.FIELDS}&${GooglePeople.CONTACT_ONLY}", headers(c))).jsonObject
    } catch (e: HttpException) {
        throw said(e)
    }

    suspend fun create(c: Context, body: JsonObject): JsonObject = try {
        Json.parseToJsonElement(
            Http.request("POST", "${GooglePeople.BASE}/people:createContact?personFields=${GooglePeople.FIELDS}&${GooglePeople.CONTACT_ONLY}", body.toString(), headers(c)),
        ).jsonObject
    } catch (e: HttpException) {
        throw said(e)
    }

    /** Makes [change] to the contact [id]. java.net has no PATCH: Google takes a POST that says it is one. */
    suspend fun update(c: Context, id: String, change: GooglePeople.Change): JsonObject = try {
        Json.parseToJsonElement(
            Http.request(
                "POST",
                "${GooglePeople.BASE}/people/$id:updateContact?updatePersonFields=${change.fields}&personFields=${GooglePeople.FIELDS}&${GooglePeople.CONTACT_ONLY}",
                change.body.toString(),
                headers(c) + ("X-HTTP-Method-Override" to "PATCH"),
            ),
        ).jsonObject
    } catch (e: HttpException) {
        throw said(e)
    }
}
