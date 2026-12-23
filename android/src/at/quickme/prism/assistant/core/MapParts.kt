// What the Map component (PrismCatalog.map) shows, read from its properties
// as the renderer resolves them: markers, lines and circles, and the part of
// the world that has them all in view. No Android here (tested on a plain
// JVM: android/test/MapPartsTest.kt); drawn by assistant/a2ui/MapUi.kt.

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.PI
import kotlin.math.cos

object MapParts {
    /** What a marker, line or circle may be coloured. */
    val COLORS = listOf("red", "orange", "yellow", "green", "blue", "purple")

    data class Point(val latitude: Double, val longitude: Double)

    /** A pin: its [label] and [detail], and what stands in it ([badge]: a number, letter or emoji). */
    data class Marker(val at: Point, val label: String, val detail: String, val badge: String, val color: String)

    data class Line(val points: List<Point>, val color: String, val dashed: Boolean)

    /** A circle around [center], [radius] metres wide on each side. */
    data class Circle(val center: Point, val radius: Double, val color: String)

    data class Bounds(val southWest: Point, val northEast: Point)

    /** Everything on one map. */
    data class Content(val markers: List<Marker>, val lines: List<Line>, val circles: List<Circle>) {
        val isEmpty: Boolean get() = markers.isEmpty() && lines.isEmpty() && circles.isEmpty()
    }

    /** The longest badge that fits a pin, in characters as the owner sees them. */
    const val MAX_BADGE = 3

    /**
     * What show_map puts in the chat for its [args] (the Map component's
     * properties): a surface of its own, [surfaceId], which show_ui can
     * change later. Throws [UiError] with everything the model can fix.
     */
    fun show(args: JsonObject, surfaceId: String): UiChange {
        val root = JsonObject(mapOf("id" to JsonPrimitive(Surface.ROOT), "component" to JsonPrimitive(PrismCatalog.map.name)) + args)
        val surface = Surface(surfaceId, components = listOf(root))
        val errors = PrismCatalog.validate(surface)
        if (errors.isNotEmpty()) throw UiError(errors.joinToString("; "))
        return UiChange(created = surface)
    }

    /** The map's raw properties (as written or bound); what has no place on a map is left out. */
    fun read(markers: Any?, lines: Any?, circles: Any?): Content = Content(
        items(markers).mapNotNull { o ->
            Marker(point(o) ?: return@mapNotNull null, text(o["label"]), text(o["detail"]), badge(text(o["badge"])), color(o["color"]))
        },
        items(lines).mapNotNull { o ->
            val points = items(o["points"]).mapNotNull(::point)
            if (points.size < 2) null else Line(points, color(o["color"], "blue"), o["dashed"] == true)
        },
        items(circles).mapNotNull { o ->
            val radius = number(o["radius"])?.takeIf { it > 0 } ?: return@mapNotNull null
            Circle(point(o) ?: return@mapNotNull null, radius, color(o["color"], "blue"))
        },
    )

    /** The smallest box around all of [content]; null when it is empty. */
    fun bounds(content: Content): Bounds? {
        val points = content.markers.map { it.at } + content.lines.flatMap { it.points } + content.circles.flatMap { c ->
            val north = c.radius / METERS_PER_DEGREE
            // A degree of longitude is shorter away from the equator.
            val east = north / cos(c.center.latitude * PI / 180).coerceAtLeast(0.01)
            listOf(
                Point((c.center.latitude - north).coerceAtLeast(-90.0), (c.center.longitude - east).coerceAtLeast(-180.0)),
                Point((c.center.latitude + north).coerceAtMost(90.0), (c.center.longitude + east).coerceAtMost(180.0)),
            )
        }
        if (points.isEmpty()) return null
        return Bounds(
            Point(points.minOf { it.latitude }, points.minOf { it.longitude }),
            Point(points.maxOf { it.latitude }, points.maxOf { it.longitude }),
        )
    }

    /** What the map shows in words, for a screen reader and where no map can be drawn. */
    fun summary(content: Content): String = content.markers.filter { it.label.isNotEmpty() }
        .joinToString("; ") { m -> listOf(m.badge, m.label, m.detail).filter { it.isNotEmpty() }.joinToString(" ") }

    private const val METERS_PER_DEGREE = 111_320.0

    private fun items(raw: Any?): List<Map<*, *>> = (raw as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }

    private fun point(o: Map<*, *>): Point? {
        val latitude = number(o["latitude"])?.takeIf { it in -90.0..90.0 } ?: return null
        val longitude = number(o["longitude"])?.takeIf { it in -180.0..180.0 } ?: return null
        return Point(latitude, longitude)
    }

    private fun number(v: Any?): Double? = (v as? Number)?.toDouble()?.takeIf { it.isFinite() }

    private fun color(v: Any?, otherwise: String = "red"): String = (v as? String)?.takeIf { it in COLORS } ?: otherwise

    private fun text(v: Any?): String = when (v) {
        is String -> v.trim()
        is Number -> StatusParts.figure(v)
        else -> ""
    }

    /** [s] if a pin has room for it. An emoji can be several code points, joined ones even more. */
    private fun badge(s: String): String {
        val breaks = java.text.BreakIterator.getCharacterInstance().apply { setText(s) }
        var n = 0
        while (breaks.next() != java.text.BreakIterator.DONE) n++
        return if (n <= MAX_BADGE) s else ""
    }
}
