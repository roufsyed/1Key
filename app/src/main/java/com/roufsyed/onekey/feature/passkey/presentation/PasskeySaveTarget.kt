package com.roufsyed.onekey.feature.passkey.presentation

import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.map
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import com.roufsyed.onekey.core.domain.url.HostExtractor
import com.roufsyed.onekey.feature.passkey.presentation.PasskeyCeremonyViewModel.TargetCredential

/**
 * Which vault entry a new passkey goes into. Kept apart from
 * [PasskeyCeremonyViewModel] so these rules can be tested without a real
 * passkey request.
 */
internal class PasskeySaveTarget(
    private val passkeyRepository: PasskeyRepository,
    private val credentialRepository: CredentialRepository,
) {

    /** The entries the create sheet lists, and the one it marks; null marks "New login". */
    data class Sheet(val targets: List<TargetCredential>, val selectedId: String?)

    /**
     * The entries whose website is [rpId], newest first, plus [preselected]
     * when it is not among them: its website may differ, or the vault list
     * ([loaded]) may still be loading. Such an entry is read again, and when
     * it is no longer active the sheet marks "New login" instead, so the sheet
     * always shows where the passkey will be saved.
     */
    suspend fun sheet(rpId: String, loaded: List<SnapshotCredential>, preselected: String?): Sheet {
        val wanted = rpId.removePrefix("www.")
        val matching = loaded
            .filter { HostExtractor.hostOf(it.url) == wanted }
            .sortedByDescending { it.updatedAt }
            .take(MAX_TARGETS)
            .map { TargetCredential(it.id, it.title, it.username) }
        if (preselected == null || matching.any { it.id == preselected }) return Sheet(matching, preselected)
        val entry = loaded.firstOrNull { it.id == preselected }?.let { TargetCredential(it.id, it.title, it.username) }
            ?: (credentialRepository.getCredential(preselected) as? AppResult.Success)?.data
                ?.let { TargetCredential(it.id, it.title, it.username) }
            ?: return Sheet(matching, selectedId = null)
        return Sheet(listOf(entry) + matching, preselected)
    }

    /**
     * The entry to save into, decided when the user confirms. [selected] is
     * the entry the sheet marked. When that was the default, the entry holding
     * this account's old passkey, and the user did not change it
     * ([followsReplaced]), the old passkey ([replacedPasskeyId]) is looked up
     * again: if it was moved to another entry meanwhile, the new passkey
     * follows it there instead of going back to the old entry.
     */
    suspend fun atSave(selected: String?, followsReplaced: Boolean, replacedPasskeyId: String?): AppResult<String?> {
        if (!followsReplaced || replacedPasskeyId == null) return AppResult.Success(selected)
        return passkeyRepository.ownerOf(replacedPasskeyId).map { owner -> owner ?: selected }
    }

    companion object {
        const val MAX_TARGETS = 6
    }
}
