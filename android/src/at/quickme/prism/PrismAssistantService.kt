package at.quickme.prism

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log
import android.app.KeyguardManager
import android.app.assist.AssistStructure
import at.quickme.prism.assistant.LiveCall
import at.quickme.prism.assistant.ScreenPrivacy
import at.quickme.prism.assistant.core.FullScreenGuard
import at.quickme.prism.assistant.core.PowerHold
import at.quickme.prism.assistant.core.ScreenContext
import at.quickme.prism.watch.Watch
import at.quickme.prism.watch.WatchAssistActivity

/** In showSession's args: a hold on Pixel Buds asks (BudsAssistant.kt). */
private const val FROM_BUDS = "at.quickme.prism.FROM_BUDS"

/** In showSession's args: the owner said "Sarah" (wake/WakeWordService.kt). */
private const val FROM_WAKE = "at.quickme.prism.FROM_WAKE"

/** With [FROM_WAKE]: where the word ended in the wake word's shared recording (WakeWord.audio). */
private const val WAKE_FROM = "at.quickme.prism.WAKE_FROM"

/** In showSession's args: Live's notification was tapped (assistant/LiveCall.kt): Live's chat, full screen. */
private const val FROM_LIVE = "at.quickme.prism.FROM_LIVE"

/**
 * The overlay, already open, is asked to listen (again): "Sarah" said, the
 * buds held. [chimed]: something else sounded the
 * mic opening (the buds). [from]: where in the wake word's shared recording
 * the dictation starts (core/MicShare.kt), null for now.
 */
internal data class Relisten(val chimed: Boolean, val from: Long?)

// Invocation values sent by SystemUI's AssistManager.
private const val INVOCATION_TYPE_CORNER_SWIPE = 1
private const val INVOCATION_TYPE_POWER_BUTTON_LONG_PRESS = 6

class PrismAssistantService : VoiceInteractionService() {
    companion object {
        /** The service while Prism is the digital assistant and Android has it ready. Main thread. */
        private var ready: PrismAssistantService? = null

        /**
         * The wake word heard "Sarah", which ended at [from] in its shared
         * recording: opens the assistant as a hold on Pixel Buds does
         * (hands-free), the dictation starting right after the word; with
         * the overlay open, it listens again. Main thread.
         */
        fun wake(from: Long?): Woke {
            PrismAssistantSession.current?.let { session ->
                // In process, not through showSession: no new invocation to
                // wait for, and the screen the overlay opened over stays its context.
                return if (session.relisten(Relisten(chimed = false, from = from))) Woke.Listening else Woke.Busy
            }
            val service = ready ?: return Woke.NotAssistant
            service.showSession(Bundle().apply {
                putBoolean(FROM_WAKE, true)
                if (from != null) putLong(WAKE_FROM, from)
            }, 0)
            return Woke.Opened
        }

        /**
         * Live's notification, tapped: the overlay on Live's chat, full
         * screen; open already, it goes full screen. Main thread.
         */
        fun openLive() {
            PrismAssistantSession.current?.let { session ->
                if (session.expand()) return
            }
            ready?.showSession(Bundle().apply { putBoolean(FROM_LIVE, true) }, 0)
        }

        /**
         * Live was asked for in words (LiveCall.ask): the overlay in front
         * starts it, else one opens on that chat. False when none can: Prism
         * isn't the digital assistant. Main thread.
         */
        fun openForLive(): Boolean {
            if (PrismAssistantSession.current?.inFront == true) return true
            val service = ready ?: return false
            service.showSession(Bundle().apply { putBoolean(FROM_LIVE, true) }, 0)
            return true
        }
    }

    /** What [wake] did. */
    enum class Woke {
        Opened,
        /** The overlay was open, and listens again. */
        Listening,
        /** The overlay listens already, or is open but not in front (a picker, the browser over it). */
        Busy,
        NotAssistant,
    }

