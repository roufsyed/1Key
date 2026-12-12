package com.roufsyed.onekey.feature.vault.presentation.movepasskey

import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The result the move screen leaves on the entry the passkey left (plan section 7.6). */
class PasskeyMovedResultTest {

    @Test fun the_entry_screen_reads_where_the_passkey_went() {
        val handle = SavedStateHandle()
        val result = PasskeyMovedResult.observe(handle)
        assertNull(result.value)

        PasskeyMovedResult.leave(handle, "t")
        assertEquals("t", result.value)
    }

    @Test fun a_message_that_ended_shows_once_even_to_the_flow_already_collected() {
        val handle = SavedStateHandle()
        val result = PasskeyMovedResult.observe(handle)
        PasskeyMovedResult.leave(handle, "t")

        PasskeyMovedResult.ended(handle, vaultUnlocked = true)
        assertNull("the screen keeps collecting this same flow", result.value)
        assertNull(PasskeyMovedResult.observe(handle).value)
    }

    @Test fun a_message_a_lock_cut_short_shows_again_after_unlock() {
        val handle = SavedStateHandle()
        val result = PasskeyMovedResult.observe(handle)
        PasskeyMovedResult.leave(handle, "t")

        PasskeyMovedResult.ended(handle, vaultUnlocked = false)
        assertEquals("t", result.value)
    }
}
