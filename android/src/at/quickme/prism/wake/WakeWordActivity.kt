// The wake word's page (WakeWord.kt, docs/wake-word.md), from the Phone
// tab: the switch, what the listening does now (the microphone's level, why
// it hears nothing), its notification (hidden by the owner, or shown), the
// model's threshold, and the recent detections.

package at.quickme.prism.wake

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import at.quickme.prism.ui.Health
import at.quickme.prism.ui.PageTitle
import at.quickme.prism.ui.Panel
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.PrismTheme
import at.quickme.prism.ui.SectionHeader
import at.quickme.prism.ui.SettingToggle
import at.quickme.prism.ui.StatusRow
import kotlin.math.roundToInt

class WakeWordActivity : ComponentActivity() {
    companion object {
        fun intent(c: Context): Intent = Intent(c, WakeWordActivity::class.java)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        WakeWord.init(this)
        setContent { PrismTheme { WakeWordScreen(onBack = ::finish) } }
    }
}

/** What the page shows; the live page and the previews pass it in. */
internal data class WakeWordState(
    val enabled: Boolean,
    val listening: WakeWord.Listening,
    val level: Float,
    val silenced: Boolean,
    /** Another app records: the listening left it the microphone. */
    val yielding: Boolean,
    /** Android lets the listening record alongside other apps (MicAccess.kt). */
    val sharing: Boolean,
    val problem: String?,
    /** Prism is the digital assistant: a detection can open it. */
    val assistant: Boolean,
    /** The owner turned the listening's ongoing notification off (WakeWord.notificationHidden). */
    val notificationHidden: Boolean,
    val tuning: WakeTuning,
    val detections: List<Detection>,
)

/** The Phone tab's line for the wake word. */
internal fun wakeWordStatus(enabled: Boolean, listening: WakeWord.Listening, silenced: Boolean, yielding: Boolean, problem: String?): Pair<Health, String> = when {
    problem != null -> Health.Busy to problem
    !enabled -> Health.Off to "Off"
    listening == WakeWord.Listening.On && yielding -> Health.Busy to "Paused: another app uses the microphone"
    listening == WakeWord.Listening.On && silenced -> Health.Busy to "Listening, but Android gives it silence"
    listening == WakeWord.Listening.On -> Health.Good to "Listening for “Sarah”"
    else -> Health.Busy to "Starting"
}

@Composable
private fun WakeWordScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val enabled by WakeWord.enabled.collectAsStateWithLifecycle()
    val listening by WakeWord.listening.collectAsStateWithLifecycle()
    val level by WakeWord.level.collectAsStateWithLifecycle()
    val silenced by WakeWord.silenced.collectAsStateWithLifecycle()
    val yielding by WakeWord.yielding.collectAsStateWithLifecycle()
    val sharing by MicAccess.active.collectAsStateWithLifecycle()
    val problem by WakeWord.problem.collectAsStateWithLifecycle()
    val tuning by WakeWord.tuning.collectAsStateWithLifecycle()
    val detections by WakeWord.detections.collectAsStateWithLifecycle()
    // Whether Prism is the assistant and the notification hidden, read again whenever the page comes back (from Android's settings).
    var resumed by remember { mutableIntStateOf(0) }
    // Android's notification page opened from here (Hide, Show); kept if
    // Android recreates the page meanwhile.
    var toSettings by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed++
        if (!WakeWord.enabled(context) &&
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            WakeWord.setProblem(null)
        }
        WakeWord.resume(context)
        // Back from Android's page with the notification on again (only
        // then: from Android 14 the owner may swipe it away).
        if (toSettings) {
            toSettings = false
            WakeWord.reshowNotification(context)
        }
        onPauseOrDispose { }
    }
    val assistant = remember(resumed) {
        context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
    }
    val notificationHidden = remember(resumed) { WakeWord.notificationHidden(context) }
    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) WakeWord.setEnabled(context, true) else WakeWord.setProblem("Prism may not use the microphone")
    }
    WakeWordContent(
        WakeWordState(enabled, listening, level, silenced, yielding, sharing, problem, assistant, notificationHidden, tuning, detections),
        onEnabled = { on ->
            if (on && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                mic.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                WakeWord.setEnabled(context, on)
            }
        },
        onSharing = { on ->
            // The shell writes Android's setting; with no shell the owner switches it there.
            Thread({
                if (!MicAccess.switchByShell(context, on)) context.mainExecutor.execute { context.startActivity(MicAccess.settings(context)) }
            }, "mic-access").start()
        },
        onTuning = { WakeWord.setTuning(context, it) },
        onClear = { WakeWord.clearDetections(context) },
        onAssistantSettings = { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) },
        onNotificationSettings = {
            toSettings = true
            context.startActivity(WakeWord.notificationSettings(context))
        },
        onBack = onBack,
    )
}