    override fun onReady() {
        super.onReady()
        ready = this
        // The app on the screen's view structure and AssistContent (what is
        // open under the overlay: core/ScreenContext.kt), which Android sends
        // with "Use text from screen" on (Android's default). Its screenshot
        // too, which Android sends only with Settings › Apps › Default apps ›
        // Digital assistant › Use screenshot on. Either flashes the screen's
        // edges: Prism is no preinstalled assistant. The overlay's "Screen"
        // attaches the screenshot (assistant/PhoneScreenCapture.kt).
        setDisabledShowContext(0)
        enableInvocationEffect()
        buds.start()
        // After a boot Android binds this service: the wake word tries to listen again.
        at.quickme.prism.wake.WakeWord.resume(this)
    }

    private val main = Handler(Looper.getMainLooper())

    /** The Pixel Buds' touch and hold, while Prism is the assistant (BudsAssistant.kt). */
    private val buds by lazy { BudsAssistant(this) { showSession(Bundle().apply { putBoolean(FROM_BUDS, true) }, 0) } }

    override fun onShutdown() {
        if (ready === this) ready = null
        main.removeCallbacksAndMessages(null)
        buds.stop()
        super.onShutdown()
    }

    /**
     * The squeeze on a Pixel: holding the power button shrinks the whole
     * screen in (about 12 dp a side, the display's corners kept), and on
     * release it springs back as Prism opens. SystemUI plays it for the
     * assistant that asks, exactly as the Google app asks, and keeps the
     * answer per user and assistant. Other phones ignore the hint.
     *
     * SystemUI (InvocationEffectPreferencesImpl) works out whether the effect
     * is on only when the assistant changes or the stored "enabled" value
     * changes. Switched to Prism, it finds nothing stored for Prism (off);
     * Prism's "on" then is stored for Prism, but if the value stored before
     * (another assistant's) was already on, nothing changed and SystemUI keeps
     * the effect off. So Prism says off, then on, and only once SystemUI has
     * had a moment to see Prism as the assistant.
     */
    private fun enableInvocationEffect() {
        main.postDelayed({ hint(false) }, 1000)
        main.postDelayed({ hint(true) }, 1400)
    }

    private fun hint(enabled: Boolean) {
        try {
            setUiHints(Bundle().apply {
                putString("action", "set_invocation_effect_parameters")
                putBoolean("is_invocation_effect_enabled", enabled)
                // SystemUI reads both as longs.
                putLong("invocation_effect_animation_in_duration_padding_ms", 450L)
                putLong("invocation_effect_animation_out_duration_ms", 400L)
            })
        } catch (e: RuntimeException) {
            Log.w("PrismAssistant", "Could not ask for the invocation effect", e)
        }
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        showSession(null, 0)
    }
}

class PrismAssistantSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = PrismAssistantSession(this)
}

internal class PrismAssistantSession(private val context: Context) : VoiceInteractionSession(context) {
    companion object {
        @Volatile var current: PrismAssistantSession? = null
            private set
    }

    private var overlay: AssistActivity? = null

    /** A hold on Pixel Buds began this invocation: the overlay goes if nothing is said. */
    var fromBuds = false
        private set

    /** The wake word began this invocation: hands-free as with the buds, but Prism sounds the mic itself. */
    var fromWake = false
        private set

    /** The power button was held: the overlay opens without listening. Held again over it, it mutes or unmutes Live ([PowerHold]). */
    var fromPower = false
        private set

    /** With [fromWake]: where "Sarah" ended in the wake word's shared recording, for the dictation to start at. */
    var wakeFrom: Long? = null
        private set

    /**
     * This invocation came while the overlay was open and in front (the
     * power button held again): the screen it was
     * opened over stays its context; Android's new assist data and
     * screenshot would be of the overlay itself.
     */
    private var reinvoked = false

    /** The overlay if it is open and in front. */
    private fun shownOverlay(): AssistActivity? = overlay?.takeIf { !it.isFinishing && it.shown }

    /** Whether the overlay is open and in front. Main thread. */
    val inFront: Boolean get() = shownOverlay() != null

    /** Has the open overlay listen ([Relisten]); false when it isn't open and in front, or already listens. Main thread. */
    fun relisten(r: Relisten): Boolean = shownOverlay()?.relisten(r) == true

