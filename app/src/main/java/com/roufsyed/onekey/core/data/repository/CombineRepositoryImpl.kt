package com.roufsyed.onekey.core.data.repository

import androidx.room.withTransaction
import com.roufsyed.onekey.core.data.local.dao.CredentialDao
import com.roufsyed.onekey.core.data.local.dao.CredentialHistoryDao
import com.roufsyed.onekey.core.data.local.dao.PasskeyDao
import com.roufsyed.onekey.core.data.local.database.OneKeyDatabase
import com.roufsyed.onekey.core.data.local.entity.CredentialEntity
import com.roufsyed.onekey.core.data.local.entity.CredentialHistoryEntity
import com.roufsyed.onekey.core.data.local.entity.sameStoredContent
import com.roufsyed.onekey.core.data.snapshot.CredentialDecryptor
import com.roufsyed.onekey.core.data.snapshot.CredentialEncryptor
import com.roufsyed.onekey.core.data.snapshot.CredentialHistoryEncryptor
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.CombineCommit
import com.roufsyed.onekey.core.domain.model.CombineCommitResult
import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.EntryNotActiveException
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.PasskeyMoveResult
import com.roufsyed.onekey.core.domain.model.runCatchingResult
import com.roufsyed.onekey.core.domain.repository.CombineRepository
import com.roufsyed.onekey.core.domain.repository.CredentialHistoryRepository
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import com.roufsyed.onekey.core.security.VaultLockedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Combining two entries as one atomic write, and moving one passkey.
 *
 * The commit follows two rules. Everything that needs the vault key is
 * encrypted before the transaction starts, so a locked vault writes nothing
 * and the transaction stays short. Inside the transaction only plain DAO
 * calls run and nothing is caught, so any failure rolls everything back
 * instead of leaving half a combine: a repository call there would turn its
 * failure into an error result and let the rest commit.
 */
