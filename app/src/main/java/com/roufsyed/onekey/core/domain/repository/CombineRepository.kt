package com.roufsyed.onekey.core.domain.repository

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.CombineCommit
import com.roufsyed.onekey.core.domain.model.CombineCommitResult
import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.EntryNotActiveException
import com.roufsyed.onekey.core.domain.model.PasskeyMoveResult

/** Combining two entries into one, and moving one passkey to another entry. */
interface CombineRepository {

    /**
     * Reads two different active entries for the combine review. Fails with
     * [EntryNotActiveException], naming the entry, when either is in the
     * recycle bin or gone.
     */
    suspend fun load(survivorId: String, absorbedId: String): AppResult<CombineSource>

    /**
     * Writes [request] in one transaction: the combined entry, the two
     * history rows, the absorbed entry's history and passkeys moved to the
     * survivor, and the absorbed entry binned or deleted. All of it or none.
     * Once the transaction has started it runs to its end even if the caller
     * is cancelled, but a cancelled caller may then get the cancellation
     * instead of the result. So launch it in a scope that is never
     * cancelled, such as the application scope.
     */
    suspend fun commit(request: CombineCommit): CombineCommitResult

    /**
     * Moves passkey [passkeyId] from entry [fromCredentialId] to entry
     * [toCredentialId], only while the passkey still belongs to the first and
     * both entries are active. Neither entry's row changes.
     */
    suspend fun movePasskey(passkeyId: String, fromCredentialId: String, toCredentialId: String): PasskeyMoveResult
}
