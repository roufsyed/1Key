package com.roufsyed.onekey.core.data.repository

import com.roufsyed.onekey.core.data.local.dao.CredentialDao
import com.roufsyed.onekey.core.data.local.entity.CredentialEntity
import com.roufsyed.onekey.core.data.snapshot.CredentialDecryptor
import com.roufsyed.onekey.core.data.snapshot.CredentialEncryptor
import com.roufsyed.onekey.core.domain.model.*
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.security.VaultKeyHolder
import androidx.sqlite.db.SimpleSQLiteQuery
import com.roufsyed.onekey.core.di.ApplicationScope
import com.roufsyed.onekey.core.domain.model.CredentialSortOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class CredentialRepositoryImpl @Inject constructor(
    private val dao: CredentialDao,
    private val keyHolder: VaultKeyHolder,
    private val decryptor: CredentialDecryptor,
    private val encryptor: CredentialEncryptor,
    @ApplicationScope appScope: CoroutineScope,
) : CredentialRepository {

    private val countFlow: StateFlow<Int> =
        dao.observeCount().stateIn(appScope, SharingStarted.Eagerly, 0)

    private val favoriteCountFlow: StateFlow<Int> =
        dao.observeFavoriteCount().stateIn(appScope, SharingStarted.Eagerly, 0)

    private val uncategorisedCountFlow: StateFlow<Int> =
        dao.observeUncategorisedCount().stateIn(appScope, SharingStarted.Eagerly, 0)

    // Gate every flow that calls toDomain() on the vault unlock state.
    //
    // For LIST-shaped flows we emit `emptyList()` on lock - the list screen
    // visibly empties for a frame and the user is then routed to LockScreen,
    // so the empty state isn't confusing.
    //
    // For SINGLE-credential flows (observeCredential, observeCredentialIncludingDeleted)
    // we emit nothing on lock - `emptyFlow()`, not `flowOf(null)`. The reason:
    // `Credential?` consumers read `null` as "this credential doesn't exist",
    // but on lock the credential is fine - the vault just can't read it. Emitting
    // `flowOf(null)` would conflate "vault locked" with "credential missing" and
    // cause the detail screen's ViewModel to flip to Error("Credential not found")
    // every time the vault locks. With `emptyFlow()` the inner flow simply pauses;
    // the DAO subscription is cancelled (so requireKey() can't fire on a locked
    // vault); the consumer's last-known state survives the lock; on unlock the
    // real credential re-emits and the consumer continues normally.

    override fun observeCredential(id: String): Flow<Credential?> =
        keyHolder.isUnlocked.flatMapLatest { unlocked ->
            if (!unlocked) emptyFlow()
            else dao.observeById(id).map { it?.let(decryptor::decryptOrNull) }
        }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    override fun observeCredentialIncludingDeleted(id: String): Flow<Credential?> =
        keyHolder.isUnlocked.flatMapLatest { unlocked ->
            if (!unlocked) emptyFlow()
            else dao.observeByIdIncludingDeleted(id).map { it?.let(decryptor::decryptOrNull) }
        }
            .flowOn(Dispatchers.Default)
            .distinctUntilChanged()

    override suspend fun getCredential(id: String): AppResult<Credential> = runCatchingResult {
        dao.getById(id)?.let { decryptor.decrypt(it) }
            ?: throw NoSuchElementException("Credential $id not found")
    }

    override suspend fun saveCredential(credential: Credential): AppResult<Unit> = runCatchingResult {
        dao.upsert(credential.toEntity())
    }

    override suspend fun getForUpdate(id: String): AppResult<EditableCredential> = runCatchingResult {
        val row = dao.getById(id) ?: throw NoSuchElementException("Credential $id not found")
        EditableCredential(decryptor.decrypt(row), StoredRowRevision(row))
    }

    override suspend fun saveIfUnchanged(
        credential: Credential,
        revision: EntryRevision,
    ): AppResult<ConditionalSaveResult> = runCatchingResult {
        val expected = requireNotNull((revision as? StoredRowRevision)?.row) {
            "The revision was not read by this repository"
        }
        require(credential.id == expected.id) { "The revision belongs to another entry" }
        // Encrypt first: it needs the vault key, so a locked vault fails here
        // with nothing written, and the transaction stays short.
        val entity = credential.toEntity()
        // Once the transaction starts it runs to its end: a cancelled caller
        // can neither stop it halfway nor roll it back. Such a caller may
        // still get the cancellation instead of the result, because Room
        // returns the result from inside a child coroutine.
        currentCoroutineContext().ensureActive()
        val written = withContext(NonCancellable) { dao.replaceIfUnchanged(expected, entity) }
        if (written) ConditionalSaveResult.SAVED else ConditionalSaveResult.CHANGED
    }

    override suspend fun deleteCredential(id: String): AppResult<Unit> = runCatchingResult {
        dao.softDeleteById(id, System.currentTimeMillis())
    }

    override suspend fun hardDeleteCredential(id: String): AppResult<Unit> = runCatchingResult {
        dao.deleteById(id)
    }

    override suspend fun restoreCredential(id: String): AppResult<Unit> = runCatchingResult {
        dao.restoreById(id, System.currentTimeMillis())
    }

    override suspend fun purgeFromRecycleBin(id: String): AppResult<Unit> = runCatchingResult {
        dao.deleteById(id)
    }

    override suspend fun emptyRecycleBin(): AppResult<Int> = runCatchingResult {
        val count = dao.observeRecycleBinCount().first()
        dao.emptyRecycleBin()
        count
    }

    override suspend fun purgeRecycleBinOlderThan(cutoff: Long): AppResult<Int> = runCatchingResult {
        dao.purgeOlderThan(cutoff)
    }

    override fun observeRecycleBin(): Flow<List<Credential>> =
        keyHolder.isUnlocked.flatMapLatest { unlocked ->
            if (!unlocked) flowOf(emptyList())
            else dao.observeRecycleBin().map { list -> list.toDomainListSafe() }
        }.flowOn(Dispatchers.Default)

    override fun observeRecycleBinCount(): Flow<Int> =
        dao.observeRecycleBinCount().distinctUntilChanged()

    override suspend fun getAllCredentials(): AppResult<List<Credential>> = runCatchingResult {
        // One-shot suspend call - let decrypt failures surface as AppResult.Error to the
        // caller (export, import dedupe) instead of silently dropping rows. Long-lived
        // observers use the per-row safe path because a transient throw there poisons
        // the StateFlow; here a throw is just a normal error to the user.
        dao.getAll().map { decryptor.decrypt(it) }
    }

    override suspend fun getAllInRecycleBin(): AppResult<List<Credential>> = runCatchingResult {
        dao.getAllInRecycleBin().map { decryptor.decrypt(it) }
    }

    override suspend fun importCredentials(credentials: List<Credential>): AppResult<Int> =
        runCatchingResult {
            val entities = credentials.map { it.toEntity() }
            dao.upsertAll(entities)
            entities.size
        }

    override fun observeCount(): Flow<Int> = countFlow

    override fun observeCountForTag(tag: String): Flow<Int> =
        dao.observeCountForTag(tag).distinctUntilChanged()

    override fun observeFavoriteCount(): Flow<Int> = favoriteCountFlow

    override fun observeUncategorisedCount(): Flow<Int> = uncategorisedCountFlow

    override fun observeFavorites(): Flow<List<Credential>> =
        keyHolder.isUnlocked.flatMapLatest { unlocked ->
            if (!unlocked) flowOf(emptyList())
            else dao.observeFavorites().map { list -> list.toDomainListSafe() }
        }.flowOn(Dispatchers.Default)

    override fun observeCredentials(query: String, tag: String, sortOrder: CredentialSortOrder): Flow<List<Credential>> =
        keyHolder.isUnlocked.flatMapLatest { unlocked ->
            if (!unlocked) flowOf(emptyList())
            else {
                val sql = SimpleSQLiteQuery(
                    "SELECT * FROM credentials WHERE deleted_at IS NULL AND (? = '' OR tags LIKE '%\"' || ? || '\"%')",
                    arrayOf(tag, tag),
                )
                dao.observeListRaw(sql).map { entities ->
                    entities.toDomainListSafe()
                        .let { if (query.isEmpty()) it else it.filter { c -> c.title.contains(query, ignoreCase = true) } }
                        .sortedWith(sortOrder.comparator())
                }
            }
        }.flowOn(Dispatchers.Default)

    override fun observeFavoritesSorted(sortOrder: CredentialSortOrder): Flow<List<Credential>> =
        keyHolder.isUnlocked.flatMapLatest { unlocked ->
            if (!unlocked) flowOf(emptyList())
            else dao.observeFavorites().map { list ->
                list.toDomainListSafe().sortedWith(sortOrder.comparator())
            }
        }.flowOn(Dispatchers.Default)

    /** Date-only SQL ordering. Caller must ensure sortOrder != ALPHABETICAL - that path uses [comparator]. */
    private fun CredentialSortOrder.dateOrderBy() = when (this) {
        CredentialSortOrder.NEWEST_FIRST -> "created_at DESC"
        CredentialSortOrder.LAST_MODIFIED -> "updated_at DESC"
        // SQLite sorts NULL as smaller than any value, so DESC puts never-accessed rows
        // at the bottom - exactly the desired UX (recent activity at the top).
        CredentialSortOrder.RECENTLY_ACCESSED -> "accessed_at DESC"
        CredentialSortOrder.ALPHABETICAL -> error("ALPHABETICAL sort takes the in-memory path; do not use SQL ordering")
    }

    /** In-memory comparator used whenever title sorting is needed (titles are encrypted on v2+ rows). */
    private fun CredentialSortOrder.comparator(): Comparator<Credential> = when (this) {
        CredentialSortOrder.NEWEST_FIRST -> compareByDescending { it.createdAt }
        CredentialSortOrder.LAST_MODIFIED -> compareByDescending { it.updatedAt }
        // toDomain() falls back to updatedAt when accessedAt is null, so this comparator
        // sees a non-null Long in practice. compareByDescending also handles raw nulls
        // correctly (Kotlin's stdlib treats null as smallest, so DESC = nulls last) -
        // matching the SQL fast path's behaviour for legacy rows.
        CredentialSortOrder.RECENTLY_ACCESSED -> compareByDescending { it.accessedAt }
        CredentialSortOrder.ALPHABETICAL -> compareBy { it.title.lowercase() }
    }

    override fun observeRotatingOtp(): Flow<List<Credential>> =
        keyHolder.isUnlocked.flatMapLatest { unlocked ->
            if (!unlocked) flowOf(emptyList())
            else dao.observeRotatingOtp().map { list ->
                list.toDomainListSafe().sortedBy { it.title.lowercase() }
            }
        }.flowOn(Dispatchers.Default)

    override fun observeHotpEntries(): Flow<List<Credential>> =
        keyHolder.isUnlocked.flatMapLatest { unlocked ->
            if (!unlocked) flowOf(emptyList())
            else dao.observeHotpEntries().map { list ->
                list.toDomainListSafe().sortedBy { it.title.lowercase() }
            }
        }.flowOn(Dispatchers.Default)

    override suspend fun incrementHotpCounter(credentialId: String): AppResult<Long?> =
        runCatchingResult {
            dao.atomicIncrementHotpCounter(credentialId, System.currentTimeMillis())
        }

    override suspend fun toggleFavorite(id: String, isFavorite: Boolean): AppResult<Unit> =
        runCatchingResult { dao.setFavorite(id, isFavorite) }

    override suspend fun deleteAllCredentials(): AppResult<Unit> =
        runCatchingResult { dao.deleteAll() }

    override suspend fun markAccessed(id: String): AppResult<Unit> = runCatchingResult {
        dao.touchAccessedAt(id, System.currentTimeMillis())
    }

    // ── Mapping ──────────────────────────────────────────────────────────────
    //
    // Decryption is delegated to [CredentialDecryptor]. The list helper
    // below keeps its "per-row failure stays local" semantics:
    //
    //   toDomainListSafe - drops corrupt rows via decryptor.decryptOrNull,
    //   so the upstream Flow stays alive when one row's GCM tag verification
    //   fails. Used by long-lived observers.

    private fun List<CredentialEntity>.toDomainListSafe(): List<Credential> =
        mapNotNull { decryptor.decryptOrNull(it) }

    // The per-row decrypt body that used to live here as `CredentialEntity.toDomain()`
    // now lives in [CredentialDecryptor] (`core/data/snapshot/CredentialDecryptor.kt`).
    // It is the single source of truth for read-path decryption - used here for
    // single-row paths (getCredential, observeCredential) AND by
    // [com.roufsyed.onekey.core.data.snapshot.VaultSnapshotStore] for the bulk lean
    // path. Keeping one decryptor avoids drift between AAD shapes and OTP-defaults
    // fallback rules. Its write-side twin, [CredentialEncryptor], holds the matching
    // encryption; every save here stamps the row with the time it is written.

    private fun Credential.toEntity(): CredentialEntity =
        encryptor.encrypt(this, now = System.currentTimeMillis())

    /** The raw row exactly as [getForUpdate] read it; outside this class it is only an opaque [EntryRevision]. */
    private class StoredRowRevision(val row: CredentialEntity) : EntryRevision
}
