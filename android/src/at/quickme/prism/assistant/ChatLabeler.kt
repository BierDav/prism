// The labels of the recent-chats strip (RecentChats.kt): one icon and one
// word per conversation, which the text generation model picks once the
// owner said what the chat is about (ChatLabels.kt says how it is asked).
// The model is the one of the text generation profile (Phone › Profiles ›
// Actions, placement's textGeneration) as placement ranks it now, and the
// assistant's own when there is none or it fails (rate limited, down);
// asked through the assistant's gateway with its key.
//
// The labels are kept on this phone, by conversation ID (preferences
// "chat_labels"); a chat that has none yet (started on another device, or
// its label was lost) is labeled from its title when the strip shows it.

package at.quickme.prism.assistant

import android.content.Context
import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import at.quickme.prism.PrismApi
import at.quickme.prism.Settings
import at.quickme.prism.assistant.core.ChatLabel
import at.quickme.prism.assistant.core.ChatLabels
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Transcript
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

object ChatLabeler {
    private const val TAG = "PrismChatLabel"
    private const val PREFS = "chat_labels"
    private const val KEY = "labels"
    /** Labels kept at most, the newest. */
    private const val KEEP = 300
    /** How long the label's own request may take. */
    private const val ASK_MS = 20_000L
    /** How long it waits for placement before it takes the assistant's model. */
    private const val PLACEMENT_MS = 2_000L

    /** Every label on this phone, by conversation ID; the strip reads it (Compose state). */
    private val labels = mutableStateMapOf<String, ChatLabel>()
    private val labeledAt = HashMap<String, Long>()
    /** Conversations being labeled now. */
    private val asking = HashSet<String>()
    /** When labeling a conversation last failed (no network, the gateway): asked again a minute later. */
    private val failedAt = HashMap<String, Long>()
    private const val RETRY_MS = 60_000L
    private var loaded = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var names: List<String>? = null

    /** Conversation [id]'s label, null while it has none. */
    fun label(c: Context, id: String): ChatLabel? {
        load(c)
        return labels[id]
    }

    /**
     * Asks for conversation [id]'s label unless it has one or is being
     * labeled: from [request] (what the owner first said, or the title),
     * telling it apart from the labels given in the last 15 minutes. On
     * the main thread.
     */
    fun ensure(c: Context, id: String, request: String, tools: List<String> = emptyList()) {
        val app = c.applicationContext
        load(app)
        if (labels.containsKey(id) || request.isBlank() || Settings.assistantApiKey(app).isEmpty()) return
        val now = System.currentTimeMillis()
        if (id in asking || failedAt[id]?.let { now - it < RETRY_MS } == true) return
        asking.add(id)
        val others = recent(System.currentTimeMillis()).filter { it.first != id }.map { it.second }
        scope.launch {
            // The text generation model, else the assistant's (one rate limited or down is passed over).
            var label: ChatLabel? = null
            for (model in models(app)) {
                label = try {
                    ask(app, model, request, tools, others)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Never the exception's text: a gateway's error body can echo what it was sent.
                    Log.w(TAG, "no label from $model (${(e as? HttpException)?.status?.let { "HTTP $it" } ?: e.javaClass.simpleName})")
                    null
                }
                if (label != null) break
            }
            asking.remove(id)
            if (label != null) {
                failedAt.remove(id)
                put(app, id, label)
            } else {
                failedAt[id] = System.currentTimeMillis()
            }
        }
    }

    /** [ensure] for a conversation from its transcript: its first request and the tools that ran. */
    fun ensure(c: Context, id: String, t: Transcript) {
        val first = t.entries.firstOrNull { it is Entry.User } as? Entry.User ?: return
        val request = first.text.ifBlank { first.attachments.firstOrNull().orEmpty() }
        val tools = t.entries.mapNotNull {
            when (it) {
                is Entry.Step -> it.tool
                is Entry.Ui -> it.tool
                is Entry.Shown -> it.tool
                else -> null
            }
        }
        ensure(c, id, request, tools)
    }

