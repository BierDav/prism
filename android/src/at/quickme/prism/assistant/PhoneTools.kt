// The assistant's tools on this phone: weather where it is (or anywhere),
// contacts, calls placed directly (texts go through Matrix: MatrixTools.kt), alarms
// and timers in the clock app, apps, links and directions, playback, volume,
// the flashlight, Do Not Disturb, the calendar, and a look at the screen. The
// switches on their cards run the same tools again (core/Toggles.kt,
// AssistantSession.toggle).
// Gemini's overlay does the same through its device utilities; unlike it,
// nothing here asks for confirmation (the model only asks when the target is
// ambiguous: SystemPrompt), except during a call: then a call, or playback
// starting, waits for the owner's tap on a confirmation (core/CallGuard.kt,
// [TurnGuard]).
//
// Prism is the Device Owner (Dpc.kt): it grants itself the runtime
// permissions these need (CALL_PHONE,
// READ_CALENDAR, location) at start, and again here if one is missing. Do Not
// Disturb needs notification policy access, which Prism's shell (uid 2000,
// shell/Shell.kt) grants it; so does the notification listener that lets
// media_control reach a named app's session and set_volume a cast
// (MediaSessions.kt).

package at.quickme.prism.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Looper
import android.provider.AlarmClock
import android.provider.CalendarContract
import at.quickme.prism.Log
import android.view.KeyEvent
import at.quickme.prism.AssistFocus
import at.quickme.prism.AudioContext
import at.quickme.prism.Dpc
import at.quickme.prism.MediaSessions
import at.quickme.prism.assistant.core.AlarmCard
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.CallCard
import at.quickme.prism.assistant.core.CallDefaults
import at.quickme.prism.assistant.core.CallGuard
import at.quickme.prism.assistant.core.ClockTime
import at.quickme.prism.assistant.core.ContactEntry
import at.quickme.prism.assistant.core.ContactsCard
import at.quickme.prism.assistant.core.EventEntry
import at.quickme.prism.assistant.core.EventsCard
import at.quickme.prism.assistant.core.GatewayContacts
import at.quickme.prism.assistant.core.GooglePeople
import at.quickme.prism.assistant.core.Lookup
import at.quickme.prism.assistant.core.MediaPick
import at.quickme.prism.assistant.core.PlayOutcome
import at.quickme.prism.assistant.core.MessageCard
import at.quickme.prism.assistant.core.OwnerTap
import at.quickme.prism.assistant.core.PhoneNumbers
import at.quickme.prism.assistant.core.ScreenshotCard
import at.quickme.prism.assistant.core.SettingCard
import at.quickme.prism.assistant.core.TimerCard
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Volume
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Weather
import at.quickme.prism.assistant.core.formatDuration
import at.quickme.prism.assistant.core.texts
import at.quickme.prism.shell.Shell
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runtime permissions as the Device Owner grants them to itself. A Device
 * Owner set up over adb (enroll.py) may not grant the sensor permissions
 * (location, camera, body sensors: "Admin can grant sensors permission:
 * false" in `dumpsys device_policy`), so off the main thread Prism's shell
 * (uid 2000, shell/Shell.kt) grants what is still missing with `pm grant`.
 */
internal object Grants {
    private val RESTRICTED = setOf(Manifest.permission.READ_SMS, Manifest.permission.READ_CALL_LOG)

    /** Grants what is missing of [permissions]; throws with what is still missing. */
    fun require(c: Context, vararg permissions: String) {
        val missing = permissions.filter { c.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return
        if (Dpc.owner(c)) {
            // Android grants these permissions only when the installer has allowlisted them.
            // Prism is also its own installer on the enrolled phone.
            for (p in missing) if (p in RESTRICTED) runCatching {
                c.packageManager.addWhitelistedRestrictedPermission(c.packageName, p, PackageManager.FLAG_PERMISSION_WHITELIST_INSTALLER)
            }
            val dpm = c.getSystemService(DevicePolicyManager::class.java)
            for (p in missing) runCatching {
                dpm.setPermissionGrantState(Dpc.admin(c), c.packageName, p, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
            }
        }
        val refused = permissions.filter { c.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (refused.isNotEmpty() && Looper.myLooper() != Looper.getMainLooper() && Shell.available()) {
            for (p in refused) runCatching {
                val r = Shell.run(10_000, "pm", "grant", c.packageName, p)
                Log.i("PrismGrants", "shell ${if (r.ok()) "granted" else "could not grant"} $p: $r")
            }
        }
        val still = permissions.filter { c.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (still.isNotEmpty()) {
            throw IllegalStateException("Prism may not ${still.joinToString(" or ") { it.substringAfterLast('.').lowercase().replace('_', ' ') }} on this phone")
        }
    }
}

/**
 * Who has a tool act: the model in a turn, with the owner's tap on a surface
 * that started the turn if one did ([turn]), or the owner by hand on a card
 * ([BY_HAND]). During a call the model's call_phone and media_control's play,
 * next and previous need that tap (CallGuard). One tap confirms one action.
 * Smart-home changes (home_control) need none: the owner decided so for
 * lights, plugs and switches (ADR 0006).
 */
internal class TurnGuard private constructor(private var tap: OwnerTap?, val byHand: Boolean) {
    /** Goes ahead, or throws what the model must do first. */
    @Synchronized
    fun allow(c: Context, tool: String, args: Map<String, String>) {
        if (byHand) return
        when (val v = CallGuard.check(tool, args, AudioContext.now(c), tap)) {
            CallGuard.Verdict.Free -> Unit
            CallGuard.Verdict.Confirmed -> tap = null
            is CallGuard.Verdict.Ask -> throw ToolArgumentException(v.why)
        }
    }

    companion object {
        fun turn(tap: OwnerTap?) = TurnGuard(tap, byHand = false)

        val BY_HAND: TurnGuard get() = TurnGuard(null, byHand = true)
    }
}

/** When the assistant last opened an app ([launch]) or placed a call ([PhoneCalls]); elapsed realtime, ms. */
@Volatile internal var launchedAt = 0L

/** Starts [intent] as its own task, from the overlay (in front, so Android allows it). */
internal fun Context.launch(intent: Intent) {
    startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    // A timer or an alarm shows nothing.
    if (!intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false)) launchedAt = android.os.SystemClock.elapsedRealtime()
}

/**
 * Which number Prism calls for a contact with several, as the owner chose
 * (core/CallDefaults.kt): kept on this phone, by the contact's Google ID.
 */
internal object CallDefaultsStore {
    private const val KEY = "defaults"

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("call-defaults", Context.MODE_PRIVATE)

    @Synchronized
    fun all(c: Context): Map<String, String> = CallDefaults.decode(prefs(c).getString(KEY, null))

    /** Makes [number] [p]'s default; null forgets it. */
    @Synchronized
    fun set(c: Context, p: Lookup.Person, number: String?) {
        val now = all(c).toMutableMap()
        if (number == null) now.remove(CallDefaults.key(p)) else now[CallDefaults.key(p)] = number
        prefs(c).edit().putString(KEY, CallDefaults.encode(now)).apply()
    }
}

/** The owner's Google Contacts (PhoneIndex, GoogleContacts.kt) and the numbers they have. */
internal class Contacts(private val c: Context) {
    /** The contacts, read from Google now when none were read yet (its error says why not). */
    suspend fun people(): List<Lookup.Person> = PhoneIndex.people(c).ifEmpty { PhoneIndex.peopleNow(c) }

    /**
     * The contacts [query] names exactly (a nickname the owner saved, "Alex",
     * or a whole name), else those whose name holds its words (each the start
     * of a word), else those its nicknames or kin words mean ("Papa", "Vater")
     * or that sound alike ("Meyerhofer" for "Mayrhofer"). [one]: for one
     * person (a call), only the best of those (Lookup.callee).
     */
    suspend fun matching(query: String, one: Boolean = false): List<Lookup.Person> {
        val all = people()
        exactly(query, all).takeIf { it.isNotEmpty() }?.let { return it }
        val words = Lookup.words(query)
        val byName = if (words.isEmpty()) emptyList() else all.filter { p -> Lookup.words(p.name).let { n -> words.all { w -> n.any { it.startsWith(w) } } } }
        return byName.ifEmpty { if (one) Lookup.callee(query, all) else Lookup.people(query, all) }
    }

    /** The contacts [query] names exactly: a saved nickname first, else a whole name. */
    fun exactly(query: String, all: List<Lookup.Person>): List<Lookup.Person> {
        val q = query.trim()
        return all.filter { p -> p.nicknames.any { it.equals(q, ignoreCase = true) } }
            .ifEmpty { all.filter { it.name.equals(q, ignoreCase = true) } }
    }

    /** A history search uses every number of the one contact, or a number given directly. */
    suspend fun callHistoryTarget(query: String): Pair<String, List<String>> {
        PhoneNumbers.normalize(query)?.let { return query to listOf(it) }
        val matches = if (GooglePeople.isId(query)) people().filter { it.resource == query } else matching(query, one = true)
        val person = matches.singleOrNull() ?: throw ToolArgumentException(
            if (matches.isEmpty()) "No Google contact matches \"$query\"."
            else "Several Google contacts match \"$query\": " +
                matches.take(8).joinToString(", ") { "${it.name} [${it.resource}]" } + ". Ask which contact.",
        )
        val numbers = person.numbers.mapNotNull { PhoneNumbers.normalize(it.number) }.distinct()
        if (numbers.isEmpty()) throw ToolArgumentException("${person.name} has no phone number in Google Contacts.")
        return person.name to numbers
    }

    /** The contact's name for [number], or null. */
    fun nameOf(number: String): String? =
        PhoneIndex.people(c).firstOrNull { p -> p.numbers.any { PhoneNumbers.same(it.number, number) } }?.name

    /**
     * Who [to] means: a number as given, a contact's ID ("c123"), or the one
     * contact whose name or nickname matches, with the number [number]
     * picks. Ambiguity goes back to the model, which asks the owner.
     */
    suspend fun resolve(to: String): Pair<String, String> {
        PhoneNumbers.normalize(to)?.let { return (nameOf(it) ?: to) to it }
        val q = to.trim()
        val matches = (if (GooglePeople.isId(q)) people().filter { it.resource == q } else matching(q, one = true)).filter { it.numbers.isNotEmpty() }
        if (matches.isEmpty()) throw ToolArgumentException("No contact with a phone number matches \"$to\". Ask the owner for the number.")
        val exact = matches.filter { it.name.equals(q, ignoreCase = true) }
        // Per contact, not per name: two people can share one.
        val people = exact.ifEmpty { matches }.distinctBy { it.resource.ifEmpty { it.id.toString() } }
        if (people.size > 1) {
            throw ToolArgumentException(
                "Several contacts match \"$to\": " + people.take(8).joinToString(", ") { p -> "${p.name} [${p.resource}] (" + CallDefaults.list(p) + ")" } +
                    ". Ask the owner which one.",
            )
        }
        return number(people[0])
    }

    /**
     * The number to call for [p]: its only one, the one the owner made its
     * default, else its one mobile number. Several otherwise: the model asks.
     */
    fun number(p: Lookup.Person): Pair<String, String> {
        if (p.numbers.isEmpty()) throw ToolArgumentException("${p.name} has no phone number in Google Contacts.")
        val pick = CallDefaults.forCall(p, CallDefaultsStore.all(c)) ?: throw ToolArgumentException(
            "${p.name} has several numbers: ${CallDefaults.list(p)}. Ask the owner which one; when they want it remembered, " +
                "save it with contacts.default_number, then call.",
        )
        return p.name to pick.number
    }

    /** The default number [p] has for calls, if the owner chose one. */
    fun chosen(p: Lookup.Person): Lookup.Number? = CallDefaults.chosen(p, CallDefaultsStore.all(c))
}

/** Where the phone is, as fast as it can say: a recent fix, else a fresh one. */
@SuppressLint("MissingPermission")
internal suspend fun currentLocation(c: Context): Location? {
    // Off the main thread: the shell may have to grant it (Grants).
    withContext(Dispatchers.IO) { Grants.require(c, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION) }
    val lm = c.getSystemService(LocationManager::class.java)
    val recent = listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
        .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
        .maxByOrNull { it.time }
    if (recent != null && System.currentTimeMillis() - recent.time < 15 * 60_000) return recent
    val provider = listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
        .firstOrNull { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
        ?: return recent
    val fresh = withTimeoutOrNull(10_000) {
        suspendCancellableCoroutine { cont ->
            val cancel = android.os.CancellationSignal()
            cont.invokeOnCancellation { cancel.cancel() }
            lm.getCurrentLocation(provider, cancel, c.mainExecutor) { cont.resume(it) }
        }
    }
    return fresh ?: recent
}

@Suppress("DEPRECATION")
private suspend fun placeName(c: Context, l: Location): String = withContext(Dispatchers.IO) {
    runCatching {
        Geocoder(c).getFromLocation(l.latitude, l.longitude, 1)?.firstOrNull()?.let { a ->
            a.locality ?: a.subAdminArea ?: a.adminArea
        }
    }.getOrNull() ?: "Here"
}

/** The tools that act on this phone; [capture] takes screenshots, [guard] minds the owner's call. */
internal fun phoneTools(c: Context, capture: ScreenCapture, guard: TurnGuard): List<AssistantTool> {
    val contacts = Contacts(c)
    return listOf(
        object : AssistantTool(
            Tools.WEATHER,
            "Current weather and the forecast (next hours, next days) for a place, or for where the phone is when no place is given.",
            optional = listOf(stringParam("place", "A town or city, e.g. \"Graz\" or \"Paris, France\"; leave out for the phone's location")),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val card = args.optString("place")?.takeIf { it.isNotBlank() }?.let { WeatherService.forPlace(it) } ?: run {
                    val here = currentLocation(c) ?: throw IllegalStateException("The phone doesn't know where it is (location off?). Ask for a place.")
                    WeatherService.at(here.latitude, here.longitude, placeName(c, here))
                }
                return ToolOutput(Weather.summary(card), card)
            }
        },
        object : AssistantTool(
            Tools.FIND_CONTACTS,
            "Find the owner's Google Contacts by name, part of it, or nickname (\"Papa\"); gives each contact's ID (for contact_save), nicknames, numbers and their kind (mobile, work, …), email addresses, and Matrix chats (room IDs for matrix_send).",
            required = listOf(stringParam("query", "A name or part of it, or a nickname")),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val q = args.string("query")
                val found = withContext(Dispatchers.IO) { contacts.matching(q) }.take(10)
                if (found.isEmpty()) return ToolOutput("No contact matches \"$q\".")
                // A row without a number would offer Call and Text that can't work.
                val list = found.flatMap { p -> p.numbers.map { ContactEntry(p.name, it.number, it.label) } }
                val rooms = PhoneIndex.rooms(c).orEmpty()
                val text = found.joinToString("\n") { p ->
                    val chats = Lookup.chats(p, rooms)
                    val chosen = if (p.numbers.size > 1) contacts.chosen(p) else null
                    p.name + " [contact ${p.resource}]" +
                        (if (p.nicknames.isEmpty()) "" else " (nicknames: " + p.nicknames.joinToString(", ") + ")") + ": " +
                        p.numbers.joinToString(", ") { n -> "${n.number} (${n.label})" + if (chosen?.number == n.number && chosen.label == n.label) " [default for calls]" else "" }.ifEmpty { "no number" } +
                        (if (p.emails.isEmpty()) "" else "; " + p.emails.joinToString(", ")) +
                        if (chats.isEmpty()) "" else "; Matrix chats: " + chats.joinToString(", ", transform = Lookup::chatLabel)
                }
                return ToolOutput(text, list.takeIf { it.isNotEmpty() }?.let { ContactsCard(it) })
            }
        },
        object : AssistantTool(
            Tools.CONTACT_SAVE,
            "Add a contact to the owner's Google Contacts, or change one: add or remove a nickname (how the owner calls someone: \"Alex\", \"Papa\"; " +
                "the lookup then picks that contact for it), add a number or an email address. `contact` is a contact's ID from find_contacts " +
                "(\"c123\") or its exact name or nickname; leave it out with `name` to add a new contact. Add or remove a nickname, number or address. No confirmation; say what you changed.",
            optional = listOf(
                stringParam("contact", "The contact's ID (\"c123\") or name; left out: a new contact"),
                stringParam("name", "A new contact's full name"),
                stringParam("add_nickname", "A nickname to add"),
                stringParam("remove_nickname", "A nickname to remove"),
                stringParam("phone", "A phone number to add"),
                stringParam("email", "An email address to add"),
                stringParam("remove_phone", "A phone number to remove"),
                stringParam("remove_email", "An email address to remove"),
            ),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val target = args.optString("contact")?.trim()?.takeIf { it.isNotEmpty() }
                val nick = args.optString("add_nickname")?.trim()?.takeIf { it.isNotEmpty() }
                val unnick = args.optString("remove_nickname")?.trim()?.takeIf { it.isNotEmpty() }
                val phone = args.optString("phone")?.trim()?.takeIf { it.isNotEmpty() }
                val email = args.optString("email")?.trim()?.takeIf { it.isNotEmpty() }
                val unphone = args.optString("remove_phone")?.trim()?.takeIf { it.isNotEmpty() }
                val unemail = args.optString("remove_email")?.trim()?.takeIf { it.isNotEmpty() }
                if (target == null) {
                    val name = args.optString("name")?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw ToolArgumentException("give `contact` to change one, or `name` to add a new contact")
                    val made = GoogleContacts.create(c, GatewayContacts.create(name, phone, email, nick))
                    PhoneIndex.peopleChanged(c, GooglePeople.person(made))
                    return ToolOutput("Added $name to Google Contacts [contact ${GooglePeople.id(made)}].")
                }
                // A change goes to the contact meant exactly: its ID, or its whole name or nickname.
                val id = if (GooglePeople.isId(target)) target else {
                    val found = contacts.exactly(target, PhoneIndex.peopleNow(c))
                    found.singleOrNull()?.resource ?: throw ToolArgumentException(
                        if (found.isEmpty()) "No contact is called exactly \"$target\": find it with find_contacts and give its ID."
                        else "Several contacts are called \"$target\": " + found.take(8).joinToString(", ") { "${it.name} [${it.resource}]" } + ". Give the ID.",
                    )
                }
                val current = GoogleContacts.get(c, id)
                val change = GooglePeople.change(current, listOfNotNull(nick), listOfNotNull(unnick), phone, email, unphone, unemail)
                    ?: return ToolOutput("Nothing to change: ${GooglePeople.person(current)?.name ?: id} already has that.")
                val after = GoogleContacts.update(c, id, current, change)
                val p = GooglePeople.person(after)
                PhoneIndex.peopleChanged(c, p)
                return ToolOutput(
                    "Changed ${p?.name ?: id} in Google Contacts: " + listOfNotNull(
                        nick?.let { "nickname \"$it\" added" }, unnick?.let { "nickname \"$it\" removed" },
                        phone?.let { "number $it added" }, email?.let { "address $it added" },
                        unphone?.let { "number $it removed" }, unemail?.let { "address $it removed" },
                    ).joinToString(", ") + ". Nicknames now: " + (p?.nicknames?.joinToString(", ")?.ifEmpty { null } ?: "none") + ".",
                )
            }
        },
        object : AssistantTool(
            Tools.CALL,
            "Place a phone call right away (no confirmation; during a call only after the owner's tap on a confirmation, as the tool then says). " +
                "`to` is a phone number, a contact's ID from find_contacts (\"c123\"), name or nickname (\"Mama\"). With several numbers it calls the contact's " +
                "default (contacts.default_number), else its one mobile number, else says which to ask about.",
            required = listOf(stringParam("to", "A phone number, or a contact's ID, name or nickname")),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                guard.allow(c, Tools.CALL, args.json.texts())
                val (name, number) = withContext(Dispatchers.IO) { contacts.resolve(args.string("to")) }
                PhoneCalls.place(c, number)
                return ToolOutput("Calling $name ($number).", CallCard(name, number))
            }
        },
        object : AssistantTool(
            Tools.CALL_DEFAULT,
            "Remember which of a contact's numbers Prism calls (\"save Mobile as the default for Mama\"): call_phone and spoken calls then use it without asking. " +
                "`contact` is a contact's ID from find_contacts (\"c123\"), its exact name or nickname; `number` the number or its label (\"Mobile\", \"Work\"). " +
                "clear true forgets the default. Kept on this phone, not in Google Contacts. Say what you saved only after this succeeds.",
            required = listOf(stringParam("contact", "The contact's ID (\"c123\"), name or nickname")),
            optional = listOf(
                stringParam("number", "The number, or its label such as Mobile or Work"),
                boolParam("clear", "true: forget the contact's default"),
            ),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val target = args.string("contact").trim()
                val all = withContext(Dispatchers.IO) { contacts.people() }
                val found = if (GooglePeople.isId(target)) all.filter { it.resource == target } else contacts.matching(target, one = true)
                val p = found.distinctBy { it.resource.ifEmpty { it.id.toString() } }.singleOrNull() ?: throw ToolArgumentException(
                    if (found.isEmpty()) "No contact matches \"$target\": find it with find_contacts and give its ID."
                    else "Several contacts match \"$target\": " + found.take(8).joinToString(", ") { "${it.name} [${it.resource}]" } + ". Give the ID.",
                )
                if (args.optBoolean("clear") == true) {
                    CallDefaultsStore.set(c, p, null)
                    return ToolOutput("${p.name} has no default number any more: Prism calls its mobile number, or asks.")
                }
                val wanted = args.optString("number")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw ToolArgumentException("give `number` (the number or its label: ${CallDefaults.list(p)}), or clear true")
                val pick = CallDefaults.pick(p, wanted)
                CallDefaultsStore.set(c, p, pick.number)
                val label = pick.label.takeIf { it.isNotEmpty() }?.let { "$it " }.orEmpty()
                return ToolOutput("Saved: Prism now calls ${p.name} on $label${pick.number}.")
            }
        },
        callHistoryTool(c, contacts),
        object : AssistantTool(
            Tools.ALARM,
            "Set an alarm in the clock app (no confirmation).",
            required = listOf(stringParam("time", "The time of day, e.g. \"7:30\", \"19:00\" or \"7 pm\"")),
            optional = listOf(
                stringParam("label", "What it is for"),
                intsParam("days", "Repeat on these days: 1 Sunday, 2 Monday, … 7 Saturday; leave out for once"),
            ),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val time = args.string("time")
                val (hour, minute) = ClockTime.parse(time) ?: throw ToolArgumentException("\"$time\" isn't a time of day like 7:30 or 7 pm")
                val days = args.optInts("days")
                if (days.any { it !in 1..7 }) throw ToolArgumentException("days are 1 (Sunday) to 7 (Saturday)")
                val label = args.optString("label").orEmpty()
                val intent = Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                if (label.isNotEmpty()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
                if (days.isNotEmpty()) intent.putExtra(AlarmClock.EXTRA_DAYS, ArrayList(days.distinct().sorted()))
                c.launch(intent)
                return ToolOutput("Alarm set for ${ClockTime.format(hour, minute)}" + (if (days.isEmpty()) "" else ", repeating") + ".", AlarmCard(hour, minute, label, days.distinct().sorted()))
            }
        },
        object : AssistantTool(
            Tools.TIMER,
            "Start a timer in the clock app (no confirmation).",
            required = listOf(intParam("seconds", "Its length in seconds (1 to 86400)")),
            optional = listOf(stringParam("label", "What it is for")),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val seconds = args.int("seconds")
                if (seconds !in 1..86_400) throw ToolArgumentException("a timer runs 1 second to 24 hours")
                val label = args.optString("label").orEmpty()
                val intent = Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                if (label.isNotEmpty()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
                c.launch(intent)
                return ToolOutput("Timer started for ${formatDuration(seconds)}.", TimerCard(seconds, label, System.currentTimeMillis()))
            }
        },
        object : AssistantTool(
            Tools.OPEN_APP,
            "Open an app on the phone by its name.",
            required = listOf(stringParam("app", "The app's name as on the home screen")),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val wanted = args.string("app")
                val apps = withContext(Dispatchers.IO) { launcherApps(c) }
                val q = wanted.trim().lowercase()
                val pick = apps.firstOrNull { it.first.lowercase() == q }
                    ?: apps.filter { q in it.first.lowercase() }.minByOrNull { it.first.length }
                    ?: throw ToolArgumentException("No app called \"$wanted\" is installed.")
                val intent = c.packageManager.getLaunchIntentForPackage(pick.second) ?: throw IllegalStateException("${pick.first} can't be opened")
                c.launch(intent)
                return ToolOutput("Opened ${pick.first}.", SettingCard("app", pick.first, "Opened"))
            }
        },
        object : AssistantTool(
            Tools.OPEN_URL,
            "Open a web page in the browser (or the app that handles it).",
            required = listOf(stringParam("url", "An https:// or http:// address")),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val url = args.string("url").trim()
                if (!url.startsWith("https://") && !url.startsWith("http://")) throw ToolArgumentException("only web addresses (https://…) open here")
                c.launch(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                return ToolOutput("Opened $url.", SettingCard("link", Uri.parse(url).host ?: url, url))
            }
        },
        object : AssistantTool(
            Tools.NAVIGATE,
            "Start driving there now: opens Google Maps with turn-by-turn navigation from where the phone is. By car only. " +
                "Only when the owner asks to go there, never for a question about a place or the way.",
            required = listOf(stringParam("destination", "An address, or a place's name with its town")),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val to = args.string("destination").trim()
                // Starts the navigation itself; Maps' web links (maps/dir) can stop at the route's preview.
                c.launch(Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:mode=d&q=" + Uri.encode(to))).setPackage("com.google.android.apps.maps"))
                return ToolOutput("Google Maps is starting the navigation to $to, by car.", SettingCard("navigation", to, "Navigation, by car"))
            }
        },
        object : AssistantTool(
            Tools.MEDIA,
            "Control what is playing (music, podcasts, videos), in the app that plays now or in the one named; with \"play\" and a query, have an app play something by name. " +
                "\"status\" says what plays where, cast to another device too. " +
                "During a call, play, next, previous and toggle need the owner's tap on a confirmation first, as the tool then says.",
            required = listOf(choiceParam("action", "What to do", *MEDIA_ACTIONS.toTypedArray())),
            optional = listOf(
                stringParam("app", "The app to control, by name (\"Spotify\"); left out: what plays now, or played last"),
                stringParam("query", "With play: what to play, by name (\"Yesterday by The Beatles\", \"jazz\"); left out: what is paused goes on"),
                choiceParam("kind", "What the query names, when the owner said so", *MediaSearch.kinds),
            ),
        ) {
            override suspend fun run(args: Args): ToolOutput = media(c, args, guard)
        },
        object : AssistantTool(
            Tools.VOLUME,
            "Set a volume: to a level in percent, or one step up or down, or mute or unmute it.",
            optional = listOf(
                choiceParam("stream", "Which volume (cast: what an app casts to another device); left out: the call's during a call, the ringer's while one rings, else media", *VOLUME_STREAMS.toTypedArray()),
                intParam("percent", "The level, 0 to 100"),
                choiceParam("change", "Instead of a level", "up", "down", "mute", "unmute"),
                stringParam("app", "For cast: the app that casts, when more than one does"),
            ),
        ) {
            override suspend fun run(args: Args): ToolOutput = setVolume(c, args)
        },
        object : AssistantTool(
            Tools.FLASHLIGHT,
            "Switch the flashlight on or off.",
            required = listOf(boolParam("on", "true for on")),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val on = args.boolean("on")
                val cameras = c.getSystemService(CameraManager::class.java)
                val id = cameras.cameraIdList.firstOrNull {
                    val ch = cameras.getCameraCharacteristics(it)
                    ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                        ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                } ?: throw IllegalStateException("this phone has no flashlight")
                cameras.setTorchMode(id, on)
                return ToolOutput("Flashlight ${if (on) "on" else "off"}.", SettingCard("flashlight", "Flashlight", if (on) "On" else "Off", on))
            }
        },
        object : AssistantTool(
            Tools.DND,
            "Switch Do Not Disturb on or off.",
            required = listOf(boolParam("on", "true for on")),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val on = args.boolean("on")
                setDnd(c, on)
                return ToolOutput("Do Not Disturb is ${if (on) "on" else "off"}.", SettingCard("dnd", "Do Not Disturb", if (on) "On" else "Off", on))
            }
        },
        object : AssistantTool(
            Tools.CALENDAR,
            "The owner's calendar events from now on: today, or the next few days.",
            optional = listOf(intParam("days", "How many days ahead, from today (default 1, at most 14)")),
        ) {
            override suspend fun run(args: Args): ToolOutput = withContext(Dispatchers.IO) { calendar(c, (args.optInt("days") ?: 1).coerceIn(1, 14)) }
        },
        object : AssistantTool(
            Tools.SCREENSHOT,
            "Take a screenshot of what is on the phone's screen under the overlay, and look at it. No permission needed.",
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val shot = capture.capture() ?: throw IllegalStateException("the screen can't be captured right now")
                return ToolOutput("The screenshot follows as an image.", ScreenshotCard(shot.name), image = shot)
            }
        },
    )
}

