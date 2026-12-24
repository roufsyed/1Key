package com.roufsyed.onekey.core.data.repository

import android.app.Application
import android.content.Context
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
import com.roufsyed.onekey.core.security.PasswordCopyProof
import com.roufsyed.onekey.core.security.PasswordCopyProofException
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
import com.roufsyed.onekey.testing.Gate
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.KeepingSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * The master password change with the two stored copies of the vault key: the password copy
 * (vk_pw_copy), which K from the master password, and from the Secret Key when the vault has
 * one, opens, and the quick copy, which a Keystore key opens. The change checks the old password
 * first, with its one read of the Secret Key, then takes the vault key from the password copy,
 * else the quick copy, else the key held, and stops with nothing saved when any two of these
 * disagree or none is there. Then one guarded save stores the new password check and a new
 * password copy, both from one derivation of K from the new password, with the kdf_version, and
 * with the boot stamp of that save (vk_pw_since) when the vault key did not come from the
 * password copy. The vault version moves only after that save. After a change, the new password
 * opens the vault through the password copy alone.
 *
 * The PIN set takes the vault key from the key held, so a locked vault gets no PIN. A pair of the
 * quick copy that opens must hold the key held, and a pair in use that opens stays as it is. When
 * no quick copy is stored, one of the key held is sealed in the PIN's save, and the PIN then opens
 * the vault. A pair in use that is missing or clearly broken is never sealed again, also when the
 * other pair opens: without a password copy the PIN set fails, and with one only the PIN is saved.
 * A quick copy that fails for a reason that may pass is not repaired either, and the PIN is saved.
 *
 * A turn-on of biometric unlock checks the master password of the open vault, and fails on a
 * locked vault, which it never opens. One guarded save then stores what a master-password unlock
 * repairs, with biometric unlock counting as on: a password copy that is missing or clearly broken
 * is sealed again, and so is such a quick copy, but only in a turn-on in which the password copy
 * opened. Only after that save, still under the auth lock, is the setting saved, so a
 * master-password unlock at the same time waits for both, and the biometric unlock then opens the
 * vault. A copy that opens to another key than the key held, a quick copy in use that stays
 * missing or clearly broken, and a setting that cannot be saved each fail the turn-on, with the
 * setting as it was. A turn-off saves the setting alone, and tells whether the quick copy now
 * waits for a master-password unlock to remove it: while PIN unlock is off too.
 *
 * The PIN removal checks the master password of the open vault, and fails on a locked vault,
 * which it never opens. One guarded save then removes the PIN check and stores what a
 * master-password unlock repairs in the password copy: a password copy that is missing or
 * clearly broken is sealed again, and a PBKDF2 check moves to Argon2id with a new one. When that
 * seal fails, the save removes the PIN check alone. While biometric unlock is off, the same save
 * removes the whole quick copy once the password copy is from an earlier boot and opened in the
 * removal, and the quick copy opened to the same key or never opens again; only after that save
 * are the Keystore keys of both pairs deleted. Otherwise the quick copy stays as it is, and no
 * Keystore key is deleted (A4); none is ever made. The removal tells whether the quick copy then
 * waits for a master-password unlock to remove it. A wrong password, a copy that opens to another
 * key than the key held, and a save that fails each leave everything as it was, and no removal
 * starts a sync.
 *
 * Runs the real repository and the real [VaultKeyCopies] on [SimulatedDiskPrefs], which keeps
 * memory and disk apart and counts the saves, with [FlowsCrypto], a [TestCrypto] whose K depends
 * on the Argon2id parameters, for the Keystore keys and Argon2id, [InMemorySkWrapper] for the
 * Secret Key wrap, [FakeBootStamp] for the boot stamps, [KeepingSync] for the sync and
 * [WatchedDataStore] around the DataStore, which counts its saves and can fail one. Each vault is
 * stored the way the version of 1Key that made it left it, and 1Key is then started on it. A
 * restart of the phone is a higher boot count and a clock that starts again, and it starts 1Key
 * anew.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthRepositoryPasswordCopyFlowsTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private val scopes = mutableListOf<CoroutineScope>()
    private var devices = 0

    // One device; newDevice() replaces them all.
    private lateinit var prefs: SimulatedDiskPrefs
    private lateinit var crypto: FlowsCrypto
    private lateinit var dataStore: WatchedDataStore
    private lateinit var bootStamp: FakeBootStamp

    /** The Secret Key that the Keystore of the device keeps wrapped, across restarts; null when none. */
    private var keystoreSecretKey: ByteArray? = null

    /** The API level that [VaultKeyCopies] goes by from the next start of 1Key: Robolectric's unless a test sets it. */
    private var sdkInt = Build.VERSION.SDK_INT

    /** Whether the device has a secure lock screen, as [VaultKeyCopies] asks when it seals a quick copy. */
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
    private val newPassword = "staple battery horse"
    private val wrongPassword = "correct horse battery staple"
    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 7 + 3).toByte() }
    private val pin = "246810"

    /** The text of a PIN set that cannot go ahead. */
    private val pinNotSet = "Could not set the PIN. Nothing was changed."

    /** The text of a turn-on of biometric unlock that cannot go ahead. */
    private val biometricNotOn = "Could not turn on biometric unlock. Try again."

    /** The text of a PIN removal that cannot go ahead. */
    private val pinNotRemoved = "Could not remove the PIN. Nothing was changed."

    /** Which pairs of the quick copy a stored vault has. */
    private enum class Quick(val label: String) {
        NONE("no quick copy"),
        V1("the quick copy on the legacy Keystore key"),
        V2("the quick copy on the upgraded Keystore key"),
    }

    /**
     * A vault as a version of 1Key left it in the auth store.
     *
     * @property kdfVersion the stored kdf_version. [KDF_LEGACY_PBKDF2] is the PBKDF2 check of the
     *   oldest versions, which never comes with a Secret Key or a password copy;
     *   [KDF_V3_CUSTOM] comes with the custom values of [CUSTOM_PARAMS].
     * @property withPasswordCopy whether the vault has a password copy, with the boot stamp of
     *   the moment it is stored. Vaults made before the password copy have none.
     */
    private data class Vault(
        val kdfVersion: Int = KDF_LEGACY_ARGON2ID,
        val withSecretKey: Boolean = false,
        val quick: Quick = Quick.V2,
        val withPasswordCopy: Boolean = true,
    ) {
        val label: String
            get() = "kdf_version $kdfVersion, " +
                (if (withSecretKey) "with a Secret Key, " else "without a Secret Key, ") +
                "${quick.label}, " +
                (if (withPasswordCopy) "with a password copy" else "without a password copy")
    }

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        runBlocking { newDevice() }
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    // -- The change locks the password copy with the new password -----------------------

    @Test fun changePassword_relocksInSameCommit() = runBlocking {
        // A locked vault with both copies, from an earlier boot.
        val vaultKey = storeVault(Vault())
        nextBoot()
        val oldK = kOf(password)
        val stamp = prefs.onDisk()[SP_VK_PW_SINCE]
        val before = seen()
        val version = vaultVersion()

        assertSuccess("the change", changePassword())

        assertEquals("One save", before.saves + 1, prefs.commitCount)
        assertEquals(
            "The new check and the new password copy, both in that save",
            setOf(SP_PASSWORD_VERIFIER, SP_VK_PW_COPY),
            changedKeys(before.disk, prefs.onDisk()),
        )
        assertEquals(
            "The vault key came from the password copy, so its boot stamp stays",
            stamp,
            prefs.onDisk()[SP_VK_PW_SINCE],
        )
        assertEquals(
            "The quick copy stays as it was",
            before.disk.filterKeys { it in QUICK_COPY_KEYS },
            quickCopyOnDisk(),
        )
        assertNoKeystoreWork("the change", before)
        assertEquals("The vault version moves once", version + 1, vaultVersion())
        assertFalse("The change does not open the vault", keyHolder.isUnlocked())

        // With the quick copy gone and no key held, the new password opens the vault through
        // the password copy alone, and the old password is wrong.
        removeTheQuickCopy()
        assertOpened("the new password, through the password copy alone", unlock(newPassword), vaultKey)
        assertSuccess("lock", repo.lock())
        assertFailure("the old password", unlock(password), AuthFailure.WrongMasterPassword())

        assertTrue("The new check opens with K from the new password", checkOpens(kOf(newPassword)))
        assertPasswordCopyOpensTo("the new password copy", vaultKey, newPassword)
        assertEquals(
            "K from the old password opens the password copy no more",
            CopyOpen.Broken(clearly = true, BrokenReason.TAG),
            copies.openPasswordCopy(oldK),
        )
    }

    @Test fun changePasswordCommitFails_oldPasswordOpens_noCount() = runBlocking {
        // AE3, CE4: the save of the change does not reach storage.
        val vaultKey = storeVault(Vault())
        val stored = prefs.onDisk()
        val version = vaultVersion()
        prefs.failNextCommit()

        val result = changePassword()

        assertFailure("the change", result, AuthFailure.AuthStorageWrite())
        assertFalse("Not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
        assertTrue("The guard latches", guard.latched)
        assertEquals("The disk as it was", stored, prefs.onDisk())
        assertEquals("Memory put back", stored, prefs.all)
        assertEquals("The vault version does not move", version, vaultVersion())

        // The old password still opens the vault, and the new one is wrong.
        assertPasswordCopyOpensTo("the password copy", vaultKey, password)
        assertFailure("the new password", unlock(newPassword), AuthFailure.WrongMasterPassword())
        assertOpened("the old password", unlock(password), vaultKey)

        // Also through the password copy alone, after a restart.
        removeTheQuickCopy()
        assertOpened("the old password, through the password copy alone", unlock(password), vaultKey)
    }

    @Test fun changePassword_legacy_writesFirstCopy() = runBlocking {
        // Edge case 44: vaults from before the password copy, with a PBKDF2 check on the legacy
        // Keystore key and with an Argon2id check on the upgraded one, locked; and the second one
        // open, as a PIN or biometric unlock leaves it: such an unlock opens the vault from the
        // quick copy and seals no password copy.
        class Case(val vault: Vault, val open: Boolean)
        val cases = listOf(
            Case(Vault(kdfVersion = KDF_LEGACY_PBKDF2, quick = Quick.V1, withPasswordCopy = false), open = false),
            Case(Vault(kdfVersion = KDF_LEGACY_ARGON2ID, withPasswordCopy = false), open = false),
            Case(Vault(kdfVersion = KDF_LEGACY_ARGON2ID, withPasswordCopy = false), open = true),
        )
        for (case in cases) {
            val vault = case.vault
            val what = "${vault.label}, ${if (case.open) "open" else "locked"}"
            newDevice()
            val vaultKey = storeVault(vault)
            nextBoot()
            if (case.open) keyHolder.setKey(SecretKeySpec(vaultKey, "AES"))
            val held = if (case.open) keyHolder.requireKey() else null
            val before = seen()
            val version = vaultVersion()

            assertSuccess(what, changePassword())

            assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
            val kdfVersionMoves = vault.kdfVersion == KDF_LEGACY_PBKDF2
            assertEquals(
                "$what: the new check, its kdf_version when it moves, the first password copy and its boot stamp",
                setOf(SP_PASSWORD_VERIFIER, SP_VK_PW_COPY, SP_VK_PW_SINCE) +
                    (if (kdfVersionMoves) setOf(SP_KDF_VERSION) else emptySet()),
                changedKeys(before.disk, prefs.onDisk()),
            )
            assertEquals("$what: the Argon2id check", KDF_LEGACY_ARGON2ID, prefs.onDisk()[SP_KDF_VERSION])
            assertEquals("$what: the boot stamp of that save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
            assertTrue("$what: the new check opens with K from the new password", checkOpens(kOf(newPassword)))
            assertPasswordCopyOpensTo(what, vaultKey, newPassword)
            assertEquals(
                "$what: the quick copy stays as it was",
                before.disk.filterKeys { it in QUICK_COPY_KEYS },
                quickCopyOnDisk(),
            )
            assertNoKeystoreWork(what, before)
            assertEquals("$what: the vault version moves once", version + 1, vaultVersion())
            if (held == null) {
                assertFalse("$what: the change does not open the vault", keyHolder.isUnlocked())
            } else {
                assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
            }

            removeTheQuickCopy()
            assertOpened("$what: the new password, through the password copy alone", unlock(newPassword), vaultKey)
        }
    }

    @Test fun changePassword_secretKey_newCopyOpensOnlyWithTheNewPasswordAndTheSecretKey() = runBlocking {
        val vaultKey = storeVault(Vault(withSecretKey = true))
        val oldK = kOf(password)
        val reads = skWrapper.unwrapped.size

        assertSuccess("the change", changePassword())

        assertEquals("The Secret Key is read once", reads + 1, skWrapper.unwrapped.size)
        assertTrue("And zeroed", skWrapper.unwrapped.all { copy -> copy.all { it == 0.toByte() } })
        assertTrue("The new check opens with K from the new password and the Secret Key", checkOpens(kOf(newPassword)))
        assertFalse("Not without the Secret Key", checkOpens(kOf(newPassword, withTheSecretKey = false)))
        assertPasswordCopyOpensTo("the new password copy", vaultKey, newPassword)
        val tagFails = CopyOpen.Broken(clearly = true, BrokenReason.TAG)
        assertEquals(
            "Not with K from the new password alone",
            tagFails,
            copies.openPasswordCopy(kOf(newPassword, withTheSecretKey = false)),
        )
        assertEquals("Not with K from the old password", tagFails, copies.openPasswordCopy(oldK))

        removeTheQuickCopy()
        assertOpened(
            "the new password, through the password copy alone",
            unlock(newPassword),
            vaultKey,
            withSecretKey = true,
        )
    }

    @Test fun changePassword_keepsTheEncryptionStrength() = runBlocking {
        // The four presets, and a custom strength with values above every preset's.
        val kdfVersions = listOf(KDF_V3_STANDARD, KDF_V3_STANDARD_PLUS, KDF_V3_HARDENED, KDF_V3_MAXIMUM, KDF_V3_CUSTOM)
        for (kdfVersion in kdfVersions) {
            val what = "kdf_version $kdfVersion"
            newDevice()
            val vaultKey = storeVault(Vault(kdfVersion = kdfVersion))
            val before = seen()

            assertSuccess(what, changePassword())

            assertEquals("$what: kept", kdfVersion, prefs.onDisk()[SP_KDF_VERSION])
            val expectedCustomValues = if (kdfVersion == KDF_V3_CUSTOM) {
                mapOf(SP_KDF_CUSTOM_M to CUSTOM_PARAMS.mCostKiB / 1024, SP_KDF_CUSTOM_T to CUSTOM_PARAMS.tCost)
            } else {
                emptyMap()
            }
            assertEquals("$what: the custom values as they were", expectedCustomValues, customValuesOnDisk())
            assertEquals(
                "$what: only the check and the password copy are saved",
                setOf(SP_PASSWORD_VERIFIER, SP_VK_PW_COPY),
                changedKeys(before.disk, prefs.onDisk()),
            )
            // K depends on the parameters, so these open only when the change used those of
            // the stored kdf_version and custom values.
            assertTrue("$what: the new check opens with K from the new password", checkOpens(kOf(newPassword)))
            assertPasswordCopyOpensTo(what, vaultKey, newPassword)

            removeTheQuickCopy()
            assertOpened("$what: the new password, through the password copy alone", unlock(newPassword), vaultKey)
        }
    }

    // -- Where the vault key came from ------------------------------------------------------

    @Test fun changePassword_bootStampOnlyWhenTheKeyDidNotComeFromThePasswordCopy() = runBlocking {
        // From the password copy, on a locked vault with and without the quick copy, and on an
        // open vault: the boot stamp stays.
        class FromPasswordCopy(val what: String, val vault: Vault, val open: Boolean)
        val fromPasswordCopy = listOf(
            FromPasswordCopy("both copies, locked", Vault(), open = false),
            FromPasswordCopy("the password copy alone, locked", Vault(quick = Quick.NONE), open = false),
            FromPasswordCopy("both copies, open", Vault(), open = true),
        )
        for (case in fromPasswordCopy) {
            val what = "from the password copy, ${case.what}"
            newDevice()
            val vaultKey = storeVault(case.vault)
            if (case.open) assertOpened("$what: the unlock", unlock(password), vaultKey)
            val stamp = prefs.onDisk()[SP_VK_PW_SINCE]
            // Later in this boot, without a restart, so that an open vault stays open.
            bootStamp.stamp = "7:3660000"

            assertSuccess(what, changePassword())

            assertEquals("$what: the boot stamp stays", stamp, prefs.onDisk()[SP_VK_PW_SINCE])
            assertNotEquals("$what: not the stamp of this moment", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
            assertPasswordCopyOpensTo(what, vaultKey, newPassword)
        }

        // From the quick copy: a password copy whose tag fails.
        newDevice()
        var vaultKey = storeVault(Vault())
        breakThePasswordCopy()
        nextBoot()
        assertSuccess("from the quick copy", changePassword())
        assertEquals("From the quick copy: the boot stamp of the save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
        assertPasswordCopyOpensTo("from the quick copy", vaultKey, newPassword)

        // From the quick copy: a password copy that fails to open for a reason that may pass,
        // which the change replaces all the same.
        newDevice()
        vaultKey = storeVault(Vault())
        nextBoot()
        val quickCopyBefore = quickCopyOnDisk()
        crypto.nextPasswordCopyOpenError = IllegalStateException("Simulated: the copy cannot be opened now")
        val notClearly = "from the quick copy, the password copy not clearly broken"
        assertSuccess(notClearly, changePassword())
        assertNull("$notClearly: the change's open of the password copy failed", crypto.nextPasswordCopyOpenError)
        assertEquals("$notClearly: the boot stamp of the save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
        assertPasswordCopyOpensTo(notClearly, vaultKey, newPassword)
        assertEquals("$notClearly: the quick copy stays as it was", quickCopyBefore, quickCopyOnDisk())

        // From the key held: an open vault whose two copies both fail to open.
        newDevice()
        vaultKey = storeVault(Vault())
        assertOpened("the unlock", unlock(password), vaultKey)
        val held = keyHolder.requireKey()
        breakThePasswordCopy()
        crypto.loseAlias(KEYSTORE_ALIAS_V2)
        bootStamp.stamp = "7:3660000"
        assertSuccess("from the key held", changePassword())
        assertTrue(
            "From the key held: its log line, got ${repositoryLogs()}",
            repositoryLogs().contains("No stored copy of the vault key opened: the password change uses the key held"),
        )
        assertSame("The open vault keeps the key it holds", held, keyHolder.requireKey())
        assertEquals("From the key held: the boot stamp of the save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
        assertPasswordCopyOpensTo("from the key held", vaultKey, newPassword)
    }

    @Test fun changePassword_copiesDisagree_storedCopyMismatch_nothingSaved() = runBlocking {
        class Case(val what: String, val vault: Vault, val passwordCopyDiffers: Boolean, val held: Held)
        val cases = listOf(
            Case("the two copies disagree, locked", Vault(), passwordCopyDiffers = true, held = Held.NONE),
            Case(
                "the two copies disagree, open with the quick copy's key",
                Vault(),
                passwordCopyDiffers = true,
                held = Held.THE_VAULT_KEY,
            ),
            Case(
                "the two copies disagree, open with the password copy's key",
                Vault(),
                passwordCopyDiffers = true,
                held = Held.THE_PASSWORD_COPY_KEY,
            ),
            Case(
                "both copies and the key held disagree",
                Vault(),
                passwordCopyDiffers = false,
                held = Held.ANOTHER_KEY,
            ),
            Case(
                "the password copy alone and the key held disagree",
                Vault(quick = Quick.NONE),
                passwordCopyDiffers = false,
                held = Held.ANOTHER_KEY,
            ),
            Case(
                "the quick copy alone and the key held disagree",
                Vault(withPasswordCopy = false),
                passwordCopyDiffers = false,
                held = Held.ANOTHER_KEY,
            ),
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            val vaultKey = newVaultKey()
            val passwordCopyKey = if (case.passwordCopyDiffers) newVaultKey() else vaultKey
            storeVault(case.vault, vaultKey = vaultKey, passwordCopyKey = passwordCopyKey)
            when (case.held) {
                Held.NONE -> Unit
                // The unlock goes on with the quick copy's key when the copies disagree.
                Held.THE_VAULT_KEY -> assertOpened("$what: the unlock", unlock(password), vaultKey)
                Held.THE_PASSWORD_COPY_KEY -> keyHolder.setKey(SecretKeySpec(passwordCopyKey, "AES"))
                Held.ANOTHER_KEY -> keyHolder.setKey(SecretKeySpec(newVaultKey(), "AES"))
            }
            val heldBefore = if (case.held == Held.NONE) null else keyHolder.requireKey()
            val before = seen()
            val version = vaultVersion()

            val result = changePassword()

            assertFailure(what, result, AuthFailure.StoredCopyMismatch())
            assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: the vault version does not move", version, vaultVersion())
            if (heldBefore == null) {
                assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())
            } else {
                assertSame("$what: the open vault keeps the key it holds", heldBefore, keyHolder.requireKey())
            }
        }

        // Nothing changed: the old password still opens the vault whose copies disagree, with the
        // quick copy's key, and the new password is wrong.
        newDevice()
        val vaultKey = storeVault(Vault(), passwordCopyKey = newVaultKey())
        assertFailure("the change", changePassword(), AuthFailure.StoredCopyMismatch())
        assertFailure("the new password", unlock(newPassword), AuthFailure.WrongMasterPassword())
        assertOpened("the old password", unlock(password), vaultKey)
    }

    @Test fun changePassword_lockedVaultNoCopyOpens_failsAsTheUnlockDoes_nothingSaved() = runBlocking {
        val upgradedKeyLost = "V2 Keystore key not found - vault may need repair"
        val legacyKeyLost = "Keystore key not found - vault may need repair"
        class Case(val vault: Vault, val lostAlias: String, val text: String)
        val cases = listOf(
            Case(Vault(), KEYSTORE_ALIAS_V2, upgradedKeyLost),
            Case(Vault(withSecretKey = true), KEYSTORE_ALIAS_V2, upgradedKeyLost),
            Case(Vault(quick = Quick.V1), KEYSTORE_ALIAS_V1, legacyKeyLost),
            Case(Vault(withPasswordCopy = false), KEYSTORE_ALIAS_V2, upgradedKeyLost),
            Case(
                Vault(kdfVersion = KDF_LEGACY_PBKDF2, quick = Quick.V1, withPasswordCopy = false),
                KEYSTORE_ALIAS_V1,
                legacyKeyLost,
            ),
        )
        for (case in cases) {
            val what = case.vault.label
            newDevice()
            storeVault(case.vault)
            if (case.vault.withPasswordCopy) breakThePasswordCopy()
            crypto.loseAlias(case.lostAlias)
            val before = seen()
            val version = vaultVersion()

            val result = changePassword()

            assertTrue("$what: expected an error, got $result", result is AppResult.Error)
            assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertEquals("$what: the text of the unlock", case.text, result.message)
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: the vault version does not move", version, vaultVersion())
            assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())

            // The unlock in the same state fails with the same text.
            val unlockResult = unlock(password)
            assertTrue("$what: the unlock fails too, got $unlockResult", unlockResult is AppResult.Error)
            assertEquals(
                "$what: the same text as the unlock",
                (unlockResult as AppResult.Error).message,
                result.message,
            )
        }
    }

    @Test fun changePassword_newCheckAndCopyFail_nothingSaved_oldPasswordWorks() = runBlocking {
        class Case(val what: String, val vault: Vault, val text: String, val fail: () -> Unit)
        val cases = listOf(
            Case(
                "the derivation of K from the new password throws",
                Vault(),
                "Simulated: Argon2id failed",
                fail = {
                    crypto.onDerivation = { input ->
                        if (String(input) == newPassword) throw IllegalStateException("Simulated: Argon2id failed")
                    }
                },
            ),
            Case(
                "the new password copy fails its reopen proof",
                Vault(withPasswordCopy = false),
                PasswordCopyProofException(PasswordCopyProof.REOPEN).message!!,
                fail = {
                    crypto.passwordCopyOpenError = IllegalStateException("Simulated: the copy cannot be opened now")
                },
            ),
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            val vaultKey = storeVault(case.vault)
            case.fail()
            val before = seen()
            val version = vaultVersion()

            val result = changePassword()

            assertTrue("$what: expected an error, got $result", result is AppResult.Error)
            assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertEquals("$what: the text", case.text, result.message)
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: the vault version does not move", version, vaultVersion())

            crypto.onDerivation = null
            crypto.passwordCopyOpenError = null
            assertFailure("$what: the new password", unlock(newPassword), AuthFailure.WrongMasterPassword())
            assertOpened("$what: the old password", unlock(password), vaultKey)
        }
    }

    @Test fun changePassword_wrongOldPassword_nothingSaved() = runBlocking {
        val vaults = listOf(
            Vault(),
            Vault(withSecretKey = true),
            Vault(kdfVersion = KDF_LEGACY_PBKDF2, quick = Quick.V1, withPasswordCopy = false),
        )
        for (vault in vaults) {
            val what = vault.label
            newDevice()
            storeVault(vault)
            val before = seen()
            val version = vaultVersion()
            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()
            val reads = skWrapper.unwrapped.size

            val result = changePassword(oldPassword = wrongPassword)

            assertFailure(what, result, AuthFailure.WrongMasterPassword())
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: the vault version does not move", version, vaultVersion())
            assertEquals(
                "$what: only the derivation of the check",
                derivations + 1,
                crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get(),
            )
            assertEquals(
                "$what: the Secret Key is read once, for the check, when the vault has one",
                reads + if (vault.withSecretKey) 1 else 0,
                skWrapper.unwrapped.size,
            )
            assertTrue("$what: and zeroed", skWrapper.unwrapped.all { copy -> copy.all { it == 0.toByte() } })
        }
    }

    // -- The PIN set ------------------------------------------------------------------------

    @Test fun setupPin_passwordOnly_writesQuickInSameCommit() = runBlocking {
        // Edge case 21: an open vault with the password copy alone. The PIN set seals a quick copy
        // of the key held, under the alias that the phone allows, in the PIN's save: the upgraded
        // key on API 28+, and the legacy key only below API 28, or when the phone has no secure
        // lock screen and the upgraded key fails.
        class Case(
            val what: String,
            val pair: QuickPair,
            val sdkInt: Int = Build.VERSION.SDK_INT,
            val secureLockScreen: Boolean = true,
            val upgradedKeyFails: Boolean = false,
        )
        val cases = listOf(
            Case("API ${Build.VERSION.SDK_INT}", QuickPair.V2),
            Case(
                "API ${Build.VERSION.SDK_INT}, no secure lock screen, the upgraded key fails",
                QuickPair.V1,
                secureLockScreen = false,
                upgradedKeyFails = true,
            ),
            Case("API 27", QuickPair.V1, sdkInt = Build.VERSION_CODES.O_MR1),
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            sdkInt = case.sdkInt
            secureLockScreen = case.secureLockScreen
            val vaultKey = storeVault(Vault(quick = Quick.NONE))
            assertOpened("$what: the unlock", unlock(password), vaultKey)
            val held = keyHolder.requireKey()
            crypto.failUpgradedKey = case.upgradedKeyFails
            val madeUnderTheAuthLock = mutableListOf<Boolean>()
            crypto.onKeyGenerated = { madeUnderTheAuthLock += guard.mutex.isLocked }
            val before = seen()

            assertSuccess(what, setupPin())

            assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
            assertEquals(
                "$what: the PIN check and the quick copy, both in that save",
                PIN_KEYS + setOf(case.pair.ciphertextKey, case.pair.ivKey, SP_KEYSTORE_UPGRADED),
                changedKeys(before.disk, prefs.onDisk()),
            )
            assertEquals("$what: one Keystore key made", before.keysCreated + case.pair.alias, crypto.keysCreated)
            assertEquals("$what: and made while the auth lock was held", listOf(true), madeUnderTheAuthLock)
            assertEquals("$what: no Keystore key deleted", before.keysDeleted, crypto.keysDeleted)
            assertQuickCopyOpensTo(what, vaultKey, case.pair)
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())

            assertSuccess("$what: lock", repo.lock())
            assertOpened("$what: the PIN, through the new quick copy", repo.unlockWithPin(pin.toCharArray()), vaultKey)
        }
    }

    @Test fun setupPin_s1BrokenQuick_neverRegenerates() = runBlocking {
        // An open vault with the quick copy alone, whose pair in use is clearly broken, so that
        // no stored copy of the vault key works. Nothing is sealed again under its alias, the
        // PIN is not saved, and the PIN set fails.
        for (breakage in Breakage.entries) {
            val what = breakage.label
            newDevice()
            val vaultKey = storeVault(Vault(withPasswordCopy = false))
            assertOpened("$what: the biometric unlock", repo.unlockWithBiometric(), vaultKey)
            val held = keyHolder.requireKey()
            breakTheQuickCopy(breakage)
            val keyUnderTheAlias = crypto.keyUnder(KEYSTORE_ALIAS_V2)
            val before = seen()
            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()

            val result = setupPin()

            assertPinNotSet(what, result)
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: no key derived", derivations, crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get())
            assertSame("$what: the alias keeps the key it had", keyUnderTheAlias, crypto.keyUnder(KEYSTORE_ALIAS_V2))
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
        }
    }

    @Test fun setupPin_locked_changesNothing() = runBlocking {
        // Edge case 20: locked vaults with both copies, with the password copy alone and with the
        // quick copy alone. The PIN set fails before it derives any key.
        val vaults = listOf(Vault(), Vault(quick = Quick.NONE), Vault(withPasswordCopy = false))
        for (vault in vaults) {
            val what = vault.label
            newDevice()
            storeVault(vault)
            val before = seen()
            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()

            val result = setupPin()

            assertPinNotSet(what, result)
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: no key derived", derivations, crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get())
            assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())
        }
    }

    @Test fun setupPin_quickOpensToTheKeyHeld_savesThePinAlone() = runBlocking {
        // Open vaults whose quick copy opens to the key held: with both copies, on either
        // Keystore key, and with the quick copy alone, which a biometric unlock opened.
        class Case(val vault: Vault, val pair: QuickPair)
        val cases = listOf(
            Case(Vault(), QuickPair.V2),
            Case(Vault(quick = Quick.V1), QuickPair.V1),
            Case(Vault(withPasswordCopy = false), QuickPair.V2),
        )
        for (case in cases) {
            val what = case.vault.label
            newDevice()
            val vaultKey = storeVault(case.vault)
            val unlocked = if (case.vault.withPasswordCopy) unlock(password) else repo.unlockWithBiometric()
            assertOpened("$what: the unlock", unlocked, vaultKey)
            val held = keyHolder.requireKey()
            val before = seen()

            assertSuccess(what, setupPin())

            assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
            assertEquals("$what: the PIN check alone", PIN_KEYS, changedKeys(before.disk, prefs.onDisk()))
            assertNoKeystoreWork(what, before)
            assertQuickCopyOpensTo(what, vaultKey, case.pair)
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())

            assertSuccess("$what: lock", repo.lock())
            assertOpened("$what: the PIN", repo.unlockWithPin(pin.toCharArray()), vaultKey)
        }
    }

    @Test fun setupPin_quickOpensToAnotherKey_storedCopyMismatch_nothingSaved() = runBlocking {
        class Case(val what: String, val vault: Vault, val otherPairOpensToAnotherKey: Boolean)
        val cases = listOf(
            Case("both copies, another key held", Vault(), otherPairOpensToAnotherKey = false),
            Case(
                "the quick copy alone, another key held",
                Vault(withPasswordCopy = false),
                otherPairOpensToAnotherKey = false,
            ),
            Case(
                "the pair in use broken, and the other pair opening to another key than the key held",
                Vault(),
                otherPairOpensToAnotherKey = true,
            ),
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            val vaultKey = storeVault(case.vault)
            if (case.otherPairOpensToAnotherKey) {
                val wrapped = crypto.wrapKey(SecretKeySpec(newVaultKey(), "AES"), crypto.getOrCreateLegacyKeystoreKey())
                assertTrue(
                    "$what: the legacy pair must reach the disk",
                    prefs.edit()
                        .putString(SP_WRAPPED_KEY_CT, encode(wrapped.ciphertext))
                        .putString(SP_WRAPPED_KEY_IV, encode(wrapped.iv))
                        .commit(),
                )
                breakTheQuickCopy(Breakage.TAG)
                keyHolder.setKey(SecretKeySpec(vaultKey, "AES"))
            } else {
                keyHolder.setKey(SecretKeySpec(newVaultKey(), "AES"))
            }
            val held = keyHolder.requireKey()
            val before = seen()
            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()

            val result = setupPin()

            assertFailure(what, result, AuthFailure.StoredCopyMismatch())
            assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: no key derived", derivations, crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get())
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
        }
    }

    @Test fun setupPin_pairInUseBrokenOtherPairOpens_failsWithoutAPasswordCopy() = runBlocking {
        // The pair in use is clearly broken and the other pair opens to the key held. The PIN
        // unlock opens the pair in use alone, so a PIN saved now could not open the vault, and a
        // PIN set seals no pair again: without a password copy the PIN set fails, and with one
        // only the PIN is saved.
        for (withPasswordCopy in listOf(false, true)) {
            val what = if (withPasswordCopy) "with a password copy" else "without a password copy"
            newDevice()
            val vaultKey = storeVault(Vault(withPasswordCopy = withPasswordCopy))
            val unlocked = if (withPasswordCopy) unlock(password) else repo.unlockWithBiometric()
            assertOpened("$what: the unlock", unlocked, vaultKey)
            val held = keyHolder.requireKey()
            val legacyPair = crypto.wrapKey(SecretKeySpec(vaultKey, "AES"), crypto.getOrCreateLegacyKeystoreKey())
            assertTrue(
                "$what: the legacy pair must reach the disk",
                prefs.edit()
                    .putString(SP_WRAPPED_KEY_CT, encode(legacyPair.ciphertext))
                    .putString(SP_WRAPPED_KEY_IV, encode(legacyPair.iv))
                    .commit(),
            )
            breakTheQuickCopy(Breakage.TAG)
            assertTrue("$what: the other pair must open", copies.openQuickCopy().other is CopyOpen.Opened)
            val keyUnderTheLegacyAlias = crypto.keyUnder(KEYSTORE_ALIAS_V1)
            val keyUnderTheUpgradedAlias = crypto.keyUnder(KEYSTORE_ALIAS_V2)
            val before = seen()
            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()

            val result = setupPin()

            if (withPasswordCopy) {
                assertSuccess(what, result)
                assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
                assertEquals("$what: the PIN check alone", PIN_KEYS, changedKeys(before.disk, prefs.onDisk()))
            } else {
                assertPinNotSet(what, result)
                assertNothingSaved(what, before)
                assertEquals(
                    "$what: no key derived",
                    derivations,
                    crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get(),
                )
            }
            assertNoKeystoreWork(what, before)
            assertSame(
                "$what: the legacy alias keeps its key",
                keyUnderTheLegacyAlias,
                crypto.keyUnder(KEYSTORE_ALIAS_V1),
            )
            assertSame(
                "$what: the upgraded alias keeps its key",
                keyUnderTheUpgradedAlias,
                crypto.keyUnder(KEYSTORE_ALIAS_V2),
            )
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
        }
    }

    @Test fun setupPin_s2ClearlyBrokenQuick_savesThePin_sealsNothing() = runBlocking {
        // An open vault with both copies, whose quick copy is clearly broken. A PIN set opens no
        // password copy, so it seals nothing under the alias of the quick copy, and saves the
        // PIN alone. The next master-password unlock, in which the password copy opens, seals
        // the quick copy again now that PIN unlock is on, and the PIN then opens the vault.
        for (breakage in Breakage.entries) {
            val what = breakage.label
            newDevice()
            val vaultKey = storeVault(Vault())
            assertOpened("$what: the unlock", unlock(password), vaultKey)
            breakTheQuickCopy(breakage)
            val keyUnderTheAlias = crypto.keyUnder(KEYSTORE_ALIAS_V2)
            val before = seen()

            assertSuccess(what, setupPin())

            assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
            assertEquals("$what: the PIN check alone", PIN_KEYS, changedKeys(before.disk, prefs.onDisk()))
            assertNoKeystoreWork(what, before)
            assertSame("$what: the alias keeps the key it had", keyUnderTheAlias, crypto.keyUnder(KEYSTORE_ALIAS_V2))

            assertSuccess("$what: lock", repo.lock())
            assertOpened("$what: the password", unlock(password), vaultKey)
            assertQuickCopyOpensTo("$what: sealed again by that unlock", vaultKey, QuickPair.V2)
            assertSuccess("$what: lock again", repo.lock())
            assertOpened("$what: the PIN", repo.unlockWithPin(pin.toCharArray()), vaultKey)
        }
    }

    @Test fun setupPin_quickNotClearlyBroken_savesThePin_repairsNothing() = runBlocking {
        // Edge case 59: on API 26-30 the Keystore can report a key as missing while it is still
        // there, so a key that a load does not find is not clearly broken there. Open vaults with
        // both copies, and with the quick copy alone, which a biometric unlock opened.
        val vaults = listOf(Vault(), Vault(withPasswordCopy = false))
        for (vault in vaults) {
            val what = vault.label
            newDevice()
            sdkInt = Build.VERSION_CODES.R
            val vaultKey = storeVault(vault)
            val unlocked = if (vault.withPasswordCopy) unlock(password) else repo.unlockWithBiometric()
            assertOpened("$what: the unlock", unlocked, vaultKey)
            val keyUnderTheAlias = crypto.keyUnder(KEYSTORE_ALIAS_V2)
            crypto.falseMissing(KEYSTORE_ALIAS_V2)
            val before = seen()

            assertSuccess(what, setupPin())

            assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
            assertEquals("$what: the PIN check alone", PIN_KEYS, changedKeys(before.disk, prefs.onDisk()))
            assertNoKeystoreWork(what, before)
            assertSame("$what: the alias keeps its key", keyUnderTheAlias, crypto.keyUnder(KEYSTORE_ALIAS_V2))

            // The key was there all along: the PIN opens the vault through the quick copy it kept.
            assertSuccess("$what: lock", repo.lock())
            assertOpened("$what: the PIN", repo.unlockWithPin(pin.toCharArray()), vaultKey)
        }
    }

    @Test fun setupPin_pairInUseAbsentOtherPairStored_sealsNothing() = runBlocking {
        // ks_upgraded names the legacy pair, which is not stored, and the upgraded pair is stored
        // but does not open: its tag fails, or, on API 26-30, its key is reported missing while it
        // is still there (edge case 59). A seal could get a key under the alias that the stored
        // pair needs, so nothing is sealed: without a password copy the PIN set fails, and with
        // one only the PIN is saved.
        for (withPasswordCopy in listOf(false, true)) {
            for (tagFails in listOf(true, false)) {
                val what = (if (withPasswordCopy) "with a password copy, " else "without a password copy, ") +
                    (if (tagFails) "the stored pair's tag failing" else "its key reported missing on API 30")
                newDevice()
                if (!tagFails) sdkInt = Build.VERSION_CODES.R
                val vaultKey = storeVault(Vault(withPasswordCopy = withPasswordCopy))
                val unlocked = if (withPasswordCopy) unlock(password) else repo.unlockWithBiometric()
                assertOpened("$what: the unlock", unlocked, vaultKey)
                val held = keyHolder.requireKey()
                assertTrue(
                    "$what: ks_upgraded naming the legacy pair must reach the disk",
                    prefs.edit().putBoolean(SP_KEYSTORE_UPGRADED, false).commit(),
                )
                if (tagFails) breakTheQuickCopy(Breakage.TAG) else crypto.falseMissing(KEYSTORE_ALIAS_V2)
                val keyUnderTheAlias = crypto.keyUnder(KEYSTORE_ALIAS_V2)
                val before = seen()
                val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()

                val result = setupPin()

                if (withPasswordCopy) {
                    assertSuccess(what, result)
                    assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
                    assertEquals("$what: the PIN check alone", PIN_KEYS, changedKeys(before.disk, prefs.onDisk()))
                } else {
                    assertPinNotSet(what, result)
                    assertNothingSaved(what, before)
                    assertEquals(
                        "$what: no key derived",
                        derivations,
                        crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get(),
                    )
                }
                assertNoKeystoreWork(what, before)
                assertSame("$what: the alias keeps its key", keyUnderTheAlias, crypto.keyUnder(KEYSTORE_ALIAS_V2))
                assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
            }
        }
    }

    @Test fun setupPin_passwordCopyUnreadable_countsAsNone() = runBlocking {
        // A password copy that the auth store cannot read counts as no password copy: with the
        // quick copy clearly broken, the PIN set fails and saves nothing, as without one.
        val vaultKey = storeVault(Vault())
        assertOpened("the unlock", unlock(password), vaultKey)
        breakTheQuickCopy(Breakage.TAG)
        // A value of another type, which the getter of a password copy cannot read.
        assertTrue("The unreadable password copy must reach the disk", prefs.edit().putInt(SP_VK_PW_COPY, 1).commit())
        val before = seen()

        val result = setupPin()

        assertPinNotSet("the PIN set", result)
        assertNothingSaved("the PIN set", before)
        assertNoKeystoreWork("the PIN set", before)
        assertTrue(
            "The read failure is logged by its class name, got ${repositoryLogs()}",
            repositoryLogs().contains("The password copy could not be read: ClassCastException"),
        )
    }

    @Test fun setupPin_saveFails_nothingChanged_noAliasDestroyed() = runBlocking {
        // The PIN's save does not reach storage: on a vault whose quick copy opens, and on one
        // with no quick copy, for which the PIN set has sealed one under an alias that no stored
        // copy references.
        for (vault in listOf(Vault(), Vault(quick = Quick.NONE))) {
            val what = vault.label
            newDevice()
            val vaultKey = storeVault(vault)
            assertOpened("$what: the unlock", unlock(password), vaultKey)
            val keyUnderTheAlias = crypto.keyUnder(KEYSTORE_ALIAS_V2)
            val before = seen()
            prefs.failNextCommit()

            val result = setupPin()

            assertFailure(what, result, AuthFailure.AuthStorageWrite())
            assertTrue("$what: the guard latches", guard.latched)
            assertEquals("$what: the disk as it was", before.disk, prefs.onDisk())
            assertEquals("$what: memory put back", before.disk, prefs.all)
            assertEquals("$what: no Keystore key deleted", before.keysDeleted, crypto.keysDeleted)
            if (vault.quick == Quick.NONE) {
                assertEquals("$what: the seal made one key", before.keysCreated + KEYSTORE_ALIAS_V2, crypto.keysCreated)
                assertEquals("$what: and no stored copy references it", emptyMap<String, Any>(), quickCopyOnDisk())
            } else {
                assertEquals("$what: no Keystore key made", before.keysCreated, crypto.keysCreated)
                assertSame("$what: the alias keeps its key", keyUnderTheAlias, crypto.keyUnder(KEYSTORE_ALIAS_V2))
            }

            // After a restart the vault opens as before.
            restart()
            assertOpened("$what: the password", unlock(password), vaultKey)
            if (vault.quick == Quick.V2) assertQuickCopyOpensTo(what, vaultKey, QuickPair.V2)
        }
    }

    @Test fun setupPin_upgradedKeyFailsWithASecureLockScreen_nothingSaved() = runBlocking {
        // API 28+ with a secure lock screen: a quick copy sealed for a PIN set goes on the
        // upgraded key only, never on the legacy key.
        val vaultKey = storeVault(Vault(quick = Quick.NONE))
        assertOpened("the unlock", unlock(password), vaultKey)
        crypto.failUpgradedKey = true
        val before = seen()

        val result = setupPin()

        assertPinNotSet("the PIN set", result)
        assertNothingSaved("the PIN set", before)
        assertNoKeystoreWork("the PIN set", before)
        assertTrue("The vault stays open", keyHolder.isUnlocked())
    }

    // -- Biometric unlock -------------------------------------------------------------------

    @Test fun enableBiometric_quickBeforeFlag() = runBlocking {
        // Edge case 42: open vaults with a password copy, whose quick copy is missing, as a
        // master-password unlock leaves it while PIN and biometric unlock are off, or clearly
        // broken. The turn-on seals a quick copy of the key held in its guarded save, and only
        // then, still under the auth lock, saves the setting.
        class Case(val what: String, val vault: Vault, val breakage: Breakage? = null)
        val cases = listOf(Case(Quick.NONE.label, Vault(quick = Quick.NONE))) +
            Breakage.entries.map { Case(it.label, Vault(), it) }
        for (case in cases) {
            val what = case.what
            newDevice()
            val vaultKey = storeVault(case.vault)
            assertOpened("$what: the unlock", unlock(password), vaultKey)
            case.breakage?.let { breakTheQuickCopy(it) }
            val held = keyHolder.requireKey()
            val savedUnderTheAuthLock = mutableListOf<Boolean>()
            prefs.registerOnSharedPreferenceChangeListener { _, _ -> savedUnderTheAuthLock += guard.mutex.isLocked }
            val lockHeldAtTheSettingSave = mutableListOf<Boolean>()
            val diskAtTheSettingSave = mutableListOf<Map<String, Any>>()
            dataStore.onSave = {
                lockHeldAtTheSettingSave += guard.mutex.isLocked
                diskAtTheSettingSave += prefs.onDisk()
            }
            val before = seen()

            assertSuccess(what, enableBiometric())

            assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
            assertEquals(
                "$what: the quick copy, in that save",
                setOf(SP_WRAPPED_KEY_CT_V2, SP_WRAPPED_KEY_IV_V2) +
                    (if (case.breakage == null) setOf(SP_KEYSTORE_UPGRADED) else emptySet()),
                changedKeys(before.disk, prefs.onDisk()),
            )
            assertTrue(
                "$what: that save, under the auth lock",
                savedUnderTheAuthLock.isNotEmpty() && savedUnderTheAuthLock.all { it },
            )
            assertEquals(
                "$what: then one save of the setting, under the auth lock",
                listOf(true),
                lockHeldAtTheSettingSave,
            )
            assertEquals("$what: with the quick copy on disk by then", listOf(prefs.onDisk()), diskAtTheSettingSave)
            assertEquals("$what: biometric unlock on", true, biometricSetting())
            assertEquals("$what: no Keystore key deleted", before.keysDeleted, crypto.keysDeleted)
            assertQuickCopyOpensTo(what, vaultKey, QuickPair.V2)
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
            assertTrue(
                "$what: the save is logged by what it stored, got ${repositoryLogs()}",
                repositoryLogs().contains("Biometric turn-on save done: QUICK_COPY_SEALED"),
            )
        }
    }

    @Test fun enableBiometric_concurrentPasswordUnlock_keepsQuick() = runBlocking {
        // A9: a master-password unlock that starts while the turn-on is between the save of the
        // quick copy and the save of the setting waits for the auth lock with nothing read, so
        // that it never finds that quick copy without the setting. Then both succeed, and the
        // quick copy stays.
        val vaultKey = storeVault(Vault(quick = Quick.NONE))
        assertOpened("the unlock", unlock(password), vaultKey)
        val before = seen()
        // On the dispatcher that both calls switch to, so that a call started undispatched runs
        // on this thread until it waits for the auth lock.
        val callers = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        val atTheSettingSave = Gate("the save of the biometric setting")
        dataStore.onSave = { atTheSettingSave.pass() }
        atTheSettingSave.holdNext()
        val turnOn = callers.async { enableBiometric() }
        atTheSettingSave.awaitHeld()
        val unlocking = try {
            assertEquals(
                "The quick copy is saved by then",
                setOf(SP_WRAPPED_KEY_CT_V2, SP_WRAPPED_KEY_IV_V2, SP_KEYSTORE_UPGRADED),
                changedKeys(before.disk, prefs.onDisk()),
            )
            val reads = prefs.readCount
            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()
            callers.async(start = CoroutineStart.UNDISPATCHED) { unlock(password) }.also {
                assertFalse("The unlock must wait for the turn-on", it.isCompleted)
                assertEquals("The unlock must not have read anything", reads, prefs.readCount)
                assertEquals("nor derived a key", derivations, crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get())
                assertTrue("The turn-on must hold the auth lock", guard.mutex.isLocked)
            }
        } finally {
            atTheSettingSave.release()
        }

        assertSuccess("the turn-on", withTimeout(DEADLOCK_GUARD_MS) { turnOn.await() })
        assertOpened("the unlock", withTimeout(DEADLOCK_GUARD_MS) { unlocking.await() }, vaultKey)
        assertEquals("One save, the turn-on's", before.saves + 1, prefs.commitCount)
        assertQuickCopyOpensTo("the quick copy stays", vaultKey, QuickPair.V2)
        assertEquals("Biometric unlock on", true, biometricSetting())
        assertFalse("The lock is free again", guard.mutex.isLocked)
    }

    @Test fun enableBiometric_wrongPassword_nothingSaved() = runBlocking {
        // Open vaults whose quick copy is missing, so that a turn-on would seal one, without a
        // Secret Key and with one. A wrong password fails as in the master-password unlock, as a
        // failed attempt, before anything is sealed or saved, and the Secret Key that the turn-on
        // read for the check is zeroed.
        for (vault in listOf(Vault(quick = Quick.NONE), Vault(quick = Quick.NONE, withSecretKey = true))) {
            val what = vault.label
            newDevice()
            val vaultKey = storeVault(vault)
            assertOpened("$what: the unlock", unlock(password), vaultKey, withSecretKey = vault.withSecretKey)
            val held = keyHolder.requireKey()
            val before = seen()
            val settingSaves = dataStore.saves.get()
            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()
            val reads = skWrapper.unwrapped.size

            val result = enableBiometric(wrongPassword)

            assertFailure(what, result, AuthFailure.WrongMasterPassword())
            assertTrue("$what: a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals(
                "$what: only the derivation of the check",
                derivations + 1,
                crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get(),
            )
            assertEquals(
                "$what: the Secret Key is read once, for the check, when the vault has one",
                reads + if (vault.withSecretKey) 1 else 0,
                skWrapper.unwrapped.size,
            )
            assertTrue("$what: and zeroed", skWrapper.unwrapped.all { copy -> copy.all { it == 0.toByte() } })
            assertEquals("$what: no save of the setting", settingSaves, dataStore.saves.get())
            assertNull("$what: the setting as it was", biometricSetting())
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
        }
    }

    @Test fun enableBiometric_settingSaveFails_quickStays() = runBlocking {
        // Edge case 17: the save of the setting fails after the save of the quick copy. The
        // turn-on fails with its text, the setting stays as it was, and the quick copy stays:
        // the next turn-on finds it whole and saves the setting alone.
        val vaultKey = storeVault(Vault(quick = Quick.NONE))
        assertOpened("the unlock", unlock(password), vaultKey)
        val before = seen()
        dataStore.failNextSave()

        assertBiometricNotOn("the turn-on", enableBiometric())

        assertNull("The setting as it was", biometricSetting())
        assertEquals("One save", before.saves + 1, prefs.commitCount)
        assertQuickCopyOpensTo("the quick copy stays", vaultKey, QuickPair.V2)
        assertFalse("The guard does not latch", guard.latched)
        assertTrue(
            "The failure is logged by its class name, got ${repositoryLogs()}",
            repositoryLogs().contains("The biometric setting was not saved: IOException"),
        )

        val afterTheFailure = seen()
        assertSuccess("the next turn-on", enableBiometric())
        assertNothingSaved("the next turn-on", afterTheFailure)
        assertNoKeystoreWork("the next turn-on", afterTheFailure)
        assertEquals("Biometric unlock on", true, biometricSetting())
    }

    @Test fun enableBiometric_cancelledAtTheSettingSave_savesTheSettingAllTheSame() = runBlocking {
        // Plan 4.13 step 5: the save of the setting cannot be cancelled. A turn-on whose caller is
        // cancelled while it saves the setting, as when the Settings screen goes then, still
        // saves it after the quick copy, zeroes the password and gives the auth lock back.
        val vaultKey = storeVault(Vault(quick = Quick.NONE))
        assertOpened("the unlock", unlock(password), vaultKey)
        val callers = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        val atTheSettingSave = Gate("the save of the biometric setting")
        dataStore.onSave = { atTheSettingSave.pass() }
        atTheSettingSave.holdNext()
        val typed = password.toCharArray()
        val turnOn = callers.async { repo.enableBiometricUnlock(typed) }
        atTheSettingSave.awaitHeld()
        try {
            turnOn.cancel()
        } finally {
            atTheSettingSave.release()
        }

        withTimeout(DEADLOCK_GUARD_MS) { turnOn.join() }
        assertTrue("The caller was cancelled", turnOn.isCancelled)
        assertEquals("Biometric unlock on all the same", true, biometricSetting())
        assertQuickCopyOpensTo("the quick copy, saved before the setting", vaultKey, QuickPair.V2)
        assertTrue("The password must be zeroed", typed.all { it == ' ' })
        assertFalse("The lock is free again", guard.mutex.isLocked)
    }

    @Test fun enableBiometric_quickOpensToTheKeyHeld_savesTheSettingAlone() = runBlocking {
        // Open vaults with both copies, the quick copy on either Keystore key opening to the key
        // held. The turn-on seals and saves nothing in the auth store, and saves the setting.
        class Case(val vault: Vault, val pair: QuickPair)
        val cases = listOf(Case(Vault(), QuickPair.V2), Case(Vault(quick = Quick.V1), QuickPair.V1))
        for (case in cases) {
            val what = case.vault.label
            newDevice()
            val vaultKey = storeVault(case.vault)
            assertOpened("$what: the unlock", unlock(password), vaultKey)
            val held = keyHolder.requireKey()
            val before = seen()
            val settingSaves = dataStore.saves.get()

            assertSuccess(what, enableBiometric())

            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: one save of the setting", settingSaves + 1, dataStore.saves.get())
            assertEquals("$what: biometric unlock on", true, biometricSetting())
            assertQuickCopyOpensTo(what, vaultKey, case.pair)
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())

            assertSuccess("$what: lock", repo.lock())
            assertOpened("$what: the biometric unlock", repo.unlockWithBiometric(), vaultKey)
        }
    }

    @Test fun enableBiometric_quickNotClearlyBroken_sealsNothing() = runBlocking {
        // Edge case 59: on API 26-30 the Keystore can report a key as missing while it is still
        // there. Such a quick copy may pass, so the turn-on seals nothing under its alias and
        // saves the setting, and the biometric unlock then opens the vault through the quick
        // copy that it kept.
        sdkInt = Build.VERSION_CODES.R
        val vaultKey = storeVault(Vault())
        assertOpened("the unlock", unlock(password), vaultKey)
        val keyUnderTheAlias = crypto.keyUnder(KEYSTORE_ALIAS_V2)
        crypto.falseMissing(KEYSTORE_ALIAS_V2)
        val before = seen()

        assertSuccess("the turn-on", enableBiometric())

        assertNothingSaved("the turn-on", before)
        assertNoKeystoreWork("the turn-on", before)
        assertSame("The alias keeps its key", keyUnderTheAlias, crypto.keyUnder(KEYSTORE_ALIAS_V2))
        assertEquals("Biometric unlock on", true, biometricSetting())

        assertSuccess("lock", repo.lock())
        assertOpened("the biometric unlock", repo.unlockWithBiometric(), vaultKey)
    }

    @Test fun enableBiometric_copiesDisagreeWithTheKeyHeld_storedCopyMismatch_nothingSaved() = runBlocking {
        // R10: a stored copy that opens to another key than the key held stops the turn-on before
        // its save, also when the quick copy is clearly broken and would be sealed again, and
        // the setting stays as it was.
        class Case(val what: String, val quickBroken: Boolean = false, val copiesDiffer: Boolean = false)
        val cases = listOf(
            Case("both copies opening to the vault key, another key held"),
            Case(
                "the password copy opening to the vault key, the quick copy broken, another key held",
                quickBroken = true,
            ),
            Case("the two copies opening to different keys, the password copy's held", copiesDiffer = true),
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            val vaultKey = newVaultKey()
            val passwordCopyKey = if (case.copiesDiffer) newVaultKey() else vaultKey
            storeVault(Vault(), vaultKey, passwordCopyKey)
            if (case.quickBroken) breakTheQuickCopy(Breakage.TAG)
            keyHolder.setKey(SecretKeySpec(if (case.copiesDiffer) passwordCopyKey else newVaultKey(), "AES"))
            val held = keyHolder.requireKey()
            val before = seen()
            val settingSaves = dataStore.saves.get()

            val result = enableBiometric()

            assertFailure(what, result, AuthFailure.StoredCopyMismatch())
            assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: no save of the setting", settingSaves, dataStore.saves.get())
            assertNull("$what: the setting as it was", biometricSetting())
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
        }
    }

    @Test fun enableBiometric_noPasswordCopy_sealsItInTheSave() = runBlocking {
        // Open vaults from before the password copy, which a biometric unlock opened: one with an
        // Argon2id check, one with an Argon2id check and a Secret Key, and one with the PBKDF2
        // check of the oldest versions, on the legacy Keystore key. The turn-on seals the first
        // password copy in its guarded save, with the boot stamp of that save, as a
        // master-password unlock does, and moves a PBKDF2 check to Argon2id in that save. With a
        // Secret Key, that copy opens only with K from the password and the Secret Key, which the
        // turn-on reads once and zeroes. Then it saves the setting.
        class Case(val vault: Vault, val pair: QuickPair, val saved: Set<String>, val repair: String)
        val cases = listOf(
            Case(
                Vault(withPasswordCopy = false),
                QuickPair.V2,
                setOf(SP_VK_PW_COPY, SP_VK_PW_SINCE),
                "PASSWORD_COPY_SEALED",
            ),
            Case(
                Vault(withSecretKey = true, withPasswordCopy = false),
                QuickPair.V2,
                setOf(SP_VK_PW_COPY, SP_VK_PW_SINCE),
                "PASSWORD_COPY_SEALED",
            ),
            Case(
                Vault(kdfVersion = KDF_LEGACY_PBKDF2, quick = Quick.V1, withPasswordCopy = false),
                QuickPair.V1,
                setOf(SP_PASSWORD_VERIFIER, SP_KDF_VERSION, SP_VK_PW_COPY, SP_VK_PW_SINCE),
                "PASSWORD_CHECK_UPGRADED",
            ),
        )
        for (case in cases) {
            val what = case.vault.label
            val withSecretKey = case.vault.withSecretKey
            newDevice()
            val vaultKey = storeVault(case.vault)
            assertOpened("$what: the biometric unlock", repo.unlockWithBiometric(), vaultKey, withSecretKey)
            val held = keyHolder.requireKey()
            val before = seen()
            val reads = skWrapper.unwrapped.size

            assertSuccess(what, enableBiometric())

            assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
            assertEquals("$what: the password copy, in that save", case.saved, changedKeys(before.disk, prefs.onDisk()))
            assertEquals("$what: the boot stamp of that save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
            assertNoKeystoreWork(what, before)
            assertTrue(
                "$what: the save is logged by what it stored, got ${repositoryLogs()}",
                repositoryLogs().contains("Biometric turn-on save done: ${case.repair}"),
            )
            assertEquals(
                "$what: the Secret Key is read once, when the vault has one",
                reads + if (withSecretKey) 1 else 0,
                skWrapper.unwrapped.size,
            )
            assertTrue("$what: and zeroed", skWrapper.unwrapped.all { copy -> copy.all { it == 0.toByte() } })
            assertPasswordCopyOpensTo(what, vaultKey, password)
            if (withSecretKey) {
                assertEquals(
                    "$what: not with K from the password alone",
                    CopyOpen.Broken(clearly = true, BrokenReason.TAG),
                    copies.openPasswordCopy(kOf(password, withTheSecretKey = false)),
                )
            }
            assertEquals("$what: biometric unlock on", true, biometricSetting())
            assertQuickCopyOpensTo(what, vaultKey, case.pair)
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())

            // With the quick copy gone and no key held, the password opens the vault through the
            // password copy alone.
            removeTheQuickCopy()
            assertOpened(
                "$what: the password, through the password copy alone",
                unlock(password),
                vaultKey,
                withSecretKey,
            )
        }
    }

    @Test fun enableBiometric_passwordCopyDidNotOpen_sealsNoQuickCopy() = runBlocking {
        // R9(b): only a turn-on in which the password copy opened to the vault key may seal the
        // quick copy again, which can put a new key under its alias. Open vaults whose quick copy
        // is clearly broken, or gone with both its pairs, and whose password copy is missing, or
        // clearly broken, so that it does not open: the turn-on seals a password copy of the key
        // held in its save, then fails with its text, with the setting as it was. The next
        // turn-on, in which that password copy opens, seals the quick copy again and saves the
        // setting, and the biometric unlock then opens the vault.
        for (passwordCopyBroken in listOf(false, true)) {
            // Each breakage of the pair in use, and null for both pairs gone.
            for (breakage in Breakage.entries + null) {
                val what = (if (passwordCopyBroken) "the password copy broken, " else "no password copy, ") +
                    (breakage?.label ?: "both pairs of the quick copy gone")
                newDevice()
                val vaultKey = storeVault(Vault(withPasswordCopy = passwordCopyBroken))
                val unlocked = if (passwordCopyBroken) unlock(password) else repo.unlockWithBiometric()
                assertOpened("$what: the unlock", unlocked, vaultKey)
                val held = keyHolder.requireKey()
                if (passwordCopyBroken) breakThePasswordCopy()
                if (breakage != null) {
                    breakTheQuickCopy(breakage)
                } else {
                    val edit = prefs.edit()
                    QUICK_COPY_KEYS.forEach { edit.remove(it) }
                    assertTrue("$what: the quick copy must be gone from the disk", edit.commit())
                }
                // Later in this boot, without a restart, so that the open vault stays open.
                bootStamp.stamp = "7:3660000"
                val keyUnderTheAlias = crypto.keyUnder(KEYSTORE_ALIAS_V2)
                val before = seen()
                val settingSaves = dataStore.saves.get()

                assertBiometricNotOn(what, enableBiometric())

                assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
                assertEquals(
                    "$what: the password copy alone, in that save",
                    setOf(SP_VK_PW_COPY, SP_VK_PW_SINCE),
                    changedKeys(before.disk, prefs.onDisk()),
                )
                assertEquals("$what: the boot stamp of that save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
                assertNoKeystoreWork(what, before)
                assertSame(
                    "$what: the alias keeps the key it had",
                    keyUnderTheAlias,
                    crypto.keyUnder(KEYSTORE_ALIAS_V2),
                )
                assertEquals("$what: no save of the setting", settingSaves, dataStore.saves.get())
                assertNull("$what: the setting as it was", biometricSetting())
                assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
                assertPasswordCopyOpensTo(what, vaultKey, password)

                assertSuccess("$what: the next turn-on", enableBiometric())
                assertQuickCopyOpensTo("$what: sealed again by that turn-on", vaultKey, QuickPair.V2)
                assertEquals("$what: biometric unlock on", true, biometricSetting())
                assertSuccess("$what: lock", repo.lock())
                assertOpened("$what: the biometric unlock", repo.unlockWithBiometric(), vaultKey)
            }
        }
    }

    @Test fun enableBiometric_quickMissing_thenBiometricUnlockOpens() = runBlocking {
        // A vault with the password copy alone, which the biometric unlock cannot open, and which
        // a master-password unlock opens without sealing a quick copy, as PIN and biometric
        // unlock are off. After the turn-on, the biometric unlock opens the vault through the
        // quick copy that the turn-on sealed, also after a restart.
        val vaultKey = storeVault(Vault(quick = Quick.NONE))
        val failed = repo.unlockWithBiometric()
        assertTrue("Without a quick copy the biometric unlock fails, got $failed", failed is AppResult.Error)
        assertOpened("the unlock", unlock(password), vaultKey)
        assertEquals("No quick copy sealed", emptyMap<String, Any>(), quickCopyOnDisk())

        assertSuccess("the turn-on", enableBiometric())

        assertSuccess("lock", repo.lock())
        assertOpened("the biometric unlock", repo.unlockWithBiometric(), vaultKey)
        restart()
        assertOpened("the biometric unlock after a restart", repo.unlockWithBiometric(), vaultKey)
        assertEquals("Biometric unlock stays on", true, biometricSetting())
    }

    @Test fun enableBiometric_quickSealFails_settingNotSaved() = runBlocking {
        // API 28+ with a secure lock screen: a quick copy sealed for a turn-on goes on the
        // upgraded key only. When that key fails, no quick copy is sealed, and the biometric
        // unlock could not open the vault, so the turn-on fails with its text, with nothing saved.
        val vaultKey = storeVault(Vault(quick = Quick.NONE))
        assertOpened("the unlock", unlock(password), vaultKey)
        crypto.failUpgradedKey = true
        val before = seen()
        val settingSaves = dataStore.saves.get()

        assertBiometricNotOn("the turn-on", enableBiometric())

        assertNothingSaved("the turn-on", before)
        assertNoKeystoreWork("the turn-on", before)
        assertEquals("No save of the setting", settingSaves, dataStore.saves.get())
        assertNull("The setting as it was", biometricSetting())
        assertTrue("The vault stays open", keyHolder.isUnlocked())
    }

    @Test fun enableBiometric_saveFails_settingNotSaved() = runBlocking {
        // The guarded save of the turn-on does not reach storage: the turn-on fails as that save
        // does, before the setting, and no stored copy references the key that its seal made.
        val vaultKey = storeVault(Vault(quick = Quick.NONE))
        assertOpened("the unlock", unlock(password), vaultKey)
        val before = seen()
        val settingSaves = dataStore.saves.get()
        prefs.failNextCommit()

        val result = enableBiometric()

        assertFailure("the turn-on", result, AuthFailure.AuthStorageWrite())
        assertFalse("Not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
        assertTrue("The guard latches", guard.latched)
        assertEquals("The disk as it was", before.disk, prefs.onDisk())
        assertEquals("Memory put back", before.disk, prefs.all)
        assertEquals("The seal made one key", before.keysCreated + KEYSTORE_ALIAS_V2, crypto.keysCreated)
        assertEquals("And no stored copy references it", emptyMap<String, Any>(), quickCopyOnDisk())
        assertEquals("No Keystore key deleted", before.keysDeleted, crypto.keysDeleted)
        assertEquals("No save of the setting", settingSaves, dataStore.saves.get())
        assertNull("The setting as it was", biometricSetting())
        assertTrue("The vault stays open", keyHolder.isUnlocked())

        // Until 1Key restarts, the next turn-on is refused before it derives any key.
        val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()
        assertFailure("the next turn-on", enableBiometric(), AuthFailure.AuthStateReadOnly())
        assertEquals("No key derived", derivations, crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get())
    }

    @Test fun enableBiometric_legacyQuickFromAnEarlierBoot_movesInTheSave() = runBlocking {
        // A vault with both copies, its quick copy on the legacy Keystore key and its password
        // copy from an earlier boot, open after a biometric unlock, which moves nothing, with PIN
        // and biometric unlock off. With biometric unlock counting as on, the turn-on moves the
        // quick copy to the upgraded key in its save, as a master-password unlock does while
        // either is on, and asks for the delete of the legacy key only after a save that
        // succeeded.
        val vaultKey = storeVault(Vault(quick = Quick.V1))
        nextBoot()
        assertOpened("the biometric unlock", repo.unlockWithBiometric(), vaultKey)
        assertQuickCopyOpensTo("the biometric unlock moved nothing", vaultKey, QuickPair.V1)
        val disksAtDelete = mutableListOf<Map<String, Any>>()
        crypto.onDelete = { disksAtDelete += prefs.onDisk() }

        // A save that fails moves nothing and deletes nothing.
        val beforeTheFailure = seen()
        prefs.failNextCommit()
        assertFailure("the turn-on whose save fails", enableBiometric(), AuthFailure.AuthStorageWrite())
        assertEquals("The disk as it was", beforeTheFailure.disk, prefs.onDisk())
        assertEquals("No Keystore key deleted", beforeTheFailure.keysDeleted, crypto.keysDeleted)
        assertNull("The setting as it was", biometricSetting())

        // After a restart, which clears the latch, and a biometric unlock, the turn-on moves the
        // quick copy.
        restart()
        assertOpened("the next biometric unlock", repo.unlockWithBiometric(), vaultKey)
        val before = seen()

        assertSuccess("the turn-on", enableBiometric())

        assertEquals("One save", before.saves + 1, prefs.commitCount)
        assertEquals(
            "The upgraded pair, ks_upgraded naming it, and the legacy pair removed, in that save",
            QUICK_COPY_KEYS,
            changedKeys(before.disk, prefs.onDisk()),
        )
        assertQuickCopyOpensTo("the turn-on", vaultKey, QuickPair.V2)
        assertEquals("The legacy key's delete", before.keysDeleted + KEYSTORE_ALIAS_V1, crypto.keysDeleted)
        assertEquals("The delete came after the save reached storage", listOf(prefs.onDisk()), disksAtDelete)
        assertTrue(
            "The save is logged by what it stored, got ${repositoryLogs()}",
            repositoryLogs().contains("Biometric turn-on save done: QUICK_COPY_MOVED"),
        )
        assertEquals("Biometric unlock on", true, biometricSetting())
    }

    @Test fun enableBiometric_locked_changesNothing() = runBlocking {
        // A turn-on never opens the vault. Locked vaults with both copies, with the password copy
        // alone and with the quick copy alone: it fails with its text before it derives any key.
        val vaults = listOf(Vault(), Vault(quick = Quick.NONE), Vault(withPasswordCopy = false))
        for (vault in vaults) {
            val what = vault.label
            newDevice()
            storeVault(vault)
            val before = seen()
            val settingSaves = dataStore.saves.get()
            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()

            assertBiometricNotOn(what, enableBiometric())

            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: no key derived", derivations, crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get())
            assertEquals("$what: no save of the setting", settingSaves, dataStore.saves.get())
            assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())
        }

        // Edge case 39: a vault that locks while the turn-on derives its key, as the auto-lock
        // locks it, stays locked, and the turn-on fails with nothing saved: with its text when a
        // stored copy opens, and, when none opens, with the text of a master-password unlock
        // that opens no copy. The second vault has no password copy, a biometric unlock opened
        // it, and its quick copy is then clearly broken.
        class Locking(val vault: Vault, val breakage: Breakage?, val text: String)
        val lockings = listOf(
            Locking(Vault(quick = Quick.NONE), null, biometricNotOn),
            Locking(
                Vault(withPasswordCopy = false),
                Breakage.TAG,
                "V2 Keystore key not found - vault may need repair",
            ),
        )
        for (locking in lockings) {
            val what = "${locking.vault.label}, locked during the derivation"
            newDevice()
            val vaultKey = storeVault(locking.vault)
            val unlocked = if (locking.vault.withPasswordCopy) unlock(password) else repo.unlockWithBiometric()
            assertOpened("$what: the unlock", unlocked, vaultKey)
            locking.breakage?.let { breakTheQuickCopy(it) }
            val before = seen()
            val settingSaves = dataStore.saves.get()
            crypto.derivationGate.holdNext()
            val turnOn = async(Dispatchers.Default) { enableBiometric() }
            crypto.derivationGate.awaitHeld()
            try {
                assertSuccess("$what: lock, while the turn-on derives its key", repo.lock())
            } finally {
                crypto.derivationGate.release()
            }

            val result = withTimeout(DEADLOCK_GUARD_MS) { turnOn.await() }
            assertTrue("$what: expected an error, got $result", result is AppResult.Error)
            assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertEquals("$what: the text", locking.text, result.message)
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: no save of the setting", settingSaves, dataStore.saves.get())
            assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())
        }
    }

    @Test fun disableBiometric_savesTheSettingAlone() = runBlocking {
        // The turn-off saves the setting as off, under the auth lock, and nothing else: the quick
        // copy stays, and so does the open vault.
        val vaultKey = storeVault(Vault())
        assertOpened("the unlock", unlock(password), vaultKey)
        assertSuccess("the turn-on", enableBiometric())
        val held = keyHolder.requireKey()
        val lockHeldAtTheSettingSave = mutableListOf<Boolean>()
        dataStore.onSave = { lockHeldAtTheSettingSave += guard.mutex.isLocked }
        val before = seen()

        assertSuccess("the turn-off", repo.disableBiometricUnlock())

        assertEquals("Biometric unlock off", false, biometricSetting())
        assertEquals("One save of the setting, under the auth lock", listOf(true), lockHeldAtTheSettingSave)
        assertNothingSaved("the turn-off", before)
        assertNoKeystoreWork("the turn-off", before)
        assertQuickCopyOpensTo("the quick copy stays", vaultKey, QuickPair.V2)
        assertSame("The open vault keeps the key it holds", held, keyHolder.requireKey())
    }

    @Test fun disableBiometric_saysWhetherTheQuickCopyWaits() = runBlocking {
        // BE3: the turn-off leaves the quick copy as it is, and says that it waits for a
        // master-password unlock to remove it only while PIN unlock is off too and a pair of it
        // is stored: not while PIN unlock is on, not without a quick copy, and not when the
        // biometric setting cannot be read once it is saved.
        class Case(
            val what: String,
            val expected: AuthRepository.QuickCopyRemoval,
            val withPin: Boolean = false,
            val withQuickCopy: Boolean = true,
            val settingUnreadable: Boolean = false,
        )
        val cases = listOf(
            Case("PIN off", AuthRepository.QuickCopyRemoval.PENDING),
            Case("PIN on", AuthRepository.QuickCopyRemoval.NONE_PENDING, withPin = true),
            Case("PIN off, no quick copy", AuthRepository.QuickCopyRemoval.NONE_PENDING, withQuickCopy = false),
            Case(
                "PIN off, the biometric setting unreadable",
                AuthRepository.QuickCopyRemoval.NONE_PENDING,
                settingUnreadable = true,
            ),
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            val vaultKey = storeVault(Vault())
            assertOpened("$what: the unlock", unlock(password), vaultKey)
            if (case.withPin) assertSuccess("$what: the PIN set", setupPin())
            assertSuccess("$what: the turn-on", enableBiometric())
            if (!case.withQuickCopy) removeTheQuickCopy()
            val before = seen()
            dataStore.readsFail = case.settingUnreadable

            val result = repo.disableBiometricUnlock()

            dataStore.readsFail = false
            assertEquals(what, AppResult.Success(case.expected), result)
            assertEquals("$what: biometric unlock off", false, biometricSetting())
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
        }
    }

    // -- The PIN removal --------------------------------------------------------------------

    @Test fun removePin_keepsQuick_deletesNoKeys() = runBlocking {
        // A4: open vaults with a PIN whose quick copy the removal may not remove: the password
        // copy stored in this boot, or with a boot stamp that is missing or cannot be read, or
        // missing or clearly broken and so sealed in the removal itself; the quick copy failing
        // for a reason that may pass, such as a Keystore key that a load does not find on API
        // 26-30; or biometric unlock on, or its setting unreadable. One guarded save, under the
        // auth lock, removes the PIN check, with the password copy that the removal seals. The
        // quick copy stays on its key, no Keystore key is made or deleted, the open vault keeps
        // its key, and no sync starts. The removal says that the quick copy waits for a
        // master-password unlock to remove it while biometric unlock is off, and not when that
        // setting is on or cannot be read. The master password still opens the vault.
        class Case(
            val what: String,
            val vault: Vault,
            val pair: QuickPair,
            val expected: AuthRepository.QuickCopyRemoval,
            val inALaterBoot: Boolean = true,
            val breakThePasswordCopy: Boolean = false,
            val biometricOn: Boolean = false,
            val settingUnreadable: Boolean = false,
            val apiLevel: Int = Build.VERSION.SDK_INT,
            val beforeTheRemoval: () -> Unit = {},
        )
        val cases = listOf(
            Case(
                "the password copy stored in this boot",
                Vault(),
                QuickPair.V2,
                AuthRepository.QuickCopyRemoval.PENDING,
                inALaterBoot = false,
            ),
            Case(
                "no password copy, sealed in the removal",
                Vault(withPasswordCopy = false),
                QuickPair.V2,
                AuthRepository.QuickCopyRemoval.PENDING,
            ),
            Case(
                "the password copy clearly broken, sealed again in the removal",
                Vault(),
                QuickPair.V2,
                AuthRepository.QuickCopyRemoval.PENDING,
                breakThePasswordCopy = true,
            ),
            Case(
                "biometric unlock on, the quick copy on the legacy key",
                Vault(quick = Quick.V1),
                QuickPair.V1,
                AuthRepository.QuickCopyRemoval.NONE_PENDING,
                biometricOn = true,
            ),
            Case(
                "the biometric setting unreadable",
                Vault(),
                QuickPair.V2,
                AuthRepository.QuickCopyRemoval.NONE_PENDING,
                settingUnreadable = true,
            ),
            Case(
                "the boot stamp of the password copy missing",
                Vault(),
                QuickPair.V2,
                AuthRepository.QuickCopyRemoval.PENDING,
                beforeTheRemoval = { storeBootStamp(null) },
            ),
            Case(
                "the boot stamp of the password copy unreadable",
                Vault(),
                QuickPair.V2,
                AuthRepository.QuickCopyRemoval.PENDING,
                beforeTheRemoval = { storeBootStamp("not a boot stamp") },
            ),
            Case(
                "the Keystore key of the quick copy not found by a load on API 30",
                Vault(),
                QuickPair.V2,
                AuthRepository.QuickCopyRemoval.PENDING,
                apiLevel = Build.VERSION_CODES.R,
                beforeTheRemoval = { crypto.falseMissing(KEYSTORE_ALIAS_V2) },
            ),
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            sdkInt = case.apiLevel
            val vaultKey = storeVault(case.vault)
            val unlocked = if (case.vault.withPasswordCopy) unlock(password) else repo.unlockWithBiometric()
            assertOpened("$what: the unlock", unlocked, vaultKey)
            assertSuccess("$what: the PIN set", setupPin())
            if (case.inALaterBoot) {
                assertSuccess("$what: lock", repo.lock())
                nextBoot()
                assertOpened("$what: the PIN", repo.unlockWithPin(pin.toCharArray()), vaultKey)
            }
            if (case.breakThePasswordCopy) breakThePasswordCopy()
            case.beforeTheRemoval()
            if (case.biometricOn) dataStore.edit { it[KEY_BIOMETRIC_ENABLED] = true }
            val held = keyHolder.requireKey()
            val keyUnderTheAlias = crypto.keyUnder(case.pair.alias)
            val quickCopy = quickCopyOnDisk()
            val savedUnderTheAuthLock = mutableListOf<Boolean>()
            prefs.registerOnSharedPreferenceChangeListener { _, _ -> savedUnderTheAuthLock += guard.mutex.isLocked }
            val syncs = sync.handed.size
            val before = seen()
            dataStore.readsFail = case.settingUnreadable

            val result = removePin()

            dataStore.readsFail = false
            assertEquals(what, AppResult.Success(case.expected), result)
            val passwordCopyOpened = case.vault.withPasswordCopy && !case.breakThePasswordCopy
            val sealed = if (passwordCopyOpened) emptySet() else setOf(SP_VK_PW_COPY, SP_VK_PW_SINCE)
            assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
            assertEquals(
                "$what: the PIN check removed, with the password copy sealed in the removal",
                PIN_KEYS + sealed,
                changedKeys(before.disk, prefs.onDisk()),
            )
            assertTrue(
                "$what: that save, under the auth lock",
                savedUnderTheAuthLock.isNotEmpty() && savedUnderTheAuthLock.all { it },
            )
            if (case.settingUnreadable) {
                assertTrue(
                    "$what: the failed read is logged by its class name, got ${repositoryLogs()}",
                    repositoryLogs().contains("The biometric setting could not be read: IOException"),
                )
            }
            assertEquals("$what: the PIN is off", false, repo.isPinSetup().first())
            assertEquals("$what: the quick copy as it was", quickCopy, quickCopyOnDisk())
            assertQuickCopyOpensTo(what, vaultKey, case.pair)
            assertNoKeystoreWork(what, before)
            assertSame("$what: the alias keeps its key", keyUnderTheAlias, crypto.keyUnder(case.pair.alias))
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
            assertEquals("$what: no sync started", syncs, sync.handed.size)
            val biometricSettingBefore = if (case.biometricOn) true else null
            assertEquals("$what: the biometric setting as it was", biometricSettingBefore, biometricSetting())

            assertSuccess("$what: lock", repo.lock())
            assertOpened("$what: the password", unlock(password), vaultKey)
        }
    }

    @Test fun removePin_bioOff_removesPinAndQuickInOneCommit() = runBlocking {
        // D4-C: open vaults with both copies and a PIN, in a later boot than the password copy,
        // with biometric unlock off, never turned on or turned off. The removal's one guarded
        // save removes the PIN check and the whole quick copy, both pairs and ks_upgraded, also a
        // quick copy that never opens again (AE9). Only after that save reached storage are both
        // Keystore keys deleted, the legacy key's first. The open vault keeps its key, no sync
        // starts, and nothing waits for a later unlock. From then on the password copy alone
        // opens the vault.
        class Case(
            val what: String,
            val vault: Vault,
            val biometricTurnedOff: Boolean = false,
            val breakage: Breakage? = null,
        )
        val cases = listOf(
            Case(Vault().label, Vault()),
            Case(Vault(quick = Quick.V1).label, Vault(quick = Quick.V1)),
            Case(
                Vault(withSecretKey = true).label + ", biometric unlock turned off",
                Vault(withSecretKey = true),
                biometricTurnedOff = true,
            ),
            Case(Vault().label + ", the quick copy broken while open", Vault(), breakage = Breakage.TAG),
        )
        for (case in cases) {
            val what = case.what
            val withSecretKey = case.vault.withSecretKey
            newDevice()
            val vaultKey = storeVault(case.vault)
            assertOpened("$what: the unlock", unlock(password), vaultKey, withSecretKey)
            assertSuccess("$what: the PIN set", setupPin())
            if (case.biometricTurnedOff) {
                assertSuccess("$what: the turn-on", enableBiometric())
                assertSuccess("$what: the turn-off", repo.disableBiometricUnlock())
            }
            assertSuccess("$what: lock", repo.lock())
            nextBoot()
            assertOpened("$what: the PIN", repo.unlockWithPin(pin.toCharArray()), vaultKey, withSecretKey)
            case.breakage?.let { breakTheQuickCopy(it) }
            val held = keyHolder.requireKey()
            val syncs = sync.handed.size
            val disksAtDelete = mutableListOf<Map<String, Any>>()
            crypto.onDelete = { disksAtDelete += prefs.onDisk() }
            val before = seen()

            val result = removePin()

            assertEquals(what, AppResult.Success(AuthRepository.QuickCopyRemoval.NONE_PENDING), result)
            assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
            assertEquals(
                "$what: the PIN check and the whole quick copy removed, in that save",
                PIN_KEYS + before.disk.keys.filter { it in QUICK_COPY_KEYS },
                changedKeys(before.disk, prefs.onDisk()),
            )
            assertEquals("$what: no quick copy left", emptyMap<String, Any>(), quickCopyOnDisk())
            assertEquals("$what: the PIN is off", false, repo.isPinSetup().first())
            assertEquals("$what: no Keystore key made", before.keysCreated, crypto.keysCreated)
            assertEquals(
                "$what: the delete of both Keystore keys",
                before.keysDeleted + listOf(KEYSTORE_ALIAS_V1, KEYSTORE_ALIAS_V2),
                crypto.keysDeleted,
            )
            assertEquals("$what: each delete came after that save", List(2) { prefs.onDisk() }, disksAtDelete)
            assertTrue(
                "$what: the save is logged by what it stored, got ${repositoryLogs()}",
                repositoryLogs().contains("PIN removal save done: QUICK_COPY_REMOVED"),
            )
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
            assertEquals("$what: no sync started", syncs, sync.handed.size)

            assertSuccess("$what: lock", repo.lock())
            val next = seen()
            assertOpened(
                "$what: the password, through the password copy alone",
                unlock(password),
                vaultKey,
                withSecretKey,
            )
            assertNothingSaved("$what: that unlock", next)
            assertNoKeystoreWork("$what: that unlock", next)
        }
    }

    @Test fun removePin_bioOff_saveFails_deletesNoKeys() = runBlocking {
        // The save that would remove the PIN check and the quick copy does not reach storage. The
        // removal fails as that save does, with nothing changed and no Keystore key deleted, and
        // after a restart the PIN still opens the vault.
        val vaultKey = storeVault(Vault())
        assertOpened("the unlock", unlock(password), vaultKey)
        assertSuccess("the PIN set", setupPin())
        assertSuccess("lock", repo.lock())
        nextBoot()
        assertOpened("the PIN", repo.unlockWithPin(pin.toCharArray()), vaultKey)
        val before = seen()
        prefs.failNextCommit()

        val result = removePin()

        assertFailure("the removal", result, AuthFailure.AuthStorageWrite())
        assertTrue("The guard latches", guard.latched)
        assertEquals("The disk as it was", before.disk, prefs.onDisk())
        assertEquals("Memory put back", before.disk, prefs.all)
        assertNoKeystoreWork("the removal", before)

        restart()
        assertOpened("the PIN, after a restart", repo.unlockWithPin(pin.toCharArray()), vaultKey)
    }

    @Test fun removePin_passwordSealFails_keepsQuickAndKeys() = runBlocking {
        // A4: open vaults with a PIN and the quick copy alone, which a biometric unlock opened:
        // one with an Argon2id check, and one with the PBKDF2 check of the oldest versions, on
        // the legacy Keystore key. The password copy that the removal seals fails its reopen
        // proof, so its save removes the PIN check alone: the password check stays as it was, no
        // password copy is stored, the quick copy stays, and no Keystore key is made or deleted.
        // The master password still opens the vault, through the quick copy.
        class Case(val vault: Vault, val pair: QuickPair, val failure: String)
        val cases = listOf(
            Case(
                Vault(withPasswordCopy = false),
                QuickPair.V2,
                "The password copy was not sealed again: PasswordCopyProofException",
            ),
            Case(
                Vault(kdfVersion = KDF_LEGACY_PBKDF2, quick = Quick.V1, withPasswordCopy = false),
                QuickPair.V1,
                "The password check was not upgraded: PasswordCopyProofException",
            ),
        )
        for (case in cases) {
            val what = case.vault.label
            newDevice()
            val vaultKey = storeVault(case.vault)
            assertOpened("$what: the biometric unlock", repo.unlockWithBiometric(), vaultKey)
            assertSuccess("$what: the PIN set", setupPin())
            val held = keyHolder.requireKey()
            val keyUnderTheAlias = crypto.keyUnder(case.pair.alias)
            crypto.passwordCopyOpenError = IllegalStateException("Simulated: the copy cannot be opened now")
            val before = seen()

            assertSuccess(what, removePin())

            assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
            assertEquals("$what: the PIN check removed, alone", PIN_KEYS, changedKeys(before.disk, prefs.onDisk()))
            assertFalse("$what: no password copy stored", prefs.onDisk().containsKey(SP_VK_PW_COPY))
            assertTrue(
                "$what: the failed seal is logged by its class name, got ${repositoryLogs()}",
                repositoryLogs().contains(case.failure),
            )
            assertNoKeystoreWork(what, before)
            assertSame("$what: the alias keeps its key", keyUnderTheAlias, crypto.keyUnder(case.pair.alias))
            assertQuickCopyOpensTo(what, vaultKey, case.pair)
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())

            crypto.passwordCopyOpenError = null
            assertSuccess("$what: lock", repo.lock())
            assertOpened("$what: the password, through the quick copy", unlock(password), vaultKey)
        }
    }

    @Test fun removePin_wrongPassword_nothingSaved_pinStillWorks() = runBlocking {
        // Open vaults with a PIN and the quick copy alone, which a biometric unlock opened, so
        // that a removal would seal a password copy too, without a Secret Key and with one. A
        // wrong password fails as in the master-password unlock, as a failed attempt, before
        // anything is sealed or saved, and the Secret Key that the removal read for the check is
        // zeroed. The PIN still opens the vault.
        for (vault in listOf(Vault(withPasswordCopy = false), Vault(withSecretKey = true, withPasswordCopy = false))) {
            val what = vault.label
            newDevice()
            val vaultKey = storeVault(vault)
            assertOpened("$what: the biometric unlock", repo.unlockWithBiometric(), vaultKey, vault.withSecretKey)
            assertSuccess("$what: the PIN set", setupPin())
            val held = keyHolder.requireKey()
            val before = seen()
            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()
            val reads = skWrapper.unwrapped.size

            val result = removePin(wrongPassword)

            assertFailure(what, result, AuthFailure.WrongMasterPassword())
            assertTrue("$what: a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals(
                "$what: only the derivation of the check",
                derivations + 1,
                crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get(),
            )
            assertEquals(
                "$what: the Secret Key is read once, for the check, when the vault has one",
                reads + if (vault.withSecretKey) 1 else 0,
                skWrapper.unwrapped.size,
            )
            assertTrue("$what: and zeroed", skWrapper.unwrapped.all { copy -> copy.all { it == 0.toByte() } })
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())

            assertSuccess("$what: lock", repo.lock())
            assertOpened("$what: the PIN", repo.unlockWithPin(pin.toCharArray()), vaultKey, vault.withSecretKey)
        }
    }

    @Test fun removePin_copiesDisagreeWithTheKeyHeld_storedCopyMismatch_nothingSaved() = runBlocking {
        // R10: a stored copy that opens to another key than the key held stops the removal
        // before its save, also when the quick copy is clearly broken, and the PIN stays.
        class Case(val what: String, val quickBroken: Boolean = false, val copiesDiffer: Boolean = false)
        val cases = listOf(
            Case("both copies opening to the vault key, another key held"),
            Case(
                "the password copy opening to the vault key, the quick copy broken, another key held",
                quickBroken = true,
            ),
            Case("the two copies opening to different keys, the password copy's held", copiesDiffer = true),
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            val vaultKey = newVaultKey()
            val passwordCopyKey = if (case.copiesDiffer) newVaultKey() else vaultKey
            storeVault(Vault(), vaultKey, passwordCopyKey)
            // The PIN is set on the vault that the quick copy opens.
            assertOpened("$what: the biometric unlock", repo.unlockWithBiometric(), vaultKey)
            assertSuccess("$what: the PIN set", setupPin())
            if (case.quickBroken) breakTheQuickCopy(Breakage.TAG)
            keyHolder.setKey(SecretKeySpec(if (case.copiesDiffer) passwordCopyKey else newVaultKey(), "AES"))
            val held = keyHolder.requireKey()
            val before = seen()

            val result = removePin()

            assertFailure(what, result, AuthFailure.StoredCopyMismatch())
            assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: the PIN stays", true, repo.isPinSetup().first())
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
        }
    }

    @Test fun removePin_noPasswordCopy_sealsItInTheSave() = runBlocking {
        // Plan 4.12 step 4: open vaults with a PIN, which a biometric unlock opened, whose
        // password copy is missing, as in vaults from before the password copy: with an Argon2id
        // check, with an Argon2id check and a Secret Key, and with the PBKDF2 check of the oldest
        // versions, on the legacy Keystore key; and one whose password copy is clearly broken.
        // The save that removes the PIN check also seals the password copy, with the boot stamp
        // of that save, and moves a PBKDF2 check to Argon2id, as a master-password unlock does.
        // With a Secret Key, that copy opens only with K from the password and the Secret Key,
        // which the removal reads once and zeroes. The quick copy stays as it is, and no sync
        // starts.
        class Case(
            val vault: Vault,
            val pair: QuickPair,
            val saved: Set<String>,
            val repair: String,
            val passwordCopyBroken: Boolean = false,
        ) {
            val what = vault.label + if (passwordCopyBroken) ", the password copy clearly broken" else ""
        }
        val sealed = setOf(SP_VK_PW_COPY, SP_VK_PW_SINCE)
        val cases = listOf(
            Case(Vault(withPasswordCopy = false), QuickPair.V2, sealed, "PASSWORD_COPY_SEALED"),
            Case(Vault(withSecretKey = true, withPasswordCopy = false), QuickPair.V2, sealed, "PASSWORD_COPY_SEALED"),
            Case(
                Vault(kdfVersion = KDF_LEGACY_PBKDF2, quick = Quick.V1, withPasswordCopy = false),
                QuickPair.V1,
                setOf(SP_PASSWORD_VERIFIER, SP_KDF_VERSION) + sealed,
                "PASSWORD_CHECK_UPGRADED",
            ),
            Case(Vault(), QuickPair.V2, sealed, "PASSWORD_COPY_SEALED", passwordCopyBroken = true),
        )
        for (case in cases) {
            val what = case.what
            val withSecretKey = case.vault.withSecretKey
            newDevice()
            val vaultKey = storeVault(case.vault)
            assertOpened("$what: the biometric unlock", repo.unlockWithBiometric(), vaultKey, withSecretKey)
            assertSuccess("$what: the PIN set", setupPin())
            if (case.passwordCopyBroken) breakThePasswordCopy()
            // Later in this boot, so that the boot stamp of the save is not the one stored.
            bootStamp.stamp = "7:3660000"
            val held = keyHolder.requireKey()
            val quickCopy = quickCopyOnDisk()
            val syncs = sync.handed.size
            val before = seen()
            val reads = skWrapper.unwrapped.size
            val pbkdf2Calls = crypto.pbkdf2Calls.get()
            val argon2idCalls = crypto.argon2idCalls.get()

            assertSuccess(what, removePin())

            // The check derives K once, with PBKDF2 for the oldest check and Argon2id otherwise.
            // Beside an Argon2id check the password copy is sealed with that K; the upgrade of a
            // PBKDF2 check derives once more, with Argon2id, for its new check and copy.
            val upgrade = case.vault.kdfVersion == KDF_LEGACY_PBKDF2
            assertEquals("$what: PBKDF2 derivations", pbkdf2Calls + if (upgrade) 1 else 0, crypto.pbkdf2Calls.get())
            assertEquals("$what: Argon2id derivations", argon2idCalls + 1, crypto.argon2idCalls.get())
            assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
            assertEquals(
                "$what: the PIN check removed and the password copy stored, in that save",
                PIN_KEYS + case.saved,
                changedKeys(before.disk, prefs.onDisk()),
            )
            assertEquals("$what: the boot stamp of that save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
            assertNoKeystoreWork(what, before)
            assertTrue(
                "$what: the save is logged by what it stored, got ${repositoryLogs()}",
                repositoryLogs().contains("PIN removal save done: ${case.repair}"),
            )
            assertEquals(
                "$what: the Secret Key is read once, when the vault has one",
                reads + if (withSecretKey) 1 else 0,
                skWrapper.unwrapped.size,
            )
            assertTrue("$what: and zeroed", skWrapper.unwrapped.all { copy -> copy.all { it == 0.toByte() } })
            assertPasswordCopyOpensTo(what, vaultKey, password)
            if (withSecretKey) {
                assertEquals(
                    "$what: not with K from the password alone",
                    CopyOpen.Broken(clearly = true, BrokenReason.TAG),
                    copies.openPasswordCopy(kOf(password, withTheSecretKey = false)),
                )
            }
            assertEquals("$what: the quick copy as it was", quickCopy, quickCopyOnDisk())
            assertQuickCopyOpensTo(what, vaultKey, case.pair)
            assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
            assertEquals("$what: no sync started", syncs, sync.handed.size)

            // With the quick copy gone and no key held, the password opens the vault through the
            // password copy alone.
            removeTheQuickCopy()
            assertOpened(
                "$what: the password, through the password copy alone",
                unlock(password),
                vaultKey,
                withSecretKey,
            )
        }
    }

    @Test fun removePin_quickCopyDoesNotOpen_sealsNoQuickCopy() = runBlocking {
        // A4: in the boot in which the password copy was stored, the quick copy stays as it is
        // also when it does not open. Open vaults with a PIN whose pair in use is then broken in
        // each way so that it never opens again, the other pair absent. When the password copy
        // opens, the save removes the PIN check alone, where a master-password unlock, which
        // counts the PIN as on while its check is stored, would seal the quick copy again. When
        // the password copy is missing, or clearly broken, no stored copy opens, the open vault
        // keeps the key it holds (plan 4.2 step 7), and the save also seals a password copy of
        // that key, with the boot stamp of that save. No Keystore key is made or deleted, and the
        // master password then opens the vault through the password copy.
        class Case(val label: String, val vault: Vault, val breakThePasswordCopy: Boolean = false) {
            val passwordCopyOpens: Boolean get() = vault.withPasswordCopy && !breakThePasswordCopy
        }
        val cases = listOf(
            Case("the password copy opening", Vault()),
            Case("no password copy", Vault(withPasswordCopy = false)),
            Case("the password copy clearly broken", Vault(), breakThePasswordCopy = true),
        )
        for (case in cases) {
            for (breakage in Breakage.entries) {
                val what = "${case.label}, ${breakage.label}"
                newDevice()
                val vaultKey = storeVault(case.vault)
                val unlocked = if (case.vault.withPasswordCopy) unlock(password) else repo.unlockWithBiometric()
                assertOpened("$what: the unlock", unlocked, vaultKey)
                assertSuccess("$what: the PIN set", setupPin())
                val held = keyHolder.requireKey()
                if (case.breakThePasswordCopy) breakThePasswordCopy()
                breakTheQuickCopy(breakage)
                // Later in this boot, without a restart, so that the open vault stays open.
                bootStamp.stamp = "7:3660000"
                val quickCopy = quickCopyOnDisk()
                val before = seen()

                assertSuccess(what, removePin())

                val sealed = if (case.passwordCopyOpens) emptySet<String>() else setOf(SP_VK_PW_COPY, SP_VK_PW_SINCE)
                assertEquals("$what: one save", before.saves + 1, prefs.commitCount)
                assertEquals(
                    "$what: the PIN check removed, and nothing of the quick copy, in that save",
                    PIN_KEYS + sealed,
                    changedKeys(before.disk, prefs.onDisk()),
                )
                if (!case.passwordCopyOpens) {
                    assertEquals("$what: the boot stamp of that save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
                }
                assertNoKeystoreWork(what, before)
                assertEquals("$what: the quick copy as it was", quickCopy, quickCopyOnDisk())
                assertEquals("$what: the PIN is off", false, repo.isPinSetup().first())
                assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
                assertPasswordCopyOpensTo(what, vaultKey, password)

                assertSuccess("$what: lock", repo.lock())
                assertOpened("$what: the password, through the password copy", unlock(password), vaultKey)
            }
        }
    }

    @Test fun removePin_saveFails_nothingChanged_pinStillWorks() = runBlocking {
        // The removal's save does not reach storage: on a vault with both copies, and on one
        // without a password copy, whose save would have stored one. The removal fails as that
        // save does, with nothing changed and no Keystore key made or deleted, and until 1Key
        // restarts the next removal is refused before it derives any key. After a restart the
        // PIN still opens the vault.
        for (vault in listOf(Vault(), Vault(withPasswordCopy = false))) {
            val what = vault.label
            newDevice()
            val vaultKey = storeVault(vault)
            assertOpened("$what: the biometric unlock", repo.unlockWithBiometric(), vaultKey)
            assertSuccess("$what: the PIN set", setupPin())
            val before = seen()
            prefs.failNextCommit()

            val result = removePin()

            assertFailure(what, result, AuthFailure.AuthStorageWrite())
            assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertTrue("$what: the guard latches", guard.latched)
            assertEquals("$what: the disk as it was", before.disk, prefs.onDisk())
            assertEquals("$what: memory put back", before.disk, prefs.all)
            assertNoKeystoreWork(what, before)
            assertTrue("$what: the vault stays open", keyHolder.isUnlocked())

            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()
            assertFailure("$what: the next removal", removePin(), AuthFailure.AuthStateReadOnly())
            assertEquals("$what: no key derived", derivations, crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get())

            restart()
            assertOpened("$what: the PIN, after a restart", repo.unlockWithPin(pin.toCharArray()), vaultKey)
        }
    }

    @Test fun removePin_locked_changesNothing() = runBlocking {
        // A removal never opens the vault. Locked vaults with a PIN, with both copies and with
        // the quick copy alone: it fails with its text before it derives any key, and the PIN
        // still opens the vault.
        for (vault in listOf(Vault(), Vault(withPasswordCopy = false))) {
            val what = vault.label
            newDevice()
            val vaultKey = storeVault(vault)
            assertOpened("$what: the biometric unlock", repo.unlockWithBiometric(), vaultKey)
            assertSuccess("$what: the PIN set", setupPin())
            assertSuccess("$what: lock", repo.lock())
            val before = seen()
            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()

            assertPinNotRemoved(what, removePin())

            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: no key derived", derivations, crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get())
            assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())
            assertOpened("$what: the PIN", repo.unlockWithPin(pin.toCharArray()), vaultKey)
        }

        // Edge case 39, as in the turn-on of biometric unlock: a vault that locks while the
        // removal derives its key stays locked, and the removal fails with nothing saved: with
        // its text when a stored copy opens, and, when none opens, with the text of a
        // master-password unlock that opens no copy. The second vault has no password copy, and
        // its quick copy is then clearly broken.
        class Locking(val vault: Vault, val breakage: Breakage?, val text: String)
        val lockings = listOf(
            Locking(Vault(), null, pinNotRemoved),
            Locking(
                Vault(withPasswordCopy = false),
                Breakage.TAG,
                "V2 Keystore key not found - vault may need repair",
            ),
        )
        for (locking in lockings) {
            val what = "${locking.vault.label}, locked during the derivation"
            newDevice()
            val vaultKey = storeVault(locking.vault)
            assertOpened("$what: the biometric unlock", repo.unlockWithBiometric(), vaultKey)
            assertSuccess("$what: the PIN set", setupPin())
            locking.breakage?.let { breakTheQuickCopy(it) }
            val before = seen()
            crypto.derivationGate.holdNext()
            val removal = async(Dispatchers.Default) { removePin() }
            crypto.derivationGate.awaitHeld()
            try {
                assertSuccess("$what: lock, while the removal derives its key", repo.lock())
            } finally {
                crypto.derivationGate.release()
            }

            val result = withTimeout(DEADLOCK_GUARD_MS) { removal.await() }
            assertTrue("$what: expected an error, got $result", result is AppResult.Error)
            assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertEquals("$what: the text", locking.text, result.message)
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())
            assertEquals("$what: the PIN stays", true, repo.isPinSetup().first())
        }
    }

    // -- Helpers ----------------------------------------------------------------------------

    /** What a password change finds held when it starts. */
    private enum class Held { NONE, THE_VAULT_KEY, THE_PASSWORD_COPY_KEY, ANOTHER_KEY }

    /**
     * Changes the master password from [oldPassword] to [newPassword], each in an array of its
     * own, which the change must zero whatever it returns.
     */
    private suspend fun changePassword(oldPassword: String = password): AppResult<Unit> {
        val old = oldPassword.toCharArray()
        val new = newPassword.toCharArray()
        val result = repo.changePassword(old, new)
        assertTrue("Both passwords must be zeroed", old.all { it == ' ' } && new.all { it == ' ' })
        return result
    }

    /** Sets [pin] as the PIN, from an array of its own, which every PIN set here must zero. */
    private suspend fun setupPin(): AppResult<Unit> {
        val typed = pin.toCharArray()
        val result = repo.setupPin(typed)
        assertTrue("The PIN must be zeroed", typed.all { it == ' ' })
        return result
    }

    /**
     * Turns biometric unlock on with [typed] as the master password, from an array of its own,
     * which every turn-on here must zero.
     */
    private suspend fun enableBiometric(typed: String = password): AppResult<Unit> {
        val array = typed.toCharArray()
        val result = repo.enableBiometricUnlock(array)
        assertTrue("The password must be zeroed", array.all { it == ' ' })
        return result
    }

    /**
     * Removes the PIN with [typed] as the master password, from an array of its own, which
     * every PIN removal here must zero.
     */
    private suspend fun removePin(typed: String = password): AppResult<AuthRepository.QuickCopyRemoval> {
        val array = typed.toCharArray()
        val result = repo.removePinWithPassword(array)
        assertTrue("The password must be zeroed", array.all { it == ' ' })
        return result
    }

    /** The biometric setting that the DataStore holds; null when none was ever saved. */
    private suspend fun biometricSetting(): Boolean? = dataStore.data.first()[KEY_BIOMETRIC_ENABLED]

    private suspend fun unlock(typed: String): AppResult<Unit> = repo.unlockWithPassword(typed.toCharArray())

    private suspend fun vaultVersion(): Int = VaultVersionTracker(dataStore).getVersion()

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
        if (vault.quick == Quick.V1) {
            val wrapped = crypto.wrapKey(key, crypto.getOrCreateLegacyKeystoreKey())
            edit.putString(SP_WRAPPED_KEY_CT, encode(wrapped.ciphertext))
                .putString(SP_WRAPPED_KEY_IV, encode(wrapped.iv))
        }
        if (vault.quick == Quick.V2) {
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
     * K as an unlock derives it from the stored state for [typed]: with the salt of the stored
     * check, the Argon2id parameters of the stored kdf_version and custom values, and the Secret
     * Key when [withTheSecretKey].
     */
    private fun kOf(
        typed: String,
        withTheSecretKey: Boolean = prefs.getBoolean(SP_SECRET_KEY_ENABLED, false),
    ): SecretKey {
        val salt = Base64.decode(storedCheck()[0], Base64.NO_WRAP)
        val params = kdfParamsForStoredVersion(prefs.getInt(SP_KDF_VERSION, KDF_LEGACY_PBKDF2)) {
            prefs.getInt(SP_KDF_CUSTOM_M, -1) to prefs.getInt(SP_KDF_CUSTOM_T, -1)
        }
        return if (withTheSecretKey) {
            val keystoreSecretKey = checkNotNull(keystoreSecretKey) { "The Keystore wraps no Secret Key" }
            crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(typed.toCharArray(), keystoreSecretKey, salt, params)
        } else {
            crypto.deriveKeyFromPasswordArgon2id(typed.toCharArray(), salt, params)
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

    /** Stores [stamp] as the boot stamp of the password copy, vk_pw_since, on disk and in memory; null removes it. */
    private fun storeBootStamp(stamp: String?) {
        val edit = prefs.edit()
        if (stamp == null) edit.remove(SP_VK_PW_SINCE) else edit.putString(SP_VK_PW_SINCE, stamp)
        assertTrue("The boot stamp must reach the disk", edit.commit())
    }

    /** Changes the last byte of the stored password copy, inside its tag, so that its tag fails. */
    private fun breakThePasswordCopy() {
        val blob = Base64.decode(checkNotNull(prefs.getString(SP_VK_PW_COPY, null)), Base64.NO_WRAP)
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 1).toByte()
        assertTrue(prefs.edit().putString(SP_VK_PW_COPY, Base64.encodeToString(blob, Base64.NO_WRAP)).commit())
    }

    /** How a test breaks the upgraded pair of the quick copy, the pair in use, so that it never opens again. */
    private enum class Breakage(val label: String) {
        ALIAS_LOST("the Keystore key of the quick copy gone, on API 31+"),
        TAG("the tag of the quick copy failing"),
        HALF_A_PAIR("the IV of the quick copy missing"),
    }

    /** Breaks the upgraded pair of the quick copy as [breakage] says, on disk and in memory. */
    private fun breakTheQuickCopy(breakage: Breakage) {
        when (breakage) {
            Breakage.ALIAS_LOST -> crypto.loseAlias(KEYSTORE_ALIAS_V2)
            Breakage.TAG -> {
                val sealed = Base64.decode(checkNotNull(prefs.getString(SP_WRAPPED_KEY_CT_V2, null)), Base64.NO_WRAP)
                sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 1).toByte()
                val edit = prefs.edit().putString(SP_WRAPPED_KEY_CT_V2, encode(sealed))
                assertTrue("The broken quick copy must reach the disk", edit.commit())
            }
            Breakage.HALF_A_PAIR -> {
                val edit = prefs.edit().remove(SP_WRAPPED_KEY_IV_V2)
                assertTrue("The broken quick copy must reach the disk", edit.commit())
            }
        }
    }

    /**
     * Removes the quick copy, both pairs and ks_upgraded, from the auth store, and restarts 1Key,
     * so that no key is held and only the password copy is left to open the vault.
     */
    private suspend fun removeTheQuickCopy() {
        val edit = prefs.edit()
        QUICK_COPY_KEYS.forEach { edit.remove(it) }
        assertTrue("The quick copy must be gone from the disk", edit.commit())
        restart()
        assertEquals("No quick copy", emptyMap<String, Any>(), quickCopyOnDisk())
    }

    private fun newVaultKey(): ByteArray = ByteArray(32).also(SecureRandom()::nextBytes)

    /** Each part as Base64 (NO_WRAP), joined with ':'. */
    private fun encode(vararg parts: ByteArray): String =
        parts.joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }

    /** The five keys of the quick copy that the disk holds: both pairs and ks_upgraded. */
    private fun quickCopyOnDisk(): Map<String, Any> = prefs.onDisk().filterKeys { it in QUICK_COPY_KEYS }

    /** The custom KDF values that the disk holds. */
    private fun customValuesOnDisk(): Map<String, Any> =
        prefs.onDisk().filterKeys { it == SP_KDF_CUSTOM_M || it == SP_KDF_CUSTOM_T }

    /** The keys whose values differ between [before] and [after], removed or added ones among them. */
    private fun changedKeys(before: Map<String, Any>, after: Map<String, Any>): Set<String> =
        (before.keys + after.keys).filterTo(HashSet()) { before[it] != after[it] }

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

    /** The call failed as [expected] does: an [AuthFailure] of its class, with its text. */
    private fun assertFailure(what: String, result: AppResult<*>, expected: AuthFailure) {
        assertTrue("$what: expected an error, got $result", result is AppResult.Error)
        val failure = (result as AppResult.Error).exception
        assertEquals("$what: the failure", expected.javaClass, failure.javaClass)
        assertEquals("$what: the text", expected.message, result.message)
    }

    private fun assertSuccess(what: String, result: AppResult<*>) {
        assertTrue("$what: expected success, got $result", result is AppResult.Success)
    }

    /** The stored password copy opens with K from [typed] to [vaultKey]. */
    private fun assertPasswordCopyOpensTo(what: String, vaultKey: ByteArray, typed: String) {
        assertTrue("$what: a password copy on disk", prefs.onDisk().containsKey(SP_VK_PW_COPY))
        val opened = copies.openPasswordCopy(kOf(typed))
        assertTrue("$what: the password copy must open, got $opened", opened is CopyOpen.Opened)
        assertArrayEquals("$what: to the vault key", vaultKey, (opened as CopyOpen.Opened).key.encoded)
    }

    /** The stored quick copy opens, from [pair], which ks_upgraded names, to [vaultKey]. */
    private fun assertQuickCopyOpensTo(what: String, vaultKey: ByteArray, pair: QuickPair) {
        val quickCopy = copies.openQuickCopy()
        assertEquals("$what: the pair in use", pair, quickCopy.referencedPair)
        val opened = quickCopy.referenced
        assertTrue("$what: the quick copy must open, got $opened", opened is CopyOpen.Opened)
        assertArrayEquals("$what: to the vault key", vaultKey, (opened as CopyOpen.Opened).key.encoded)
    }

    /** The PIN set failed with the text of a PIN set that cannot go ahead, and not as a wrong credential. */
    private fun assertPinNotSet(what: String, result: AppResult<Unit>) {
        assertTrue("$what: expected an error, got $result", result is AppResult.Error)
        assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
        assertEquals("$what: the text", pinNotSet, result.message)
    }

    /**
     * The turn-on failed with the text of a turn-on of biometric unlock that cannot go ahead, and
     * not as a wrong credential.
     */
    private fun assertBiometricNotOn(what: String, result: AppResult<Unit>) {
        assertTrue("$what: expected an error, got $result", result is AppResult.Error)
        assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
        assertEquals("$what: the text", biometricNotOn, result.message)
    }

    /** The PIN removal failed with the text of a PIN removal that cannot go ahead, and not as a wrong credential. */
    private fun assertPinNotRemoved(what: String, result: AppResult<*>) {
        assertTrue("$what: expected an error, got $result", result is AppResult.Error)
        assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
        assertEquals("$what: the text", pinNotRemoved, result.message)
    }

    private fun repositoryLogs(): List<String> = ShadowLog.getLogsForTag("AuthRepositoryImpl").map { it.msg }

    /** A new device with nothing stored, an empty Keystore, and 1Key started on it. Its logs start empty. */
    private suspend fun newDevice() {
        ShadowLog.clear()
        prefs = SimulatedDiskPrefs()
        crypto = FlowsCrypto()
        bootStamp = FakeBootStamp(context)
        keystoreSecretKey = null
        sdkInt = Build.VERSION.SDK_INT
        secureLockScreen = true
        // DataStore creates the file on first write, so it must not exist yet.
        val file = File(tempFolder.root, "password_copy_flows_${devices++}.preferences_pb")
        dataStore = WatchedDataStore(PreferenceDataStoreFactory.create(scope = newScope(), produceFile = { file }))
        startProcess()
    }

    /** Restarts 1Key on the device: memory is read again from the disk. */
    private suspend fun restart() {
        prefs.restart()
        startProcess()
    }

    /** The device restarts: the next boot count, a clock that starts again, and 1Key started anew. */
    private suspend fun nextBoot() {
        bootStamp.stamp = "${bootStamp.stamp.substringBefore(':').toInt() + 1}:60000"
        restart()
    }

    /**
     * Starts a process on the device as it is: a new guard, repository and in-memory state, with
     * the Secret Key that the Keystore keeps. Waits for its start-up work.
     */
    private suspend fun startProcess() {
        guard = AuthStoreGuard(prefs)
        skWrapper = InMemorySkWrapper(prefs, guard)
        keystoreSecretKey?.let { skWrapper.wrap(it, 1) }
        copies = VaultKeyCopies(prefs, crypto, sdkInt) { secureLockScreen }
        keyHolder = VaultKeyHolder()
        skHolder = SecretKeyHolder()
        sync = KeepingSync()
        val appScope = newScope()
        repo = AuthRepositoryImpl(
            dataStore = dataStore,
            authPrefs = prefs,
            guard = guard,
            crypto = crypto,
            vaultKeyCopies = copies,
            bootStamp = bootStamp,
            keyHolder = keyHolder,
            vaultVersionTracker = VaultVersionTracker(dataStore),
            syncEngine = sync,
            kdfMigrator = KdfMigrator(
                prefs, crypto, FixedCapacity(context), skWrapper, guard,
                copies, keyHolder, bootStamp,
            ),
            secretKeyWrapper = skWrapper,
            secretKeyHolder = skHolder,
            appScope = appScope,
        )
        appScope.coroutineContext.job.children.toList().forEach { it.join() }
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    /**
     * [TestCrypto] with a K that depends on the Argon2id parameters, as in
     * AuthRepositoryPasswordUnlockTest: the two derivations that take them also hash every field
     * of the [KdfParams] into K, so a check or copy made with other parameters than those that
     * the stored kdf_version stands for opens neither in an unlock nor with [kOf].
     *
     * While [passwordCopyOpenError] is set, each decryption with an AAD, which only a password
     * copy has, throws it: a failure that is not a tag failure. [nextPasswordCopyOpenError] is
     * thrown by the next such decryption only, which then clears it. [onDelete] runs at each
     * Keystore delete, before the delete is tried.
     */
    private class FlowsCrypto : TestCrypto() {
        @Volatile var passwordCopyOpenError: Exception? = null
        @Volatile var nextPasswordCopyOpenError: Exception? = null
        @Volatile var onDelete: ((alias: String) -> Unit)? = null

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
            if (aad != null) {
                passwordCopyOpenError?.let { throw it }
                nextPasswordCopyOpenError?.let {
                    nextPasswordCopyOpenError = null
                    throw it
                }
            }
            return super.decrypt(data, key, aad)
        }

        override fun deleteKeystoreKey(alias: String) {
            onDelete?.invoke(alias)
            super.deleteKeystoreKey(alias)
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

    /**
     * The DataStore of the device: [store] itself, with each save counted in [saves]. At each
     * save, [onSave] runs first, on the caller's thread, and the save that [failNextSave] asked
     * for then throws an IOException, as a write that does not reach storage does, with nothing
     * written. While [readsFail] is set, each read of its data throws an IOException.
     */
    private class WatchedDataStore(private val store: DataStore<Preferences>) : DataStore<Preferences> {
        val saves = AtomicInteger()
        @Volatile var onSave: (() -> Unit)? = null
        @Volatile var readsFail = false
        private val failNext = AtomicBoolean()

        /** The next save throws an IOException and writes nothing. */
        fun failNextSave() = failNext.set(true)

        override val data: Flow<Preferences> = flow {
            if (readsFail) throw IOException("Simulated: the DataStore cannot be read")
            emitAll(store.data)
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            saves.incrementAndGet()
            onSave?.invoke()
            if (failNext.getAndSet(false)) throw IOException("Simulated: the DataStore cannot be written")
            return store.updateData(transform)
        }
    }

    private companion object {
        /** Only so that a deadlock fails the test and cannot hang the suite. */
        const val DEADLOCK_GUARD_MS = 30_000L

        /** The custom strength of the vaults of [KDF_V3_CUSTOM]: 1 GiB and 16 iterations, above every preset. */
        val CUSTOM_PARAMS = KdfParams(mCostKiB = 1024 * 1024, tCost = 16, parallelism = 1)

        val QUICK_COPY_KEYS = setOf(
            SP_WRAPPED_KEY_CT,
            SP_WRAPPED_KEY_IV,
            SP_WRAPPED_KEY_CT_V2,
            SP_WRAPPED_KEY_IV_V2,
            SP_KEYSTORE_UPGRADED,
        )

        /** The three keys of the PIN check. */
        val PIN_KEYS = setOf(SP_PIN_SALT, SP_PIN_HASH, SP_PIN_KDF_VERSION)
    }
}
