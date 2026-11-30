// FH OÖ Moodle for the assistant (docs/quickme.md, "Moodle"): what is due,
// the courses, a course's contents and the grades, and any other web-service
// function. The site and its token come from the setting moodle.sites
// (GET /v1/settings/moodle), connected on the Phone tab (MoodleSignIn); the
// answers are trimmed by core/Moodle.kt.

package at.quickme.prism.assistant

import android.content.Context
import at.quickme.prism.PrismApi
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.Moodle
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.shared.MoodleSite
import at.quickme.prism.shared.PrismError
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private suspend fun moodleSite(app: Context): MoodleSite {
    val sites = try {
        PrismApi.call(app) { moodleSettings() }.sites
    } catch (e: PrismError) {
        if (e.status == 404) emptyList() else throw e
    }
    return sites.firstOrNull { it.token.isNotBlank() }
        ?: throw IllegalStateException("FH OÖ Moodle isn't connected. Connect it on Prism's Phone tab (QuickMe, \"Connect FH OÖ Moodle\").")
}

private suspend fun moodle(site: MoodleSite, function: String, params: JsonObject = JsonObject(emptyMap())): String {
    val body = try {
        Http.postForm(Moodle.endpoint(site.url), Moodle.form(site.token, function, params))
    } catch (e: HttpException) {
        throw IllegalStateException("Moodle answered HTTP ${e.status} to $function")
    }
    Moodle.decode(body) // its error, as an exception the model reads
    return body
}

/** The course [query] names (its ID, short or full name), among the owner's. */
private suspend fun course(site: MoodleSite, query: String): Moodle.Course {
    val courses = Moodle.courses(moodle(site, "core_enrol_get_users_courses", buildJsonObject { put("userid", site.userId) }))
    val q = query.trim()
    q.toLongOrNull()?.let { id -> courses.firstOrNull { it.id == id }?.let { return it } }
    val exact = courses.filter { it.shortName.equals(q, true) || it.fullName.equals(q, true) }
    val found = exact.ifEmpty { courses.filter { it.shortName.contains(q, true) || it.fullName.contains(q, true) } }
    return when {
        found.isEmpty() -> throw ToolArgumentException("No course matches \"$query\". moodle_courses lists them.")
        found.size > 1 -> throw ToolArgumentException("Several courses match \"$query\": " + found.take(8).joinToString(", ") { "${it.fullName} (id ${it.id})" } + ". Which one?")
        else -> found.single()
    }
}

internal fun moodleTools(app: Context): List<AssistantTool> = listOf(
    object : AssistantTool(
        Tools.MOODLE_UPCOMING,
        "What is due on FH OÖ Moodle (assignments, quizzes, events with deadlines), soonest first, from now on.",
        optional = listOf(
            intParam("days", "How many days ahead (default 30)"),
            intParam("limit", "How many entries (default 20, at most 50)"),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val site = moodleSite(app)
            val now = System.currentTimeMillis() / 1000
            val days = (args.optInt("days") ?: 30).coerceIn(1, 365)
            val body = moodle(
                site, "core_calendar_get_action_events_by_timesort",
                buildJsonObject {
                    put("timesortfrom", now)
                    put("timesortto", now + days * 86_400L)
                    put("limitnum", (args.optInt("limit") ?: 20).coerceIn(1, 50))
                },
            )
            return ToolOutput(Moodle.upcoming(body, ZoneId.systemDefault()))
        }
    },
    object : AssistantTool(
        Tools.MOODLE_COURSES,
        "The owner's courses on FH OÖ Moodle (current ones first, with IDs and progress).",
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val site = moodleSite(app)
            val courses = Moodle.courses(moodle(site, "core_enrol_get_users_courses", buildJsonObject { put("userid", site.userId) }))
            return ToolOutput(Moodle.coursesText(courses, System.currentTimeMillis() / 1000))
        }
    },
    object : AssistantTool(
        Tools.MOODLE_COURSE_CONTENTS,
        "A Moodle course's sections and activities (names, types, dates, files, links). `course` is its ID or name.",
        required = listOf(stringParam("course", "The course's ID, short name or (part of its) name")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val site = moodleSite(app)
            val c = course(site, args.string("course"))
            val body = moodle(site, "core_course_get_contents", buildJsonObject { put("courseid", c.id) })
            return ToolOutput("${c.fullName} (id ${c.id}):\n" + Moodle.contents(body, ZoneId.systemDefault()))
        }
    },
    object : AssistantTool(
        Tools.MOODLE_GRADES,
        "The owner's grades on FH OÖ Moodle: every course's total, or with `course` that course's grade items and feedback.",
        optional = listOf(stringParam("course", "A course's ID or name, for its grade items")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val site = moodleSite(app)
            val query = args.optString("course")?.takeIf { it.isNotBlank() }
            if (query != null) {
                val c = course(site, query)
                val body = moodle(
                    site, "gradereport_user_get_grade_items",
                    buildJsonObject {
                        put("courseid", c.id)
                        put("userid", site.userId)
                    },
                )
                return ToolOutput(Moodle.gradeItems(body).let { if (it.startsWith(c.fullName)) it else "${c.fullName}:\n$it" })
            }
            val courses = Moodle.courses(moodle(site, "core_enrol_get_users_courses", buildJsonObject { put("userid", site.userId) }))
            val body = moodle(site, "gradereport_overview_get_course_grades", buildJsonObject { put("userid", site.userId) })
            return ToolOutput(Moodle.gradesOverview(body, courses.associate { it.id to it.fullName }))
        }
    },
    object : AssistantTool(
        Tools.MOODLE_CALL,
        "Call any Moodle web-service function on FH OÖ Moodle for what the other moodle_ tools don't cover (e.g. mod_assign_get_submission_status, core_message_get_messages, mod_forum_get_forum_discussions). The owner's user ID is filled in for `userid` when left out.",
        required = listOf(stringParam("function", "The web-service function, e.g. mod_assign_get_assignments")),
        optional = listOf(stringParam("params", "Its parameters as a JSON object, e.g. {\"courseids\": [123]}")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val site = moodleSite(app)
            val function = args.string("function").trim()
            if (!Regex("^[a-z0-9_]+$").matches(function)) throw ToolArgumentException("\"function\" must be a web-service function name such as core_course_get_contents")
            val params = when (val p = args.json["params"]) {
                null -> JsonObject(emptyMap())
                is JsonObject -> p
                is JsonPrimitive -> p.content.trim().takeIf { it.isNotEmpty() && it != "null" }?.let {
                    runCatching { Json.parseToJsonElement(it) as JsonObject }.getOrNull()
                        ?: throw ToolArgumentException("\"params\" must be a JSON object")
                } ?: JsonObject(emptyMap())
                else -> throw ToolArgumentException("\"params\" must be a JSON object")
            }
            val withUser = if ("userid" in params) params else JsonObject(params + ("userid" to JsonPrimitive(site.userId)))
            val body = try {
                moodle(site, function, withUser)
            } catch (e: Moodle.Failure) {
                // A function without a userid parameter refuses the one filled in: once more without.
                if (withUser === params || e.code != "invalidparameter") throw e
                moodle(site, function, params)
            }
            return ToolOutput(Moodle.raw(body))
        }
    },
)
