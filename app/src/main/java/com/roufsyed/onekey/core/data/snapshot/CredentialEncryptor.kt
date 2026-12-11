package com.roufsyed.onekey.core.data.snapshot

import com.roufsyed.onekey.core.data.local.entity.CredentialEntity
import com.roufsyed.onekey.core.data.local.entity.CustomFieldEntity
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.OtpAlgorithm
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.notes.notesNormalize
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.EncryptedData
import com.roufsyed.onekey.core.security.HKDF_FIELD_KEY_INFO
import com.roufsyed.onekey.core.security.HKDF_TITLE_KEY_INFO
import com.roufsyed.onekey.core.security.VaultKeyHolder
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single source of truth for credential-row encryption, the write-side twin
 * of [CredentialDecryptor]. Every path that stores an entry encrypts it here,
 * so the AAD shapes ([fieldAad], [titleAad]) and the column rules have one
 * definition next to the read path that must match them.
 *
 * The time of the write is a parameter rather than a clock read inside, so a
 * caller that writes several rows as one change can date them consistently.
 */
@Singleton
class CredentialEncryptor @Inject constructor(
    private val crypto: CryptoManager,
    private val keyHolder: VaultKeyHolder,
) {

    /**
     * The row that stores [credential], written at [now]: `updatedAt` is
     * [now], and so is `createdAt` when it is 0 and `accessedAt` when it is
     * null. A blank id gets a new random one.
     *
     * Throws [com.roufsyed.onekey.core.security.VaultLockedException] when the
     * vault is locked, and [IllegalArgumentException] when the notes contain a
     * NUL; both happen before anything could be stored.
     */
    fun encrypt(credential: Credential, now: Long): CredentialEntity {
        val vaultKey = keyHolder.requireKey()
        val fieldKey = crypto.deriveSubkey(vaultKey, HKDF_FIELD_KEY_INFO)
        val titleKey = crypto.deriveSubkey(vaultKey, HKDF_TITLE_KEY_INFO)
        val resolvedId = if (credential.id.isBlank()) UUID.randomUUID().toString() else credential.id

        fun encryptField(value: String, fieldName: String): EncryptedData =
            crypto.encrypt(value.toByteArray(Charsets.UTF_8), fieldKey, fieldAad(resolvedId, fieldName))

        val otpParams = credential.otpParams
        val encUsername = encryptField(credential.username, "username")
        val encPassword = encryptField(credential.password, "password")
        // notesNormalize() is the save-path chokepoint: it canonicalises line endings,
        // strips a leading BOM, and rejects NUL bytes (throws IllegalArgumentException).
        // The repository's callers run inside runCatchingResult, which folds the throw
        // into AppResult.Error, so the in-app editor's SaveCredentialUseCase and
        // VaultImporterImpl's per-row runCatching surface a clean error without any
        // extra try/catch at the use-case layer.
        val encNotes    = encryptField(notesNormalize(credential.notes), "notes")
        val encTotp     = otpParams?.let { encryptField(it.secret, "totp") }
        val encUrl      = encryptField(credential.url, "url")
        val encTitle    = crypto.encrypt(credential.title.toByteArray(Charsets.UTF_8), titleKey, titleAad(resolvedId))

        return CredentialEntity(
            id = resolvedId,
            // Plaintext title cleared on v2+ rows - the encrypted column is the source of truth.
            title = "",
            titleEncrypted = encTitle.ciphertext,
            ivTitle = encTitle.iv,
            usernameEncrypted = encUsername.ciphertext,
            ivUsername = encUsername.iv,
            passwordEncrypted = encPassword.ciphertext,
            ivPassword = encPassword.iv,
            notesEncrypted = encNotes.ciphertext,
            ivNotes = encNotes.iv,
            totpSecretEncrypted = encTotp?.ciphertext,
            ivTotp = encTotp?.iv,
            url = "",
            urlEncrypted = encUrl.ciphertext,
            ivUrl = encUrl.iv,
            tags = credential.tags,
            customFields = credential.customFields.mapIndexed { idx, cf ->
                val encVal = encryptField(cf.value, "cf|$idx|v")
                val encKey = encryptField(cf.key, "cf|$idx|k")
                CustomFieldEntity(
                    key = "",
                    keyEncrypted = encKey.ciphertext,
                    keyIv = encKey.iv,
                    valueEncrypted = encVal.ciphertext,
                    iv = encVal.iv,
                    isSensitive = cf.isSensitive,
                )
            },
            isFavorite = credential.isFavorite,
            createdAt = if (credential.createdAt == 0L) now else credential.createdAt,
            updatedAt = now,
            // First write wins: foreign imports already provided a value;
            // manual creation goes through with null and gets `now` here.
            // Subsequent saves preserve whatever's already on the row.
            accessedAt = credential.accessedAt ?: now,
            // Pass-through. VaultImporterImpl stamps a value on every imported
            // Credential; in-app saves leave it null and we keep it null here.
            // That's the only signal we have telling "imported" from "manual".
            importedAt = credential.importedAt,
            type = credential.type.name,
            // Enum name, like `type`. Plaintext UI preference; see CardTheme.
            cardTheme = credential.cardTheme.name,
            deletedAt = credential.deletedAt,
            // OTP metadata only carries meaning when a secret is enrolled. When
            // otpParams is null we still write the column DEFAULTs (TOTP/SHA1/6/30)
            // so the row stays well-formed; nothing reads them while the secret
            // column is null.
            otpType = (otpParams?.type ?: OtpType.TOTP).name,
            totpAlgorithm = (otpParams?.algorithm ?: OtpAlgorithm.SHA1).name,
            totpDigits = otpParams?.digits ?: OtpParams.DEFAULT_DIGITS,
            totpPeriod = otpParams?.period ?: OtpParams.DEFAULT_PERIOD_SECONDS,
            hotpCounter = if (otpParams?.type == OtpType.HOTP) otpParams.counter else null,
            cipherVersion = 2,
        )
    }
}
