package com.roufsyed.onekey.core.domain.repository

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import kotlinx.coroutines.flow.Flow

/**
 * Passkeys live beside credentials, never inside `Credential`: the full-decrypt
 * paths (`getAllCredentials`, used by export, sync, import planning and
 * autofill matching) must not touch private keys, and one corrupt passkey must
 * never break those flows. Callers fetch passkeys by credential or by RP ID at
 * the moment of use.
 */
interface PasskeyRepository {

    /** Inserts or replaces. A blank [Passkey.id] is assigned a UUID; the stored passkey is returned. */
    suspend fun save(passkey: Passkey): AppResult<Passkey>

    /**
     * [save] for a new passkey, done only while its entry ([Passkey.credentialId])
     * is active; the check and the insert share one transaction. Success(null),
     * with nothing written, when the entry is in the recycle bin or gone.
     */
    suspend fun saveIfOwnerActive(passkey: Passkey): AppResult<Passkey?>

    /** The entry [passkeyId] belongs to now, or null when that passkey is gone. Nothing is decrypted. */
    suspend fun ownerOf(passkeyId: String): AppResult<String?>

    /** Full decrypt including the private key. Only the signing path should call this. */
    suspend fun getById(id: String): AppResult<Passkey>

    /** Lean projection of every passkey whose credential is active and whose RP ID equals [rpId]. */
    suspend fun listActiveForRpId(rpId: String): AppResult<List<PasskeySummary>>

    /** Lean projection for the credential detail screen. Empty while the vault is locked. */
    fun observeForCredential(credentialId: String): Flow<List<PasskeySummary>>

    /** Lean projection of every passkey whose credential is active, for the Passkeys tab. Empty while the vault is locked. */
    fun observeAllActive(): Flow<List<PasskeySummary>>

    /**
     * How many passkeys [credentialId] owns. Nothing is decrypted, so the
     * answer is right while the vault is locked too, unlike the observers
     * above, which are empty then. Check it before removing an entry on any
     * path other than the user deleting that entry.
     */
    suspend fun countForCredential(credentialId: String): AppResult<Int>

    /**
     * Every passkey, recycle bin included, for backup and sync. Rows that fail
     * to decrypt are skipped and counted in [ExportBatch.skipped] rather than
     * failing the whole export.
     */
    suspend fun allForExport(): AppResult<ExportBatch>

    suspend fun deleteById(id: String): AppResult<Unit>

    suspend fun deleteForCredential(credentialId: String): AppResult<Unit>

    /** Moves every passkey of [fromCredentialId] onto [toCredentialId] (recycle-bin merge). */
    suspend fun reassignCredential(fromCredentialId: String, toCredentialId: String): AppResult<Unit>

    /**
     * Stores the three display names of passkey [passkeyId] as given, in place:
     * nothing else of the passkey is read or changed, and they are not checked
     * here (`EditPasskeyNamesUseCase` does that). Success(true) when they were
     * written; Success(false), with nothing written, when the passkey is gone
     * or its entry is in the recycle bin or gone. A locked vault is an error
     * (`VaultLockedException`), also with nothing written.
     */
    suspend fun updateNames(
        passkeyId: String,
        rpName: String,
        userName: String,
        userDisplayName: String,
    ): AppResult<Boolean>

    suspend fun deleteAll(): AppResult<Unit>

    suspend fun touchLastUsed(id: String, now: Long = System.currentTimeMillis()): AppResult<Unit>

    /** Records that these passkeys are now inside an encrypted backup or sync file. */
    suspend fun markBackedUp(ids: List<String>, now: Long = System.currentTimeMillis()): AppResult<Unit>

    class ExportBatch(val passkeys: List<Passkey>, val skipped: Int)
}
