// What stands where on the chat's maps, learnt from Google Maps, which draws a
// map of places to choose from differently from a map of a way to go:
//
//  - Places: small round markers with an icon or a number, their names beside
//    them. One that would cover another shrinks to a dot.
//  - A way: circles where it starts and stops, a pin with nothing but a dot
//    where it ends, and how long it takes in a bubble on the line.
//
// Names and times go where they cover nothing, or aren't shown. No Android
// here (android/test/MapLayoutTest.kt); drawn by a2ui/MapInk.kt.

package at.quickme.prism.assistant.core

import at.quickme.prism.assistant.core.MapParts.Content
import at.quickme.prism.assistant.core.MapParts.Line
import at.quickme.prism.assistant.core.MapParts.Marker
import at.quickme.prism.assistant.core.MapParts.Point
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot

object MapLayout {
    /** How a place is marked; [box] is what it takes up around its place, in dp. */
    enum class Look(val box: Box) {
        PLACE(Box(-13.0, -29.0, 13.0, 0.0)),
        DOT(Box(-5.0, -5.0, 5.0, 5.0)),
        STOP(Box(-10.0, -10.0, 10.0, 10.0)),
        END(Box(-12.0, -34.0, 12.0, 0.0)),
    }

    enum class Side { RIGHT, LEFT, BELOW }

    /** What sort of place a marker is, which gives it its colour, by the words in its icon's name. */
    enum class Kind(vararg names: String) {
        FOOD(
            "restaurant", "cafe", "coffee", "dining", "bakery", "food", "fastfood", "meal", "rice", "grill", "pizza", "icecream", "cake", "liquor", "nightlife", "tapas", "bento", "soup",
            "local_bar", "wine_bar", "sports_bar", "table_bar",
        ),
        OUTDOORS(
            "park", "forest", "nature", "grass", "hiking", "landscape", "mountain", "beach", "pool", "camping", "playground", "attractions", "pets", "florist",
            "sports", "stadium", "golf", "surfing", "kayaking", "rowing", "scuba", "sailing", "skiing", "snowboarding", "sledding",
        ),
        SHOP("shop", "shopping", "store", "storefront", "mall", "grocery", "pharmacy", "apparel", "checkroom"),
        OTHER;

        private val names = names.toSet()

        companion object {
            fun of(icon: String): Kind = entries.firstOrNull { icon in it.names || icon.split('_').any(it.names::contains) } ?: OTHER
        }
    }

    data class Size(val width: Double, val height: Double)

    data class Box(val left: Double, val top: Double, val right: Double, val bottom: Double) {
        fun at(x: Double, y: Double) = Box(left + x, top + y, right + x, bottom + y)
        fun hits(o: Box) = left < o.right && o.left < right && top < o.bottom && o.top < bottom
        fun has(x: Double, y: Double) = x in left..right && y in top..bottom
        fun inside(o: Box) = left >= o.left && top >= o.top && right <= o.right && bottom <= o.bottom
        /** A little smaller: two markers may touch. */
        fun shrunk(by: Double) = Box(left + by, top + by, right - by, bottom - by)
    }

    /** A marker, whether it is a [stop] on a way, and where its name stands, if there is room for it. */
    data class Pin(val marker: Marker, val look: Look, val stop: Boolean, val name: Side?)

    /** How long [line] takes, in a bubble beside its way [at] a point of it. */
    data class Time(val line: Line, val at: Point, val side: Side)

    data class Plan(val pins: List<Pin>, val times: List<Time>)

    /** Where a name of [size] stands beside a place marked with [look], around that place. */
    fun name(look: Look, side: Side, size: Size): Box {
        val middle = (look.box.top + if (look == Look.PLACE) -3.0 else look.box.bottom) / 2
        return when (side) {
            Side.RIGHT -> Box(look.box.right + GAP, middle - size.height / 2, look.box.right + GAP + size.width, middle + size.height / 2)
            Side.LEFT -> Box(look.box.left - GAP - size.width, middle - size.height / 2, look.box.left - GAP, middle + size.height / 2)
            Side.BELOW -> Box(-size.width / 2, look.box.bottom + GAP / 2, size.width / 2, look.box.bottom + GAP / 2 + size.height)
        }
    }

    /** Where a bubble of [size] stands beside its point of the way; its tail bridges the [TAIL] between them. */
    fun time(side: Side, size: Size): Box =
        if (side == Side.LEFT) Box(-TAIL - size.width, -size.height - TAIL / 2, -TAIL, -TAIL / 2) else Box(TAIL, -size.height - TAIL / 2, TAIL + size.width, -TAIL / 2)

