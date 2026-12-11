package com.roufsyed.onekey.core.data.local.dao

import android.app.Application
import androidx.room.Room
import com.roufsyed.onekey.core.data.local.database.OneKeyDatabase
import com.roufsyed.onekey.core.data.local.entity.CredentialEntity
import com.roufsyed.onekey.core.data.local.entity.CredentialHistoryEntity
import com.roufsyed.onekey.core.data.local.entity.PasskeyEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The counting statements that combining entries and moving passkeys rely
 * on, against a real in-memory database. The rows hold placeholder bytes:
 * none of these statements reads an encrypted column.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CombineStatementsTest {

    private lateinit var db: OneKeyDatabase
    private lateinit var credentials: CredentialDao
    private lateinit var history: CredentialHistoryDao
    private lateinit var passkeys: PasskeyDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OneKeyDatabase::class.java).build()
        credentials = db.credentialDao()
        history = db.credentialHistoryDao()
        passkeys = db.passkeyDao()
    }

    @After
    fun tearDown() = db.close()

    private fun bytes(n: Int) = byteArrayOf(n.toByte())

    private fun entry(id: String, deletedAt: Long? = null, updatedAt: Long = 1_000L) = CredentialEntity(
        id = id,
        title = "",
        usernameEncrypted = bytes(1),
        passwordEncrypted = bytes(2),
        notesEncrypted = bytes(3),
        totpSecretEncrypted = null,
        tags = emptyList(),
        customFields = emptyList(),
        createdAt = 1_000L,
        updatedAt = updatedAt,
        ivUsername = bytes(4),
        ivPassword = bytes(5),
        ivNotes = bytes(6),
        ivTotp = null,
        deletedAt = deletedAt,
        cipherVersion = 2,
    )

    private fun historyRow(id: String, credentialId: String, modifiedAt: Long = 1_000L) = CredentialHistoryEntity(
        id = id,
        credentialId = credentialId,
        title = "",
        usernameEncrypted = bytes(1),
        ivUsername = bytes(2),
        passwordEncrypted = bytes(3),
        ivPassword = bytes(4),
        urlEncrypted = null,
        ivUrl = null,
        modifiedAt = modifiedAt,
        cipherVersion = 2,
    )

    private fun passkey(id: String, credentialId: String) = PasskeyEntity(
        id = id,
        credentialId = credentialId,
        rpIdEncrypted = bytes(1), ivRpId = bytes(1),
        rpNameEncrypted = bytes(2), ivRpName = bytes(2),
        userNameEncrypted = bytes(3), ivUserName = bytes(3),
        userDisplayNameEncrypted = bytes(4), ivUserDisplayName = bytes(4),
        userHandleEncrypted = bytes(5), ivUserHandle = bytes(5),
        webauthnIdEncrypted = bytes(6), ivWebauthnId = bytes(6),
        privateKeyEncrypted = bytes(7), ivPrivateKey = bytes(7),
        originBindingEncrypted = bytes(8), ivOriginBinding = bytes(8),
        createdAt = 1_000L,
    )

    private suspend fun ownerOf(passkeyId: String): String? = passkeys.ownerOf(passkeyId)

    // ── credentials ────────────────────────────────────────────────────────

    @Test
    fun update_rewrites_an_existing_entry() = runTest {
        credentials.upsert(entry("c1"))

        assertEquals(1, credentials.update(entry("c1", updatedAt = 2_000L)))
        assertEquals(2_000L, credentials.getById("c1")!!.updatedAt)
    }

    @Test
    fun update_never_brings_back_a_missing_entry() = runTest {
        assertEquals(0, credentials.update(entry("gone")))
        assertNull(credentials.getByIdIncludingDeleted("gone"))
    }

    @Test
    fun moving_to_the_bin_happens_once_and_keeps_the_first_date() = runTest {
        credentials.upsert(entry("c1"))

        assertEquals(1, credentials.softDeleteIfActive("c1", 5L))
        assertEquals(0, credentials.softDeleteIfActive("c1", 9L))
        assertEquals(5L, credentials.getByIdIncludingDeleted("c1")!!.deletedAt)
        assertEquals(0, credentials.softDeleteIfActive("gone", 9L))
    }

    @Test
    fun a_delete_reports_whether_the_entry_was_there() = runTest {
        credentials.upsert(entry("c1"))

        assertEquals(1, credentials.deleteByIdCounting("c1"))
        assertNull(credentials.getByIdIncludingDeleted("c1"))
        assertEquals(0, credentials.deleteByIdCounting("c1"))
    }

    // ── history ────────────────────────────────────────────────────────────

    @Test
    fun history_is_counted_per_entry() = runTest {
        history.insert(historyRow("h1", "a"))
        history.insert(historyRow("h2", "a"))
        history.insert(historyRow("h3", "s"))

        assertEquals(2, history.countForCredential("a"))
        assertEquals(1, history.countForCredential("s"))
        assertEquals(0, history.countForCredential("none"))
    }

    @Test
    fun moving_history_takes_every_row_of_the_entry_and_nothing_else() = runTest {
        history.insert(historyRow("h1", "a"))
        history.insert(historyRow("h2", "a"))
        history.insert(historyRow("h3", "s"))
        history.insert(historyRow("h4", "other"))

        assertEquals(2, history.moveToCredential("a", "s"))

        assertEquals(0, history.countForCredential("a"))
        assertEquals(3, history.countForCredential("s"))
        assertEquals(1, history.countForCredential("other"))
        assertEquals(0, history.moveToCredential("a", "s"))
    }

    @Test
    fun the_newest_history_date_covers_only_the_entries_asked_for() = runTest {
        history.insert(historyRow("h1", "a", modifiedAt = 10L))
        history.insert(historyRow("h2", "a", modifiedAt = 30L))
        history.insert(historyRow("h3", "s", modifiedAt = 20L))
        history.insert(historyRow("h4", "other", modifiedAt = 99L))

        assertEquals(30L, history.newestModifiedAt(listOf("s", "a")))
        assertEquals(20L, history.newestModifiedAt(listOf("s")))
        assertNull(history.newestModifiedAt(listOf("none")))
    }

    // ── passkeys ───────────────────────────────────────────────────────────

    @Test
    fun passkey_ids_are_listed_per_owner() = runTest {
        passkeys.upsert(passkey("p1", "a"))
        passkeys.upsert(passkey("p2", "a"))
        passkeys.upsert(passkey("p3", "s"))

        assertEquals(setOf("p1", "p2"), passkeys.idsForCredential("a").toSet())
        assertEquals(emptyList<String>(), passkeys.idsForCredential("none"))
    }

    @Test
    fun moving_all_passkeys_reports_how_many_moved() = runTest {
        passkeys.upsert(passkey("p1", "a"))
        passkeys.upsert(passkey("p2", "a"))
        passkeys.upsert(passkey("p3", "other"))

        assertEquals(2, passkeys.moveAllToCredential("a", "s"))

        assertEquals("s", ownerOf("p1"))
        assertEquals("s", ownerOf("p2"))
        assertEquals("other", ownerOf("p3"))
        assertEquals(0, passkeys.moveAllToCredential("a", "s"))
    }

    @Test
    fun a_guarded_move_moves_one_passkey_between_two_active_entries() = runTest {
        credentials.upsert(entry("from"))
        credentials.upsert(entry("to"))
        passkeys.upsert(passkey("p1", "from"))
        passkeys.upsert(passkey("p2", "from"))

        assertEquals(1, passkeys.moveOneIfOwnersActive("p1", "from", "to"))

        assertEquals("to", ownerOf("p1"))
        assertEquals("from", ownerOf("p2"))
    }

    @Test
    fun a_guarded_move_writes_nothing_when_anything_changed() = runTest {
        credentials.upsert(entry("from"))
        credentials.upsert(entry("to"))
        credentials.upsert(entry("binned", deletedAt = 5L))
        passkeys.upsert(passkey("p1", "from"))
        passkeys.upsert(passkey("onBinned", "binned"))
        passkeys.upsert(passkey("orphan", "gone"))

        assertEquals("target in the bin", 0, passkeys.moveOneIfOwnersActive("p1", "from", "binned"))
        assertEquals("target gone", 0, passkeys.moveOneIfOwnersActive("p1", "from", "gone"))
        assertEquals("passkey on another entry now", 0, passkeys.moveOneIfOwnersActive("p1", "to", "from"))
        assertEquals("passkey gone", 0, passkeys.moveOneIfOwnersActive("missing", "from", "to"))
        assertEquals("source in the bin", 0, passkeys.moveOneIfOwnersActive("onBinned", "binned", "to"))
        assertEquals("source gone", 0, passkeys.moveOneIfOwnersActive("orphan", "gone", "to"))

        assertEquals("from", ownerOf("p1"))
        assertEquals("binned", ownerOf("onBinned"))
        assertEquals("gone", ownerOf("orphan"))
    }
}
