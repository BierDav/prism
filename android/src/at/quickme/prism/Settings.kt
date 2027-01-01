// The app's settings, so the phone needs no setup by hand: the relay that
// carries Prism's push and the token for it, where T3 Code's web app is, and
// so on (the keys in KEYS).
//
// They come from two places, the first that has a key wins:
//
//  1. Provisioned: written over USB adb (ProvisionProvider, fleet's
//     prism-phone-enroll, also with --settings-only to rotate one) into the
//     app's private preferences ("provisioned"), which never leave the phone
//     (no backup, no device transfer: res/xml/data_extraction_rules.xml).
//     The last write wins.
//  2. Managed configuration (app restrictions, res/xml/app_restrictions.xml)
//     from an MDM, if one sets it (the phone has none since Prism is its Device Owner).

package at.quickme.prism

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.RestrictionsManager
import android.content.SharedPreferences
import android.os.Bundle
import at.quickme.prism.assistant.PrismHosts
import at.quickme.prism.core.ClaudeSpeech
import at.quickme.prism.netbird.Netbird
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

object Settings {
    /** Every setting, as in res/xml/app_restrictions.xml. */
    @JvmField
    val KEYS: List<String> = listOf(
        "prism_hosts", "prism_ca", "wake_hosts", "decision_url", "sentry_dsn", "exa_api_key",
        "relay_url", "relay_token", "t3_url", "prism_url", "device_name",
        "telemetry_url", "telemetry_user", "telemetry_password", "upload_token", "netbird_setup_key", "netbird_management_url",
        "background_restricted", "background_charging_only", "activity_recognition_denied", "background_exempt", "hotspot_key",
        "assistant_url", "assistant_api_key", "assistant_model", "dictation_model", "dictation_language",
        "call_mac", "watch_name", "adb_keys", "ferry_url", "ferry_token", "remote_buttons",
        "recordings_url", "recordings_key_id", "recordings_secret", "voice_filter",
        "settings_key", "settings_signer",
    )

    /** Sent inside the app after provisioned settings changed. */
    const val ACTION_CHANGED = "at.quickme.prism.SETTINGS_CHANGED"

    /**
     * What a receiver registered at run time (RECEIVER_NOT_EXPORTED) listens
     * to for new settings: provisioned ones, or managed configuration.
     */
    @JvmStatic
    fun changedFilter(): IntentFilter = IntentFilter(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED).apply {
        addAction(ACTION_CHANGED)
    }

    @JvmStatic
    fun announce(c: Context) {
        c.sendBroadcast(Intent(ACTION_CHANGED).setPackage(c.packageName))
    }

    /**
     * New provisioned settings take effect now: push, NetBird and
     * the jobs pick them up (after a write over adb or from the server).
     */
    @JvmStatic
    fun applied(c: Context) {
        announce(c)
        at.quickme.prism.remote.RemoteButtons.apply(c)
        try {
            PushService.start(c)
            Metrics.schedule(c)
            Updater.schedule(c)
            // Now: what waited for the bucket's key may not be tried again for hours.
            at.quickme.prism.recordings.Recordings.schedule(c, now = true)
            Netbird.start(c)
        } catch (e: RuntimeException) {
            // Not the Device Owner, so no service starts from the background:
            // they happen when the app opens.
            Log.w("PrismSettings", "starting the services: " + e.message)
        }
    }

