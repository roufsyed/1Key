package com.roufsyed.onekey.core.data.repository

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.KdfMigrator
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
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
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
import kotlin.time.Duration.Companion.seconds

/**
 * [AuthRepositoryImpl.isSetupComplete] tells whoever listens that the vault is gone once a reset has
 * cleared the auth store. The redirect beside the NavHost listens, to show the sign-up after "Delete
 * vault" (LockScreenRedirect).
 *
 * A save that clears the whole store reaches no listener of the store by itself:
 * EncryptedSharedPreferences, the app's auth store, tells its listeners only about the keys that an
 * edit puts or removes by name (security-crypto 1.1.0, EncryptedSharedPreferences.Editor.commit and
 * notifyListeners). The store here does the same (reportsClear = false), so these tests show the
 * guard's own signal (AuthStoreGuard.clears): a listener that read the store again on the null key
 * with which SharedPreferencesImpl reports a clear could not stand in for it here, as on a phone.
 *
 * The real repository on the doubles of AuthTestDoubles.kt. Each answer is taken from a channel as
 * it comes; the bound on each wait only keeps a broken test from hanging.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthRepositoryImplVaultGoneTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()
    private val prefs = SimulatedDiskPrefs(reportsClear = false)
    private lateinit var repo: AuthRepositoryImpl

    /** What isSetupComplete has said so far and not yet been taken. */
    private val answers = Channel<Boolean>(Channel.UNLIMITED)

    @Before fun setUp() = runBlocking {
        repo = newRepository()
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    @Test fun it_says_that_the_vault_is_gone_once_a_reset_has_cleared_the_store() = runBlocking {
        assertSuccess(repo.setupMasterPassword(PASSWORD.toCharArray()))
        listen()
        assertEquals("Before the reset", true, nextAnswer())

        assertSuccess(repo.resetVault())

        assertEquals("After the reset", false, nextAnswer())
    }

    @Test fun it_says_so_after_clearAll_too() = runBlocking {
        assertSuccess(repo.setupMasterPassword(PASSWORD.toCharArray()))
        listen()
        assertEquals("Before the clear", true, nextAnswer())

        assertSuccess(repo.clearAll())

        assertEquals("After the clear", false, nextAnswer())
    }

    @Test fun it_says_that_a_vault_exists_again_after_a_new_set_up() = runBlocking {
        assertSuccess(repo.setupMasterPassword(PASSWORD.toCharArray()))
        listen()
        assertEquals("Before the reset", true, nextAnswer())
        assertSuccess(repo.resetVault())
        assertEquals("After the reset", false, nextAnswer())

        assertSuccess(repo.setupMasterPassword(PASSWORD.toCharArray()))

        assertEquals("After the new set-up", true, nextAnswer())
    }

    // -- Helpers --------------------------------------------------------------------

    /** Listens to isSetupComplete until the test ends; each answer goes to [answers]. */
    private fun listen() {
        newScope().launch { repo.isSetupComplete().collect { answers.send(it) } }
    }

    private suspend fun nextAnswer(): Boolean = withTimeout(30.seconds) { answers.receive() }

    private fun assertSuccess(result: AppResult<Unit>) = assertTrue("$result", result is AppResult.Success)

    /** The real repository on a phone with nothing stored, once its start-up work has ended. */
    private suspend fun newRepository(): AuthRepositoryImpl {
        val context: Context = RuntimeEnvironment.getApplication()
        val crypto = TestCrypto()
        val guard = AuthStoreGuard(prefs)
        val skWrapper = InMemorySkWrapper(prefs, guard)
        // DataStore creates the file on first write, so it must not exist yet.
        val dataStore = PreferenceDataStoreFactory.create(scope = newScope()) {
            File(tempFolder.root, "settings.preferences_pb")
        }
        val startUp = newScope()
        val repo = AuthRepositoryImpl(
            dataStore = dataStore,
            authPrefs = prefs,
            guard = guard,
            crypto = crypto,
            vaultKeyCopies = vaultKeyCopiesOn(prefs, crypto),
            bootStamp = FakeBootStamp(context),
            keyHolder = VaultKeyHolder(),
            vaultVersionTracker = VaultVersionTracker(dataStore),
            syncEngine = NoSync,
            kdfMigrator = KdfMigrator(
                prefs, crypto, FixedCapacity(context), skWrapper, guard,
                vaultKeyCopiesOn(prefs, crypto), VaultKeyHolder(), FakeBootStamp(context),
            ),
            secretKeyWrapper = skWrapper,
            secretKeyHolder = SecretKeyHolder(),
            appScope = startUp,
        )
        startUp.coroutineContext.job.children.toList().forEach { it.join() }
        return repo
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    private companion object {
        const val PASSWORD = "correct horse battery"
    }
}
