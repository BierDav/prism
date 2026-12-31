// Prism as the phone's digital assistant app (Settings → Apps → Default apps
// → Digital assistant app): a long press on the power button or a swipe up
// from a bottom corner opens this through PrismAssistantSession.
//
// The app on the screen stays live under a see-through overlay. On a Pixel,
// a long press on the power button first squeezes the whole screen in and
// lets it spring back (SystemUI's invocation effect, which
// PrismAssistantService asks for). The overlay then plays Gemini's edge glow
// once, quick as Gemini plays it on a Pixel 2026 (EdgeGlow.kt): waves of
// colour rise from the edges, a rim in the palette's energy colour runs round
// the display, and after a second it is gone.
//
// A chat that starts a T3 thread stays the assistant's (ADR 0007): the
// thread gets a card in it (Open in T3), and the live status of the threads
// attached to the chat shows at its end, a page each in a pager the owner
// swipes through (assistant/ThreadView.kt). A new chat goes on showing the
// threads of the chats before it, above the composer, until the owner is done
// with them (ADR 0015). The composer goes on talking to
// the assistant, by text or by voice (Voice.kt).
//
// Dragged up, the card grows with the finger; past a threshold it grows on
// into the conversation full screen (assistant/AssistHistory.kt's HistoryChat,
// in this window, a shared-bounds transition), whose Back (predictive) or
// handle dragged down shrinks it into the card again and whose hamburger opens
// the chats in a drawer.
//
// Opened within a minute of the last time, the overlay goes on with that
// conversation; later it begins a new one and offers those of
// the last day as chips (assistant/RecentChats.kt).
//
// Predictive Back and a tap beside the card dismiss it (Gemini's entrance,
// played back: the card goes back into its circle, the chips sink); the
// navigation bar stays, and the live app remains underneath. The composer
// alone asks: an agent starts on the machine and project Prism picks from the
// request, placed by T3's own default profile. The composer sends its request directly after unlock. While the
// keyboard is up or an answer shows, the card spans the screen, as Gemini's.
//
// The card's + opens Gemini's attach menu (AssistAttach.kt): a photo from the
// camera, taken in the menu itself (AssistCamera.kt), photos from the Photo
// Picker, any file. What is attached shows at the top of the card and goes
// with the next send (assistant/AttachmentReader.kt). The assistant looks at
// the screen under the overlay itself when it needs to (its screenshot tool,
// assistant/PhoneScreenCapture.kt).

package at.quickme.prism

import android.Manifest
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.RoundedCorner
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import at.quickme.prism.assistant.Away
import at.quickme.prism.assistant.LiveCall
import at.quickme.prism.assistant.LiveConversation
import at.quickme.prism.assistant.LiveBorealis
import at.quickme.prism.assistant.borealisGlow
import at.quickme.prism.assistant.borealisPlate
import at.quickme.prism.assistant.rememberBorealisFrames
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.togetherWith
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isOutOfBounds
import androidx.compose.ui.input.pointer.positionChangedIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.foundation.ScrollState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.approachLayout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import at.quickme.prism.shared.AgentOptions
import at.quickme.prism.shared.CatalogProject
import at.quickme.prism.shared.Machines
import at.quickme.prism.shared.PrismError
import at.quickme.prism.shared.ProjectCatalog
import at.quickme.prism.shared.ProjectChoice
import at.quickme.prism.shared.ProjectIcon
import at.quickme.prism.assistant.AssistAttachment
import at.quickme.prism.assistant.AssistHistory
import at.quickme.prism.assistant.AssistantRouteSource
import at.quickme.prism.assistant.AssistantSession
import at.quickme.prism.assistant.AssistantTranscript
import at.quickme.prism.assistant.ConversationStore
import at.quickme.prism.assistant.HistoryChat
import at.quickme.prism.assistant.Attached
import at.quickme.prism.assistant.AttachmentReader
import at.quickme.prism.assistant.Grants
import at.quickme.prism.assistant.Browser
import at.quickme.prism.assistant.PhoneScreenCapture
import at.quickme.prism.assistant.Read
import at.quickme.prism.assistant.ScreenPrivacy
import at.quickme.prism.core.AttachmentRules
import at.quickme.prism.ui.GeminiIcons
import at.quickme.prism.ui.HostColor
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.PrismTheme
import at.quickme.prism.ui.ProjectGlyph
import at.quickme.prism.ui.cutoutSides
import at.quickme.prism.ui.rememberScreenCorners
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import org.json.JSONArray
import org.json.JSONObject

class AssistActivity : ComponentActivity() {
    private var session: PrismAssistantSession? = null

    /** A picker or the camera is open for the overlay, which waits for what it gives. */
    private var awaitingResult = false

    /** The overlay is actually visible (between onStart and onStop); false behind an opaque picker. */
    @Volatile private var visible = false

    /** The overlay is open and visible (PrismAssistantSession asks before it has it listen again). */
    internal val shown: Boolean get() = visible

    /** Asks to listen while open ([relisten]), for the overlay's composition; the latest one only. */
    private val relistens = Channel<Relisten>(Channel.CONFLATED)

    /** Has the open overlay listen: "Sarah" said again or the buds held. Main thread. */
    internal fun relisten(r: Relisten): Boolean = !isFinishing && relistens.trySend(r).isSuccess

    /** Asks the open overlay to go full screen (Live's notification tapped). */
    private val expands = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    internal fun expand(): Boolean = !isFinishing && expands.trySend(Unit).isSuccess

    /** The screen under the overlay, for "Screen" and the harness's screenshots. */
    private val capture = PhoneScreenCapture(
        AssistActivity::class.java.name,
        { if (visible) session?.screenshot else null },
        { if (visible) session?.screenshotAt ?: 0L else 0L },
        excludedPackages = { ScreenPrivacy.excludedPackages(this) },
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        val active = PrismAssistantSession.current
        // SystemUI can retain the old explicit component across an update.
        // Keep accepting that launch until Android selects our service.
        val legacyLaunch = intent.action == Intent.ACTION_ASSIST
        if (active == null && !legacyLaunch) {
            super.onCreate(savedInstanceState)
            finishAndRemoveTask()
            return
        }
        session = active
        active?.attach(this)
        // The veil behind the bars is dark in either theme.
        enableEdgeToEdge(
            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        // The overlay draws its own way in; the window itself appears as is.
        noWindowAnimation(open = true)
        setContent {
            PrismTheme {
                GeminiColors {
                // An attachment's peek, over the overlay and its full-screen chat (assistant/AttachmentPeek.kt).
                at.quickme.prism.assistant.PeekHost(onOpen = { intent ->
                    lifecycleScope.launch {
                        if (unlock()) runCatching { startActivity(intent) }
                    }
                }) {
                Assist(
                    reducedMotion = !ValueAnimator.areAnimatorsEnabled(),
                    onClose = { close() },
                    onDismiss = { close(slide = true) },
                    unlock = ::unlock,
                    capture = capture,
                    onExternal = { awaitingResult = it },
                    fromBuds = active?.fromBuds == true,
                    fromWake = active?.fromWake == true,
                    wakeFrom = active?.wakeFrom,
                    fromPower = active?.fromPower == true,
                    fromLive = active?.fromLive == true,
                    relistens = relistens.receiveAsFlow(),
                    expands = expands.receiveAsFlow(),
                )
                }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
    }

    /** The volume keys take the photo while the + menu's camera is open (AssistCamera.kt). */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val volume = event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN
        if (volume && CameraKeys.volume(event.action == android.view.KeyEvent.ACTION_DOWN, event.repeatCount)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        // Back from a picker: its result came just before.
        awaitingResult = false
    }

    /**
     * Left for anything but a picker the overlay opened (another app came to
     * the front): gone, as noHistory would have it, which the manifest can't
     * say any more because the overlay must outlive the camera and the
     * document picker it opens. Not while the screen sleeps.
     */
    override fun onStop() {
        visible = false
        super.onStop()
        val interactive = getSystemService(android.os.PowerManager::class.java)?.isInteractive != false
        // The assistant's browser in front (browser_show): the overlay waits under it, its turn going on.
        if (!awaitingResult && !Browser.shown && !isChangingConfigurations && interactive) close()
        // Out of sight, Prism neither listens nor keeps the owner's music
        // paused; Live, running on as a call, keeps its focus.
        if (!LiveCall.keepsFocus) AssistFocus.release()
    }

    override fun onDestroy() {
        if (!LiveCall.keepsFocus) AssistFocus.release()
        session?.detach(this)
        super.onDestroy()
    }

    /**
     * Gone. Dismissed ([slide]), as Gemini's overlay goes: Android's own
     * close for a translucent window, the whole window (card, chips, halo
     * and glow as one) sliding down off the screen, faster and faster, with
     * nothing scaled or faded (the owner's recording of Gemini: about 155 ms,
     * M3's emphasized accelerate, the window's height); on from wherever Back
     * had drawn it down. Otherwise (another app opened, the overlay left) at
     * once.
     */
    internal fun close(slide: Boolean = false) {
        if (isFinishing) return
        LiveCall.chatLeft()
        finishAndRemoveTask()
        if (!slide) noWindowAnimation(open = false)
    }

    /** Keep the draft on the lock screen if Android cancels the unlock. */
    private suspend fun unlock(): Boolean {
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked != true) return true
        return suspendCancellableCoroutine { result ->
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = result.resume(true)
                override fun onDismissCancelled() = result.resume(false)
                override fun onDismissError() = result.resume(false)
            })
        }
    }

    private fun noWindowAnimation(open: Boolean) {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(if (open) OVERRIDE_TRANSITION_OPEN else OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}

private val Night = Color(0xFF0B0730)

/**
 * The overlay in the wallpaper's colours, as Gemini's Floaty takes them
 * (Material's dynamic scheme), dark or light as Prism is; Gemini's card and
 * chips are black or white whatever the palette (GeminiPlate.kt).
 */
@Composable
internal fun GeminiColors(content: @Composable () -> Unit) {
    val base = MaterialTheme.colorScheme
    val dark = base.background.luminance() < 0.5f
    val context = LocalContext.current
    val scheme = remember(dark, context) {
        if (dark) androidx.compose.material3.dynamicDarkColorScheme(context)
        else androidx.compose.material3.dynamicLightColorScheme(context)
    }
    MaterialTheme(colorScheme = scheme, typography = MaterialTheme.typography, shapes = MaterialTheme.shapes, content = content)
}

/** Whether the overlay is dark. */
@Composable
private fun overlayDark(): Boolean = MaterialTheme.colorScheme.background.luminance() < 0.5f

/** Gemini's send button: the primary container. */
@Composable
private fun sendFill(): Color = MaterialTheme.colorScheme.primaryContainer

/** M3's emphasized curves, for what appears (fast, then gently) and leaves. */
private val Decelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
private val Accelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

/** The composer rises in this long (ms) after the overlay appears. */

/**
 * Gemini's side margin: 40 dp on a phone of 390 dp or wider, down to 16 dp
 * on narrower ones.
 */
private fun sideMargin(screenWidthDp: Int) = ((screenWidthDp - 310) / 2).coerceIn(16, 40).dp

/**
 * Gemini's overlay in a window 600 dp wide or more (a phone on its side, a
 * tablet, a foldable open): the card and what is above it in a box at the
 * bottom end, the card in it at its usual margins. The box is as wide as the
 * Google app makes it for the window's width class (cbpt.a, cedm: 394, 424,
 * 480 or 560 dp, and 32 for the screen context's margin; bsyf's breakpoints
 * 600, 840, 1200 and 1600 dp). On a phone on its side (Expanded) the card is
 * 456 - 2 * 40 = 376 dp wide, 40 dp from the right, as in the owner's
 * recording. Null below 600 dp: the card spans the screen.
 */
private fun wideBox(windowWidthDp: Int): androidx.compose.ui.unit.Dp? = when {
    windowWidthDp < 600 -> null
    windowWidthDp < 840 -> (394 + 32).dp
    windowWidthDp < 1200 -> (424 + 32).dp
    windowWidthDp < 1600 -> (480 + 32).dp
    else -> (560 + 32).dp
}

/** Milliseconds since the overlay opened, for the chips' entrance; elsewhere long past it. */
internal val LocalOverlayAge = staticCompositionLocalOf<() -> Float> { { Float.MAX_VALUE } }

/** How far Back draws the overlay's window down before it goes (AssistActivity.close). */
private val BackSlide = 48.dp

private val ChipEnterEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

/**
 * Gemini's chips come in after its card (the Google app's suggestion item
 * animator, cayt, quick as its glow): each slides 75 dp up and 20 dp in from
 * the left, and fades in, over 150 ms, from 133 ms after opening plus 17 ms
 * per chip before it. [order] counts from the first in (0): the bottom row
 * first, right to left.
 */
@Composable
internal fun Modifier.chipEnter(order: Int): Modifier {
    val age = LocalOverlayAge.current
    return graphicsLayer {
        val p = ((age() - 133f - 17f * order) / 150f).coerceIn(0f, 1f)
        if (p < 1f) {
            val e = 1f - ChipEnterEasing.transform(p)
            alpha = p
            translationX = -20.dp.toPx() * e
            translationY = 75.dp.toPx() * e
        }
    }
}

/** The input card's corners: a pill at one row (80 dp, as Gemini's); taller, it keeps these. */
private val CardRadius = 40.dp

/** The halo's rounding round the card. */
private val PlateRadius = 28.dp

private fun phase(t: Float, start: Float, length: Float) = ((t - start) / length).coerceIn(0f, 1f)

@OptIn(ExperimentalLayoutApi::class, ExperimentalSharedTransitionApi::class)
@Composable
private fun Assist(
    reducedMotion: Boolean,
    onClose: () -> Unit,
    /** Closed by the owner (Back, a tap beside it): Android slides the window away. */
    onDismiss: () -> Unit,
    unlock: suspend () -> Boolean,
    capture: PhoneScreenCapture,
    /** A picker or the camera is about to cover the overlay (true), or couldn't (false). */
    onExternal: (Boolean) -> Unit,
    /** A hold on Pixel Buds opened it (BudsAssistant.kt). */
    fromBuds: Boolean = false,
    /** The owner said "Sarah" (wake/WakeWordService.kt): hands-free, as from the buds. */
    fromWake: Boolean = false,
    /** With [fromWake]: where "Sarah" ended in the wake word's shared recording, for the dictation to start at. */
    wakeFrom: Long? = null,
    /** The power button was held: it opens without listening. */
    fromPower: Boolean = false,
    /** Asks to listen while the overlay is open (AssistActivity.relisten). */
    relistens: Flow<Relisten> = emptyFlow(),
    /** Live's notification tapped (PrismAssistantService.openLive): opens on Live's chat, full screen. */
    fromLive: Boolean = false,
    /** Asks the open overlay to go full screen (AssistActivity.expand). */
    expands: Flow<Unit> = emptyFlow(),
) {
    val handsFree = fromBuds || fromWake
    // Milliseconds since the overlay appeared, to the glow's end.
    val clock = remember { Animatable(if (reducedMotion) GLOW_MS else 0f) }
    // Dismissed: the window is on its way out.
    var leaving by remember { mutableStateOf(false) }
    // Back, as far as the finger has gone (0..1).
    val back = remember { Animatable(0f) }
    val context = LocalContext.current
    val memory = remember { AssistMemory(context) }
    // The draft lasts until a send.
    var text by remember { mutableStateOf(memory.draft()) }
    var sending by remember { mutableStateOf(false) }
    // A Live send waiting for its attachments (send()).
    var liveSending by remember { mutableStateOf(false) }
    // Live asked for and on its way (the unlock, the microphone's permission,
    // the call starting): the field is Live's from the tap.
    var liveStarting by remember { mutableStateOf(false) }
    val voice = remember { VoiceInput(context) }
    DisposableEffect(voice) { onDispose { voice.cancel() } }
    // On a call, or while one rings, the overlay doesn't listen as it opens
    // (AudioContext.kt): it opens for typing and says why.
    val callLine = remember { AudioContext.now(context).voiceOff() }
    var sendError by remember { mutableStateOf(callLine.takeUnless { fromPower }) }
    // Audio focus from the mic opening to the end of the turn the voice
    // started (AssistFocus.kt): let go once neither listens nor runs, and as
    // the overlay goes (unless Live, which holds its own, runs on).
    var voiceTurn by remember { mutableStateOf(false) }
    LaunchedEffect(voice) {
        snapshotFlow { voice.active || voiceTurn || LiveCall.keepsFocus }.collect { if (!it) AssistFocus.release() }
    }
    DisposableEffect(voice) { onDispose { if (!LiveCall.keepsFocus) AssistFocus.release() } }
    var session by remember {
        // While Live runs (as a call, the overlay closed), or was asked for, the overlay opens on its conversation.
        val inCall = (LiveCall.conversationId ?: LiveCall.asked)?.let { AssistantSession.live(it) }?.also { it.attach(context, capture) }
        mutableStateOf(inCall ?: AssistantSession.forOverlay(context, capture))
    }
    DisposableEffect(session) {
        val shown = session
        onDispose { shown.detach() }
    }
    LifecycleStartEffect(session) {
        val shown = session
        shown.inView(true)
        onStopOrDispose { shown.inView(false) }
    }
    DisposableEffect(Unit) { onDispose { session.touch() } }
    val keyboard = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    // Live, if it runs for this conversation. It runs on as a call with the
    // overlay closed (LiveCall.kt), and ends in its field, from its
    // notification.
    val live = LiveCall.current?.takeIf { LiveCall.conversationId == session.conversationId }
    // GPT-Live's camera, edge to edge behind the composer: in place of what
    // is there (the app below, the panel and chips, the full chat) as soon as
    // its first frame is on screen, and gone again the moment it is turned
    // off, without a fade either way; the composer stays on top.
    val liveVideo = live?.rtc?.takeIf { live.videoOn }
    // The camera whose frames show (a new one shows none until its first).
    var framed by remember { mutableStateOf<at.quickme.prism.assistant.LiveRtc?>(null) }
    if (liveVideo == null) framed = null
    val cameraShown = if (liveVideo != null && framed === liveVideo) 1f else 0f
    val cameraFade = Modifier.graphicsLayer { alpha = 1f - cameraShown }
    LaunchedEffect(Unit) {
        snapshotFlow { LiveCall.endedWith }.collect { error ->
            if (error != null) {
                sendError = error
                LiveCall.endedWith = null
            }
        }
    }
    // What the owner attached with the +; it goes with the next send. The
    // overlay keeps it (and the draft) while a picker or the camera is open.
    val attached = remember { mutableStateListOf<Attached>() }
    val attachmentScroll = remember { ScrollState(0) }
    var menuOpen by remember { mutableStateOf(false) }
    var cameraOpening by remember { mutableStateOf<Any?>(null) }
    var cameraCaptureDismissed by remember { mutableStateOf(false) }

    fun setAttachMenuOpen(open: Boolean) {
        if (open) cameraCaptureDismissed = false
        if (!open) cameraOpening = null
        menuOpen = open
    }

    var reading by remember { mutableIntStateOf(0) }
    // The card dragged up (or the panel's open button): the conversation full
    // screen, in this window, the card growing into it (a shared transition).
    // Opened from Live's notification: Live's chat, full screen, at once.
    var full by remember { mutableStateOf(fromLive && live != null) }
    // Whether the card that appears next takes the focus (and the keyboard).
    var focusCard by remember { mutableStateOf(callLine != null) }
    // The card came back from the full screen (it doesn't appear again).
    var returned by remember { mutableStateOf(false) }
    // A gesture is taking the full-screen chat back to the card: what is
    // above the card shows behind it; and did when it went back (it then
    // stays, without coming in again).
    var peeking by remember { mutableStateOf(false) }
    var revealed by remember { mutableStateOf(false) }
    val imeShown = androidx.compose.runtime.rememberUpdatedState(WindowInsets.isImeVisible)

    fun attach(items: List<Attached>) {
        val room = AttachmentRules.MAX_ATTACHMENTS - attached.size
        if (items.size > room) sendError = AttachmentRules.tooMany()
        attached.addAll(items.take(room.coerceAtLeast(0)))
    }

    /**
     * A photo the camera is still processing: its chip shows at once, with
     * the camera's quick picture of it where there is one, and the photo is
     * read once written. A send waits for it.
     */
    fun attachPhoto(photo: CameraPhoto) {
        if (attached.size >= AttachmentRules.MAX_ATTACHMENTS) {
            sendError = AttachmentRules.tooMany()
            photo.discard()
            return
        }
        val item = Attached()
        attached.add(item)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val preview = launch { snapshotFlow { photo.preview }.first { it != null }?.let(item::preview) }
            val read = try {
                val uri = photo.saved.await()
                if (uri != null && !item.removed) AttachmentReader.read(context, uri, camera = true) else null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("PrismAssist", "Reading the photo failed", e)
                Read.Failed("Couldn't read the photo. Try again.")
            } finally {
                preview.cancel()
                photo.discard()
            }
            if (item.removed) return@launch
            if (read is Read.Ok) {
                item.ready(read.attached)
            } else {
                item.failed()
                attached.remove(item)
                sendError = (read as? Read.Failed)?.message ?: CAPTURE_FAILED
            }
        }
    }

    /** Reads what a picker gave, in order, and says what couldn't be attached. */
    fun attachUris(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        reading++
        scope.launch {
            try {
                val read = uris.map { AttachmentReader.read(context, it) }
                attach(read.filterIsInstance<Read.Ok>().map { it.attached })
                read.filterIsInstance<Read.Failed>().firstOrNull()?.let { sendError = it.message }
            } finally {
                reading--
            }
        }
    }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(AttachmentRules.MAX_ATTACHMENTS),
    ) { attachUris(it) }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { attachUris(it) }
    // The camera in the + menu (AssistCamera.kt), open while the menu is.
    // Frozen screen for Circle to Attach (CircleToAttach.kt); non-null while circling.
    var circleFrame by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    // A capture for it under way: one at a time.
    var circleCapturing by remember { mutableStateOf(false) }

    /**
     * Into or out of the full-screen chat. Each layout has its own card, so
     * the camera and the + menu close first: only one camera is ever bound.
     */
    fun showFull(on: Boolean) {
        setAttachMenuOpen(false)
        // Full screen, nothing listens: the chat has no bars to show it.
        if (on) voice.cancel()
        // The other layout's field takes the focus as it appears: the keyboard
        // stays up when it was, and comes up for a new chat dragged full screen.
        val fresh = session.transcript.isEmpty && !session.running
        focusCard = imeShown.value || (on && fresh)
        if (!on) returned = true
        revealed = !on && peeking
        full = on
    }

    /** A button on a card or a surface: like sending, only once the phone is unlocked. */
    val act: suspend (String, at.quickme.prism.assistant.core.UiAction) -> String? = { id, action ->
        if (!unlock()) "Unlock the phone first." else session.act(id, action)
    }
    var videoAsked by remember { mutableStateOf<LiveConversation?>(null) }
    val liveCameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val asked = videoAsked
        videoAsked = null
        if (!granted) sendError = "Prism may not use the camera."
        else if (asked != null && asked === LiveCall.current && !asked.videoOn) asked.toggleVideo()
    }
    val toggleLiveVideo: (LiveConversation) -> Unit = { l ->
        if (l.videoOn || runCatching { Grants.require(context, Manifest.permission.CAMERA) }.isSuccess) l.toggleVideo()
        else {
            videoAsked = l
            liveCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            if (menuOpen && !leaving) cameraOpening = Any()
        } else sendError = "Prism may not use the camera."
    }

