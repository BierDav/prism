// How Prism reaches the actions other apps offer (docs/app-actions.md,
// ADR 0008): one interface, two ways.
//
// - [ManagerRoute], Android's own (AppFunctionManager, Android 17): only for
//   agents on Android's allowlist, by package and signing certificate. Prism
//   isn't on it, so today Android shows it no other app's functions; should
//   that change, this route is taken by itself, with Android's own consent
//   screen where Android has one (17's second quarterly release, 37.2).
// - [ShellRoute], `cmd app_function` as the adb shell user, whom Android
//   doesn't hold to that list. It goes around a check Android made on
//   purpose, so it is off until the owner switches it on (AppActions.kt,
//   AppActionsActivity.kt), and it keeps to the functions an agent on the
//   list could call (AppFunctions.parse).
//
// Neither changes anything of Android's: no allowlist, no caller override,
// no device or secure setting.

package at.quickme.prism.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.AppInteractionException
import android.app.AppInteractionManager
import android.app.AppInteractionSession
import android.app.PendingIntent
import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionManager
import android.app.appfunctions.AppFunctionMetadata
import android.app.appfunctions.AppFunctionPackageMetadata
import android.app.appfunctions.AppFunctionSearchSpec
import android.app.appfunctions.AppFunctionState
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import androidx.annotation.RequiresApi
import at.quickme.prism.assistant.core.AppActionResults.Printed
import at.quickme.prism.assistant.core.AppActionResults
import at.quickme.prism.assistant.core.AppFunction
import at.quickme.prism.assistant.core.AppFunctions
import at.quickme.prism.assistant.core.AppScreen
import at.quickme.prism.shell.Shell
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/** A way to the actions other apps offer. */
internal interface AppActionRoute {
    /** Android asks the owner itself before an app is used this way: Prism doesn't ask too. */
    val androidAsks: Boolean

    /** What the apps offer (never Prism's own); empty when this way shows none. */
    suspend fun functions(): List<AppFunction>

    /** Runs [f] with [args] as it declares them, and opens the [screen] it returns, if one is named. */
    suspend fun run(f: AppFunction, args: JsonObject, screen: AppScreen?): Printed
}

/** How long an app may take for an action. */
private const val RUN_MS = 60_000L

/** Android's own way: AppFunctionManager. */
@RequiresApi(37)
internal class ManagerRoute(context: Context) : AppActionRoute {
    private val c = context.applicationContext
    private val manager = c.getSystemService(AppFunctionManager::class.java)
    private val executor: Executor = Dispatchers.IO.asExecutor()

    override val androidAsks: Boolean get() = Build.VERSION.SDK_INT_FULL >= ASKS_SINCE

    override suspend fun functions(): List<AppFunction> {
        val found = await<List<AppFunctionMetadata>, Exception> { manager.searchAppFunctions(AppFunctionSearchSpec.Builder().build(), executor, it) }
            .filter { it.name.packageName != c.packageName }
        if (found.isEmpty()) return emptyList()
        val on = await<List<AppFunctionState>, Exception> { manager.getAppFunctionStates(found.map { it.name }, executor, it) }
            .associate { it.functionName to it.isEnabled }
        // As the shell prints them, so AppFunctions reads both alike.
        val documents = found.groupBy { it.name.packageName }.mapValues { (_, of) ->
            JsonArray(
                of.map { f ->
                    JsonObject(
                        mapOf("AppFunctionStaticMetadata" to AppDocuments.json(f.metadataDocument)) +
                            on[f.name]?.let { mapOf("AppFunctionRuntimeMetadata" to JsonObject(mapOf("enabled" to JsonPrimitive(if (it) 1 else 2)))) }.orEmpty(),
                    )
                } + of.first().packageMetadata.metadataDocument.getPropertyDocumentArray(AppFunctionPackageMetadata.PROPERTY_TOP_LEVEL_DOCUMENTS).orEmpty()
                    .map { JsonObject(mapOf("AppFunctionComponentMetadataDocument" to AppDocuments.json(it))) },
            )
        }
        return AppFunctions.parse(JsonObject(documents).toString())
    }

