// The watch's screens (Wear Compose, Material 3): the inbox, the agents and
// status (WatchActivity, Prism's launcher entry on the watch), one approval
// (WatchApproveActivity) and one question (WatchQuestionActivity), each
// opened from its notification (WatchSide) or the inbox, and one agent
// (WatchAgentActivity, WatchAgentScreen.kt).

package at.quickme.prism.watch

import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.input.RemoteInputIntentHelper
import at.quickme.prism.DeviceKey
import at.quickme.prism.Metrics
import at.quickme.prism.assistant.core.Outbound
import at.quickme.prism.shared.Approval
import at.quickme.prism.shared.Approvals
import at.quickme.prism.shared.QuestionItem
import at.quickme.prism.shell.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A scrolling screen of the watch's: a header and [content], under the time. */
@Composable
internal fun WatchScreen(title: String, content: ScalingLazyListScope.() -> Unit) {
    val state = rememberScalingLazyListState()
    MaterialTheme {
        AppScaffold {
            ScreenScaffold(scrollState = state) { padding ->
                ScalingLazyColumn(state = state, contentPadding = padding, modifier = Modifier.fillMaxWidth()) {
                    item { ListHeader { Text(title, textAlign = TextAlign.Center) } }
                    content()
                }
            }
        }
    }
}

