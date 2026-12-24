// The actions installed apps offer through Android's AppFunctions, as Prism
// reads them (docs/app-actions.md, ADR 0008): one app function with its
// parameters and what it returns, from the metadata Android keeps for it.
//
// Android hands that metadata out as AppSearch documents. Both ways Prism has
// to them (assistant/AppActionRoutes.kt: AppFunctionManager, and `cmd
// app_function list-app-functions`) give the same JSON of them, which
// [AppFunctions.parse] reads: a package's functions
// ("AppFunctionStaticMetadata-<package>"), whether each is switched on
// ("AppFunctionRuntimeMetadata-<package>"), and the types they share
// ("AppFunctionComponentMetadataDocument-<package>"). Every property is a
// list there, whether it can hold several values or not.
//
// All of it is text from other apps: names and descriptions reach the model
// cut and marked as the app's own words, never as Prism's (AppActionText).
// No Android here (tested on a plain JVM: android/test/AppFunctionsTest.kt).

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** A value's type as an app declares it (androidx.appfunctions' AppFunctionDataTypeMetadata). */
data class AppType(
    val kind: Kind,
    val nullable: Boolean = false,
    val description: String = "",
    /** The values a text or whole number may have; empty: any. */
    val choices: List<String> = emptyList(),
    /** What a [Kind.LIST] holds. */
    val item: AppType? = null,
    /** An [Kind.OBJECT]'s fields. */
    val fields: List<AppField> = emptyList(),
    /** The shared type a [Kind.REFERENCE] names, or a [Kind.PARCELABLE]'s class. */
    val name: String = "",
    /** The types an [Kind.ALL_OF] puts together. */
    val parts: List<AppType> = emptyList(),
) {
    /** [codes]: AppFunctionDataTypeMetadata's TYPE_* constants (9 was a PendingIntent's before 1.0). */
    enum class Kind(vararg val codes: Int) {
        NOTHING(0), BOOLEAN(1), BYTES(2), OBJECT(3), DOUBLE(4), FLOAT(5), LONG(6), INT(7), TEXT(8), LIST(10),
        REFERENCE(11), ALL_OF(12), PARCELABLE(9, 13), ONE_OF(14), UNKNOWN,
        ;

        companion object {
            fun of(code: Int?): Kind = entries.firstOrNull { code != null && code in it.codes } ?: UNKNOWN
        }
    }
}

/** A parameter, or an object's field. */
data class AppField(val name: String, val type: AppType, val required: Boolean, val description: String = "")

/** One action an app offers. */
data class AppFunction(
    val pkg: String,
    /** The function's identifier, which Android runs it by ("com.example.FilmsService#play"). */
    val id: String,
    val description: String = "",
    val parameters: List<AppField> = emptyList(),
    val returns: AppType = AppType(AppType.Kind.NOTHING),
    val returnsDescription: String = "",
    /** The types the app's functions share, by name ([AppType.Kind.REFERENCE]). */
    val types: Map<String, AppType> = emptyMap(),
    /** The app has it switched on. */
    val enabled: Boolean = true,
    /** The predefined schema it implements ("media/play"), or "". */
    val schema: String = "",
) {
    /** The function's own name: "play" of "com.example.FilmsService#play". */
    val name: String = id.substringAfterLast('#').substringAfterLast('.').substringAfterLast('/')

    /** What the model calls it by: the package, which no other app can have, and the name ("com.example/play"). */
    val ref: String get() = "$pkg/$name"

    /** [type] with a reference followed and an all-of put together: never those two kinds. */
    fun resolve(type: AppType): AppType {
        var t = type
        repeat(MAX_DEPTH) {
            t = when (t.kind) {
                AppType.Kind.REFERENCE -> {
                    val target = types[t.name] ?: return AppType(AppType.Kind.UNKNOWN, t.nullable, t.description)
                    target.copy(nullable = t.nullable || target.nullable, description = t.description.ifEmpty { target.description })
                }
                AppType.Kind.ALL_OF -> {
                    val parts = t.parts.map { if (it.kind == AppType.Kind.REFERENCE) types[it.name] ?: it else it }
                    if (parts.any { it.kind != AppType.Kind.OBJECT }) return AppType(AppType.Kind.UNKNOWN, t.nullable, t.description)
                    AppType(AppType.Kind.OBJECT, t.nullable, t.description, fields = parts.flatMap { it.fields }.distinctBy { it.name })
                }
                else -> return t
            }
        }
        return AppType(AppType.Kind.UNKNOWN, t.nullable, t.description)
    }

    /** Whether Prism can give a value of [type] (JSON has no files, screens or bytes; a type that holds itself ends somewhere). */
    fun takes(type: AppType, depth: Int = 0): Boolean {
        val t = resolve(type)
        return depth < MAX_DEPTH && when (t.kind) {
            AppType.Kind.BOOLEAN, AppType.Kind.DOUBLE, AppType.Kind.FLOAT, AppType.Kind.LONG, AppType.Kind.INT, AppType.Kind.TEXT -> true
            AppType.Kind.LIST -> t.item != null && takes(t.item, depth + 1)
            AppType.Kind.OBJECT -> t.fields.all { !it.required || takes(it.type, depth + 1) }
            else -> false
        }
    }

    /** The [fields] Prism can fill in; an optional one it can't is left out. */
    fun usable(fields: List<AppField>, depth: Int = 0): List<AppField> = fields.filter { takes(it.type, depth) }

    /** Whether Prism can run it: every parameter it needs can be given. */
    val callable: Boolean get() = parameters.all { !it.required || takes(it.type) }

    companion object {
        /** How deep types may nest before Prism gives up on them. */
        const val MAX_DEPTH = 6
    }
}

