package com.roufsyed.onekey.core.data.local.dao

import android.app.Application
import androidx.room.Room
import com.roufsyed.onekey.core.data.local.database.OneKeyDatabase
import com.roufsyed.onekey.core.data.local.entity.CredentialEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [CredentialDao.observeUncategorisedCount], the count of the home screen's Uncategorised row,
 * against a real in-memory database. The rows go through the real converters, so their category
 * lists are stored as the app stores them. The count must match the list the row opens: the
 * active credentials whose category list is empty. The rows hold placeholder bytes: the count
 * reads no encrypted column.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UncategorisedCountQueryTest {

    private lateinit var db: OneKeyDatabase
    private lateinit var credentials: CredentialDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OneKeyDatabase::class.java).build()
        credentials = db.credentialDao()
    }

    @After
    fun tearDown() = db.close()

    private fun bytes(n: Int) = byteArrayOf(n.toByte())

    private fun entry(id: String, tags: List<String>, deletedAt: Long? = null) = CredentialEntity(
        id = id,
        title = "",
        usernameEncrypted = bytes(1),
        passwordEncrypted = bytes(2),
        notesEncrypted = bytes(3),
        totpSecretEncrypted = null,
        tags = tags,
        customFields = emptyList(),
        createdAt = 1_000L,
        updatedAt = 1_000L,
        ivUsername = bytes(4),
        ivPassword = bytes(5),
        ivNotes = bytes(6),
        ivTotp = null,
        deletedAt = deletedAt,
        cipherVersion = 2,
    )

    private suspend fun count(): Int = credentials.observeUncategorisedCount().first()

    @Test
    fun counts_the_active_credentials_with_no_category() = runTest {
        credentials.upsert(entry("a", emptyList()))
        // A list built at run time, as a filter or a copy builds it, is stored the same way.
        credentials.upsert(entry("b", mutableListOf()))
        credentials.upsert(entry("c", listOf("Login")))

        assertEquals(2, count())
    }

    @Test
    fun a_credential_with_any_category_is_not_counted() = runTest {
        credentials.upsert(entry("a", listOf("Login")))
        credentials.upsert(entry("b", listOf("Work", "Login")))
        // A blank name is still a category name: the list does not show these either.
        credentials.upsert(entry("c", listOf("")))
        credentials.upsert(entry("d", listOf(" ")))

        assertEquals(0, count())
    }

    @Test
    fun a_credential_in_the_recycle_bin_is_counted_only_once_it_is_restored() = runTest {
        credentials.upsert(entry("a", emptyList(), deletedAt = 5L))
        assertEquals(0, count())

        credentials.restoreById("a", now = 9L)
        assertEquals(1, count())

        credentials.softDeleteById("a", deletedAt = 10L)
        assertEquals(0, count())
    }

    @Test
    fun the_count_follows_the_categories_of_a_credential() = runTest {
        credentials.upsert(entry("a", emptyList()))
        assertEquals(1, count())

        credentials.upsert(entry("a", listOf("Login")))
        assertEquals(0, count())

        credentials.upsert(entry("a", emptyList()))
        assertEquals(1, count())
    }
}
