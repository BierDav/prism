// The screens beside the main one: an alert (AlertScreen), a ringing subscription (RingActivity), NetBird (NetbirdActivity),
// shell access (ShellActivity) and an app's request for it (PermissionActivity),
// what the assistant may do in other apps (AppActionsActivity), and updates (overdub-ui/).

package at.quickme.prism.previews

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.Preview
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.ui.Changes
import at.quickme.overdub.ui.OverdubFrame
import at.quickme.overdub.ui.OverdubPage
import at.quickme.overdub.ui.OverdubState
import at.quickme.overdub.ui.TemporaryPreferences
import at.quickme.prism.AlertContent
import at.quickme.prism.AppActionsContent
import at.quickme.prism.DeviceOwnerContent
import at.quickme.prism.HotspotContent
import at.quickme.prism.HotspotState
import at.quickme.prism.NetbirdContent
import at.quickme.prism.Sample
import at.quickme.prism.assistant.core.ActionApp
import at.quickme.prism.assistant.core.AppFunction
import at.quickme.prism.ModelsContent
import at.quickme.prism.ModelsState
import at.quickme.prism.core.ClaudeSpeech
import at.quickme.prism.healthdata.HealthDataContent
import at.quickme.prism.healthdata.HealthDataState
import at.quickme.prism.healthdata.HealthKind
import at.quickme.prism.healthdata.HealthProgress
import at.quickme.prism.shell.Pairing
import at.quickme.prism.shell.PermissionContent
import at.quickme.prism.shell.ShellContent
import at.quickme.prism.recordings.Recordings
import at.quickme.prism.recordings.RecordingsContent
import at.quickme.prism.recordings.RecordingsState
import at.quickme.prism.ui.Health

@Composable
internal fun SampleAlert(id: Long, busy: String? = null, error: String? = null) {
    val alert = remember { Sample.alerts().first { it.id == id } }
    AlertContent(id, alert, error, busy, remember { SnackbarHostState() }, onBack = {}, onAction = {})
}

/** A critical cluster alert with an agent that asks something. */
@ScreenPreviews
@Composable
private fun AlertPreview() = Themed { SampleAlert(412) }

/** A failed machine check: its command and output. */
@ScreenPreviews
@Preview(name = "whole", device = PHONE, heightDp = 1500)
@Composable
private fun AlertMachineCheckPreview() = Themed { SampleAlert(409) }

/** Starting a fix, after the last load failed. */
@Preview(name = "busy", device = PHONE)
@Composable
private fun AlertBusyPreview() = Themed { SampleAlert(405, busy = "fix", error = "Prism did not answer: timeout after 10 s.") }

/** Still loading. */
@Preview(name = "loading", device = PHONE)
@Composable
private fun AlertLoadingPreview() = Themed {
    AlertContent(412, null, null, null, remember { SnackbarHostState() }, onBack = {}, onAction = {})
}

/** A subscription that rings, full screen over the lock screen (RingActivity). */
@ScreenPreviews
@Composable
private fun RingPreview() = Themed {
    at.quickme.prism.RingScreen(
        "Alexander's offer arrived", "Angebot Dachsanierung, Haus Kellergasse 12", hasLink = true, ringing = true,
        onDismiss = {}, onOpen = {}, animate = false,
    )
}

/** NetBird: on, connected, with an exit node picked. */
@ScreenPreviews
@Composable
private fun NetbirdPreview() = Themed {
    val s = remember { Sample.phoneStatus("vps-falkenstein") }
    NetbirdContent(
        s.netbird, s.netbirdOn, s.netbirdConnected, s.exitNodes, s.exitNode, Sample.resources, Sample.enabledResources,
        onToggle = {}, onExitNode = {}, onResourceToggle = { _, _ -> }, onBack = {},
    )
}

/** The Device Owner page, with the role. */
@ScreenPreviews
@Composable
private fun DeviceOwnerPreview() = Themed { DeviceOwnerContent(owner = true, onRelease = {}, onBack = {}) }

/** … and without it. */
@Preview(name = "not-owner", device = PHONE)
@Composable
private fun DeviceOwnerReleasedPreview() = Themed { DeviceOwnerContent(owner = false, onRelease = {}, onBack = {}) }

/** The hotspot: Always on, two devices, and its network. */
@ScreenPreviews
@Composable
private fun HotspotPreview() = Themed {
    HotspotContent(
        HotspotState("normal", on = true, info = remember { Sample.hotspot() }, error = null, shell = true),
        busy = null, notice = null, onKeepOn = {}, onTurnOn = {}, onTurnOff = {}, onSave = {}, onShell = {}, onBack = {},
    )
}

/** Other apps' actions: through the shell, one app allowed. */
@ScreenPreviews
@Composable
private fun AppActionsPreview() = Themed {
    fun app(label: String, pkg: String, allowed: Boolean, vararg names: String) =
        ActionApp(pkg, label, allowed, names.map { AppFunction(pkg, "$pkg.Actions#$it") })
    AppActionsContent(
        listOf(
            app("Lantern", "com.example.lantern", true, "searchFilms", "play", "continueWatching", "listDevices", "pause"),
            app("Paper Notes", "com.example.notes", false, "addNote", "searchNotes"),
        ),
        problem = null, throughShell = true, onThroughShell = {}, onAllow = { _, _ -> }, onBack = {},
    )
}