object AppFunctions {
    /** The property of a result (and the key of its extras) that holds what the function returned. */
    const val RETURN = "androidAppfunctionsReturnValue"

    private const val STATIC = "AppFunctionStaticMetadata"
    private const val RUNTIME = "AppFunctionRuntimeMetadata"
    private const val COMPONENTS = "AppFunctionComponentMetadataDocument"

    /**
     * The functions in [text], `{"<package>": [documents…]}`. Left out: what
     * an agent on Android's allowlist couldn't call either (access levels
     * "self" and "system": the shell could, so Prism holds itself to the
     * same), functions tied to one of the app's open activities, and
     * functions that only name a schema without saying their parameters.
     */
    fun parse(text: String): List<AppFunction> {
        val root = Json.parseToJsonElement(text) as? JsonObject ?: return emptyList()
        return root.flatMap { (pkg, documents) -> (documents as? JsonArray)?.let { ofPackage(pkg, it) }.orEmpty() }
    }

    private fun ofPackage(pkg: String, documents: JsonArray): List<AppFunction> {
        val entries = documents.filterIsInstance<JsonObject>()
        val types = entries.mapNotNull { it.document(COMPONENTS) }
            .flatMap { it.objects("dataTypes") }
            .mapNotNull { d -> d.text("name")?.let { name -> d.objects("dataTypeMetadata").firstOrNull()?.let { name to type(it) } } }
            .toMap()
        return entries.mapNotNull { e ->
            val s = e.document(STATIC) ?: return@mapNotNull null
            if (s.text("accessLevel").let { it != null && it != "androidTrusted" }) return@mapNotNull null
            if (s.text("scope").let { it != null && it != "global" }) return@mapNotNull null
            val id = s.text("functionId") ?: return@mapNotNull null
            val response = s.objects("response").firstOrNull() ?: return@mapNotNull null
            AppFunction(
                pkg = pkg,
                id = id,
                description = s.text("description").orEmpty(),
                parameters = s.objects("parameters").mapNotNull { p ->
                    AppField(
                        p.text("name") ?: return@mapNotNull null,
                        p.objects("dataTypeMetadata").firstOrNull()?.let(::type) ?: AppType(AppType.Kind.UNKNOWN),
                        required = p.first("isRequired")?.booleanOrNull ?: true,
                        description = p.text("description").orEmpty(),
                    )
                },
                returns = response.objects("valueType").firstOrNull()?.let(::type) ?: AppType(AppType.Kind.NOTHING),
                returnsDescription = response.text("description").orEmpty(),
                types = types,
                enabled = enabled(e, s),
                schema = listOfNotNull(s.text("schemaCategory"), s.text("schemaName")).joinToString("/"),
            )
        }.distinctBy { it.id }
    }

    /** What the app set at run time (1 on, 2 off), else its default. */
    private fun enabled(entry: JsonObject, static: JsonObject): Boolean {
        var runtime = entry.document(RUNTIME)
        // The shell wraps the joined document in one of the same name.
        while (runtime != null) runtime = runtime.document(RUNTIME) ?: break
        return when (runtime?.first("enabled")?.intOrNull) {
            1 -> true
            2 -> false
            else -> static.first("enabledByDefault")?.booleanOrNull ?: true
        }
    }

    private fun type(t: JsonObject): AppType {
        val required = t["required"].texts().toSet()
        return AppType(
            kind = AppType.Kind.of(t.first("type")?.intOrNull),
            nullable = t.first("isNullable")?.booleanOrNull ?: false,
            description = t.text("description").orEmpty(),
            choices = t["enumValues"].texts(),
            item = t.objects("itemType").firstOrNull()?.let(::type),
            fields = t.objects("properties").mapNotNull { p ->
                val name = p.text("name") ?: return@mapNotNull null
                val of = p.objects("dataTypeMetadata").firstOrNull()?.let(::type) ?: AppType(AppType.Kind.UNKNOWN)
                AppField(name, of, required = name in required, description = p.text("description").orEmpty())
            },
            name = t.text("dataTypeReference") ?: t.text("objectQualifiedName").orEmpty(),
            parts = t.objects("allOf").map(::type),
        )
    }

    /** The document of [kind] in an entry, whose keys carry the package ("AppFunctionStaticMetadata-com.example"). */
    private fun JsonObject.document(kind: String): JsonObject? =
        entries.firstOrNull { it.key == kind || it.key.startsWith("$kind-") }?.value as? JsonObject

