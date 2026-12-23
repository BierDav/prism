// The assistant's chat history, full screen: every conversation stored in
// Rocky (ConversationStore; those still waiting on the phone too), newest
// first and grouped by day as Gemini's chat list is; one opens with its
// transcript (TranscriptView's entries) and goes on with what is typed here,
// through the same harness (AssistantSession). New chat starts another;
// Delete removes one everywhere. AssistHistory.open opens the list; the
// overlay shows its own conversation full screen with HistoryChat, in its
// window, in Gemini's app look: a hamburger opens the chats in a drawer
// (ChatsDrawer), a handle at the top drags it down into the overlay's card,
// and Back (predictive) shrinks it into the card.

package at.quickme.prism.assistant

import at.quickme.prism.assistant.a2ui.SurfaceHost
import at.quickme.prism.assistant.a2ui.rememberSurfaceHost
import at.quickme.prism.assistant.core.UiAction
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.rememberDrawerState
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.LinearEasing
import androidx.compose.foundation.layout.statusBars
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import at.quickme.prism.PrismApi
import at.quickme.prism.Sample
import at.quickme.prism.Settings
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.shared.AssistantConversation
import at.quickme.prism.shared.PrismError
import at.quickme.prism.ui.EmptyState
import at.quickme.prism.ui.PageTitle
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.PrismTheme
import at.quickme.prism.ui.SectionHeader
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The history screen's entry point. */
object AssistHistory {
    internal const val EXTRA_CONVERSATION = "conversation"

