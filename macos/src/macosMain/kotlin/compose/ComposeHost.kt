// Shows Compose content in an ordinary AppKit view, so that Prism's popover,
// panels and windows stay AppKit's. Compose's own Window() for the Mac makes
// its window itself and has no input methods, transparency or sizes that
// follow the content.

@file:OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)

package at.quickme.prism.mac.compose

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SkiaCanvasHolder
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.DefaultArchitectureComponentsOwner
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.registerSkikoComposeImplementation
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.SingleComposeSceneRenderingScope
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.enableSavedStateHandles
import at.quickme.prism.mac.ui.LocalHostView
import at.quickme.prism.mac.ui.LocalTips
import at.quickme.prism.mac.ui.MacTheme
import kotlinx.cinterop.useContents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Color
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.SkikoRenderDelegate
import platform.AppKit.NSAppearanceNameAqua
import platform.AppKit.NSAppearanceNameDarkAqua
import platform.AppKit.NSCursor
import platform.AppKit.NSEvent
import platform.AppKit.NSEventModifierFlagCommand
import platform.AppKit.NSEventModifierFlagControl
import platform.AppKit.NSEventModifierFlagOption
import platform.AppKit.NSEventModifierFlagShift
import platform.AppKit.NSWindow
import platform.AppKit.NSWindowDidBecomeKeyNotification
import platform.AppKit.NSWindowDidChangeBackingPropertiesNotification
import platform.AppKit.NSWindowDidResignKeyNotification
import platform.CoreGraphics.CGEventCreateCopy
import platform.CoreGraphics.CGEventGetDoubleValueField
import platform.CoreGraphics.CGEventSetDoubleValueField
import platform.CoreGraphics.kCGScrollWheelEventPointDeltaAxis1
import platform.CoreGraphics.kCGScrollWheelEventPointDeltaAxis2
import platform.CoreFoundation.CFRelease
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.darwin.NSObjectProtocol

/**
 * An AppKit view with Compose [content]. Everything here runs on the main thread.
 *
 * @param onContentSize for windows as large as what they show: gets the size that the content takes
 *   within [maxWidth] and [maxHeight]. Without it, the content gets the size of the view.
 * @param movesWindow dragging where the content does nothing with the mouse moves the window
 */
