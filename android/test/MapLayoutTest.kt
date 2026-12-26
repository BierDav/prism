// Where the chat's maps put markers, names and times (core/MapLayout.kt).
//
//   ./gradlew :android:testAndroidHostTest

package at.quickme.prism

import at.quickme.prism.assistant.core.MapLayout
import at.quickme.prism.assistant.core.MapLayout.Box
import at.quickme.prism.assistant.core.MapLayout.Kind
import at.quickme.prism.assistant.core.MapLayout.Look
import at.quickme.prism.assistant.core.MapLayout.Side
import at.quickme.prism.assistant.core.MapLayout.Size
import at.quickme.prism.assistant.core.MapParts
import at.quickme.prism.assistant.core.MapParts.Content
import at.quickme.prism.assistant.core.MapParts.Line
import at.quickme.prism.assistant.core.MapParts.Marker
import at.quickme.prism.assistant.core.MapParts.Point
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MapLayoutTest {
    /** A map of 340 x 220 dp around the equator, one degree to a dp. */
    private val size = Size(340.0, 220.0)
    private val logo = Box(0.0, 190.0, 78.0, 220.0)
    private val named = Size(80.0, 14.0)
    private val bubble = Size(70.0, 24.0)

    /** The place shown so many dp from the map's top and left edges. */
    private fun spot(top: Int, left: Int) = Point(110.0 - top, left.toDouble())

    private fun x(p: Point) = p.longitude
    private fun y(p: Point) = 110.0 - p.latitude

    private fun place(top: Int, left: Int, label: String, badge: String = "") = Marker(spot(top, left), label, "", badge, "museum")

    private fun plan(content: Content) = MapLayout.plan(content, size, listOf(logo), { x(it) to y(it) }, { named }, { bubble })

    /** Everything that is written on the map. */
    private fun written(plan: MapLayout.Plan) =
        plan.pins.filter { it.name != null }.map { MapLayout.name(it.look, it.name!!, named).at(x(it.marker.at), y(it.marker.at)) } +
            plan.times.map { MapLayout.time(it.side, bubble).at(x(it.at), y(it.at)) }

    @Test
    fun placesHaveTheirNamesBesideThem() {
        val plan = plan(Content(listOf(place(60, 40, "Lentos"), place(100, 320, "Dom"), place(150, 150, "Café"), place(152, 158, "Bakery")), emptyList(), emptyList()))
        assertEquals(listOf(Look.PLACE, Look.PLACE, Look.PLACE, Look.DOT), plan.pins.map { it.look }, "one that would cover another is a dot")
        assertEquals(listOf(Side.RIGHT, Side.LEFT, Side.RIGHT, null), plan.pins.map { it.name }, "a name is where there is room for it")
        assertTrue(plan.times.isEmpty())
    }

    @Test
    fun aWayHasCirclesAtItsStopsAndAPinWhereItEnds() {
        val stops = listOf(spot(180, 160), spot(120, 140), spot(50, 180))
        val line = Line(stops, "walk", MapParts.Route(stops, 38, ""))
        val content = Content(listOf(place(180, 160, "Station", "1"), place(50, 180, "Lentos", "3"), place(60, 40, "Museum")), listOf(line), emptyList())
        val plan = plan(content)
        assertEquals(
            listOf("Lentos" to Look.END, "Station" to Look.STOP, "" to Look.STOP, "Museum" to Look.PLACE), plan.pins.map { it.marker.label to it.look },
            "a stop without a marker has a circle too",
        )
        assertEquals(line, plan.times.single().line)
        val texts = written(plan)
        assertEquals(4, texts.size)
        val heads = plan.pins.map { it.look.box.at(x(it.marker.at), y(it.marker.at)) }
        for ((i, box) in texts.withIndex()) {
            assertTrue(box.inside(Box(0.0, 0.0, size.width, size.height)) && !box.hits(logo), "$box is on the map and leaves Google's logo free")
            assertTrue(heads.none(box::hits) && texts.filterIndexed { n, _ -> n != i }.none(box::hits), "$box covers nothing")
        }
        assertTrue(plan(content.copy(lines = listOf(line.copy(way = null)))).times.isEmpty(), "no time for a route that isn't known")
    }

    @Test
    fun aTripInLegsEndsOnce() {
        val (a, b, c) = listOf(spot(180, 60), spot(120, 160), spot(60, 260))
        fun looks(vararg legs: Line) = plan(Content(listOf(place(180, 60, "A"), place(120, 160, "B"), place(60, 260, "C")), legs.toList(), emptyList())).pins.associate { it.marker.label to it.look }
        assertEquals(mapOf("A" to Look.STOP, "B" to Look.STOP, "C" to Look.END), looks(Line(listOf(a, b), "walk"), Line(listOf(b, c), "drive")))
        val legs = listOf(Line(listOf(a, b), "walk"), Line(listOf(b, c), "drive"))
        assertEquals(Look.END, plan(Content(emptyList(), legs, emptyList())).pins.first().look, "the end has room before the stops")
        assertEquals(mapOf("A" to Look.END, "B" to Look.STOP, "C" to Look.PLACE), looks(Line(listOf(a, b), "walk"), Line(listOf(b, a), "walk")), "there and back")
        // Two stops a street apart are still two.
        val near = listOf(Marker(b, "B", "", "2", ""), Marker(Point(b.latitude + 0.0003, b.longitude), "C", "", "3", ""))
        val close = plan(Content(near, listOf(Line(listOf(a, near[0].at, near[1].at), "walk")), emptyList()))
        assertEquals("C", close.pins.single { it.look == Look.END }.marker.label)
    }

    @Test
    fun anIconSaysWhatSortOfPlaceItIs() {
        val kinds = listOf("local_cafe", "fastfood", "wine_bar", "sports_bar", "park", "sports_soccer", "shopping_bag", "museum", "wifi_4_bar", "").map { it to Kind.of(it) }
        assertEquals(listOf(Kind.FOOD, Kind.FOOD, Kind.FOOD, Kind.FOOD, Kind.OUTDOORS, Kind.OUTDOORS, Kind.SHOP, Kind.OTHER, Kind.OTHER, Kind.OTHER), kinds.map { it.second }, "$kinds")
    }

    @Test
    fun whatHasNoRoomIsNotWritten() {
        val crowd = (0..5).map { place(100, 20 + 60 * it, "Place $it") }
        val plan = plan(Content(crowd, emptyList(), emptyList()))
        val texts = written(plan)
        assertTrue(texts.isNotEmpty() && texts.size < crowd.size, "${plan.pins}")
        for ((i, box) in texts.withIndex()) assertTrue(texts.drop(i + 1).none(box::hits), "$box")
    }
}
