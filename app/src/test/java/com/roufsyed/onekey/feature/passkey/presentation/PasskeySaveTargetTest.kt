package com.roufsyed.onekey.feature.passkey.presentation

import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.usecase.InMemoryCredentialRepository
import com.roufsyed.onekey.feature.passkey.presentation.PasskeyCeremonyViewModel.TargetCredential
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Where the create sheet says a new passkey goes, and where it really goes.
 * The two must agree, and a passkey moved while the sheet is open is followed.
 */
class PasskeySaveTargetTest {

    private val credentials = InMemoryCredentialRepository(
        listOf(
            credential("c1", "Example", url = "https://example.com"),
            credential("c2", "Example work", url = "https://example.com"),
            credential("c3", "Old example", url = "https://old.example.net"),
        ),
    )
    private val passkeys = FakePasskeyRepository()
    private val target = PasskeySaveTarget(passkeys, credentials)

    private val vaultList = listOf(
        snapshot("c1", "Example", url = "https://example.com", updatedAt = 10L),
        snapshot("c2", "Example work", url = "https://example.com", updatedAt = 20L),
        snapshot("c3", "Old example", url = "https://old.example.net", updatedAt = 30L),
    )

    @Test
    fun sheet_lists_the_entries_for_the_site_newest_first() = runBlocking {
        val sheet = target.sheet("example.com", vaultList, preselected = null)

        assertEquals(listOf("c2", "c1"), sheet.targets.map { it.id })
        assertNull("nothing chosen yet means New login", sheet.selectedId)
    }

    @Test
    fun sheet_marks_the_default_entry_when_it_is_listed() = runBlocking {
        val sheet = target.sheet("example.com", vaultList, preselected = "c1")

        assertEquals(listOf("c2", "c1"), sheet.targets.map { it.id })
        assertEquals("c1", sheet.selectedId)
    }

    @Test
    fun sheet_adds_a_default_entry_for_another_website_from_the_vault_list() = runBlocking {
        val sheet = target.sheet("example.com", vaultList, preselected = "c3")

        assertEquals(listOf("c3", "c2", "c1"), sheet.targets.map { it.id })
        assertEquals("c3", sheet.selectedId)
    }

    @Test
    fun sheet_reads_the_default_entry_when_the_vault_list_is_not_loaded() = runBlocking {
        val sheet = target.sheet("example.com", loaded = emptyList(), preselected = "c1")

        assertEquals(listOf(TargetCredential("c1", "Example", "ann@example.com")), sheet.targets)
        assertEquals("c1", sheet.selectedId)
    }

    @Test
    fun sheet_marks_new_login_when_the_default_entry_left_the_vault() = runBlocking {
        credentials.deleteCredential("c1")

        val sheet = target.sheet("example.com", loaded = emptyList(), preselected = "c1")

        assertTrue(sheet.targets.isEmpty())
        assertNull(sheet.selectedId)
    }

    @Test
    fun at_save_keeps_the_entry_the_user_picked() = runBlocking {
        val old = savePasskeyIn("c1")
        passkeys.reassignCredential("c1", "c2")

        assertEquals(AppResult.Success("c3"), target.atSave("c3", followsReplaced = false, replacedPasskeyId = old.id))
    }

    @Test
    fun at_save_follows_the_old_passkey_to_the_entry_it_was_moved_to() = runBlocking {
        val old = savePasskeyIn("c1")
        passkeys.reassignCredential("c1", "c2")

        assertEquals(AppResult.Success("c2"), target.atSave("c1", followsReplaced = true, replacedPasskeyId = old.id))
    }

    @Test
    fun at_save_keeps_the_default_when_the_old_passkey_is_gone() = runBlocking {
        val old = savePasskeyIn("c1")
        passkeys.deleteById(old.id)

        assertEquals(AppResult.Success("c1"), target.atSave("c1", followsReplaced = true, replacedPasskeyId = old.id))
    }

    @Test
    fun at_save_reports_a_failed_lookup_instead_of_guessing() = runBlocking {
        val old = savePasskeyIn("c1")
        passkeys.failNextOwnerOf = IllegalStateException("disk error")

        assertTrue(target.atSave("c1", followsReplaced = true, replacedPasskeyId = old.id) is AppResult.Error)
    }

    @Test
    fun at_save_keeps_new_login_when_there_is_no_old_passkey() = runBlocking {
        assertEquals(AppResult.Success(null), target.atSave(null, followsReplaced = false, replacedPasskeyId = null))
    }

    private suspend fun savePasskeyIn(credentialId: String): Passkey =
        (passkeys.save(passkey(credentialId)) as AppResult.Success).data

    private fun passkey(credentialId: String) = Passkey(
        id = "",
        credentialId = credentialId,
        rpId = "example.com",
        rpName = "Example",
        userName = "ann@example.com",
        userDisplayName = "Ann",
        userHandle = ByteArray(16) { 7 },
        webauthnCredentialId = ByteArray(32) { 9 },
        privateKeyPkcs8 = ByteArray(16) { 3 },
        prfSecret = null,
        origin = PasskeyOrigin.Browser("https://example.com"),
        createdAt = 1_000L,
        lastUsedAt = null,
        backedUpAt = null,
    )

    private fun credential(id: String, title: String, url: String) = Credential(
        id = id,
        title = title,
        username = "ann@example.com",
        password = "secret",
        url = url,
        notes = "",
        otpParams = null,
        tags = emptyList(),
        customFields = emptyList(),
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    private fun snapshot(id: String, title: String, url: String, updatedAt: Long) = SnapshotCredential(
        id = id,
        title = title,
        username = "ann@example.com",
        url = url,
        tags = emptyList(),
        isFavorite = false,
        type = CredentialType.LOGIN,
        createdAt = 1_000L,
        updatedAt = updatedAt,
        accessedAt = null,
        hasOtp = false,
    )
}