    /** Opens a picker over the overlay, once the phone is unlocked (none shows over the lock screen). */
    fun pick(open: () -> Unit) {
        setAttachMenuOpen(false)
        if (attached.size >= AttachmentRules.MAX_ATTACHMENTS) {
            sendError = AttachmentRules.tooMany()
            return
        }
        keyboard?.hide()
        voice.cancel()
        scope.launch {
            if (!unlock()) {
                sendError = "Unlock the phone to add photos and files."
                return@launch
            }
            sendError = null
            onExternal(true)
            try {
                open()
            } catch (e: android.content.ActivityNotFoundException) {
                onExternal(false)
                sendError = "No app on this phone can do that."
            }
        }
    }

    // The last attachments used, for the + menu's Recent row: read again as
    // the menu opens. Not over the lock screen: they are the owner's photos
    // and files, which (as the pickers) wait for the unlock.
    var recentShown by remember { mutableStateOf(false) }
    val recentAttachments = at.quickme.prism.assistant.AttachmentStore.changes.collectAsState().value.orEmpty()
        .takeIf { recentShown }.orEmpty()
    LaunchedEffect(menuOpen) {
        recentShown = menuOpen && context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true
        if (recentShown) withContext(Dispatchers.IO) { at.quickme.prism.assistant.AttachmentStore.recent(context) }
    }
    // The phone locking with the menu open: Recent goes with the screen.
    DisposableEffect(Unit) {
        val off = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { recentShown = false }
        }
        context.registerReceiver(off, android.content.IntentFilter(Intent.ACTION_SCREEN_OFF))
        onDispose { context.unregisterReceiver(off) }
    }
    // Kept while in the composer: the store's pruning leaves their originals for the thread.
    LaunchedEffect(Unit) {
        snapshotFlow { attached.mapNotNullTo(HashSet()) { it.attachment?.storeId } }
            .collect { at.quickme.prism.assistant.AttachmentStore.held = it }
    }

    val attachActions = AttachActions(
        camera = {
            if (attached.size >= AttachmentRules.MAX_ATTACHMENTS) {
                setAttachMenuOpen(false)
                sendError = AttachmentRules.tooMany()
            } else {
                keyboard?.hide()
                voice.cancel()
                sendError = null
                // As the phone's tools: the Device Owner grants itself CAMERA
                // (Grants); without that, Android asks the owner.
                val granted = runCatching { Grants.require(context, Manifest.permission.CAMERA) }.isSuccess
                if (granted) cameraOpening = Any() else cameraPermission.launch(Manifest.permission.CAMERA)
            }
        },
        photos = {
            pick { photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        },
        files = { pick { filePicker.launch(arrayOf("*/*")) } },
        circle = {
            setAttachMenuOpen(false)
            if (circleCapturing || circleFrame != null) {
                // Already on its way.
            } else if (attached.size >= AttachmentRules.MAX_ATTACHMENTS) {
                sendError = AttachmentRules.tooMany()
            } else if (!ScreenPrivacy.allowed(context)) {
                // Locked, a policy ban, a secure window or an excluded app.
                view.performHapticFeedback(HapticFeedbackConstants.REJECT)
                sendError = "The screen can't be captured here."
            } else {
                keyboard?.hide()
                voice.cancel()
                sendError = null
                circleCapturing = true
                scope.launch {
                    val frame = try {
                        capture.frame()
                    } finally {
                        circleCapturing = false
                    }
                    if (frame != null) {
                        circleFrame = frame
                    } else {
                        view.performHapticFeedback(HapticFeedbackConstants.REJECT)
                        sendError = "Couldn't capture the screen."
                    }
                }
            }
        },
        recent = recentAttachments.filter { item -> attached.none { it.attachment?.storeId == item.id } },
        onRecent = { item ->
            setAttachMenuOpen(false)
            if (attached.size >= AttachmentRules.MAX_ATTACHMENTS) {
                sendError = AttachmentRules.tooMany()
            } else {
                reading++
                scope.launch {
                    try {
                        when (val read = AttachmentReader.reuse(context, item)) {
                            is Read.Ok -> attach(listOf(read.attached))
                            is Read.Failed -> sendError = read.message
                        }
                    } finally {
                        reading--
                    }
                }
            }
        },
        cameraSheet = cameraOpening?.let { opening ->
            val sheet: @Composable () -> Unit = {
                androidx.compose.runtime.key(opening) {
                    InlineCamera(
                        onPhoto = { photo ->
                            if (cameraOpening === opening && menuOpen && !leaving) {
                                cameraCaptureDismissed = true
                                setAttachMenuOpen(false)
                                attachPhoto(photo)
                            } else {
                                photo.discard()
                            }
                        },
                        onClose = { if (cameraOpening === opening) cameraOpening = null },
                    )
                }
            }
            sheet
        },
    )
    fun progress(): Float = if (reducedMotion) 0f else back.value

    LaunchedEffect(Unit) {
        if (!reducedMotion) clock.animateTo(GLOW_MS, tween(GLOW_MS.toInt(), easing = LinearEasing))
    }

    // Other chats' threads don't show over the lock screen.
    val keyguard = remember { context.getSystemService(KeyguardManager::class.java) }
    var locked by remember { mutableStateOf(keyguard?.isKeyguardLocked == true) }
    LifecycleStartEffect(Unit) {
        locked = keyguard?.isKeyguardLocked == true
        val unlocked = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) { locked = false }
        }
        context.registerReceiver(unlocked, android.content.IntentFilter(Intent.ACTION_USER_PRESENT))
        onStopOrDispose { context.unregisterReceiver(unlocked) }
    }
    // The live status of the threads of this chat and the ones before it, read while the
    // overlay shows it (assistant/ThreadStatuses.kt); a page opens its thread in T3.
    val statuses = at.quickme.prism.assistant.ThreadStatuses.pages(session, everyChat = !locked) { intent ->
        scope.launch {
            if (!unlock()) return@launch
            context.startActivity(intent)
            onClose()
        }
    }

    /** Shows a different conversation without interrupting the one that was open. */
    fun showSession(s: AssistantSession) {
        live?.end()
        LiveCall.chatLeft()
        s.attach(context, capture)
        sendError = null
        session = s
    }

    var opening by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    /** Opens stored conversation [id] here (the last chat's chip, the drawer), once unlocked. */
    fun openChat(id: String) {
        if (id == session.conversationId) return
        opening?.cancel()
        opening = scope.launch {
            try {
                val started = android.os.SystemClock.elapsedRealtime()
                if (!unlock()) {
                    sendError = "Unlock the phone to open a chat."
                    return@launch
                }
                val unlocked = android.os.SystemClock.elapsedRealtime()
                val s = AssistantSession.live(id)
                    ?: ConversationStore.load(context, id).let { loaded ->
                        // Opened meanwhile elsewhere? Then that session.
                        AssistantSession.live(id) ?: AssistantSession(context, capture, resume = false).also { it.open(loaded) }
                    }
                showSession(s)
                val done = android.os.SystemClock.elapsedRealtime()
                android.util.Log.i("PrismAssist", "chat opened in ${done - started} ms (unlock ${unlocked - started} ms)")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sendError = e.message ?: "The chat did not open."
            } finally {
                opening = null
            }
        }
    }

    fun newChat() {
        if (sending || session.transcript.isEmpty && !session.running) return
        at.quickme.prism.assistant.AssistantMemory(context).forget()
        showSession(AssistantSession(context, capture, resume = false))
    }

    // The chat before this one, for its chip: not while it is the one shown.
    val last = remember(session, session.transcript.isEmpty, session.conversationId) {
        at.quickme.prism.assistant.AssistantMemory(context).last()
    }?.takeIf { it.first != session.conversationId }
    // Every device's chats, for the recent-chats strip (those in use within a day, ADR 0016).
    var storedChats by remember { mutableStateOf<List<at.quickme.prism.assistant.RecentChats.Stored>>(emptyList()) }
    // Every chat kept on the phone (each opens from it), in the background.
    LaunchedEffect(Unit) {
        try {
            val stored = PrismApi.call(context) { assistantConversations() }
            storedChats = stored.map { at.quickme.prism.assistant.RecentChats.Stored(it.id, it.title, it.createdAt, it.updatedAt) }
            ConversationStore.keepAll(context, stored.map { it.id })
        } catch (e: PrismError) {
            android.util.Log.i("PrismAssist", "chats not kept now: ${e.message}")
        }
    }
    // Its chip opens it at once: loaded ahead (the replica can take seconds).
    LaunchedEffect(last?.first) { last?.first?.let { ConversationStore.prefetch(context, it) } }

    // The recent-chats strip: this phone's sessions and every device's
    // stored chats in use within a day or through their threads, each with its label.
    val shownId = session.conversationId.takeIf { !session.transcript.isEmpty }
    LaunchedEffect(shownId) { shownId?.let { at.quickme.prism.assistant.ChatUse.open(context, it) } }
    val threadsUse = at.quickme.prism.assistant.StatusThreads.inUse(context)
    val waiting = at.quickme.prism.assistant.Waiter.chats(context)
    val recent = at.quickme.prism.assistant.RecentChats.pick(
        live = AssistantSession.all().filter { !it.transcript.isEmpty }.map {
            at.quickme.prism.assistant.RecentChats.Live(
                it.conversationId, at.quickme.prism.assistant.core.Conversations.title(it.transcript).orEmpty(),
                it.startedAt, it.activeAt, it.running,
            )
        },
        stored = storedChats,
        shown = shownId,
        nowSeconds = System.currentTimeMillis() / 1000,
        windowMs = if (locked) at.quickme.prism.assistant.RecentChats.LOCKED_WINDOW_MS else at.quickme.prism.assistant.RecentChats.WINDOW_MS,
        // One that watches something stays as long as it does.
        used = { if (locked) 0L else if (it in waiting) Long.MAX_VALUE else maxOf(at.quickme.prism.assistant.ChatUse.opened(context, it), threadsUse[it] ?: 0L) },
        hidden = { at.quickme.prism.assistant.ChatUse.isHidden(context, it) },
    )
    // Chats that are T3 threads in a project show that project's icon in T3;
    // one whose thread works again gets its chip back.
    var threadProjects by remember { mutableStateOf<Map<String, at.quickme.prism.shared.ProjectLook>>(emptyMap()) }
    LaunchedEffect(Unit) {
        suspend fun load() {
            threadProjects = try {
                PrismApi.call(context) { threads() }.also { at.quickme.prism.assistant.StatusThreads.running(context, it) }.mapNotNull { t -> t.projectLook?.let { t.id to it } }.toMap()
            } catch (e: PrismError) {
                threadProjects
            }
        }
        load()
        PrismApi.changes(listOf("running_threads", "project_icons")).collect { load() }
    }
    val stripChats = recent.map {
        at.quickme.prism.assistant.RecentChat(
            it.id, at.quickme.prism.assistant.ChatLabeler.label(context, it.id), it.running, it.createdAt,
            project = threadProjects[it.id],
            waiting = it.id in waiting,
        )
    }
    // Chats without a label (another device's, or one whose labeling failed)
    // get one, asked again each minute until they have it; each opens at once.
    LaunchedEffect(recent.map { it.id }) {
        recent.filter { AssistantSession.live(it.id) == null }.forEach { ConversationStore.prefetch(context, it.id) }
        while (true) {
            val missing = recent.filter { at.quickme.prism.assistant.ChatLabeler.label(context, it.id) == null }
            if (missing.isEmpty()) break
            missing.forEach { at.quickme.prism.assistant.ChatLabeler.ensure(context, it.id, it.request) }
            delay(61_000)
        }
    }

    LaunchedEffect(text) { memory.saveDraft(text) }

    fun resetDismissal() {
        scope.launch {
            back.animateTo(0f, spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMedium))
        }
    }

    // With Live on, the overlay goes and Live runs on behind its call notification.
    fun close() {
        if (sending) {
            resetDismissal()
            return
        }
        if (leaving) return
        leaving = true
        keyboard?.hide()
        voice.cancel()
        // As Gemini: the window slides down and away (AssistActivity.close).
        if (reducedMotion) onClose() else onDismiss()
    }

    /** Sends typed or spoken text through the current conversation's route. */
    fun send(spoken: String? = null) {
        val draft = text
        val request = (spoken ?: draft).trim()
        live?.let { conversation ->
            if (spoken != null || liveSending) return
            val items = attached.toList()
            if (request.isEmpty() && items.isEmpty()) return
            setAttachMenuOpen(false)
            // What is attached goes into Live with the text, once each is ready
            // (a photo still processing is waited for; a failed one stops it).
            // One send at a time: a second tap meanwhile would send it again.
            liveSending = true
            scope.launch {
                try {
                    for (item in items) {
                        if (item.await() == null && !item.removed) return@launch
                    }
                    val files = items.filter { it in attached }.mapNotNull { it.attachment }
                    if (request.isEmpty() && files.isEmpty()) return@launch
                    if (!conversation.sendText(request, files)) return@launch
                    if (text == draft) {
                        memory.clearDraft()
                        text = ""
                    }
                    attached.removeAll { it in items }
                    keyboard?.hide()
                } finally {
                    liveSending = false
                }
            }
            return
        }
        val items = attached.toList()
        if (request.isEmpty() && items.isEmpty()) return
        if (sending || reading > 0 || leaving) return
        val target = session
        setAttachMenuOpen(false)
        sendError = null
        sending = true
        val spokenTurn = spoken != null
        if (spokenTurn) {
            voice.earcons.thinking()
            voiceTurn = true
        } else {
            keyboard?.hide()
        }
        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        scope.launch {
            try {
                if (!unlock()) {
                    sendError = "Unlock the phone to send."
                    return@launch
                }
                if (session !== target) return@launch
                // A photo the camera is still processing: the send waits for it,
                // and nothing goes if it failed (its error shows; the rest stays).
                for (item in items) {
                    if (item.await() == null && !item.removed) return@launch
                }
                val files = items.filter { it in attached }.mapNotNull { it.attachment }
                if (request.isEmpty() && files.isEmpty()) return@launch
                if (session !== target) return@launch
                if (!spokenTurn && text == draft) {
                    memory.clearDraft()
                    text = ""
                }
                attached.removeAll { it in items }
                // Sent: first in the + menu's Recent row.
                val kept = files.mapNotNull { it.sentFile() }
                if (kept.isNotEmpty()) {
                    launch(Dispatchers.IO) { at.quickme.prism.assistant.AttachmentStore.used(context, kept.map { it.id }) }
                }
                // Debug builds' sample mode: what the Markdown renders (Sample.RENDER_COMMAND).
                if (Sample.on(context) && request.trim() == Sample.RENDER_COMMAND) {
                    target.showSampleRender()
                    return@launch
                }
                val source = if (fromBuds) AssistantRouteSource.BUDS else AssistantRouteSource.OVERLAY
                val sent = target.post(request, files, source)
                sending = false
                sent.join()
            } finally {
                sending = false
                if (spokenTurn) voiceTurn = false
            }
        }
    }

    /** Voice input always sends directly, leaving any typed text in the field untouched. */
    fun heard(spoken: String) {
        send(spoken)
    }

    /**
     * Listens, and meanwhile opens the connection to the gateway, so what is
     * heard goes out at once. [from]: where in the wake word's shared
     * recording the dictation starts ("Sarah" just said), null for now.
     */
    fun startListening(onNothing: (() -> Unit)? = null, chimed: Boolean = false, from: Long? = null) {
        // The owner speaks: the assistant stops reading aloud.
        Speaker.stop()
        session.warm()
        // Music pauses while the owner speaks; another app taking focus stops the listening.
        AssistFocus.take(context) { voice.cancel() }
        voice.start(::heard, onNothing, chimed, from)
        if (!voice.active) AssistFocus.release()
    }

    fun startLive(target: AssistantSession, muted: Boolean) {
        liveStarting = true
        scope.launch {
            try {
                if (!unlock()) {
                    sendError = "Unlock the phone to go Live."
                    return@launch
                }
                if (session !== target || !target.canStartLive || sending || leaving) return@launch
                LiveCall.current?.let { live ->
                    // Its chat was deleted, say: else the overlay shows that one.
                    if (LiveCall.conversationId != target.conversationId) {
                        sendError = if (live.away == Away.Media) "Live is paused in another chat. Resume or end it from its notification."
                        else "Live is on in another chat. End it from its notification."
                    }
                    return@launch
                }
                setAttachMenuOpen(false)
                keyboard?.hide()
                voice.cancel()
                Speaker.stop()
                sendError = null
                LiveCall.start(context, target, at.quickme.prism.assistant.ThreadTools.INSTRUCTIONS, muted = muted)
            } finally {
                // Started, Live itself shows from here; else the field goes back.
                liveStarting = false
            }
        }
    }

    var livePermissionTarget by remember { mutableStateOf<AssistantSession?>(null) }
    var livePermissionMuted by remember { mutableStateOf(false) }
    val livePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val target = livePermissionTarget
        livePermissionTarget = null
        liveStarting = false
        if (granted && target != null) startLive(target, livePermissionMuted)
        if (!granted) sendError = "Prism needs microphone access to go Live."
    }
    fun goLive(muted: Boolean = false) {
        if (voice.permitted()) startLive(session, muted) else {
            // Its field stays Live's while Android asks for the microphone.
            liveStarting = true
            livePermissionTarget = session
            livePermissionMuted = muted
            livePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // "Start live mode" (LiveCall.ask): as Live's button, once the turn that asked has answered.
    LaunchedEffect(Unit) {
        snapshotFlow { LiveCall.asked.takeIf { !sending && !leaving } }.collectLatest { id ->
            val target = AssistantSession.live(id ?: return@collectLatest) ?: return@collectLatest
            snapshotFlow { target.canStartLive }.first { it }
            val asked = LiveCall.takeAsked(id) ?: return@collectLatest
            // Asked on the watch, say, with another chat open here.
            if (session !== target) showSession(target)
            goLive(asked.muted)
        }
    }

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startListening() else sendError = "Prism may not use the microphone."
    }

    fun listen() {
        when {
            // The pulsing mic, before anyone spoke: stop listening.
            voice.active && !voice.speaking -> voice.cancel()
            voice.active -> voice.stop()
            voice.permitted() -> {
                sendError = null
                startListening()
            }
            else -> micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Gemini listens as soon as it opens: its mic pulses until speech begins.
    // Not opened by the power button: that only shows it, and held again
    // over it, mutes or unmutes Live (PrismAssistantService).
    // Not over a kept draft (the owner was typing; what is heard would go
    // out on its own, the draft staying) unless "Sarah" asked for it, and
    // only with the microphone already allowed (no prompt on every open).
    // Opened by a hold on Pixel Buds (which chimed for the mic themselves):
    // if nothing is said, the overlay goes, as Gemini does on headphones.
    // After "Sarah" it stays, only the listening stops: the owner may not
    // have been heard, and taps the mic or says the word again.
    // After "Sarah" the dictation starts where the word ended, so what was
    // said while the overlay opened is heard too (wake/WakeWordService.kt).
    LaunchedEffect(Unit) {
        // Not while Live runs, or is about to: it has the microphone.
        if (!fromPower && callLine == null && live == null && LiveCall.asked == null && (text.isEmpty() || fromWake) && voice.permitted()) {
            startListening(if (fromBuds) ::close else null, chimed = fromBuds, from = wakeFrom.takeIf { fromWake })
        } else {
            // Not listening: the mic the press opened closes, what it heard unsent (PressMic.kt).
            PressMic.discard()
            // Listening would have: what is typed goes out at once too.
            if (fromPower) session.warm()
        }
    }

    // Open, it listens again when asked ("Sarah" said again, the buds
    // held), whatever is typed: the owner called it. Not
    // while it listens already, nor on a call (it would hear the call).
    // Live's notification tapped with the overlay open: Live's chat, full screen.
    LaunchedEffect(Unit) {
        expands.collect { if (!leaving && LiveCall.current != null && LiveCall.conversationId == session.conversationId) showFull(true) }
    }
    LaunchedEffect(Unit) {
        relistens.collect { r ->
            // Still writing down what was said: again once that went.
            if (voice.state == VoiceInput.State.Thinking) snapshotFlow { voice.active }.first { !it }
            if (leaving || live != null || voice.active || !voice.permitted()) return@collect
            AudioContext.now(context).voiceOff()?.let {
                sendError = it
                return@collect
            }
            sendError = null
            // The keyboard covers the mic, which shows that it listens.
            if (text.isEmpty()) keyboard?.hide()
            startListening(chimed = r.chimed, from = r.from)
        }
    }

    // Opened hands-free (the buds, the wake word): the assistant's answers
    // are read aloud as they come (Speaker.kt). Never when the power button
    // opened it; nor during a call (CallGuard.kt): it would sound into the call.
    if (handsFree && callLine == null && live == null) {
        val answers = remember(session) { session.transcript.spokenAnswers(running = false).keys.toMutableSet() }
        LaunchedEffect(session.transcript, session.running) {
            session.transcript.spokenAnswers(session.running).forEach { (id, answer) ->
                // What it waited for came by itself: written only.
                if (answers.add(id) && !session.unasked(id)) Speaker.enqueue(context, id, answer)
            }
        }
    }

    // Predictive back: the start of Gemini's way out. The whole window (the
    // card and chips, the halo and the glow, as one) follows the finger down,
    // [BackSlide] at most, nothing scaled or faded; on release Android's
    // slide takes it on down and away (AssistActivity.close), cancelled it
    // springs back. Moved as a view, outside Compose: what the halo goes
    // round is measured in the window and moves with it.
    val backSlide = with(LocalDensity.current) { BackSlide.toPx() }
    LaunchedEffect(view, backSlide) {
        val slide = backSlide
        snapshotFlow { progress() }.collect { view.translationY = slide * it }
    }
    PredictiveBackHandler(enabled = circleFrame == null) { progress ->
        try {
            progress.collect { back.snapTo(Decelerate.transform(it.progress)) }
            close()
        } catch (e: CancellationException) {
            resetDismissal()
            throw e
        }
    }
    // Full screen, Back takes the chat back into the card (HistoryChat, predictively).
    // With the + menu open, Back closes the menu first.
    BackHandler(enabled = menuOpen && circleFrame == null) { setAttachMenuOpen(false) }

    val corners = rememberScreenCorners()
    // The glow in Gemini's colours: the primary's energy colour round the
    // rim, the primary for the waves as they settle.
    val palette = geminiPalette()
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    // What the halo goes round: one component, the composer as a whole (the
    // card, and the panel and chips above it, as they are laid out frame by
    // frame, also as they morph), or the full-screen chat while that shows.
    var plate by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
    // What it will go round once a gesture has taken the chat back (the
    // composer behind the chat, where it will be), while the gesture shows it.
    var peekPlate by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
    var haloTick by remember { mutableLongStateOf(0L) }
    val haloRoundFrom = remember { arrayOfNulls<androidx.compose.ui.geometry.Rect>(1) }
    val haloRoundLast = remember { arrayOfNulls<androidx.compose.ui.geometry.Rect>(1) }
    // When it began, and for which state of [full] the halo last drew (it
    // starts the blend in the very frame [full] changes).
    val haloRoundStart = remember { LongArray(1) }
    val haloDrawnFull = remember { arrayOfNulls<Boolean>(1) }
    // How long that blend takes and on what curve: the full screen's, or
    // a chat's closing (with the margin and the room above the card).
    val haloRoundMs = remember { IntArray(1) { HALO_EASE_MS } }
    val haloRoundEase = remember { arrayOf<androidx.compose.animation.core.Easing>(EmphasizedEasing) }
    // Whether an answer shows, as composed (set below, read as the halo
    // draws in the same frame), and as the halo last drew.
    val haloAnswering = remember { BooleanArray(1) }
    val haloDrawnAnswering = remember { arrayOfNulls<Boolean>(1) }
    // Whether one of the overlay's fields has the focus, and whether the
    // keyboard came up for one (followed down to the end): the keyboard is
    // then the overlay's own, not the app's beneath it.
    var fieldFocused by remember { mutableStateOf(false) }
    val imeOurs = remember { BooleanArray(1) }
    LaunchedEffect(full) {
        val start = android.os.SystemClock.uptimeMillis()
        // Into the full screen, until the chat has grown past where the halo was.
        val ms = if (full) FULL_MS else HALO_EASE_MS
        while (android.os.SystemClock.uptimeMillis() - start < ms + 32) withFrameMillis { haloTick = it }
        haloRoundFrom[0] = null
        haloTick = 0L
    }
    Box(
        Modifier
            .fillMaxSize()
            .onFocusChanged { fieldFocused = it.hasFocus }
            .drawWithCache {
                val glow = if (reducedMotion) null else edgeGlow()
                // Gemini stacks two halos round its card: the page's and the background's.
                val halos = listOfNotNull(haloScrim(), haloScrim())
                // Gemini rounds the rim as the display's top left corner, 12 px more (cehb).
                val radius = corners.topLeft + 12f
                onDrawWithContent {
                    val t = clock.value
                    // Gemini fades its scrim in linearly over 450 ms.
                    val shown = phase(t, 0f, 450f)
                    // Gemini's layers, back to front: the background page's halo,
                    // the glow, the input page's halo, then the card and chips.
                    // Round the composer: the card, and the panel and chips above it.
                    haloTick
                    // Taken back by a gesture, the chat shows the composer
                    // behind it (an answer above the card): the halo goes round
                    // both, so nothing behind the answer lightens before the
                    // card takes over.
                    val behind = peekPlate
                    val live = if (full && peeking && !plate.isEmpty && !behind.isEmpty) {
                        androidx.compose.ui.geometry.Rect(
                            minOf(plate.left, behind.left), minOf(plate.top, behind.top),
                            maxOf(plate.right, behind.right), maxOf(plate.bottom, behind.bottom),
                        )
                    } else plate
                    // Into or out of the full screen, what the halo goes round
                    // changes hands (the chat, the card): blended, not swapped.
                    if (haloDrawnFull[0] != full) {
                        if (haloDrawnFull[0] != null) {
                            haloRoundFrom[0] = haloRoundLast[0]
                            haloRoundStart[0] = android.os.SystemClock.uptimeMillis()
                            haloRoundMs[0] = HALO_EASE_MS
                            haloRoundEase[0] = EmphasizedEasing
                        }
                        haloDrawnFull[0] = full
                    }
                    // A chat closing: from round the composer as a whole back
                    // to round the card, as the panel sinks and the room above
                    // closes, on the margin's time and curve (it went at once).
                    val answeringNow = haloAnswering[0]
                    if (haloDrawnAnswering[0] != answeringNow) {
                        if (haloDrawnAnswering[0] == true && !full && !reducedMotion) {
                            haloRoundFrom[0] = haloRoundLast[0]
                            haloRoundStart[0] = android.os.SystemClock.uptimeMillis()
                            haloRoundMs[0] = CLOSE_MS
                            haloRoundEase[0] = MarginEasing
                        }
                        haloDrawnAnswering[0] = answeringNow
                    }
                    val roundFrom = haloRoundFrom[0]
                    // Into the full screen the chat grows from the card over all
                    // the halo was round (the panel too, dragged up with the
                    // card, drops back behind it): the halo stays round that
                    // until the chat is past it, never shrinking on the way.
                    val round = when {
                        roundFrom == null || live.isEmpty -> live
                        full -> androidx.compose.ui.geometry.Rect(
                            minOf(roundFrom.left, live.left), minOf(roundFrom.top, live.top),
                            maxOf(roundFrom.right, live.right), maxOf(roundFrom.bottom, live.bottom),
                        )
                        else -> androidx.compose.ui.geometry.lerp(
                            roundFrom, live,
                            haloRoundEase[0].transform(((android.os.SystemClock.uptimeMillis() - haloRoundStart[0]) / haloRoundMs[0].toFloat()).coerceIn(0f, 1f)),
                        )
                    }
                    if (!round.isEmpty) haloRoundLast[0] = round
                    fun halo(h: HaloScrim) = drawIntoCanvas { c ->
                        h.draw(
                            c.nativeCanvas, size.width, size.height, round.left, round.top, round.right, round.bottom,
                            PlateRadius.toPx(), density, dark, shown,
                        )
                    }
                    if (halos.isEmpty()) drawVeil(t, 1f)
                    else if (!plate.isEmpty) halo(halos[0])
                    val fade = glowFade(t)
                    // Twice: on the phone Gemini's glow is composited twice
                    // over. The owner's recording shows its rim at 0.88,
                    // 0.58 and 0.50 coverage 1, 4 and 10 px in, the shader's
                    // 0.65, 0.35 and 0.29 laid on itself (once, as Prism drew
                    // it, the rim and waves came out at two thirds).
                    if (glow != null && fade > 0f) drawIntoCanvas {
                        repeat(2) { _ -> glow.draw(it.nativeCanvas, size.width, size.height, t / GLOW_MS, fade, radius, palette) }
                    }
                    if (halos.size > 1 && !plate.isEmpty) halo(halos[1])
                    drawContent()
                }
            },
    ) {
        Box(
            Modifier
                .matchParentSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = "Close Prism",
                    // A tap beside the + menu closes the menu, not the overlay.
                    onClick = { if (menuOpen) setAttachMenuOpen(false) else close() },
                ),
        )
        val chatting = !session.transcript.isEmpty || session.running
        // Gemini's card spans the screen while an answer shows (its response
        // page, 16 dp from the sides) or the keyboard is up, and sits back in
        // its margins otherwise.
        val answering = chatting
        haloAnswering[0] = answering
        // The halo's blend as a chat closes (above) wants a frame each frame.
        val haloWasAnswering = remember { BooleanArray(1) }
        LaunchedEffect(answering) {
            val closed = haloWasAnswering[0] && !answering
            haloWasAnswering[0] = answering
            if (!closed || full || reducedMotion) return@LaunchedEffect
            val start = android.os.SystemClock.uptimeMillis()
            while (android.os.SystemClock.uptimeMillis() - start < CLOSE_MS + 32) withFrameMillis { haloTick = it }
            haloRoundFrom[0] = null
            haloTick = 0L
        }
        val side = sideMargin(LocalConfiguration.current.screenWidthDp)
        val box = wideBox(LocalConfiguration.current.screenWidthDp)
        val marginSpec: FiniteAnimationSpec<androidx.compose.ui.unit.Dp> =
            if (reducedMotion) snap() else tween(CLOSE_MS, easing = MarginEasing)
        // How far the keyboard is up (0..1), frame by frame with its own
        // animation: the card widens as it rises and narrows as it goes.
        val density = LocalDensity.current
        // Only the overlay's own keyboard, up for one of its fields. Opened
        // over an app with its keyboard up, the window has that keyboard's
        // insets until it goes (a frame, or more while that app lets it go):
        // Gemini lays nothing out round it, its card at the bottom in its
        // margins from the first frame, and nor does this (it had the card
        // spanning the screen above that keyboard, then jump down and in).
        // (Not state: the insets recompose this every frame they move.)
        val imeAny = WindowInsets.ime.getBottom(density)
        if (fieldFocused && imeAny > 0) imeOurs[0] = true else if (imeAny == 0) imeOurs[0] = false
        val ownIme = fieldFocused || imeOurs[0]
        val imeNow = if (ownIme) imeAny else 0
        val imeFull = if (!ownIme) 0 else maxOf(WindowInsets.imeAnimationSource.getBottom(density), WindowInsets.imeAnimationTarget.getBottom(density))
        val keyboardIn = if (reducedMotion || imeFull <= 0) (if (imeNow > 0) 1f else 0f) else (imeNow.toFloat() / imeFull).coerceIn(0f, 1f)
        // The + menu's camera takes the card's wide state too, as the
        // keyboard does: its preview then fills as much of the screen's
        // width as the card can (AssistCamera.kt).
        val cameraWide by androidx.compose.animation.core.animateFloatAsState(
            if (cameraOpening != null && menuOpen) 1f else 0f,
            if (reducedMotion) snap() else tween(300, easing = Decelerate),
            label = "cameraWide",
        )
        val keyboardUp = maxOf(keyboardIn, cameraWide)
        val restMargin by androidx.compose.animation.core.animateDpAsState(
            // Not for the attach menu: it takes the card's width.
            if (answering) AnswerMargin else side,
            marginSpec,
            label = "margin",
        )
        val margin = androidx.compose.ui.unit.lerp(restMargin, if (answering) AnswerMargin else WideMargin, keyboardUp)
        // Where the margin is going: what is above the card is laid out there
        // at once (the shared panel and chips morph to where they end up;
        // only the card follows the margin).
        val targetMargin = androidx.compose.ui.unit.lerp(if (answering) AnswerMargin else side, if (answering) AnswerMargin else WideMargin, keyboardUp)
        // With an answer the panel spans the screen, and the card too while
        // it has something in it (or the keyboard is up); empty, it sits back
        // in Gemini's margins.
        val empty = text.isEmpty() && attached.isEmpty()
        val restInset by androidx.compose.animation.core.animateDpAsState(
            if (answering && empty) (side - AnswerMargin).coerceAtLeast(0.dp) else 0.dp,
            marginSpec,
            label = "cardInset",
        )
        val cardInset = restInset * (1f - keyboardUp)
        // What went wrong, as Gemini's snackbar: above the answer panel while
        // one shows, else above the card.
        val error = sendError ?: voice.error
        fun dismissError() {
            sendError = null
            voice.clearError()
        }
        /** The card, in the overlay (Gemini's plate) and at the bottom of the full-screen chat (Gemini's app's field, [flat]). */
        @Composable
        fun InputCard(
            cardModifier: Modifier, expand: (() -> Unit)?, selectors: @Composable () -> Unit, modifier: Modifier, flat: Boolean, showError: Boolean,
            plateModifier: Modifier = Modifier, contentModifier: Modifier = Modifier, parts: ComposerParts = ComposerParts.None,
            /** Only there for what is above it (behind the full-screen chat): unseen, it neither takes nor gives anything. */
            ghost: Boolean = false,
        ) = AssistComposer(
            text = text,
            onText = { text = it; sendError = null },
            canSend = reading == 0,
            sending = sending || session.running,
            onSend = { send() },
            onStop = if (session.running) session::stop else null,
            animate = !reducedMotion,
            flat = flat,
            error = if (showError) error else null,
            onDismissError = ::dismissError,
            placeholder = "Ask Prism",
            voice = voice,
            onMic = ::listen,
            onLive = if (!ghost && session.canStartLive && !sending) ({ goLive() }) else null,
            live = live.takeUnless { ghost },
            liveStarting = liveStarting && !ghost,
            attachments = attached,
            // The outgoing row keeps its offset while the visible row measures the new scroll range.
            attachmentScroll = if (ghost || flat != full) remember { ScrollState(attachmentScroll.value) } else attachmentScroll,
            onRemove = {
                it.remove()
                attached.remove(it)
            },
            attach = if (!ghost) attachActions else null,
            menuOpen = menuOpen,
            cameraCaptureDismissed = cameraCaptureDismissed,
            onMenu = ::setAttachMenuOpen,
            // The halo goes round the card alone, as Gemini's (its input
            // page's halo tracks the plate, ccrj: INVOCATION, not the chips
            // above it); round the composer as a whole while an answer shows;
            // and round the full-screen chat while that does: one writer at a
            // time.
            onCard = { if (!flat && !ghost && !full && !answering) plate = it else if (ghost && !answering) peekPlate = it },
            onBounds = { if (!flat && !ghost && !full && answering) plate = it else if (ghost && answering) peekPlate = it },
            plateModifier = plateModifier,
            contentModifier = contentModifier,
            parts = parts,
            onExpand = expand,
            expanded = full,
            cardModifier = cardModifier,
            cardInset = if (flat && box == null) 0.dp else cardInset,
            focusOnStart = focusCard && !ghost && live == null,
            // Back from the full screen, the card is there already: no entrance.
            settled = flat || returned,
            selectors = selectors,
            modifier = modifier,
        )
        // The chat in the panel, as it is now; a panel that leaves keeps what
        // it showed (New chat empties the session before it has gone).
        val shownChat = if (chatting) ShownChat(session.conversationId, session.transcript, session.running, session, session.waiting, session.busy, session.working) else null
        val above = Above(shownChat, null)
        val strip: @Composable () -> Unit = {
            at.quickme.prism.assistant.RecentChatsStrip(
                chats = stripChats,
                shown = session.conversationId.takeIf { !session.transcript.isEmpty },
                // The chat shown, tapped again, closes: the field then starts a new one.
                onOpen = { id -> if (id == session.conversationId && !session.transcript.isEmpty) newChat() else openChat(id) },
                onHide = { id ->
                    at.quickme.prism.assistant.ChatUse.hide(context, id)
                    if (id == session.conversationId) newChat()
                },
            )
        }
        val selectors: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {
            // The recent chats sit between the panel and the card, where they
            // stay while the panel above changes: a chat that opens rises out
            // of the composer and sinks back into it when it closes (its chip
            // tapped again), and from one chat to another the panel stays,
            // takes the next one's size and the chats cross-fade in it.
            val stripShown = above.chat != null || stripChats.isNotEmpty()
            val chatSwitch = androidx.compose.animation.core.updateTransition(above, label = "chat")
            // From one chat to another, one panel: its background is drawn here,
            // under the chats, as it takes the next one's size, and the chats
            // cross-fade in it (their own backgrounds hidden meanwhile).
            val switching = !reducedMotion && chatSwitch.currentState.chat != null &&
                chatSwitch.targetState.chat != null && chatSwitch.currentState.chat?.id != chatSwitch.targetState.chat?.id
            // Weighted (fill = false) so the recent-chat strip below is measured
            // first and always stays visible even when a long transcript fills
            // the available height above the keyboard.
            SharedTransitionLayout(Modifier.fillMaxWidth().weight(1f, fill = false)) { Box(Modifier.fillMaxWidth()) {
                if (switching) Box(
                    Modifier.matchParentSize().padding(bottom = 8.dp)
                        .geminiChip(if (dark) Color.Black else Color.White, geminiPalette(), dark, SwitchPanelRadius),
                )
                chatSwitch.AnimatedContent(
                    modifier = if (switching) Modifier.graphicsLayer { shape = androidx.compose.foundation.shape.RoundedCornerShape(SwitchPanelRadius); clip = true } else Modifier,
                    contentKey = { it.chat?.id },
                    contentAlignment = Alignment.BottomCenter,
                    transitionSpec = {
                        val from = initialState.chat?.id
                        val to = targetState.chat?.id
                        val sideways = !reducedMotion && from != null && from != to
                        val opens = !reducedMotion && from == null && to != null
                        if (opens) {
                            // Out of the composer (the panel's [risen], below), past
                            // the chips, the room above the chips opening ahead of it.
                            (EnterTransition.None togetherWith ExitTransition.None) using
                                androidx.compose.animation.SizeTransform(clip = false) { _, _ -> spring(0.9f, 700f) }
                        } else if (!sideways) {
                            (EnterTransition.None togetherWith ExitTransition.None).using(
                                androidx.compose.animation.SizeTransform(clip = false) { _, _ ->
                                    if (reducedMotion) snap() else tween(MORPH_MS, easing = EmphasizedEasing)
                                },
                            )
                        } else if (to == null) {
                            // Closed: the opening backwards (the panel's [risen]
                            // back to 0). The room above closes in step with the
                            // margin (same time and curve), so the panel goes down
                            // and the chips out to Gemini's margins together, not
                            // one then the other.
                            (EnterTransition.None togetherWith ExitTransition.KeepUntilTransitionsFinished) using
                                androidx.compose.animation.SizeTransform(clip = false) { _, _ -> tween(CLOSE_MS, easing = MarginEasing) }
                        } else {
                            // From one chat to another: the chats cross-fade in one
                            // panel that takes the next one's size (above).
                            fadeIn(tween(SWITCH_FADE_MS, SWITCH_FADE_MS / 4, LinearEasing)) togetherWith
                                fadeOut(tween(SWITCH_FADE_MS * 3 / 4, 0, LinearEasing)) using
                                androidx.compose.animation.SizeTransform(clip = true) { _, _ -> PanelResize }
                        }
                    },
                ) { state ->
                    // A chat opening rises out of the composer, and closing goes
                    // back the same way: one spring from 0 (in the composer) to 1
                    // (in place) and back, moving it, growing it from its bottom
                    // edge and fading it in late (out early).
                    val risesOrSinks = !reducedMotion && (chatSwitch.currentState.chat == null) != (chatSwitch.targetState.chat == null)
                    val risen by transition.animateFloat(transitionSpec = { spring(0.8f, 320f) }, label = "risen") {
                        if (it == androidx.compose.animation.EnterExitState.Visible || !risesOrSinks) 1f else 0f
                    }
                    val rise = Modifier.graphicsLayer {
                        val p = risen
                        if (p < 1f) {
                            val q = p.coerceIn(0f, 1f)
                            alpha = q * q * q * q
                            translationY = (1f - q) * size.height / 3f
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1f)
                            scaleX = 0.9f + 0.1f * q
                            scaleY = scaleX
                        }
                    }
                    val panelMorph = if (!switching) at.quickme.prism.assistant.Morph.None
                    else at.quickme.prism.assistant.Morph(background = Modifier.graphicsLayer { alpha = 0f })
                    val shown = state.chat
                    // What is shown now (or arrives), not what goes.
                    val now = shown?.id == above.chat?.id
                    // What has no counterpart fades: in late, out early.
                    val rest = if (reducedMotion) Modifier else Modifier.animateEnterExit(
                        fadeIn(tween(MORPH_MS / 2, MORPH_MS / 2, LinearEasing)), fadeOut(tween(MORPH_MS / 3, 0, LinearEasing)),
                    )
                    val lastChat = state.last
                    if (shown != null) {
                        AssistantTranscript(
                            transcript = shown.transcript,
                            running = shown.running,
                            waiting = shown.waiting,
                            busy = shown.busy,
                            reveals = shown.session.reveals,
                            working = shown.working,
                            statuses = if (now) statuses else emptyList(),
                            watches = shown.session.waits,
                            onStopWatch = shown.session::stopWait,
                            onNew = ::newChat,
                            onAction = act,
                            lastChat = lastChat?.second,
                            onLastChat = { lastChat?.let { openChat(it.first) } },
                            controls = {},
                            banner = { if (now) ErrorSnackbar(error, ::dismissError, Modifier.padding(bottom = 12.dp)) },
                            newChatModifier = rest,
                            panelMorph = panelMorph,
                            host = shown.session.surfaces,
                            // A chat going keeps the width it had (not the next margin's).
                            modifier = Modifier.fillMaxWidth().keepWidth(transition.targetState == androidx.compose.animation.EnterExitState.PostExit).then(rise).chipEnter(0),
                        )
                    } else {
                        // No chat to show them in yet: the threads that go on, above the composer.
                        Box(Modifier.fillMaxWidth()) {
                            if (!locked) at.quickme.prism.assistant.ThreadStatusPanel(statuses, Modifier.chipEnter(0))
                        }
                    }
                }
            } }
            // What is above the card is laid out at the margin it is going to;
            // the chips follow the card's margin as it moves instead, so they
            // slide to the new one (wider with a chat, back in Gemini's
            // margins without).
            // The chips sit close under the panel (4 dp) and further from the
            // card (16 dp): they belong to the chat above, not the composer.
            if (stripShown) Box(Modifier.fillMaxWidth().offset(y = (-4).dp).padding(bottom = 8.dp).atMargin(targetMargin - margin).chipEnter(0)) { strip() }
        }
        val transition: FiniteAnimationSpec<androidx.compose.ui.geometry.Rect> =
            if (reducedMotion) snap() else tween(FULL_MS, easing = EmphasizedEasing)
        val chatShape = androidx.compose.foundation.shape.RoundedCornerShape(CardRadius)
        CompositionLocalProvider(LocalOverlayAge provides { clock.value }, LocalLiveVideo provides toggleLiveVideo) { Box(
            Modifier.fillMaxSize(),
        ) {
            liveVideo?.let { video ->
                // Always drawn while on: see-through until its first frame.
                key(video) {
                    at.quickme.prism.assistant.LiveCameraPreview(
                        video, mirror = live.frontCamera,
                        Modifier.fillMaxSize(),
                        onShowing = { if (live.rtc === video && live.videoOn) framed = video },
                    )
                }
            }
            SharedTransitionLayout(Modifier.fillMaxSize()) {
            // The card and the full-screen chat are one element (shared
            // bounds): up, the card grows to fill the screen, its contents
            // giving way to the chat's; down, the whole chat shrinks into the
            // card (scaled, its bottom, where its field is, on the card's)
            // and gives way to the card late, as the answer panel and the
            // chips come back. Whatever the card's width at either end.
            // Nothing else fades as a whole: each end brings its own.
            AnimatedContent(
                targetState = full,
                transitionSpec = { EnterTransition.None togetherWith ExitTransition.None },
                label = "full",
            ) { fullScreen ->
                fun fade(ms: Int, delay: Int) = if (reducedMotion) EnterTransition.None else fadeIn(tween(ms, delay, LinearEasing))
                fun out(ms: Int, delay: Int) = if (reducedMotion) ExitTransition.None else fadeOut(tween(ms, delay, LinearEasing))
                // Whole to the end of the transition.
                val stay = if (reducedMotion) ExitTransition.None else fadeOut(tween(FULL_MS), targetAlpha = 1f)
                // One container, the card's and the chat's: its bounds go from
                // one to the other, the end that arrives on top with its
                // background fading in over the other's, which stays beneath it
                // whole; only what is in them crossfades. The handle is one
                // element too: from the card's top to the screen's and back.
                val container = Modifier.sharedBounds(
                    rememberSharedContentState(FullChatKey),
                    this@AnimatedContent,
                    enter = EnterTransition.None,
                    exit = stay,
                    boundsTransform = { _, _ -> transition },
                    resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
                    // The chat is drawn over the card both ways: growing, it
                    // covers the card as it comes; shrinking, its background
                    // fades over the whole way into the card's plate beneath.
                    zIndexInOverlay = if (fullScreen) 1f else 0f,
                    clipInOverlayDuringTransition = OverlayClip(chatShape),
                )
                val background = Modifier.animateEnterExit(
                    fade(FULL_MS * 2 / 5, 0),
                    if (!fullScreen || reducedMotion) stay else fadeOut(tween(FULL_MS, easing = Accelerate)),
                )
                val content = Modifier.animateEnterExit(fade(FULL_MS * 2 / 5, FULL_MS * 3 / 5), out(FULL_MS / 5, 0))
                // The full-screen field's own plate (Gemini's app's flat
                // field) comes with the expansion, from larger down to its
                // size in step with the chat growing (the same timing and
                // easing), fading in over its first part; going back to the
                // card it grows again as it fades out.
                val fieldPlate = Modifier.animateEnterExit(
                    if (reducedMotion) EnterTransition.None
                    else scaleIn(tween(FULL_MS, 0, EmphasizedEasing), initialScale = 1.2f) +
                        fadeIn(tween(FULL_MS * 2 / 5, 0, LinearEasing)),
                    if (reducedMotion) ExitTransition.None
                    else scaleOut(tween(FULL_MS * 2 / 5, 0, EmphasizedEasing), targetScale = 1.2f) +
                        fadeOut(tween(FULL_MS * 2 / 5, 0, LinearEasing)),
                )
                // The handle, the +, the text and the buttons are one element
                // each too: from the card to the chat's field (the handle to
                // the chat's top) and back, above the containers.
                @Composable
                fun part(key: String) = Modifier.sharedElement(
                    rememberSharedContentState(key),
                    this@AnimatedContent,
                    boundsTransform = { _, _ -> transition },
                    zIndexInOverlay = 2f,
                )
                val parts = ComposerParts(
                    handle = part(HandleKey),
                    plus = part("prism-plus"),
                    field = part("prism-field"),
                    mic = part("prism-mic"),
                    send = part("prism-send"),
                    attachments = part("prism-attachments"),
                    live = part("prism-live"),
                    camera = part("prism-camera"),
                )
                // The panel and the chips leave as the card grows and come back
                // as the chat has shrunk; already there when the gesture that
                // took it back showed them. Going, they go up with the card;
                // coming back, they are where they rest all the while (not on
                // the card as it shrinks): behind the chat, never above it,
                // also when the chat goes back before they had gone.
                val leaving = this@AnimatedContent.transition.targetState == androidx.compose.animation.EnterExitState.PostExit
                val others = Modifier.animateEnterExit(
                    if (revealed) EnterTransition.None else fade(FULL_MS * 2 / 5, FULL_MS * 3 / 5), out(FULL_MS / 4, 0),
                )
                @Composable
                fun card(ghost: Boolean) = InputCard(
                    cardModifier = if (ghost) Modifier.graphicsLayer { alpha = 0f } else container,
                    plateModifier = if (ghost) Modifier else background,
                    contentModifier = if (ghost) Modifier else content,
                    parts = if (ghost) ComposerParts.None else parts,
                    expand = if (ghost) null else ({ showFull(true) }),
                    selectors = {
                        Column(
                            (if (ghost) Modifier else if (leaving) others else others.placedAtRest(this@SharedTransitionLayout)).fillMaxWidth().atMargin(margin - targetMargin)
                                .then(if (ghost) Modifier else cameraFade),
                        ) { selectors() }
                    },
                    flat = false,
                    showError = !ghost && (!chatting || sendError != null),
                    ghost = ghost,
                    modifier = Modifier
                        .fillMaxSize()
                        .wrapContentSize(if (box != null) Alignment.BottomEnd else Alignment.BottomCenter)
                        .windowInsetsPadding(
                            WindowInsets.navigationBars
                                .union(if (ownIme) WindowInsets.ime else WindowInsets(0, 0, 0, 0))
                                .union(WindowInsets.statusBars)
                                .union(WindowInsets.cutoutSides),
                        )
                        // A wide window: in Gemini's box at the bottom end.
                        .then(if (box != null) Modifier.widthIn(max = box) else Modifier)
                        .padding(top = 8.dp)
                        // Gemini's card: 40 dp from the sides (less on a narrow phone), 8 dp from the bottom, at most 696 dp wide.
                        .padding(horizontal = margin)
                        .padding(bottom = 8.dp)
                        .widthIn(max = 696.dp)
                        .fillMaxWidth()

                )
                if (!fullScreen) card(ghost = false)
                else Box(Modifier.fillMaxSize()) {
                    // Taken back by a gesture, the chat shows what is above
                    // the card behind it (where it will be).
                    if (peeking && full) card(ghost = true)
                    HistoryChat(
                        transcript = session.transcript,
                        conversationId = session.conversationId,
                        running = session.running,
                        waiting = session.waiting,
                        busy = session.busy,
                        reveals = session.reveals,
                        working = session.working,
                        loading = false,
                        error = null,
                        configured = true,
                        canSend = true,
                        text = text,
                        onText = { text = it; sendError = null },
                        onSend = { send() },
                        onAction = act,
                        onNew = ::newChat,
                        onBack = { showFull(false) },
                        chats = { close ->
                            at.quickme.prism.assistant.ChatsDrawer(
                                current = session.conversationId,
                                onOpen = { id -> close(); openChat(id) },
                                onNew = { close(); newChat() },
                                newEnabled = !session.running,
                            )
                        },
                        onCollapse = { showFull(false) },
                        collapseOnBack = !menuOpen && live == null,
                        // The camera's picture fills the screen: no handle to pull it down by.
                        pullDown = live?.videoOn != true,
                        statuses = statuses,
                        watches = session.waits,
                        onStopWatch = session::stopWait,
                        composer = {
                            // In a wide window it stays where the card was, in its box.
                            InputCard(Modifier, null, {},
                                Modifier.widthIn(max = if (box != null) box - FullFieldMargin * 2 else androidx.compose.ui.unit.Dp.Unspecified)
                                    .atMargin(FullFieldMargin - margin).fillMaxWidth().widthIn(max = 696.dp),
                                flat = true, showError = true, plateModifier = fieldPlate, parts = parts)
                        },
                        composerAtEnd = box != null,
                        modifier = container,
                        backgroundModifier = background.then(cameraFade),
                        contentModifier = content.then(cameraFade),
                        handleModifier = parts.handle,
                        host = session.surfaces,
                        onPeek = { peeking = it },
                        // The halo follows the chat as a gesture takes it back.
                        onBounds = { if (full) plate = it },
                    )
                }
            }
        } } }
        circleFrame?.let { frame ->
            CircleToAttach(
                frame = frame,
                reducedMotion = reducedMotion,
                onAttach = { cropped ->
                    circleFrame = null
                    reading++
                    scope.launch {
                        try {
                            attach(listOf(AttachmentReader.screenshot(cropped)))
                        } finally {
                            cropped.recycle()
                            reading--
                        }
                    }
                },
                onDismiss = { circleFrame = null },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** Without assistant_api_key: what the overlay does instead. */
@Composable
private fun NotSetUp(modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Text(
        "The assistant isn't set up on this phone (no assistant_api_key): requests start a T3 agent.",
        style = MaterialTheme.typography.bodySmall,
        color = colors.onSurfaceVariant,
        modifier = modifier
            .background(colors.surfaceContainerHigh.copy(alpha = 0.92f), androidx.compose.foundation.shape.RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

/** A light indigo veil, heavier at the bottom where the composer sits. */
private fun DrawScope.drawVeil(t: Float, gone: Float) {
    val a = Decelerate.transform(phase(t, 0f, 300f)) * gone
    if (a <= 0f) return
    drawRect(Night.copy(alpha = 0.16f * a))
    val top = size.height * 0.6f
    drawRect(
        Brush.verticalGradient(0f to Color.Transparent, 1f to Night.copy(alpha = 0.5f * a), startY = top, endY = size.height),
        topLeft = Offset(0f, top),
    )
}

/**
 * A request as sent, to send it again with the same [id]: [target] is the
 * agent's ID for a follow-up; [attachments] what the owner attached.
 */
/** What the overlay keeps on this phone: the draft. */
internal class AssistMemory(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("assistant", Context.MODE_PRIVATE)

    /** The draft's text; earlier versions kept it in a JSON object with the chips' picks. */
    fun draft(): String = try {
        JSONObject(prefs.getString(DRAFT, null) ?: return "").optString("text")
    } catch (_: org.json.JSONException) {
        ""
    }

    fun saveDraft(text: String) {
        prefs.edit().putString(DRAFT, JSONObject().put("text", text).toString()).apply()
    }

    fun clearDraft() {
        prefs.edit().remove(DRAFT).apply()
    }

    companion object {
        private const val DRAFT = "draft"
    }
}

/** The card's margin while it spans the screen. */
private val WideMargin = 8.dp

/** The full-screen chat's field from the sides (AssistHistory.kt: Gemini's app's 16 dp). */
private val FullFieldMargin = 16.dp

/** The field's hint ("Ask Prism"): onSurfaceVariant, a little fainter. */
private const val HintAlpha = 0.8f

/** What is in the field as Live comes and goes: Gemini's plate fade (250 ms ease-in-out). */
private val LiveFade = tween<Float>(250, easing = CubicBezierEasing(0.42f, 0f, 0.58f, 1f))

/** Live's camera button's place beside the + (an IconButton's 48 dp). */
private val LiveCameraWidth = 48.dp

/**
 * A button's place that only Live's field has. [placed]: laid out at once
 * (the button fades in there). Otherwise it fades out, and takes no room:
 * drawn where it was, [x] from the first of them.
 */
@Composable
private fun LivePlace(placed: Boolean, x: androidx.compose.ui.unit.Dp, content: @Composable () -> Unit) =
    Layout(content = content) { measurables, _ ->
        val button = measurables[0].measure(Constraints())
        layout(if (placed) button.width else 0, button.height) { button.placeRelative(if (placed) 0 else x.roundToPx(), 0) }
    }

/** How long after the field appears Live's look is drawn once ahead (its shaders) and WebRTC loads. */
private const val LIVE_WARM_DELAY_MS = 1_000L

/** Turns GPT-Live's camera on or off, asking for the camera first if need be. */
internal val LocalLiveVideo = androidx.compose.runtime.staticCompositionLocalOf<(LiveConversation) -> Unit> { { it.toggleVideo() } }

/** The card's and the panel's margin while an answer shows: Gemini's response page (floaty_popup_horizontal_margin). */
private val AnswerMargin = 16.dp

/** The card's growing into the full-screen chat and back (ms), on M3's emphasized curve. */
private const val FULL_MS = 500

/** The halo's part round the panel coming or going (ms). */
private const val HALO_EASE_MS = 300

/** The card's margin as it moves, and a chat's closing in step with it (the room above, the halo). */
private const val CLOSE_MS = 350
private val MarginEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)


/**
 * Laid out [extra] wider at each side than it is given (centred): at the
 * margin the card is going to, while the card's own still animates.
 */
private fun Modifier.atMargin(extra: androidx.compose.ui.unit.Dp): Modifier = layout { measurable, constraints ->
    val more = (2 * extra.roundToPx()).coerceAtLeast(-constraints.maxWidth)
    if (!constraints.hasBoundedWidth || more == 0) {
        val p = measurable.measure(constraints)
        return@layout layout(p.width, p.height) { p.place(0, 0) }
    }
    val w = (constraints.maxWidth + more).coerceAtLeast(0)
    val p = measurable.measure(constraints.copy(minWidth = w, maxWidth = w))
    layout(constraints.maxWidth, p.height) { p.place(-more / 2, 0) }
}

/**
 * While [hold], laid out at the width it last had otherwise (centred, as
 * much wider or narrower than it is given): what goes keeps its width.
 */
@Composable
private fun Modifier.keepWidth(hold: Boolean): Modifier {
    val last = remember { intArrayOf(0) }
    return layout { measurable, constraints ->
        val held = last[0]
        if (!hold || held == 0 || !constraints.hasBoundedWidth) {
            val p = measurable.measure(constraints)
            if (!hold) last[0] = p.width
            return@layout layout(p.width, p.height) { p.place(0, 0) }
        }
        val p = measurable.measure(constraints.copy(minWidth = held, maxWidth = held))
        val w = constraints.maxWidth
        layout(w, p.height) { p.place((w - held) / 2, 0) }
    }
}

/** A chat's panel and its chip morphing into each other (ms). */
private const val MORPH_MS = 450

/** The chat the overlay's panel shows: [transcript] and [running] as they were last, of [session]. */
private data class ShownChat(
    val id: String, val transcript: at.quickme.prism.assistant.core.Transcript, val running: Boolean, val session: AssistantSession,
    /** What the owner sent and the transcript doesn't have yet, and whether a turn is at work (AssistantSession). */
    val waiting: List<at.quickme.prism.assistant.core.Entry.User>, val busy: Boolean,
    /** Whether a turn, or Live, is at work for the owner. */
    val working: Boolean,
)

/** What is above the card: the chat in the panel, if any, and the last chat offered as a chip (its ID and title), if any. */
private data class Above(val chat: ShownChat?, val last: Pair<String, String>?)

/**
 * The composer's parts that the card and the full-screen chat's field share
 * (each one element in the transition between them): the handle (the
 * card's; the chat's is at its top), the +, the text, the mic, send and
 * Live's slot.
 */
internal class ComposerParts(
    val handle: Modifier = Modifier,
    val plus: Modifier = Modifier,
    val field: Modifier = Modifier,
    val mic: Modifier = Modifier,
    val send: Modifier = Modifier,
    val attachments: Modifier = Modifier,
    /** Live's slot: its button, or × (end Live) while it runs. */
    val live: Modifier = Modifier,
    /** Live's camera button (and, while the camera is on, which camera), beside the +. */
    val camera: Modifier = Modifier,
) {
    companion object {
        val None = ComposerParts()
    }
}

/**
 * Placed where the layout ends up in [scope] (its bottom there), measured as
 * it is now: its own size still animates, where it is does not follow what
 * it is laid out on as that moves.
 */
private fun Modifier.placedAtRest(scope: androidx.compose.ui.layout.LookaheadScope): Modifier = with(scope) {
    approachLayout(
        isMeasurementApproachInProgress = { true },
        isPlacementApproachInProgress = { true },
    ) { measurable, constraints ->
        val p = measurable.measure(constraints)
        layout(p.width, p.height) {
            val c = coordinates
            if (c == null) p.place(0, 0) else {
                val target = lookaheadScopeCoordinates.localLookaheadPositionOf(c)
                val current = lookaheadScopeCoordinates.localPositionOf(c, Offset.Zero)
                p.place((target.x - current.x).roundToInt(), (target.y - current.y).roundToInt() + lookaheadSize.height - p.height)
            }
        }
    }
}

/** The card's handle and the full-screen chat's are one element under this key. */
private const val HandleKey = "prism-handle"

/** The card and the full-screen chat share their bounds under this key. */
private const val FullChatKey = "prism-chat"
/** Floating selectors and the text field move together above the keyboard. */
@Composable
internal fun AssistComposer(
    text: String,
    onText: (String) -> Unit,
    canSend: Boolean,
    sending: Boolean,
    onSend: () -> Unit,
    animate: Boolean,
    /** While [sending]: stops the turn that is running (send's place shows stop); without it, the progress shows. */
    onStop: (() -> Unit)? = null,
    /** The full-screen chat's field: flat (no glow, no handle), the card's size and width; else Gemini's overlay plate. */
    flat: Boolean = false,
    /** Shown above the card as Gemini's snackbar until [onDismissError]. */
    error: String? = null,
    onDismissError: () -> Unit = {},
    placeholder: String = "Ask Prism",
    voice: VoiceInput? = null,
    onMic: (() -> Unit)? = null,
    onLive: (() -> Unit)? = null,
    live: LiveConversation? = null,
    /** Live was asked for and is on its way (unlock, permission, the call starting): the field looks Live already. */
    liveStarting: Boolean = false,
    /** What is attached, shown at the top of the card. */
    attachments: List<Attached> = emptyList(),
    attachmentScroll: ScrollState? = null,
    onRemove: (Attached) -> Unit = {},
    /** The + menu's actions; without them the + is off. */
    attach: AttachActions? = null,
    menuOpen: Boolean = false,
    cameraCaptureDismissed: Boolean = false,
    onMenu: (Boolean) -> Unit = {},
    onCard: (androidx.compose.ui.geometry.Rect) -> Unit = {},
    /** The card dragged up past [ExpandDrag] (or flung up); without it the card doesn't drag. */
    onExpand: (() -> Unit)? = null,
    /** On the card itself, first: the overlay's shared bounds with the full-screen chat. */
    cardModifier: Modifier = Modifier,
    /** How far the card is dragged up to begin with; for previews. */
    initialPull: androidx.compose.ui.unit.Dp = 0.dp,
    /** The full-screen chat shows: a card dragged into it stays as dragged until this is false again. */
    expanded: Boolean = false,
    /** The card narrower than what is above it by this at each side. */
    cardInset: androidx.compose.ui.unit.Dp = 0.dp,
    /** Its field takes the focus and the keyboard as it appears. */
    focusOnStart: Boolean = false,
    /** The card is shown settled, without Gemini's entrance (the circle widening, the dots). */
    settled: Boolean = false,
    /** The card's parts in the shared transition with the full-screen chat: its plate, what is in it, its handle, +, text and buttons. */
    plateModifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
    parts: ComposerParts = ComposerParts.None,
    selectors: @Composable () -> Unit,
    /** Where all of it is (the card and what is above it), for the halo round it. */
    onBounds: (androidx.compose.ui.geometry.Rect) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) {
        if (focusOnStart) {
            focus.requestFocus()
            keyboard?.show()
        }
    }
    // No gaps between what is here: each brings its own below it, so the
    // menu and the snackbar grow in with theirs.
    Column(modifier.semantics { paneTitle = "Prism" }.onGloballyPositioned { onBounds(it.boundsInRoot()) }) {
        // Measured after the card, so the card always fits (the keyboard up)
        // and the transcript scrolls in what is left.
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { selectors() }
        // A confirmed capture removes the sheet immediately while the camera saves in the background.
        AnimatedVisibility(
            visible = menuOpen && attach != null,
            enter = if (animate) androidx.compose.animation.expandVertically(tween(300, easing = Decelerate), expandFrom = Alignment.Bottom) +
                fadeIn(tween(200)) else EnterTransition.None,
            exit = if (animate && !cameraCaptureDismissed) {
                androidx.compose.animation.shrinkVertically(tween(200, easing = Accelerate), shrinkTowards = Alignment.Bottom) +
                    fadeOut(tween(150))
            } else ExitTransition.None,
        ) {
            if (!cameraCaptureDismissed) {
                attach?.let { AttachMenu(it, Modifier.fillMaxWidth().padding(bottom = 12.dp)) }
            }
        }
        ErrorSnackbar(error, onDismissError, Modifier.padding(bottom = 12.dp))
        Composer(
            text = text,
            onText = onText,
            canSend = canSend,
            sending = sending,
            onSend = onSend,
            onStop = onStop,
            onFocus = {
                if (voice?.active == true) voice.cancel()
                onMenu(false)
                focus.requestFocus()
                keyboard?.show()
            },
            focus = focus,
            animate = animate,
            flat = flat,
            placeholder = placeholder,
            voice = voice,
            onMic = onMic,
            onLive = onLive,
            live = live,
            liveStarting = liveStarting,
            attachments = attachments,
            attachmentScroll = attachmentScroll,
            onRemove = onRemove,
            // While Prism listens, the + stops the listening (what was heard is
            // dropped) and opens the menu.
            onPlus = attach?.let {
                {
                    if (voice?.active == true) {
                        voice.cancel()
                        onMenu(true)
                    } else {
                        onMenu(!menuOpen)
                    }
                }
            },
            menuOpen = menuOpen,
            onCard = onCard,
            onExpand = onExpand,
            cardModifier = cardModifier,
            initialPull = initialPull,
            expanded = expanded,
            settled = settled,
            plateModifier = plateModifier,
            contentModifier = contentModifier,
            parts = parts,
            modifier = Modifier.fillMaxWidth().padding(horizontal = cardInset),
        )
    }
}

/** How far the card must be dragged up to expand. */
internal val ExpandDrag = 72.dp

/** Or how fast it must be flung up (dp/s), from at least [FlingMinDrag]. */
private const val ExpandFlingDpPerS = 1200f
private val FlingMinDrag = 16.dp

/**
 * How much taller the card is for [pull] px of finger travel up: as far as
 * the finger to the [threshold], then half as fast and less and less (a
 * rubber band to twice the threshold).
 */
private fun dragGrowth(pull: Float, threshold: Float): Float {
    if (pull <= threshold || threshold <= 0f) return pull.coerceAtLeast(0f)
    return threshold + threshold * (1f - kotlin.math.exp(-(pull - threshold) / (2 * threshold)))
}

/**
 * Gemini's input card: one row (+, text, mic, send) while idle; once the
 * keyboard is up, there is text or something is attached, two rows, the text
 * across the whole card and the buttons under it, the attachments above it. The change animates: the text widens and moves,
 * the buttons drop below it and the card grows. While Prism listens, the text
 * gives way to the voice's bars and the mic pulses; a tap on it stops
 * listening (and sends once speech is heard), a tap on the bars stops too but
 * keeps the words for editing.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Composer(
    text: String,
    onText: (String) -> Unit,
    canSend: Boolean,
    sending: Boolean,
    onSend: () -> Unit,
    onStop: (() -> Unit)?,
    onFocus: () -> Unit,
    focus: FocusRequester,
    animate: Boolean,
    flat: Boolean,
    placeholder: String,
    voice: VoiceInput?,
    onMic: (() -> Unit)?,
    onLive: (() -> Unit)?,
    live: LiveConversation?,
    liveStarting: Boolean,
    attachments: List<Attached>,
    attachmentScroll: ScrollState?,
    onRemove: (Attached) -> Unit,
    /** The +: opens or closes the attach menu; null when there is none. */
    onPlus: (() -> Unit)?,
    menuOpen: Boolean,
    onCard: (androidx.compose.ui.geometry.Rect) -> Unit,
    onExpand: (() -> Unit)?,
    cardModifier: Modifier,
    initialPull: androidx.compose.ui.unit.Dp,
    expanded: Boolean,
    settled: Boolean,
    plateModifier: Modifier,
    contentModifier: Modifier,
    parts: ComposerParts,
    modifier: Modifier,
) {
    val voiceActive = voice?.active == true
    val speaking = voiceActive && voice.speaking
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val liveReady = live != null && live.phase != LiveConversation.Phase.Connecting &&
        live.phase != LiveConversation.Phase.Reconnecting
    // Live's button held down: the field turns Live as the finger lands, not
    // once the call has started (a finger that slides off takes it back).
    var livePressed by remember { mutableStateOf(false) }
    val liveComing = live == null && (livePressed || liveStarting)
    // With the camera on, its picture is the screen: no handle, no drag.
    val videoOn = live?.videoOn == true
    // Two rows for what is in the card (text, attachments): animated on its
    // own. And for the keyboard: frame by frame with its own animation, both
    // as it rises and as it goes, so the text moves up as the keyboard does.
    val filled by animateFloatAsState(
        if (text.isNotEmpty() || attachments.isNotEmpty()) 1f else 0f,
        if (animate) tween(350, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)) else snap(),
        label = "rows",
    )
    val density0 = LocalDensity.current
    // Let stay after a drag, the insets are without it for a moment.
    val imeHeld = at.quickme.prism.assistant.LocalKeyboardHeld.current
    val imeNow = maxOf(WindowInsets.ime.getBottom(density0), imeHeld())
    val imeFull = maxOf(WindowInsets.imeAnimationSource.getBottom(density0), WindowInsets.imeAnimationTarget.getBottom(density0), imeHeld())
    // The keyboard rose for this field: followed down to the end, even once
    // the field has let go of the focus.
    // (Not state: the insets recompose this every frame they move.)
    val ours = remember { BooleanArray(1) }
    if (focused && imeNow > 0) ours[0] = true else if (imeNow == 0) ours[0] = false
    val keyboard = if (!(focused || ours[0])) 0f
    else if (!animate) (if (imeNow > 0) 1f else 0f)
    else if (imeFull > 0) (imeNow.toFloat() / imeFull).coerceIn(0f, 1f) else 0f
    val rows = maxOf(filled, keyboard)
    // Send shows once there is something to send, while a turn is running
    // (as stop when empty, send when steering), and with the keyboard for this
    // field. With nothing typed it comes and goes with the keyboard, frame by
    // frame as [rows] does: the field narrows for it as the keyboard rises.
    val something = text.isNotBlank() || attachments.isNotEmpty()
    val sendWanted by animateFloatAsState(
        if (something || sending) 1f else 0f,
        if (animate) tween(350, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)) else snap(),
        label = "send",
    )
    // In Live the slot is ×, end Live, until there is something to send:
    // then send, in its place.
    // As Live ends its controls keep their places until they have faded out,
    // and what comes after them fades in there: the mic and Live's button, or,
    // with the keyboard up and staying (Live ended from elsewhere), send. A
    // keyboard on its way down (× lets go of the field) goes first.
    var liveHolds by remember { mutableStateOf(live != null) }
    val liveLeaves = live == null && !liveComing && liveHolds && !sending
    val liveKeeps = live != null || liveComing || liveLeaves
    val sendShown = if (liveKeeps) (if (something) 1f else 0f) else maxOf(sendWanted, keyboard)
    // Only the keyboard this field raised; an app's under the overlay doesn't count.
    // (A floating keyboard can show with no bottom inset.) Read whatever the
    // focus: a composable read only once the field has it shifts what comes
    // after it, and Compose built the card again, field and focus with it,
    // and the keyboard went as it came.
    val anyImeVisible = WindowInsets.isImeVisible
    val imeVisible = (focused || ours[0]) && (imeNow > 0 || anyImeVisible)
    val micWanted = at.quickme.prism.core.ComposerControls.showVoice(
        // In Live too: its mute toggle holds the slot, and the mic is there at once after.
        hasMic = onMic != null,
        sending = sending,
        canStop = onStop != null,
        text = text,
        imeVisible = imeVisible && (!liveKeeps || (liveLeaves && focused)),
    )
    val micAnimated by animateFloatAsState(
        if (micWanted) 1f else 0f,
        if (animate) tween(150, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)) else snap(),
        label = "mic",
    )
    // In Live the mic's slot holds the mute toggle: always there, still.
    val micShown = if (liveKeeps) 1f else if (micWanted) micAnimated else minOf(micAnimated, 1f - keyboard)
    LaunchedEffect(text.isNotEmpty(), imeVisible) {
        if ((text.isNotEmpty() || imeVisible) && voice?.active == true) voice.cancel()
    }
    // No caret without the keyboard: the field lets go of the focus as it goes.
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val imeInsets = WindowInsets.ime
    val focusedNow by androidx.compose.runtime.rememberUpdatedState(focused)
    LaunchedEffect(Unit) {
        snapshotFlow { maxOf(imeInsets.getBottom(density0), imeHeld()) > 0 }
            .drop(1)
            .collect { up -> if (!up && focusedNow) focusManager.clearFocus() }
    }
    val dark = overlayDark()
    val plateColors = remember(colors, dark) { PlateColors(colors, dark) }
    // The card's own clock: it settles as it appears, and shimmers while sending.
    // Settled, its clock starts past the entrance and the settling.
    val opened = remember {
        android.os.SystemClock.uptimeMillis() - if (settled) (PLATE_SETTLE_START_MS + PLATE_SETTLE_MS + PlateAppear.MS).toLong() else 0L
    }
    var now by remember { mutableLongStateOf(opened) }
    LaunchedEffect(sending, animate) {
        if (!animate) {
            now = opened + (PLATE_SETTLE_START_MS + PLATE_SETTLE_MS).toLong() + 1
            return@LaunchedEffect
        }
        while (sending || now - opened <= PLATE_SETTLE_START_MS + PLATE_SETTLE_MS) {
            withFrameMillis { now = android.os.SystemClock.uptimeMillis() }
        }
    }
    val processing by animateFloatAsState(if (sending) 1f else 0f, tween(300), label = "processing")
    // Live: Gemini Live's Borealis (LiveBorealis.kt) in place of the plate,
    // crossfaded; it runs on (Dormant) while it fades out after Live ends.
    // The plate and its glow come and go as Gemini's ("IntegratedLivePlate":
    // InputToLive and LiveToInput fade it, 250 ms ease-in-out each way), over
    // Borealis's own fade-in (1.2 s) and fade-out (0.6 s).
    // The fade (and what crossfades with it) starts once Borealis has drawn
    // its first frame: making its shaders stalls that frame, and would skip
    // the fade.
    val borealis = remember(dark, colors.primary) { LiveBorealis(dark, colors.primary) }
    var borealisOn by remember { mutableStateOf(false) }
    var borealisDrawn by remember { mutableStateOf(false) }
    // Drawn once, all but invisibly, a moment after the field appears: its
    // shaders are then compiled before Live's button is ever pressed, and the
    // press's fade starts on the next frame (LiveBorealis.kt's warm draw).
    // WebRTC loads meanwhile too, off the main thread (LiveRtc.prewarm).
    var warming by remember { mutableStateOf(false) }
    val appContext = LocalContext.current.applicationContext
    LaunchedEffect(onLive != null) {
        if (onLive == null) return@LaunchedEffect
        kotlinx.coroutines.delay(LIVE_WARM_DELAY_MS)
        at.quickme.prism.assistant.LiveRtc.prewarm(appContext)
        if (!borealisDrawn) warming = true
    }
    val liveLook = live != null || liveComing
    // Live's tap ends the listening: the plain field fades out as it was, its
    // mic lit and what was heard still in it.
    var plainListening by remember { mutableStateOf(voiceActive) }
    if (!liveLook) plainListening = voiceActive
    val plainHeard = remember { arrayOf("") }
    if (liveLook || warming) borealisOn = true
    if (!borealisOn) borealisDrawn = false
    if (warming && borealisDrawn) warming = false
    // A field that appears while Live runs (the card grown full screen, or
    // back) is Live's from its first frame: nothing in it fades in or moves
    // over, so the parts the two share go straight from one to the other.
    val liveAtStart = remember { live != null }
    val liveOn = liveLook && (borealisDrawn || !animate || (liveAtStart && live != null))
    val liveShown by animateFloatAsState(
        if (liveOn) 1f else 0f,
        if (animate) LiveFade else snap(),
        label = "Live field",
    )
    if (liveLook) liveHolds = true else if (liveShown <= 0f && (focused || !imeVisible)) liveHolds = false
    // The conversation Live's controls show, kept while they fade out.
    var liveShownFor by remember { mutableStateOf(live) }
    // A new press forgets the last call's (its mute shows no more as it fades).
    if (live != null) liveShownFor = live else if (liveComing) liveShownFor = null
    val borealisFrames = if (borealisOn) rememberBorealisFrames(borealis, live, starting = liveComing) { if (!warming) borealisOn = false } else null
    // Live's field and the plain one crossfade, and nothing in them moves:
    // laid out at once as the one to come (Live's has the camera's place
    // beside the +, and which camera's while it is on; the plain one has
    // neither), each part of the one going is drawn where it was, fading out,
    // as the other fades in over it.
    // What Live's field turns out to have changes it once it is there, not on the way.
    val cameraNow = liveLook && (live?.cameraPlace ?: LiveConversation.mayHaveVideo)
    val cameraAtPress = remember { arrayOf<Boolean?>(null) }
    if (!liveLook || liveShown >= 1f) cameraAtPress[0] = null else if (cameraAtPress[0] == null) cameraAtPress[0] = cameraNow
    val cameraPlace = cameraAtPress[0] ?: cameraNow
    val flipPlace = cameraPlace && live?.videoOn == true
    // Live's as it last was, for as long as it fades out.
    var hadCameraPlace by remember { mutableStateOf(cameraPlace) }
    var hadFlipPlace by remember { mutableStateOf(flipPlace) }
    if (liveLook) {
        hadCameraPlace = cameraPlace
        hadFlipPlace = flipPlace
    }
    // Live's hint is in the middle, unless typed into; as it was, once × has let go of the field.
    var liveHintCentred by remember { mutableStateOf(!focused) }
    if (liveLook) liveHintCentred = !focused
    // How much further in the field starts for them: not at all in two rows, across the card.
    val livePlaces = LiveCameraWidth * (1f - rows) * ((if (hadCameraPlace) 1 else 0) + (if (hadFlipPlace) 1 else 0))
    // Gemini's card's field: 20 sp without letter spacing (its text styles
    // have none), Google Sans at that optical size. The same in the card and
    // full screen, so the text doesn't change as one grows into the other.
    val textStyle = MaterialTheme.typography.bodyLarge.copy(
        fontSize = 20.sp, lineHeight = 28.sp, letterSpacing = 0.sp, fontFamily = at.quickme.prism.ui.FieldFamily,
    )
    // Gemini's app's field appears as it is: nothing to settle.
    val age = if (flat) ({ Float.MAX_VALUE }) else ({ (now - opened).toFloat() })
    // Full screen the field has the card's shape (its corners, its height,
    // the room round its buttons): one field in the overlay and full screen.
    val corners = CardRadius
    // Dragged up, the card grows with the finger and, past a threshold (or
    // on a fling up), goes on into the full-screen chat; below it, it springs
    // back.
    val density = LocalDensity.current
    val view = LocalView.current
    var pull by remember { mutableFloatStateOf(with(density) { initialPull.toPx() }) }
    val grow = { with(density) { dragGrowth(pull, ExpandDrag.toPx()).roundToInt() } }
    var settling by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // Handed to the full screen as dragged; once the chat goes back (at once,
    // this same card coming back), the card is its own size again.
    var handedOff by remember { mutableStateOf(false) }
    LaunchedEffect(expanded) {
        if (!expanded && handedOff) {
            handedOff = false
            pull = 0f
        }
    }
    val drag = rememberDraggableState { dy ->
        val before = pull
        pull = (pull - dy).coerceAtLeast(0f)
        val threshold = with(density) { ExpandDrag.toPx() }
        if (before < threshold && pull >= threshold) {
            view.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
                else HapticFeedbackConstants.CONTEXT_CLICK,
            )
        }
    }
    // Appearing, the card rises the last of the way to its place: from 20 dp
    // above the screen's bottom (Gemini's quick entrance, PlateAppear.lift).
    var rise by remember { mutableFloatStateOf(-1f) }
    val riseGap = with(LocalDensity.current) { 20.dp.toPx() }
    Box(
        modifier
            .then(cardModifier)
            .then(
                if (flat || settled || !animate) Modifier
                else Modifier
                    .onGloballyPositioned {
                        if (rise < 0f) {
                            val root = it.findRootCoordinates().size.height
                            rise = (root - (it.boundsInRoot().bottom + riseGap)).coerceAtLeast(0f)
                        }
                    }
                    .graphicsLayer { translationY = if (rise > 0f) PlateAppear.lift(age(), rise) else 0f },
            )
            .onGloballyPositioned { onCard(it.boundsInRoot()) }
            .draggable(
                drag,
                Orientation.Vertical,
                enabled = onExpand != null && !videoOn,
                onDragStarted = { settling?.cancel() },
                onDragStopped = { velocity ->
                    settling = coroutineContext[kotlinx.coroutines.Job]
                    val (threshold, fling, least) = with(density) {
                        Triple(ExpandDrag.toPx(), ExpandFlingDpPerS.dp.toPx(), FlingMinDrag.toPx())
                    }
                    // Expanding, the card stays as it was dragged: the
                    // transition takes it from there to the full screen.
                    if (onExpand != null && (pull >= threshold || (velocity <= -fling && pull >= least))) {
                        // The transition takes the card from here, as it was
                        // dragged (what is above it stays where it is).
                        handedOff = true
                        onExpand()
                        return@draggable
                    }
                    androidx.compose.animation.core.animate(
                        pull, 0f,
                        animationSpec = if (animate) spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMediumLow) else snap(),
                    ) { value, _ -> pull = value }
                },
            )
            // Taps on the card focus the field.
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = "Type a request",
                onClick = onFocus,
            ),
        // What is in the card fills it (in the shared transition, its bounds);
        // the plate and the handle take the card's size as it is.
        propagateMinConstraints = true,
    ) {
        // The plate: Gemini's shader, or Gemini's app's flat field.
        Box(
            Modifier.matchParentSize().then(plateModifier).then(
                if (flat) Modifier.background(colors.surfaceContainerHigh, androidx.compose.foundation.shape.RoundedCornerShape(corners))
                // Under Live's plate it stays whole until that one covers it,
                // so nothing behind the card shows through as they cross.
                else Modifier.geminiPlate(plateColors, CardRadius, ageMs = age, processing = { processing }, alpha = { if (liveShown >= 1f) 0f else 1f }),
            ),
        )
        // Live's field, as Gemini's LiveIntegrated plate (bkky): the glow
        // round the plate, unclipped, then Borealis in the plate's own shape.
        // Gemini lays it on its own scheme's surfaceBright, darker than
        // Material You's: here on the card's own base (surfaceContainer).
        if (borealisFrames != null) {
            val corner = { corners.value }
            val frame = { borealisFrames.longValue }
            Box(
                Modifier.matchParentSize().then(plateModifier)
                    // Each fades itself, without a layer: a layer's alpha
                    // would cut the glow off at the card's bounds.
                    .borealisGlow(borealis, corner, frame, alpha = { liveShown }, warm = { !borealisDrawn })
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(corners))
                    .borealisPlate(
                        borealis, plateColors.base, corner, frame, alpha = { liveShown },
                        warm = { !borealisDrawn },
                        drawn = { if (!borealisDrawn) borealisDrawn = true },
                    ),
            )
        }
        // Gemini's handle: inside the card, 6 dp below its top edge, over the
        // plate and under what is in it. Full screen it is at the top (one
        // element with this one).
        if (!flat && !videoOn) Box(Modifier.matchParentSize()) {
            // On Live's plate a lighter handle (onSurfaceVariant: light grey
            // in dark theme, still dark in light) keeps its contrast.
            at.quickme.prism.assistant.DragHandle(
                Modifier.align(Alignment.TopCenter).padding(top = 6.dp).then(parts.handle)
                    // Live ended with its camera on (no handle then): it fades in with the plain field.
                    .graphicsLayer { alpha = PlateAppear.contentAlpha(age()) * (if (!liveLook && hadFlipPlace) 1f - liveShown else 1f) },
                color = androidx.compose.ui.graphics.lerp(colors.outlineVariant, colors.onSurfaceVariant, liveShown),
            )
        }
        Layout(
            modifier = Modifier.then(contentModifier).graphicsLayer {
                // What is in the card grows and fades in with it.
                val t = age()
                val s = PlateAppear.contentScale(t)
                scaleX = s
                scaleY = s
                alpha = PlateAppear.contentAlpha(t)
            },
            content = {
                // Gemini's plus: the attach menu. A quarter turn to a cross while it is open.
                val turn by animateFloatAsState(
                    if (menuOpen) -45f else 0f,
                    if (animate) tween(250, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)) else snap(),
                    label = "plus",
                )
                // In Live, Gemini Live's camera beside the + (GPT-Live's
                // camera: it shows edge to edge behind the composer), grown
                // in and faded in as Live's controls come, out as they go;
                // while it is on, which camera, beside it.
                val toggleVideo = LocalLiveVideo.current
                // Tappable once the session can carry video (as it connects).
                val camera = live?.takeIf { liveOn && it.rtc?.canSendVideo == true }
                var cameraFor by remember { mutableStateOf(camera) }
                if (camera != null) cameraFor = camera
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { onPlus?.invoke() },
                        enabled = onPlus != null && !(sending && onStop == null),
                        colors = IconButtonDefaults.iconButtonColors(contentColor = colors.onSurface, disabledContentColor = colors.onSurface),
                        modifier = Modifier.then(parts.plus).semantics { selected = menuOpen },
                    ) {
                        Icon(
                            GeminiIcons.Plus,
                            if (menuOpen) "Close the attach menu" else "Add photos, files and the screen",
                            Modifier.size(28.dp).graphicsLayer { rotationZ = turn },
                        )
                    }
                    val l = cameraFor?.takeIf { live == null || it === live }
                    // One element with the other field's camera (ComposerParts.camera).
                    Row(Modifier.then(parts.camera), verticalAlignment = Alignment.CenterVertically) {
                    if (cameraPlace || (hadCameraPlace && liveShown > 0f)) LivePlace(cameraPlace, 0.dp) {
                        IconButton(
                            onClick = { if (camera != null && camera === l) toggleVideo(camera) },
                            colors = IconButtonDefaults.iconButtonColors(
                                containerColor = if (if (liveLook) l?.videoOn == true else hadFlipPlace) colors.onSurface.copy(alpha = 0.12f) else Color.Transparent,
                                contentColor = colors.onSurface,
                            ),
                            modifier = Modifier.graphicsLayer { alpha = liveShown }
                                .then(if (camera == null) Modifier.clearAndSetSemantics {} else Modifier.semantics { selected = camera.videoOn }),
                        ) {
                            Icon(GeminiIcons.Videocam, if (l?.videoOn == true) "Turn camera off" else "Turn camera on", Modifier.size(28.dp))
                        }
                    }
                    if (flipPlace || (hadFlipPlace && liveShown > 0f)) LivePlace(flipPlace, LiveCameraWidth) {
                        IconButton(
                            onClick = { if (camera?.videoOn == true) camera.flipCamera() },
                            modifier = Modifier.graphicsLayer { alpha = liveShown }
                                .then(if (camera == null) Modifier.clearAndSetSemantics {} else Modifier),
                        ) {
                            Icon(GeminiIcons.FlipCamera, "Switch camera", Modifier.size(26.dp))
                        }
                    }
                    }
                }
                Box(Modifier.then(parts.field), contentAlignment = Alignment.CenterStart) {
                    @Suppress("DEPRECATION") // Compose 1.13 deprecates the value-based field; the composer keeps it.
                    BasicTextField(
                        value = text,
                        onValueChange = onText,
                        readOnly = (sending && onStop == null) || (live != null && !liveReady),
                        textStyle = textStyle.copy(color = colors.onSurface),
                        cursorBrush = SolidColor(colors.primary),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { onSend() }),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 210.dp).padding(vertical = 12.dp)
                            .pointerInput(voice) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                    // Tapping the field even when already focused cancels listening and drops what was heard.
                                    if (voice?.active == true) voice.cancel()
                                }
                            }
                            .focusRequester(focus).onFocusChanged {
                                focused = it.isFocused
                                // Typing instead of speaking: cancel listening and drop what was heard.
                                if (it.isFocused && voice?.active == true) voice.cancel()
                            },
                        decorationBox = { inner ->
                            // What is heard while listening; the hint ("Ask
                            // Prism") fainter, the same in the card, full
                            // screen and Live.
                            val heardColor = if (flat) colors.onSurfaceVariant else colors.onSurface
                            val hintColor = colors.onSurfaceVariant.copy(alpha = HintAlpha)
                            Column {
                                // Listening over a typed draft: what is heard shows
                                // above it, and goes out on its own; the draft stays.
                                if (voiceActive && text.isNotEmpty() && voice.heard.isNotBlank()) {
                                    Text(voice.heard, style = textStyle, color = heardColor, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                Box(contentAlignment = Alignment.CenterStart) {
                                    if (text.isEmpty()) {
                                        if (!liveLook) plainHeard[0] = if (voiceActive) voice.heard else ""
                                        val heard = plainHeard[0].isNotBlank()
                                        // The plain field's hint, where it is in the plain
                                        // field and as wide (Live's, once laid out, starts its
                                        // camera's width further in): cut nowhere else.
                                        val before = if (liveLook) livePlaces else 0.dp
                                        if (liveShown < 1f) Text(if (heard) plainHeard[0] else placeholder, style = textStyle,
                                            color = if (heard) heardColor else hintColor, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis, softWrap = false,
                                            modifier = Modifier.layout { hint, limits ->
                                                val x = before.roundToPx()
                                                val placed = hint.measure(limits.copy(minWidth = 0, maxWidth = limits.maxWidth + x))
                                                layout(minOf(placed.width, limits.maxWidth), placed.height) { placed.place(-x, 0) }
                                            }.graphicsLayer { alpha = 1f - liveShown })
                                        // Live's, untouched: in the middle of Live's field, as
                                        // Gemini Live's. Its field is a camera's width narrower.
                                        if (liveShown > 0f) Text(if (live?.away != null) "Live is paused" else placeholder, style = textStyle, color = hintColor, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            textAlign = if (liveHintCentred) androidx.compose.ui.text.style.TextAlign.Center else null,
                                            modifier = Modifier.fillMaxWidth()
                                                .padding(start = if (liveLook) 0.dp else livePlaces)
                                                .graphicsLayer { alpha = liveShown })
                                    }
                                    inner()
                                }
                            }
                        },
                    )
                }
                // At the card's end: the mic beside the send/stop slot; hidden
                // as soon as there is text or the soft keyboard is up.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val mic = onMic
                    if ((mic != null || live != null) && micShown > 0f) {
                        Layout(
                            // Clipped only at the end it folds away at, as
                            // the slot narrows: the mic's pulsing disc (43 dp,
                            // out to 50.4 dp) reaches past the 48 dp button,
                            // and a clip to the slot's bounds cut the circle's
                            // top, bottom and sides off at every breath.
                            modifier = Modifier.drawWithContent {
                                val o = MicOverflow.toPx()
                                val grow = o * micShown.coerceIn(0f, 1f)
                                val ltr = layoutDirection == androidx.compose.ui.unit.LayoutDirection.Ltr
                                clipRect(if (ltr) -o else -grow, -o, size.width + if (ltr) grow else o, size.height + o) {
                                    this@drawWithContent.drawContent()
                                }
                            },
                            content = {
                                Box(
                                    Modifier.then(parts.mic).size(48.dp).graphicsLayer {
                                        val s = 0.6f + 0.4f * micShown
                                        scaleX = s
                                        scaleY = s
                                        alpha = micShown
                                    },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    // Gemini Live's mic, in the mic's own place: a toggle;
                                    // muted, its slashed glyph in a filled circle.
                                    // Usable at once, also while Live connects: muted
                                    // before it listens, it starts muted. Crossfaded
                                    // with the mic as Live comes and goes: the one
                                    // in use on top (it takes the taps), the other
                                    // one only drawn (no semantics, no action).
                                    val outgoing = Modifier.clearAndSetSemantics {}
                                    val muteButton = @Composable {
                                        val l = liveShownFor
                                        // Live on its way: its mic, unmuted, until the call is there to take the
                                        // taps (and, the press let go, as it fades back into the mic).
                                        if (live == null && liveShown > 0f && (liveComing || l == null)) Box(
                                            Modifier.size(48.dp).graphicsLayer { alpha = liveShown }.clearAndSetSemantics {},
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(GeminiIcons.Mic, null, Modifier.size(28.dp), tint = colors.onSurface)
                                        } else if (l != null && (live != null || liveShown > 0f)) Box(
                                            Modifier.graphicsLayer { alpha = liveShown }.then(if (live == null) outgoing else Modifier),
                                        ) {
                                            // Paused for media, it brings Live back.
                                            val paused = l.away == at.quickme.prism.assistant.Away.Media
                                            IconButton(
                                                onClick = { if (live === l) if (paused) LiveCall.reopen() else l.toggleMute() },
                                                colors = IconButtonDefaults.iconButtonColors(
                                                    containerColor = if (l.muted) colors.onSurface.copy(alpha = 0.12f) else Color.Transparent,
                                                    contentColor = colors.onSurface,
                                                ),
                                                modifier = Modifier.semantics { selected = l.muted },
                                            ) {
                                                Icon(if (l.muted) GeminiIcons.MicOff else GeminiIcons.Mic,
                                                    if (paused) "Resume Live" else if (l.muted) "Unmute" else "Mute", Modifier.size(28.dp))
                                            }
                                            // Watched threads' unread updates: shown, never spoken
                                            // (docs/live-watches.md); "check my updates" reads them.
                                            val unread = l.inbox.unread
                                            if (unread > 0) Box(
                                                Modifier.align(Alignment.TopEnd).size(18.dp)
                                                    .background(if (l.inbox.focus) colors.outline else colors.primary, CircleShape)
                                                    .semantics { contentDescription = "$unread unread update${if (unread == 1) "" else "s"}" },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(if (unread > 9) "9+" else "$unread", color = if (l.inbox.focus) colors.surface else colors.onPrimary,
                                                    style = MaterialTheme.typography.labelSmall)
                                            }
                                        }
                                    }
                                    val micButton = @Composable {
                                        if (mic != null && (!liveLook || liveShown < 1f) && (!liveKeeps || micWanted)) Box(
                                            // Over the mute button, or under it once that takes the taps: one
                                            // element all along, so its light fades on from where it was.
                                            Modifier.zIndex(if (liveLook) -1f else 1f)
                                                .graphicsLayer { alpha = 1f - liveShown }.then(if (liveLook) outgoing else Modifier),
                                        ) {
                                            MicButton(onClick = { if (!liveLook) mic() }, pulsing = plainListening, animate = animate, sends = speaking, enabled = micWanted)
                                        }
                                    }
                                    muteButton()
                                    micButton()
                                }
                            },
                        ) { measurables, _ ->
                            val button = measurables[0].measure(Constraints())
                            layout((button.width * micShown.coerceAtMost(1f)).roundToInt(), button.height) { button.placeRelative(0, 0) }
                        }
                    }
                    // Live's slot: its button, and while it runs × (end it),
                    // the one crossfaded into the other as Live comes and
                    // goes. It is the send button's place too: send takes it
                    // once something is typed.
                    val liveStart = live == null && onLive != null && !something && !sending && (!imeVisible || liveKeeps)
                    if ((live != null && !something) || liveStart || (liveComing && !something)) {
                        IconButton(onClick = {
                            if (live != null) {
                                focusManager.clearFocus()
                                live.end()
                            } else if (!liveStarting) onLive?.invoke()
                        }, modifier = parts.live.size(48.dp).pointerInput(live == null) {
                            if (live != null) return@pointerInput
                            // Watched, not taken: the button still gets its tap.
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                livePressed = true
                                // Its session is asked for at the tap: the gateway's connection opens now.
                                at.quickme.prism.assistant.LiveCall.warm(appContext)
                                try {
                                    // Until the finger is up (the tap: Live starts), slides
                                    // off, or a drag (the card's) takes it. Seen after the
                                    // button: its own taking of the down and up is no drag.
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Final)
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed || change.isOutOfBounds(size, extendedTouchPadding)) break
                                        if (change.isConsumed && change.positionChangedIgnoreConsumed()) break
                                    }
                                } finally {
                                    livePressed = false
                                }
                            }
                        }) {
                            Box(contentAlignment = Alignment.Center) {
                                if (liveLeaves && focused && imeVisible) Box(Modifier.graphicsLayer { alpha = 1f - liveShown }.clearAndSetSemantics {}) {
                                    SendSlot(shown = maxOf(sendWanted, keyboard), sending = false, canSend = false, onSend = {}, onStop = null)
                                } else if (live == null || liveShown < 1f) LiveWave(
                                    Modifier.size(28.dp).graphicsLayer { alpha = 1f - liveShown }, colors.onSurface,
                                    description = if (live == null) "Start Live" else null,
                                )
                                if (live != null || liveShown > 0f) Icon(
                                    GeminiIcons.Close, if (live != null) "End Live" else null,
                                    Modifier.size(28.dp).graphicsLayer { alpha = liveShown },
                                )
                            }
                        }
                    }
                    SendSlot(
                        shown = sendShown,
                        sending = sending, canSend = canSend && something && (live == null || liveReady), onSend = onSend, onStop = onStop,
                        modifier = parts.send,
                    )
                }
                // Always a child, even with nothing attached (then 0 tall).
                Box(Modifier.then(parts.attachments)) {
                    AttachmentRow(attachments, onRemove, animate, scroll = attachmentScroll)
                }
            },
        ) { measurables, constraints ->
            val (plusM, fieldM, trailingM) = measurables
            val attachedM = measurables[3]
            val width = constraints.maxWidth
            // Gemini's buttons: their centres 40 dp in from the card's sides
            // (the +, its send or Live) and 88 dp (its mic), 16 dp from the
            // bottom in two rows (measured on the owner's Pixel; the Google
            // app's floaty input, fsplit2). Prism's mic takes the end place.
            val pad = 16.dp.roundToPx()
            val textPad = 8.dp.roundToPx()
            val gap = 4.dp.roundToPx()
            // In two rows the text keeps clear of the card's rounded corners.
            val textInset = 24.dp.roundToPx()
            // Gemini's card is 80 dp tall at one row (measured on the owner's
            // Pixel): 48 dp buttons with 16 dp round them, room for the handle.
            val minHeight = 80.dp.roundToPx()
            // In two rows, room under the handle (2 dp, 6 dp down): with it,
            // as much as the buttons have below them (the text's own 12 dp
            // padding counted).
            val headroom = (10.dp.roundToPx() * rows).roundToInt()
            val plus = plusM.measure(Constraints())
            val trailing = trailingM.measure(Constraints(maxWidth = width))
            // What is attached goes above everything else, across the card.
            val attached = attachedM.measure(Constraints(maxWidth = width))
            val top = attached.height
            // The text's place in one row, and across the card in two.
            val x1 = pad + plus.width + gap
            val w1 = (width - x1 - gap - trailing.width - pad).coerceAtLeast(0)
            val x2 = textInset
            val w2 = (width - 2 * textInset).coerceAtLeast(0)
            fun lerp(a: Int, b: Int) = (a + (b - a) * rows).roundToInt()
            val fieldWidth = lerp(w1, w2)
            val field = fieldM.measure(Constraints.fixedWidth(fieldWidth))
            val buttons = maxOf(plus.height, trailing.height)
            val h1 = maxOf(minHeight, field.height + 2 * textPad, buttons + 2 * pad)
            val h2 = field.height + buttons + pad
            val natural = headroom + top + lerp(h1, h2)
            // Dragged up, the card grows with the finger: what is in it stays
            // at its bottom. In the shared transition it fills its bounds.
            val height = maxOf(natural + grow(), constraints.minHeight).coerceAtMost(
                if (constraints.hasBoundedHeight) constraints.maxHeight else Int.MAX_VALUE,
            )
            val below = height - natural
            layout(width, height) {
                attached.placeRelative(0, below + headroom)
                val fieldY = below + headroom + top + lerp((h1 - field.height) / 2, 0)
                field.placeRelative(lerp(x1, x2), fieldY)
                // At one row the buttons sit in the card's middle; at two, under the text.
                val buttonY = below + headroom + top + lerp((h1 - buttons) / 2, natural - headroom - top - pad - buttons)
                plus.placeRelative(pad, buttonY + (buttons - plus.height) / 2)
                trailing.placeRelative(width - pad - trailing.width, buttonY + (buttons - trailing.height) / 2)
            }
        }
    }
}

