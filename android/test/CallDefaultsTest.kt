// Which of a contact's numbers Prism calls (assistant/core/CallDefaults.kt):
// the owner's saved default ("Speichere Mobile als Default"), its labels in
// English and German, and the store's round trip. The LLM once claimed to
// save a default without any tool that could.
//
//   ./gradlew :android:testAndroidHostTest

package at.quickme.prism.assistant.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CallDefaultsTest {
    private val mum = Lookup.Person(
        "Maria Lindner",
        listOf("Mama"),
        listOf(Lookup.Number("+43 664 5550100", "Work"), Lookup.Number("+436805550200", "Mobile")),
        id = 1,
        resource = "c123",
    )
    private val twoMobiles = Lookup.Person(
        "Anna Huber",
        numbers = listOf(Lookup.Number("+43 660 1", "Mobile"), Lookup.Number("+43 660 2", "Handy")),
        resource = "c2",
    )

    @Test
    fun picksTheOnlyThenTheDefaultThenTheOneMobile() {
        assertEquals("+436805550200", CallDefaults.forCall(mum, emptyMap())?.number, "the one mobile number")
        val saved = mapOf(CallDefaults.key(mum) to "+43 664 5550100")
        assertEquals("+43 664 5550100", CallDefaults.forCall(mum, saved)?.number, "the saved default beats the mobile")
        assertNull(CallDefaults.forCall(twoMobiles, emptyMap()), "two mobiles: the owner is asked")
        assertEquals("+43 660 2", CallDefaults.forCall(twoMobiles, mapOf("c2" to "0043 660 2"))?.number, "a default saved in another form")
        // A number since removed from the contact is no default any more.
        assertNull(CallDefaults.chosen(mum, mapOf("c123" to "+43 1 999999")))
    }

    @Test
    fun picksANumberByItsLabelOrItself() {
        assertEquals("+436805550200", CallDefaults.pick(mum, "Mobile").number)
        assertEquals("+436805550200", CallDefaults.pick(mum, "Handy").number, "German for mobile")
        assertEquals("+436805550200", CallDefaults.pick(mum, "die Handynummer").number)
        assertEquals("+43 664 5550100", CallDefaults.pick(mum, "Arbeit").number, "German for work")
        assertEquals("+43 664 5550100", CallDefaults.pick(mum, "0664 5550100").number, "the number itself")
        val none = assertFailsWith<ToolArgumentException> { CallDefaults.pick(mum, "Home") }
        assertTrue("Work +43 664 5550100" in none.message.orEmpty(), none.message)
        assertFailsWith<ToolArgumentException> { CallDefaults.pick(mum, "+43 1 999999") }
        assertFailsWith<ToolArgumentException> { CallDefaults.pick(twoMobiles, "mobil") }
    }

    @Test
    fun keepsDefaultsByContact() {
        val all = mapOf("c123" to "+436805550200", CallDefaults.key(Lookup.Person("No Id")) to "+43 1")
        assertEquals(all, CallDefaults.decode(CallDefaults.encode(all)))
        assertEquals("name:no id", CallDefaults.key(Lookup.Person("No Id")))
        assertEquals(emptyMap(), CallDefaults.decode(null))
        assertEquals(emptyMap(), CallDefaults.decode("garbage"))
    }
}
