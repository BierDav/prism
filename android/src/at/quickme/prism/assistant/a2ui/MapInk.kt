// How Prism draws on Google's map (MapUi.kt): everything in one ink, dark on
// the light map and light on the dark one. Google's own map steps back for
// it, in quiet greys and without its coloured icons. What stands where, and
// how a map of places differs from a map of a way, is core/MapLayout.kt's.

package at.quickme.prism.assistant.a2ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import at.quickme.prism.assistant.core.MapLayout
import at.quickme.prism.assistant.core.MapLayout.Box
import at.quickme.prism.assistant.core.MapLayout.Look
import at.quickme.prism.assistant.core.MapLayout.Side
import at.quickme.prism.assistant.core.MapLayout.Size
import at.quickme.prism.assistant.core.MapParts
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.CircleOptions
import com.google.android.gms.maps.model.Dot
import com.google.android.gms.maps.model.Gap
import com.google.android.gms.maps.model.JointType
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.MapStyleOptions
import com.google.android.gms.maps.model.Marker
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.PolylineOptions
import com.google.android.gms.maps.model.RoundCap
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/** [px] is how many pixels a dp has; [text] writes names, numbers and times, [symbols] (Material Symbols) the icons. */
internal class MapInk(private val dark: Boolean, private val px: Float, private val text: Typeface, private val symbols: Typeface, private val tinted: Boolean = false) {
    private val ink = if (dark) 0xFFF0F1F4.toInt() else 0xFF23262D.toInt()
    /** Around and inside what is drawn in ink. */
    private val paper = if (dark) 0xFF17181B.toInt() else 0xFFFFFFFF.toInt()
    private var plan: MapLayout.Plan? = null
    private val shown = mutableListOf<Marker>()

    /** The map itself, and what lies flat on it: areas and lines. */
    fun ground(map: GoogleMap, content: MapParts.Content) {
        map.setMapStyle(MapStyleOptions(if (dark) DARK else LIGHT))
        for (c in content.circles) map.addCircle(
            CircleOptions().center(latLng(c.center)).radius(c.radius).strokeColor(ink and 0x00FFFFFF or 0xBF000000.toInt()).strokeWidth(1.25f * px)
                .fillColor(ink and 0x00FFFFFF or 0x0F000000),
        )
        for (l in content.lines) {
            val path = l.way?.path
            // A route starts and ends on a street: dots lead from there to the place itself.
            for (gap in if (path == null) listOf(l.points) else listOf(listOf(l.points.first(), path.first()), listOf(path.last(), l.points.last()))) {
                map.addPolyline(line(gap, way, 3.25f).pattern(listOf(Dot(), Gap(4.5f * px))))
            }
            when {
                path == null -> Unit
                l.route == "walk" -> {
                    map.addPolyline(line(path, paper, 9f).pattern(listOf(Dot(), Gap(3f * px))))
                    map.addPolyline(line(path, way, 6f).pattern(listOf(Dot(), Gap(6f * px))).zIndex(1f))
                }
                else -> {
                    map.addPolyline(line(path, paper, 9f))
                    map.addPolyline(line(path, way, 6f).zIndex(1f))
                }
            }
        }
    }

    /** The markers, names and times, as they fit where the map looks now; [taken] is what the map shows on itself. */
    fun markers(map: GoogleMap, content: MapParts.Content, width: Double, height: Double, taken: List<Box>) {
        val projection = map.projection
        val next = MapLayout.plan(
            content, Size(width, height), taken,
            at = { p -> projection.toScreenLocation(latLng(p)).let { it.x / px.toDouble() to it.y / px.toDouble() } },
            names = { name(it.label, Side.RIGHT, ink).size() },
            times = { time(it).size },
        )
        if (next == plan) return
        plan = next
        shown.forEach { it.remove() }
        shown.clear()
        for (p in next.pins) {
            val name = p.name?.let { side -> name(p.marker.label, side, toneOfName(p)) }
            val beside = name?.let { MapLayout.name(p.look, p.name, it.size()) }
            shown += map.show(
                p.marker.at, listOfNotNull(p.look.box, beside), if (p.look == Look.END) 4f else if (p.look == Look.STOP) 2f else 1f,
                { title(p.marker.label.ifEmpty { null }).snippet(p.marker.detail.ifEmpty { null }) },
            ) {
                head(p)
                if (name != null && beside != null) write(name, beside)
            }
        }
        for (t in next.times) {
            val bubble = time(t.line)
            val box = MapLayout.time(t.side, bubble.size)
            shown += map.show(t.at, listOf(box, Box(-1.0, -1.0, 1.0, 1.0)), 3f) { time(bubble, box, t.side) }
        }
    }

    private fun line(points: List<MapParts.Point>, color: Int, width: Float) = PolylineOptions().addAll(points.map(::latLng)).color(color)
        .width(width * px).startCap(RoundCap()).endCap(RoundCap()).jointType(JointType.ROUND)