/** Gemini's combined button's slot (Live there): send, or the progress while sending; empty with nothing to send. */
@Composable
private fun SendSlot(shown: Float, sending: Boolean, canSend: Boolean, onSend: () -> Unit, onStop: (() -> Unit)?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    // [shown] of the way in (0..1): as wide, from its start, grown from 0.6
    // and faded in; none of it, and no room, while hidden, so the mic is at
    // the card's end.
    if (shown <= 0f) return
    Layout(
        modifier = Modifier.clipToBounds(),
        content = { Box(
            modifier.size(48.dp).graphicsLayer {
                val s = 0.6f + 0.4f * shown
                scaleX = s
                scaleY = s
                alpha = shown
            },
            contentAlignment = Alignment.Center,
        ) {
        when (at.quickme.prism.core.ComposerControls.action(sending = sending, canStop = onStop != null, canSend = canSend)) {
            // Prism at work with nothing to send: plain stop without the circular highlight (steering keeps it).
            at.quickme.prism.core.ComposerControls.Action.Stop -> IconButton(
                onClick = onStop ?: {},
                colors = IconButtonDefaults.iconButtonColors(contentColor = colors.onSurface),
                modifier = Modifier.size(48.dp),
            ) {
                Icon(GeminiIcons.Stop, "Stop Prism", Modifier.size(28.dp))
            }
            at.quickme.prism.core.ComposerControls.Action.Progress -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    Modifier.size(24.dp).semantics { contentDescription = "Sending" },
                    color = colors.onSurfaceVariant, strokeWidth = 2.dp,
                )
            }
            at.quickme.prism.core.ComposerControls.Action.Send -> Surface(
                onClick = onSend,
                enabled = canSend,
                shape = CircleShape,
                color = sendFill(),
                contentColor = colors.onPrimaryContainer,
                // As large as the other buttons' ripple (an IconButton's 40 dp
                // container), in the same 48 dp slot.
                modifier = Modifier.size(40.dp).graphicsLayer { alpha = if (canSend) 1f else 0.38f },
            ) {
                Box(contentAlignment = Alignment.Center) { Icon(GeminiIcons.Up, "Send to Prism", Modifier.size(28.dp)) }
            }
        }
    } },
    ) { measurables, _ ->
        val button = measurables[0].measure(Constraints())
        layout((button.width * shown.coerceAtMost(1f)).roundToInt(), button.height) { button.placeRelative(0, 0) }
    }
}

