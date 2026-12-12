package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.CombineCommit
import com.roufsyed.onekey.core.domain.model.CombineCommitResult
import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.PasskeyMoveResult
import com.roufsyed.onekey.core.domain.repository.CombineRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Moving one passkey: the migration gate, then the guarded statement's result (plan section 7.5). */
class MovePasskeyUseCaseTest {

    private val repo = Repo()
    private val migrating = MutableStateFlow(false)
    private val move = MovePasskeyUseCase(repo, migrating)

    @Test fun refuses_while_old_entries_are_converted_without_touching_the_vault() = runTest {
        migrating.value = true
        assertEquals(PasskeyMoveOutcome.NOT_READY, move("p", "s", "t"))
        assertTrue(repo.moves.isEmpty())
    }

    @Test fun moves_the_passkey_named_from_its_entry_to_the_other() = runTest {
        assertEquals(PasskeyMoveOutcome.MOVED, move("p", "s", "t"))
        assertEquals(listOf(Triple("p", "s", "t")), repo.moves)
    }

    @Test fun a_statement_that_changed_nothing_says_why() = runTest {
        repo.result = PasskeyMoveResult.CHANGED
        assertEquals(PasskeyMoveOutcome.CHANGED, move("p", "s", "t"))
        repo.result = PasskeyMoveResult.FAILED
        assertEquals(PasskeyMoveOutcome.FAILED, move("p", "s", "t"))
    }

    private class Repo : CombineRepository {
        var result = PasskeyMoveResult.MOVED
        val moves = mutableListOf<Triple<String, String, String>>()

        override suspend fun load(survivorId: String, absorbedId: String): AppResult<CombineSource> = error("unused")

        override suspend fun commit(request: CombineCommit): CombineCommitResult = error("unused")

        override suspend fun movePasskey(passkeyId: String, fromCredentialId: String, toCredentialId: String): PasskeyMoveResult {
            moves += Triple(passkeyId, fromCredentialId, toCredentialId)
            return result
        }
    }
}
