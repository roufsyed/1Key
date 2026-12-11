package com.roufsyed.onekey.core.data.snapshot

import com.roufsyed.onekey.core.data.local.entity.CredentialHistoryEntity
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.HKDF_FIELD_KEY_INFO
import com.roufsyed.onekey.core.security.HKDF_TITLE_KEY_INFO
import com.roufsyed.onekey.core.security.VaultKeyHolder
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single source of truth for credential-history encryption. A history row
 * keeps the four tracked fields of an entry (title, username, password,
 * website) as they were at one point in time.
 *
 * The owning entry and the date are parameters, so a row can hold the values
 * of a different entry than the one it is filed under (combining files the
 * absorbed entry's values under the survivor) and be dated by the caller.
 */
@Singleton
class CredentialHistoryEncryptor @Inject constructor(
    private val crypto: CryptoManager,
    private val keyHolder: VaultKeyHolder,
) {

    /**
     * A history row of entry [credentialId] holding the title, username,
     * password and website of [values], dated [modifiedAt]. Nothing else of
     * [values] is stored. An empty website is stored as no website. Every
     * value is bound to [historyId], not to the entry, so the row can move
     * to another entry by changing only its `credential_id`.
     *
     * Throws [com.roufsyed.onekey.core.security.VaultLockedException] when the
     * vault is locked.
     */
    fun encrypt(
        credentialId: String,
        values: Credential,
        modifiedAt: Long,
        historyId: String = UUID.randomUUID().toString(),
    ): CredentialHistoryEntity {
        val vaultKey = keyHolder.requireKey()
        val fieldKey = crypto.deriveSubkey(vaultKey, HKDF_FIELD_KEY_INFO)
        val titleKey = crypto.deriveSubkey(vaultKey, HKDF_TITLE_KEY_INFO)

        val encTitle    = crypto.encrypt(values.title.toByteArray(Charsets.UTF_8), titleKey, historyTitleAad(historyId))
        val encUsername = crypto.encrypt(values.username.toByteArray(Charsets.UTF_8), fieldKey, historyFieldAad(historyId, "username"))
        val encPassword = crypto.encrypt(values.password.toByteArray(Charsets.UTF_8), fieldKey, historyFieldAad(historyId, "password"))
        val encUrl = if (values.url.isNotEmpty()) {
            crypto.encrypt(values.url.toByteArray(Charsets.UTF_8), fieldKey, historyFieldAad(historyId, "url"))
        } else null

        return CredentialHistoryEntity(
            id = historyId,
            credentialId = credentialId,
            // v2: plaintext title cleared; the encrypted column is the source of truth.
            title = "",
            titleEncrypted = encTitle.ciphertext,
            ivTitle = encTitle.iv,
            usernameEncrypted = encUsername.ciphertext,
            ivUsername = encUsername.iv,
            passwordEncrypted = encPassword.ciphertext,
            ivPassword = encPassword.iv,
            urlEncrypted = encUrl?.ciphertext,
            ivUrl = encUrl?.iv,
            modifiedAt = modifiedAt,
            cipherVersion = 2,
        )
    }
}

// AAD shapes are namespaced with `h:` so a history row with the same UUID as
// a credentials row could not have its ciphertext swapped in across tables
// without invalidating the GCM tag. Format mirrors the credential AAD in
// CredentialDecryptor.kt: "1k:v1|" prefix for fields (introduced in cipher
// v1), "1k:v2|" prefix for titles (introduced in cipher v2). The read side in
// CredentialHistoryRepositoryImpl uses these same functions.

/** AAD of a history field under the HKDF field subkey (cipher v2 rows). */
internal fun historyFieldAad(historyId: String, field: String): ByteArray =
    "1k:v1|h:$historyId|$field".toByteArray(Charsets.UTF_8)

/** AAD of a history title under the HKDF title subkey (cipher v2 rows). */
internal fun historyTitleAad(historyId: String): ByteArray =
    "1k:v2|h:$historyId|title".toByteArray(Charsets.UTF_8)
