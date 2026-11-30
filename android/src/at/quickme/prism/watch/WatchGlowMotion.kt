// How Gemini on Wear OS moves its glow from one phase to the next
// (com.google.android.wearable.assistant 1.41.323.1017526171): the listening
// screen qlp picks a timeline per phase (its enum qlj) and feeds it to the
// glow (WatchGlow.kt) and to the screen's content.
//
// - Invoke (ENTERING_WELCOME, pur.F + qlt, 900 ms): the glow grows out of the
//   bottom edge, wider before taller, and fades in after 200 ms with the
//   scrim under it; the screen's content fades in and rises 7.4 % of the screen's height.
// - Listening and thinking aren't timelines: the mic state does them
//   (WatchGlow's waves, processing band).
// - Answer (TRANSITIONING into the response, pur.v + qlx, 500 ms): the glow
//   swells to fill the screen while it fades out; the answer fades in and
//   rises 5.5 % of the screen's height after 300 ms.
// - FadeToBlack (TRANSITIONING to anything else, qmi): the glow turns black
//   over the whole screen in 200 ms.
// - Dismiss (EXITING, qlp.z + qln, 250 ms): the glow sinks by half the
//   screen's height and fades out, the scrim in 200 ms; the mic closes
//   without its transition.
//
// The specs are copied from those classes.

package at.quickme.prism.watch

import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The glow's phases, Gemini's qlj states that move it. */
enum class WatchGlowPhase {
    /** ENTERING_WELCOME: the long press opened Gemini. */
    Invoke,
    /** IDLE and the listening/thinking states: everything at rest. */
    Idle,
    /** TRANSITIONING into the response screen. */
    Answer,
    /** TRANSITIONING into anything else: fade to black. */
    FadeToBlack,
    /** EXITING. */
    Dismiss,
}

/** The values a phase moves (Gemini's qlm, the ones the glow and its screen use). */
@Stable
class WatchGlowMotion internal constructor() {
    /** The glow's box (qke 5): scaled and moved about its bottom centre. */
    val scaleX = Animatable(1f)
    val scaleY = Animatable(1f)
    val translationY = Animatable(0f)

    /** CombinedGlowAnimationValues: alpha and glowAlpha (always the same timeline), fill, dots. */
    val glowAlpha = Animatable(1f)
    val fill = Animatable(0f)
    val dotsAlpha = Animatable(1f)
    val fullScreen = Animatable(0f)

    /** The scrim under the glow (pur.p's alpha, qlm.a). */
    val scrimAlpha = Animatable(1f)

    /** The listening screen's content (qke 6: its icon, prompt and mic button). */
    val contentAlpha = Animatable(1f)
    val contentTranslationY = Animatable(0f)

    /** The answer's content as it comes in (Answer only). */
    val answerAlpha = Animatable(1f)
    val answerTranslationY = Animatable(0f)

    internal suspend fun rest() {
        scaleX.snapTo(1f); scaleY.snapTo(1f); translationY.snapTo(0f)
        glowAlpha.snapTo(1f); fill.snapTo(0f); dotsAlpha.snapTo(1f); fullScreen.snapTo(0f); scrimAlpha.snapTo(1f)
        contentAlpha.snapTo(1f); contentTranslationY.snapTo(0f)
        answerAlpha.snapTo(1f); answerTranslationY.snapTo(0f)
    }
}

/**
 * Runs [phase]'s timeline; [onPhaseFinished] when it ends (Gemini then moves
 * on: Invoke to Idle, FadeToBlack to TRANSITION_COMPLETE, Dismiss to gone).
 */