    override suspend fun run(f: AppFunction, args: JsonObject, screen: AppScreen?): Printed {
        val request = ExecuteAppFunctionRequest.Builder(f.pkg, f.id).setParameters(AppDocuments.document(args)).build()
        val signal = CancellationSignal()
        return try {
            // The owner takes as long as they need; the app then has its own time.
            val session = if (Build.VERSION.SDK_INT_FULL >= ASKS_SINCE) session(f.pkg) else null
            val response = withTimeoutOrNull(RUN_MS) {
                await<ExecuteAppFunctionResponse, AppFunctionException> {
                    if (session != null && Build.VERSION.SDK_INT_FULL >= ASKS_SINCE) manager.executeAppFunction(session, request, executor, signal, it)
                    else manager.executeAppFunction(request, executor, signal, it)
                }
            }
            if (response == null) {
                signal.cancel()
                return Printed.TimedOut
            }
            Printed.Ran(AppDocuments.json(response.resultDocument), screen?.let { open(response.extras, it) })
        } catch (e: AppFunctionException) {
            Printed.Failed(e.errorMessage ?: "error ${e.errorCode}")
        } catch (e: SecurityException) {
            Printed.Failed(e.message.orEmpty())
        }
    }

    /**
     * Android's session for using [pkg], kept while Android keeps it: what
     * the owner agreed to for it counts for all of it, so finding a film and
     * playing it asks once.
     */
    @RequiresApi(37)
    @SuppressLint("NewApi")
    private suspend fun session(pkg: String): AppInteractionSession {
        sessions[pkg]?.let { return it }
        val params = AppInteractionSession.CreateParams.Builder()
            .setTargetPackages(listOf(pkg))
            .setOnStartIntentSenderCallback(executor) { ask -> c.startIntentSender(ask, null, Intent.FLAG_ACTIVITY_NEW_TASK, Intent.FLAG_ACTIVITY_NEW_TASK, 0) }
            .build()
        val made = try {
            withTimeoutOrNull(ASK_MS) {
                await<AppInteractionSession, AppInteractionException> { c.getSystemService(AppInteractionManager::class.java).createSession(params, executor, it) }
            }
        } catch (e: AppInteractionException) {
            throw SecurityException("the owner didn't agree in Android's question (${e.message})")
        } ?: throw SecurityException("the owner didn't answer Android's question")
        sessions[pkg] = made
        made.addLifecycleListener(executor, object : AppInteractionSession.LifecycleListener {
            override fun onAppInteractionSessionClosed(session: AppInteractionSession, reason: Int) {
                sessions.remove(pkg, made)
            }
        })
        return made
    }

    /** Opens the PendingIntent at [screen] in the result's [extras]; false when it isn't there. */
    private fun open(extras: Bundle, screen: AppScreen): Boolean {
        val path = screen.path.split('.')
        val holder = path.dropLast(1).fold<String, Bundle?>(extras) { b, key -> b?.getBundle(key) }
        val intent = holder?.getParcelable(path.last(), PendingIntent::class.java) ?: return false
        return try {
            val options = ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS)
            intent.send(options.toBundle())
            true
        } catch (_: PendingIntent.CanceledException) {
            false
        }
    }

    /** [ask]s Android for something it answers later. */
    private suspend fun <R : Any, E : Throwable> await(ask: (OutcomeReceiver<R, E>) -> Unit): R = suspendCancellableCoroutine { k ->
        ask(object : OutcomeReceiver<R, E> {
            override fun onResult(result: R) = k.resume(result)
            override fun onError(error: E) = k.resumeWithException(error)
        })
    }

    companion object {
        /** Android 17's second quarterly release (37.2), as Build.VERSION.SDK_INT_FULL has it: AppInteractionManager. */
        private const val ASKS_SINCE = 3_700_002

        /** How long the owner may take to answer Android's question. */
        private const val ASK_MS = 120_000L

        private val sessions = ConcurrentHashMap<String, AppInteractionSession>()

        /** Whether Android has it and lets Prism ask (the answer may still be that there is nothing for Prism). */
        fun of(c: Context): AppActionRoute? =
            if (Build.VERSION.SDK_INT >= 37 && c.getSystemService(AppFunctionManager::class.java) != null &&
                c.checkSelfPermission(Manifest.permission.EXECUTE_APP_FUNCTIONS) == PackageManager.PERMISSION_GRANTED
            ) ManagerRoute(c) else null
    }
}

