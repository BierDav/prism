// How what comes into a transcript arrives (only what comes while it shows;
// what was there when it opened is simply there): the owner's words rise from
// the composer growing out of their corner, answers and the fold rise and
// sharpen, a card grows down from its top as it sharpens, and a problem or a
// failed tool gives a short damped shake. All on springs, so a burst of
// entries settles together.

package at.quickme.prism.assistant

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

/** How an entry arrives. */
enum class Entrance {
    /** An answer, the fold: rises a little, fading in and sharpening. */
    RISE,

    /** The owner's words: up from the composer, growing out of their bottom end corner. */
    BUBBLE,

    /** A card: grows down from its top, sharpening. */
    CARD,

    /** A problem, a failed tool: a short damped shake. */
    SHAKE,
}

/** [kind]'s arrival when [fresh] (it came while the transcript showed); as it is otherwise. */
@Composable
fun Modifier.entrance(fresh: Boolean, kind: Entrance): Modifier {
    if (!fresh) return this
    val p = remember { Animatable(0f) }
    LaunchedEffect(Unit) { p.animateTo(1f, spec(kind)) }
    return graphicsLayer {
        val v = p.value
        val away = (1f - v).coerceIn(0f, 1f)
        when (kind) {
            Entrance.RISE -> {
                translationY = (1f - v) * 16.dp.toPx()
                alpha = (v * 1.4f).coerceIn(0f, 1f)
                blur(away * 10.dp.toPx())
            }
            Entrance.BUBBLE -> {
                transformOrigin = TransformOrigin(1f, 1f)
                val s = 0.82f + 0.18f * v
                scaleX = s
                scaleY = s
                translationY = (1f - v) * 30.dp.toPx()
                alpha = (v * 1.6f).coerceIn(0f, 1f)
            }
            Entrance.CARD -> {
                transformOrigin = TransformOrigin(0.5f, 0f)
                val s = 0.9f + 0.1f * v
                scaleX = s
                scaleY = s
                translationY = (1f - v) * 12.dp.toPx()
                alpha = (v * 1.3f).coerceIn(0f, 1f)
                blur(away * 14.dp.toPx())
            }
            Entrance.SHAKE -> {
                translationX = (sin(v * PI * 6) * (1f - v) * 9.dp.toPx()).toFloat()
                alpha = (v * 5f).coerceIn(0f, 1f)
            }
        }
    }
}

private fun androidx.compose.ui.graphics.GraphicsLayerScope.blur(px: Float) {
    renderEffect = if (px > 0.5f) BlurEffect(px, px, TileMode.Decal) else null
}

private fun spec(kind: Entrance): AnimationSpec<Float> = when (kind) {
    Entrance.RISE -> spring(0.82f, 240f)
    Entrance.BUBBLE -> spring(0.68f, 320f)
    Entrance.CARD -> spring(0.74f, 220f)
    Entrance.SHAKE -> tween(560, easing = LinearEasing)
}
