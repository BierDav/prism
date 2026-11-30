// A chat's label in the overlay's recent-chats strip (RecentChats.kt): one
// Material Symbols (Rounded) icon and one word, which the text generation
// model picks after the chat's first exchange (ChatLabeler.kt). Here what
// it is asked and how its answer is read, on a plain JVM.
//
// What it is asked was measured (100 sample chats, three runs each, judged
// blind by a stronger model): the full list of icon names, reasoning "low",
// the subject named first, and the labels already in the strip. About 70%
// of its icons fit well, 9% poorly; a name it makes up is mapped to the
// nearest real one ([repairIcon]).

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** A chat's [icon] (a Material Symbols name) and its one [word]. */
@kotlinx.serialization.Serializable
data class ChatLabel(val icon: String, val word: String)

object ChatLabels {
    /** A word's length at most. */
    const val WORD_CHARS = 12

    /** When nothing better fits. */
    const val FALLBACK_ICON = "chat"

    /**
     * The system prompt: how to label, a few examples (the icon follows the
     * subject, not them), and [names], every icon there is.
     */
    fun system(names: Collection<String>): String = buildString {
        append(
            "You label a chat for the recent-chats strip above a phone assistant. The chat is shown only as one " +
                "Material Symbols (Rounded) icon and one word, so the owner can find it again at a glance.\n" +
                "First name the chat's subject in a few words: what it is about, not how it was asked. A date or time in the " +
                "request is not the subject (\"weather tomorrow\" is weather, \"tax return before June 30\" is taxes); " +
                "use a calendar icon only when the chat is about the calendar or an appointment itself.\n" +
                "icon: the Material Symbols name that pictures that subject. Never chat, forum, help, info, search or " +
                "smart_toy unless the chat has no subject at all.\n" +
                "word: one English word, a noun or a name, at most $WORD_CHARS letters, no hyphens, that tells this chat apart " +
                "(the person, place, thing or project), e.g. Dentist rather than Appointment.\n" +
                "If the request has no subject at all (a greeting, \"yes\"), still give a fitting icon and word.\n" +
                "Examples (the icon follows the subject, not these examples):\n" +
                "Call grandpa -> {\"subject\": \"call to grandpa\", \"icon\": \"call\", \"word\": \"Grandpa\"}\n" +
                "Wie wird das Wetter morgen in Linz? -> {\"subject\": \"weather in Linz\", \"icon\": \"partly_cloudy_day\", \"word\": \"Linz\"}\n" +
                "Remind me to renew my passport in May -> {\"subject\": \"passport renewal\", \"icon\": \"badge\", \"word\": \"Passport\"}\n" +
                "Reply with JSON only: {\"subject\": \"...\", \"icon\": \"...\", \"word\": \"...\"}",
        )
        append("\n\nValid icon names (pick exactly one of these):\n")
        names.joinTo(this, " ")
    }

    /**
     * What the model reads of the chat: its first [request], the [tools] that
     * ran for it (a strong hint: get_weather, send_sms, …), and the labels
     * of the other chats in the strip ([others]), to tell it apart from.
     */
    fun user(request: String, tools: List<String> = emptyList(), others: List<ChatLabel> = emptyList()): String = buildString {
        append(request.trim().take(REQUEST_CHARS))
        if (tools.isNotEmpty()) append("\n\n(Tools that ran: ").append(tools.distinct().joinToString(", ")).append(")")
        if (others.isNotEmpty()) {
            append("\n\nChats already in the strip (icon, word):\n")
            others.forEach { append(it.icon).append(", ").append(it.word).append('\n') }
            append("Pick an icon and word that tell this chat apart from those, unless it continues the same subject.")
        }
    }

    /** The model's answer read: its JSON's icon (a real one, [names]) and word, cleaned; null when it gave neither. */
    fun parse(answer: String, names: Set<String>): ChatLabel? {
        val start = answer.indexOf('{')
        val end = answer.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val o = runCatching { json.parseToJsonElement(answer.substring(start, end + 1)) as? JsonObject }.getOrNull() ?: return null
        val icon = o["icon"]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }.orEmpty()
        val word = cleanWord(o["word"]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }.orEmpty())
        if (icon.isBlank() && word.isEmpty()) return null
        return ChatLabel(repairIcon(icon, names), word.ifEmpty { "Chat" })
    }

    /**
     * One word as the strip shows it: letters and digits only (a time such
     * as 6:15 keeps its colon), the first letter capital, at most
     * [WORD_CHARS]; the first word of several.
     */
    fun cleanWord(raw: String): String {
        val first = raw.trim().split(Regex("[\\s\\-_/]+")).firstOrNull { it.isNotEmpty() }.orEmpty()
        val kept = first.filter { it.isLetterOrDigit() || it == ':' }.trim(':')
        if (kept.isEmpty()) return ""
        // "DADJOKE" reads as shouting; a word with a capital inside (DavidMB) stays.
        val cased = if (kept.length > 3 && kept.all { !it.isLetter() || it.isUpperCase() }) kept.lowercase() else kept
        return cased.replaceFirstChar { it.uppercaseChar() }.take(WORD_CHARS)
    }

    /**
     * [name] if it is an icon ([names]); otherwise the icon it most likely
     * meant: a known old name, else the one sharing the most of its words
     * (the shortest of equals), else [FALLBACK_ICON].
     */
    fun repairIcon(name: String, names: Set<String>): String {
        val n = name.trim().lowercase().replace('-', '_').replace(' ', '_')
        if (n in names) return n
        ALIASES[n]?.takeIf { it in names }?.let { return it }
        val words = n.split('_').filter { it.isNotEmpty() && it.any(Char::isLetter) }
        if (words.isEmpty()) return FALLBACK_ICON.takeIf { it in names } ?: names.firstOrNull().orEmpty()
        var best: String? = null
        var bestScore = 0.0
        for (candidate in names) {
            val parts = candidate.split('_')
            val shared = words.count { it in parts }
            if (shared == 0) continue
            // Words it has that weren't asked for count against it a little.
            val score = shared - 0.3 * (parts.size - shared) - (if (parts.any { p -> p.any(Char::isDigit) }) 0.5 else 0.0)
            if (score > bestScore || score == bestScore && best != null && candidate.length < best.length) {
                best = candidate
                bestScore = score
            }
        }
        return best ?: FALLBACK_ICON.takeIf { it in names } ?: names.firstOrNull().orEmpty()
    }

    /** Old Material Icons names and near misses the model gives, to the Symbol meant. */
    private val ALIASES = mapOf(
        "phone" to "call",
        "weather" to "partly_cloudy_day",
        "weather_partly_cloudy" to "partly_cloudy_day",
        "weather_partly_cloudy_day" to "partly_cloudy_day",
        "temperature" to "thermostat",
        "heating" to "heat",
        "payment" to "payments",
        "message" to "sms",
        "place" to "location_on",
        "location_pin" to "location_on",
        "clock" to "schedule",
        "card_giftcard" to "redeem",
        "favorite_border" to "favorite",
        "local_grocery_store" to "shopping_cart",
        "mail_unread" to "mark_email_unread",
        "backup" to "cloud_upload",
        "directions_transit" to "train",
        "recipe" to "cooking",
    )

    private const val REQUEST_CHARS = 600
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
}
