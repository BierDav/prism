// The overlay's recent chats, above its panel (or its card): every chat in
// use within the last day (ADR 0016), or longer while a T3 thread of it
// works or needs the owner, as a chip with its icon and one word (ChatLabeler),
// the newest at the right, where the right thumb is; older ones run off to
// the left and scroll. A tap opens a chat, also while it or another is
// still answering: each keeps running in its own session (AssistantSession),
// and its chip shimmers while it does. A tap on the chat shown closes it:
// the field then starts a new one (there is no New chat button). Held, a
// chip offers to hide the chat: its chip stays away until the chat is opened
// again (the history keeps it).
//
// - The chat shown is M3 Expressive's shape change: the chips are pills, the
//   one shown a rounded box; pressed, a chip is squarer still. Only the
//   corners move, on a spring; what is in the chip stays put.
// - A chat that comes while the strip shows grows out of the right side
//   (scaled up, sharpening, fading in) while the others glide aside; one
//   that finishes answering gives its icon a little bouncy pop.
// - Running: a wide soft band of full strength sweeps slowly over icon and
//   word together, the label at 60% elsewhere (S2 of the proposals); the
//   transcript's tool lines and "Thinking…" shimmer the same way
//   ([runningShimmer]).
// - Until its label comes, a chat is a skeleton (a dot and a bar) under the
//   same shimmer; the label then appears behind a soft edge moving left to
//   right whose front carries the shimmer's band, so the reveal runs
//   straight into the shimmer (G2).
// - A chat that watches something in the background (Waiter.kt) has a dot at
//   its chip's top end for as long as it does, and stays in the strip (as
//   `used` says), unless the owner hides it.

package at.quickme.prism.assistant

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.ripple
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import at.quickme.prism.R
import at.quickme.prism.assistant.core.ChatLabel
import at.quickme.prism.geminiChip
import at.quickme.prism.geminiPalette

/** A chat in the strip: its [label] (null until the model gave it), whether a turn is [running], when it began (Unix s). */
/** [project]: the T3 project of a chat that is a T3 thread in a project; its icon replaces the generated one. */
data class RecentChat(
    val id: String,
    val label: ChatLabel?,
    val running: Boolean,
    val createdAt: Long,
    val project: at.quickme.prism.shared.ProjectLook? = null,
    /** It watches something in the background: its chip has a dot. */
    val waiting: Boolean = false,
)

object RecentChats {
    /** How long a chat stays in the strip after it was last in use. */
    const val WINDOW_MS = 24 * 60 * 60 * 1000L

    /** The same over the lock screen, where anyone sees the strip. */
    const val LOCKED_WINDOW_MS = 15 * 60 * 1000L

    /**
     * The strip's chats from the conversations [live] on this phone and the
     * [stored] ones (every device's): those in use within [windowMs] (by
     * what was said, or as [used] says: opened, or through their threads),
     * the one [shown] and any still running, but none [hidden] (unless
     * shown), newest first by when they began (so chips don't move while a
     * chat answers). Times in Unix s.
     */
    fun pick(
        live: List<Live>,
        stored: List<Stored>,
        shown: String?,
        nowSeconds: Long,
        windowMs: Long = WINDOW_MS,
        used: (String) -> Long = { 0L },
        hidden: (String) -> Boolean = { false },
    ): List<Live> {
        val since = nowSeconds - windowMs / 1000
        val byId = LinkedHashMap<String, Live>()
        stored.forEach { byId[it.id] = Live(it.id, it.title, it.createdAt, it.updatedAt, false) }
        live.forEach { l ->
            val s = byId[l.id]
            byId[l.id] = if (s == null) l else l.copy(
                createdAt = minOf(l.createdAt, s.createdAt).takeIf { it > 0 } ?: maxOf(l.createdAt, s.createdAt),
                updatedAt = maxOf(l.updatedAt, s.updatedAt),
                request = l.request.ifEmpty { s.request },
            )
        }
        return byId.values
            .filter { it.id == shown || !hidden(it.id) && (it.running || maxOf(it.updatedAt, used(it.id)) >= since) }
            .sortedByDescending { it.createdAt }
    }

