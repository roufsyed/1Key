package com.roufsyed.onekey.core.data.repository

import android.app.Application
import android.content.Context
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.security.AuthChanges
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.KDF_LEGACY_ARGON2ID
import com.roufsyed.onekey.core.security.KDF_LEGACY_PBKDF2
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V2
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.SP_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_KEYSTORE_UPGRADED
import com.roufsyed.onekey.core.security.SP_PASSWORD_VERIFIER
import com.roufsyed.onekey.core.security.SP_PIN_HASH
import com.roufsyed.onekey.core.security.SP_PIN_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_PIN_SALT
import com.roufsyed.onekey.core.security.SP_SALT
import com.roufsyed.onekey.core.security.SP_SETUP_COMPLETE
import com.roufsyed.onekey.core.security.SP_SK_LAST_KIT_DOWNLOAD_AT
import com.roufsyed.onekey.core.security.SP_SK_OPTED_OUT
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.sync.domain.SyncEngine
import com.roufsyed.onekey.feature.sync.domain.SyncState
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.InMemorySkWrapper.KeystoreCall
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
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
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.SecretKey

/**
 * What [AuthRepositoryImpl] does when a save to the auth store fails or is refused. Every
 * save goes through the [AuthStoreGuard], which undoes a failed save in memory and
 * latches. A sign-up or a settings change then reports an [AuthFailure] and leaves the
 * vault as it was; an unlock still opens the vault but saves nothing; a reset or a clear
 * of everything deletes no Keystore key unless its clear of the store reached storage; and
 * until 1Key restarts no Keystore key is deleted and no sync starts. When the guard could
 * not confirm the undo, it fails closed, and unlocks and password checks are refused too.
 * The one-time copy of the auth keys out of the legacy DataStore is the one save that is
 * neither undone nor latched on.
 *
 * Runs the real repository on [SimulatedDiskPrefs], which keeps memory and disk apart the
 * way the platform does. [TestCrypto] stands in for the Keystore keys and Argon2id, and
 * [InMemorySkWrapper] for the Keystore wrap of the Secret Key. Robolectric has no
 * AndroidKeyStore, so a Keystore delete that runs throws KeyStoreException. The
 * repository wraps the vault key deletes in runCatching and logs that they failed, which
 * shows that they ran; [InMemorySkWrapper] records each Secret Key alias delete.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthRepositoryImplFailedSaveTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var prefs: SimulatedDiskPrefs
    private lateinit var crypto: TestCrypto
    private lateinit var dataStore: DataStore<Preferences>
    private val scopes = mutableListOf<CoroutineScope>()

    // One process; startProcess() replaces them all.
    private lateinit var guard: AuthStoreGuard
    private lateinit var skWrapper: InMemorySkWrapper
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var skHolder: SecretKeyHolder
    private lateinit var sync: RecordingSync
    private lateinit var repo: AuthRepositoryImpl

    private val password = "correct horse battery"
    private val newPassword = "staple battery horse"
    private val pin = "123456"
    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 7 + 3).toByte() }
    // Robolectric has no AndroidKeyStore, so a Keystore delete that runs throws
    // KeyStoreException, which the reset logs and the alias record notes.
    private val skAliasDeleteThatRan = KeystoreCall("deleteAllSkAliases", reachedKeystore = true, whileLatched = false)
    private val skAliasDeleteSkipped = KeystoreCall("deleteAllSkAliases", reachedKeystore = false, whileLatched = true)
    private val vaultKeyDeleteThatRan = "Vault key delete failed: KeyStoreException"
    private val resetIncomplete = "Your entries were deleted, but 1Key could not finish the reset. " +
        "Close 1Key completely and open it again, then try again."

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs = SimulatedDiskPrefs()
        crypto = TestCrypto()
        val file = File(tempFolder.root, "auth_failed_save_test.preferences_pb")
        dataStore = PreferenceDataStoreFactory.create(scope = newScope(), produceFile = { file })
        runBlocking { startProcess() }
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    // -- Sign-up ---------------------------------------------------------------

    @Test fun sign_up_whose_save_fails_reports_AuthStorageWrite_leaves_setup_incomplete_and_the_vault_locked() =
        runBlocking {
            val storageWrite = AuthFailure.AuthStorageWrite::class.java
            val text = AuthFailure.AuthStorageWrite().message
            for ((name, signUp) in signUps()) {
                newDevice()
                prefs.failNextCommit()

                val result = signUp()

                assertFailure(name, result, storageWrite, text)
                assertTrue(name, guard.latched)
                assertFalse(name, guard.failedClosed)
                assertEquals("$name: memory must not keep the failed save", emptyMap<String, Any?>(), prefs.all)
                assertEquals("$name: nothing may reach the disk", emptyMap<String, Any>(), prefs.onDisk())
                assertFalse("$name: the vault must stay locked", keyHolder.isUnlocked())
                assertFalse("$name: no Secret Key may be held", skHolder.isPresent())
                // The same process, for example after its Activity is recreated, shows
                // onboarding again and finds no vault to open.
                assertFalse("$name: setup must stay incomplete", repo.isSetupComplete().first())
                assertTrue(name, repo.unlockWithPassword(password.toCharArray()) is AppResult.Error)
                assertFalse(name, keyHolder.isUnlocked())

                restart()
                assertFalse("$name: setup must stay incomplete after a restart", repo.isSetupComplete().first())
                assertTrue(name, repo.unlockWithPassword(password.toCharArray()) is AppResult.Error)
            }
        }

    @Test fun sign_up_whose_opt_out_save_fails_still_opens_the_new_vault() = runBlocking {
        failTheSaveAfterTheOneThatWrites(SP_SETUP_COMPLETE)

        val result = repo.setupMasterPasswordOptingOutOfSecretKey(password.toCharArray())

        assertSuccess(result)
        assertTrue("The vault was made and opened", keyHolder.isUnlocked())
        assertTrue(repo.isSetupComplete().first())
        assertTrue(guard.latched)
        assertFalse("The flag save must be undone", prefs.contains(SP_SK_OPTED_OUT))
        assertEquals(prefs.all, prefs.onDisk())
        assertTrue(repositoryLogs().contains("Secret Key opt-out not saved: the save did not reach storage"))
    }

    // -- Unlock ----------------------------------------------------------------

    @Test fun unlock_hands_sync_the_password_and_secret_key_until_a_save_fails_then_starts_no_sync() = runBlocking {
        assertSuccess(repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()))
        assertSuccess(repo.lock())

        assertSuccess(repo.unlockWithPassword(password.toCharArray()))
        val first = sync.calls.single()
        assertEquals("Sync must get the real password", password, first.password)
        assertArrayEquals("and the Secret Key", secretKey, first.secretKey)

        latch()
        assertSuccess(repo.lock())
        skWrapper.unwrapped.clear()
        val typed = password.toCharArray()

        assertSuccess(repo.unlockWithPassword(typed))

        assertTrue("Unlocks still run while the guard is latched", keyHolder.isUnlocked())
        assertEquals("No sync may start while the guard is latched", 1, sync.calls.size)
        assertTrue("The typed password is zeroed", typed.all { it == ' ' })
        assertTrue("The unlock read the Secret Key", skWrapper.unwrapped.isNotEmpty())
        assertTrue(
            "Every copy of the Secret Key must be zeroed",
            skWrapper.unwrapped.all { copy -> copy.all { it == 0.toByte() } },
        )
    }

    @Test fun unlock_while_latched_opens_the_vault_but_upgrades_nothing() = runBlocking {
        // A vault on the legacy Keystore key with a PBKDF2 password check: an unlock
        // would normally upgrade both.
        crypto.failUpgradedKey = true
        assertSuccess(repo.setupMasterPassword(password.toCharArray()))
        val vaultKey = keyHolder.requireKey().encoded
        usePbkdf2PasswordCheck()
        crypto.failUpgradedKey = false
        assertSuccess(repo.lock())
        latch()
        val before = prefs.all
        val argon2idCalls = crypto.argon2idCalls.get()

        assertSuccess(repo.unlockWithPassword(password.toCharArray()))

        assertArrayEquals(vaultKey, keyHolder.requireKey().encoded)
        assertEquals("Nothing may be saved while the guard is latched", before, prefs.all)
        assertEquals("No Argon2id work for the password check upgrade", argon2idCalls, crypto.argon2idCalls.get())
        assertNull("No upgraded Keystore key may be made", crypto.loadKeystoreKey(KEYSTORE_ALIAS_V2))
        assertTrue("No sync", sync.calls.isEmpty())
    }

    @Test fun unlock_with_pin_while_latched_opens_the_vault_but_upgrades_nothing() = runBlocking {
        assertSuccess(repo.setupMasterPassword(password.toCharArray()))
        val vaultKey = keyHolder.requireKey().encoded
        usePbkdf2Pin()
        assertSuccess(repo.lock())
        latch()
        val before = prefs.all
        val argon2idCalls = crypto.argon2idCalls.get()

        assertSuccess(repo.unlockWithPin(pin.toCharArray()))

        assertArrayEquals(vaultKey, keyHolder.requireKey().encoded)
        assertEquals("Nothing may be saved while the guard is latched", before, prefs.all)
        assertEquals("No Argon2id work for the PIN check upgrade", argon2idCalls, crypto.argon2idCalls.get())
    }

    @Test fun unlock_whose_password_check_upgrade_save_fails_opens_and_starts_no_sync() = runBlocking {
        assertSuccess(repo.setupMasterPassword(password.toCharArray()))
        val vaultKey = keyHolder.requireKey().encoded
        usePbkdf2PasswordCheck()
        assertSuccess(repo.lock())
        val before = prefs.all
        prefs.failNextCommit()

        assertSuccess(repo.unlockWithPassword(password.toCharArray()))

        assertArrayEquals("The unlock still opens the vault", vaultKey, keyHolder.requireKey().encoded)
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
        assertEquals("The upgrade must be undone in memory", before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertTrue("No sync", sync.calls.isEmpty())
    }

    @Test fun unlock_with_pin_whose_upgrade_save_fails_opens() = runBlocking {
        assertSuccess(repo.setupMasterPassword(password.toCharArray()))
        val vaultKey = keyHolder.requireKey().encoded
        usePbkdf2Pin()
        assertSuccess(repo.lock())
        val before = prefs.all
        prefs.failNextCommit()

        assertSuccess(repo.unlockWithPin(pin.toCharArray()))

        assertArrayEquals("The unlock still opens the vault", vaultKey, keyHolder.requireKey().encoded)
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
        assertEquals("The upgrade must be undone in memory", before, prefs.all)
        assertEquals(before, prefs.onDisk())
    }

    @Test fun unlock_whose_keystore_upgrade_save_fails_opens_keeps_the_legacy_key_and_starts_no_sync() = runBlocking {
        crypto.failUpgradedKey = true
        assertSuccess(repo.setupMasterPassword(password.toCharArray()))
        val vaultKey = keyHolder.requireKey().encoded
        crypto.failUpgradedKey = false
        assertSuccess(repo.lock())
        val before = prefs.all
        prefs.failNextCommit()

        assertSuccess(repo.unlockWithPassword(password.toCharArray()))

        assertArrayEquals("The unlock still opens the vault", vaultKey, keyHolder.requireKey().encoded)
        assertTrue(guard.latched)
        assertEquals("The upgrade must be undone in memory", before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertTrue("No sync", sync.calls.isEmpty())
        assertEquals("The legacy key must not be deleted", emptyList<String>(), legacyKeyDeletes())

        // The next start upgrades again, and only after that save reached storage does
        // the legacy key delete run.
        restart()
        assertSuccess(repo.unlockWithPassword(password.toCharArray()))
        assertArrayEquals(vaultKey, keyHolder.requireKey().encoded)
        assertEquals(true, prefs.onDisk()[SP_KEYSTORE_UPGRADED])
        assertEquals(listOf("Legacy vault key delete failed: KeyStoreException"), legacyKeyDeletes())
        assertEquals(1, sync.calls.size)
    }

    @Test fun unlock_keeps_the_legacy_key_when_another_save_fails_after_the_upgrade_save() = runBlocking {
        crypto.failUpgradedKey = true
        assertSuccess(repo.setupMasterPassword(password.toCharArray()))
        crypto.failUpgradedKey = false
        assertSuccess(repo.lock())
        // Stands in for another thread whose save fails after the upgrade save reached
        // storage and before the legacy key delete.
        var armed = true
        prefs.registerOnSharedPreferenceChangeListener { _, changed ->
            if (armed && changed == SP_KEYSTORE_UPGRADED) {
                armed = false
                latch()
            }
        }

        assertSuccess(repo.unlockWithPassword(password.toCharArray()))

        assertTrue(keyHolder.isUnlocked())
        assertEquals("The upgrade save reached storage", true, prefs.onDisk()[SP_KEYSTORE_UPGRADED])
        assertEquals("The legacy key must not be deleted", emptyList<String>(), legacyKeyDeletes())
        assertTrue(repositoryLogs().contains("Vault key delete skipped: an auth store save failed earlier"))
        assertTrue("No sync", sync.calls.isEmpty())
    }

    @Test fun while_failed_closed_unlocks_and_password_checks_are_refused() = runBlocking {
        assertSuccess(repo.setupMasterPassword(password.toCharArray()))
        assertSuccess(repo.setupPin(pin.toCharArray()))
        assertSuccess(repo.lock())
        failClosed()
        val readOnly = AuthFailure.AuthStateReadOnly::class.java
        val text = AuthFailure.AuthStateReadOnly().message

        val typedPassword = password.toCharArray()
        assertFailure("password unlock", repo.unlockWithPassword(typedPassword), readOnly, text)
        assertTrue("The refused password is zeroed", typedPassword.all { it == ' ' })
        val typedPin = pin.toCharArray()
        assertFailure("PIN unlock", repo.unlockWithPin(typedPin), readOnly, text)
        assertTrue("The refused PIN is zeroed", typedPin.all { it == ' ' })
        assertFailure("biometric unlock", repo.unlockWithBiometric(), readOnly, text)
        assertFalse("The vault must stay locked", keyHolder.isUnlocked())

        val checked = password.toCharArray()
        assertFailure("password check", repo.verifyMasterPassword(checked), readOnly, text)
        assertEquals("The caller keeps its password", password, String(checked))
        assertFailure("PIN check", repo.verifyPin(pin.toCharArray()), readOnly, text)
    }

    // -- Settings changes ------------------------------------------------------

    @Test fun change_of_password_whose_save_fails_keeps_the_old_password_and_the_vault_version() = runBlocking {
        assertSuccess(repo.setupMasterPassword(password.toCharArray()))
        val versionBefore = VaultVersionTracker(dataStore).getVersion()
        val before = prefs.all
        prefs.failNextCommit()
        val old = password.toCharArray()
        val new = newPassword.toCharArray()

        val result = repo.changePassword(old, new)

        assertFailure(result, AuthFailure.AuthStorageWrite::class.java, AuthFailure.AuthStorageWrite().message)
        assertTrue("Both passwords are zeroed", old.all { it == ' ' } && new.all { it == ' ' })
        assertTrue(guard.latched)
        assertEquals(before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertEquals("The vault version must not move", versionBefore, VaultVersionTracker(dataStore).getVersion())
        assertSuccess(repo.lock())
        assertSuccess(repo.unlockWithPassword(password.toCharArray()))
        assertTrue(repo.unlockWithPassword(newPassword.toCharArray()) is AppResult.Error)

        restart()
        assertSuccess(repo.unlockWithPassword(password.toCharArray()))
    }

    @Test fun settings_changes_are_refused_before_any_work_while_latched() = runBlocking {
        assertSuccess(repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()))
        latch()
        val before = prefs.all
        val argon2idCalls = crypto.argon2idCalls.get()
        skWrapper.unwrapped.clear()
        skWrapper.keystoreCalls.clear()
        val readOnly = AuthFailure.AuthStateReadOnly::class.java
        val text = AuthFailure.AuthStateReadOnly().message

        val old = password.toCharArray()
        val new = newPassword.toCharArray()
        assertFailure("change the password", repo.changePassword(old, new), readOnly, text)
        assertTrue("Both passwords are zeroed", old.all { it == ' ' } && new.all { it == ' ' })
        assertFailure("set a PIN", repo.setupPin(pin.toCharArray()), readOnly, text)
        assertFailure("remove the PIN", repo.resetPin(), readOnly, text)
        for ((name, signUp) in signUps()) assertFailure("sign up $name", signUp(), readOnly, text)
        assertFailure("clear everything", repo.clearAll(), readOnly, text)

        assertEquals("No key may be derived", argon2idCalls, crypto.argon2idCalls.get())
        assertTrue("The Secret Key may not even be read", skWrapper.unwrapped.isEmpty())
        assertEquals("No Keystore key may be touched", emptyList<KeystoreCall>(), skWrapper.keystoreCalls)
        assertEquals(before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertTrue("The open vault stays open", keyHolder.isUnlocked())
        assertTrue("The Secret Key stays held", skHolder.isPresent())
    }

    // -- Reset and clear everything --------------------------------------------

    @Test fun reset_while_latched_deletes_no_key_saves_nothing_and_says_the_entries_were_deleted() = runBlocking {
        assertSuccess(repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()))
        latch()
        val before = prefs.all
        skWrapper.keystoreCalls.clear()

        val result = repo.resetVault()

        assertFailure(result, AuthFailure.AuthStateReadOnly::class.java, resetIncomplete)
        assertEquals(before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertEquals("No Secret Key alias may be touched", emptyList<KeystoreCall>(), skWrapper.keystoreCalls)
        assertEquals("No vault key delete may run", emptyList<String>(), vaultKeyDeletes())
        assertTrue("The refused reset leaves the Secret Key held", skHolder.isPresent())

        // Once no save has failed, the same reset reaches the Keystore key deletes.
        restart()
        skWrapper.keystoreCalls.clear()
        assertSuccess(repo.resetVault())
        assertEquals(listOf(skAliasDeleteThatRan), skWrapper.keystoreCalls)
        assertEquals(listOf(vaultKeyDeleteThatRan), vaultKeyDeletes())
    }

    @Test fun reset_whose_clear_fails_deletes_no_key_keeps_the_vault_and_says_the_entries_were_deleted() =
        runBlocking {
            assertSuccess(repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()))
            val before = prefs.all
            skWrapper.keystoreCalls.clear()
            prefs.failNextCommit()

            val result = repo.resetVault()

            assertFailure(result, AuthFailure.AuthStorageWrite::class.java, resetIncomplete)
            assertTrue(guard.latched)
            assertFalse(guard.failedClosed)
            assertEquals("The clear must be undone in memory", before, prefs.all)
            assertEquals(before, prefs.onDisk())
            assertEquals("No Secret Key alias may be touched", emptyList<KeystoreCall>(), skWrapper.keystoreCalls)
            assertEquals("No vault key delete may run", emptyList<String>(), vaultKeyDeletes())
            assertTrue("The vault stays set up", repo.isSetupComplete().first())
            assertSuccess(repo.lock())
            assertSuccess(repo.unlockWithPassword(password.toCharArray()))

            // After a restart 1Key still finds the vault, whose keys are still there.
            restart()
            assertTrue(repo.isSetupComplete().first())
        }

    @Test fun reset_clears_everything_then_deletes_the_keystore_keys() = runBlocking {
        assertSuccess(repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()))
        assertSuccess(repo.setupPin(pin.toCharArray()))
        skWrapper.keystoreCalls.clear()

        assertSuccess(repo.resetVault())

        assertEquals(emptyMap<String, Any?>(), prefs.all)
        assertEquals(emptyMap<String, Any>(), prefs.onDisk())
        assertEquals("The Secret Key aliases are deleted", listOf(skAliasDeleteThatRan), skWrapper.keystoreCalls)
        assertEquals("The vault keys are deleted", listOf(vaultKeyDeleteThatRan), vaultKeyDeletes())
        assertFalse(keyHolder.isUnlocked())
        assertFalse(skHolder.isPresent())
        assertFalse(repo.isSetupComplete().first())
    }

    @Test fun reset_deletes_no_key_when_another_save_fails_after_the_clear() = runBlocking {
        assertSuccess(repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()))
        skWrapper.keystoreCalls.clear()
        // Stands in for another thread whose save fails after the clear reached storage
        // and before the Keystore key deletes.
        latchAfterTheClear()

        assertSuccess(repo.resetVault())

        assertEquals("The clear reached storage", emptyMap<String, Any>(), prefs.onDisk())
        assertEquals(listOf(skAliasDeleteSkipped), skWrapper.keystoreCalls)
        assertEquals("No vault key delete may run", emptyList<String>(), vaultKeyDeletes())
        assertTrue(repositoryLogs().contains("Vault key delete skipped: an auth store save failed earlier"))
    }

    @Test fun clear_everything_whose_clear_fails_deletes_no_key_and_keeps_the_vault() = runBlocking {
        assertSuccess(repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()))
        val before = prefs.all
        skWrapper.keystoreCalls.clear()
        prefs.failNextCommit()

        val result = repo.clearAll()

        assertFailure(result, AuthFailure.AuthStorageWrite::class.java, AuthFailure.AuthStorageWrite().message)
        assertTrue(guard.latched)
        assertEquals("The clear must be undone in memory", before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertEquals("No Secret Key alias may be touched", emptyList<KeystoreCall>(), skWrapper.keystoreCalls)
        assertTrue("The Secret Key stays held", skHolder.isPresent())
        assertSuccess(repo.lock())
        assertSuccess(repo.unlockWithPassword(password.toCharArray()))

        restart()
        assertTrue(repo.isSetupComplete().first())
    }

    @Test fun clear_everything_clears_the_store_then_deletes_the_secret_key_aliases() = runBlocking {
        assertSuccess(repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()))
        skWrapper.keystoreCalls.clear()

        assertSuccess(repo.clearAll())

        assertEquals(emptyMap<String, Any>(), prefs.onDisk())
        assertEquals("The Secret Key aliases are deleted", listOf(skAliasDeleteThatRan), skWrapper.keystoreCalls)
        assertFalse(keyHolder.isUnlocked())
        assertFalse(skHolder.isPresent())
    }

    @Test fun clear_everything_deletes_no_key_when_another_save_fails_after_the_clear() = runBlocking {
        assertSuccess(repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()))
        skWrapper.keystoreCalls.clear()
        latchAfterTheClear()

        assertSuccess(repo.clearAll())

        assertEquals("The clear reached storage", emptyMap<String, Any>(), prefs.onDisk())
        assertEquals(listOf(skAliasDeleteSkipped), skWrapper.keystoreCalls)
    }

    // -- Start-up --------------------------------------------------------------

    @Test fun data_store_era_copy_that_does_not_reach_storage_stays_in_memory_and_does_not_latch() =
        runBlocking {
            dataStore.edit { p ->
                p[booleanPreferencesKey(SP_SETUP_COMPLETE)] = true
                p[stringPreferencesKey(SP_PASSWORD_VERIFIER)] = "kept"
                p[intPreferencesKey(SP_KDF_VERSION)] = KDF_LEGACY_ARGON2ID
            }
            val copied = mapOf(
                SP_SETUP_COMPLETE to true,
                SP_PASSWORD_VERIFIER to "kept",
                SP_KDF_VERSION to KDF_LEGACY_ARGON2ID,
            )
            prefs.failNextCommit()

            startProcess()

            assertEquals("Memory must keep the copy", copied, prefs.all)
            assertEquals("The copy did not reach the disk", emptyMap<String, Any>(), prefs.onDisk())
            assertFalse("The copy must not latch the guard", guard.latched)
            assertTrue(guard.mayDeleteKeys())
            assertTrue("This process still finds the vault", repo.isSetupComplete().first())

            // The next save that reaches the disk writes the copy too.
            assertSuccess(repo.setupPin(pin.toCharArray()))
            assertEquals(copied, prefs.onDisk().filterKeys { it in copied })
        }

    @Test fun start_whose_vault_salt_removal_fails_keeps_the_salt_latches_and_still_unlocks() = runBlocking {
        assertSuccess(repo.setupMasterPassword(password.toCharArray()))
        val vaultKey = keyHolder.requireKey().encoded
        assertTrue(prefs.edit().putString(SP_SALT, "old-vault-salt").commit())
        val before = prefs.all

        // The next process, whose first save (the salt removal at start-up) fails.
        prefs.restart()
        prefs.failNextCommit()
        startProcess()

        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
        assertEquals("The removal must be undone in memory", before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertSuccess(repo.unlockWithPassword(password.toCharArray()))
        assertArrayEquals(vaultKey, keyHolder.requireKey().encoded)
        assertTrue("No sync", sync.calls.isEmpty())
    }

    // -- Helpers ---------------------------------------------------------------

    /** Each sign-up, by name. */
    private fun signUps(): List<Pair<String, suspend () -> AppResult<Unit>>> = listOf(
        "password only" to { repo.setupMasterPassword(password.toCharArray()) },
        "with a Secret Key" to { repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf()) },
        "opting out of the Secret Key" to { repo.setupMasterPasswordOptingOutOfSecretKey(password.toCharArray()) },
        "from a backup" to { repo.setupWithSecretKeyFromBackup(password.toCharArray(), secretKey.copyOf()) },
    )

    /**
     * Starts a process on the storage as it is: a new guard, repository and in-memory
     * state. Waits for the repository's start-up work to finish.
     */
    private suspend fun startProcess() {
        guard = AuthStoreGuard(prefs)
        skWrapper = InMemorySkWrapper(prefs, guard)
        keyHolder = VaultKeyHolder()
        skHolder = SecretKeyHolder()
        sync = RecordingSync()
        val appScope = newScope()
        repo = AuthRepositoryImpl(
            dataStore = dataStore,
            authPrefs = prefs,
            guard = guard,
            crypto = crypto,
            keyHolder = keyHolder,
            vaultVersionTracker = VaultVersionTracker(dataStore),
            syncEngine = sync,
            kdfMigrator = KdfMigrator(prefs, crypto, FixedCapacity(context), skWrapper, guard),
            secretKeyWrapper = skWrapper,
            secretKeyHolder = skHolder,
            appScope = appScope,
        )
        appScope.coroutineContext.job.children.toList().forEach { it.join() }
    }

    /** Restarts the process: memory is read again from the disk. */
    private suspend fun restart() {
        prefs.restart()
        startProcess()
    }

    /** A new device, with nothing stored. */
    private suspend fun newDevice() {
        prefs = SimulatedDiskPrefs()
        startProcess()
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

    /** Fails the first save after the one that changes [key]. */
    private fun failTheSaveAfterTheOneThatWrites(key: String) {
        var armed = true
        prefs.registerOnSharedPreferenceChangeListener { _, changed ->
            if (armed && changed == key) {
                armed = false
                prefs.failNextCommit()
            }
        }
    }

    /** Swaps the password check for the PBKDF2 one that older versions saved. */
    private fun usePbkdf2PasswordCheck() {
        val salt = crypto.generateSalt()
        val key = crypto.deriveKeyFromPassword(password.toCharArray(), salt)
        assertTrue(
            prefs.edit()
                .putString(SP_PASSWORD_VERIFIER, verifier(salt, key))
                .putInt(SP_KDF_VERSION, KDF_LEGACY_PBKDF2)
                .commit(),
        )
    }

    /** Swaps the PIN check for the PBKDF2 one that older versions saved. */
    private fun usePbkdf2Pin() {
        val salt = crypto.generateSalt()
        val sealed = crypto.encryptString("PIN_VALID", crypto.deriveKeyFromPassword(pin.toCharArray(), salt))
        assertTrue(
            prefs.edit()
                .putString(SP_PIN_SALT, base64(salt))
                .putString(SP_PIN_HASH, "${base64(sealed.ciphertext)}:${base64(sealed.iv)}")
                .putInt(SP_PIN_KDF_VERSION, KDF_LEGACY_PBKDF2)
                .commit(),
        )
    }

    private fun base64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun verifier(salt: ByteArray, key: SecretKey): String {
        val sealed = crypto.encryptString("VALID", key)
        return listOf(salt, sealed.ciphertext, sealed.iv)
            .joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }
    }

    private fun repositoryLogs(): List<String> = ShadowLog.getLogsForTag("AuthRepositoryImpl").map { it.msg }

    private fun legacyKeyDeletes(): List<String> = repositoryLogs().filter { it.startsWith("Legacy vault key delete") }

    /** What the reset logged for its vault key delete: only a delete that ran logs. */
    private fun vaultKeyDeletes(): List<String> = repositoryLogs().filter { it.startsWith("Vault key delete failed") }

    /**
     * Latches [guard] from a listener when the auth store is cleared, so another save
     * fails after the clear reached storage and before any Keystore key delete.
     */
    private fun latchAfterTheClear() {
        var armed = true
        prefs.registerOnSharedPreferenceChangeListener { _, changed ->
            if (armed && changed == null) {
                armed = false
                latch()
            }
        }
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    private fun assertSuccess(result: AppResult<*>) {
        assertTrue("Expected success, got $result", result is AppResult.Success)
    }

    private fun assertFailure(result: AppResult<*>, cause: Class<out AuthFailure>, message: String?) =
        assertFailure("Result", result, cause, message)

    private fun assertFailure(what: String, result: AppResult<*>, cause: Class<out AuthFailure>, message: String?) {
        assertTrue("$what: expected an error, got $result", result is AppResult.Error)
        val error = result as AppResult.Error
        assertTrue("$what: expected ${cause.simpleName}, got ${error.exception}", cause.isInstance(error.exception))
        assertEquals(what, message, error.message)
    }

    /** One sync the repository asked for, with what the two buffers held when handed over. */
    private class SyncCall(val password: String, val secretKey: ByteArray?)

    /** Records each sync it is asked to start, then consumes both buffers as the real engine does. */
    private class RecordingSync : SyncEngine {
        val calls: MutableList<SyncCall> = CopyOnWriteArrayList()

        override val state: StateFlow<SyncState> = MutableStateFlow(SyncState.Idle)

        override fun maybeTriggerSync(password: CharArray, secretKey: ByteArray?) {
            calls += SyncCall(String(password), secretKey?.copyOf())
            password.fill(' ')
            secretKey?.fill(0)
        }

        override fun dismissChip() = Unit
    }
}
