package at.quickme.overdub.ui

import at.quickme.overdub.Module

/** Each name identifies a signed preview built for this installation. */
class TrackFeed(val list: suspend () -> List<String>, val fetch: suspend (String) -> ByteArray?)

/** Where the app's changes come from. */
internal sealed interface Source {
    /** The installed app with its published updates. */
    data object Installed : Source

    /** A verified alternative to the installed track, for this session only. */
    class Track(val name: String, val module: Module, val publishedAt: Long) : Source

    /** A checkout running overdub dev. Its public key is its identity, even on a shared Mac. */
    data class Computer(val key: String) : Source {
        val shortKey: String get() = "${key.take(8)}…${key.takeLast(6)}"
    }

    /** What a computer showed at some moment. It stays when the computer goes on. */
    class Snapshot(val number: Int, val from: Computer, val module: Module, val takenAt: Long) : Source
}

internal fun trackTitle(name: String): String =
    if (name.startsWith("pr-") && name.drop(3).toIntOrNull() != null) "PR #${name.drop(3)}" else name

internal val DEV_KEY = Regex("[a-f0-9]{64}")
