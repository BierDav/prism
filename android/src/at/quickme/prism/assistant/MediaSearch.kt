// Asking any media app to play something by name (media_control's query), the
// way Android offers it to assistants, tried in this order:
//
// 1. the app's media session, when it has one that takes a search
//    (PlaybackState.ACTION_PLAY_FROM_SEARCH);
// 2. its media browser service, which starts the app without a window and
//    gives its session (what Android Auto and Wear connect to);
// 3. its activity for MEDIA_PLAY_FROM_SEARCH, which opens the app. Only when
//    it has neither of the others: Live often runs with nothing in front.
//
// None of them says what the app found: whether something plays is seen from
// its session (MediaPlaybacks.play).

package at.quickme.prism.assistant

import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.service.media.MediaBrowserService
import at.quickme.prism.Log
import at.quickme.prism.MediaSessions
import at.quickme.prism.assistant.core.MediaPick
import at.quickme.prism.assistant.core.ToolArgumentException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal object MediaSearch {
    private const val TAG = "PrismMedia"
    private const val CONNECT_MS = 15_000L
    /** How long the app's service stays bound after the asking: it plays, and so runs by itself, long before. */
    private const val BOUND_MS = 60_000L

    /** What is looked for, as the tool names it, with its content type and the extra that names it. */
    @Suppress("DEPRECATION") // Playlists: Android's assistants still ask for them by this type.
    private val KINDS = mapOf(
        "artist" to (MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE to MediaStore.EXTRA_MEDIA_ARTIST),
        "album" to (MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE to MediaStore.EXTRA_MEDIA_ALBUM),
        "playlist" to (MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE to MediaStore.EXTRA_MEDIA_PLAYLIST),
    )
    val kinds: Array<String> get() = KINDS.keys.toTypedArray()

    /** The app to ask: the one [name] means, else the one that played last here; its package. */
    fun app(c: Context, name: String?): String {
        val apps = apps(c)
        if (name != null) return MediaPick.named(apps, name)
            ?: throw ToolArgumentException("No app called \"$name\" plays by name. These do: ${apps.keys.sorted().joinToString(", ")}.")
        val last = MediaSessions.list(c).firstOrNull { it.info.pkg in apps.values }?.info?.pkg
        return last ?: apps.values.singleOrNull() ?: throw ToolArgumentException(
            if (apps.isEmpty()) "No app on this phone plays by name."
            else "Name the app to play it in: ${apps.keys.sorted().joinToString(", ")}. Ask the owner which one, unless they said.",
        )
    }

    /** The apps that may be asked, by name. */
    private fun apps(c: Context): Map<String, String> {
        val pm = c.packageManager
        val packages = MediaSessions.list(c).filter { it.controller.searches }.map { it.info.pkg } +
            pm.queryIntentServices(Intent(MediaBrowserService.SERVICE_INTERFACE), 0).map { it.serviceInfo.packageName } +
            pm.queryIntentActivities(Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH), 0).map { it.activityInfo.packageName }
        return packages.distinct().filter { it != c.packageName }.associateBy { MediaSessions.label(c, it) }
    }

    /** Asks [pkg] to play what [query] names ([kind]: only an artist, say). Main thread. */
    suspend fun ask(c: Context, pkg: String, query: String, kind: String?) {
        val extras = Bundle().apply {
            val (type, name) = KINDS[kind] ?: ("vnd.android.cursor.item/*" to null)
            putString(MediaStore.EXTRA_MEDIA_FOCUS, type)
            if (name != null) putString(name, query)
            putString(SearchManager.QUERY, query)
        }
        val session = MediaSessions.list(c).firstOrNull { it.info.pkg == pkg && it.controller.searches }?.controller
        val controller = session ?: browse(c, pkg)
        if (controller != null) {
            Log.i(TAG, "asked $pkg to play by name, through its ${if (session != null) "session" else "browser service"}")
            return controller.transportControls.playFromSearch(query, extras)
        }
        val open = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(pkg).putExtras(extras)
        if (open.resolveActivity(c.packageManager) == null) throw IllegalStateException("${MediaSessions.label(c, pkg)} doesn't let Prism play by name")
        Log.i(TAG, "asked $pkg to play by name, through its activity")
        c.launch(open)
    }

    private val MediaController.searches get() = (playbackState?.actions ?: 0) and PlaybackState.ACTION_PLAY_FROM_SEARCH != 0L

    /** [pkg]'s session through its browser service; null when it has none, or lets Prism not in. */
    private suspend fun browse(c: Context, pkg: String): MediaController? {
        val service = c.packageManager.queryIntentServices(Intent(MediaBrowserService.SERVICE_INTERFACE).setPackage(pkg), 0)
            .firstOrNull()?.serviceInfo ?: return null
        val connected = CompletableDeferred<Boolean>()
        val browser = MediaBrowser(c, ComponentName(service.packageName, service.name), object : MediaBrowser.ConnectionCallback() {
            override fun onConnected() { connected.complete(true) }
            override fun onConnectionFailed() { connected.complete(false) }
        }, null)
        browser.connect()
        if (withTimeoutOrNull(CONNECT_MS) { connected.await() } != true) {
            Log.w(TAG, "$pkg's browser service didn't let Prism in")
            browser.disconnect()
            return null
        }
        Handler(Looper.getMainLooper()).postDelayed(browser::disconnect, BOUND_MS)
        return MediaController(c, browser.sessionToken)
    }
}
