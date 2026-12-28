package at.quickme.overdub.ui

import androidx.compose.runtime.Composable
import at.quickme.overdub.OverdubHost
import at.quickme.overdub.dev.DevStatus
import at.quickme.overdub.dev.OverdubDev

/** Only in development builds: it runs any code that the computer sends. */
internal val livePreview: LivePreview? = object : LivePreview {
    @Composable
    override fun Follow(host: OverdubHost, computer: String, onStatus: (LiveStatus) -> Unit, content: @Composable () -> Unit) =
        OverdubDev(
            host, computer,
            onStatus = {
                onStatus(
                    when (it) {
                        DevStatus.STOPPED, DevStatus.CONNECTING -> LiveStatus.CONNECTING
                        DevStatus.DISCONNECTED -> LiveStatus.DISCONNECTED
                        DevStatus.ACTIVE -> LiveStatus.ACTIVE
                        DevStatus.REQUIRES_NEW_BUILD -> LiveStatus.NEEDS_BUILD
                        DevStatus.REFUSED -> LiveStatus.REFUSED
                    },
                )
            },
            content = content,
        )
}
