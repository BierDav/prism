// The phone's side of the Google Messages bridge (docs/gmessages-bridge.md):
// mautrix-gmessages (BierDav/mautrix-gmessages) talks to the unmodified
// Google Messages over the Messages-for-web protocol; Prism keeps Messages
// reachable and tells the bridge what only the phone knows. On the relay
// (ntfy), as the phone's relay user:
//
//  - `prism-gmessages` (Prism writes): `sims` on start, on every change of
//    the subscriptions and daily; `sms`, one per new SMS/MMS row in the
//    telephony provider (metadata only, never bodies; other parties' numbers
//    only as h(number)); `health` on change and every 6 h; `pong`.
//  - `gmessages-phone` (the bridge writes): read in PushService's stream
//    (PrismPush, RelayStream.extraTopics): `state` and `ping`.
//
// Keeping Messages reachable is BackgroundPolicy's (background_exempt); on
// `phone-not-responding` Prism applies those exemptions at once and wakes
// Messages without UI: a getType() on Messages' exported
// SharedStorageProvider. That binds the provider, which starts Messages'
// process if it isn't running (Messages answers "getType not supported";
// nothing is read or changed), the way an incoming FCM message would. A
// broadcast would also start it, but each of Messages' exported receivers
// does some work of its own; Messages' services aren't exported, and its
// device pairing screen (ui.ditto.DittoActivity) isn't either, nor can the
// shell user start it, so `unpaired`'s notification opens Messages' main
// screen and says where Device pairing is.
//
// Work runs on the "gmessages" thread; the periodic checks ride on
// MetricsJob's 15-minute run (tick), so they cost no wakeup of their own.

package at.quickme.prism

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.util.Log
import at.quickme.prism.core.GmBridgeState
import at.quickme.prism.core.GmHealth
import at.quickme.prism.core.GmMessageWatch
import at.quickme.prism.core.GmMessages
import at.quickme.prism.core.GmNumbers
import at.quickme.prism.core.GmProvider
import at.quickme.prism.core.GmSim
import at.quickme.prism.core.GmSms
import at.quickme.prism.shell.Shell
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

object Gmessages {
    private const val TAG = "PrismGmessages"
    const val PACKAGE = BackgroundPolicy.DEFAULT_EXEMPT

    /** Messages' exported provider that getType() reaches without reading anything (see the header). */
    private val WAKE_URI = Uri.parse("content://com.google.android.apps.messaging.shared.datamodel.provider.sharedstorage.SharedStorageProvider/prism")

    private const val CHANNEL = "gmessages"
    private const val CHANNEL_URGENT = "gmessages-urgent"
    private const val NOTIFICATION_TAG = "gmessages"

    private const val HEALTH_EVERY_MS = 6 * 3600_000L
    private const val SIMS_EVERY_MS = 24 * 3600_000L
    private const val RETRY_MS = 60_000L
    private const val OUTBOX_MAX = 500

    private lateinit var app: Context
    private var handler: Handler? = null
    private val h: Handler get() = handler!!

    // The "gmessages" thread only:
    private var subs: Map<Int, Sub> = emptyMap()
    private var watch: GmMessageWatch? = null
    private val outbox = ArrayDeque<String>()
    private var lastSims = ""
    private var lastSimsAt = 0L
    private var lastHealth = ""
    private var lastHealthAt = 0L
    private var triedIdentifiers = false
    private lateinit var bridge: GmBridgeState

    /** What an `sms` needs of its subscription. */
    private class Sub(val key: String?, val iso: String?, val number: String?)

    private val SCAN = Runnable { scan() }
    private val FLUSH = Runnable { flush() }
    private val ERROR_CHECK = Runnable { react(bridge.check(now())) }

