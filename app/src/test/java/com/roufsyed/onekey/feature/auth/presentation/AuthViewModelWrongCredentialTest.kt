package com.roufsyed.onekey.feature.auth.presentation

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.security.LockReason
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.core.security.PasswordAttemptTracker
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
 * Which failed checks [AuthViewModel] counts (rule R11 of the password-locked key plan): only a
 * wrong master password or PIN. Those count, lock and lock out as before, with the same texts.
 * Any other failure of a check shows its own text, counts nothing and never locks, and a success
 * resets the count as before. Covers the four checks of the view model: the password and PIN
 * unlocks, which the Lock screen and the autofill screens share, and the two checks of Change PIN
 * in Settings, of the current PIN and, for a forgotten PIN, of the master password.
 *
 * The other failures are those that the repository gives before it compares what was typed, or
 * after a match: one of the [AuthFailure]s, such as the stored copy mismatch of an unlock while
 * the vault is open, and failures of no type of their own, with a text or without one.
 *
 * The view model's work runs on one thread that stands in for the main thread. The repository is
 * a double that answers each check at once, and the counts of wrong tries are in a real
 * DataStore. The tests wait for each answer to show, never for a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthViewModelWrongCredentialTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()
    private val vault = CheckingVault()
    private val settings = FakeUnlockSettings()
    private val events = CopyOnWriteArrayList<AuthEvent>()
    private lateinit var attempts: DataStore<Preferences>
    private lateinit var lockReasons: LockReasonStore
    private lateinit var vm: AuthViewModel

    /** A failure that is not a wrong password or PIN, as the repository gives it, and the text it shows. */
    private class OtherFailure(val result: AppResult.Error, val text: String)

    /** The other failures of a password check: both checks of the view model unlock with the password. */
    private val otherPasswordFailures = listOf(
        other(AuthFailure.AuthStateReadOnly()),
        other(AuthFailure.StoredCopyMismatch()),
        other(IllegalStateException("V2 Keystore key not found - vault may need repair")),
        OtherFailure(AppResult.Error(IllegalStateException()), UNKNOWN_ERROR_TEXT),
    )

    /** The other failures of a PIN check that opens nothing, as the check of the current PIN. */
    private val otherPinFailures = listOf(
        other(AuthFailure.AuthStateReadOnly()),
        other(IllegalStateException("PIN hash missing")),
        OtherFailure(AppResult.Error(IllegalStateException()), UNKNOWN_ERROR_TEXT),
    )

    /**
     * The other failures of the PIN unlock: a refused auth store, a key derivation or an open of
     * the stored vault key that fails, one without a text, and the stored copy mismatch after a
     * match. A stored PIN check that cannot be read is not one of them: the PIN unlock then sends
     * the user to the master password, which [AuthViewModelQuickUnlockTest] covers.
     */
    private val otherPinUnlockFailures = listOf(
        other(AuthFailure.AuthStateReadOnly()),
        other(IllegalStateException("Argon2id failed")),
        other(IllegalStateException("V2 Keystore key not found - vault may need repair")),
        OtherFailure(AppResult.Error(IllegalStateException()), UNKNOWN_ERROR_TEXT),
        other(AuthFailure.StoredCopyMismatch()),
    )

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

    // -- Password unlock ------------------------------------------------------------

    @Test fun wrong_passwords_count_and_lock_out_as_before() {
        vault.answer = wrongPassword()
        repeat(3) {
            unlockWithPassword()
            assertEquals(AuthUiState.Error(WRONG_PASSWORD_TEXT), vm.state.value)
        }
        val checks = vault.checks.get()

        vm.unlockWithPassword(PASSWORD.toCharArray())

        waitFor("the lockout") { errorText()?.startsWith("Too many failed attempts. Try again in ") == true }
        assertEquals("An unlock while locked out must not reach the vault", checks, vault.checks.get())
    }

    @Test fun other_failures_of_the_password_unlock_show_their_text_and_count_nothing() {
        // Two wrong passwords first: one more count locks out, and a reset would undo them.
        vault.answer = wrongPassword()
        repeat(2) { unlockWithPassword() }

        for (failure in otherPasswordFailures + otherPasswordFailures) {
            vault.answer = failure.result

            unlockWithPassword()

            assertEquals(AuthUiState.Error(failure.text), vm.state.value)
        }
        assertNull("The other failures must count nothing", passwordLockoutUntil())

        vault.answer = wrongPassword()
        unlockWithPassword()
        assertEquals(AuthUiState.Error(WRONG_PASSWORD_TEXT), vm.state.value)
        assertNotNull("The third wrong password must lock out: the other failures reset nothing", passwordLockoutUntil())
    }

    @Test fun a_right_password_resets_the_count_of_wrong_ones() {
        vault.answer = wrongPassword()
        repeat(2) { unlockWithPassword() }
        vault.answer = AppResult.Success(Unit)
        unlockWithPassword()
        assertEquals(AuthUiState.Unlocked, vm.state.value)

        vault.answer = wrongPassword()
        repeat(2) { unlockWithPassword() }

        assertNull("Two wrong passwords after the right one must not lock out", passwordLockoutUntil())
    }

    // -- PIN unlock -------------------------------------------------------------------

    @Test fun wrong_pins_count_lock_the_vault_and_ask_for_the_master_password_as_before() {
        vault.answer = wrongPin()

        unlockWithPin()
        assertEquals(AuthUiState.Error("Wrong PIN - 2 attempts remaining."), vm.state.value)
        unlockWithPin()
        assertEquals(AuthUiState.Error("Wrong PIN - 1 attempt remaining."), vm.state.value)
        unlockWithPin()

        val text = errorText().orEmpty()
        assertTrue(text, text.startsWith("Too many wrong PINs. Try again in "))
        assertTrue(text, text.endsWith("s, or use your master password."))
        assertEquals(listOf<AuthEvent>(AuthEvent.PinAttemptsExhausted), events.toList())
        assertEquals("The vault must be locked", 1, vault.locks.get())
        assertEquals(LockReason.TooManyFailedPinAttempts, runBlocking { lockReasons.latest() })
        assertEquals(3, pinFailures())
    }

    @Test fun other_failures_of_the_pin_unlock_show_their_text_count_nothing_and_never_lock() {
        // A wrong PIN first, so that a reset would show as well as a count.
        vault.answer = wrongPin()
        unlockWithPin()

        for (failure in otherPinUnlockFailures + otherPinUnlockFailures) {
            vault.answer = failure.result

            unlockWithPin()

            assertEquals(AuthUiState.Error(failure.text), vm.state.value)
        }
        assertEquals("Nothing counted and nothing reset", 1, pinFailures())
        assertEquals("No event", emptyList<AuthEvent>(), events.toList())
        assertEquals("The vault must not be locked", 0, vault.locks.get())
        assertNull("No lock reason", runBlocking { lockReasons.latest() })
    }

    @Test fun a_right_pin_resets_the_count_of_wrong_ones() {
        vault.answer = wrongPin()
        repeat(2) { unlockWithPin() }
        assertEquals(2, pinFailures())
        vault.answer = AppResult.Success(Unit)

        unlockWithPin()

        assertEquals(AuthUiState.Unlocked, vm.state.value)
        assertEquals(0, pinFailures())
    }

    // -- Change PIN: the check of the current PIN -------------------------------------

    @Test fun wrong_current_pins_count_and_the_third_stops_the_check_as_before() {
        vault.answer = wrongPin()

        repeat(3) { checkCurrentPin() }

        assertEquals(
            listOf(AuthEvent.CurrentPinFailed(2), AuthEvent.CurrentPinFailed(1), AuthEvent.CurrentPinExhausted),
            events.toList(),
        )
        assertEquals("The vault stays open", 0, vault.locks.get())
    }

    @Test fun other_failures_of_the_current_pin_check_show_their_text_and_count_nothing() {
        // A wrong PIN on each side, so that a reset would show as well as a count.
        vault.answer = wrongPin()
        checkCurrentPin()
        for (failure in otherPinFailures + otherPinFailures) {
            vault.answer = failure.result
            checkCurrentPin()
        }
        vault.answer = wrongPin()
        checkCurrentPin()

        assertEquals(
            listOf(AuthEvent.CurrentPinFailed(2)) +
                (otherPinFailures + otherPinFailures).map { AuthEvent.CurrentPinCheckError(it.text) } +
                AuthEvent.CurrentPinFailed(1),
            events.toList(),
        )
        assertEquals("The vault stays open", 0, vault.locks.get())
    }

    @Test fun a_right_current_pin_resets_the_count_of_wrong_ones() {
        vault.answer = wrongPin()
        checkCurrentPin()
        vault.answer = AppResult.Success(Unit)
        checkCurrentPin()
        vault.answer = wrongPin()
        checkCurrentPin()

        assertEquals(
            listOf(AuthEvent.CurrentPinFailed(2), AuthEvent.CurrentPinVerified, AuthEvent.CurrentPinFailed(2)),
            events.toList(),
        )
    }

    // -- Change PIN: the check of the master password for a forgotten PIN ------------

    @Test fun wrong_passwords_for_a_forgotten_pin_count_and_the_third_locks_the_vault_as_before() {
        vault.answer = wrongPassword()

        repeat(3) { checkPasswordForPinChange() }

        assertEquals(
            listOf(
                AuthEvent.PinChangeMasterPasswordFailed(2),
                AuthEvent.PinChangeMasterPasswordFailed(1),
                AuthEvent.PinChangeVaultLocked,
            ),
            events.toList(),
        )
        assertEquals("The vault must be locked", 1, vault.locks.get())
        assertEquals(LockReason.TooManyFailedAttempts("PIN change"), runBlocking { lockReasons.latest() })
    }

    @Test fun other_failures_of_the_password_check_for_a_forgotten_pin_count_nothing_and_keep_the_vault_open() {
        // A wrong password on each side, so that a reset would show as well as a count.
        vault.answer = wrongPassword()
        checkPasswordForPinChange()
        for (failure in otherPasswordFailures + otherPasswordFailures) {
            vault.answer = failure.result
            checkPasswordForPinChange()
        }
        vault.answer = wrongPassword()
        checkPasswordForPinChange()

        assertEquals(
            listOf(AuthEvent.PinChangeMasterPasswordFailed(2)) +
                (otherPasswordFailures + otherPasswordFailures).map {
                    AuthEvent.PinChangeMasterPasswordCheckError(it.text)
                } + AuthEvent.PinChangeMasterPasswordFailed(1),
            events.toList(),
        )
        assertEquals("The vault must not be locked", 0, vault.locks.get())
        assertTrue("The vault stays open", vault.open.value)
        assertNull("No lock reason", runBlocking { lockReasons.latest() })
    }

    @Test fun a_right_password_for_a_forgotten_pin_resets_the_count_of_wrong_ones() {
        vault.answer = wrongPassword()
        checkPasswordForPinChange()
        vault.answer = AppResult.Success(Unit)
        checkPasswordForPinChange()
        vault.answer = wrongPassword()
        checkPasswordForPinChange()

        assertEquals(
            listOf(
                AuthEvent.PinChangeMasterPasswordFailed(2),
                AuthEvent.MasterPasswordVerifiedForPinChange,
                AuthEvent.PinChangeMasterPasswordFailed(2),
            ),
            events.toList(),
        )
    }

    // -- Harness ----------------------------------------------------------------------

    /** Answers each check with [answer], and records each check and each lock. */
    private class CheckingVault : AuthRepository by unused() {
        val open = MutableStateFlow(true)
        val checks = AtomicInteger()
        val locks = AtomicInteger()
        @Volatile var answer: AppResult<Unit> = AppResult.Success(Unit)

        override fun isUnlocked(): Flow<Boolean> = open
        override fun isSetupComplete(): Flow<Boolean> = flowOf(true)
        override fun isPinSetup(): Flow<Boolean> = flowOf(true)
        override fun needsPasswordCopy(): Flow<Boolean> = flowOf(false)
        override suspend fun unlockWithPassword(password: CharArray): AppResult<Unit> = check()
        override suspend fun unlockWithPin(pin: CharArray): AppResult<Unit> = check()
        override suspend fun verifyPin(pin: CharArray): AppResult<Unit> = check()
        override suspend fun lock(): AppResult<Unit> {
            locks.incrementAndGet()
            open.value = false
            return AppResult.Success(Unit)
        }

        private fun check(): AppResult<Unit> {
            checks.incrementAndGet()
            return answer
        }
    }

    /** A failure as the repository gives it: with the failure's own message as its text. */
    private fun failed(failure: Throwable) = AppResult.Error(failure, failure.message)

    private fun other(failure: Throwable) = OtherFailure(failed(failure), failure.message!!)

    private fun wrongPassword() = failed(AuthFailure.WrongMasterPassword())

    private fun wrongPin() = failed(AuthFailure.WrongPin())

    private fun unlockWithPassword() = check { vm.unlockWithPassword(PASSWORD.toCharArray()) }

    private fun unlockWithPin() = check { vm.unlockWithPin(PIN.toCharArray()) }

    /**
     * Starts a check of the vault with [start], and waits until the view model shows its answer.
     * The view model shows Loading before it asks the vault, so once the vault has been asked,
     * any other state is the answer.
     */
    private fun check(start: () -> Unit) {
        val asked = vault.checks.get() + 1
        start()
        waitFor("the answer to check $asked") { vault.checks.get() == asked && vm.state.value != AuthUiState.Loading }
    }

    private fun checkCurrentPin() = awaitEvent { vm.verifyCurrentPin(PIN.toCharArray()) }

    private fun checkPasswordForPinChange() = awaitEvent { vm.verifyMasterPasswordForPinChange(PASSWORD.toCharArray()) }

    /** Starts a check with [start], and waits for the one event it sends. */
    private fun awaitEvent(start: () -> Unit) {
        val expected = events.size + 1
        start()
        waitFor("event $expected") { events.size >= expected }
    }

    private fun errorText(): String? = (vm.state.value as? AuthUiState.Error)?.message

    private fun passwordLockoutUntil(): Long? = runBlocking { PasswordAttemptTracker(attempts).lockoutUntilMs.first() }

    private fun pinFailures(): Int = runBlocking { PinAttemptTracker(attempts).failureCount() }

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
        const val WRONG_PASSWORD_TEXT = "Incorrect master password. Please try again."
        const val UNKNOWN_ERROR_TEXT = "Unknown error"
    }
}
