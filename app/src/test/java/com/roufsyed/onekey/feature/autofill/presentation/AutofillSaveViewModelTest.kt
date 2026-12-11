package com.roufsyed.onekey.feature.autofill.presentation

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.usecase.InMemoryCredentialRepository
import com.roufsyed.onekey.feature.autofill.domain.AutofillCaptureBuffer
import com.roufsyed.onekey.feature.autofill.presentation.AutofillSaveViewModel.SaveOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The save sheet found its match when it opened, possibly minutes before the
 * user taps Update. These tests change the entry in that gap and check that
 * Update never writes the old copy back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AutofillSaveViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val entryChanged = SaveOutcome.Failed(AutofillSaveViewModel.ENTRY_CHANGED)

    private val entry = Credential(
        id = "e1",
        title = "Example",
        username = "ann@example.com",
        password = "old password",
        url = "https://example.com",
        notes = "first note",
        otpParams = null,
        tags = listOf("work"),
        customFields = emptyList(),
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        AutofillCaptureBuffer.clear()
    }

    /** Opens the sheet for a new password on example.com, and checks it matched [entry]. */
    private fun TestScope.openSheet(repo: InMemoryCredentialRepository): AutofillSaveViewModel {
        val vm = AutofillSaveViewModel(repo, RuntimeEnvironment.getApplication(), SavedStateHandle())
        val token = AutofillCaptureBuffer.store(
            username = "ann@example.com",
            password = "new password",
            packageName = "org.mozilla.firefox",
            webDomain = "example.com",
        )
        vm.hydrate(token)
        vm.searchExisting()
        advanceUntilIdle()
        assertEquals("e1", vm.matchedExisting.value?.id)
        return vm
    }

    @Test
    fun update_puts_the_new_password_on_the_entry_as_it_is_now() = runTest(dispatcher) {
        val repo = InMemoryCredentialRepository(listOf(entry))
        val vm = openSheet(repo)
        // Edited in the app while the sheet was open.
        repo.saveCredential(repo.rows.getValue("e1").copy(notes = "edited in the app", tags = listOf("work", "home")))

        vm.save(updateInPlace = true)
        advanceUntilIdle()

        assertEquals(SaveOutcome.Saved, vm.outcome.value)
        val stored = repo.rows.getValue("e1")
        assertEquals("new password", stored.password)
        assertEquals("edited in the app", stored.notes)
        assertEquals(listOf("work", "home"), stored.tags)
        assertEquals(1, repo.rows.size)
    }

    @Test
    fun update_refuses_when_the_entry_went_to_the_recycle_bin() = runTest(dispatcher) {
        val repo = InMemoryCredentialRepository(listOf(entry))
        val vm = openSheet(repo)
        repo.deleteCredential("e1")

        vm.save(updateInPlace = true)
        advanceUntilIdle()

        assertEquals(entryChanged, vm.outcome.value)
        val stored = repo.rows.getValue("e1")
        assertNotNull(stored.deletedAt)
        assertEquals("old password", stored.password)
        assertEquals(1, repo.rows.size)
    }

    @Test
    fun update_does_not_bring_back_a_deleted_entry() = runTest(dispatcher) {
        val repo = InMemoryCredentialRepository(listOf(entry))
        val vm = openSheet(repo)
        repo.hardDeleteCredential("e1")

        vm.save(updateInPlace = true)
        advanceUntilIdle()

        assertEquals(entryChanged, vm.outcome.value)
        assertTrue(repo.rows.isEmpty())
    }

    @Test
    fun update_refuses_when_the_entry_now_has_another_website() = runTest(dispatcher) {
        val repo = InMemoryCredentialRepository(listOf(entry))
        val vm = openSheet(repo)
        repo.saveCredential(repo.rows.getValue("e1").copy(url = "https://example.org"))

        vm.save(updateInPlace = true)
        advanceUntilIdle()

        assertEquals(entryChanged, vm.outcome.value)
        val stored = repo.rows.getValue("e1")
        assertEquals("old password", stored.password)
        assertEquals("https://example.org", stored.url)
    }

    @Test
    fun update_refuses_when_the_entry_now_has_another_username() = runTest(dispatcher) {
        val repo = InMemoryCredentialRepository(listOf(entry))
        val vm = openSheet(repo)
        repo.saveCredential(repo.rows.getValue("e1").copy(username = "ann.work@example.com"))

        vm.save(updateInPlace = true)
        advanceUntilIdle()

        assertEquals(entryChanged, vm.outcome.value)
        val stored = repo.rows.getValue("e1")
        assertEquals("old password", stored.password)
        assertEquals("ann.work@example.com", stored.username)
    }

    @Test
    fun update_refuses_when_the_entry_changes_during_the_save() = runTest(dispatcher) {
        val repo = InMemoryCredentialRepository(listOf(entry))
        val vm = openSheet(repo)
        repo.onReadForUpdate = { id -> repo.toggleFavorite(id, true) }

        vm.save(updateInPlace = true)
        advanceUntilIdle()

        assertEquals(entryChanged, vm.outcome.value)
        val stored = repo.rows.getValue("e1")
        assertTrue(stored.isFavorite)
        assertEquals("old password", stored.password)
    }

    @Test
    fun save_as_new_adds_a_separate_entry() = runTest(dispatcher) {
        val repo = InMemoryCredentialRepository(listOf(entry))
        val vm = openSheet(repo)

        vm.save(updateInPlace = false)
        advanceUntilIdle()

        assertEquals(SaveOutcome.Saved, vm.outcome.value)
        assertEquals(2, repo.rows.size)
        assertEquals("old password", repo.rows.getValue("e1").password)
        val added = repo.rows.values.single { it.id != "e1" }
        assertEquals("new password", added.password)
        assertEquals("https://example.com", added.url)
    }
}
