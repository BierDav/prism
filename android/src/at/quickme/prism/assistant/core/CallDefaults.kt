// Which of a contact's numbers Prism calls: its only one, the one the owner
// made its default ("Speichere Mobile als Default"), else its one mobile
// number; with none of these the owner is asked. The defaults are kept on the
// phone (assistant/PhoneTools.kt, CallDefaultsStore) by the contact's Google
// ID: the gateway's manage_contact can't mark a primary number, and Prism
// doesn't write the phone's own contacts. No Android here (tested on a plain
// JVM: android/test/CallDefaultsTest.kt).

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

object CallDefaults {
    /** What a default is kept under: the contact's Google ID, else its name. */
    fun key(p: Lookup.Person): String = p.resource.ifEmpty { "name:" + p.name.trim().lowercase() }

    fun encode(defaults: Map<String, String>): String = JsonObject(defaults.mapValues { JsonPrimitive(it.value) }).toString()

    /** The defaults [encode] wrote; none when [body] is absent or unreadable. */
    fun decode(body: String?): Map<String, String> {
        if (body.isNullOrBlank()) return emptyMap()
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyMap()
        return root.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap()
    }

    /** [p]'s number the owner made its default, while it still is one of [p]'s numbers. */
    fun chosen(p: Lookup.Person, defaults: Map<String, String>): Lookup.Number? {
        val saved = defaults[key(p)] ?: return null
        return p.numbers.firstOrNull { PhoneNumbers.same(it.number, saved) }
    }

    fun mobile(label: String): Boolean = Lookup.words(label).any { it in LABELS[0] } ||
        label.contains("mobil", ignoreCase = true) || label.contains("handy", ignoreCase = true)

    /** The number to call for [p] (see the top of this file); null when the owner must say which. */
    fun forCall(p: Lookup.Person, defaults: Map<String, String>): Lookup.Number? {
        if (p.numbers.size == 1) return p.numbers[0]
        chosen(p, defaults)?.let { return it }
        return p.numbers.filter { mobile(it.label) }.singleOrNull()
    }

    /** [p]'s numbers as the owner reads them: "Work +43 …, Mobile +43 …". */
    fun list(p: Lookup.Person): String =
        p.numbers.joinToString(", ") { if (it.label.isNotEmpty()) "${it.label} ${it.number}" else it.number }

    /** Labels that mean the same, in English and German: [0] is the mobile one. */
    private val LABELS = listOf(
        setOf("mobile", "mobil", "handy", "cell", "cellular", "mobiltelefon", "handynummer"),
        setOf("work", "arbeit", "büro", "buero", "office", "geschäftlich", "dienstlich", "business", "firma"),
        setOf("home", "zuhause", "privat", "festnetz", "landline", "daheim"),
        setOf("main", "haupt", "hauptnummer"),
        setOf("other", "andere", "sonstige"),
    )

    /**
     * Which of [p]'s numbers [wanted] means: the number itself, or its label
     * ("Mobile", also "Handy"; "Work", also "Arbeit"). Throws what the owner
     * can choose from when it means none or several.
     */
    fun pick(p: Lookup.Person, wanted: String): Lookup.Number {
        val w = wanted.trim()
        if (p.numbers.isEmpty()) throw ToolArgumentException("${p.name} has no phone number in Google Contacts.")
        PhoneNumbers.normalize(w)?.let { n ->
            return p.numbers.firstOrNull { PhoneNumbers.same(it.number, n) }
                ?: throw ToolArgumentException("$w isn't one of ${p.name}'s numbers (${list(p)}).")
        }
        val exact = p.numbers.filter { it.label.trim().equals(w, ignoreCase = true) }
        val heard = Lookup.words(w)
        val group = LABELS.firstOrNull { g -> heard.any { it in g } }
        val alike = if (group == null) emptyList() else p.numbers.filter { n -> Lookup.words(n.label).any { it in group } || (group === LABELS[0] && mobile(n.label)) }
        val found = exact.ifEmpty { alike }
        return when (found.size) {
            1 -> found[0]
            0 -> throw ToolArgumentException("${p.name} has no number labelled \"$w\" (${list(p)}). Give the number itself or one of these labels.")
            else -> throw ToolArgumentException("Several of ${p.name}'s numbers are \"$w\" (${list(p)}). Give the number itself.")
        }
    }
}