/**
 * Sends [text] to [number] and waits until the radio took every part; false
 * when it didn't say within a minute (it may still go out: never resend).
 */
private fun launcherApps(c: Context): List<Pair<String, String>> {
    val pm = c.packageManager
    return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
        .distinctBy { it.second }
}

private val MEDIA_ACTIONS = listOf("play", "pause", "toggle", "next", "previous", "stop", "status")
private val VOLUME_STREAMS = listOf("media", "ring", "notification", "alarm", "call", "cast")

/**
 * media_control: in the app named, through its media session (which Prism
 * reads with its notification listener: MediaSessions.kt); otherwise with
 * media keys, which Android hands to the app that played last. What starts
 * sound waits until the overlay let go of its audio focus (AssistFocus); a
 * Live that runs makes way for it first (MediaPlaybacks.play).
 */
private suspend fun media(c: Context, args: Args, guard: TurnGuard): ToolOutput {
    val action = args.choice("action", MEDIA_ACTIONS)
    val app = args.optString("app")?.takeIf { it.isNotBlank() }
    if (action == "status") {
        if (!MediaSessions.readable(c)) throw IllegalStateException("Prism can't see what other apps play: its notification listener isn't allowed yet")
        val sessions = MediaSessions.list(c).map { it.info }
        val text = MediaPick.list(if (app == null) sessions else sessions.filter { MediaPick.pick(listOf(it), app) != null })
        return ToolOutput(text)
    }
    val query = args.optString("query")?.trim()?.takeIf { it.isNotEmpty() }
    if (query != null && action != "play") throw ToolArgumentException("A query goes with the action play")
    guard.allow(c, Tools.MEDIA, args.json.texts())
    if (query != null) {
        val pkg = MediaSearch.app(c, app)
        val kind = args.optChoice("kind", MediaSearch.kinds.toList())
        return started(MediaSessions.label(c, pkg), MediaPlaybacks.play(c, pkg) { MediaSearch.ask(c, pkg, query, kind) }, c)
    }
    val said = mapOf("play" to "Playing", "pause" to "Paused", "toggle" to "Play/pause", "next" to "Next track", "previous" to "Previous track", "stop" to "Stopped")[action]!!
    // Live has to let go of the audio before anything can play, and follows what then does: in the app the owner means.
    val makesWay = action in CallGuard.MEDIA_STARTS && LiveCall.inTheWay
    if (app != null || makesWay && MediaSessions.list(c).isNotEmpty()) {
        if (!MediaSessions.readable(c)) throw IllegalStateException("Prism can't reach $app's playback: its notification listener isn't allowed yet")
        val sessions = MediaSessions.list(c)
        val info = MediaPick.pick(sessions.map { it.info }, app)
            ?: throw ToolArgumentException("$app has no media session now. " + MediaPick.list(sessions.map { it.info }))
        MediaSessions.introduce(c, info.pkg)
        val controls = sessions.first { it.info == info }.controller.transportControls
        val act: () -> Unit = when (action) {
            "play" -> controls::play
            "pause" -> controls::pause
            "toggle" -> if (info.playing) controls::pause else controls::play
            "next" -> controls::skipToNext
            "previous" -> controls::skipToPrevious
            else -> controls::stop
        }
        val starts = action in CallGuard.MEDIA_STARTS && !(action == "toggle" && info.playing)
        if (starts && makesWay) return started(info.app, MediaPlaybacks.play(c, info.pkg) {
            act()
            // Paused, another track alone wouldn't play.
            if (action == "next" || action == "previous") controls.play()
        }, c)
        if (!starts && !guard.byHand) MediaPlaybacks.stopping(info.pkg)
        if (starts) AssistFocus.afterRelease(act) else act()
        val done = if (action == "toggle") (if (info.playing) "Paused" else "Playing") else said
        return ToolOutput("$done: ${info.app}.", SettingCard("media", info.app, done, on = done == "Playing"))
    }
    val key = when (action) {
        "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
        "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
        "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
        "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        else -> KeyEvent.KEYCODE_MEDIA_STOP
    }
    val audio = c.getSystemService(AudioManager::class.java)
    val press = {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
    }
    if (makesWay) return started("Media", MediaPlaybacks.play(c, null) { press() }, c)
    if (action in listOf("pause", "stop", "toggle") && !guard.byHand) MediaPlaybacks.stopping(null)
    if (action in CallGuard.MEDIA_STARTS) AssistFocus.afterRelease(press) else press()
    return ToolOutput("$said.", SettingCard("media", "Media", said, on = action == "play"))
}

