// The assistant's conversation above the composer, in Gemini's look: its
// answer panel (GeminiPlate.kt's chip, black or white) with Gemini's controls
// above it (the last chat, New chat), the owner's words at the right in
// Gemini's user bubble, the answers as simple
// Markdown, a line per tool while it runs, and a card per tool result as
// Gemini's action cards render them (the Google app's robin action cards:
// 16 dp padding, a header with the app's icon and name, a "x • y" subtitle,
// the content, a borderless button). Every card is an A2UI surface (the
// tools' cards and what the model composes with show_ui), drawn by Google's
// renderer with Prism's catalog (a2ui/), one renderer per screen
// (SurfaceHost); what the owner does on a surface goes to [onAction]
// (AssistantSession.act): the phone handles a card's own buttons, anything
// else is the next turn.

package at.quickme.prism.assistant

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.gestures.draggable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DateRange
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.CompositionLocalProvider
import at.quickme.prism.assistant.a2ui.A2uiSurface
import at.quickme.prism.assistant.a2ui.CardView
import at.quickme.prism.assistant.a2ui.LocalCardsAct
import at.quickme.prism.assistant.a2ui.LocalNow
import at.quickme.prism.assistant.a2ui.SurfaceHost
import at.quickme.prism.assistant.a2ui.rememberSurfaceHost
import at.quickme.prism.assistant.core.UiAction
import at.quickme.prism.assistant.core.AgentsCard
import at.quickme.prism.assistant.core.AlarmCard
import at.quickme.prism.assistant.core.CallCard
import at.quickme.prism.assistant.core.Card
import at.quickme.prism.assistant.core.ClockTime
import at.quickme.prism.assistant.core.ContactsCard
import at.quickme.prism.assistant.core.Entry
import at.quickme.prism.assistant.core.EventsCard
import at.quickme.prism.assistant.core.HandoffCard
import at.quickme.prism.assistant.core.Markdown
import at.quickme.prism.assistant.core.MessageCard
import at.quickme.prism.assistant.core.ScreenshotCard
import at.quickme.prism.assistant.core.SettingCard
import at.quickme.prism.assistant.core.ThreadCard
import at.quickme.prism.assistant.core.ThreadListCard
import at.quickme.prism.assistant.core.TimerCard
import at.quickme.prism.assistant.core.Toggles
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.assistant.core.TranscriptRows
import at.quickme.prism.assistant.core.Weather
import at.quickme.prism.assistant.core.WeatherCard
import at.quickme.prism.geminiChip
import at.quickme.prism.geminiPalette
import at.quickme.prism.ui.PrismIcons
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The conversation above the overlay's card, as Gemini's floaty answer page
 * (the Google app's floaty2_response_page_v4): no header, but Gemini's
 * controls above the panel at its end ([AssistControls]: the last chat and
 * New chat, in the look of Gemini's chips); then [banner] (Gemini's
 * snackbar, 12 dp above the panel); the panel itself in Gemini's chip look
 * with 28 dp corners, 24 dp above the first line and 16 dp at its sides, its
 * edges fading over 48 dp where it scrolls, as tall as the screen allows and
 * growing as the answer does. [transcript] grows while [running]; [agent] is
 * the thread the chat was handed to, shown at its hand-off as [thread] says
 * (the overlay: its status only). [onAction] handles what the
 * owner did on a surface (entry, A2UI action) and says why it couldn't;
 * without it the cards only show.
 */
@Composable
fun AssistantTranscript(
    transcript: Transcript,
    running: Boolean,
    agent: FollowedAgent?,
    onNew: () -> Unit,
    onAction: (suspend (String, UiAction) -> String?)?,
    modifier: Modifier = Modifier,
    /** The time timers count from; the clock in the app, fixed in previews. */
    now: (() -> Long)? = null,
    /** The title of the chat before this one, offered as a chip; null: none. */
    lastChat: String? = null,
    onLastChat: () -> Unit = {},
    /** Between the controls and the panel: Gemini's snackbar. */
    banner: @Composable () -> Unit = {},
    /** The panel's and the last chat's chip's parts in the overlay's shared transition (the panel and a chip are one container). */
    panelMorph: Morph = Morph.None,
    lastChatMorph: Morph = Morph.None,
    /** On New chat, which has no counterpart. */
    newChatModifier: Modifier = Modifier,
    /** On the panel as it is drawn (its container's bounds as they move). */
    panelModifier: Modifier = Modifier,
    /** The conversation's renderer (AssistantSession.surfaces), shared with its other screens; one of its own without. */
    host: SurfaceHost? = null,
    /** In place of the last chat's chip and New chat: the overlay's recent-chats strip. */
    controls: (@Composable () -> Unit)? = null,
    /** How the thread the chat was handed to shows: the overlay shows its status only. */
    thread: ThreadShown = ThreadShown.STATUS,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val entries = transcript.entries
    // At its end from the first frame (a panel that appears at once shows
    // no jump from its top): a list scrolled past its end stops at it.
    val list = rememberLazyListState(entries.size, 100_000)
    val surfaces = rememberSurfaceHost(entries, onAction, host)
    val seen = rememberSeenRows(transcript, running)
    LaunchedEffect(entries.size, (entries.lastOrNull() as? Entry.Answer)?.text?.length, running, agent?.progress) {
        if (entries.isEmpty()) return@LaunchedEffect
        // To the end of the last item, also once the panel has grown to fit
        // what was added (animateContentSize): a list scrolled past its end
        // stops at it.
        repeat(2) {
            list.scrollToItem((list.layoutInfo.totalItemsCount - 1).coerceAtLeast(0), 100_000)
            delay(400)
        }
    }
    Column(modifier) {
        if (controls != null) controls() else AssistControls(
            lastChat = lastChat, onLastChat = onLastChat, onNew = onNew, newEnabled = !running,
            lastChatMorph = lastChatMorph, newChatModifier = newChatModifier,
        )
        banner()
        Box(
            Modifier
                .fillMaxWidth()
                // 12 dp to the card, with the composer's 4.
                .padding(bottom = 8.dp)
                .animateContentSize(tween(350, easing = PanelEasing))
                .then(panelMorph.container)
                .then(panelModifier)
                .clip(RoundedCornerShape(PanelRadius)),
        ) {
            Box(Modifier.matchParentSize().then(panelMorph.background).geminiChip(if (dark) Color.Black else Color.White, geminiPalette(), dark, PanelRadius))
            // Android's stretch overscroll, also on an answer that fits the
            // panel: Compose only stretches a list that can scroll, so a drag
            // on one that can't goes to the same effect here.
            val overscroll = androidx.compose.foundation.rememberOverscrollEffect()
            val fits = !list.canScrollForward && !list.canScrollBackward
            val stretch = androidx.compose.foundation.gestures.rememberDraggableState { dy ->
                overscroll?.applyToScroll(Offset(0f, dy), androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput) { Offset.Zero }
            }
            LazyColumn(
                state = list,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                userScrollEnabled = !fits,
                overscrollEffect = overscroll,
                modifier = Modifier.fillMaxWidth().then(panelMorph.content).fadingEdges(list, 48.dp).draggable(
                    stretch, androidx.compose.foundation.gestures.Orientation.Vertical,
                    enabled = fits && overscroll != null,
                    onDragStopped = { velocity ->
                        overscroll?.applyToFling(androidx.compose.ui.unit.Velocity(0f, velocity)) { androidx.compose.ui.unit.Velocity.Zero }
                    },
                ),
            ) {
                transcriptItems(transcript, running, surfaces, agent, now, seen, thread)
            }
        }
    }
}

/** Between the controls' chips, and from them to what follows. */
private val ChipGap = 8.dp

/** Gemini's panel corners (floaty_response_background). */
private val PanelRadius = 28.dp

/** Gemini's grow-in-out: the panel follows its content on M3's emphasized decelerate. */
private val PanelEasing = androidx.compose.animation.core.CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)

