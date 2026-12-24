// The assistant's tools for what installed apps offer through Android's
// AppFunctions (docs/app-actions.md, ADR 0008): app_actions finds an action,
// app_action_run runs one, and the allowed apps' own actions are tools the
// model calls directly (core/AppActionCatalog.kt chooses which).
//
// Every way to run one goes through [AppActionRunner]: the owner allowed the
// app, the arguments fit what the app declares, a playback during a phone
// call has the owner's tap (core/CallGuard.kt), and what starts playback goes
// through [AppActionHost.play], where Live makes way for it. What the phone
// does for it is an [AppActionHost] (AppActions.kt; a made-up one in
// android/test/AppActionsTest.kt).

package at.quickme.prism.assistant

import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import at.quickme.prism.assistant.core.ActionApp
import at.quickme.prism.assistant.core.AppActionArgs
import at.quickme.prism.assistant.core.AppActionCard
import at.quickme.prism.assistant.core.AppActionResults
import at.quickme.prism.assistant.core.AppActionSearch
import at.quickme.prism.assistant.core.AppActionText
import at.quickme.prism.assistant.core.AppField
import at.quickme.prism.assistant.core.AppFunction
import at.quickme.prism.assistant.core.AppScreen
import at.quickme.prism.assistant.core.AppScreens
import at.quickme.prism.assistant.core.AppType
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.DirectAction
import at.quickme.prism.assistant.core.DirectActions
import at.quickme.prism.assistant.core.PlayOutcome
import at.quickme.prism.assistant.core.PlayingNow
import at.quickme.prism.assistant.core.PlaysOn
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.withoutPrisms
import kotlinx.serialization.json.JsonObject

/** What an app answered when it was asked to play, and whether this phone saw it play. */
internal data class Played(val printed: AppActionResults.Printed, val outcome: PlayOutcome)

/** What [AppActionRunner] needs of the phone. */
internal interface AppActionHost {
    /** The apps with actions Prism can reach; [fresh]: read again now. Throws, saying why, when it can reach none. */
    suspend fun apps(fresh: Boolean = false): List<ActionApp>

    /** The allowed apps with their actions as last read, at once: what the direct tools are made of. */
    fun known(): List<ActionApp>

    /**
     * Runs [f] with [args] (checked), and opens the [screen] it returns, if
     * one is named. [mayPause]: it may pause what the app plays on this phone
     * (a pause, a stop, a move to the TV): that is no pause of the owner's.
     */
    suspend fun run(f: AppFunction, args: JsonObject, screen: AppScreen?, mayPause: Boolean): AppActionResults.Printed

    /** What [pkg] plays on this phone now. */
    fun playing(pkg: String): PlayingNow?

    /**
     * Has [pkg] start playback by [ask], once whoever holds this phone's sound
     * for the assistant has let go of it. Returns what [ask] did, once the app
     * plays or didn't in time; what [ask] throws is thrown here, and what was
     * let go comes back. [elsewhere]: it is to play on another device.
     */
    suspend fun play(pkg: String, elsewhere: Boolean, ask: suspend () -> AppActionResults.Printed): Played

    /** Lets a playback start ([mark] names this very call, AppActionArgs.mark), or throws what the model must do first. */
    fun guard(mark: String, app: String)
}

internal class AppActionRunner(private val host: AppActionHost) {
    /**
     * Runs [ref] with [given]. [said]: where it plays, as the model says it
     * ([PlaysOn]); [open]: whether to open the screen it returns (null: when
     * that is what it is for).
     */
    suspend fun run(ref: String, given: JsonObject, said: String?, open: Boolean?): ToolOutput {
        val known = try {
            AppActionSearch.one(host.apps(), ref).takeIf { it.function.enabled }
        } catch (_: ToolArgumentException) {
            null
        }
        // It may have come with an update since, or the app has switched it on.
        val match = known ?: AppActionSearch.one(host.apps(fresh = true), ref)
        return run(match.app, match.function, given, said, open)
    }

