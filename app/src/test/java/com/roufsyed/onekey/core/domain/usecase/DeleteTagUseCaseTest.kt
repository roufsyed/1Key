package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.Tag
import com.roufsyed.onekey.core.domain.model.TagWithCount
import com.roufsyed.onekey.core.domain.repository.TagRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deleting a category rewrites every entry that carries it. An entry edited
 * while that loop runs must keep the edit, so each entry is read again before
 * the category is taken off it.
 */
class DeleteTagUseCaseTest {

    private class RecordingTags : TagRepository {
        val deleted = mutableListOf<String>()
        override fun observeTags(): Flow<List<Tag>> = flowOf(emptyList())
        override fun observeTagsWithCounts(): Flow<List<TagWithCount>> = flowOf(emptyList())
        override suspend fun getTags(): AppResult<List<Tag>> = AppResult.Success(emptyList())
        override suspend fun addTag(tag: Tag): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun deleteTag(name: String): AppResult<Unit> {
            deleted += name
            return AppResult.Success(Unit)
        }
    }

    private val tags = RecordingTags()
    private val repo = InMemoryCredentialRepository(
        listOf(
            entry("a", listOf("Work", "Home")),
            entry("b", listOf("Work")),
            entry("c", listOf("Home")),
        ),
    )
    private val deleteTag = DeleteTagUseCase(tags, repo)

    @Test
    fun takes_the_category_off_every_entry_that_has_it_then_deletes_it() = runBlocking {
        assertTrue(deleteTag("Work") is AppResult.Success)

        assertEquals(listOf("Home"), repo.rows.getValue("a").tags)
        assertEquals(emptyList<String>(), repo.rows.getValue("b").tags)
        assertEquals(listOf("Home"), repo.rows.getValue("c").tags)
        assertEquals(listOf("a", "b"), repo.saved.map { it.id })
        assertEquals(listOf("Work"), tags.deleted)
    }

    @Test
    fun an_entry_edited_after_the_list_was_read_keeps_the_edit() = runBlocking {
        // Once the loop has done "a", "b" is edited in the app.
        repo.afterSave = { saved ->
            if (saved.id == "a") repo.saveCredential(repo.rows.getValue("b").copy(notes = "edited meanwhile"))
        }

        assertTrue(deleteTag("Work") is AppResult.Success)

        val b = repo.rows.getValue("b")
        assertEquals("edited meanwhile", b.notes)
        assertEquals(emptyList<String>(), b.tags)
    }

    @Test
    fun an_entry_that_changes_during_its_save_is_read_again() = runBlocking {
        var edits = 0
        repo.onReadForUpdate = { id ->
            if (id == "a" && edits++ == 0) repo.saveCredential(repo.rows.getValue("a").copy(notes = "edited meanwhile"))
        }

        assertTrue(deleteTag("Work") is AppResult.Success)

        val a = repo.rows.getValue("a")
        assertEquals("edited meanwhile", a.notes)
        assertEquals(listOf("Home"), a.tags)
    }

    @Test
    fun an_entry_moved_to_the_bin_meanwhile_is_left_alone() = runBlocking {
        repo.afterSave = { saved -> if (saved.id == "a") repo.deleteCredential("b") }

        assertTrue(deleteTag("Work") is AppResult.Success)

        val b = repo.rows.getValue("b")
        assertNotNull(b.deletedAt)
        assertEquals(listOf("Work"), b.tags)
        assertEquals(listOf("Work"), tags.deleted)
    }

    @Test
    fun an_entry_that_keeps_changing_stops_the_delete_and_the_category_stays() = runBlocking {
        repo.onReadForUpdate = { id ->
            if (id == "a") repo.saveCredential(repo.rows.getValue("a").copy(notes = "edited again"))
        }

        val result = deleteTag("Work")

        assertTrue(result is AppResult.Error)
        assertEquals(listOf("Work", "Home"), repo.rows.getValue("a").tags)
        assertTrue(tags.deleted.isEmpty())
    }

    private fun entry(id: String, tags: List<String>) = Credential(
        id = id,
        title = "Entry $id",
        username = "ann@example.com",
        password = "secret",
        url = "https://example.com",
        notes = "",
        otpParams = null,
        tags = tags,
        customFields = emptyList(),
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )
}
