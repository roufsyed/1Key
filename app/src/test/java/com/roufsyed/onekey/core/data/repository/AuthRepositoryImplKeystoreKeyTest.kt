package com.roufsyed.onekey.core.data.repository

import android.app.Application
import android.content.Context
import android.util.Base64
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.EncryptedData
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V1
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V2
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.SP_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_KEYSTORE_UPGRADED
import com.roufsyed.onekey.core.security.SP_PASSWORD_VERIFIER
import com.roufsyed.onekey.core.security.SP_PIN_HASH
import com.roufsyed.onekey.core.security.SP_PIN_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_PIN_SALT
import com.roufsyed.onekey.core.security.SP_VK_PW_COPY
import com.roufsyed.onekey.core.security.SP_VK_PW_SINCE
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_CT
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_CT_V2
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_IV
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_IV_V2
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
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
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/**
 * Opening the stored vault key never creates a Keystore key. The password, PIN and
 * biometric unlocks all open it with the Keystore key that wrapped it, and they only load
 * that key.
 *
 * Making a key under an alias that still holds one destroys the old key: on API 26-30 the
 * key generator deletes the alias before it generates, and on API 31+ keystore2 moves the
 * alias to the new key and drops the old one. And on API 26-30 the Keystore can report a
 * key as missing while it is still there, because a failed call to the keystore service
 * reads as "no such key". So an unlock that made the key it could not load would, after
 * one temporary Keystore failure, destroy the only key that opens the vault. Instead, an
 * unlock whose Keystore key cannot be loaded fails, and creates, saves and deletes
 * nothing. Sign-up, the move from the legacy key to the upgraded key, and the repair of a
 * quick copy in a master-password unlock whose password copy opened still create their
 * keys: they are meant to.
 *
 * The vaults here have no password copy, as vaults made before it had none, unless a test
 * says otherwise: a password unlock that opens its password copy does not need the Keystore
 * key (AuthRepositoryPasswordUnlockTest).
 *
 * Runs the real [AuthRepositoryImpl] on [SimulatedDiskPrefs], which shows the auth store
 * in memory and on disk and counts its saves. Robolectric has no AndroidKeyStore, so
 * [TestCrypto] stands in for it: its Keystore starts empty, can lose a key, can report a
 * key as missing once the way API 26-30 can, and puts a new key under an alias that is
 * generated again. Robolectric runs this at API 34. The repository does not look at the
 * API level when it opens the vault key, so the code tested here is the code that runs
 * on API 26-30. Each unlock is tried on every kind of [Vault].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthRepositoryImplKeystoreKeyTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private val scopes = mutableListOf<CoroutineScope>()
    private var phones = 0

    // One phone; newPhone() replaces them all.
    private lateinit var prefs: SimulatedDiskPrefs
    private lateinit var crypto: TestCrypto
    private lateinit var guard: AuthStoreGuard
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var bootStamp: FakeBootStamp
    private lateinit var repo: AuthRepositoryImpl

    private val password = "correct horse battery"
    private val pin = "123456"
    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 7 + 3).toByte() }

    /**
     * A vault the unlocks are tried on: which Keystore key wraps its vault key, where the
     * store keeps the wrapped copy, what the store holds under ks_upgraded (null for
     * nothing), and what an unlock reports when that Keystore key cannot be loaded. The
     * lock screen shows that text as it is after a password or biometric unlock; after a
     * PIN unlock it shows its own wrong-PIN text.
     */
    private enum class Vault(
        val label: String,
        val alias: String,
        val ciphertextKey: String,
        val ivKey: String,
        val upgradedFlag: Boolean?,
        val keyNotFound: String,
    ) {
        /** On the legacy key as today's sign-up leaves it when the upgraded key cannot be made. */
        ON_THE_LEGACY_KEY(
            label = "vault on the legacy key",
            alias = KEYSTORE_ALIAS_V1,
            ciphertextKey = SP_WRAPPED_KEY_CT,
            ivKey = SP_WRAPPED_KEY_IV,
            upgradedFlag = false,
            keyNotFound = "Keystore key not found - vault may need repair",
        ),

        /**
         * On the legacy key as the oldest versions left it: nothing stored under
         * ks_upgraded, kdf_version or pin_kdf_version, and the password and PIN checks made
         * with PBKDF2. No version up to 1.1.2 stored ks_upgraded for a vault on the legacy
         * key, so every such vault that a released version made has no flag. And a password
         * or PIN unlock of this vault has an upgrade of its check to save, so "saves
         * nothing" is tested where an unlock has something to save.
         */
        FROM_AN_OLDER_VERSION(
            label = "vault from an older version",
            alias = KEYSTORE_ALIAS_V1,
            ciphertextKey = SP_WRAPPED_KEY_CT,
            ivKey = SP_WRAPPED_KEY_IV,
            upgradedFlag = null,
            keyNotFound = "Keystore key not found - vault may need repair",
        ),

        /** On the upgraded key as today's sign-up leaves it when that key can be made. */
        ON_THE_UPGRADED_KEY(
            label = "vault on the upgraded key",
            alias = KEYSTORE_ALIAS_V2,
            ciphertextKey = SP_WRAPPED_KEY_CT_V2,
            ivKey = SP_WRAPPED_KEY_IV_V2,
            upgradedFlag = true,
            keyNotFound = "V2 Keystore key not found - vault may need repair",
        ),
        ;

        val onTheLegacyKey: Boolean get() = alias == KEYSTORE_ALIAS_V1
    }

    /** The three unlocks. Every one of them opens the stored vault key. */
    private enum class Unlock(val label: String) {
        PASSWORD("password unlock"),
        PIN("PIN unlock"),
        BIOMETRIC("biometric unlock"),
    }

    /** What an unlock that fails must leave exactly as it was. */
    private class PhoneState(
        val memory: Map<String, Any?>,
        val disk: Map<String, Any>,
        val saves: Int,
        val keysCreated: List<String>,
        val keystoreDeletes: List<String>,
    )

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    // -- The Keystore key is gone ----------------------------------------------

    @Test fun password_unlock_fails_creates_no_keystore_key_and_saves_nothing_when_the_keystore_key_is_gone() =
        unlockFailsAndChangesNothingWhenTheKeystoreKeyIsGone(Unlock.PASSWORD)

    @Test fun pin_unlock_fails_creates_no_keystore_key_and_saves_nothing_when_the_keystore_key_is_gone() =
        unlockFailsAndChangesNothingWhenTheKeystoreKeyIsGone(Unlock.PIN)

    @Test fun biometric_unlock_fails_creates_no_keystore_key_and_saves_nothing_when_the_keystore_key_is_gone() =
        unlockFailsAndChangesNothingWhenTheKeystoreKeyIsGone(Unlock.BIOMETRIC)

    private fun unlockFailsAndChangesNothingWhenTheKeystoreKeyIsGone(unlock: Unlock) = runBlocking {
        for (vault in Vault.entries) {
            val what = "${vault.label}, ${unlock.label}"
            newVault(vault)
            crypto.loseAlias(vault.alias)
            val before = phoneState()

            val result = unlock.attempt()

            assertTrue("$what: the unlock must fail, got $result", result is AppResult.Error)
            assertNothingChanged(what, before)
            assertNull("$what: the alias must stay empty", crypto.keyUnder(vault.alias))
            assertKeystoreKeyNotFound(what, result, vault)
        }
    }

    // -- The Keystore key is reported missing once, but is still there ---------
    // With a create in the unlock, such a vault is lost for good: the alias then holds
    // a new key, and the stored vault key never opens again.

    @Test fun password_unlock_fails_when_the_keystore_key_is_reported_missing_once_and_the_next_one_opens_the_vault() =
        unlockFailsOnceThenOpensWhenTheKeystoreKeyIsReportedMissingOnce(Unlock.PASSWORD)

    @Test fun pin_unlock_fails_when_the_keystore_key_is_reported_missing_once_and_the_next_one_opens_the_vault() =
        unlockFailsOnceThenOpensWhenTheKeystoreKeyIsReportedMissingOnce(Unlock.PIN)

    @Test fun biometric_unlock_fails_when_the_keystore_key_is_reported_missing_once_and_the_next_one_opens_the_vault() =
        unlockFailsOnceThenOpensWhenTheKeystoreKeyIsReportedMissingOnce(Unlock.BIOMETRIC)

    private fun unlockFailsOnceThenOpensWhenTheKeystoreKeyIsReportedMissingOnce(unlock: Unlock) = runBlocking {
        for (vault in Vault.entries) {
            val what = "${vault.label}, ${unlock.label}"
            val vaultKey = newVault(vault)
            val keystoreKey = checkNotNull(crypto.keyUnder(vault.alias)) { "$what: no key under ${vault.alias}" }
            // One load reports no key although the key is still there, as a failed call
            // to the keystore service does on API 26-30.
            crypto.falseMissing(vault.alias)
            val before = phoneState()

            val result = unlock.attempt()

            assertTrue("$what: the unlock must fail, got $result", result is AppResult.Error)
            assertNothingChanged(what, before)
            assertSame("$what: the Keystore key must survive", keystoreKey, crypto.keyUnder(vault.alias))
            assertKeystoreKeyNotFound(what, result, vault)

            assertSuccess("$what: the next one", unlock.attempt())
            assertArrayEquals(
                "$what: the next one must open the vault to its own key",
                vaultKey,
                keyHolder.requireKey().encoded,
            )
        }
    }

    // -- The Keystore key is there ---------------------------------------------

    @Test fun password_unlock_opens_the_vault_to_its_own_key_and_creates_no_keystore_key_when_the_key_is_there() =
        unlockOpensTheVaultAndCreatesNoKeystoreKey(Unlock.PASSWORD)

    @Test fun pin_unlock_opens_the_vault_to_its_own_key_and_creates_no_keystore_key_when_the_key_is_there() =
        unlockOpensTheVaultAndCreatesNoKeystoreKey(Unlock.PIN)

    @Test fun biometric_unlock_opens_the_vault_to_its_own_key_and_creates_no_keystore_key_when_the_key_is_there() =
        unlockOpensTheVaultAndCreatesNoKeystoreKey(Unlock.BIOMETRIC)

    private fun unlockOpensTheVaultAndCreatesNoKeystoreKey(unlock: Unlock) = runBlocking {
        for (vault in Vault.entries) {
            val what = "${vault.label}, ${unlock.label}"
            val vaultKey = newVault(vault)
            // A password unlock of a vault on the legacy key can go on to move it to the
            // upgraded key, which is meant to make a key. Here the phone still cannot make
            // the upgraded key, so any key made would come from opening the vault key.
            crypto.failUpgradedKey = vault.onTheLegacyKey

            assertSuccess(what, unlock.attempt())

            assertArrayEquals("$what: the vault must open to its own key", vaultKey, keyHolder.requireKey().encoded)
            assertEquals("$what: no Keystore key may be created", listOf(vault.alias), crypto.keysCreated)
        }
    }

    // -- Where Keystore keys are still created ---------------------------------

    @Test fun sign_up_still_creates_the_keystore_key_that_wraps_the_new_vault_key() = runBlocking {
        for ((name, signUp) in signUps()) {
            newPhone()
            assertSuccess(name, signUp())
            assertEquals("$name: sign-up makes the upgraded key", listOf(KEYSTORE_ALIAS_V2), crypto.keysCreated)
            assertStoredVaultKeyOpensWith(name, Vault.ON_THE_UPGRADED_KEY)

            // On a phone that cannot make the upgraded key, sign-up makes the legacy key.
            newPhone()
            crypto.failUpgradedKey = true
            assertSuccess(name, signUp())
            assertEquals("$name: sign-up makes the legacy key", listOf(KEYSTORE_ALIAS_V1), crypto.keysCreated)
            assertStoredVaultKeyOpensWith(name, Vault.ON_THE_LEGACY_KEY)
        }
    }

    @Test fun password_unlock_of_a_vault_on_the_legacy_key_still_creates_the_upgraded_key_and_moves_the_vault_to_it() =
        runBlocking {
            // The vault has a PIN and its password copy, and the phone has restarted since
            // the save of that copy: the move waits for both.
            val vaultKey = newVault(Vault.ON_THE_LEGACY_KEY, withThePasswordCopy = true)
            bootStamp.stamp = "8:1000"

            assertSuccess("password unlock", repo.unlockWithPassword(password.toCharArray()))

            assertArrayEquals(vaultKey, keyHolder.requireKey().encoded)
            assertEquals(
                "The upgrade makes the upgraded key, and no second legacy key",
                listOf(KEYSTORE_ALIAS_V1, KEYSTORE_ALIAS_V2),
                crypto.keysCreated,
            )
            assertStoredVaultKeyOpensWith("after the upgrade", Vault.ON_THE_UPGRADED_KEY)
            assertFalse("The same save removes the legacy pair", prefs.onDisk().containsKey(SP_WRAPPED_KEY_CT))
            assertFalse(prefs.onDisk().containsKey(SP_WRAPPED_KEY_IV))

            // The upgrade then deletes the legacy key. TestCrypto records that delete and
            // hands it on to the real AndroidKeyStore, which Robolectric does not have, so
            // it throws and the repository logs that.
            assertEquals("The upgrade must try to delete the legacy key", listOf(KEYSTORE_ALIAS_V1), keystoreDeletes())
            assertEquals(
                "and logs the failed delete by its class name",
                listOf("Legacy vault key delete failed: KeyStoreException"),
                ShadowLog.getLogsForTag("AuthRepositoryImpl").map { it.msg }.filter { "delete" in it },
            )
            // The double still holds the key: lose it by hand.
            crypto.loseAlias(KEYSTORE_ALIAS_V1)
            // Every unlock now opens the vault with the upgraded key, and makes no key.
            for (unlock in Unlock.entries) {
                assertSuccess("lock", repo.lock())
                assertSuccess(unlock.label, unlock.attempt())
                assertArrayEquals("${unlock.label} after the upgrade", vaultKey, keyHolder.requireKey().encoded)
            }
            assertEquals(listOf(KEYSTORE_ALIAS_V1, KEYSTORE_ALIAS_V2), crypto.keysCreated)
        }

    // -- Helpers ---------------------------------------------------------------

    private suspend fun Unlock.attempt(): AppResult<Unit> = when (this) {
        Unlock.PASSWORD -> repo.unlockWithPassword(password.toCharArray())
        Unlock.PIN -> repo.unlockWithPin(pin.toCharArray())
        Unlock.BIOMETRIC -> repo.unlockWithBiometric()
    }

    /** Each sign-up, by name. */
    private fun signUps(): List<Pair<String, suspend () -> AppResult<Unit>>> = listOf(
        "password only" to { repo.setupMasterPassword(password.toCharArray()) },
        "with a Secret Key" to { repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()) },
        "opting out of the Secret Key" to { repo.setupMasterPasswordOptingOutOfSecretKey(password.toCharArray()) },
        "from a backup" to { repo.setupWithSecretKeyFromBackup(password.toCharArray(), secretKey.copyOf()) },
    )

    /**
     * A new phone with a locked vault of the given kind that has a PIN. Returns the vault
     * key. A vault starts on the legacy key when the upgraded key cannot be made at
     * sign-up. Afterwards the phone can make it, so an unlock that went on to the
     * Keystore upgrade would show as a key created. Unless [withThePasswordCopy], the
     * password copy and its boot stamp are removed, as vaults made before it had none. The
     * store of the vault from an older version is then rewritten to what such a version
     * left.
     */
    private suspend fun newVault(vault: Vault, withThePasswordCopy: Boolean = false): ByteArray {
        newPhone()
        crypto.failUpgradedKey = vault.onTheLegacyKey
        assertSuccess("sign-up", repo.setupMasterPassword(password.toCharArray()))
        crypto.failUpgradedKey = false
        assertSuccess("PIN setup", repo.setupPin(pin.toCharArray()))
        val vaultKey = keyHolder.requireKey().encoded
        assertSuccess("lock", repo.lock())
        if (!withThePasswordCopy) {
            assertTrue(
                "The removal of the password copy must reach the disk",
                prefs.edit().remove(SP_VK_PW_COPY).remove(SP_VK_PW_SINCE).commit(),
            )
        }
        if (vault == Vault.FROM_AN_OLDER_VERSION) storeAsTheOldestVersionsLeftIt()
        assertEquals("Sign-up must make the one key of a ${vault.label}", listOf(vault.alias), crypto.keysCreated)
        assertEquals(
            "What the store of a ${vault.label} holds under ks_upgraded",
            vault.upgradedFlag,
            prefs.onDisk()[SP_KEYSTORE_UPGRADED],
        )
        return vaultKey
    }

    /**
     * Rewrites the store of a vault that today's sign-up left on the legacy key into what
     * the oldest versions left: the password check and the PIN check made with PBKDF2,
     * and nothing under kdf_version, pin_kdf_version or ks_upgraded, which those versions
     * did not store. The vault salt they also kept is left out: start-up deletes it.
     */
    private fun storeAsTheOldestVersionsLeftIt() {
        val passwordSalt = crypto.generateSalt()
        val passwordCheck =
            crypto.encryptString("VALID", crypto.deriveKeyFromPassword(password.toCharArray(), passwordSalt))
        val pinSalt = crypto.generateSalt()
        val pinCheck = crypto.encryptString("PIN_VALID", crypto.deriveKeyFromPassword(pin.toCharArray(), pinSalt))
        assertTrue(
            "The older vault's store must reach the disk",
            prefs.edit()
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
     * A new phone, with nothing stored and an empty Keystore, and 1Key started on it.
     * Waits for the repository's start-up work to finish.
     */
    private suspend fun newPhone() {
        prefs = SimulatedDiskPrefs()
        crypto = TestCrypto()
        guard = AuthStoreGuard(prefs)
        keyHolder = VaultKeyHolder()
        bootStamp = FakeBootStamp(context)
        // DataStore creates the file on first write, so it must not exist yet.
        val file = File(tempFolder.root, "keystore_key_test_${phones++}.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = newScope(), produceFile = { file })
        val skWrapper = InMemorySkWrapper(prefs, guard)
        val appScope = newScope()
        repo = AuthRepositoryImpl(
            dataStore = dataStore,
            authPrefs = prefs,
            guard = guard,
            crypto = crypto,
            vaultKeyCopies = vaultKeyCopiesOn(prefs, crypto),
            bootStamp = bootStamp,
            keyHolder = keyHolder,
            vaultVersionTracker = VaultVersionTracker(dataStore),
            syncEngine = NoSync,
            kdfMigrator = KdfMigrator(
                prefs, crypto, FixedCapacity(context), skWrapper, guard,
                vaultKeyCopiesOn(prefs, crypto), keyHolder, bootStamp,
            ),
            secretKeyWrapper = skWrapper,
            secretKeyHolder = SecretKeyHolder(),
            appScope = appScope,
        )
        appScope.coroutineContext.job.children.toList().forEach { it.join() }
    }

    private fun phoneState() = PhoneState(
        memory = prefs.all,
        disk = prefs.onDisk(),
        saves = prefs.commitCount,
        keysCreated = crypto.keysCreated,
        keystoreDeletes = keystoreDeletes(),
    )

    /** The failed unlock created, saved and deleted nothing, and left the vault locked. */
    private fun assertNothingChanged(what: String, before: PhoneState) {
        assertEquals("$what: no Keystore key may be created", before.keysCreated, crypto.keysCreated)
        assertEquals("$what: nothing may be saved", before.saves, prefs.commitCount)
        assertEquals("$what: the auth store must stay as it was in memory", before.memory, prefs.all)
        assertEquals("$what: the auth store must stay as it was on disk", before.disk, prefs.onDisk())
        assertEquals("$what: no Keystore key may be deleted", before.keystoreDeletes, keystoreDeletes())
        assertFalse("$what: the guard must not latch", guard.latched)
        assertFalse("$what: the vault must stay locked", keyHolder.isUnlocked())
    }

    /**
     * The alias of every Keystore key delete that the code asked for, as [TestCrypto]
     * records it, whether or not the delete then failed. The Keystore upgrade test checks
     * that such a delete does show.
     */
    private fun keystoreDeletes(): List<String> = crypto.keysDeleted

    private fun assertKeystoreKeyNotFound(what: String, result: AppResult<*>, vault: Vault) {
        val error = result as AppResult.Error
        assertEquals("$what: the failure", IllegalStateException::class.java, error.exception.javaClass)
        assertEquals("$what: the text of the failure", vault.keyNotFound, error.message)
    }

    /**
     * The store says that the Keystore key of [vault] wraps the vault key, and its wrapped
     * copy opens with the key under that alias to the key the open vault holds.
     */
    private fun assertStoredVaultKeyOpensWith(what: String, vault: Vault) {
        val stored = prefs.onDisk()
        assertEquals("$what: which Keystore key the store names", vault.upgradedFlag, stored[SP_KEYSTORE_UPGRADED])
        val wrapped = EncryptedData(
            Base64.decode(stored[vault.ciphertextKey] as String, Base64.NO_WRAP),
            Base64.decode(stored[vault.ivKey] as String, Base64.NO_WRAP),
        )
        val keystoreKey = checkNotNull(crypto.keyUnder(vault.alias)) { "$what: no key under ${vault.alias}" }
        assertArrayEquals(
            "$what: the stored vault key must open with the key under ${vault.alias}",
            keyHolder.requireKey().encoded,
            crypto.unwrapKey(wrapped, keystoreKey).encoded,
        )
    }

    private fun assertSuccess(what: String, result: AppResult<*>) {
        assertTrue("$what: expected success, got $result", result is AppResult.Success)
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
}
