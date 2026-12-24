// Where the chat's maps put markers, names and times (core/MapLayout.kt).
//
//   ./kotlin test -m android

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
    /** A map of 340 x 220 dp; a place's latitude and longitude are its distance from the top and the left. */
    private val size = Size(340.0, 220.0)
    private val logo = Box(0.0, 190.0, 78.0, 220.0)
    private val named = Size(80.0, 14.0)
    private val bubble = Size(70.0, 24.0)

    private fun place(top: Int, left: Int, label: String, badge: String = "") = Marker(Point(top / 1.0, left / 1.0), label, "", badge, "museum")

    private fun plan(content: Content) = MapLayout.plan(content, size, listOf(logo), { it.longitude to it.latitude }, { named }, { bubble })

    /** Everything that is written on the map. */
    private fun written(plan: MapLayout.Plan) =
        plan.pins.filter { it.name != null }.map { MapLayout.name(it.look, it.name!!, named).at(it.marker.at.longitude, it.marker.at.latitude) } +
            plan.times.map { MapLayout.time(it.side, bubble).at(it.at.longitude, it.at.latitude) }

    @Test
    fun placesHaveTheirNamesBesideThem() {
        val plan = plan(Content(listOf(place(60, 40, "Lentos"), place(100, 320, "Dom"), place(150, 150, "Café"), place(152, 158, "Bakery")), emptyList(), emptyList()))
        assertEquals(listOf(Look.PLACE, Look.PLACE, Look.PLACE, Look.DOT), plan.pins.map { it.look }, "one that would cover another is a dot")
        assertEquals(listOf(Side.RIGHT, Side.LEFT, Side.RIGHT, null), plan.pins.map { it.name }, "a name is where there is room for it")
        assertTrue(plan.times.isEmpty())
    }

    @Test
    fun aWayHasCirclesAtItsStopsAndAPinWhereItEnds() {
        val stops = listOf(Point(180.0, 160.0), Point(120.0, 140.0), Point(50.0, 180.0))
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
        val heads = plan.pins.map { it.look.box.at(it.marker.at.longitude, it.marker.at.latitude) }
        for ((i, box) in texts.withIndex()) {
            assertTrue(box.inside(Box(0.0, 0.0, size.width, size.height)) && !box.hits(logo), "$box is on the map and leaves Google's logo free")
            assertTrue(heads.none(box::hits) && texts.filterIndexed { n, _ -> n != i }.none(box::hits), "$box covers nothing")
        }
        assertTrue(plan(content.copy(lines = listOf(line.copy(way = null)))).times.isEmpty(), "no time for a route that isn't known")
    }

    @Test
    fun anIconSaysWhatSortOfPlaceItIs() {
        val kinds = listOf("local_cafe", "wine_bar", "sports_bar", "park", "sports_soccer", "shopping_bag", "museum", "wifi_4_bar", "").map { it to Kind.of(it) }
        assertEquals(listOf(Kind.FOOD, Kind.FOOD, Kind.FOOD, Kind.OUTDOORS, Kind.OUTDOORS, Kind.SHOP, Kind.OTHER, Kind.OTHER, Kind.OTHER), kinds.map { it.second }, "$kinds")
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
