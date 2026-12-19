package at.quickme.prism

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

/** Live's glyph: five rounded bars, the composer's Start Live button. */
@Composable
internal fun LiveWave(modifier: Modifier, color: Color, description: String? = "Start Live") {
    val semantics = if (description == null) Modifier else Modifier.semantics { contentDescription = description }
    Canvas(modifier.then(semantics)) {
        val heights = floatArrayOf(0.18f, 0.42f, 0.7f, 0.48f, 0.24f)
        heights.forEachIndexed { index, height ->
            val x = size.width * (index + 1) / 6f
            val half = size.height * height / 2f
            drawLine(color, Offset(x, center.y - half), Offset(x, center.y + half), size.width * 0.085f, StrokeCap.Round)
        }
    }
}