/**
 * Android's fading edges as Gemini's panel has them (requiresFadingEdge,
 * 48 dp): what scrolls out fades towards the edge it leaves by.
 */
private fun Modifier.fadingEdges(list: androidx.compose.foundation.lazy.LazyListState, length: Dp): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val l = length.toPx().coerceAtMost(size.height / 2)
        if (list.canScrollBackward) drawRect(
            Brush.verticalGradient(0f to Color.Black, 1f to Color.Transparent, startY = 0f, endY = l),
            size = Size(size.width, l), blendMode = BlendMode.DstOut,
        )
        if (list.canScrollForward) drawRect(
            Brush.verticalGradient(0f to Color.Transparent, 1f to Color.Black, startY = size.height - l, endY = size.height),
            topLeft = Offset(0f, size.height - l), size = Size(size.width, l), blendMode = BlendMode.DstOut,
        )
    }

/**
 * Gemini's controls above its panel (and above the card while nothing is
 * asked yet), at the end, 4 dp above what follows, each chip's 4 dp inset
 * outside the panel's edge: the chat before this one ([lastChat], its title)
 * and, to its right, New chat ([onNew]; none without it).
 */
@Composable
fun AssistControls(
    lastChat: String?,
    onLastChat: () -> Unit,
    onNew: (() -> Unit)?,
    newEnabled: Boolean = true,
    modifier: Modifier = Modifier,
    /** The last chat's chip's parts in the overlay's shared transition; on New chat's. */
    lastChatMorph: Morph = Morph.None,
    newChatModifier: Modifier = Modifier,
) {
    if (lastChat == null && onNew == null) return
    Row(
        // Its chips sit [ChipGap] apart, and as far above what follows (the
        // panel; 12 dp above the card, with the composer's 4, as Gemini's).
        modifier.fillMaxWidth().padding(bottom = ChipGap),
        horizontalArrangement = Arrangement.spacedBy(ChipGap, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (lastChat != null) ControlChip(
            PrismIcons.Chat, lastChat.ifEmpty { "Last chat" }, onLastChat, enabled = true,
            description = "Back to the last chat: ${lastChat.ifEmpty { "untitled" }}",
            modifier = Modifier.weight(1f, fill = false),
            morph = lastChatMorph,
        )
        if (onNew != null) ControlChip(Icons.Rounded.Add, "New chat", onNew, enabled = newEnabled, modifier = newChatModifier)
    }
}

/**
 * Gemini's suggestion chip ("What can Gemini do", above its card): a pill in
 * black (white in the light) with the primary colour glowing along its inner
 * edge (GeminiPlate.kt's chip shader), 48 dp tall, a 20 dp icon 16 dp in,
 * 8 dp to the label (16 sp) and 16 dp after it (measured on the owner's Pixel).
 */
@Composable
private fun ControlChip(
    icon: ImageVector, label: String, onClick: () -> Unit, enabled: Boolean,
    modifier: Modifier = Modifier, description: String? = null,
    /** Its parts in a shared transition. */
    morph: Morph = Morph.None,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val tint = colors.onSurface.copy(alpha = if (enabled) 1f else 0.38f)
    // The ripple fills the pill exactly. It is drawn with the background,
    // not on the container: as the chip grows into its panel (one container)
    // it goes with the chip's background, rather than greying the panel.
    val interactions = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .then(morph.container)
                .height(ChipHeight)
                .clip(ChipShape)
                .clickable(
                    interactionSource = interactions, indication = null,
                    enabled = enabled, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick,
                )
                .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier),
        ) {
            // Fully round: the shader takes the smaller of its radius and half the height.
            Box(
                Modifier.matchParentSize().then(morph.background)
                    .geminiChip(if (dark) Color.Black else Color.White, geminiPalette(), dark, PanelRadius)
                    .indication(interactions, androidx.compose.material3.ripple()),
            )
            Row(
                Modifier.then(morph.content).fillMaxHeight().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(icon, null, Modifier.size(20.dp), tint = tint)
                Text(
                    label, style = MaterialTheme.typography.bodyLarge, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
    }
}

/** Gemini's chip's height. */
private val ChipHeight = 48.dp

/** A chip's corners: round at its 48 dp, and the panel's 28 dp once it grows (they share a container). */
private val ChipShape = RoundedCornerShape(28.dp)

/**
 * The parts of a container in a shared transition: the [container] (its
 * bounds, shared), its [background] (it stays while the container morphs)
 * and its [content] (which crossfades with the other end's).
 */
class Morph(val container: Modifier = Modifier, val background: Modifier = Modifier, val content: Modifier = Modifier) {
    companion object {
        val None = Morph()
    }
}

/**
 * [transcript] as the overlay and the history screen show it
 * (TranscriptRows): each entry, and a turn's tools folded into one row,
 * live while [running]. Surfaces are drawn by [host]. [agent] is the thread
 * the chat was handed to: its hand-off's card gives way to the thread as
 * [thread] says (ThreadView.kt), its rows going on with the transcript's.
 */
fun androidx.compose.foundation.lazy.LazyListScope.transcriptItems(
    transcript: Transcript,
    running: Boolean,
    host: SurfaceHost,
    agent: FollowedAgent?,
    now: (() -> Long)? = null,
    /** The rows already shown ([rememberSeenRows]): those not in it yet arrive animated (Entrances.kt). */
    seen: MutableSet<String>? = null,
    thread: ThreadShown = ThreadShown.ROWS,
) {
    val rows = TranscriptRows.of(transcript.entries, running)
    // The speaker under each turn's last answer, once the turn is done.
    val spoken = transcript.spokenAnswers(running)
    fun rowItems(part: List<TranscriptRows.Row>) = items(part, key = { it.key }) { row ->
        val fresh = remember(row.key) { seen?.add(row.key) == true }
        val arrives = Modifier.animateItem().entrance(fresh, entranceOf(row))
        when (row) {
            is TranscriptRows.One -> Column(arrives) {
                TranscriptEntry(row.entry, host, now)
                spoken[row.entry.id]?.let { AnswerSpeaker(row.entry.id, it) }
            }
            is TranscriptRows.Work -> WorkRow(row, arrives)
        }
    }
    // The hand-off's row: its card (one of its own) gives way to the thread;
    // a turn whose model started it (its tools folded) has the thread after
    // the rest of that turn (its answer), before the owner's next words.
    val at = agent?.entryId?.let { id ->
        rows.indexOfFirst { r -> r is TranscriptRows.One && r.entry.id == id || r is TranscriptRows.Work && r.lines.any { it.id == id } }
    } ?: -1
    if (agent == null || at < 0) {
        rowItems(rows)
        return
    }
    if (rows[at] is TranscriptRows.One) {
        rowItems(rows.subList(0, at))
        threadItems(agent, thread, now, seen)
        rowItems(rows.subList(at + 1, rows.size))
    } else {
        val end = (at + 1 until rows.size).firstOrNull { val r = rows[it]; r is TranscriptRows.One && r.entry is Entry.User } ?: rows.size
        rowItems(rows.subList(0, end))
        threadItems(agent, thread, now, seen)
        rowItems(rows.subList(end, rows.size))
    }
}

/** The rows [transcript] shows now, which are there at once; later ones arrive animated. */
@Composable
fun rememberSeenRows(transcript: Transcript, running: Boolean): MutableSet<String> =
    remember { TranscriptRows.of(transcript.entries, running).map { it.key }.toHashSet() }

private fun entranceOf(row: TranscriptRows.Row): Entrance = when (row) {
    is TranscriptRows.Work -> Entrance.RISE
    is TranscriptRows.One -> when (val e = row.entry) {
        is Entry.User -> Entrance.BUBBLE
        is Entry.Ui, is Entry.Shown -> Entrance.CARD
        is Entry.Problem -> Entrance.SHAKE
        is Entry.Step -> if (e.failed) Entrance.SHAKE else Entrance.RISE
        is Entry.Answer -> Entrance.RISE
    }
}

/**
 * One entry of a transcript, as the overlay and the history screen show it,
 * its surface drawn by [host]. A tool's hidden card shows only where the
 * model put it.
 */
@Composable
fun TranscriptEntry(
    e: Entry,
    host: SurfaceHost,
    now: (() -> Long)? = null,
) {
    when (e) {
        is Entry.User -> UserLine(e)
        is Entry.Answer -> MarkdownText(e.text)
        is Entry.Step -> StepLine(e)
        is Entry.Problem -> ProblemLine(e.text)
        is Entry.Ui -> if (!e.hidden) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (e.tool == Tools.ESCALATE_T3 && e.trusted) {
                Text(
                    Transcript.TRANSFER_NOTE,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
            CompositionLocalProvider(LocalNow provides now) {
                A2uiSurface(host, e.surface.surfaceId)
            }
        }
        // Transcripts are migrated when read (Transcript.migrated); a stray old card still shows.
        is Entry.Shown -> CompositionLocalProvider(LocalNow provides now, LocalCardsAct provides false) {
            CardView(e.card) { _, _ -> }
        }
    }
}

/**
 * Gemini's speaker under a turn's answer, at its end: reads [text] (the
 * turn's answers, Transcript.spokenAnswers) aloud, or stops it while it
 * plays; a spinner while its first sentence is made.
 */
@Composable
fun AnswerSpeaker(key: String, text: String) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val colors = MaterialTheme.colorScheme
    val playing = at.quickme.prism.Speaker.current == key
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
        androidx.compose.material3.IconButton(
            onClick = { at.quickme.prism.Speaker.toggle(context, key, text) },
            modifier = Modifier.size(40.dp).semantics { contentDescription = if (playing) "Stop reading aloud" else "Read aloud" },
        ) {
            when {
                playing && at.quickme.prism.Speaker.preparing ->
                    androidx.compose.material3.CircularProgressIndicator(Modifier.size(18.dp), color = colors.onSurfaceVariant, strokeWidth = 2.dp)
                playing -> Icon(PrismIcons.StopSpeaking, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                else -> Icon(PrismIcons.Speaker, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
            }
        }
    }
}

/**
 * What the owner said, at the right, with what they attached: Gemini's user
 * bubble (user_bubble_layout_v5), the highest-but-one surface container with
 * 24 dp corners but 4 dp at the top end, 12 dp above and below the text, at
 * least 42 dp from the start.
 */
@Composable
internal fun UserLine(e: Entry.User) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(start = 42.dp, top = 4.dp, bottom = 4.dp), horizontalAlignment = Alignment.End) {
        if (e.attachments.isNotEmpty()) {
            Text(
                e.attachments.joinToString(", "),
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(bottom = 4.dp).background(colors.surfaceContainerHigh, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
        Text(
            e.text,
            style = MaterialTheme.typography.bodyLarge,
            color = colors.onSurface,
            modifier = Modifier
                .background(colors.surfaceContainerHigh, RoundedCornerShape(topStart = 24.dp, topEnd = 4.dp, bottomEnd = 24.dp, bottomStart = 24.dp))
                .padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

@Composable
internal fun StepLine(e: Entry.Step) {
    val colors = MaterialTheme.colorScheme
    val tint = if (e.failed) colors.error else colors.onSurfaceVariant
    Column(Modifier.fillMaxWidth().semantics { contentDescription = e.label }) {
        // At work, its icon and label shimmer as one, as an answering chat's chip does.
        if (e.running) Row(Modifier.runningShimmer(), verticalAlignment = Alignment.CenterVertically) {
            Icon(toolIcon(e.tool), null, Modifier.size(16.dp), tint = tint)
            Text(
                e.label, style = MaterialTheme.typography.labelLarge, color = tint,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 10.dp),
            )
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (e.failed) Icons.Rounded.Warning else toolIcon(e.tool), null, Modifier.size(16.dp), tint = tint)
            Text(
                e.label, style = MaterialTheme.typography.labelLarge, color = tint,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 10.dp),
            )
            if (!e.failed) Icon(Icons.Rounded.Check, null, Modifier.size(16.dp), tint = colors.primary)
        }
        if (e.failed && e.detail.isNotBlank()) {
            Text(e.detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 26.dp, top = 2.dp))
        }
    }
}

@Composable
private fun ProblemLine(text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Icon(Icons.Rounded.Warning, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 8.dp))
    }
}