    fun open(c: Context) {
        c.startActivity(Intent(c, AssistHistoryActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /**
     * The history screen with conversation [id] open: a follow-up's
     * notification (Waiter).
     */
    fun intent(c: Context, id: String): Intent =
        Intent(c, AssistHistoryActivity::class.java)
            .putExtra(EXTRA_CONVERSATION, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    /** Unique data URI (`prism://ask/<kind>/<id>`) so ask PendingIntents cannot collide on request code. */
    internal fun askUri(kind: String, id: String): Uri = Uri.Builder()
        .scheme("prism")
        .authority("ask")
        .appendPath(kind)
        .appendPath(id)
        .build()
}

class AssistHistoryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val open = if (savedInstanceState == null) intent.getStringExtra(AssistHistory.EXTRA_CONVERSATION) else null
        setContent { PrismTheme { HistoryScreen(open = open, onClose = ::finish) } }
    }
}

/**
 * A conversation in the list; [waiting]: kept on the phone, not in the
 * replica yet; [problem]: why the replica refused it (it stays on the phone).
 */
data class HistoryItem(val conversation: AssistantConversation, val waiting: Boolean = false, val problem: String = "")

@Composable
private fun HistoryScreen(open: String? = null, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val device = remember { Settings.deviceName(context) }
    var items by remember { mutableStateOf<List<HistoryItem>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val storeProblem by ConversationStore.problem.collectAsState()
    var reload by remember { mutableIntStateOf(0) }
    // The chat shown (null: the list). Its session is the one holding the
    // conversation in this process (the overlay's too), so a turn goes on
    // when the chat is left, and reopening shows it; no session while it loads.
    var inChat by remember { mutableStateOf(false) }
    var session by remember { mutableStateOf<AssistantSession?>(null) }
    var opening by remember { mutableStateOf(false) }
    var openError by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf<Job?>(null) }
    var text by remember { mutableStateOf("") }

    LaunchedEffect(reload) {
        val (loaded, problem) = loadHistory(context, device)
        items = loaded
        error = problem
    }
    // Synced or written here: the list follows; so it does when the outbox
    // sent a chat, or the replica refused one.
    LaunchedEffect(Unit) {
        PrismApi.changes(listOf("assistant_conversations")).collect { if (!inChat) reload++ }
    }
    LaunchedEffect(Unit) {
        ConversationStore.changes.drop(1).collect { if (!inChat) reload++ }
    }
    DisposableEffect(Unit) { onDispose { session?.detach() } }

    fun show(s: AssistantSession) {
        s.attach(context)
        session = s
    }

    fun leave() {
        loading?.cancel()
        loading = null
        session?.detach()
        session = null
        opening = false
        openError = null
        inChat = false
        reload++
    }

    fun openConversation(id: String?) {
        loading?.cancel()
        session?.detach()
        session = null
        openError = null
        text = ""
        inChat = true
        if (id == null) {
            show(AssistantSession(context, PhoneScreenCapture.shellOnly(context), resume = false))
            return
        }
        AssistantSession.live(id)?.let { return show(it) }
        opening = true
        loading = scope.launch {
            try {
                val loaded = ConversationStore.load(context, id)
                // Opened meanwhile by the overlay? Then that session.
                val live = AssistantSession.live(id)
                show(live ?: AssistantSession(context, PhoneScreenCapture.shellOnly(context), resume = false).also { it.open(loaded) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is PrismError && e.status == 410) StatusThreads.forget(context, id)
                openError = e.message ?: "The conversation did not open."
            } finally {
                opening = false
            }
        }
    }

    LaunchedEffect(open) { if (open != null) openConversation(open) }

    fun delete(id: String) {
        ConversationStore.delete(context, id)
        items = items?.filterNot { it.conversation.id == id }
    }

    if (!inChat) {
        HistoryList(
            items = items, error = error ?: storeProblem, device = device, now = System.currentTimeMillis() / 1000,
            onOpen = { openConversation(it) }, onNew = { openConversation(null) }, onDelete = ::delete, onBack = onClose,
        )
    } else {
        BackHandler { leave() }
        val shown = session
        // The live status of the threads attached to the chat, a page each.
        val statuses = ThreadStatuses.pages(shown) { intent -> runCatching { context.startActivity(intent) } }
        // A sent attachment's chip opens its peek here too (AttachmentPeek.kt).
        PeekHost(onOpen = { intent -> runCatching { context.startActivity(intent) } }) {
        HistoryChat(
            transcript = shown?.transcript ?: Transcript(),
            conversationId = shown?.conversationId,
            running = shown?.running == true,
            waiting = shown?.waiting.orEmpty(),
            busy = shown?.busy == true,
            loading = opening,
            error = openError,
            // Only the chat asked for, once it is there, takes what is typed.
            configured = true,
            canSend = shown != null,
            text = text,
            onText = { text = it },
            onSend = {
                val request = text.trim()
                if (shown != null && request.isNotEmpty()) {
                    text = ""
                    scope.launch { shown.send(request) }
                }
            },
            onStop = { shown?.stop() },
            onAction = { entry, action -> shown?.act(entry, action) },
            host = shown?.surfaces,
            onNew = { openConversation(null) },
            onBack = ::leave,
            statuses = statuses,
        )
        }
    }
}

/**
 * Every conversation, newest first: those in Rocky and those still waiting on
 * the phone (marked so), without those deleted here; and why Rocky's list
 * couldn't be read, if it couldn't.
 */
internal suspend fun loadHistory(context: Context, device: String): Pair<List<HistoryItem>, String?> {
    if (Sample.on(context)) return emptyList<HistoryItem>() to null
    ConversationStore.flush(context)
    val (kept, deleted) = ConversationStore.pending(context)
    var error: String? = null
    val stored = try {
        PrismApi.call(context) { assistantConversations() }
    } catch (e: PrismError) {
        error = e.message
        emptyList()
    }
    // Each opens from the phone from now on.
    ConversationStore.keepAll(context, stored.map { it.id })
    val byId = LinkedHashMap<String, HistoryItem>()
    stored.forEach { byId[it.id] = HistoryItem(it) }
    for (s in kept) {
        val known = byId[s.id]?.conversation
        if (known == null || known.updatedAt <= s.updatedAt || s.problem.isNotEmpty()) {
            byId[s.id] = HistoryItem(s.summary.copy(device = known?.device ?: device), waiting = true, problem = s.problem)
        }
    }
    return byId.values.filter { it.conversation.id !in deleted }.sortedByDescending { it.conversation.updatedAt } to error
}

/**
 * The chats in the full-screen chat's drawer, as Gemini's app has them: New
 * chat at the top, then every conversation by day, newest first, [current]
 * marked. Loaded when shown, and again when the conversations change.
 */
@Composable
internal fun ChatsDrawer(current: String, onOpen: (String) -> Unit, onNew: () -> Unit, newEnabled: Boolean = true) {
    val context = LocalContext.current
    val device = remember { Settings.deviceName(context) }
    var items by remember { mutableStateOf<List<HistoryItem>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(reload) {
        val (loaded, problem) = loadHistory(context, device)
        items = loaded
        error = problem
    }
    LaunchedEffect(Unit) { PrismApi.changes(listOf("assistant_conversations")).collect { reload++ } }
    LaunchedEffect(Unit) { ConversationStore.changes.drop(1).collect { reload++ } }
    val now = System.currentTimeMillis() / 1000
    ModalDrawerSheet(drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        LazyColumn(
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 24.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(key = "title") {
                Text(
                    "Chats", style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 12.dp),
                )
            }
            item(key = "new") {
                NavigationDrawerItem(
                    label = { Text("New chat") },
                    icon = { Icon(Icons.Rounded.Add, null) },
                    selected = false,
                    onClick = { if (newEnabled) onNew() },
                )
            }
            val list = items
            when {
                list == null -> item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { LoadingIndicator() }
                }
                list.isEmpty() -> item(key = "empty") {
                    Text(
                        error ?: "No chats yet.", style = MaterialTheme.typography.bodyMedium,
                        color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                else -> {
                    if (error != null) item(key = "error") {
                        Text(error.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
                    }
                    for ((day, group) in list.groupBy { dayLabel(it.conversation.updatedAt, now) }) {
                        item(key = "day:$day") { SectionHeader(day, Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp)) }
                        items(group, key = { it.conversation.id }) { item ->
                            NavigationDrawerItem(
                                label = {
                                    Text(item.conversation.title.ifEmpty { "Untitled" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                },
                                selected = item.conversation.id == current,
                                onClick = { onOpen(item.conversation.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The list: conversations by day, newest first, and New chat. */
@Composable
internal fun HistoryList(
    items: List<HistoryItem>?,
    error: String?,
    /** This phone's name: other devices' conversations say where they began. */
    device: String,
    /** Unix seconds; fixed in previews. */
    now: Long,
    onOpen: (String) -> Unit,
    onNew: () -> Unit,
    onDelete: (String) -> Unit,
    onBack: () -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var confirm by remember { mutableStateOf<HistoryItem?>(null) }
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { PageTitle("Chats") },
                subtitle = { Text(items?.let { if (it.size == 1) "1 conversation with Prism" else "${it.size} conversations with Prism" } ?: "Loading…") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onNew,
                icon = { Icon(Icons.Rounded.Add, null) },
                text = { Text("New chat") },
            )
        },
    ) { padding ->
        when {
            items == null -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { LoadingIndicator() }
            items.isEmpty() -> EmptyState(
                PrismIcons.Chat, "No chats yet",
                error ?: "What you ask Prism appears here, on every device.",
                Modifier.padding(padding),
            )
            else -> LazyColumn(
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 96.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                if (error != null) {
                    item(key = "error") {
                        Text(error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                    }
                }
                for ((day, group) in items.groupBy { dayLabel(it.conversation.updatedAt, now) }) {
                    item(key = "day:$day") { SectionHeader(day, Modifier.padding(start = 4.dp, top = 12.dp)) }
                    items(group, key = { it.conversation.id }) { item ->
                        ConversationRow(item, device, now, onOpen = { onOpen(item.conversation.id) }, onDelete = { confirm = item })
                    }
                }
            }
        }
    }
    confirm?.let { item ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Delete this chat?") },
            text = { Text("“${item.conversation.title.ifEmpty { "Untitled" }}” is deleted on every device.") },
            confirmButton = { TextButton(onClick = { onDelete(item.conversation.id); confirm = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ConversationRow(item: HistoryItem, device: String, now: Long, onOpen: () -> Unit, onDelete: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val c = item.conversation
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth()
            .background(colors.surfaceContainerLow, RoundedCornerShape(20.dp))
            .clickable(onClick = onOpen)
            .padding(start = 20.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(c.title.ifEmpty { "Untitled" }, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val detail = listOfNotNull(
                timeLabel(c.updatedAt, now),
                c.device.takeIf { it.isNotEmpty() && it != device },
                item.problem.ifEmpty { "Not synced yet" }.takeIf { item.waiting },
            ).joinToString(" · ")
            Text(
                detail, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = if (item.problem.isNotEmpty()) colors.error else colors.onSurfaceVariant,
            )
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, "More for ${c.title}") }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text("Delete") },
                    leadingIcon = { Icon(Icons.Rounded.Delete, null) },
                    onClick = { menu = false; onDelete() },
                )
            }
        }
    }
}

/**
 * One conversation, full screen: its transcript and a composer that continues
 * it, in Gemini's app look (a flat field, no glow). The Chats list opens it,
 * and so does the overlay (AssistActivity), whose card grows into it: there
 * a hamburger opens the chats ([chats], a drawer), and the handle at the top
 * (dragged down) or Back ([onCollapse], predictive) take it back into the
 * card; [composer] is the overlay's own card. Opened from the list, Back
 * ([onBack]) returns to the list.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun HistoryChat(
    transcript: Transcript,
    running: Boolean,
    loading: Boolean,
    error: String?,
    configured: Boolean,
    /** The chat asked for is there (not loading, not failed): what is typed goes to it. */
    canSend: Boolean,
    text: String,
    onText: (String) -> Unit,
    onSend: () -> Unit,
    /** Stops the turn that is running (the field's stop, in send's place). */
    onStop: (() -> Unit)? = null,
    /** What the owner did on a surface (entry, A2UI action): AssistantSession.act; null where the cards only show. */
    onAction: (suspend (String, UiAction) -> String?)?,
    onNew: () -> Unit,
    onBack: () -> Unit,
    /** Stable conversation ID; keys scroll state and auto-follow reset when switching chats. */
    conversationId: String? = null,
    /** The clock timers count from; fixed in previews. */
    now: (() -> Long)? = null,
    /** The drawer's chats ([close] closes the drawer); with them a hamburger in place of Back. */
    chats: (@Composable (close: () -> Unit) -> Unit)? = null,
    /** Back to the overlay's card: the handle at the top and (predictive) Back; null opened from the list. */
    onCollapse: (() -> Unit)? = null,
    /** Whether Back collapses the chat now (not while the overlay's + menu is open, which Back closes first). */
    collapseOnBack: Boolean = true,
    /** Whether its handle shows and a pull down takes it back to the card (not while Live's camera fills the screen). */
    pullDown: Boolean = true,
    /** The live status of the threads attached to the chat (ThreadView.kt's pager, at its end). */
    statuses: List<ThreadPage> = emptyList(),
    /** In place of the plain field: the overlay's card. */
    composer: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    /** Its parts in the overlay's shared transition with the card: its background, what is on it, its handle. */
    backgroundModifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
    handleModifier: Modifier = Modifier,
    /** The conversation's renderer (AssistantSession.surfaces), shared with its other screens; one of its own without. */
    host: SurfaceHost? = null,
    /** Whether a gesture is taking it back to the card now (the overlay shows what is behind it). */
    onPeek: (Boolean) -> Unit = {},
    /** Where it is on the screen as it goes (the overlay's halo follows it). */
    onBounds: (androidx.compose.ui.geometry.Rect) -> Unit = {},
    /** What the owner sent and [transcript] doesn't have yet, and whether a turn is at work (AssistantSession.waiting, busy). */
    waiting: List<Entry.User> = emptyList(),
    busy: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    // The overlay's full-screen chat, as Gemini's: black in dark theme,
    // the near-white surface in light.
    val background = if (onCollapse != null && colors.surface.luminance() < 0.5f) Color.Black else colors.surface
    val peekNow by androidx.compose.runtime.rememberUpdatedState(onPeek)
    val scope = rememberCoroutineScope()
    val entries = transcript.entries
    val chatKey = TranscriptAutoFollow.conversationKey(conversationId, entries.firstOrNull()?.id)
    val list = androidx.compose.runtime.key(chatKey) { rememberLazyListState() }
    val surfaces = rememberSurfaceHost(entries, onAction, host)
    val seen = androidx.compose.runtime.key(chatKey) { rememberSeenRows(transcript, running, waiting, busy) }
    var autoFollow by remember(chatKey) { mutableStateOf(true) }
    val userDragging by list.interactionSource.collectIsDraggedAsState()
    // Re-engage auto-follow when switching conversations or when the owner sends a new message.
    val conversationState = TranscriptConversationState(
        conversationKey = chatKey,
        // The same while it waits and once it is read.
        lastUserEntryId = (waiting.lastOrNull() ?: entries.lastOrNull { it is Entry.User } as Entry.User?)?.let { it.sentId.ifEmpty { it.id } },
    )
    var seenConversation by remember(chatKey) { mutableStateOf(conversationState) }
    LaunchedEffect(conversationState) {
        if (TranscriptAutoFollow.shouldResetOnChange(seenConversation, conversationState)) {
            autoFollow = true
        }
        seenConversation = conversationState
    }
    // Follow both newly added rows and asynchronous Markdown height growth while auto-following.
    LaunchedEffect(list, chatKey) {
        androidx.compose.runtime.snapshotFlow {
            val info = list.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()
            var sizeHash = 0
            for (item in info.visibleItemsInfo) {
                sizeHash = 31 * sizeHash + item.index
                sizeHash = 31 * sizeHash + item.size
            }
            TranscriptLayoutState(
                tail = TranscriptTail(
                    totalItems = info.totalItemsCount,
                    lastVisibleIndex = lastVisible?.index ?: -1,
                    lastVisibleOffset = lastVisible?.offset ?: 0,
                    lastVisibleSize = lastVisible?.size ?: 0,
                    viewportEndOffset = info.viewportEndOffset,
                    afterContentPadding = info.afterContentPadding,
                    canScrollForward = list.canScrollForward,
                ),
                visibleSizeHash = sizeHash,
                isScrollInProgress = list.isScrollInProgress,
                userDragging = userDragging,
                autoFollow = autoFollow,
            )
        }.distinctUntilChanged().conflate().collect { snap ->
            if (TranscriptAutoFollow.shouldReenable(snap.autoFollow, snap.userDragging, snap.isScrollInProgress, snap.tail)) {
                autoFollow = true
                return@collect
            }
            if (!snap.autoFollow || snap.userDragging) return@collect
            when (val target = TranscriptAutoFollow.scrollTarget(snap.tail)) {
                TranscriptScrollTarget.None -> Unit
                is TranscriptScrollTarget.ByPixels -> try {
                    list.animateScrollBy(target.pixels.toFloat())
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
                is TranscriptScrollTarget.ToItem -> try {
                    list.animateScrollToItem(target.index)
                    val updated = list.layoutInfo
                    val lastItem = updated.visibleItemsInfo.lastOrNull()?.takeIf { it.index == updated.totalItemsCount - 1 }
                    if (lastItem != null && list.canScrollForward) {
                        val overflow = TranscriptAutoFollow.overflowPx(
                            lastVisibleOffset = lastItem.offset,
                            lastVisibleSize = lastItem.size,
                            viewportEndOffset = updated.viewportEndOffset,
                            afterContentPadding = updated.afterContentPadding,
                        )
                        if (overflow > 0) list.animateScrollBy(overflow.toFloat())
                    }
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
            }
        }
    }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    // The chats drawer opening (its button or a swipe) ends typing: the
    // keyboard would cover the list it opens.
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    LaunchedEffect(drawer) {
        snapshotFlow { drawer.targetValue }.collect { if (it == DrawerValue.Open) focus.clearFocus() }
    }
    // Gone back to the card: from here the shared transition moves it.
    var collapsing by remember { mutableStateOf(false) }
    // How far the chat has gone back towards the card: by predictive Back
    // (0..1) or the handle dragged down (px).
    val back = remember { Animatable(0f) }
    var pulled by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val view = androidx.compose.ui.platform.LocalView.current
    /** Into the card: the transition takes the chat from where the gesture left it. */
    fun collapseNow() {
        val go = onCollapse ?: return
        // The transition goes from where the chat shows now (its top down).
        collapsing = true
        go()
    }
    if (onCollapse != null) {
        // The drawer handles Back itself (predictively) while it is open.
        PredictiveBackHandler(enabled = collapseOnBack && drawer.isClosed && drawer.targetValue == DrawerValue.Closed) { progress ->
            try {
                progress.collect { back.snapTo(CollapseEasing.transform(it.progress)) }
                collapseNow()
            } catch (e: CancellationException) {
                scope.launch { back.animateTo(0f, spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMedium)) }
                throw e
            }
        }
    }
    // Coming in from the overlay's card (the transition's length): the field
    // takes where the keyboard is going, not where it is.
    var arriving by remember { mutableStateOf(onCollapse != null) }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(CollapseMs.toLong())
        arriving = false
    }
    val fieldInsets = WindowInsets.navigationBars.union(WindowInsets.ime)
        .union(if (arriving) WindowInsets.imeAnimationTarget else WindowInsets(0))
    // Dragged down over the chat, the keyboard goes with the finger.
    val keyboard = rememberKeyboardPull()
    var aboveBottom by remember { mutableIntStateOf(0) }
    val insetsNow by androidx.compose.runtime.rememberUpdatedState(fieldInsets)
    /**
     * How much of the chat's bottom the bars and the keyboard cover (px).
     * Going into the card, the chat's bottom rises above them.
     */
    fun covered(): Int = (maxOf(insetsNow.getBottom(density), keyboard.held) - (if (collapsing) aboveBottom else 0)).coerceAtLeast(0)
    // The keyboard up for a field in the chat itself (a question's own
    // words, a form on a card), not the field at the bottom: that field
    // steps aside (it covered the one being typed in), and the list ends
    // at the keyboard, so the focused field scrolls into view above it.
    // A field in the list has focus (not the bottom field): only then, not
    // while the keyboard lingers after the bottom field let go of it.
    var chatFocused by remember { mutableStateOf(false) }
    val ime = WindowInsets.ime
    fun keyboardUp(): Int = maxOf(ime.getBottom(density), keyboard.held)
    val inChatField by remember(ime, density, keyboard) {
        androidx.compose.runtime.derivedStateOf { keyboardUp() > 0 && chatFocused && !arriving && !collapsing }
    }
    val aside by androidx.compose.animation.core.animateFloatAsState(if (inChatField) 1f else 0f, tween(200), label = "fieldAside")
    // The overlay's card lies over the chat at its bottom (as in the overlay),
    // and the list keeps clear of it.
    var cardHeight by remember { mutableIntStateOf(0) }
    val cardSpace = with(density) { cardHeight.toDp() }
    // The keyboard pushes the chat up as it comes, and so does the field as
    // it grows, and they let it down as they go: what is read stays where it
    // was above the field, wherever in the chat the owner is. The room at the
    // list's end ([lifted], read as the list measures) and its scroll change
    // together.
    var lifted by remember(chatKey) { mutableIntStateOf(covered() + cardHeight) }
    LaunchedEffect(list) {
        var field = cardHeight
        var inField = inChatField
        snapshotFlow { Triple(covered(), cardHeight, inChatField) }.collect { (bottom, height, typing) ->
            val by = bottom + height - lifted
            // Typing in the chat itself, the list ends at the keyboard and
            // scrolls the field into view; and the field at the bottom only
            // now measured pushes nothing.
            val scrolls = !typing && !inField && !collapsing && field > 0
            field = height
            inField = typing
            if (by == 0) return@collect
            val before = list.layoutInfo
            lifted += by
            if (!scrolls || before.totalItemsCount == 0) return@collect
            if (by > 0 && !list.isScrollInProgress) {
                // In one layout with the room, which it stops at the end of.
                list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset + by)
                return@collect
            }
            // Under a finger (that would end its drag): the list scrolls on
            // only once it is laid out with the room.
            if (by > 0) withTimeoutOrNull(100) { snapshotFlow { list.layoutInfo.afterContentPadding }.first { it != before.afterContentPadding } }
            list.dispatchRawDelta(by.toFloat())
        }
    }
    // The pull down to the card: by the handle and the top bar, on an empty
    // chat anywhere, and by the list scrolled down past its top.
    val collapse by androidx.compose.runtime.rememberUpdatedState(onCollapse?.takeIf { pullDown })
    var fullHeight by remember { mutableIntStateOf(0) }
    /**
     * How far the chat's top has come down: with the finger (less and less
     * past the threshold), or a quarter of the screen at the end of Back.
     */
    fun drop(): Float = maxOf(
        with(density) { pullDrop(pulled, CollapseDrag.toPx()) },
        back.value * 0.25f * fullHeight,
    )
    fun pull(dy: Float) {
        val threshold = with(density) { CollapseDrag.toPx() }
        val before = pulled
        val next = (before + dy).coerceAtLeast(0f)
        pulled = next
        if (before < threshold && next >= threshold) {
            view.performHapticFeedback(
                if (android.os.Build.VERSION.SDK_INT >= 34) android.view.HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
                else android.view.HapticFeedbackConstants.CONTEXT_CLICK,
            )
        }
    }
    /** Let go at [velocity] (px/s, down positive): into the card past the threshold or on a fling down, else back. */
    suspend fun release(velocity: Float) {
        val (threshold, fling) = with(density) { CollapseDrag.toPx() to CollapseFlingDpPerS.dp.toPx() }
        if (collapse != null && (pulled >= threshold || (velocity >= fling && pulled > 0f))) {
            collapseNow()
        } else {
            // Without a bounce: past its rest the chat would cut its system
            // bars' room away again.
            androidx.compose.animation.core.animate(
                pulled, 0f, animationSpec = spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMediumLow),
            ) { v, _ -> pulled = v.coerceAtLeast(0f) }
        }
    }
    LaunchedEffect(Unit) {
        androidx.compose.runtime.snapshotFlow { back.value > 0f || pulled > 0f }.collect { peekNow(it) }
    }
    val drag = rememberDraggableState { dy -> pull(dy) }
    val pullDownDrag = if (onCollapse == null || !pullDown) Modifier else Modifier.draggable(
        drag, Orientation.Vertical, onDragStopped = { velocity -> release(velocity) },
    )
    // An empty chat's: the keyboard first, then the chat, each a drag of its own.
    val emptyDrag = rememberDraggableState { dy ->
        val rest = dy - keyboard.drag(dy)
        if (!keyboard.took && collapse != null) pull(rest)
    }
    // The list's overscroll at its top goes into the pull, and a pull
    // started so is taken back first when the finger goes up again.
    val overscrollPull = remember(chatKey, list, keyboard) {
        object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): Offset {
                val userInput = source == androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput
                if (TranscriptAutoFollow.disablesOnPreScroll(userInput, available.y, list.canScrollBackward)) {
                    autoFollow = false
                }
                if (collapse == null || pulled <= 0f || available.y >= 0f || !userInput) return Offset.Zero
                val take = maxOf(available.y, -pulled)
                pull(take)
                return Offset(0f, take)
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): Offset {
                val userInput = source == androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput
                if (TranscriptAutoFollow.disablesOnPostScroll(userInput, consumed.y)) {
                    autoFollow = false
                }
                // A drag that took the keyboard down doesn't take the chat with it.
                if (collapse == null || available.y <= 0f || !userInput || keyboard.took) return Offset.Zero
                pull(available.y)
                return Offset(0f, available.y)
            }

            override suspend fun onPreFling(available: androidx.compose.ui.unit.Velocity): androidx.compose.ui.unit.Velocity {
                if (collapse == null || pulled <= 0f) return androidx.compose.ui.unit.Velocity.Zero
                release(available.y)
                return available
            }
        }
    }
    val content: @Composable () -> Unit = {
        Box(
            Modifier.fillMaxSize().onGloballyPositioned {
                // How far its bottom is above the screen's (going into the card).
                val screen = it.findRootCoordinates().size.height
                aboveBottom = (screen - it.boundsInRoot().bottom).roundToInt().coerceAtLeast(0)
            },
        ) {
            // What is on the chat fades in and out with the transition
            // ([contentModifier]); the field below is not under it, as its
            // own plate zooms in with the expansion from its first frame
            // and out on its own.
            Scaffold(
                modifier = contentModifier,
                containerColor = Color.Transparent,
                topBar = {
                    Column(
                        Modifier.background(background)
                            .then(
                                pullDownDrag,
                            ),
                    ) {
                        if (onCollapse != null) {
                            // The overlay card's handle, now at the top: drag down for the card.
                            Box(
                                Modifier.fillMaxWidth().statusBarsPadding().height(16.dp)
                                    .then(if (pullDown) Modifier.semantics { contentDescription = "Drag handle" } else Modifier),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (pullDown) DragHandle(handleModifier)
                            }
                        }
                        TopAppBar(
                            title = {
                                Text(
                                    at.quickme.prism.assistant.core.Conversations.title(transcript) ?: "New chat",
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            },
                            navigationIcon = {
                                if (chats != null) {
                                    IconButton(onClick = { scope.launch { drawer.open() } }) { Icon(Icons.Rounded.Menu, "Chats") }
                                } else {
                                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Chats") }
                                }
                            },
                            actions = {
                                IconButton(onClick = onNew, enabled = !running) { Icon(Icons.Rounded.Add, "New chat") }
                            },
                            windowInsets = if (onCollapse != null) WindowInsets(0) else TopAppBarDefaults.windowInsets,
                            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent),
                        )
                    }
                },
            ) { padding ->
                when {
                    loading -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { LoadingIndicator() }
                    error != null -> EmptyState(PrismIcons.Chat, "This chat did not open", error, Modifier.padding(padding))
                    entries.isEmpty() && waiting.isEmpty() && !running -> EmptyState(
                        PrismIcons.Sparkle, "New chat",
                        if (configured) "Ask Prism anything; it can act on this phone and hand work to T3."
                        else "The assistant isn't set up on this phone (assistant_api_key).",
                        Modifier.fillMaxSize()
                            .draggable(emptyDrag, Orientation.Vertical, onDragStopped = { velocity -> if (!keyboard.release(velocity)) release(velocity) })
                            .padding(padding)
                            // The bars are in the padding already; the keyboard isn't.
                            .above { (covered() - with(density) { padding.calculateBottomPadding().roundToPx() }).coerceAtLeast(0) }
                            .padding(bottom = cardSpace),
                    )
                    else -> androidx.compose.runtime.key(chatKey) {
                        // Gone with a field focused, the list says nothing more.
                        DisposableEffect(Unit) { onDispose { chatFocused = false } }
                        val top = padding.calculateTopPadding() + 8.dp
                        LazyColumn(
                            state = list,
                            contentPadding = remember(top, density, chatKey) {
                                ListRoom(top) { if (inChatField) 16.dp else with(density) { lifted.toDp() } + 16.dp }
                            },
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxSize()
                                .onFocusChanged { chatFocused = it.hasFocus }
                                .above { if (inChatField) keyboardUp() else 0 }
                                .then(keyboard.drags).nestedScroll(overscrollPull).fadeUnderBar(list, padding.calculateTopPadding()),
                        ) {
                            transcriptItems(transcript, running, surfaces, statuses, now, seen, waiting, busy)
                        }
                    }
                }
            }
            Box(
                // 16 dp from the sides and 12 dp above the bottom; the overlay's
                // field widens or narrows itself to the card's margins (AssistActivity).
                // Coming in from the card, the field is where it ends up from
                // the first frame (above the keyboard that comes up with it),
                // zooming in there, not riding up on the keyboard.
                // The bars and the keyboard only as far as they are over the
                // chat: going into the card, its bottom rises above them and
                // the field stays where it is on the screen (fading and
                // growing), not jumping up by the keyboard's height.
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .windowInsetsPadding(fieldInsets.only(WindowInsetsSides.Horizontal))
                    .above(::covered)
                    .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp)
                    .onSizeChanged { cardHeight = it.height }
                    // Aside (down off the screen, where no tap reaches it) while a field in the chat is typed in.
                    .graphicsLayer {
                        alpha = 1f - aside
                        translationY = aside * (size.height + keyboardUp())
                    },
                contentAlignment = Alignment.BottomCenter,
            ) {
                androidx.compose.runtime.CompositionLocalProvider(LocalKeyboardHeld provides remember(keyboard) { { keyboard.held } }) {
                    if (composer != null) composer() else at.quickme.prism.AssistComposer(
                        text = text,
                        onText = onText,
                        canSend = configured && canSend,
                        sending = running,
                        onSend = onSend,
                        onStop = onStop,
                        animate = true,
                        flat = true,
                        selectors = {},
                        modifier = Modifier.fillMaxWidth().widthIn(max = 696.dp),
                    )
                }
            }
        }
    }
    // While a gesture takes the chat back, nothing is cut away: its corners
    // round to the screen's own, so it is the screen, coming down. Once the
    // gesture goes through, the system bars' room is cut away (less and less
    // as it nears the card's size), so the handle lands where the card's is,
    // and the corners go to the card's.
    val gesture = back.value > 0f || pulled > 0f
    val crop by androidx.compose.animation.core.animateFloatAsState(
        if (collapsing) 1f else 0f, tween(150), label = "crop",
    )
    val rounding by androidx.compose.animation.core.animateFloatAsState(
        if (collapsing || gesture) 1f else 0f, tween(150), label = "rounding",
    )
    val toCard by androidx.compose.animation.core.animateFloatAsState(
        if (collapsing) 1f else 0f, tween(150), label = "toCard",
    )
    val screen = at.quickme.prism.ui.rememberScreenCorners()
    val topInset = WindowInsets.statusBars.getTop(density).toFloat()
    val bottomInset = WindowInsets.navigationBars.getBottom(density).toFloat()
    // Where it shows on the screen (its top cut away as it comes down), for the overlay's halo.
    var laidOut by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
    val boundsNow by androidx.compose.runtime.rememberUpdatedState(onBounds)
    LaunchedEffect(Unit) {
        androidx.compose.runtime.snapshotFlow {
            val r = laidOut
            if (r.isEmpty) r else r.copy(top = minOf(r.bottom, r.top + topInset * crop))
        }.collect { boundsNow(it) }
    }
    Box(
        Modifier
            // Its top comes down (a layout, so the card's shared bounds go
            // from where it shows): the field stays at the bottom, the rest
            // follows the top.
            .layout { measurable, constraints ->
                val d = drop().roundToInt().coerceIn(0, if (constraints.hasBoundedHeight) constraints.maxHeight else 0)
                val p = measurable.measure(
                    constraints.copy(
                        minHeight = (constraints.minHeight - d).coerceAtLeast(0),
                        maxHeight = if (constraints.hasBoundedHeight) constraints.maxHeight - d else constraints.maxHeight,
                    ),
                )
                layout(p.width, p.height + d) { p.place(0, d) }
            }
            .then(modifier)
            .onSizeChanged { if (!collapsing) fullHeight = maxOf(fullHeight, it.height) }
            .graphicsLayer {
                // Going back to the card: its top edge comes down with the
                // finger (or Back), the field staying where it is at the
                // bottom, the corners the screen's, then the card's.
                val near = if (fullHeight > 0) ((size.height + drop() - 0.2f * fullHeight) / (0.8f * fullHeight)).coerceIn(0f, 1f) else 1f
                val c = crop * near
                val card = CollapseRadius.toPx()
                fun r(screenCorner: Float) = (screenCorner + (card - screenCorner) * toCard) * rounding
                shape = InsetRoundShape(
                    topInset * c, bottomInset * c,
                    r(screen.topLeft), r(screen.topRight), r(screen.bottomRight), r(screen.bottomLeft),
                )
                clip = c > 0f || rounding > 0f
            }
            .onGloballyPositioned { laidOut = it.boundsInRoot() },
    ) {
        // The chat's background, the container's (its own fade in the transition).
        Box(Modifier.matchParentSize().then(backgroundModifier).background(background))
        Box(Modifier.fillMaxSize()) {
            if (chats == null) content() else ModalNavigationDrawer(
                drawerState = drawer,
                drawerContent = { chats { scope.launch { drawer.close() } } },
                content = content,
            )
        }
    }
}

/** How far the chat's top follows a pull of [pull] px: with the finger to [threshold], then half as fast and less and less. */
private fun pullDrop(pull: Float, threshold: Float): Float {
    if (pull <= threshold || threshold <= 0f) return pull.coerceAtLeast(0f)
    return threshold + threshold * (1f - kotlin.math.exp(-(pull - threshold) / (2 * threshold)))
}

/**
 * Gemini's handle (32 by 2 dp, measured on the owner's Pixel): on the
 * overlay's card and at the top of the full-screen chat, one element that
 * moves between them.
 */
@Composable
internal fun DragHandle(modifier: Modifier = Modifier, color: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.outlineVariant) {
    Box(modifier.size(32.dp, 2.dp).background(color, RoundedCornerShape(1.dp)))
}

/** The list's padding, its bottom read as the list measures: the keyboard moving recomposes nothing. */
private class ListRoom(private val top: androidx.compose.ui.unit.Dp, private val bottom: () -> androidx.compose.ui.unit.Dp) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: androidx.compose.ui.unit.LayoutDirection) = 16.dp
    override fun calculateTopPadding() = top
    override fun calculateRightPadding(layoutDirection: androidx.compose.ui.unit.LayoutDirection) = 16.dp
    override fun calculateBottomPadding() = bottom()
}

/** Ends [bottom] px above its place's bottom, read as it is laid out: with the keyboard, in the same frame. */
private fun Modifier.above(bottom: () -> Int): Modifier = layout { measurable, constraints ->
    val b = bottom()
    val p = measurable.measure(constraints.offset(vertical = -b))
    layout(p.width, constraints.constrainHeight(p.height + b)) { p.place(0, 0) }
}

/** The top [height] px of a layout. */
private class TopPartShape(val height: Float) : androidx.compose.ui.graphics.Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: androidx.compose.ui.unit.LayoutDirection,
        density: androidx.compose.ui.unit.Density,
    ): androidx.compose.ui.graphics.Outline =
        androidx.compose.ui.graphics.Outline.Rectangle(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, height.coerceIn(0f, size.height)))
}

/** A rectangle with [top] and [bottom] cut away and its corners rounded (px), each its own. */
private class InsetRoundShape(
    val top: Float, val bottom: Float,
    val topLeft: Float, val topRight: Float, val bottomRight: Float, val bottomLeft: Float,
) : androidx.compose.ui.graphics.Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: androidx.compose.ui.unit.LayoutDirection,
        density: androidx.compose.ui.unit.Density,
    ): androidx.compose.ui.graphics.Outline = androidx.compose.ui.graphics.Outline.Rounded(
        androidx.compose.ui.geometry.RoundRect(
            0f, top, size.width, (size.height - bottom).coerceAtLeast(top),
            androidx.compose.ui.geometry.CornerRadius(topLeft),
            androidx.compose.ui.geometry.CornerRadius(topRight),
            androidx.compose.ui.geometry.CornerRadius(bottomRight),
            androidx.compose.ui.geometry.CornerRadius(bottomLeft),
        ),
    )
}

/**
 * The chat fades out under the top bar ([top] its bottom) over [length], as
 * Gemini's app's does, once it has scrolled under it.
 */
private fun Modifier.fadeUnderBar(list: androidx.compose.foundation.lazy.LazyListState, top: androidx.compose.ui.unit.Dp, length: androidx.compose.ui.unit.Dp = 40.dp): Modifier =
    graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        if (!list.canScrollBackward) return@drawWithContent
        val t = top.toPx()
        val l = length.toPx()
        drawRect(
            Brush.verticalGradient(0f to Color.Black, 1f to Color.Transparent, startY = t, endY = t + l),
            topLeft = Offset(0f, t), size = Size(size.width, l), blendMode = BlendMode.DstOut,
        )
    }

/** The gesture's own shrink gives way over this long (ms): the overlay's transition. */
private const val CollapseMs = 500

/** The handle dragged this far down takes the chat back into the card. */
private val CollapseDrag = 96.dp

/** Or flung down this fast (dp/s). */
private const val CollapseFlingDpPerS = 1200f

/** The corners the chat rounds to once it goes back into the card. */
private val CollapseRadius = 32.dp

/** Material's predictive back: the gesture's progress, decelerated. */
private val CollapseEasing = androidx.compose.animation.core.CubicBezierEasing(0.1f, 0.1f, 0f, 1f)

/** "Today", "Yesterday", "Previous 7 days", or the month. */
internal fun dayLabel(unix: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val day = Instant.ofEpochSecond(unix).atZone(zone).toLocalDate()
    val today = Instant.ofEpochSecond(now).atZone(zone).toLocalDate()
    return when {
        !day.isBefore(today) -> "Today"
        day == today.minusDays(1) -> "Yesterday"
        day.isAfter(today.minusDays(7)) -> "Previous 7 days"
        day.year == today.year -> day.format(DateTimeFormatter.ofPattern("MMMM", Locale.ENGLISH))
        else -> day.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH))
    }
}

