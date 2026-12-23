package com.roufsyed.onekey.core.data.repository

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.SP_KDF_CUSTOM_M
import com.roufsyed.onekey.core.security.SP_KDF_CUSTOM_T
import com.roufsyed.onekey.core.security.SP_KDF_VERSION
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.NoSync
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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

/**
 * The Argon2id parameters that [AuthRepositoryImpl] reads from each stored kdf_version, through
 * activeKdfParams, which resolves them with the same private function as the key of the
 * password check. That function hands the resolving to kdfParamsForStoredVersion, which the
 * password copy's proof of its parameters uses too; this pins what the repository passes it:
 * kdf_custom_m in MiB and then kdf_custom_t, with 64 and 3 when they are missing. No test that
 * unlocks can see the parameters, because the stand-in for Argon2id ignores them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthRepositoryImplKdfParamsTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var dataStore: DataStore<Preferences>
    private val scopes = mutableListOf<CoroutineScope>()

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs = context.getSharedPreferences("auth_kdf_params_test_${System.nanoTime()}", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val file = File(tempFolder.root, "auth_kdf_params_test.preferences_pb")
        dataStore = PreferenceDataStoreFactory.create(scope = newScope(), produceFile = { file })
    }

    @After fun tearDown() {
        prefs.edit().clear().commit()
        scopes.forEach { it.cancel() }
    }

    @Test fun eachStoredVersionGivesItsParameters() = runBlocking {
        val repo = repo()
        val cases = listOf(
            Triple("PBKDF2, shown as Standard", stored(0), KdfPreset.STANDARD.toKdfParams()),
            Triple("the first Argon2id code", stored(1), KdfPreset.STANDARD.toKdfParams()),
            Triple("Standard", stored(30), KdfPreset.STANDARD.toKdfParams()),
            Triple("Standard-plus", stored(31), KdfPreset.STANDARD_PLUS.toKdfParams()),
            Triple("Hardened", stored(32), KdfPreset.HARDENED.toKdfParams()),
            Triple("Maximum", stored(33), KdfPreset.MAXIMUM.toKdfParams()),
            Triple("custom", stored(34, m = 96, t = 5), KdfParams(mCostKiB = 96 * 1024, tCost = 5, parallelism = 1)),
            Triple("custom without its values", stored(34), KdfParams(mCostKiB = 64 * 1024, tCost = 3, parallelism = 1)),
            Triple("custom with m only", stored(34, m = 96), KdfParams(mCostKiB = 96 * 1024, tCost = 3, parallelism = 1)),
            Triple("custom with t only", stored(34, t = 5), KdfParams(mCostKiB = 64 * 1024, tCost = 5, parallelism = 1)),
        )
        for ((what, store, expected) in cases) {
            store()
            assertEquals(what, expected, repo.activeKdfParams())
        }
        stored(99)()
        assertTrue("An unknown version", runCatching { repo.activeKdfParams() }.exceptionOrNull() is IllegalStateException)
    }

    /** Writes [version] and, when given, the custom values, removing those not given. */
    private fun stored(version: Int, m: Int? = null, t: Int? = null): () -> Unit = {
        val editor = prefs.edit().putInt(SP_KDF_VERSION, version)
        if (m != null) editor.putInt(SP_KDF_CUSTOM_M, m) else editor.remove(SP_KDF_CUSTOM_M)
        if (t != null) editor.putInt(SP_KDF_CUSTOM_T, t) else editor.remove(SP_KDF_CUSTOM_T)
        assertTrue(editor.commit())
    }

    private fun repo(): AuthRepositoryImpl {
        val crypto = TestCrypto()
        val guard = AuthStoreGuard(prefs)
        val skWrapper = InMemorySkWrapper(prefs, guard)
        return AuthRepositoryImpl(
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
            appScope = newScope(),
        )
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
}
