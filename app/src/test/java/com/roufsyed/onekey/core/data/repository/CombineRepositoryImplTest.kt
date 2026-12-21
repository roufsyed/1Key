package com.roufsyed.onekey.core.data.repository

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import com.roufsyed.onekey.core.data.local.dao.CredentialDao
import com.roufsyed.onekey.core.data.local.dao.CredentialHistoryDao
import com.roufsyed.onekey.core.data.local.dao.PasskeyDao
import com.roufsyed.onekey.core.data.local.database.OneKeyDatabase
import com.roufsyed.onekey.core.data.local.entity.CredentialEntity
import com.roufsyed.onekey.core.data.local.entity.sameStoredContent
import com.roufsyed.onekey.core.data.snapshot.CredentialDecryptor
import com.roufsyed.onekey.core.data.snapshot.CredentialEncryptor
import com.roufsyed.onekey.core.data.snapshot.CredentialHistoryEncryptor
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.CombineCommit
import com.roufsyed.onekey.core.domain.model.CombineCommitResult
import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialHistoryEntry
import com.roufsyed.onekey.core.domain.model.EntryNotActiveException
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyMoveResult
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultLockedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
 * [CombineRepositoryImpl] against a real in-memory Room database: the checks
 * and writes run in a real SQLite transaction, through the real converters
 * and the real encryption.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CombineRepositoryImplTest {

    private val keyBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val crypto = CryptoManager()
    private var now = 1_000_000L
    private lateinit var db: OneKeyDatabase
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var decryptor: CredentialDecryptor
    private lateinit var credentials: CredentialRepositoryImpl
    private lateinit var history: CredentialHistoryRepositoryImpl
    private lateinit var passkeys: PasskeyRepositoryImpl
    private lateinit var repo: CombineRepositoryImpl

    private val survivorEntry = Credential(
        id = "s",
        title = "GitHub",
        username = "ann@example.com",
        password = "current password",
        url = "https://github.com",
        notes = "",
        otpParams = null,
        tags = listOf("work"),
        customFields = emptyList(),
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    private val absorbedEntry = Credential(
        id = "a",
        title = "GitHub - ann@example.com",
        username = "ann@example.com",
        password = "",
        url = "",
        notes = "Recovery codes are in the safe",
        otpParams = OtpParams.defaultTotp("JBSWY3DPEHPK3PXP"),
        tags = listOf("2fa"),
        customFields = emptyList(),
        createdAt = 2_000L,
        updatedAt = 2_000L,
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OneKeyDatabase::class.java).build()
        keyHolder = VaultKeyHolder().apply { setKey(SecretKeySpec(keyBytes.copyOf(), "AES")) }
        decryptor = CredentialDecryptor(crypto, keyHolder)
        credentials = CredentialRepositoryImpl(
            dao = db.credentialDao(),
            keyHolder = keyHolder,
            decryptor = decryptor,
            encryptor = CredentialEncryptor(crypto, keyHolder),
            appScope = appScope,
        )
        history = CredentialHistoryRepositoryImpl(
            dao = db.credentialHistoryDao(),
            crypto = crypto,
            keyHolder = keyHolder,
            encryptor = CredentialHistoryEncryptor(crypto, keyHolder),
        )
        passkeys = PasskeyRepositoryImpl(db.passkeyDao(), crypto, keyHolder)
        repo = newRepo()
    }

    @After
    fun tearDown() {
        // CredentialRepositoryImpl's count flows query the database in coroutines of this
        // scope: wait until those have ended, so that none of them uses the closed database.
        runBlocking { appScope.coroutineContext.job.cancelAndJoin() }
        db.close()
    }

    private fun newRepo(
        credentialDao: CredentialDao = db.credentialDao(),
        historyDao: CredentialHistoryDao = db.credentialHistoryDao(),
        passkeyDao: PasskeyDao = db.passkeyDao(),
        passkeyRepository: PasskeyRepository = passkeys,
    ) = CombineRepositoryImpl(
        db = db,
        credentialDao = credentialDao,
        historyDao = historyDao,
        passkeyDao = passkeyDao,
        decryptor = decryptor,
        encryptor = CredentialEncryptor(crypto, keyHolder),
        historyEncryptor = CredentialHistoryEncryptor(crypto, keyHolder),
        passkeys = passkeyRepository,
        histories = history,
        nowMillis = { now },
    )

    // ── helpers ────────────────────────────────────────────────────────────

    private suspend fun seed(vararg entries: Credential) =
        entries.forEach { assertTrue(credentials.saveCredential(it) is AppResult.Success) }

    private suspend fun seedPair() = seed(survivorEntry, absorbedEntry)

    private fun passkey(owner: String) = Passkey(
        id = "",
        credentialId = owner,
        rpId = "github.com",
        rpName = "GitHub",
        userName = "ann@example.com",
        userDisplayName = "Ann",
        userHandle = ByteArray(16) { 7 },
        webauthnCredentialId = ByteArray(32) { 9 },
        privateKeyPkcs8 = ByteArray(16) { 3 },
        prfSecret = null,
        origin = PasskeyOrigin.Browser("https://github.com"),
        createdAt = 1_000L,
        lastUsedAt = null,
        backedUpAt = null,
    )

    private suspend fun addPasskey(owner: String): String =
        (passkeys.save(passkey(owner)) as AppResult.Success).data.id

    /** A history row of [entry] holding [password], dated [at], as the editor writes one. */
    private suspend fun addHistory(entry: Credential, password: String, at: Long) =
        assertTrue(history.snapshotCredential(entry.copy(password = password, updatedAt = at)) is AppResult.Success)

    private suspend fun load(): CombineSource = (repo.load("s", "a") as AppResult.Success).data

    private fun CombineSource.combined(): Credential = survivor.copy(
        otpParams = absorbed.otpParams,
        notes = absorbed.notes,
        tags = listOf("work", "2fa"),
    )

    private fun CombineSource.request(
        recycleBinEnabled: Boolean = true,
        keepHistory: Boolean = true,
    ) = CombineCommit(
        result = combined(),
        survivorBefore = survivor.takeIf { keepHistory },
        absorbedBefore = absorbed.takeIf { keepHistory },
        recycleBinEnabled = recycleBinEnabled,
        revision = revision,
    )

    private suspend fun raw(id: String): CredentialEntity? = db.credentialDao().getByIdIncludingDeleted(id)

    private suspend fun historyOf(id: String): List<CredentialHistoryEntry> = history.observeHistory(id).first()

    private suspend fun historyDates(id: String): List<Long> = historyOf(id).map { it.modifiedAt }

    private suspend fun ownerOf(passkeyId: String): String? = db.passkeyDao().ownerOf(passkeyId)

    /** Every stored row of the vault, to prove that a refused write changed nothing. */
    private class Stored(
        val rows: Map<String, CredentialEntity>,
        val history: Map<String, List<Triple<String, String, Long>>>,
        val owners: Map<String, String>,
    )

    private suspend fun stored(): Stored {
        val rows = (db.credentialDao().getAll() + db.credentialDao().getAllInRecycleBin()).associateBy { it.id }
        val ids = rows.keys + setOf("s", "a", "t")
        val historyRows = ids.associateWith { id ->
            db.credentialHistoryDao().observeHistory(id).first().map { Triple(it.id, it.credentialId, it.modifiedAt) }
        }
        val owners = db.passkeyDao().getAll().associate { it.id to it.credentialId }
        return Stored(rows, historyRows, owners)
    }

    private suspend fun assertNothingWritten(before: Stored, case: String = "") {
        val after = stored()
        assertEquals("$case: entries", before.rows.keys, after.rows.keys)
        before.rows.forEach { (id, row) ->
            assertTrue("$case: entry $id changed", row.sameStoredContent(after.rows.getValue(id)))
        }
        assertEquals("$case: history", before.history, after.history)
        assertEquals("$case: passkey owners", before.owners, after.owners)
    }

    // ── load ───────────────────────────────────────────────────────────────

    @Test
    fun load_reads_both_entries_their_passkeys_and_their_history() = runTest {
        seedPair()
        val passkeyId = addPasskey("a")
        addHistory(survivorEntry, password = "older password", at = 500L)
        addHistory(absorbedEntry, password = "", at = 600L)

        val source = load()

        assertEquals("GitHub", source.survivor.title)
        assertEquals("Recovery codes are in the safe", source.absorbed.notes)
        assertEquals(emptyList<String>(), source.survivorPasskeys.map { it.id })
        assertEquals(listOf(passkeyId), source.absorbedPasskeys.map { it.id })
        assertEquals(1, source.survivorHistoryCount)
        assertEquals(1, source.absorbedHistoryCount)
        assertEquals(setOf("older password"), source.survivorHistoryPasswords)
        assertEquals(emptySet<String>(), source.absorbedHistoryPasswords)
    }

    @Test
    fun load_refuses_an_entry_in_the_bin_a_missing_one_and_the_same_one_twice() = runTest {
        seedPair()
        credentials.deleteCredential("a")

        assertEquals("a", ((repo.load("s", "a") as AppResult.Error).exception as EntryNotActiveException).entryId)
        assertEquals("missing", ((repo.load("s", "missing") as AppResult.Error).exception as EntryNotActiveException).entryId)
        assertTrue((repo.load("s", "s") as AppResult.Error).exception is IllegalArgumentException)
    }

    @Test
    fun a_lock_during_the_load_fails_it_instead_of_hiding_the_passkeys() = runTest {
        seedPair()
        addPasskey("a")
        // The vault locks just as the passkey list is read, after the entries were.
        val lockingPasskeys = object : PasskeyRepository by passkeys {
            override fun observeForCredential(credentialId: String): Flow<List<PasskeySummary>> =
                passkeys.observeForCredential(credentialId).also { keyHolder.lock() }
        }

        val result = newRepo(passkeyRepository = lockingPasskeys).load("s", "a")

        assertTrue((result as AppResult.Error).exception is VaultLockedException)
    }

    @Test
    fun a_passkey_that_cannot_be_read_is_not_listed_but_still_moves() = runTest {
        seedPair()
        val readable = addPasskey("a")
        val unreadable = addPasskey("a")
        val row = db.passkeyDao().getById(unreadable)!!
        db.passkeyDao().upsert(row.copy(ivRpId = ByteArray(12)))  // breaks the GCM tag on rp_id

        val source = load()
        assertEquals(listOf(readable), source.absorbedPasskeys.map { it.id })

        assertEquals(CombineCommitResult.COMBINED, repo.commit(source.request()))
        assertEquals("s", ownerOf(readable))
        assertEquals("s", ownerOf(unreadable))
    }

    @Test
    fun revisions_are_equal_until_something_changes() = runTest {
        seedPair()
        val first = load().revision

        assertEquals(first, load().revision)

        credentials.toggleFavorite("a", true)
        val afterFavourite = load().revision
        assertNotEquals(first, afterFavourite)

        addPasskey("s")
        assertNotEquals(afterFavourite, load().revision)
    }

    // ── commit ─────────────────────────────────────────────────────────────

    @Test
    fun a_combine_writes_everything_in_one_go() = runTest {
        seedPair()
        val survivorPasskey = addPasskey("s")
        val absorbedPasskey = addPasskey("a")
        addHistory(survivorEntry, password = "older password", at = 500L)
        addHistory(absorbedEntry, password = "", at = 600L)
        val source = load()
        val absorbedRow = (source.revision as CombineRevision).absorbed

        assertEquals(CombineCommitResult.COMBINED, repo.commit(source.request()))

        val survivorRow = raw("s")!!
        assertEquals(now, survivorRow.updatedAt)
        assertNull(survivorRow.deletedAt)
        assertEquals(source.combined().copy(updatedAt = now), decryptor.decrypt(survivorRow))

        val binned = raw("a")!!
        assertEquals(now, binned.deletedAt)
        assertTrue("only the bin date changes", binned.copy(deletedAt = null).sameStoredContent(absorbedRow))

        val survivorHistory = historyOf("s")
        assertEquals(listOf(now - 1, now - 2, 600L, 500L), survivorHistory.map { it.modifiedAt })
        val (snapshot, revision) = survivorHistory
        assertEquals(listOf("GitHub", "ann@example.com", "current password", "https://github.com"),
            listOf(snapshot.title, snapshot.username, snapshot.password, snapshot.url))
        assertEquals(listOf("GitHub - ann@example.com", "ann@example.com", "", ""),
            listOf(revision.title, revision.username, revision.password, revision.url))
        assertEquals(emptyList<Long>(), historyDates("a"))

        assertEquals("s", ownerOf(survivorPasskey))
        assertEquals("s", ownerOf(absorbedPasskey))
    }

    @Test
    fun with_the_recycle_bin_off_the_absorbed_entry_is_deleted_for_good() = runTest {
        seedPair()
        val absorbedPasskey = addPasskey("a")
        addHistory(absorbedEntry, password = "", at = 600L)
        val source = load()

        assertEquals(CombineCommitResult.COMBINED, repo.commit(source.request(recycleBinEnabled = false)))

        assertNull(raw("a"))
        assertEquals("s", ownerOf(absorbedPasskey))
        assertEquals(listOf(now - 1, now - 2, 600L), historyDates("s"))
    }

    @Test
    fun no_history_rows_are_added_when_the_review_keeps_none() = runTest {
        seedPair()
        addHistory(absorbedEntry, password = "", at = 600L)
        val source = load()

        assertEquals(CombineCommitResult.COMBINED, repo.commit(source.request(keepHistory = false)))

        assertEquals(listOf(600L), historyDates("s"))
    }

    @Test
    fun any_change_since_the_load_is_refused_and_nothing_is_written() = runTest {
        val cases: List<Pair<String, suspend (CombineSource) -> Unit>> = listOf(
            "survivor edited" to { s -> credentials.saveCredential(s.survivor.copy(notes = "edited")) },
            "absorbed edited" to { s -> credentials.saveCredential(s.absorbed.copy(password = "typed later")) },
            "survivor favourited" to { _ -> credentials.toggleFavorite("s", true) },
            "absorbed used by autofill" to { _ -> db.credentialDao().touchAccessedAt("a", 5L) },
            "survivor binned" to { _ -> credentials.deleteCredential("s") },
            "absorbed binned" to { _ -> credentials.deleteCredential("a") },
            "absorbed deleted" to { _ -> credentials.hardDeleteCredential("a") },
            "survivor gained a passkey" to { _ -> addPasskey("s") },
            "absorbed gained a passkey" to { _ -> addPasskey("a") },
            "survivor lost a passkey" to { s -> passkeys.deleteById(s.survivorPasskeys.single().id) },
            "absorbed lost a passkey" to { s -> passkeys.deleteById(s.absorbedPasskeys.single().id) },
        )
        for ((case, change) in cases) {
            db.credentialDao().deleteAll()
            db.credentialHistoryDao().deleteAll()
            db.passkeyDao().deleteAll()
            seedPair()
            addPasskey("s")
            addPasskey("a")
            val source = load()
            change(source)
            val before = stored()

            assertEquals(case, CombineCommitResult.CHANGED, repo.commit(source.request()))
            assertNothingWritten(before, case)
        }
    }

    @Test
    fun the_writes_leave_nothing_behind_when_their_transaction_fails() = runTest {
        seedPair()
        val passkeyId = addPasskey("a")
        addHistory(absorbedEntry, password = "", at = 600L)
        val source = load()
        val revision = source.revision as CombineRevision
        val prepared = repo.prepare(source.request(), revision)
        val before = stored()

        val failure = runCatching {
            db.withTransaction {
                repo.writeCombine(revision, prepared, recycleBinEnabled = true)
                // Every write is in place inside the transaction...
                assertEquals(prepared.result.updatedAt, db.credentialDao().getById("s")!!.updatedAt)
                assertNull(db.credentialDao().getById("a"))
                assertEquals(3, db.credentialHistoryDao().countForCredential("s"))
                assertEquals("s", db.passkeyDao().ownerOf(passkeyId))
                error("fails after every write of the combine")
            }
        }

        // ...and none of it outlives the failure.
        assertEquals("fails after every write of the combine", failure.exceptionOrNull()?.message)
        assertNothingWritten(before)
    }

    @Test
    fun a_count_that_does_not_match_rolls_everything_back() = runTest {
        val real = db.passkeyDao()
        val realCredentials = db.credentialDao()
        val realHistory = db.credentialHistoryDao()
        val broken = listOf(
            "one passkey too many" to newRepo(passkeyDao = object : PasskeyDao by real {
                override suspend fun moveAllToCredential(fromCredentialId: String, toCredentialId: String): Int =
                    real.moveAllToCredential(fromCredentialId, toCredentialId) + 1
            }),
            "a history row too many" to newRepo(historyDao = object : CredentialHistoryDao by realHistory {
                override suspend fun moveToCredential(fromCredentialId: String, toCredentialId: String): Int =
                    realHistory.moveToCredential(fromCredentialId, toCredentialId) + 1
            }),
            "the absorbed entry not binned" to newRepo(credentialDao = object : CredentialDao by realCredentials {
                override suspend fun softDeleteIfActive(id: String, deletedAt: Long): Int = 0
            }),
        )
        for ((case, brokenRepo) in broken) {
            realCredentials.deleteAll()
            realHistory.deleteAll()
            real.deleteAll()
            seedPair()
            addPasskey("a")
            addHistory(absorbedEntry, password = "", at = 600L)
            val source = load()
            val before = stored()

            assertEquals(case, CombineCommitResult.FAILED, brokenRepo.commit(source.request()))
            assertNothingWritten(before, case)
        }
    }

    @Test
    fun an_entry_in_the_old_format_waits_until_1key_has_converted_it() = runTest {
        seedPair()
        val current = raw("s")!!
        db.credentialDao().upsert(current.copy(title = "GitHub", titleEncrypted = null, ivTitle = null, cipherVersion = 1))
        val source = load()
        assertEquals("the old format still reads", "GitHub", source.survivor.title)
        val before = stored()

        assertEquals(CombineCommitResult.NOT_READY, repo.commit(source.request()))
        assertNothingWritten(before)
    }

    @Test
    fun a_locked_vault_writes_nothing() = runTest {
        seedPair()
        val source = load()
        val before = stored()
        keyHolder.lock()

        assertEquals(CombineCommitResult.VAULT_LOCKED, repo.commit(source.request()))
        assertNothingWritten(before)
    }

    @Test
    fun a_result_for_another_entry_or_a_foreign_revision_is_refused() = runTest {
        seedPair()
        val source = load()
        val before = stored()
        val good = source.request()

        val wrongId = CombineCommit(good.result.copy(id = "a"), good.survivorBefore, good.absorbedBefore, true, good.revision)
        val inTheBin = CombineCommit(good.result.copy(deletedAt = 5L), good.survivorBefore, good.absorbedBefore, true, good.revision)
        val foreign = CombineCommit(good.result, good.survivorBefore, good.absorbedBefore, true, object : EntryRevision {})

        assertEquals(CombineCommitResult.FAILED, repo.commit(wrongId))
        assertEquals(CombineCommitResult.FAILED, repo.commit(inTheBin))
        assertEquals(CombineCommitResult.FAILED, repo.commit(foreign))
        assertNothingWritten(before)
    }

    // ── history dates and the cap of 20 ────────────────────────────────────

    @Test
    fun twenty_plus_twenty_history_rows_keep_the_combine_and_the_next_edit() = runTest {
        seedPair()
        (1..20).forEach { n -> addHistory(survivorEntry, password = "s$n", at = n * 1_000L) }
        (21..40).forEach { n -> addHistory(absorbedEntry, password = "a$n", at = n * 1_000L) }
        now = 100_000L

        assertEquals(CombineCommitResult.COMBINED, repo.commit(load().request()))

        val afterCombine = historyDates("s")
        assertEquals(20, afterCombine.size)
        assertEquals(listOf(99_999L, 99_998L) + (40 downTo 23).map { it * 1_000L }, afterCombine)

        // The next ordinary edit dates its snapshot with the combined entry's update time.
        val combined = (credentials.getCredential("s") as AppResult.Success).data
        assertTrue(history.snapshotCredential(combined) is AppResult.Success)
        assertEquals(listOf(100_000L, 99_999L, 99_998L), historyDates("s").take(3))
    }

    @Test
    fun the_mirror_case_keeps_the_combine_too() = runTest {
        seedPair()
        (21..40).forEach { n -> addHistory(survivorEntry, password = "s$n", at = n * 1_000L) }
        (1..20).forEach { n -> addHistory(absorbedEntry, password = "a$n", at = n * 1_000L) }
        now = 100_000L

        assertEquals(CombineCommitResult.COMBINED, repo.commit(load().request()))

        assertEquals(listOf(99_999L, 99_998L) + (40 downTo 23).map { it * 1_000L }, historyDates("s"))
    }

    @Test
    fun a_clock_that_moved_back_still_dates_the_combine_above_the_moved_history() = runTest {
        seedPair()
        addHistory(absorbedEntry, password = "", at = 5_000_000L)
        now = 1_000L

        assertEquals(CombineCommitResult.COMBINED, repo.commit(load().request()))

        assertEquals(5_000_003L, raw("s")!!.updatedAt)
        assertEquals(listOf(5_000_002L, 5_000_001L, 5_000_000L), historyDates("s"))
        assertEquals("the bin keeps it for the usual period", 1_000L, raw("a")!!.deletedAt)
    }

    // ── moving one passkey ─────────────────────────────────────────────────

    @Test
    fun a_passkey_moves_and_neither_entry_is_rewritten() = runTest {
        seed(survivorEntry, absorbedEntry.copy(id = "t"))
        val moving = addPasskey("s")
        val staying = addPasskey("s")
        val survivorBefore = raw("s")!!
        val targetBefore = raw("t")!!

        assertEquals(PasskeyMoveResult.MOVED, repo.movePasskey(moving, "s", "t"))

        assertEquals("t", ownerOf(moving))
        assertEquals("s", ownerOf(staying))
        assertTrue(survivorBefore.sameStoredContent(raw("s")!!))
        assertTrue(targetBefore.sameStoredContent(raw("t")!!))
    }

    @Test
    fun a_passkey_move_writes_nothing_when_anything_changed() = runTest {
        seed(survivorEntry, absorbedEntry.copy(id = "t"), absorbedEntry.copy(id = "binned"))
        credentials.deleteCredential("binned")
        val pk = addPasskey("s")
        val gone = addPasskey("s")
        passkeys.deleteById(gone)
        val before = stored()

        assertEquals(PasskeyMoveResult.CHANGED, repo.movePasskey(pk, "s", "binned"))
        assertEquals(PasskeyMoveResult.CHANGED, repo.movePasskey(pk, "s", "missing"))
        assertEquals(PasskeyMoveResult.CHANGED, repo.movePasskey(pk, "t", "s"))
        assertEquals(PasskeyMoveResult.CHANGED, repo.movePasskey(gone, "s", "t"))
        assertEquals(PasskeyMoveResult.FAILED, repo.movePasskey(pk, "s", "s"))
        assertNothingWritten(before)

        credentials.deleteCredential("s")
        assertEquals(PasskeyMoveResult.CHANGED, repo.movePasskey(pk, "s", "t"))
        assertEquals("s", ownerOf(pk))
    }
}
