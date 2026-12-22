// Which app each button of a TV's remote opens (the setting remote_buttons,
// docs/remote-buttons.md): a JSON object from the button's Linux scan code,
// as `getevent` shows it, to the app's package:
//
//   {"377": "io.github.bierdav.quay"}
//
// By scan code, not Android key code: several app buttons can share one key
// code. Pure Kotlin on the JVM (test/RemoteButtonMapTest.kt).

package at.quickme.prism.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

object RemoteButtonMap {
    /** The scan codes and their apps' packages; none for "". Throws IllegalArgumentException when it is malformed. */
    fun parse(value: String): Map<Int, String> {
        if (value.isBlank()) return emptyMap()
        return Json.parseToJsonElement(value).jsonObject.entries.associate { (code, app) ->
            // 0 is what Android gives a key without a scan code.
            val scan = requireNotNull(code.toIntOrNull()?.takeIf { it > 0 }) { "not a scan code: $code" }
            val name = app.jsonPrimitive.content
            require(app.jsonPrimitive.isString && name.isNotBlank()) { "no package for $code" }
            scan to name
        }
    }
}
