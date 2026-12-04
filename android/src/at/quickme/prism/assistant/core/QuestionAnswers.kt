// A T3 question's answer as the owner gives it: per item, the options picked
// and their own words. The question screen (QuestionActivity) and the chat's
// inline question (ThreadAsks.kt) send it the same way. No Android here
// (tested on a plain JVM: android/test/ThreadLinesTest.kt).

package at.quickme.prism.assistant.core

import at.quickme.prism.shared.QuestionItem

object QuestionAnswers {
    /** What an item's picks and words are kept under: its ID, else its question. */
    fun key(item: QuestionItem): String = item.id.ifEmpty { item.question }

    /** Every item has a pick or words. */
    fun complete(items: List<QuestionItem>, picks: Map<String, Set<String>>, texts: Map<String, String>): Boolean =
        items.isNotEmpty() && items.all { a -> picks[key(a)].orEmpty().isNotEmpty() || texts[key(a)].orEmpty().isNotBlank() }

    /**
     * The answer, by item ID: several choices go with the owner's own words;
     * one choice, or their own words alone (which win over a pick).
     */
    fun of(items: List<QuestionItem>, picks: Map<String, Set<String>>, texts: Map<String, String>): Map<String, List<String>> =
        items.associate { a ->
            val text = texts[key(a)].orEmpty().trim()
            val chosen = picks[key(a)].orEmpty().toList()
            a.id to when {
                a.multiSelect -> if (text.isEmpty()) chosen else chosen + text
                text.isNotEmpty() -> listOf(text)
                else -> chosen.take(1)
            }
        }
}