/** … and as it is until the owner switches the way through the shell on. */
@Preview(name = "off", device = PHONE)
@Composable
private fun AppActionsOffPreview() = Themed {
    AppActionsContent(
        null,
        problem = "Android lets only the assistants on its own list use other apps' actions, and Prism isn't on it.",
        throughShell = false, onThroughShell = {}, onAllow = { _, _ -> }, onBack = {},
    )
}

/** Health data: four kinds shared, the history still being read. */
@ScreenPreviews
@Composable
private fun HealthDataPreview() = Themed {
    val kinds = setOf(HealthKind.STEPS, HealthKind.HEART_RATE, HealthKind.RESTING_HEART_RATE, HealthKind.SLEEP)
    HealthDataContent(
        HealthDataState(
            available = true, enabled = true, destination = "prism.example", kinds = kinds, history = true, missing = 1,
            status = Health.Busy to "Reading the history",
            progress = remember { kinds.associateWith { HealthProgress(sent = 1240, syncedAt = System.currentTimeMillis() - 600_000) } },
        ),
        onEnabled = {}, onKinds = {}, onHistory = {}, onAllow = {}, onSync = {}, onForget = {}, onBack = {},
    )
}

/** The models: Gemini writes down, the text model isn't picked. */
@ScreenPreviews
@Composable
private fun ModelsPreview() = Themed {
    ModelsContent(
        ModelsState("claude-opus-5-5(low)", "", ClaudeSpeech.GEMINI, published = "", available = Sample.MODELS),
        onPick = { _, _ -> }, onReload = {}, onBack = {},
    )
}

/** Voice recordings: both kinds kept, some still waiting for Wi-Fi. */
@ScreenPreviews
@Composable
private fun RecordingsPreview() = Themed {
    RecordingsContent(
        RecordingsState(Recordings.Kind.entries.toSet(), "prism.example", Health.Busy to "3 recordings waiting for Wi-Fi", waiting = 3, size = 412_000_000, onlyMe = true),
        onKind = { _, _ -> }, onOnlyMe = {}, onUpload = {}, onBack = {},
    )
}

/** Shell access with the server running and three apps on Shizuku's API. */
@ScreenPreviews
@Composable
private fun ShellPreview() = Themed {
    ShellContent(running = true, status = Sample.SHELL_STATUS, apps = Sample.shellApps(), onBack = {})
}

/** After a reboot, before a dev host started the server. */
@Preview(name = "not-running", device = PHONE)
@Composable
private fun ShellNotRunningPreview() = Themed {
    ShellContent(running = false, status = "not running (boot) since 08:10: a dev host starts it over adb. Wireless debugging must stay on.",
        apps = emptyList(), onBack = {})
}

/** Pairing the dev hosts' adb key: the code went out, a dev host pairs and starts the server. */
@Preview(name = "pairing", device = PHONE)
@Composable
private fun ShellPairingPreview() = Themed {
    ShellContent(running = false, status = "not running (no-server) since 08:10: a dev host starts it over adb. Wireless debugging must stay on.",
        apps = emptyList(), onBack = {},
        pairing = Pairing.State(Pairing.Phase.SENT, "Code sent at 08:12; a dev host pairs and starts the shell server.", 37123))
}

/** Pairing didn't finish: the reason and Try again. */
@Preview(name = "pairing-failed", device = PHONE)
@Composable
private fun ShellPairingFailedPreview() = Themed {
    ShellContent(running = false, status = "not running (no-server) since 08:10: a dev host starts it over adb. Wireless debugging must stay on.",
        apps = emptyList(), onBack = {},
        pairing = Pairing.State(Pairing.Phase.FAILED, "No dev host paired within 90 s. The code may have been " +
            "mistyped or the dialog closed; Wi-Fi and NetBird must be on."))
}

/** An app on Shizuku's API asks for the shell. */
@ScreenPreviews
@Composable
private fun ShellPermissionPreview() = Themed { PermissionContent("App Manager", "io.github.muntashirakon.AppManager", onDecide = {}) }

/** Overdub's page and its bar over a tab (OverdubFrame), with an update that is ready. */
@ScreenPreviews
@Composable
private fun OverdubPreview() = Themed { OverdubPage(sampleUpdates(), onBack = {}) }

@Preview(name = "bar", device = PHONE)
@Composable
private fun OverdubBarPreview() = Themed { OverdubFrame(sampleUpdates(), isPageOpen = false, onPage = {}) { SampleAlert(412) } }

private object SampleApp : OverdubHost() {
    override val hostId get() = "6f1c2a9be0d47753"
    override val nFns get() = 0
    override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) = Unit
    override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int): Any? = null
}

@Composable
private fun sampleUpdates() = remember {
    OverdubState(SampleApp, "", "2026.12.412 (412)", TemporaryPreferences(), restart = {}) { null }.apply {
        pretendReady(1_766_750_400_000, Changes(listOf("AlertScreen.Actions", "HomeNav.HomeRail", "PhoneTab.PhoneContent"), 1, listOf("ic_prism.xml")))
    }
}
