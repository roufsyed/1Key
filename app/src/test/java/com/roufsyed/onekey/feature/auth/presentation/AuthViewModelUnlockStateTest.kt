package com.roufsyed.onekey.feature.auth.presentation

import android.app.Application
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState.Idle
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState.Loading
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState.SetupComplete
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState.Unlocked
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthViewModel
import com.roufsyed.onekey.feature.importexport.domain.EncryptedParseResult
import com.roufsyed.onekey.feature.importexport.domain.VaultImporter
import com.roufsyed.onekey.testing.FakeUnlockSettings
import com.roufsyed.onekey.testing.FakeVault
import com.roufsyed.onekey.testing.newAuthViewModel
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * What [AuthViewModel] makes of an unlock when the vault is locked again, and what it knows and
 * makes of a set-up that was finished before it was created.
 *
 * The tests read every state the view model goes through, in order, so none that shows for only a
 * moment is missed. Passwords and PINs are checked on a real background thread. The tests wait for
 * its answer and never for a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthViewModelUnlockStateTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private val appScope = CoroutineScope(SupervisorJob() + main)
    private val vault = FakeVault()
    private lateinit var attempts: DataStore<Preferences>

    @Before fun setUp() {
        Dispatchers.setMain(main)
        attempts = PreferenceDataStoreFactory.create(scope = appScope) {
            File(tempFolder.root, "attempts.preferences_pb")
        }
    }

    @After fun tearDown() {
        appScope.cancel()
        Dispatchers.resetMain()
    }

    // ── an unlock counts while the vault is open ─────────────────────────────

    @Test fun an_unlock_shows_while_the_vault_is_open() = withEveryUnlock { unlock ->
        unlock()

        assertNext(Loading, Unlocked)
        assertStays()
    }

    @Test fun an_unlock_does_not_show_when_the_vault_locked_again_before_the_result() = withEveryUnlock { unlock ->
        vault.answer = {
            vault.open.value = true
            vault.open.value = false
            AppResult.Success(Unit)
        }

        unlock()

        assertNext(Loading, Idle)
        assertStays()
    }

    @Test fun an_error_that_came_meanwhile_stays_when_the_vault_locked_again_before_the_result() = withViewModel { vm ->
        // The biometric unlock is the one that runs on the test's own scheduler from start to end.
        val answer = CompletableDeferred<AppResult<Unit>>()
        vault.answer = { answer.await() }
        vm.unlockWithBiometric()
        assertNext(Loading)
        vm.setBiometricError("Too many wrong PINs")
        assertError("Too many wrong PINs")

        answer.complete(AppResult.Success(Unit))

        assertStays()
        assertFalse("Open", vault.open.value)
    }

    @Test fun a_lock_takes_the_unlock_back_and_the_next_one_shows_again() = withEveryUnlock { unlock ->
        repeat(2) {
            unlock()
            assertNext(Loading, Unlocked)

            vault.open.value = false

            assertNext(Idle)
            assertStays()
        }
    }

    @Test fun an_unlock_screen_moves_on_only_while_the_vault_is_open() = withViewModel { vm ->
        vm.unlockWithPin(pin())
        assertNext(Loading, Unlocked)
        assertTrue("Open", vm.confirmStillOpen())
        assertStays()

        // Nothing has run since the lock, so the view model cannot have noticed it.
        vault.open.value = false
        assertTrue("Open, as far as the view model has seen", vm.isUnlocked.value)
        assertFalse("Open after the lock", vm.confirmStillOpen())
        assertEquals("State right after", Idle, vm.state.value)
        assertNext(Idle)

        vm.setBiometricError("Wrong biometric")
        assertFalse("Open", vm.confirmStillOpen())
        assertNext(AuthUiState.Error("Wrong biometric"))
        assertStays()
    }

    // ── nothing but an unlock is taken back ──────────────────────────────────
    //
    // The view model of these tests has unlocked before, so it is waiting for the lock.

    @Test fun a_lock_leaves_a_saved_PIN_alone() = withViewModel { vm ->
        vm.unlockWithPassword(password())
        assertNext(Loading, Unlocked)
        vm.setupPin(pin())
        assertNext(Loading, SetupComplete)

        vault.open.value = false

        assertStays()
    }

    @Test fun a_lock_leaves_the_error_alone_that_comes_with_it() = withViewModel { vm ->
        vm.unlockWithPassword(password())
        assertNext(Loading, Unlocked)
        vault.answer = { AppResult.Error(AuthFailure.WrongPin(), "Wrong PIN") }
        repeat(2) {
            vm.unlockWithPin(pin())
            assertNext(Loading)
            assertError("Wrong PIN")
        }
        assertTrue("Open after two wrong PINs", vault.open.value)

        vm.unlockWithPin(pin())

        assertNext(Loading)
        assertError("Too many wrong PINs")
        assertFalse("Open after the third", vault.open.value)
        assertStays()
    }

    @Test fun a_lock_leaves_a_restore_alone_that_asks_for_the_Secret_Key() = withViewModel { vm ->
        vm.unlockWithPassword(password())
        assertNext(Loading, Unlocked)
        val backup = Uri.fromFile(tempFolder.newFile("backup.1key"))
        vm.restoreFromEncryptedBackup(backup, password(), RuntimeEnvironment.getApplication())
        assertNext(Loading)
        assertTrue(awaitItem() is AuthUiState.SecretKeyRequiredForRestore)

        vault.open.value = false

        assertStays()
    }

    @Test fun a_lock_leaves_an_unlock_alone_that_is_still_being_checked() = withViewModel { vm ->
        vm.unlockWithPassword(password())
        assertNext(Loading, Unlocked)
        val answer = CompletableDeferred<AppResult<Unit>>()
        vault.answer = { answer.await() }
        vm.unlockWithPin(pin())
        assertNext(Loading)

        vault.open.value = false

        assertStays()
        answer.complete(AppResult.Error(AuthFailure.WrongPin(), "Wrong PIN"))
        assertError("Wrong PIN")
    }

    // ── the end of a sign-up ─────────────────────────────────────────────────

    @Test fun a_sign_up_that_finishes_stays_finished_after_a_lock_and_is_not_an_earlier_one() = withViewModel { vm ->
        main.scheduler.runCurrent()
        assertEquals("Already complete before the sign-up", false, vm.setupWasAlreadyComplete.value)

        vm.keepPendingMasterPassword(password())
        vm.setupSkippingSecretKey()
        assertNext(Loading, SetupComplete)
        assertTrue("Set up", vault.setUp.value)
        vault.open.value = false

        assertStays()
        assertEquals("Already complete after the sign-up", false, vm.setupWasAlreadyComplete.value)
    }

    @Test fun whether_a_set_up_was_finished_before_is_open_until_it_is_read() {
        for (finished in listOf(false, true)) {
            vault.setUp.value = finished
            val vm = newAuthViewModel(vault, FakeUnlockSettings(), attempts, appScope)
            assertNull("Before it is read", vm.setupWasAlreadyComplete.value)
            // Nothing may be taken up yet: there may be no vault.
            vm.resumeFinishedSetup()

            main.scheduler.runCurrent()

            assertEquals("Already complete", finished, vm.setupWasAlreadyComplete.value)
            assertEquals("State", Idle, vm.state.value)
        }
    }

    @Test fun a_sign_up_that_was_finished_before_can_be_taken_up_and_stays_finished_after_a_lock() {
        vault.setUp.value = true
        vault.open.value = true
        withViewModel { vm ->
            main.scheduler.runCurrent()
            assertStays()

            vm.resumeFinishedSetup()
            assertNext(SetupComplete)
            vault.open.value = false

            assertStays()
        }
    }

    /** A set-up that has begun is finished even without its screen, so its vault can come after the new view model. */
    @Test fun a_vault_that_an_earlier_view_model_still_makes_is_known_once_it_is_there() = withViewModel { vm ->
        main.scheduler.runCurrent()
        assertEquals("Before", false, vm.setupWasAlreadyComplete.value)

        vault.setUp.value = true
        assertStays()
        assertEquals("After", true, vm.setupWasAlreadyComplete.value)

        vm.resumeFinishedSetup()
        assertNext(SetupComplete)
    }

    @Test fun a_set_up_that_fails_after_it_made_the_vault_is_not_an_earlier_one() {
        val vaultThenError = object : AuthRepository by vault {
            override suspend fun setupMasterPasswordOptingOutOfSecretKey(password: CharArray): AppResult<Unit> {
                vault.setUp.value = true
                return AppResult.Error(IllegalStateException(), "Import failed")
            }
        }
        withViewModel(vaultThenError) { vm ->
            main.scheduler.runCurrent()
            vm.keepPendingMasterPassword(password())
            vm.setupSkippingSecretKey()
            assertNext(Loading)
            assertError("Import failed")
            assertEquals("With the error", false, vm.setupWasAlreadyComplete.value)

            vm.clearError()
            assertNext(Idle)

            assertStays()
            assertEquals("Without it", false, vm.setupWasAlreadyComplete.value)
        }
    }

    @Test fun without_a_vault_from_before_there_is_no_sign_up_to_take_up() = withViewModel { vm ->
        main.scheduler.runCurrent()

        vm.resumeFinishedSetup()

        assertStays()
    }

    // ── harness ──────────────────────────────────────────────────────────────

    private fun withViewModel(
        repository: AuthRepository = vault,
        check: suspend ReceiveTurbine<AuthUiState>.(AuthViewModel) -> Unit,
    ) = runTest(main) {
        val vm = newAuthViewModel(repository, FakeUnlockSettings(), attempts, appScope, BackupWithSecretKey())
        vm.state.test(timeout = 10.seconds) {
            assertNext(Idle)
            check(vm)
        }
    }

    /** Runs [check] with each way to open the vault, on a view model of its own. */
    private fun withEveryUnlock(check: suspend ReceiveTurbine<AuthUiState>.(unlock: () -> Unit) -> Unit) {
        val ways = mapOf<String, (AuthViewModel) -> Unit>(
            "password" to { it.unlockWithPassword(password()) },
            "PIN" to { it.unlockWithPin(pin()) },
            "biometric" to { it.unlockWithBiometric() },
        )
        for ((way, unlock) in ways) {
            vault.open.value = false
            try {
                withViewModel { vm -> check { unlock(vm) } }
            } catch (e: AssertionError) {
                throw AssertionError("Unlock with $way: ${e.message}", e)
            }
        }
    }

    private suspend fun ReceiveTurbine<AuthUiState>.assertNext(vararg states: AuthUiState) {
        for (state in states) assertEquals(state, awaitItem())
    }

    private suspend fun ReceiveTurbine<AuthUiState>.assertError(start: String) {
        val message = (awaitItem() as AuthUiState.Error).message
        assertTrue(message, message.startsWith(start))
    }

    /** Runs everything that is waiting to run, and expects no other state from it. */
    private fun ReceiveTurbine<AuthUiState>.assertStays() {
        main.scheduler.runCurrent()
        expectNoEvents()
    }

    private fun password() = "master password".toCharArray()

    private fun pin() = "123456".toCharArray()

    private class BackupWithSecretKey : VaultImporter by unused() {
        override suspend fun parseEncrypted(path: String, password: CharArray, secretKey: ByteArray?): EncryptedParseResult =
            EncryptedParseResult.SecretKeyRequired(createdAtMs = 1L, vaultVersion = 5)
    }
}