/** The time on the day it was today, else the date. */
private fun timeLabel(unix: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val at = Instant.ofEpochSecond(unix).atZone(zone)
    val today: LocalDate = Instant.ofEpochSecond(now).atZone(zone).toLocalDate()
    return when {
        at.toLocalDate() == today -> at.format(DateTimeFormatter.ofPattern("HH:mm"))
        at.year == today.year -> at.format(DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH))
        else -> at.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH))
    }
}

/** Tail layout measurements of the full-screen transcript's LazyColumn. */
internal data class TranscriptTail(
    val totalItems: Int,
    val lastVisibleIndex: Int,
    val lastVisibleOffset: Int,
    val lastVisibleSize: Int,
    val viewportEndOffset: Int,
    val afterContentPadding: Int,
    val canScrollForward: Boolean,
)

private data class TranscriptLayoutState(
    val tail: TranscriptTail,
    val visibleSizeHash: Int,
    val isScrollInProgress: Boolean,
    val userDragging: Boolean,
    val autoFollow: Boolean,
)

/** Next scroll step needed to keep the bottom of the transcript visible. */
internal sealed interface TranscriptScrollTarget {
    data object None : TranscriptScrollTarget
    data class ByPixels(val pixels: Int) : TranscriptScrollTarget
    data class ToItem(val index: Int) : TranscriptScrollTarget
}

