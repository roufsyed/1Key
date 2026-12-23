package com.roufsyed.onekey.feature.settings.presentation.viewmodel

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.LockReason
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.testing.FakeSettings
import com.roufsyed.onekey.testing.Gate
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.VaultEntries
import com.roufsyed.onekey.testing.newSettingsViewModel
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * "Delete vault" in Settings: [SettingsViewModel.deleteVaultContentsWithVerification], once the
 * user has confirmed with the master password.
 *
 * The delete locks the vault first (ResetVaultUseCase), so the Lock screen comes up over Settings
 * while it runs. Without "Pick up where you left off" the Lock screen drops the Settings screen,
 * and once its fade has ended Navigation clears its view model, which cancels the view model's
 * scope. With the setting on, the Settings screen stays under the Lock screen until the sign-up
 * replaces both, as soon as the reset has cleared the auth store, or until Android closes the
 * activity. Either way the delete has to run to its end, or the vault stays, part of it deleted,
 * behind a Lock screen. LockScreenRedirectTest and SettingsDeleteVaultTest cover the way to the
 * sign-up after it.
 *
 * The view model's coroutines run on an unconfined Main dispatcher, as Dispatchers.Main.immediate
 * runs a coroutine that a tap launches: at once, up to its first suspension. The password check and
 * the deletes run on real background threads, as in the app. A [Gate] holds one of them at an exact
 * point, and the tests wait for the delete's coroutine to end, never for a time. The view model sits
 * in a [ViewModelStore], so [ViewModelStore.clear] ends it as Navigation does: it cancels the view
 * model's scope.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsViewModelDeleteVaultTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var appScope: CoroutineScope
    private val rounds = mutableListOf<Round>()

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After fun tearDown() {
        rounds.forEach { it.store.clear() }
        appScope.cancel()
        Dispatchers.resetMain()
    }

    // -- The delete runs to its end --------------------------------------------------

    /**
     * The earliest moment that the Settings screen can go. Without "Pick up where you left off" the
     * Lock screen that the lock brings up drops it. With the setting, Android can close the activity
     * then, as it does at once with "Don't keep activities".
     */
    @Test fun the_delete_runs_to_its_end_when_the_screen_goes_right_after_the_lock() = runBlocking {
        val round = Round()
        round.vault.onLock = { round.store.clear() }

        val delete = round.confirm(round.vault.atTheCheck)
        round.vault.atTheCheck.release()
        awaitEnd(delete)

        round.assertDeleted("Cleared at the lock")
        assertTrue("The view model was cleared", round.scope.isCancelled)
    }

    @Test fun the_delete_runs_to_its_end_when_the_screen_goes_while_the_entries_are_deleted() = runBlocking {
        val round = Round()

        val delete = round.confirm(round.entries.atTheEntries)
        assertEquals("Locked first", listOf(CHECK, LOCK), round.vault.calls.toList())
        // The fade to the Lock screen has ended while a large vault's entries are still deleted.
        round.store.clear()
        round.entries.atTheEntries.release()
        awaitEnd(delete)

        round.assertDeleted("Cleared while the entries go")
    }

    /**
     * With "Pick up where you left off" the Settings screen stays under the Lock screen until the
     * sign-up takes the place of both, as soon as the reset has cleared the auth store. Its view
     * model can then be cleared before the reset's last steps, such as the clear of the app's
     * settings.
     */
    @Test fun the_delete_runs_to_its_end_when_the_screen_goes_once_the_auth_store_is_cleared() = runBlocking {
        val round = Round()
        round.vault.onStoreCleared = { round.store.clear() }

        val delete = round.confirm(round.vault.atTheCheck)
        round.vault.atTheCheck.release()
        awaitEnd(delete)

        round.assertDeleted("Cleared with the auth store")
        assertTrue("The view model was cleared", round.scope.isCancelled)
    }

    /** The user cannot cancel once they have tapped "Delete Vault": the dialog disables both buttons. */
    @Test fun the_delete_runs_to_its_end_when_the_screen_goes_while_the_password_is_checked() = runBlocking {
        val round = Round()

        val delete = round.confirm(round.vault.atTheCheck)
        // The user left 1Key during the check, the vault locked, and on the return the Lock screen
        // dropped the Settings screen before the check had ended.
        round.store.clear()
        round.vault.atTheCheck.release()
        awaitEnd(delete)

        round.assertDeleted("Cleared during the check")
    }

    @Test fun a_Settings_screen_that_is_still_there_hears_that_the_vault_is_deleted() = runBlocking {
        val round = Round()
        val heard = round.events()

        val delete = round.confirm(round.vault.atTheCheck)
        round.vault.atTheCheck.release()
        awaitEnd(delete)

        round.assertDeleted("Heard")
        assertEquals(SettingsEvent.VaultContentsDeleted, heard.next())
    }

    // -- Wrong passwords -------------------------------------------------------------

    @Test fun a_wrong_password_deletes_nothing() = runBlocking {
        val round = Round()
        round.vault.passwordIsRight = false
        val heard = round.events()

        round.tryOnce()

        assertEquals(listOf(CHECK), round.vault.calls.toList())
        assertEquals("Emptied", emptyList<String>(), round.entries.emptied.toList())
        assertTrue("The vault stays", round.vault.exists.value)
        assertEquals(SettingsEvent.DeleteVaultConfirmFailed(attemptsRemaining = 2), heard.next())
    }

    /** Three wrong passwords in a row lock the vault, with the reason that the Lock screen shows. */
    @Test fun three_wrong_passwords_lock_the_vault_and_delete_nothing() = runBlocking {
        val round = Round()
        round.vault.passwordIsRight = false
        val heard = round.events()

        repeat(3) { round.tryOnce() }

        assertEquals(listOf(CHECK, CHECK, CHECK, LOCK), round.vault.calls.toList())
        assertEquals("Emptied", emptyList<String>(), round.entries.emptied.toList())
        assertTrue("The vault stays", round.vault.exists.value)
        assertEquals(LockReason.TooManyFailedAttempts(VAULT_DELETION), round.lockReason())
        assertEquals(SettingsEvent.DeleteVaultConfirmFailed(attemptsRemaining = 2), heard.next())
        assertEquals(SettingsEvent.DeleteVaultConfirmFailed(attemptsRemaining = 1), heard.next())
        assertEquals(SettingsEvent.VaultLocked, heard.next())

        // After an unlock, with "Pick up where you left off", the same view model counts from the start.
        round.tryOnce()
        assertEquals("Counted from the start", SettingsEvent.DeleteVaultConfirmFailed(attemptsRemaining = 2), heard.next())
    }

    /**
     * The third wrong password locks the vault also when the Settings screen goes while it is
     * checked: the user left 1Key during the check, the vault locked, and on the return the Lock
     * screen dropped the Settings screen.
     */
    @Test fun the_third_wrong_password_locks_the_vault_also_when_the_screen_goes_while_it_is_checked() = runBlocking {
        val round = Round()
        round.vault.passwordIsRight = false
        repeat(2) { round.tryOnce() }

        val third = round.confirm(round.vault.atTheCheck)
        round.store.clear()
        round.vault.atTheCheck.release()
        awaitEnd(third)

        assertEquals(listOf(CHECK, CHECK, CHECK, LOCK), round.vault.calls.toList())
        assertEquals("Emptied", emptyList<String>(), round.entries.emptied.toList())
        assertEquals(LockReason.TooManyFailedAttempts(VAULT_DELETION), round.lockReason())
        assertTrue("The password was zeroed", round.vault.checked.last().all { it == ' ' })
    }

    // -- A delete that fails ---------------------------------------------------------

    @Test fun a_delete_whose_reset_fails_reports_its_error_and_leaves_the_vault() = runBlocking {
        val round = Round()
        round.vault.resetAnswer = AppResult.Error(IllegalStateException(), RESET_FAILED)
        val heard = round.events()

        val delete = round.confirm(round.vault.atTheCheck)
        round.vault.atTheCheck.release()
        awaitEnd(delete)

        assertEquals(listOf(CHECK, LOCK, RESET), round.vault.calls.toList())
        assertEquals(VaultEntries.ALL, round.entries.emptied.toList())
        assertTrue("The vault stays", round.vault.exists.value)
        assertEquals(SettingsEvent.Error(RESET_FAILED), heard.next())
    }

    // -- Helpers ---------------------------------------------------------------------

    /** Waits until [delete] has ended, its finally included. The bound only keeps a broken test from hanging. */
    private suspend fun awaitEnd(delete: Job) = withTimeout(30.seconds) { delete.join() }

    /** The next event heard. The bound only keeps a broken test from hanging. */
    private suspend fun Channel<SettingsEvent>.next(): SettingsEvent = withTimeout(30.seconds) { receive() }

    /**
     * One vault with its entries, and the real view model on them, kept in [store] as a screen's
     * entry keeps it. [scope] is the job of the view model's scope.
     */
    private inner class Round {
        val vault = DeletingVault()
        val entries = VaultEntries()
        val settings = FakeSettings()
        val store = ViewModelStore()
        val vm: SettingsViewModel
        val scope: Job

        init {
            rounds += this
            val prefs = SimulatedDiskPrefs()
            val timings = PreferenceDataStoreFactory.create(scope = appScope) {
                File(tempFolder.newFolder(), "timings.preferences_pb")
            }
            val built = newSettingsViewModel(vault, entries, prefs, AuthStoreGuard(prefs), appScope, timings, settings)
            vm = ViewModelProvider(
                store,
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T = built as T
                },
            )[SettingsViewModel::class.java]
            scope = vm.viewModelScope.coroutineContext.job
        }

        /** Every event that the view model sends from now on, as a Settings screen on screen hears them. */
        fun events(): Channel<SettingsEvent> = Channel<SettingsEvent>(Channel.UNLIMITED).also { heard ->
            appScope.launch(start = CoroutineStart.UNDISPATCHED) { vm.event.collect { heard.send(it) } }
        }

        /**
         * Taps "Delete Vault" with the master password and returns the delete's coroutine once [hold]
         * holds it. That coroutine is the one child of the view model's scope that the tap adds.
         */
        fun confirm(hold: Gate): Job {
            val before = scope.children.toSet()
            hold.holdNext()
            vm.deleteVaultContentsWithVerification(PASSWORD.toCharArray())
            hold.awaitHeld()
            return (scope.children.toSet() - before).single()
        }

        /** Taps "Delete Vault" with the master password and waits until that try has ended. */
        suspend fun tryOnce() {
            val attempt = confirm(vault.atTheCheck)
            vault.atTheCheck.release()
            awaitEnd(attempt)
        }

        /** The reason of the last lock, as the Lock screen reads it. */
        suspend fun lockReason(): LockReason? = LockReasonStore(settings, appScope).latest()

        /** The whole delete ran, in its order: the check, the lock, every table, then the reset. */
        fun assertDeleted(what: String) {
            assertEquals("$what: the steps", listOf(CHECK, LOCK, RESET, SETTINGS_CLEARED), vault.calls.toList())
            assertEquals("$what: the entries", VaultEntries.ALL, entries.emptied.toList())
            assertFalse("$what: the vault is gone", vault.exists.value)
            assertTrue("$what: the password was zeroed", vault.checked.single().all { it == ' ' })
        }
    }

    /**
     * Stands in for the auth repository. The password check runs on another thread, as the real one
     * runs on Dispatchers.Default, and [atTheCheck] can hold it there. [onLock] runs inside the lock,
     * and [onStoreCleared] inside the reset, right after the auth store is cleared.
     */
    private class DeletingVault : AuthRepository by unused() {
        val open = MutableStateFlow(true)
        val exists = MutableStateFlow(true)
        val atTheCheck = Gate("the password check")
        val calls: MutableList<String> = CopyOnWriteArrayList()

        /** Each password the check was handed, as it is now. */
        val checked: MutableList<CharArray> = CopyOnWriteArrayList()

        @Volatile var passwordIsRight = true
        @Volatile var resetAnswer: AppResult<Unit> = AppResult.Success(Unit)
        @Volatile var onLock: () -> Unit = {}
        @Volatile var onStoreCleared: () -> Unit = {}

        override fun isUnlocked(): Flow<Boolean> = open
        override fun isSetupComplete(): Flow<Boolean> = exists
        override fun isPinSetup(): Flow<Boolean> = flowOf(false)
        override fun observeActiveKdfPreset(): Flow<KdfPreset> = flowOf(KdfPreset.STANDARD)
        override fun observeActiveKdfCustomParams(): Flow<Pair<Int, Int>?> = flowOf(null)
        override fun observeIsSecretKeyEnabled(): Flow<Boolean> = flowOf(false)
        override fun observeSecretKeyOptedOut(): Flow<Boolean> = flowOf(false)

        override suspend fun unlockWithPassword(password: CharArray): AppResult<Unit> =
            withContext(Dispatchers.Default) {
                checked += password
                atTheCheck.pass()
                calls += CHECK
                if (passwordIsRight) {
                    open.value = true
                    AppResult.Success(Unit)
                } else {
                    AppResult.Error(AuthFailure.WrongMasterPassword(), "Incorrect master password. Please try again.")
                }
            }

        override suspend fun lock(): AppResult<Unit> {
            calls += LOCK
            open.value = false
            onLock()
            return AppResult.Success(Unit)
        }

        /**
         * As the real reset: it clears the auth store first, and from then on no vault exists. Then
         * the app's settings go, in a write on another thread that, like DataStore's own
         * (DataStoreImpl.updateData), does nothing for a caller that is cancelled by then.
         */
        override suspend fun resetVault(): AppResult<Unit> {
            calls += RESET
            val answer = resetAnswer
            if (answer !is AppResult.Success) return answer
            exists.value = false
            onStoreCleared()
            withContext(Dispatchers.IO) { calls += SETTINGS_CLEARED }
            return answer
        }
    }

    private companion object {
        const val PASSWORD = "correct horse battery"
        const val CHECK = "check"
        const val LOCK = "lock"
        const val RESET = "reset"
        const val SETTINGS_CLEARED = "the app's settings cleared"
        const val RESET_FAILED = "The reset failed in this test."

        /** What the Lock screen's reason names, as SettingsViewModel stores it. */
        const val VAULT_DELETION = "vault deletion"
    }
}
