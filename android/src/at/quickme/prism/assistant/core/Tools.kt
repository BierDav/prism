// The assistant's tools as the model sees them: their names, a line for the
// transcript while each runs, and the parsing of their arguments (the model's
// JSON), with errors the model can act on. The tools themselves are
// assistant/PhoneTools.kt (Android), assistant/T3Tools.kt and
// assistant/SubscriptionTools.kt and assistant/HomeTools.kt, among others.

package at.quickme.prism.assistant.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

object Tools {
    const val WEATHER = "get_weather"
    const val FIND_CONTACTS = "find_contacts"
    const val CONTACT_SAVE = "contact_save"
    const val CALL = "call_phone"
    const val CALL_HISTORY = "call_history"
    const val CALL_DEFAULT = "call_default_number"
    // No tools any more (texts, SMS too, go through Matrix: the Google
    // Messages bridge); kept for older conversations' rows and SMS cards.
    const val SEND_SMS = "send_sms"
    const val READ_SMS = "read_sms"
    const val MATRIX_ROOMS = "matrix_rooms"
    const val MATRIX_READ = "matrix_read"
    const val MATRIX_SEND = "matrix_send"
    const val MATRIX_EDIT = "matrix_edit"
    const val ALARM = "set_alarm"
    const val TIMER = "set_timer"
    const val OPEN_APP = "open_app"
    const val OPEN_URL = "open_url"
    const val NAVIGATE = "navigate"
    const val MEDIA = "media_control"
    const val VOLUME = "set_volume"
    const val FLASHLIGHT = "flashlight"
    const val DND = "do_not_disturb"
    const val CALENDAR = "calendar_events"
    const val SCREENSHOT = "take_screenshot"
    const val HOME_DEVICES = "home_devices"
    const val HOME_CONTROL = "home_control"
    const val START_T3 = "start_t3_agent"
    const val ESCALATE_T3 = "escalate_to_t3"
    const val SHOW_STATUS = "show_thread_status"
    const val ORGANIZE_THREAD = "organize_thread"
    const val RENAME_THREAD = "rename_thread"
    const val STOP_THREAD = "stop_thread"
    const val LIVE_MODE = "live_mode"
    const val MIC_MUTE = "set_microphone_mute"
    const val PRISM_RUN = "prism_run"
    const val LIST_T3 = "list_t3_threads"
    const val SEND_T3 = "send_to_t3_thread"
    const val T3_PROJECTS = "list_t3_projects"
    const val SHOW_UI = "show_ui"
    const val SHOW_MAP = "show_map"
    const val WEB_SEARCH = "web_search"
    const val WEB_FETCH = "web_fetch"
    const val WAIT_FOR = "wait_for"
    const val LIST_WAITS = "list_waits"
    const val CANCEL_WAIT = "cancel_wait"
    const val LIST_SUBSCRIPTIONS = "list_subscriptions"
    const val TEST_SUBSCRIPTION = "test_subscription"
    const val CREATE_SUBSCRIPTION = "create_subscription"
    const val DELETE_SUBSCRIPTION = "delete_subscription"
    const val INTEGRATION_TOOLS = "integration_tools"
    const val INTEGRATION_CALL = "integration_call"
    const val APP_ACTIONS = "app_actions"
    const val APP_ACTION_RUN = "app_action_run"
    /** Not the model's: the switch on an app's card and settings page (Toggles). */
    const val APP_ACTIONS_ALLOW = "app_actions_allow"

    const val BROWSER_OPEN = "browser_open"
    const val BROWSER_READ = "browser_read"
    const val BROWSER_CLICK = "browser_click"
    const val BROWSER_TYPE = "browser_type"
    const val BROWSER_SELECT = "browser_select"
    const val BROWSER_SCROLL = "browser_scroll"
    const val BROWSER_BACK = "browser_back"
    const val BROWSER_WAIT = "browser_wait"
    const val BROWSER_SHOW = "browser_show"
    const val BROWSER_CLOSE = "browser_close"

    /** Whether [tool] drives the browser (assistant/BrowserTools.kt): a turn that does gets more rounds (Harness). */
    fun isBrowser(tool: String): Boolean = tool.startsWith("browser_")

