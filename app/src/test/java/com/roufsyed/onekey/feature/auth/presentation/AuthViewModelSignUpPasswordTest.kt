package com.roufsyed.onekey.feature.auth.presentation

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthViewModel
import com.roufsyed.onekey.testing.FakeUnlockSettings
import com.roufsyed.onekey.testing.Gate
import com.roufsyed.onekey.testing.newAuthViewModel
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * The master password that the sign-up's password step hands to [AuthViewModel] for the Secret
 * Key step: [AuthViewModel.keepPendingMasterPassword], then "Save & Continue"
 * ([AuthViewModel.setupWithSecretKey]) or Skip ([AuthViewModel.setupSkippingSecretKey]).
 *
 * The view model keeps it in memory, so that a set-up that failed can be tried again without
 * typing it again, and zeroes and drops it as soon as it is no longer needed. Each set-up hands the
 * repository a copy of its own and zeroes that copy once the set-up has ended, however it ends.
 * Only one set-up runs at a time. The tests check the arrays themselves: the one that was typed,
 * and each copy that a set-up handed over.
 *
 * As in AuthViewModelSecretKeySignUpTest, the view model's coroutines run on an unconfined Main
 * dispatcher, its set-ups on the real Dispatchers.Default, and the view model sits in a
 * [ViewModelStore], whose clear() ends it as Android does when the activity goes: it cancels the
 * view model's scope, then runs onCleared. A [Gate] holds each set-up once it has the copy, and
 * the tests wait for its coroutine to end, never for a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthViewModelSignUpPasswordTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var appScope: CoroutineScope
    private lateinit var attempts: DataStore<Preferences>
    private val store = ViewModelStore()
    private val vault = SetUps()

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        attempts = PreferenceDataStoreFactory.create(scope = appScope) {
            File(tempFolder.root, "attempts.preferences_pb")
        }
    }

    @After fun tearDown() {
        store.clear()
        appScope.cancel()
        Dispatchers.resetMain()
    }

    // -- A set-up that worked ---------------------------------------------------------

    @Test fun a_set_up_that_worked_zeroes_and_drops_the_password_and_its_copy() = runBlocking {
        for (button in Button.entries) {
            val vm = newViewModel()
            val typed = reachTheSecretKeyStep(vm)

            runToTheEnd(vm, button)

            assertEquals("$button", AuthUiState.SetupComplete, vm.state.value)
            val handed = vault.handed.last()
            assertNotSame("$button: the repository got a copy", typed, handed)
            assertEquals("$button: of the typed password", PASSWORD, vault.typed.last())
            assertTrue("$button: the copy is zeroed", handed.isZeroed())
            assertTrue("$button: the password is zeroed", typed.isZeroed())
            assertFalse("$button: and dropped", vm.hasPendingMasterPassword)
            assertNull("$button", pendingMasterPasswordOf(vm))
        }
    }

    // -- A set-up that failed, threw or was cancelled ----------------------------------

    @Test fun after_a_set_up_that_failed_the_next_try_gets_the_same_password_without_typing_it_again() = runBlocking {
        for (first in Button.entries) for (next in Button.entries) {
            val vm = newViewModel()
            val typed = reachTheSecretKeyStep(vm)
            vault.answer = { AppResult.Error(IllegalStateException(), "The save failed") }

            runToTheEnd(vm, first)

            val case = "$first, then $next"
            assertEquals(case, AuthUiState.Error("The save failed"), vm.state.value)
            assertTrue("$case: the copy of the try that failed is zeroed", vault.handed.last().isZeroed())
            assertSame("$case: the password is kept", typed, pendingMasterPasswordOf(vm))
            assertEquals("$case: whole", PASSWORD, String(typed))

            vault.answer = { AppResult.Success(Unit) }
            runToTheEnd(vm, next)

            assertEquals(case, AuthUiState.SetupComplete, vm.state.value)
            assertEquals("$case: what each try got", listOf(PASSWORD, PASSWORD), vault.typed.takeLast(2))
            val (failed, worked) = vault.handed.takeLast(2)
            assertNotSame("$case: each try got a copy of its own", failed, worked)
            assertTrue("$case: the copy of the try that worked is zeroed", worked.isZeroed())
            assertTrue("$case: the password is zeroed", typed.isZeroed())
            assertNull(case, pendingMasterPasswordOf(vm))
        }
    }

    @Test fun a_set_up_that_threw_zeroes_its_copy_and_keeps_the_password() = runBlocking {
        for (button in Button.entries) {
            val vm = newViewModel()
            val typed = reachTheSecretKeyStep(vm)
            // The repository passes on only a CancellationException (runCatchingResult) and an Error.
            // An Error would go to the handlers of uncaught exceptions, and kotlinx-coroutines-test can
            // hand it from there to a later test that uses runTest.
            vault.answer = { throw CancellationException("The set-up stopped") }

            runToTheEnd(vm, button)

            assertTrue("$button: the copy is zeroed", vault.handed.last().isZeroed())
            assertSame("$button: the password is kept", typed, pendingMasterPasswordOf(vm))
            assertEquals("$button: whole", PASSWORD, String(typed))
        }
    }

    /** The real set-ups run on under the auth lock, where nothing suspends, after their screen closed. */
    @Test fun when_the_screen_closes_the_password_is_zeroed_at_once_and_the_copy_once_the_set_up_ended() = runBlocking {
        for (button in Button.entries) {
            val vm = newViewModel()
            val typed = reachTheSecretKeyStep(vm)

            val setUp = start(vm, button)
            store.clear()

            assertTrue("$button: the password is zeroed", typed.isZeroed())
            assertNull("$button: and dropped", pendingMasterPasswordOf(vm))
            assertEquals("$button: the set-up still reads its copy whole", PASSWORD, String(vault.handed.last()))
            vault.gate.release()
            awaitEnd(setUp)
            assertTrue("$button: the copy is zeroed once the set-up ended", vault.handed.last().isZeroed())
        }
    }

    /** As the real set-ups wait, cancellably, for the start-up work and for the auth lock. */
    @Test fun a_set_up_cancelled_while_it_waits_zeroes_its_copy() = runBlocking {
        for (button in Button.entries) {
            val vm = newViewModel()
            reachTheSecretKeyStep(vm)
            val waiting = CompletableDeferred<Unit>()
            vault.answer = {
                waiting.complete(Unit)
                awaitCancellation()
            }

            val setUp = start(vm, button)
            vault.gate.release()
            withTimeout(30.seconds) { waiting.await() }
            store.clear()
            awaitEnd(setUp)

            assertTrue("$button: the copy is zeroed", vault.handed.last().isZeroed())
        }
    }

    // -- One set-up at a time -----------------------------------------------------------

    @Test fun while_a_set_up_runs_neither_button_starts_another() = runBlocking {
        for (first in Button.entries) {
            val vm = newViewModel()
            val typed = reachTheSecretKeyStep(vm)
            val before = vault.handed.size
            vault.answer = { AppResult.Error(IllegalStateException(), "The save failed") }

            val setUp = start(vm, first)
            for (again in Button.entries) {
                assertFalse("$first, then $again: started", again.tap(vm))
            }
            vault.gate.release()
            awaitEnd(setUp)

            assertEquals("$first: set-ups", before + 1, vault.handed.size)
            assertSame("$first: the password is kept", typed, pendingMasterPasswordOf(vm))
            assertEquals("$first: whole", PASSWORD, String(typed))

            vault.answer = { AppResult.Success(Unit) }
            runToTheEnd(vm, first)
            assertEquals("$first: once it ended, a new try", AuthUiState.SetupComplete, vm.state.value)
        }
    }

    @Test fun without_a_kept_password_no_set_up_starts() = runBlocking {
        val vm = newViewModel()
        vm.ensurePendingSecretKey()

        for (button in Button.entries) {
            assertFalse("$button: started", button.tap(vm))
        }

        assertEquals("Set-ups", 0, vault.handed.size)
        assertEquals(AuthUiState.Idle, vm.state.value)
    }

    // -- Every other end of the kept password ------------------------------------------

    @Test fun Back_zeroes_and_drops_the_password() = runBlocking {
        val vm = newViewModel()
        val typed = reachTheSecretKeyStep(vm)

        vm.clearPendingMasterPassword()

        assertTrue("Zeroed", typed.isZeroed())
        assertFalse("Dropped", vm.hasPendingMasterPassword)
        assertNull(pendingMasterPasswordOf(vm))
    }

    @Test fun a_new_password_zeroes_the_one_it_replaces_and_the_set_up_gets_the_new_one() = runBlocking {
        val vm = newViewModel()
        val first = reachTheSecretKeyStep(vm)
        val second = OTHER_PASSWORD.toCharArray()

        vm.keepPendingMasterPassword(second)

        assertTrue("The one replaced is zeroed", first.isZeroed())
        assertSame("The new one is kept", second, pendingMasterPasswordOf(vm))
        runToTheEnd(vm, Button.SAVE_AND_CONTINUE)
        assertEquals("The set-up got the new one", listOf(OTHER_PASSWORD), vault.typed)
    }

    @Test fun a_restore_from_a_backup_zeroes_and_drops_the_password() = runBlocking {
        val vm = newViewModel()
        val typed = reachTheSecretKeyStep(vm)
        val context: Context = RuntimeEnvironment.getApplication()
        val missing = Uri.fromFile(File(tempFolder.root, "no-such-backup.1key"))
        val scope = vm.viewModelScope.coroutineContext.job
        val before = scope.children.toSet()

        vm.restoreFromEncryptedBackup(missing, "backup password".toCharArray(), context)

        assertTrue("Zeroed", typed.isZeroed())
        assertNull("Dropped", pendingMasterPasswordOf(vm))
        // The restore finds no file. Its coroutine may have ended already.
        (scope.children.toSet() - before).forEach { awaitEnd(it) }
    }

    @Test fun a_cleared_view_model_zeroes_and_drops_the_password() = runBlocking {
        val vm = newViewModel()
        val typed = reachTheSecretKeyStep(vm)

        store.clear()

        assertTrue("Zeroed", typed.isZeroed())
        assertNull("Dropped", pendingMasterPasswordOf(vm))
    }

    /** The set-up that an earlier activity began made the vault after this password was typed. */
    @Test fun taking_up_a_sign_up_that_is_finished_already_zeroes_and_drops_the_password() = runBlocking {
        val vm = newViewModel()
        val typed = reachTheSecretKeyStep(vm)
        vault.vaultExists.value = true
        withTimeout(30.seconds) { vm.setupWasAlreadyComplete.first { it == true } }

        vm.resumeFinishedSetup()

        assertEquals(AuthUiState.SetupComplete, vm.state.value)
        assertTrue("Zeroed", typed.isZeroed())
        assertNull("Dropped", pendingMasterPasswordOf(vm))
    }

    // -- Helpers --------------------------------------------------------------------------

    /** The two buttons of the Secret Key step, each with the set-up it starts. */
    private enum class Button(val tap: (AuthViewModel) -> Boolean) {
        SAVE_AND_CONTINUE({ it.setupWithSecretKey() }),
        SKIP({ it.setupSkippingSecretKey() }),
    }

    /**
     * A new view model on [vault], kept in [store] as an activity keeps it, so that
     * [ViewModelStore.clear] ends it as Android does when the activity goes. The one that the
     * test made before, if any, is cleared first.
     */
    private fun newViewModel(): AuthViewModel {
        store.clear()
        val built = newAuthViewModel(vault, FakeUnlockSettings(), attempts, appScope)
        return ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = built as T
            },
        )[AuthViewModel::class.java]
    }

    /**
     * Does what the password step does: hands the typed password over, then has the Secret Key
     * made. Returns the very array that was typed.
     */
    private fun reachTheSecretKeyStep(vm: AuthViewModel): CharArray {
        val typed = PASSWORD.toCharArray()
        vm.keepPendingMasterPassword(typed)
        vm.ensurePendingSecretKey()
        assertSame("Kept", typed, pendingMasterPasswordOf(vm))
        return typed
    }

    /**
     * Taps [button] and returns the set-up's coroutine, the one child of the view model's scope
     * that the tap adds, once the set-up waits at [SetUps.gate] with the copy it was handed. The
     * test releases it.
     */
    private fun start(vm: AuthViewModel, button: Button): Job {
        val scope = vm.viewModelScope.coroutineContext.job
        val before = scope.children.toSet()
        vault.gate.holdNext()
        assertTrue("$button: started", button.tap(vm))
        vault.gate.awaitHeld()
        return (scope.children.toSet() - before).single()
    }

    /** Taps [button] and lets the set-up run to its end. */
    private suspend fun runToTheEnd(vm: AuthViewModel, button: Button) {
        val setUp = start(vm, button)
        vault.gate.release()
        awaitEnd(setUp)
    }

    /** Waits until [job] has ended, its finally included. The bound only keeps a broken test from hanging. */
    private suspend fun awaitEnd(job: Job) = withTimeout(30.seconds) { job.join() }

    /** The view model's kept master password itself, which is private, so read by reflection. */
    private fun pendingMasterPasswordOf(vm: AuthViewModel): CharArray? =
        AuthViewModel::class.java.getDeclaredField("pendingMasterPassword")
            .apply { isAccessible = true }
            .get(vm) as CharArray?

    private fun CharArray.isZeroed() = all { it == ' ' }

    /**
     * Stands in for the repository's two set-ups of the Secret Key step. Each call records the very
     * password array that it was handed in [handed], and what that array held then in [typed],
     * waits at [gate] when a test armed it, and ends with [answer]. Unlike the real set-ups, which
     * zero the password after a save that worked, it never zeroes the password, so the tests see
     * whether the view model does. [vaultExists] is whether a vault exists.
     */
    private class SetUps : AuthRepository by unused() {
        val gate = Gate("a set-up of the Secret Key step")
        val handed: MutableList<CharArray> = CopyOnWriteArrayList()
        val typed: MutableList<String> = CopyOnWriteArrayList()
        val vaultExists = MutableStateFlow(false)

        @Volatile var answer: suspend () -> AppResult<Unit> = { AppResult.Success(Unit) }

        override fun isSetupComplete(): Flow<Boolean> = vaultExists
        override fun isUnlocked(): Flow<Boolean> = flowOf(false)
        override fun isPinSetup(): Flow<Boolean> = flowOf(false)
        override fun needsPasswordCopy(): Flow<Boolean> = flowOf(false)

        override suspend fun setupMasterPasswordWithSecretKey(password: CharArray, secretKey: ByteArray) =
            setUpWith(password)

        override suspend fun setupMasterPasswordOptingOutOfSecretKey(password: CharArray) = setUpWith(password)

        private suspend fun setUpWith(password: CharArray): AppResult<Unit> {
            handed += password
            typed += String(password)
            gate.pass()
            return answer()
        }
    }

    private companion object {
        const val PASSWORD = "correct horse battery"
        const val OTHER_PASSWORD = "another master password"
    }
}
