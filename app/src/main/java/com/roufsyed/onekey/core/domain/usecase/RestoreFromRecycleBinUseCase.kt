package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.repository.CredentialHistoryRepository
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import javax.inject.Inject

/**
 * Conflict-aware restore from the recycle bin. The two-step API lets callers detect a
 * collision with an existing active credential (same trimmed title + username) and
 * surface the user's choice - merge into the existing item, or restore as a separate
 * row - before mutating anything. Mirrors the import flow's merge UX.
 */
class RestoreFromRecycleBinUseCase @Inject constructor(
    private val credentialRepository: CredentialRepository,
    private val historyRepository: CredentialHistoryRepository,
    private val passkeyRepository: PasskeyRepository,
) {
    /** Returns the active credential that collides with [binItem], or null if none. */
    suspend fun findConflict(binItem: Credential): Credential? {
        val activeResult = credentialRepository.getAllCredentials()
        val active = (activeResult as? AppResult.Success)?.data ?: return null
        val key = binItem.title.trim() to binItem.username.trim()
        return active.firstOrNull { it.title.trim() to it.username.trim() == key }
    }

    /**
     * False when merging [binItem] into [existing] would pair a password with a
     * website that neither entry held it with ([newlyBindsPassword]). Such a pair
     * is offered only Keep both: the merge here fills blanks without asking.
     */
    fun canMerge(existing: Credential, binItem: Credential): Boolean {
        val merged = merge(existing, binItem)
        return !newlyBindsPassword(merged.password, merged.url, listOf(existing, binItem))
    }

    /** Plain restore - caller has confirmed no conflict, or explicitly chose "keep both". */
    suspend fun restore(id: String): AppResult<Unit> = credentialRepository.restoreCredential(id)

    /**
     * Merge the bin item's fields into [existing] (existing wins where both have a value),
     * save it, then permanently remove the bin item along with its history. Net result:
     * one richer active row, zero duplicates. The bin item's passkeys are moved onto
     * the surviving row rather than deleted: a passkey is a key the site already
     * trusts, so losing it would lock the user out of that site.
     */
    suspend fun mergeInto(existing: Credential, binItem: Credential): AppResult<Unit> {
        if (!canMerge(existing, binItem)) return AppResult.Error(IllegalStateException(CANNOT_MERGE), CANNOT_MERGE)
        val merged = merge(existing, binItem)
        val saveResult = credentialRepository.saveCredential(merged)
        if (saveResult is AppResult.Error) return saveResult
        passkeyRepository.reassignCredential(binItem.id, existing.id)
        historyRepository.deleteForCredential(binItem.id)
        return credentialRepository.purgeFromRecycleBin(binItem.id)
    }

    private fun merge(existing: Credential, binItem: Credential): Credential = existing.copy(
        username = existing.username.takeIf { it.isNotBlank() } ?: binItem.username,
        password = existing.password.takeIf { it.isNotBlank() } ?: binItem.password,
        url = existing.url.takeIf { it.isNotBlank() } ?: binItem.url,
        notes = existing.notes.takeIf { it.isNotBlank() } ?: binItem.notes,
        // Existing OTP enrolment wins as a unit - params are bound to their secret.
        otpParams = existing.otpParams ?: binItem.otpParams,
        tags = if (existing.tags.isNotEmpty()) existing.tags else binItem.tags,
        customFields = if (existing.customFields.isNotEmpty()) existing.customFields else binItem.customFields,
        isFavorite = existing.isFavorite || binItem.isFavorite,
        // cardTheme is deliberately not listed: copy() keeps the existing row's
        // theme, so existing always wins (like `type`). Treating the default as
        // "unset" would resurrect a colour the user reverted on purpose.
        deletedAt = null,
    )

    companion object {
        /** Shown when [canMerge] is false; the restore dialog then offers only Keep both and Cancel. */
        const val CANNOT_MERGE =
            "These entries have different sign-in details, so they can't be merged here. " +
                "Restore it as a separate entry, then use Combine."
    }
}