    /** Whether this device takes part: a phone that has Google Messages (not the watch or the TV). */
    @JvmStatic
    fun enabled(c: Context): Boolean {
        if (at.quickme.prism.watch.Watch.on(c)) return false
        if (!c.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING)) return false
        return try {
            c.packageManager.getPackageInfo(PACKAGE, 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }

    /** Starts watching, once per process (PushService); does nothing where it isn't [enabled]. */
    @JvmStatic
    @Synchronized
    fun start(c: Context) {
        if (handler != null) return
        app = c.applicationContext
        if (!enabled(app)) return
        val t = HandlerThread("gmessages")
        t.start()
        val handler = Handler(t.looper)
        this.handler = handler
        channels()
        val prefs = prefs()
        bridge = GmBridgeState(prefs.getString("state", "") ?: "", prefs.getLong("since", 0), prefs.getString("detail", "") ?: "")
        // The listener is called once right away: the `sims` of the start.
        try {
            app.getSystemService(SubscriptionManager::class.java).addOnSubscriptionsChangedListener(
                { r -> handler.post(r) },
                object : SubscriptionManager.OnSubscriptionsChangedListener() {
                    override fun onSubscriptionsChanged() {
                        handler.post { sims(false) }
                    }
                },
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "subscriptions: " + e.message)
            handler.post { sims(true) }
        }
        // The telephony provider notifies content://mms-sms/ for every SMS and MMS change.
        try {
            app.contentResolver.registerContentObserver(
                Uri.parse("content://mms-sms/"), true,
                object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) {
                        handler.removeCallbacks(SCAN)
                        handler.postDelayed(SCAN, 2_000)
                    }
                },
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "observing the telephony provider: " + e.message)
        }
        handler.post {
            scan()
            health(force = false)
        }
    }

    /** MetricsJob's run (every 15 minutes, hourly while idle): `health` if changed or due, `sims` if due, the outbox again. */
    @JvmStatic
    fun tick(c: Context) {
        start(c)
        val handler = handler ?: return
        handler.post {
            if (SystemClock.elapsedRealtime() - lastSimsAt >= SIMS_EVERY_MS) sims(true)
            health(force = false)
            flush()
        }
    }

    /** The topics PushService's stream reads for the bridge. */
    @JvmStatic
    fun topics(c: Context): List<String> = if (enabled(c)) listOf(GmMessages.IN_TOPIC) else emptyList()

    /** A message on one of [topics], from the push stream's coroutine. */
    @JvmStatic
    fun received(c: Context, topic: String, text: String) {
        if (topic != GmMessages.IN_TOPIC) return
        start(c)
        val handler = handler ?: return
        val m = GmMessages.parse(text, Settings.deviceName(c).trim()) ?: return
        handler.post {
            when (m.type) {
                "ping" -> {
                    // A ping of the past (catch-up after a restart) has nobody waiting.
                    if (m.time > 0 && now() - m.time > 5 * 60) return@post
                    publish("pong", GmMessages.pongFields(m.id))
                    health(force = true)
                }
                "state" -> {
                    Log.i(TAG, "bridge: ${m.state}")
                    react(bridge.on(m.state, m.detail, m.time, now()))
                    prefs().edit().putString("state", bridge.state).putLong("since", bridge.since).putString("detail", bridge.detail).apply()
                }
            }
        }
    }

    private fun now(): Long = System.currentTimeMillis() / 1000

    private fun prefs() = app.getSharedPreferences("gmessages", Context.MODE_PRIVATE)

    // --- The bridge's state ---

    private fun react(r: GmBridgeState.Reaction) {
        h.removeCallbacks(ERROR_CHECK)
        r.checkAt?.let { h.postDelayed(ERROR_CHECK, (it - now()).coerceAtLeast(1) * 1000) }
        val nm = app.getSystemService(NotificationManager::class.java)
        if (r.clear) nm.cancel(NOTIFICATION_TAG, 0)
        r.notice?.let { notify(it) }
        if (r.revive) {
            val exempted = BackgroundPolicy.applyExemptions(app)
            wake()
            Log.i(TAG, "phone not responding: exemptions " + (if (exempted) "applied" else "not applied (no shell server)") + ", Messages woken")
            // Messages' process needs a moment to come up before `health` says it runs.
            h.postDelayed({ health(force = true) }, 5_000)
        }
    }

    /** Starts Messages' process without UI (see the header). */
    private fun wake() {
        try {
            app.contentResolver.getType(WAKE_URI)
        } catch (e: RuntimeException) {
            // Messages answers with an exception; its process runs now all the same.
        }
        if (!Shell.available()) return
        try {
            if (Shell.run(10_000, "pidof", PACKAGE).ok()) return
            // Prism couldn't reach the provider (package visibility, or Android refused): as the shell.
            Shell.run(15_000, "content", "gettype", "--uri", WAKE_URI.toString())
        } catch (e: IOException) {
            Log.w(TAG, "waking Messages: " + e.message)
        }
    }

    private fun channels() {
        val nm = app.getSystemService(NotificationManager::class.java)
        val normal = NotificationChannel(CHANNEL, "Google Messages bridge", NotificationManager.IMPORTANCE_DEFAULT)
        normal.description = "The bridge of your SMS and RCS to Matrix lost Google Messages for a while"
        val urgent = NotificationChannel(CHANNEL_URGENT, "Google Messages bridge: unpaired", NotificationManager.IMPORTANCE_HIGH)
        urgent.description = "The bridge was unpaired and gets no SMS or RCS until you pair it again"
        nm.createNotificationChannels(listOf(normal, urgent))
    }

    private fun notify(notice: GmBridgeState.Notice) {
        val open = app.packageManager.getLaunchIntentForPackage(PACKAGE)
            ?: Intent(Intent.ACTION_MAIN).setComponent(ComponentName(PACKAGE, "com.google.android.apps.messaging.ui.ConversationListActivity"))
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val tap = PendingIntent.getActivity(app, NOTIFICATION_TAG.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val (channel, title, text) = when (notice) {
            GmBridgeState.Notice.UNPAIRED -> Triple(
                CHANNEL_URGENT, "Google Messages bridge unpaired",
                "No SMS or RCS reach Matrix. Pair it again: Messages › your profile picture › Device pairing › QR code scanner, and scan the bridge's code.",
            )
            GmBridgeState.Notice.OTHER_BROWSER -> Triple(
                CHANNEL, "Google Messages bridge: another browser took over",
                "Messages for web was opened elsewhere; the bridge takes it back by itself.",
            )
            GmBridgeState.Notice.ERROR -> Triple(
                CHANNEL, "Google Messages bridge has an error",
                bridge.detail.ifBlank { "It has been failing for 15 minutes." },
            )
        }
        val b = Notification.Builder(app, channel)
            .setSmallIcon(R.drawable.ic_prism)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(tap)
            .setAutoCancel(false)
            .setCategory(if (notice == GmBridgeState.Notice.UNPAIRED) Notification.CATEGORY_ERROR else Notification.CATEGORY_STATUS)
        if (notice == GmBridgeState.Notice.UNPAIRED) {
            b.addAction(Notification.Action.Builder(null, "Open Messages", tap).build())
        }
        app.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_TAG, 0, b.build())
    }

    // --- sims ---

    /** The per-phone secret of the SIM keys: random, made once, never leaves the phone. */
    private fun secret(): ByteArray {
        val p = prefs()
        p.getString("secret", null)?.let { hex -> if (hex.length == 64) return ByteArray(32) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }
        val b = ByteArray(32).also { SecureRandom().nextBytes(it) }
        p.edit().putString("secret", b.joinToString("") { "%02x".format(it.toInt() and 0xff) }).commit()
        return b
    }

    private fun granted(permission: String) = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** Every subscription Android knows except satellite-only ones; `sims` if they changed (or [due]). */
    private fun sims(due: Boolean) {
        val sm = app.getSystemService(SubscriptionManager::class.java)
        var all = readSubscriptions(sm) ?: return
        // ICCIDs come with READ_PHONE_STATE to the Device Owner; if Android
        // withholds them anyway, the shell grants Prism READ_DEVICE_IDENTIFIERS
        // (the app op TelephonyPermissions also accepts), once per process.
        if (all.isNotEmpty() && all.all { it.iccId.isNullOrEmpty() } && !triedIdentifiers && Shell.available()) {
            triedIdentifiers = true
            try {
                Shell.run(15_000, "cmd", "appops", "set", app.packageName, "READ_DEVICE_IDENTIFIERS", "allow")
                Log.i(TAG, "no ICCIDs: allowed READ_DEVICE_IDENTIFIERS through the shell")
                all = readSubscriptions(sm) ?: all
            } catch (e: IOException) {
                Log.w(TAG, "READ_DEVICE_IDENTIFIERS: " + e.message)
            }
        }
        val secret = secret()
        val sims = ArrayList<GmSim>()
        val next = HashMap<Int, Sub>()
        for (info in all) {
            if (Build.VERSION.SDK_INT >= 35 && info.isOnlyNonTerrestrialNetwork) continue
            val iso = info.countryIso?.lowercase()?.takeIf { it.length == 2 }
            val number = ownNumber(sm, info)?.let { GmNumbers.e164(it, iso, ::platformE164) }
            val key = GmNumbers.simKey(secret, info.iccId)
            val active = info.simSlotIndex >= 0
            sims.add(
                GmSim(
                    sub = info.subscriptionId, key = key, active = active,
                    slot = info.simSlotIndex.takeIf { active },
                    port = (if (Build.VERSION.SDK_INT >= 33) info.portIndex else 0).takeIf { active && it >= 0 },
                    number = number,
                    carrier = info.carrierName?.toString()?.trim()?.ifEmpty { null },
                    name = info.displayName?.toString()?.trim()?.ifEmpty { null },
                    carrierId = info.carrierId.takeIf { it >= 0 },
                    color = GmSim.color(info.iconTint),
                ),
            )
            next[info.subscriptionId] = Sub(key, iso, number)
        }
        subs = next
        val default = SubscriptionManager.getDefaultSmsSubscriptionId().takeIf { it >= 0 }
        val fields = GmMessages.simsFields(default, sims)
        val canonical = JsonObject(fields).toString()
        if (!due && canonical == lastSims && lastSimsAt != 0L) return
        if (sims.any { it.key == null }) Log.w(TAG, "ICCIDs unreadable: some SIM keys are null")
        lastSims = canonical
        lastSimsAt = SystemClock.elapsedRealtime()
        publish("sims", fields)
    }

    private fun readSubscriptions(sm: SubscriptionManager): List<SubscriptionInfo>? = try {
        if (!granted(Manifest.permission.READ_PHONE_STATE)) {
            Log.w(TAG, "no READ_PHONE_STATE: no sims")
            null
        } else {
            // Inactive eSIM profiles too; public since API 34 (before, only the active ones).
            if (Build.VERSION.SDK_INT >= 34) sm.allSubscriptionInfoList.orEmpty() else sm.activeSubscriptionInfoList.orEmpty()
        }
    } catch (e: SecurityException) {
        Log.w(TAG, "subscriptions: " + e.message)
        null
    }

    @Suppress("DEPRECATION") // SubscriptionInfo.number: below API 33, and the fallback when getPhoneNumber has none
    private fun ownNumber(sm: SubscriptionManager, info: SubscriptionInfo): String? {
        if (Build.VERSION.SDK_INT >= 33 && granted(Manifest.permission.READ_PHONE_NUMBERS)) {
            try {
                sm.getPhoneNumber(info.subscriptionId).takeIf { it.isNotBlank() }?.let { return it }
            } catch (e: SecurityException) {
                // The deprecated field below, if Android fills it.
            }
        }
        return info.number?.takeIf { it.isNotBlank() }
    }

    /** Android's libphonenumber-backed formatter for a national number. */
    private fun platformE164(number: String, iso: String): String? = PhoneNumberUtils.formatNumberToE164(number, iso)

    // --- sms ---

    /** New rows in the telephony provider: `sms` events (GmMessageWatch decides which and when). */
    private fun scan() {
        h.removeCallbacks(SCAN)
        if (!granted(Manifest.permission.READ_SMS)) return
        if (subs.isEmpty()) sims(false)
        val p = prefs()
        var w = watch
        if (w == null) {
            val lastSms = p.getLong("last_sms", -1)
            val lastMms = p.getLong("last_mms", -1)
            if (lastSms < 0 || lastMms < 0) {
                // First run: only note where the provider is; history isn't news.
                val s = maxId(Telephony.Sms.CONTENT_URI)
                val m = maxId(Telephony.Mms.CONTENT_URI)
                if (s == null || m == null) return
                p.edit().putLong("last_sms", s).putLong("last_mms", m).apply()
                watch = GmMessageWatch(s, m)
                return
            }
            w = GmMessageWatch(lastSms, lastMms).also { watch = it }
        }
        val now = System.currentTimeMillis()
        val events = ArrayList<GmSms>()
        try {
            events.addAll(w.update("sms", smsRows(w), now))
            events.addAll(w.update("mms", mmsRows(w), now))
        } catch (e: RuntimeException) {
            Log.w(TAG, "reading the telephony provider: " + e.message)
            return
        }
        p.edit().putLong("last_sms", w.lastSms).putLong("last_mms", w.lastMms).apply()
        for (e in events.sortedBy { it.at }) publish("sms", GmMessages.smsFields(e))
        w.nextDue()?.let { h.postDelayed(SCAN, (it - now).coerceAtLeast(1_000)) }
    }

    private fun maxId(uri: Uri): Long? = try {
        app.contentResolver.query(uri, arrayOf("_id"), null, null, "_id DESC")?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
    } catch (e: RuntimeException) {
        Log.w(TAG, "reading the telephony provider: " + e.message)
        null
    }

    /** Rows above the last seen and the held ones; ids only, the newest 200 at most. */
    private fun selection(w: GmMessageWatch, kind: String): String {
        val held = w.heldIds(kind)
        return "_id > ${w.last(kind)}" + if (held.isEmpty()) "" else " OR _id IN (" + held.joinToString(",") + ")"
    }

    private fun smsRows(w: GmMessageWatch): List<GmMessageWatch.Row> {
        val rows = ArrayList<GmMessageWatch.Row>()
        app.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf("_id", Telephony.Sms.TYPE, Telephony.Sms.DATE, Telephony.Sms.SUBSCRIPTION_ID, Telephony.Sms.ADDRESS),
            selection(w, "sms"), null, "_id ASC",
        )?.use { c ->
            while (c.moveToNext() && rows.size < 200) {
                val id = c.getLong(0)
                val ds = GmProvider.sms(c.getInt(1))
                val event = ds?.let { (dir, status) ->
                    val sub = if (c.isNull(3)) -1 else c.getInt(3)
                    val s = subs[sub]
                    val address = c.getString(4)?.trim().orEmpty()
                    GmSms(
                        "sms", dir, sub, s?.key, c.getLong(2),
                        if (address.isEmpty()) emptyList() else listOf(GmNumbers.h(address, s?.iso ?: defaultIso(), ::platformE164)),
                        status,
                    )
                }
                rows.add(GmMessageWatch.Row("sms", id, event))
            }
        }
        return rows
    }

    private fun mmsRows(w: GmMessageWatch): List<GmMessageWatch.Row> {
        val rows = ArrayList<GmMessageWatch.Row>()
        val own = subs.values.mapNotNull { it.number }
        app.contentResolver.query(
            Telephony.Mms.CONTENT_URI,
            arrayOf("_id", Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_TYPE, Telephony.Mms.DATE, Telephony.Mms.SUBSCRIPTION_ID),
            selection(w, "mms"), null, "_id ASC",
        )?.use { c ->
            while (c.moveToNext() && rows.size < 200) {
                val id = c.getLong(0)
                val ds = GmProvider.mms(c.getInt(1), c.getInt(2))
                val event = ds?.let { (dir, status) ->
                    val sub = if (c.isNull(4)) -1 else c.getInt(4)
                    val s = subs[sub]
                    val iso = s?.iso ?: defaultIso()
                    val addrs = GmProvider.participants(mmsAddresses(id), dir == "in", own)
                        .map { GmNumbers.h(it, iso, ::platformE164) }.distinct()
                    // The MMS date is in seconds.
                    GmSms("mms", dir, sub, s?.key, c.getLong(3) * 1000, addrs, status)
                }
                rows.add(GmMessageWatch.Row("mms", id, event))
            }
        }
        return rows
    }

    private fun mmsAddresses(id: Long): List<Pair<String, Int>> {
        val out = ArrayList<Pair<String, Int>>()
        app.contentResolver.query(
            Uri.parse("content://mms/$id/addr"), arrayOf(Telephony.Mms.Addr.ADDRESS, Telephony.Mms.Addr.TYPE), null, null, null,
        )?.use { c ->
            while (c.moveToNext()) c.getString(0)?.let { out.add(it to c.getInt(1)) }
        }
        return out
    }

    /** The default SMS SIM's country, for a message whose subscription is unknown. */
    private fun defaultIso(): String? = subs[SubscriptionManager.getDefaultSmsSubscriptionId()]?.iso ?: subs.values.firstNotNullOfOrNull { it.iso }

    // --- health ---

    private fun health(force: Boolean) {
        val pm = app.packageManager
        val versionCode = try {
            pm.getPackageInfo(PACKAGE, 0).longVersionCode
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
        val smsRole = try {
            Telephony.Sms.getDefaultSmsPackage(app) == PACKAGE
        } catch (e: RuntimeException) {
            null
        }
        val dozeExempt = try {
            app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(PACKAGE)
        } catch (e: RuntimeException) {
            null
        }
        var bucket: Int? = null
        var runAny: String? = null
        var exempt: Boolean? = null
        var running: Boolean? = null
        val shell = Shell.available()
        if (shell) {
            try {
                val r = Shell.run(
                    20_000, "sh", "-c",
                    "am get-standby-bucket $PACKAGE; echo @@; cmd appops get $PACKAGE RUN_ANY_IN_BACKGROUND; echo @@; " +
                        "cmd appops get $PACKAGE SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS; echo @@; pidof $PACKAGE",
                )
                val parts = r.stdout.split("@@")
                if (parts.size == 4) {
                    bucket = GmHealth.bucket(parts[0])
                    runAny = GmHealth.appopsMode(parts[1], "RUN_ANY_IN_BACKGROUND")
                    exempt = GmHealth.appopsMode(parts[2], "SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS")?.let { it == "allow" }
                    running = parts[3].trim().isNotEmpty()
                }
            } catch (e: IOException) {
                Log.w(TAG, "health: " + e.message)
            }
        }
        val health = GmHealth(versionCode, smsRole, dozeExempt, bucket, runAny, exempt, running, shell, network())
        val fields = health.fields()
        val canonical = JsonObject(fields).toString()
        val due = SystemClock.elapsedRealtime() - lastHealthAt >= HEALTH_EVERY_MS || lastHealthAt == 0L
        if (!force && !due && canonical == lastHealth) return
        lastHealth = canonical
        lastHealthAt = SystemClock.elapsedRealtime()
        publish("health", fields)
    }

    private fun network(): String? = try {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    } catch (e: RuntimeException) {
        null
    }

    // --- The relay ---

    /** Queues one message for `prism-gmessages` and sends what is queued. */
    private fun publish(type: String, fields: Map<String, JsonElement>) {
        val body = GmMessages.envelope(Settings.deviceName(app).trim(), type, now(), fields)
        outbox.addLast(body)
        while (outbox.size > OUTBOX_MAX) outbox.removeFirst()
        flush()
    }

    /** Sends the queue in order; what the relay didn't take is tried again in a minute. */
    private fun flush() {
        h.removeCallbacks(FLUSH)
        val base = Settings.relayUrl(app)
        if (!Settings.relayAllowed(base)) {
            if (outbox.isNotEmpty()) Log.w(TAG, "no relay configured; dropping ${outbox.size} message(s) for the bridge")
            outbox.clear()
            return
        }
        val token = Settings.relayToken(app).trim()
        val url = base.trim().trimEnd('/') + "/" + GmMessages.OUT_TOPIC
        while (outbox.isNotEmpty()) {
            val body = outbox.first()
            val code = try {
                val http = URL(url).openConnection() as HttpURLConnection
                http.connectTimeout = 15_000
                http.readTimeout = 15_000
                http.requestMethod = "POST"
                http.doOutput = true
                if (token.isNotEmpty()) http.setRequestProperty("Authorization", "Bearer $token")
                http.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                http.responseCode.also { http.disconnect() }
            } catch (e: IOException) {
                Log.w(TAG, "can't reach the relay: " + e.message)
                -1
            }
            when {
                code / 100 == 2 -> outbox.removeFirst()
                code == 400 || code == 413 -> {
                    Log.w(TAG, "relay refused a message (HTTP $code); dropped")
                    outbox.removeFirst()
                }
                else -> {
                    if (code > 0) Log.w(TAG, "relay answered HTTP $code on ${GmMessages.OUT_TOPIC}")
                    h.postDelayed(FLUSH, RETRY_MS)
                    return
                }
            }
        }
    }
}
