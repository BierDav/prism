package at.quickme.prism.wakeword

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) {
            WakeWordService.start(this)
        } else {
            WakeState.setError("Ohne Mikrofon-Berechtigung kann die App nicht zuhören.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        WakeState.init(this)
        setContent {
            val dark = isSystemInDarkTheme()
            val context = LocalContext.current
            MaterialTheme(colorScheme = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Screen(onStart = ::start, onStop = { WakeWordService.stop(this) })
                }
            }
        }
    }

    private fun start() {
        val missing = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) WakeWordService.start(this) else askPermissions.launch(missing.toTypedArray())
    }
}

@Composable
private fun Screen(onStart: () -> Unit, onStop: () -> Unit) {
    val listening by WakeState.listening.collectAsStateWithLifecycle()
    val level by WakeState.level.collectAsStateWithLifecycle()
    val silenced by WakeState.silenced.collectAsStateWithLifecycle()
    val error by WakeState.error.collectAsStateWithLifecycle()
    val detections by WakeState.detections.collectAsStateWithLifecycle()
    val tuning by WakeState.tuning.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // A flash on the status card for every new detection.
    val flash = remember { Animatable(0f) }
    val newest = detections.firstOrNull()?.atMillis
    LaunchedEffect(newest) {
        if (newest != null && System.currentTimeMillis() - newest < 3000) {
            flash.snapTo(1f)
            flash.animateTo(0f, tween(1200))
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Prism Wake", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Text(
            "Prototyp: erkennt im Hintergrund, wenn du „Prism“ sagst. Alles läuft auf dem Handy (sherpa-onnx), ohne Netz.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        val base = if (listening) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
        val cardColor by animateColorAsState(lerp(base, MaterialTheme.colorScheme.primary, flash.value), label = "flash")
        Card(colors = CardDefaults.cardColors(containerColor = cardColor), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    when {
                        flash.value > 0.3f -> "„Prism“ erkannt!"
                        listening -> "Hört zu …"
                        else -> "Gestoppt"
                    },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                val shown by animateFloatAsState(level, tween(90), label = "level")
                LinearProgressIndicator(progress = { if (listening) shown else 0f }, modifier = Modifier.fillMaxWidth())
                if (silenced) {
                    Text(
                        "Eine andere App nutzt gerade das Mikrofon – solange hört diese App nichts.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    "${detections.size} Erkennungen" +
                        (detections.firstOrNull()?.let { " · zuletzt ${formatTime(it.atMillis)}" } ?: ""),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (listening) {
                    OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text("Stoppen") }
                } else {
                    Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) { Text("Zuhören starten") }
                }
            }
        }

        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Feinabstimmung", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    val defaults = Tuning()
                    if (tuning.threshold != defaults.threshold || tuning.boost != defaults.boost) {
                        TextButton(onClick = {
                            WakeState.setTuning(tuning.copy(threshold = defaults.threshold, boost = defaults.boost))
                        }) { Text("Standard") }
                    }
                }
                LabeledSlider(
                    label = "Schwelle",
                    hint = "niedriger = empfindlicher, aber mehr Fehlalarme",
                    value = tuning.threshold,
                    range = 0.05f..0.50f,
                    onChange = { WakeState.setTuning(tuning.copy(threshold = it.round2())) },
                )
                LabeledSlider(
                    label = "Boost",
                    hint = "höher = „Prism“ wird bevorzugt erkannt",
                    value = tuning.boost,
                    range = 0.5f..4.0f,
                    onChange = { WakeState.setTuning(tuning.copy(boost = it.round2())) },
                )
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                SwitchRow("Ton bei Erkennung", tuning.sound) { WakeState.setTuning(tuning.copy(sound = it)) }
                SwitchRow("Prism-Assistent öffnen", tuning.openAssistant) {
                    WakeState.setTuning(tuning.copy(openAssistant = it))
                    if (it && !Settings.canDrawOverlays(context)) {
                        context.startActivity(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")),
                        )
                    }
                }
                if (tuning.openAssistant && !Settings.canDrawOverlays(context)) {
                    Text(
                        "Braucht „Über anderen Apps einblenden“, sonst blockiert Android das Öffnen aus dem Hintergrund.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Verlauf", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    if (detections.isNotEmpty()) TextButton(onClick = WakeState::clearDetections) { Text("Leeren") }
                }
                if (detections.isEmpty()) {
                    Text("Noch nichts erkannt.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                detections.take(20).forEach { d ->
                    Row {
                        Text(formatDateTime(d.atMillis), modifier = Modifier.weight(1f))
                        Text(d.keyword, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun LabeledSlider(label: String, hint: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Column {
        Row {
            Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text("%.2f".format(value), style = MaterialTheme.typography.bodyLarge)
        }
        Slider(value = value, onValueChange = onChange, valueRange = range)
        Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun Float.round2(): Float = (this * 100).roundToInt() / 100f

private fun formatTime(millis: Long): String = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(millis))

private fun formatDateTime(millis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(millis))
