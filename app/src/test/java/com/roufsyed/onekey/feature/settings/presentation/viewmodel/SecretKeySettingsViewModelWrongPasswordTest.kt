package com.roufsyed.onekey.feature.settings.presentation.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.roufsyed.onekey.core.data.repository.AuthRepositoryImpl
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.security.AuthAttemptsStore
import com.roufsyed.onekey.core.security.AuthChanges
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.security.BootStamp
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.DeviceCapacityDetector
import com.roufsyed.onekey.core.security.HardwareKeyIsolationProbe
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.LockReason
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.core.security.SP_SK_ACTIVE_ALIAS_VERSION
import com.roufsyed.onekey.core.security.SP_SK_LAST_KIT_DOWNLOAD_AT
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.SecretKeyKeystoreWrapper
import com.roufsyed.onekey.core.security.SecretKeyTransition
import com.roufsyed.onekey.core.security.VaultKeyCopies
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyDisableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyEnableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyRotateUseCase
import com.roufsyed.onekey.feature.secretkey.pdf.EmergencyKitPdfGenerator
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FakeUnlockSettings
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.NoSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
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
import kotlinx.coroutines.job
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Which failed changes of the Secret Key [SecretKeySettingsViewModel] counts (rule R11 of the
 * password-locked key plan): only a wrong master password, which the migrator gives as
 * [AuthFailure.WrongMasterPassword]. Wrong passwords count as before, with the same events, and
 * the third locks the vault with the same reason. Any other failure of a change is sent as an
 * error with its own text, or with "Could not update Secret Key." when it has none, counts
 * nothing and never locks. A change that succeeds resets the count as before.
 *
 * Runs the real view model, use cases, migrator and [AuthRepositoryImpl] on [SimulatedDiskPrefs],
 * with [TestCrypto] for Argon2id and the vault's Keystore keys and [InMemorySkWrapper] for the
 * Keystore wrap of the Secret Key, on a vault that a sign-up with a Secret Key made and left
 * open. The migrator can be given an answer in place of its own, for a failure that the real one
 * cannot give here. The view model's work runs on one thread that stands in for the main thread.
 * The tests wait for each event, never for a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SecretKeySettingsViewModelWrongPasswordTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()
    private val events = CopyOnWriteArrayList<SecretKeySettingsEvent>()

    private lateinit var prefs: SimulatedDiskPrefs
    private lateinit var guard: AuthStoreGuard
    private lateinit var skWrapper: InMemorySkWrapper
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var attempts: AuthAttemptsStore
    private lateinit var lockReasons: LockReasonStore
    private lateinit var migrator: AnsweringMigrator
    private lateinit var vm: SecretKeySettingsViewModel

    @Before fun setUp() {
        Dispatchers.setMain(main)
        val context: Context = RuntimeEnvironment.getApplication()
        prefs = SimulatedDiskPrefs()
        guard = AuthStoreGuard(prefs)
        val crypto = TestCrypto()
        skWrapper = InMemorySkWrapper(prefs, guard)
        keyHolder = VaultKeyHolder()
        val skHolder = SecretKeyHolder()
        attempts = AuthAttemptsStore()
        migrator = AnsweringMigrator(
            prefs, crypto, FixedCapacity(context), skWrapper, guard,
            vaultKeyCopiesOn(prefs, crypto), keyHolder, FakeBootStamp(context),
        )
        val scope = newScope(Dispatchers.IO)
        // DataStore creates the file on first write, so it must not exist yet.
        val file = File(tempFolder.root, "prefs.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = newScope(Dispatchers.IO), produceFile = { file })
        val startUp = newScope(Dispatchers.IO)
        val repo = AuthRepositoryImpl(
            dataStore = dataStore,
            authPrefs = prefs,
            guard = guard,
            crypto = crypto,
            vaultKeyCopies = vaultKeyCopiesOn(prefs, crypto),
            bootStamp = FakeBootStamp(context),
            keyHolder = keyHolder,
            vaultVersionTracker = VaultVersionTracker(dataStore),
            syncEngine = NoSync,
            kdfMigrator = migrator,
            secretKeyWrapper = skWrapper,
            secretKeyHolder = skHolder,
            appScope = startUp,
        )
        runBlocking {
            startUp.coroutineContext.job.children.toList().forEach { it.join() }
            val signUp = repo.setupMasterPasswordWithSecretKey(PASSWORD.toCharArray(), SECRET_KEY.copyOf())
            assertTrue("sign-up: expected success, got $signUp", signUp is AppResult.Success)
        }
        assertTrue("The sign-up leaves the vault open", keyHolder.isUnlocked())
        val settings = FakeUnlockSettings()
        lockReasons = LockReasonStore(settings, scope)
        vm = SecretKeySettingsViewModel(
            authRepository = repo,
            enableUseCase = SecretKeyEnableUseCase(migrator, skHolder, skWrapper, keyHolder),
            disableUseCase = SecretKeyDisableUseCase(migrator, skHolder),
            rotateUseCase = SecretKeyRotateUseCase(migrator, skHolder, skWrapper, keyHolder),
            wrapper = skWrapper,
            holder = skHolder,
            pdfGenerator = EmergencyKitPdfGenerator(),
            authAttemptsStore = attempts,
            lockReasonStore = lockReasons,
            hardwareKeyIsolationProbe = HardwareKeyIsolationProbe(crypto, scope),
            autoLockManager = AutoLockManager(repo, settings),
            authPrefs = prefs,
            authStoreGuard = guard,
        )
        newScope(main).launch(start = CoroutineStart.UNDISPATCHED) { vm.event.collect { events += it } }
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
        main.close()
    }

    @Test fun wrong_passwords_count_and_the_third_locks_the_vault_as_before() {
        repeat(3) { rotate(WRONG_PASSWORD) }

        assertEquals(
            listOf(
                SecretKeySettingsEvent.WrongPassword(attemptsRemaining = 2),
                SecretKeySettingsEvent.WrongPassword(attemptsRemaining = 1),
                SecretKeySettingsEvent.VaultLocked,
            ),
            events.toList(),
        )
        assertFalse("The vault must be locked", keyHolder.isUnlocked())
        assertEquals(LockReason.TooManyFailedAttempts("Secret Key change"), runBlocking { lockReasons.latest() })
        assertEquals("No rotate may happen", 1, prefs.getInt(SP_SK_ACTIVE_ALIAS_VERSION, 0))
    }

    @Test fun other_failures_show_their_text_count_nothing_and_never_lock() {
        // A Secret Key that this device cannot read: the check fails before it compares the
        // password, with a failure of no type of its own and a text.
        skWrapper.onUnwrap = { throw IllegalStateException("Keystore unavailable") }
        repeat(3) { rotate(WRONG_PASSWORD) }
        skWrapper.onUnwrap = null
        // A failure without a text.
        migrator.answer = AppResult.Error(IllegalStateException())
        repeat(3) { rotate(WRONG_PASSWORD) }
        migrator.answer = null

        rotate(WRONG_PASSWORD)

        val unreadable = SecretKeySettingsEvent.Error("Could not read Secret Key from this device's secure storage.")
        val withoutText = SecretKeySettingsEvent.Error("Could not update Secret Key.")
        assertEquals(
            List(3) { unreadable } + List(3) { withoutText } + SecretKeySettingsEvent.WrongPassword(attemptsRemaining = 2),
            events.toList(),
        )
        assertTrue("The vault stays open", keyHolder.isUnlocked())
        assertNull("No lock reason", runBlocking { lockReasons.latest() })
    }

    @Test fun a_refusal_of_a_latched_guard_shows_its_text_counts_nothing_and_never_locks() {
        latch()

        repeat(3) { rotate(WRONG_PASSWORD) }

        assertEquals(
            List(3) { SecretKeySettingsEvent.Error(AuthFailure.AuthStateReadOnly().message!!) },
            events.toList(),
        )
        assertTrue("The vault stays open", keyHolder.isUnlocked())
        assertNull("No lock reason", runBlocking { lockReasons.latest() })
        assertEquals("Nothing was counted: the next wrong password is the first", 1, attempts.incrementSecretKey())
    }

    @Test fun a_change_that_succeeds_resets_the_count_of_wrong_passwords() {
        rotate(WRONG_PASSWORD)
        rotate(PASSWORD)
        rotate(WRONG_PASSWORD)

        assertEquals(
            listOf(
                SecretKeySettingsEvent.WrongPassword(attemptsRemaining = 2),
                SecretKeySettingsEvent.RotateSucceeded,
                SecretKeySettingsEvent.WrongPassword(attemptsRemaining = 2),
            ),
            events.toList(),
        )
    }

    // -- Harness ----------------------------------------------------------------------

    /** The real migrator, unless [answer] is set: then each Secret Key change gives that, and changes nothing. */
    private class AnsweringMigrator(
        prefs: SharedPreferences,
        crypto: CryptoManager,
        capacity: DeviceCapacityDetector,
        skWrapper: SecretKeyKeystoreWrapper,
        guard: AuthStoreGuard,
        copies: VaultKeyCopies,
        keyHolder: VaultKeyHolder,
        bootStamp: BootStamp,
    ) : KdfMigrator(prefs, crypto, capacity, skWrapper, guard, copies, keyHolder, bootStamp) {
        @Volatile var answer: AppResult<Unit>? = null

        override suspend fun runSecretKeyTransition(
            masterPassword: CharArray,
            transition: SecretKeyTransition,
        ): AppResult<Unit> = answer ?: super.runSecretKeyTransition(masterPassword, transition)
    }

    /** Rotates the Secret Key with [typed] as the master password, and waits until the rotate has ended. */
    private fun rotate(typed: String) {
        val expected = events.size + 1
        vm.rotate(typed.toCharArray())
        waitFor("event $expected") { events.size >= expected }
        waitFor("the rotate to end") { !vm.isBusy.value }
    }

    /**
     * Fails one save; [guard] then latches and refuses every change until a restart. The save
     * must change something: one that changes nothing does not reach the disk, nor fail.
     */
    private fun latch() {
        assertFalse("No kit was saved since the sign-up", prefs.contains(SP_SK_LAST_KIT_DOWNLOAD_AT))
        prefs.failNextCommit()
        assertFalse(guard.commit(AuthChanges().putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, 1L)))
        assertTrue(guard.latched)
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
        const val WRONG_PASSWORD = "not the password"
        val SECRET_KEY = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 3 + 5).toByte() }
    }
}
