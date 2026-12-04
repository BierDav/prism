// The questions of every T3 thread on every machine Prism reaches
// (GET /v1/questions). Each open one is a sticky notification (ongoing, so it
// can't be swiped away; it goes once the question is answered or closed,
// here, in T3 or elsewhere). A thread an assistant chat was handed to opens
// that chat (ThreadChats), which shows the question inline (ThreadAsks.kt);
// any other opens it full screen (QuestionActivity). Either way it is
// answered with an option or in your own words (POST /v1/questions/{id}/answer).
// Approvals are sticky notifications too (Approver), likewise.

package at.quickme.prism

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import at.quickme.prism.shared.PrismClient
import at.quickme.prism.shared.PrismError
import at.quickme.prism.shared.PushMessage
import at.quickme.prism.shared.Question
import at.quickme.prism.ui.HostBadge
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.PrismTheme
import at.quickme.prism.ui.ShapedIcon
import at.quickme.prism.ui.ago
import at.quickme.prism.ui.prism
import kotlinx.coroutines.launch

/** The open T3 questions (GET /v1/questions), kept across tab switches. */
class QuestionsState {
    var questions by mutableStateOf<List<Question>>(emptyList())

    /** Loaded at least once since it was made (or failed to). */
    var loaded by mutableStateOf(false)
    private var loading = false

    suspend fun load(c: Context) {
        if (loading || !PrismApi.enrolled(c)) return
        loading = true
        try {
            questions = PrismApi.call(c) { questions() }
            QuestionNotifications.sync(c, questions)
        } catch (e: PrismError) {
            // The last list stays; the next push or poll repairs it.
        } finally {
            loading = false
            loaded = true
        }
    }

    /**
     * Answers every item of [question] ([answers]: an item's id to the chosen
     * labels or one text); returns an error to show, or null once it is
     * answered (or gone).
     */
    suspend fun answer(c: Context, question: Question, answers: Map<String, List<String>>): String? {
        val error = try {
            PrismApi.call(c) { answer(question, answers, PrismClient.requestId()) }
            null
        } catch (e: PrismError) {
            if (e.status == 404) null else e.message.orEmpty()
        }
        if (error == null) {
            questions = questions.filterNot { it.id == question.id }
            QuestionNotifications.cancel(c, question)
        }
        load(c)
        return error
    }
}

/**
 * One sticky notification per open question, on the "Agent questions"
 * channel. The push posts it as the question opens and removes it as it
 * closes; every load of the list from the replica repairs what a lost push
 * left: it posts what is missing and removes what is no longer open. The tag
 * is the push's (PushMessage.notificationTag, one per thread), so the agent's
 * next result replaces it.
 */
object QuestionNotifications {
    private const val EXTRA_QUESTION = "at.quickme.prism.question"

    /** A notification the list doesn't know yet may be a push ahead of the replica's sync: it stays this long. */
    private const val SYNC_GRACE_MS = 2 * 60_000L

    /** Older than this, a question the list brings back (after a lost push, an update) comes quietly. */
    private const val FRESH_SECONDS = 15 * 60

    private fun tag(q: Question) = "agent-" + q.agentId.ifEmpty { q.threadId }.ifEmpty { "agent.question:" + q.id }

    /** The worker's text for it (worker/src/questions.rs): its first question. */
    private fun body(q: Question): String =
        q.questions.firstOrNull()?.question?.takeIf { it.isNotBlank() } ?: "A question from T3"

    /** A question opened (the push, `agent.question`). */
    fun posted(c: Context, m: PushMessage) {
        at.quickme.prism.watch.PhoneHub.questionPosted(c)
        val id = m.questionId.ifEmpty { m.key.removePrefix("agent.question:") }
        show(c, id, m.agentId, m.threadId, m.host, m.environmentId, m.notificationTag, m.title.ifEmpty { "Prism" }, m.body, quiet = false)
    }

