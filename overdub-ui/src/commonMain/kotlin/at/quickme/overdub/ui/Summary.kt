package at.quickme.overdub.ui

import androidx.compose.ui.graphics.vector.ImageVector

/** The state in a few words, for the bar, the top of the page and an app's own settings. */
class OverdubSummary internal constructor(
    val title: String,
    val detail: String,
    internal val icon: ImageVector,
    internal val isProblem: Boolean = false,
    internal val bar: String = title,
)

/** What needs a look comes first. */
val OverdubState.summary: OverdubSummary
    get() {
        val source = source
        return when {
            source is Source.Computer -> live(source)
            source is Source.Snapshot -> OverdubSummary("Snapshot ${source.number}", "Taken ${momentText(source.takenAt)} from ${nameOf(source.from)}", Icons.snapshot)
            problem != null && !isReady -> OverdubSummary(runningTitle, problem.orEmpty().replaceFirstChar { it.uppercase() }, Icons.problem, isProblem = true)
            isReady -> OverdubSummary("An update is ready", readyText, Icons.ready)
            !takesUpdates -> OverdubSummary("Development build", "Nobody publishes updates for it", Icons.overdub)
            else -> OverdubSummary(runningTitle, checkText, if (running == null) Icons.overdub else Icons.done)
        }
    }

private val OverdubState.readyText: String
    get() {
        val published = ready?.publishedAt?.let { "Published ${momentText(it)}. " }.orEmpty()
        return published + if (restart == null) "It starts with the app the next time." else "Restart to use it."
    }

private val OverdubState.runningTitle: String
    get() {
        val update = running ?: return "As installed"
        return update.publishedAt?.let { "Update of ${momentText(it)}" } ?: if (problem == null) "Updated" else "An earlier update"
    }

internal val OverdubState.checkText: String
    get() = when (val check = check) {
        Check.None -> "Not checked for updates yet"
        Check.Running -> "Looking for an update…"
        is Check.Done -> (if (isReady) "Checked" else "Up to date, checked") + " ${momentText(check.at)}"
        is Check.Failed -> "No update: ${check.reason}"
    }

internal fun OverdubState.nameOf(computer: Source.Computer): String = if (computer == builder) "the computer that built the app" else computer.shortKey

private fun OverdubState.live(computer: Source.Computer): OverdubSummary {
    val (bar, detail) = when (status) {
        LiveStatus.CONNECTING -> "connecting…" to "Looking for overdub dev…"
        LiveStatus.DISCONNECTED -> "not connected" to "Not connected. The last change stays."
        LiveStatus.ACTIVE -> "connected" to "Shows every change as it is saved"
        LiveStatus.NEEDS_BUILD -> "needs a new build" to "The last change needs a new build of the app"
        LiveStatus.REFUSED -> "can't show the last change" to "The last change can't be shown, see the app's log"
    }
    val isProblem = status == LiveStatus.NEEDS_BUILD || status == LiveStatus.REFUSED
    return OverdubSummary("Live from ${nameOf(computer)}", detail, if (isProblem) Icons.problem else Icons.live, isProblem, bar = "Live preview · $bar")
}