/**
 * What went wrong, as Gemini's floaty shows it: its snackbar (the Google
 * app's compose snackbar host, above the answer card or the input plate, 12 dp
 * from it), here in its chips' look with the message and a close; it goes on
 * its own after 4 s, 10 s for a long one (Gemini's short and long durations,
 * bsno), longer where accessibility asks for it.
 */
@Composable
internal fun ErrorSnackbar(error: String?, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    // The message stays while it leaves.
    var shown by remember { mutableStateOf(error.orEmpty()) }
    if (error != null) shown = error
    val context = LocalContext.current
    LaunchedEffect(error) {
        val message = error ?: return@LaunchedEffect
        val base = if (message.length > SNACKBAR_LONG_CHARS) SNACKBAR_LONG_MS else SNACKBAR_MS
        val a11y = context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        val ms = a11y?.getRecommendedTimeoutMillis(
            base,
            android.view.accessibility.AccessibilityManager.FLAG_CONTENT_TEXT or
                android.view.accessibility.AccessibilityManager.FLAG_CONTENT_CONTROLS,
        ) ?: base
        delay(ms.toLong())
        onDismiss()
    }
    AnimatedVisibility(
        visible = error != null,
        enter = androidx.compose.animation.expandVertically(tween(250, easing = Decelerate), expandFrom = Alignment.Bottom) + fadeIn(tween(200)),
        exit = androidx.compose.animation.shrinkVertically(tween(200, easing = Accelerate), shrinkTowards = Alignment.Bottom) + fadeOut(tween(150)),
        modifier = modifier,
    ) {
        val colors = MaterialTheme.colorScheme
        val dark = overlayDark()
        Row(
            Modifier
                .fillMaxWidth()
                .geminiChip(if (dark) Color.Black else Color.White, geminiPalette(), dark, 24.dp)
                .semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }
                .heightIn(min = 56.dp)
                .padding(start = 20.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                shown, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface,
                modifier = Modifier.weight(1f).padding(vertical = 12.dp),
            )
            IconButton(onClick = onDismiss) {
                Icon(Icons.Rounded.Close, "Dismiss", Modifier.size(24.dp), tint = colors.onSurfaceVariant)
            }
        }
    }
}