    /** Live's notification tapped this invocation: the overlay opens on Live's chat, full screen. */
    var fromLive = false
        private set

    /** Has the open overlay go full screen (Live's notification); false when it isn't open and in front. Main thread. */
    fun expand(): Boolean = shownOverlay()?.expand() == true

    /** Android's invocation screenshot as it arrived; [screenshot] says whether it may be used. */
    @Volatile private var shot: Bitmap? = null
    @Volatile private var shotAt: Long = 0L

    /**
     * The screen as it was when this invocation began, without the overlay, if
     * Android sent it and every app on it may be shown ([FullScreenGuard]).
     */
    val screenshot: Bitmap? get() = shot?.takeIf { fullScreen.allowsFullScreenshot }

    /** When [screenshot] came (SystemClock.elapsedRealtime), 0 without one. */
    val screenshotAt: Long get() = if (screenshot != null) shotAt else 0L

    /** What was open under the overlay when this invocation began, if Android said (core/ScreenContext.kt). */
    @Volatile var under: ScreenContext.Under? = null
        private set

    /**
     * The window under the overlay is secure (FLAG_SECURE: Android blocks its
     * assist structure): the assistant neither captures nor describes the
     * screen while this overlay shows (assistant/ScreenPrivacy.kt). Null
     * until Android sends the focused window's assist data.
     */
    @Volatile var secure: Boolean? = null
        private set

    private fun locked() = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    override fun onPrepareShow(args: Bundle?, showFlags: Int) {
        setUiEnabled(false) // The activity draws the overlay in the assistant layer.
        reinvoked = shownOverlay() != null
        if (reinvoked) return
        // A new invocation: the last one's screen is stale; this one's comes after onShow.
        shot = null
        shotAt = 0L
        under = null
        secure = null
        fullScreen.reset()
    }

    /** Keeps the invocation screenshot unusable until every app on the display reported and may be shown (split screen). */
    private val fullScreen = FullScreenGuard()

    private fun blocksAssist(structure: AssistStructure): Boolean =
        structure.windowNodeCount == 0 || (0 until structure.windowNodeCount).any { w ->
            structure.getWindowNodeAt(w).rootViewNode?.isAssistBlocked != false
        }

