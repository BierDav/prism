// A subscription that rings (urgency "ring", docs/prism-api.md,
// "Subscriptions"): the phone rings like an alarm until the owner dismisses
// it. PrismPush posts a full-screen notification on the ring channel (which
// bypasses Do Not Disturb where Prism may) and starts the Ringer here, which
// plays the alarm sound in a loop on the alarm stream (so Do Not Disturb lets
// it through as it does alarms) and vibrates, at most five minutes. The
// sound is the process's, not the activity's: with the phone in use Android
// shows a full-screen notification as a heads-up and starts no activity, and
// it rings all the same. RingActivity shows over the lock screen and turns
// the screen on; Dismiss (here or on the notification) stops it, Open stops
// it and opens the notification's link.
//
// Prism grants itself what this needs through the shell (uid 2000) once it
// runs: full-screen intents (an app op since Android 14) and Do Not Disturb
// access, which a channel needs to bypass it (Ringer.ensureAccess).

package at.quickme.prism

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import at.quickme.prism.shell.Shell
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.PrismTheme
import at.quickme.prism.ui.ShapedIcon
import at.quickme.prism.ui.prism
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The ring itself: the alarm sound in a loop and vibration, for one notification at a time. */
object Ringer {
    private const val TAG = "PrismRing"

    /** How long it rings at most. */
    const val CAP_MS = 5 * 60_000L

    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null

    /** The alarm volume before a ring raised it from silent, to put back. */
    private var mutedAlarm: Int? = null

    /** The app, for putting the volume back when the cap ends a ring. */
    private var app: Context? = null

    private val current = MutableStateFlow<String?>(null)

    /** The notification tag ringing now, or null. */
    val ringing: StateFlow<String?> = current

    private val cap = Runnable { quiet() }

    private val alarm: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    /** Rings for the notification [tag] (a new ring replaces the one before). */
    @JvmStatic
    fun start(c: Context, tag: String) {
        val app = c.applicationContext
        main.post {
            quiet()
            this.app = app
            current.value = tag
            play(app)
            vibrate(app)
            main.postDelayed(cap, CAP_MS)
        }
    }

    /** Stops the ring if it is [tag]'s (any, for null) and removes [tag]'s notification. */
    @JvmStatic
    fun stop(c: Context, tag: String?) {
        val app = c.applicationContext
        main.post {
            if (tag == null || current.value == tag) quiet()
            if (tag != null) app.getSystemService(NotificationManager::class.java).cancel(tag, 0)
        }
    }

    private fun play(c: Context) {
        val audio = c.getSystemService(AudioManager::class.java)
        // An alarm at volume 0 rings for nobody: half volume for this ring.
        if (audio.getStreamVolume(AudioManager.STREAM_ALARM) == 0) {
            mutedAlarm = 0
            runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, (audio.getStreamMaxVolume(AudioManager.STREAM_ALARM) + 1) / 2, 0) }
        }
        val uris = listOfNotNull(
            RingtoneManager.getActualDefaultRingtoneUri(c, RingtoneManager.TYPE_ALARM),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
        ).distinct()
        for (uri in uris) {
            val p = MediaPlayer()
            try {
                p.setAudioAttributes(alarm)
                p.setDataSource(c, uri)
                p.isLooping = true
                p.setWakeMode(c, PowerManager.PARTIAL_WAKE_LOCK)
                p.prepare()
                p.start()
                player = p
                return
            } catch (e: Exception) {
                Log.w(TAG, "can't play $uri: ${e.message}")
                p.release()
            }
        }
    }

    private fun vibrate(c: Context) {
        val v = c.getSystemService(VibratorManager::class.java)?.defaultVibrator ?: return
        if (!v.hasVibrator()) return
        val pattern = VibrationEffect.createWaveform(longArrayOf(0, 900, 700), 0)
        if (Build.VERSION.SDK_INT >= 33) {
            v.vibrate(pattern, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(pattern, alarm)
        }
        vibrator = v
    }

    /** Sound and vibration off, the alarm volume as it was; the notification stays. On the main thread. */
    private fun quiet() {
        app?.let(::restoreVolume)
        main.removeCallbacks(cap)
        player?.let {
            runCatching { it.stop() }
            it.release()
        }
        player = null
        vibrator?.cancel()
        vibrator = null
        current.value = null
    }

    /** Puts the alarm volume back once nothing rings (a ring raised it from silent). */
    private fun restoreVolume(c: Context) {
        val old = mutedAlarm ?: return
        mutedAlarm = null
        runCatching { c.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_ALARM, old, 0) }
    }

    /** Stops the ring (the owner dismissed it). */
    @JvmStatic
    fun dismiss(c: Context, tag: String?) = stop(c, tag)

    /**
     * Lets ringing work: full-screen intents (an app op the owner grants
     * since Android 14) and Do Not Disturb access, so the ring channel may
     * bypass it; both through the shell, once it runs. Blocks: call it off
     * the main thread. The ring channel is made again afterwards, which
     * takes its bypass then.
     */
    @JvmStatic
    fun ensureAccess(c: Context) {
        if (!Shell.available()) return
        val nm = c.getSystemService(NotificationManager::class.java)
        var changed = false
        try {
            if (Build.VERSION.SDK_INT >= 34 && !nm.canUseFullScreenIntent()) {
                changed = Shell.run(10_000, "cmd", "appops", "set", c.packageName, "USE_FULL_SCREEN_INTENT", "allow").ok() || changed
            }
            if (!nm.isNotificationPolicyAccessGranted) {
                changed = Shell.run(10_000, "cmd", "notification", "allow_dnd", c.packageName).ok() || changed
            }
        } catch (e: Exception) {
            Log.w(TAG, "granting ring access: ${e.message}")
        }
        if (changed) {
            Log.i(TAG, "full-screen intents ${if (Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent()) "allowed" else "denied"}, " +
                "Do Not Disturb access ${if (nm.isNotificationPolicyAccessGranted) "granted" else "denied"}")
            PrismPush.channels(c)
        }
    }
}

