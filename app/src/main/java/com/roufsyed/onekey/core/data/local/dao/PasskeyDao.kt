package com.roufsyed.onekey.core.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.roufsyed.onekey.core.data.local.entity.PasskeyEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PasskeyDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: PasskeyEntity)

    @Query("SELECT * FROM passkeys WHERE id = :id")
    suspend fun getById(id: String): PasskeyEntity?

    /** Every row, including those whose credential sits in the recycle bin. Export and sync use this. */
    @Query("SELECT * FROM passkeys ORDER BY created_at ASC")
    suspend fun getAll(): List<PasskeyEntity>

    /**
     * Rows whose owning credential is active. The join is the recycle-bin
     * filter: a passkey is never offered while its credential is soft-deleted,
     * and restoring the credential brings the passkey back without any write
     * to this table.
     */
    @Query(
        """SELECT p.* FROM passkeys p
           INNER JOIN credentials c ON c.id = p.credential_id
           WHERE c.deleted_at IS NULL
           ORDER BY p.created_at ASC"""
    )
    suspend fun getAllActive(): List<PasskeyEntity>

    /** Live form of [getAllActive]; Room re-emits when either table changes. Feeds the Passkeys tab. */
    @Query(
        """SELECT p.* FROM passkeys p
           INNER JOIN credentials c ON c.id = p.credential_id
           WHERE c.deleted_at IS NULL
           ORDER BY p.created_at ASC"""
    )
    fun observeAllActive(): Flow<List<PasskeyEntity>>

    @Query("SELECT * FROM passkeys WHERE credential_id = :credentialId ORDER BY created_at ASC")
    suspend fun getForCredential(credentialId: String): List<PasskeyEntity>

    @Query("SELECT * FROM passkeys WHERE credential_id = :credentialId ORDER BY created_at ASC")
    fun observeForCredential(credentialId: String): Flow<List<PasskeyEntity>>

    @Query("SELECT COUNT(*) FROM passkeys WHERE credential_id = :credentialId")
    fun observeCountForCredential(credentialId: String): Flow<Int>

    /** One-shot form of [observeCountForCredential]. Reads only the plaintext owner column, so it works while locked. */
    @Query("SELECT COUNT(*) FROM passkeys WHERE credential_id = :credentialId")
    suspend fun countForCredential(credentialId: String): Int

    /** The entry passkey [id] belongs to now, or null when it is gone. Plaintext column, so it works while locked. */
    @Query("SELECT credential_id FROM passkeys WHERE id = :id")
    suspend fun ownerOf(id: String): String?

    /** 1 when [credentialId] is an active entry, 0 when it is in the recycle bin or gone. */
    @Query("SELECT COUNT(*) FROM credentials WHERE id = :credentialId AND deleted_at IS NULL")
    suspend fun countActiveCredential(credentialId: String): Int

    /**
     * Inserts [entity] only while the entry it belongs to is active. The check
     * and the insert share one transaction, so the entry cannot move to the
     * recycle bin or be deleted between them. Returns false, writing nothing,
     * otherwise: a passkey on a binned entry is never offered and dies when
     * the bin is emptied.
     */
    @Transaction
    suspend fun insertIfOwnerActive(entity: PasskeyEntity): Boolean {
        if (countActiveCredential(entity.credentialId) == 0) return false
        upsert(entity)
        return true
    }

    @Query("DELETE FROM passkeys WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM passkeys WHERE credential_id = :credentialId")
    suspend fun deleteForCredential(credentialId: String)

    /** Recycle-bin merge: the bin item's passkeys move to the surviving credential instead of dying with it. */
    @Query("UPDATE passkeys SET credential_id = :toCredentialId WHERE credential_id = :fromCredentialId")
    suspend fun reassignCredential(fromCredentialId: String, toCredentialId: String)

    /** Ids of the passkeys [credentialId] owns. Plaintext columns, so it works while locked. */
    @Query("SELECT id FROM passkeys WHERE credential_id = :credentialId")
    suspend fun idsForCredential(credentialId: String): List<String>

    /**
     * [reassignCredential] that returns how many passkeys moved, so the
     * combine commit can check the count against the passkeys it expected.
     */
    @Query("UPDATE passkeys SET credential_id = :toCredentialId WHERE credential_id = :fromCredentialId")
    suspend fun moveAllToCredential(fromCredentialId: String, toCredentialId: String): Int

    /**
     * Moves passkey [passkeyId] from [fromCredentialId] to [toCredentialId] in
     * one guarded statement. Returns 1, or 0 with nothing written when the
     * passkey is gone or no longer belongs to [fromCredentialId], or when
     * either entry is in the recycle bin or gone. Only the owner column
     * changes: a passkey's values are bound to its own id, and neither entry's
     * row is touched.
     */
    @Query(
        """UPDATE passkeys SET credential_id = :toCredentialId
           WHERE id = :passkeyId AND credential_id = :fromCredentialId
             AND EXISTS (SELECT 1 FROM credentials WHERE id = :toCredentialId AND deleted_at IS NULL)
             AND EXISTS (SELECT 1 FROM credentials WHERE id = :fromCredentialId AND deleted_at IS NULL)"""
    )
    suspend fun moveOneIfOwnersActive(passkeyId: String, fromCredentialId: String, toCredentialId: String): Int

    /**
     * Replaces the three display names of passkey [id] (site name, username
     * and account name, each with its IV) in one guarded statement. Returns 1,
     * or 0 with nothing written when the passkey is gone or its entry is in
     * the recycle bin or gone. No other column changes: the key material, the
     * passkey's identity, the timestamps and the owner stay as they are.
     */
    @Query(
        """UPDATE passkeys
           SET rp_name_encrypted = :rpNameEncrypted, iv_rp_name = :ivRpName,
               user_name_encrypted = :userNameEncrypted, iv_user_name = :ivUserName,
               user_display_name_encrypted = :userDisplayNameEncrypted, iv_user_display_name = :ivUserDisplayName
           WHERE id = :id
             AND EXISTS (SELECT 1 FROM credentials
                         WHERE credentials.id = passkeys.credential_id AND credentials.deleted_at IS NULL)"""
    )
    suspend fun updateNamesIfOwnerActive(
        id: String,
        rpNameEncrypted: ByteArray,
        ivRpName: ByteArray,
        userNameEncrypted: ByteArray,
        ivUserName: ByteArray,
        userDisplayNameEncrypted: ByteArray,
        ivUserDisplayName: ByteArray,
    ): Int

    @Query("DELETE FROM passkeys")
    suspend fun deleteAll()

    @Query("UPDATE passkeys SET last_used_at = :now WHERE id = :id")
    suspend fun touchLastUsed(id: String, now: Long)

    @Query("UPDATE passkeys SET backed_up_at = :now WHERE id IN (:ids) AND backed_up_at IS NULL")
    suspend fun markBackedUp(ids: List<String>, now: Long)
}