    /** A chat as the strip picks it: its [request] (first words, or the title), times in Unix s. */
    data class Live(val id: String, val request: String, val createdAt: Long, val updatedAt: Long, val running: Boolean)

    /** A stored conversation's row ([at.quickme.prism.shared.AssistantConversation]). */
    data class Stored(val id: String, val title: String, val createdAt: Long, val updatedAt: Long)
}

/** Material Symbols (Rounded) at weight 400, its ligatures turn an icon's name into its glyph. */
val MaterialSymbols = FontFamily(Font(R.font.material_symbols_rounded, FontWeight.Normal))

/**
 * The strip: [chats] newest first (the first at the right), [shown] the one
 * in the panel. [onOpen] is called with the chat tapped, also with the one
 * shown (which then closes), [onHide] with the one the owner hides.
 */
@Composable
fun RecentChatsStrip(
    chats: List<RecentChat>,
    shown: String?,
    onOpen: (String) -> Unit,
    onHide: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (chats.isEmpty()) return
    val list = rememberLazyListState()
    // The chats there when the strip came are there at once; later ones grow in.
    val first = remember { chats.map { it.id }.toSet() }
    LazyRow(
        state = list,
        reverseLayout = true,
        horizontalArrangement = Arrangement.spacedBy(ChipGap, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
        contentPadding = PaddingValues(horizontal = 4.dp),
        modifier = modifier
            .fillMaxWidth()
            // What scrolls off to the left fades there.
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                if (list.canScrollForward) {
                    val l = 32.dp.toPx()
                    drawRect(Brush.horizontalGradient(0f to Color.Black, 1f to Color.Transparent, startX = 0f, endX = l), size = Size(l, size.height), blendMode = BlendMode.DstOut)
                }
            },
    ) {
        items(chats, key = { it.id }) { chat ->
            var menu by remember { mutableStateOf(false) }
            Box(
                Modifier.animateItem(
                    fadeInSpec = null,
                    placementSpec = spring(0.78f, 380f, androidx.compose.ui.unit.IntOffset.VisibilityThreshold),
                    fadeOutSpec = tween(180),
                ),
            ) {
                ChatChip(chat, chat.id == shown, arrives = chat.id !in first, onClick = { onOpen(chat.id) }, onHold = { menu = true })
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Hide chat") }, onClick = { menu = false; onHide(chat.id) })
                }
            }
        }
    }
}

