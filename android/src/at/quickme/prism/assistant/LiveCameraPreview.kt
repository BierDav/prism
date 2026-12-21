// What GPT-Live sees: the camera's own track, edge to edge behind the
// composer (overlay and full screen alike), as Gemini Live shows it. A
// TextureView rather than a SurfaceView, so the overlay draws over it and
// knows when its first frame is on screen.

package at.quickme.prism.assistant

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/**
 * The camera [rtc] sends, filling [modifier]'s bounds (cropped, never
 * letterboxed). [onShowing] runs once its first frame is on screen: until
 * then it is see-through, so the overlay switches to it then, not before.
 */
@Composable
internal fun LiveCameraPreview(rtc: LiveRtc, mirror: Boolean, modifier: Modifier = Modifier, onShowing: () -> Unit = {}) {
    val showing by rememberUpdatedState(onShowing)
    AndroidView(
        factory = { LiveCameraView(it) { showing() } },
        modifier = modifier,
        update = { it.bind(rtc, mirror) },
        onRelease = { it.release() },
    )
}

private class LiveCameraView(context: Context, private val onShowing: () -> Unit) : TextureView(context), TextureView.SurfaceTextureListener, VideoSink {
    private val renderer = EglRenderer("live-preview")
    private var rtc: LiveRtc? = null
    private var shown = false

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

    // On the main thread, as a frame the renderer drew reaches the screen.
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (shown) return
        shown = true
        onShowing()
    }
}
