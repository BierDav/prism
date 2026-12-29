// The models the assistant's gateway (CLIProxyAPI) serves, for the model
// fields on the models page (ModelsActivity): its OpenAI-style `GET /v1/models`,
//
//   {"object":"list","data":[{"id":"claude-opus-5-5","owned_by":"anthropic"}, …]}
//
// read into their IDs, and found by what the owner types.

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

object ModelList {
    private val json = Json { ignoreUnknownKeys = true }

    /** Every model ID in the gateway's answer [body], each once, sorted; throws IllegalArgumentException when it isn't a list. */
    fun ids(body: String): List<String> {
        val data = runCatching { json.parseToJsonElement(body.trim()).jsonObject["data"] }.getOrNull() as? JsonArray
            ?: throw IllegalArgumentException("The gateway's model list wasn't readable.")
        return data.mapNotNull { ((it as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            .distinct()
            .sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    /**
     * The models among [ids] that hold every word of [query] (in any order;
     * all of them when it is blank): those that start with its first word
     * first.
     */
    fun search(ids: List<String>, query: String): List<String> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return ids
        return ids.filter { id -> words.all { it in id.lowercase() } }
            .sortedByDescending { it.lowercase().startsWith(words[0]) }
    }
}
