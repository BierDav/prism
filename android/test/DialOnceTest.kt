import at.quickme.prism.dialOnce
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DialOnceTest {
    @Test
    fun reconnectAfterLostAcknowledgementDoesNotDialAgain() = runBlocking {
        val receipts = mutableSetOf<String>()
        var calls = 0
        suspend fun deliver(id: String) = dialOnce(id, receipts.toSet(), receipts::add) {
            calls++
            null
        }
        assertNull(deliver("first"))
        assertNotNull(deliver("first"))
        assertEquals(1, calls)
        assertNull(deliver("second"))
        assertEquals(2, calls)
    }

    @Test
    fun failedReservationNeverDials() = runBlocking {
        var calls = 0
        val error = dialOnce("first", emptySet(), { false }) { calls++; null }
        assertNotNull(error)
        assertEquals(0, calls)
    }
}