/** Conversation identity and message-send markers tracked for auto-follow resets in [HistoryChat]. */
internal data class TranscriptConversationState(
    val conversationKey: String?,
    val lastUserEntryId: String?,
)

/**
 * Pure auto-follow decisions for [HistoryChat]: keeps the viewport pinned to
 * the bottom as streamed Markdown views grow asynchronously, pauses when the
 * user scrolls up to read earlier messages, and resumes once they return to
 * the bottom.
 */
internal object TranscriptAutoFollow {
    /** Stable key for scroll state and auto-follow: prefers [conversationId] over transcript-local entry IDs. */
    fun conversationKey(conversationId: String?, firstEntryId: String?): String? =
        conversationId?.takeIf { it.isNotEmpty() } ?: firstEntryId

    /** Re-engage auto-follow when switching conversations or when the owner sends a new message. */
    fun shouldResetOnChange(
        previous: TranscriptConversationState,
        current: TranscriptConversationState,
    ): Boolean =
        current.conversationKey != previous.conversationKey ||
            current.lastUserEntryId != previous.lastUserEntryId

    fun overflowPx(
        lastVisibleOffset: Int,
        lastVisibleSize: Int,
        viewportEndOffset: Int,
        afterContentPadding: Int,
    ): Int = (lastVisibleOffset + lastVisibleSize + afterContentPadding - viewportEndOffset).coerceAtLeast(0)

