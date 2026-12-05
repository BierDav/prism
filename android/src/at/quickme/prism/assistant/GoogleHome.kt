// The owner's Google Home for the assistant (HomeTools.kt), through Google's
// Home APIs for Android (developers.home.google.com/apis/android): the
// devices of the home the owner shared with Prism, what they do now, and
// changes to them. The APIs work through the Google account signed in on the
// phone (Play services): no password or token of Prism's own. Once, the owner
// lets Prism into their home on Google's own screen (HomeConsentActivity):
// the account, then the home. Google shows that screen only to an app with
// an OAuth client in a Google Cloud project, for its package and its signing
// certificate, with the owner a test user of the project (README.md, "Google
// Home"); until then it fails, and [setupHelp] says what is missing.
//
// Routines the owner made in the Google Home app aren't visible to other apps;
// an "Ok Google" command on a Google speaker runs them ([okGoogle]), through
// an automation Prism creates, starts and deletes again.

package at.quickme.prism.assistant

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import at.quickme.prism.HomeConsentActivity
import at.quickme.prism.assistant.core.HomeConsent
import at.quickme.prism.assistant.core.HomeConsentFlow
import at.quickme.prism.assistant.core.SmartHome
import at.quickme.prism.assistant.core.ToolArgumentException
import com.google.home.ConnectivityState
import com.google.home.DeviceType
import com.google.home.FactoryRegistry
import com.google.home.Home
import com.google.home.HomeClient
import com.google.home.HomeConfig
import com.google.home.HomeDevice
import com.google.home.HomeException
import com.google.home.PermissionsResult
import com.google.home.PermissionsResultStatus
import com.google.home.PermissionsState
import com.google.home.Trait
import com.google.home.TraitFactory
import com.google.home.automation.automation
import com.google.home.google.AssistantFulfillment
import com.google.home.google.Brightness
import com.google.home.google.ExtendedColorControl
import com.google.home.google.GoogleDeviceTypeRegistry
import com.google.home.google.GoogleTraitRegistry
import com.google.home.google.Scene
import com.google.home.google.SimplifiedThermostat
import com.google.home.google.SimplifiedThermostatTrait
import com.google.home.google.SyntheticTraitRegistry
import com.google.home.google.Volume
import com.google.home.matter.standard.BooleanState
import com.google.home.matter.standard.ColorControl
import com.google.home.matter.standard.ColorControlTrait
import com.google.home.matter.standard.DoorLock
import com.google.home.matter.standard.LevelControl
import com.google.home.matter.standard.LevelControlTrait
import com.google.home.matter.standard.OccupancySensing
import com.google.home.matter.standard.OnOff
import com.google.home.matter.standard.RelativeHumidityMeasurement
import com.google.home.matter.standard.StandardDeviceTypeRegistry
import com.google.home.matter.standard.StandardTraitRegistry
import com.google.home.matter.standard.TemperatureMeasurement
import com.google.home.matter.standard.Thermostat
import com.google.home.matter.standard.ThermostatTrait
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal object GoogleHome {
    private const val TAG = "PrismHome"

    /** How long the owner has for Google's screen. */
    private const val CONSENT_MS = 5 * 60_000L

    private var client: HomeClient? = null
    private val consentFlow = HomeConsentFlow<PermissionsResult>()

    /** Deletes the automations [okGoogle] started once they surely ran. */
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The one client of the app (Google asks for a single instance), with
     * every device type and trait the SDK knows, so that any device in the
     * home shows as what it is. That keeps them all in the APK: R8 can't drop
     * the ones no device here has.
     */
    @Synchronized
    fun client(c: Context): HomeClient = client ?: Home.getClient(
        c.applicationContext,
        HomeConfig(
            coroutineContext = Dispatchers.IO,
            factoryRegistry = FactoryRegistry(
                traits = (StandardTraitRegistry.traits + GoogleTraitRegistry.traits + SyntheticTraitRegistry.traits).distinct(),
                types = (StandardDeviceTypeRegistry.types + GoogleDeviceTypeRegistry.types).distinct(),
            ),
        ),
    ).also { client = it }

    /**
     * Acknowledges that HomeConsentActivity for [requestId] has started
     * (`onCreate`), cancelling the unacknowledged-start expiry so the consent
     * slot stays held until [consentDone]. Returns false when [requestId] has
     * already expired or been superseded so the activity finishes without
     * prompting.
     */
    fun consentStarted(requestId: Long): Boolean = consentFlow.markStarted(requestId).also { accepted ->
        if (!accepted) Log.i(TAG, "consent: ignoring stale/expired activity start ($requestId)")
    }

    /**
     * HomeConsentActivity's answer for [requestId]: Google's [result], or null
     * when the owner left the screen. Late answers for superseded requests are
     * ignored.
     */
    fun consentDone(requestId: Long, result: PermissionsResult?) {
        consentFlow.complete(requestId, result)
    }

    /**
     * The client once Prism may reach the owner's home; when it may not yet
     * (or [again]: to pick another account or home), Google's screen asks the
     * owner first (HomeConsentActivity, started from [from]: the overlay when
     * it is up, so it stays underneath). Concurrent callers share the same
     * in-flight consent prompt; declining throws [at.quickme.prism.assistant.core.HomeConsentDeniedException].
     */
    suspend fun ready(c: Context, from: Context, again: Boolean = false): HomeClient {
        val home = try {
            client(c)
        } catch (e: Exception) {
            throw IllegalStateException("Google Home can't be reached on this device: ${e.message ?: e.javaClass.simpleName}")
        }
        if (!again && granted(home)) return home
        val outcome = consentFlow.request(force = again, timeoutMs = CONSENT_MS) { requestId, force ->
            val intent = Intent(from, HomeConsentActivity::class.java)
                .putExtra(HomeConsentActivity.EXTRA_REQUEST_ID, requestId)
                .putExtra(HomeConsentActivity.EXTRA_FORCE, force)
            if (from !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            from.startActivity(intent)
        }
        when (outcome) {
            HomeConsent.Outcome.TimedOut -> Log.i(TAG, "consent: timed out")
            is HomeConsent.Outcome.Answered -> {
                val result = outcome.result
                Log.i(TAG, "consent: ${result?.status ?: "closed"}" + (result?.errorMessage?.let { " ($it)" } ?: ""))
            }
        }
        HomeConsent.requireGranted(
            outcome = outcome,
            statusOf = { result ->
                when (result.status) {
                    PermissionsResultStatus.SUCCESS -> HomeConsent.Status.SUCCESS
                    PermissionsResultStatus.CANCELLED -> HomeConsent.Status.CANCELLED
                    PermissionsResultStatus.ERROR -> HomeConsent.Status.ERROR
                }
            },
            errorOf = { it.errorMessage },
            setupError = { setupHelp(c, it) },
        )
        return home
    }

    private suspend fun granted(home: HomeClient): Boolean {
        val state = withTimeoutOrNull(10_000) { home.hasPermissions().first { it != PermissionsState.PERMISSIONS_STATE_UNINITIALIZED } }
        return state == PermissionsState.GRANTED
    }

    /** Why Google refused, and what the owner sets up for it (README.md, "Google Home"). */
    fun setupHelp(c: Context, error: String?): String =
        "Google didn't let Prism into the owner's Google Home" + (error?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "") + ". " +
            "Google allows that only for an app with an OAuth client: in a Google Cloud project, an Android OAuth client for the package ${c.packageName} " +
            "with the SHA-1 certificate fingerprint ${signingSha1(c)}, and on that project's OAuth consent screen (External, Testing) the owner's Google account as a test user. " +
            "Tell the owner exactly this; once it is set up, ask again."

    /** This APK's signing certificate's SHA-1, as Google Cloud's OAuth client asks for it ("AB:CD:…"). */
    fun signingSha1(c: Context): String = try {
        val info = c.packageManager.getPackageInfo(c.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val cert = info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
        if (cert == null) "(unknown)" else MessageDigest.getInstance("SHA-1").digest(cert).joinToString(":") { "%02X".format(it) }
    } catch (e: Exception) {
        "(unknown)"
    }

    /** A device, its device types as they are now (primary ones first), and its [info] for the tools. */
    class Thing(val device: HomeDevice, val types: List<DeviceType>, val info: SmartHome.Device) {
        fun <T : Trait> trait(factory: TraitFactory<T>): T? = types.firstNotNullOfOrNull { it.trait(factory) }

        val online: Boolean get() = device.sourceConnectivity.connectivityState != ConnectivityState.OFFLINE
    }

    /** How long [things] waits for the home's devices when none are loaded yet. */
    private const val DEVICES_WAIT_MS = 10_000L

    /**
     * Every device of the home Prism may reach. Right after the owner lets
     * Prism in, the SDK has loaded nothing yet and `list()` is empty: on
     * 2026-12-04 the first "turn on the lights" after Google's screen found
     * no devices that way. So an empty home waits for the first devices,
     * briefly; a home that is really empty answers after [DEVICES_WAIT_MS].
     */
    suspend fun things(home: HomeClient): List<Thing> = coroutineScope {
        val devices = home.devices().list().ifEmpty {
            withTimeoutOrNull(DEVICES_WAIT_MS) { home.devices().first { it.isNotEmpty() } } ?: emptySet()
        }
        val rooms = home.rooms().list().associate { it.id.id to it.name }
        Log.i(TAG, "home: ${devices.size} device(s), ${rooms.size} room(s)")
        devices.map { d -> async { thing(d, rooms) } }.awaitAll()
    }

    /** [t] as it is now, after a change. */
    suspend fun reread(t: Thing): Thing = thing(t.device, mapOf((t.device.roomId?.id ?: "") to t.info.room))

    private suspend fun thing(d: HomeDevice, rooms: Map<String, String>): Thing {
        val types = (withTimeoutOrNull(5_000) { d.types().first() } ?: emptySet())
            .sortedByDescending { it.metadata.isPrimaryType }
        val kind = types.firstNotNullOfOrNull { SmartHome.kind(it.javaClass.simpleName) } ?: "device"
        val room = d.roomId?.id?.let { rooms[it] }.orEmpty()
        return Thing(d, types, SmartHome.Device(d.id.id, d.name, room, kind))
    }

    /** What [t] reports now. */
    fun state(t: Thing): SmartHome.State {
        if (!t.online) return SmartHome.State(online = false)
        val media = SmartHome.group(t.info.kind) in setOf("speaker", "tv")
        val level = t.trait(LevelControl)
        val levelPercent = level?.currentLevel?.let { SmartHome.percent(it.toInt(), level.minLevel?.toInt() ?: if (media) 0 else 1, level.maxLevel?.toInt() ?: 254) }
        val color = t.trait(ColorControl)
        val ext = t.trait(ExtendedColorControl)
        val thermostat = t.trait(Thermostat)
        val simple = t.trait(SimplifiedThermostat)
        val volume = t.trait(Volume)
        val mode = thermostat?.systemMode
        val setpoint = when (mode) {
            ThermostatTrait.SystemModeEnum.Cool -> thermostat.occupiedCoolingSetpoint
            null, ThermostatTrait.SystemModeEnum.Off -> null
            else -> thermostat.occupiedHeatingSetpoint
        }
        return SmartHome.State(
            on = t.trait(OnOff)?.onOff,
            brightness = t.trait(Brightness)?.currentBrightnessPercent?.toInt() ?: levelPercent.takeIf { !media },
            kelvin = color?.takeIf { it.colorMode == ColorControlTrait.ColorModeEnum.ColorTemperatureMireds }?.colorTemperatureMireds?.let { SmartHome.kelvin(it.toInt()) },
            color = ext?.currentName?.takeIf { it.isNotBlank() && color?.colorMode != ColorControlTrait.ColorModeEnum.ColorTemperatureMireds },
            volume = volume?.currentVolumePercent?.toInt() ?: levelPercent.takeIf { media },
            muted = volume?.isMuted,
            temperature = (thermostat?.localTemperature ?: t.trait(TemperatureMeasurement)?.measuredValue)?.let { SmartHome.celsius(it.toInt()) },
            setpoint = setpoint?.let { SmartHome.celsius(it.toInt()) },
            mode = (simple?.systemMode?.name ?: mode?.name)?.takeIf { it != "UnknownValue" && it != "Unspecified" }?.let(::words),
            humidity = t.trait(RelativeHumidityMeasurement)?.measuredValue?.let { it.toInt() / 100.0 },
            contact = t.trait(BooleanState)?.stateValue?.takeIf { SmartHome.group(t.info.kind) == "sensor" && "contact" in t.info.kind }?.let { if (it) "closed" else "open" },
            occupied = t.trait(OccupancySensing)?.occupancy?.occupied,
            lock = t.trait(DoorLock)?.lockState?.name?.takeIf { it != "UnknownValue" }?.let(::words),
        )
    }

    /** "FanOnly" → "fan only". */
    private fun words(name: String) = name.replace(Regex("(?<=[a-z])(?=[A-Z])"), " ").lowercase()

    /** A change the owner asked for; null fields stay as they are. */
    data class Change(
        val on: Boolean? = null,
        val brightness: Int? = null,
        val color: SmartHome.Rgb? = null,
        val kelvin: Int? = null,
        val temperature: Double? = null,
        val mode: String? = null,
        val volume: Int? = null,
        val mute: Boolean? = null,
    ) {
        val empty: Boolean get() = this == Change()
    }

    /** Whether [t] can make at least one part of [ch] (for a room's devices: which to change). */
    fun can(t: Thing, ch: Change): Boolean {
        val media = SmartHome.group(t.info.kind) in setOf("speaker", "tv")
        return (ch.on != null && (t.trait(OnOff) != null || t.trait(Scene) != null)) ||
            (ch.brightness != null && !media && (t.trait(Brightness) != null || t.trait(LevelControl) != null)) ||
            (ch.color != null && (t.trait(ColorControl) != null || t.trait(ExtendedColorControl) != null)) ||
            (ch.kelvin != null && t.trait(ColorControl) != null) ||
            ((ch.temperature != null || ch.mode != null) && (t.trait(Thermostat) != null || (ch.mode != null && t.trait(SimplifiedThermostat) != null))) ||
            ((ch.volume != null || ch.mute != null) && (t.trait(Volume) != null || (media && t.trait(LevelControl) != null)))
    }

    /** Makes [ch] on [t]; returns the parts it can't make there ("brightness"). */
    suspend fun apply(t: Thing, ch: Change): List<String> {
        val missing = ArrayList<String>()
        val media = SmartHome.group(t.info.kind) in setOf("speaker", "tv")
        try {
            ch.on?.let { on ->
                val scene = t.trait(Scene)
                val onOff = t.trait(OnOff)
                when {
                    scene != null -> if (on) scene.activateScene() else scene.deactivateScene()
                    onOff != null -> if (on) onOff.on() else onOff.off()
                    else -> missing.add("on/off")
                }
            }
            ch.brightness?.let { percent ->
                val brightness = t.trait(Brightness)
                val level = t.trait(LevelControl)
                when {
                    media -> missing.add("brightness")
                    brightness != null -> brightness.moveToBrightness(percent.coerceIn(1, 100).toUByte())
                    level != null -> level.moveToLevelWithOnOff(
                        level = SmartHome.level(percent, level.minLevel?.toInt() ?: 1, level.maxLevel?.toInt() ?: 254).toUByte(),
                        transitionTime = null,
                        optionsMask = LevelControlTrait.OptionsBitmap(),
                        optionsOverride = LevelControlTrait.OptionsBitmap(),
                    )
                    else -> missing.add("brightness")
                }
            }
            ch.kelvin?.let { kelvin ->
                val color = t.trait(ColorControl)
                if (color == null) {
                    missing.add("color temperature")
                } else {
                    val lo = color.colorTempPhysicalMinMireds?.toInt()?.takeIf { it > 0 } ?: 1
                    val hi = color.colorTempPhysicalMaxMireds?.toInt()?.takeIf { it >= lo } ?: 1000
                    color.moveToColorTemperature(
                        SmartHome.mireds(kelvin).coerceIn(lo, hi).toUShort(),
                        0.toUShort(),
                        ColorControlTrait.OptionsBitmap(),
                        ColorControlTrait.OptionsBitmap(),
                    )
                }
            }
            ch.color?.let { rgb ->
                val color = t.trait(ColorControl)
                val ext = t.trait(ExtendedColorControl)
                when {
                    color != null -> {
                        val (hue, saturation) = SmartHome.hueSaturation(rgb)
                        color.moveToHueAndSaturation(hue.toUByte(), saturation.toUByte(), 0.toUShort(), ColorControlTrait.OptionsBitmap(), ColorControlTrait.OptionsBitmap())
                    }
                    ext != null -> ext.moveToColorRgb(rgb.r.toUByte(), rgb.g.toUByte(), rgb.b.toUByte())
                    else -> missing.add("color")
                }
            }
            ch.mode?.let { mode ->
                val simple = t.trait(SimplifiedThermostat)
                val thermostat = t.trait(Thermostat)
                when {
                    simple != null -> simple.setSystemMode(simplifiedMode(mode))
                    thermostat != null -> {
                        val m = matterMode(mode)
                        if (m == null) missing.add("eco mode") else thermostat.update { setSystemMode(m) }
                    }
                    else -> missing.add("mode")
                }
            }
            ch.temperature?.let { celsius ->
                val thermostat = t.trait(Thermostat)
                if (thermostat == null) missing.add("temperature") else setTemperature(thermostat, celsius, ch.mode)
            }
            ch.volume?.let { percent ->
                val volume = t.trait(Volume)
                val level = t.trait(LevelControl)
                when {
                    volume != null -> volume.moveToVolume(percent.coerceIn(0, 100).toUByte())
                    media && level != null -> level.moveToLevel(
                        level = SmartHome.level(percent, level.minLevel?.toInt() ?: 0, level.maxLevel?.toInt() ?: 254).toUByte(),
                        transitionTime = null,
                        optionsMask = LevelControlTrait.OptionsBitmap(),
                        optionsOverride = LevelControlTrait.OptionsBitmap(),
                    )
                    else -> missing.add("volume")
                }
            }
            ch.mute?.let { mute ->
                val volume = t.trait(Volume)
                val onOff = t.trait(OnOff)
                when {
                    volume != null -> if (mute) volume.mute() else volume.unmute()
                    // A Matter speaker mutes with its OnOff.
                    media && onOff != null -> if (mute) onOff.off() else onOff.on()
                    else -> missing.add("mute")
                }
            }
        } catch (e: HomeException) {
            throw IllegalStateException("${t.info.name}: Google Home refused the change (${e.message ?: "error ${e.error.code}"})")
        }
        return missing
    }

    /**
     * A thermostat's target: the cooling one when it cools, else the heating
     * one. Some thermostats take no written target, only steps up and down
     * (SetpointRaiseLower, tenths of a degree); then that.
     */
    private suspend fun setTemperature(thermostat: Thermostat, celsius: Double, mode: String?) {
        val cool = mode == "cool" || (mode == null && thermostat.systemMode == ThermostatTrait.SystemModeEnum.Cool)
        val target = SmartHome.centi(celsius)
        try {
            thermostat.update {
                if (cool) setOccupiedCoolingSetpoint(target.toShort()) else setOccupiedHeatingSetpoint(target.toShort())
            }
        } catch (e: HomeException) {
            val now = (if (cool) thermostat.occupiedCoolingSetpoint else thermostat.occupiedHeatingSetpoint)?.toInt() ?: throw e
            val tenths = ((target - now) / 10).coerceIn(-127, 127)
            if (tenths == 0) return
            Log.i(TAG, "setpoint written failed (${e.message}); stepping by $tenths tenths")
            thermostat.setpointRaiseLower(
                if (cool) ThermostatTrait.SetpointRaiseLowerModeEnum.Cool else ThermostatTrait.SetpointRaiseLowerModeEnum.Heat,
                tenths.toByte(),
            )
        }
    }

    private fun matterMode(mode: String) = when (mode) {
        "off" -> ThermostatTrait.SystemModeEnum.Off
        "heat" -> ThermostatTrait.SystemModeEnum.Heat
        "cool" -> ThermostatTrait.SystemModeEnum.Cool
        "auto" -> ThermostatTrait.SystemModeEnum.Auto
        "fan_only" -> ThermostatTrait.SystemModeEnum.FanOnly
        "dry" -> ThermostatTrait.SystemModeEnum.Dry
        else -> null // eco: Matter's thermostat has none
    }

    private fun simplifiedMode(mode: String) = when (mode) {
        "off" -> SimplifiedThermostatTrait.SystemModeEnum.Off
        "heat" -> SimplifiedThermostatTrait.SystemModeEnum.Heat
        "cool" -> SimplifiedThermostatTrait.SystemModeEnum.Cool
        "auto" -> SimplifiedThermostatTrait.SystemModeEnum.Auto
        "eco" -> SimplifiedThermostatTrait.SystemModeEnum.Eco
        "fan_only" -> SimplifiedThermostatTrait.SystemModeEnum.FanOnly
        "dry" -> SimplifiedThermostatTrait.SystemModeEnum.Dry
        else -> throw ToolArgumentException("unknown thermostat mode \"$mode\"")
    }

    /** Whether [t] carries out "Ok Google" commands (a Google speaker or display). */
    fun assistant(t: Thing): Boolean = t.trait(AssistantFulfillment) != null

    /**
     * Has the Assistant on [speaker] (or the home itself, without one) carry
     * out [query] as an "Ok Google" command: an automation Prism makes for it
     * (started by hand, its one action the command), runs, and deletes once
     * it surely ran. Its leftovers from earlier commands go first. Returns
     * where it ran.
     */
    suspend fun okGoogle(home: HomeClient, query: String, speaker: Thing?): String {
        val structure = home.structures().list().firstOrNull() ?: throw IllegalStateException("No home is shared with Prism in Google Home")
        try {
            for (old in structure.automations().list()) {
                if (old.name.startsWith(AUTOMATION) && !old.isRunning) runCatching { structure.deleteAutomation(old) }
            }
        } catch (e: HomeException) {
            Log.w(TAG, "listing Prism's automations failed: ${e.message}")
        }
        val type = speaker?.types?.firstOrNull { it.trait(AssistantFulfillment) != null }
        val made = automation {
            name = (AUTOMATION + query).take(60)
            description = "Prism's assistant runs this \"Ok Google\" command once and deletes it again."
            isActive = true
            sequential {
                manualStarter()
                if (speaker != null && type != null) {
                    action(speaker.device, type.factory) { command(AssistantFulfillment.okGoogle(query)) }
                } else {
                    action(structure) { command(AssistantFulfillment.okGoogle(query)) }
                }
            }
        }
        val created = try {
            structure.createAutomation(made)
        } catch (e: HomeException) {
            throw IllegalStateException("Google Home didn't take the command: ${e.message ?: "error ${e.error.code}"}")
        }
        if (!created.isValid) {
            runCatching { structure.deleteAutomation(created) }
            throw IllegalStateException("Google Home didn't take the command: " + created.validationIssues.joinToString("; ") { it.toString() })
        }
        try {
            created.execute()
        } catch (e: HomeException) {
            runCatching { structure.deleteAutomation(created) }
            throw IllegalStateException("Google Home didn't run the command: ${e.message ?: "error ${e.error.code}"}")
        }
        cleanup.launch {
            delay(120_000)
            try {
                structure.deleteAutomation(created)
            } catch (e: HomeException) {
                Log.w(TAG, "deleting the command's automation failed: ${e.message}")
            }
        }
        return speaker?.info?.name ?: structure.name
    }

    /** The name of the automations [okGoogle] makes; Prism deletes the ones it finds. */
    private const val AUTOMATION = "Prism: "
}