    suspend fun run(app: ActionApp, f: AppFunction, given: JsonObject, said: String?, open: Boolean?): ToolOutput {
        if (!app.allowed) return ask(app)
        if (!f.enabled) throw IllegalStateException("${app.name} has ${f.ref} switched off right now.")
        if (!f.callable) throw IllegalStateException("Prism can't run ${f.ref}: it needs an argument Prism has no way to give.")
        val args = AppActionArgs.check(f, given)
        val on = PlaysOn.of(f, said)
        val screen = AppScreens.toOpen(f, open, on.starts)
        if (!on.starts) return ToolOutput(tell(app, f, host.run(f, args, screen, mayPause = PlaysOn.mayPause(f)), screen, null))

        // During a phone call, wherever it plays: "on the TV" is only the model's word.
        host.guard(AppActionArgs.mark(f, args), app.name)
        val before = host.playing(app.pkg)
        val (printed, outcome) = host.play(app.pkg, elsewhere = on == PlaysOn.OTHER_DEVICE) {
            host.run(f, args, screen, mayPause = on != PlaysOn.PHONE).also { if (it is AppActionResults.Printed.Failed) throw failure(app, f, it) }
        }
        val after = if (on == PlaysOn.PHONE) host.playing(app.pkg) else null
        // An app that played before counts as playing at once, whatever came of this: only another title says more.
        val same = before?.playing == true && !(after?.playing == true && after.title != before.title)
        val seen = if (same && outcome == PlayOutcome.Playing) PlayOutcome.Unseen else outcome
        val playback = AppActionResults.playback(app.name, on, seen, before, after)
        if (printed == AppActionResults.Printed.TimedOut && seen == PlayOutcome.Playing) {
            return ToolOutput("${app.name} didn't answer in time for ${f.ref}, but it plays. $playback")
        }
        return ToolOutput(tell(app, f, printed, screen, playback))
    }

    private fun tell(app: ActionApp, f: AppFunction, printed: AppActionResults.Printed, screen: AppScreen?, playback: String?): String = when (printed) {
        is AppActionResults.Printed.Ran ->
            AppActionResults.said(f, app.name, AppActionResults.shape(f, printed.document), printed.opened.takeIf { screen != null }, playback)
        is AppActionResults.Printed.Failed -> throw failure(app, f, printed)
        AppActionResults.Printed.TimedOut -> throw IllegalStateException(AppActionResults.unknown(f, app.name))
    }

    private fun failure(app: ActionApp, f: AppFunction, printed: AppActionResults.Printed.Failed) =
        IllegalStateException(AppActionResults.failed(f, app.name, printed.why))

    /** The owner hasn't allowed [app]: its card with the switch, which only they can flip. */
    private fun ask(app: ActionApp) = ToolOutput(
        "Not run: the owner hasn't let Prism use ${app.name} yet. They see a card with a switch for it now; only they can flip it, and saying so in text doesn't count. " +
            "Tell them that in a sentence, then stop; once they switched it on (you'll be told), do what they asked.",
        AppActionCard.of(app, on = false),
        stopBatch = true,
    )
}

private val PLAYBACK_CHOICE =
    "Whether this starts or continues sound or video, and where: none; phone; other_device (a TV, a speaker, anything but this phone). " +
        "Prism makes way for it, so say it whenever it plays"

