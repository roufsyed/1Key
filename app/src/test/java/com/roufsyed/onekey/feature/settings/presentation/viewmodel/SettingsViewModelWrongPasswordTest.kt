package com.roufsyed.onekey.feature.settings.presentation.viewmodel

import android.app.Application
import android.util.Base64
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.map
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.KDF_V3_STANDARD
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.LockReason
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.core.security.PasswordCopySpec
import com.roufsyed.onekey.core.security.SP_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_PASSWORD_VERIFIER
import com.roufsyed.onekey.core.security.SP_VK_PW_COPY
import com.roufsyed.onekey.testing.FakeSettings
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.VaultEntries
import com.roufsyed.onekey.testing.newSettingsViewModel
import com.roufsyed.onekey.testing.unused
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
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
import javax.crypto.spec.SecretKeySpec

/**
 * Which failed checks of the master password [SettingsViewModel] counts (rule R11 of the
 * password-locked key plan): only a wrong password. Covers its four checks: before biometric
 * unlock is turned on, before the PIN is removed, before the vault is deleted and before the
 * encryption strength is changed. A wrong password counts in each as before, with the same
 * events, and the third locks the vault with the same reason. Any other failure of the check is
 * sent as an error with its own text, or the flow's own text when it has none, counts nothing and
 * never locks; the vault stays open, also after a check that found a stored copy of the vault
 * key that does not match the open one. A right password resets the count as before. The PIN
 * removal checks the password and removes the PIN in one call to the repository.
 *
 * The view model's work runs on one thread that stands in for the main thread, and the repository
 * is a double that answers each check at once. The strength change then runs the real migrator on
 * a vault in [SimulatedDiskPrefs], with [TestCrypto] for Argon2id. The tests wait for each event,
 * never for a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsViewModelWrongPasswordTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()
    private var rounds = 0

    /** A check of the master password in Settings, named as the reason of the lock after three wrong ones. */
    private enum class Check(val label: String, val textWithoutOne: String) {
        BIOMETRIC("biometric setup", "Unknown error"),
        REMOVE_PIN("PIN removal", "Failed to remove PIN"),
        DELETE_VAULT("vault deletion", "Failed to delete vault"),
        STRENGTH("encryption strength change", "Could not change encryption strength"),
    }

    /** A failure that is not a wrong password, as the repository gives it, and the text it shows. */
    private class OtherFailure(val result: AppResult.Error, val text: String)

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
        main.close()
    }

    @Test fun wrong_passwords_count_and_the_third_locks_the_vault_as_before() {
        for (check in Check.entries) {
            val round = Round(check)

            repeat(3) { round.attempt(wrongPassword()) }

            assertEquals(
                check.label,
                listOf(check.wrong(attemptsRemaining = 2), check.wrong(attemptsRemaining = 1), SettingsEvent.VaultLocked),
                round.events.toList(),
            )
            assertEquals("${check.label}: the vault must be locked", 1, round.vault.locks.get())
            assertEquals(
                check.label,
                LockReason.TooManyFailedAttempts(check.label),
                runBlocking { round.lockReasons.latest() },
            )
        }
    }

    @Test fun other_failures_of_the_check_show_their_text_count_nothing_and_never_lock() {
        for (check in Check.entries) {
            val round = Round(check)
            val failures = otherFailures(check) + otherFailures(check)

            for (failure in failures) round.attempt(failure.result)
            round.attempt(wrongPassword())

            assertEquals(
                check.label,
                failures.map { SettingsEvent.Error(it.text) } + check.wrong(attemptsRemaining = 2),
                round.events.toList(),
            )
            assertEquals("${check.label}: the vault must not be locked", 0, round.vault.locks.get())
            assertTrue("${check.label}: the vault stays open", round.vault.open.value)
            assertNull("${check.label}: no lock reason", runBlocking { round.lockReasons.latest() })
        }
    }

    @Test fun a_right_password_resets_the_count_of_wrong_ones() {
        for (check in Check.entries) {
            val round = Round(check)

            round.attempt(wrongPassword())
            round.attempt(AppResult.Success(Unit))
            round.attempt(wrongPassword())

            assertEquals(
                check.label,
                listOf(check.wrong(attemptsRemaining = 2), check.succeeded(), check.wrong(attemptsRemaining = 2)),
                round.events.toList(),
            )
        }
    }

    // -- Harness ----------------------------------------------------------------------

    /** A Settings screen of its own for [check]: a view model, its repository double and the events it sent. */
    private inner class Round(private val check: Check) {
        val vault = CheckedVault()
        val events: MutableList<SettingsEvent> = CopyOnWriteArrayList()
        val lockReasons: LockReasonStore
        private val vm: SettingsViewModel

        init {
            val appScope = newScope(main)
            val settings = FakeSettings()
            val authPrefs = SimulatedDiskPrefs()
            seedVault(authPrefs)
            val timings = PreferenceDataStoreFactory.create(scope = newScope(Dispatchers.IO)) {
                File(tempFolder.root, "timings_${rounds++}.preferences_pb")
            }
            vm = newSettingsViewModel(vault, VaultEntries(), authPrefs, AuthStoreGuard(authPrefs), appScope, timings, settings)
            lockReasons = LockReasonStore(settings, appScope)
            newScope(main).launch(start = CoroutineStart.UNDISPATCHED) { vm.event.collect { events += it } }
        }

        /** Runs the check with [answer] from the repository, and waits for the one event it sends. */
        fun attempt(answer: AppResult<Unit>) {
            vault.answer = answer
            val expected = events.size + 1
            val checksBefore = vault.checks.size
            val typed = PASSWORD.toCharArray()
            when (check) {
                Check.BIOMETRIC -> vm.enableBiometricWithVerification(typed)
                Check.REMOVE_PIN -> vm.removePinWithVerification(typed)
                Check.DELETE_VAULT -> vm.deleteVaultContentsWithVerification(typed)
                Check.STRENGTH -> vm.applyCustom(CUSTOM_PARAMS, typed)
            }
            waitFor("${check.label}: event $expected") { events.size >= expected }
            if (check == Check.REMOVE_PIN) {
                assertEquals(
                    "${check.label}: one call, which checks the password and removes the PIN",
                    listOf("removePinWithPassword"),
                    vault.checks.drop(checksBefore),
                )
            }
        }
    }

    /**
     * Answers each check of the master password with [answer], records the name of the function
     * of each check in [checks], and records each lock.
     */
    private class CheckedVault : AuthRepository by unused() {
        val open = MutableStateFlow(true)
        val locks = AtomicInteger()
        val checks: MutableList<String> = CopyOnWriteArrayList()
        @Volatile var answer: AppResult<Unit> = AppResult.Success(Unit)

        override fun isUnlocked(): Flow<Boolean> = open
        override fun isSetupComplete(): Flow<Boolean> = flowOf(true)
        override fun isPinSetup(): Flow<Boolean> = flowOf(true)
        override fun observeActiveKdfPreset(): Flow<KdfPreset> = flowOf(KdfPreset.STANDARD)
        override fun observeActiveKdfCustomParams(): Flow<Pair<Int, Int>?> = flowOf(null)
        override fun observeIsSecretKeyEnabled(): Flow<Boolean> = flowOf(false)
        override fun observeSecretKeyOptedOut(): Flow<Boolean> = flowOf(false)
        override suspend fun unlockWithPassword(password: CharArray): AppResult<Unit> = recorded("unlockWithPassword")
        override suspend fun enableBiometricUnlock(password: CharArray): AppResult<Unit> =
            recorded("enableBiometricUnlock")
        override suspend fun removePinWithPassword(password: CharArray): AppResult<AuthRepository.QuickCopyRemoval> =
            recorded("removePinWithPassword").map { AuthRepository.QuickCopyRemoval.NONE_PENDING }
        override suspend fun verifyMasterPassword(password: CharArray): AppResult<Unit> =
            recorded("verifyMasterPassword")
        override suspend fun resetVault(): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun lock(): AppResult<Unit> {
            locks.incrementAndGet()
            open.value = false
            return AppResult.Success(Unit)
        }

        /** Records a check by [function], the name of its function, and answers it. */
        private fun recorded(function: String): AppResult<Unit> {
            checks += function
            return answer
        }
    }

    private fun Check.wrong(attemptsRemaining: Int): SettingsEvent = when (this) {
        Check.BIOMETRIC -> SettingsEvent.BiometricConfirmFailed(attemptsRemaining)
        Check.REMOVE_PIN -> SettingsEvent.PinRemoveConfirmFailed(attemptsRemaining)
        Check.DELETE_VAULT -> SettingsEvent.DeleteVaultConfirmFailed(attemptsRemaining)
        Check.STRENGTH -> SettingsEvent.KdfPresetConfirmFailed(attemptsRemaining)
    }

    private fun Check.succeeded(): SettingsEvent = when (this) {
        Check.BIOMETRIC -> SettingsEvent.BiometricEnabled
        Check.REMOVE_PIN -> SettingsEvent.PinRemoved
        Check.DELETE_VAULT -> SettingsEvent.VaultContentsDeleted
        Check.STRENGTH -> SettingsEvent.KdfPresetApplied(KdfPreset.CUSTOM)
    }

    /**
     * The other failures of [check]'s password check: a refusal of a guard that failed closed; for
     * the three checks that open the stored copies of the vault key, a stored copy that does not
     * match the open one (R10); a failure of no type of its own with a text; and one without a text.
     */
    private fun otherFailures(check: Check): List<OtherFailure> = listOfNotNull(
        other(AuthFailure.AuthStateReadOnly()),
        if (check != Check.STRENGTH) other(AuthFailure.StoredCopyMismatch()) else null,
        other(IllegalStateException("Keystore unavailable")),
        OtherFailure(AppResult.Error(IllegalStateException()), check.textWithoutOne),
    )

    /** A failure as the repository gives it: with the failure's own message as its text. */
    private fun failed(failure: Throwable) = AppResult.Error(failure, failure.message)

    private fun other(failure: Throwable) = OtherFailure(failed(failure), failure.message!!)

    private fun wrongPassword() = failed(AuthFailure.WrongMasterPassword())

    /**
     * A vault whose password check [PASSWORD] opens, for the strength change's own check, with the
     * password copy of its vault key, which the strength change seals again.
     */
    private fun seedVault(prefs: SimulatedDiskPrefs) {
        val crypto = TestCrypto()
        val salt = crypto.generateSalt()
        val key = crypto.deriveKeyFromPasswordArgon2id(PASSWORD.toCharArray(), salt, KdfPreset.STANDARD.toKdfParams())
        val sealed = crypto.encryptString("VALID", key)
        val verifier = listOf(salt, sealed.ciphertext, sealed.iv)
            .joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }
        val passwordCopy = vaultKeyCopiesOn(prefs, crypto).sealPasswordCopyOnly(
            k = key,
            storedVerifier = verifier,
            spec = PasswordCopySpec.forParams(KDF_V3_STANDARD, KdfPreset.STANDARD.toKdfParams()),
            vaultKey = SecretKeySpec(ByteArray(32) { 9 }, "AES"),
        )
        assertTrue(
            prefs.edit()
                .putString(SP_PASSWORD_VERIFIER, verifier)
                .putInt(SP_KDF_VERSION, KDF_V3_STANDARD)
                .putString(SP_VK_PW_COPY, passwordCopy)
                .commit(),
        )
    }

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
        const val PASSWORD = "correct horse battery"
        val CUSTOM_PARAMS = KdfParams(mCostKiB = 96 * 1024, tCost = 3, parallelism = 1)
    }
}
