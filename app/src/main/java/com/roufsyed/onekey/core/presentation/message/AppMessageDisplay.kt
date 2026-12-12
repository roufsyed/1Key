package com.roufsyed.onekey.core.presentation.message

import com.roufsyed.onekey.core.domain.usecase.CombineOutcome
import com.roufsyed.onekey.core.domain.usecase.PasskeyMoveOutcome

/** How an [AppMessage] shows: its text, and whether it stays up longer because it asks the user to do something. */
data class AppMessageDisplay(val text: String, val long: Boolean)

/**
 * The snackbar for [message], built when it is shown. [titleOf] reads an
 * entry's title at that moment and gives null when the entry can no longer be
 * read, so no title is held while the vault is locked.
 */
suspend fun appMessageDisplay(message: AppMessage, titleOf: suspend (String) -> String?): AppMessageDisplay =
    when (message) {
        is AppMessage.CombineEnded -> when (val outcome = message.outcome) {
            is CombineOutcome.Combined -> {
                val title = titleOf(outcome.survivorId)?.takeIf { it.isNotBlank() }
                AppMessageDisplay(if (title == null) "Entries combined." else "Combined into \"$title\"", long = false)
            }
            CombineOutcome.Changed -> AppMessageDisplay(
                "One of these entries changed while you were reviewing. Check the choices again.",
                long = true,
            )
            CombineOutcome.RecycleBinChanged -> AppMessageDisplay(
                "The recycle bin was turned on or off while you were reviewing. Check what happens to the other entry.",
                long = true,
            )
            CombineOutcome.NotReady -> AppMessageDisplay("1Key is still updating your vault. Try again in a moment.", long = true)
            CombineOutcome.VaultLocked -> AppMessageDisplay("The vault locked before combining started. Nothing was changed.", long = true)
            CombineOutcome.Failed -> AppMessageDisplay("Couldn't combine these entries. Nothing was changed.", long = true)
        }
        AppMessage.CombineEntryGone -> AppMessageDisplay("This entry is no longer in the vault.", long = false)
        is AppMessage.PasskeyMoveEnded -> when (message.outcome) {
            PasskeyMoveOutcome.MOVED -> AppMessageDisplay(PasskeyMoveMessages.moved(titleOf(message.targetId)), long = false)
            PasskeyMoveOutcome.CHANGED -> AppMessageDisplay(PasskeyMoveMessages.CHANGED, long = true)
            PasskeyMoveOutcome.NOT_READY -> AppMessageDisplay(PasskeyMoveMessages.NOT_READY, long = true)
            PasskeyMoveOutcome.FAILED -> AppMessageDisplay(PasskeyMoveMessages.FAILED, long = true)
        }
    }

/**
 * What a passkey move says when it ends: on the move screen, on the entry the
 * passkey left, or on the app-root snackbar when those screens are gone.
 */
object PasskeyMoveMessages {
    const val CHANGED = "This passkey or one of the entries changed. Nothing was moved."
    const val NOT_READY = "1Key is still updating your vault. Try again in a moment."
    const val FAILED = "Couldn't move this passkey. Nothing was moved."

    /** [targetTitle] is null when the entry can no longer be read. */
    fun moved(targetTitle: String?): String =
        if (targetTitle.isNullOrBlank()) "Passkey moved." else "Passkey moved to \"$targetTitle\""

    /** After a move that left nothing in the entry the passkey came from but its name and sign-in details. */
    fun movedLeavingNothing(targetTitle: String?): String {
        val moved = if (targetTitle.isNullOrBlank()) "Passkey moved" else "Passkey moved to \"$targetTitle\""
        return "$moved. Nothing else is left in this entry."
    }
}
