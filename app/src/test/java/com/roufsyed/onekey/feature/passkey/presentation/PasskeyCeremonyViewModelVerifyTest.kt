package com.roufsyed.onekey.feature.passkey.presentation

import android.app.Application
import com.roufsyed.onekey.core.data.snapshot.SnapshotState
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.feature.passkey.data.PasskeyPreferences
import com.roufsyed.onekey.feature.passkey.presentation.PasskeyCeremonyViewModel.FailureKind
import com.roufsyed.onekey.feature.passkey.presentation.PasskeyCeremonyViewModel.Step
import com.roufsyed.onekey.feature.passkey.verify.CallerVerifier
import com.roufsyed.onekey.feature.passkey.verify.PrivilegedAllowlist
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Which failed checks of the passkey screens' user verification [PasskeyCeremonyViewModel] counts
 * (rule R11 of the password-locked key plan): only a wrong PIN or master password. Those count
 * and the third locks the vault as before, with the same texts. Any other failure of the check
 * shows its own text, counts nothing and never locks, and a right PIN or password resets the
 * count as before.
 *
 * The view model's work runs on one thread that stands in for the main thread, and the repository
 * is a double that answers each check at once, so each check runs to its end in one go there. No
 * ceremony is started: once a check has passed there is nothing more to do, and the screen stays
 * as it is. The tests wait for each check, never for a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PasskeyCeremonyViewModelVerifyTest {

    private val main: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    /** The two checks of the verification screen, with the text of a wrong answer to each. */
    private enum class Way(val wrongText: String) {
        PIN("Incorrect PIN. Please try again."),
        PASSWORD("Incorrect master password. Please try again."),
    }

    /** A failure that is not a wrong PIN or password, as the repository gives it, and the text it shows. */
    private class OtherFailure(val result: AppResult.Error, val text: String)

    private val otherFailures = listOf(
        other(AuthFailure.AuthStateReadOnly()),
        other(IllegalStateException("Keystore unavailable")),
        OtherFailure(AppResult.Error(IllegalStateException()), "Unknown error"),
    )

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
        main.close()
    }

    @Test fun wrong_answers_count_and_the_third_locks_the_vault_as_before() {
        for (way in Way.entries) {
            val screen = Screen(way)

            screen.check(screen.wrong())
            assertEquals(way.name, Step.Verify("", "${way.wrongText} 2 attempts left.", busy = false), screen.vm.step.value)
            screen.check(screen.wrong())
            assertEquals(way.name, Step.Verify("", "${way.wrongText} 1 attempt left.", busy = false), screen.vm.step.value)
            screen.check(screen.wrong())

            assertEquals(
                way.name,
                Step.Failed("Too many failed attempts. The vault has been locked.", FailureKind.CANCELLED),
                screen.vm.step.value,
            )
            assertEquals("${way.name}: the vault must be locked", 1, screen.vault.locks.get())
        }
    }

    @Test fun other_failures_show_their_text_count_nothing_and_never_lock() {
        for (way in Way.entries) {
            val screen = Screen(way)

            for (failure in otherFailures + otherFailures) {
                screen.check(failure.result)
                assertEquals(way.name, Step.Verify("", failure.text, busy = false), screen.vm.step.value)
            }
            screen.check(screen.wrong())

            assertEquals(
                "${way.name}: nothing was counted before",
                Step.Verify("", "${way.wrongText} 2 attempts left.", busy = false),
                screen.vm.step.value,
            )
            assertEquals("${way.name}: the vault must not be locked", 0, screen.vault.locks.get())
        }
    }

    @Test fun a_right_answer_resets_the_count_of_wrong_ones() {
        for (way in Way.entries) {
            val screen = Screen(way)
            screen.check(screen.wrong())
            screen.check(AppResult.Success(Unit))

            screen.check(screen.wrong())

            assertEquals(way.name, Step.Verify("", "${way.wrongText} 2 attempts left.", busy = false), screen.vm.step.value)
        }
    }

    // -- Harness ----------------------------------------------------------------------

    /** A verification screen of its own: the view model, and the repository double it checks with. */
    private inner class Screen(private val way: Way) {
        val vault = CheckingVault()
        val vm = PasskeyCeremonyViewModel(
            authRepository = vault,
            passkeyRepository = unused(),
            credentialRepository = unused(),
            callerVerifier = CallerVerifier(PrivilegedAllowlist(RuntimeEnvironment.getApplication(), unused<PasskeyPreferences>())),
            unlockGrant = PasskeyUnlockGrant(),
            snapshot = MutableStateFlow<SnapshotState>(SnapshotState.Locked),
        )

        fun wrong(): AppResult.Error = when (way) {
            Way.PIN -> failed(AuthFailure.WrongPin())
            Way.PASSWORD -> failed(AuthFailure.WrongMasterPassword())
        }

        /** Runs the check with [answer] from the repository, and waits until it has ended. */
        fun check(answer: AppResult<Unit>) {
            vault.answer = answer
            val asked = vault.checks.get() + 1
            when (way) {
                Way.PIN -> vm.verifyPin("123456")
                Way.PASSWORD -> vm.verifyPassword("correct horse battery".toCharArray())
            }
            waitFor("check $asked") { vault.checks.get() == asked }
        }
    }

    /** Answers each check with [answer], and records each check and each lock. */
    private class CheckingVault : AuthRepository by unused() {
        val open = MutableStateFlow(true)
        val checks = AtomicInteger()
        val locks = AtomicInteger()
        @Volatile var answer: AppResult<Unit> = AppResult.Success(Unit)

        override fun isUnlocked(): Flow<Boolean> = open
        override suspend fun verifyPin(pin: CharArray): AppResult<Unit> = check()
        override suspend fun verifyMasterPassword(password: CharArray): AppResult<Unit> = check()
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

    /**
     * Waits for [condition], then until the view model's thread has run everything queued so far.
     * A check, once asked, runs to its end in the one task of that thread that asked it.
     */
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

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}