    private fun JsonObject.first(name: String): JsonPrimitive? = when (val v = this[name]) {
        is JsonArray -> v.firstOrNull() as? JsonPrimitive
        is JsonPrimitive -> v
        else -> null
    }

    private fun JsonObject.text(name: String): String? = first(name)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.objects(name: String): List<JsonObject> = when (val v = this[name]) {
        is JsonArray -> v.filterIsInstance<JsonObject>()
        is JsonObject -> listOf(v)
        else -> emptyList()
    }

    private fun JsonElement?.texts(): List<String> = when (this) {
        is JsonArray -> mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        is JsonPrimitive -> listOfNotNull(contentOrNull)
        else -> emptyList()
    }
}

/** How an app's own words reach the model: cut, on one line, and without anything that could pass for Prism's. */
object AppActionText {
    /** An action's description in a list. */
    const val SHORT = 160
    /** … and where the model reads the one it picked. */
    const val LONG = 1_200
    private const val FIELD = 300

    /** [text] on one line, without control characters, cut at [limit]. */
    fun line(text: String, limit: Int): String =
        text.replace(Regex("[\\p{Cntrl}\\s\\u2028\\u2029]+"), " ").replace(Regex("\\p{Cf}"), "").trim()
            .let { if (it.length > limit) it.take(limit).trimEnd() + "…" else it }

    /** A function's name as a name: nothing but letters, digits and underscores. */
    fun name(f: AppFunction): String = name(f.name)

    private fun name(name: String): String = name.filter { it.isLetterOrDigit() || it == '_' }.take(60)

    /** "play(id*, device)". */
    fun signature(f: AppFunction): String =
        f.usable(f.parameters).joinToString(", ", "${f.ref}(", ")") { it.name + if (it.required) "*" else "" }

    /** [f]'s parameters as a JSON Schema, for the model. */
    fun schema(f: AppFunction): JsonObject = objectSchema(f, f.parameters, "", 0)

    private fun objectSchema(f: AppFunction, fields: List<AppField>, description: String, depth: Int): JsonObject = buildJsonObject {
        val usable = f.usable(fields, depth)
        put("type", "object")
        if (description.isNotEmpty()) put("description", line(description, FIELD))
        put("properties", buildJsonObject { for (p in usable) put(p.name, typeSchema(f, p.type, p.description, depth + 1)) })
        usable.filter { it.required }.takeIf { it.isNotEmpty() }?.let { r ->
            put("required", buildJsonArray { r.forEach { add(JsonPrimitive(it.name)) } })
        }
    }

    private fun typeSchema(f: AppFunction, type: AppType, said: String, depth: Int): JsonObject {
        val t = f.resolve(type)
        val description = said.ifEmpty { t.description }
        if (t.kind == AppType.Kind.OBJECT) return objectSchema(f, t.fields, description, depth)
        return buildJsonObject {
            put("type", when (t.kind) {
                AppType.Kind.BOOLEAN -> "boolean"
                AppType.Kind.DOUBLE, AppType.Kind.FLOAT -> "number"
                AppType.Kind.LONG, AppType.Kind.INT -> "integer"
                AppType.Kind.LIST -> "array"
                else -> "string"
            })
            if (description.isNotEmpty()) put("description", line(description, FIELD))
            if (t.choices.isNotEmpty()) put("enum", buildJsonArray { t.choices.forEach { add(JsonPrimitive(it)) } })
            t.item?.let { put("items", typeSchema(f, it, "", depth + 1)) }
        }
    }

    /** What the app says [f] does and returns: its own words, in quotes they can't end. */
    fun quoted(f: AppFunction): String {
        val returned = line(f.returnsDescription.ifEmpty { f.resolve(f.returns).description }, FIELD)
        val said = line(f.description, LONG).ifEmpty { f.name } + if (returned.isEmpty()) "" else " Returns: $returned"
        return "\"" + said.replace('"', '\'') + "\""
    }

    /** What [f] returns: the fields it has. */
    fun returns(f: AppFunction): String = shape(f, f.returns, 0)

    private fun shape(f: AppFunction, type: AppType, depth: Int): String {
        val t = f.resolve(type)
        return when (t.kind) {
            AppType.Kind.NOTHING -> "nothing"
            AppType.Kind.OBJECT -> if (depth > 2) "object" else t.fields.joinToString(", ", "{", "}") { name(it.name) + when (f.resolve(it.type).kind) {
                AppType.Kind.OBJECT, AppType.Kind.LIST -> " " + shape(f, it.type, depth + 1)
                AppType.Kind.PARCELABLE -> " (" + shape(f, it.type, depth + 1) + ")"
                else -> ""
            } }
            AppType.Kind.LIST -> "list of " + (t.item?.let { shape(f, it, depth + 1) } ?: "values")
            AppType.Kind.PARCELABLE -> if (t.name == AppScreens.PENDING_INTENT) "a screen of the app to open" else name(t.name.substringAfterLast('.'))
            AppType.Kind.TEXT -> "text"
            AppType.Kind.BOOLEAN -> "true or false"
            AppType.Kind.UNKNOWN, AppType.Kind.ONE_OF, AppType.Kind.BYTES -> "data"
            else -> "a number"
        }
    }
}
