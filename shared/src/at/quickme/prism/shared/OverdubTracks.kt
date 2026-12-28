package at.quickme.prism.shared

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** GitHub supplies names only. Construct download URLs here and verify every file with Overdub. */
class OverdubTracks(private val release: String, private val base: String) {
    val index = "https://api.github.com/repos/BierDav/prism/releases/tags/$release"

    fun names(body: ByteArray): List<String> =
        Json.parseToJsonElement(body.decodeToString()).jsonObject.getValue("assets").jsonArray.mapNotNull { item ->
            val asset = item.jsonObject
            if (asset["state"]?.jsonPrimitive?.content != "uploaded") return@mapNotNull null
            val name = asset["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
            if (!name.startsWith("$base-") || !name.endsWith(".ovd")) return@mapNotNull null
            name.removePrefix("$base-").removeSuffix(".ovd").takeIf(::isTrack)
        }.distinct().sorted()

    fun download(track: String): String {
        require(isTrack(track))
        return "https://github.com/BierDav/prism/releases/download/$release/$base-$track.ovd"
    }

    private fun isTrack(name: String) = name != "main" && TRACK.matches(name)

    private companion object {
        val TRACK = Regex("[a-z0-9][a-z0-9-]{0,47}")
    }
}
