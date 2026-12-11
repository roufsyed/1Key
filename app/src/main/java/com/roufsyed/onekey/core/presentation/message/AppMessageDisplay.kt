package com.roufsyed.onekey.core.presentation.message

import com.roufsyed.onekey.core.domain.usecase.CombineOutcome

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
    }
