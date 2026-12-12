package com.roufsyed.onekey.core.presentation.util

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The delete message must always go by itself. With an action label and no duration,
 * Material 3 keeps a message up until it is tapped, covering every screen beneath it.
 */
class DeleteMessageTest {

    @Test fun a_delete_to_the_bin_offers_undo_and_close_and_times_out() = runTest {
        val host = SnackbarHostState()
        val shown = async { host.showDeleteMessage("Moved to recycle bin", undoable = true) }
        runCurrent()

        val visuals = checkNotNull(host.currentSnackbarData) { "no message is showing" }.visuals
        assertEquals("Moved to recycle bin", visuals.message)
        assertEquals("Undo", visuals.actionLabel)
        assertTrue(visuals.withDismissAction)
        assertEquals(SnackbarDuration.Long, visuals.duration)

        host.currentSnackbarData?.dismiss()
        assertEquals(SnackbarResult.Dismissed, shown.await())
    }

    @Test fun a_permanent_delete_offers_nothing_and_times_out() = runTest {
        val host = SnackbarHostState()
        val shown = async { host.showDeleteMessage("Deleted", undoable = false) }
        runCurrent()

        val visuals = checkNotNull(host.currentSnackbarData) { "no message is showing" }.visuals
        assertNull(visuals.actionLabel)
        assertFalse(visuals.withDismissAction)
        assertEquals(SnackbarDuration.Short, visuals.duration)

        host.currentSnackbarData?.dismiss()
        assertEquals(SnackbarResult.Dismissed, shown.await())
    }

    @Test fun undo_reports_the_action() = runTest {
        val host = SnackbarHostState()
        val shown = async { host.showDeleteMessage("3 credentials moved to recycle bin", undoable = true) }
        runCurrent()

        checkNotNull(host.currentSnackbarData) { "no message is showing" }.performAction()
        assertEquals(SnackbarResult.ActionPerformed, shown.await())
    }
}