@Composable
private fun ChatChip(chat: RecentChat, selected: Boolean, arrives: Boolean, onClick: () -> Unit, onHold: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val fg = colors.onSurface
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    // Pill, rounded box when shown, squarer still while pressed; springing between.
    val radius by animateDpAsState(
        when {
            pressed -> PressedRadius
            selected -> SelectedRadius
            else -> ChipHeight / 2
        },
        ShapeSpring, label = "radius",
    )
    // Growing in from the + side, sharpening as it comes.
    val arrival = remember(chat.id) { Animatable(if (arrives) 0f else 1f) }
    LaunchedEffect(chat.id) { if (arrival.value < 1f) arrival.animateTo(1f, spring(0.62f, 260f)) }
    // Done answering: the icon pops.
    val pop = remember(chat.id) { Animatable(1f) }
    var wasRunning by remember(chat.id) { mutableStateOf(chat.running) }
    LaunchedEffect(chat.running) {
        if (wasRunning && !chat.running) {
            pop.snapTo(1f)
            pop.animateTo(1f, spring(0.35f, 380f), initialVelocity = 9f)
        }
        wasRunning = chat.running
    }
    val label = chat.label
    // A label there when the chip appears shows at once; one that comes later is revealed.
    val reveal = remember(chat.id) { Animatable(if (label != null) 1f else 0f) }
    LaunchedEffect(label != null) {
        if (label != null && reveal.value < 1f) reveal.animateTo(1f, tween(REVEAL_MS, easing = RevealEasing))
    }
    val sweep = if (chat.running) shimmerPhase() else null
    val shape = RoundedCornerShape(radius)
    val blur = with(androidx.compose.ui.platform.LocalDensity.current) { ArriveBlur.toPx() }
    val watches by animateFloatAsState(if (chat.waiting) 1f else 0f, spring(0.5f, 420f), label = "watches")
    Box(modifier) {
    Box(
        Modifier
            .graphicsLayer {
                val a = arrival.value
                val s = 0.55f + 0.45f * a
                scaleX = s
                scaleY = s
                alpha = a.coerceIn(0f, 1f)
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 0.5f)
                val b = (1f - a).coerceIn(0f, 1f) * blur
                renderEffect = if (b > 0.5f) androidx.compose.ui.graphics.BlurEffect(b, b, androidx.compose.ui.graphics.TileMode.Decal) else null
            }
            .height(ChipHeight)
            .clip(shape)
            .geminiChip(if (dark) Color.Black else Color.White, geminiPalette(), dark, radius)
            .combinedClickable(
                interactions, ripple(), role = Role.Button,
                onClickLabel = if (selected) "Close this chat" else "Open this chat",
                onLongClickLabel = "Hide this chat",
                onLongClick = onHold,
                onClick = onClick,
            )
            .semantics {
                contentDescription = buildString {
                    append(label?.word ?: "Unnamed chat")
                    if (chat.running) append(", answering")
                    if (chat.waiting) append(", watching something")
                }
                this.selected = selected
            }
            .animateContentSize(tween(380, easing = Emphasized)),
        contentAlignment = Alignment.CenterStart,
    ) {
        // The skeleton fades as the label comes in over it.
        if (reveal.value < 1f) {
            Row(
                Modifier
                    .clearAndSetSemantics {}
                    .padding(start = 12.dp, end = 14.dp)
                    .graphicsLayer { alpha = (1f - reveal.value * 3.5f).coerceIn(0f, 1f) }
                    .shimmer(sweep),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(18.dp).clip(CircleShape).background(fg.copy(alpha = 0.22f)))
                Spacer(Modifier.width(8.dp))
                Box(Modifier.width(44.dp).height(9.dp).clip(RoundedCornerShape(5.dp)).background(fg.copy(alpha = 0.22f)))
            }
        }
        if (label != null) {
            Row(
                Modifier
                    // The chip says what it is; the glyph's name isn't read out.
                    .clearAndSetSemantics {}
                    .padding(start = 11.dp, end = 14.dp)
                    .labelMask(reveal, sweep),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // The project's own icon in T3 where the chat has one, else the generated one.
                at.quickme.prism.ui.ProjectIconView(
                    chat.project,
                    Modifier.graphicsLayer { scaleX = pop.value; scaleY = pop.value },
                    size = 20.dp,
                ) {
                    ChatGlyph(label, fg, Modifier.graphicsLayer { scaleX = pop.value; scaleY = pop.value })
                }
                Spacer(Modifier.width(6.dp))
                Text(label.word, style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp), color = fg, maxLines = 1)
            }
        }
    }
    // Over the chip's rounded corner, not cut by it.
    if (watches > 0.01f) WatchDot(
        Modifier.align(Alignment.TopEnd).padding(1.dp).graphicsLayer { scaleX = watches; scaleY = watches; alpha = (watches * arrival.value).coerceIn(0f, 1f) },
        ring = if (dark) Color.Black else Color.White,
    )
    }
}

/** A chat's generated icon ([ChatLabeler]): its Material Symbols glyph at [size]. */
@Composable
fun ChatGlyph(label: ChatLabel, color: Color, modifier: Modifier = Modifier, size: androidx.compose.ui.unit.TextUnit = 20.sp) {
    Text(
        label.icon,
        style = TextStyle(fontFamily = MaterialSymbols, fontSize = size, lineHeight = size, letterSpacing = 0.sp),
        color = color,
        maxLines = 1,
        modifier = modifier,
    )
}

/**
 * The running shimmer (S2) over what this draws while [on]: the strip's
 * answering chats, and in the transcript a tool at work and "Thinking…".
 */
