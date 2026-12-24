package at.quickme.prism.shared

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** A document that the owner's phone and watch both have: one of them writes it, the other reads it. */
class PairDocument<T>(val name: String, internal val serializer: KSerializer<T>) {
    /** [value] as text: two values that say the same are the same text. */
    fun encode(value: T): String = json.encodeToString(serializer, value)

    /** What [text] says, or null when this version of Prism can't read it. */
    fun decode(text: String): T? = try {
        json.decodeFromString(serializer, text)
    } catch (e: SerializationException) {
        null
    }

    private companion object {
        /** The two devices may run different versions of Prism. */
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
