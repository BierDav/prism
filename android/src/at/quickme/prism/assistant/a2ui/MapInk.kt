// How Prism draws on Google's map (MapUi.kt): everything in one ink, dark on
// the light map and light on the dark one. Google's own map steps back for
// it, in quiet greys and without its coloured icons. A place is a pin of
// Google's shape with a number, a letter or an icon in it; a route follows
// the streets as a solid line, places joined straight are joined by dots;
// an area is a thin ring.

package at.quickme.prism.assistant.a2ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import at.quickme.prism.assistant.core.MapParts
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.CircleOptions
import com.google.android.gms.maps.model.Dot
import com.google.android.gms.maps.model.Gap
import com.google.android.gms.maps.model.JointType
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.MapStyleOptions
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.PolylineOptions
import com.google.android.gms.maps.model.RoundCap
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/** [text] writes a pin's number or letter, [symbols] (Material Symbols) its icon. */
internal class MapInk(dark: Boolean, private val density: Float, private val text: Typeface, private val symbols: Typeface) {
    private val ink = if (dark) 0xFFF0F1F4.toInt() else 0xFF23262D.toInt()
    /** Around and inside what is drawn in ink. */
    private val paper = if (dark) 0xFF17181B.toInt() else 0xFFFFFFFF.toInt()
    private val style = MapStyleOptions(if (dark) DARK else LIGHT)

    fun draw(map: GoogleMap, content: MapParts.Content) {
        map.setMapStyle(style)
        for (c in content.circles) map.addCircle(
            CircleOptions().center(latLng(c.center)).radius(c.radius).strokeColor(ink and 0x00FFFFFF or 0xBF000000.toInt()).strokeWidth(1.25f * density)
                .fillColor(ink and 0x00FFFFFF or 0x0F000000),
        )
        for (l in content.lines) {
            val path = l.path
            // A route starts and ends on a street: dots lead from there to the place itself.
            for (dots in if (path == null) listOf(l.points) else listOf(listOf(l.points.first(), path.first()), listOf(path.last(), l.points.last()))) {
                map.addPolyline(line(dots, ink, 3.25f).pattern(listOf(Dot(), Gap(4.5f * density))))
            }
            if (path != null) {
                map.addPolyline(line(path, paper, 6.5f))
                map.addPolyline(line(path, ink, 3.5f).zIndex(1f))
            }
        }
        for (m in content.markers) {
            val (bitmap, tip) = pin(m)
            map.addMarker(
                MarkerOptions().position(latLng(m.at)).title(m.label).snippet(m.detail.ifEmpty { null })
                    .icon(BitmapDescriptorFactory.fromBitmap(bitmap)).anchor(0.5f, tip)
                    // The southern of two close pins in front, so both heads show; the still map in the chat doesn't do that itself.
                    .zIndex((100 - m.at.latitude).toFloat()),
            )
        }
    }

    private fun line(points: List<MapParts.Point>, color: Int, width: Float) = PolylineOptions().addAll(points.map(::latLng)).color(color)
        .width(width * density).startCap(RoundCap()).endCap(RoundCap()).jointType(JointType.ROUND)

    /** [m]'s pin, and how far down its picture the tip is, as a share of its height. */
    private fun pin(m: MapParts.Marker): Pair<Bitmap, Float> {
        val r = 13.5f * density
        val edge = 1.25f * density
        val room = edge + 3 * density
        val bitmap = Bitmap.createBitmap(ceil(2 * (r + room)).toInt(), ceil(HEIGHT * r + 2 * room).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val cx = bitmap.width / 2f
        val cy = room + r
        val tip = room + HEIGHT * r
        val shape = Path().apply {
            addCircle(cx, cy, r, Path.Direction.CW)
            // The head runs into the tail without a corner: each side leaves the circle along its tangent.
            val (x, y) = r * cos(SHOULDER) to r * sin(SHOULDER)
            op(
                Path().apply {
                    moveTo(cx - x, cy + y)
                    cubicTo(cx - x + 0.5f * y, cy + y + 0.5f * x, cx - 0.12f * r, tip - 0.7f * r, cx, tip)
                    cubicTo(cx + 0.12f * r, tip - 0.7f * r, cx + x - 0.5f * y, cy + y + 0.5f * x, cx + x, cy + y)
                    close()
                },
                Path.Op.UNION,
            )
        }
        val around = paint(paper).apply {
            style = Paint.Style.FILL_AND_STROKE
            strokeWidth = 2 * edge
            strokeJoin = Paint.Join.ROUND
            setShadowLayer(2 * density, 0f, 0.75f * density, 0x40000000)
        }
        canvas.drawPath(shape, around)
        canvas.drawPath(shape, paint(ink))
        val icon = paint(paper, symbols, 18f)
        when {
            m.badge.isNotEmpty() -> canvas.centre(m.badge, cx, cy, paint(paper, text, 14f), 1.55f * r)
            // Material Symbols writes a name it knows as one glyph.
            m.icon.isNotEmpty() && icon.hasGlyph(m.icon) -> canvas.centre(m.icon, cx, cy, icon, 2 * r)
            else -> canvas.drawCircle(cx, cy, 0.34f * r, paint(paper))
        }
        return bitmap to tip / bitmap.height
    }

    private fun paint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).also { it.color = color }

