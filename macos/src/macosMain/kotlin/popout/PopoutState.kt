package at.quickme.prism.mac.popout

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import platform.Foundation.NSUserDefaults

/** @property key as stored, and as versions before Kotlin stored it */
enum class Tab(val key: String, val title: String, val symbol: String, val selectedSymbol: String = symbol) {
    INBOX("alerts", "Inbox", "bell", "bell.fill"),
    MACHINES("machines", "Machines", "server.rack"),
    GARDEN("subscriptions", "Garden", "bell.and.waves.left.and.right"),
    WIFI("wifi", "Wi-Fi", "wifi"),
}

/** Where the owner is in the popout, with the way back and forth. */
@Stable
class PopoutState(private val remembers: Boolean = true) {
    private data class Place(val tab: Tab, val isUpdates: Boolean)

    private var place by mutableStateOf(Place(stored(), isUpdates = false))
    private val back = ArrayDeque<Place>()
    private val forth = ArrayDeque<Place>()

    val tab: Tab get() = place.tab

    /** Overdub's page covers the tabs. */
    val isUpdates: Boolean get() = place.isUpdates

    /** The row that each tab shows open, by its id. */
    private val openRows = mutableStateMapOf<Tab, String>()

    var isVisible by mutableStateOf(false)

    /** Counts what the owner refreshed, for the arrow to turn. */
    var refreshes by mutableIntStateOf(0)

    fun openRow(tab: Tab): String? = openRows[tab]

    /** Closes the row if it is open. */
    fun toggleRow(tab: Tab, id: String) {
        if (openRows[tab] == id) openRows.remove(tab) else openRows[tab] = id
    }

    fun select(tab: Tab) = go(Place(tab, isUpdates = false))

    fun showUpdates() = go(Place(tab, isUpdates = true))

    private fun go(next: Place) {
        if (next == place) return
        back.addLast(place)
        if (back.size > 30) back.removeFirst()
        forth.clear()
        show(next)
    }

    private fun show(next: Place) {
        place = next
        if (remembers) NSUserDefaults.standardUserDefaults.setObject(next.tab.key, KEY)
    }

    /** Closes the open row first. */
    fun goBack() {
        if (!isUpdates && openRows.remove(tab) != null) return
        val previous = back.removeLastOrNull() ?: return
        forth.addLast(place)
        show(previous)
    }

    fun goForward() {
        val next = forth.removeLastOrNull() ?: return
        back.addLast(place)
        show(next)
    }

    private fun stored(): Tab {
        val key = if (remembers) NSUserDefaults.standardUserDefaults.stringForKey(KEY) else null
        return Tab.entries.firstOrNull { it.key == key } ?: Tab.INBOX
    }

    private companion object {
        const val KEY = "popoutTab"
    }
}
