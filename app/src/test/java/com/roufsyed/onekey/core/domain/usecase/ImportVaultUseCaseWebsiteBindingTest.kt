package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.feature.importexport.domain.ConflictResolution
import com.roufsyed.onekey.feature.importexport.domain.EncryptedParseResult
import com.roufsyed.onekey.feature.importexport.domain.ImportFieldOptions
import com.roufsyed.onekey.feature.importexport.domain.ImportPlan
import com.roufsyed.onekey.feature.importexport.domain.ParsedImport
import com.roufsyed.onekey.feature.importexport.domain.VaultImporter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An import that matches an entry by title and username fills that entry's
 * blanks. It must not fill a blank website or password when that would pair
 * a password with a website neither row held it with: such a pair is listed
 * as a "website" clash, and Merge leaves the blank as it is.
 */
class ImportVaultUseCaseWebsiteBindingTest {

    private val repo = InMemoryCredentialRepository()
    private val useCase = ImportVaultUseCase(repo, UnusedImporter, FakePasskeyRepository())

    private fun login(id: String, password: String, url: String, notes: String = "") = Credential(
        id = id,
        title = "GitHub",
        username = "ann@example.com",
        password = password,
        url = url,
        notes = notes,
        otpParams = null,
        tags = emptyList(),
        customFields = emptyList(),
        createdAt = 1L,
        updatedAt = 1L,
    )

    private suspend fun plan(vararg incoming: Credential): ImportPlan =
        (useCase.planImport(ParsedImport(incoming.toList(), emptyList()), ImportFieldOptions()) as AppResult.Success).data

    @Test
    fun a_website_that_would_join_the_password_is_listed_as_a_clash() = runBlocking {
        repo.saveCredential(login("e1", password = "pw", url = ""))

        val plan = plan(login("", password = "", url = "https://github.com"))

        assertTrue(plan.autoMerges.isEmpty())
        assertEquals(listOf("website"), plan.conflicts.single().conflictingFields)
    }

    @Test
    fun merge_leaves_the_website_blank_but_fills_the_other_blanks() = runBlocking {
        repo.saveCredential(login("e1", password = "pw", url = ""))
        val plan = plan(login("", password = "", url = "https://github.com", notes = "from the backup"))

        useCase.applyPlan(plan, ConflictResolution.MERGE)

        val merged = repo.rows.getValue("e1")
        assertEquals("pw", merged.password)
        assertEquals("", merged.url)
        assertEquals("from the backup", merged.notes)
    }

    @Test
    fun add_as_separate_keeps_both_rows_whole() = runBlocking {
        repo.saveCredential(login("e1", password = "pw", url = ""))
        val plan = plan(login("", password = "", url = "https://github.com"))

        useCase.applyPlan(plan, ConflictResolution.ADD_AS_SEPARATE)

        assertEquals("", repo.rows.getValue("e1").url)
        val added = repo.rows.values.single { it.id != "e1" }
        assertEquals("https://github.com", added.url)
        assertEquals("", added.password)
    }

    @Test
    fun a_password_that_would_join_the_website_is_a_clash_too() = runBlocking {
        repo.saveCredential(login("e1", password = "", url = "https://github.com"))
        val plan = plan(login("", password = "pw", url = ""))

        assertEquals(listOf("website"), plan.conflicts.single().conflictingFields)
        useCase.applyPlan(plan, ConflictResolution.MERGE)

        val merged = repo.rows.getValue("e1")
        assertEquals("", merged.password)
        assertEquals("https://github.com", merged.url)
    }

    @Test
    fun the_same_login_with_its_website_still_merges_without_asking() = runBlocking {
        repo.saveCredential(login("e1", password = "pw", url = ""))
        val plan = plan(login("", password = "pw", url = "https://github.com"))

        assertTrue(plan.conflicts.isEmpty())
        useCase.applyPlan(plan, ConflictResolution.MERGE)

        assertEquals("https://github.com", repo.rows.getValue("e1").url)
    }

    @Test
    fun the_one_step_import_never_pairs_them_either() = runBlocking {
        repo.saveCredential(login("e1", password = "pw", url = ""))

        useCase.saveImport(ParsedImport(listOf(login("", password = "", url = "https://github.com")), emptyList()), ImportFieldOptions())

        assertEquals("", repo.rows.getValue("e1").url)
    }

    private object UnusedImporter : VaultImporter {
        override suspend fun isEncrypted(path: String): Boolean = error("unused")
        override suspend fun parse(path: String): AppResult<ParsedImport> = error("unused")
        override suspend fun parseEncrypted(path: String, password: CharArray, secretKey: ByteArray?): EncryptedParseResult =
            error("unused")
    }
}
