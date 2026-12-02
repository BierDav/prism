// The Phone tab's QuickMe section (QuickMe.kt): who is signed in to Prism's
// account and what it links, Sign in / Sign out, where to link Gmail and
// Microsoft, and the accounts it connects beside QuickMe: Matrix (MAS) and
// FH OÖ Moodle.

package at.quickme.prism

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
                val linked = status.identities.joinToString(", ") { i ->
                    QuickMe.targetName(i.target) + (i.email.ifEmpty { i.name }.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: "")
                }
                Text(
                    if (linked.isEmpty()) "No accounts linked yet." else "Linked: $linked",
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
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            val fallback = Settings.matrixAccessToken(context).isNotBlank() && Settings.matrixHomeserver(context).isNotBlank()
            StatusRow(
                Icons.AutoMirrored.Rounded.Send,
                "Matrix",
                when {
                    matrix != null -> "Signed in" + (matrix.userId.takeIf { it.isNotEmpty() }?.let { " as $it" } ?: "") + " through QuickMe"
                    fallback -> "Using the token from the settings (${Settings.matrixHomeserver(context)})"
                    else -> "Not connected"
                },
                if (matrix != null || fallback) Health.Good else Health.Off,
            ) {
                if (matrix != null) {
                    TextButton(onClick = { MatrixAuth.signOut(context) }, enabled = busy == null, shapes = ButtonDefaults.shapes()) {
                        Text("Sign out")
                    }
                } else {
                    FilledTonalButton(onClick = { MatrixAuth.signIn(context) }, enabled = busy == null, shapes = ButtonDefaults.shapes()) {
                        Text("Connect")
                    }
                }
            }

            if (matrix != null) {
                MatrixRecoveryButton(app, matrix.deviceId, busy == null)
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


@Composable
private fun MatrixRecoveryButton(app: Context, deviceId: String, enabled: Boolean) {
    var open by remember(deviceId) { mutableStateOf(false) }
    TextButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.padding(start = 48.dp)) {
        Text("Restore Matrix chat keys…")
    }
    if (open) {
        val key = remember { TextFieldState() }
        AlertDialog(
            onDismissRequest = { open = false },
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
                    open = false
                    Accounts.run("Restoring Matrix chat keys…") {
                        MatrixCrypto(app, deviceId).recover(entered)
                        Accounts.notice = "Matrix chat keys restored."
                    }
                }) { Text("Restore") }
            },
            dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } },
        )
    }
}
