// The actions other apps offer, as this phone has them (docs/app-actions.md,
// ADR 0008): which way Prism reaches them (AppActionRoutes.kt), what was last
// read, which apps the owner lets Prism use, and the switch for the way
// through Prism's shell, off until the owner turns it on. AppActionsActivity
// shows both; the tools are AppActionTools.kt's.

package at.quickme.prism.assistant

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import at.quickme.prism.Log
import at.quickme.prism.MediaSessions
import at.quickme.prism.assistant.core.ActionApp
import at.quickme.prism.assistant.core.AppActionCard
import at.quickme.prism.assistant.core.AppActionResults
import at.quickme.prism.assistant.core.AppConsent
import at.quickme.prism.assistant.core.AppFunction
import at.quickme.prism.assistant.core.AppScreen
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.CallGuard
import at.quickme.prism.assistant.core.PlayingNow
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.shell.Shell
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

internal object AppActions {
    private const val TAG = "PrismAppActions"
    private const val PREFS = "app-actions"
    private const val ALLOWED = "allowed"
    private const val THROUGH_SHELL = "through_shell"

    /** How long what was read is taken as it is; an action it lacks is looked for anew (AppActionRunner). */
    private const val FRESH_MS = 10 * 60_000L

    private const val NOT_LISTED = "Android lets only the assistants on its own list use other apps' actions, and Prism isn't on it. " +
        "The owner can switch on the way through Prism's shell on Prism's Phone tab, under App actions."

    /** What the apps offer, and the way it was read, which also runs it. */
    private class Read(val at: Long, val route: AppActionRoute, val byPackage: Map<String, List<AppFunction>>)

    @Volatile
    private var last: Read? = null

    /** An action failed since [last] was read: the apps may offer other ones by now. */
    @Volatile
    private var stale = false
    private val reading = Mutex()

    /** Android showed Prism other apps' actions and then refused to run one: not on its list after all. */
    @Volatile
    private var refused = false

    /** An action under way goes on when its turn ends (Live lets go for it, the overlay closes): the app has it already. */
    private val running = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val version = MutableStateFlow(0)

    /** Counts the changes to what is allowed and how: the settings page reads anew. */
    val changes: StateFlow<Int> get() = version

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The owner lets Prism reach the apps' actions through its shell, around Android's list of agents. */
    fun throughShell(c: Context): Boolean = prefs(c).getBoolean(THROUGH_SHELL, false)

    fun setThroughShell(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(THROUGH_SHELL, on).apply()
        last = null
        version.update { it + 1 }
    }

    /** Whether this Android can list and run them for others (17 and later; 16 has them, but neither way to them). */
    val supported: Boolean = Build.VERSION.SDK_INT >= 37

    /** How many apps the owner lets Prism use. */
    fun allowed(c: Context): Int = consent(c).allowed.size

    /** Whether Prism has a way to them: without one the model gets no tools for them. */
    fun offered(c: Context): Boolean = throughShell(c) || !refused && last?.route?.let { it !is ShellRoute } == true

    /** Reads them ahead, so a turn has the allowed apps' tools at once. Off the main thread. */
    suspend fun warm(c: Context) {
        if (throughShell(c) || !refused && ManagerRoute.of(c) != null) read(c, FRESH_MS)
    }

    /**
     * The owner's switch alone says which way: Android may show Prism what
     * the apps offer and still refuse to run any of it (seen on Android 17).
     */
    private suspend fun read(c: Context, maxAgeMs: Long): Read = reading.withLock {
        val throughShell = throughShell(c)
        // Never by the other way, also when the switch changed during a read.
        last?.takeIf { !stale && SystemClock.elapsedRealtime() - it.at < maxAgeMs && (it.route is ShellRoute) == throughShell && (throughShell || !refused) }?.let { return@withLock it }
        val route: AppActionRoute
        val functions: List<AppFunction>
        if (throughShell) {
            check(Shell.available()) { "Prism's shell access isn't running, which app actions go through on this phone." }
            route = ShellRoute(c.packageName)
            functions = route.functions()
        } else {
            route = checkNotNull(ManagerRoute.of(c).takeIf { !refused }) { NOT_LISTED }
            functions = try {
                route.functions()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Android's own way to app functions failed (${e.javaClass.simpleName})")
                emptyList()
            }
            check(functions.isNotEmpty()) { NOT_LISTED }
        }
        Read(SystemClock.elapsedRealtime(), route, functions.filter { it.callable }.groupBy { it.pkg }).also {
            last = it
            stale = false
            Log.i(TAG, "${functions.size} actions of ${it.byPackage.size} apps (${route.javaClass.simpleName})")
        }
    }

    /** The apps with their actions, allowed ones first, then by name. */
    suspend fun apps(c: Context, fresh: Boolean = false): List<ActionApp> = named(c, read(c, if (fresh) 0 else FRESH_MS))