    /** Conversation [id] was deleted: its label goes. */
    fun forget(c: Context, id: String) {
        load(c)
        if (labels.remove(id) != null) {
            labeledAt.remove(id)
            persist(c)
        }
    }

    /** The labels given in the last 15 minutes, newest first, with their conversation IDs. */
    private fun recent(now: Long): List<Pair<String, ChatLabel>> =
        labeledAt.entries.filter { now - it.value <= RecentChats.WINDOW_MS }
            .sortedByDescending { it.value }
            .mapNotNull { (id, _) -> labels[id]?.let { id to it } }

    private suspend fun ask(c: Context, model: String, request: String, tools: List<String>, others: List<ChatLabel>): ChatLabel? {
        val all = iconNames(c)
        val body = buildJsonObject {
            // A level picked with the model ("…(low)") is the gateway's; else low, which picked best.
            put("model", model)
            if ('(' !in model) put("reasoning_effort", "low")
            put(
                "messages",
                JsonArray(
                    listOf(
                        buildJsonObject { put("role", "system"); put("content", ChatLabels.system(all)) },
                        buildJsonObject { put("role", "user"); put("content", ChatLabels.user(request, tools, others)) },
                    ),
                ),
            )
        }
        val text = withTimeoutOrNull(ASK_MS) {
            Http.request(
                "POST",
                Settings.assistantUrl(c).trimEnd('/') + "/v1/chat/completions",
                body.toString(),
                mapOf(
                    "Authorization" to "Bearer " + Settings.assistantApiKey(c),
                    "X-Fleet-Host" to Settings.deviceName(c),
                ),
            )
        } ?: return null
        val answer = json.parseToJsonElement(text).jsonObject["choices"]?.jsonArray?.firstOrNull()
            ?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
        return ChatLabels.parse(answer, all.toHashSet())
    }

    /** The text generation profile's model now, then the assistant's. */
    private suspend fun models(c: Context): List<String> {
        val placement = try {
            withTimeoutOrNull(PLACEMENT_MS) { PrismApi.call(c) { placement() } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val profile = placement?.effectiveTextGenerationProfile
        val text = placement?.let { p -> profile?.let { AssistantModel.pick(p, it) } }
        return listOfNotNull(text, AssistantModel.forTurn(c)).distinct()
    }

    /** Every Material Symbols (Rounded) name (assets/material_symbols.txt, as the font has them). */
    suspend fun iconNames(c: Context): List<String> = names ?: withContext(Dispatchers.IO) {
        c.assets.open("material_symbols.txt").bufferedReader().useLines { lines -> lines.map { it.trim() }.filter { it.isNotEmpty() }.toList() }
    }.also { names = it }

    private fun put(c: Context, id: String, label: ChatLabel) {
        labels[id] = label
        labeledAt[id] = System.currentTimeMillis()
        persist(c)
    }

    private fun load(c: Context) {
        if (loaded) return
        loaded = true
        val raw = prefs(c).getString(KEY, null) ?: return
        val kept = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        for ((id, v) in kept) {
            val o = v as? JsonObject ?: continue
            val icon = o["icon"]?.jsonPrimitive?.contentOrNull ?: continue
            val word = o["word"]?.jsonPrimitive?.contentOrNull ?: continue
            labels[id] = ChatLabel(icon, word)
            labeledAt[id] = o["at"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
        }
    }

    private fun persist(c: Context) {
        val kept = buildJsonObject {
            labeledAt.entries.sortedByDescending { it.value }.take(KEEP).forEach { (id, at) ->
                val l = labels[id] ?: return@forEach
                put(id, buildJsonObject { put("icon", l.icon); put("word", l.word); put("at", at) })
            }
        }
        prefs(c).edit().putString(KEY, kept.toString()).apply()
    }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