// --- Markdown ---

/** The assistant's Markdown (Markdown.kt), styled; links name their site. */
@Composable
fun MarkdownText(text: String, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val blocks = remember(text) { Markdown.parse(text) }
    SelectionContainer(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (b in blocks) when (b) {
                is Markdown.Block.Paragraph -> Text(spans(b.spans, colors.primary, colors.surfaceContainerHigh), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
                is Markdown.Block.Heading -> Text(
                    spans(b.spans, colors.primary, colors.surfaceContainerHigh),
                    style = if (b.level <= 2) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
                    color = colors.onSurface,
                )
                is Markdown.Block.Item -> Row(Modifier.padding(start = (b.depth * 16).dp)) {
                    Text(b.marker, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant, modifier = Modifier.width(22.dp))
                    Text(spans(b.spans, colors.primary, colors.surfaceContainerHigh), style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
                }
                is Markdown.Block.Code -> Text(
                    b.text,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    color = colors.onSurface,
                    modifier = Modifier.fillMaxWidth().background(colors.surfaceContainerHigh, RoundedCornerShape(12.dp)).padding(12.dp),
                )
            }
        }
    }
}

private fun spans(spans: List<Markdown.Span>, link: Color, codeBackground: Color): AnnotatedString = buildAnnotatedString {
    for (s in spans) {
        val style = SpanStyle(
            fontWeight = if (s.bold) FontWeight.SemiBold else null,
            fontStyle = if (s.italic) FontStyle.Italic else null,
            fontFamily = if (s.code) FontFamily.Monospace else null,
            background = if (s.code) codeBackground else Color.Unspecified,
        )
        val target = s.link
        if (target != null) {
            withLink(LinkAnnotation.Url(target, TextLinkStyles(SpanStyle(color = link, textDecoration = TextDecoration.Underline)))) {
                withStyle(style) { append(s.text) }
            }
            val host = runCatching { java.net.URI(target).host }.getOrNull()
            if (host != null && !s.text.contains(host)) withStyle(SpanStyle(color = link.copy(alpha = 0.7f))) { append(" ($host)") }
        } else withStyle(style) { append(s.text) }
    }
}

private fun toolIcon(tool: String): ImageVector = when (tool) {
    Tools.WEATHER -> Icons.Rounded.LocationOn
    Tools.CALL, Tools.CALL_HISTORY -> Icons.Rounded.Call
    Tools.FIND_CONTACTS, Tools.CONTACT_SAVE -> Icons.Rounded.Person
    Tools.SEND_SMS, Tools.READ_SMS, Tools.MATRIX_ROOMS, Tools.MATRIX_READ, Tools.MATRIX_SEND, Tools.MATRIX_EDIT,
    Tools.MAIL_ACCOUNTS, Tools.MAIL_LIST, Tools.MAIL_READ, Tools.MAIL_SEND -> Icons.Rounded.Email
    Tools.ALARM -> Icons.Rounded.Notifications
    Tools.TIMER -> PrismIcons.Clock
    Tools.CALENDAR -> Icons.Rounded.DateRange
    Tools.MEDIA -> Icons.Rounded.PlayArrow
    Tools.START_T3, Tools.LIST_T3, Tools.SEND_T3, Tools.T3_PROJECTS, Tools.T3_PROFILES -> Icons.Rounded.Build
    // A T3 thread's steps (ThreadLines.entries), by T3's item type.
    "command_execution" -> PrismIcons.Terminal
    "file_change" -> Icons.Rounded.Edit
    "t3", "plan", "todo_list" -> PrismIcons.Sparkle
    else -> when {
        tool.contains("search") -> Icons.Rounded.Search
        tool.endsWith("tool_call") -> Icons.Rounded.Build
        else -> Icons.Rounded.Settings
    }
}

