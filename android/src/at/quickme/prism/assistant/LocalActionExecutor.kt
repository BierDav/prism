// Deterministic local action executor for the Jev fast local assistant router.
// Handles Call, Smart Home, Weather, Open App, Device Setting, Timer, Live and Messaging
// without creating a T3 thread or running a full agent loop.

package at.quickme.prism.assistant

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.provider.AlarmClock
import at.quickme.prism.Log
import at.quickme.prism.Settings
import at.quickme.prism.assistant.core.CallDefaults
import at.quickme.prism.assistant.core.GatewayHome
import at.quickme.prism.assistant.core.HomeCards
import at.quickme.prism.assistant.core.HomeClient
import at.quickme.prism.assistant.core.HomeDevices
import at.quickme.prism.assistant.core.HomeFollowUp
import at.quickme.prism.assistant.core.HomeRequest
import at.quickme.prism.assistant.core.JevProtocol
import at.quickme.prism.assistant.core.LocalActionResult
import at.quickme.prism.assistant.core.LocalCapability
import at.quickme.prism.assistant.core.Lookup
import at.quickme.prism.assistant.core.Matrix
import at.quickme.prism.assistant.core.SmartHome
import at.quickme.prism.assistant.core.TimerCard
import at.quickme.prism.assistant.core.TimerLength
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.ToolCard
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Weather
import at.quickme.prism.assistant.core.WeatherDay
import at.quickme.prism.assistant.core.formatDuration
import at.quickme.prism.shell.Shell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal class LocalActionExecutor(
    private val app: Context,
    private val jev: JevClient = JevClient(app),
) {
    /**
     * Runs [capability] for [utterance]. [earlier] is the exchange just before
     * it (JevProtocol.state), [conversation] the conversation it was said in
     * (a smart-home follow-up goes where the last change went).
     */
    suspend fun execute(
        capability: LocalCapability,
        utterance: String,
        record: (JevCall) -> Unit,
        earlier: String = "",
        conversation: String = "",
    ): LocalActionResult = when (capability) {
        LocalCapability.CALL -> executeCall(utterance, earlier)
        LocalCapability.MESSAGE -> executeMessage(utterance)
        LocalCapability.SMARTHOME -> executeSmartHome(utterance, earlier, conversation, record)
        LocalCapability.WEATHER -> executeWeather(utterance)
        LocalCapability.OPEN_APP -> executeOpenApp(utterance)
        LocalCapability.DEVICE_SETTING -> executeDeviceSetting(utterance, earlier, record)
        LocalCapability.TIMER -> executeTimer(utterance)
        // Refused (a phone call is on, say), it is said, not handed on: the next tier would only hear the same.
        LocalCapability.LIVE_ON -> LocalActionResult.Done(withContext(Dispatchers.Main) { LiveCall.ask(app, conversation) })
        LocalCapability.LIVE_OFF -> LocalActionResult.Done(withContext(Dispatchers.Main) { LiveCall.turnOff(app) })
    }

    // -------------------------------------------------------------------------
    // Timer: its length read from the words (TimerLength), started in the
    // clock app as set_timer does; a length it can't read goes to Koog.
    // -------------------------------------------------------------------------
    private suspend fun executeTimer(utterance: String): LocalActionResult {
        val seconds = TimerLength.seconds(utterance) ?: return LocalActionResult.Fallback("no_timer_length")
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        withContext(Dispatchers.Main) { app.launch(intent) }
        val text = "Timer started for ${formatDuration(seconds)}."
        return LocalActionResult.Done(text, card = ToolCard(Tools.TIMER, TimerCard(seconds, "", System.currentTimeMillis())))
    }

    // -------------------------------------------------------------------------
    // Call (is_call > 0.7)
    // -------------------------------------------------------------------------
    // The contact by nickname ("Ruf Mama an": Google's nickname Mama), whole
    // name, or a name sounding alike ("Meyerhofer": Mayrhofer); a follow-up that
    // names no one ("Ich rufe an.") calls whom the exchange before named. The
    // number: its only one, the default the owner saved, else its one mobile.
    private suspend fun executeCall(utterance: String, earlier: String): LocalActionResult {
        val people = withContext(Dispatchers.IO) {
            PhoneIndex.people(app).ifEmpty { PhoneIndex.peopleNow(app) }
        }
        val matched = Lookup.callee(utterance, earlier, people)
        if (matched.isEmpty()) {
            // "Mama" without a contact of that nickname: the next tier can look further and save it.
            return LocalActionResult.Fallback(if (Lookup.namesKin(utterance)) "no_contact_for_kin" else "no_contact_matched")
        }
        if (matched.size > 1) {
            val names = matched.take(5).joinToString(", ") { it.name }
            return LocalActionResult.Done("Several contacts match: $names. Who should I call?", disambiguation = true)
        }
        val person = matched.single()
        if (person.numbers.isEmpty()) return LocalActionResult.Fallback("contact_without_number")
        val pick = CallDefaults.forCall(person, CallDefaultsStore.all(app))
            ?: return LocalActionResult.Done(
                "${person.name} has several numbers: ${CallDefaults.list(person)}. Which one should I call? " +
                    "I can also remember it as the default.",
                disambiguation = true,
            )
        val name = person.name
        val number = pick.number
        val guard = TurnGuard.turn(null)
        try {
            guard.allow(app, Tools.CALL, mapOf("to" to number))
        } catch (e: ToolArgumentException) {
            return LocalActionResult.Done(e.message ?: "Confirm calling $name.", disambiguation = true)
        }
        try {
            PhoneCalls.place(app, number)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Said, not handed on: the next tier would only call again.
            Log.w("PrismCalls", "a spoken call wasn't placed: $e")
            return LocalActionResult.Done("I couldn't call $name. ${e.message ?: "The phone didn't place the call."}")
        }
        return LocalActionResult.Done("Calling $name ($number).")
    }

    // -------------------------------------------------------------------------
    // Smart Home (is_smarthome > 0.7)
    // -------------------------------------------------------------------------
    // Through the gateway's googlehome tools, as home_control does (HomeTools.kt).
    private suspend fun executeSmartHome(utterance: String, earlier: String, conversation: String, record: (JevCall) -> Unit): LocalActionResult {
        val home = googleHome(app)
        return try {
            smartHome(home, utterance, earlier, conversation, record)
        } catch (e: GatewayHome.NotConnected) {
            // Nothing else reaches Google Home: say so instead of handing over.
            LocalActionResult.Done(e.message ?: GatewayHome.NOT_CONNECTED)
        }
    }

    private suspend fun smartHome(
        home: HomeClient,
        utterance: String,
        earlier: String,
        conversation: String,
        record: (JevCall) -> Unit,
    ): LocalActionResult {
        // The list last read (names and rooms rarely change): reading it costs a second and a half.
        var devices = home.devices(HomeDevices.FRESH_MS)
        if (devices.isEmpty()) return LocalActionResult.Fallback("no_smarthome_devices")

        // Said in words read here ("Turn LED off and main light on"): no second call to System One.
        HomeRequest.plan(utterance, devices)?.let { return runPlan(home, devices, it, conversation) }

        val rooms = devices.map { it.room }.filter { it.isNotEmpty() }.distinct()
        val localMatch = SmartHome.find(utterance, devices).isNotEmpty() || SmartHome.room(utterance, rooms) != null
        val localWhole = SmartHome.wholeHome(utterance)
        val candidates = if (!localMatch && !localWhole) (rooms + devices.map { it.name }).distinct().take(24) else emptyList()

        val details = jev.classifySmartHome(utterance, candidates, earlier, record)
        val action = details.choice("home_action")?.lowercase()
        val kind = details.choice("home_kind")?.lowercase()
        if (kind == "other") return LocalActionResult.Fallback("unsupported_home_kind")
        val whole = details.probability("home_whole_home") ?: 0.0
        // A choice always names an option: only a confident one is the target.
        val jevTarget = details.choice("home_target")
            ?.takeIf { (details.probability("home_target") ?: 0.0) >= JevProtocol.CHOICE_THRESHOLD }

        val change = when (action) {
            "on" -> HomeRequest.change(HomeRequest.Action.ON)
            "off" -> HomeRequest.change(HomeRequest.Action.OFF)
            "dim" -> HomeRequest.change(HomeRequest.Action.DIM)
            "brighten" -> HomeRequest.change(HomeRequest.Action.BRIGHTEN)
            else -> return LocalActionResult.Fallback("unsupported_home_action:$action")
        }
        // A follow-up that names nothing ("and off again") goes where this conversation's last change went.
        val previous = HomeFollowUp.shared.recall(conversation, System.currentTimeMillis())
        val (query, kindFor) = when {
            localWhole -> "all" to kind
            localMatch -> utterance to kind
            !jevTarget.isNullOrBlank() -> jevTarget to kind
            whole >= JevProtocol.CAPABILITY_THRESHOLD -> "all" to kind
            previous != null -> previous.query to (kind?.takeIf { it != "all" } ?: previous.kind)
            whole > 0.5 -> "all" to kind
            else -> return LocalActionResult.Fallback("no_matching_smarthome_targets")
        }
        fun resolve(list: List<SmartHome.Device>): GatewayHome.Target? = try {
            GatewayHome.target(list, query, kindFor).takeIf { t ->
                when (t) {
                    is GatewayHome.Target.Devices -> t.devices.isNotEmpty()
                    is GatewayHome.Target.Rooms -> t.rooms.isNotEmpty()
                }
            }
        } catch (e: ToolArgumentException) {
            // Several devices of one name, or one ghome can't change: the Quick tier asks.
            null
        }
        // Not in the list kept: a device added since, so read it again once.
        val target = resolve(devices) ?: run {
            devices = home.devices()
            resolve(devices)
        } ?: return LocalActionResult.Fallback("no_matching_smarthome_targets")
        val result = changed(home, devices, listOf(target to change))
        HomeFollowUp.shared.remember(conversation, target, kindFor, System.currentTimeMillis())
        return result
    }

    /** Each step of a request read here, in order; a follow-up goes where the last went. */
    private suspend fun runPlan(home: HomeClient, devices: List<SmartHome.Device>, steps: List<HomeRequest.Step>, conversation: String): LocalActionResult {
        val result = changed(home, devices, steps.map { it.target to it.change })
        HomeFollowUp.shared.remember(conversation, steps.last().target, null, System.currentTimeMillis())
        return result
    }

    /**
     * Makes [steps] with the card that shows each device's state after it
     * (switch, slider, Undo: the state before is read first): the owner reads
     * a line beside it, the model gets the whole result device by device, as
     * Google Home reads them back (never "on" for one that didn't change).
     */
    private suspend fun changed(
        home: HomeClient,
        devices: List<SmartHome.Device>,
        steps: List<Pair<GatewayHome.Target, GatewayHome.Change>>,
    ): LocalActionResult {
        val (report, card) = home.changeWithCard(devices, steps)
        return LocalActionResult.Done(HomeCards.line(report), card = ToolCard(Tools.HOME_CONTROL, card), detail = GatewayHome.summary(report))
    }

    // -------------------------------------------------------------------------
    // Weather (is_weather > 0.7)
    // -------------------------------------------------------------------------
    private suspend fun executeWeather(utterance: String): LocalActionResult {
        val day = JevProtocol.parseWeatherDay(utterance)
        val loc = currentLocation(app) ?: return LocalActionResult.Fallback("no_location")
        val card = WeatherService.at(loc.latitude, loc.longitude, "Here")
        val text = when (day) {
            WeatherDay.NOW -> "${card.place}: ${Weather.deg(card.temperature)}, ${Weather.condition(card.code).lowercase()}."
            WeatherDay.TODAY -> Weather.summary(card)
            WeatherDay.TOMORROW -> {
                val d = card.days.getOrNull(1)
                if (d != null) "Tomorrow in ${card.place}: ${Weather.deg(d.low)}–${Weather.deg(d.high)}, ${Weather.condition(d.code).lowercase()}."
                else Weather.summary(card)
            }
            WeatherDay.WEEK -> {
                val upcoming = card.days.joinToString(", ") { d ->
                    "${d.day} ${Weather.deg(d.low)}–${Weather.deg(d.high)} ${Weather.condition(d.code).lowercase()}"
                }
                "${card.place}: $upcoming."
            }
        }
        return LocalActionResult.Done(text)
    }

    // -------------------------------------------------------------------------
    // Open App (is_open_app > 0.7)
    // -------------------------------------------------------------------------
    private suspend fun executeOpenApp(utterance: String): LocalActionResult {
        val apps = withContext(Dispatchers.IO) {
            val pm = app.packageManager
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
                .distinctBy { it.second }
        }
        val low = utterance.lowercase()
        val words = Lookup.words(utterance).toSet()
        val pick = apps.filter { (label, _) ->
            val l = label.lowercase()
            l.length >= 2 && (l in low || Lookup.words(l).let { lw -> lw.isNotEmpty() && lw.all { it in words } })
        }.maxByOrNull { it.first.length }
            ?: return LocalActionResult.Fallback("no_app_matched")

        val intent = app.packageManager.getLaunchIntentForPackage(pick.second)
            ?: return LocalActionResult.Fallback("app_not_launchable")
        withContext(Dispatchers.Main) { app.launch(intent) }
        return LocalActionResult.Done("Opened ${pick.first}.")
    }

    // -------------------------------------------------------------------------
    // Device Setting (is_device_setting > 0.7)
    // -------------------------------------------------------------------------
    private suspend fun executeDeviceSetting(utterance: String, earlier: String, record: (JevCall) -> Unit): LocalActionResult {
        val details = jev.classifyDeviceSetting(utterance, earlier, record)
        // None of the settings here, or an unsure pick: the next tier, never DND by default.
        val kind = JevProtocol.settingKind(details)
            ?: return LocalActionResult.Fallback("no_setting_kind:${details.choice("setting_kind").orEmpty()}")
        val on = details.boolean("setting_on") ?: true

        return when (kind) {
            "flashlight" -> {
                val cameras = app.getSystemService(CameraManager::class.java)
                val id = cameras.cameraIdList.firstOrNull {
                    val ch = cameras.getCameraCharacteristics(it)
                    ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                        ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                } ?: return LocalActionResult.Fallback("no_flashlight")
                cameras.setTorchMode(id, on)
                LocalActionResult.Done("Flashlight ${if (on) "on" else "off"}.")
            }
            "dnd" -> {
                val nm = app.getSystemService(NotificationManager::class.java)
                if (Shell.available()) {
                    val r = withContext(Dispatchers.IO) {
                        Shell.run(10_000, "cmd", "notification", "set_dnd", if (on) "priority" else "off")
                    }
                    if (r.ok()) return LocalActionResult.Done("Do Not Disturb is ${if (on) "on" else "off"}.")
                }
                if (nm.isNotificationPolicyAccessGranted && android.os.Build.VERSION.SDK_INT < 35) {
                    nm.setInterruptionFilter(
                        if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                        else NotificationManager.INTERRUPTION_FILTER_ALL,
                    )
                    LocalActionResult.Done("Do Not Disturb is ${if (on) "on" else "off"}.")
                } else {
                    LocalActionResult.Fallback("dnd_not_permitted")
                }
            }
            "volume_up", "volume_down", "mute", "unmute" -> {
                val audio = app.getSystemService(AudioManager::class.java)
                val direction = when (kind) {
                    "volume_up" -> AudioManager.ADJUST_RAISE
                    "volume_down" -> AudioManager.ADJUST_LOWER
                    "mute" -> AudioManager.ADJUST_MUTE
                    else -> AudioManager.ADJUST_UNMUTE
                }
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
                val label = when (kind) {
                    "volume_up" -> "Volume up."
                    "volume_down" -> "Volume down."
                    "mute" -> "Muted."
                    else -> "Unmuted."
                }
                LocalActionResult.Done(label)
            }
            else -> LocalActionResult.Fallback("unsupported_setting:$kind")
        }
    }

    // -------------------------------------------------------------------------
    // Messaging (is_message > 0.7)
    // 1. Resolve 1..N recipients locally via Lookup.people() + Lookup.chats() / Lookup.rooms()
    // 2. Fetch last 8 messages per target roomId in parallel via MatrixClient.messages(roomId, limit = 8)
    //    (the MCP gateway's matrix__read_recent_messages)
    // 3. Make ONE fast, tool-less completion call returning [{"roomId": "!...", "body": "..."}]
    // 4. Send in parallel via MatrixClient.send(roomId, body) (matrix__send_text_message)
    // -------------------------------------------------------------------------
    private suspend fun executeMessage(utterance: String): LocalActionResult {
        val apiKey = Settings.assistantApiKey(app)
        if (apiKey.isBlank()) return LocalActionResult.Fallback("no_assistant_api_key")
        val matrix = PhoneIndex.matrixClient(app)
        if (!matrix.configured) return LocalActionResult.Fallback("matrix_not_configured")

        val people = withContext(Dispatchers.IO) { PhoneIndex.people(app) }
        val rooms = withContext(Dispatchers.IO) { PhoneIndex.rooms(app).orEmpty() }
        if (rooms.isEmpty()) return LocalActionResult.Fallback("no_cached_rooms")

        val matchedPeople = Lookup.people(utterance, people)
        val personRooms = matchedPeople.mapNotNull { p -> Lookup.chats(p, rooms).firstOrNull() }
        val seenIds = personRooms.map { it.id }.toSet()
        val extraRooms = Lookup.rooms(utterance, rooms, skip = seenIds)
        val targetRooms = (personRooms + extraRooms).distinctBy { it.id }.take(5)
        if (targetRooms.isEmpty()) return LocalActionResult.Fallback("no_message_recipient")

        val me = runCatching { matrix.me() }.getOrDefault("")
        val contexts: List<Pair<Matrix.Room, List<Matrix.Message>>> = coroutineScope {
            targetRooms.map { room ->
                async {
                    val history = runCatching { matrix.messages(room.id, limit = 8) }.getOrDefault(emptyList())
                    room to history
                }
            }.awaitAll()
        }

        val prompt = JevProtocol.messagePlan(utterance, contexts, me)

        // The text model picked on the Phone tab, else dictation's (a fast one).
        val model = Settings.textModel(app).ifEmpty { Settings.dictationModel(app) }
        val url = Settings.assistantUrl(app).trimEnd('/') + "/v1/chat/completions"
        val reqBody = buildJsonObject {
            put("model", model)
            put("temperature", 0.2)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", prompt)
                })
            })
        }.toString()

        val rawResp = Http.request(
            "POST",
            url,
            reqBody,
            mapOf("Authorization" to "Bearer $apiKey") + chatHeader(Log.currentChat),
        )
        val content = extractCompletionContent(rawResp)
            ?: return LocalActionResult.Fallback("empty_completion")
        val planned = JevProtocol.parsePlannedMessages(content)
            .filter { p -> targetRooms.any { it.id == p.roomId } }
        if (planned.isEmpty()) return LocalActionResult.Fallback("no_planned_messages")

        val roomNames = targetRooms.associate { it.id to it.name }
        coroutineScope {
            planned.map { msg -> async { matrix.send(msg.roomId, msg.body) } }.awaitAll()
        }
        val summary = planned.joinToString("\n") { msg ->
            "Sent to ${roomNames[msg.roomId] ?: msg.roomId}: \"${msg.body}\""
        }
        return LocalActionResult.Done(summary)
    }

    private fun extractCompletionContent(raw: String): String? = runCatching {
        val root = Json.parseToJsonElement(raw) as? JsonObject ?: return null
        val choices = root["choices"] as? JsonArray ?: return null
        val first = choices.firstOrNull() as? JsonObject ?: return null
        val message = first["message"] as? JsonObject ?: return null
        (message["content"] as? JsonPrimitive)?.contentOrNull
    }.getOrNull()
}
