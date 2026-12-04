// What the T3 thread a chat was handed to asks the owner, inline in the chat
// (the overlay and the full-screen chat, ThreadView.kt) instead of on screens
// of their own: its question, answered with an option or in the owner's own
// words (POST /v1/questions/{id}/answer, as QuestionActivity does), and its
// approval, shown exactly as it will be signed and approved only through
// Approver.approve: the fingerprint unlocks the device key, which signs it,
// as on ApproveActivity. Deny just says no.

package at.quickme.prism

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import at.quickme.prism.assistant.ThreadAsks
import at.quickme.prism.assistant.core.QuestionAnswers
import at.quickme.prism.core.Text.visible
import at.quickme.prism.shared.Approval
import at.quickme.prism.shared.Approvals
import at.quickme.prism.shared.Question
import at.quickme.prism.ui.HostBadge
import at.quickme.prism.ui.HostColor
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.prism
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The look both share: a tonal card in the chat, its kind named at the top in [tint]. */
@Composable
private fun AskCard(icon: ImageVector, label: String, tint: androidx.compose.ui.graphics.Color, modifier: Modifier, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, null, Modifier.size(20.dp), tint = tint)
                Text(label, style = MaterialTheme.typography.labelLargeEmphasized, color = tint)
            }
            content()
        }
    }
}

/** What went wrong, in the card. */
@Composable
private fun Notice(notice: String?) {
    AnimatedVisibility(notice != null, enter = fadeIn() + expandVertically()) {
        val tone = MaterialTheme.prism.critical
        Surface(shape = MaterialTheme.shapes.large, color = tone.container) {
            Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(PrismIcons.Octagon, null, Modifier.size(20.dp), tint = tone.onContainer)
                Text(notice.orEmpty(), color = tone.onContainer, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/**
 * The thread's question [q] in the chat: each of its questions with its
 * options and a field for the owner's own words, and Answer; through [asks]
 * (none: it only shows).
 */
@Composable
fun InlineQuestion(q: Question, asks: ThreadAsks?, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val items = q.questions
    val picks = remember(q.id) { mutableStateMapOf<String, Set<String>>() }
    val texts = remember(q.id) { mutableStateMapOf<String, String>() }
    var sending by remember(q.id) { mutableStateOf(false) }
    var notice by remember(q.id) { mutableStateOf<String?>(null) }
    val complete = QuestionAnswers.complete(items, picks, texts)
    AskCard(PrismIcons.Chat, "T3 asks", MaterialTheme.colorScheme.tertiary, modifier) {
        for (a in items) {
            val k = QuestionAnswers.key(a)
            val multi = a.multiSelect
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (a.header.isNotEmpty()) {
                    Text(
                        a.header.uppercase(), style = MaterialTheme.typography.labelMediumEmphasized.copy(letterSpacing = 1.2.sp),
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                Text(a.question, style = MaterialTheme.typography.titleMedium)
                Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                    a.options.forEachIndexed { i, o ->
                        val chosen = o.label in picks[k].orEmpty()
                        Option(o.label, o.description, chosen, multi, i, a.options.size, onClick = {
                            if (multi) {
                                picks[k] = picks[k].orEmpty().let { if (chosen) it - o.label else it + o.label }
                            } else {
                                picks[k] = setOf(o.label)
                                texts[k] = ""
                            }
                        })
                    }
                }
                OwnWords(
                    value = texts[k].orEmpty(),
                    onValueChange = { v ->
                        texts[k] = v
                        if (!multi && v.isNotBlank()) picks[k] = emptySet()
                    },
                    label = if (a.options.isEmpty()) "Your answer" else "Or in your own words",
                )
            }
        }
        Notice(notice)
        Button(
            onClick = {
                val send = asks?.answer ?: return@Button
                sending = true
                notice = null
                val answers = QuestionAnswers.of(items, picks, texts)
                scope.launch {
                    notice = send(q, answers)
                    sending = false
                }
            },
            enabled = asks != null && complete && !sending,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.align(Alignment.End).height(48.dp),
        ) {
            if (sending) {
                LoadingIndicator(Modifier.size(24.dp), color = MaterialTheme.colorScheme.onPrimary)
            } else {
                Icon(Icons.AutoMirrored.Rounded.Send, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Answer")
            }
        }
    }
}

/**
 * The thread's approval [a] in the chat, exactly as it will be signed (as
 * ApproveScreen shows it): what is asked, from where, its facts and its
 * options; Deny, and Approve, which signs it with the device key after the
 * fingerprint (Approver.approve, through [asks]).
 */
@Composable
fun InlineApproval(a: Approval, asks: ThreadAsks?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val preview = LocalInspectionMode.current
    // While resumed on screen, this approval's notification stays quiet in the shade (other approvals still alert).
    if (!preview) LifecycleResumeEffect(a.id) {
        val leave = Approver.inFront(context, setOf(a.id))
        onPauseOrDispose { leave() }
    }
    var decision by remember(a.id) { mutableStateOf(a.decision) }
    var notice by remember(a.id) { mutableStateOf<String?>(null) }
    val chosen = Approvals.choosing(a, decision)
    val accent = HostColor.of(a.source)
    AskCard(PrismIcons.Shield, "Approval needed", accent, modifier) {
        Text(visible(a.title), style = MaterialTheme.typography.titleLarge)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("from", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            HostBadge(visible(a.source))
        }
        if (a.summary.isNotBlank()) Text(visible(a.summary), style = MaterialTheme.typography.bodyLarge)
        val localRoom = rememberLocalApprovalRoom(a)
        LocalRoomWarning(localRoom)
        if (a.details.isNotEmpty()) Details(a.details, localRoom)
        for (option in a.options.filter { it.decision.startsWith("accept") }) {
            FilledTonalButton(onClick = { decision = option.decision }, modifier = Modifier.fillMaxWidth()) {
                Text((if (decision == option.decision) "✓ " else "") + option.label)
            }
            if (decision == option.decision && option.warning.isNotBlank()) {
                Text(visible(option.warning), style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (a.expiresAt != 0L) Expiry(a)
        Notice(notice)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(
                onClick = { asks?.deny?.invoke(a) },
                enabled = asks != null,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.weight(1f).height(56.dp),
            ) {
                Icon(Icons.Rounded.Close, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Deny")
            }
            Button(
                onClick = {
                    notice = null
                    asks?.approve?.invoke(chosen) { notice = it }
                },
                enabled = asks != null && chosen.decision.startsWith("accept"),
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.weight(1.4f).height(56.dp),
            ) {
                Icon(PrismIcons.Fingerprint, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Approve")
            }
        }
    }
}

/** How long [a] has left; urgent in its last minute. */
@Composable
private fun Expiry(a: Approval) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(a.id) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    val remaining = maxOf(0L, a.expiresAt - now / 1000)
    Text(
        "Expires in %d:%02d".format(remaining / 60, remaining % 60),
        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
        color = if (remaining < 60) MaterialTheme.prism.warning.color else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