/** app_actions and app_action_run: what every tier that has prism_run gets in it. */
internal fun appActionTools(host: AppActionHost): List<AssistantTool> = listOf(
    object : AssistantTool(
        Tools.APP_ACTIONS,
        "Find what the apps on the owner's phone let Prism do in them: play or search something in a media app, continue what the owner was watching or hearing, " +
            "add a note, a task, an event, … Search by the app and by what you want to do. Several matches come as a line each; one match, or action, comes with its arguments. " +
            "Then run it with app_action_run.",
        optional = listOf(
            stringParam("query", "Words for what to do, in English, e.g. \"play film\"; empty: everything"),
            stringParam("app", "Only this app, by its name or package"),
            stringParam("action", "One action from an earlier search (\"com.example/play\"), to see its arguments"),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            val app = args.optString("app")
            args.optString("action")?.trim()?.takeIf { it.isNotEmpty() }?.let { ref ->
                val one = AppActionSearch.one(host.apps(), ref)
                return ToolOutput(if (one.app.allowed) AppActionSearch.full(one) else AppActionSearch.list(listOf(one)))
            }
            val query = args.optString("query").orEmpty()
            val apps = host.apps()
            val found = AppActionSearch.find(apps, query, app)
            if (found.isEmpty()) {
                val names = apps.map { it.name }.distinct().sorted()
                return ToolOutput(
                    if (names.isEmpty()) "No app on this phone offers actions."
                    else "No app action matches. Apps that offer some: ${names.take(40).joinToString(", ")}. Search by one of them, or with other words.",
                )
            }
            found.singleOrNull()?.takeIf { it.app.allowed }?.let { return ToolOutput(AppActionSearch.full(it)) }
            return ToolOutput(AppActionSearch.list(found))
        }
    },
    object : AssistantTool(
        Tools.APP_ACTION_RUN,
        "Run an app's action found with app_actions. It checks the arguments against what the app declares, and says what the app returned and whether playback is known to have started. " +
            "The first use of an app shows the owner a card to allow it.",
        required = listOf(stringParam("action", "The action as app_actions names it, e.g. com.example/play")),
        optional = listOf(
            ToolParameterDescriptor("arguments", "Its arguments, as app_actions lists them", ToolParameterType.Object(emptyList(), emptyList(), true, null)),
            choiceParam("playback", PLAYBACK_CHOICE, *PlaysOn.WORDS.toTypedArray()),
            boolParam("open_screen", OPEN_SCREEN),
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput = AppActionRunner(host).run(
            args.string("action"), args.objectArg("arguments"), args.optChoice("playback", PlaysOn.WORDS), args.optBoolean("open_screen"),
        )
    },
)

private const val OPEN_SCREEN = "true to open the app's screen it returns, false not to; left out: Prism opens it when that is what the action is for"

/** The allowed apps' actions as tools of their own, as far as they fit ([DirectActions.pick]). */
internal fun directActionTools(host: AppActionHost): List<AssistantTool> = DirectActions.pick(host.known()).map { directTool(host, it) }

private fun directTool(host: AppActionHost, d: DirectAction): AssistantTool {
    val f = d.function
    val usable = f.usable(f.parameters)
    val playback = choiceParam(DirectActions.PLAYBACK, PLAYBACK_CHOICE, *PlaysOn.WORDS.toTypedArray())
    // Taken for this phone when the model doesn't say, a playback on the TV is waited for here in vain.
    val plays = PlaysOn.hint(f)
    return object : AssistantTool(
        d.tool,
        DirectActions.description(d),
        required = usable.filter { it.required }.map { param(f, it) } + listOfNotNull(playback.takeIf { plays }),
        optional = usable.filterNot { it.required }.map { param(f, it) } + listOfNotNull(
            playback.takeIf { !plays },
            boolParam(DirectActions.OPEN_SCREEN, OPEN_SCREEN).takeIf { AppScreens.of(f).isNotEmpty() },
        ),
    ) {
        override suspend fun run(args: Args): ToolOutput {
            // As it is now: the owner may have withdrawn the app since the turn began.
            return AppActionRunner(host).run(
                "${f.pkg}/${f.id}", args.json.withoutPrisms(), args.optChoice(DirectActions.PLAYBACK, PlaysOn.WORDS), args.optBoolean(DirectActions.OPEN_SCREEN),
            )
        }
    }
}

private fun param(f: AppFunction, p: AppField): ToolParameterDescriptor {
    val t = f.resolve(p.type)
    val said = AppActionText.line(p.description.ifEmpty { t.description }, 300).ifEmpty { p.name }
    // Koog's enum is of texts only.
    val choices = if (t.choices.isNotEmpty() && t.kind != AppType.Kind.TEXT) " (one of ${t.choices.joinToString(", ")})" else ""
    return ToolParameterDescriptor(p.name, said + choices, paramType(f, t, 1))
}

private fun paramType(f: AppFunction, type: AppType, depth: Int): ToolParameterType {
    val t = f.resolve(type)
    return when (t.kind) {
        AppType.Kind.BOOLEAN -> ToolParameterType.Boolean
        AppType.Kind.INT, AppType.Kind.LONG -> ToolParameterType.Integer
        AppType.Kind.DOUBLE, AppType.Kind.FLOAT -> ToolParameterType.Float
        AppType.Kind.LIST -> ToolParameterType.List(t.item?.let { paramType(f, it, depth + 1) } ?: ToolParameterType.String)
        AppType.Kind.OBJECT -> {
            val usable = f.usable(t.fields, depth)
            ToolParameterType.Object(
                usable.map { ToolParameterDescriptor(it.name, AppActionText.line(it.description, 300).ifEmpty { it.name }, paramType(f, it.type, depth + 1)) },
                usable.filter { it.required }.map { it.name },
                false,
                null,
            )
        }
        else -> if (t.choices.isEmpty()) ToolParameterType.String else ToolParameterType.Enum(t.choices.toTypedArray())
    }
}
