package com.roufsyed.onekey.feature.vault.presentation.movepasskey

import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.presentation.message.PasskeyMoveMessages

/** The snackbar on the entry a passkey moved from: its text, and whether it offers Delete. */
data class PasskeyMovedMessage(val text: String, val offersDelete: Boolean)

/**
 * The message after a passkey moved from [source] to the entry titled
 * [targetTitle], which is null when that entry can no longer be read. When
 * nothing is left in [source] but its name and sign-in details, the message
 * says so and offers Delete, which only opens the usual delete dialog.
 * Nothing left means no password, 2FA, notes, custom field with a value or
 * passkey ([passkeysLeft] counts the passkeys still on it), and no old
 * password in its history ([oldPasswordsInHistory]), since deleting the entry
 * deletes its history too. Anything that could not be read offers nothing.
 */
fun passkeyMovedMessage(
    source: Credential?,
    passkeysLeft: Int?,
    oldPasswordsInHistory: Boolean?,
    targetTitle: String?,
): PasskeyMovedMessage {
    val nothingLeft = source != null && source.deletedAt == null && passkeysLeft == 0 &&
        oldPasswordsInHistory == false && source.holdsNothingElse()
    return if (nothingLeft) {
        PasskeyMovedMessage(PasskeyMoveMessages.movedLeavingNothing(targetTitle), offersDelete = true)
    } else {
        PasskeyMovedMessage(PasskeyMoveMessages.moved(targetTitle), offersDelete = false)
    }
}

/** No password, 2FA, notes or custom field with a value. Notes of only white space hold nothing. */
private fun Credential.holdsNothingElse(): Boolean =
    password.isEmpty() &&
        otpParams?.secret.isNullOrBlank() &&
        notes.isBlank() &&
        CustomField.pruneBlank(customFields).isEmpty()
