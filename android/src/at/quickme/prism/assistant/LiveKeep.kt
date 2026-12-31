// A Live whose process Android ended comes back (docs/assistant-audio.md,
// "Updates and restarts"): an update or a reinstall over the app replaces the
// process mid-call, and Android may take it for its memory. What is needed to
// go on is on the phone from the start of the call to its end: which chat,
// since when, muted or not, and what tasks have yet to say. The session to
// the gateway dies with the process; a new one gets the chat, as after a lost
// network. No audio is ever kept.
//
// What decides has no Android in it (tested on a plain JVM:
// android/test/LiveResumeTest.kt).

package at.quickme.prism.assistant

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Process
import android.provider.Settings
import at.quickme.prism.Log
import at.quickme.prism.shared.LiveInboxItem
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The Live under way, as the phone keeps it. */
@Serializable
internal data class LiveSaved(
    val conversation: String,
    /** When it began (wall clock, ms), for its timer. */
    val startedAt: Long,
    val muted: Boolean,
    /** It made way for media: it comes back paused, waiting for the owner to pause [app] (its package; null: to reopen or end Live). */
    val paused: Boolean = false,
    val app: String? = null,
    /** What tasks came to meanwhile. */
    val during: List<String> = emptyList(),
    /** Nothing was said in the chat yet: then it isn't stored anywhere (ConversationStore). */
    val blank: Boolean = false,
    /** Android's boot and the process it ran in. */
    val boot: Int,
    val pid: Int,
    /** When it last came back (wall clock, ms), 0 if it never had to. */
    val resumedAt: Long = 0,
    val tasks: List<Task> = emptyList(),
    /** What the owner said last came after [tasks], and nothing has answered it. */
    val open: Boolean = false,
) {
    /** A task that hasn't told the owner what it came to. */
    @Serializable
    data class Task(
        /** What the owner asked for. */
        val asked: String,
        /** What it came to; null while it ran. */
        val result: String? = null,
        /** How much of [result] was said (LiveReplies), and whether the chat has it. */
        val next: Int = 0,
        val begun: Boolean = false,
        val read: List<LiveInboxItem> = emptyList(),
        /** Nothing to say: only a session that hands the task on again gets [result]. */
        val silent: Boolean = false,
    )
}

/** Whether a Live whose process ended comes back by itself. */
internal object LiveResume {
    enum class End { Updated, Stopped, Crashed, Killed }

    /** How and when (wall clock, ms) the process ended. */
    data class Death(val end: End, val at: Long)

    /** After this long, a microphone that opens by itself would be a surprise. */
    const val LATE_MS = 10 * 60_000L
    /** A crash this soon after coming back would only come again. */
    const val CRASH_LOOP_MS = 2 * 60_000L

    /** Why [saved] stays ended, or null. [updated]: Android says that the app was just replaced. [asked]: the owner tapped to go on. */
    fun refusal(saved: LiveSaved, boot: Int, updated: Boolean, asked: Boolean, death: Death?, now: Long): String? = when {
        saved.boot != boot -> "reboot"
        asked -> null
        death == null -> if (updated) null else "unknown"
        !updated && death.end == End.Stopped -> "stopped"
        !updated && death.end == End.Crashed && saved.resumedAt > 0 && death.at - saved.resumedAt < CRASH_LOOP_MS -> "crash_loop"
        now - death.at > LATE_MS -> "late"
        else -> null
    }

    /**
     * What the owner asked for that nothing has answered, if they asked it
     * [last] in the chat (role and text). Not what a task was doing: that isn't done again.
     */
    fun unanswered(saved: LiveSaved, last: Pair<String, String>?): String? =
        last?.takeIf { it.first == "user" && (saved.open || saved.tasks.isEmpty()) }?.second

    /** What Android's exit record says. Before Android 14 an update shows as a stop, with the installer in its [description]. */
    fun end(reason: Int, description: String?): End = when (reason) {
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> End.Updated
        ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED ->
            if (description.orEmpty().contains("installPackage")) End.Updated else End.Stopped
        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR -> End.Crashed
        else -> End.Killed
    }
}

/** Where [LiveSaved] is kept. */
internal object LiveKeep {
    private const val CALL = "call"
    private val json = Json { ignoreUnknownKeys = true }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("prism-live-call", Context.MODE_PRIVATE)

    /** [now]: on the disk before this returns. Muted a moment before the process ends, Live mustn't come back listening. */
    fun save(c: Context, saved: LiveSaved, now: Boolean = false) {
        prefs(c).edit().putString(CALL, json.encodeToString(LiveSaved.serializer(), saved)).let { if (now) it.commit() else it.apply() }
    }

    fun load(c: Context): LiveSaved? = prefs(c).getString(CALL, null)?.let { text ->
        runCatching { json.decodeFromString(LiveSaved.serializer(), text) }
            .onFailure { Log.w("PrismLive", "the kept Live can't be read", it) }
            .getOrNull()
    }

    fun clear(c: Context) {
        prefs(c).edit().remove(CALL).apply()
    }

    fun boot(c: Context): Int = Settings.Global.getInt(c.contentResolver, Settings.Global.BOOT_COUNT, 0)

    fun pid(): Int = Process.myPid()

    /** How the process [saved] ran in ended, once Android has it written down. */
    fun death(c: Context, saved: LiveSaved): LiveResume.Death? =
        c.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(c.packageName, saved.pid, 1)
            .firstOrNull()?.let { LiveResume.Death(LiveResume.end(it.reason, it.description), it.timestamp) }
}
