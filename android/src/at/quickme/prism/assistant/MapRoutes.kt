// The routes on the chat's maps (core/MapParts.kt: a line's route): their way
// along the streets, from Google through the gateway's maps__compute_route.
// A chat stores only a route's stops, as Google's terms don't let an app keep
// the way itself; it stays in memory and is asked for again when an older
// chat shows its map.

package at.quickme.prism.assistant

import android.content.Context
import android.util.Log
import android.util.LruCache
import at.quickme.prism.assistant.core.MapParts
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal object MapRoutes {
    private val kept = LruCache<MapParts.Line, MapParts.Route>(40)

    /** [line]'s route; throws with the reason when there is none. */
    suspend fun of(app: Context, line: MapParts.Line): MapParts.Route = kept[line] ?: MapParts.route(
        Integrations.call(
            app, "maps__compute_route",
            buildJsonObject {
                putJsonArray("points") {
                    for (p in line.points) addJsonObject { put("latitude", p.latitude); put("longitude", p.longitude) }
                }
                put("travel", line.route)
                put("shape", true)
            },
            limit = null,
        ),
    ).also { kept.put(line, it) }

    /** [content] with the ways known by now. */
    fun known(content: MapParts.Content): MapParts.Content =
        content.copy(lines = content.lines.map { l -> l.copy(path = kept[l]?.path) })

    /** [content] with every way that can be had; a line without one stays straight. */
    suspend fun load(app: Context, content: MapParts.Content): MapParts.Content {
        for (line in content.lines) if (line.route != null) try {
            of(app, line)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("PrismMap", "no route: " + e.message)
        }
        return known(content)
    }
}
