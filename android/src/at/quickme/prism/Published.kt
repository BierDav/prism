// The services the dev hosts publish (`prism publish`, docs/worker.md
// "Publications"), at the top of the Machines tab: each live one with its
// link, to open, copy, show as a QR code or stop; those that ended in the
// last day dimmed, with why. From the replica (GET /v1/publications), reloaded
// when its publications table changes (PrismPush).

package at.quickme.prism

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.quickme.prism.shared.HostFormat
import at.quickme.prism.shared.Publication
import at.quickme.prism.shared.QrCode
import at.quickme.prism.ui.CodeFamily
import at.quickme.prism.ui.HostBadge
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.ago
import at.quickme.prism.ui.prism
import kotlinx.coroutines.launch

/**
 * One publication. A live one offers Open, Copy link, its QR code and Stop
 * (after a confirmation); [onStop] answers with what went wrong, or null.
 */
@Composable
fun PublicationCard(
    p: Publication,
    shape: Shape,
    now: Long = System.currentTimeMillis() / 1000,
    stopping: Boolean = false,
    onStop: suspend (Publication) -> String? = { null },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirm by rememberSaveable(p.publicationId) { mutableStateOf(false) }
    var qr by rememberSaveable(p.publicationId) { mutableStateOf(false) }
    var error by remember(p.publicationId) { mutableStateOf<String?>(null) }
    Surface(Modifier.fillMaxWidth(), shape = shape, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(
            Modifier.padding(16.dp).alpha(if (p.live) 1f else 0.6f),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(
                    PrismIcons.Globe, null, Modifier.size(24.dp),
                    tint = if (p.live) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(p.host, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (p.about.isNotEmpty()) {
                        Text(p.about, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (p.machine.isNotEmpty()) HostBadge(p.machine)
                if (p.authenticated) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Icon(PrismIcons.Lock, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("QuickMe sign-in", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
            }
            Text(
                timeLine(p, now), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            error?.let {
                Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.prism.critical.color)
            }
            if (p.live) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { open(context, p.url) }, shapes = ButtonDefaults.shapes()) {
                        Icon(PrismIcons.OpenInNew, null, Modifier.size(18.dp))
                        Spacer(Modifier.size(8.dp))
                        Text("Open")
                    }
                    FilledTonalIconButton(onClick = { copy(context, p.url) }) {
                        Icon(PrismIcons.Copy, "Copy link", Modifier.size(20.dp))
                    }
                    FilledTonalIconButton(onClick = { qr = true }) {
                        Icon(PrismIcons.QrCode, "QR code", Modifier.size(20.dp))
                    }
                    Spacer(Modifier.weight(1f))
                    OutlinedButton(onClick = { confirm = true }, enabled = !stopping, shapes = ButtonDefaults.shapes()) {
                        Text(if (stopping) "Stopping…" else "Stop")
                    }
                }
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            icon = { Icon(PrismIcons.Stop, null) },
            title = { Text("Stop publishing?") },
            text = {
                Text("${p.host} and ${p.shortLink} stop working at once, and prism publish on ${p.machine.ifEmpty { "its machine" }} ends.")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    scope.launch { error = onStop(p) }
                }) { Text("Stop") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
    if (qr) {
        AlertDialog(
            onDismissRequest = { qr = false },
            title = { Text(p.host, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = { PublicationQr(p) },
            confirmButton = { TextButton(onClick = { qr = false }) { Text("Done") } },
            dismissButton = { TextButton(onClick = { copy(context, p.url) }) { Text("Copy link") } },
        )
    }
}

/** A publication's QR code, large, with its short link to type underneath. */
@Composable
fun PublicationQr(p: Publication, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        QrImage(p.url, Modifier.fillMaxWidth().widthIn(max = 320.dp))
        Text(p.shortLink, style = MaterialTheme.typography.headlineSmall.copy(fontFamily = CodeFamily),
            textAlign = TextAlign.Center)
        Text(p.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * The QR code of [text]: black modules on white with a quiet zone of four,
 * whatever the theme, as scanners want it. Each module a whole number of
 * pixels, so no seams show between them.
 */
@Composable
fun QrImage(text: String, modifier: Modifier = Modifier) {
    // runCatching: the previews' renderer has no librocky_prism_ffi.
    val code = remember(text) { runCatching { QrCode.of(text) }.getOrNull() }
    Canvas(
        modifier.aspectRatio(1f).clip(RoundedCornerShape(16.dp)).background(Color.White)
            .semantics { contentDescription = "QR code of $text" },
    ) {
        val qr = code ?: return@Canvas
        val cells = qr.size + 8
        val module = kotlin.math.floor(size.minDimension / cells).coerceAtLeast(1f)
        val left = kotlin.math.round((size.width - module * qr.size) / 2)
        val top = kotlin.math.round((size.height - module * qr.size) / 2)
        val cell = Size(module, module)
        for (y in 0 until qr.size) for (x in 0 until qr.size) {
            if (qr.dark(x, y)) drawRect(Color.Black, Offset(left + x * module, top + y * module), cell)
        }
    }
}

/** "since 25 min ago · ends in 3 h 35 min", or why and when it ended. */
private fun timeLine(p: Publication, now: Long): String = if (p.live) {
    listOfNotNull(
        "since " + ago(p.createdAt, now),
        p.deadline.takeIf { it > now }?.let { "ends in " + HostFormat.duration(it - now) },
        p.shortLink.takeIf { it.isNotEmpty() },
    ).joinToString(" · ")
} else {
    listOfNotNull(p.endText, p.endedAt.takeIf { it > 0 }?.let { ago(it, now) }).joinToString(" · ")
}

private fun open(c: Context, url: String) {
    try {
        c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (e: android.content.ActivityNotFoundException) {
        Toast.makeText(c, "No app opens $url", Toast.LENGTH_SHORT).show()
    }
}

private fun copy(c: Context, url: String) {
    c.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Published link", url))
    Toast.makeText(c, "Copied $url", Toast.LENGTH_SHORT).show()
}