private const val SNACKBAR_MS = 4000
private const val SNACKBAR_LONG_MS = 10_000
private const val SNACKBAR_LONG_CHARS = 80

/** Switching chats: how long the chats cross-fade, how the panel (and the room above it) takes the next one's size, its corners meanwhile (TranscriptView's PanelRadius). */
private const val SWITCH_FADE_MS = 240
private val PanelResize = spring(0.85f, 320f, androidx.compose.ui.unit.IntSize.VisibilityThreshold)
private val SwitchPanelRadius = 28.dp

/**
 * Gemini's mic pulse (the Google app's brls, "startListeningAnimation"): the
 * disc behind the mic breathes out to 1.1724 times its size over 428 ms and
 * back over 856 ms, both on PathInterpolator(0.33, 0, 0.67, 1), then rests
 * for 166 ms; 1450 ms a round, repeated while it listens.
 */
@Composable
private fun pulse(animate: Boolean): Float {
    if (!animate) return 1f
    val t = androidx.compose.animation.core.rememberInfiniteTransition(label = "pulse")
    return t.animateFloat(
        initialValue = 1f, targetValue = 1f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.keyframes {
                durationMillis = PULSE_OUT_MS + PULSE_BACK_MS + PULSE_REST_MS
                // A keyframe's easing runs from it to the next one.
                1f at 0 using PulseEasing
                PULSE_SCALE at PULSE_OUT_MS using PulseEasing
                1f at PULSE_OUT_MS + PULSE_BACK_MS using LinearEasing
            },
            androidx.compose.animation.core.RepeatMode.Restart,
        ),
        label = "scale",
    ).value
}

