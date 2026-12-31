// Pairing the dev hosts' adb key from the phone, as Shizuku's manager pairs on
// Android 11+ (its AdbPairingService), except that a dev host pairs, not
// Prism: "Pair with the dev hosts" on the Shell access screen
//
//   1. turns Wireless debugging on (WRITE_SECURE_SETTINGS) and opens
//      Developer options at it;
//   2. posts a notification with a reply field for the six-digit code, so the
//      owner types the code without leaving Settings' "Pair device with
//      pairing code" dialog (leaving it closes it, and the code with it);
//   3. finds the dialog's pairing port with mDNS (_adb-tls-pairing._tcp, this
//      phone's own addresses only) and alerts again when it appears;
//   4. sends port and code to the dev hosts in a `pair` message on the relay
//      (Signal.pair); the first prism host to get it pairs the shared key
//      (prism's worker/src/shizuku.rs) and starts the shell server unless it
//      runs;
//   5. counts as success the host's ACTION_PAIRED broadcast (sent as adb's
//      shell user, through the transport it keeps, once `adb pair` succeeded)
//      or a server that attaches, or gives up after RESULT_MS with "Try again".
//
// On the watch the phone shows the notifications and asks for the code
// (watch/PhonePairing.kt), so nothing covers the dialog: set() tells it how
// it goes, and code() and cancel() take what the owner does there.
//
// The code lives only in the reply's Intent and in memory until it is sent:
// never in logcat, preferences or a file. Nothing comes back from the hosts
// but that broadcast and the server's start, so a failure can't say more.

package at.quickme.prism.shell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import at.quickme.prism.Log
import at.quickme.prism.R
import at.quickme.prism.core.ShellPairing
import at.quickme.prism.watch.Watch
import at.quickme.prism.watch.WatchSide
import java.text.DateFormat
import java.util.Date

internal object Pairing {
    private const val TAG = "PrismShell"
    private const val CHANNEL = "shell-pairing"
    private const val NOTIFICATION = 0x50414952 // "PAIR"
    private const val SERVICE = "_adb-tls-pairing._tcp"
    private const val KEY_CODE = "code"
    private const val ACTION_CODE = "at.quickme.prism.shell.PAIR_CODE"
    private const val ACTION_CANCEL = "at.quickme.prism.shell.PAIR_CANCEL"

    /**
     * A prism host paired: `am broadcast -a <this> -p at.quickme.prism`, as adb's
     * shell user. Only a sender with WRITE_SECURE_SETTINGS gets through (shell
     * has it; an app gets it only from adb).
     */
    const val ACTION_PAIRED = "at.quickme.prism.shell.PAIRED"

    /** ShellActivity starts pairing when its Intent has this (the notification's "Try again"). */
    const val EXTRA_PAIR = "at.quickme.prism.shell.PAIR"

    /** Without a code for this long, the notification and the search end. */
    private const val WAIT_MS = 10 * 60_000L

    /** A code typed before the pairing service was found waits this long for it. */
    private const val PORT_WAIT_MS = 15_000L

    /** After the code went out, a host must say it paired (or the server attach) within this. */
    const val RESULT_MS = 90_000L

    enum class Phase { IDLE, WAITING, SENDING, SENT, PAIRED, FAILED }

    /** What the screen shows: the phase, one line about it, and the pairing port if found. */
    data class State(val phase: Phase, val text: String = "", val port: Int? = null)

    @Volatile var state = State(Phase.IDLE)
        private set

    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context

    // Main thread only.
    private var discovery: NsdManager.DiscoveryListener? = null
    private val toResolve = ArrayList<NsdServiceInfo>()
    private var resolving = false
    private var port: Int? = null

    /** The pairing dialog's port, once found: the watch's adb bridge connects the dev hosts to it (watch/WatchAdb.kt). */
    internal fun pairingPort(): Int? = port
    private var service: String? = null
    private var pendingCode: String? = null // typed before the port was found; memory only
    private var pairedReceiver: BroadcastReceiver? = null

