// A turn's tools in the transcript, folded into one row (TranscriptRows): a
// single live line while the turn works ("Thinking…", then what runs now,
// shimmering as an answering chat's chip does), which becomes "Worked 4s ·
// Flashlight, Weather" once the answer came; tapped, it opens to the tools'
// lines. Each change of the line rolls: what it said rises and blurs away
// while the new words rise in one after another, sharpening as they land,
// and the line's width follows on a spring.

package at.quickme.prism.assistant

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.ui.unit.IntOffset
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import kotlinx.coroutines.delay
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.drawBehind
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.TranscriptRows

/** What the fold's line says: an icon (a Material Symbols name) and words; [live] while the turn works. */
private data class Status(val icon: String, val text: String, val live: Boolean)

/** The fold of [w]: its live line or its summary, and the tools' lines when opened. */
@Composable
fun WorkRow(w: TranscriptRows.Work, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    var open by rememberSaveable(w.key) { mutableStateOf(false) }
    val target = if (w.live) {
        val now = w.now
        Status(now?.let { Tools.symbol(it.tool) } ?: THINKING_ICON, now?.label ?: THINKING, live = true)
    } else Status(FOLD_ICON, TranscriptRows.title(w), live = false)
    // A tool's line stays a moment before "Thinking…" takes it: the next tool
    // often follows at once, and the line would roll away and back.
    var status by remember(w.key) { mutableStateOf(target) }
    LaunchedEffect(target) {
        if (target.live && target.text == THINKING && status.live && status.text != THINKING) delay(THINKING_AFTER_MS)
        status = target
    }
    val canOpen = w.lines.isNotEmpty()
    // The chevron turns down as the fold opens.
    val turn by animateFloatAsState(if (open && !w.live) 90f else 0f, spring(0.7f, Spring.StiffnessMediumLow), label = "chevron")
    Column(modifier.fillMaxWidth()) {
        Box(
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = canOpen, role = Role.Button, onClickLabel = if (open) "Hide the steps" else "Show the steps") { open = !open }
                .semantics {
                    contentDescription = status.text
                    if (canOpen) stateDescription = if (open) "Steps shown" else "Steps hidden"
                }
                .heightIn(min = 28.dp)
                .padding(end = 4.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            RollingLine(status, turn, Modifier.clearAndSetSemantics {})
        }
        AnimatedVisibility(
            visible = open && canOpen,
            enter = expandVertically(spring(0.9f, Spring.StiffnessMediumLow), expandFrom = Alignment.Top) + fadeIn(tween(260, 60)),
            exit = shrinkVertically(spring(1f, Spring.StiffnessMedium), shrinkTowards = Alignment.Top) + fadeOut(tween(140)),
        ) {
            Column(
                Modifier.padding(start = 9.dp, top = 2.dp).fadingRule(colors.outlineVariant).padding(start = 15.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                for ((i, line) in w.lines.withIndex()) {
                    Row(
                        Modifier
                            // The steps cascade in, one after another.
                            .animateEnterExit(
                                enter = fadeIn(tween(240, 50 + i * CASCADE_MS)) +
                                    slideInVertically(spring(0.8f, 380f, IntOffset.VisibilityThreshold)) { -it / 2 },
                                exit = fadeOut(tween(120)),
                            )
                            .heightIn(min = 26.dp).runningShimmer(line.running),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Symbol(Tools.symbol(line.tool), colors.onSurfaceVariant)
                        Text(
                            line.label, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 10.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * [status] as one line, its changes rolled: the old words leave upwards,
 * blurring and fading, a few ms apart; the new ones rise from below one
 * after another, sharpening as they land. The width follows on a spring.
 * While [Status.live] it shimmers. [turn] turns the icon (the chevron, open).
 */
@Composable
private fun RollingLine(status: Status, turn: Float, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val rise = with(density) { RISE.toPx() }
    val blur = with(density) { BLUR.toPx() }
    AnimatedContent(
        targetState = status,
        // Each word animates itself (below); the outgoing line stays until its words are gone.
        transitionSpec = {
            EnterTransition.None togetherWith ExitTransition.KeepUntilTransitionsFinished using
                SizeTransform(clip = false) { _, _ -> spring(0.82f, 320f) }
        },
        contentAlignment = Alignment.CenterStart,
        label = "work line",
        modifier = modifier.runningShimmer(status.live),
    ) { s ->
        val pieces = remember(s) { pieces(s.text) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            for (i in 0..pieces.size) {
                // -1 below (coming), 0 in place, 1 above (gone).
                val at by transition.animateFloat(
                    transitionSpec = {
                        if (targetState == EnterExitState.Visible) tween(ENTER_MS, delayMillis = ENTER_DELAY + i * STAGGER_IN, easing = Settle)
                        else tween(EXIT_MS, delayMillis = i * STAGGER_OUT, easing = Leave)
                    },
                    label = "piece $i",
                ) { state ->
                    when (state) {
                        EnterExitState.PreEnter -> -1f
                        EnterExitState.Visible -> 0f
                        EnterExitState.PostExit -> 1f
                    }
                }
                val piece = Modifier.graphicsLayer {
                    val away = kotlin.math.abs(at)
                    translationY = -at * rise
                    alpha = (1f - away * 1.15f).coerceIn(0f, 1f)
                    val b = away * blur
                    renderEffect = if (b > 0.5f) BlurEffect(b, b, TileMode.Decal) else null
                    // The icon also turns a little as it rolls in.
                    if (i == 0) rotationZ = turn - at * 30f
                }
                if (i == 0) Symbol(s.icon, colors.onSurfaceVariant, piece)
                else Text(
                    pieces[i - 1], style = LineStyle(), color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = piece.padding(start = if (i == 1) 10.dp else WordGap),
                )
            }
        }
    }
}

/** The words of [text] to roll one by one; a long line rolls as one. */
private fun pieces(text: String): List<String> =
    if (text.length > WORDS_UP_TO) listOf(text) else text.split(' ').filter { it.isNotEmpty() }

@Composable
private fun LineStyle(): TextStyle = MaterialTheme.typography.labelLarge

@Composable
private fun Symbol(name: String, tint: Color, modifier: Modifier = Modifier) {
    Text(
        name, fontFamily = MaterialSymbols, fontSize = 18.sp, lineHeight = 18.sp, letterSpacing = 0.sp, color = tint,
        modifier = modifier.width(18.dp),
    )
}

/** A thin rule along the start of the opened steps, fading out at both ends. */
private fun Modifier.fadingRule(color: Color): Modifier = drawBehind {
    val w = 1.5.dp.toPx()
    drawRect(
        androidx.compose.ui.graphics.Brush.verticalGradient(
            0f to Color.Transparent, 0.15f to color, 0.85f to color, 1f to Color.Transparent,
        ),
        size = androidx.compose.ui.geometry.Size(w, size.height),
    )
}

private const val THINKING_ICON = "psychology"
private const val THINKING = "Thinking…"
private const val THINKING_AFTER_MS = 600L
private const val CASCADE_MS = 40
private const val FOLD_ICON = "chevron_right"

/** A space between words, as labelLarge sets one. */
private val WordGap = 4.dp

/** How far a word travels, and how blurred it is, away from its place. */
private val RISE = 9.dp
private val BLUR = 7.dp

private const val ENTER_MS = 560
private const val ENTER_DELAY = 90
private const val STAGGER_IN = 45
private const val EXIT_MS = 240
private const val STAGGER_OUT = 22

/** Lines longer than this roll in as a whole, ellipsized. */
private const val WORDS_UP_TO = 36

/** M3's emphasized decelerate (landing) and accelerate (leaving). */
private val Settle = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
private val Leave = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