    /**
     * [content] on a map of [size], where a place is [at] (in dp from the top left corner). [taken] is what the map
     * itself shows there: Google's logo, a button. [names] and [times] measure what is written.
     */
    fun plan(content: Content, size: Size, taken: List<Box>, at: (Point) -> Pair<Double, Double>, names: (Marker) -> Size, times: (Line) -> Size): Plan {
        val map = Box(0.0, 0.0, size.width, size.height).shrunk(3.0)
        val routes = content.lines.filter { it.route != null }
        val ways = routes.associateWith { l -> trace(l.way?.path ?: l.points, map, at) }
        fun Box.at(p: Point) = at(p).let { (x, y) -> at(x, y) }
        /** How much of the ways [box] covers. */
        fun covers(box: Box) = ways.values.sumOf { way -> way.count { box.has(it.x, it.y) } }

        // A route's stops, also those without a marker; the end first, then the start, as they matter most.
        val stops = LinkedHashMap<Marker, Look>()
        for ((n, l) in routes.withIndex()) for (i in listOf(l.points.lastIndex) + l.points.indices) {
            val p = l.points[i]
            val m = content.markers.minByOrNull { apart(it.at, p) }?.takeIf { apart(it.at, p) < NEAR } ?: Marker(p, "", "", "", "")
            // A trip in several legs ends where no later one goes on.
            val end = i == l.points.lastIndex && routes.drop(n + 1).none { apart(it.points.first(), p) < NEAR }
            if (m !in stops || end) stops[m] = if (end) Look.END else Look.STOP
        }
        val heads = mutableListOf<Box>()
        // From north to south: a marker stands above its place, so a dot south of it doesn't lie on it.
        val places = content.markers.filter { it !in stops }.sortedByDescending { it.at.latitude }
        val pins = (stops.toList().sortedByDescending { it.second == Look.END } + places.map { it to Look.PLACE }).map { (m, look) ->
            val box = look.box.at(m.at)
            // A place that would cover one before it steps back; where a way ends is always shown.
            val fits = look == Look.END || heads.none { it.shrunk(3.0).hits(box) }
            (if (fits) look else Look.DOT).let { heads += it.box.at(m.at); Pin(m, it, m in stops, null) }
        }

        val full = (taken + heads).toMutableList()
        val bubbles = routes.filter { it.way != null }.mapNotNull { l ->
            val way = ways.getValue(l)
            val wanted = if (way.isEmpty()) emptyList() else listOf(0.5, 0.4, 0.6, 0.3, 0.7, 0.2, 0.8, 0.1, 0.9).flatMap { share ->
                val spot = way[(share * way.lastIndex).toInt()]
                // Its tail points at the way, not at a stop.
                if (heads.any { it.shrunk(-6.0).has(spot.x, spot.y) }) emptyList()
                else listOf(Side.RIGHT, Side.LEFT).map { Time(l, spot.place, it) to time(it, times(l)).at(spot.x, spot.y) }
            }
            // Nearest to the middle, a little away from everything else; touching the way is no harm.
            wanted.filter { (_, box) -> box.inside(map) && full.none { it.shrunk(-5.0).hits(box) } }.minByOrNull { (_, box) -> covers(box) / 4 }?.let { full += it.second; it.first }
        }
        val named = pins.map { pin ->
            if (pin.marker.label.isEmpty() || pin.look == Look.DOT) return@map pin
            val wanted = Side.entries.map { it to name(pin.look, it, names(pin.marker)).at(pin.marker.at) }
            wanted.filter { (_, box) -> box.inside(map) && full.none(box::hits) }.minByOrNull { (_, box) -> covers(box) }
                ?.let { full += it.second; pin.copy(name = it.first) } ?: pin
        }
        return Plan(named, bubbles)
    }

    private class Spot(val place: Point, val x: Double, val y: Double)

    /** [path] in steps of a few dp, as far as it is on the [map]. */
    private fun trace(path: List<Point>, map: Box, at: (Point) -> Pair<Double, Double>): List<Spot> = buildList {
        for ((a, b) in path.map { p -> at(p).let { (x, y) -> Spot(p, x, y) } }.zipWithNext()) {
            if (!Box(minOf(a.x, b.x), minOf(a.y, b.y), maxOf(a.x, b.x), maxOf(a.y, b.y)).hits(map)) continue
            val steps = ceil(hypot(b.x - a.x, b.y - a.y) / 5).toInt().coerceIn(1, 1000)
            for (i in 0..<steps) {
                fun between(from: Double, to: Double) = from + (to - from) * i / steps
                val x = between(a.x, b.x)
                val y = between(a.y, b.y)
                if (map.has(x, y)) add(Spot(Point(between(a.place.latitude, b.place.latitude), between(a.place.longitude, b.place.longitude)), x, y))
            }
        }
    }

    /** How far [a] is from [b], in degrees of latitude. */
    private fun apart(a: Point, b: Point) = hypot(a.latitude - b.latitude, (a.longitude - b.longitude) * cos(a.latitude * PI / 180))

    /** Two places this close (some 50 m) are the same: tools round differently. */
    private const val NEAR = 0.0005
    private const val GAP = 4.0
    const val TAIL = 9.0
}
