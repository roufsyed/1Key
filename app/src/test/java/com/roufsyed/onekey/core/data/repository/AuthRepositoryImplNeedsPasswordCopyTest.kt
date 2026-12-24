package com.roufsyed.onekey.core.data.repository

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.KDF_LEGACY_ARGON2ID
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.SP_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_PASSWORD_VERIFIER
import com.roufsyed.onekey.core.security.SP_SETUP_COMPLETE
import com.roufsyed.onekey.core.security.SP_VK_PW_COPY
import com.roufsyed.onekey.core.security.SP_VK_PW_SINCE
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import kotlin.time.Duration.Companion.seconds

/**
 * [AuthRepositoryImpl.needsPasswordCopy], which the Lock screen's prompt to finish the security
 * update reads (D15-A of the password-locked key plan): true while a vault is set up without a
 * password copy that a master-password unlock reads, which is a vault without a password copy or
 * one whose password check is still PBKDF2's, and false otherwise. A master-password unlock that
 * stores the password copy turns it false while it is listened to, without a restart.
 *
 * The real repository on the doubles of AuthTestDoubles.kt. Vaults are made by the sign-up and
 * then changed in the store into what an older version left. Some saves change only one of the
 * keys that the answer depends on, to show that each of them is listened to. As on a phone, the
 * store tells its listeners nothing about a save that clears it (reportsClear = false). Each
 * answer of a listener is taken from a channel as it comes; the bound on each wait only keeps a
 * broken test from hanging.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthRepositoryImplNeedsPasswordCopyTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()
    private lateinit var context: Context

    // One device; restart() keeps all of these.
    private val prefs = SimulatedDiskPrefs(reportsClear = false)
    private val authPrefs = KdfReadFailingPrefs(prefs)
    private val crypto = TestCrypto()
    private lateinit var bootStamp: FakeBootStamp
    private lateinit var dataStore: DataStore<Preferences>

    // One process on that device; startProcess() replaces it.
    private lateinit var repo: AuthRepositoryImpl

    /** What needsPasswordCopy has said to [listen] so far and not yet been taken. */
    private val answers = Channel<Boolean>(Channel.UNLIMITED)

    @Before fun setUp() = runBlocking {
        ShadowLog.clear()
        context = RuntimeEnvironment.getApplication()
        bootStamp = FakeBootStamp(context)
        // DataStore creates the file on first write, so it must not exist yet.
        dataStore = PreferenceDataStoreFactory.create(scope = newScope()) {
            File(tempFolder.root, "settings.preferences_pb")
        }
        startProcess()
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    // -- What it says about each vault ---------------------------------------------

    @Test fun before_set_up_no_password_copy_is_needed() = runBlocking {
        assertFalse("Before set-up", firstAnswer())
    }

    @Test fun a_vault_with_its_password_copy_needs_none() = runBlocking {
        signUp()
        assertTrue("The sign-up stores a password copy", SP_VK_PW_COPY in prefs.onDisk())

        assertFalse("Right after the sign-up", firstAnswer())
        restart()
        assertFalse("After a restart", firstAnswer())
    }

    @Test fun a_vault_without_a_password_copy_needs_one() = runBlocking {
        signUp()
        removeThePasswordCopy()
        restart()

        assertTrue(firstAnswer())
    }

    @Test fun a_vault_with_a_pbkdf2_check_needs_one() = runBlocking {
        signUp()
        storeAPbkdf2Check()
        removeThePasswordCopy()
        restart()

        assertTrue(firstAnswer())
    }

    @Test fun a_vault_with_a_pbkdf2_check_needs_one_beside_a_password_copy_that_the_unlock_does_not_read() = runBlocking {
        signUp()
        storeAPbkdf2Check()
        restart()
        assertTrue("The password copy stays in the store", SP_VK_PW_COPY in prefs.onDisk())

        assertTrue(firstAnswer())
    }

    @Test fun a_stored_password_copy_counts_whether_or_not_it_opens() = runBlocking {
        signUp()
        breakThePasswordCopy()
        restart()

        assertFalse(firstAnswer())
    }

    @Test fun a_store_that_cannot_be_read_needs_none_and_the_log_names_only_the_class() = runBlocking {
        signUp()
        removeThePasswordCopy()
        restart()
        authPrefs.kdfVersionReadsFail = true

        assertFalse(firstAnswer())
        val logs = ShadowLog.getLogsForTag("AuthRepositoryImpl").map { it.msg }
        assertTrue(
            "The log, with $logs",
            "Whether a password copy is needed could not be read: SecurityException" in logs,
        )
        assertTrue("No message of the exception, with $logs", logs.none { SIMULATED_FAILURE in it })
    }

    // -- How it changes while it is listened to ------------------------------------

    @Test fun a_master_password_unlock_that_seals_the_password_copy_turns_it_false_without_a_restart() = runBlocking {
        signUp()
        removeThePasswordCopy()
        restart()
        listen()
        assertEquals("Before the unlock", true, nextAnswer())

        assertSuccess(repo.unlockWithPassword(PASSWORD.toCharArray()))

        assertTrue("The unlock must have stored a password copy", SP_VK_PW_COPY in prefs.onDisk())
        assertEquals("After the unlock", false, nextAnswer())
    }

    @Test fun the_unlock_that_moves_a_pbkdf2_check_to_argon2id_turns_it_false_without_a_restart() = runBlocking {
        signUp()
        storeAPbkdf2Check()
        removeThePasswordCopy()
        restart()
        listen()
        assertEquals("Before the unlock", true, nextAnswer())

        assertSuccess(repo.unlockWithPassword(PASSWORD.toCharArray()))

        assertEquals("The Argon2id check", KDF_LEGACY_ARGON2ID, prefs.onDisk()[SP_KDF_VERSION])
        assertTrue("The unlock must have stored a password copy", SP_VK_PW_COPY in prefs.onDisk())
        assertEquals("After the unlock", false, nextAnswer())
    }

    @Test fun a_change_of_the_kdf_version_alone_is_read_again() = runBlocking {
        signUp()
        listen()
        assertEquals("With the password copy", false, nextAnswer())

        // The save changes the password check and removes kdf_version; the password copy stays.
        storeAPbkdf2Check()

        assertEquals("Beside the PBKDF2 check", true, nextAnswer())
    }

    @Test fun a_change_of_setup_complete_alone_is_read_again() = runBlocking {
        signUp()
        removeThePasswordCopy()
        restart()
        listen()
        assertEquals("Without the password copy", true, nextAnswer())

        assertTrue(prefs.edit().putBoolean(SP_SETUP_COMPLETE, false).commit())

        assertEquals("No longer set up", false, nextAnswer())
    }

    @Test fun a_reset_turns_it_false() = runBlocking {
        signUp()
        removeThePasswordCopy()
        restart()
        listen()
        assertEquals("Before the reset", true, nextAnswer())

        assertSuccess(repo.resetVault())

        assertEquals("After the reset", false, nextAnswer())
    }

    // -- Helpers --------------------------------------------------------------------

    private suspend fun firstAnswer(): Boolean = withTimeout(30.seconds) { repo.needsPasswordCopy().first() }

    /** Listens to needsPasswordCopy until the test ends; each answer goes to [answers]. */
    private fun listen() {
        newScope().launch { repo.needsPasswordCopy().collect { answers.send(it) } }
    }

    private suspend fun nextAnswer(): Boolean = withTimeout(30.seconds) { answers.receive() }

    private suspend fun signUp() = assertSuccess(repo.setupMasterPassword(PASSWORD.toCharArray()))

    /** Removes the password copy and its boot stamp, as a vault made before the password copy has neither. */
    private fun removeThePasswordCopy() {
        assertTrue(prefs.edit().remove(SP_VK_PW_COPY).remove(SP_VK_PW_SINCE).commit())
    }

    /**
     * Replaces the password check with the PBKDF2 one of the oldest versions, which stored no
     * kdf_version: "VALID" sealed with the PBKDF2 key of [PASSWORD] and a new salt.
     */
    private fun storeAPbkdf2Check() {
        val salt = crypto.generateSalt()
        val check = crypto.encryptString("VALID", crypto.deriveKeyFromPassword(PASSWORD.toCharArray(), salt))
        val verifier = listOf(salt, check.ciphertext, check.iv)
            .joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }
        assertTrue(prefs.edit().putString(SP_PASSWORD_VERIFIER, verifier).remove(SP_KDF_VERSION).commit())
    }

    /** Changes the last byte of the stored password copy, inside its tag, so that it no longer opens. */
    private fun breakThePasswordCopy() {
        val blob = Base64.decode(checkNotNull(prefs.getString(SP_VK_PW_COPY, null)), Base64.NO_WRAP)
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 1).toByte()
        assertTrue(prefs.edit().putString(SP_VK_PW_COPY, Base64.encodeToString(blob, Base64.NO_WRAP)).commit())
    }

    private fun assertSuccess(result: AppResult<Unit>) = assertTrue("$result", result is AppResult.Success)

    /** Restarts 1Key on the device: memory is read again from the disk. */
    private suspend fun restart() {
        prefs.restart()
        startProcess()
    }

    /** Starts a process on the device as it is, with a new guard and repository, and waits for its start-up work. */
    private suspend fun startProcess() {
        val guard = AuthStoreGuard(authPrefs)
        val skWrapper = InMemorySkWrapper(authPrefs, guard)
        val keyHolder = VaultKeyHolder()
        val startUp = newScope()
        repo = AuthRepositoryImpl(
            dataStore = dataStore,
            authPrefs = authPrefs,
            guard = guard,
            crypto = crypto,
            vaultKeyCopies = vaultKeyCopiesOn(authPrefs, crypto),
            bootStamp = bootStamp,
            keyHolder = keyHolder,
            vaultVersionTracker = VaultVersionTracker(dataStore),
            syncEngine = NoSync,
            kdfMigrator = KdfMigrator(
                authPrefs, crypto, FixedCapacity(context), skWrapper, guard,
                vaultKeyCopiesOn(authPrefs, crypto), keyHolder, bootStamp,
            ),
            secretKeyWrapper = skWrapper,
            secretKeyHolder = SecretKeyHolder(),
            appScope = startUp,
        )
        startUp.coroutineContext.job.children.toList().forEach { it.join() }
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    /**
     * The auth store as the repository sees it: [store] itself, except that while
     * [kdfVersionReadsFail] is set, each read of the KDF version throws SecurityException, as a
     * read of a value that cannot be decrypted does.
     */
    private class KdfReadFailingPrefs(private val store: SimulatedDiskPrefs) : SharedPreferences by store {
        @Volatile var kdfVersionReadsFail = false

        override fun getInt(key: String, defValue: Int): Int {
            if (kdfVersionReadsFail && key == SP_KDF_VERSION) throw SecurityException(SIMULATED_FAILURE)
            return store.getInt(key, defValue)
        }
    }

    private companion object {
        const val PASSWORD = "correct horse battery"
        const val SIMULATED_FAILURE = "Simulated: the KDF version cannot be read"
    }
}