    /** What was read with each app's name and the owner's consent; [allowed]: only the allowed apps', cheap enough for the main thread. */
    private fun named(c: Context, read: Read, allowed: Boolean = false): List<ActionApp> {
        val consent = consent(c)
        return read.byPackage.filterKeys { !allowed || it in consent.allowed }.map { (pkg, functions) ->
            ActionApp(pkg, label(c, pkg), consent.allows(pkg, certificate(c, pkg)), functions)
        }.sortedWith(compareByDescending<ActionApp> { it.allowed }.thenBy { it.name.lowercase() })
    }

    private fun label(c: Context, pkg: String): String = try {
        c.packageManager.run { getApplicationLabel(getApplicationInfo(pkg, 0)).toString() }
    } catch (_: PackageManager.NameNotFoundException) {
        pkg
    }

    /** The SHA-256 of what [pkg] is signed with; null when it isn't installed. */
    private fun certificate(c: Context, pkg: String): String? = try {
        val signers = c.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners.orEmpty()
        signers.map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }
            .sorted().joinToString("+").ifEmpty { null }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun consent(c: Context): AppConsent = AppConsent.decode(prefs(c).getString(ALLOWED, null))

    /** The owner lets Prism use [pkg]'s actions, or no longer. By their own hand only: a switch on the app's card or on the settings page. */
    @Synchronized
    fun allow(c: Context, pkg: String, on: Boolean) {
        val now = consent(c)
        val next = if (on) {
            now.with(pkg, certificate(c, pkg) ?: throw IllegalStateException("$pkg isn't installed any more."))
        } else now.without(pkg)
        prefs(c).edit().putString(ALLOWED, next.encode()).apply()
        version.update { it + 1 }
    }

    /** What the tools of a turn use; [guard] holds the turn's tap, if one started it. */
    fun host(context: Context, guard: TurnGuard): AppActionHost {
        val c = context.applicationContext
        return object : AppActionHost {
            override suspend fun apps(fresh: Boolean) = AppActions.apps(c, fresh)

            override fun known(): List<ActionApp> = last?.let { named(c, it, allowed = true) }.orEmpty()

            override suspend fun run(f: AppFunction, args: JsonObject, screen: AppScreen?, mayPause: Boolean): AppActionResults.Printed {
                val route = read(c, FRESH_MS).route
                check((route is ShellRoute) == throughShell(c)) { "Not run: the owner has just changed how Prism reaches other apps' actions." }
                // As it is now: making way for a playback and reading the apps take time, and the owner may have switched it off.
                check(consent(c).allows(f.pkg, certificate(c, f.pkg))) { "Not run: the owner no longer lets Prism use ${label(c, f.pkg)}." }
                return running.async {
                    val printed = if (mayPause) MediaPlaybacks.stopping(f.pkg) { route.run(f, args, screen) } else route.run(f, args, screen)
                    if (printed is AppActionResults.Printed.Failed) stale = true
                    if (printed is AppActionResults.Printed.Failed && printed.denied) {
                        refused = true
                        last = null
                        version.update { it + 1 }
                        throw IllegalStateException(NOT_LISTED)
                    }
                    printed
                }.await()
            }

            override suspend fun play(pkg: String, elsewhere: Boolean, ask: suspend () -> AppActionResults.Printed): Played {
                // On its own: play stops waiting once the app plays, and that may be before the app has answered.
                val answer = running.async(start = CoroutineStart.LAZY) { ask() }
                var asked = false
                val outcome = try {
                    MediaPlaybacks.play(c, pkg, elsewhere) {
                        asked = true
                        answer.await()
                    }
                } finally {
                    if (!asked) answer.cancel()
                }
                check(asked) { "${label(c, pkg)} wasn't asked to play: the phone's sound wasn't free, or Live ended first." }
                return Played(answer.await(), outcome)
            }

            override fun playing(pkg: String): PlayingNow? = MediaSessions.list(c).map { it.info }.filter { it.pkg == pkg }
                .let { of -> of.firstOrNull { it.playing } ?: of.firstOrNull() }
                ?.let { PlayingNow(it.playing, it.title, cast = it.remote) }

            override fun guard(mark: String, app: String) =
                guard.allow(c, Tools.APP_ACTION_RUN, mapOf(CallGuard.REQUEST to mark, "app" to app))
        }
    }

    /** What the switch on an app's card runs (Toggles, AssistantSession.toggle); never among the model's tools. */
    fun switchTool(context: Context): AssistantTool = object : AssistantTool(
        Tools.APP_ACTIONS_ALLOW,
        "Let Prism use an app's actions, or no longer.",
        required = listOf(stringParam("package", "The app's package"), boolParam("on", "true to let Prism use it")),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val c = context.applicationContext
            val pkg = args.string("package")
            val on = args.boolean("on")
            allow(c, pkg, on)
            val app = ActionApp(pkg, label(c, pkg), on, emptyList())
            return ToolOutput(if (on) "Prism may use ${app.name}'s actions now." else "Prism no longer uses ${app.name}'s actions.", AppActionCard.of(app, on))
        }
    }
}
