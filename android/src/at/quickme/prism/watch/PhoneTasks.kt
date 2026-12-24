// What the phone does for the watch (core/PhoneFirst.kt decides where each
// runs): the list of such work, and how a task and its answer cross the link.
//
// New costly work that the watch would do goes here, as a function both
// devices have; its callers don't ask which device they are on.

package at.quickme.prism.watch

import android.content.Context
import android.util.Log
import at.quickme.prism.Metrics
import at.quickme.prism.Updater
import at.quickme.prism.core.PhoneFirst
import at.quickme.prism.core.PhoneTask
import at.quickme.prism.core.PhoneTaskFailed
import at.quickme.prism.core.Wire
import at.quickme.prism.shared.PrismClient
import at.quickme.prism.shell.Signal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

internal object PhoneTasks {
    private const val TAG = "PrismTasks"

    // --- Either device can: the phone while it is in Bluetooth's range ---

    /** Tells the cluster on the relay how this device's shell server is: whether the relay took it. */
    val SIGNAL = PhoneTask<Context, Signal.Message, Boolean>(
        "signal", wire(), wire(), alsoHere = true, timeoutMs = 90_000,
    ) { c, message -> Signal.tell(c, message) }

    /** The newest release on an update channel, or null when none is published. */
    val RELEASE = PhoneTask<Context, String, Updater.Release?>("release", wire(), wire(), alsoHere = true) { c, channel ->
        Updater.release(c, channel)
    }

    // --- Only the phone can: it has the replica, the workers and the credentials ---

    /** Pushes a remote-write body (snappy) to the telemetry endpoint. */
    val METRICS = PhoneTask<Context, ByteArray, MetricsResult>(
        "metrics", Wire.bytes, wire(), alsoHere = false, timeoutMs = 90_000,
    ) { c, body -> Metrics.post(c, body) }

    /** Answers an approval as the watch: what went wrong, or null. */
    val APPROVAL = PhoneTask<Context, ApprovalAnswer, String?>("approval", wire(), wire(), alsoHere = false, work = PhoneHub::approval)

    /** Answers a question as the watch: what went wrong, or null. */
    val QUESTION = PhoneTask<Context, QuestionAnswer, String?>("question", wire(), wire(), alsoHere = false, work = PhoneHub::question)

    /** An agent's latest steps, a reply to it or its stop. */
    val AGENT = PhoneTask<Context, AgentRequest, AgentReply>("agent", wire(), wire(), alsoHere = false, work = PhoneHub::agent)

    private val all = listOf(SIGNAL, RELEASE, METRICS, APPROVAL, QUESTION, AGENT).associateBy { it.name }

    val first = PhoneFirst<Context>(Watch::on, ::ask)

    /** Runs [task] on the phone while it can have it, else here if this device can. */
    suspend fun <I, O> run(c: Context, task: PhoneTask<Context, I, O>, input: I): O = first.run(c, task, input)

    // --- Across the link ---

    private const val DONE = "done"
    private const val FAILED = "failed"
    /** The phone runs an older Prism, which doesn't have the task. */
    private const val UNKNOWN = "unknown"

    private class Answer(val outcome: String, val data: ByteArray)

    /** What the watch asked, by the request's id. */
    private val asked = ConcurrentHashMap<String, CompletableDeferred<Answer>>()

    /** The watch asks: the phone's answer, or null when no phone took the task or, for one the watch can do too, answered in time. */
    private suspend fun ask(c: Context, task: PhoneTask<Context, *, *>, payload: ByteArray): ByteArray? {
        val id = PrismClient.requestId()
        val answer = CompletableDeferred<Answer>()
        asked[id] = answer
        try {
            // Through Google's servers it costs the watch no less than doing it.
            if (!Link.send(c, "${Watch.TASK}${task.name}/$id", payload, near = task.alsoHere)) return null
            val a = withTimeoutOrNull(task.timeoutMs) { answer.await() }
            if (a == null) {
                Log.w(TAG, "the phone didn't answer ${task.name}")
                // It may have done it all the same.
                if (!task.alsoHere) throw PhoneTaskFailed("The phone didn't answer in time.")
            }
            return when (a?.outcome) {
                DONE -> a.data
                FAILED -> throw PhoneTaskFailed(String(a.data))
                else -> null
            }
        } finally {
            asked.remove(id)
        }
    }

    /** The phone was asked: runs the task that [path] names and answers. */
    suspend fun serve(c: Context, path: String, payload: ByteArray) {
        val (name, id) = path.removePrefix(Watch.TASK).split('/').takeIf { it.size == 2 } ?: return
        val answer = try {
            all[name]?.let { Answer(DONE, it.serve(c, payload)) } ?: Answer(UNKNOWN, ByteArray(0))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$name for the watch: ${e.message}")
            Answer(FAILED, (e.message ?: "The phone couldn't do it.").toByteArray())
        }
        Link.send(c, "${Watch.TASK_DONE}$id/${answer.outcome}", answer.data)
    }

    /** The phone answered the request that [path] names. */
    fun answered(path: String, data: ByteArray) {
        val (id, outcome) = path.removePrefix(Watch.TASK_DONE).split('/').takeIf { it.size == 2 } ?: return
        asked.remove(id)?.complete(Answer(outcome, data))
    }
}
