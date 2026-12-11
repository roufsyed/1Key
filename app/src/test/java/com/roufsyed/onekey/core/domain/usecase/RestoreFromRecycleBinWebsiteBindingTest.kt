package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialHistoryEntry
import com.roufsyed.onekey.core.domain.repository.CredentialHistoryRepository
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Restoring a bin entry that matches an active one offers a merge that fills
 * blanks. When that would pair a password with a website neither entry held
 * it with, the merge is not offered and is refused if called anyway.
 */
class RestoreFromRecycleBinWebsiteBindingTest {

    private val history = RecordingHistory()

    private fun login(id: String, password: String, url: String, deletedAt: Long? = null) = Credential(
        id = id,
        title = "GitHub",
        username = "ann@example.com",
        password = password,
        url = url,
        notes = "",
        otpParams = null,
        tags = emptyList(),
        customFields = emptyList(),
        createdAt = 1L,
        updatedAt = 1L,
        deletedAt = deletedAt,
    )

    @Test
    fun a_merge_that_would_join_a_password_and_a_new_website_is_not_offered() = runBlocking {
        val existing = login("e1", password = "pw", url = "")
        val binItem = login("b1", password = "", url = "https://github.com", deletedAt = 5L)
        val repo = InMemoryCredentialRepository(listOf(existing, binItem))
        val useCase = RestoreFromRecycleBinUseCase(repo, history, FakePasskeyRepository())

        assertFalse(useCase.canMerge(existing, binItem))

        val result = useCase.mergeInto(existing, binItem)
        assertEquals(RestoreFromRecycleBinUseCase.CANNOT_MERGE, (result as AppResult.Error).message)
        assertTrue(repo.saved.isEmpty())
        assertTrue(repo.purged.isEmpty())
        assertTrue(history.deleted.isEmpty())
        assertNotNull(repo.rows.getValue("b1").deletedAt)
    }

    @Test
    fun the_same_login_with_its_website_still_merges() = runBlocking {
        val existing = login("e1", password = "pw", url = "")
        val binItem = login("b1", password = "pw", url = "https://github.com", deletedAt = 5L)
        val repo = InMemoryCredentialRepository(listOf(existing, binItem))
        val useCase = RestoreFromRecycleBinUseCase(repo, history, FakePasskeyRepository())

        assertTrue(useCase.canMerge(existing, binItem))
        assertTrue(useCase.mergeInto(existing, binItem) is AppResult.Success)

        assertEquals("https://github.com", repo.saved.single().url)
        assertEquals(listOf("b1"), repo.purged)
    }

    private class RecordingHistory : CredentialHistoryRepository {
        val deleted = mutableListOf<String>()
        override suspend fun snapshotCredential(credential: Credential): AppResult<Unit> = AppResult.Success(Unit)
        override fun observeHistory(credentialId: String): Flow<List<CredentialHistoryEntry>> = flowOf(emptyList())
        override suspend fun deleteForCredential(credentialId: String): AppResult<Unit> {
            deleted += credentialId
            return AppResult.Success(Unit)
        }
        override suspend fun deleteAll(): AppResult<Unit> = AppResult.Success(Unit)
    }
}
