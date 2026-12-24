package com.roufsyed.onekey.core.data.repository

import android.app.Application
import android.content.Context
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.security.AuthChanges
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.EncryptedData
import com.roufsyed.onekey.core.security.KDF_V3_CUSTOM
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V1
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V2
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.PENDING_AUTH_KEYS
import com.roufsyed.onekey.core.security.SP_KDF_PENDING_CUSTOM_M
import com.roufsyed.onekey.core.security.SP_KDF_PENDING_CUSTOM_T
import com.roufsyed.onekey.core.security.SP_KDF_PENDING_DIGEST
import com.roufsyed.onekey.core.security.SP_KDF_PENDING_STARTED_AT
import com.roufsyed.onekey.core.security.SP_KDF_PENDING_VERIFIER
import com.roufsyed.onekey.core.security.SP_KDF_PENDING_VERSION
import com.roufsyed.onekey.core.security.SP_KDF_PENDING_VK_PW_COPY
import com.roufsyed.onekey.core.security.SP_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_KEYSTORE_UPGRADED
import com.roufsyed.onekey.core.security.SP_PASSWORD_VERIFIER
import com.roufsyed.onekey.core.security.SP_PIN_HASH
import com.roufsyed.onekey.core.security.SP_PIN_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_PIN_SALT
import com.roufsyed.onekey.core.security.SP_SALT
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_ENABLED
import com.roufsyed.onekey.core.security.SP_SK_LAST_KIT_DOWNLOAD_AT
import com.roufsyed.onekey.core.security.SP_SK_PENDING_ALIAS_VERSION
import com.roufsyed.onekey.core.security.SP_SK_PENDING_DIGEST
import com.roufsyed.onekey.core.security.SP_SK_PENDING_ENABLED
import com.roufsyed.onekey.core.security.SP_SK_PENDING_STARTED_AT
import com.roufsyed.onekey.core.security.SP_SK_PENDING_TRANSITION_TYPE
import com.roufsyed.onekey.core.security.SP_SK_PENDING_VERIFIER
import com.roufsyed.onekey.core.security.SP_SK_PENDING_VK_PW_COPY
import com.roufsyed.onekey.core.security.SP_SK_PENDING_WRAPPED
import com.roufsyed.onekey.core.security.SP_VK_PW_COPY
import com.roufsyed.onekey.core.security.SP_VK_PW_SINCE
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_CT
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_CT_V2
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_IV
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_IV_V2
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.SecretKeyTransition
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.sync.domain.SyncEngine
import com.roufsyed.onekey.feature.sync.domain.SyncState
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.Gate
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.InMemorySkWrapper.KeystoreCall
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation

