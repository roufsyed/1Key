package com.roufsyed.onekey.feature.auth.presentation

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.AuthFailure.QuickUnlockUnavailable.Method
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.security.BiometricAttemptTracker
import com.roufsyed.onekey.core.security.LockReason
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.core.security.PinAttemptTracker
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthEvent
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthViewModel
import com.roufsyed.onekey.testing.FakeUnlockSettings
import com.roufsyed.onekey.testing.newAuthViewModel
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * What [AuthViewModel] does when a PIN or biometric unlock fails because that unlock cannot work
 * right now ([AuthFailure.QuickUnlockUnavailable]): it shows the failure's text, turns
 * [AuthViewModel.quickUnlockUnavailable] on, so that the unlock screens offer only the master
 * password, and sends [AuthEvent.QuickUnlockUnavailable]. It counts nothing (rule R11 of the
 * password-locked key plan), resets no count and locks nothing. Only a successful master-password
 * unlock turns it off again. Every other failure of a PIN or biometric unlock, a wrong PIN among
 * them, does what it did before and leaves it off.
 *
 * The harness is that of [AuthViewModelWrongCredentialTest]: the view model's work runs on one
 * thread that stands in for the main thread, the repository is a double that answers each unlock
 * at once, and the counts of wrong tries are in a real DataStore. The tests wait for each answer
 * to show, never for a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthViewModelQuickUnlockTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()
    private val vault = AnsweringVault()
    private val settings = FakeUnlockSettings()
    private val events = CopyOnWriteArrayList<AuthEvent>()
    private lateinit var attempts: DataStore<Preferences>
    private lateinit var lockReasons: LockReasonStore
    private lateinit var vm: AuthViewModel

    @Before fun setUp() {
        Dispatchers.setMain(main)
        attempts = PreferenceDataStoreFactory.create(scope = newScope(Dispatchers.IO)) {
            File(tempFolder.root, "attempts.preferences_pb")
        }
        val appScope = newScope(main)
        lockReasons = LockReasonStore(settings, appScope)
        vm = newAuthViewModel(vault, settings, attempts, appScope)
        newScope(main).launch(start = CoroutineStart.UNDISPATCHED) { vm.events.collect { events += it } }
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
        main.close()
    }

    @Test fun a_pin_unlock_that_cannot_work_switches_to_the_master_password_and_counts_nothing() {
        // A wrong PIN first, so that a reset would show as well as a count.
        vault.pinAnswer = failed(AuthFailure.WrongPin())
        unlockWithPin()
        vault.pinAnswer = cannotWork(Method.PIN)

        repeat(2) { round ->
            unlockWithPin()

            assertEquals("Round $round", AuthUiState.Error(PIN_UNAVAILABLE_TEXT), vm.state.value)
            assertTrue("Round $round: only the master password is offered", vm.quickUnlockUnavailable.value)
            awaitEvents(round + 1)
        }
        assertEquals(
            "One event for each failure",
            listOf(AuthEvent.QuickUnlockUnavailable, AuthEvent.QuickUnlockUnavailable),
            events.toList(),
        )
        assertEquals("Nothing counted and nothing reset", 1, pinFailures())
        assertEquals("The vault must not be locked", 0, vault.locks.get())
        assertNull("No lock reason", runBlocking { lockReasons.latest() })
    }

    @Test fun a_biometric_unlock_that_cannot_work_switches_to_the_master_password_and_counts_nothing() {
        // A wrong finger first, so that a reset would show as well as a count.
        vm.recordBiometricFailure()
        waitFor("the wrong finger") { vm.state.value == AuthUiState.Error("Wrong biometric - 2 attempts remaining.") }
        vault.biometricAnswer = cannotWork(Method.BIOMETRIC)

        repeat(2) { round ->
            unlockWithBiometric()

            assertEquals("Round $round", AuthUiState.Error(BIOMETRIC_UNAVAILABLE_TEXT), vm.state.value)
            assertTrue("Round $round: only the master password is offered", vm.quickUnlockUnavailable.value)
            awaitEvents(round + 1)
        }
        assertEquals(
            "One event for each failure",
            listOf(AuthEvent.QuickUnlockUnavailable, AuthEvent.QuickUnlockUnavailable),
            events.toList(),
        )
        assertEquals("Nothing counted and nothing reset", 1, biometricFailures())
        assertEquals("The vault must not be locked", 0, vault.locks.get())
        assertNull("No lock reason", runBlocking { lockReasons.latest() })
    }

    @Test fun wrong_pins_still_count_and_lock_out_without_the_switch() {
        vault.pinAnswer = failed(AuthFailure.WrongPin())

        unlockWithPin()
        assertEquals(AuthUiState.Error("Wrong PIN - 2 attempts remaining."), vm.state.value)
        unlockWithPin()
        assertEquals(AuthUiState.Error("Wrong PIN - 1 attempt remaining."), vm.state.value)
        unlockWithPin()

        val text = (vm.state.value as? AuthUiState.Error)?.message.orEmpty()
        assertTrue(text, text.startsWith("Too many wrong PINs. Try again in "))
        assertEquals(3, pinFailures())
        assertEquals("The vault must be locked", 1, vault.locks.get())
        assertEquals(LockReason.TooManyFailedPinAttempts, runBlocking { lockReasons.latest() })
        awaitEvents(1)
        assertEquals(listOf<AuthEvent>(AuthEvent.PinAttemptsExhausted), events.toList())
        assertFalse("Wrong PINs must not switch", vm.quickUnlockUnavailable.value)
    }

    @Test fun other_failures_of_a_pin_or_biometric_unlock_show_their_text_and_do_not_switch() {
        // Failures that a master-password unlock meets as well, or that leave the vault open.
        val others = listOf(
            failed(AuthFailure.AuthStateReadOnly()),
            failed(AuthFailure.StoredCopyMismatch()),
            failed(IllegalStateException("V2 Keystore key not found - vault may need repair")),
        )
        for (failure in others) {
            vault.pinAnswer = failure
            unlockWithPin()
            assertEquals("PIN unlock", AuthUiState.Error(failure.message!!), vm.state.value)

            vault.biometricAnswer = failure
            unlockWithBiometric()
            assertEquals("Biometric unlock", AuthUiState.Error(failure.message!!), vm.state.value)
        }
        assertFalse("No switch", vm.quickUnlockUnavailable.value)
        assertEquals("No event", emptyList<AuthEvent>(), events.toList())
        assertEquals("Nothing counted", 0, pinFailures())
    }

    @Test fun only_a_master_password_unlock_that_succeeds_offers_the_pin_and_biometric_unlock_again() {
        vault.pinAnswer = cannotWork(Method.PIN)
        unlockWithPin()
        assertTrue(vm.quickUnlockUnavailable.value)

        for (failure in listOf(
            failed(AuthFailure.WrongMasterPassword()),
            failed(IllegalStateException("V2 Keystore key not found - vault may need repair")),
        )) {
            vault.passwordAnswer = failure
            unlockWithPassword()
            assertEquals(AuthUiState.Error(failure.message!!), vm.state.value)
            assertTrue("After a master-password unlock that failed: ${failure.message}", vm.quickUnlockUnavailable.value)
        }

        // Nor does a biometric unlock that works, which the screens no longer offer by then.
        vault.biometricAnswer = AppResult.Success(Unit)
        unlockWithBiometric()
        assertEquals(AuthUiState.Unlocked, vm.state.value)
        assertTrue("After a biometric unlock that worked", vm.quickUnlockUnavailable.value)
        vault.open.value = false
        waitFor("the lock to show") { vm.state.value == AuthUiState.Idle }

        vault.passwordAnswer = AppResult.Success(Unit)
        unlockWithPassword()

        assertEquals(AuthUiState.Unlocked, vm.state.value)
        assertFalse("After a master-password unlock that worked", vm.quickUnlockUnavailable.value)
    }

    @Test fun a_master_password_unlock_ends_the_switch_and_a_lock_reason_together() {
        vault.pinAnswer = cannotWork(Method.PIN)
        unlockWithPin()
        runBlocking { lockReasons.set(LockReason.TooManyFailedBiometricAttempts) }

        unlockWithPassword()

        assertEquals(AuthUiState.Unlocked, vm.state.value)
        assertFalse("The switch must end", vm.quickUnlockUnavailable.value)
        assertNull("The lock reason must end", runBlocking { lockReasons.latest() })
    }

    // -- Harness ----------------------------------------------------------------------

    /**
     * Answers each kind of unlock with its own answer, and records each unlock and each lock. An
     * unlock that succeeds opens the vault.
     */
    private class AnsweringVault : AuthRepository by unused() {
        val open = MutableStateFlow(false)
        val unlocks = AtomicInteger()
        val locks = AtomicInteger()
        @Volatile var passwordAnswer: AppResult<Unit> = AppResult.Success(Unit)
        @Volatile var pinAnswer: AppResult<Unit> = AppResult.Success(Unit)
        @Volatile var biometricAnswer: AppResult<Unit> = AppResult.Success(Unit)

        override fun isUnlocked(): Flow<Boolean> = open
        override fun isSetupComplete(): Flow<Boolean> = flowOf(true)
        override fun isPinSetup(): Flow<Boolean> = flowOf(true)
        override fun needsPasswordCopy(): Flow<Boolean> = flowOf(false)
        override suspend fun unlockWithPassword(password: CharArray): AppResult<Unit> = answer(passwordAnswer)
        override suspend fun unlockWithPin(pin: CharArray): AppResult<Unit> = answer(pinAnswer)
        override suspend fun unlockWithBiometric(): AppResult<Unit> = answer(biometricAnswer)
        override suspend fun lock(): AppResult<Unit> {
            locks.incrementAndGet()
            open.value = false
            return AppResult.Success(Unit)
        }

        private fun answer(answer: AppResult<Unit>): AppResult<Unit> {
            if (answer is AppResult.Success) open.value = true
            unlocks.incrementAndGet()
            return answer
        }
    }

    /** A failure as the repository gives it: with the failure's own message as its text. */
    private fun failed(failure: Throwable) = AppResult.Error(failure, failure.message)

    private fun cannotWork(method: Method) = failed(AuthFailure.QuickUnlockUnavailable(method))

    private fun unlockWithPassword() = answer { vm.unlockWithPassword(PASSWORD.toCharArray()) }

    private fun unlockWithPin() = answer { vm.unlockWithPin(PIN.toCharArray()) }

    private fun unlockWithBiometric() = answer { vm.unlockWithBiometric() }

    /**
     * Starts an unlock with [start], and waits until the view model shows its answer. The view
     * model shows Loading before it asks the vault, so once the vault has been asked, any other
     * state is the answer.
     */
    private fun answer(start: () -> Unit) {
        val asked = vault.unlocks.get() + 1
        start()
        waitFor("the answer to unlock $asked") { vault.unlocks.get() == asked && vm.state.value != AuthUiState.Loading }
    }

    /** Waits until [count] events have arrived. */
    private fun awaitEvents(count: Int) = waitFor("event $count") { events.size >= count }

    private fun pinFailures(): Int = runBlocking { PinAttemptTracker(attempts).failureCount() }

    private fun biometricFailures(): Int = runBlocking { BiometricAttemptTracker(attempts).currentFailureCount() }

    /** Waits for [condition], then until the view model's thread has run everything queued so far. */
    private fun waitFor(what: String, condition: () -> Boolean) {
        val met = runBlocking {
            withTimeoutOrNull(TIMEOUT_MS) {
                while (!condition()) delay(10)
                true
            }
        }
        assertTrue("Timed out waiting for $what", met == true)
        runBlocking { withContext(main) {} }
    }

    private fun newScope(dispatcher: CoroutineDispatcher): CoroutineScope =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val PASSWORD = "master password"
        const val PIN = "123456"
        const val PIN_UNAVAILABLE_TEXT = "PIN unlock is not available right now. Use your master password."
        const val BIOMETRIC_UNAVAILABLE_TEXT = "Biometric unlock is not available right now. Use your master password."
    }
}
