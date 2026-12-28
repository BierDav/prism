package at.quickme.overdub.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/** Drawn here, so that an app needs no icon library for them. */
internal object Icons {
    val overdub = icon("M9 7l-5 5l5 5M15 7l5 5l-5 5")
    val back = icon("M20 12H5M11 5.5L4.5 12L11 18.5")
    val forward = icon("M9.5 5.5L16 12L9.5 18.5")
    val more = icon("M5.5 9.5L12 16L18.5 9.5")
    val less = icon("M5.5 15L12 8.5L18.5 15")
    val add = icon("M12 5V19M5 12H19")
    val remove = icon("M6.5 6.5L17.5 17.5M17.5 6.5L6.5 17.5")
    val done = icon("M5 12.5L10 17.5L19.5 7")
    val ready = icon("M12 4V15M7 10.5L12 15.5L17 10.5M5 20H19")
    val problem = icon("M12 4L21 19.5H3ZM12 10V14M12 16.8V17")
    val live = icon("M12 11.8V12.2M8.5 8.5A5 5 0 0 0 8.5 15.5M15.5 8.5A5 5 0 0 1 15.5 15.5M5.6 5.6A9 9 0 0 0 5.6 18.4M18.4 5.6A9 9 0 0 1 18.4 18.4")
    val snapshot = icon("M7 4H17V20L12 16L7 20Z")

    private fun icon(path: String): ImageVector = ImageVector.Builder("overdub", 24.dp, 24.dp, 24f, 24f).addPath(
        addPathNodes(path), stroke = SolidColor(Color.Black), strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
    ).build()
}
