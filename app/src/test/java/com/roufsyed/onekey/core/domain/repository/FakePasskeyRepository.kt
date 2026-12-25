package com.roufsyed.onekey.core.domain.repository

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import com.roufsyed.onekey.core.domain.usecase.PasskeyNames
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.util.UUID

/**
 * In-memory [PasskeyRepository] for use-case and ViewModel tests. Records the
 * cascade calls (deleteForCredential, reassignCredential, deleteAll) so tests
 * can assert that deleting a credential never leaves passkey rows behind, and
 * the markBackedUp calls so tests can see which passkeys an export marked.
 */
class FakePasskeyRepository : PasskeyRepository {

    /**
     * The rows plus a write counter. Room re-runs an observed query after every
     * write that changes one of its rows. A bare map cannot copy that: [Passkey]
     * equality is by id, so moving a passkey to another entry builds an equal
     * map and the state flow would drop it. The counter makes each write that
     * changes a row a new value.
     */
    private data class Rows(val version: Long, val byId: Map<String, Passkey>)

    private val store = MutableStateFlow(Rows(version = 0, byId = emptyMap()))

    val deletedForCredential = mutableListOf<String>()
    val reassigned = mutableListOf<Pair<String, String>>()
    var deleteAllCalls = 0
        private set
    var failNextDeleteAll: Throwable? = null

    val all: List<Passkey> get() = store.value.byId.values.toList()

    override suspend fun save(passkey: Passkey): AppResult<Passkey> {
        val stored = if (passkey.id.isBlank()) passkey.copyWithId(UUID.randomUUID().toString()) else passkey
        write { rows -> rows + (stored.id to stored) }
        return AppResult.Success(stored)
    }

    /** Which entries count as active for [saveIfOwnerActive] and [updateNames]; all of them unless a test says otherwise. */
    var isOwnerActive: (credentialId: String) -> Boolean = { true }

    override suspend fun saveIfOwnerActive(passkey: Passkey): AppResult<Passkey?> =
        if (isOwnerActive(passkey.credentialId)) save(passkey) else AppResult.Success(null)

    /** When set, the next [ownerOf] fails with it, once. */
    var failNextOwnerOf: Throwable? = null

    override suspend fun ownerOf(passkeyId: String): AppResult<String?> {
        failNextOwnerOf?.let { failNextOwnerOf = null; return AppResult.Error(it) }
        return AppResult.Success(store.value.byId[passkeyId]?.credentialId)
    }

    override suspend fun getById(id: String): AppResult<Passkey> =
        store.value.byId[id]?.let { AppResult.Success(it) }
            ?: AppResult.Error(NoSuchElementException("Passkey $id not found"))

    override suspend fun listActiveForRpId(rpId: String): AppResult<List<PasskeySummary>> =
        AppResult.Success(store.value.byId.values.filter { it.rpId == rpId }.map { it.toSummary() })

    override fun observeForCredential(credentialId: String): Flow<List<PasskeySummary>> =
        store.map { rows -> rows.byId.values.filter { it.credentialId == credentialId }.map { it.toSummary() } }

    override fun observeAllActive(): Flow<List<PasskeySummary>> =
        store.map { rows -> rows.byId.values.map { it.toSummary() } }

    /** When set, the next [countForCredential] fails with it, once. */
    var failNextCount: Throwable? = null

    override suspend fun countForCredential(credentialId: String): AppResult<Int> {
        failNextCount?.let { failNextCount = null; return AppResult.Error(it) }
        return AppResult.Success(store.value.byId.values.count { it.credentialId == credentialId })
    }

    override suspend fun allForExport(): AppResult<PasskeyRepository.ExportBatch> =
        AppResult.Success(PasskeyRepository.ExportBatch(all, 0))

    override suspend fun deleteById(id: String): AppResult<Unit> {
        write { rows -> if (id in rows) rows - id else null }
        return AppResult.Success(Unit)
    }

    override suspend fun deleteForCredential(credentialId: String): AppResult<Unit> {
        deletedForCredential += credentialId
        write { rows ->
            if (rows.values.none { it.credentialId == credentialId }) null
            else rows.filterValues { it.credentialId != credentialId }
        }
        return AppResult.Success(Unit)
    }

    override suspend fun reassignCredential(fromCredentialId: String, toCredentialId: String): AppResult<Unit> {
        reassigned += fromCredentialId to toCredentialId
        write { rows ->
            if (rows.values.none { it.credentialId == fromCredentialId }) null
            else rows.mapValues { (_, p) -> if (p.credentialId == fromCredentialId) p.copyWithCredentialId(toCredentialId) else p }
        }
        return AppResult.Success(Unit)
    }

    /** Each [updateNames] call, in order: the passkey id and the names it was given. */
    val nameUpdates = mutableListOf<Pair<String, PasskeyNames>>()

    /** When set, the next [updateNames] fails with it, once, writing nothing. */
    var failNextUpdateNames: Throwable? = null

    override suspend fun updateNames(
        passkeyId: String,
        rpName: String,
        userName: String,
        userDisplayName: String,
    ): AppResult<Boolean> {
        nameUpdates += passkeyId to PasskeyNames(rpName = rpName, userName = userName, userDisplayName = userDisplayName)
        failNextUpdateNames?.let { failNextUpdateNames = null; return AppResult.Error(it) }
        val current = store.value.byId[passkeyId]
        if (current == null || !isOwnerActive(current.credentialId)) return AppResult.Success(false)
        write { rows -> rows + (passkeyId to current.copyWithNames(rpName, userName, userDisplayName)) }
        return AppResult.Success(true)
    }

    override suspend fun deleteAll(): AppResult<Unit> {
        deleteAllCalls++
        failNextDeleteAll?.let { failNextDeleteAll = null; return AppResult.Error(it) }
        write { rows -> if (rows.isEmpty()) null else emptyMap() }
        return AppResult.Success(Unit)
    }

    override suspend fun touchLastUsed(id: String, now: Long): AppResult<Unit> = AppResult.Success(Unit)

    /** The ids of each [markBackedUp] call, in order. */
    val markedBackedUp = mutableListOf<List<String>>()

    override suspend fun markBackedUp(ids: List<String>, now: Long): AppResult<Unit> {
        markedBackedUp.add(ids)
        return AppResult.Success(Unit)
    }

    /** Applies [change]; a null result means no row changed, so nothing is published, as in Room. */
    private fun write(change: (Map<String, Passkey>) -> Map<String, Passkey>?) {
        store.update { current ->
            val next = change(current.byId) ?: return@update current
            Rows(current.version + 1, next)
        }
    }

    private fun Passkey.copyWithId(newId: String) = Passkey(
        newId, credentialId, rpId, rpName, userName, userDisplayName, userHandle, webauthnCredentialId,
        privateKeyPkcs8, prfSecret, origin, createdAt, lastUsedAt, backedUpAt,
    )

    private fun Passkey.copyWithCredentialId(newCredentialId: String) = Passkey(
        id, newCredentialId, rpId, rpName, userName, userDisplayName, userHandle, webauthnCredentialId,
        privateKeyPkcs8, prfSecret, origin, createdAt, lastUsedAt, backedUpAt,
    )

    private fun Passkey.copyWithNames(newRpName: String, newUserName: String, newUserDisplayName: String) = Passkey(
        id, credentialId, rpId, newRpName, newUserName, newUserDisplayName, userHandle, webauthnCredentialId,
        privateKeyPkcs8, prfSecret, origin, createdAt, lastUsedAt, backedUpAt,
    )
}
