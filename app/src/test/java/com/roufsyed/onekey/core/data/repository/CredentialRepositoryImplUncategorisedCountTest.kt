package com.roufsyed.onekey.core.data.repository

import android.app.Application
import androidx.room.Room
import app.cash.turbine.test
import com.roufsyed.onekey.core.data.local.database.OneKeyDatabase
import com.roufsyed.onekey.core.data.snapshot.CredentialDecryptor
import com.roufsyed.onekey.core.data.snapshot.CredentialEncryptor
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.VaultKeyHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.SecureRandom
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds

/**
 * [CredentialRepositoryImpl.observeUncategorisedCount], the count that the home screen's
 * Uncategorised row shows, against a real in-memory Room database with the real converters and
 * the real encryption: the count moves on its own as a credential gains or loses its categories,
 * or goes to the recycle bin and comes back. It is kept up to date before anything collects it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CredentialRepositoryImplUncategorisedCountTest {

    private val keyBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var db: OneKeyDatabase
    private lateinit var repo: CredentialRepositoryImpl

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OneKeyDatabase::class.java).build()
        val crypto = CryptoManager()
        val keyHolder = VaultKeyHolder().apply { setKey(SecretKeySpec(keyBytes.copyOf(), "AES")) }
        repo = CredentialRepositoryImpl(
            dao = db.credentialDao(),
            keyHolder = keyHolder,
            decryptor = CredentialDecryptor(crypto, keyHolder),
            encryptor = CredentialEncryptor(crypto, keyHolder),
            appScope = appScope,
        )
    }

    @After
    fun tearDown() {
        // CredentialRepositoryImpl's count flows query the database in coroutines of this scope:
        // wait until those have ended, so that none of them uses the closed database.
        runBlocking { appScope.coroutineContext.job.cancelAndJoin() }
        db.close()
    }

    private fun credential(tags: List<String>) = Credential(
        id = "c1",
        title = "Example",
        username = "ann@example.com",
        password = "a password",
        url = "https://example.com",
        notes = "",
        otpParams = null,
        tags = tags,
        customFields = emptyList(),
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    private suspend fun save(credential: Credential) {
        assertTrue(repo.saveCredential(credential) is AppResult.Success)
    }

    @Test
    fun the_count_follows_the_categories_of_a_credential_and_the_recycle_bin() = runTest {
        // Turbine waits in real time here: the database answers on its own threads. The long
        // timeout only guards against a hang.
        repo.observeUncategorisedCount().test(timeout = 30.seconds) {
            assertEquals("An empty vault", 0, awaitItem())

            save(credential(tags = emptyList()))
            assertEquals("A new credential with no category", 1, awaitItem())

            save(credential(tags = listOf("Login")))
            assertEquals("It got a category", 0, awaitItem())

            save(credential(tags = emptyList()))
            assertEquals("It lost its last category", 1, awaitItem())

            assertTrue(repo.deleteCredential("c1") is AppResult.Success)
            assertEquals("It went to the recycle bin", 0, awaitItem())

            assertTrue(repo.restoreCredential("c1") is AppResult.Success)
            assertEquals("It came back from the recycle bin", 1, awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun the_count_is_kept_up_to_date_before_anything_collects_it() = runBlocking {
        // The home screen shows the count on its first frame, so the repository keeps it current
        // from its own start, not from the first collector's. Reading the value collects nothing.
        // The wait is in real time: the database answers on its own threads.
        val count = repo.observeUncategorisedCount() as StateFlow<*>
        save(credential(tags = emptyList()))
        withTimeout(30_000) { while (count.value != 1) delay(10) }
    }
}
