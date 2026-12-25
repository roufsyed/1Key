package com.roufsyed.onekey.feature.vault.presentation.screen.passkey

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import com.roufsyed.onekey.core.domain.usecase.PasskeyNames
import com.roufsyed.onekey.core.domain.usecase.PasskeyNamesEditOutcome
import com.roufsyed.onekey.core.presentation.lockaware.LockAwareDialog
import com.roufsyed.onekey.core.presentation.lockaware.LockAwareOutlinedTextField
import kotlinx.coroutines.launch

/**
 * The passkeys attached to a credential, in view mode of the detail screen:
 * one card per passkey with the full record laid out line by line. Rows and
 * the delete confirmation are shared with the Passkeys tab ([PasskeyRow],
 * [DeletePasskeyDialog]). A row has an edit button, which opens a dialog for
 * the passkey's names, only when [onSaveNames] is supplied, and a move button
 * only when [onMove] is supplied; neither is for an entry in the recycle bin.
 */
@Composable
internal fun PasskeysSection(
    passkeys: List<PasskeySummary>,
    onDelete: (String) -> Unit,
    onMove: ((String) -> Unit)? = null,
    onSaveNames: (suspend (PasskeySummary, PasskeyNames) -> PasskeyNamesEditOutcome)? = null,
) {
    var pendingDelete by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingEdit by rememberSaveable { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(
            "Passkeys (${passkeys.size})",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        passkeys.forEach { passkey ->
            Spacer(Modifier.height(10.dp))
            Card(modifier = Modifier.fillMaxWidth()) {
                PasskeyRow(
                    passkey = passkey,
                    onEdit = onSaveNames?.let { { pendingEdit = passkey.id } },
                    onMove = onMove?.let { move -> { move(passkey.id) } },
                    onDelete = { pendingDelete = passkey.id },
                    detailed = true,
                    modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 14.dp, bottom = 16.dp),
                )
            }
        }
    }

    pendingDelete?.let { id ->
        DeletePasskeyDialog(
            target = passkeys.firstOrNull { it.id == id },
            onConfirm = {
                pendingDelete = null
                onDelete(id)
            },
            onDismiss = { pendingDelete = null },
        )
    }

    // Shown while the passkey is on this entry. Keyed on it, so nothing typed
    // for one passkey can show for another.
    pendingEdit?.let { id ->
        val save = onSaveNames ?: return@let
        val target = passkeys.firstOrNull { it.id == id } ?: return@let
        key(id) {
            EditPasskeyNamesDialog(
                passkey = target,
                onSave = { names -> save(target, names) },
                onClose = { pendingEdit = null },
            )
        }
    }
}

/**
 * Edits the three names of [passkey], each on one line, prefilled with the
 * stored ones. Save is enabled while the names, as a save would store them,
 * keep an account name or a username and differ from the stored ones, and not
 * while a save runs. [onSave] writes them: saved, or the passkey gone, closes
 * the dialog through [onClose]; a failed write keeps what was typed and says
 * so; a locked vault leaves the dialog as it is, as the lock screen takes over.
 */
@Composable
private fun EditPasskeyNamesDialog(
    passkey: PasskeySummary,
    onSave: suspend (PasskeyNames) -> PasskeyNamesEditOutcome,
    onClose: () -> Unit,
) {
    var rpName by rememberSaveable { mutableStateOf(passkey.rpName) }
    var userDisplayName by rememberSaveable { mutableStateOf(passkey.userDisplayName) }
    var userName by rememberSaveable { mutableStateOf(passkey.userName) }
    var failed by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val stored = PasskeyNames.of(passkey)
    val typed = PasskeyNames(rpName = rpName, userName = userName, userDisplayName = userDisplayName)
    val needsName = typed.needsAccountNameOrUsername

    LockAwareDialog(
        onDismissRequest = onClose,
        icon = { Icon(Icons.Outlined.Key, contentDescription = null) },
        title = { Text("Edit passkey names") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Changes how this passkey is shown in 1Key and when Android asks which passkey to use. " +
                        "The site is not told, and signing in works as before.",
                )
                LockAwareOutlinedTextField(
                    value = rpName,
                    onValueChange = { rpName = it },
                    label = { Text("Site name") },
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    singleLine = true,
                )
                LockAwareOutlinedTextField(
                    value = userDisplayName,
                    onValueChange = { userDisplayName = it },
                    label = { Text("Account name") },
                    modifier = Modifier.fillMaxWidth(),
                    isError = needsName,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    singleLine = true,
                )
                LockAwareOutlinedTextField(
                    value = userName,
                    onValueChange = { userName = it },
                    label = { Text("Username") },
                    modifier = Modifier.fillMaxWidth(),
                    supportingText = if (needsName) {
                        { Text("Enter an account name or a username.") }
                    } else {
                        null
                    },
                    isError = needsName,
                    singleLine = true,
                )
                if (failed) {
                    Text("Couldn't save the names. Try again.", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    // Checked again on the state as it is now, which can be ahead of this
                    // frame: one tap writes once, and only names the rule accepts.
                    val names = PasskeyNames(rpName = rpName, userName = userName, userDisplayName = userDisplayName)
                        .toSaveOver(stored)
                    if (!saving && names != null) {
                        saving = true
                        failed = false
                        scope.launch {
                            val outcome = onSave(names)
                            saving = false
                            when (outcome) {
                                PasskeyNamesEditOutcome.SAVED, PasskeyNamesEditOutcome.GONE -> onClose()
                                PasskeyNamesEditOutcome.FAILED -> failed = true
                                PasskeyNamesEditOutcome.VAULT_LOCKED -> Unit
                            }
                        }
                    }
                },
                enabled = !saving && typed.toSaveOver(stored) != null,
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}