@Composable
fun rememberWatchGlowMotion(phase: WatchGlowPhase, onPhaseFinished: (WatchGlowPhase) -> Unit = {}): WatchGlowMotion {
    val motion = remember { WatchGlowMotion() }
    val finished by rememberUpdatedState(onPhaseFinished)
    // The window's height (cxx.n) for Invoke and Answer; the screen's (screenHeightDp) for Dismiss.
    val windowHeight = LocalWindowInfo.current.containerSize.height.toFloat()
    val screenHeight = with(LocalDensity.current) { LocalConfiguration.current.screenHeightDp.dp.toPx() }
    LaunchedEffect(phase) {
        val m = motion
        when (phase) {
            WatchGlowPhase.Invoke -> {
                m.rest()
                m.glowAlpha.snapTo(0f); m.scrimAlpha.snapTo(0f); m.scaleX.snapTo(0f); m.scaleY.snapTo(0f); m.dotsAlpha.snapTo(0f)
                m.contentAlpha.snapTo(0f); m.contentTranslationY.snapTo(windowHeight * 0.074f)
                coroutineScope {
                    // qbt 17: nothing for 200 ms, then in; the glow and the scrim alike.
                    val fadeIn = keyframes {
                        durationMillis = 900
                        0f at 0 using LinearEasing
                        0f at 200 using EaseQd
                        1f at 900
                    }
                    launch { m.glowAlpha.animateTo(1f, fadeIn) }
                    launch { m.scrimAlpha.animateTo(1f, fadeIn) }
                    // qbt 15: the width leads...
                    launch {
                        m.scaleX.animateTo(1f, keyframes {
                            durationMillis = 900
                            0f at 0 using LinearEasing
                            0f at 200 using EaseQa
                            0.66f at 320 using EaseQd
                            0.92f at 460 using EaseQd
                            1f at 900
                        })
                    }
                    // qbt 16: ...the height follows.
                    launch {
                        m.scaleY.animateTo(1f, keyframes {
                            durationMillis = 900
                            0f at 0 using LinearEasing
                            0f at 200 using EaseQa
                            0.55f at 320 using EaseQd
                            0.93f at 460 using EaseQd
                            1f at 900
                        })
                    }
                    launch { m.dotsAlpha.animateTo(1f, tween(440, 460, EaseQe)) }
                    launch { m.contentAlpha.animateTo(1f, tween(300, 400, EaseQc)) }
                    launch { m.contentTranslationY.animateTo(0f, tween(400, 400, EaseQf)) }
                }
                finished(phase)
            }
            WatchGlowPhase.Idle -> m.rest()
            WatchGlowPhase.Answer -> {
                m.rest()
                m.answerAlpha.snapTo(0f); m.answerTranslationY.snapTo(windowHeight * 0.055f)
                coroutineScope {
                    launch { m.glowAlpha.animateTo(0f, tween(500, easing = LinearEasing)) }
                    launch { m.dotsAlpha.animateTo(0f, tween(500, easing = LinearEasing)) }
                    launch { m.fill.animateTo(1f, tween(500, easing = Emphasized)) }
                    launch { m.contentAlpha.animateTo(0f, tween(150, easing = EaseQa)) }
                    launch { m.answerAlpha.animateTo(1f, tween(200, 300, LinearEasing)) }
                    launch { m.answerTranslationY.animateTo(0f, tween(200, 300, EaseQf)) }
                }
                finished(phase)
            }
            WatchGlowPhase.FadeToBlack -> {
                launch { m.fullScreen.animateTo(1f, tween(200, easing = LinearOutSlowInEasing)) }
                launch { m.contentAlpha.animateTo(0f, tween(125, easing = LinearOutSlowInEasing)) }
                delay(200)
                finished(phase)
            }
            WatchGlowPhase.Dismiss -> {
                coroutineScope {
                    launch { m.glowAlpha.animateTo(0f, tween(250, easing = FastOutLinearInEasing)) }
                    launch { m.translationY.animateTo(screenHeight * 0.5f, tween(250, easing = FastOutLinearInEasing)) }
                    launch { m.contentAlpha.animateTo(0f, tween(200, easing = FastOutLinearInEasing)) }
                    launch { m.scrimAlpha.animateTo(0f, tween(200, easing = FastOutLinearInEasing)) }
                }
                finished(phase)
            }
        }
    }
    return motion
}

