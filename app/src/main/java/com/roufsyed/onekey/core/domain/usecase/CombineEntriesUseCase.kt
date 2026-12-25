package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.di.MigrationStatusFlow
import com.roufsyed.onekey.core.domain.combine.CombineChoices
import com.roufsyed.onekey.core.domain.combine.CombinePlan
import com.roufsyed.onekey.core.domain.combine.KeptField
import com.roufsyed.onekey.core.domain.combine.Side
import com.roufsyed.onekey.core.domain.combine.planCombine
import com.roufsyed.onekey.core.domain.combine.resolve
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.CombineCommit
import com.roufsyed.onekey.core.domain.model.CombineCommitResult
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.EntryNotActiveException
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.CombineRepository
import com.roufsyed.onekey.core.security.VaultLockedException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/** How reading two entries for the combine review ended. */
sealed interface CombineLoad {
    class Ready(val plan: CombinePlan) : CombineLoad

    /** The entry on [side] is in the recycle bin or gone. */
    data class Gone(val side: Side) : CombineLoad

    data object VaultLocked : CombineLoad

    data object Failed : CombineLoad
}

/** How a combine ended. Anything but [Combined] changed nothing. */
sealed interface CombineOutcome {
    data class Combined(val survivorId: String) : CombineOutcome

    /** An entry or its passkeys changed since the review was built. */
    data object Changed : CombineOutcome

    /** The recycle bin was turned on or off since the review was built, which changes what happens to the absorbed entry. */
    data object RecycleBinChanged : CombineOutcome

    /** 1Key is still converting entries from an old storage format. */
    data object NotReady : CombineOutcome

    /** The vault locked before anything was written. */
    data object VaultLocked : CombineOutcome

    data object Failed : CombineOutcome
}

/** Combines two entries: reads them for the review, then writes what the user chose on it. */
class CombineEntriesUseCase @Inject constructor(
    private val repository: CombineRepository,
    private val preferences: AppPreferencesRepository,
    @MigrationStatusFlow private val migrating: StateFlow<Boolean>,
) {
    /** Reads both entries and plans the review with the current recycle-bin setting. */
    suspend fun load(survivorId: String, absorbedId: String): CombineLoad =
        when (val loaded = repository.load(survivorId, absorbedId)) {
            is AppResult.Success -> CombineLoad.Ready(planCombine(loaded.data, preferences.isRecycleBinEnabled().first()))
            is AppResult.Error -> when (val error = loaded.exception) {
                is EntryNotActiveException -> CombineLoad.Gone(if (error.entryId == survivorId) Side.SURVIVOR else Side.ABSORBED)
                is VaultLockedException -> CombineLoad.VaultLocked
                else -> CombineLoad.Failed
            }
        }

    /**
     * Writes [plan] with [choices] in one transaction, with the [labels] typed
     * for the values the ticks keep as custom fields. Refuses while 1Key is
     * converting old entries, and when the recycle-bin setting is no longer
     * the one the review showed, because the review told the user what
     * happens to the absorbed entry. Launch it in a scope that is never
     * cancelled ([CombineRepository.commit]).
     */
    suspend fun commit(plan: CombinePlan, choices: CombineChoices, labels: Map<KeptField, String> = emptyMap()): CombineOutcome {
        if (migrating.value) return CombineOutcome.NotReady
        if (preferences.isRecycleBinEnabled().first() != plan.recycleBinEnabled) return CombineOutcome.RecycleBinChanged
        // Resolved here from the plan, the answers and the labels, never taken
        // from the screen: an open question, a blocker, a ticked box that
        // doesn't fit or a label still to set leaves no result.
        val resolution = resolve(plan, choices, labels)
        val result = resolution.result ?: return CombineOutcome.Failed
        // The save path checks neither, so they are checked again here.
        if (result.title.isBlank() || result.customFields.size > CustomField.MAX_FIELDS) return CombineOutcome.Failed
        val request = CombineCommit(
            result = result,
            survivorBefore = resolution.survivorBefore,
            absorbedBefore = resolution.absorbedBefore,
            recycleBinEnabled = plan.recycleBinEnabled,
            revision = plan.source.revision,
        )
        return when (repository.commit(request)) {
            CombineCommitResult.COMBINED -> CombineOutcome.Combined(result.id)
            CombineCommitResult.CHANGED -> CombineOutcome.Changed
            CombineCommitResult.NOT_READY -> CombineOutcome.NotReady
            CombineCommitResult.VAULT_LOCKED -> CombineOutcome.VaultLocked
            CombineCommitResult.FAILED -> CombineOutcome.Failed
        }
    }
}
