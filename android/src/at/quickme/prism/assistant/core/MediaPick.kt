// What plays on the phone, as the assistant talks about it: the media
// sessions the notification listener lets Prism see (MediaSessions.kt), local
// or cast to another device, and which one the owner means ("pause Spotify",
// "turn the cast down"). No Android here (tested on a plain JVM:
// android/test/CallGuardTest.kt).

package at.quickme.prism.assistant.core

/** A media session: its app's name and package, whether it plays, whether it is cast (remote playback), and what it plays. */
data class MediaSessionInfo(
    val app: String,
    val pkg: String,
    val playing: Boolean,
    val remote: Boolean = false,
    val title: String = "",
    val artist: String = "",
)

object MediaPick {
    /**
     * The session [app] names (its name or package, whole or in part), else
     * any; one that plays first. [remote]: only cast ones. Null when none is
     * left.
     */
    fun pick(sessions: List<MediaSessionInfo>, app: String?, remote: Boolean = false): MediaSessionInfo? {
        val pool = if (remote) sessions.filter { it.remote } else sessions
        val q = app?.trim()?.lowercase().orEmpty()
        val named = if (q.isEmpty()) pool else {
            pool.filter { it.app.lowercase() == q || it.pkg.lowercase() == q }
                .ifEmpty { pool.filter { q in it.app.lowercase() || q in it.pkg.lowercase() } }
        }
        return named.firstOrNull { it.playing } ?: named.firstOrNull()
    }

    /** "Spotify: \"Song\" by Artist, playing, cast to another device". */
    fun describe(s: MediaSessionInfo): String = buildString {
        append(s.app)
        if (s.title.isNotBlank()) {
            append(": \"").append(s.title.trim()).append('"')
            if (s.artist.isNotBlank()) append(" by ").append(s.artist.trim())
        }
        append(if (s.playing) ", playing" else ", paused")
        if (s.remote) append(", cast to another device")
    }

    /** What plays, one session a line, for media_control's status. */
    fun list(sessions: List<MediaSessionInfo>): String =
        if (sessions.isEmpty()) "Nothing is playing, and no app has paused media." else sessions.joinToString("\n") { describe(it) }
}
