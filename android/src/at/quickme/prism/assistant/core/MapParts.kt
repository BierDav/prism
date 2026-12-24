// What the Map component (PrismCatalog.map) shows, read from its properties
// as the renderer resolves them: markers, lines and circles, and the part of
// the world that has them all in view. No Android here (tested on a plain
// JVM: android/test/MapPartsTest.kt); drawn by assistant/a2ui/MapUi.kt.

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sinh

object MapParts {
    /** How a route follows the streets. */
    val TRAVEL = listOf("walk", "drive")

    /** The most points a route takes; the gateway's compute_route takes no more. */
    const val MAX_STOPS = 12

    data class Point(val latitude: Double, val longitude: Double)

    /** A pin: its [label] and [detail], and what stands in it: [badge] (a number or a letter), else [icon] (a Material Symbols name). */
    data class Marker(val at: Point, val label: String, val detail: String, val badge: String, val icon: String)

    /** Joins [points] straight, or by [route] (one of [TRAVEL]) on its [way], once that is known (assistant/MapRoutes.kt). */
    data class Line(val points: List<Point>, val route: String?, val way: Route? = null)

    /** A route as the gateway's compute_route tells it: its [path], how many [minutes] it takes, and a [summary] for the model, with the link Google wants shown. */
    data class Route(val path: List<Point>, val minutes: Int, val summary: String)

    /** A circle around [center], [radius] metres wide on each side. */
    data class Circle(val center: Point, val radius: Double)

    data class Bounds(val southWest: Point, val northEast: Point)

    /** Where a map looks: [center] in its middle, at Google's [zoom], each level twice as close as the one before. */
    data class Camera(val center: Point, val zoom: Double)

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

    /** The map's raw properties (as written, bound or in JSON); what has no place on a map is left out. */
    fun read(markers: Any?, lines: Any?, circles: Any?): Content = Content(
        items(markers).mapNotNull { o ->
            Marker(point(o) ?: return@mapNotNull null, text(o["label"]), text(o["detail"]), badge(text(o["badge"])), text(o["icon"]))
        },
        items(lines).mapNotNull { o ->
            val points = items(o["points"]).mapNotNull(::point)
            if (points.size < 2) null else Line(points, text(o["route"]).takeIf { it in TRAVEL })
        },
        items(circles).mapNotNull { o ->
            val radius = number(o["radius"])?.takeIf { it > 0 } ?: return@mapNotNull null
            Circle(point(o) ?: return@mapNotNull null, radius)
        },
    )

    /** The smallest box around all of [content]; null when it is empty. */
    fun bounds(content: Content): Bounds? {
        val points = content.markers.map { it.at } + content.lines.flatMap { it.points + it.way?.path.orEmpty() } + content.circles.flatMap { c ->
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

    /**
     * The closest look at all of [bounds] on a map of [width] by [height] dp, whose [world] is so many dp wide at
     * zoom 0, with room for the pins, which stand above their places. A lite mode map has only [whole] zoom levels:
     * it rounds others, also to a closer one, which cuts pins off.
     */
    fun camera(bounds: Bounds, width: Double, height: Double, world: Double, whole: Boolean): Camera {
        // Google's map (Web Mercator) with the world one wide: 0 is its northern edge.
        fun y(latitude: Double) = sin(latitude.coerceIn(-85.0, 85.0) * PI / 180).let { 0.5 - ln((1 + it) / (1 - it)) / (4 * PI) }
        val (south, west) = bounds.southWest
        val (north, east) = bounds.northEast
        // Whole levels leave room by themselves, more often than not.
        val room = if (whole) 4 else 16
        val scale = minOf(
            (width - PIN_WIDTH - 2 * room).coerceAtLeast(1.0) / ((east - west) / 360),
            (height - PIN_HEIGHT - 2 * room).coerceAtLeast(1.0) / (y(south) - y(north)),
        )
        // One place has no extent: a few streets around it.
        val zoom = log2(scale / world).coerceIn(0.0, if (bounds.southWest == bounds.northEast) 15.0 else 18.0).let { if (whole) floor(it) else it }
        val middle = (y(south) + y(north)) / 2 - PIN_HEIGHT / 2 / (world * 2.0.pow(zoom))
        return Camera(Point(atan(sinh(PI * (1 - 2 * middle))) * 180 / PI, (west + east) / 2), zoom)
    }

    /** What the map shows in words, for a screen reader and where no map can be drawn. */
    fun summary(content: Content): String = content.markers.filter { it.label.isNotEmpty() }
        .joinToString("; ") { m -> listOf(m.badge, m.label, m.detail).filter { it.isNotEmpty() }.joinToString(" ") }

    /** compute_route's answer with its shape, as JSON; throws when there is none in it. */
    fun route(answer: String): Route {
        val o = Json.parseToJsonElement(answer).jsonObject
        val by = if (text(o["travel"]) == "walk") "on foot" else "by car"
        val km = String.format(Locale.ROOT, "%.1f km", number(o["distance_meters"])!! / 1000)
        val path = decode(text(o["polyline"]))
        require(path.size > 1) { "The route has no shape." }
        val minutes = (number(o["duration_seconds"])!! / 60).roundToInt()
        return Route(path, minutes, "$km, $minutes min $by, without live traffic ([Google Maps](${text(o["url"])}))")
    }

    /** Google's encoded polyline: each point's latitude and longitude as steps from the one before, in 1e-5 degrees. */
    private fun decode(s: String): List<Point> {
        var i = 0
        fun step(): Int {
            var value = 0
            var shift = 0
            do {
                val bits = s[i++].code - 63
                value = value or ((bits and 0x1f) shl shift)
                shift += 5
            } while (bits >= 0x20)
            return if (value and 1 != 0) (value shr 1).inv() else value shr 1
        }
        var latitude = 0
        var longitude = 0
        return buildList {
            while (i < s.length) {
                latitude += step()
                longitude += step()
                add(Point(latitude / 1e5, longitude / 1e5))
            }
        }
    }

    private const val METERS_PER_DEGREE = 111_320.0

    /** The size of the largest marker in dp (MapLayout.Look); its tip is on its place. */
    private const val PIN_WIDTH = 26.0
    private const val PIN_HEIGHT = 34.0

    private fun items(raw: Any?): List<Map<*, *>> = (raw as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }

    private fun point(o: Map<*, *>): Point? {
        val latitude = number(o["latitude"])?.takeIf { it in -90.0..90.0 } ?: return null
        val longitude = number(o["longitude"])?.takeIf { it in -180.0..180.0 } ?: return null
        return Point(latitude, longitude)
    }

    private fun number(v: Any?): Double? = when (v) {
        is Number -> v.toDouble()
        is JsonPrimitive -> if (v.isString) null else v.doubleOrNull
        else -> null
    }?.takeIf { it.isFinite() }

    private fun text(v: Any?): String = when (v) {
        is String -> v.trim()
        is JsonPrimitive -> v.contentOrNull.orEmpty().trim()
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