    private val GIVE_UP = Runnable { if (state.phase == Phase.WAITING) stop(Phase.IDLE, "") }
    private val NO_RESULT = Runnable {
        if (state.phase == Phase.SENT || state.phase == Phase.SENDING) {
            fail(
                "No dev host paired within ${RESULT_MS / 1000} s. The code may have been " +
                    "mistyped or the dialog closed; Wi-Fi and NetBird must be on.",
            )
        }
    }
    private val NO_PORT = Runnable {
        if (pendingCode != null && port == null) {
            pendingCode = null
            set(Phase.WAITING, "Prism didn't find the pairing service. Keep the pairing dialog open and type the code again.")
            notifyWaiting(alert = true)
        }
    }

    /** "Pair with the dev hosts" (the screen, or "Try again"): from an Activity, on the main thread. */
    fun start(c: Context) {
        app = c.applicationContext
        createChannel()
        val nm = app.getSystemService(NotificationManager::class.java)
        val off = !nm.areNotificationsEnabled() || nm.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
        if (off && !Watch.on(app)) {
            fail("Prism's notifications are off; the code is typed into one. Turn them on in Settings › Apps › Prism.", notify = false)
            return
        }
        if (!Signal.hasWifi()) {
            fail("Wireless debugging needs Wi-Fi: connect to a Wi-Fi network first.", notify = false)
            return
        }
        main.removeCallbacks(NO_RESULT)
        main.removeCallbacks(NO_PORT)
        pendingCode = null
        Signal.wirelessDebuggingForPairing()
        startDiscovery()
        set(Phase.WAITING, waitingText())
        notifyWaiting(alert = true)
        main.removeCallbacks(GIVE_UP)
        main.postDelayed(GIVE_UP, WAIT_MS)
        try {
            // Developer options at Wireless debugging, as Shizuku's manager opens it.
            c.startActivity(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: ActivityNotFoundException) {
            stop(Phase.FAILED, "Developer options are off: Settings › About phone › tap Build number seven times.")
        }
    }

    /** What the owner typed as the code, into the notification here or, for a watch, on the phone. */
    fun code(c: Context, text: CharSequence?) {
        main.post { typed(c, text) }
    }

    /** The owner cancelled from the notification. */
    fun cancel(c: Context) {
        main.post {
            if (!::app.isInitialized) app = c.applicationContext
            stop(Phase.IDLE, "")
        }
    }

    /** On the watch: the phone, where the code is typed, isn't connected. */
    fun noPhone() {
        main.post {
            if (state.phase == Phase.WAITING) fail("The phone isn't connected: the code is typed there.", here = true)
        }
    }

    /** A shell server attached (Shell.attach): after the code went out, that is a dev host's doing. */
    fun serverUp() = succeeded("Paired at ${time()}: a dev host started the shell server.")

    /** A host's ACTION_PAIRED: it paired, and the server runs (the broadcast came through it). */
    private fun hostPaired() = succeeded("Paired at ${time()}: the dev hosts can reach adb.")

    private fun succeeded(text: String) {
        main.post {
            if (state.phase != Phase.SENT && state.phase != Phase.SENDING) return@post
            main.removeCallbacks(NO_RESULT)
            unlistenPaired()
            set(Phase.PAIRED, text)
            val n = builder()
                .setContentTitle("Paired with the dev hosts")
                .setContentText("The shell server runs as uid 2000.")
                .setContentIntent(openScreen(false))
                .setAutoCancel(true)
                .setTimeoutAfter(60_000)
                .build()
            post(n)
        }
    }

    // --- The code ---

    private fun typed(c: Context, text: CharSequence?) {
        if (!::app.isInitialized) app = c.applicationContext
        when (state.phase) {
            Phase.SENDING, Phase.SENT -> return notifySent() // a second reply: the first is on its way
            Phase.PAIRED -> return
            else -> {}
        }
        val code = ShellPairing.code(text)
        if (code == null) {
            set(Phase.WAITING, "That wasn't six digits. Type the code from the dialog again.")
            return notifyWaiting(alert = false)
        }
        if (discovery == null) startDiscovery() // Prism's process was restarted meanwhile
        val p = port
        if (p == null) {
            pendingCode = code
            set(Phase.SENDING, "Looking for the pairing service…")
            notifySent()
            main.removeCallbacks(NO_PORT)
            main.postDelayed(NO_PORT, PORT_WAIT_MS)
            return
        }
        send(p, code)
    }

    private fun send(p: Int, code: String) {
        pendingCode = null
        main.removeCallbacks(NO_PORT)
        main.removeCallbacks(GIVE_UP)
        stopDiscovery()
        set(Phase.SENDING, "Sending the code to the dev hosts…", p)
        notifySent()
        listenPaired() // before it goes out: a host may answer within a second
        Signal.pair(p, code) { error ->
            main.post {
                if (state.phase != Phase.SENDING) return@post
                if (error != null) return@post fail("The code didn't reach the dev hosts: $error.")
                Log.i(TAG, "pairing: sent the code for port $p to the dev hosts")
                set(Phase.SENT, "Code sent at ${time()}; a dev host pairs and starts the shell server.", p)
                notifySent()
                main.removeCallbacks(NO_RESULT)
                main.postDelayed(NO_RESULT, RESULT_MS)
            }
        }
    }

    // --- The host's answer ---

    private fun listenPaired() {
        if (pairedReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                Log.i(TAG, "pairing: a dev host paired")
                hostPaired()
            }
        }
        pairedReceiver = r
        app.registerReceiver(
            r, android.content.IntentFilter(ACTION_PAIRED),
            android.Manifest.permission.WRITE_SECURE_SETTINGS, null, Context.RECEIVER_EXPORTED,
        )
    }

