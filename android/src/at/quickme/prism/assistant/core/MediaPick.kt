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
        val named = if (app.isNullOrBlank()) pool else named(pool, app) { it.app to it.pkg }
        return named.firstOrNull { it.playing } ?: named.firstOrNull()
    }

    /** The package of the one of [apps] (name to package) that [name] means; null when none does. */
    fun named(apps: Map<String, String>, name: String): String? = named(apps.toList(), name) { it }.firstOrNull()?.second

    private fun <T> named(all: List<T>, name: String, of: (T) -> Pair<String, String>): List<T> {
        val q = name.trim().lowercase()
        fun matches(one: T, how: (String) -> Boolean) = of(one).let { (app, pkg) -> how(app.lowercase()) || how(pkg.lowercase()) }
        return all.filter { matches(it) { n -> n == q } }.ifEmpty { all.filter { matches(it) { n -> q in n } } }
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