    private fun paint(color: Int, face: Typeface, size: Float) = paint(color).apply {
        typeface = face
        textSize = size * density
    }

    /** [s] with the middle of what is drawn of it at ([x], [y]), at most [width] wide. */
    private fun Canvas.centre(s: String, x: Float, y: Float, paint: Paint, width: Float) {
        val wide = paint.measureText(s)
        if (wide > width) paint.textSize *= width / wide
        val drawn = Rect().also { paint.getTextBounds(s, 0, s.length, it) }
        drawText(s, x - drawn.exactCenterX(), y - drawn.exactCenterY(), paint)
    }

    private companion object {
        /** A pin's height, and where its tail leaves the head (an angle below the middle), by the head's radius. */
        const val HEIGHT = 2.95f
        const val SHOULDER = 0.6f

        /** Google's map in greys, without the icons of its own places. */
        private fun style(land: String, built: String, park: String, water: String, road: String, edge: String, main: String, words: String, town: String, sea: String) = """[
{"elementType":"geometry","stylers":[{"color":"$land"}]},
{"elementType":"labels.text.fill","stylers":[{"color":"$words"}]},
{"elementType":"labels.text.stroke","stylers":[{"color":"$land"}]},
{"featureType":"poi","elementType":"labels.icon","stylers":[{"visibility":"off"}]},
{"featureType":"poi.business","stylers":[{"visibility":"off"}]},
{"featureType":"transit","elementType":"labels.icon","stylers":[{"visibility":"off"}]},
{"featureType":"road","elementType":"labels.icon","stylers":[{"visibility":"off"}]},
{"featureType":"landscape.man_made","elementType":"geometry","stylers":[{"color":"$built"}]},
{"featureType":"poi","elementType":"geometry","stylers":[{"color":"$built"}]},
{"featureType":"poi.park","elementType":"geometry","stylers":[{"color":"$park"}]},
{"featureType":"landscape.natural.landcover","elementType":"geometry","stylers":[{"color":"$park"}]},
{"featureType":"road","elementType":"geometry.fill","stylers":[{"color":"$road"}]},
{"featureType":"road","elementType":"geometry.stroke","stylers":[{"color":"$edge"}]},
{"featureType":"road.highway","elementType":"geometry.fill","stylers":[{"color":"$main"}]},
{"featureType":"transit","elementType":"geometry","stylers":[{"color":"$edge"}]},
{"featureType":"administrative.locality","elementType":"labels.text.fill","stylers":[{"color":"$town"}]},
{"featureType":"water","elementType":"geometry","stylers":[{"color":"$water"}]},
{"featureType":"water","elementType":"labels.text.fill","stylers":[{"color":"$sea"}]}
]"""
        val LIGHT = style("#f3f3f2", "#ededec", "#e2e8df", "#cbd7df", "#ffffff", "#e3e3e1", "#e2e1dd", "#777c85", "#3c4049", "#7d919f")
        val DARK = style("#1c1d20", "#202125", "#1e2622", "#111a22", "#2d2f34", "#1c1d20", "#3b3e45", "#8b909a", "#d5d8de", "#56697a")
    }
}

internal fun latLng(p: MapParts.Point) = LatLng(p.latitude, p.longitude)
