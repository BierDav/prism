// What a chat watches in the background (wait_for, watch_thread; Waiter.kt),
// at the chat's end while it does: a row each with whom or what it watches,
// until what, and Stop. The chat's chip has a dot meanwhile (RecentChats.kt).

package at.quickme.prism.assistant

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.quickme.prism.assistant.core.Wait
import at.quickme.prism.assistant.core.Waits

/** The [waits] of the chat shown; [onStop] gets the ID of one the owner stops. */
@Composable
internal fun WatchRows(waits: List<Wait>, onStop: (String) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (w in waits) {
            val (what, until) = Waits.label(w)
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(colors.surfaceContainerHigh, RoundedCornerShape(16.dp))
                    .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WatchDot(Modifier.clearAndSetSemantics {})
                Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 6.dp).semantics(mergeDescendants = true) {}) {
                    Text("Watching $what", style = MaterialTheme.typography.labelLarge, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(until, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                TextButton(onClick = { onStop(w.id) }, modifier = Modifier.semantics { contentDescription = "Stop watching $what" }) { Text("Stop") }
            }
        }
    }
}

/** The dot that says a chat watches something: on its chip, and at each of its [WatchRows]. */
@Composable
internal fun WatchDot(modifier: Modifier = Modifier, ring: androidx.compose.ui.graphics.Color? = null) {
    Box(
        modifier
            .then(if (ring != null) Modifier.background(ring, CircleShape).padding(1.5.dp) else Modifier)
            .size(8.dp)
            .background(MaterialTheme.colorScheme.primary, CircleShape),
    )
}
