// The Map component of Prism's catalog (PrismCatalog.map): what show_ui may
// put on a map, checked by PrismCatalog.validate, and what is drawn of it
// (MapParts).
//
//   ./gradlew :android:testAndroidHostTest

package at.quickme.prism

import at.quickme.prism.assistant.core.MapParts
import at.quickme.prism.assistant.core.MapParts.Point
import at.quickme.prism.assistant.core.PrismCatalog
import at.quickme.prism.assistant.core.Surface
import at.quickme.prism.assistant.core.ThreadStatus
import at.quickme.prism.assistant.core.UiError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.tan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MapPartsTest {
    private fun errors(properties: String): List<String> {
        val raw = """{"surfaceId":"m","catalogId":"${PrismCatalog.ID}","components":[{"id":"root","component":"Map",$properties}],"dataModel":{}}"""
        return PrismCatalog.validate(Json.decodeFromJsonElement(Surface.serializer(), Json.parseToJsonElement(raw) as JsonObject))
    }

    private val lentos = """{"latitude":48.3085,"longitude":14.2888,"label":"Lentos","detail":"10–18","icon":"museum"}"""

    @Test
    fun takesMarkersLinesAndCirclesOrBindings() {
        assertEquals(emptyList(), errors(""""markers":[$lentos,{"latitude":48.3,"longitude":14.3,"label":"Hotel"}],
            "lines":[{"points":[{"latitude":48.3,"longitude":14.3},{"latitude":48.31,"longitude":14.28}],"route":"walk"}],
            "circles":[{"latitude":48.3,"longitude":14.3,"radius":500}]"""))
        assertEquals(emptyList(), errors(""""markers":{"@path":"/places"}"""))
    }

    @Test
    fun saysWhatTheModelCanFix() {
        for ((properties, want) in listOf(
            """"lines":[]""" to "needs \"markers\"",
            """"markers":[]""" to "at least one marker",
            """"markers":[{"latitude":48.3,"longitude":14.3}]""" to "markers[0] needs a \"label\"",
            """"markers":[{"latitude":98.3,"longitude":14.3,"label":"x"}]""" to "latitude 98.3 must be from -90 to 90",
            """"markers":[{"latitude":"48.3","longitude":14.3,"label":"x"}]""" to "markers[0].latitude must be a number",
            """"markers":[{"lat":48.3,"longitude":14.3,"label":"x"}]""" to "has no \"lat\"; it takes latitude, longitude, label",
            """"markers":[$lentos],"lines":[{"points":[{"latitude":1,"longitude":1},{"latitude":2,"longitude":1}],"route":"fly"}]""" to "walk, drive",
            """"markers":"Linz"""" to "a list of {latitude",
            """"markers":[$lentos],"lines":[{"points":[{"latitude":1,"longitude":1}]}]""" to "at least two points",
            """"markers":[$lentos],"lines":[{"route":"walk","points":[${List(13) { """{"latitude":1,"longitude":$it}""" }.joinToString(",")}]}]""" to "a route takes at most 12 points",
            """"markers":[$lentos],"circles":[{"latitude":1,"longitude":1,"radius":0}]""" to "radius must be above 0",
        )) assertTrue(errors(properties).any { want in it }, "$want: ${errors(properties)}")
    }

    @Test
    fun showMapPutsASurfaceInTheChat() {
        fun args(json: String) = Json.parseToJsonElement(json) as JsonObject
        val shown = MapParts.show(args("""{"markers":[$lentos]}"""), "map1")
        assertEquals("map1", shown.created?.surfaceId)
        assertEquals(emptyList(), PrismCatalog.validate(shown.created!!))
        assertFalse(shown.trusted, "show_ui may change it")
        val e = assertFailsWith<UiError> { MapParts.show(args("""{"markers":[{"latitude":1,"label":"x"}],"zoom":3}"""), "map2") }
        assertTrue("needs a \"longitude\"" in e.message!! && "no property \"zoom\"" in e.message!!, e.message)
    }

    @Test
    fun aThreadsStatusHasNoMap() = assertFalse(PrismCatalog.map.name in ThreadStatus.DISPLAY_ONLY)

    @Test
    fun theModelIsToldWhatAMarkerTakes() =
        assertTrue("Map(markers*: [{latitude*, longitude*, label*, detail, badge, icon}], lines: [{points*: [{latitude*, longitude*}], route: walk|drive}]" in PrismCatalog.describe(), PrismCatalog.describe())

    private fun at(latitude: Any?, longitude: Any?, vararg more: Pair<String, Any?>) = mapOf("latitude" to latitude, "longitude" to longitude, *more)

    @Test
    fun boundValuesWithoutAPlaceAreLeftOut() {
        val c = MapParts.read(
            listOf(at(48.3, 14.3, "label" to "A", "badge" to 1.0), at(null, 14.3, "label" to "B"), at(100, 0, "label" to "C"), at(1, 2, "badge" to "long", "icon" to "museum"), "D"),
            listOf(mapOf("points" to listOf(at(1, 1), at(200, 1)))), listOf(at(1, 1, "radius" to -5)),
        )
        assertEquals(listOf(Point(48.3, 14.3), Point(1.0, 2.0)), c.markers.map { it.at })
        assertEquals(listOf("1", ""), c.markers.map { it.badge }, "a number is a badge, a word isn't")
        assertEquals(listOf("", "museum"), c.markers.map { it.icon })
        assertTrue(c.lines.isEmpty() && c.circles.isEmpty())
        assertTrue(MapParts.read(null, null, null).isEmpty)
    }

    @Test
    fun anEmojiOfSeveralCodePointsIsABadge() =
        assertEquals("🖼️", MapParts.read(listOf(at(1, 1, "badge" to "🖼️")), null, null).markers.single().badge)

    @Test
    fun allOfItIsInView() {
        assertNull(MapParts.bounds(MapParts.read(null, null, null)))
        val b = MapParts.bounds(MapParts.read(listOf(at(48.30, 14.30)), listOf(mapOf("points" to listOf(at(48.2, 14.1), at(48.3, 14.2)))), listOf(at(60, 14.3, "radius" to 1113.2))))!!
        assertEquals(48.2, b.southWest.latitude)
        assertEquals(14.1, b.southWest.longitude)
        assertEquals(60.01, b.northEast.latitude, 1e-6)
        assertEquals(14.32, b.northEast.longitude, 1e-4, "at 60° north a degree of longitude is half as long")
    }

    @Test
    fun everyPinIsWhollyOnTheMap() {
        fun bounds(vararg places: Pair<Double, Double>) = MapParts.bounds(MapParts.read(places.map { at(it.first, it.second) }, null, null))!!
        val linz = bounds(48.3053 to 14.2822, 48.3085 to 14.2888, 48.3004 to 14.2857, 48.3041 to 14.2869, 48.3131 to 14.2950)
        for (b in listOf(linz, bounds(48.2905 to 14.2912, 48.3108 to 14.2891), bounds(47.07 to 15.44, 48.21 to 16.37), bounds(-33.87 to 151.2, 48.2 to 16.4)))
            for ((width, height) in listOf(338.0 to 220.0, 411.0 to 850.0)) for ((world, whole) in listOf(195.0 to true, 256.0 to true, 256.0 to false)) {
                val camera = MapParts.camera(b, width, height, world, whole)
                if (whole) assertEquals(0.0, camera.zoom % 1, "lite mode rounds any other zoom")
                // Google's projection, in dp from the map's top left corner.
                fun x(p: Point) = width / 2 + (p.longitude - camera.center.longitude) / 360 * world * 2.0.pow(camera.zoom)
                fun mercator(p: Point) = ln(tan(PI / 4 + p.latitude * PI / 360)) / (2 * PI)
                fun y(p: Point) = height / 2 - (mercator(p) - mercator(camera.center)) * world * 2.0.pow(camera.zoom)
                assertTrue(x(b.southWest) > 13 && x(b.northEast) < width - 13, "$b is as wide as $width: $camera")
                assertTrue(y(b.northEast) > 34 && y(b.southWest) < height, "$b with its pins is as high as $height: $camera")
            }
        assertEquals(14.0, MapParts.camera(linz, 338.0, 220.0, 195.0, true).zoom, "as close as they fit")
        assertEquals(15.0, MapParts.camera(bounds(48.3 to 14.3), 338.0, 220.0, 195.0, true).zoom, "one place has a few streets around it")
    }

    @Test
    fun aRouteFollowsTheStreetsOnceItsWayIsKnown() {
        val args = Json.parseToJsonElement("""{"lines":[{"points":[{"latitude":38.5,"longitude":-120.2},{"latitude":43.252,"longitude":-126.453}],"route":"walk"},{"points":[{"latitude":1,"longitude":1},{"latitude":2,"longitude":2}]}]}""") as JsonObject
        val c = MapParts.read(null, args["lines"], null)
        assertEquals(listOf("walk", null), c.lines.map { it.route }, "read from JSON as from what the renderer resolves")
        // The example of Google's description of the format.
        val route = MapParts.route("""{"distance_meters":3291,"duration_seconds":2721,"travel":"walk","url":"https://maps.google.com/dir","polyline":"_p~iF~ps|U_ulLnnqC_mqNvxq`@"}""")
        assertEquals(listOf(Point(38.5, -120.2), Point(40.7, -120.95), Point(43.252, -126.453)), route.path)
        assertEquals(45, route.minutes)
        assertEquals("3.3 km, 45 min on foot, without live traffic ([Google Maps](https://maps.google.com/dir))", route.summary)
        val drawn = MapParts.Content(emptyList(), listOf(c.lines[0].copy(way = route)), emptyList())
        assertEquals(Point(38.5, -126.453), MapParts.bounds(drawn)!!.southWest)
        assertFailsWith<IllegalArgumentException>("a route without a line isn't drawn") { MapParts.route("""{"distance_meters":1,"duration_seconds":1}""") }
    }

    @Test
    fun saysInWordsWhatItShows() = assertEquals(
        "1 Lentos 10–18; Hotel",
        MapParts.summary(MapParts.read(listOf(at(1, 1, "label" to "Lentos", "detail" to "10–18", "badge" to "1"), at(1, 1, "label" to "Hotel")), null, null)),
    )
}
