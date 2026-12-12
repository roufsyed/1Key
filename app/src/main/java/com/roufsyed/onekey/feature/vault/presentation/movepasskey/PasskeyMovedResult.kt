package com.roufsyed.onekey.feature.vault.presentation.movepasskey

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.flow.StateFlow

/**
 * The result the move screen leaves on the detail screen of the entry the
 * passkey left, in that back-stack entry's saved state: the id of the entry
 * it moved to. Only an id is kept there, never a title.
 */
object PasskeyMovedResult {
    private const val KEY = "passkey_moved_to"

    fun leave(handle: SavedStateHandle, targetId: String) {
        handle[KEY] = targetId
    }

    /** The id of the entry the passkey moved to, until its message has [ended]; null when there is none. */
    fun observe(handle: SavedStateHandle): StateFlow<String?> = handle.getStateFlow(KEY, null)

    /**
     * The message for the result ended: shown in full, dismissed, or cut short
     * when its screen left. It is kept only when the vault is locked, so a
     * message a lock cut short shows again after unlock, and any other shows
     * once. It sets null rather than removing the key: removing it drops the
     * flow without telling its collectors, so the screen would keep the id and
     * show the message again.
     */
    fun ended(handle: SavedStateHandle, vaultUnlocked: Boolean) {
        if (vaultUnlocked) handle[KEY] = null
    }
}