/** The ring notification's Dismiss, and the notification swiped away. */
class RingDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Ringer.dismiss(context, intent.getStringExtra(RingActivity.EXTRA_TAG))
    }
}

class RingActivity : ComponentActivity() {
    companion object {
        const val EXTRA_TAG = "tag"
        const val EXTRA_TITLE = "title"
        const val EXTRA_BODY = "body"
        const val EXTRA_URL = "url"

        /** Stop and open the link at once (the notification's Open). */
        const val EXTRA_OPEN = "open"

        @JvmStatic
        fun intent(c: Context, tag: String, title: String, body: String, url: String, open: Boolean = false): Intent =
            Intent(c, RingActivity::class.java)
                .putExtra(EXTRA_TAG, tag)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_BODY, body)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_OPEN, open)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    private var tag by mutableStateOf("")
    private var title by mutableStateOf("")
    private var body by mutableStateOf("")
    private var url by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (take(intent)) return
        setContent {
            PrismTheme {
                val ringing by Ringer.ringing.collectAsState()
                RingScreen(
                    title, body, hasLink = url.isNotBlank(), ringing = ringing == tag,
                    onDismiss = ::dismiss, onOpen = ::open,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    /** Shows [i]'s ring; true when it only asked to open its link (done). */
    private fun take(i: Intent): Boolean {
        tag = i.getStringExtra(EXTRA_TAG).orEmpty()
        title = i.getStringExtra(EXTRA_TITLE).orEmpty()
        body = i.getStringExtra(EXTRA_BODY).orEmpty()
        url = i.getStringExtra(EXTRA_URL).orEmpty()
        if (!i.getBooleanExtra(EXTRA_OPEN, false)) return false
        open()
        return true
    }

    private fun dismiss() {
        Ringer.dismiss(this, tag.ifEmpty { null })
        finish()
    }

    /** Stops the ring and opens the link, after unlocking. */
    private fun open() {
        Ringer.dismiss(this, tag.ifEmpty { null })
        val link = url
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard.isKeyguardLocked) {
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    openLink(this@RingActivity, link)
                    finish()
                }

                override fun onDismissCancelled() = finish()

                override fun onDismissError() = finish()
            })
        } else {
            openLink(this, link)
            finish()
        }
    }
}

/** The ring full screen: the bell, what happened, Dismiss and Open. */
@Composable
internal fun RingScreen(
    title: String,
    body: String,
    hasLink: Boolean,
    ringing: Boolean,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    animate: Boolean = true,
) {
    val tone = MaterialTheme.prism.critical
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 32.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.weight(1f))
            val swing = if (animate && ringing) {
                val t = rememberInfiniteTransition(label = "ring")
                t.animateFloat(-14f, 14f, infiniteRepeatable(tween(260, easing = LinearEasing), RepeatMode.Reverse), label = "swing").value
            } else 0f
            val spin = if (animate) {
                val t = rememberInfiniteTransition(label = "shape")
                t.animateFloat(0f, 360f, infiniteRepeatable(tween(12_000, easing = LinearEasing)), label = "spin").value
            } else 0f
            Box(contentAlignment = Alignment.Center) {
                ShapedIcon(PrismIcons.BellRing, MaterialShapes.Cookie12Sided, tone.container, tone.onContainer, size = 168.dp, rotation = spin,
                    modifier = Modifier.graphicsLayer { rotationZ = swing })
            }
            Spacer(Modifier.height(32.dp))
            Text(if (ringing) "Prism rings" else "Prism rang", style = MaterialTheme.typography.labelLarge, color = tone.color)
            Spacer(Modifier.height(8.dp))
            Text(title.ifBlank { "A subscription" }, style = MaterialTheme.typography.headlineMediumEmphasized, textAlign = TextAlign.Center,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (body.isNotBlank()) {
                Spacer(Modifier.height(12.dp))
                Text(body, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center, maxLines = 8, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.weight(1f))
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (hasLink) {
                    FilledTonalButton(onClick = onOpen, modifier = Modifier.fillMaxWidth().height(64.dp), shapes = ButtonDefaults.shapes()) {
                        Icon(PrismIcons.OpenInNew, null, Modifier.size(22.dp))
                        Spacer(Modifier.size(10.dp))
                        Text("Open", style = MaterialTheme.typography.titleMedium)
                    }
                }
                Button(
                    onClick = onDismiss, modifier = Modifier.fillMaxWidth().height(72.dp), shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.buttonColors(containerColor = tone.color, contentColor = tone.onColor),
                ) {
                    Text("Dismiss", style = MaterialTheme.typography.titleLarge)
                }
            }
        }
    }
}
