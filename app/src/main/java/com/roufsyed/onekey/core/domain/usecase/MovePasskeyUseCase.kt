package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.di.MigrationStatusFlow
import com.roufsyed.onekey.core.domain.model.PasskeyMoveResult
import com.roufsyed.onekey.core.domain.repository.CombineRepository
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** How moving one passkey ended. Anything but [MOVED] changed nothing. */
enum class PasskeyMoveOutcome {
    MOVED,

    /** The passkey left its entry or is gone, or either entry is in the recycle bin or gone. */
    CHANGED,

    /** 1Key is still converting entries from an old storage format. */
    NOT_READY,

    FAILED,
}

/** Moves one passkey to another entry. */
class MovePasskeyUseCase @Inject constructor(
    private val repository: CombineRepository,
    @MigrationStatusFlow private val migrating: StateFlow<Boolean>,
) {
    /**
     * Moves [passkeyId] from [fromCredentialId] to [toCredentialId], only while
     * the passkey is still on the first entry and both entries are active.
     * Refuses while 1Key is converting old entries, as combining does. Launch
     * it in a scope that is never cancelled, so the outcome reported is the
     * one written.
     */
    suspend operator fun invoke(passkeyId: String, fromCredentialId: String, toCredentialId: String): PasskeyMoveOutcome {
        if (migrating.value) return PasskeyMoveOutcome.NOT_READY
        return when (repository.movePasskey(passkeyId, fromCredentialId, toCredentialId)) {
            PasskeyMoveResult.MOVED -> PasskeyMoveOutcome.MOVED
            PasskeyMoveResult.CHANGED -> PasskeyMoveOutcome.CHANGED
            PasskeyMoveResult.FAILED -> PasskeyMoveOutcome.FAILED
        }
    }
}