    override fun onHandleAssist(state: AssistState) {
        if (reinvoked) return
        // Every activity on the display shows in the invocation screenshot
        // (split screen, freeform): each decides whether it may be used.
        val reported = state.assistStructure
        fullScreen.onWindow(
            state.index,
            state.count,
            reported?.activityComponent?.packageName,
            reported == null || blocksAssist(reported),
            ScreenPrivacy.excludedPackages(context),
            context.packageName,
        )
        if (!state.isFocused) return
        // Opened on the lock screen: what shows there is not the owner's to share.
        if (locked()) return
        val structure = state.assistStructure ?: return
        val pkg = structure.activityComponent?.packageName ?: return
        if (pkg == context.packageName) return
        if (ScreenPrivacy.isPackageExcluded(context, pkg) || blocksAssist(structure)) {
            secure = true
            under = null
            shot = null
            shotAt = 0L
            return
        }
        val nodes = ArrayList<ScreenContext.Node>()
        for (w in 0 until structure.windowNodeCount) collect(structure.getWindowNodeAt(w).rootViewNode, nodes)
        val app = runCatching {
            context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        under = ScreenContext.read(app, pkg, state.assistContent?.webUri?.toString(), nodes)
        secure = false
    }

    /** The structure's views, depth first, at most 3000 (an app's whole screen is far fewer). */
    private fun collect(node: AssistStructure.ViewNode?, into: MutableList<ScreenContext.Node>) {
        if (node == null || into.size >= 3000) return
        val id = node.idEntry.orEmpty()
        val text = node.text?.toString().orEmpty()
        val domain = node.webDomain.orEmpty()
        if (id.isNotEmpty() || text.isNotEmpty() || domain.isNotEmpty()) {
            into.add(ScreenContext.Node(id, text.take(500), node.className.orEmpty(), domain))
        }
        for (i in 0 until node.childCount) collect(node.getChildAt(i), into)
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        if (reinvoked) return
        if (screenshot != null && (secure == true || locked())) return
        shot = screenshot
        shotAt = if (screenshot != null) android.os.SystemClock.elapsedRealtime() else 0L
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        // On the watch, holding the button opens the watch's assistant
        // (Prism holds the assistant role there, enroll.py --watch).
        if (Watch.on(context)) {
            try {
                startAssistantActivity(Intent(context, WatchAssistActivity::class.java))
            } catch (e: RuntimeException) {
                Log.w("PrismAssistant", "Could not open the watch's assistant", e)
                hide()
            }
            return
        }
        // A new invocation can arrive before the previous overlay reaches onDestroy.
        if (overlay?.isFinishing == true) overlay = null
        val invocation = args?.getInt("invocation_type", 0)
        val visibleOverlay = overlay?.takeIf { it.hasWindowFocus() }
        if (invocation == INVOCATION_TYPE_CORNER_SWIPE && visibleOverlay != null) {
            visibleOverlay.close()
            return
        }
        val open = shownOverlay().takeIf { reinvoked }
        val power = invocation == INVOCATION_TYPE_POWER_BUTTON_LONG_PRESS
        if (power) {
            val live = LiveCall.current
            when (PowerHold.of(shown = open != null, live = live != null, paused = live?.away != null)) {
                PowerHold.SHOW -> Unit
                PowerHold.TOGGLE_MUTE -> {
                    live?.toggleMute()
                    return
                }
                PowerHold.NOTHING -> return
            }
        }
        // Invoked again over the open overlay (the buds): it listens, as the mic button would have it.
        if (open != null) {
            if (args?.getBoolean(FROM_LIVE) == true) open.expand()
            else open.relisten(Relisten(chimed = args?.getBoolean(FROM_BUDS) == true, from = null))
            return
        }

        current = this
        fromBuds = args?.getBoolean(FROM_BUDS) == true
        fromWake = args?.getBoolean(FROM_WAKE) == true
        wakeFrom = args?.takeIf { fromWake && it.containsKey(WAKE_FROM) }?.getLong(WAKE_FROM)
        fromLive = args?.getBoolean(FROM_LIVE) == true
        fromPower = power
        // The owner may talk as they press: what they say from now on is kept
        // for the dictation while the overlay opens (PressMic.kt). After
        // "Sarah" the dictation starts where the word ended instead. Not
        // for the power button, which opens it without listening, nor
        // while Live runs, or starts as the overlay opens: Live has the microphone.
        if (!fromWake && !fromPower && LiveCall.current == null && LiveCall.asked == null) PressMic.press(context)
        // Without a window animation, as Gemini starts its overlay (the Google
        // app's befc.d: NEW_TASK | NO_ANIMATION | NO_USER_ACTION): the window
        // is there at once and the glow fades in on it. With the default
        // translucent-activity animation the window slid up from the bottom
        // and cut the glow off at its top edge; overriding the transition in
        // onCreate comes too late for an assistant activity.
        val intent = Intent(context, AssistActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
        try {
            startAssistantActivity(intent)
        } catch (e: RuntimeException) {
            Log.w("PrismAssistant", "Could not open the assistant overlay", e)
            hide()
        }
    }

    fun attach(activity: AssistActivity) {
        overlay = activity
    }

    fun detach(activity: AssistActivity) {
        if (overlay !== activity) return
        overlay = null
        if (activity.isFinishing && current === this) hide()
    }

    override fun onHide() {
        dismiss()
        super.onHide()
    }

    override fun onDestroy() {
        dismiss()
        super.onDestroy()
    }

    private fun dismiss() {
        shot = null
        shotAt = 0L
        under = null
        secure = null
        if (current === this) current = null
        val activity = overlay
        overlay = null
        activity?.close()
    }
}

/** Android requires a recognizer in the metadata. Prism's assistant only takes text. */
class PrismRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent, listener: Callback) {
        listener.error(SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onStopListening(listener: Callback) = Unit

    override fun onCancel(listener: Callback) = Unit
}
