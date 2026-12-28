package at.quickme.overdub.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import at.quickme.overdub.Overdub
import at.quickme.overdub.OverdubHost

/** How a computer that runs `overdub dev` gets on with this app. */
internal enum class LiveStatus {
    CONNECTING,
    DISCONNECTED,
    ACTIVE,
    NEEDS_BUILD,
    REFUSED,
}

/** Shows what a computer sends. Only development builds have one, see `livePreview`. */
internal interface LivePreview {
    @Composable
    fun Follow(host: OverdubHost, computer: String, onStatus: (LiveStatus) -> Unit, content: @Composable () -> Unit)
}

/** Put this around the UI that changes with the source chosen on the page. In a release it is just [content]. */
@Composable
fun OverdubLive(state: OverdubState, content: @Composable () -> Unit) {
    val preview = livePreview
    if (preview == null) return content()
    val source = state.source
    val computer = (source as? Source.Computer)?.key
    val module = (source as? Source.Snapshot)?.module
    key(computer, module) {
        // The source before this one takes its code away only after this one was composed.
        var isReady by remember { mutableStateOf(Overdub.active == null && module == null) }
        DisposableEffect(Unit) {
            val original = Overdub.active
            if (module != null) Overdub.install(module, live = true, force = true)
            isReady = true
            onDispose {
                if (module != null && Overdub.active === module) {
                    Overdub.uninstall(force = true)
                    original?.let { Overdub.install(it) }
                }
            }
        }
        key(isReady) {
            if (isReady && computer != null) preview.Follow(state.host, computer, state::onStatus, content) else content()
        }
    }
}