/**
 * [AuthRepositoryImpl] takes [AuthStoreGuard.mutex], the one lock for auth state, in every
 * suspend function except [AuthRepositoryImpl.lock], and [KdfMigrator]'s entry points take the
 * same lock. So a sign-up, an unlock, a check, a change and recovery never overlap: whichever
 * comes second does none of its reads, key work or saves until the first has finished. The
 * lock is not reentrant, so no function may take it twice, and a function gives it back
 * however it ends. A master-password unlock starts its sync only after it has given the lock
 * back. A caller that is cancelled while it waits for the lock does nothing at all. And each
 * function waits for the start-up work before it takes the lock.
 *
 * Most tests here hold a first entry point inside the lock, with a gate in a test double, and
 * then start a second one undispatched, on a scope that uses Dispatchers.Default. Started that
 * way, the second runs on the test thread until it first suspends. Once the start-up work is
 * done, the first place where an entry point can suspend is its wait for the lock:
 * `withContext(Dispatchers.Default)` does not dispatch a caller whose dispatcher that already
 * is, and the entry points that go on to the DataStore do so only under the lock, after any
 * work of theirs on the auth store. One test here pins that. So when the start returns, the
 * second either waits for the lock with none of its work done, or its work shows in what the
 * doubles recorded. No sleep and no timeout decides which of the two a test sees. The time
 * bounds here only make a deadlock fail the test. One test instead makes the calls one at a
 * time and notes every save and every Keystore step that the doubles see while the lock is
 * free: there must be none.
 *
 * Runs the real repository and the real migrator on [SimulatedDiskPrefs]. [TestCrypto] stands
 * in for the Keystore keys and for Argon2id, and [InMemorySkWrapper] for the Keystore wrap of
 * the Secret Key.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthRepositoryImplLockTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private val scopes = mutableListOf<CoroutineScope>()
    private var phones = 0

    /** Runs the calls that a test starts and does not wait for at once. */
    private lateinit var callers: CoroutineScope

    // One phone; newPhone() replaces them all.
    private lateinit var prefs: SimulatedDiskPrefs
    private lateinit var crypto: TestCrypto
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var bootStamp: FakeBootStamp

    /** Holds a caller at its read of [dataStore]: the first thing the repository's start-up work does. */
    private lateinit var dataStoreReads: Gate

    /** Holds a caller at its save to [dataStore]. */
    private lateinit var dataStoreSaves: Gate

    /** The saves to [dataStore] that have begun. */
    private val savesToTheDataStore = AtomicInteger()

    // One process on that phone; startProcess() replaces them all.
    private lateinit var guard: AuthStoreGuard
    private lateinit var skWrapper: InMemorySkWrapper
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var sync: RecordingSync
    private lateinit var migrator: KdfMigrator
    private lateinit var appScope: CoroutineScope
    private lateinit var repo: AuthRepositoryImpl

    /**
     * The call of [Calls] that is under way, by vault and function; null between those calls.
     * While it is set, [noteWork] keeps what the doubles see done.
     */
    @Volatile private var callUnderWay: String? = null

    /** What the doubles saw done while a call of [Calls] was under way. */
    private val workSeen: MutableList<String> = CopyOnWriteArrayList()

    /** What the doubles saw done while a call of [Calls] was under way and the auth lock was free. */
    private val workOutsideTheLock: MutableList<String> = CopyOnWriteArrayList()

    private val password = "correct horse battery"
    private val newPassword = "staple battery horse"
    private val pin = "123456"
    private val newPin = "654321"
    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 7 + 3).toByte() }
    private val customParams = KdfParams(mCostKiB = 96 * 1024, tCost = 3, parallelism = 1)

    /**
     * An entry point that takes the auth lock: a suspend function of [AuthRepository], or one
     * of the three of [KdfMigrator].
     *
     * @property function the function it calls.
     * @property onTheMigrator whether that is a function of [KdfMigrator].
     * @property derivesAKey whether it derives a key before any save, so that the gate in
     *   [TestCrypto] can hold it while it has the lock.
     * @property goesOnToTheDataStore whether it saves to the DataStore after its work on the
     *   auth store. It suspends there.
     * @property readsTheDataStoreAfterwards whether, on the vault that [newVaultFor] makes, it
     *   reads a setting from the DataStore after its work on the auth store, and saves nothing
     *   there. It suspends there.
     * @property textWhileLocked the text it fails with, having changed nothing, while the vault
     *   is locked; null when it does its work on a locked vault too. A test that needs its work
     *   done opens the vault first ([newVaultFor]).
     */
    private enum class EntryPoint(
        val label: String,
        val function: String,
        val onTheMigrator: Boolean = false,
        val derivesAKey: Boolean = false,
        val goesOnToTheDataStore: Boolean = false,
        val readsTheDataStoreAfterwards: Boolean = false,
        val textWhileLocked: String? = null,
    ) {
        SIGN_UP("sign-up", "setupMasterPassword", derivesAKey = true),
        SIGN_UP_WITH_SECRET_KEY(
            "sign-up with a Secret Key",
            "setupMasterPasswordWithSecretKey",
            derivesAKey = true,
        ),
        SIGN_UP_OPTING_OUT(
            "sign-up opting out of the Secret Key",
            "setupMasterPasswordOptingOutOfSecretKey",
            derivesAKey = true,
        ),
        SIGN_UP_FROM_BACKUP("sign-up from a backup", "setupWithSecretKeyFromBackup", derivesAKey = true),
        PASSWORD_UNLOCK("password unlock", "unlockWithPassword", derivesAKey = true),
        PIN_UNLOCK("PIN unlock", "unlockWithPin", derivesAKey = true),
        BIOMETRIC_UNLOCK("biometric unlock", "unlockWithBiometric"),
        PIN_CHECK("PIN check", "verifyPin", derivesAKey = true),
        PASSWORD_CHECK("password check", "verifyMasterPassword", derivesAKey = true),
        PIN_SETUP(
            "PIN setup",
            "setupPin",
            derivesAKey = true,
            textWhileLocked = "Could not set the PIN. Nothing was changed.",
        ),
        BIOMETRIC_SWITCH_ON(
            "biometric switch-on",
            "enableBiometricUnlock",
            derivesAKey = true,
            goesOnToTheDataStore = true,
            textWhileLocked = "Could not turn on biometric unlock. Try again.",
        ),
        BIOMETRIC_SWITCH_OFF("biometric switch-off", "disableBiometricUnlock", goesOnToTheDataStore = true),
        PASSWORD_CHANGE("password change", "changePassword", derivesAKey = true, goesOnToTheDataStore = true),
        PIN_REMOVAL("PIN removal", "resetPin"),
        PIN_REMOVAL_WITH_THE_PASSWORD(
            "PIN removal with the master password",
            "removePinWithPassword",
            derivesAKey = true,
            readsTheDataStoreAfterwards = true,
            textWhileLocked = "Could not remove the PIN. Nothing was changed.",
        ),
        RESET("reset", "resetVault", goesOnToTheDataStore = true),
        CLEAR_OF_EVERYTHING("clear of everything", "clearAll", goesOnToTheDataStore = true),
        READ_OF_THE_STRENGTH("read of the encryption strength", "activeKdfParams"),
        READ_OF_THE_SECRET_KEY_STATE("read of the Secret Key state", "isSecretKeyEnabled"),
        STRENGTH_CHANGE("strength change", "migrateTo", onTheMigrator = true, derivesAKey = true),
        SECRET_KEY_CHANGE("Secret Key change", "runSecretKeyTransition", onTheMigrator = true, derivesAKey = true),
        RECOVERY("recovery", "resumeIfPending", onTheMigrator = true),
        ;

        companion object {
            val signUps = listOf(SIGN_UP, SIGN_UP_WITH_SECRET_KEY, SIGN_UP_OPTING_OUT, SIGN_UP_FROM_BACKUP)
            val ofTheRepository = entries.filterNot { it.onTheMigrator }
        }
    }

    /** The vaults that [everyPublicMethod_completesUnderTimeout] calls every function on. */
    private enum class Vault(val label: String, val hasASecretKey: Boolean = false) {
        PASSWORD_ONLY("password-only vault"),
        WITH_A_SECRET_KEY("vault with a Secret Key", hasASecretKey = true),
        OPTED_OUT("vault of the opt-out sign-up"),
        FROM_A_BACKUP("vault of the sign-up from a backup", hasASecretKey = true),

        /**
         * On the legacy Keystore key, with PBKDF2 checks and the vault salt that older versions
         * kept: the start-up work and the upgrades of the password check and the PIN check
         * inside an unlock have something to save.
         */
        FROM_AN_OLDER_VERSION("vault from an older version"),

        /**
         * On the legacy Keystore key with its password copy, in a later boot than the save of
         * that copy: the password unlock moves it to the upgraded key, as the vault has a PIN.
         */
        ON_THE_LEGACY_KEY("vault on the legacy Keystore key"),

        /** Started with what an interrupted change left staged, so the start has it to roll back. */
        WITH_AN_INTERRUPTED_CHANGE("vault with an interrupted change"),
    }

    /** What the doubles have seen so far. An entry point that has started any of its work adds to it. */
    private data class WorkDone(
        val reads: Int,
        val saves: Int,
        val dataStoreSaves: Int,
        val derivations: Int,
        val keystoreKeysCreated: List<String>,
        val secretKeyKeystoreCalls: List<KeystoreCall>,
        val secretKeyReads: Int,
        val syncs: Int,
        val vaultOpen: Boolean,
    )

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        callers = newScope(Dispatchers.Default)
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    // -- Which functions take the lock ------------------------------------------

    @Test fun the_entry_points_tested_here_are_every_suspend_function_of_the_repository_except_lock() {
        // lock() is the one suspend function of AuthRepository that must not take the auth
        // lock; the others must. The tests below go through the entry points one by one, so a
        // suspend function that is added to the repository must become one of them.
        assertEquals(
            suspendFunctionsOf(AuthRepository::class.java) - "lock",
            EntryPoint.ofTheRepository.map { it.function }.toSet(),
        )
        assertEquals(
            suspendFunctionsOf(KdfMigrator::class.java),
            EntryPoint.entries.filter { it.onTheMigrator }.map { it.function }.toSet(),
        )
        assertEquals(
            "One entry point for each function",
            EntryPoint.entries.size,
            EntryPoint.entries.map { it.function }.toSet().size,
        )
    }

    @Test fun locking_the_vault_and_the_observers_never_wait_for_the_auth_lock() {
        newVault()
        assertSuccess("unlock", finishes("unlock") { repo.unlockWithPassword(password.toCharArray()) })
        // A password check holds the auth lock for as long as it is held in its derivation.
        crypto.derivationGate.holdNext()
        val check = callers.async { repo.verifyMasterPassword(password.toCharArray()) }
        crypto.derivationGate.awaitHeld()
        val called = HashSet<String>()
        try {
            val locking = startUndispatched { repo.lock() }
            called += "lock"
            assertTrue("lock() must not wait for the auth lock", locking.isCompleted)
            assertFalse("lock() must have locked the vault", keyHolder.isUnlocked())

            for ((function, firstValue) in observers()) {
                finishes("$function, while the auth lock is held") { firstValue() }
                called += function
            }
            assertTrue("The check must still hold the auth lock", guard.mutex.isLocked)
        } finally {
            crypto.derivationGate.release()
        }
        assertSuccess("password check", resultsOf("the password check", check).single())
        assertEquals(
            "Every function of the repository either is an entry point or never waits for the lock",
            functionsOf(AuthRepository::class.java) - EntryPoint.ofTheRepository.map { it.function }.toSet(),
            called,
        )
    }

    // -- Taken once, and always given back --------------------------------------

    @Test fun everyPublicMethod_completesUnderTimeout() {
        val everyFunction = functionsOf(AuthRepository::class.java)
        assertEquals(
            "AuthRepositoryImpl must have no public function besides those of AuthRepository",
            everyFunction,
            functionsOf(AuthRepositoryImpl::class.java),
        )

        for (vault in Vault.entries) {
            val calls = Calls(vault.label)
            calls.makeTheVault(vault)
            calls.callEveryFunction(vault)
            assertEquals("${vault.label}: every function must have been called", everyFunction, calls.made)
            assertFalse("${vault.label}: the lock must be free", guard.mutex.isLocked)
        }
    }

    @Test fun every_entry_point_does_all_of_its_work_while_it_holds_the_lock() {
        // The tests that hold an entry point in its key derivation show that it has the lock by
        // then. This one shows that it keeps the lock to its end. On the vaults that make every
        // path run, the calls are made one at a time, and the doubles note each save to the
        // auth store or to the DataStore, each Keystore key created, and each wrap, delete and
        // sweep of a Secret Key alias that comes while the lock is free. There must be none.
        // Only on the vault with an interrupted change does anything run beside the first
        // calls: the start of that process, whose start-up work has nothing to save there, and
        // whose recovery holds the lock for its own work.
        for (vault in Vault.entries) {
            val calls = Calls(vault.label)
            calls.makeTheVault(vault)
            calls.callEveryFunction(vault)
        }
        assertEquals("Work done while the auth lock was free", emptyList<String>(), workOutsideTheLock)

        // The doubles saw each kind of step, among them the upgrades that an unlock of an older
        // vault saves after its check.
        val older = Vault.FROM_AN_OLDER_VERSION.label
        val onTheLegacyKey = Vault.ON_THE_LEGACY_KEY.label
        val passwordOnly = Vault.PASSWORD_ONLY.label
        val stepsThatMustHaveRun = listOf(
            "$older: unlockWithPassword: a save of $SP_PASSWORD_VERIFIER",
            "$older: unlockWithPassword: a save of $SP_VK_PW_COPY",
            "$onTheLegacyKey: unlockWithPassword: a Keystore key created under $KEYSTORE_ALIAS_V2",
            "$onTheLegacyKey: unlockWithPassword: a save of $SP_KEYSTORE_UPGRADED",
            "$older: unlockWithPin: a save of $SP_PIN_HASH",
            "$passwordOnly: enableBiometricUnlock: a save to the DataStore",
            "$passwordOnly: disableBiometricUnlock: a save to the DataStore",
            "$passwordOnly: changePassword: a save to the DataStore",
            "$passwordOnly: removePinWithPassword: a save of $SP_PIN_HASH",
            "$passwordOnly: resetVault: a clear of the auth store",
            "$passwordOnly: resetVault: Secret Key alias: deleteAllSkAliases",
            "${Vault.WITH_A_SECRET_KEY.label}: setupMasterPasswordWithSecretKey: Secret Key alias: wrap(1)",
        )
        assertEquals("Steps the doubles must have seen", emptyList<String>(), stepsThatMustHaveRun - workSeen.toSet())
    }

    @Test fun an_entry_point_that_fails_gives_the_lock_back() {
        // A wrong password or PIN, and arguments that are refused.
        newVault()
        val wrongPassword = "not the password"
        val wrongPin = "000000"
        val samePassword = "password change to the same password"
        val failing = listOf<Pair<String, suspend () -> Any>>(
            "password unlock with a wrong password" to { repo.unlockWithPassword(wrongPassword.toCharArray()) },
            "PIN unlock with a wrong PIN" to { repo.unlockWithPin(wrongPin.toCharArray()) },
            "PIN check with a wrong PIN" to { repo.verifyPin(wrongPin.toCharArray()) },
            "password check with a wrong password" to { repo.verifyMasterPassword(wrongPassword.toCharArray()) },
            "password change with a wrong old password" to {
                repo.changePassword(wrongPassword.toCharArray(), newPassword.toCharArray())
            },
            samePassword to { repo.changePassword(password.toCharArray(), password.toCharArray()) },
            "PIN setup with a PIN of five digits" to { repo.setupPin("12345".toCharArray()) },
            "sign-up with a Secret Key of three bytes" to {
                repo.setupMasterPasswordWithSecretKey(password.toCharArray(), ByteArray(3))
            },
            "sign-up from a backup with a Secret Key of three bytes" to {
                repo.setupWithSecretKeyFromBackup(password.toCharArray(), ByteArray(3))
            },
        )
        for ((what, call) in failing) {
            val failure = assertFailsAndGivesTheLockBack(what, call)
            if (what == samePassword) {
                assertEquals(
                    "$what: the text of the refusal",
                    "Your new password must be different from your current password.",
                    failure.message,
                )
            }
        }
        // Nothing was changed, and the lock is free: the vault still opens.
        val unlock = "unlock after the failures"
        assertSuccess(unlock, finishes(unlock) { repo.unlockWithPassword(password.toCharArray()) })

        // Every call that is refused once a save has failed and its undo could not be
        // confirmed: all but the two reads, which are not refused then, and the switch-off of
        // biometric unlock, which saves to the DataStore alone.
        val reads = setOf(EntryPoint.READ_OF_THE_STRENGTH, EntryPoint.READ_OF_THE_SECRET_KEY_STATE)
        val switchOff = EntryPoint.BIOMETRIC_SWITCH_OFF
        newVault()
        failClosed()
        for (entryPoint in EntryPoint.ofTheRepository - reads - switchOff) {
            assertFailsAndGivesTheLockBack("${entryPoint.label}, refused") { entryPoint.perform() }
        }
        val switchOffWhileFailedClosed = "${switchOff.label}, once a save and its undo have failed"
        assertRan(switchOffWhileFailedClosed, switchOff, finishes(switchOffWhileFailedClosed) { switchOff.perform() })
        assertFalse("$switchOffWhileFailedClosed: the lock must be free", guard.mutex.isLocked)

        // The two reads fail on what they read: an encryption strength that they do not know,
        // and a Secret Key state of the wrong type, which the getter of the store throws on.
        newVault()
        assertTrue(prefs.edit().putInt(SP_KDF_VERSION, UNKNOWN_KDF_VERSION).commit())
        assertTrue(prefs.edit().putString(SP_SECRET_KEY_ENABLED, "not a boolean").commit())
        val failingReads = listOf<Pair<String, suspend () -> Any>>(
            "read of an unknown encryption strength" to { repo.activeKdfParams() },
            "read of a Secret Key state of the wrong type" to { repo.isSecretKeyEnabled() },
        )
        for ((what, read) in failingReads) {
            val result = finishes(what) { runCatching { read() } }
            assertTrue("The $what must fail, got $result", result.isFailure)
            assertFalse("The $what: the lock must be free", guard.mutex.isLocked)
        }
    }

    // -- Cold start -------------------------------------------------------------

    /**
     * A start that finds an interrupted change rolls it back under the lock, and a user's
     * unlock takes the same lock. Whichever of the two has the lock, the other waits for it,
     * and both finish.
     *
     * Recovery first is a real start. Its recovery is held inside the lock, in the save that
     * removes the staged keys, and the unlock arrives.
     *
     * For the unlock first, the unlock is held inside the lock, in its key derivation, and
     * recovery arrives. A real start cannot be made to do that: its recovery and every unlock
     * wait for the same start-up work, and which of them then reaches the lock first is up to
     * the scheduler. So here the test makes the one call that the start-up coroutine makes,
     * [KdfMigrator.resumeIfPending] on the repository's migrator, with what an interrupted
     * change leaves staged in the store.
     */
    @Test fun coldStartResumeAndUnlock_bothFinish() {
        // Recovery first.
        newVault()
        var vault = prefs.onDisk()
        stageInterruptedChanges()
        prefs.restart()
        val recoveryAtItsSave = Gate("the save of the recovery of a start")
        prefs.registerOnSharedPreferenceChangeListener { _, key ->
            if (key in PENDING_AUTH_KEYS) recoveryAtItsSave.pass()
        }
        recoveryAtItsSave.holdNext()
        startProcess(waitForStartUp = false)
        recoveryAtItsSave.awaitHeld()
        val unlock = try {
            val before = workDone()
            startUndispatched { repo.unlockWithPassword(password.toCharArray()) }.also {
                assertFalse("The unlock must wait for the recovery", it.isCompleted)
                assertEquals("The unlock must not have started", before, workDone())
                assertTrue("The recovery must hold the auth lock", guard.mutex.isLocked)
            }
        } finally {
            recoveryAtItsSave.release()
        }
        assertSuccess("unlock after the recovery", resultsOf("the unlock after the recovery", unlock).single())
        awaitStartUp()
        assertTheVaultIsOpenAndNothingStaysStaged("recovery, then unlock", vault)

        // The unlock first.
        newVault()
        vault = prefs.onDisk()
        stageInterruptedChanges()
        // The start of this process has swept already, with nothing staged.
        skWrapper.keystoreCalls.clear()
        crypto.derivationGate.holdNext()
        val heldUnlock = callers.async { repo.unlockWithPassword(password.toCharArray()) }
        crypto.derivationGate.awaitHeld()
        val recovery = try {
            val before = workDone()
            startUndispatched { migrator.resumeIfPending() }.also {
                assertFalse("The recovery must wait for the unlock", it.isCompleted)
                assertEquals("The recovery must not have started", before, workDone())
                assertTrue("The unlock must hold the auth lock", guard.mutex.isLocked)
            }
        } finally {
            crypto.derivationGate.release()
        }
        assertSuccess("unlock before the recovery", resultsOf("the unlock before the recovery", heldUnlock).single())
        assertEquals(
            "The recovery must have found the staged keys",
            true,
            resultsOf("the recovery after the unlock", recovery).single(),
        )
        assertTheVaultIsOpenAndNothingStaysStaged("unlock, then recovery", vault)
    }

    @Test fun every_entry_point_of_the_repository_waits_for_the_start_up_work_before_it_takes_the_lock() {
        // The start-up work takes no lock. Nothing runs beside it only because every function
        // that takes the lock waits for that work first, and takes the lock afterwards.
        for (entryPoint in EntryPoint.ofTheRepository) {
            newVault()
            // The next start, held at the first thing its start-up work does: a read of the
            // DataStore.
            dataStoreReads.holdNext()
            restart(waitForStartUp = false)
            dataStoreReads.awaitHeld()
            val call = try {
                val before = workDone()
                startUndispatched { entryPoint.perform() }.also {
                    assertFalse("${entryPoint.label}: must wait for the start-up work", it.isCompleted)
                    assertEquals("${entryPoint.label}: must not have started", before, workDone())
                    assertFalse(
                        "${entryPoint.label}: must not take the auth lock before the start-up work is done",
                        guard.mutex.isLocked,
                    )
                }
            } finally {
                dataStoreReads.release()
            }
            val afterStartUp = "${entryPoint.label} after the start-up work"
            val result = resultsOf(afterStartUp, call).single()
            val textWhileLocked = entryPoint.textWhileLocked
            if (textWhileLocked == null) {
                assertRan(afterStartUp, entryPoint, result)
            } else {
                // A new process starts with the vault locked, and nothing here opens it: the
                // call runs once the start-up work is done, and fails on the locked vault.
                assertEquals(
                    "$afterStartUp: fails on the locked vault",
                    textWhileLocked,
                    (result as? AppResult.Error)?.message,
                )
            }
            awaitStartUp()
        }
    }

    // -- Mutual exclusion -------------------------------------------------------

    @Test fun an_entry_point_that_need_not_wait_for_the_lock_does_its_auth_store_work_without_suspending() {
        // The tests below read "none of its work shows when its undispatched start returns" as
        // "it waits for the lock". That is sound only if, with the lock free, the work of each
        // entry point does show by then: it must have finished, or have reached the DataStore
        // save or read that follows its work on the auth store.
        for (entryPoint in EntryPoint.entries) {
            newVaultFor(entryPoint)
            val before = workDone()

            val call = startUndispatched { entryPoint.perform() }

            assertTrue(
                "${entryPoint.label}: must have finished when its start returns",
                call.isCompleted || entryPoint.goesOnToTheDataStore || entryPoint.readsTheDataStoreAfterwards,
            )
            val after = workDone()
            assertNotEquals("${entryPoint.label}: its work must show in what the doubles recorded", before, after)
            if (entryPoint.goesOnToTheDataStore) {
                assertTrue(
                    "${entryPoint.label}: must have reached its save to the DataStore",
                    after.dataStoreSaves > before.dataStoreSaves,
                )
            }
            assertRan(entryPoint.label, entryPoint, resultsOf(entryPoint.label, call).single())
        }
    }

    @Test fun every_entry_point_waits_while_an_unlock_is_held_in_its_key_derivation() {
        for (second in EntryPoint.entries) {
            newVault()
            assertTheSecondWaitsUntilTheFirstHasFinished(EntryPoint.PASSWORD_UNLOCK, second)
        }
    }

    @Test fun every_entry_point_that_derives_a_key_keeps_the_others_out_while_it_is_held_in_that_derivation() {
        // The others here: an unlock of the repository, and the recovery of the migrator. The
        // unlock uses the password that opens the vault once the first has finished, so it
        // succeeds only if it runs after a sign-up or a password change.
        for (first in EntryPoint.entries.filter { it.derivesAKey }) {
            for (second in listOf(EntryPoint.PASSWORD_UNLOCK, EntryPoint.RECOVERY)) {
                if (first in EntryPoint.signUps) newPhone() else newVaultFor(first)
                assertTheSecondWaitsUntilTheFirstHasFinished(
                    first = first,
                    second = second,
                    passwordOfTheSecond = if (first == EntryPoint.PASSWORD_CHANGE) newPassword else password,
                )
            }
        }
    }

    @Test fun a_strength_change_and_an_unlock_never_overlap_in_either_order() {
        // A password unlock of a vault that has no password copy yet has a save of its own to
        // make: it seals one. That save must not land between the two saves of a strength
        // change, and the saves of a strength change must not land around it. So the first of
        // the two is held twice, each time on a new such vault: in its key derivation, where
        // it has taken the lock, and in its last save, where it must still have it. Held
        // either way, the second must wait with none of its work done, and both must finish
        // once the first is let go.
        val lastSaveOf = mapOf(
            EntryPoint.PASSWORD_UNLOCK to SP_VK_PW_COPY,
            // Of the two saves of a strength change, only the second saves the strength.
            EntryPoint.STRENGTH_CHANGE to SP_KDF_VERSION,
        )
        val orders = listOf(
            EntryPoint.STRENGTH_CHANGE to EntryPoint.PASSWORD_UNLOCK,
            EntryPoint.PASSWORD_UNLOCK to EntryPoint.STRENGTH_CHANGE,
        )
        for ((first, second) in orders) {
            newVault()
            removeThePasswordCopy()
            assertTheSecondWaitsUntilTheFirstHasFinished(first, second)
            assertBothHaveDoneTheirWork("${first.label}, held in its key derivation, then ${second.label}")

            newVault()
            removeThePasswordCopy()
            val atItsLastSave = Gate("the last save of the ${first.label}")
            prefs.registerOnSharedPreferenceChangeListener { _, key ->
                if (key == lastSaveOf.getValue(first)) atItsLastSave.pass()
            }
            assertTheSecondWaitsUntilTheFirstHasFinished(first, second, holdAt = atItsLastSave)
            assertBothHaveDoneTheirWork("${first.label}, held in its last save, then ${second.label}")
        }
    }

    @Test fun an_entry_point_that_goes_on_to_the_data_store_holds_the_lock_until_that_save_is_done() {
        // A password change moves the vault version, and a reset and a clear of everything
        // clear the DataStore and lock the vault, after their work on the auth store. A switch-on
        // of biometric unlock saves its setting after its work on the auth store, and a
        // switch-off saves it with no such work. Each is held at its DataStore save.
        for (first in EntryPoint.entries.filter { it.goesOnToTheDataStore }) {
            newVaultFor(first)
            dataStoreSaves.holdNext()
            val firstCall = callers.async { first.perform() }
            dataStoreSaves.awaitHeld()
            val read = try {
                val before = workDone()
                startUndispatched { repo.isSecretKeyEnabled() }.also {
                    assertFalse("${first.label}: a read must wait until it has finished", it.isCompleted)
                    assertEquals("${first.label}: the read must not have started", before, workDone())
                    assertTrue("${first.label}: must hold the auth lock", guard.mutex.isLocked)
                }
            } finally {
                dataStoreSaves.release()
            }
            assertRan(first.label, first, resultsOf(first.label, firstCall).single())
            assertEquals(
                "${first.label}: the vault has no Secret Key",
                false,
                resultsOf("the read after the ${first.label}", read).single(),
            )
            assertFalse("${first.label}: the lock must be free again", guard.mutex.isLocked)
        }
    }

    @Test fun twoSeals_racing_oneKeyCreated() {
        // A sign-up seals the new vault key with a Keystore key that it gets or creates: it
        // looks for a key under the alias, and generates one when it finds none. Two sign-ups
        // that both found none would both generate, and the key that is generated second
        // takes the place of the first, so whatever the first one sealed never opens again.
        // Here the first sign-up is held after it found no key and before it generates one.
        for (signUp in EntryPoint.signUps) {
            for (alias in listOf(KEYSTORE_ALIAS_V2, KEYSTORE_ALIAS_V1)) {
                val what = "${signUp.label}, twice, on the key under $alias"
                newPhone()
                // A phone that cannot make the upgraded key seals with the legacy key.
                crypto.failUpgradedKey = alias == KEYSTORE_ALIAS_V1

                crypto.keyGenerationGate.holdNext()
                val first = callers.async { signUp.perform() }
                crypto.keyGenerationGate.awaitHeld()
                val second = try {
                    startUndispatched { signUp.perform() }.also {
                        assertFalse("$what: the second sign-up must wait for the first", it.isCompleted)
                        assertEquals("$what: no Keystore key may exist yet", emptyList<String>(), crypto.keysCreated)
                    }
                } finally {
                    crypto.keyGenerationGate.release()
                }
                resultsOf(what, first, second).forEach { assertRan(what, signUp, it) }

                assertEquals("$what: exactly one Keystore key must be created", listOf(alias), crypto.keysCreated)
                val vaultKey = keyHolder.requireKey().encoded
                assertArrayEquals(
                    "$what: the stored vault key must open with that Keystore key",
                    vaultKey,
                    storedVaultKeyOpenedWithTheKeyUnder(alias),
                )
                assertSuccess("$what: lock", finishes("lock") { repo.lock() })
                assertSuccess("$what: unlock", finishes("unlock") { repo.unlockWithPassword(password.toCharArray()) })
                assertArrayEquals(
                    "$what: the stored vault must open to its key",
                    vaultKey,
                    keyHolder.requireKey().encoded,
                )
                assertEquals("$what: still one Keystore key", listOf(alias), crypto.keysCreated)
            }
        }
    }

    // -- Sync -------------------------------------------------------------------

    @Test fun the_sync_of_an_unlock_starts_only_after_the_auth_lock_was_given_back() {
        for (signUp in listOf(EntryPoint.SIGN_UP, EntryPoint.SIGN_UP_WITH_SECRET_KEY)) {
            val what = "vault of the ${signUp.label}"
            newPhone()
            assertRan(what, signUp, finishes(signUp.label) { signUp.perform() })
            assertSuccess("$what: lock", finishes("lock") { repo.lock() })
            val secretKeyReadsUnderTheAuthLock = CopyOnWriteArrayList<Boolean>()
            skWrapper.onUnwrap = { secretKeyReadsUnderTheAuthLock += guard.mutex.isLocked }

            assertSuccess("$what: unlock", finishes("unlock") { repo.unlockWithPassword(password.toCharArray()) })

            val started = sync.calls.single()
            assertFalse("$what: the sync must not start while the unlock holds the auth lock", started.underTheAuthLock)
            assertEquals("$what: the sync must get the real password", password, started.password)
            val withSecretKey = signUp == EntryPoint.SIGN_UP_WITH_SECRET_KEY
            assertArrayEquals(
                "$what: the sync must get the Secret Key of the vault, if it has one",
                secretKey.takeIf { withSecretKey },
                started.secretKey,
            )
            // What the sync is handed was read while the unlock still had the lock: its one
            // read of the Secret Key, for the password check, the open vault and the sync.
            assertEquals(
                "$what: every read of the Secret Key must be made under the auth lock",
                if (withSecretKey) listOf(true) else emptyList(),
                secretKeyReadsUnderTheAuthLock,
            )
            assertFalse("$what: the lock must be free", guard.mutex.isLocked)
        }
    }

    @Test fun no_sync_starts_when_a_save_fails_between_the_unlock_and_its_sync() {
        newPhone()
        val signUp = EntryPoint.SIGN_UP_WITH_SECRET_KEY
        assertRan("sign-up", signUp, finishes("sign-up") { signUp.perform() })
        assertSuccess("lock", finishes("lock") { repo.lock() })
        val readsBefore = skWrapper.unwrapped.size
        // A password unlock reads under the lock whether a save has failed, takes what its sync
        // needs and gives the lock back. Then it reads that again, where the sync would start.
        // Here a save of the next caller of the auth lock fails between the two. That caller is
        // started on Dispatchers.Unconfined while the unlock is held in its key derivation, so
        // it waits for the lock; the unlock's release of the lock then resumes it on the
        // unlock's own thread, before the unlock goes on to its sync.
        crypto.derivationGate.holdNext()
        val unlock = callers.async { repo.unlockWithPassword(password.toCharArray()) }
        crypto.derivationGate.awaitHeld()
        val nextCaller = try {
            newScope(Dispatchers.Unconfined).async {
                guard.mutex.withLock {
                    val vaultOpen = keyHolder.isUnlocked()
                    latch()
                    vaultOpen
                }
            }.also { assertFalse("The next caller must wait for the lock", it.isCompleted) }
        } finally {
            crypto.derivationGate.release()
        }
        assertSuccess("unlock", resultsOf("the unlock", unlock).single())

        assertEquals(
            "The save must fail once the unlock has opened the vault and given the lock back",
            true,
            resultsOf("the next caller of the lock", nextCaller).single(),
        )
        assertTrue("The save must have failed during the unlock", guard.latched)
        assertEquals("The unlock must read the Secret Key once", readsBefore + 1, skWrapper.unwrapped.size)
        assertTrue("The unlock must still open the vault", keyHolder.isUnlocked())
        assertEquals("No sync may start once a save has failed", 0, sync.calls.size)
        // The copies of the password and the Secret Key that the unlock took for its sync reach
        // no double: startSync zeroes them when it finds the guard latched, which only a reading
        // of that code shows.
        assertTrue(
            "The Secret Key that the unlock read must be zeroed",
            skWrapper.unwrapped.all { copy -> copy.all { it == 0.toByte() } },
        )
    }

    // -- Cancellation -----------------------------------------------------------

    @Test fun an_entry_point_cancelled_while_it_waits_for_the_lock_never_runs_and_leaves_the_lock_free() {
        for (entryPoint in EntryPoint.entries) {
            val what = "${entryPoint.label}, cancelled"
            newVaultFor(entryPoint)
            val memory = prefs.all
            val disk = prefs.onDisk()

            // A password check changes nothing, so whatever changes is the work of the
            // cancelled one.
            crypto.derivationGate.holdNext()
            val check = callers.async { repo.verifyMasterPassword(password.toCharArray()) }
            crypto.derivationGate.awaitHeld()
            val before = workDone()
            val cancelled = try {
                startUndispatched { entryPoint.perform() }.also {
                    assertFalse("$what: must wait for the password check", it.isCompleted)
                    // Cancelled while it waits: the check is still held in its derivation.
                    it.cancel()
                }
            } finally {
                crypto.derivationGate.release()
            }
            finishes("$what: its end") { cancelled.join() }
            assertSuccess("$what: the password check", resultsOf("$what: the password check", check).single())

            assertTrue("$what: must end as cancelled", cancelled.isCancelled)
            assertEquals("$what: must not have started", before, workDone())
            assertEquals("$what: the store must stay as it was in memory", memory, prefs.all)
            assertEquals("$what: the store must stay as it was on disk", disk, prefs.onDisk())
            assertFalse("$what: the guard must not latch", guard.latched)
            assertFalse("$what: the lock must be free", guard.mutex.isLocked)

            // And it is: the same entry point, called again, gets the lock and runs.
            val again = "$what, then called again"
            assertRan(again, entryPoint, finishes(again) { entryPoint.perform() })
        }
    }

    // -- Helpers ----------------------------------------------------------------

    /**
     * Holds [first] at [holdAt], a place where it has the lock: by default inside its first
     * key derivation. Then starts [second], which must be waiting with none of its work done,
     * and both must finish once the first is let go.
     */
    private fun assertTheSecondWaitsUntilTheFirstHasFinished(
        first: EntryPoint,
        second: EntryPoint,
        passwordOfTheSecond: String = password,
        holdAt: Gate = crypto.derivationGate,
    ) {
        val what = "${first.label}, then ${second.label}"

        holdAt.holdNext()
        val firstCall = callers.async { first.perform() }
        holdAt.awaitHeld()
        val secondCall = try {
            val before = workDone()
            startUndispatched { second.perform(passwordOfTheSecond) }.also {
                assertFalse("$what: the second must wait for the first", it.isCompleted)
                assertEquals("$what: the second must not have started", before, workDone())
                assertTrue("$what: the first must hold the auth lock", guard.mutex.isLocked)
            }
        } finally {
            holdAt.release()
        }
        val (firstResult, secondResult) = resultsOf(what, firstCall, secondCall)

        assertRan(what, first, firstResult)
        assertRan(what, second, secondResult)
        assertFalse("$what: the guard must not latch", guard.latched)
        assertFalse("$what: the lock must be free again", guard.mutex.isLocked)
        assertEquals("$what: memory and disk must agree", prefs.all, prefs.onDisk())
    }

    /**
     * After a strength change and a password unlock of a vault without a password copy have
     * both finished: the new strength is saved, the vault has a password copy, and nothing
     * stays staged.
     */
    private fun assertBothHaveDoneTheirWork(what: String) {
        assertEquals("$what: the new strength", KDF_V3_CUSTOM, prefs.onDisk()[SP_KDF_VERSION])
        assertTrue("$what: the vault must have a password copy", prefs.onDisk().containsKey(SP_VK_PW_COPY))
        assertEquals("$what: nothing may stay staged", emptySet<String>(), prefs.onDisk().keys intersect PENDING_AUTH_KEYS)
    }

    /** [call] must report an error, which is returned, and must leave the auth lock free. */
    private fun assertFailsAndGivesTheLockBack(what: String, call: suspend () -> Any): AppResult.Error {
        val result = finishes(what, call)
        assertTrue("$what: must fail, got $result", result is AppResult.Error)
        assertFalse("$what: the lock must be free", guard.mutex.isLocked)
        return result as AppResult.Error
    }

    /** Calls this entry point, with [password] where it takes the master password. */
    private suspend fun EntryPoint.perform(password: String = this@AuthRepositoryImplLockTest.password): Any =
        when (this) {
            EntryPoint.SIGN_UP -> repo.setupMasterPassword(password.toCharArray())
            EntryPoint.SIGN_UP_WITH_SECRET_KEY ->
                repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf())
            EntryPoint.SIGN_UP_OPTING_OUT -> repo.setupMasterPasswordOptingOutOfSecretKey(password.toCharArray())
            EntryPoint.SIGN_UP_FROM_BACKUP ->
                repo.setupWithSecretKeyFromBackup(password.toCharArray(), secretKey.copyOf())
            EntryPoint.PASSWORD_UNLOCK -> repo.unlockWithPassword(password.toCharArray())
            EntryPoint.PIN_UNLOCK -> repo.unlockWithPin(pin.toCharArray())
            EntryPoint.BIOMETRIC_UNLOCK -> repo.unlockWithBiometric()
            EntryPoint.PIN_CHECK -> repo.verifyPin(pin.toCharArray())
            EntryPoint.PASSWORD_CHECK -> repo.verifyMasterPassword(password.toCharArray())
            EntryPoint.PIN_SETUP -> repo.setupPin(newPin.toCharArray())
            EntryPoint.BIOMETRIC_SWITCH_ON -> repo.enableBiometricUnlock(password.toCharArray())
            EntryPoint.BIOMETRIC_SWITCH_OFF -> repo.disableBiometricUnlock()
            EntryPoint.PASSWORD_CHANGE -> repo.changePassword(password.toCharArray(), newPassword.toCharArray())
            EntryPoint.PIN_REMOVAL -> repo.resetPin()
            EntryPoint.PIN_REMOVAL_WITH_THE_PASSWORD -> repo.removePinWithPassword(password.toCharArray())
            EntryPoint.RESET -> repo.resetVault()
            EntryPoint.CLEAR_OF_EVERYTHING -> repo.clearAll()
            EntryPoint.READ_OF_THE_STRENGTH -> repo.activeKdfParams()
            EntryPoint.READ_OF_THE_SECRET_KEY_STATE -> repo.isSecretKeyEnabled()
            EntryPoint.STRENGTH_CHANGE -> migrator.migrateTo(customParams, KdfPreset.CUSTOM, password.toCharArray())
            EntryPoint.SECRET_KEY_CHANGE ->
                migrator.runSecretKeyTransition(password.toCharArray(), SecretKeyTransition.Enable(secretKey.copyOf()))
            EntryPoint.RECOVERY -> migrator.resumeIfPending()
        }

    /**
     * What [entryPoint] returned shows that it ran: a call that reports an [AppResult] must
     * have succeeded, and recovery must have found nothing staged. The two reads only return.
     */
    private fun assertRan(what: String, entryPoint: EntryPoint, result: Any) {
        when (entryPoint) {
            EntryPoint.RECOVERY -> assertEquals("$what: what the ${entryPoint.label} found staged", false, result)
            EntryPoint.READ_OF_THE_STRENGTH -> assertTrue("$what: got $result", result is KdfParams)
            EntryPoint.READ_OF_THE_SECRET_KEY_STATE -> assertTrue("$what: got $result", result is Boolean)
            else ->
                assertTrue("$what: the ${entryPoint.label} must succeed, got $result", result is AppResult.Success<*>)
        }
    }

    /** Each Flow observer of the repository, by the name of its function, as a read of its first value. */
    private fun observers(): List<Pair<String, suspend () -> Any?>> = listOf(
        "isSetupComplete" to { repo.isSetupComplete().first() },
        "isUnlocked" to { repo.isUnlocked().first() },
        "isPinSetup" to { repo.isPinSetup().first() },
        "observeActiveKdfPreset" to { repo.observeActiveKdfPreset().first() },
        "observeActiveKdfCustomParams" to { repo.observeActiveKdfCustomParams().first() },
        "observeIsSecretKeyEnabled" to { repo.observeIsSecretKeyEnabled().first() },
        "observeSecretKeyOptedOut" to { repo.observeSecretKeyOptedOut().first() },
        "needsPasswordCopy" to { repo.needsPasswordCopy().first() },
    )

    /**
     * Calls functions of the repository, each under the deadlock guard and as [callUnderWay],
     * and keeps the names of those it called in [made].
     */
    private inner class Calls(private val vault: String) {
        val made = HashSet<String>()

        fun <T> returns(function: String, call: suspend () -> T): T {
            made += function
            callUnderWay = "$vault: $function"
            try {
                return finishes("$vault: $function", call)
            } finally {
                callUnderWay = null
            }
        }

        fun succeeds(function: String, call: suspend () -> AppResult<*>) {
            assertSuccess("$vault: $function", returns(function, call))
        }
    }

    /** A new phone with a locked [vault] that has a PIN, made through the repository. */
    private fun Calls.makeTheVault(vault: Vault) {
        newPhone()
        when (vault) {
            Vault.PASSWORD_ONLY, Vault.WITH_AN_INTERRUPTED_CHANGE ->
                succeeds("setupMasterPassword") { repo.setupMasterPassword(password.toCharArray()) }
            Vault.WITH_A_SECRET_KEY -> succeeds("setupMasterPasswordWithSecretKey") {
                repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf())
            }
            Vault.OPTED_OUT -> succeeds("setupMasterPasswordOptingOutOfSecretKey") {
                repo.setupMasterPasswordOptingOutOfSecretKey(password.toCharArray())
            }
            Vault.FROM_A_BACKUP -> succeeds("setupWithSecretKeyFromBackup") {
                repo.setupWithSecretKeyFromBackup(password.toCharArray(), secretKey.copyOf())
            }
            Vault.FROM_AN_OLDER_VERSION, Vault.ON_THE_LEGACY_KEY -> {
                crypto.failUpgradedKey = true
                succeeds("setupMasterPassword") { repo.setupMasterPassword(password.toCharArray()) }
                crypto.failUpgradedKey = false
            }
        }
        succeeds("setupPin") { repo.setupPin(pin.toCharArray()) }
        succeeds("lock") { repo.lock() }
        when (vault) {
            Vault.FROM_AN_OLDER_VERSION -> {
                storeAsAnOlderVersionLeftIt()
                restart()
                assertFalse("${vault.label}: the start must have removed the vault salt", prefs.contains(SP_SALT))
            }
            Vault.WITH_AN_INTERRUPTED_CHANGE -> {
                stageInterruptedChanges()
                // Not waited for: the recovery of this start runs beside the first calls.
                restart(waitForStartUp = false)
            }
            Vault.ON_THE_LEGACY_KEY -> bootStamp.stamp = "8:1000" // the phone restarted
            else -> Unit
        }
    }

    /**
     * Calls every function of [AuthRepository] on the locked [vault], in an order in which each
     * one has its work to do and must succeed.
     */
    private fun Calls.callEveryFunction(vault: Vault) {
        assertEquals(true, returns("isSetupComplete") { repo.isSetupComplete().first() })
        assertEquals(false, returns("isUnlocked") { repo.isUnlocked().first() })
        assertEquals(true, returns("isPinSetup") { repo.isPinSetup().first() })
        assertEquals(KdfPreset.STANDARD, returns("observeActiveKdfPreset") { repo.observeActiveKdfPreset().first() })
        assertEquals(null, returns("observeActiveKdfCustomParams") { repo.observeActiveKdfCustomParams().first() })
        assertEquals(
            vault.hasASecretKey,
            returns("observeIsSecretKeyEnabled") { repo.observeIsSecretKeyEnabled().first() },
        )
        assertEquals(
            vault == Vault.OPTED_OUT,
            returns("observeSecretKeyOptedOut") { repo.observeSecretKeyOptedOut().first() },
        )
        // Every sign-up stores a password copy; beside the PBKDF2 check of the older version,
        // an unlock reads none.
        assertEquals(
            vault == Vault.FROM_AN_OLDER_VERSION,
            returns("needsPasswordCopy") { repo.needsPasswordCopy().first() },
        )

        succeeds("unlockWithPassword") { repo.unlockWithPassword(password.toCharArray()) }
        finishes("${vault.label}: the start-up work and its recovery") { joinStartUp() }
        assertEquals(
            "${vault.label}: nothing may stay staged",
            emptySet<String>(),
            prefs.onDisk().keys intersect PENDING_AUTH_KEYS,
        )
        succeeds("lock") { repo.lock() }
        succeeds("unlockWithPin") { repo.unlockWithPin(pin.toCharArray()) }
        succeeds("verifyPin") { repo.verifyPin(pin.toCharArray()) }
        succeeds("verifyMasterPassword") { repo.verifyMasterPassword(password.toCharArray()) }
        succeeds("lock") { repo.lock() }
        succeeds("unlockWithBiometric") { repo.unlockWithBiometric() }
        assertEquals(KdfPreset.STANDARD.toKdfParams(), returns("activeKdfParams") { repo.activeKdfParams() })
        assertEquals(vault.hasASecretKey, returns("isSecretKeyEnabled") { repo.isSecretKeyEnabled() })
        succeeds("setupPin") { repo.setupPin(newPin.toCharArray()) }
        succeeds("enableBiometricUnlock") { repo.enableBiometricUnlock(password.toCharArray()) }
        succeeds("disableBiometricUnlock") { repo.disableBiometricUnlock() }
        succeeds("changePassword") { repo.changePassword(password.toCharArray(), newPassword.toCharArray()) }
        succeeds("removePinWithPassword") { repo.removePinWithPassword(newPassword.toCharArray()) }
        succeeds("resetPin") { repo.resetPin() }
        succeeds("resetVault") { repo.resetVault() }

        // Each sign-up on the emptied phone, which is cleared again after it.
        for (signUp in EntryPoint.signUps) {
            assertRan("${vault.label}, emptied", signUp, returns(signUp.function) { signUp.perform() })
            succeeds("clearAll") { repo.clearAll() }
        }
    }

    /** A new phone with a locked password-only vault that has a PIN, and 1Key running on it. */
    private fun newVault() {
        newPhone()
        assertSuccess("sign-up", finishes("sign-up") { repo.setupMasterPassword(password.toCharArray()) })
        assertSuccess("PIN setup", finishes("PIN setup") { repo.setupPin(pin.toCharArray()) })
        assertSuccess("lock", finishes("lock") { repo.lock() })
    }

    /**
     * A vault as [newVault] makes it, opened with the password when [entryPoint] does its work
     * only on an open vault ([EntryPoint.textWhileLocked]).
     */
    private fun newVaultFor(entryPoint: EntryPoint) {
        newVault()
        if (entryPoint.textWhileLocked != null) {
            assertSuccess("unlock", finishes("unlock") { repo.unlockWithPassword(password.toCharArray()) })
        }
    }

    /** Removes the password copy and its boot stamp, as a vault made before the password copy has neither. */
    private fun removeThePasswordCopy() {
        assertTrue(prefs.edit().remove(SP_VK_PW_COPY).remove(SP_VK_PW_SINCE).commit())
    }

    /** A new phone, with nothing stored and an empty Keystore, and 1Key started on it. */
    private fun newPhone() {
        prefs = SimulatedDiskPrefs()
        crypto = TestCrypto()
        crypto.onKeyGenerated = { alias -> noteWork("a Keystore key created under $alias") }
        bootStamp = FakeBootStamp(context)
        // DataStore creates the file on first write, so it must not exist yet.
        val file = File(tempFolder.root, "auth_lock_test_${phones++}.preferences_pb")
        dataStoreReads = Gate("a read of the DataStore")
        dataStoreSaves = Gate("a save to the DataStore")
        dataStore = GatedDataStore(
            store = PreferenceDataStoreFactory.create(scope = newScope(Dispatchers.IO), produceFile = { file }),
            reads = dataStoreReads,
            saves = dataStoreSaves,
            onSave = {
                savesToTheDataStore.incrementAndGet()
                noteWork("a save to the DataStore")
            },
        )
        startProcess()
    }

    /** Restarts 1Key on the phone: memory is read again from the disk. */
    private fun restart(waitForStartUp: Boolean = true) {
        prefs.restart()
        startProcess(waitForStartUp = waitForStartUp)
    }

    /**
     * Starts a process on the phone as it is: a new guard, repository, migrator and in-memory
     * state. Waits for the repository's start-up work, and for the recovery that follows it,
     * unless [waitForStartUp] is false.
     */
    private fun startProcess(waitForStartUp: Boolean = true) {
        val processGuard = AuthStoreGuard(prefs)
        guard = processGuard
        prefs.registerOnSharedPreferenceChangeListener { _, key ->
            noteWork(if (key == null) "a clear of the auth store" else "a save of $key")
        }
        skWrapper = InMemorySkWrapper(prefs, guard)
        skWrapper.onKeystoreWork = { call -> noteWork("Secret Key alias: $call") }
        keyHolder = VaultKeyHolder()
        sync = RecordingSync(authLockHeld = { processGuard.mutex.isLocked })
        migrator = KdfMigrator(
            prefs, crypto, FixedCapacity(context), skWrapper, guard,
            vaultKeyCopiesOn(prefs, crypto), keyHolder, bootStamp,
        )
        appScope = newScope(Dispatchers.IO)
        repo = AuthRepositoryImpl(
            dataStore = dataStore,
            authPrefs = prefs,
            guard = guard,
            crypto = crypto,
            vaultKeyCopies = vaultKeyCopiesOn(prefs, crypto),
            bootStamp = bootStamp,
            keyHolder = keyHolder,
            vaultVersionTracker = VaultVersionTracker(dataStore),
            syncEngine = sync,
            kdfMigrator = migrator,
            secretKeyWrapper = skWrapper,
            secretKeyHolder = SecretKeyHolder(),
            appScope = appScope,
        )
        if (waitForStartUp) awaitStartUp()
    }

    /** Returns once the repository's start-up work and the recovery that follows it have finished. */
    private fun awaitStartUp() = finishes("the start-up work and its recovery") { joinStartUp() }

    private suspend fun joinStartUp() {
        appScope.coroutineContext.job.children.toList().forEach { it.join() }
    }

    /**
     * Runs [call] and returns what it returned. Fails the test when the call has not finished
     * within the deadlock guard, as a call that waits for a lock which it holds itself never
     * does: the wait is then cancelled, so the test fails and cannot hang the suite.
     */
    private fun <T> finishes(what: String, call: suspend () -> T): T = runBlocking {
        try {
            withTimeout(DEADLOCK_GUARD_MS) { call() }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError("$what did not finish: it may wait for a lock that it holds itself", e)
        }
    }

    /**
     * Starts [call] undispatched: it runs on this thread until it first suspends. So when this
     * returns, the call has finished, or it waits somewhere with all the work it does before
     * that wait already done.
     */
    private fun <T> startUndispatched(call: suspend () -> T): Deferred<T> =
        callers.async(start = CoroutineStart.UNDISPATCHED) { call() }

    /** What each of [calls] returned, once all of them have finished. [what] names them in a failure. */
    private fun <T> resultsOf(what: String, vararg calls: Deferred<T>): List<T> =
        finishes(what) { calls.map { it.await() } }

    /**
     * Called by the doubles at each step that an entry point must take under the auth lock: a
     * save to the auth store or to the DataStore, a Keystore key created, and a wrap, delete or
     * sweep of a Secret Key alias. While a call of [Calls] is under way, keeps [work] in
     * [workSeen], and also in [workOutsideTheLock] when the lock is free.
     */
    private fun noteWork(work: String) {
        val call = callUnderWay ?: return
        workSeen += "$call: $work"
        if (!guard.mutex.isLocked) workOutsideTheLock += "$call: $work"
    }

    private fun workDone() = WorkDone(
        reads = prefs.readCount,
        saves = prefs.commitCount,
        dataStoreSaves = savesToTheDataStore.get(),
        derivations = crypto.argon2idCalls.get() + crypto.pbkdf2Calls.get(),
        keystoreKeysCreated = crypto.keysCreated,
        secretKeyKeystoreCalls = skWrapper.keystoreCalls.toList(),
        secretKeyReads = skWrapper.unwrapped.size,
        syncs = sync.calls.size,
        vaultOpen = keyHolder.isUnlocked(),
    )

    /**
     * After a recovery and an unlock have both finished: the vault is open, the store holds
     * [vault] again, with no staged key left in memory or on disk, and the recovery made its
     * one sweep of the Secret Key aliases.
     */
    private fun assertTheVaultIsOpenAndNothingStaysStaged(what: String, vault: Map<String, Any>) {
        assertTrue("$what: the vault must be open", keyHolder.isUnlocked())
        assertEquals("$what: the store must hold the vault and no staged key", vault, prefs.all)
        assertEquals("$what: memory and disk must agree", vault, prefs.onDisk())
        // Robolectric has no AndroidKeyStore, so the record notes that the sweep reached the
        // Keystore.
        assertEquals(
            "$what: the recovery must have swept once, keeping no alias",
            listOf(KeystoreCall("sweepOrphanAliases([0])", reachedKeystore = true, whileLatched = false)),
            skWrapper.keystoreCalls,
        )
        assertFalse("$what: the guard must not latch", guard.latched)
        assertFalse("$what: the lock must be free", guard.mutex.isLocked)
    }

    /** Leaves in the store what a strength change and a Secret Key change stage, as a process that died would. */
    private fun stageInterruptedChanges() {
        assertTrue(
            "The staged keys must reach the disk",
            prefs.edit()
                .putInt(SP_KDF_PENDING_VERSION, KDF_V3_CUSTOM)
                .putInt(SP_KDF_PENDING_CUSTOM_M, 96)
                .putInt(SP_KDF_PENDING_CUSTOM_T, 3)
                .putString(SP_KDF_PENDING_VERIFIER, "staged-verifier")
                .putString(SP_KDF_PENDING_DIGEST, "staged-digest")
                .putLong(SP_KDF_PENDING_STARTED_AT, System.currentTimeMillis())
                .putString(SP_KDF_PENDING_VK_PW_COPY, "staged-password-copy")
                .putString(SP_SK_PENDING_VERIFIER, "staged-sk-verifier")
                .putString(SP_SK_PENDING_DIGEST, "staged-sk-digest")
                .putLong(SP_SK_PENDING_STARTED_AT, System.currentTimeMillis())
                .putInt(SP_SK_PENDING_TRANSITION_TYPE, 0)
                .putBoolean(SP_SK_PENDING_ENABLED, true)
                .putString(SP_SK_PENDING_VK_PW_COPY, "staged-sk-password-copy")
                .putString(SP_SK_PENDING_WRAPPED, "staged-wrapped-key")
                .putInt(SP_SK_PENDING_ALIAS_VERSION, 1)
                .commit(),
        )
        assertEquals(
            "Every staged key must be in place",
            PENDING_AUTH_KEYS,
            prefs.onDisk().keys intersect PENDING_AUTH_KEYS,
        )
    }

    /**
     * Rewrites the store of a vault that today's sign-up left on the legacy key into what an
     * older version left: the password check and the PIN check made with PBKDF2, nothing under
     * kdf_version, pin_kdf_version or ks_upgraded, and the vault salt that such a version kept.
     */
    private fun storeAsAnOlderVersionLeftIt() {
        val passwordSalt = crypto.generateSalt()
        val passwordCheck =
            crypto.encryptString("VALID", crypto.deriveKeyFromPassword(password.toCharArray(), passwordSalt))
        val pinSalt = crypto.generateSalt()
        val pinCheck = crypto.encryptString("PIN_VALID", crypto.deriveKeyFromPassword(pin.toCharArray(), pinSalt))
        assertTrue(
            "The older vault's store must reach the disk",
            prefs.edit()
                .putString(SP_SALT, base64(crypto.generateSalt()))
                .putString(SP_PASSWORD_VERIFIER, base64(passwordSalt, passwordCheck.ciphertext, passwordCheck.iv))
                .remove(SP_KDF_VERSION)
                .putString(SP_PIN_SALT, base64(pinSalt))
                .putString(SP_PIN_HASH, base64(pinCheck.ciphertext, pinCheck.iv))
                .remove(SP_PIN_KDF_VERSION)
                .remove(SP_KEYSTORE_UPGRADED)
                .commit(),
        )
    }

    /** Each part in Base64, joined with ":" as the store keeps a password or PIN check. */
    private fun base64(vararg parts: ByteArray): String =
        parts.joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }

    /**
     * The vault key that the store holds, opened with the Keystore key under [alias]. Fails
     * when the store says that another Keystore key sealed it.
     */
    private fun storedVaultKeyOpenedWithTheKeyUnder(alias: String): ByteArray {
        val upgraded = alias == KEYSTORE_ALIAS_V2
        val stored = prefs.onDisk()
        assertEquals("Which Keystore key the store names", upgraded, stored[SP_KEYSTORE_UPGRADED])
        val sealed = EncryptedData(
            Base64.decode(stored[if (upgraded) SP_WRAPPED_KEY_CT_V2 else SP_WRAPPED_KEY_CT] as String, Base64.NO_WRAP),
            Base64.decode(stored[if (upgraded) SP_WRAPPED_KEY_IV_V2 else SP_WRAPPED_KEY_IV] as String, Base64.NO_WRAP),
        )
        val keystoreKey = checkNotNull(crypto.keyUnder(alias)) { "No key under $alias" }
        return crypto.unwrapKey(sealed, keystoreKey).encoded
    }

    /** Fails one save, as a failed save of the kit time would; [guard] then latches. */
    private fun latch() {
        prefs.failNextCommit()
        assertFalse(guard.commit(AuthChanges().putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, 1L)))
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
    }

    /** Fails one save and its undo as well, so [guard] fails closed. */
    private fun failClosed() {
        prefs.failNextCommit()
        prefs.throwOnNextCommit(IllegalStateException("simulated write error"))
        assertFalse(guard.commit(AuthChanges().putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, 1L)))
        assertTrue(guard.failedClosed)
    }

    /** The public functions that [type] declares, by name. */
    private fun functionsOf(type: Class<*>): Set<String> = type.declaredMethods
        .filter { Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
        .map { it.name }
        .toSet()

    /** The public suspend functions that [type] declares, by name. */
    private fun suspendFunctionsOf(type: Class<*>): Set<String> = type.declaredMethods
        .filter { Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
        .filter { it.parameterTypes.lastOrNull() == Continuation::class.java }
        .map { it.name }
        .toSet()

    private fun assertSuccess(what: String, result: AppResult<*>) {
        assertTrue("$what: expected success, got $result", result is AppResult.Success)
    }

    private fun newScope(dispatcher: CoroutineDispatcher) =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    /** One sync the repository asked for: what it handed over, and whether the auth lock was held then. */
    private class SyncCall(val password: String, val secretKey: ByteArray?, val underTheAuthLock: Boolean)

    /**
     * Records each sync it is asked to start, and whether the auth lock is held at that moment.
     * Then it consumes both buffers, as the real engine does.
     */
    private class RecordingSync(private val authLockHeld: () -> Boolean) : SyncEngine {
        val calls: MutableList<SyncCall> = CopyOnWriteArrayList()

        override val state: StateFlow<SyncState> = MutableStateFlow(SyncState.Idle)

        override fun maybeTriggerSync(password: CharArray, secretKey: ByteArray?) {
            calls += SyncCall(String(password), secretKey?.copyOf(), authLockHeld())
            password.fill(' ')
            secretKey?.fill(0)
        }

        override fun dismissChip() = Unit
    }

    /**
     * The phone's DataStore, with a gate at each read and at each save. The repository's
     * start-up work begins with a read, so a test that arms [reads] holds that work before it
     * has done anything. A test that arms [saves] holds an entry point that goes on to the
     * DataStore after its work on the auth store. [onSave] runs at each save, before the gate.
     */
    private class GatedDataStore(
        private val store: DataStore<Preferences>,
        private val reads: Gate,
        private val saves: Gate,
        private val onSave: () -> Unit,
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow {
            reads.pass()
            emitAll(store.data)
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            onSave()
            saves.pass()
            return store.updateData(transform)
        }
    }

    private companion object {
        /** Only so that a deadlock fails the test and cannot hang the suite. */
        const val DEADLOCK_GUARD_MS = 30_000L

        /** A kdf_version that no version of 1Key has stored. */
        const val UNKNOWN_KDF_VERSION = 99
    }
}
