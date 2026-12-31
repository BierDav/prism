// The overlay's + menu (AssistAttach.kt) with its three tiles, the camera it
// opens in place (AssistCamera.kt) over the live app, and a setting card
// whose switch the owner flipped back by hand (core/Toggles.kt). The camera's
// preview is a picture here: no camera on the build machine.

package at.quickme.prism.previews

import android.graphics.Bitmap
import android.graphics.Canvas as NativeCanvas
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import at.quickme.prism.AssistComposer
import at.quickme.prism.AttachActions
import at.quickme.prism.AttachMenu
import at.quickme.prism.CameraSheet
import at.quickme.prism.CircleToAttachOverlay
import at.quickme.prism.Tab
import at.quickme.prism.assistant.AssistantTranscript
import at.quickme.prism.assistant.core.Event
import at.quickme.prism.assistant.core.SettingCard
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.Transcript
import at.quickme.prism.core.CircleSelect
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** What the camera might see: a desk by a window, drawn. */
@Composable
private fun SampleViewfinder(modifier: Modifier) {
    Canvas(modifier.background(Brush.verticalGradient(listOf(Color(0xFF9FB4C7), Color(0xFF5E6E7E), Color(0xFF3B2F2A))))) {
        val w = size.width
        val h = size.height
        // The window's light, the desk, a mug and a notebook.
        drawRect(Color(0xFFE8EEF3).copy(alpha = 0.55f), Offset(w * 0.08f, h * 0.06f), Size(w * 0.5f, h * 0.36f))
        drawRect(Color(0xFF6D4C3D), Offset(0f, h * 0.62f), Size(w, h * 0.38f))
        drawRoundRect(Color(0xFFF1EDE4), Offset(w * 0.14f, h * 0.68f), Size(w * 0.42f, h * 0.2f), CornerRadius(12f))
        drawRoundRect(Color(0xFFD94F3D), Offset(w * 0.64f, h * 0.55f), Size(w * 0.18f, h * 0.17f), CornerRadius(18f))
        drawCircle(Color(0xFF2B1E18), w * 0.07f, Offset(w * 0.73f, h * 0.565f))
    }
}

/** The + menu: Camera, Photos, Files and Circle. */
@PartPreviews
@Composable
private fun AttachMenuPreview() = Part {
    at.quickme.prism.GeminiColors {
        Box(Modifier.background(BottomSheetDefaults.ScrimColor).padding(12.dp)) {
            AttachMenu(remember { AttachActions({}, {}, {}, circle = {}) }, Modifier.fillMaxWidth())
        }
    }
}

/** The camera in the + menu, above the input card, over the live app. */
@ScreenPreviews
@Composable
private fun CameraSheetPreview() = Themed {
    Box(Modifier.fillMaxSize()) {
        SampleHome(Tab.Alerts)
        Box(Modifier.fillMaxSize().background(BottomSheetDefaults.ScrimColor))
        at.quickme.prism.GeminiColors {
            AssistComposer(
                text = "", onText = {}, canSend = true, sending = false, onSend = {}, animate = false, onMic = {},
                attach = remember {
                    AttachActions({}, {}, {}, cameraSheet = {
                        CameraSheet(
                            viewfinder = { m -> SampleViewfinder(m) },
                            busy = false, error = null, onShutter = {}, onFlip = {}, onClose = {},
                        )
                    })
                },
                menuOpen = true,
                selectors = {},
                modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 8.dp).padding(bottom = 8.dp).fillMaxWidth(),
            )
        }
    }
}

/**
 * Do Not Disturb, which the assistant switched on and the owner switched
 * back off on its card: the card shows the state now, its switch still
 * live; the flashlight's card as the assistant left it.
 */