@Composable
fun Modifier.runningShimmer(on: Boolean = true): Modifier = if (!on) this else shimmer(shimmerPhase())

/** The running shimmer's position, 0 to 1, once every [SHIMMER_MS], eased in and out. */
@Composable
private fun shimmerPhase(): State<Float> =
    rememberInfiniteTransition(label = "shimmer").animateFloat(
        0f, 1f, infiniteRepeatable(tween(SHIMMER_MS, easing = SineInOut), RepeatMode.Restart), label = "sweep",
    )

/**
 * The running shimmer over what this draws, as a mask: [ShimmerBase] strength
 * everywhere and a wide band of full strength at the [sweep]'s position.
 * Without a sweep, what it draws as it is.
 */
private fun Modifier.shimmer(sweep: State<Float>?): Modifier =
    if (sweep == null) this else graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val band = ShimmerBand.toPx()
        val x = -band + sweep.value * (size.width + band)
        drawRect(
            Brush.horizontalGradient(
                0f to Color.Black.copy(alpha = ShimmerBase),
                0.5f to Color.Black,
                1f to Color.Black.copy(alpha = ShimmerBase),
                startX = x, endX = x + band,
            ),
            blendMode = BlendMode.DstIn,
        )
    }

/**
 * The label's mask: while [reveal] runs, what is left of a soft edge
 * moving right shows at the shimmer's strength with the band at the edge,
 * nothing right of it; then the running [sweep], or the label as it is.
 */
private fun Modifier.labelMask(reveal: Animatable<Float, *>, sweep: State<Float>?): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val r = reveal.value
        val band = ShimmerBand.toPx() * 0.55f
        val edge = RevealEdge.toPx()
        when {
            r < 1f -> {
                val front = r * (size.width + edge + band)
                // Behind the band at the shimmer's strength; a chat that isn't
                // answering comes up to full strength as the edge leaves.
                val behind = if (sweep != null) ShimmerBase else ShimmerBase + (1f - ShimmerBase) * ((r - 0.6f) / 0.4f).coerceIn(0f, 1f)
                drawRect(
                    Brush.horizontalGradient(
                        0f to Color.Black.copy(alpha = behind),
                        0.55f to Color.Black,
                        0.75f to Color.Black,
                        1f to Color.Transparent,
                        startX = front - edge - band, endX = front,
                    ),
                    blendMode = BlendMode.DstIn,
                )
            }
            sweep != null -> {
                val wide = ShimmerBand.toPx()
                val x = -wide + sweep.value * (size.width + wide)
                drawRect(
                    Brush.horizontalGradient(
                        0f to Color.Black.copy(alpha = ShimmerBase),
                        0.5f to Color.Black,
                        1f to Color.Black.copy(alpha = ShimmerBase),
                        startX = x, endX = x + wide,
                    ),
                    blendMode = BlendMode.DstIn,
                )
            }
        }
    }

private val ChipHeight = 40.dp
/** The chat shown: a rounded box among pills (M3 Expressive's selected shape). */
private val SelectedRadius = 12.dp
/** Pressed: squarer still, springing back. */
private val PressedRadius = 9.dp
private val ShapeSpring = spring<androidx.compose.ui.unit.Dp>(0.55f, 520f, androidx.compose.ui.unit.Dp.VisibilityThreshold)
private val ArriveBlur = 8.dp
private val ChipGap = 6.dp
/** S2: the label's strength outside the band, the band's width, one sweep. */
private const val ShimmerBase = 0.6f
private val ShimmerBand = 170.dp
private const val SHIMMER_MS = 3800
/** G2: the reveal's length and the soft edge's width. */
private const val REVEAL_MS = 900
private val RevealEdge = 60.dp
private val RevealEasing = CubicBezierEasing(0.4f, 0f, 0.2f, 1f)
private val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)
private val SineInOut = androidx.compose.animation.core.Easing { t -> (0.5f - 0.5f * kotlin.math.cos(Math.PI * t)).toFloat() }
