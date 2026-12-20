// What GPT-Live sees: the camera's own track, edge to edge behind the
// composer (overlay and full screen alike), as Gemini Live shows it. A
// TextureView rather than a SurfaceView, so the overlay can crossfade it
// with what it covers.

package at.quickme.prism.assistant

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/** The camera [rtc] sends, filling [modifier]'s bounds (cropped, never letterboxed). */
@Composable
internal fun LiveCameraPreview(rtc: LiveRtc, mirror: Boolean, modifier: Modifier = Modifier) {
    AndroidView(
        factory = { LiveCameraView(it) },
        modifier = modifier,
        update = { it.bind(rtc, mirror) },
        onRelease = { it.release() },
    )
}

private class LiveCameraView(context: Context) : TextureView(context), TextureView.SurfaceTextureListener, VideoSink {
    private val renderer = EglRenderer("live-preview")
    private var rtc: LiveRtc? = null

    init {
        renderer.init(LiveRtc.egl.eglBaseContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
        surfaceTextureListener = this
        isOpaque = false
    }

    fun bind(next: LiveRtc, mirror: Boolean) {
        if (rtc !== next) {
            rtc?.removePreview(this)
            rtc = next
            next.addPreview(this)
        }
        renderer.setMirror(mirror)
    }

    fun release() {
        rtc?.removePreview(this)
        rtc = null
        renderer.release()
    }

    override fun onFrame(frame: VideoFrame) = renderer.onFrame(frame)

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        renderer.setLayoutAspectRatio(width.toFloat() / height.coerceAtLeast(1))
        renderer.createEglSurface(surface)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        renderer.setLayoutAspectRatio(width.toFloat() / height.coerceAtLeast(1))
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        val released = java.util.concurrent.CountDownLatch(1)
        renderer.releaseEglSurface(released::countDown)
        released.await()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
}

/** Live's camera button: a video camera, outlined. */
internal val LiveVideoIcon: ImageVector by lazy {
    ImageVector.Builder("LiveVideo", 24.dp, 24.dp, 24f, 24f).path(
        fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f,
    ) {
        moveTo(4.5f, 6.5f)
        horizontalLineTo(13.5f)
        arcTo(2f, 2f, 0f, false, true, 15.5f, 8.5f)
        verticalLineTo(15.5f)
        arcTo(2f, 2f, 0f, false, true, 13.5f, 17.5f)
        horizontalLineTo(4.5f)
        arcTo(2f, 2f, 0f, false, true, 2.5f, 15.5f)
        verticalLineTo(8.5f)
        arcTo(2f, 2f, 0f, false, true, 4.5f, 6.5f)
        close()
        moveTo(15.5f, 10.5f)
        lineTo(21.5f, 7f)
        verticalLineTo(17f)
        lineTo(15.5f, 13.5f)
    }.build()
}