    /** Whether [tool] is an app's own action offered directly (AppActionCatalog.kt: DirectActions). */
    fun isAppAction(tool: String): Boolean =
        tool == APP_ACTION_RUN || (tool.startsWith(DirectActions.PREFIX) && tool != APP_ACTIONS && tool != APP_ACTIONS_ALLOW)

    /** What the transcript says while [tool] runs with [args]. */
    fun label(tool: String, args: JsonObject = JsonObject(emptyMap())): String {
        val a = Args(args)
        fun s(name: String) = a.optString(name)?.takeIf { it.isNotBlank() }
        return when (tool) {
            WEATHER -> s("place")?.let { "Checking the weather in $it" } ?: "Checking the weather here"
            FIND_CONTACTS -> s("query")?.let { "Looking up $it" } ?: "Looking up contacts"
            CONTACT_SAVE -> (s("add_nickname")?.let { "Calling ${s("contact") ?: "them"} \"$it\"" }) ?: s("contact")?.let { "Updating $it" } ?: s("name")?.let { "Adding $it" } ?: "Saving a contact"
            CALL -> s("to")?.let { "Calling $it" } ?: "Calling"
            CALL_HISTORY -> s("contact")?.let { "Checking calls with $it" } ?: "Checking call history"
            CALL_DEFAULT -> s("contact")?.let { "Saving the number to call for $it" } ?: "Saving a default number"
            SEND_SMS -> s("to")?.let { "Texting $it" } ?: "Sending a text"
            READ_SMS -> s("contact")?.let { "Reading texts with $it" } ?: "Reading recent texts"
            MATRIX_ROOMS -> "Looking through Matrix rooms"
            MATRIX_READ -> s("room")?.let { "Reading $it on Matrix" } ?: "Reading Matrix"
            MATRIX_SEND -> s("room")?.let { "Messaging $it on Matrix" } ?: "Sending on Matrix"
            MATRIX_EDIT -> "Editing the message"
            ALARM -> "Setting an alarm"
            TIMER -> "Starting a timer"
            OPEN_APP -> s("app")?.let { "Opening $it" } ?: "Opening the app"
            OPEN_URL -> "Opening the link"
            NAVIGATE -> s("destination")?.let { "Directions to $it" } ?: "Starting navigation"
            MEDIA -> "Controlling playback"
            VOLUME -> "Changing the volume"
            FLASHLIGHT -> "Switching the flashlight"
            DND -> "Switching Do Not Disturb"
            CALENDAR -> "Checking the calendar"
            SCREENSHOT -> "Looking at the screen"
            HOME_DEVICES -> s("target")?.let { "Checking $it" } ?: "Checking Google Home"
            HOME_CONTROL -> s("target")?.let { "Switching $it" } ?: "Controlling Google Home"
            START_T3, ESCALATE_T3 -> "Starting a T3 thread"
            SHOW_STATUS -> if ((args["show"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "false") "Hiding the thread's status" else "Showing the thread's status"
            LIVE_MODE -> if ((args["on"] as? JsonPrimitive)?.content == "false") "Ending Live" else "Starting Live"
            MIC_MUTE -> if ((args["muted"] as? JsonPrimitive)?.content == "false") "Unmuting the microphone" else "Muting the microphone"
            PRISM_RUN -> "Running Prism SDK script"
            LIST_T3 -> "Looking at T3 threads"
            SEND_T3 -> "Sending to the T3 thread"
            T3_PROJECTS -> "Looking at the projects"
            SHOW_UI -> "Putting it on screen"
            SHOW_MAP -> "Marking it on a map"
            WEB_SEARCH -> s("query")?.let { "Searching the web: $it" } ?: "Searching the web"
            WEB_FETCH -> "Reading the page"
            INTEGRATION_TOOLS -> s("query")?.let { "Looking for tools: $it" } ?: "Looking at connected accounts"
            INTEGRATION_CALL -> s("tool")?.let { "Using ${it.substringBefore("__")}: ${it.substringAfter("__").replace('_', ' ')}" } ?: "Using a connected account"
            APP_ACTIONS -> s("app")?.let { "Looking at what $it can do" } ?: "Looking at what your apps can do"
            APP_ACTION_RUN -> s("action")?.let { "Using an app: ${words(it.substringAfterLast('/').substringAfterLast('#'))}" } ?: "Using an app"
            WAIT_FOR -> "Waiting for the T3 agent"
            LIST_WAITS -> "Looking at what I wait for"
            CANCEL_WAIT -> "Stopping a wait"
            LIST_SUBSCRIPTIONS -> "Looking at your subscriptions"
            TEST_SUBSCRIPTION -> "Trying the script"
            CREATE_SUBSCRIPTION -> s("title")?.let { "Subscribing: $it" } ?: "Setting up the subscription"
            DELETE_SUBSCRIPTION -> "Deleting the subscription"
            BROWSER_OPEN -> s("url")?.let { u -> BrowserUrls.normalize(u)?.substringAfter("://")?.substringBefore('/')?.let { "Opening $it" } } ?: "Opening the page"
            BROWSER_READ -> "Reading the page"
            BROWSER_CLICK -> "Clicking on the page"
            // Never the text: it may be a password or a code.
            BROWSER_TYPE -> "Typing on the page"
            BROWSER_SELECT -> s("option")?.let { "Choosing $it" } ?: "Choosing an option"
            BROWSER_SCROLL -> "Scrolling the page"
            BROWSER_BACK -> "Going back"
            BROWSER_WAIT -> "Waiting for the page"
            BROWSER_SHOW -> "Showing you the page"
            BROWSER_CLOSE -> "Closing the browser"
            else -> LIVE[tool]
                ?: if (isAppAction(tool)) "Using ${tool.removePrefix(DirectActions.PREFIX).replace('_', ' ')}" else tool.replace('_', ' ')
        }
    }

    /** "searchFilms" as "search films". */
    private fun words(name: String): String =
        AppActionText.line(name, 60).replace(Regex("([a-z0-9])([A-Z])"), "$1 $2").replace('_', ' ').lowercase()

    /** gpt-realtime's own tools in Live (ThreadTools), at work on T3 threads and their watches. */
    private val LIVE = mapOf(
        "list_threads" to "Looking at T3 threads",
        "read_thread" to "Reading the T3 thread",
        "send_message" to "Sending to the T3 thread",
        "retry_thread" to "Retrying the T3 thread",
        ORGANIZE_THREAD to "Organizing the T3 thread",
        RENAME_THREAD to "Renaming the T3 thread",
        STOP_THREAD to "Stopping the T3 thread",
        "watch_thread" to "Watching the T3 thread",
        "watch_all_threads" to "Setting updates for all threads",
        "list_watches" to "Looking at what is watched",
        "cancel_watch" to "Ending the watch",
        "check_inbox" to "Checking for news from T3",
        "set_attention" to "Setting when to speak up",
        "list_questions" to "Looking for T3's questions",
        "answer_question" to "Answering T3",
    )

    /** What [tool] is about in a word or two, for a folded turn's summary ("Flashlight, Weather"). */
    fun noun(tool: String): String = when (tool) {
        WEATHER -> "Weather"
        FIND_CONTACTS, CONTACT_SAVE -> "Contacts"
        CALL -> "Call"
        CALL_HISTORY -> "Call history"
        CALL_DEFAULT -> "Default number"
        SEND_SMS, READ_SMS -> "SMS"
        MATRIX_ROOMS, MATRIX_READ, MATRIX_SEND, MATRIX_EDIT -> "Matrix"
        ALARM -> "Alarm"
        TIMER -> "Timer"
        OPEN_APP -> "App"
        OPEN_URL -> "Link"
        NAVIGATE -> "Directions"
        MEDIA -> "Media"
        VOLUME -> "Volume"
        FLASHLIGHT -> "Flashlight"
        DND -> "Do Not Disturb"
        CALENDAR -> "Calendar"
        SCREENSHOT -> "Screen"
        HOME_DEVICES, HOME_CONTROL -> "Home"
        START_T3, ESCALATE_T3, LIST_T3, SEND_T3, T3_PROJECTS, SHOW_STATUS -> "T3"
        LIVE_MODE -> "Live"
        MIC_MUTE -> "Microphone"
        SHOW_UI -> "Surface"
        SHOW_MAP -> "Map"
        WEB_SEARCH, WEB_FETCH -> "Web"
        INTEGRATION_TOOLS, INTEGRATION_CALL -> "Accounts"
        APP_ACTIONS -> "Apps"
        WAIT_FOR, LIST_WAITS, CANCEL_WAIT -> "Wait"
        LIST_SUBSCRIPTIONS, TEST_SUBSCRIPTION, CREATE_SUBSCRIPTION, DELETE_SUBSCRIPTION -> "Subscription"
        else -> if (tool in LIVE) "T3" else if (isAppAction(tool)) "Apps" else tool.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
    }

    /** [tool]'s Material Symbols (Rounded) icon, as the transcript's tool lines draw it. */
    fun symbol(tool: String): String = when (tool) {
        WEATHER -> "partly_cloudy_day"
        FIND_CONTACTS -> "person_search"
        CONTACT_SAVE -> "person_edit"
        CALL, CALL_HISTORY, CALL_DEFAULT -> "call"
        SEND_SMS, READ_SMS -> "sms"
        MATRIX_ROOMS, MATRIX_READ, MATRIX_SEND, MATRIX_EDIT -> "forum"
        ALARM -> "alarm"
        TIMER -> "timer"
        OPEN_APP -> "apps"
        OPEN_URL -> "link"
        NAVIGATE -> "directions"
        MEDIA -> "play_circle"
        VOLUME -> "volume_up"
        FLASHLIGHT -> "flashlight_on"
        DND -> "do_not_disturb_on"
        CALENDAR -> "calendar_month"
        SCREENSHOT -> "screenshot_monitor"
        HOME_DEVICES, HOME_CONTROL -> "home_iot_device"
        START_T3, ESCALATE_T3, LIST_T3, SEND_T3, T3_PROJECTS, SHOW_STATUS -> "terminal"
        LIVE_MODE -> "graphic_eq"
        MIC_MUTE -> "mic_off"
        SHOW_UI -> "dashboard"
        SHOW_MAP -> "map"
        WEB_SEARCH -> "travel_explore"
        WEB_FETCH -> "article"
        INTEGRATION_TOOLS, INTEGRATION_CALL -> "hub"
        APP_ACTIONS -> "apps"
        WAIT_FOR, LIST_WAITS, CANCEL_WAIT -> "hourglass_top"
        LIST_SUBSCRIPTIONS, TEST_SUBSCRIPTION, CREATE_SUBSCRIPTION, DELETE_SUBSCRIPTION -> "notifications_active"
        else -> if (tool in LIVE) "terminal" else if (isAppAction(tool)) "apps" else "build"
    }
}

/** A tool's arguments were unusable: [message] goes back to the model, which can correct them. */
class ToolArgumentException(message: String) : IllegalArgumentException(message)

/** A tool's JSON arguments, read with errors the model understands. */
class Args(val json: JsonObject) {
    private fun primitive(name: String): JsonPrimitive? = when (val v = json[name]) {
        null, JsonNull -> null
        is JsonPrimitive -> v
        // A list of one is that one ("contact": ["c123"]); more is said plainly.
        is JsonArray -> when {
            v.size == 1 && v[0] is JsonPrimitive -> v[0] as JsonPrimitive
            v.isEmpty() -> null
            else -> throw ToolArgumentException("\"$name\" takes one value, not a list of ${v.size}: make one call per value")
        }
        else -> throw ToolArgumentException("\"$name\" must be a single value")
    }

    fun optString(name: String): String? = primitive(name)?.contentOrNull

    fun string(name: String): String =
        optString(name)?.takeIf { it.isNotBlank() } ?: throw ToolArgumentException("\"$name\" is required")

    fun optInt(name: String): Int? {
        val p = primitive(name) ?: return null
        val n = p.longOrNull ?: p.doubleOrNull?.takeIf { it % 1.0 == 0.0 }?.toLong() ?: p.contentOrNull?.trim()?.toLongOrNull()
            ?: throw ToolArgumentException("\"$name\" must be a whole number")
        if (n < Int.MIN_VALUE || n > Int.MAX_VALUE) throw ToolArgumentException("\"$name\" is out of range")
        return n.toInt()
    }

    fun int(name: String): Int = optInt(name) ?: throw ToolArgumentException("\"$name\" is required")

    fun optBoolean(name: String): Boolean? {
        val p = primitive(name) ?: return null
        return p.booleanOrNull ?: when (p.contentOrNull?.trim()?.lowercase()) {
            "true", "on", "yes", "1" -> true
            "false", "off", "no", "0" -> false
            else -> throw ToolArgumentException("\"$name\" must be true or false")
        }
    }

    fun boolean(name: String): Boolean = optBoolean(name) ?: throw ToolArgumentException("\"$name\" is required")

    fun optDouble(name: String): Double? {
        val p = primitive(name) ?: return null
        return p.doubleOrNull ?: p.contentOrNull?.trim()?.replace(',', '.')?.toDoubleOrNull()
            ?: throw ToolArgumentException("\"$name\" must be a number")
    }

    /** One of [allowed] (case-insensitive), or null when absent. */
    fun optChoice(name: String, allowed: Collection<String>): String? {
        val v = optString(name)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        if (v !in allowed) throw ToolArgumentException("\"$name\" must be one of ${allowed.joinToString(", ")}")
        return v
    }

    fun choice(name: String, allowed: Collection<String>): String =
        optChoice(name, allowed) ?: throw ToolArgumentException("\"$name\" is required (${allowed.joinToString(", ")})")

    fun optInts(name: String): List<Int> = when (val v = json[name]) {
        null, JsonNull -> emptyList()
        is JsonArray -> v.map {
            (it as? JsonPrimitive)?.let { p -> p.longOrNull?.toInt() ?: p.contentOrNull?.toIntOrNull() }
                ?: throw ToolArgumentException("\"$name\" must be a list of numbers")
        }
        else -> throw ToolArgumentException("\"$name\" must be a list")
    }
}

/** Phone numbers as the model and the contacts give them. */
object PhoneNumbers {
    /** Digits and a leading + only; null when it isn't a dialable number. */
    fun normalize(raw: String): String? {
        val t = raw.trim()
        val plus = t.startsWith("+") || t.startsWith("00")
        val digits = t.filter { it.isDigit() }.let { if (t.startsWith("00")) it.drop(2) else it }
        if (digits.length < 3 || digits.length > 15) return null
        if (t.any { !(it.isDigit() || it in " +-()./") }) return null
        return (if (plus) "+" else "") + digits
    }

    /** Whether two numbers are the same line: their last nine digits (national and international forms). */
    fun same(a: String, b: String): Boolean {
        val x = a.filter { it.isDigit() }
        val y = b.filter { it.isDigit() }
        if (x.isEmpty() || y.isEmpty()) return false
        val n = minOf(9, x.length, y.length)
        return x.takeLast(n) == y.takeLast(n)
    }
}

/** Times of day for alarms: "7:30", "07:30", "7.30 pm", "19h", "7 am". */
object ClockTime {
    private val pattern = Regex("""^\s*(\d{1,2})(?:\s*[:.h]\s*(\d{2}))?\s*(?:h)?\s*(am|pm|a\.m\.|p\.m\.)?\s*$""", RegexOption.IGNORE_CASE)

    /** (hour 0–23, minute), or null. */
    fun parse(text: String): Pair<Int, Int>? {
        val m = pattern.matchEntire(text) ?: return null
        var hour = m.groupValues[1].toInt()
        val minute = m.groupValues[2].ifEmpty { "0" }.toInt()
        val half = m.groupValues[3].lowercase().replace(".", "")
        if (minute > 59) return null
        when (half) {
            "am" -> { if (hour !in 1..12) return null; if (hour == 12) hour = 0 }
            "pm" -> { if (hour !in 1..12) return null; if (hour != 12) hour += 12 }
            else -> if (hour > 23) return null
        }
        return hour to minute
    }

    fun format(hour: Int, minute: Int): String = "%d:%02d".format(hour, minute)
}

/** A duration for the transcript: "1 h 5 min", "90 s" → "1 min 30 s". */
fun formatDuration(totalSeconds: Int): String {
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return listOfNotNull(
        h.takeIf { it > 0 }?.let { "$it h" },
        m.takeIf { it > 0 }?.let { "$it min" },
        s.takeIf { it > 0 || totalSeconds == 0 }?.let { "$it s" },
    ).joinToString(" ")
}
