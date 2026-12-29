// The main screen: four tabs. Alerts (the Prism server's alerts and agents,
// an alert beside the list where there is room), Machines (the hosts' CPU,
// memory, disk and network), Subscriptions (what the assistant's scripts
// watch, and what they sent) and Phone (NetBird, push and metrics;
// "TV" on a TV). T3 questions wait as sticky notifications (Questions.kt),
// each opening its own full-screen activity. HomeNav.kt lays it out for the window: a phone, a foldable, a tablet or a TV. Everything reloads
// by itself: on resume, on every push, and every 30 s while on screen.

package at.quickme.prism

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import at.quickme.overdub.ui.OverdubFrame
import at.quickme.prism.netbird.Netbird
import at.quickme.prism.shell.Shell
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.PrismTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_TAB = "tab"

        /** Opens this alert (its id, a Long) on the Alerts tab. */
        const val EXTRA_ALERT = "alertId"
        const val TAB_ALERTS = "alerts"
        const val TAB_MACHINES = "machines"
        const val TAB_SUBSCRIPTIONS = "subscriptions"
        const val TAB_PHONE = "phone"

        /** Opens the main screen on a tab (from notifications). */
        @JvmStatic
        fun intent(c: Context, tab: String): Intent = Intent(c, MainActivity::class.java)
            .putExtra(EXTRA_TAB, tab)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        /** Opens one alert (from notifications). */
        @JvmStatic
        fun alertIntent(c: Context, id: Long): Intent = Intent(c, MainActivity::class.java)
            .putExtra(EXTRA_ALERT, id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    /** Where an intent asks to go, until Home has gone there. */
    private var request by mutableStateOf<Route?>(null)
    private var askedVpnConsent = false
    private val vpnConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) Netbird.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (at.quickme.prism.watch.Watch.on(this)) {
            // The watch has screens of its own (watch/WatchUi.kt); this is
            // the launcher's entry only until WatchSide.start switched it.
            super.onCreate(savedInstanceState)
            at.quickme.prism.watch.WatchSide.start(this)
            startActivity(at.quickme.prism.watch.WatchSide.home(this))
            finish()
            return
        }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Recreated, the back stack comes back on its own (HomeNav.Saver).
        if (savedInstanceState == null) {
            request = route(intent)
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        Dpc.setUp(this)
        PushService.start(this)
        Hotspot.apply(this)
        Metrics.schedule(this)
        Netbird.start(this)
        Updater.schedule(this)
        at.quickme.prism.watch.AdbBridge.start(this)
        setContent {
            PrismTheme {
                var isOverdubOpen by rememberSaveable { mutableStateOf(false) }
                // A notification takes precedence even when restoring the page after process death.
                OverdubFrame(overdub, isOverdubOpen && request == null, { isOverdubOpen = it }) {
                    Home(request, onRequestDone = {
                        isOverdubOpen = false
                        request = null
                    }, onOverdub = { isOverdubOpen = true })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        route(intent)?.let { request = it }
    }

    private fun route(intent: Intent): Route? = when {
        intent.hasExtra(EXTRA_ALERT) -> Route.AlertDetail(intent.getLongExtra(EXTRA_ALERT, 0))
        intent.hasExtra(EXTRA_TAB) -> Route.Top(Tab.of(intent.getStringExtra(EXTRA_TAB)))
        else -> null
    }

    override fun onResume() {
        super.onResume()
        Shell.front()
        // The wake word listens again if it should (Android lets it start only now, with Prism in front).
        at.quickme.prism.wake.WakeWord.resume(this)
        // NetBird connects by itself; only the system's VPN consent needs the
        // owner, once (a Device Owner's always-on VPN never asks).
        val consent = if (Netbird.on(this)) Netbird.needsConsent(this) else null
        if (consent != null && !askedVpnConsent) {
            askedVpnConsent = true
            vpnConsent.launch(consent)
        } else {
            Netbird.start(this)
        }
    }

}

enum class Tab(val key: String, val label: String, private val glyph: ImageVector) {
    Alerts(MainActivity.TAB_ALERTS, "Inbox", PrismIcons.Prism),
    Machines(MainActivity.TAB_MACHINES, "Machines", PrismIcons.Server),
    Subscriptions(MainActivity.TAB_SUBSCRIPTIONS, "Garden", PrismIcons.Bell),
    Phone(MainActivity.TAB_PHONE, "Phone", PrismIcons.Phone);

    /** The tab's name; the Phone tab is "TV" on a TV. */
    @Composable
    fun title(): String = if (this == Phone && Tv.on(LocalContext.current)) "TV" else label

    @Composable
    fun icon(): ImageVector = if (this == Phone && Tv.on(LocalContext.current)) PrismIcons.Tv else glyph

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Alerts
    }
}

@Composable
private fun Home(
    request: Route?,
    onRequestDone: () -> Unit,
    onOverdub: () -> Unit,
) {
    val context = LocalContext.current
    val nav = rememberSaveable(saver = HomeNav.Saver) { HomeNav() }
    val alerts = remember { AlertsState() }
    val machines = remember { MachinesState() }
    val questions = remember { QuestionsState() }
    val subscriptions = remember { SubscriptionsState() }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    // Keyed: values saved in one composable share a key and come back by order, so after an
    // Overdub reload [nav] could be handed one of these.
    var isOwnerOpen by key("owner") { rememberSaveable { mutableStateOf(false) } }
    val screens = key("screens") { rememberSaveableStateHolder() }

    LaunchedEffect(request) {
        when (request) {
            is Route.Top -> nav.select(request.tab)
            is Route.AlertDetail -> nav.openAlert(request.id)
            null -> return@LaunchedEffect
        }
        isOwnerOpen = false
        onRequestDone()
    }

    // Alerts and questions follow the server's push while the screen is up,
    // and a slow poll repairs a push that got lost.
    LifecycleResumeEffect(Unit) {
        val reload = Runnable {
            scope.launch { alerts.load(context) }
            scope.launch { questions.load(context) }
            scope.launch { subscriptions.load(context) }
        }
        PrismPush.listen(reload)
        Netbird.listen(reload)
        reload.run()
        val poll = scope.launch {
            while (true) {
                delay(30_000)
                reload.run()
            }
        }
        onPauseOrDispose {
            PrismPush.unlisten(reload)
            Netbird.unlisten(reload)
            poll.cancel()
        }
    }

    // The page instead of the tabs, whose state waits (as in OverdubFrame). Not a Route:
    // an Overdub update can't add an entry to Navigation 3.
    if (isOwnerOpen) {
        DeviceOwnerScreen(onBack = { isOwnerOpen = false })
        return
    }
    screens.SaveableStateProvider("home") {
        HomeScaffold(
            nav, alerts, questions,
            subscriptions = subscriptions,
            snackbar = snackbar,
            tabContent = { t, padding ->
                val show: (String) -> Unit = { text -> scope.launch { snackbar.showSnackbar(text) } }
                when (t) {
                    Tab.Alerts -> AlertsTab(
                        alerts, padding, show, onOpen = nav::openAlert, selected = nav.alert,
                        notifications = subscriptions.list,
                        onDismiss = { ids -> scope.launch { subscriptions.dismiss(context, ids, show) } },
                        onDecide = { approve, dismiss -> scope.launch { subscriptions.decide(context, approve, dismiss, show) } },
                    )
                    Tab.Machines -> {
                        MachinesPoll(machines)
                        MachinesTab(machines, padding)
                    }
                    Tab.Subscriptions -> SubscriptionsTab(subscriptions, padding, show)
                    Tab.Phone -> PhoneTab(padding, onOverdub, onOwner = { isOwnerOpen = true })
                }
            },
            alertContent = { id -> AlertScreen(id, onBack = nav::back) },
        )
    }
}