    /** Adds what [draw] draws in [boxes], in pixels around the place [at]. */
    private fun GoogleMap.show(at: MapParts.Point, boxes: List<Box>, z: Float, more: MarkerOptions.() -> Unit = {}, draw: Canvas.() -> Unit): Marker {
        // Room for edges and shadows.
        val left = (boxes.minOf { it.left } - 4) * px
        val top = (boxes.minOf { it.top } - 4) * px
        val bitmap = Bitmap.createBitmap(
            ceil((boxes.maxOf { it.right } + 4) * px - left).toInt(), ceil((boxes.maxOf { it.bottom } + 4) * px - top).toInt(), Bitmap.Config.ARGB_8888,
        )
        Canvas(bitmap).apply { translate(-left.toFloat(), -top.toFloat()) }.draw()
        val x = (-left / bitmap.width).toFloat()
        val y = (-top / bitmap.height).toFloat()
        return addMarker(
            MarkerOptions().position(latLng(at)).icon(BitmapDescriptorFactory.fromBitmap(bitmap)).anchor(x, y).infoWindowAnchor(x, 0f).zIndex(z).apply(more),
        )!!
    }

    private fun Canvas.head(pin: MapLayout.Pin) {
        val badge = pin.marker.badge
        when (pin.look) {
            Look.PLACE -> {
                val y = -16.5f * px
                drawPath(drop(0f, y, 12.5f * px, 0f), edge(rim).shadowed())
                drawCircle(0f, y, 11.25f * px, paint(tone(pin.marker)))
                val icon = paint(paper, symbols, 15.5f)
                when {
                    badge.isNotEmpty() -> centre(badge, 0f, y, paint(paper, text, 13f), 18 * px)
                    // Material Symbols writes a name it knows as one glyph.
                    pin.marker.icon.isNotEmpty() && icon.hasGlyph(pin.marker.icon) -> centre(pin.marker.icon, 0f, y, icon, 22 * px)
                    else -> drawCircle(0f, y, 4f * px, paint(paper))
                }
            }
            Look.DOT -> {
                drawCircle(0f, 0f, 5f * px, paint(paper).shadowed())
                drawCircle(0f, 0f, 3.75f * px, paint(tone(pin.marker)))
            }
            Look.STOP -> {
                val r = (if (badge.isEmpty()) 7.5f else 9f) * px
                drawCircle(0f, 0f, r + 1.25f * px, paint(paper).shadowed())
                drawCircle(0f, 0f, r, paint(way))
                drawCircle(0f, 0f, r - 2.25f * px, paint(paper))
                if (badge.isNotEmpty()) centre(badge, 0f, 0f, paint(ink, text, 11f), 11 * px)
            }
            Look.END -> {
                val r = 11.5f * px
                val y = -21.25f * px
                val shape = teardrop(y, r)
                drawPath(shape, edge(paper).shadowed())
                drawPath(shape, paint(end))
                drawCircle(0f, y, 4.25f * px, paint(paper))
            }
        }
    }

    /** A circle that runs straight into a tip below it. */
    private fun drop(x: Float, y: Float, r: Float, tip: Float) = Path().apply {
        addCircle(x, y, r, Path.Direction.CW)
        // Where the lines from the tip touch the circle.
        val angle = acos(r / (tip - y))
        op(
            Path().apply {
                moveTo(x - r * sin(angle), y + r * cos(angle))
                lineTo(x, tip)
                lineTo(x + r * sin(angle), y + r * cos(angle))
                close()
            },
            Path.Op.UNION,
        )
    }

    /** Google's pin around (0, [y]), its tip at (0, 0). */
    private fun teardrop(y: Float, r: Float) = Path().apply {
        addCircle(0f, y, r, Path.Direction.CW)
        // The head runs into the tail without a corner: each side leaves the circle along its tangent.
        val across = r * cos(SHOULDER)
        val down = r * sin(SHOULDER)
        op(
            Path().apply {
                moveTo(-across, y + down)
                cubicTo(-across + 0.5f * down, y + down + 0.5f * across, -0.12f * r, -0.7f * r, 0f, 0f)
                cubicTo(0.12f * r, -0.7f * r, across - 0.5f * down, y + down + 0.5f * across, across, y + down)
                close()
            },
            Path.Op.UNION,
        )
    }

