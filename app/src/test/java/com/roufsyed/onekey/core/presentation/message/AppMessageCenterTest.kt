package com.roufsyed.onekey.core.presentation.message

import com.roufsyed.onekey.core.domain.usecase.CombineOutcome
import com.roufsyed.onekey.core.domain.usecase.PasskeyMoveOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

@OptIn(ExperimentalCoroutinesApi::class)
class AppMessageCenterTest {

    private val center = AppMessageCenter()
    private val shown = mutableListOf<AppMessage>()

    @Test fun messages_hold_kinds_and_ids_only() {
        fun fieldsOf(type: Class<*>) = type.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }.map { it.name to it.type }
        assertEquals(listOf("outcome" to CombineOutcome::class.java), fieldsOf(AppMessage.CombineEnded::class.java))
        assertEquals(listOf("survivorId" to String::class.java), fieldsOf(CombineOutcome.Combined::class.java))
        assertTrue(fieldsOf(AppMessage.CombineEntryGone::class.java).isEmpty())
    }

    @Test fun messages_wait_while_nothing_delivers_them() = runTest {
        // While the vault is locked the app runs no delivery.
        center.post(COMBINED)
        center.post(FAILED)
        runCurrent()
        assertEquals(listOf(COMBINED, FAILED), center.pending.value)
        assertTrue(shown.isEmpty())
    }

    @Test fun each_message_is_shown_once_in_order() = runTest {
        center.post(COMBINED)
        center.post(FAILED)
        backgroundScope.launch { center.deliver { shown += it } }
        runCurrent()
        assertEquals(listOf(COMBINED, FAILED), shown)
        assertTrue(center.pending.value.isEmpty())

        center.post(AppMessage.CombineEntryGone)
        runCurrent()
        assertEquals(listOf(COMBINED, FAILED, AppMessage.CombineEntryGone), shown)
        assertTrue(center.pending.value.isEmpty())
    }

    @Test fun a_message_on_screen_when_the_vault_locks_is_shown_again_after_unlock() = runTest {
        center.post(COMBINED)
        center.post(FAILED)
        val onScreen = CompletableDeferred<Unit>()
        val beforeLock = backgroundScope.launch { center.deliver { shown += it; onScreen.await() } }
        runCurrent()
        assertEquals(listOf(COMBINED), shown)

        beforeLock.cancel()
        runCurrent()
        assertEquals("still queued, in order", listOf(COMBINED, FAILED), center.pending.value)

        backgroundScope.launch { center.deliver { shown += it } }
        runCurrent()
        assertEquals(listOf(COMBINED, COMBINED, FAILED), shown)
        assertTrue(center.pending.value.isEmpty())
    }

    @Test fun messages_show_only_while_unlocked_and_a_lock_takes_one_down_until_unlock() = runTest {
        val unlocked = MutableStateFlow(false)
        val takenDown = mutableListOf<AppMessage>()
        val onScreen = mutableListOf<CompletableDeferred<Unit>>()
        center.post(COMBINED)
        backgroundScope.launch {
            center.deliverWhileUnlocked(unlocked) { message ->
                shown += message
                val dismissed = CompletableDeferred<Unit>().also { onScreen += it }
                try {
                    dismissed.await()
                } catch (e: CancellationException) {
                    takenDown += message
                    throw e
                }
            }
        }
        runCurrent()
        assertTrue("nothing shows while locked", shown.isEmpty())

        unlocked.value = true
        runCurrent()
        assertEquals(listOf(COMBINED), shown)

        unlocked.value = false
        runCurrent()
        assertEquals("the lock takes it down", listOf(COMBINED), takenDown)
        assertEquals("and keeps it queued", listOf(COMBINED), center.pending.value)

        unlocked.value = true
        runCurrent()
        assertEquals(listOf(COMBINED, COMBINED), shown)
        onScreen.last().complete(Unit)
        runCurrent()
        assertTrue(center.pending.value.isEmpty())
    }

    @Test fun the_same_message_posted_twice_is_shown_twice() = runTest {
        center.post(AppMessage.CombineEntryGone)
        center.post(AppMessage.CombineEntryGone)
        backgroundScope.launch { center.deliver { shown += it } }
        runCurrent()
        assertEquals(2, shown.size)
        assertTrue(center.pending.value.isEmpty())
    }

    @Test fun a_combine_names_the_entry_read_when_shown() = runTest {
        val read = mutableListOf<String>()
        val display = appMessageDisplay(COMBINED) { id -> read += id; "GitHub" }
        assertEquals(AppMessageDisplay("Combined into \"GitHub\"", long = false), display)
        assertEquals(listOf("s"), read)
    }

    @Test fun a_combine_whose_entry_cannot_be_read_says_entries_combined() = runTest {
        assertEquals("Entries combined.", appMessageDisplay(COMBINED) { null }.text)
        assertEquals("Entries combined.", appMessageDisplay(COMBINED) { " " }.text)
    }

    @Test fun every_other_outcome_has_fixed_text_and_stays_up_longer() = runTest {
        val texts = mapOf(
            CombineOutcome.Changed to "One of these entries changed while you were reviewing. Check the choices again.",
            CombineOutcome.RecycleBinChanged to
                "The recycle bin was turned on or off while you were reviewing. Check what happens to the other entry.",
            CombineOutcome.NotReady to "1Key is still updating your vault. Try again in a moment.",
            CombineOutcome.VaultLocked to "The vault locked before combining started. Nothing was changed.",
            CombineOutcome.Failed to "Couldn't combine these entries. Nothing was changed.",
        )
        texts.forEach { (outcome, text) ->
            val display = appMessageDisplay(AppMessage.CombineEnded(outcome)) { error("no title is read") }
            assertEquals(AppMessageDisplay(text, long = true), display)
        }
        val gone = appMessageDisplay(AppMessage.CombineEntryGone) { error("no title is read") }
        assertEquals("This entry is no longer in the vault.", gone.text)
        assertFalse(gone.long)
    }

    @Test fun a_passkey_move_names_the_entry_it_moved_to_when_shown() = runTest {
        val read = mutableListOf<String>()
        val moved = AppMessage.PasskeyMoveEnded(PasskeyMoveOutcome.MOVED, "t")
        assertEquals(AppMessageDisplay("Passkey moved to \"GitHub\"", long = false), appMessageDisplay(moved) { id -> read += id; "GitHub" })
        assertEquals(listOf("t"), read)
        assertEquals("Passkey moved.", appMessageDisplay(moved) { null }.text)
    }

    @Test fun a_passkey_move_that_changed_nothing_says_so_and_stays_up_longer() = runTest {
        val texts = mapOf(
            PasskeyMoveOutcome.CHANGED to "This passkey or one of the entries changed. Nothing was moved.",
            PasskeyMoveOutcome.NOT_READY to "1Key is still updating your vault. Try again in a moment.",
            PasskeyMoveOutcome.FAILED to "Couldn't move this passkey. Nothing was moved.",
        )
        texts.forEach { (outcome, text) ->
            val display = appMessageDisplay(AppMessage.PasskeyMoveEnded(outcome, "t")) { error("no title is read") }
            assertEquals(AppMessageDisplay(text, long = true), display)
        }
    }

    private companion object {
        val COMBINED = AppMessage.CombineEnded(CombineOutcome.Combined("s"))
        val FAILED = AppMessage.CombineEnded(CombineOutcome.Failed)
    }
}
