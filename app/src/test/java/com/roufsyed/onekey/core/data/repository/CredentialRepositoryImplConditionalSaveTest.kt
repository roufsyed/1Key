package com.roufsyed.onekey.core.data.repository

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import com.roufsyed.onekey.core.data.local.database.OneKeyDatabase
import com.roufsyed.onekey.core.data.local.entity.CredentialEntity
import com.roufsyed.onekey.core.data.local.entity.sameStoredContent
import com.roufsyed.onekey.core.data.snapshot.CredentialDecryptor
import com.roufsyed.onekey.core.data.snapshot.CredentialEncryptor
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.ConditionalSaveResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.EditableCredential
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultLockedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.SecureRandom
import javax.crypto.spec.SecretKeySpec

/**
 * [CredentialRepositoryImpl.getForUpdate] and [CredentialRepositoryImpl.saveIfUnchanged]
 * against a real in-memory Room database: the check and the write run in a
 * real SQLite transaction, and the rows go through the real converters and
 * the real encryption.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CredentialRepositoryImplConditionalSaveTest {

    private val saved = AppResult.Success(ConditionalSaveResult.SAVED)
    private val changed = AppResult.Success(ConditionalSaveResult.CHANGED)

    private val keyBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var db: OneKeyDatabase
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var repo: CredentialRepositoryImpl

    private val entry = Credential(
        id = "c1",
        title = "Example",
        username = "ann@example.com",
        password = "old password",
        url = "https://example.com",
        notes = "first note",
        otpParams = null,
        tags = listOf("work"),
        customFields = listOf(CustomField("PIN", "1234", isSensitive = true)),
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OneKeyDatabase::class.java).build()
        val crypto = CryptoManager()
        keyHolder = VaultKeyHolder().apply { setKey(SecretKeySpec(keyBytes.copyOf(), "AES")) }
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
        // CredentialRepositoryImpl's count flows query the database in coroutines of this
        // scope: wait until those have ended, so that none of them uses the closed database.
        runBlocking { appScope.coroutineContext.job.cancelAndJoin() }
        db.close()
    }

    private suspend fun seed(credential: Credential = entry) {
        assertTrue(repo.saveCredential(credential) is AppResult.Success)
    }

    private suspend fun readForUpdate(id: String = "c1"): EditableCredential =
        (repo.getForUpdate(id) as AppResult.Success).data

    private suspend fun stored(id: String = "c1"): Credential =
        (repo.getCredential(id) as AppResult.Success).data

    private suspend fun rawRow(id: String = "c1"): CredentialEntity? =
        db.credentialDao().getByIdIncludingDeleted(id)

    private suspend fun saveNewPassword(read: EditableCredential): AppResult<ConditionalSaveResult> =
        repo.saveIfUnchanged(read.credential.copy(password = "new password"), read.revision)

    @Test
    fun saves_when_nothing_changed_since_the_read() = runTest {
        seed()
        val read = readForUpdate()

        assertEquals(saved, saveNewPassword(read))

        val after = stored()
        assertEquals("new password", after.password)
        assertEquals("first note", after.notes)
        assertEquals(listOf("work"), after.tags)
        assertEquals(listOf(CustomField("PIN", "1234", isSensitive = true)), after.customFields)
    }

    @Test
    fun refuses_after_another_save_and_keeps_that_save() = runTest {
        seed()
        val read = readForUpdate()
        repo.saveCredential(read.credential.copy(notes = "edited in the app"))

        assertEquals(changed, saveNewPassword(read))

        val after = stored()
        assertEquals("old password", after.password)
        assertEquals("edited in the app", after.notes)
    }

    @Test
    fun refuses_after_a_favourite_change_that_keeps_the_update_time() = runTest {
        seed()
        val read = readForUpdate()
        val before = rawRow()!!
        repo.toggleFavorite("c1", true)
        assertEquals("the favourite write keeps updated_at", before.updatedAt, rawRow()!!.updatedAt)

        assertEquals(changed, saveNewPassword(read))

        val after = stored()
        assertTrue(after.isFavorite)
        assertEquals("old password", after.password)
    }

    @Test
    fun refuses_after_the_last_used_time_changes() = runTest {
        seed()
        val read = readForUpdate()
        db.credentialDao().touchAccessedAt("c1", 42L)

        assertEquals(changed, saveNewPassword(read))

        assertEquals(42L, rawRow()!!.accessedAt)
        assertEquals("old password", stored().password)
    }

    @Test
    fun refuses_when_the_entry_moved_to_the_bin_and_leaves_it_there() = runTest {
        seed()
        val read = readForUpdate()
        repo.deleteCredential("c1")

        assertEquals(changed, saveNewPassword(read))

        assertNotNull(rawRow()!!.deletedAt)
        val inBin = (repo.getAllInRecycleBin() as AppResult.Success).data.single()
        assertEquals("old password", inBin.password)
    }

    @Test
    fun refuses_when_the_entry_was_deleted_and_does_not_bring_it_back() = runTest {
        seed()
        val read = readForUpdate()
        repo.hardDeleteCredential("c1")

        assertEquals(changed, saveNewPassword(read))

        assertNull(rawRow())
    }

    @Test
    fun an_entry_in_the_bin_cannot_be_read_for_update() = runTest {
        seed()
        repo.deleteCredential("c1")

        val result = repo.getForUpdate("c1")

        assertTrue((result as AppResult.Error).exception is NoSuchElementException)
    }

    @Test
    fun a_locked_vault_writes_nothing() = runTest {
        seed()
        val read = readForUpdate()
        val before = rawRow()!!
        keyHolder.lock()

        val result = saveNewPassword(read)

        assertTrue((result as AppResult.Error).exception is VaultLockedException)
        assertTrue(before.sameStoredContent(rawRow()!!))
    }

    @Test
    fun a_revision_read_from_another_entry_is_refused() = runTest {
        seed()
        seed(entry.copy(id = "c2", title = "Other"))
        val readOfFirst = readForUpdate("c1")
        val secondBefore = rawRow("c2")!!

        val result = repo.saveIfUnchanged(stored("c2").copy(password = "new password"), readOfFirst.revision)

        assertTrue((result as AppResult.Error).exception is IllegalArgumentException)
        assertTrue(secondBefore.sameStoredContent(rawRow("c2")!!))
    }

    @Test
    fun of_many_saves_from_the_same_read_only_one_goes_through() = runTest {
        seed()
        val read = readForUpdate()

        val results = withContext(Dispatchers.IO) {
            (1..8).map { n ->
                async { n to repo.saveIfUnchanged(read.credential.copy(password = "password $n"), read.revision) }
            }.awaitAll()
        }

        val winners = results.filter { (_, result) -> result == saved }
        assertEquals(1, winners.size)
        assertEquals(7, results.count { (_, result) -> result == changed })
        assertEquals("password ${winners.single().first}", stored().password)
    }

    /** The phase 0 check from the plan (section 10.2): this test database really rolls back. */
    @Test
    fun the_test_database_rolls_back_a_failed_transaction() = runTest {
        seed()
        val before = rawRow()!!

        val failure = runCatching {
            db.withTransaction {
                db.credentialDao().setFavorite("c1", true)
                db.credentialDao().deleteById("c1")
                error("fails inside the transaction")
            }
        }

        assertTrue(failure.isFailure)
        assertTrue(before.sameStoredContent(rawRow()!!))
    }
}
