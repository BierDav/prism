// Where the watch's costly work runs: on the phone while it can have it, on
// the watch only when it can't. One place decides that, for every feature
// that has such work (watch/PhoneTasks.kt lists them). A task is one function
// that both devices have, so there is no second version of it for the watch,
// and code that both run (shell/Signal.kt, Updater.kt) calls it the same way
// on the phone, where it simply runs.
//
// No Android here: the tests run it on the JVM (PhoneFirstTest.kt).

package at.quickme.prism.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.IOException

/** How a value crosses to the other device and back. */
class Wire<T>(val encode: (T) -> ByteArray, val decode: (ByteArray) -> T) {
    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        /** Bytes as they are. */
        val bytes = Wire<ByteArray>({ it }, { it })

        fun <T> json(s: KSerializer<T>) = Wire<T>(
            { json.encodeToString(s, it).toByteArray() },
            { json.decodeFromString(s, String(it)) },
        )
    }
}

/**
 * Work the watch may hand to the phone, known to both by [name].
 *
 * [alsoHere]: the watch can do it too. It does when the phone isn't in range
 * or didn't answer within [timeoutMs]; then the phone may have done it all the
 * same, so such a task must bear running twice. Without, only the phone can
 * (it has the replica, the credentials), and the watch says so.
 */
class PhoneTask<C, I, O>(
    val name: String,
    val input: Wire<I>,
    val output: Wire<O>,
    val alsoHere: Boolean,
    val timeoutMs: Long = 45_000,
    private val work: suspend (C, I) -> O,
) {
    suspend fun run(c: C, input: I): O = work(c, input)

    /** [run] for the other device: its [payload] in, the answer's out. */
    suspend fun serve(c: C, payload: ByteArray): ByteArray = output.encode(run(c, input.decode(payload)))
}

/** No phone took the task, and the watch can't do it itself. */
class PhoneAway : IOException("The phone isn't connected.")

/** The phone took the task and failed, or, for one only it can do, didn't answer in time: it may be done all the same. */
class PhoneTaskFailed(message: String) : IOException(message)

/**
 * [isWatch]: whether this is the watch, else the task just runs. [phone] has
 * the phone run a task on a payload: its answer's, or null when no phone took
 * it or, for one the watch can do too, answered in time; else throws
 * [PhoneTaskFailed].
 */
class PhoneFirst<C>(
    private val isWatch: (C) -> Boolean,
    private val phone: suspend (c: C, task: PhoneTask<C, *, *>, payload: ByteArray) -> ByteArray?,
) {
    /** How many tasks the phone did for the watch, and how many the watch did itself (the metrics). */
    @Volatile var byPhone = 0L
        private set
    @Volatile var byWatch = 0L
        private set

    /** Runs [task] where it costs the watch least. */
    suspend fun <I, O> run(c: C, task: PhoneTask<C, I, O>, input: I): O {
        if (!isWatch(c)) return task.run(c, input)
        phone(c, task, task.input.encode(input))?.let {
            byPhone++
            return try {
                task.output.decode(it)
            } catch (e: IllegalArgumentException) {
                throw PhoneTaskFailed("The phone's answer can't be read: ${e.message}")
            }
        }
        if (!task.alsoHere) throw PhoneAway()
        byWatch++
        return task.run(c, input)
    }
}
