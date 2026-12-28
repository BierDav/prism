package at.quickme.overdub.ui

import at.quickme.overdub.Module

/** Where the app's changes come from. */
internal sealed interface Source {
    /** The installed app with its published updates. */
    data object Installed : Source

    /** A computer that runs `overdub dev`, by its public key. */
    data class Computer(val key: String) : Source {
        /** The key is too long to compare as a whole. */
        val shortKey: String get() = "${key.take(8)}…${key.takeLast(6)}"
    }

    /** What a computer showed at some moment. It stays when the computer goes on. */
    class Snapshot(val number: Int, val from: Computer, val module: Module, val takenAt: Long) : Source
}

private val KEY = Regex("[a-f0-9]{64}")

/** The public key in what `overdub dev` prints, or in the key itself. Null if it is neither. */
internal fun computerKey(text: String): String? = text.trim().removePrefix("overdub://dev/").lowercase().takeIf(KEY::matches)