    /** [name] on at most two lines, [side] of its marker. */
    private fun name(name: String, side: Side, color: Int): StaticLayout {
        val paint = TextPaint(paint(color, text, 12.5f))
        fun laid(width: Int) = StaticLayout.Builder.obtain(name, 0, name.length, paint, width).setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false)
            .setLineSpacing(0f, 0.95f).setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
            .setAlignment(if (side == Side.LEFT) Layout.Alignment.ALIGN_OPPOSITE else if (side == Side.BELOW) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL)
            .build()
        val wide = laid((112 * px).toInt())
        return laid(ceil((0 until wide.lineCount).maxOf(wide::getLineWidth)).toInt() + 1)
    }

    private fun StaticLayout.size() = Size(width / px.toDouble(), height / px.toDouble())

    private fun Canvas.write(name: StaticLayout, box: Box) {
        save()
        translate((box.left * px).toFloat(), (box.top * px).toFloat())
        // The map's colour around the letters keeps them readable on streets.
        val color = name.paint.color
        name.paint.apply { style = Paint.Style.STROKE; strokeWidth = 3 * px; strokeJoin = Paint.Join.ROUND; this.color = land }
        name.draw(this)
        name.paint.apply { style = Paint.Style.FILL; this.color = color }
        name.draw(this)
        restore()
    }

    private class Bubble(val icon: String, val words: String, val iconWidth: Float, val size: Size)

    private fun time(line: MapParts.Line): Bubble {
        val minutes = line.way?.minutes ?: 0
        val words = if (minutes < 60) "$minutes min" else "${minutes / 60} h" + if (minutes % 60 == 0) "" else " ${minutes % 60} min"
        val icon = if (line.route == "walk") "directions_walk" else "directions_car"
        val wide = paint(paper, text, 12.5f).measureText(words) / px
        return Bubble(icon, words, 15f, Size(8 + 15 + 4 + wide + 9.0, 24.0))
    }

    private fun Canvas.time(bubble: Bubble, box: Box, side: Side) {
        val (left, top) = (box.left * px).toFloat() to (box.top * px).toFloat()
        val (right, bottom) = (box.right * px).toFloat() to (box.bottom * px).toFloat()
        val shape = Path().apply {
            addRoundRect(left, top, right, bottom, 7 * px, 7 * px, Path.Direction.CW)
            val near = if (side == Side.LEFT) right else left
            val inward = if (side == Side.LEFT) -1 else 1
            op(
                Path().apply {
                    moveTo(0f, 0f)
                    lineTo(near + inward * 0.5f * px, bottom - 10 * px)
                    lineTo(near + inward * 9 * px, bottom - 0.5f * px)
                    close()
                },
                Path.Op.UNION,
            )
        }
        drawPath(shape, edge(paper).shadowed())
        drawPath(shape, paint(way))
        val middle = (top + bottom) / 2
        centre(bubble.icon, left + (8 + bubble.iconWidth / 2) * px, middle, paint(paper, symbols, 16f), 20 * px)
        val words = paint(paper, text, 12.5f)
        val drawn = Rect().also { words.getTextBounds("0", 0, 1, it) }
        drawText(bubble.words, left + (8 + bubble.iconWidth + 4) * px, middle - drawn.exactCenterY(), words)
    }

    private fun paint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).also { it.color = color }

    private fun paint(color: Int, face: Typeface, size: Float) = paint(color).apply {
        typeface = face
        textSize = size * px
    }

    /** Fills a shape and a thin edge around it. */
    private fun edge(color: Int) = paint(color).apply {
        style = Paint.Style.FILL_AND_STROKE
        strokeWidth = 2.5f * px
        strokeJoin = Paint.Join.ROUND
    }

    private fun Paint.shadowed() = apply { setShadowLayer(2 * px, 0f, 0.75f * px, 0x40000000) }

    /** [s] with the middle of what is drawn of it at ([x], [y]), at most [width] wide. */
    private fun Canvas.centre(s: String, x: Float, y: Float, paint: Paint, width: Float) {
        val wide = paint.measureText(s)
        if (wide > width) paint.textSize *= width / wide
        val drawn = Rect().also { paint.getTextBounds(s, 0, s.length, it) }
        drawText(s, x - drawn.exactCenterX(), y - drawn.exactCenterY(), paint)
    }

    // --- lab: tints
    private val land = if (dark) 0xFF1C1D20.toInt() else 0xFFF3F3F2.toInt()
    private val rim = paper
    private val way = if (!tinted) ink else if (dark) 0xFF7FB2F0.toInt() else 0xFF2F6FC4.toInt()
    private val end = if (!tinted) ink else if (dark) 0xFFE8705F.toInt() else 0xFFCB4335.toInt()
    private fun kind(m: MapParts.Marker) = when {
        Regex("restaurant|cafe|coffee|bar$|bakery|food|dining|ramen|ice|cake|pizza").containsMatchIn(m.icon) -> 0
        Regex("park|forest|nature|hiking|pool|beach|sport|stadium|castle_garden").containsMatchIn(m.icon) -> 1
        Regex("shop|store|mall|grocery").containsMatchIn(m.icon) -> 2
        else -> 3
    }
    private fun tone(m: MapParts.Marker) = if (!tinted) ink else (if (dark) intArrayOf(0xFFE9B07F.toInt(), 0xFF93C7A0.toInt(), 0xFF8DB9EE.toInt(), 0xFFA9BBC9.toInt()) else intArrayOf(0xFFB9662A.toInt(), 0xFF3F7F54.toInt(), 0xFF2F6FC4.toInt(), 0xFF4E6577.toInt()))[kind(m)]
    private fun toneOfName(p: MapLayout.Pin) = if (tinted && p.look == Look.PLACE) tone(p.marker) else ink

    private companion object {
        /** Where a pin's tail leaves its head: an angle below the middle. */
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
