package com.roufsyed.onekey.core.data.local.dao

import android.app.Application
import android.database.Cursor
import androidx.room.Room
import com.roufsyed.onekey.core.data.local.database.OneKeyDatabase
import com.roufsyed.onekey.core.data.local.entity.CredentialEntity
import com.roufsyed.onekey.core.data.local.entity.PasskeyEntity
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
 * [PasskeyDao.updateNamesIfOwnerActive], the statement that saves a passkey's
 * edited names, against a real in-memory database. Every blob column of every
 * row holds its own placeholder bytes, so a column written by mistake shows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PasskeyNamesStatementTest {

    private lateinit var db: OneKeyDatabase
    private lateinit var credentials: CredentialDao
    private lateinit var passkeys: PasskeyDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OneKeyDatabase::class.java).build()
        credentials = db.credentialDao()
        passkeys = db.passkeyDao()
    }

    @After
    fun tearDown() = db.close()

    private fun entry(id: String, deletedAt: Long? = null) = CredentialEntity(
        id = id,
        title = "",
        usernameEncrypted = byteArrayOf(1),
        passwordEncrypted = byteArrayOf(2),
        notesEncrypted = byteArrayOf(3),
        totpSecretEncrypted = null,
        tags = emptyList(),
        customFields = emptyList(),
        createdAt = 1_000L,
        updatedAt = 1_000L,
        ivUsername = byteArrayOf(4),
        ivPassword = byteArrayOf(5),
        ivNotes = byteArrayOf(6),
        ivTotp = null,
        deletedAt = deletedAt,
        cipherVersion = 2,
    )

    private fun bytes(row: Int, column: Int) = byteArrayOf(row.toByte(), column.toByte())

    private fun passkey(id: String, credentialId: String, row: Int) = PasskeyEntity(
        id = id,
        credentialId = credentialId,
        rpIdEncrypted = bytes(row, 1), ivRpId = bytes(row, 2),
        rpNameEncrypted = bytes(row, 3), ivRpName = bytes(row, 4),
        userNameEncrypted = bytes(row, 5), ivUserName = bytes(row, 6),
        userDisplayNameEncrypted = bytes(row, 7), ivUserDisplayName = bytes(row, 8),
        userHandleEncrypted = bytes(row, 9), ivUserHandle = bytes(row, 10),
        webauthnIdEncrypted = bytes(row, 11), ivWebauthnId = bytes(row, 12),
        privateKeyEncrypted = bytes(row, 13), ivPrivateKey = bytes(row, 14),
        prfSecretEncrypted = bytes(row, 15), ivPrfSecret = bytes(row, 16),
        originBindingEncrypted = bytes(row, 17), ivOriginBinding = bytes(row, 18),
        createdAt = 1_000L + row,
        lastUsedAt = 2_000L + row,
        backedUpAt = 3_000L + row,
    )

    /** The new bytes for each name column, none of them in any row before. */
    private val newNames = linkedMapOf(
        "rp_name_encrypted" to bytes(99, 3),
        "iv_rp_name" to bytes(99, 4),
        "user_name_encrypted" to bytes(99, 5),
        "iv_user_name" to bytes(99, 6),
        "user_display_name_encrypted" to bytes(99, 7),
        "iv_user_display_name" to bytes(99, 8),
    )

    private suspend fun updateNames(passkeyId: String): Int = passkeys.updateNamesIfOwnerActive(
        id = passkeyId,
        rpNameEncrypted = newNames.getValue("rp_name_encrypted"),
        ivRpName = newNames.getValue("iv_rp_name"),
        userNameEncrypted = newNames.getValue("user_name_encrypted"),
        ivUserName = newNames.getValue("iv_user_name"),
        userDisplayNameEncrypted = newNames.getValue("user_display_name_encrypted"),
        ivUserDisplayName = newNames.getValue("iv_user_display_name"),
    )

    /**
     * An active entry with a passkey of its own, next to the passkey a test
     * updates: the guard must ask about that passkey's own entry, not about
     * whether any entry is active.
     */
    private suspend fun addAnotherActiveEntryWithAPasskey() {
        credentials.upsert(entry("active"))
        passkeys.upsert(passkey("p2", "active", row = 2))
    }

    /** Every row by id, every column as SQLite holds it; blobs as lists so they compare by content. */
    private fun storedRows(): Map<String, Map<String, Any?>> =
        db.query("SELECT * FROM passkeys", null).use { cursor ->
            val rows = LinkedHashMap<String, Map<String, Any?>>()
            while (cursor.moveToNext()) {
                val row = (0 until cursor.columnCount).associate { i ->
                    cursor.getColumnName(i) to when (cursor.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> null
                        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                        Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(i).toList()
                        else -> cursor.getString(i)
                    }
                }
                rows[row.getValue("id") as String] = row
            }
            rows
        }

    @Test
    fun writes_the_six_name_columns_of_that_passkey_and_nothing_else() = runTest {
        credentials.upsert(entry("c1"))
        credentials.upsert(entry("c2"))
        passkeys.upsert(passkey("p1", "c1", row = 1))
        passkeys.upsert(passkey("p2", "c1", row = 2))
        passkeys.upsert(passkey("p3", "c2", row = 3))
        val before = storedRows()

        assertEquals(1, updateNames("p1"))

        val after = storedRows()
        assertEquals(before.keys, after.keys)
        assertEquals("another passkey of the entry", before.getValue("p2"), after.getValue("p2"))
        assertEquals("a passkey of another entry", before.getValue("p3"), after.getValue("p3"))
        val old = before.getValue("p1")
        val new = after.getValue("p1")
        assertEquals(old.keys, new.keys)
        assertEquals(newNames.keys, old.keys.filter { old[it] != new[it] }.toSet())
        newNames.forEach { (column, value) -> assertEquals(column, value.toList(), new[column]) }
    }

    @Test
    fun an_unknown_passkey_writes_nothing() = runTest {
        credentials.upsert(entry("c1"))
        passkeys.upsert(passkey("p1", "c1", row = 1))
        val before = storedRows()

        assertEquals(0, updateNames("missing"))

        assertEquals(before, storedRows())
    }

    @Test
    fun a_passkey_whose_entry_is_in_the_recycle_bin_is_not_written() = runTest {
        credentials.upsert(entry("binned", deletedAt = 5L))
        passkeys.upsert(passkey("p1", "binned", row = 1))
        addAnotherActiveEntryWithAPasskey()
        val before = storedRows()

        assertEquals(0, updateNames("p1"))

        assertEquals(before, storedRows())
    }

    @Test
    fun a_passkey_whose_entry_is_gone_is_not_written() = runTest {
        passkeys.upsert(passkey("orphan", "gone", row = 1))
        addAnotherActiveEntryWithAPasskey()
        val before = storedRows()

        assertEquals(0, updateNames("orphan"))

        assertEquals(before, storedRows())
    }
}
