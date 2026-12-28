package at.quickme.overdub.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

@Composable
internal actual fun rememberCopy(): (String) -> Unit {
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    return { clipboard.setPrimaryClip(ClipData.newPlainText("Overdub", it)) }
}

@Composable
internal actual fun OnBack(action: () -> Unit) = BackHandler(onBack = action)

class AndroidPreferences(context: Context, name: String = "overdub-ui") : OverdubPreferences {
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    override fun get(name: String): String? = preferences.getString(name, null)

    override fun set(name: String, value: String?) = preferences.edit().putString(name, value).apply()
}

/** Ends the process and opens the app's first screen in a new one. */
fun restartApp(context: Context) {
    val start = checkNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName)?.component)
    context.startActivity(Intent.makeRestartActivityTask(start).setPackage(context.packageName))
    Runtime.getRuntime().exit(0)
}