    /** Finger dragging down (`availableY > 0`) scrolls upward toward older messages. */
    fun disablesOnPreScroll(userInput: Boolean, availableY: Float, canScrollBackward: Boolean): Boolean =
        userInput && availableY > 0f && canScrollBackward

    /** Consumed upward scroll (`consumedY > 0`) moved away from the bottom. */
    fun disablesOnPostScroll(userInput: Boolean, consumedY: Float): Boolean =
        userInput && consumedY > 0f

    /** Re-enable auto-follow once a user scroll settles at the bottom of the list. */
    fun shouldReenable(
        autoFollow: Boolean,
        userDragging: Boolean,
        isScrollInProgress: Boolean,
        tail: TranscriptTail,
    ): Boolean = !autoFollow && !userDragging && !isScrollInProgress && !tail.canScrollForward && tail.totalItems > 0

    /** How to reach the bottom of [tail] while auto-following. */
    fun scrollTarget(tail: TranscriptTail): TranscriptScrollTarget {
        if (tail.totalItems <= 0 || !tail.canScrollForward) return TranscriptScrollTarget.None
        val lastIndex = tail.totalItems - 1
        if (tail.lastVisibleIndex < lastIndex) return TranscriptScrollTarget.ToItem(lastIndex)
        val overflow = overflowPx(
            lastVisibleOffset = tail.lastVisibleOffset,
            lastVisibleSize = tail.lastVisibleSize,
            viewportEndOffset = tail.viewportEndOffset,
            afterContentPadding = tail.afterContentPadding,
        )
        return if (overflow > 0) TranscriptScrollTarget.ByPixels(overflow) else TranscriptScrollTarget.None
    }
}