@Composable
internal fun WakeWordContent(
    s: WakeWordState,
    onEnabled: (Boolean) -> Unit,
    onSharing: (Boolean) -> Unit,
    onTuning: (WakeTuning) -> Unit,
    onClear: () -> Unit,
    onAssistantSettings: () -> Unit,
    onNotificationSettings: () -> Unit,
    onBack: () -> Unit,
) {
    val status = wakeWordStatus(s.enabled, s.listening, s.silenced, s.yielding, s.problem)
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { PageTitle("Wake word") },
                subtitle = { Text(status.second) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = padding.calculateBottomPadding() + 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SettingToggle(
                    title = "Listen for “Sarah”",
                    detail = "Saying “Sarah” opens the assistant, hands-free. The word is heard on the phone; no audio leaves it. Uses battery while on, so it is off by default.",
                    checked = s.enabled,
                    onCheckedChange = onEnabled,
                )
            }
            if (s.enabled) {
                item {
                    Panel {
                        StatusRow(PrismIcons.Mic, "Microphone", status.second, status.first)
                        val shown by animateFloatAsState(if (s.listening == WakeWord.Listening.On) s.level else 0f, tween(90), label = "level")
                        LinearProgressIndicator(progress = { shown }, modifier = Modifier.fillMaxWidth())
                        Text(
                            when {
                                s.yielding -> "Another app records (voice typing, a voice note, a call): it has the microphone " +
                                    "to itself, and the listening goes on 10 seconds after it's done."
                                s.silenced && s.sharing -> "A call or a video recording has the microphone to itself, or Android " +
                                    "started the listening where it may not use the microphone: opening Prism starts it again."
                                s.silenced -> "Another app records (a call, a voice note), or Android started the listening " +
                                    "where it may not use the microphone: opening Prism starts it again."
                                else -> "With the assistant open it keeps listening: “Sarah” has it listen again. " +
                                    "The assistant hears what you said right after the word."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                item {
                    Panel {
                        if (s.notificationHidden) {
                            StatusRow(PrismIcons.BellOff, "Notification", "Hidden; Prism listens on", Health.Good) {
                                TextButton(onClick = onNotificationSettings, shapes = ButtonDefaults.shapes()) { Text("Show") }
                            }
                        } else {
                            StatusRow(PrismIcons.Bell, "Notification", "Shown while it listens", Health.Off) {
                                TextButton(onClick = onNotificationSettings, shapes = ButtonDefaults.shapes()) { Text("Hide") }
                            }
                        }
                        Text(
                            if (s.notificationHidden) {
                                "Prism listens without it. Android's green dot shows while it listens, and from " +
                                    "Android 13 Quick Settings lists it under active apps."
                            } else {
                                "Android keeps the listening only with a notification. Turn off “Wake word” on the " +
                                    "page Hide opens: the notification goes, and Prism listens on. Android's green " +
                                    "dot stays."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (s.enabled) {
                item {
                    SettingToggle(
                        title = "Share the microphone",
                        detail = if (s.sharing) {
                            "Other apps and the listening both hear the microphone: “Sarah” works while another app " +
                                "records, and the listening never takes the microphone from it. Android lists this as " +
                                "the accessibility service “Prism microphone sharing”; it reads nothing on the screen."
                        } else {
                            "Off, the listening pauses while another app records. On, Android lets it record alongside " +
                                "other apps, as an accessibility service that reads nothing on the screen. " +
                                "Some banking apps warn about or refuse to run with such a service on."
                        },
                        checked = s.sharing,
                        onCheckedChange = onSharing,
                    )
                }
            }
            if (!s.assistant) {
                item {
                    Panel {
                        StatusRow(PrismIcons.Sparkle, "Not the digital assistant",
                            "A detection opens Prism's assistant only while Prism is the phone's digital assistant", Health.Busy) {
                            TextButton(onClick = onAssistantSettings, shapes = ButtonDefaults.shapes()) { Text("Open") }
                        }
                    }
                }
            }
            item {
                SectionHeader("Tuning", Modifier.padding(start = 4.dp, top = 8.dp)) {
                    if (!s.tuning.isDefault) {
                        TextButton(
                            onClick = { onTuning(s.tuning.copy(threshold = WakeTuning.DEFAULT_THRESHOLD)) },
                            shapes = ButtonDefaults.shapes(),
                        ) { Text("Defaults") }
                    }
                }
            }
            item {
                Panel {
                    TuningSlider(
                        "Threshold",
                        "How sure it must be that it heard “Sarah”: lower hears it more easily, in noise too, " +
                            "and also what only sounds like it. Each detection below shows how sure it was.",
                        s.tuning.threshold,
                        WakeTuning.THRESHOLDS,
                    ) { onTuning(s.tuning.copy(threshold = it)) }
                }
            }
            item {
                SettingToggle(
                    title = "Vibrate",
                    detail = "A short tick when the word is heard",
                    checked = s.tuning.vibrate,
                    onCheckedChange = { onTuning(s.tuning.copy(vibrate = it)) },
                )
            }
            item {
                SectionHeader("Heard", Modifier.padding(start = 4.dp, top = 8.dp)) {
                    if (s.detections.isNotEmpty()) TextButton(onClick = onClear, shapes = ButtonDefaults.shapes()) { Text("Clear") }
                }
            }
            if (s.detections.isEmpty()) {
                item {
                    Text("Nothing yet.", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp))
                }
            } else {
                item {
                    Panel {
                        for (d in s.detections) DetectionRow(d)
                    }
                }
            }
        }
    }
}

/** A slider that saves where it's let go, in steps of 0.01. */
@Composable
private fun TuningSlider(label: String, about: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    var dragged by remember(value) { mutableFloatStateOf(value) }
    val steps = ((range.endInclusive - range.start) / 0.01f).roundToInt() - 1
    Column {
        Row {
            Text(label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Text("%.2f".format(dragged), style = MaterialTheme.typography.titleMedium)
        }
        // material3 1.5 deprecates the value-based Slider (as assistant/a2ui/PrismCatalogUi.kt says).
        @Suppress("DEPRECATION")
        Slider(
            value = dragged,
            onValueChange = { dragged = (it * 100).roundToInt() / 100f },
            onValueChangeFinished = { onChange(dragged) },
            valueRange = range,
            steps = steps,
        )
        Text(about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DetectionRow(d: Detection) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth()) {
        Text(
            DateUtils.formatDateTime(context, d.atMillis, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        val sure = if (d.score.isNaN()) "" else " · %.2f".format(d.score)
        Text(d.outcome + sure, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