/**
 * Gemini's watch glow, phase timelines and all, with its scrim: drop it in
 * behind a watch activity's content, full screen, over a see-through window
 * (the watch face) or black.
 *
 * - [micState]: listening, processing or closed.
 * - [micButtonVisible]: Gemini shows the mic button when it waits for a tap.
 *   With it hidden, listening reacts to [level] and the glow takes its
 *   closed shape; with it visible the glow stays open, and its waves, static
 *   glow and dots fade out (qlp's IDLE: glowAlpha and dotsAlpha 0, 200 ms
 *   linear as qmb fades them).
 * - [systemText]: Gemini's own words show (its welcome, the ellipsis, a
 *   notice) rather than the owner's: the dots slow to 0.3 ("DotsSpeed",
 *   200 ms).
 * - Before the mic opens ([micState] ClosedNoTransition, no mic button) the
 *   glow is open with nothing on it but the dots: Gemini's look while it
 *   connects.
 * - [level]: the mic level 0..100 ([WatchSpeechLevel]).
 * - [colors], [theming]: WatchGlowColors.themed and true for the watch's own colours.
 * - Use [motion]'s content values for the screen's own text and buttons.
 */
@RequiresApi(33)
@Composable
fun WatchAssistantGlow(
    phase: WatchGlowPhase,
    micState: WatchMicState,
    level: () -> Int,
    modifier: Modifier = Modifier,
    micButtonVisible: Boolean = false,
    systemText: Boolean = false,
    colors: WatchGlowColors = WatchGlowColors(),
    theming: Boolean = false,
    motion: WatchGlowMotion = rememberWatchGlowMotion(phase),
) {
    val mic = if (phase == WatchGlowPhase.Dismiss) WatchMicState.ClosedNoTransition else micState
    val listening = mic == WatchMicState.Listening && !micButtonVisible
    // qls 9: open with nothing to show, on the mic-closed screen and while
    // the mic button shows; closed while listening without it and after.
    val closed = when (mic) {
        WatchMicState.Listening -> !micButtonVisible
        WatchMicState.Processing -> true
        WatchMicState.Closed, WatchMicState.ClosedNoTransition -> phase == WatchGlowPhase.Answer
    }
    val boost by rememberAudioBoost(level, enabled = listening)
    val shown by animateFloatAsState(if (micButtonVisible) 0f else 1f, tween(200, easing = LinearEasing), label = "IdleGlowAlpha")
    val dotsSpeed by animateFloatAsState(if (systemText) 0.3f else 1f, tween(200, easing = EaseQc), label = "DotsSpeed")
    Box(modifier.fillMaxSize()) {
        WatchScrim({ motion.scrimAlpha.value })
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = motion.scaleX.value
                    scaleY = motion.scaleY.value
                    translationY = motion.translationY.value
                    transformOrigin = TransformOrigin(0.5f, 1f)
                },
        ) {
            WatchGlow(
                // The whole screen, so the glow's box can sit at its bottom.
                modifier = Modifier.fillMaxSize(),
                micState = mic,
                closed = closed,
                welcome = phase == WatchGlowPhase.Invoke,
                audioBoost = { boost },
                alpha = { motion.glowAlpha.value },
                glowAlpha = { motion.glowAlpha.value * shown },
                baseGlowFillProgress = { motion.fill.value },
                fullScreenTransition = { motion.fullScreen.value },
                dotsSpeed = { dotsSpeed },
                dotsAlpha = { motion.dotsAlpha.value * shown },
                colors = colors,
                theming = theming,
            )
        }
    }
}

/**
 * Just the listening glow at rest, for a screen that runs its own
 * transitions: [level] 0..1 (Gemini's 0..100 level divided by 100), blue
 * waves while listening, the colour band while [processing].
 */
@RequiresApi(33)
@Composable
fun WatchListening(level: Float, modifier: Modifier = Modifier, processing: Boolean = false, colors: WatchGlowColors = WatchGlowColors()) {
    val current by rememberUpdatedState(level)
    WatchAssistantGlow(
        phase = WatchGlowPhase.Idle,
        micState = if (processing) WatchMicState.Processing else WatchMicState.Listening,
        level = { (current.coerceIn(0f, 1f) * 100f).toInt() },
        modifier = modifier,
        colors = colors,
    )
}
