// The Phone tab's QuickMe section (QuickMe.kt): who is signed in to Prism's
// account and what it links (Gmail, Microsoft mail, and Matrix through MAS),
// Sign in / Sign out, official Matrix device pairing for E2EE keys, and
// FH OÖ Moodle.

package at.quickme.prism

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import at.quickme.prism.assistant.MatrixCrypto
import at.quickme.prism.core.MoodleLogin
import at.quickme.prism.core.QuickMeOidc
import at.quickme.prism.ui.Health
import at.quickme.prism.ui.Panel
import at.quickme.prism.ui.SectionHeader
import at.quickme.prism.ui.StatusRow
import kotlinx.coroutines.flow.conflate

/**
 * Right after QuickMe's sign-in, Matrix's: MAS signs in with the browser's
 * QuickMe session, so one sign-in connects both. On the Phone tab, which the
 * redirect opens, whether or not the section is scrolled into view.
 */
@Composable
internal fun QuickMeChain() {
    val context = LocalContext.current
    if (QuickMe.chainMatrix && Accounts.busy == null) {
        LaunchedEffect(Unit) {
            QuickMe.chainMatrix = false
            MatrixAuth.signIn(context)
        }
    }
}

@Composable
internal fun QuickMeSection() {
    val context = LocalContext.current
    val app = context.applicationContext
    LaunchedEffect(app) {
        MatrixAuth.session(app)
        QuickMe.refresh(app)
        PrismApi.changes(listOf("settings")).conflate().collect { QuickMe.refresh(app) }
    }
    val status = QuickMe.status
    val matrix = MatrixAuth.current
    val moodle = MoodleSignIn.sites.firstOrNull { it.url.trimEnd('/') == MoodleLogin.SITE }
    val busy = Accounts.busy

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionHeader("QuickMe", Modifier.padding(start = 4.dp, top = 8.dp))
        Panel {
            val signedIn = status?.signedIn == true
            StatusRow(
                Icons.Rounded.AccountCircle,
                "QuickMe",
                when {
                    status == null -> QuickMe.loadError ?: "Loading…"
                    status.error.isNotEmpty() -> "Signed out: ${status.error}"
                    signedIn -> listOf(status.name, status.email.ifEmpty { status.username }).filter { it.isNotEmpty() }.distinct().joinToString(" · ")
                    else -> "Not signed in. One sign-in connects Gmail, Microsoft mail and Matrix."
                },
                when {
                    status?.error?.isNotEmpty() == true -> Health.Bad
                    signedIn -> Health.Good
                    else -> Health.Off
                },
            ) {
                if (signedIn) {
                    TextButton(onClick = { QuickMe.signOut(context) }, enabled = busy == null, shapes = ButtonDefaults.shapes()) {
                        Text("Sign out")
                    }
                } else {
                    FilledTonalButton(onClick = { QuickMe.signIn(context) }, enabled = busy == null, shapes = ButtonDefaults.shapes()) {
                        Text("Sign in")
                    }
                }
            }
            if (signedIn) {
                val linkedParts = buildList {
                    status.identities.forEach { i ->
                        add(QuickMe.targetName(i.target) + (i.email.ifEmpty { i.name }.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""))
                    }
                    if (matrix != null) {
                        add("Matrix" + (matrix.userId.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""))
                    }
                }
                Text(
                    if (linkedParts.isEmpty()) "No accounts linked yet." else "Linked: ${linkedParts.joinToString(", ")}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 60.dp),
                )
                TextButton(
                    onClick = { openAuthTab(context, QuickMeOidc.ACCOUNT_SECURITY) },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.padding(start = 48.dp),
                ) {
                    Text("Link Gmail or Microsoft…")
                }
                if (matrix == null) {
                    TextButton(
                        onClick = { MatrixAuth.signIn(context) },
                        enabled = busy == null,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.padding(start = 48.dp),
                    ) {
                        Text("Finish Matrix sign-in…")
                    }
                } else {
                    MatrixPairingControl(app, matrix.deviceId, busy == null)
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            StatusRow(
                Icons.AutoMirrored.Rounded.List,
                "FH OÖ Moodle",
                moodle?.let { m -> listOf(m.fullName, m.siteName).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "Connected" } }
                    ?: "Not connected: deadlines, courses and grades for the assistant",
                if (moodle != null) Health.Good else Health.Off,
            ) {
                if (moodle != null) {
                    TextButton(onClick = { MoodleSignIn.disconnect(context, moodle.url) }, enabled = busy == null, shapes = ButtonDefaults.shapes()) {
                        Text("Disconnect")
                    }
                } else {
                    FilledTonalButton(onClick = { MoodleSignIn.start(context) }, enabled = busy == null, shapes = ButtonDefaults.shapes()) {
                        Text("Connect")
                    }
                }
            }

            busy?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                // A sign-in the owner left in the browser (closed the tab): offer to give up.
                TextButton(onClick = { Accounts.busy = null }, shapes = ButtonDefaults.shapes()) { Text("Cancel") }
            }
            Accounts.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            Accounts.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MatrixPairingControl(app: Context, deviceId: String, enabled: Boolean) {
    var encryptionStatus by remember(deviceId) { mutableStateOf<MatrixCrypto.EncryptionStatus?>(null) }
    var refreshTick by remember(deviceId) { mutableStateOf(0) }
    var pairingOpen by remember(deviceId) { mutableStateOf(false) }
    var recoveryOpen by remember(deviceId) { mutableStateOf(false) }

    LaunchedEffect(app, deviceId, refreshTick) {
        encryptionStatus = runCatching { MatrixCrypto(app, deviceId).status() }.getOrNull()
    }

    val verified = encryptionStatus?.verified == true
    val backupEnabled = encryptionStatus?.backupEnabled == true
    val buttonLabel = when {
        verified && backupEnabled -> "Matrix device verified · Re-pair…"
        verified -> "Matrix device verified · Sync keys…"
        else -> "Verify Matrix device…"
    }

    TextButton(
        onClick = { pairingOpen = true },
        enabled = enabled,
        shapes = ButtonDefaults.shapes(),
        modifier = Modifier.padding(start = 48.dp),
    ) {
        Text(buttonLabel)
    }

    if (pairingOpen) {
        MatrixPairingDialog(
            app = app,
            deviceId = deviceId,
            onDismiss = {
                pairingOpen = false
                refreshTick++
            },
            onVerified = {
                pairingOpen = false
                refreshTick++
                Accounts.notice = "Matrix device verified and encryption keys synced."
            },
            onUseRecoveryKey = {
                pairingOpen = false
                recoveryOpen = true
            },
        )
    }

    if (recoveryOpen) {
        val key = remember { TextFieldState() }
        AlertDialog(
            onDismissRequest = { recoveryOpen = false },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("Restore Matrix chat keys") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Enter the recovery key from your Matrix client's secure backup.")
                    OutlinedSecureTextField(
                        state = key,
                        label = { Text("Recovery key") },
                        textObfuscationMode = TextObfuscationMode.Hidden,
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = key.text.isNotBlank(), onClick = {
                    val entered = key.text.toString()
                    recoveryOpen = false
                    Accounts.run("Restoring Matrix chat keys…") {
                        MatrixCrypto(app, deviceId).recover(entered)
                        refreshTick++
                        Accounts.notice = "Matrix chat keys restored."
                    }
                }) { Text("Restore") }
            },
            dismissButton = { TextButton(onClick = { recoveryOpen = false }) { Text("Cancel") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MatrixPairingDialog(
    app: Context,
    deviceId: String,
    onDismiss: () -> Unit,
    onVerified: () -> Unit,
    onUseRecoveryKey: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val pairing = remember(deviceId) { MatrixCrypto(app, deviceId).startPairing(scope, Accounts.scope) }
    val state by pairing.state.collectAsState()

    DisposableEffect(pairing) {
        onDispose { pairing.close() }
    }

    LaunchedEffect(state) {
        val s = state
        if (s is MatrixCrypto.PairingState.Verified && s.backupEnabled) {
            onVerified()
        }
    }

    AlertDialog(
        onDismissRequest = {
            pairing.cancel()
            onDismiss()
        },
        title = { Text("Verify Matrix device") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (val s = state) {
                    MatrixCrypto.PairingState.Starting -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text("Starting verification request…")
                        }
                    }
                    MatrixCrypto.PairingState.WaitingForDevice -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text("Open Element X or another verified Matrix client and accept the verification request for Prism ($deviceId).")
                        }
                    }
                    MatrixCrypto.PairingState.StartingSas -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text("Accepted! Preparing emoji comparison…")
                        }
                    }
                    is MatrixCrypto.PairingState.CompareEmojis -> {
                        Text("Confirm that these emojis match the ones shown on your other Matrix device:")
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            s.emojis.forEach { emoji ->
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(emoji.symbol, style = MaterialTheme.typography.headlineSmall)
                                    Text(
                                        emoji.description,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }
                    }
                    is MatrixCrypto.PairingState.CompareDecimals -> {
                        Text("Confirm that these numbers match the ones shown on your other Matrix device:")
                        Text(
                            s.decimals.joinToString("  ·  "),
                            style = MaterialTheme.typography.headlineSmall,
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Center,
                        )
                    }
                    MatrixCrypto.PairingState.Confirming -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text("Waiting for the other device to confirm and share encryption keys…")
                        }
                    }
                    is MatrixCrypto.PairingState.Verified -> {
                        if (s.backupEnabled) {
                            Text("Verified! Encryption keys synced.")
                        } else {
                            Text("Device verified, but chat key backup isn't enabled yet. You can restore chat keys with your recovery key.")
                        }
                    }
                    is MatrixCrypto.PairingState.Cancelled -> {
                        Text(s.reason, color = MaterialTheme.colorScheme.error)
                    }
                    is MatrixCrypto.PairingState.Failed -> {
                        Text(s.message, color = MaterialTheme.colorScheme.error)
                    }
                }
                val showRecovery = state !is MatrixCrypto.PairingState.Confirming &&
                    (state as? MatrixCrypto.PairingState.Verified)?.backupEnabled != true
                if (showRecovery) {
                    TextButton(
                        onClick = {
                            pairing.cancel()
                            onUseRecoveryKey()
                        },
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text("Use recovery key instead…")
                    }
                }
            }
        },
        confirmButton = {
            when (val s = state) {
                is MatrixCrypto.PairingState.CompareEmojis,
                is MatrixCrypto.PairingState.CompareDecimals -> {
                    TextButton(onClick = { pairing.approve() }) { Text("They match") }
                }
                is MatrixCrypto.PairingState.Verified -> {
                    if (!s.backupEnabled) {
                        TextButton(onClick = onDismiss) { Text("Done") }
                    }
                }
                else -> {}
            }
        },
        dismissButton = {
            when (state) {
                is MatrixCrypto.PairingState.CompareEmojis,
                is MatrixCrypto.PairingState.CompareDecimals -> {
                    TextButton(onClick = {
                        pairing.decline()
                        onDismiss()
                    }) { Text("They don't match") }
                }
                is MatrixCrypto.PairingState.Verified -> {}
                else -> {
                    TextButton(onClick = {
                        pairing.cancel()
                        onDismiss()
                    }) { Text("Cancel") }
                }
            }
        },
    )
}