    fun cancel(c: Context, q: Question) {
        c.getSystemService(NotificationManager::class.java).cancel(tag(q), 0)
        at.quickme.prism.watch.PhoneHub.questionGone(c, q.id)
    }

    /** The open questions are [open]: posts the missing, removes the rest. */
    fun sync(c: Context, open: List<Question>) {
        at.quickme.prism.watch.PhoneHub.questions(c, open)
        val nm = c.getSystemService(NotificationManager::class.java)
        val ids = open.mapTo(HashSet()) { it.id }
        val active = nm.activeNotifications.filter { it.notification.extras.getString(EXTRA_QUESTION) != null }
        val now = System.currentTimeMillis()
        for (n in active) {
            val id = n.notification.extras.getString(EXTRA_QUESTION)
            if (id !in ids && now - n.postTime > SYNC_GRACE_MS) nm.cancel(n.tag, n.id)
        }
        val shown = active.mapNotNullTo(HashSet()) { it.notification.extras.getString(EXTRA_QUESTION) }
        for (q in open) {
            if (q.id in shown) continue
            val old = q.createdAt > 0 && now / 1000 - q.createdAt > FRESH_SECONDS
            show(c, q.id, q.agentId, q.threadId, q.host, q.environmentId, tag(q), "Agent asks: " + q.title, body(q), quiet = old)
        }
    }

