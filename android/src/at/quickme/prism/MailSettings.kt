// Mail server configuration UI on the Phone tab, synced across devices via Rocky.

package at.quickme.prism

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Email
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import at.quickme.prism.core.QuickMeOidc
import at.quickme.prism.shared.MailAccount
import at.quickme.prism.ui.Health
import at.quickme.prism.ui.Panel
import at.quickme.prism.ui.SectionHeader
import at.quickme.prism.ui.StatusRow
import java.util.UUID

@Composable
internal fun MailSettingsSection() {
    val context = LocalContext.current
    val state = rememberMailSettings()
    val accounts = state.settings?.accounts.orEmpty()
    var editing by remember { mutableStateOf<MailAccount?>(null) }
    var isNew by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionHeader("Mail", Modifier.padding(start = 4.dp, top = 8.dp))
        Panel {
            if (accounts.isEmpty()) {
                Text(
                    "No mail servers configured yet. Accounts added here sync across your devices via Rocky.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                accounts.forEachIndexed { index, account ->
                    if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    StatusRow(
                        icon = Icons.Rounded.Email,
                        title = account.displayName,
                        detail = if (account.usesQuickMe) account.summary + " · via QuickMe" else account.summary,
                        health = if (account.enabled) Health.Good else Health.Off,
                    ) {
                        FilledTonalIconButton(onClick = {
                            isNew = false
                            editing = account
                        }) {
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "Edit ${account.displayName}")
                        }
                    }
                }
            }

            state.error?.let { err ->
                Text(
                    err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalButton(
                    onClick = {
                        isNew = true
                        editing = MailAccount.gmail(UUID.randomUUID().toString())
                    },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.padding(end = 6.dp))
                    Text("Add mail server")
                }
                if (state.saving) {
                    Text(
                        "Syncing…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    editing?.let { current ->
        MailAccountSheet(
            initial = current,
            isNew = isNew,
            onDismiss = { editing = null },
            onSave = { saved ->
                state.upsert(context, saved)
                editing = null
            },
            onDelete = if (isNew) null else {
                {
                    state.delete(context, current.id)
                    editing = null
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MailAccountSheet(
    initial: MailAccount,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (MailAccount) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var label by remember(initial.id) { mutableStateOf(initial.label) }
    var email by remember(initial.id) { mutableStateOf(initial.email) }
    var protocol by remember(initial.id) { mutableStateOf(initial.protocol) }
    var imapHost by remember(initial.id) { mutableStateOf(initial.imapHost) }
    var imapPort by remember(initial.id) { mutableStateOf(initial.imapPort.toString()) }
    var imapTls by remember(initial.id) { mutableStateOf(initial.imapTls) }
    var smtpHost by remember(initial.id) { mutableStateOf(initial.smtpHost) }
    var smtpPort by remember(initial.id) { mutableStateOf(initial.smtpPort.toString()) }
    var smtpTls by remember(initial.id) { mutableStateOf(initial.smtpTls) }
    var jmapUrl by remember(initial.id) { mutableStateOf(initial.jmapUrl) }
    var username by remember(initial.id) { mutableStateOf(initial.username) }
    val passwordState = rememberTextFieldState(initial.password)
    var enabled by remember(initial.id) { mutableStateOf(initial.enabled) }
    var showPassword by remember(initial.id) { mutableStateOf(false) }
    var validationError by remember(initial.id) { mutableStateOf<String?>(null) }
    var confirmDelete by remember(initial.id) { mutableStateOf(false) }

    fun applyPreset(preset: MailAccount) {
        label = preset.label
        protocol = preset.protocol
        imapHost = preset.imapHost
        imapPort = preset.imapPort.toString()
        imapTls = preset.imapTls
        smtpHost = preset.smtpHost
        smtpPort = preset.smtpPort.toString()
        smtpTls = preset.smtpTls
        jmapUrl = preset.jmapUrl
        validationError = null
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                if (isNew) "Add mail server" else "Edit ${initial.displayName}",
                style = MaterialTheme.typography.titleLarge,
            )

            if (isNew) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = protocol == MailAccount.PROTOCOL_IMAP_SMTP && imapHost == "imap.gmail.com",
                        onClick = { applyPreset(MailAccount.gmail(initial.id)) },
                        label = { Text("Gmail") },
                    )
                    FilterChip(
                        selected = protocol == MailAccount.PROTOCOL_IMAP_SMTP && imapHost == "imap.world4you.com",
                        onClick = { applyPreset(MailAccount.world4you(initial.id)) },
                        label = { Text("World4You") },
                    )
                    FilterChip(
                        selected = protocol == MailAccount.PROTOCOL_JMAP,
                        onClick = { applyPreset(MailAccount.jmap(initial.id)) },
                        label = { Text("JMAP") },
                    )
                    FilterChip(
                        selected = protocol == MailAccount.PROTOCOL_IMAP_SMTP &&
                            imapHost != "imap.gmail.com" && imapHost != "imap.world4you.com",
                        onClick = { applyPreset(MailAccount.custom(initial.id)) },
                        label = { Text("Custom") },
                    )
                }
            }

            OutlinedTextField(
                value = label,
                onValueChange = { label = it },
                label = { Text("Label") },
                placeholder = { Text("Gmail, World4You, Work…") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = email,
                onValueChange = { email = it; validationError = null },
                label = { Text("Email address") },
                placeholder = { Text("you@example.com") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = protocol == MailAccount.PROTOCOL_IMAP_SMTP,
                    onClick = { protocol = MailAccount.PROTOCOL_IMAP_SMTP },
                    label = { Text("IMAP / SMTP") },
                )
                FilterChip(
                    selected = protocol == MailAccount.PROTOCOL_JMAP,
                    onClick = { protocol = MailAccount.PROTOCOL_JMAP },
                    label = { Text("JMAP") },
                )
            }

            if (protocol == MailAccount.PROTOCOL_JMAP) {
                OutlinedTextField(
                    value = jmapUrl,
                    onValueChange = { jmapUrl = it; validationError = null },
                    label = { Text("JMAP session URL") },
                    placeholder = { Text("https://api.fastmail.com/jmap/session") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Text("Incoming (IMAP)", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = imapHost,
                        onValueChange = { imapHost = it; validationError = null },
                        label = { Text("IMAP host") },
                        placeholder = { Text("imap.world4you.com") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = imapPort,
                        onValueChange = { imapPort = it.filter(Char::isDigit) },
                        label = { Text("Port") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(0.45f),
                    )
                }
                TlsPicker("IMAP security", imapTls) { imapTls = it }

                Text("Outgoing (SMTP)", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = smtpHost,
                        onValueChange = { smtpHost = it; validationError = null },
                        label = { Text("SMTP host") },
                        placeholder = { Text("smtp.world4you.com") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = smtpPort,
                        onValueChange = { smtpPort = it.filter(Char::isDigit) },
                        label = { Text("Port") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(0.45f),
                    )
                }
                TlsPicker("SMTP security", smtpTls) { smtpTls = it }
            }

            if (initial.usesQuickMe) {
                // XOAUTH2 with the linked account's token from QuickMe (QuickMe.kt): no password here.
                Text(
                    "Signs in via QuickMe with the linked ${QuickMe.targetName(initial.quickmeTarget)} account; no password. " +
                        "Linked accounts are managed at ${QuickMeOidc.ACCOUNT_SECURITY}.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("Username (optional, defaults to email)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedSecureTextField(
                    state = passwordState,
                    label = { Text(if (protocol == MailAccount.PROTOCOL_JMAP) "API token / password" else "Password / app password") },
                    textObfuscationMode = if (showPassword) TextObfuscationMode.Visible else TextObfuscationMode.RevealLastTyped,
                    trailingIcon = {
                        TextButton(onClick = { showPassword = !showPassword }) {
                            Text(if (showPassword) "Hide" else "Show")
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Enabled", style = MaterialTheme.typography.bodyLarge)
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }

            validationError?.let { msg ->
                Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onDelete != null) {
                    TextButton(onClick = { confirmDelete = true }) {
                        Icon(Icons.Rounded.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        Text("Delete", color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 4.dp))
                    }
                } else {
                    Spacer(Modifier.height(1.dp))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Button(
                        onClick = {
                            val trimmedEmail = email.trim()
                            if (trimmedEmail.isEmpty() || '@' !in trimmedEmail) {
                                validationError = "Enter a valid email address."
                                return@Button
                            }
                            if (protocol == MailAccount.PROTOCOL_JMAP) {
                                if (!jmapUrl.trim().startsWith("https://")) {
                                    validationError = "JMAP URL must start with https://."
                                    return@Button
                                }
                            } else {
                                if (imapHost.trim().isEmpty() && smtpHost.trim().isEmpty()) {
                                    validationError = "Enter at least an IMAP or SMTP host."
                                    return@Button
                                }
                            }
                            onSave(
                                // A copy, so what the sheet doesn't edit (auth, quickmeTarget) stays.
                                initial.copy(
                                    label = label.trim().ifEmpty { trimmedEmail },
                                    email = trimmedEmail,
                                    protocol = protocol,
                                    imapHost = imapHost.trim(),
                                    imapPort = imapPort.toIntOrNull()?.coerceIn(1, 65535) ?: 993,
                                    imapTls = imapTls,
                                    smtpHost = smtpHost.trim(),
                                    smtpPort = smtpPort.toIntOrNull()?.coerceIn(1, 65535) ?: 465,
                                    smtpTls = smtpTls,
                                    jmapUrl = jmapUrl.trim(),
                                    username = username.trim(),
                                    password = passwordState.text.toString(),
                                    enabled = enabled,
                                ),
                            )
                        },
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text("Save")
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (confirmDelete && onDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Remove ${initial.displayName}?") },
            text = { Text("This removes the mail server from Rocky on all your synced devices.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete()
                }) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun TlsPicker(label: String, selected: String, onSelect: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FilterChip(
            selected = selected == MailAccount.TLS_IMPLICIT,
            onClick = { onSelect(MailAccount.TLS_IMPLICIT) },
            label = { Text("SSL/TLS") },
        )
        FilterChip(
            selected = selected == MailAccount.TLS_STARTTLS,
            onClick = { onSelect(MailAccount.TLS_STARTTLS) },
            label = { Text("STARTTLS") },
        )
        FilterChip(
            selected = selected == MailAccount.TLS_NONE,
            onClick = { onSelect(MailAccount.TLS_NONE) },
            label = { Text("None") },
        )
    }
}
