package at.quickme.prism

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import at.quickme.prism.shared.MailAccount
import at.quickme.prism.shared.MailSettings
import at.quickme.prism.shared.PrismError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Mail server configuration synced across devices via Rocky's `settings` table. */
internal object MailSettingsState {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Mutex()
    private var confirmed by mutableStateOf<MailSettings?>(null)
    private val pending = mutableStateListOf<(MailSettings) -> MailSettings>()
    var error by mutableStateOf<String?>(null)
        private set

    val settings: MailSettings?
        get() = confirmed?.let { base -> pending.fold(base) { value, edit -> edit(value) } }
    val saving: Boolean get() = pending.isNotEmpty()

    suspend fun refresh(context: Context) {
        lock.withLock {
            try {
                confirmed = PrismApi.call(context) { mailSettings() }
            } catch (e: PrismError) {
                error = e.message
            }
        }
    }

    fun reload(context: Context) {
        error = null
        scope.launch { refresh(context.applicationContext) }
    }

    fun upsert(context: Context, account: MailAccount) {
        edit(context) { current ->
            val exists = current.accounts.any { it.id == account.id }
            val next = if (exists) {
                current.accounts.map { if (it.id == account.id) account else it }
            } else {
                current.accounts + account
            }
            current.copy(accounts = next)
        }
    }

    fun delete(context: Context, id: String) {
        edit(context) { current ->
            current.copy(accounts = current.accounts.filterNot { it.id == id })
        }
    }

    private fun edit(context: Context, apply: (MailSettings) -> MailSettings) {
        val base = settings ?: MailSettings()
        val next = apply(base)
        val app = context.applicationContext
        if (confirmed == null) confirmed = base
        pending.add(apply)
        error = null
        scope.launch {
            lock.withLock {
                try {
                    confirmed = PrismApi.call(app) { saveMailSettings(next.accounts) }
                } catch (e: PrismError) {
                    error = e.message
                } finally {
                    pending.remove(apply)
                }
            }
        }
    }
}

@Composable
internal fun rememberMailSettings(): MailSettingsState {
    val context = LocalContext.current.applicationContext
    val state = MailSettingsState
    LaunchedEffect(context) {
        state.refresh(context)
        PrismApi.changes(listOf("settings")).conflate().collect { state.refresh(context) }
    }
    return state
}
