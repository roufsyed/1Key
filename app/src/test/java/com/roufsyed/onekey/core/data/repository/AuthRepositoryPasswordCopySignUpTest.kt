package com.roufsyed.onekey.core.data.repository

import android.app.Application
import android.content.Context
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.BrokenReason
import com.roufsyed.onekey.core.security.CopyOpen
import com.roufsyed.onekey.core.security.EncryptedData
import com.roufsyed.onekey.core.security.KDF_LEGACY_ARGON2ID
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V1
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V2
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.PasswordCopyProof
import com.roufsyed.onekey.core.security.PasswordCopyProofException
import com.roufsyed.onekey.core.security.QuickPair
import com.roufsyed.onekey.core.security.SP_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_KEYSTORE_UPGRADED
import com.roufsyed.onekey.core.security.SP_PASSWORD_VERIFIER
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_ENABLED
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_WRAPPED
import com.roufsyed.onekey.core.security.SP_SETUP_COMPLETE
import com.roufsyed.onekey.core.security.SP_SK_ACTIVE_ALIAS_VERSION
import com.roufsyed.onekey.core.security.SP_SK_OPTED_OUT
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
import com.roufsyed.onekey.testing.NoSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * The password copy at sign-up. Every sign-up stores the password copy of the new vault key
 * (vk_pw_copy) and the boot stamp of its save (vk_pw_since) in the one save that stores the
 * password check and the quick copy. The copy opens with K from the master password, and from
 * the Secret Key when the vault has one, derived with the salt of the stored password check and
 * the parameters of the stored kdf_version, as an unlock derives it. A copy that fails its
 * reopen proof is left out, and the vault is made as vaults were made before the password copy.
 * Any other failure, and a save that fails, leave nothing saved and the vault locked.
 *
 * Runs the real repository and the real [VaultKeyCopies] on [SimulatedDiskPrefs], which keeps
 * memory and disk apart and counts the saves, with [FaultyCrypto], a [TestCrypto] whose K
 * depends on the Argon2id parameters, for the Keystore keys and Argon2id, [InMemorySkWrapper]
 * for the Secret Key wrap and [FakeBootStamp] for the boot stamp.
 * A new vault is unlocked again in the process that made it, as the Secret Key wrapper holds
 * the Secret Key in that process only. What its save stored is then read in a new process,
 * from what reached the disk.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthRepositoryPasswordCopySignUpTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private val scopes = mutableListOf<CoroutineScope>()
    private var devices = 0

    // One device; newDevice() replaces them all.
    private lateinit var prefs: SimulatedDiskPrefs
    private lateinit var crypto: FaultyCrypto
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var bootStamp: FakeBootStamp

    // One process on that device; startProcess() replaces them all.
    private lateinit var guard: AuthStoreGuard
    private lateinit var copies: VaultKeyCopies
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var skHolder: SecretKeyHolder
    private lateinit var repo: AuthRepositoryImpl

    private val password = "correct horse battery"
    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 7 + 3).toByte() }

    /** A sign-up, and whether the vault it makes has a Secret Key. */
    private enum class SignUp(val label: String, val withSecretKey: Boolean) {
        PASSWORD_ONLY("sign-up with the password only", withSecretKey = false),
        WITH_A_SECRET_KEY("sign-up with a Secret Key", withSecretKey = true),
        OPTING_OUT("sign-up opting out of the Secret Key", withSecretKey = false),
        FROM_A_BACKUP("sign-up from a backup with a Secret Key", withSecretKey = true),
    }

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        runBlocking { newDevice() }
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    // -- Both copies in one save -----------------------------------------------

    @Test fun plain_writesBothCopiesInOneCommit() = runBlocking {
        bootStamp.stamp = "12:345678"
        val saves = prefs.commitCount

        assertSuccess("sign-up", repo.setupMasterPassword(password.toCharArray()))

        assertEquals("One save", 1, prefs.commitCount - saves)
        assertEquals(
            "That save stored the vault with both copies, and nothing else",
            setOf(
                SP_SETUP_COMPLETE,
                SP_WRAPPED_KEY_CT_V2,
                SP_WRAPPED_KEY_IV_V2,
                SP_KEYSTORE_UPGRADED,
                SP_PASSWORD_VERIFIER,
                SP_KDF_VERSION,
                SP_VK_PW_COPY,
                SP_VK_PW_SINCE,
            ),
            prefs.onDisk().keys,
        )
        assertEquals("The quick copy is on the upgraded key", true, prefs.onDisk()[SP_KEYSTORE_UPGRADED])
        val vaultKey = assertNewVaultUnlocks("sign-up")
        restart()
        assertBothCopiesOpen("sign-up", SignUp.PASSWORD_ONLY, vaultKey, stamp = "12:345678")
    }

    @Test fun withSecretKey_passwordCopyNeedsSecretKey() = runBlocking {
        bootStamp.stamp = "3:1000"
        val saves = prefs.commitCount

        assertSuccess("sign-up", repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()))

        assertEquals("One save", 1, prefs.commitCount - saves)
        val disk = prefs.onDisk()
        assertEquals(true, disk[SP_SECRET_KEY_ENABLED])
        assertTrue(
            "The Secret Key's own keys are in that save",
            disk.keys.containsAll(listOf(SP_SECRET_KEY_WRAPPED, SP_SK_ACTIVE_ALIAS_VERSION)),
        )
        val vaultKey = assertNewVaultUnlocks("sign-up")
        restart()
        assertBothCopiesOpen("sign-up", SignUp.WITH_A_SECRET_KEY, vaultKey, stamp = "3:1000")
        assertNeedsTheSecretKey("sign-up")
    }

    @Test fun optOut_flagInSameCommit() = runBlocking {
        bootStamp.stamp = "5:42"
        val saves = prefs.commitCount

        assertSuccess("sign-up", repo.setupMasterPasswordOptingOutOfSecretKey(password.toCharArray()))

        assertEquals("One save, with the opt-out flag in it", 1, prefs.commitCount - saves)
        val disk = prefs.onDisk()
        assertEquals(true, disk[SP_SK_OPTED_OUT])
        assertNull("The vault has no Secret Key", disk[SP_SECRET_KEY_ENABLED])
        val vaultKey = assertNewVaultUnlocks("sign-up")
        restart()
        assertBothCopiesOpen("sign-up", SignUp.OPTING_OUT, vaultKey, stamp = "5:42")
        assertEquals("Settings shows the opt-out", true, repo.observeSecretKeyOptedOut().first())
    }

    @Test fun fromBackupWithSecretKey() = runBlocking {
        // An opt-out flag that an earlier vault on this phone left: the restore removes it.
        assertTrue(prefs.edit().putBoolean(SP_SK_OPTED_OUT, true).commit())
        bootStamp.stamp = "9:99999"
        val saves = prefs.commitCount

        assertSuccess("restore", repo.setupWithSecretKeyFromBackup(password.toCharArray(), secretKey.copyOf()))

        assertEquals("One save", 1, prefs.commitCount - saves)
        val disk = prefs.onDisk()
        assertEquals(true, disk[SP_SECRET_KEY_ENABLED])
        assertNull("The earlier opt-out is gone, in that save", disk[SP_SK_OPTED_OUT])
        val vaultKey = assertNewVaultUnlocks("restore")
        restart()
        assertBothCopiesOpen("restore", SignUp.FROM_A_BACKUP, vaultKey, stamp = "9:99999")
        assertNeedsTheSecretKey("restore")
    }

    // -- A copy that fails a proof ---------------------------------------------

    @Test fun passwordSealFails_keepsQuickOnly() = runBlocking {
        for (signUp in SignUp.entries) {
            val what = signUp.label
            newDevice()
            // A password copy and its boot stamp that an earlier vault on this phone left, as a
            // second try of a restore finds them: the save removes them.
            assertTrue(
                prefs.edit()
                    .putString(SP_VK_PW_COPY, "the copy of an earlier vault")
                    .putString(SP_VK_PW_SINCE, "1:1000")
                    .commit(),
            )
            crypto.passwordCopyOpensToAnotherKey = true
            val saves = prefs.commitCount
            val derivations = crypto.argon2idCalls.get()
            val logged = leftOutLogs().size

            assertSuccess(what, signUp.run())

            assertEquals("$what: the check alone is made again", 2, crypto.argon2idCalls.get() - derivations)
            assertEquals("$what: one save", 1, prefs.commitCount - saves)
            assertEquals("$what: one log line, with the class name only", logged + 1, leftOutLogs().size)
            crypto.passwordCopyOpensToAnotherKey = false
            val disk = prefs.onDisk()
            assertFalse("$what: no password copy", SP_VK_PW_COPY in disk)
            assertFalse("$what: and no boot stamp", SP_VK_PW_SINCE in disk)
            assertEquals("$what: kdf_version 1", KDF_LEGACY_ARGON2ID, disk[SP_KDF_VERSION])
            val optedOut = disk[SP_SK_OPTED_OUT] == true
            assertEquals("$what: the opt-out flag goes with the vault", signUp == SignUp.OPTING_OUT, optedOut)
            val vaultKey = assertNewVaultUnlocks(what)
            restart()
            assertTrue("$what: the check opens with K", checkOpens(storedK(signUp.withSecretKey)))
            assertQuickCopyOpensTo(what, vaultKey)
        }
    }

    @Test fun passwordCheckFailsItsProof_signUpFailsWithNothingSaved() = runBlocking {
        // Only the copy's reopen proof may fail with the vault made all the same.
        for (signUp in SignUp.entries) {
            val what = signUp.label
            newDevice()
            crypto.passwordCheckOpensToAnotherText = true
            val saves = prefs.commitCount

            val result = signUp.run()

            assertTrue("$what: expected an error, got $result", result is AppResult.Error)
            val error = (result as AppResult.Error).exception
            assertTrue("$what: the proof failed, got $error", error is PasswordCopyProofException)
            assertEquals(what, PasswordCopyProof.VERIFIER, (error as PasswordCopyProofException).proof)
            assertNothingSaved(what, saves)
            assertFalse("$what: no save failed", guard.latched)
            assertTrue("$what: the copy was not left out", leftOutLogs().isEmpty())
        }
    }

    // -- The quick copy --------------------------------------------------------

    @Test fun upgradedQuickCopyFailsItsProof_signUpUsesTheLegacyKey() = runBlocking {
        // Right after it is made, the upgraded key is reported missing once, as API 26-30 can
        // report a key that is there. Sign-up then seals the quick copy on the legacy key,
        // which a strict seal on this phone, which has a secure lock screen, would not.
        crypto.onKeyGenerated = { alias -> if (alias == KEYSTORE_ALIAS_V2) crypto.falseMissing(KEYSTORE_ALIAS_V2) }
        bootStamp.stamp = "4:2"

        assertSuccess("sign-up", repo.setupMasterPassword(password.toCharArray()))

        assertEquals(listOf(KEYSTORE_ALIAS_V2, KEYSTORE_ALIAS_V1), crypto.keysCreated)
        val disk = prefs.onDisk()
        assertEquals("ks_upgraded names the legacy pair", false, disk[SP_KEYSTORE_UPGRADED])
        assertTrue(disk.keys.containsAll(listOf(SP_WRAPPED_KEY_CT, SP_WRAPPED_KEY_IV)))
        assertFalse("No upgraded pair", SP_WRAPPED_KEY_CT_V2 in disk || SP_WRAPPED_KEY_IV_V2 in disk)
        crypto.onKeyGenerated = null
        val vaultKey = keyHolder.requireKey().encoded
        restart()
        assertEquals(QuickPair.V1, copies.openQuickCopy().referencedPair)
        assertBothCopiesOpen("sign-up", SignUp.PASSWORD_ONLY, vaultKey, stamp = "4:2")
    }

    @Test fun noQuickCopyPassesItsProof_signUpFailsWithNothingSaved() = runBlocking {
        // No upgraded key can be made, and the legacy key is reported missing once right after
        // it is made, so no quick copy passes its proof.
        for (signUp in SignUp.entries) {
            val what = signUp.label
            newDevice()
            crypto.failUpgradedKey = true
            crypto.onKeyGenerated = { alias -> if (alias == KEYSTORE_ALIAS_V1) crypto.falseMissing(KEYSTORE_ALIAS_V1) }
            val saves = prefs.commitCount

            val result = signUp.run()

            assertTrue("$what: expected an error, got $result", result is AppResult.Error)
            // Its own class only: a password copy's proof failure is an IllegalStateException too.
            val error = (result as AppResult.Error).exception
            assertEquals("$what: the quick copy's proof failed", IllegalStateException::class.java, error.javaClass)
            assertEquals(what, "The Keystore reports no key under the alias of the new quick copy", error.message)
            assertNothingSaved(what, saves)
            assertFalse("$what: no save failed", guard.latched)
        }
    }

    @Test fun everySignUp_removesTheOtherPair() = runBlocking {
        // The pair that a sign-up writes, and the other pair, which an earlier vault on this
        // phone left, as a second try of a restore finds it: the save removes it.
        class Case(val label: String, val upgraded: Boolean, val written: Set<String>, val leftOver: Set<String>)
        val legacyPair = setOf(SP_WRAPPED_KEY_CT, SP_WRAPPED_KEY_IV)
        val upgradedPair = setOf(SP_WRAPPED_KEY_CT_V2, SP_WRAPPED_KEY_IV_V2)
        val cases = listOf(
            Case("on the upgraded key", upgraded = true, written = upgradedPair, leftOver = legacyPair),
            Case("on the legacy key", upgraded = false, written = legacyPair, leftOver = upgradedPair),
        )
        for (signUp in SignUp.entries) {
            for (case in cases) {
                val what = "${signUp.label}, ${case.label}"
                newDevice()
                val earlier = prefs.edit().putBoolean(SP_KEYSTORE_UPGRADED, !case.upgraded)
                case.leftOver.forEach { earlier.putString(it, "the quick copy of an earlier vault") }
                assertTrue(earlier.commit())
                crypto.failUpgradedKey = !case.upgraded
                val saves = prefs.commitCount

                assertSuccess(what, signUp.run())

                assertEquals("$what: one save", 1, prefs.commitCount - saves)
                val disk = prefs.onDisk()
                assertEquals("$what: ks_upgraded names the pair written", case.upgraded, disk[SP_KEYSTORE_UPGRADED])
                assertTrue("$what: the pair written", disk.keys.containsAll(case.written))
                assertTrue("$what: the other pair is gone", disk.keys.none { it in case.leftOver })
                assertNewVaultUnlocks(what)
            }
        }
    }

    // -- A save that fails ------------------------------------------------------

    @Test fun commitFails_memoryRestored_setupIncomplete() = runBlocking {
        for (signUp in SignUp.entries) {
            val what = signUp.label
            newDevice()
            val typed = password.toCharArray()
            prefs.failNextCommit()

            val result = signUp.run(typed)

            assertTrue("$what: expected an error, got $result", result is AppResult.Error)
            assertTrue("$what: AuthStorageWrite", (result as AppResult.Error).exception is AuthFailure.AuthStorageWrite)
            assertEquals(what, AuthFailure.AuthStorageWrite().message, result.message)
            assertTrue("$what: the guard latched", guard.latched)
            assertFalse("$what: memory was restored", guard.failedClosed)
            assertEquals("$what: memory holds neither copy nor anything else", emptyMap<String, Any?>(), prefs.all)
            assertEquals("$what: nothing reached the disk", emptyMap<String, Any>(), prefs.onDisk())
            assertFalse("$what: setup stays incomplete", repo.isSetupComplete().first())
            assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())
            assertFalse("$what: no Secret Key is held", skHolder.isPresent())
            assertArrayEquals("$what: the password stays its owner's to zero", password.toCharArray(), typed)
        }
    }

    @Test fun signUpCommitFails_recreate_unlockFindsNoVault() = runBlocking {
        for (signUp in SignUp.entries) {
            val what = signUp.label
            newDevice()
            prefs.failNextCommit()
            assertTrue("$what: expected an error", signUp.run() is AppResult.Error)

            // The same process, as after its Activity is recreated: onboarding again, and no
            // vault for the unlock to open, until 1Key restarts.
            assertFalse("$what: setup stays incomplete", repo.isSetupComplete().first())
            val unlock = repo.unlockWithPassword(password.toCharArray())
            assertTrue("$what: the unlock finds no vault, got $unlock", unlock is AppResult.Error)
            assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())
            val again = signUp.run()
            val refused = (again as? AppResult.Error)?.exception
            assertTrue("$what: a new sign-up waits for a restart, got $again", refused is AuthFailure.AuthStateReadOnly)
            assertEquals("$what: nothing reached the disk", emptyMap<String, Any>(), prefs.onDisk())

            // After a restart, the sign-up makes the vault with both copies.
            restart()
            assertFalse("$what: still no vault after a restart", repo.isSetupComplete().first())
            bootStamp.stamp = "21:7"
            assertSuccess(what, signUp.run())
            val vaultKey = assertNewVaultUnlocks(what)
            restart()
            assertBothCopiesOpen(what, signUp, vaultKey, stamp = "21:7")
        }
    }

    // -- Helpers ---------------------------------------------------------------

    private suspend fun SignUp.run(typed: CharArray = password.toCharArray()): AppResult<Unit> = when (this) {
        SignUp.PASSWORD_ONLY -> repo.setupMasterPassword(typed)
        SignUp.WITH_A_SECRET_KEY -> repo.setupMasterPasswordWithSecretKey(typed, secretKey.copyOf())
        SignUp.OPTING_OUT -> repo.setupMasterPasswordOptingOutOfSecretKey(typed)
        SignUp.FROM_A_BACKUP -> repo.setupWithSecretKeyFromBackup(typed, secretKey.copyOf())
    }

    /**
     * The vault that a sign-up has just made and opened: memory holds what reached the disk,
     * and after a lock a password unlock opens the vault with the same key.
     *
     * @return that key's bytes.
     */
    private suspend fun assertNewVaultUnlocks(what: String): ByteArray {
        val vaultKey = keyHolder.requireKey().encoded
        assertEquals("$what: memory holds what reached the disk", prefs.onDisk(), prefs.all)
        assertSuccess("$what: lock", repo.lock())
        assertFalse("$what: locked", keyHolder.isUnlocked())
        assertSuccess("$what: unlock", repo.unlockWithPassword(password.toCharArray()))
        assertArrayEquals("$what: the unlock holds the vault key", vaultKey, keyHolder.requireKey().encoded)
        return vaultKey
    }

    /**
     * What a sign-up of [signUp] stored opens: its password copy with K from the password (and
     * the Secret Key when the vault has one) and the salt of the stored check, and its quick
     * copy, both to [vaultKey]. Its boot stamp is [stamp].
     */
    private fun assertBothCopiesOpen(what: String, signUp: SignUp, vaultKey: ByteArray, stamp: String) {
        val opened = copies.openPasswordCopy(storedK(signUp.withSecretKey))
        assertTrue("$what: the password copy must open, got $opened", opened is CopyOpen.Opened)
        assertArrayEquals("$what: to the vault key", vaultKey, (opened as CopyOpen.Opened).key.encoded)
        assertTrue("$what: the check opens with that K", checkOpens(storedK(signUp.withSecretKey)))
        assertEquals("$what: kdf_version 1", KDF_LEGACY_ARGON2ID, prefs.getInt(SP_KDF_VERSION, -1))
        assertEquals("$what: the boot stamp of the save", stamp, prefs.getString(SP_VK_PW_SINCE, null))
        assertQuickCopyOpensTo(what, vaultKey)
    }

    /** The stored password copy does not open with K from the password alone. */
    private fun assertNeedsTheSecretKey(what: String) {
        val opened = copies.openPasswordCopy(storedK(withSecretKey = false))
        val tagFails = CopyOpen.Broken(clearly = true, BrokenReason.TAG)
        assertEquals("$what: the password alone must not open the copy", tagFails, opened)
    }

    private fun assertQuickCopyOpensTo(what: String, vaultKey: ByteArray) {
        val opened = copies.openQuickCopy().opened
        assertNotNull("$what: the quick copy must open", opened)
        assertArrayEquals("$what: to the vault key", vaultKey, opened!!.key.encoded)
    }

    /** A sign-up that failed before its save: nothing saved, nothing open, no Secret Key held. */
    private suspend fun assertNothingSaved(what: String, savesBefore: Int) {
        assertEquals("$what: no save", 0, prefs.commitCount - savesBefore)
        assertEquals("$what: nothing in memory", emptyMap<String, Any?>(), prefs.all)
        assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())
        assertFalse("$what: no Secret Key is held", skHolder.isPresent())
        assertFalse("$what: setup stays incomplete", repo.isSetupComplete().first())
    }

    /**
     * K as an unlock derives it: from the password, the Secret Key when [withSecretKey], the
     * salt of the stored check, and the Argon2id parameters that the stored kdf_version stands
     * for.
     */
    private fun storedK(withSecretKey: Boolean): SecretKey {
        val salt = Base64.decode(storedCheck()[0], Base64.NO_WRAP)
        val params = kdfParamsForStoredVersion(prefs.getInt(SP_KDF_VERSION, -1)) {
            error("A new vault stores no custom KDF values")
        }
        return if (withSecretKey) {
            crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(password.toCharArray(), secretKey, salt, params)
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

    /** The log lines of a vault made without its password copy, each checked to name the class only. */
    private fun leftOutLogs(): List<String> =
        ShadowLog.getLogsForTag("AuthRepositoryImpl").map { it.msg }
            .filter { it.startsWith("The new vault is made without") }
            .onEach { assertEquals("The new vault is made without its password copy: PasswordCopyProofException", it) }

    /** A new device, with nothing stored, an empty Keystore and 1Key started on it. */
    private suspend fun newDevice() {
        prefs = SimulatedDiskPrefs()
        crypto = FaultyCrypto()
        bootStamp = FakeBootStamp(context)
        // DataStore creates the file on first write, so it must not exist yet.
        val file = File(tempFolder.root, "password_copy_sign_up_${devices++}.preferences_pb")
        dataStore = PreferenceDataStoreFactory.create(scope = newScope(), produceFile = { file })
        startProcess()
    }

    /** Restarts 1Key on the device: memory is read again from the disk. */
    private suspend fun restart() {
        prefs.restart()
        startProcess()
    }

    /**
     * Starts a process on the device as it is: a new guard, repository and in-memory state.
     * Waits for its start-up work.
     */
    private suspend fun startProcess() {
        guard = AuthStoreGuard(prefs)
        val skWrapper = InMemorySkWrapper(prefs, guard)
        copies = vaultKeyCopiesOn(prefs, crypto)
        keyHolder = VaultKeyHolder()
        skHolder = SecretKeyHolder()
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
            syncEngine = NoSync,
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

    private fun assertSuccess(what: String, result: AppResult<*>) {
        assertTrue("$what: expected success, got $result", result is AppResult.Success)
    }

    /**
     * [TestCrypto] with a K that depends on the Argon2id parameters, and two faults in what a
     * decryption hands out.
     *
     * TestCrypto's K ignores the parameters. Here the two derivations that take them, which
     * sign-up and the unlock use, also hash every field of the [KdfParams] into K, as a real
     * Argon2id run depends on each of them. So a check or copy made with other parameters than
     * the ones the stored kdf_version stands for opens neither in the unlock nor with [storedK].
     *
     * With [passwordCopyOpensToAnotherKey], a decryption with an AAD, which in sign-up only the
     * password copy has, gives another key, so a new copy fails its reopen proof. With
     * [passwordCheckOpensToAnotherText], a password check gives another text than "VALID", so a
     * new check fails its proof.
     */
    private class FaultyCrypto : TestCrypto() {
        @Volatile var passwordCopyOpensToAnotherKey = false
        @Volatile var passwordCheckOpensToAnotherText = false

        override fun deriveKeyFromPasswordArgon2id(password: CharArray, salt: ByteArray, params: KdfParams): SecretKey =
            withParams(super.deriveKeyFromPasswordArgon2id(password, salt, params), params)

        override fun deriveKeyFromPasswordWithSecretKeyArgon2id(
            password: CharArray,
            secretKey: ByteArray,
            salt: ByteArray,
            params: KdfParams,
        ): SecretKey =
            withParams(super.deriveKeyFromPasswordWithSecretKeyArgon2id(password, secretKey, salt, params), params)

        /** A key made with SHA-256 from [key]'s bytes and every field of [params]. */
        private fun withParams(key: SecretKey, params: KdfParams): SecretKey {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(key.encoded)
            for (field in intArrayOf(params.mCostKiB, params.tCost, params.parallelism, params.hashLengthBytes)) {
                digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(field).array())
            }
            return SecretKeySpec(digest.digest(), "AES")
        }

        override fun decrypt(data: EncryptedData, key: SecretKey, aad: ByteArray?): ByteArray {
            val plain = super.decrypt(data, key, aad)
            if (aad != null && passwordCopyOpensToAnotherKey) plain[0] = (plain[0].toInt() xor 1).toByte()
            if (aad == null && passwordCheckOpensToAnotherText && plain.contentEquals(VALID)) {
                plain[0] = 'X'.code.toByte()
            }
            return plain
        }

        private companion object {
            val VALID = "VALID".toByteArray(Charsets.UTF_8)
        }
    }
}