@PartPreviews
@Composable
private fun ToggledCardPreview() = Part {
    val t = remember {
        val ran = listOf(
            Event.Said("Flashlight on and do not disturb"),
            Event.ToolStarted("f", Tools.FLASHLIGHT, Tools.label(Tools.FLASHLIGHT)),
            Event.ToolFinished("f", Tools.FLASHLIGHT, "Flashlight on.", SettingCard("flashlight", "Flashlight", "On", true)),
            Event.ToolStarted("d", Tools.DND, Tools.label(Tools.DND)),
            Event.ToolFinished("d", Tools.DND, "Do Not Disturb is on.", SettingCard("dnd", "Do Not Disturb", "On", true)),
            Event.Answer("The flashlight is on and Do Not Disturb too."),
        ).fold(Transcript()) { acc, e -> acc.after(e) }
        // The owner's tap on the Do Not Disturb card (AssistantSession.toggle).
        ran.withCard("tool:d", SettingCard("dnd", "Do Not Disturb", "Off", false))
    }
    at.quickme.prism.GeminiColors {
        Box(Modifier.background(BottomSheetDefaults.ScrimColor).padding(12.dp)) {
            AssistantTranscript(
                t, running = false, statuses = emptyList(), onNew = {}, onAction = null, modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** A sample frozen screen (article cards + photo hero) for Circle to Attach previews. */
@Composable
private fun rememberSampleScreen(): ImageBitmap = remember {
    val w = 412
    val h = 915
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val c = NativeCanvas(bmp)
    val p = Paint(Paint.ANTI_ALIAS_FLAG)
    // Light app feed background.
    c.drawColor(0xFFF4F6FA.toInt())
    // Top app bar.
    p.color = 0xFFFFFFFF.toInt()
    c.drawRect(0f, 0f, w.toFloat(), 116f, p)
    p.color = 0xFF1F2937.toInt()
    c.drawRoundRect(RectF(24f, 62f, 180f, 84f), 11f, 11f, p)
    // Hero card with warm photo block.
    p.color = 0xFFFFFFFF.toInt()
    c.drawRoundRect(RectF(20f, 136f, w - 20f, 480f), 24f, 24f, p)
    p.color = 0xFF2B6CB0.toInt()
    c.drawRoundRect(RectF(36f, 152f, w - 36f, 360f), 16f, 16f, p)
    p.color = 0xFFE6A23C.toInt()
    c.drawCircle(w * 0.56f, 245f, 54f, p)
    p.color = 0xFF2F855A.toInt()
    c.drawRoundRect(RectF(72f, 285f, w - 72f, 344f), 12f, 12f, p)
    // Card text lines.
    p.color = 0xFF1F2937.toInt()
    c.drawRoundRect(RectF(36f, 382f, 270f, 404f), 8f, 8f, p)
    p.color = 0xFF6B7280.toInt()
    c.drawRoundRect(RectF(36f, 418f, 340f, 434f), 6f, 6f, p)
    c.drawRoundRect(RectF(36f, 444f, 220f, 460f), 6f, 6f, p)
    // Second card.
    p.color = 0xFFFFFFFF.toInt()
    c.drawRoundRect(RectF(20f, 504f, w - 20f, 760f), 24f, 24f, p)
    p.color = 0xFFD94F3D.toInt()
    c.drawRoundRect(RectF(36f, 524f, 148f, 636f), 16f, 16f, p)
    p.color = 0xFF1F2937.toInt()
    c.drawRoundRect(RectF(168f, 536f, 364f, 558f), 8f, 8f, p)
    p.color = 0xFF6B7280.toInt()
    c.drawRoundRect(RectF(168f, 574f, 348f, 590f), 6f, 6f, p)
    c.drawRoundRect(RectF(168f, 602f, 290f, 618f), 6f, 6f, p)
    c.drawRoundRect(RectF(36f, 664f, 364f, 682f), 6f, 6f, p)
    c.drawRoundRect(RectF(36f, 696f, 310f, 714f), 6f, 6f, p)
    bmp.asImageBitmap()
}

/** Circle to Attach: idle entry with Aurora shimmer, top header scrim, and hint pill. */
@ScreenPreviews
@Composable
private fun CircleToAttachIdlePreview() = Themed {
    CircleToAttachOverlay(
        image = rememberSampleScreen(),
        animate = false,
        previewAgeMs = 450f,
    )
}

/** Circle to Attach: mid-circle drawing with 60-point expressive glow trail and 6 dp gradient stroke. */
@ScreenPreviews
@Composable
private fun CircleToAttachDrawingPreview() = Themed {
    // In the sample screen's 412 × 915 units, stretched to the screen as the overlay does.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val sx = constraints.maxWidth / 412f
        val sy = constraints.maxHeight / 915f
        val stroke = remember(sx, sy) {
            List(44) { i ->
                val angle = (-0.25 + (i / 43.0) * 1.65) * PI
                Offset((206f + cos(angle).toFloat() * 148f) * sx, (256f + sin(angle).toFloat() * 104f) * sy)
            }
        }
        CircleToAttachOverlay(
            image = rememberSampleScreen(),
            animate = false,
            previewStroke = stroke,
            previewAgeMs = 1200f,
        )
    }
}

/** Circle to Attach: settled selection box with 0.60 scrim, 12 dp cutout, 4 white corner brackets, and Attach pill. */
@ScreenPreviews
@Composable
private fun CircleToAttachSelectedPreview() = Themed {
    // The hero photo, in the sample screen's 412 × 915 units stretched to the screen.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val sx = constraints.maxWidth / 412f
        val sy = constraints.maxHeight / 915f
        val box = remember(sx, sy) { CircleSelect.Box(36f * sx, 152f * sy, 376f * sx, 360f * sy) }
        CircleToAttachOverlay(
            image = rememberSampleScreen(),
            animate = false,
            initialBox = box,
            previewAgeMs = 1400f,
        )
    }
}
