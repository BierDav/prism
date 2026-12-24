// Other apps' media sessions, as media_control and set_volume use them: what
// plays, from which app, and whether it is cast to another device (remote
// playback, whose volume is the receiver's, not the phone's). Reading them
// takes Prism's notification listener (PrismNotificationListener); without
// it there are none, and media_control falls back to media keys. Choosing
// among them is core/MediaPick.kt's.

package at.quickme.prism

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.IBinder
import android.service.media.MediaBrowserService
import android.util.Log
import at.quickme.prism.assistant.core.MediaSessionInfo

object MediaSessions {
    private const val TAG = "PrismMedia"
    /** Its session is a headset's button during a call, Live's too, and comes first then. Nothing plays in it. */
    internal const val TELECOM = "com.android.server.telecom"

    /** A session as MediaPick sees it, and its controller to act on. */
    class Session(val info: MediaSessionInfo, val controller: MediaController)

    /** Whether Prism may read the sessions (its notification listener is allowed). */
    fun readable(c: Context): Boolean = PrismNotificationListener.granted(c)

    /** The active sessions, most recent first (as Android lists them); empty when Prism may not read them. */
    fun list(c: Context): List<Session> {
        if (!readable(c)) return emptyList()
        val controllers = try {
            c.getSystemService(MediaSessionManager::class.java).getActiveSessions(PrismNotificationListener.component(c))
        } catch (e: SecurityException) {
            Log.w(TAG, "reading media sessions: $e")
            return emptyList()
        }
        return controllers.filter { it.packageName != c.packageName && it.packageName != TELECOM }.map { Session(info(c, it), it) }
    }

    private fun info(c: Context, m: MediaController): MediaSessionInfo {
        val meta = m.metadata
        return MediaSessionInfo(
            app = label(c, m.packageName),
            pkg = m.packageName,
            playing = m.playbackState?.state.let { it == PlaybackState.STATE_PLAYING || it == PlaybackState.STATE_BUFFERING },
            remote = m.playbackInfo.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE,
            title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
            artist = (meta?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)).orEmpty(),
        )
    }

    /**
     * Shows Prism to the app with package [pkg], before it is asked for
     * anything. Android hides apps from each other, and a media3 player that
     * can't look a controller up drops what it asks for without a word. An app
     * sees whoever binds its service; one that doesn't run isn't started.
     */
    fun introduce(c: Context, pkg: String) {
        val service = MEDIA_SERVICES.firstNotNullOfOrNull { c.packageManager.queryIntentServices(Intent(it).setPackage(pkg), 0).firstOrNull()?.serviceInfo } ?: return
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {}
            override fun onServiceDisconnected(name: ComponentName) {}
        }
        try {
            c.bindService(Intent().setClassName(service.packageName, service.name), connection, 0)
        } catch (e: SecurityException) {
            Log.w(TAG, "$pkg doesn't let itself be bound: ${e.message}")
        } finally {
            // Bound or not: Android keeps the connection until told.
            c.unbindService(connection)
        }
    }

    private val MEDIA_SERVICES = listOf("androidx.media3.session.MediaSessionService", "androidx.media3.session.MediaLibraryService", MediaBrowserService.SERVICE_INTERFACE)

    /** The name of the app with package [pkg]. */
    fun label(c: Context, pkg: String): String = try {
        val pm = c.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        pkg
    }
}
