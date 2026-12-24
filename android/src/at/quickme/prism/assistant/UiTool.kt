// show_ui: the model composes an interactive A2UI surface (a2ui.org, v1.0)
// from Prism's catalog when tapping beats typing — pick one of several
// contacts or rooms, confirm or tweak what it is about to do, a small form —
// and updates it later by its surfaceId. Its messages are checked against
// the catalog (core/UiActions.kt's ShowUi, core/PrismCatalog.kt), with every
// problem in the tool's error so the model can fix them; the owner's taps
// come back as the next turn (AssistantSession.act). And show_map: a map
// alone, for every tier, also those without show_ui.

package at.quickme.prism.assistant

import android.content.Context
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.MapParts
import at.quickme.prism.assistant.core.PrismCatalog
import at.quickme.prism.assistant.core.ShowUi
import at.quickme.prism.assistant.core.Surface
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.UiError
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive

/**
 * show_ui; [shown] is the model's own surface with that surfaceId, if any,
 * [taken] says whether a tool's card has it (show_ui can't touch those), and
 * [card] whether a tool's card has the name a ToolResult gives.
 */
internal fun uiTools(maps: MapCheck, shown: (String) -> Surface?, taken: (String) -> Boolean, card: (String) -> Boolean): List<AssistantTool> = listOf(
    object : AssistantTool(
        Tools.SHOW_UI,
        "Show the owner an interactive surface in the chat (A2UI v1.0, catalog ${PrismCatalog.ID}) when tapping beats typing: " +
            "pick one of several contacts, rooms or options; confirm or adjust what you are about to do; a short form. " +
            "Send A2UI messages: createSurface {surfaceId, components: a flat list with one component whose id is \"root\", dataModel, " +
            "sendDataModel: true for inputs}; later updateComponents, updateDataModel {surfaceId, path, value} or deleteSurface on the same surfaceId. " +
            "Components: {\"id\", \"component\", …properties}; children and child name ids. Bind with {\"@path\": \"/x\"}; inputs write the data model. " +
            "A Button's action {\"event\": {\"name\", \"context\": {…values or bindings}, \"userMessage\": \"Picked: Anna (mobile)\"}} " +
            "comes back as the owner's next message, with the data model when sendDataModel; nothing on a surface acts by itself " +
            "(for a link, send an event and then call open_url). Keep it small. Catalog: " + PrismCatalog.describe(),
        required = listOf(
            ToolParameterDescriptor(
                "messages",
                "A2UI v1.0 messages, in order, e.g. [{\"createSurface\": {\"surfaceId\": \"pick\", \"components\": […], \"dataModel\": {…}}}]",
                ToolParameterType.List(ToolParameterType.Object(emptyList(), emptyList(), true, null)),
            ),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val change = try {
                ShowUi.plan(args.json, shown, taken = taken, card = card)
            } catch (e: UiError) {
                throw ToolArgumentException(e.message ?: "The surface wasn't shown.")
            }
            val routes = (listOfNotNull(change.created) + change.updated).flatMap { it.components }
                .filter { (it["component"] as? JsonPrimitive)?.content == "Map" }
                .flatMap { maps.routes(MapParts.read(it["markers"], it["lines"], it["circles"])) }
            return ToolOutput((listOf(change.summary()) + routes).joinToString("\n"), ui = change)
        }
    },
)

private fun objects(name: String, description: String) =
    ToolParameterDescriptor(name, description, ToolParameterType.List(ToolParameterType.Object(emptyList(), emptyList(), true, null)))

/**
 * show_map: places marked on a map in the chat (PrismCatalog.map). What a
 * marker takes is in the description: prism_run's catalog shows the model
 * only that and the parameters' names.
 */
internal fun mapTool(maps: MapCheck): AssistantTool = object : AssistantTool(
    Tools.SHOW_MAP,
    "Show a map in the chat with places marked on it: a trip, several places to choose from, what is near what. " +
        "It opens no app and starts no navigation. Take coordinates from a tool's result, never from memory. " +
        "markers: [{latitude, longitude, label, detail?, icon? (in the marker, and it gives the colour: a Material Symbols name for what the place is, such as museum, restaurant, church, park, hotel or train), " +
        "badge? (shown in the icon's place: a number or a letter, at most ${MapParts.MAX_BADGE} characters)}]; give each an icon, and number them too when the order matters. " +
        "lines: [{points: [{latitude, longitude}], route? (${MapParts.TRAVEL.joinToString(" or ")})}]: with route the line follows the streets through its points in order " +
        "(2 to ${MapParts.MAX_STOPS}), and the result says how far it is and how long it takes; without, it joins them straight, dotted. For a walk or a drive use route; its stops are circles with their number, its end a pin with a dot. " +
        "circles (areas): [{latitude, longitude, radius (metres)}].",
    required = listOf(objects("markers", "The places")),
    optional = listOf(objects("lines", "Lines between places"), objects("circles", "Areas")),
) {
    override suspend fun run(args: Args): ToolOutput {
        val change = try {
            MapParts.show(args.json, "map" + System.currentTimeMillis().toString(36))
        } catch (e: UiError) {
            throw ToolArgumentException(e.message ?: "The map wasn't shown.")
        }
        val routes = maps.routes(MapParts.read(args.json["markers"], args.json["lines"], args.json["circles"]))
        return ToolOutput((listOf("The map is in the chat (surface \"${change.created?.surfaceId}\").") + routes).joinToString("\n"), ui = change)
    }
}

/** What the model is told about a map it shows, by show_map or show_ui: [icons] are the names a pin can have, [route] finds a line's way. */
internal class MapCheck(private val icons: suspend () -> Set<String>, private val route: suspend (MapParts.Line) -> MapParts.Route) {
    constructor(app: Context) : this({ ChatLabeler.iconNames(app).toSet() }, { MapRoutes.of(app, it) })

    /** A sentence for each route on [content]; throws when a pin's icon doesn't exist. */
    suspend fun routes(content: MapParts.Content): List<String> {
        val named = content.markers.map { it.icon }.filter { it.isNotEmpty() }
        val unknown = if (named.isEmpty()) named else named - icons()
        if (unknown.isNotEmpty()) throw ToolArgumentException("There is no Material Symbols icon called ${unknown.joinToString(", ")}: use another name, or a badge.")
        return content.lines.filter { it.route != null }.map { line ->
            try {
                "Route: ${route(line).summary}."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "A route wasn't found (${e.message}): its points are joined by a dotted straight line instead. Tell the owner."
            }
        }
    }
}
