package at.quickme.overdub.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import at.quickme.overdub.Overdub
import at.quickme.overdub.dev.OverdubDev

/** Only an explicitly selected registration may start a live connection. */
@Composable
fun OverdubLive(state: OverdubState, content: @Composable () -> Unit) {
    val source = state.source
    val computer = (source as? Source.Computer)?.key
    val snapshot = source as? Source.Snapshot
    val module = (source as? Source.Track)?.module ?: snapshot?.module
    key(computer, module) {
        // The source before this one takes its code away only after this one was composed.
        var isReady by remember { mutableStateOf(Overdub.active == null && module == null) }
        DisposableEffect(Unit) {
            val original = Overdub.active
            if (module != null) Overdub.install(module, live = true, force = snapshot != null)
            isReady = true
            onDispose {
                if (module != null && Overdub.active === module) {
                    Overdub.uninstall(force = snapshot != null)
                    original?.let { Overdub.install(it) }
                }
            }
        }
        key(isReady) {
            if (isReady && computer != null) {
                // Never let OverdubDev default to the build machine's key.
                OverdubDev(state.host, server = computer, onStatus = { if (state.source == source) state.onStatus(it) }, content = content)
            } else content()
        }
    }
}