@Composable
internal fun Line(text: String, small: Boolean = false) {
    Text(
        text,
        style = if (small) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/** Prism on the watch: what waits, the assistant, and how the watch's parts are. */
class WatchActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WatchSide.start(this)
        setContent {
            val inbox by WatchSide.inbox.collectAsState()
            val agents by WatchSide.agents.collectAsState()
            var status by remember { mutableStateOf(Status()) }
            LaunchedEffect(Unit) { status = Status.read(this@WatchActivity) }
            WatchScreen("Prism") {
                item {
                    Button(
                        onClick = { startActivity(Intent(this@WatchActivity, WatchAssistActivity::class.java)) },
                        label = { Text("Ask Prism") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (inbox.approvals.isEmpty() && inbox.questions.isEmpty()) {
                    item { Line("Nothing waits for you.", small = true) }
                }
                for (a in inbox.approvals) item(key = "a:" + a.id) {
                    FilledTonalButton(
                        onClick = { startActivity(WatchApproveActivity.intent(this@WatchActivity, a.id)) },
                        label = { Text(a.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        secondaryLabel = { Text("Approval · " + a.source, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                for (q in inbox.questions) item(key = "q:" + q.id) {
                    FilledTonalButton(
                        onClick = { startActivity(WatchQuestionActivity.intent(this@WatchActivity, q.id)) },
                        label = { Text(q.questions.firstOrNull()?.question ?: q.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        secondaryLabel = { Text("Question · " + q.host.ifEmpty { q.title }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (agents.agents.isNotEmpty()) item { ListHeader { Text("Agents") } }
                val now = System.currentTimeMillis() / 1000
                for (a in agents.agents) item(key = "g:" + a.id) {
                    val label: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit =
                        { Text(a.title, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    val secondary: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit =
                        { Text(WatchAgents.label(a, now), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    val open = { startActivity(WatchAgentActivity.intent(this@WatchActivity, a.id)) }
                    if (a.active) {
                        FilledTonalButton(onClick = open, label = label, secondaryLabel = secondary, modifier = Modifier.fillMaxWidth())
                    } else {
                        OutlinedButton(onClick = open, label = label, secondaryLabel = secondary, modifier = Modifier.fillMaxWidth())
                    }
                }
                item { ListHeader { Text("This watch") } }
                item { Line("Phone: " + if (status.phone) "connected" else "not connected", small = true) }
                item { Line("Shell: " + status.shell, small = true) }
                item { Line("Cluster adb: over wireless debugging, through the phone" + if (status.adbTcp) "; adbd also on TCP 5555 until reboot" else "", small = true) }
                item { Line("Metrics: " + status.metrics, small = true) }
                item {
                    OutlinedButton(
                        onClick = { Shell.pairCluster(this@WatchActivity) },
                        label = { Text("Pair with the cluster") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item { Line("Key: " + status.key, small = true) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The phone writes the inbox and the agents again if they changed while its replica slept.
        WatchSide.sync(this)
    }

    private data class Status(
        val phone: Boolean = false,
        val shell: String = "…",
        val adbTcp: Boolean = false,
        val metrics: String = "…",
        val key: String = "…",
    ) {
        companion object {
            suspend fun read(c: Context): Status = withContext(Dispatchers.IO) {
                Status(
                    phone = WatchSide.phone(c) != null,
                    shell = Shell.statusText(),
                    adbTcp = WatchAdb.tcpListening(),
                    metrics = Metrics.statusText(),
                    key = try {
                        DeviceKey.loadOrCreate(c).publicKeyLine()
                    } catch (e: Exception) {
                        "not usable: ${e.message}"
                    },
                )
            }
        }
    }
}

/** One approval, full screen: what is asked, Approve (signed with the watch's key) or Deny. */
class WatchApproveActivity : ComponentActivity() {
    companion object {
        private const val EXTRA_ID = "approval"

        fun intent(c: Context, id: String): Intent = Intent(c, WatchApproveActivity::class.java)
            .putExtra(EXTRA_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WatchSide.start(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val id = intent.getStringExtra(EXTRA_ID).orEmpty()
        setContent {
            val inbox by WatchSide.inbox.collectAsState()
            val approval = inbox.approvals.firstOrNull { it.id == id }
            var busy by remember { mutableStateOf(false) }
            var notice by remember { mutableStateOf<String?>(null) }
            WatchScreen(if (approval == null) "Approval" else "Approve?") {
                if (approval == null) {
                    item { Line("This approval is no longer pending.") }
                    return@WatchScreen
                }
                // A message's room as the phone itself knows it (Outbound.localApprovalRoom).
                val room = inbox.approvalRooms[approval.id]
                item { Line(at.quickme.prism.core.Text.visible(approval.title)) }
                room?.warning?.takeIf { it.isNotBlank() }?.let { item { Line("⚠ " + at.quickme.prism.core.Text.visible(it)) } }
                if (approval.source.isNotBlank()) item { Line(at.quickme.prism.core.Text.visible(approval.source), small = true) }
                if (approval.summary.isNotBlank()) item { Line(at.quickme.prism.core.Text.visible(approval.summary), small = true) }
                for (d in approval.details) {
                    item { Line(d.label + ": " + at.quickme.prism.core.Text.visible(d.value, lines = d.lines), small = true) }
                    if (d.label == Outbound.ROOM_ID_LABEL && room != null) item {
                        Line("On the phone: " + at.quickme.prism.core.Text.visible(room.localName.ifBlank { "no room by that ID" }), small = true)
                    }
                }
                notice?.let { item { Line(it, small = true) } }
                item {
                    if (busy) {
                        CircularProgressIndicator()
                    } else {
                        Button(
                            onClick = {
                                busy = true
                                notice = null
                                lifecycleScope.launch {
                                    val error = approve(approval)
                                    busy = false
                                    if (error == null) finish() else notice = error
                                }
                            },
                            label = { Text(approval.options.firstOrNull { it.decision == approval.decision }?.label ?: "Approve") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (!busy && approval.options.any { it.decision == "decline" || it.decision == "cancel" }) item {
                    OutlinedButton(
                        onClick = {
                            busy = true
                            lifecycleScope.launch {
                                val error = WatchSide.answer(this@WatchApproveActivity, approval, approve = false, signature = null)
                                busy = false
                                if (error == null) finish() else notice = error
                            }
                        },
                        label = { Text("Deny") },
                        colors = ButtonDefaults.outlinedButtonColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    /** Signs [approval] with the watch's key (only while it is unlocked) and sends it. */
    private suspend fun approve(approval: Approval): String? {
        val signature = withContext(Dispatchers.Default) {
            try {
                val key = DeviceKey.loadOrCreate(this@WatchApproveActivity)
                val s = key.signature()
                s.update(Approvals.signedData(approval))
                kotlin.Result.success(Approvals.signature(key.point, s.sign()))
            } catch (e: Exception) {
                kotlin.Result.failure(e)
            }
        }
        val armored = signature.getOrElse { e ->
            return if (e is android.security.keystore.UserNotAuthenticatedException || e is java.security.InvalidKeyException) {
                "Unlock the watch first."
            } else {
                "Signing failed: ${e.message}"
            }
        }
        return WatchSide.answer(this, approval, approve = true, signature = armored)
    }
}

/** One question, full screen: an option per item, or your own words (voice or keyboard). */
class WatchQuestionActivity : ComponentActivity() {
    companion object {
        private const val EXTRA_ID = "question"
        private const val REPLY = "reply"

        fun intent(c: Context, id: String): Intent = Intent(c, WatchQuestionActivity::class.java)
            .putExtra(EXTRA_ID, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WatchSide.start(this)
        val id = intent.getStringExtra(EXTRA_ID).orEmpty()
        setContent {
            val inbox by WatchSide.inbox.collectAsState()
            val question = inbox.questions.firstOrNull { it.id == id }
            val answers = remember { mutableStateMapOf<String, List<String>>() }
            var busy by remember { mutableStateOf(false) }
            var notice by remember { mutableStateOf<String?>(null) }
            var typing by remember { mutableStateOf<String?>(null) }
            val reply = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
                val text = r.data?.let { RemoteInput.getResultsFromIntent(it) }?.getCharSequence(REPLY)?.toString()?.trim()
                val item = typing
                typing = null
                if (item != null && !text.isNullOrEmpty()) answers[item] = listOf(text)
            }
            WatchScreen(question?.title?.ifEmpty { null } ?: "Question") {
                if (question == null) {
                    item { Line("This question is no longer open.") }
                    return@WatchScreen
                }
                for (q in question.questions) items(q, answers, onType = { item ->
                    typing = item.id
                    val i = RemoteInputIntentHelper.createActionRemoteInputIntent()
                    RemoteInputIntentHelper.putRemoteInputsExtra(i, listOf(RemoteInput.Builder(REPLY).setLabel(item.header.ifEmpty { "Answer" }).build()))
                    reply.launch(i)
                })
                notice?.let { item { Line(it, small = true) } }
                val complete = question.questions.all { !answers[it.id].isNullOrEmpty() }
                item {
                    if (busy) {
                        CircularProgressIndicator()
                    } else {
                        Button(
                            onClick = {
                                busy = true
                                notice = null
                                lifecycleScope.launch {
                                    val error = WatchSide.answer(this@WatchQuestionActivity, question, answers.toMap())
                                    busy = false
                                    if (error == null) finish() else notice = error
                                }
                            },
                            enabled = complete,
                            label = { Text("Send") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }

    private fun ScalingLazyListScope.items(
        q: QuestionItem,
        answers: MutableMap<String, List<String>>,
        onType: (QuestionItem) -> Unit,
    ) {
        if (q.header.isNotBlank()) item { ListHeader { Text(q.header) } }
        item { Line(q.question) }
        for (o in q.options) item(key = q.id + ":" + o.label) {
            val chosen = answers[q.id].orEmpty().contains(o.label)
            val onClick = {
                val now = answers[q.id].orEmpty()
                answers[q.id] = when {
                    !q.multiSelect -> listOf(o.label)
                    chosen -> now - o.label
                    else -> now + o.label
                }
            }
            if (chosen) {
                Button(onClick = onClick, label = { Text(o.label) }, secondaryLabel = description(o.description), modifier = Modifier.fillMaxWidth())
            } else {
                FilledTonalButton(onClick = onClick, label = { Text(o.label) }, secondaryLabel = description(o.description), modifier = Modifier.fillMaxWidth())
            }
        }
        item {
            val own = answers[q.id]?.singleOrNull()?.takeIf { text -> q.options.none { it.label == text } }
            OutlinedButton(
                onClick = { onType(q) },
                label = { Text(own ?: "Your own words", maxLines = 3, overflow = TextOverflow.Ellipsis) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    private fun description(text: String): (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? =
        if (text.isBlank()) null else ({ Text(text, maxLines = 2, overflow = TextOverflow.Ellipsis) })
}