    private fun unlistenPaired() {
        val r = pairedReceiver ?: return
        pairedReceiver = null
        try {
            app.unregisterReceiver(r)
        } catch (e: IllegalArgumentException) {
            // Not registered.
        }
    }

    // --- The pairing service ---

    private fun startDiscovery() {
        if (discovery != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}

            override fun onDiscoveryStopped(type: String) {}

            override fun onStartDiscoveryFailed(type: String, error: Int) {
                Log.w(TAG, "pairing: mDNS discovery failed: $error")
                main.post { if (discovery === this) discovery = null }
            }

            override fun onStopDiscoveryFailed(type: String, error: Int) {}

            override fun onServiceFound(info: NsdServiceInfo) {
                main.post {
                    if (discovery !== this) return@post
                    toResolve.add(info)
                    resolveNext()
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                main.post { if (discovery === this && info.serviceName == service) lost() }
            }
        }
        discovery = listener
        try {
            app.getSystemService(NsdManager::class.java).discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: RuntimeException) {
            Log.w(TAG, "pairing: mDNS discovery", e)
            discovery = null
        }
    }

    private fun stopDiscovery() {
        toResolve.clear()
        port = null
        service = null
        val listener = discovery ?: return
        discovery = null
        try {
            app.getSystemService(NsdManager::class.java).stopServiceDiscovery(listener)
        } catch (e: RuntimeException) {
            // Already stopped.
        }
    }