class ComposeHost(
    private val maxWidth: Int = 4000,
    private val maxHeight: () -> Int = { 4000 },
    private val onContentSize: ((width: Double, height: Double) -> Unit)? = null,
    private val movesWindow: Boolean = false,
    private val content: @Composable () -> Unit,
) {
    /** Follows the view's appearance, which is the system's unless the window sets another one. */
    private var isDark by mutableStateOf(false)

    init {
        registerSkikoComposeImplementation()
    }

    private val windowInfo = HostWindowInfo()
    internal val accessibility = Accessibility()
    private val owner = DefaultArchitectureComponentsOwner().apply { enableSavedStateHandles() }
    private val skia = SkiaLayer()
    private val recomposer = FrameRecomposer(Dispatchers.Main) { render() }
    private val rendering = SingleComposeSceneRenderingScope { render() }
    private var isAttached = false
    private var isClosed = false
    private var reported = IntSize.Zero
    private val observers = mutableListOf<NSObjectProtocol>()

    private val scene = CanvasLayersComposeScene(
        frameRecomposer = recomposer,
        platformContext = Context(),
        invalidateLayout = rendering::onSceneInvalidation,
        invalidateDraw = rendering::onSceneInvalidation,
    )

    val view: ComposeView = ComposeView(this)
    internal val textInput = TextInput(view)

    private fun render() {
        if (isAttached && !isClosed) skia.needRender()
    }

    /** Skia needs the view's window, so nothing is drawn before the view is in one. */
    internal fun movedTo(window: NSWindow) {
        if (isAttached || isClosed) return
        isAttached = true
        scene.density = Density(window.backingScaleFactor.toFloat())
        skia.renderDelegate = renderer
        skia.attachTo(view)
        observe(NSWindowDidBecomeKeyNotification, window) { windowInfo.isWindowFocused = true }
        observe(NSWindowDidResignKeyNotification, window) { windowInfo.isWindowFocused = false }
        observe(NSWindowDidChangeBackingPropertiesNotification, window) {
            scene.density = Density(window.backingScaleFactor.toFloat())
            render()
        }
        windowInfo.isWindowFocused = window.isKeyWindow()
        appearanceChanged()
        scene.setContent {
            MacTheme(isDark) {
                CompositionLocalProvider(LocalHostView provides view, LocalTips provides { view.toolTip = it }) {
                    Box(windowMover, propagateMinConstraints = true) { if (onContentSize == null) content() else Fitting() }
                }
            }
        }
        owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    private fun observe(name: String?, window: NSWindow, action: () -> Unit) {
        observers += NSNotificationCenter.defaultCenter.addObserverForName(name, window, NSOperationQueue.mainQueue) { action() }
    }

    internal fun appearanceChanged() {
        val best = view.effectiveAppearance.bestMatchFromAppearancesWithNames(listOf(NSAppearanceNameAqua, NSAppearanceNameDarkAqua))
        isDark = best == NSAppearanceNameDarkAqua
    }

    /** The view can't be used again. */
    fun close() {
        if (isClosed) return
        isClosed = true
        observers.forEach(NSNotificationCenter.defaultCenter::removeObserver)
        owner.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        owner.viewModelStore.clear()
        if (isAttached) skia.detach()
        scene.close()
        recomposer.close()
    }

    /** Measures the content as if the window had room for it, and lets the window follow. */
    @Composable
    private fun Fitting() {
        Layout(content) { measurables, constraints ->
            val limit = Constraints(maxWidth = maxWidth.dp.roundToPx(), maxHeight = maxHeight().dp.roundToPx())
            val shown = measurables.map { it.measure(limit) }
            report(IntSize(shown.maxOfOrNull { it.width } ?: 0, shown.maxOfOrNull { it.height } ?: 0))
            layout(constraints.maxWidth, constraints.maxHeight) { shown.forEach { it.place(0, 0) } }
        }
    }

    private fun report(size: IntSize) {
        if (size == reported || size.width == 0 || size.height == 0) return
        reported = size
        val density = scene.density.density.toDouble()
        // Resizing the window draws again, which must not happen inside of a frame.
        NSOperationQueue.mainQueue.addOperationWithBlock {
            if (!isClosed) onContentSize?.invoke(size.width / density, size.height / density)
        }
    }

    /** What the view shows now, as a PNG, on [background] because the window's material isn't ours to draw. */
    fun snapshot(background: Int): ByteArray? {
        val scale = scene.density.density
        val (width, height) = view.bounds.useContents { (size.width * scale).toInt() to (size.height * scale).toInt() }
        val surface = Surface.makeRasterN32Premul(width, height)
        surface.canvas.clear(background)
        renderer.onRender(surface.canvas, width, height, frameTime + 1, isWindow = false)
        return surface.makeImageSnapshot().encodeToData(EncodedImageFormat.PNG)?.bytes
    }

    private val renderer = Renderer()
    private var frameTime = 0L

    private inner class Renderer : SkikoRenderDelegate {
        private val holder = SkiaCanvasHolder()

        override fun onRender(canvas: Canvas, width: Int, height: Int, nanoTime: Long) =
            onRender(canvas, width, height, nanoTime, isWindow = true)

        fun onRender(canvas: Canvas, width: Int, height: Int, nanoTime: Long, isWindow: Boolean) {
            if (isClosed) return
            frameTime = nanoTime
            // Skiko starts every frame white. The window's material shines through ours.
            if (isWindow) canvas.clear(Color.TRANSPARENT)
            val size = IntSize(width, height)
            windowInfo.containerSize = size
            windowInfo.containerDpSize = with(scene.density) { DpSize(width.toDp(), height.toDp()) }
            scene.size = size
            with(rendering) { holder.drawInto(canvas) { scene.render(recomposer, this@drawInto, nanoTime) } }
            if (isWindow) accessibility.rendered(view)
        }
    }

    private inner class Context : PlatformContext.Empty() {
        override val screenReader get() = accessibility
        override val semanticsOwnerListener get() = accessibility
        override val windowInfo: WindowInfo get() = this@ComposeHost.windowInfo
        override val architectureComponentsOwner get() = owner
        override val isWindowTransparent get() = true

        override fun setPointerIcon(pointerIcon: PointerIcon) = cursorOf(pointerIcon).set()

        override fun requestFocus(): Boolean = view.window?.makeFirstResponder(view) ?: false

        override suspend fun startInputMethod(request: PlatformTextInputMethodRequest): Nothing {
            textInput.start(request)
            try {
                awaitCancellation()
            } finally {
                textInput.stop(request)
            }
        }

        override fun convertLocalToScreenPosition(localPosition: Offset): Offset {
            // The scene asks once while it is made, before it and the view exist.
            if (!isAttached) return localPosition
            val scale = scene.density.density
            return view.onScreen(localPosition.x / scale.toDouble(), localPosition.y / scale.toDouble())
        }
    }

    internal fun key(event: NSEvent, type: KeyEventType): Boolean {
        if (isClosed) return false
        val flags = event.modifierFlags
        return scene.sendKeyEvent(
            KeyEvent(
                key = Key(event.keyCode.toLong()),
                type = type,
                codePoint = event.characters?.firstOrNull()?.code ?: 0,
                isCtrlPressed = flags and NSEventModifierFlagControl != 0uL,
                isMetaPressed = flags and NSEventModifierFlagCommand != 0uL,
                isAltPressed = flags and NSEventModifierFlagOption != 0uL,
                isShiftPressed = flags and NSEventModifierFlagShift != 0uL,
                nativeEvent = event,
            ),
        )
    }

    internal fun pointer(event: NSEvent, type: PointerEventType, button: PointerButton? = null) {
        if (isClosed || !isAttached) return
        val scale = scene.density.density
        val height = view.bounds.useContents { size.height }
        val at = view.convertPoint(event.locationInWindow, fromView = null)
            .useContents { Offset((x * scale).toFloat(), ((height - y) * scale).toFloat()) }
        val native = if (type == PointerEventType.Scroll) event.inPixels(scale) else event
        isOnNothing = false
        scene.sendPointerEvent(
            eventType = type,
            position = at,
            scrollDelta = Offset(event.deltaX.toFloat(), event.deltaY.toFloat()),
            keyboardModifiers = event.modifiers(),
            nativeEvent = native,
            button = button,
        )
        if (type != PointerEventType.Press || button != PointerButton.Primary || !isOnNothing) return
        // AppKit keeps the end of the drag for itself, so Compose gets it from here.
        view.window?.performWindowDragWithEvent(event)
        scene.sendPointerEvent(eventType = PointerEventType.Release, position = at, button = button)
    }

    /** Set by a press that no control took. */
    private var isOnNothing = false

    private val windowMover: Modifier = if (!movesWindow) Modifier else Modifier.pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown()
            isOnNothing = true
        }
    }

    /** Compose takes a trackpad's points for pixels, so on a Retina display it scrolls at half speed. */
    private fun NSEvent.inPixels(scale: Float): NSEvent {
        if (!hasPreciseScrollingDeltas || scale == 1f) return this
        val copy = CGEventCreateCopy(CGEvent) ?: return this
        for (axis in listOf(kCGScrollWheelEventPointDeltaAxis1, kCGScrollWheelEventPointDeltaAxis2)) {
            CGEventSetDoubleValueField(copy, axis, CGEventGetDoubleValueField(copy, axis) * scale)
        }
        return (NSEvent.eventWithCGEvent(copy) ?: this).also { CFRelease(copy) }
    }
}

private fun NSEvent.modifiers() = PointerKeyboardModifiers(
    isCtrlPressed = modifierFlags and NSEventModifierFlagControl != 0uL,
    isMetaPressed = modifierFlags and NSEventModifierFlagCommand != 0uL,
    isAltPressed = modifierFlags and NSEventModifierFlagOption != 0uL,
    isShiftPressed = modifierFlags and NSEventModifierFlagShift != 0uL,
)

private fun cursorOf(icon: PointerIcon): NSCursor = when (icon) {
    PointerIcon.Hand -> NSCursor.pointingHandCursor
    PointerIcon.Text -> NSCursor.IBeamCursor
    PointerIcon.Crosshair -> NSCursor.crosshairCursor
    else -> NSCursor.arrowCursor
}

private class HostWindowInfo : WindowInfo {
    override var isWindowFocused by mutableStateOf(false)
    override var containerSize by mutableStateOf(IntSize.Zero)
    override var containerDpSize by mutableStateOf(DpSize(0.dp, 0.dp))
}