    private fun show(
        c: Context, id: String, agentId: String, threadId: String, host: String, environmentId: String,
        tag: String, title: String, text: String, quiet: Boolean,
    ) {
        // A thread an assistant chat currently follows: that chat, which shows
        // the question inline (falling back to QuestionActivity if the chat
        // switches threads, is deleted, or fails to load); any other thread's
        // on its own screen.
        val chat = at.quickme.prism.assistant.ThreadChats.chatForAsk(c, agentId, threadId)
        val open = PendingIntent.getActivity(
            c, 0,
            if (chat != null) at.quickme.prism.assistant.AssistHistory.questionIntent(c, chat, id, agentId, threadId)
            else QuestionActivity.intent(c, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(c, PrismPush.CHANNEL_AGENTS)
            .setSmallIcon(R.drawable.ic_prism)
            .setColor(0xFF4553C4.toInt())
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(open)
            // Sticky: only the answer removes it. As the Device Owner, Prism's
            // ongoing notifications can't be swiped away (Android 14+ lets users
            // dismiss other apps' ones).
            .setOngoing(true)
            // The watch shows its own (watch/WatchSide.kt), answered as the watch.
            .setLocalOnly(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .addExtras(Bundle().apply { putString(EXTRA_QUESTION, id) })
        T3Activity.intent(c, host, environmentId, threadId)?.let { chat ->
            val pi = PendingIntent.getActivity(c, ("t3:$tag").hashCode(), chat, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(Notification.Action.Builder(null, "Open in T3", pi).build())
        }
        if (quiet) {
            // Silent, as NotificationCompat.setSilent does it: in a group that
            // only alerts for its summary (there is none).
            builder.setGroup("questions-quiet").setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
        }
        c.getSystemService(NotificationManager::class.java).notify(tag, 0, builder.build())
    }
}

/**
 * One question full screen, from its notification or an agent's card: by
 * its id, or the first open one of a thread. It finishes once answered, and
 * at once when the question is no longer open.
 */
class QuestionActivity : ComponentActivity() {
    companion object {
        const val EXTRA_QUESTION = "question"
        const val EXTRA_THREAD = "thread"

        fun intent(c: Context, questionId: String): Intent = Intent(c, QuestionActivity::class.java)
            .setData(at.quickme.prism.assistant.AssistHistory.askUri("question", questionId))
            .putExtra(EXTRA_QUESTION, questionId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        /** The first open question of this T3 thread. */
        fun threadIntent(c: Context, threadId: String): Intent = Intent(c, QuestionActivity::class.java)
            .putExtra(EXTRA_THREAD, threadId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    private val state = QuestionsState()
    private var questionId by mutableStateOf<String?>(null)
    private var threadId by mutableStateOf<String?>(null)
    private val reload = Runnable { lifecycleScope.launch { state.load(this@QuestionActivity) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        read(intent)
        setContent {
            PrismTheme {
                val q = state.questions.firstOrNull { it.id == questionId || (threadId != null && it.threadId == threadId) }
                when {
                    q != null -> QuestionScreen(q, state, onAnswered = ::finish)
                    !state.loaded -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
                        ContainedLoadingIndicator(Modifier.size(72.dp))
                    }
                    else -> LaunchedEffect(Unit) {
                        Toast.makeText(this@QuestionActivity, "Already answered", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        PrismPush.listen(reload)
        reload.run()
    }

    override fun onPause() {
        PrismPush.unlisten(reload)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        read(intent)
    }

    private fun read(i: Intent) {
        questionId = i.getStringExtra(EXTRA_QUESTION)
        threadId = i.getStringExtra(EXTRA_THREAD)
    }
}

/** A T3 question: each of its questions with its options and a field for your own answer. */
@Composable
fun QuestionScreen(q: Question, state: QuestionsState, onAnswered: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val id = q.id
    val asks = q.questions
    val picks = remember(id) { mutableStateMapOf<String, Set<String>>() }
    val texts = remember(id) { mutableStateMapOf<String, String>() }
    var sending by remember(id) { mutableStateOf(false) }
    var notice by remember(id) { mutableStateOf<String?>(null) }
    val key = at.quickme.prism.assistant.core.QuestionAnswers::key
    val complete = at.quickme.prism.assistant.core.QuestionAnswers.complete(asks, picks, texts)
    val tint = MaterialTheme.colorScheme.tertiary
    val chat = T3Activity.intent(context, q.host, q.environmentId, q.threadId)

    Box(
        Modifier.fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .background(Brush.verticalGradient(0f to tint.copy(alpha = 0.22f), 0.45f to tint.copy(alpha = 0.05f), 1f to Color.Transparent)),
    ) {
        Column(Modifier.fillMaxSize()) {
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState())
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .padding(horizontal = 24.dp).padding(top = 24.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    QuestionIcon()
                    Text("T3 asks", style = MaterialTheme.typography.headlineMediumEmphasized)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (q.host.isNotEmpty()) HostBadge(q.host, large = true)
                        Text(ago(q.createdAt), style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (q.title.isNotEmpty()) {
                        Text(q.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
                for (a in asks) {
                    val k = key(a)
                    val multi = a.multiSelect
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (a.header.isNotEmpty()) {
                            Text(a.header.uppercase(), style = MaterialTheme.typography.labelMediumEmphasized.copy(letterSpacing = 1.2.sp),
                                color = MaterialTheme.colorScheme.tertiary)
                        }
                        Text(a.question, style = MaterialTheme.typography.titleLarge)
                        val options = a.options
                        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                            options.forEachIndexed { i, o ->
                                val label = o.label
                                val chosen = label in picks[k].orEmpty()
                                Option(
                                    label, o.description, chosen, multi, i, options.size,
                                    onClick = {
                                        if (multi) {
                                            picks[k] = picks[k].orEmpty().let { if (chosen) it - label else it + label }
                                        } else {
                                            picks[k] = setOf(label)
                                            texts[k] = ""
                                        }
                                    },
                                )
                            }
                        }
                        OwnWords(
                            value = texts[k].orEmpty(),
                            onValueChange = { v ->
                                texts[k] = v
                                if (!multi && v.isNotBlank()) picks[k] = emptySet()
                            },
                            label = if (options.isEmpty()) "Your answer" else "Or in your own words",
                        )
                    }
                }
                AnimatedVisibility(notice != null, enter = fadeIn() + expandVertically()) {
                    val tone = MaterialTheme.prism.critical
                    Surface(shape = MaterialTheme.shapes.large, color = tone.container) {
                        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(PrismIcons.Octagon, null, tint = tone.onContainer)
                            Text(notice.orEmpty(), color = tone.onContainer, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            // On the page's own background, which runs behind the navigation bar.
            Box(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
                Row(Modifier.padding(horizontal = 20.dp, vertical = 18.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilledTonalButton(
                        onClick = { chat?.let { context.startActivity(it) } },
                        enabled = chat != null,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1f).height(64.dp),
                    ) {
                        Icon(PrismIcons.OpenInNew, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Open in T3", style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    }
                    Button(
                        onClick = {
                            sending = true
                            notice = null
                            val answers = at.quickme.prism.assistant.core.QuestionAnswers.of(asks, picks, texts)
                            scope.launch {
                                val err = state.answer(context, q, answers)
                                sending = false
                                notice = err
                                if (err == null) onAnswered()
                            }
                        },
                        enabled = complete && !sending,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.weight(1.4f).height(64.dp),
                    ) {
                        if (sending) {
                            LoadingIndicator(Modifier.size(28.dp), color = MaterialTheme.colorScheme.onPrimary)
                        } else {
                            Icon(Icons.AutoMirrored.Rounded.Send, null, Modifier.size(22.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Answer", style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }
        }
    }
}

/** A question's icon, a slowly turning Expressive shape. */
@Composable
private fun QuestionIcon() {
    val spin = rememberInfiniteTransition(label = "icon")
    val angle by spin.animateFloat(0f, 360f, infiniteRepeatable(tween(8_000, easing = LinearEasing)), label = "angle")
    ShapedIcon(PrismIcons.Chat, MaterialShapes.Cookie9Sided, MaterialTheme.colorScheme.tertiary,
        MaterialTheme.colorScheme.onTertiary, size = 52.dp, rotation = angle)
}

/**
 * One option, as a row of Material 3 Expressive's segmented list: selected,
 * the row takes the secondary container and its text and control
 * onSecondaryContainer (ListItemDefaults.segmentedColors), the pairing
 * Material specifies for a selected list item, and its shape rounds fully.
 */
@Composable
internal fun Option(
    label: String,
    description: String,
    chosen: Boolean,
    multi: Boolean,
    index: Int,
    count: Int,
    onClick: () -> Unit,
) {
    val shapes = ListItemDefaults.segmentedShapes(index = index, count = count)
    val supporting: (@Composable () -> Unit)? = if (description.isEmpty()) null else ({ Text(description) })
    if (multi) {
        SegmentedListItem(
            checked = chosen,
            onCheckedChange = { onClick() },
            shapes = shapes,
            modifier = Modifier.fillMaxWidth(),
            leadingContent = { Checkbox(checked = chosen, onCheckedChange = null) },
            supportingContent = supporting,
        ) { Text(label) }
    } else {
        SegmentedListItem(
            selected = chosen,
            onClick = onClick,
            shapes = shapes,
            modifier = Modifier.fillMaxWidth().semantics { role = Role.RadioButton },
            leadingContent = { RadioButton(selected = chosen, onClick = null) },
            supportingContent = supporting,
        ) { Text(label) }
    }
}

/**
 * The field for an answer in your own words. The window neither pans nor
 * resizes for the keyboard (adjustResize under edge-to-edge only reports it
 * as an inset): the page's actions ride on the keyboard, the page above them
 * gets shorter, and this keeps the focused field in view as it does.
 */
@Composable
internal fun OwnWords(value: String, onValueChange: (String) -> Unit, label: String) {
    val requester = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    LaunchedEffect(focused) {
        if (!focused) return@LaunchedEffect
        snapshotFlow { ime.getBottom(density) }.collect { requester.bringIntoView() }
    }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        shape = MaterialTheme.shapes.large,
        minLines = 1,
        maxLines = 6,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
            .bringIntoViewRequester(requester)
            .onFocusChanged { focused = it.isFocused },
    )
}
