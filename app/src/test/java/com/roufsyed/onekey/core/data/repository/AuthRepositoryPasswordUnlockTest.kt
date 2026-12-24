package com.roufsyed.onekey.core.data.repository

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.isWrongCredential
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.security.AuthChanges
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.BrokenReason
import com.roufsyed.onekey.core.security.CopyOpen
import com.roufsyed.onekey.core.security.EncryptedData
import com.roufsyed.onekey.core.security.KDF_LEGACY_ARGON2ID
import com.roufsyed.onekey.core.security.KDF_LEGACY_PBKDF2
import com.roufsyed.onekey.core.security.KDF_V3_CUSTOM
import com.roufsyed.onekey.core.security.KDF_V3_HARDENED
import com.roufsyed.onekey.core.security.KDF_V3_MAXIMUM
import com.roufsyed.onekey.core.security.KDF_V3_STANDARD
import com.roufsyed.onekey.core.security.KDF_V3_STANDARD_PLUS
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V1
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V2
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.PasswordCopySpec
import com.roufsyed.onekey.core.security.QuickPair
import com.roufsyed.onekey.core.security.SP_KDF_CUSTOM_M
import com.roufsyed.onekey.core.security.SP_KDF_CUSTOM_T
import com.roufsyed.onekey.core.security.SP_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_KEYSTORE_UPGRADED
import com.roufsyed.onekey.core.security.SP_PASSWORD_VERIFIER
import com.roufsyed.onekey.core.security.SP_PIN_HASH
import com.roufsyed.onekey.core.security.SP_PIN_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_PIN_SALT
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_ENABLED
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_WRAPPED
import com.roufsyed.onekey.core.security.SP_SETUP_COMPLETE
import com.roufsyed.onekey.core.security.SP_SK_ACTIVE_ALIAS_VERSION
import com.roufsyed.onekey.core.security.SP_SK_LAST_KIT_DOWNLOAD_AT
import com.roufsyed.onekey.core.security.SP_VK_PW_COPY
import com.roufsyed.onekey.core.security.SP_VK_PW_SINCE
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_CT
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_CT_V2
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_IV
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_IV_V2
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyCopies
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.core.security.kdfParamsForStoredVersion
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.KeepingSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.ProviderException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * The master-password unlock with the two stored copies of the vault key: the password copy
 * (vk_pw_copy), which K from the master password, and from the Secret Key when the vault has
 * one, opens, and the quick copy, which a Keystore key opens. The unlock opens both only after
 * the password check has passed, and goes on with the key held when the vault is open already,
 * the key of the copies when they agree or only one opened, the quick copy's when they
 * disagree, and fails with the text it has always given when none opened. Then one guarded
 * save stores what an older or damaged vault lacks: the Argon2id check of a PBKDF2 vault with
 * its password copy, a password copy sealed again, a quick copy sealed again, or the move of the
 * quick copy off the legacy Keystore key. Or it removes the quick copy, while PIN and biometric
 * unlock are both off: only once the password copy is from an earlier boot and opened in that
 * unlock, and the quick copy opened to the same key or never opens again. That save never fails
 * the unlock, and no Keystore key is deleted unless the save that stopped using it reached
 * storage.
 *
 * Runs the real repository and the real [VaultKeyCopies] on [SimulatedDiskPrefs], which keeps
 * memory and disk apart and counts the saves, with [UnlockCrypto], a [TestCrypto] whose K
 * depends on the Argon2id parameters, for the Keystore keys and Argon2id, [InMemorySkWrapper]
 * for the Secret Key wrap, [FakeBootStamp] for the boot stamps and [KeepingSync] for the sync.
 * Robolectric has no AndroidKeyStore, so each Keystore delete fails with KeyStoreException once
 * [TestCrypto] has noted it, and the key stays. Each vault is stored the way the version of
 * 1Key that made it left it, and 1Key is then started on it. A restart of the phone is a higher
 * boot count and a clock that starts again, and it starts 1Key anew.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthRepositoryPasswordUnlockTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private val scopes = mutableListOf<CoroutineScope>()
    private var devices = 0

    // One device; newDevice() replaces them all.
    private lateinit var prefs: SimulatedDiskPrefs
    private lateinit var authPrefs: PinReadFailingPrefs
    private lateinit var crypto: UnlockCrypto
    private lateinit var dataStore: FlakyDataStore
    private lateinit var bootStamp: FakeBootStamp

    /** The Secret Key that the Keystore of the device keeps wrapped, across restarts; null when none. */
    private var keystoreSecretKey: ByteArray? = null

    /** Whether each process started from now on fails every read of the biometric setting after its start-up. */
    private var biometricReadsFail = false

    /** Whether the device has a secure lock screen. */
    private var secureLockScreen = true

    // One process on that device; startProcess() replaces them all.
    private lateinit var guard: AuthStoreGuard
    private lateinit var skWrapper: InMemorySkWrapper
    private lateinit var copies: VaultKeyCopies
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var skHolder: SecretKeyHolder
    private lateinit var sync: KeepingSync
    private lateinit var repo: AuthRepositoryImpl

    private val password = "correct horse battery"
    private val wrongPassword = "correct horse battery staple"
    private val pin = "123456"
    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 7 + 3).toByte() }

    /** Which pairs of the quick copy a stored vault has. */
    private enum class Quick(val label: String) {
        NONE("no quick copy"),
        V1("the quick copy on the legacy Keystore key"),
        V2("the quick copy on the upgraded Keystore key"),
        V2_WITH_STALE_V1("the quick copy on the upgraded Keystore key and the legacy pair beside it"),
    }

    /** The biometric setting, as the unlock reads it from the DataStore. */
    private enum class Biometric(val label: String) {
        ON("biometric on"),
        OFF("biometric off"),
        UNREADABLE("biometric setting unreadable"),
    }

    /**
     * A vault as a version of 1Key left it in the auth store.
     *
     * @property kdfVersion the stored kdf_version. [KDF_LEGACY_PBKDF2] is the PBKDF2 check of the
     *   oldest versions, which never comes with a Secret Key or a password copy;
     *   [KDF_V3_CUSTOM] comes with the custom values of [CUSTOM_PARAMS].
     * @property withPasswordCopy whether the vault has a password copy, with the boot stamp of
     *   the moment it is stored. Vaults made before the password copy have none.
     * @property withPin whether PIN unlock is on: the auth store holds a PIN check.
     */
    private data class Vault(
        val kdfVersion: Int = KDF_LEGACY_ARGON2ID,
        val withSecretKey: Boolean = false,
        val quick: Quick = Quick.V2,
        val withPasswordCopy: Boolean = true,
        val withPin: Boolean = false,
    ) {
        val label: String
            get() = "kdf_version $kdfVersion, " +
                (if (withSecretKey) "with a Secret Key, " else "without a Secret Key, ") +
                "${quick.label}, " +
                (if (withPasswordCopy) "with a password copy, " else "without a password copy, ") +
                (if (withPin) "PIN on" else "PIN off")
    }

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        runBlocking { newDevice() }
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    // -- An older vault gets its password copy -------------------------------------

    @Test fun legacy_firstUnlock_addsPasswordCopy_keepsQuick() = runBlocking {
        for (withSecretKey in listOf(false, true)) {
            val what = if (withSecretKey) "a vault with a Secret Key" else "a vault without a Secret Key"
            newDevice()
            // From before the password copy, with PIN unlock on.
            val vaultKey = storeVault(Vault(withSecretKey = withSecretKey, withPasswordCopy = false, withPin = true))
            val quickCopy = quickCopyOnDisk()
            val seen = seen()

            assertOpened(what, unlock(), vaultKey, withSecretKey)

            assertEquals("$what: one save", seen.saves + 1, prefs.commitCount)
            assertPasswordCopyOpensTo(what, vaultKey)
            assertEquals("$what: with the boot stamp of its save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
            if (withSecretKey) assertNeedsTheSecretKey(what)
            assertEquals("$what: the quick copy stays as it was", quickCopy, quickCopyOnDisk())
            assertNoKeystoreWork(what, seen)
            assertEquals(what, listOf("Unlock save done: PASSWORD_COPY_SEALED"), saveLogs())
            assertEquals("$what: the unlock starts a sync", 1, sync.handed.size)

            // The next unlock opens both copies, which agree, and has nothing to save.
            assertSuccess(what, repo.lock())
            val next = seen()
            assertOpened("$what: the next unlock", unlock(), vaultKey, withSecretKey)
            assertNothingSaved("$what: the next unlock", next)
        }
    }

    @Test fun pbkdf2_upgradeAndPasswordCopyInOneCommit() = runBlocking {
        val vaultKey = storeVault(Vault(kdfVersion = KDF_LEGACY_PBKDF2, withPasswordCopy = false, withPin = true))
        val oldCheck = prefs.onDisk()[SP_PASSWORD_VERIFIER]
        val quickCopy = quickCopyOnDisk()
        val savedKeys = CopyOnWriteArrayList<Pair<Int, String?>>()
        prefs.registerOnSharedPreferenceChangeListener { _, key -> savedKeys += prefs.commitCount to key }
        val seen = seen()

        assertOpened("the unlock", unlock(), vaultKey)

        assertEquals("One save", seen.saves + 1, prefs.commitCount)
        assertEquals(
            "The check, its kdf_version, the password copy and its boot stamp, all in that save",
            setOf(SP_PASSWORD_VERIFIER, SP_KDF_VERSION, SP_VK_PW_COPY, SP_VK_PW_SINCE)
                .map { prefs.commitCount to it }
                .toSet(),
            savedKeys.toSet(),
        )
        assertEquals("The Argon2id check", KDF_LEGACY_ARGON2ID, prefs.onDisk()[SP_KDF_VERSION])
        assertNotEquals("A new check", oldCheck, prefs.onDisk()[SP_PASSWORD_VERIFIER])
        assertTrue("The new check opens with K from the password", checkOpens(storedK()))
        assertPasswordCopyOpensTo("the new password copy", vaultKey)
        assertEquals("Its boot stamp", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
        assertEquals("The quick copy stays as it was", quickCopy, quickCopyOnDisk())
        assertNoKeystoreWork("the unlock", seen)
        assertEquals(listOf("Unlock save done: PASSWORD_CHECK_UPGRADED"), saveLogs())

        // The next unlock checks the password with Argon2id and has nothing to save.
        restart()
        val next = seen()
        val pbkdf2Calls = crypto.pbkdf2Calls.get()
        assertOpened("the next unlock", unlock(), vaultKey)
        assertNothingSaved("the next unlock", next)
        assertEquals("No PBKDF2 any more", pbkdf2Calls, crypto.pbkdf2Calls.get())
    }

    @Test fun pbkdf2UpgradeOom_unlockSucceeds_noWrites() = runBlocking {
        val vaultKey = storeVault(Vault(kdfVersion = KDF_LEGACY_PBKDF2, withPasswordCopy = false))
        val seen = seen()
        val argon2idCalls = crypto.argon2idCalls.get()
        // The check is PBKDF2's; the first Argon2id run is the upgrade's, and it runs out of memory.
        crypto.onDerivation = {
            if (crypto.argon2idCalls.get() > argon2idCalls) throw OutOfMemoryError("Simulated: no memory for Argon2id")
        }

        assertOpened("the unlock", unlock(), vaultKey)

        assertNothingSaved("the unlock", seen)
        assertNoKeystoreWork("the unlock", seen)
        assertEquals("The upgrade was tried once", argon2idCalls + 1, crypto.argon2idCalls.get())
        assertEquals(
            listOf("The password check was not upgraded: OutOfMemoryError"),
            repositoryLogs().filter { it.startsWith("The password check was not upgraded") },
        )
        assertEquals("No save, so nothing was logged for one", emptyList<String>(), saveLogs())

        // With the memory to spare, the next unlock upgrades the check.
        crypto.onDerivation = null
        restart()
        assertOpened("the next unlock", unlock(), vaultKey)
        assertEquals("The Argon2id check", KDF_LEGACY_ARGON2ID, prefs.onDisk()[SP_KDF_VERSION])
        assertPasswordCopyOpensTo("the next unlock", vaultKey)
    }

    @Test fun pbkdf2UpgradeThrows_unlockSucceeds_noWrites() = runBlocking {
        val vaultKey = storeVault(Vault(kdfVersion = KDF_LEGACY_PBKDF2, withPasswordCopy = false))
        val seen = seen()
        val argon2idCalls = crypto.argon2idCalls.get()
        // The check is PBKDF2's; the first Argon2id run is the upgrade's, and it throws.
        crypto.onDerivation = {
            if (crypto.argon2idCalls.get() > argon2idCalls) throw IllegalStateException("Simulated: Argon2id failed")
        }

        assertOpened("the unlock", unlock(), vaultKey)

        assertNothingSaved("the unlock", seen)
        assertNoKeystoreWork("the unlock", seen)
        assertEquals(
            listOf("The password check was not upgraded: IllegalStateException"),
            repositoryLogs().filter { it.startsWith("The password check was not upgraded") },
        )
        assertEquals("No save, so nothing was logged for one", emptyList<String>(), saveLogs())
        assertEquals("The unlock starts a sync", 1, sync.handed.size)
    }

    @Test fun passwordCopyProofFails_unlockSucceeds_noWrites() = runBlocking {
        // From before the password copy. The unlock seals one, but its reopen in the proof
        // throws, so the proof fails and no password copy is stored.
        val vaultKey = storeVault(Vault(withPasswordCopy = false))
        crypto.passwordCopyOpenError = IllegalStateException("Simulated: the copy cannot be opened now")
        val seen = seen()

        assertOpened("the unlock", unlock(), vaultKey)

        assertNothingSaved("the unlock", seen)
        assertNoKeystoreWork("the unlock", seen)
        assertTrue(repositoryLogs().contains("The password copy was not sealed again: PasswordCopyProofException"))
        assertEquals("No save, so nothing was logged for one", emptyList<String>(), saveLogs())
        assertEquals("The unlock starts a sync", 1, sync.handed.size)
    }

    // -- The quick copy stays ----------------------------------------------------------

    @Test fun sameBoot_keepsQuick() = runBlocking {
        // On the legacy Keystore key, with both quick unlock settings on, so that only the boot
        // of the password copy stands between the vault and the move to the upgraded key.
        val vaultKey = storeVault(Vault(quick = Quick.V1, withPin = true))
        setBiometric(Biometric.ON)
        val quickCopy = quickCopyOnDisk()
        val seen = seen()

        assertOpened("an unlock in the boot of the password copy", unlock(), vaultKey)
        laterInThisBoot()
        assertOpened("an unlock later in that boot, in a new process", unlock(), vaultKey)

        assertNothingSaved("in the boot of the password copy", seen)
        assertNoKeystoreWork("in the boot of the password copy", seen)
        assertEquals("The quick copy stays on the legacy key", quickCopy, quickCopyOnDisk())

        // The first unlock in the next boot moves it.
        nextBoot()
        assertOpened("the first unlock in the next boot", unlock(), vaultKey)
        assertQuickCopyOn("the first unlock in the next boot", QuickPair.V2, vaultKey)
    }

    @Test fun pinOn_keepsQuick() = runBlocking {
        assertALaterBootUnlockKeepsTheQuickCopy("PIN on, biometric off", withPin = true, biometric = Biometric.OFF)
    }

    @Test fun biometricOn_keepsQuick() = runBlocking {
        assertALaterBootUnlockKeepsTheQuickCopy("PIN off, biometric on", withPin = false, biometric = Biometric.ON)
    }

    @Test fun biometricReadError_keepsAndNeverCreatesQuick() = runBlocking {
        for (withPin in listOf(true, false)) {
            for (due in QuickCopyDue.entries) {
                val what = "${due.label}, PIN ${if (withPin) "on" else "off"}, the biometric setting unreadable"
                newDevice()
                val vaultKey = storeVaultWithAQuickCopyDue(due, withPin)
                setBiometric(Biometric.UNREADABLE)
                val quickCopy = quickCopyOnDisk()
                val seen = seen()

                assertOpened(what, unlock(), vaultKey)

                assertNothingSaved(what, seen)
                assertNoKeystoreWork(what, seen)
                assertEquals("$what: the quick copy stays as it was", quickCopy, quickCopyOnDisk())
                assertTrue(
                    "$what: the failed read is logged by its class name",
                    repositoryLogs().contains("The biometric setting could not be read: IOException"),
                )
            }
        }
    }

    @Test fun pinReadError_keepsAndNeverCreatesQuick() = runBlocking {
        for (due in QuickCopyDue.entries) {
            val what = "${due.label}, biometric on, the PIN setting unreadable"
            newDevice()
            val vaultKey = storeVaultWithAQuickCopyDue(due, withPin = true)
            setBiometric(Biometric.ON)
            authPrefs.pinReadsFail = true
            val quickCopy = quickCopyOnDisk()
            val seen = seen()

            assertOpened(what, unlock(), vaultKey)

            assertNothingSaved(what, seen)
            assertNoKeystoreWork(what, seen)
            assertEquals("$what: the quick copy stays as it was", quickCopy, quickCopyOnDisk())
            assertTrue(
                "$what: the failed read is logged by its class name",
                repositoryLogs().contains("The PIN setting could not be read: SecurityException"),
            )
        }
    }

    @Test fun biometricSeedFalse_keepsQuick() = runBlocking {
        // PIN unlock off, and biometric unlock on in the DataStore, where Settings reads it
        // through AppPreferencesRepositoryImpl. The quick copy needs sealing again: its Keystore
        // key is gone.
        val vaultKey = storeVault(Vault())
        val appPreferences = AppPreferencesRepositoryImpl(dataStore, scopeThatNeverRuns())
        setBiometric(Biometric.ON)
        crypto.loseAlias(KEYSTORE_ALIAS_V2)
        // The snapshot of the DataStore that AppPreferencesRepositoryImpl keeps starts out empty,
        // and until it has read the DataStore, as at the start of a process, it says off.
        assertFalse("The snapshot still says off", appPreferences.isBiometricEnabled().first())
        val seen = seen()

        assertOpened("the unlock", unlock(), vaultKey)

        // The unlock read the setting from the DataStore itself, so it sealed the quick copy again.
        assertEquals("One save", seen.saves + 1, prefs.commitCount)
        assertQuickCopyOn("the unlock", QuickPair.V2, vaultKey)
        assertEquals("A new upgraded key", seen.keysCreated + KEYSTORE_ALIAS_V2, crypto.keysCreated)
        assertEquals("Nothing deleted", seen.keysDeleted, crypto.keysDeleted)
        assertEquals(listOf("Unlock save done: QUICK_COPY_SEALED"), saveLogs())
    }

    // -- The quick copy goes once PIN and biometric unlock are off ----------------------------

    @Test fun laterBoot_offOff_removesQuick() = runBlocking {
        // PIN and biometric unlock off, the password copy from an earlier boot and opening, and
        // the quick copy opening to the same key: the unlock removes the whole quick copy, both
        // pairs and ks_upgraded, in its one save, and asks for the delete of both Keystore keys
        // only after that save reached storage. Each delete fails here, and the unlock still
        // succeeds (AE11). Biometric unlock is off whether its setting was saved as off or never
        // saved.
        class Case(val vault: Vault, val biometricSaved: Boolean)
        val cases = listOf(
            Case(Vault(), biometricSaved = false),
            Case(Vault(), biometricSaved = true),
            Case(Vault(quick = Quick.V1), biometricSaved = true),
            Case(Vault(quick = Quick.V2_WITH_STALE_V1), biometricSaved = true),
            Case(Vault(kdfVersion = KDF_V3_CUSTOM, withSecretKey = true), biometricSaved = true),
        )
        for (case in cases) {
            val what = case.vault.label + if (case.biometricSaved) ", biometric off" else ", biometric never saved"
            newDevice()
            val vaultKey = storeVault(case.vault)
            if (case.biometricSaved) setBiometric(Biometric.OFF)
            nextBoot()
            val disksAtDelete = disksAtEachDelete()
            val seen = seen()

            assertOpened(what, unlock(), vaultKey, case.vault.withSecretKey)

            assertQuickCopyRemoved(what, seen, disksAtDelete)
            assertEquals(what, listOf("Unlock save done: QUICK_COPY_REMOVED"), saveLogs())
            assertTrue(
                "$what: each delete that failed is logged by its class name, got ${repositoryLogs()}",
                repositoryLogs().containsAll(
                    listOf(
                        "Legacy vault key delete failed: KeyStoreException",
                        "Upgraded vault key delete failed: KeyStoreException",
                    ),
                ),
            )
            assertEquals("$what: the unlock starts a sync", 1, sync.handed.size)

            // From now on the password copy alone opens the vault, and an unlock has nothing to save.
            restart()
            val next = seen()
            assertOpened("$what: the next unlock", unlock(), vaultKey, case.vault.withSecretKey)
            assertNothingSaved("$what: the next unlock", next)
            assertNoKeystoreWork("$what: the next unlock", next)
        }
    }

    @Test fun deadQuickCopy_removedWhenPasswordOnly() = runBlocking {
        // AE9: PIN and biometric unlock off and the password copy from an earlier boot, with a
        // quick copy that never opens again, or whose pair in use never opens again while the
        // other pair opens to the same key. The unlock opens the vault with the password copy and
        // removes the quick copy as it removes one that opens.
        class Case(val what: String, val vault: Vault, val breakIt: () -> Unit)
        val cases = listOf(
            Case("the upgraded key gone", Vault()) { crypto.loseAlias(KEYSTORE_ALIAS_V2) },
            Case("the tag of the upgraded pair failing", Vault()) { breakTheTagOfTheUpgradedPair() },
            Case("half of the upgraded pair gone", Vault()) {
                assertTrue(prefs.edit().remove(SP_WRAPPED_KEY_IV_V2).commit())
            },
            Case("the legacy key gone", Vault(quick = Quick.V1)) { crypto.loseAlias(KEYSTORE_ALIAS_V1) },
            Case("both keys gone", Vault(quick = Quick.V2_WITH_STALE_V1)) {
                crypto.loseAlias(KEYSTORE_ALIAS_V2)
                crypto.loseAlias(KEYSTORE_ALIAS_V1)
            },
            Case("the upgraded key gone, the legacy pair opening", Vault(quick = Quick.V2_WITH_STALE_V1)) {
                crypto.loseAlias(KEYSTORE_ALIAS_V2)
            },
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            val vaultKey = storeVault(case.vault)
            setBiometric(Biometric.OFF)
            case.breakIt()
            nextBoot()
            val disksAtDelete = disksAtEachDelete()
            val seen = seen()

            assertOpened(what, unlock(), vaultKey)

            assertQuickCopyRemoved(what, seen, disksAtDelete)
            assertEquals(what, listOf("Unlock save done: QUICK_COPY_REMOVED"), saveLogs())
        }

        // A quick copy that fails for a reason that may pass stays, and nothing is saved: also
        // one whose pair in use never opens again while the other pair fails for such a reason.
        val keeps = listOf(
            Case("a Keystore that fails for now", Vault()) {},
            Case(
                "half of the upgraded pair gone, the legacy key failing to load for now",
                Vault(quick = Quick.V2_WITH_STALE_V1),
            ) {
                assertTrue(prefs.edit().remove(SP_WRAPPED_KEY_IV_V2).commit())
            },
        )
        for (case in keeps) {
            val what = case.what
            newDevice()
            val vaultKey = storeVault(case.vault)
            setBiometric(Biometric.OFF)
            case.breakIt()
            nextBoot()
            crypto.keystoreLoadError = ProviderException("Simulated: the keystore service cannot be reached")
            val quickCopy = quickCopyOnDisk()
            val seen = seen()

            assertOpened(what, unlock(), vaultKey)

            assertNothingSaved(what, seen)
            assertNoKeystoreWork(what, seen)
            assertEquals("$what: the quick copy stays as it was", quickCopy, quickCopyOnDisk())
        }
    }

    @Test fun offOff_sameBoot_keepsQuick() = runBlocking {
        // AE6: PIN and biometric unlock off, and the quick copy whole. In the boot in which the
        // password copy was stored, no unlock removes the quick copy, also in a new process; the
        // first unlock of the next boot does.
        val vaultKey = storeVault(Vault())
        setBiometric(Biometric.OFF)
        val quickCopy = quickCopyOnDisk()
        val seen = seen()

        assertOpened("an unlock in the boot of the password copy", unlock(), vaultKey)
        laterInThisBoot()
        assertOpened("an unlock later in that boot, in a new process", unlock(), vaultKey)

        assertNothingSaved("in the boot of the password copy", seen)
        assertNoKeystoreWork("in the boot of the password copy", seen)
        assertEquals("The quick copy stays as it was", quickCopy, quickCopyOnDisk())

        nextBoot()
        val disksAtDelete = disksAtEachDelete()
        val next = seen()
        assertOpened("the first unlock in the next boot", unlock(), vaultKey)
        assertQuickCopyRemoved("the first unlock in the next boot", next, disksAtDelete)
    }

    @Test fun offOff_bootStampMissingOrUnreadable_keepsQuick() = runBlocking {
        // PIN and biometric unlock off, the quick copy whole, and the password copy opening, in a
        // later boot than the one it was stored in, but with its boot stamp missing or not a boot
        // stamp. Nothing then shows that the password copy is from an earlier boot, so the unlock
        // keeps the quick copy and saves nothing.
        for (stamp in listOf(null, "not a boot stamp")) {
            val what = if (stamp == null) "no boot stamp" else "a boot stamp that cannot be read"
            newDevice()
            val vaultKey = storeVault(Vault())
            setBiometric(Biometric.OFF)
            storeBootStamp(stamp)
            nextBoot()
            val quickCopy = quickCopyOnDisk()
            val seen = seen()

            assertOpened(what, unlock(), vaultKey)

            assertNothingSaved(what, seen)
            assertNoKeystoreWork(what, seen)
            assertEquals("$what: the quick copy stays as it was", quickCopy, quickCopyOnDisk())
            assertQuickCopyOn(what, QuickPair.V2, vaultKey)
        }
    }

    @Test fun offOff_passwordCopySealedFromTheQuickCopy_keepsQuickForThatBoot() = runBlocking {
        // PIN and biometric unlock off, in a later boot than the password copy, which is now
        // clearly broken: the unlock seals it again from the quick copy's key, with the boot
        // stamp of that save, and keeps the quick copy. So does every unlock in that boot; the
        // first unlock of the next boot removes it.
        val vaultKey = storeVault(Vault())
        setBiometric(Biometric.OFF)
        breakThePasswordCopy()
        nextBoot()
        val quickCopy = quickCopyOnDisk()
        val seen = seen()

        assertOpened("the unlock that seals the password copy again", unlock(), vaultKey)

        assertEquals("One save", seen.saves + 1, prefs.commitCount)
        assertPasswordCopyOpensTo("the password copy sealed again", vaultKey)
        assertEquals("With the boot stamp of that save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
        assertEquals("The quick copy stays as it was", quickCopy, quickCopyOnDisk())
        assertNoKeystoreWork("the unlock that seals the password copy again", seen)
        assertEquals(listOf("Unlock save done: PASSWORD_COPY_SEALED"), saveLogs())

        laterInThisBoot()
        val inThatBoot = seen()
        assertOpened("an unlock later in that boot", unlock(), vaultKey)
        assertNothingSaved("an unlock later in that boot", inThatBoot)
        assertNoKeystoreWork("an unlock later in that boot", inThatBoot)

        nextBoot()
        val disksAtDelete = disksAtEachDelete()
        val next = seen()
        assertOpened("the first unlock in the next boot", unlock(), vaultKey)
        assertQuickCopyRemoved("the first unlock in the next boot", next, disksAtDelete)
    }

    @Test fun offOff_passwordCopyDidNotOpen_keepsQuick() = runBlocking {
        // PIN and biometric unlock off, in a later boot than the password copy, whose open fails
        // for a reason that may pass: the quick copy opens the vault, and stays. Once the
        // password copy opens again, an unlock removes the quick copy.
        val vaultKey = storeVault(Vault())
        setBiometric(Biometric.OFF)
        nextBoot()
        crypto.passwordCopyOpenError = IllegalStateException("Simulated: the copy cannot be opened now")
        val quickCopy = quickCopyOnDisk()
        val seen = seen()

        assertOpened("the unlock", unlock(), vaultKey)

        assertNothingSaved("the unlock", seen)
        assertNoKeystoreWork("the unlock", seen)
        assertEquals("The quick copy stays as it was", quickCopy, quickCopyOnDisk())

        crypto.passwordCopyOpenError = null
        restart()
        val disksAtDelete = disksAtEachDelete()
        val next = seen()
        assertOpened("an unlock whose password copy opens", unlock(), vaultKey)
        assertQuickCopyRemoved("an unlock whose password copy opens", next, disksAtDelete)
    }

    @Test fun offOff_copiesDisagree_keepsQuick() = runBlocking {
        // D13: PIN and biometric unlock off, in a later boot than the password copy, which holds
        // another key than the quick copy. The unlock goes on with the quick copy's key and saves
        // nothing, so the quick copy stays.
        val vaultKey = newVaultKey()
        storeVault(Vault(), vaultKey = vaultKey, passwordCopyKey = newVaultKey())
        setBiometric(Biometric.OFF)
        nextBoot()
        val quickCopy = quickCopyOnDisk()
        val seen = seen()

        assertOpened("the unlock", unlock(), vaultKey)

        assertNothingSaved("the unlock", seen)
        assertNoKeystoreWork("the unlock", seen)
        assertEquals("The quick copy stays as it was", quickCopy, quickCopyOnDisk())
        assertTrue(
            repositoryLogs().contains(
                "The password copy and the quick copy opened to different keys: the quick copy's is used",
            ),
        )
    }

    @Test fun offOff_settingUnreadable_keepsQuick() = runBlocking {
        // B4: in a later boot than the password copy, with the quick copy whole and one setting
        // off: the other setting cannot be read, so it is not known to be off, and the quick
        // copy stays.
        for (pinUnreadable in listOf(false, true)) {
            val what = if (pinUnreadable) "the PIN setting unreadable" else "the biometric setting unreadable"
            newDevice()
            val vaultKey = storeVault(Vault())
            setBiometric(if (pinUnreadable) Biometric.OFF else Biometric.UNREADABLE)
            nextBoot()
            authPrefs.pinReadsFail = pinUnreadable
            val quickCopy = quickCopyOnDisk()
            val seen = seen()

            assertOpened(what, unlock(), vaultKey)

            assertNothingSaved(what, seen)
            assertNoKeystoreWork(what, seen)
            assertEquals("$what: the quick copy stays as it was", quickCopy, quickCopyOnDisk())
            val failedRead = if (pinUnreadable) {
                "The PIN setting could not be read: SecurityException"
            } else {
                "The biometric setting could not be read: IOException"
            }
            assertTrue("$what: the failed read is logged by its class name", repositoryLogs().contains(failedRead))
        }
    }

    @Test fun removalCommitFails_unlocks_noDeletes_noSync() = runBlocking {
        // The save that removes the quick copy does not reach storage: the unlock still opens the
        // vault, the guard latches, and no Keystore key is deleted.
        val vaultKey = storeVault(Vault())
        setBiometric(Biometric.OFF)
        nextBoot()
        val stored = prefs.onDisk()
        val seen = seen()
        prefs.failNextCommit()

        assertOpened("the unlock", unlock(), vaultKey)

        assertTrue("The guard latches", guard.latched)
        assertEquals("The disk as it was", stored, prefs.onDisk())
        assertEquals("Memory put back", stored, prefs.all)
        assertNoKeystoreWork("the unlock", seen)
        assertTrue("No sync", sync.handed.isEmpty())
        assertEquals(listOf("Unlock save failed: QUICK_COPY_REMOVED"), saveLogs())

        // While latched, the next unlock in this process removes and deletes nothing.
        assertSuccess("lock", repo.lock())
        val latched = seen()
        assertOpened("an unlock while latched", unlock(), vaultKey)
        assertNothingSaved("an unlock while latched", latched)
        assertNoKeystoreWork("an unlock while latched", latched)

        // After a restart the quick copy is removed, and the deletes come after that save.
        restart()
        val disksAtDelete = disksAtEachDelete()
        val afterTheRestart = seen()
        assertOpened("an unlock after a restart", unlock(), vaultKey)
        assertQuickCopyRemoved("an unlock after a restart", afterTheRestart, disksAtDelete)
    }

    // -- Which copy opens ----------------------------------------------------------------

    @Test fun passwordOnly_opens() = runBlocking {
        for (withSecretKey in listOf(false, true)) {
            val what = if (withSecretKey) "with a Secret Key" else "without a Secret Key"
            newDevice()
            // Only the password copy, and both quick unlock settings off.
            val vaultKey = storeVault(Vault(withSecretKey = withSecretKey, quick = Quick.NONE))
            nextBoot()
            val seen = seen()

            assertOpened(what, unlock(), vaultKey, withSecretKey)

            assertNothingSaved(what, seen)
            assertNoKeystoreWork(what, seen)
            assertEquals("$what: still no quick copy", emptyMap<String, Any>(), quickCopyOnDisk())
        }
    }

    @Test fun lockScreenRemoved_quickCopyGone_passwordCopyOpens() = runBlocking {
        // Android 12 to 14 delete the upgraded Keystore key when the lock screen is removed. A
        // vault without a Secret Key then still opens with its password copy, and the quick copy
        // is sealed again only while PIN or biometric unlock is on.
        class Case(val what: String, val withPin: Boolean, val secure: Boolean, val upgradedKeyWorks: Boolean)
        val cases = listOf(
            Case("PIN off", withPin = false, secure = true, upgradedKeyWorks = true),
            Case("PIN on", withPin = true, secure = true, upgradedKeyWorks = true),
            Case(
                "PIN on, no secure lock screen, no upgraded key",
                withPin = true,
                secure = false,
                upgradedKeyWorks = false,
            ),
            Case("PIN on, an upgraded key that fails for now", withPin = true, secure = true, upgradedKeyWorks = false),
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            val vaultKey = storeVault(Vault(withPin = case.withPin))
            crypto.loseAlias(KEYSTORE_ALIAS_V2)
            secureLockScreen = case.secure
            restart()
            crypto.failUpgradedKey = !case.upgradedKeyWorks
            val quickCopy = quickCopyOnDisk()
            val seen = seen()

            assertOpened(what, unlock(), vaultKey)

            assertEquals(
                "$what: the password copy is not sealed again",
                seen.disk[SP_VK_PW_COPY],
                prefs.onDisk()[SP_VK_PW_COPY],
            )
            when {
                !case.withPin -> {
                    assertNothingSaved(what, seen)
                    assertNoKeystoreWork(what, seen)
                }
                case.upgradedKeyWorks -> {
                    assertQuickCopyOn(what, QuickPair.V2, vaultKey)
                    assertEquals("$what: a new upgraded key", seen.keysCreated + KEYSTORE_ALIAS_V2, crypto.keysCreated)
                }
                !case.secure -> {
                    // Without a secure lock screen the legacy key is allowed.
                    assertQuickCopyOn(what, QuickPair.V1, vaultKey)
                    assertEquals("$what: a new legacy key", seen.keysCreated + KEYSTORE_ALIAS_V1, crypto.keysCreated)
                }
                else -> {
                    // With one, the legacy key is never the fallback after sign-up.
                    assertNothingSaved(what, seen)
                    assertNoKeystoreWork(what, seen)
                    assertEquals("$what: the quick copy stays as it was", quickCopy, quickCopyOnDisk())
                }
            }
            assertEquals("$what: nothing deleted", seen.keysDeleted, crypto.keysDeleted)
        }
    }

    @Test fun passwordCopyBroken_repairsFromQuick_resetsBootStamp() = runBlocking {
        val vaults = listOf(Vault(), Vault(kdfVersion = KDF_V3_CUSTOM, withSecretKey = true))
        for (vault in vaults) {
            val what = vault.label
            newDevice()
            val vaultKey = storeVault(vault)
            val oldStamp = prefs.onDisk()[SP_VK_PW_SINCE]
            breakThePasswordCopy()
            nextBoot()
            val quickCopy = quickCopyOnDisk()
            val seen = seen()

            assertOpened(what, unlock(), vaultKey, vault.withSecretKey)

            assertEquals("$what: one save", seen.saves + 1, prefs.commitCount)
            assertPasswordCopyOpensTo(what, vaultKey)
            assertEquals("$what: the boot stamp of that save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
            assertNotEquals("$what: not the old stamp", oldStamp, prefs.onDisk()[SP_VK_PW_SINCE])
            assertEquals(
                "$what: the check stays as it was",
                seen.disk[SP_PASSWORD_VERIFIER],
                prefs.onDisk()[SP_PASSWORD_VERIFIER],
            )
            assertEquals("$what: the quick copy stays as it was", quickCopy, quickCopyOnDisk())
            assertNoKeystoreWork(what, seen)
            assertEquals(what, listOf("Unlock save done: PASSWORD_COPY_SEALED"), saveLogs())
        }
    }

    @Test fun noCopyOpens_vaultKeyUnavailable_noWrites() = runBlocking {
        val upgradedKeyLost = "V2 Keystore key not found - vault may need repair"
        val legacyKeyLost = "Keystore key not found - vault may need repair"
        class Case(val vault: Vault, val lostAlias: String, val text: String)
        val cases = listOf(
            Case(Vault(), KEYSTORE_ALIAS_V2, upgradedKeyLost),
            Case(Vault(withSecretKey = true), KEYSTORE_ALIAS_V2, upgradedKeyLost),
            Case(Vault(quick = Quick.V1), KEYSTORE_ALIAS_V1, legacyKeyLost),
            Case(Vault(withPasswordCopy = false, withPin = true), KEYSTORE_ALIAS_V2, upgradedKeyLost),
        )
        for (case in cases) {
            val what = case.vault.label
            newDevice()
            storeVault(case.vault)
            if (case.vault.withPasswordCopy) breakThePasswordCopy()
            crypto.loseAlias(case.lostAlias)
            val seen = seen()

            assertNotOpened(what, unlock(), case.text)

            assertNothingSaved(what, seen)
            assertNoKeystoreWork(what, seen)
        }
    }

    @Test fun copiesDisagree_D13() = runBlocking {
        // On the legacy key, with a password copy from an earlier boot and PIN unlock on: if the
        // copies agreed, this unlock would move the vault to the upgraded key. But the password
        // copy holds another key.
        val vaultKey = newVaultKey()
        storeVault(Vault(quick = Quick.V1, withPin = true), vaultKey = vaultKey, passwordCopyKey = newVaultKey())
        nextBoot()
        val seen = seen()

        assertOpened("the unlock", unlock(), vaultKey)

        assertNothingSaved("the unlock", seen)
        assertNoKeystoreWork("the unlock", seen)
        assertTrue(
            repositoryLogs().contains(
                "The password copy and the quick copy opened to different keys: the quick copy's is used",
            ),
        )
        assertEquals("Not latched, so the unlock starts a sync", 1, sync.handed.size)

        // With the vault open, a copy that opens to another key than the key held stops the unlock.
        val held = keyHolder.requireKey()
        val whileOpen = seen()
        val result = unlock()
        assertFailure("while open", result, AuthFailure.StoredCopyMismatch())
        assertSame("The open vault keeps the key it holds", held, keyHolder.requireKey())
        assertNothingSaved("while open", whileOpen)
        assertNoKeystoreWork("while open", whileOpen)
        assertEquals("No second sync", 1, sync.handed.size)
    }

    // -- A set-up over an earlier vault ---------------------------------------------------

    @Test fun setUpOverEarlierVault_removesLegacyPair_unlockOpensNewKey() = runBlocking {
        // Two set-ups on this phone, as a second try of a restore makes: the first on the legacy
        // key, the second on the upgraded key.
        crypto.failUpgradedKey = true
        assertSuccess("set-up 1", repo.setupMasterPassword(password.toCharArray()))
        val earlierKey = keyHolder.requireKey().encoded
        assertTrue("Set-up 1 stores the legacy pair", prefs.onDisk().keys.containsAll(LEGACY_PAIR))
        assertSuccess("lock", repo.lock())
        crypto.failUpgradedKey = false
        assertSuccess("set-up 2", repo.setupMasterPassword(password.toCharArray()))
        val vaultKey = keyHolder.requireKey().encoded
        assertSuccess("lock", repo.lock())

        assertFalse("Two vault keys", earlierKey.contentEquals(vaultKey))
        assertEquals("ks_upgraded names the upgraded pair", true, prefs.onDisk()[SP_KEYSTORE_UPGRADED])
        assertTrue("The earlier vault's legacy pair is gone", prefs.onDisk().keys.none { it in LEGACY_PAIR })
        assertEquals("No Keystore key deleted", emptyList<String>(), crypto.keysDeleted)

        // The upgraded key is lost, so the unlock reads the other pair as well.
        crypto.loseAlias(KEYSTORE_ALIAS_V2)
        val seen = seen()

        assertOpened("the unlock", unlock(), vaultKey)

        // PIN and biometric unlock are off, so the quick copy is not sealed again.
        assertNothingSaved("the unlock", seen)
        assertNoKeystoreWork("the unlock", seen)
    }

    @Test fun setUpOverEarlierVault_reverseOrder_removesUpgradedPair() = runBlocking {
        // The first set-up on the upgraded key, the second on the legacy key.
        assertSuccess("set-up 1", repo.setupMasterPassword(password.toCharArray()))
        val earlierKey = keyHolder.requireKey().encoded
        assertTrue("Set-up 1 stores the upgraded pair", prefs.onDisk().keys.containsAll(UPGRADED_PAIR))
        assertSuccess("lock", repo.lock())
        crypto.failUpgradedKey = true
        assertSuccess("set-up 2", repo.setupMasterPassword(password.toCharArray()))
        val vaultKey = keyHolder.requireKey().encoded
        assertSuccess("lock", repo.lock())

        assertFalse("Two vault keys", earlierKey.contentEquals(vaultKey))
        assertEquals("ks_upgraded names the legacy pair", false, prefs.onDisk()[SP_KEYSTORE_UPGRADED])
        assertTrue("The earlier vault's upgraded pair is gone", prefs.onDisk().keys.none { it in UPGRADED_PAIR })
        assertEquals("No Keystore key deleted", emptyList<String>(), crypto.keysDeleted)

        // The legacy key is lost, so the unlock reads the other pair as well.
        crypto.loseAlias(KEYSTORE_ALIAS_V1)
        val seen = seen()

        assertOpened("the unlock", unlock(), vaultKey)

        assertNothingSaved("the unlock", seen)
        assertNoKeystoreWork("the unlock", seen)
    }

    @Test fun setUpOverEarlierVault_saveFails_earlierPairsStay() = runBlocking {
        // The second set-up writes the other pair and its save fails: the guard puts back what
        // that save removed as well.
        for (earlierUpgraded in listOf(false, true)) {
            val what = if (earlierUpgraded) "earlier vault on the upgraded key" else "earlier vault on the legacy key"
            newDevice()
            crypto.failUpgradedKey = !earlierUpgraded
            assertSuccess("$what: set-up 1", repo.setupMasterPassword(password.toCharArray()))
            val earlierKey = keyHolder.requireKey().encoded
            assertSuccess("$what: lock", repo.lock())
            val stored = prefs.onDisk()
            assertEquals("$what: ks_upgraded of set-up 1", earlierUpgraded, stored[SP_KEYSTORE_UPGRADED])
            crypto.failUpgradedKey = earlierUpgraded
            prefs.failNextCommit()

            val result = repo.setupMasterPassword(password.toCharArray())

            assertFailure("$what: set-up 2", result, AuthFailure.AuthStorageWrite())
            assertTrue("$what: the guard latches", guard.latched)
            assertFalse("$what: memory was put back", guard.failedClosed)
            assertEquals("$what: the disk as it was", stored, prefs.onDisk())
            assertEquals("$what: memory put back, both pairs as they were", stored, prefs.all)
            assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())

            // The earlier vault still opens, with its own key.
            assertOpened("$what: the earlier vault", unlock(), earlierKey)
        }
    }

    // -- What is never a wrong password, and what is ------------------------------------

    @Test fun wrongPassword_noWrites() = runBlocking {
        // Older vaults with every save of an unlock due: a PBKDF2 check without a password
        // copy, and a vault with a Secret Key whose quick copy would move.
        val vaults = listOf(
            Vault(kdfVersion = KDF_LEGACY_PBKDF2, quick = Quick.V1, withPasswordCopy = false, withPin = true),
            Vault(withSecretKey = true, quick = Quick.V1, withPin = true),
        )
        for (vault in vaults) {
            val what = vault.label
            newDevice()
            storeVault(vault)
            nextBoot()
            val seen = seen()
            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()

            val result = repo.unlockWithPassword(wrongPassword.toCharArray())

            assertFailure(what, result, AuthFailure.WrongMasterPassword())
            assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())
            assertFalse("$what: no Secret Key is held", skHolder.isPresent())
            assertTrue("$what: no sync", sync.handed.isEmpty())
            assertNothingSaved(what, seen)
            assertNoKeystoreWork(what, seen)
            assertEquals(
                "$what: only the derivation of the check",
                derivations + 1,
                crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get(),
            )
        }
    }

    @Test fun skEnabledButBlobMissing_failsAsBefore_noWrites() = runBlocking {
        // A vault with a Secret Key whose wrapped Secret Key is gone from the auth store and
        // from the Keystore. As before the password copy: the check, made with the Secret Key,
        // does not open with K from the password alone, which reads as a wrong password.
        storeVault(Vault(withSecretKey = true, quick = Quick.V1, withPin = true))
        assertTrue(prefs.edit().remove(SP_SECRET_KEY_WRAPPED).commit())
        keystoreSecretKey = null
        nextBoot()
        val seen = seen()

        val result = unlock()

        assertFailure("the unlock", result, AuthFailure.WrongMasterPassword())
        assertFalse("The vault stays locked", keyHolder.isUnlocked())
        assertTrue("No sync", sync.handed.isEmpty())
        assertNothingSaved("the unlock", seen)
        assertNoKeystoreWork("the unlock", seen)
    }

    @Test fun passwordCopyFails_notWrongPassword() = runBlocking {
        // Whatever the password copy does once the check has passed, the password is not wrong.
        class Case(val what: String, val tagFails: Boolean, val quickCopyOpens: Boolean)
        val cases = listOf(
            Case("its tag fails, the quick copy opens", tagFails = true, quickCopyOpens = true),
            Case("its tag fails, the quick copy is lost", tagFails = true, quickCopyOpens = false),
            Case("its open throws, the quick copy opens", tagFails = false, quickCopyOpens = true),
            Case("its open throws, the quick copy is lost", tagFails = false, quickCopyOpens = false),
        )
        for (case in cases) {
            val what = "the password copy: ${case.what}"
            newDevice()
            val vaultKey = storeVault(Vault(withPin = true))
            if (case.tagFails) breakThePasswordCopy()
            if (!case.quickCopyOpens) crypto.loseAlias(KEYSTORE_ALIAS_V2)
            if (!case.tagFails) {
                crypto.passwordCopyOpenError = IllegalStateException("Simulated: the copy cannot be opened now")
            }
            val seen = seen()

            val result = unlock()

            if (case.quickCopyOpens) {
                assertOpened(what, result, vaultKey)
                if (case.tagFails) {
                    // Clearly broken: sealed again from the quick copy's key.
                    assertEquals("$what: one save", seen.saves + 1, prefs.commitCount)
                } else {
                    // A failure that may pass: nothing is sealed again for it.
                    assertNothingSaved(what, seen)
                }
            } else {
                assertNotOpened(what, result, "V2 Keystore key not found - vault may need repair")
                assertNothingSaved(what, seen)
            }
            assertNoKeystoreWork(what, seen)
        }
    }

    // -- An unlock while the vault is open -------------------------------------------------

    @Test fun reauth_neverReplacesHeldKey() = runBlocking {
        // On the legacy key, in a later boot than its password copy, with PIN unlock on: the
        // unlock would move the vault, if it went on.
        val vaultKey = storeVault(Vault(withSecretKey = true, quick = Quick.V1, withPin = true))
        nextBoot()
        val other = SecretKeySpec(ByteArray(vaultKey.size) { (vaultKey[it] + 1).toByte() }, "AES")
        keyHolder.setKey(other)
        val seen = seen()

        val result = unlock()

        assertFailure("open with another key", result, AuthFailure.StoredCopyMismatch())
        assertSame("The open vault keeps the key it holds", other, keyHolder.requireKey())
        assertFalse("The Secret Key of the stored vault is not put in the holder", skHolder.isPresent())
        assertTrue("No sync", sync.handed.isEmpty())
        assertNothingSaved("open with another key", seen)
        assertNoKeystoreWork("open with another key", seen)

        // Open with its own key, the vault keeps that very key object.
        assertSuccess("lock", repo.lock())
        assertOpened("the unlock", unlock(), vaultKey, withSecretKey = true)
        val held = keyHolder.requireKey()
        assertOpened("an unlock while open", unlock(), vaultKey, withSecretKey = true)
        assertSame("The key held is not replaced", held, keyHolder.requireKey())
    }

    @Test fun reauth_unlockedVaultNoCopyOpens_sealsPasswordCopyFromHeldKey() = runBlocking {
        // From before the password copy, with PIN unlock on, opened with biometric unlock, which
        // seals no password copy. Then its quick copy's Keystore key is lost while it is open.
        val vaultKey = storeVault(Vault(withPasswordCopy = false, withPin = true))
        assertSuccess("biometric unlock", repo.unlockWithBiometric())
        val held = keyHolder.requireKey()
        crypto.loseAlias(KEYSTORE_ALIAS_V2)
        val seen = seen()

        assertOpened("an unlock while open", unlock(), vaultKey)

        assertSame("The open vault keeps the key it holds", held, keyHolder.requireKey())
        assertTrue(
            repositoryLogs().contains("No stored copy of the vault key opened: the open vault keeps the key it holds"),
        )
        assertEquals("One save", seen.saves + 1, prefs.commitCount)
        assertPasswordCopyOpensTo("the password copy sealed from the key held", vaultKey)
        assertEquals("Its boot stamp", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
        // The quick copy is sealed again only by an unlock whose password copy opened.
        assertNoKeystoreWork("an unlock while open", seen)
        assertEquals(listOf("Unlock save done: PASSWORD_COPY_SEALED"), saveLogs())

        // The next unlock opens the password copy, so it seals the quick copy again.
        assertSuccess("lock", repo.lock())
        val next = seen()
        assertOpened("the next unlock", unlock(), vaultKey)
        assertQuickCopyOn("the next unlock", QuickPair.V2, vaultKey)
        assertEquals("A new upgraded key", next.keysCreated + KEYSTORE_ALIAS_V2, crypto.keysCreated)
    }

    @Test fun reauth_offOff_removesQuick_keepsHeldKey() = runBlocking {
        // In a later boot than the password copy, opened with the master password while
        // biometric unlock is on, which keeps the quick copy. Biometric unlock is then turned off
        // while the vault stays open, and a check of the master password, as Settings and Backup
        // make it, unlocks the open vault: it removes the quick copy as an unlock of the locked
        // vault does, and the vault keeps the very key it holds.
        val vaultKey = storeVault(Vault())
        setBiometric(Biometric.ON)
        nextBoot()
        assertOpened("the unlock while biometric unlock is on", unlock(), vaultKey)
        assertQuickCopyOn("the unlock while biometric unlock is on", QuickPair.V2, vaultKey)
        val held = keyHolder.requireKey()
        assertEquals(
            "The turn-off says that the quick copy waits",
            AppResult.Success(AuthRepository.QuickCopyRemoval.PENDING),
            repo.disableBiometricUnlock(),
        )
        val disksAtDelete = disksAtEachDelete()
        val seen = seen()

        assertOpened("an unlock while open", unlock(), vaultKey)

        assertSame("The open vault keeps the key it holds", held, keyHolder.requireKey())
        assertQuickCopyRemoved("an unlock while open", seen, disksAtDelete)
        assertEquals(listOf("Unlock save done: QUICK_COPY_REMOVED"), saveLogs())
    }

    // -- The move to the upgraded Keystore key -----------------------------------------------

    @Test fun v1Vault_movesToV2_onlyWhenPasswordCopyDurable() = runBlocking {
        // From before the password copy, on the legacy key, with PIN unlock on.
        val vaultKey = storeVault(Vault(quick = Quick.V1, withPasswordCopy = false, withPin = true))
        val legacyPair = quickCopyOnDisk()

        // The first unlock seals the password copy, and no unlock in this boot moves the vault.
        assertOpened("the first unlock", unlock(), vaultKey)
        val inThisBoot = seen()
        assertSuccess("lock", repo.lock())
        assertOpened("the next unlock in this process", unlock(), vaultKey)
        laterInThisBoot()
        assertOpened("an unlock later in this boot, in a new process", unlock(), vaultKey)
        assertNothingSaved("in the boot of the password copy", inThisBoot)
        assertNoKeystoreWork("in the boot of the password copy", inThisBoot)
        assertEquals("Still on the legacy key", legacyPair, quickCopyOnDisk())

        // In the next boot the password copy is durable, and the vault moves.
        nextBoot()
        val disksAtDelete = CopyOnWriteArrayList<Map<String, Any>>()
        crypto.onDelete = { disksAtDelete += prefs.onDisk() }
        val beforeTheMove = seen()
        assertOpened("the first unlock of the next boot", unlock(), vaultKey)

        assertEquals("One save", beforeTheMove.saves + 1, prefs.commitCount)
        assertQuickCopyOn("after the move", QuickPair.V2, vaultKey)
        assertFalse(
            "The legacy pair is removed",
            prefs.onDisk().keys.any { it == SP_WRAPPED_KEY_CT || it == SP_WRAPPED_KEY_IV },
        )
        assertEquals("A new upgraded key", beforeTheMove.keysCreated + KEYSTORE_ALIAS_V2, crypto.keysCreated)
        assertEquals("The legacy key's delete", beforeTheMove.keysDeleted + KEYSTORE_ALIAS_V1, crypto.keysDeleted)
        val diskAtDelete = disksAtDelete.single()
        assertEquals("The delete came after the save reached storage", true, diskAtDelete[SP_KEYSTORE_UPGRADED])
        assertFalse("with the legacy pair gone", diskAtDelete.containsKey(SP_WRAPPED_KEY_CT))
        assertEquals("Unlock save done: QUICK_COPY_MOVED", saveLogs().last())

        // Moved once: the next unlock has nothing to save.
        restart()
        val next = seen()
        assertOpened("the next unlock", unlock(), vaultKey)
        assertNothingSaved("the next unlock", next)
        assertNoKeystoreWork("the next unlock", next)
    }

    @Test fun moveWithoutAnUpgradedKey_neverTouchesTheLegacyKey() = runBlocking {
        // On the legacy key, in a later boot than its password copy, with PIN unlock on, on a
        // phone without a secure lock screen, where a quick copy that is sealed again may fall
        // back to the legacy key. No upgraded key can be made, and a get-or-create of the
        // legacy key would find none and replace it, as on API 26-30 after a failed load.
        val vaultKey = storeVault(Vault(quick = Quick.V1, withPin = true))
        nextBoot()
        secureLockScreen = false
        crypto.failUpgradedKey = true
        crypto.legacyKeyGetFindsNone = true
        val quickCopy = quickCopyOnDisk()
        val seen = seen()

        assertOpened("the unlock", unlock(), vaultKey)

        assertNothingSaved("the unlock", seen)
        assertNoKeystoreWork("the unlock", seen)
        assertEquals("The quick copy stays on the legacy key", quickCopy, quickCopyOnDisk())
        val legacyPair = copies.openQuickCopy().referenced
        assertTrue("The legacy key still opens the legacy pair, got $legacyPair", legacyPair is CopyOpen.Opened)
        assertArrayEquals("to the vault key", vaultKey, (legacyPair as CopyOpen.Opened).key.encoded)
        assertTrue(repositoryLogs().contains("No quick copy was sealed: ProviderException"))
        assertEquals("No save, so nothing was logged for one", emptyList<String>(), saveLogs())

        // Once an upgraded key can be made, the vault moves.
        crypto.failUpgradedKey = false
        restart()
        assertOpened("an unlock with an upgraded key", unlock(), vaultKey)
        assertQuickCopyOn("an unlock with an upgraded key", QuickPair.V2, vaultKey)
    }

    @Test fun staleV1Pair_rescuesBrokenV2() = runBlocking {
        // Moved to the upgraded key by an older version, which kept the legacy pair beside it,
        // and whose delete of the legacy key failed. From before the password copy, PIN on.
        val vaultKey = storeVault(Vault(quick = Quick.V2_WITH_STALE_V1, withPasswordCopy = false, withPin = true))
        val legacyPair = quickCopyOnDisk().filterKeys { it == SP_WRAPPED_KEY_CT || it == SP_WRAPPED_KEY_IV }
        crypto.loseAlias(KEYSTORE_ALIAS_V2)
        val seen = seen()

        assertOpened("the legacy pair opens the vault", unlock(), vaultKey)

        // Its key seals the password copy. The quick copy waits for an unlock whose password copy opened.
        assertEquals("One save", seen.saves + 1, prefs.commitCount)
        assertPasswordCopyOpensTo("the first unlock", vaultKey)
        assertNoKeystoreWork("the first unlock", seen)

        // The next unlock opens the password copy, which matches, and seals the quick copy again.
        assertSuccess("lock", repo.lock())
        val next = seen()
        assertOpened("the next unlock", unlock(), vaultKey)
        assertEquals("One save", next.saves + 1, prefs.commitCount)
        assertQuickCopyOn("the next unlock", QuickPair.V2, vaultKey)
        assertEquals("A new upgraded key", next.keysCreated + KEYSTORE_ALIAS_V2, crypto.keysCreated)
        assertEquals("Nothing deleted", next.keysDeleted, crypto.keysDeleted)
        assertEquals(
            "The legacy pair stays as it was",
            legacyPair,
            quickCopyOnDisk().filterKeys { it == SP_WRAPPED_KEY_CT || it == SP_WRAPPED_KEY_IV },
        )
    }

    @Test fun deleteThrows_unlockStillSucceeds() = runBlocking {
        val vaultKey = storeVault(Vault(quick = Quick.V1, withPin = true))
        nextBoot()
        val seen = seen()

        assertOpened("the unlock", unlock(), vaultKey)

        assertEquals("The move is saved", seen.saves + 1, prefs.commitCount)
        assertQuickCopyOn("the unlock", QuickPair.V2, vaultKey)
        assertEquals("The delete was tried", seen.keysDeleted + KEYSTORE_ALIAS_V1, crypto.keysDeleted)
        assertTrue(repositoryLogs().contains("Legacy vault key delete failed: KeyStoreException"))
        assertEquals("The unlock starts a sync", 1, sync.handed.size)
    }

    @Test fun commitFails_unlocks_noDeletes_noSync() = runBlocking {
        val vaultKey = storeVault(Vault(quick = Quick.V1, withPin = true))
        nextBoot()
        val stored = prefs.onDisk()
        val seen = seen()
        prefs.failNextCommit()

        assertOpened("the unlock", unlock(), vaultKey)

        assertTrue("The guard latches", guard.latched)
        assertEquals("The disk as it was", stored, prefs.onDisk())
        assertEquals("Memory put back", stored, prefs.all)
        assertEquals("Nothing deleted", seen.keysDeleted, crypto.keysDeleted)
        assertTrue("No sync", sync.handed.isEmpty())
        assertEquals(listOf("Unlock save failed: QUICK_COPY_MOVED"), saveLogs())

        // While latched, the next unlock in this process saves and seals nothing.
        assertSuccess("lock", repo.lock())
        val latched = seen()
        assertOpened("an unlock while latched", unlock(), vaultKey)
        assertNothingSaved("an unlock while latched", latched)
        assertNoKeystoreWork("an unlock while latched", latched)
        assertTrue("No sync", sync.handed.isEmpty())

        // After a restart the move is made.
        restart()
        assertOpened("an unlock after a restart", unlock(), vaultKey)
        assertQuickCopyOn("an unlock after a restart", QuickPair.V2, vaultKey)
        assertEquals("The delete comes after that save", seen.keysDeleted + KEYSTORE_ALIAS_V1, crypto.keysDeleted)
        assertEquals("A sync", 1, sync.handed.size)
    }

    @Test fun saveRefused_unlocks_noWrites_noSync() = runBlocking {
        // A PBKDF2 vault, whose unlock saves the Argon2id check. While the unlock derives that
        // check, after it found the guard clear, another save fails and latches the guard, so
        // the guard refuses the unlock's save.
        val vaultKey = storeVault(Vault(kdfVersion = KDF_LEGACY_PBKDF2, withPasswordCopy = false))
        val seen = seen()
        val argon2idCalls = crypto.argon2idCalls.get()
        val savesAfterTheLatch = AtomicInteger(-1)
        crypto.onDerivation = {
            if (savesAfterTheLatch.get() < 0 && crypto.argon2idCalls.get() > argon2idCalls) {
                prefs.failNextCommit()
                guard.commit(AuthChanges().putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, 1L))
                savesAfterTheLatch.set(prefs.commitCount)
            }
        }

        assertOpened("the unlock", unlock(), vaultKey)

        assertTrue("The guard latched", guard.latched)
        assertEquals("The unlock's save never ran", savesAfterTheLatch.get(), prefs.commitCount)
        assertEquals("The disk as it was", seen.disk, prefs.onDisk())
        assertEquals("Memory as the disk", prefs.onDisk(), prefs.all)
        assertNoKeystoreWork("the unlock", seen)
        assertTrue(repositoryLogs().contains("The unlock's save was refused: AuthStateReadOnly"))
        assertEquals(listOf("Unlock save failed: PASSWORD_CHECK_UPGRADED"), saveLogs())
        assertTrue("No sync", sync.handed.isEmpty())
    }

    // -- Vaults of older versions, unlocked across boots ---------------------------------------

    @Test fun olderVaults_firstAndLaterUnlocksAcrossBoots() = runBlocking {
        val kdfVersions = listOf(
            KDF_LEGACY_PBKDF2,
            KDF_LEGACY_ARGON2ID,
            KDF_V3_STANDARD,
            KDF_V3_STANDARD_PLUS,
            KDF_V3_HARDENED,
            KDF_V3_MAXIMUM,
            KDF_V3_CUSTOM,
        )
        for (kdfVersion in kdfVersions) {
            for (withSecretKey in listOf(false, true)) {
                // The Secret Key mixes into Argon2id only; no vault has it with a PBKDF2 check.
                if (withSecretKey && kdfVersion == KDF_LEGACY_PBKDF2) continue
                for (quick in listOf(Quick.V1, Quick.V2_WITH_STALE_V1)) {
                    for (withPin in listOf(false, true)) {
                        for (biometric in Biometric.entries) {
                            unlockAcrossBoots(
                                Vault(kdfVersion, withSecretKey, quick, withPasswordCopy = false, withPin = withPin),
                                biometric,
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * Stores [vault], from before the password copy, with the biometric setting [biometric],
     * and unlocks it three times, each time in a new process: twice in the boot in which it is
     * stored, then once in the next boot.
     */
    private suspend fun unlockAcrossBoots(vault: Vault, biometric: Biometric) {
        val what = "${vault.label}, ${biometric.label}"
        newDevice()
        val vaultKey = storeVault(vault)
        setBiometric(biometric)
        val stored = prefs.onDisk()
        val quickCopy = quickCopyOnDisk()

        // The first unlock stores the password copy, with the Argon2id check for a PBKDF2 vault.
        val first = seen()
        assertOpened("$what: the first unlock", unlock(), vaultKey, vault.withSecretKey)
        assertEquals("$what: the first unlock saves once", first.saves + 1, prefs.commitCount)
        assertPasswordCopyOpensTo("$what: the first unlock", vaultKey)
        assertEquals("$what: the boot stamp of that save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
        if (vault.kdfVersion == KDF_LEGACY_PBKDF2) {
            assertEquals("$what: the Argon2id check", KDF_LEGACY_ARGON2ID, prefs.onDisk()[SP_KDF_VERSION])
            assertNotEquals("$what: a new check", stored[SP_PASSWORD_VERIFIER], prefs.onDisk()[SP_PASSWORD_VERIFIER])
        } else {
            for (key in listOf(SP_PASSWORD_VERIFIER, SP_KDF_VERSION, SP_KDF_CUSTOM_M, SP_KDF_CUSTOM_T)) {
                assertEquals("$what: $key stays as it was", stored[key], prefs.onDisk()[key])
            }
        }
        assertEquals("$what: the quick copy stays as it was", quickCopy, quickCopyOnDisk())
        assertNoKeystoreWork("$what: the first unlock", first)
        assertEquals("$what: the first unlock starts a sync", 1, sync.handed.size)
        val afterTheFirst = prefs.onDisk()

        // No other unlock in that boot changes anything.
        laterInThisBoot()
        val second = seen()
        assertOpened("$what: an unlock later in that boot", unlock(), vaultKey, vault.withSecretKey)
        assertNothingSaved("$what: an unlock later in that boot", second)
        assertNoKeystoreWork("$what: an unlock later in that boot", second)
        assertEquals("$what: that unlock starts a sync", 1, sync.handed.size)

        // In the next boot the password copy is durable. The quick copy is removed while PIN and
        // biometric unlock are both off, and a vault on the legacy key moves to the upgraded key
        // while PIN or biometric unlock is on and neither setting failed to read.
        nextBoot()
        val disksAtDelete = disksAtEachDelete()
        val third = seen()
        assertOpened("$what: the first unlock of the next boot", unlock(), vaultKey, vault.withSecretKey)
        val removes = !vault.withPin && biometric == Biometric.OFF
        val moves = vault.quick == Quick.V1 && biometric != Biometric.UNREADABLE &&
            (vault.withPin || biometric == Biometric.ON)
        when {
            removes -> assertQuickCopyRemoved("$what: the removal", third, disksAtDelete)
            moves -> {
                assertEquals("$what: the move is saved once", third.saves + 1, prefs.commitCount)
                assertQuickCopyOn("$what: the move", QuickPair.V2, vaultKey)
                assertFalse("$what: the legacy pair is removed", prefs.onDisk().containsKey(SP_WRAPPED_KEY_CT))
                assertEquals("$what: a new upgraded key", third.keysCreated + KEYSTORE_ALIAS_V2, crypto.keysCreated)
                assertEquals(
                    "$what: the legacy key's delete",
                    third.keysDeleted + KEYSTORE_ALIAS_V1,
                    crypto.keysDeleted,
                )
            }
            else -> {
                assertNothingSaved("$what: the first unlock of the next boot", third)
                assertNoKeystoreWork("$what: the first unlock of the next boot", third)
                assertEquals("$what: as the first unlock left it", afterTheFirst, prefs.onDisk())
            }
        }
        assertPasswordCopyOpensTo("$what: the first unlock of the next boot", vaultKey)
        assertEquals("$what: that unlock starts a sync", 1, sync.handed.size)
    }

    // -- Helpers ---------------------------------------------------------------------------

    /** A copy that an unlock with the password copy opening has to seal. */
    private enum class QuickCopyDue(val label: String) {
        RESEAL("the quick copy's Keystore key is gone"),
        MOVE("the quick copy is on the legacy key in a later boot"),
    }

    /**
     * Stores a vault with its password copy, on which an unlock has the quick copy of [due] to
     * seal. Returns its key.
     */
    private suspend fun storeVaultWithAQuickCopyDue(due: QuickCopyDue, withPin: Boolean): ByteArray =
        when (due) {
            QuickCopyDue.RESEAL -> storeVault(Vault(withPin = withPin)).also { crypto.loseAlias(KEYSTORE_ALIAS_V2) }
            QuickCopyDue.MOVE -> storeVault(Vault(quick = Quick.V1, withPin = withPin)).also { nextBoot() }
        }

    /**
     * Stores a vault with its password copy, in this boot, with the PIN setting [withPin] and
     * the biometric setting [biometric], then unlocks it in the next boot. The quick copy, on
     * the upgraded key and whole, must stay as it is, and nothing may be saved.
     */
    private suspend fun assertALaterBootUnlockKeepsTheQuickCopy(what: String, withPin: Boolean, biometric: Biometric) {
        val vaultKey = storeVault(Vault(withPin = withPin))
        setBiometric(biometric)
        nextBoot()
        val quickCopy = quickCopyOnDisk()
        val seen = seen()

        assertOpened(what, unlock(), vaultKey)

        assertNothingSaved(what, seen)
        assertNoKeystoreWork(what, seen)
        assertEquals("$what: the quick copy stays as it was", quickCopy, quickCopyOnDisk())
        assertQuickCopyOn(what, QuickPair.V2, vaultKey)
    }

    private suspend fun unlock(): AppResult<Unit> = repo.unlockWithPassword(password.toCharArray())

    /**
     * Stores [vault] with the vault key [vaultKey], the way the version of 1Key that made it
     * left it, then starts 1Key on it. A password copy holds [passwordCopyKey], which only a
     * test of copies that disagree sets apart from [vaultKey]. Returns [vaultKey].
     */
    private suspend fun storeVault(
        vault: Vault,
        vaultKey: ByteArray = newVaultKey(),
        passwordCopyKey: ByteArray = vaultKey,
    ): ByteArray {
        require(vault.kdfVersion != KDF_LEGACY_PBKDF2 || (!vault.withSecretKey && !vault.withPasswordCopy)) {
            "No vault has a Secret Key or a password copy beside a PBKDF2 check"
        }
        if (vault.withSecretKey) keystoreSecretKey = secretKey.copyOf()
        val salt = crypto.generateSalt()
        val k = keyOfTheCheck(vault.kdfVersion, salt, if (vault.withSecretKey) secretKey else null)
        val sealed = crypto.encryptString("VALID", k)
        val verifier = encode(salt, sealed.ciphertext, sealed.iv)
        val edit = prefs.edit()
            .putBoolean(SP_SETUP_COMPLETE, true)
            .putString(SP_PASSWORD_VERIFIER, verifier)
            .putInt(SP_KDF_VERSION, vault.kdfVersion)
        if (vault.kdfVersion == KDF_V3_CUSTOM) {
            edit.putInt(SP_KDF_CUSTOM_M, CUSTOM_PARAMS.mCostKiB / 1024).putInt(SP_KDF_CUSTOM_T, CUSTOM_PARAMS.tCost)
        }
        val key = SecretKeySpec(vaultKey, "AES")
        if (vault.quick == Quick.V1 || vault.quick == Quick.V2_WITH_STALE_V1) {
            val wrapped = crypto.wrapKey(key, crypto.getOrCreateLegacyKeystoreKey())
            edit.putString(SP_WRAPPED_KEY_CT, encode(wrapped.ciphertext))
                .putString(SP_WRAPPED_KEY_IV, encode(wrapped.iv))
        }
        if (vault.quick == Quick.V2 || vault.quick == Quick.V2_WITH_STALE_V1) {
            val wrapped = crypto.wrapKey(key, crypto.createUpgradedKeystoreKey())
            edit.putString(SP_WRAPPED_KEY_CT_V2, encode(wrapped.ciphertext))
                .putString(SP_WRAPPED_KEY_IV_V2, encode(wrapped.iv))
                .putBoolean(SP_KEYSTORE_UPGRADED, true)
        }
        if (vault.withPasswordCopy) {
            val spec = PasswordCopySpec.forParams(vault.kdfVersion, paramsOf(vault.kdfVersion))
            val passwordCopy = copies.sealPasswordCopyOnly(k, verifier, spec, SecretKeySpec(passwordCopyKey, "AES"))
            edit.putString(SP_VK_PW_COPY, passwordCopy).putString(SP_VK_PW_SINCE, bootStamp.now())
        }
        if (vault.withSecretKey) {
            edit.putBoolean(SP_SECRET_KEY_ENABLED, true)
                .putString(SP_SECRET_KEY_WRAPPED, skWrapper.wrap(secretKey.copyOf(), 1))
                .putInt(SP_SK_ACTIVE_ALIAS_VERSION, 1)
        }
        if (vault.withPin) {
            // As setupPin stores it.
            val pinSalt = crypto.generateSalt()
            val pinKey = crypto.deriveKeyFromPasswordArgon2id(pin.toCharArray(), pinSalt)
            val pinCheck = crypto.encryptString("PIN_VALID", pinKey)
            edit.putString(SP_PIN_SALT, encode(pinSalt))
                .putString(SP_PIN_HASH, encode(pinCheck.ciphertext) + ":" + encode(pinCheck.iv))
                .putInt(SP_PIN_KDF_VERSION, KDF_LEGACY_ARGON2ID)
        }
        assertTrue("The vault must reach the disk", edit.commit())
        restart()
        return vaultKey
    }

    /** K of a password check of [kdfVersion] with [salt]: PBKDF2's for [KDF_LEGACY_PBKDF2], otherwise Argon2id's. */
    private fun keyOfTheCheck(kdfVersion: Int, salt: ByteArray, secretKey: ByteArray?): SecretKey = when {
        kdfVersion == KDF_LEGACY_PBKDF2 -> crypto.deriveKeyFromPassword(password.toCharArray(), salt)
        secretKey != null -> crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(
            password.toCharArray(),
            secretKey,
            salt,
            paramsOf(kdfVersion),
        )
        else -> crypto.deriveKeyFromPasswordArgon2id(password.toCharArray(), salt, paramsOf(kdfVersion))
    }

    /** The Argon2id parameters of [kdfVersion], with [CUSTOM_PARAMS] for [KDF_V3_CUSTOM]. */
    private fun paramsOf(kdfVersion: Int): KdfParams =
        kdfParamsForStoredVersion(kdfVersion) { CUSTOM_PARAMS.mCostKiB / 1024 to CUSTOM_PARAMS.tCost }

    /**
     * K as an unlock derives it from the stored state: from the password, and from the Secret
     * Key when [withTheSecretKey], with the salt of the stored check and the Argon2id parameters
     * of the stored kdf_version and custom values.
     */
    private fun storedK(withTheSecretKey: Boolean = prefs.getBoolean(SP_SECRET_KEY_ENABLED, false)): SecretKey {
        val salt = Base64.decode(storedCheck()[0], Base64.NO_WRAP)
        val params = kdfParamsForStoredVersion(prefs.getInt(SP_KDF_VERSION, KDF_LEGACY_PBKDF2)) {
            prefs.getInt(SP_KDF_CUSTOM_M, -1) to prefs.getInt(SP_KDF_CUSTOM_T, -1)
        }
        return if (withTheSecretKey) {
            val keystoreSecretKey = checkNotNull(keystoreSecretKey) { "The Keystore wraps no Secret Key" }
            crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(password.toCharArray(), keystoreSecretKey, salt, params)
        } else {
            crypto.deriveKeyFromPasswordArgon2id(password.toCharArray(), salt, params)
        }
    }

    /** Whether the stored password check opens to "VALID" under [k]. */
    private fun checkOpens(k: SecretKey): Boolean {
        val (_, ciphertext, iv) = storedCheck()
        val sealed = EncryptedData(Base64.decode(ciphertext, Base64.NO_WRAP), Base64.decode(iv, Base64.NO_WRAP))
        return runCatching { crypto.decryptString(sealed, k) }.getOrNull() == "VALID"
    }

    /** The three parts of the stored password check: salt, ciphertext and IV. */
    private fun storedCheck(): List<String> =
        checkNotNull(prefs.getString(SP_PASSWORD_VERIFIER, null)) { "No password check stored" }.split(":")
            .also { check(it.size == 3) { "The password check is not in three parts" } }

    /** Changes the last byte of the stored password copy, inside its tag, so that its tag fails. */
    private fun breakThePasswordCopy() {
        val blob = Base64.decode(checkNotNull(prefs.getString(SP_VK_PW_COPY, null)), Base64.NO_WRAP)
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 1).toByte()
        assertTrue(prefs.edit().putString(SP_VK_PW_COPY, Base64.encodeToString(blob, Base64.NO_WRAP)).commit())
    }

    /** Changes the last byte of the stored upgraded pair of the quick copy, inside its tag, so that its tag fails. */
    private fun breakTheTagOfTheUpgradedPair() {
        val sealed = Base64.decode(checkNotNull(prefs.getString(SP_WRAPPED_KEY_CT_V2, null)), Base64.NO_WRAP)
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 1).toByte()
        assertTrue(prefs.edit().putString(SP_WRAPPED_KEY_CT_V2, encode(sealed)).commit())
    }

    /** Stores [stamp] as the boot stamp of the password copy, vk_pw_since, on disk and in memory; null removes it. */
    private fun storeBootStamp(stamp: String?) {
        val edit = prefs.edit()
        if (stamp == null) edit.remove(SP_VK_PW_SINCE) else edit.putString(SP_VK_PW_SINCE, stamp)
        assertTrue("The boot stamp must reach the disk", edit.commit())
    }

    /** Sets the biometric setting in the DataStore; an unreadable one fails every read from now on. */
    private suspend fun setBiometric(biometric: Biometric) {
        dataStore.edit { it[KEY_BIOMETRIC_ENABLED] = biometric != Biometric.OFF }
        biometricReadsFail = biometric == Biometric.UNREADABLE
        dataStore.readsFail = biometricReadsFail
    }

    private fun newVaultKey(): ByteArray = ByteArray(32).also(SecureRandom()::nextBytes)

    /** Each part as Base64 (NO_WRAP), joined with ':'. */
    private fun encode(vararg parts: ByteArray): String =
        parts.joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }

    /** The five keys of the quick copy that the disk holds: both pairs and ks_upgraded. */
    private fun quickCopyOnDisk(): Map<String, Any> = prefs.onDisk().filterKeys { it in QUICK_COPY_KEYS }

    /** What the doubles held at one moment. */
    private class Seen(
        val disk: Map<String, Any>,
        val saves: Int,
        val keysCreated: List<String>,
        val keysDeleted: List<String>,
    )

    private fun seen() = Seen(prefs.onDisk(), prefs.commitCount, crypto.keysCreated, crypto.keysDeleted)

    /** No save since [seen], and memory holds what the disk holds. */
    private fun assertNothingSaved(what: String, seen: Seen) {
        assertEquals("$what: no save", seen.saves, prefs.commitCount)
        assertEquals("$what: the disk as it was", seen.disk, prefs.onDisk())
        assertEquals("$what: memory as the disk", prefs.onDisk(), prefs.all)
    }

    /** No Keystore key made or deleted since [seen]. */
    private fun assertNoKeystoreWork(what: String, seen: Seen) {
        assertEquals("$what: no Keystore key made", seen.keysCreated, crypto.keysCreated)
        assertEquals("$what: no Keystore key deleted", seen.keysDeleted, crypto.keysDeleted)
    }

    /** From now on, what the disk holds at each Keystore delete, in order. */
    private fun disksAtEachDelete(): List<Map<String, Any>> {
        val disks = CopyOnWriteArrayList<Map<String, Any>>()
        crypto.onDelete = { disks += prefs.onDisk() }
        return disks
    }

    /**
     * Since [seen], one save removed the whole quick copy and changed nothing else, no Keystore
     * key was made, and then the delete of both Keystore keys of the quick copy was asked for,
     * the legacy key's first. [disksAtDelete], from [disksAtEachDelete], shows that each delete
     * came after that save reached storage.
     */
    private fun assertQuickCopyRemoved(what: String, seen: Seen, disksAtDelete: List<Map<String, Any>>) {
        assertEquals("$what: one save", seen.saves + 1, prefs.commitCount)
        assertEquals(
            "$what: the whole quick copy removed in it, and nothing else changed",
            seen.disk - QUICK_COPY_KEYS,
            prefs.onDisk(),
        )
        assertEquals("$what: memory as the disk", prefs.onDisk(), prefs.all)
        assertEquals("$what: no Keystore key made", seen.keysCreated, crypto.keysCreated)
        assertEquals(
            "$what: the delete of both Keystore keys",
            seen.keysDeleted + listOf(KEYSTORE_ALIAS_V1, KEYSTORE_ALIAS_V2),
            crypto.keysDeleted,
        )
        assertEquals(
            "$what: each delete came after the save reached storage",
            List(2) { prefs.onDisk() },
            disksAtDelete,
        )
    }

    private fun assertOpened(
        what: String,
        result: AppResult<Unit>,
        vaultKey: ByteArray,
        withSecretKey: Boolean = false,
    ) {
        assertTrue("$what: expected success, got $result", result is AppResult.Success)
        assertTrue("$what: the vault must be open", keyHolder.isUnlocked())
        assertArrayEquals("$what: with its own key", vaultKey, keyHolder.requireKey().encoded)
        if (withSecretKey) {
            assertArrayEquals("$what: the Secret Key must be held", secretKey, skHolder.withBytes { it.copyOf() })
        } else {
            assertFalse("$what: no Secret Key may be held", skHolder.isPresent())
        }
    }

    /** The unlock failed with [text], not as a wrong password, and opened nothing. */
    private fun assertNotOpened(what: String, result: AppResult<Unit>, text: String) {
        assertTrue("$what: expected an error, got $result", result is AppResult.Error)
        val failure = (result as AppResult.Error).exception
        assertFalse("$what: not a wrong password, got $failure", failure.isWrongCredential())
        assertEquals("$what: the text", text, result.message)
        assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())
        assertFalse("$what: no Secret Key is held", skHolder.isPresent())
        assertTrue("$what: no sync", sync.handed.isEmpty())
    }

    /** The unlock failed as [expected] does: an [AuthFailure] of its class, with its text. */
    private fun assertFailure(what: String, result: AppResult<Unit>, expected: AuthFailure) {
        assertTrue("$what: expected an error, got $result", result is AppResult.Error)
        val failure = (result as AppResult.Error).exception
        assertEquals("$what: the failure", expected.javaClass, failure.javaClass)
        assertEquals("$what: the text", expected.message, result.message)
    }

    private fun assertSuccess(what: String, result: AppResult<*>) {
        assertTrue("$what: expected success, got $result", result is AppResult.Success)
    }

    /** The stored password copy opens with [storedK] to [vaultKey]. */
    private fun assertPasswordCopyOpensTo(what: String, vaultKey: ByteArray) {
        assertTrue("$what: a password copy on disk", prefs.onDisk().containsKey(SP_VK_PW_COPY))
        val opened = copies.openPasswordCopy(storedK())
        assertTrue("$what: the password copy must open, got $opened", opened is CopyOpen.Opened)
        assertArrayEquals("$what: to the vault key", vaultKey, (opened as CopyOpen.Opened).key.encoded)
    }

    /** The stored password copy does not open with K from the password alone. */
    private fun assertNeedsTheSecretKey(what: String) {
        val opened = copies.openPasswordCopy(storedK(withTheSecretKey = false))
        assertEquals("$what: not without the Secret Key", CopyOpen.Broken(clearly = true, BrokenReason.TAG), opened)
    }

    /** The disk names [pair] as the quick copy in use, and it opens to [vaultKey]. */
    private fun assertQuickCopyOn(what: String, pair: QuickPair, vaultKey: ByteArray) {
        assertEquals("$what: ks_upgraded on disk", pair == QuickPair.V2, prefs.onDisk()[SP_KEYSTORE_UPGRADED])
        val quickCopy = copies.openQuickCopy()
        assertEquals("$what: the quick copy in use", pair, quickCopy.referencedPair)
        val opened = quickCopy.referenced
        assertTrue("$what: it must open, got $opened", opened is CopyOpen.Opened)
        assertArrayEquals("$what: to the vault key", vaultKey, (opened as CopyOpen.Opened).key.encoded)
    }

    private fun repositoryLogs(): List<String> = ShadowLog.getLogsForTag("AuthRepositoryImpl").map { it.msg }

    /** The log lines of the unlock saves: what each one stored, and whether it reached storage. */
    private fun saveLogs(): List<String> = repositoryLogs().filter { it.startsWith("Unlock save") }

    /** A new device with nothing stored, an empty Keystore, and 1Key started on it. Its logs start empty. */
    private suspend fun newDevice() {
        ShadowLog.clear()
        prefs = SimulatedDiskPrefs()
        authPrefs = PinReadFailingPrefs(prefs)
        crypto = UnlockCrypto()
        bootStamp = FakeBootStamp(context)
        keystoreSecretKey = null
        biometricReadsFail = false
        secureLockScreen = true
        // DataStore creates the file on first write, so it must not exist yet.
        val file = File(tempFolder.root, "password_unlock_${devices++}.preferences_pb")
        dataStore = FlakyDataStore(PreferenceDataStoreFactory.create(scope = newScope(), produceFile = { file }))
        startProcess()
    }

    /** Restarts 1Key on the device: memory is read again from the disk. */
    private suspend fun restart() {
        prefs.restart()
        startProcess()
    }

    /** Later in this boot: the clock has moved on a minute, and 1Key has restarted. */
    private suspend fun laterInThisBoot() {
        val (bootCount, elapsed) = bootStamp.stamp.split(':')
        bootStamp.stamp = "$bootCount:${elapsed.toLong() + 60_000}"
        restart()
    }

    /** The device restarts: the next boot count, a clock that starts again, and 1Key started anew. */
    private suspend fun nextBoot() {
        bootStamp.stamp = "${bootStamp.stamp.substringBefore(':').toInt() + 1}:60000"
        restart()
    }

    /**
     * Starts a process on the device as it is: a new guard, repository and in-memory state, with
     * the Secret Key that the Keystore keeps. Waits for its start-up work, which reads the
     * DataStore, and only then fails the reads of the biometric setting when they are to fail.
     */
    private suspend fun startProcess() {
        dataStore.readsFail = false
        guard = AuthStoreGuard(authPrefs)
        skWrapper = InMemorySkWrapper(authPrefs, guard)
        keystoreSecretKey?.let { skWrapper.wrap(it, 1) }
        copies = VaultKeyCopies(authPrefs, crypto, Build.VERSION.SDK_INT) { secureLockScreen }
        keyHolder = VaultKeyHolder()
        skHolder = SecretKeyHolder()
        sync = KeepingSync()
        val appScope = newScope()
        repo = AuthRepositoryImpl(
            dataStore = dataStore,
            authPrefs = authPrefs,
            guard = guard,
            crypto = crypto,
            vaultKeyCopies = copies,
            bootStamp = bootStamp,
            keyHolder = keyHolder,
            vaultVersionTracker = VaultVersionTracker(dataStore),
            syncEngine = sync,
            kdfMigrator = KdfMigrator(
                authPrefs, crypto, FixedCapacity(context), skWrapper, guard,
                copies, keyHolder, bootStamp,
            ),
            secretKeyWrapper = skWrapper,
            secretKeyHolder = skHolder,
            appScope = appScope,
        )
        appScope.coroutineContext.job.children.toList().forEach { it.join() }
        dataStore.readsFail = biometricReadsFail
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    /** A scope whose dispatcher drops every task, so that nothing launched in it ever runs. */
    private fun scopeThatNeverRuns() =
        CoroutineScope(SupervisorJob() + Executor { }.asCoroutineDispatcher()).also { scopes += it }

    /**
     * [TestCrypto] with a K that depends on the Argon2id parameters, as in
     * AuthRepositoryPasswordCopySignUpTest: the two derivations that take them also hash every
     * field of the [KdfParams] into K, so a check or copy made with other parameters than those
     * that the stored kdf_version stands for opens neither in the unlock nor with [storedK].
     *
     * While [passwordCopyOpenError] is set, each decryption with an AAD, which in an unlock
     * only the password copy has, throws it: a failure that is not a tag failure. [onDelete]
     * runs at each Keystore delete, before the delete is tried. While [legacyKeyGetFindsNone]
     * is set, each get-or-create of the legacy key finds no key under its alias, as a load
     * whose call to the keystore service fails does on API 26-30, and generates a new key in
     * place of the one there. While [keystoreLoadError] is set, each load of a Keystore key
     * throws it, as a keystore service that cannot be reached for now does.
     */
    private class UnlockCrypto : TestCrypto() {
        @Volatile var passwordCopyOpenError: Exception? = null
        @Volatile var onDelete: ((alias: String) -> Unit)? = null
        @Volatile var legacyKeyGetFindsNone = false
        @Volatile var keystoreLoadError: Exception? = null

        override fun deriveKeyFromPasswordArgon2id(password: CharArray, salt: ByteArray, params: KdfParams): SecretKey =
            withParams(super.deriveKeyFromPasswordArgon2id(password, salt, params), params)

        override fun deriveKeyFromPasswordWithSecretKeyArgon2id(
            password: CharArray,
            secretKey: ByteArray,
            salt: ByteArray,
            params: KdfParams,
        ): SecretKey =
            withParams(super.deriveKeyFromPasswordWithSecretKeyArgon2id(password, secretKey, salt, params), params)

        override fun decrypt(data: EncryptedData, key: SecretKey, aad: ByteArray?): ByteArray {
            if (aad != null) passwordCopyOpenError?.let { throw it }
            return super.decrypt(data, key, aad)
        }

        override fun deleteKeystoreKey(alias: String) {
            onDelete?.invoke(alias)
            super.deleteKeystoreKey(alias)
        }

        override fun getOrCreateLegacyKeystoreKey(): SecretKey {
            if (legacyKeyGetFindsNone && keyUnder(KEYSTORE_ALIAS_V1) != null) falseMissing(KEYSTORE_ALIAS_V1)
            return super.getOrCreateLegacyKeystoreKey()
        }

        override fun loadKeystoreKey(alias: String): SecretKey? {
            keystoreLoadError?.let { throw it }
            return super.loadKeystoreKey(alias)
        }

        /** A key made with SHA-256 from [key]'s bytes and every field of [params]. */
        private fun withParams(key: SecretKey, params: KdfParams): SecretKey {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(key.encoded)
            for (field in intArrayOf(params.mCostKiB, params.tCost, params.parallelism, params.hashLengthBytes)) {
                digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(field).array())
            }
            return SecretKeySpec(digest.digest(), "AES")
        }
    }

    /** The DataStore of the device. While [readsFail] is set, each read of its data throws an IOException. */
    private class FlakyDataStore(private val store: DataStore<Preferences>) : DataStore<Preferences> {
        @Volatile var readsFail = false

        override val data: Flow<Preferences> = flow {
            if (readsFail) throw IOException("Simulated: the DataStore cannot be read")
            emitAll(store.data)
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            store.updateData(transform)
    }

    /**
     * The auth store as the repository sees it: [store] itself, except that while [pinReadsFail]
     * is set, the question whether it holds a PIN check throws SecurityException, as a read from
     * an auth store whose key cannot be used would.
     */
    private class PinReadFailingPrefs(private val store: SimulatedDiskPrefs) : SharedPreferences by store {
        @Volatile var pinReadsFail = false

        override fun contains(key: String): Boolean {
            if (pinReadsFail && key == SP_PIN_HASH) throw SecurityException("Simulated: the auth store cannot be read")
            return store.contains(key)
        }
    }

    private companion object {
        /** The custom strength of the vaults of [KDF_V3_CUSTOM]: 96 MiB and 4 iterations. */
        val CUSTOM_PARAMS = KdfParams(mCostKiB = 96 * 1024, tCost = 4, parallelism = 1)

        val QUICK_COPY_KEYS = setOf(
            SP_WRAPPED_KEY_CT,
            SP_WRAPPED_KEY_IV,
            SP_WRAPPED_KEY_CT_V2,
            SP_WRAPPED_KEY_IV_V2,
            SP_KEYSTORE_UPGRADED,
        )

        /** The two keys of the quick copy's pair on the legacy Keystore key. */
        val LEGACY_PAIR = setOf(SP_WRAPPED_KEY_CT, SP_WRAPPED_KEY_IV)

        /** The two keys of the quick copy's pair on the upgraded Keystore key. */
        val UPGRADED_PAIR = setOf(SP_WRAPPED_KEY_CT_V2, SP_WRAPPED_KEY_IV_V2)
    }
}