    @Suppress("DEPRECATION") // resolveService: its successor needs API 34
    private fun resolveNext() {
        if (resolving || toResolve.isEmpty() || discovery == null) return
        resolving = true
        val info = toResolve.removeAt(0)
        app.getSystemService(NsdManager::class.java).resolveService(
            info,
            object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, error: Int) {
                    main.post {
                        resolving = false
                        resolveNext()
                    }
                }

                override fun onServiceResolved(i: NsdServiceInfo) {
                    main.post {
                        resolving = false
                        if (discovery != null && ShellPairing.portOk(i.port) && Signal.isOwn(i)) found(i.serviceName, i.port)
                        resolveNext()
                    }
                }
            },
        )
    }

    private fun found(name: String, p: Int) {
        if (p == port) return
        Log.i(TAG, "pairing: the pairing service listens on port $p")
        port = p
        service = name
        val code = pendingCode
        if (code != null) return send(p, code)
        if (state.phase == Phase.WAITING || state.phase == Phase.FAILED) {
            val where = if (Watch.on(app)) "on the phone" else "into Prism's notification"
            set(Phase.WAITING, "The pairing dialog is open: type its six-digit code $where.", p)
            notifyWaiting(alert = true) // over the dialog, as a heads-up
        }
    }

    /** The dialog closed. */
    private fun lost() {
        port = null
        service = null
        if (state.phase == Phase.WAITING) {
            set(Phase.WAITING, waitingText())
            notifyWaiting(alert = false)
        }
    }

    // --- State and notifications ---

    private fun set(phase: Phase, text: String, p: Int? = port) {
        state = State(phase, text, p)
        Shell.changed()
        if (::app.isInitialized && Watch.on(app)) WatchSide.pairing(app)
    }

    /** Shows [n], but not on a watch: there the phone does (WatchSide.pairing), and what the watch still shows is over. */
    private fun post(n: Notification, here: Boolean = !Watch.on(app)) {
        val nm = app.getSystemService(NotificationManager::class.java)
        if (here) nm.notify(NOTIFICATION, n) else nm.cancel(NOTIFICATION)
    }

    /** [here]: the notification shows on this device, on a watch too. */
    private fun fail(text: String, notify: Boolean = true, here: Boolean = !Watch.on(app)) {
        stop(Phase.FAILED, text)
        if (!notify) return
        val n = builder()
            .setContentTitle("Pairing with the dev hosts didn't finish")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openScreen(false))
            .addAction(Notification.Action.Builder(null, "Try again", openScreen(true)).build())
            .setAutoCancel(true)
            .build()
        post(n, here)
    }

    private fun stop(phase: Phase, text: String) {
        main.removeCallbacks(GIVE_UP)
        main.removeCallbacks(NO_RESULT)
        main.removeCallbacks(NO_PORT)
        pendingCode = null
        if (::app.isInitialized) {
            unlistenPaired()
            stopDiscovery()
            app.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        }
        set(phase, text, null)
    }

    private fun waitingText() =
        if (Watch.on(app)) "On the watch, in Wireless debugging, tap “Pair new device”, then type its code on the phone."
        else "In Wireless debugging, tap “Pair device with pairing code”, then type the code into Prism's notification."

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL, "Pairing with the dev hosts", NotificationManager.IMPORTANCE_HIGH)
        channel.description = "The pairing code for the dev hosts' adb key, typed while Settings shows it"
        channel.setSound(null, null)
        channel.setShowBadge(false)
        channel.lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun builder(): Notification.Builder =
        Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_prism)
            .setColor(0xFF4553C4.toInt())
            .setCategory(Notification.CATEGORY_STATUS)
            .setLocalOnly(true)

    private fun notifyWaiting(alert: Boolean) {
        val input = RemoteInput.Builder(KEY_CODE).setLabel("Six-digit pairing code").build()
        val reply = PendingIntent.getBroadcast(
            app, 1, Intent(app, Receiver::class.java).setAction(ACTION_CODE),
            // RemoteInput fills in the Intent: it must be mutable (explicit, so only Prism gets it).
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val p = port
        val n = builder()
            .setContentTitle(if (p != null) "Type the pairing code" else "Pair with the dev hosts")
            .setContentText(state.text)
            .setStyle(Notification.BigTextStyle().bigText(state.text))
            .setContentIntent(openScreen(false))
            .addAction(
                Notification.Action.Builder(null, "Enter code", reply)
                    .addRemoteInput(input)
                    .setAllowGeneratedReplies(false)
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                    .build(),
            )
            .addAction(Notification.Action.Builder(null, "Cancel", cancelIntent()).build())
            .setOngoing(true)
            .setOnlyAlertOnce(!alert)
            .build()
        post(n)
    }

    /** Sending or sent: no reply field any more (this also ends the reply's spinner). */
    private fun notifySent() {
        val n = builder()
            .setContentTitle("Pairing with the dev hosts")
            .setContentText(state.text)
            .setStyle(Notification.BigTextStyle().bigText(state.text))
            .setContentIntent(openScreen(false))
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Cancel", cancelIntent()).build())
            .build()
        post(n)
    }

    private fun cancelIntent(): PendingIntent = PendingIntent.getBroadcast(
        app, 2, Intent(app, Receiver::class.java).setAction(ACTION_CANCEL),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openScreen(pair: Boolean): PendingIntent {
        val i = Intent(app, ShellActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (pair) i.putExtra(EXTRA_PAIR, true)
        return PendingIntent.getActivity(app, if (pair) 4 else 3, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun time(): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())

    /** The notification's reply and Cancel. */
    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_CODE -> code(context, RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_CODE))
                ACTION_CANCEL -> cancel(context)
            }
        }
    }
}