    private fun provisioned(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences("provisioned", Context.MODE_PRIVATE)

    private fun restrictions(c: Context): Bundle =
        c.getSystemService(RestrictionsManager::class.java).applicationRestrictions ?: Bundle()

    private fun get(c: Context, key: String): String =
        (provisioned(c).getString(key, null) ?: restrictions(c).getString(key))?.trim() ?: ""

    /** A key's value, "" when unset (the defaults below don't apply). */
    @JvmStatic
    fun value(c: Context, key: String): String = get(c, key)

    /** Where a key's value comes from: "provisioned", "managed" or "" (unset). */
    @JvmStatic
    fun source(c: Context, key: String): String {
        if (provisioned(c).contains(key)) return "provisioned"
        val managed = restrictions(c).getString(key)
        return if (managed != null && managed.isNotBlank()) "managed" else ""
    }

    /**
     * Stores provisioned values: a value replaces the key's, null removes it
     * (managed configuration or the default applies again). Unknown keys are
     * refused before anything is written. Returns the keys that changed.
     */
    @JvmStatic
    @Synchronized
    fun provision(c: Context, values: Map<String, String?>): List<String> =
        storeSettings(c, values, null)

    private const val BUNDLE_REVISION = "_fleet_revision"

    fun bundleRevision(c: Context): Long = maxOf(
        provisioned(c).getLong(BUNDLE_REVISION, 0L),
        c.getSharedPreferences("server-settings", Context.MODE_PRIVATE).getLong("revision", 0L),
    )

    @Synchronized
    fun provisionBundle(c: Context, values: Map<String, String?>, revision: Long): List<String> {
        require(revision > bundleRevision(c)) { "stale settings revision" }
        return storeSettings(c, values, revision)
    }

    private fun storeSettings(c: Context, values: Map<String, String?>, revision: Long?): List<String> {
        for (key in values.keys) require(key in KEYS) { "unknown setting $key" }
        val prefs = provisioned(c)
        val edit = prefs.edit()
        val changed = ArrayList<String>()
        for ((key, value) in values) {
            val old = prefs.getString(key, null)
            val now = value?.trim()
            if (now == old) continue
            if (now == null) edit.remove(key) else edit.putString(key, now)
            changed.add(key)
        }
        // A restart must see the settings and their rollback protection together.
        if (revision != null) edit.putLong(BUNDLE_REVISION, revision)
        // Synchronously: enrollment reads the status right after.
        check(edit.commit()) { "could not store the settings" }
        return changed
    }

    /**
     * Whether a relay URL may be used: https, or plain http to this phone's
     * loopback, a test relay behind `adb reverse` for a debug build (only a
     * debug build allows cleartext traffic at all: android/default.nix).
     */
    @JvmStatic
    fun relayAllowed(url: String): Boolean =
        url.startsWith("https://") || url.startsWith("http://127.0.0.1:") || url.startsWith("http://localhost:")

    /** The relay (ntfy) base URL, e.g. https://ntfy.example.org. */
    @JvmStatic
    fun relayUrl(c: Context): String = get(c, "relay_url")

    /** This phone's access token on the relay. */
    @JvmStatic
    fun relayToken(c: Context): String = get(c, "relay_token")

    /** T3 Code's web app, for "Open in T3": <url>/<environment>/<thread>. */
    @JvmStatic
    fun t3Url(c: Context): String = get(c, "t3_url")

    /** General API origin. Health data uses the private hosts and recordings use the configured bucket. */
    @JvmStatic
    fun prismUrl(c: Context): String = PrismHosts.current.origin(get(c, "prism_url"))

    /**
     * This device's name: the Prism device and the metrics' instance label;
     * on the owner's watch (watch/Watch.kt) the watch's, which the phone also
     * answers its questions as.
     */
    @JvmStatic
    fun deviceName(c: Context): String = get(c, "device_name").ifEmpty {
        if (at.quickme.prism.watch.Watch.on(c)) at.quickme.prism.watch.Watch.DEFAULT_NAME else "phone"
    }

    /**
     * The paired watch's Prism device (watch/PhoneHub.kt): what the phone
     * answers the watch's questions as, and the instance of the watch's metrics.
     */
    @JvmStatic
    fun watchName(c: Context): String = get(c, "watch_name").ifEmpty { at.quickme.prism.watch.Watch.DEFAULT_NAME }

    /**
     * Prometheus remote write goes straight to the private telemetry ingress.
     * An explicit test destination still wins.
     */
    @JvmStatic
    fun telemetryUrl(c: Context): String =
        PrismHosts.current.telemetry(get(c, "telemetry_url"))

    @JvmStatic
    fun telemetryUser(c: Context): String = get(c, "telemetry_user").ifEmpty { "prism_phone" }

    @JvmStatic
    fun telemetryPassword(c: Context): String = get(c, "telemetry_password")

    /** This phone's credential for its private Prism hosts. */
    @JvmStatic
    fun uploadToken(c: Context): String = get(c, "upload_token")

    /** A NetBird setup key, used once to enroll this phone (netbird/Netbird.kt). */
    @JvmStatic
    fun netbirdSetupKey(c: Context): String = get(c, "netbird_setup_key")

    /** NetBird's management service; NetBird's hosted one unless configured otherwise. */
    @JvmStatic
    fun netbirdManagementUrl(c: Context): String = get(c, "netbird_management_url").ifEmpty { "https://api.netbird.io:443" }

    /**
     * The assistant's model gateway (assistant/Harness.kt): an OpenAI-compatible
     * chat completions API.
     */
    @JvmStatic
    fun assistantUrl(c: Context): String = get(c, "assistant_url")

    /** The gateway's API key; unset, the overlay starts T3 agents directly, without the assistant. */
    @JvmStatic
    fun assistantApiKey(c: Context): String = if (assistantUrl(c).isBlank()) "" else get(c, "assistant_api_key")

    /** Exa's API key for the assistant's web search (assistant/WebTools.kt); unset, Exa's free tier, which is rate limited. */
    @JvmStatic
    fun exaApiKey(c: Context): String = get(c, "exa_api_key")

    /**
     * Ferry, the owner's downloader, for Click'n'Load (ClickNLoad.kt,
     * docs/click-n-load.md): its base URL, e.g. https://ferry.example.org, and
     * its API token. Without both, port 9666 stays closed.
     */
    @JvmStatic
    fun ferryUrl(c: Context): String = get(c, "ferry_url")

    @JvmStatic
    fun ferryToken(c: Context): String = get(c, "ferry_token")

    /** The models the owner picks on the phone (Phone tab → Models): for the assistant's turns, for text and icons, and for what is dictated. */
    const val MODEL_ASSISTANT = "assistant"
    const val MODEL_TEXT = "text"
    const val MODEL_SPEECH = "speech"

    /** Counts the picks. */
    val modelPicks = MutableStateFlow(0)

    private fun models(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences("models", Context.MODE_PRIVATE)

    /** The model the owner picked on the phone for [role]; "" when none. */
    @JvmStatic
    fun pickedModel(c: Context, role: String): String = models(c).getString(role, null)?.trim().orEmpty()

    /** Picks [model] for [role] on this phone; null or blank goes back to what applies without a pick. */
    @JvmStatic
    fun pickModel(c: Context, role: String, model: String?) {
        val now = model?.trim().orEmpty()
        models(c).edit().apply { if (now.isEmpty()) remove(role) else putString(role, now) }.apply()
        modelPicks.update { it + 1 }
    }

    /**
     * The assistant's model on the gateway: the one picked on the phone, else
     * the published assistant_model; "" when neither. There is no default:
     * without a model the assistant says so instead of asking one nobody
     * chose (AssistantModel).
     */
    @JvmStatic
    fun assistantModel(c: Context): String = pickedModel(c, MODEL_ASSISTANT).ifEmpty { get(c, "assistant_model") }

    /**
     * The model that writes short text for the phone (the recent chats'
     * icons and words, drafted messages), picked on the phone; "" when none,
     * and then each use falls back to its own (the assistant's, dictation's).
     */
    @JvmStatic
    fun textModel(c: Context): String = pickedModel(c, MODEL_TEXT)

    /** The model that writes down what is dictated: Claude's dictation unless Gemini is picked on the phone. */
    fun speechModel(c: Context): String = pickedModel(c, MODEL_SPEECH).ifEmpty { ClaudeSpeech.MODEL }

    /**
     * The model that cleans up what is said to the assistant (Dictation.kt),
     * on the assistant's gateway. By default one of GitHub Copilot's included
     * models, so dictation uses no paid quota; any fast model the gateway
     * serves will do.
     */
    @JvmStatic
    fun dictationModel(c: Context): String = get(c, "dictation_model").ifEmpty { "copilot/gpt-4o-mini" }

    /** The language Claude's dictation listens for (a tag such as "de"; German also takes English and mixed speech). */
    @JvmStatic
    fun dictationLanguage(c: Context): String = get(c, "dictation_language").ifEmpty { java.util.Locale.getDefault().language.ifEmpty { "en" } }
}