/** What [app] plays now that it was asked to; throws when nothing does. */
private fun started(app: String, outcome: PlayOutcome, c: Context): ToolOutput {
    if (outcome == PlayOutcome.NotPlaying) throw IllegalStateException("${if (app == "Media") "Nothing" else app} didn't start to play")
    val what = MediaPick.pick(MediaSessions.list(c).map { it.info }, app.takeIf { it != "Media" })?.takeIf { it.playing && outcome == PlayOutcome.Playing }
    return ToolOutput(if (what != null) "Playing now. ${MediaPick.describe(what)}." else "Asked $app to play; Prism can't see whether it does.",
        SettingCard("media", what?.app ?: app, "Playing", on = true))
}

/**
 * set_volume for what an app casts (remote playback): the receiver's volume,
 * through the app's media session. Android applies it asynchronously, so the
 * level is read back a moment later.
 */
private suspend fun setCastVolume(c: Context, args: Args, percent: Int?, change: String?): ToolOutput {
    if (!MediaSessions.readable(c)) throw IllegalStateException("Prism can't reach a cast: its notification listener isn't allowed yet")
    val sessions = MediaSessions.list(c)
    val app = args.optString("app")?.takeIf { it.isNotBlank() }
    val info = MediaPick.pick(sessions.map { it.info }, app, remote = true)
        ?: throw ToolArgumentException("Nothing is cast${app?.let { " from $it" }.orEmpty()} now. " + MediaPick.list(sessions.map { it.info }))
    val controller = sessions.first { it.info == info }.controller
    val pi = controller.playbackInfo
    if (pi.volumeControl == android.media.VolumeProvider.VOLUME_CONTROL_FIXED) {
        throw IllegalStateException("${info.app}'s cast has a fixed volume; set it on the device it plays on")
    }
    val max = pi.maxVolume
    val before = pi.currentVolume
    val target = percent?.let { Volume.index(it, 0, max) }
    when {
        target != null -> controller.setVolumeTo(target, 0)
        change == "mute" -> controller.adjustVolume(AudioManager.ADJUST_MUTE, 0)
        change == "unmute" -> controller.adjustVolume(AudioManager.ADJUST_UNMUTE, 0)
        else -> controller.adjustVolume(if (change == "up") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0)
    }
    kotlinx.coroutines.delay(400)
    val now = controller.playbackInfo.currentVolume
    val level = Volume.percent(now, 0, max)
    val stream = "${info.app} cast"
    val text = when (change) {
        "mute" -> if (now == 0) "The $stream volume is off." else "The $stream's receiver didn't mute; it is at $level%."
        "unmute" -> if (now > 0) "The $stream volume is on, at $level%." else "The $stream volume is still off."
        else -> Volume.said(stream, before, now, 0, max, target = target, change = change)
    }
    return ToolOutput(text, SettingCard("volume", "${info.app} (cast)", if (now == 0) "Off" else "$level%", on = now > 0))
}