@Singleton
class CombineRepositoryImpl internal constructor(
    private val db: OneKeyDatabase,
    private val credentialDao: CredentialDao,
    private val historyDao: CredentialHistoryDao,
    private val passkeyDao: PasskeyDao,
    private val decryptor: CredentialDecryptor,
    private val encryptor: CredentialEncryptor,
    private val historyEncryptor: CredentialHistoryEncryptor,
    private val passkeys: PasskeyRepository,
    private val histories: CredentialHistoryRepository,
    private val nowMillis: () -> Long,
) : CombineRepository {

    @Inject constructor(
        db: OneKeyDatabase,
        credentialDao: CredentialDao,
        historyDao: CredentialHistoryDao,
        passkeyDao: PasskeyDao,
        decryptor: CredentialDecryptor,
        encryptor: CredentialEncryptor,
        historyEncryptor: CredentialHistoryEncryptor,
        passkeys: PasskeyRepository,
        histories: CredentialHistoryRepository,
    ) : this(
        db, credentialDao, historyDao, passkeyDao, decryptor, encryptor, historyEncryptor,
        passkeys, histories, System::currentTimeMillis,
    )

    override suspend fun load(survivorId: String, absorbedId: String): AppResult<CombineSource> = runCatchingResult {
        require(survivorId != absorbedId) { "An entry cannot be combined with itself" }
        // One read transaction, so the revision and the counts describe one moment.
        val read = db.withTransaction {
            StoredPair(
                revision = CombineRevision(
                    survivor = credentialDao.getById(survivorId) ?: throw EntryNotActiveException(survivorId),
                    absorbed = credentialDao.getById(absorbedId) ?: throw EntryNotActiveException(absorbedId),
                    survivorPasskeyIds = passkeyDao.idsForCredential(survivorId).toSet(),
                    absorbedPasskeyIds = passkeyDao.idsForCredential(absorbedId).toSet(),
                ),
                survivorHistoryCount = historyDao.countForCredential(survivorId),
                absorbedHistoryCount = historyDao.countForCredential(absorbedId),
            )
        }
        // The passkey lists and history passwords are read after the revision.
        // A passkey or entry that changes from here on fails the commit's
        // check against the revision, so the review gets rebuilt.
        val survivorPasskeys = passkeys.observeForCredential(survivorId).first()
        val absorbedPasskeys = passkeys.observeForCredential(absorbedId).first()
        val survivorHistoryPasswords = historyPasswords(survivorId)
        val absorbedHistoryPasswords = historyPasswords(absorbedId)
        // Decrypted last: the lists above come out empty while the vault is
        // locked, so a lock at any point of the load fails it here instead of
        // showing the entries without their passkeys.
        CombineSource(
            survivor = decryptor.decrypt(read.revision.survivor),
            absorbed = decryptor.decrypt(read.revision.absorbed),
            survivorPasskeys = survivorPasskeys,
            absorbedPasskeys = absorbedPasskeys,
            survivorHistoryCount = read.survivorHistoryCount,
            absorbedHistoryCount = read.absorbedHistoryCount,
            survivorHistoryPasswords = survivorHistoryPasswords,
            absorbedHistoryPasswords = absorbedHistoryPasswords,
            revision = read.revision,
        )
    }

    private suspend fun historyPasswords(credentialId: String): Set<String> =
        histories.observeHistory(credentialId).first()
            .mapNotNullTo(mutableSetOf()) { entry -> entry.password.takeIf { it.isNotEmpty() } }

    override suspend fun commit(request: CombineCommit): CombineCommitResult {
        val revision = request.revision as? CombineRevision ?: return CombineCommitResult.FAILED
        if (request.result.id != revision.survivor.id || request.result.deletedAt != null) {
            return CombineCommitResult.FAILED
        }
        val prepared = try {
            prepare(request, revision)
        } catch (e: CancellationException) {
            throw e
        } catch (e: VaultLockedException) {
            return CombineCommitResult.VAULT_LOCKED
        } catch (e: Exception) {
            return CombineCommitResult.FAILED
        }
        // Once the transaction starts it runs to its end: a cancelled caller
        // can neither stop it halfway nor roll it back after the fact.
        currentCoroutineContext().ensureActive()
        return try {
            withContext(NonCancellable) {
                db.withTransaction { writeCombine(revision, prepared, request.recycleBinEnabled) }
            }
            CombineCommitResult.COMBINED
        } catch (e: CancellationException) {
            throw e
        } catch (e: EntryChangedException) {
            CombineCommitResult.CHANGED
        } catch (e: VaultNotReadyException) {
            CombineCommitResult.NOT_READY
        } catch (e: Exception) {
            CombineCommitResult.FAILED
        }
    }

    /**
     * Dates and encrypts everything the commit writes. The combine is dated
     * above every history row of both entries, even when the device clock
     * moved back, and its two history rows just below it, so the trim to the
     * newest 20 never removes them. The next ordinary edit of the survivor
     * then dates its own snapshot at the commit time, above both. The
     * absorbed entry goes to the bin at the real time, like any delete, so
     * the bin keeps it for the usual period.
     */
    internal suspend fun prepare(request: CombineCommit, revision: CombineRevision): PreparedCombine {
        val survivorId = revision.survivor.id
        val now = nowMillis()
        val newestHistory = historyDao.newestModifiedAt(listOf(survivorId, revision.absorbed.id))
        val commitTime = if (newestHistory == null) now else maxOf(now, newestHistory + 3)
        return PreparedCombine(
            result = encryptor.encrypt(request.result, now = commitTime),
            survivorSnapshot = request.survivorBefore?.let {
                historyEncryptor.encrypt(credentialId = survivorId, values = it, modifiedAt = commitTime - 1)
            },
            absorbedRevision = request.absorbedBefore?.let {
                historyEncryptor.encrypt(credentialId = survivorId, values = it, modifiedAt = commitTime - 2)
            },
            binnedAt = now,
        )
    }

    /**
     * The combine's writes. Runs inside the caller's transaction: plain DAO
     * calls only, nothing caught. A count that differs from the one read in
     * this same transaction means a bug, and its throw rolls everything back.
     */
    internal suspend fun writeCombine(revision: CombineRevision, prepared: PreparedCombine, recycleBinEnabled: Boolean) {
        val survivorId = revision.survivor.id
        val absorbedId = revision.absorbed.id

        // Both entries are still active and stored exactly as the review read them.
        val survivor = credentialDao.getById(survivorId) ?: throw EntryChangedException()
        val absorbed = credentialDao.getById(absorbedId) ?: throw EntryChangedException()
        if (!survivor.sameStoredContent(revision.survivor) || !absorbed.sameStoredContent(revision.absorbed)) {
            throw EntryChangedException()
        }
        // The cipher migrator rewrites old-format rows from copies it read
        // earlier; a combine written in between could be reverted by it.
        if (survivor.cipherVersion < 2 || absorbed.cipherVersion < 2) throw VaultNotReadyException()
        // Saving or deleting a passkey writes only the passkeys table, so the rows above cannot show it.
        if (passkeyDao.idsForCredential(survivorId).toSet() != revision.survivorPasskeyIds ||
            passkeyDao.idsForCredential(absorbedId).toSet() != revision.absorbedPasskeyIds
        ) {
            throw EntryChangedException()
        }

        val absorbedHistory = historyDao.countForCredential(absorbedId)
        check(historyDao.moveToCredential(absorbedId, survivorId) == absorbedHistory) { "History rows went missing" }
        prepared.survivorSnapshot?.let { historyDao.insert(it) }
        prepared.absorbedRevision?.let { historyDao.insert(it) }
        historyDao.trimHistory(survivorId, MAX_HISTORY_ENTRIES)

        check(credentialDao.update(prepared.result) == 1) { "The combined entry was not written" }

        check(passkeyDao.moveAllToCredential(absorbedId, survivorId) == revision.absorbedPasskeyIds.size) {
            "Passkeys went missing"
        }

        val removed = if (recycleBinEnabled) {
            credentialDao.softDeleteIfActive(absorbedId, prepared.binnedAt)
        } else {
            credentialDao.deleteByIdCounting(absorbedId)
        }
        check(removed == 1) { "The absorbed entry was not removed" }
    }

    override suspend fun movePasskey(
        passkeyId: String,
        fromCredentialId: String,
        toCredentialId: String,
    ): PasskeyMoveResult {
        if (fromCredentialId == toCredentialId) return PasskeyMoveResult.FAILED
        // One guarded statement. Once it starts it runs to its end, so the
        // result reported is the one that was written.
        currentCoroutineContext().ensureActive()
        return try {
            val moved = withContext(NonCancellable) {
                passkeyDao.moveOneIfOwnersActive(passkeyId, fromCredentialId, toCredentialId)
            }
            if (moved == 1) PasskeyMoveResult.MOVED else PasskeyMoveResult.CHANGED
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PasskeyMoveResult.FAILED
        }
    }

    private class StoredPair(
        val revision: CombineRevision,
        val survivorHistoryCount: Int,
        val absorbedHistoryCount: Int,
    )

    private class EntryChangedException : Exception("An entry changed since the combine review was built")

    private class VaultNotReadyException : Exception("An entry still uses an old storage format")
}

/**
 * What [CombineRepositoryImpl.load] read: both raw rows exactly as stored,
 * and the ids of the passkeys each entry owned. Ciphertext only. Two
 * revisions are equal when nothing changed between the reads that made them.
 */
internal class CombineRevision(
    val survivor: CredentialEntity,
    val absorbed: CredentialEntity,
    val survivorPasskeyIds: Set<String>,
    val absorbedPasskeyIds: Set<String>,
) : EntryRevision {

    override fun equals(other: Any?): Boolean =
        other is CombineRevision &&
            survivor.sameStoredContent(other.survivor) &&
            absorbed.sameStoredContent(other.absorbed) &&
            survivorPasskeyIds == other.survivorPasskeyIds &&
            absorbedPasskeyIds == other.absorbedPasskeyIds

    override fun hashCode(): Int = 31 * survivor.id.hashCode() + absorbed.id.hashCode()
}

/** The rows a combine writes, encrypted before its transaction starts. */
internal class PreparedCombine(
    val result: CredentialEntity,
    val survivorSnapshot: CredentialHistoryEntity?,
    val absorbedRevision: CredentialHistoryEntity?,
    /** The absorbed entry's bin date, when the recycle bin is on. */
    val binnedAt: Long,
)