/** `cmd app_function` as the adb shell user (shell/Shell.kt), only once the owner switched it on. */
internal class ShellRoute(private val own: String) : AppActionRoute {
    override val androidAsks: Boolean get() = false

    override suspend fun functions(): List<AppFunction> = withContext(Dispatchers.IO) {
        val r = Shell.run(LIST_MS, "cmd", "app_function", "list-app-functions")
        val said = r.stdout.trim()
        if (!r.ok() || !said.startsWith("{")) {
            throw IllegalStateException("Android didn't list the apps' actions: " + r.stderr.trim().ifEmpty { said }.take(300).ifEmpty { r.toString() })
        }
        AppFunctions.parse(said).filter { it.pkg != own }
    }

    override suspend fun run(f: AppFunction, args: JsonObject, screen: AppScreen?): Printed = withContext(Dispatchers.IO) {
        if (!Shell.available()) return@withContext Printed.Failed("Prism's shell access isn't running")
        val argv = listOf(
            "cmd", "app_function", "execute-app-function", "--package", f.pkg, "--function", f.id,
            "--parameters", args.toString(), "--timeout-duration", (RUN_MS / 1000).toString(),
        ) + screen?.let { listOf("--pending-intent-path", it.path) }.orEmpty()
        try {
            val r = Shell.run(RUN_MS + 15_000, *argv.toTypedArray())
            if (r.timedOut) Printed.TimedOut else AppActionResults.printed(r.stdout.ifBlank { r.stderr })
        } catch (_: IOException) {
            // The server went away with the command under way: nobody knows how far it got.
            Printed.TimedOut
        }
    }

    private companion object {
        const val LIST_MS = 20_000L
    }
}

/** AppSearch's documents as JSON and back, by the rules of `cmd app_function` (AppSearchDataJsonConverter). */
@RequiresApi(37)
private object AppDocuments {
    /** Every property a list, as a document doesn't say which holds one value. */
    fun json(d: GenericDocument): JsonObject = JsonObject(
        d.propertyNames.associateWith { name ->
            JsonArray(
                when (val v = d.getProperty(name)) {
                    is Array<*> -> v.mapNotNull { e ->
                        when (e) {
                            is String -> JsonPrimitive(e)
                            is GenericDocument -> json(e)
                            else -> null
                        }
                    }
                    is LongArray -> v.map(::JsonPrimitive)
                    is DoubleArray -> v.map(::JsonPrimitive)
                    is BooleanArray -> v.map(::JsonPrimitive)
                    else -> emptyList()
                },
            )
        },
    )

    /** [o]'s values: a number with decimals is a double, one without a long; an empty list and null are left out. */
    fun document(o: JsonObject): GenericDocument {
        val b = GenericDocument.Builder<GenericDocument.Builder<*>>("", "", "")
        for ((name, v) in o) put(b, name, (v as? JsonArray ?: JsonArray(listOf(v))).filterNot { it is JsonNull })
        return b.build()
    }

    private fun put(b: GenericDocument.Builder<*>, name: String, values: List<JsonElement>) {
        val first = values.firstOrNull() ?: return
        val primitives = values.filterIsInstance<JsonPrimitive>()
        when {
            first is JsonObject -> b.setPropertyDocument(name, *values.filterIsInstance<JsonObject>().map(::document).toTypedArray())
            first !is JsonPrimitive -> Unit
            first.isString -> b.setPropertyString(name, *primitives.map { it.content }.toTypedArray())
            first.booleanOrNull != null -> b.setPropertyBoolean(name, *primitives.mapNotNull { it.booleanOrNull }.toBooleanArray())
            first.longOrNull != null -> b.setPropertyLong(name, *primitives.mapNotNull { it.longOrNull }.toLongArray())
            else -> b.setPropertyDouble(name, *primitives.map { it.content.toDouble() }.toDoubleArray())
        }
    }
}
