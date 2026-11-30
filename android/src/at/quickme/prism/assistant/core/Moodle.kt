// Moodle's web services for the assistant (docs/quickme.md, "Moodle"): the
// form a call posts to {site}/webservice/rest/server.php, its errors, and
// what the model reads of the answers, trimmed to what matters. No Android
// here; assistant/MoodleTools.kt makes the calls.

package at.quickme.prism.assistant.core

import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

object Moodle {
    private val json = Json { ignoreUnknownKeys = true }

    /** Where every call goes, as JSON. */
    fun endpoint(site: String): String = site.trimEnd('/') + "/webservice/rest/server.php?moodlewsrestformat=json"

    /**
     * The POST body of [function] with [params]: Moodle's form encoding, where
     * a list is `name[0]=…` and an object `name[key]=…`, nested as deep as
     * they go. Booleans are 1 and 0.
     */
    fun form(token: String, function: String, params: JsonObject = JsonObject(emptyMap())): String {
        val out = ArrayList<Pair<String, String>>()
        out += "wstoken" to token
        out += "wsfunction" to function
        out += "moodlewsrestformat" to "json"
        fun flatten(name: String, v: JsonElement) {
            when (v) {
                is JsonNull -> {}
                is JsonPrimitive -> out += name to when (v.contentOrNull) {
                    "true" -> if (v.isString) "true" else "1"
                    "false" -> if (v.isString) "false" else "0"
                    else -> v.content
                }
                is JsonArray -> v.forEachIndexed { i, e -> flatten("$name[$i]", e) }
                is JsonObject -> v.forEach { (k, e) -> flatten("$name[$k]", e) }
            }
        }
        params.forEach { (k, v) -> flatten(k, v) }
        return out.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }
    }

    /** Moodle answers an error with HTTP 200 and `{"exception", "errorcode", "message"}`. */
    class Failure(val code: String, message: String) : Exception(message)

    /** The answer as JSON, or [Failure] when it is Moodle's error. */
    fun decode(body: String): JsonElement {
        val e = runCatching { json.parseToJsonElement(body) }.getOrNull()
            ?: throw Failure("", "Moodle didn't answer with JSON: ${body.take(200)}")
        if (e is JsonObject && (e["exception"] != null || e["errorcode"] != null)) {
            val code = e.str("errorcode")
            val message = e.str("message").ifEmpty { code }
            throw Failure(code, if (code == "invalidtoken") "Moodle refused the token (signed out?): $message" else "Moodle: $message")
        }
        return e
    }

    /** The site's `userid`, `fullname` and `sitename` (core_webservice_get_site_info). */
    fun siteInfo(body: String): Triple<Long, String, String> {
        val o = decode(body) as? JsonObject ?: throw Failure("", "Unexpected site info")
        return Triple(o.long("userid"), o.str("fullname"), o.str("sitename"))
    }

    /** core_calendar_get_action_events_by_timesort: what is due, soonest first. */
    fun upcoming(body: String, zone: ZoneId): String {
        val events = (decode(body) as? JsonObject)?.get("events") as? JsonArray ?: return "Nothing due."
        if (events.isEmpty()) return "Nothing due."
        return events.mapNotNull { it as? JsonObject }.joinToString("\n") { e ->
            val course = (e["course"] as? JsonObject)?.str("fullname").orEmpty()
            val action = (e["action"] as? JsonObject)?.str("name").orEmpty()
            listOf(
                time(e.long("timesort"), zone),
                e.str("activityname").ifEmpty { e.str("name") },
                course.takeIf { it.isNotEmpty() }?.let { "($it)" },
                e.str("modulename").takeIf { it.isNotEmpty() }?.let { "[$it]" },
                action.takeIf { it.isNotEmpty() }?.let { "to do: $it" },
                e.str("url").takeIf { it.isNotEmpty() },
            ).filterNotNull().filter { it.isNotEmpty() }.joinToString(" · ")
        }
    }

    /** A course of core_enrol_get_users_courses. */
    data class Course(val id: Long, val shortName: String, val fullName: String, val progress: Double?, val hidden: Boolean, val endDate: Long)

    fun courses(body: String): List<Course> =
        (decode(body) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { c ->
            Course(
                c.long("id"), c.str("shortname"), c.str("fullname"),
                (c["progress"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull(),
                c.str("hidden") == "true" || c.str("hidden") == "1",
                c.long("enddate"),
            )
        }

    fun coursesText(courses: List<Course>, nowSeconds: Long): String {
        if (courses.isEmpty()) return "No courses."
        val (current, past) = courses.filterNot { it.hidden }.partition { it.endDate == 0L || it.endDate > nowSeconds }
        fun line(c: Course) = "${c.fullName} (id ${c.id}, ${c.shortName})" + (c.progress?.let { " · %.0f%% done".format(Locale.ROOT, it) } ?: "")
        return buildString {
            append(current.joinToString("\n", transform = ::line).ifEmpty { "No current courses." })
            if (past.isNotEmpty()) append("\nEnded: ").append(past.joinToString(", ") { "${it.fullName} (id ${it.id})" })
        }
    }

    /** core_course_get_contents: sections and their activities, with dates and links; [limit] characters at most. */
    fun contents(body: String, zone: ZoneId, limit: Int = 8000): String {
        val sections = (decode(body) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        if (sections.isEmpty()) return "The course has no content."
        val text = buildString {
            for (s in sections) {
                if (s.str("visible") == "0") continue
                val modules = (s["modules"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                    .filterNot { it.str("visible") == "0" }
                appendLine("## " + s.str("name").ifEmpty { "Section ${s.long("section")}" })
                plain(s.str("summary")).takeIf { it.isNotEmpty() }?.let { appendLine(it.take(300)) }
                for (m in modules) {
                    val dates = (m["dates"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                        .joinToString(", ") { d -> plain(d.str("label")).trimEnd(':') + " " + time(d.long("timestamp"), zone) }
                    val files = (m["contents"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                        .filter { it.str("type") == "file" }.map { it.str("filename") }
                    append("- ").append(m.str("name")).append(" [").append(m.str("modname")).append("]")
                    if (dates.isNotEmpty()) append(" · ").append(dates)
                    if (files.isNotEmpty()) append(" · files: ").append(files.take(5).joinToString(", ")).append(if (files.size > 5) ", …" else "")
                    m.str("url").takeIf { it.isNotEmpty() }?.let { append(" · ").append(it) }
                    appendLine()
                }
            }
        }.trim()
        return if (text.length <= limit) text else text.take(limit) + "\n… (trimmed; ask for a section by name for more)"
    }

    /** gradereport_overview_get_course_grades with the courses' names. */
    fun gradesOverview(body: String, names: Map<Long, String>): String {
        val grades = ((decode(body) as? JsonObject)?.get("grades") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        if (grades.isEmpty()) return "No grades."
        return grades.joinToString("\n") { g ->
            val id = g.long("courseid")
            "${names[id] ?: "Course $id"} (id $id): ${g.str("grade").ifEmpty { "–" }}" +
                (g.str("rank").takeIf { it.isNotEmpty() && it != "0" }?.let { ", rank $it" } ?: "")
        }
    }

    /** gradereport_user_get_grade_items: one course's grade items. */
    fun gradeItems(body: String): String {
        val users = ((decode(body) as? JsonObject)?.get("usergrades") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val items = users.flatMap { (it["gradeitems"] as? JsonArray).orEmpty().mapNotNull { i -> i as? JsonObject } }
        if (items.isEmpty()) return "No grade items."
        val course = users.firstOrNull()?.str("coursefullname").orEmpty()
        return (if (course.isNotEmpty()) "$course:\n" else "") + items.joinToString("\n") { i ->
            val name = i.str("itemname").ifEmpty { if (i.str("itemtype") == "course") "Course total" else i.str("itemtype") }
            val grade = i.str("gradeformatted").ifEmpty { "–" }
            val range = i.str("rangeformatted").takeIf { it.isNotEmpty() }?.let { " (range $it)" } ?: ""
            val pct = i.str("percentageformatted").takeIf { it.isNotEmpty() && it != "-" }?.let { ", $it" } ?: ""
            val feedback = plain(i.str("feedback")).take(200).takeIf { it.isNotEmpty() }?.let { " · feedback: $it" } ?: ""
            "$name: $grade$range$pct$feedback"
        }
    }

    /** Any other answer, as compact JSON within [limit] characters. */
    fun raw(body: String, limit: Int = 8000): String {
        val text = decode(body).toString()
        return if (text.length <= limit) text else text.take(limit) + " … (trimmed)"
    }

    /** HTML (summaries, feedback) as plain text on one line. */
    fun plain(html: String): String =
        html.replace(Regex("<[^>]*>"), " ")
            .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
            .replace(Regex("\\s+"), " ").trim()

    fun time(seconds: Long, zone: ZoneId): String =
        if (seconds <= 0) "" else DateTimeFormatter.ofPattern("EEE d MMM yyyy HH:mm", Locale.ENGLISH).format(Instant.ofEpochSecond(seconds).atZone(zone))

    private fun JsonObject.str(name: String): String = (this[name] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.long(name: String): Long =
        (this[name] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toDoubleOrNull()?.toLong() } ?: 0L

    private fun enc(s: String): String = URLEncoder.encode(s, Charsets.UTF_8)
}