/**
 * How visible the listening discs are: Gemini fades them in and out linearly
 * over motionDurationShort2 (150 ms).
 */
@Composable
private fun listeningShown(on: Boolean, animate: Boolean): Float {
    val a = remember { Animatable(0f) }
    LaunchedEffect(on, animate) {
        if (animate) a.animateTo(if (on) 1f else 0f, tween(LISTEN_FADE_MS, easing = LinearEasing)) else a.snapTo(if (on) 1f else 0f)
    }
    return a.value
}

/**
 * Gemini's floaty mic (the Google app's Mic, its MicPeer in the floaty's
 * mode): idle, only its 28 dp glyph in onSurface, no disc. While it listens
 * ([pulsing]), also once speech is heard, a disc in the primary container
 * (primary fixed dim in the light) fades in behind the glyph, now onPrimaryContainer,
 * and a second disc of the same colour breathes out from under it ([pulse]).
 * The discs are 43 dp: Gemini's 48 dp ovals inside their 5 dp transparent
 * stroke. Once speech is heard ([sends]), a tap ends listening and sends.
 */
@Composable
internal fun MicButton(onClick: () -> Unit, pulsing: Boolean, animate: Boolean, modifier: Modifier = Modifier, sends: Boolean = false, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    val fill = if (dark) colors.primaryContainer else colors.primaryFixedDim
    val shown = listeningShown(pulsing, animate)
    val scale = LocalMicPulse.current ?: if (pulsing || shown > 0f) pulse(animate) else 1f
    Box(
        modifier.size(48.dp)
            .drawBehind {
                if (shown <= 0f) return@drawBehind
                val r = DiscDiameter.toPx() / 2
                drawCircle(fill.copy(alpha = fill.alpha * shown), r * scale)
                drawCircle(fill.copy(alpha = fill.alpha * shown), r)
            }
            .clip(CircleShape)
            .clickable(enabled = enabled, onClickLabel = if (sends) "Stop listening and send" else if (pulsing) "Stop listening" else "Speak to Prism", onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            GeminiIcons.Mic, if (pulsing) "Listening" else "Speak to Prism", Modifier.size(28.dp),
            tint = if (pulsing) colors.onPrimaryContainer else colors.onSurface,
        )
    }
}

/** The mic's pulse held at one scale (the previews show it at its widest, [PULSE_SCALE]); null lets it breathe. */
internal val LocalMicPulse = androidx.compose.runtime.staticCompositionLocalOf<Float?> { null }

private val PulseEasing = CubicBezierEasing(0.33f, 0f, 0.67f, 1f)
internal const val PULSE_SCALE = 1.1724f
private const val PULSE_OUT_MS = 428
private const val PULSE_BACK_MS = 856
private const val PULSE_REST_MS = 166
private const val LISTEN_FADE_MS = 150
private val DiscDiameter = 43.dp

/** How far the mic's slot lets it draw past its 48 dp: the disc at its widest (25.2 dp from the centre) and its edge's antialiasing. */
private val MicOverflow = 4.dp