private suspend fun setVolume(c: Context, args: Args): ToolOutput {
    val stream = CallGuard.volumeStream(args.optChoice("stream", VOLUME_STREAMS), AudioContext.now(c))
    val type = when (stream) {
        "media" -> AudioManager.STREAM_MUSIC
        "ring" -> AudioManager.STREAM_RING
        "notification" -> AudioManager.STREAM_NOTIFICATION
        "alarm" -> AudioManager.STREAM_ALARM
        else -> AudioManager.STREAM_VOICE_CALL
    }
    val percent = args.optInt("percent")
    val change = args.optChoice("change", listOf("up", "down", "mute", "unmute"))
    if (percent == null && change == null) throw ToolArgumentException("give \"percent\" or \"change\"")
    if (percent != null && percent !in 0..100) throw ToolArgumentException("percent is 0 to 100")
    if (stream == "cast") return setCastVolume(c, args, percent, change)
    val audio = c.getSystemService(AudioManager::class.java)
    val max = audio.getStreamMaxVolume(type)
    val min = audio.getStreamMinVolume(type)
    val before = audio.getStreamVolume(type)
    val target = percent?.let { Volume.index(it, min, max) }
    try {
        when {
            target != null -> audio.setStreamVolume(type, target, AudioManager.FLAG_SHOW_UI)
            change == "mute" -> audio.adjustStreamVolume(type, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            change == "unmute" -> audio.adjustStreamVolume(type, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            else -> audio.adjustStreamVolume(type, if (change == "up") AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
        }
    } catch (e: SecurityException) {
        throw IllegalStateException("Android doesn't let Prism change the $stream volume now (Do Not Disturb?)")
    }
    // What Android did, not what was asked: it may ignore the change (Do
    // Not Disturb, a call, an app in the background since Android 17).
    val now = audio.getStreamVolume(type)
    val level = Volume.percent(now, min, max)
    val muted = audio.isStreamMute(type)
    val text = when (change) {
        "mute" -> if (muted) "The $stream volume is muted." else "Android didn't mute the $stream volume; it is at $level%."
        "unmute" -> if (!muted) "The $stream volume is on, at $level%." else "Android kept the $stream volume muted."
        else -> Volume.said(stream, before, now, min, max, target = target, change = change)
    }
    return ToolOutput(text, SettingCard("volume", "${stream.replaceFirstChar { it.uppercase() }} volume", if (muted) "Muted" else "$level%", on = now > min && !muted))
}

private suspend fun setDnd(c: Context, on: Boolean) {
    val nm = c.getSystemService(NotificationManager::class.java)
    // The phone's own Do Not Disturb, through the shell: since Android 15
    // an app's interruption filter only switches its own rule.
    if (Shell.available()) {
        val r = withContext(Dispatchers.IO) { Shell.run(10_000, "cmd", "notification", "set_dnd", if (on) "priority" else "off") }
        if (r.ok()) return
    }
    if (nm.isNotificationPolicyAccessGranted && android.os.Build.VERSION.SDK_INT < 35) {
        nm.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)
        return
    }
    throw IllegalStateException("Prism may not switch Do Not Disturb: it has no notification policy access and the shell isn't running")
}

private fun calendar(c: Context, days: Int): ToolOutput {
    Grants.require(c, Manifest.permission.READ_CALENDAR)
    val now = System.currentTimeMillis()
    val end = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_YEAR, days)
    }.timeInMillis
    val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
        ContentUris.appendId(it, now - 12 * 3600_000L)
        ContentUris.appendId(it, end)
    }.build()
    val events = ArrayList<EventEntry>()
    c.contentResolver.query(
        uri,
        arrayOf(
            CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION, CalendarContract.Instances.EVENT_ID,
        ),
        null, null, CalendarContract.Instances.BEGIN + " ASC",
    )?.use { cur ->
        while (cur.moveToNext() && events.size < 30) {
            val e = EventEntry(cur.getString(0).orEmpty().ifBlank { "(no title)" }, cur.getLong(1), cur.getLong(2), cur.getInt(3) != 0, cur.getString(4).orEmpty(), cur.getLong(5))
            if (e.end > now || e.allDay && e.end > now - 24 * 3600_000L) events.add(e)
        }
    }
    if (events.isEmpty()) return ToolOutput(if (days == 1) "Nothing more in the calendar today." else "Nothing in the calendar for the next $days days.")
    val f = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    val d = DateFormat.getDateInstance(DateFormat.MEDIUM)
    return ToolOutput(
        events.joinToString("\n") { e ->
            (if (e.allDay) "${d.format(Date(e.start))} all day" else "${f.format(Date(e.start))}–${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(e.end))}") +
                ": ${e.title}" + (if (e.location.isNotBlank()) " (${e.location})" else "")
        },
        EventsCard(events),
    )
}

/** The battery for the system prompt: "80%, charging". */
internal fun batteryText(c: Context): String {
    val bm = c.getSystemService(BatteryManager::class.java) ?: return ""
    val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    if (level !in 0..100) return ""
    return "$level%" + if (bm.isCharging) ", charging" else ""
}
