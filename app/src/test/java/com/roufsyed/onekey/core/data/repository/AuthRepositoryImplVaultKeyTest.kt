package com.roufsyed.onekey.core.data.repository

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.security.CapacitySnapshot
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.DeviceCapacityDetector
import com.roufsyed.onekey.core.security.EncryptedData
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V1
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V2
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.SecretKeyKeystoreWrapper
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.sync.domain.SyncEngine
import com.roufsyed.onekey.feature.sync.domain.SyncState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * The key that encrypts a vault must never come from the master password: sign-up makes
 * a random key and keeps no salt, and the salt older versions kept is deleted at start-up.
 * With a salt on the device, anyone who can read the auth store could test guesses at the
 * master password against the vault key at PBKDF2 speed, skipping Argon2id and the Secret
 * Key. On API 28+ a new vault also starts on the upgraded Keystore key, which works only
 * while the phone is unlocked, instead of waiting for its first master-password unlock.
 *
 * Runs the real [AuthRepositoryImpl]. Robolectric has no AndroidKeyStore, so software
 * keys stand in for the two Keystore keys and the Secret Key wrapper keeps the key in memory;
 * Argon2id needs a native library the host JVM lacks, so a salted SHA-256 stands in (same
 * password and salt, same key, so the password check still round-trips).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthRepositoryImplVaultKeyTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var crypto: TestCrypto
    private lateinit var skWrapper: InMemorySkWrapper
    private val scopes = mutableListOf<CoroutineScope>()

    private val password = "correct horse battery"
    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 7 + 3).toByte() }

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs = context.getSharedPreferences("auth_vault_key_test_${System.nanoTime()}", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        // DataStore creates the file on first write, so it must not exist yet.
        val file = File(tempFolder.root, "auth_vault_key_test.preferences_pb")
        dataStore = PreferenceDataStoreFactory.create(scope = newScope(), produceFile = { file })
        crypto = TestCrypto()
        skWrapper = InMemorySkWrapper(prefs)
    }

    @After fun tearDown() {
        prefs.edit().clear().commit()
        scopes.forEach { it.cancel() }
    }

    // ── Sign-up ─────────────────────────────────────────────────────────────

    @Test fun sign_up_with_a_password_only_makes_a_random_key_and_keeps_no_salt() = runBlocking {
        val holder = VaultKeyHolder()
        val repo = repo(holder)
        assertSuccess(repo.setupMasterPassword(password.toCharArray()))
        assertFreshVaultKey(holder)
        assertUnlocksToTheSameKey(repo, holder)
    }

    @Test fun sign_up_with_a_secret_key_makes_a_random_key_and_keeps_no_salt() = runBlocking {
        val holder = VaultKeyHolder()
        val repo = repo(holder)
        assertSuccess(repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()))
        assertFreshVaultKey(holder)
        assertUnlocksToTheSameKey(repo, holder)
    }

    @Test fun sign_up_from_a_backup_makes_a_random_key_and_keeps_no_salt() = runBlocking {
        val holder = VaultKeyHolder()
        val repo = repo(holder)
        assertSuccess(repo.setupWithSecretKeyFromBackup(password.toCharArray(), secretKey.copyOf()))
        assertFreshVaultKey(holder)
        assertUnlocksToTheSameKey(repo, holder)
    }

    @Test fun sign_up_wraps_the_key_with_the_keystore_key_that_needs_an_unlocked_phone() = runBlocking {
        val holder = VaultKeyHolder()
        assertSuccess(repo(holder).setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()))

        assertTrue("New vaults start on the upgraded key", prefs.getBoolean("ks_upgraded", false))
        assertFalse("Nothing is wrapped by the legacy key", prefs.contains("wrapped_key_ct"))
        val stored = EncryptedData(prefs.bytes("wrapped_key_ct_v2"), prefs.bytes("wrapped_key_iv_v2"))
        assertArrayEquals(holder.requireKey().encoded, crypto.unwrapKey(stored, crypto.upgradedKey).encoded)
    }

    @Test fun sign_up_falls_back_to_the_legacy_key_and_a_password_unlock_upgrades_it() = runBlocking {
        crypto.failUpgradedKey = true
        val holder = VaultKeyHolder()
        val repo = repo(holder)
        assertSuccess(repo.setupMasterPassword(password.toCharArray()))
        assertFalse("Starts on the legacy key", prefs.getBoolean("ks_upgraded", true))
        assertTrue(prefs.contains("wrapped_key_ct"))

        assertUnlocksToTheSameKey(repo, holder) // the upgrade fails again, quietly
        assertFalse(prefs.getBoolean("ks_upgraded", true))

        crypto.failUpgradedKey = false
        assertUnlocksToTheSameKey(repo, holder) // this unlock upgrades it
        assertTrue("Moved to the upgraded key", prefs.getBoolean("ks_upgraded", false))
        assertUnlocksToTheSameKey(repo, holder) // and it still opens afterwards
    }

    @Test fun a_vault_key_is_32_random_bytes() {
        val first = CryptoManager().generateVaultKey()
        val second = CryptoManager().generateVaultKey()
        assertEquals("AES", first.algorithm)
        assertEquals(32, first.encoded.size)
        assertFalse("Two vault keys must never match", first.encoded.contentEquals(second.encoded))
    }

    // ── Vaults made by older versions ───────────────────────────────────────

    @Test fun start_up_deletes_the_salt_an_older_version_kept() = runBlocking {
        prefs.edit()
            .putBoolean("setup_complete", true)
            .putString("vault_salt", "c2FsdA==")
            .putString("password_verifier", "kept")
            .commit()

        val repo = repo()
        assertTrue(repo.isSetupComplete().first()) // waits for the start-up work

        assertFalse("The salt must be gone", prefs.contains("vault_salt"))
        assertEquals("Nothing else may be touched", "kept", prefs.getString("password_verifier", null))
    }

    @Test fun an_older_vault_still_unlocks_to_its_own_key_once_the_salt_is_gone() = runBlocking {
        // The vault an older version left: its key made with PBKDF2 from the password,
        // wrapped by the legacy Keystore key, with the salt kept beside it.
        assertSuccess(repo().setupMasterPassword(password.toCharArray()))
        val salt = crypto.generateSalt()
        val oldKey = CryptoManager().deriveKeyFromPassword(password.toCharArray(), salt)
        val wrapped = crypto.wrapKey(oldKey, crypto.legacyKey)
        prefs.edit()
            .putString("vault_salt", salt.base64())
            .putString("wrapped_key_ct", wrapped.ciphertext.base64())
            .putString("wrapped_key_iv", wrapped.iv.base64())
            .putBoolean("ks_upgraded", false)
            .remove("wrapped_key_ct_v2")
            .remove("wrapped_key_iv_v2")
            .commit()

        // The app starts again on the new version.
        val holder = VaultKeyHolder()
        assertSuccess(repo(holder).unlockWithPassword(password.toCharArray()))

        assertFalse("The salt must be gone", prefs.contains("vault_salt"))
        assertArrayEquals("The vault key must not change", oldKey.encoded, holder.requireKey().encoded)
        assertTrue("The password unlock moves it to the upgraded key", prefs.getBoolean("ks_upgraded", false))
    }

    @Test fun a_salt_in_the_oldest_store_is_not_carried_over() = runBlocking {
        dataStore.edit { p ->
            p[booleanPreferencesKey("setup_complete")] = true
            p[stringPreferencesKey("vault_salt")] = "c2FsdA=="
            p[stringPreferencesKey("password_verifier")] = "kept"
        }

        val repo = repo()
        assertTrue(repo.isSetupComplete().first()) // waits for the start-up work

        assertFalse("The salt must not reach the encrypted store", prefs.contains("vault_salt"))
        assertEquals("kept", prefs.getString("password_verifier", null))
        assertNull("The old store must not keep it either", dataStore.data.first()[stringPreferencesKey("vault_salt")])
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private fun assertFreshVaultKey(holder: VaultKeyHolder) {
        assertEquals("Sign-up must not derive the vault key with PBKDF2", 0, crypto.pbkdf2Calls.get())
        assertFalse("Sign-up must not keep a vault salt", prefs.contains("vault_salt"))
        assertEquals(32, holder.requireKey().encoded.size)
        assertTrue("Sign-up must use the upgraded Keystore key", prefs.getBoolean("ks_upgraded", false))
    }

    private suspend fun assertUnlocksToTheSameKey(repo: AuthRepositoryImpl, holder: VaultKeyHolder) {
        val signedUp = holder.requireKey().encoded
        holder.lock()
        assertSuccess(repo.unlockWithPassword(password.toCharArray()))
        assertArrayEquals(signedUp, holder.requireKey().encoded)
    }

    private fun assertSuccess(result: AppResult<*>) {
        assertTrue("Expected success, got $result", result is AppResult.Success)
    }

    private fun repo(holder: VaultKeyHolder = VaultKeyHolder()) = AuthRepositoryImpl(
        dataStore = dataStore,
        authPrefs = prefs,
        crypto = crypto,
        keyHolder = holder,
        vaultVersionTracker = VaultVersionTracker(dataStore),
        syncEngine = NoSync,
        kdfMigrator = KdfMigrator(prefs, crypto, FixedCapacity(context), skWrapper),
        secretKeyWrapper = skWrapper,
        secretKeyHolder = SecretKeyHolder(),
        appScope = newScope(),
    )

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    private fun ByteArray.base64(): String =
        android.util.Base64.encodeToString(this, android.util.Base64.NO_WRAP)

    private fun SharedPreferences.bytes(name: String): ByteArray =
        android.util.Base64.decode(checkNotNull(getString(name, null)) { "$name is missing" }, android.util.Base64.NO_WRAP)

    /** Counts PBKDF2 calls; stands in for the two Keystore keys and for Argon2id. */
    private class TestCrypto : CryptoManager() {
        val pbkdf2Calls = AtomicInteger()
        val legacyKey: SecretKey = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val upgradedKey: SecretKey = SecretKeySpec(ByteArray(32) { (it + 64).toByte() }, "AES")
        @Volatile var failUpgradedKey = false
        @Volatile private var upgradedKeyMade = false

        override fun getOrCreateLegacyKeystoreKey(): SecretKey = legacyKey

        override fun createUpgradedKeystoreKey(): SecretKey {
            if (failUpgradedKey) throw java.security.ProviderException("No upgraded key in this test")
            upgradedKeyMade = true
            return upgradedKey
        }

        override fun loadKeystoreKey(alias: String): SecretKey? = when (alias) {
            KEYSTORE_ALIAS_V2 -> upgradedKey.takeIf { upgradedKeyMade }
            KEYSTORE_ALIAS_V1 -> legacyKey
            else -> null
        }

        override fun deriveKeyFromPassword(password: CharArray, salt: ByteArray): SecretKey {
            pbkdf2Calls.incrementAndGet()
            return super.deriveKeyFromPassword(password, salt)
        }

        override fun deriveKeyFromPasswordArgon2id(password: CharArray, salt: ByteArray): SecretKey =
            fastKey(password, salt, null)

        override fun deriveKeyFromPasswordArgon2id(password: CharArray, salt: ByteArray, params: KdfParams): SecretKey =
            fastKey(password, salt, null)

        override fun deriveKeyFromPasswordWithSecretKeyArgon2id(
            password: CharArray,
            secretKey: ByteArray,
            salt: ByteArray,
            params: KdfParams,
        ): SecretKey = fastKey(password, salt, secretKey)

        private fun fastKey(password: CharArray, salt: ByteArray, secretKey: ByteArray?): SecretKey {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(String(password).toByteArray())
            digest.update(salt)
            secretKey?.let(digest::update)
            return SecretKeySpec(digest.digest(), "AES")
        }
    }

    /** Keeps the Secret Key in memory in place of the Keystore wrap. */
    private class InMemorySkWrapper(prefs: SharedPreferences) : SecretKeyKeystoreWrapper(prefs) {
        private var held: ByteArray? = null

        override fun wrap(skRaw: ByteArray, targetVersion: Int): String {
            held = skRaw.copyOf()
            return "in-memory-v$targetVersion"
        }

        override fun unwrap(): ByteArray? = held?.copyOf()
    }

    private class FixedCapacity(context: Context) : DeviceCapacityDetector(context) {
        override fun snapshot() = CapacitySnapshot(
            totalRamMb = 4_096L,
            isLowRamDevice = false,
            availableCores = 4,
            socModel = "unknown",
            maxArgon2MemoryMb = 256,
            recommendedPreset = KdfPreset.STANDARD,
            enabledPresets = setOf(KdfPreset.STANDARD),
        )
    }

    private object NoSync : SyncEngine {
        override val state: StateFlow<SyncState> = MutableStateFlow(SyncState.Idle)

        override fun maybeTriggerSync(password: CharArray, secretKey: ByteArray?) {
            // The real engine consumes both buffers.
            password.fill(' ')
            secretKey?.fill(0)
        }

        override fun dismissChip() = Unit
    }
}
