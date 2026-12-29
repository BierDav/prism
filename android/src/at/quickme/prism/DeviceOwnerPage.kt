// The Device Owner page, from the Phone tab's Owner line: whether Prism has
// the role (Dpc.kt), what it does with it, and giving it up for good.
//
// The main screen shows it instead of its tabs (Home in MainActivity.kt). It is
// not an activity, so an Overdub update can bring it without a new APK.

package at.quickme.prism

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import at.quickme.prism.ui.Health
import at.quickme.prism.ui.PageTitle
import at.quickme.prism.ui.Panel
import at.quickme.prism.ui.PrismIcons
import at.quickme.prism.ui.SectionHeader
import at.quickme.prism.ui.StatusRow
import at.quickme.prism.ui.listPadding
import at.quickme.prism.ui.readableGutter

@Composable
internal fun DeviceOwnerScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val sample = Sample.on(context)
    BackHandler(onBack = onBack)
    var owner by remember { mutableStateOf(sample || Dpc.owner(context)) }
    DeviceOwnerContent(
        owner,
        onRelease = {
            if (!sample) Dpc.release(context)
            owner = !sample && Dpc.owner(context)
        },
        onBack = onBack,
    )
}

/** The page as it looks; the live one and the previews pass the state in. */
@Composable
internal fun DeviceOwnerContent(owner: Boolean, onRelease: () -> Unit, onBack: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { PageTitle("Device Owner") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
                },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            )
        },
        containerColor = MaterialTheme.colorScheme.surface,
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val gutter = readableGutter(maxWidth)
            val direction = LocalLayoutDirection.current
            val sides = PaddingValues(
                start = padding.calculateStartPadding(direction) + gutter,
                end = padding.calculateEndPadding(direction) + gutter,
            )
            LazyColumn(
                Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()),
                contentPadding = listPadding(sides, top = 8.dp, bottom = padding.calculateBottomPadding() + 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Panel {
                        StatusRow(
                            PrismIcons.ShieldLock, "Owner",
                            if (owner) "Prism is the Device Owner" else "Not the Device Owner: updates need a tap",
                            if (owner) Health.Good else Health.Off,
                        )
                    }
                }
                item { SectionHeader("What the role is for", Modifier.padding(start = 4.dp, top = 8.dp)) }
                item {
                    Panel {
                        val health = if (owner) Health.Good else Health.Off
                        StatusRow(PrismIcons.Bolt, "Updates", "Install without a tap", health)
                        StatusRow(PrismIcons.ShieldLock, "Permissions", "Prism grants itself what it needs", health)
                        StatusRow(PrismIcons.Mesh, "NetBird", "Set up as the always-on VPN, without a consent dialog", health)
                    }
                }
                item { SectionHeader(if (owner) "Give up the role" else "Get the role", Modifier.padding(start = 4.dp, top = 8.dp)) }
                item {
                    Panel {
                        Text(
                            if (owner) {
                                "Prism becomes an ordinary app that can be uninstalled. Only a new enrollment brings the role back."
                            } else {
                                "Enroll the phone over USB. Android allows it only while no account is on the phone."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (owner) {
                            FilledTonalButton(
                                onClick = { confirm = true },
                                shapes = ButtonDefaults.shapes(),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                ),
                            ) { Text("Release…") }
                        }
                    }
                }
            }
        }
    }
    if (confirm) {
        ReleaseOwnerDialog(
            onRelease = {
                confirm = false
                onRelease()
            },
            onDismiss = { confirm = false },
        )
    }
}

/** Gives up the Device Owner role for good, after a clear warning. */
@Composable
private fun ReleaseOwnerDialog(onRelease: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(PrismIcons.ShieldLock, null) },
        title = { Text("Release device owner?") },
        text = {
            Text(
                "Prism stops being this phone's Device Owner for good: updates then need a tap, and Prism can be " +
                    "uninstalled. Only a new enrollment brings the role back.",
            )
        },
        confirmButton = {
            TextButton(onClick = onRelease) { Text("Release", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
