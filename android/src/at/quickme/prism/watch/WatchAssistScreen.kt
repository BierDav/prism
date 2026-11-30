// What Gemini on Wear OS shows over its glow while it listens and thinks
// (com.google.android.wearable.assistant 1.41.323.1017526171; jadx names as
// in WatchGlow.kt): the listening screen's content column (qlp, its
// listening content qlp.l), the text (psu.m, the ellipsis psu.k), the mic
// button (psu.d/psu.e) and Gemini's own type (snn.b, snp, snr) and text
// colour (its colour scheme snn.a, onSurface sno.k).
//
// - The screen splits into an upper spacer, weight 1.1 while it listens
//   with the mic button hidden and 1.0 otherwise ("IdleSpacerWeight", 200
//   ms), and the content, weight 1, inset by 20.4 % of the screen's width on
//   either side. The content fades and rises with the glow's phase (qke 6).
// - What the owner said (Gemini's QUERY text) sits at the top of that half,
//   5.2 % of the screen's height below the middle, and grows downwards.
// - The text is the scheme's onSurface (Gemini's themed scheme is the
//   watch's own, WatchAssist.kt).
// - Gemini's own words (SYSTEM text: the ellipsis while it waits for speech,
//   a notice) sit at its bottom, 19.6 % of the height up: the icon above
//   them while the mic button is hidden, the mic button under them when it
//   shows.
//
// Gemini's icon is its sparkle; Prism's glyph takes its place.

package at.quickme.prism.watch

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import at.quickme.prism.R

/** Gemini's text on the watch: Google Sans Flex, which Wear OS ships as a device font. */
internal object GeminiText {
    /** The text's colour: the scheme's onSurface; Gemini's own (sno.k, a blue-tinted white) without the watch's colours. */
    val LocalColor = staticCompositionLocalOf { Color(0xFFEBF1FF) }

    val color: Color
        @Composable @ReadOnlyComposable get() = LocalColor.current

    private val flex = DeviceFontFamilyName("google-sans-flex")

    private fun style(size: Int, lineHeight: Int, letterSpacing: TextUnit, weight: Int, width: Float) = TextStyle(
        fontFamily = FontFamily(
            Font(
                flex,
                FontWeight(weight),
                variationSettings = FontVariation.Settings(
                    FontVariation.weight(weight),
                    FontVariation.width(width),
                    FontVariation.Setting("ROND", 100f),
                ),
            ),
        ),
        fontWeight = FontWeight(weight),
        fontSize = size.sp,
        lineHeight = lineHeight.sp,
        letterSpacing = letterSpacing,
        textAlign = TextAlign.Center,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
        platformStyle = PlatformTextStyle(includeFontPadding = false),
    )

    // psu.G: below 226 dp of height (pur.z) the smaller of each pair.
    /** QUERY: labelMedium (snp.as…), bodyLarge on small screens (snp.D…). */
    fun query(small: Boolean) = if (small) style(16, 18, 0.4.sp, 450, 90f) else style(15, 18, 0.4.sp, 500, 90f)

    /** SYSTEM: titleLarge (snp.bi…), titleMedium on small screens (snp.bo…). */
    fun system(small: Boolean) = if (small) style(16, 18, 0.2.sp, 550, 100f) else style(18, 20, 0.sp, 500, 100f)
}

/**
 * The content over the glow while the assistant listens and thinks.
 *
 * - [query]: what the owner said, as far as the recognizer has it.
 * - [system]: Gemini's own words instead (a notice); with neither, the
 *   ellipsis that waits for speech.
 * - [detail]: what the assistant is doing (its running step), under [query].
 * - [micButtonVisible]: the mic button under [system], [onMic] on a tap.
 */
@Composable
internal fun WatchListeningContent(
    motion: WatchGlowMotion,
    micButtonVisible: Boolean,
    query: String?,
    system: String?,
    detail: String?,
    onMic: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val config = LocalConfiguration.current
    val width = config.screenWidthDp.dp
    val height = config.screenHeightDp.dp
    val small = config.screenHeightDp <= 226
    val upper by animateFloatAsState(if (micButtonVisible) 1f else 1.1f, tween(200), label = "IdleSpacerWeight")
    Column(modifier.fillMaxSize()) {
        Spacer(Modifier.fillMaxWidth().weight(upper))
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = width * 0.204f)
                    .graphicsLayer {
                        alpha = motion.contentAlpha.value
                        translationY = motion.contentTranslationY.value
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (query != null) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter)
                            .padding(vertical = height * 0.052f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            query,
                            style = GeminiText.query(small),
                            color = GeminiText.color,
                            modifier = Modifier.fillMaxWidth().animateContentSize(tween(50, easing = LinearEasing)),
                        )
                        if (detail != null) {
                            Text(
                                detail,
                                style = GeminiText.query(small),
                                color = GeminiText.color.copy(alpha = 0.7f),
                                maxLines = 2,
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                            )
                        }
                    }
                } else {
                    Column(
                        Modifier.fillMaxSize().padding(bottom = height * 0.196f),
                        verticalArrangement = Arrangement.Bottom,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (!micButtonVisible) {
                            Icon(painterResource(R.drawable.ic_prism), contentDescription = null, tint = GeminiText.color, modifier = Modifier.size(24.dp))
                            Spacer(Modifier.height(10.dp))
                        }
                        val style = GeminiText.system(small)
                        if (system != null) {
                            Text(system, style = style, color = GeminiText.color, maxLines = 2, modifier = Modifier.fillMaxWidth())
                        } else {
                            Ellipsis(style)
                        }
                        if (micButtonVisible) {
                            Box(Modifier.fillMaxWidth().height(height * 0.196f), contentAlignment = Alignment.Center) {
                                MicButton(onMic)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Gemini's "waiting for you" dots (psu.k): none, one, two, three, every 1.45 s. */
@Composable
private fun Ellipsis(style: TextStyle) {
    val t by rememberInfiniteTransition(label = "ellipsis").animateFloat(
        0f,
        1450f,
        infiniteRepeatable(tween(1450, easing = LinearEasing), RepeatMode.Restart),
        label = "ellipsis",
    )
    val dots = when {
        t < 150f -> "   "
        t < 300f -> ".  "
        t < 450f -> ".. "
        else -> "..."
    }
    Text(dots, style = style, color = GeminiText.color)
}

/** Gemini's mic button (psu.e): the 28 dp mic glyph in its text colour, nothing around it. */
@Composable
internal fun MicButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier.size(48.dp).clip(CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_mic), contentDescription = "Speak", tint = GeminiText.color, modifier = Modifier.size(28.dp))
    }
}
