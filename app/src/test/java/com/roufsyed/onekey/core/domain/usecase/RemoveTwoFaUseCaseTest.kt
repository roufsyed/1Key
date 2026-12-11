package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialHistoryEntry
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.repository.CredentialHistoryRepository
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.usecase.RemoveTwoFaUseCase.IfOnlyTwoFa
import com.roufsyed.onekey.core.domain.usecase.RemoveTwoFaUseCase.Outcome
import com.roufsyed.onekey.core.security.VaultLockedException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Remove on the 2FA tab must never take more than the 2FA from an entry that
 * holds anything else, passkeys included, and must never do more to a bare
 * 2FA entry than the dialog said.
 */
class RemoveTwoFaUseCaseTest {

    private val totp = OtpParams(type = OtpType.TOTP, secret = "JBSWY3DPEHPK3PXP")
    private val passkeys = FakePasskeyRepository()
    private val history = HistoryRecorder()

    private fun entry(
        id: String = "e1",
        title: String = "GitHub",
        password: String = "",
        url: String = "",
        notes: String = "",
        customFields: List<CustomField> = emptyList(),
        otp: OtpParams? = totp,
        deletedAt: Long? = null,
    ) = Credential(
        id = id, title = title, username = "octocat", password = password, url = url, notes = notes,
        otpParams = otp, tags = listOf("Work"), customFields = customFields,
        createdAt = 1L, updatedAt = 1L, deletedAt = deletedAt,
    )

    private fun passkeyFor(credentialId: String) = Passkey(
        id = "pk-$credentialId", credentialId = credentialId, rpId = "github.com", rpName = "GitHub",
        userName = "octocat", userDisplayName = "", userHandle = byteArrayOf(1), webauthnCredentialId = byteArrayOf(2),
        privateKeyPkcs8 = byteArrayOf(3), prfSecret = null, origin = PasskeyOrigin.Browser("https://github.com"),
        createdAt = 0L, lastUsedAt = null, backedUpAt = null,
    )

    private fun removeTwoFa(repo: InMemoryCredentialRepository) = RemoveTwoFaUseCase(
        credentialRepository = repo,
        passkeyRepository = passkeys,
        deleteCredential = DeleteCredentialUseCase(repo),
        hardDeleteCredential = HardDeleteCredentialUseCase(repo, history, passkeys),
    )

    private fun InMemoryCredentialRepository.assertOnlyTwoFaRemoved(id: String = "e1") {
        val stored = rows.getValue(id)
        assertNull(stored.otpParams)
        assertNull(stored.deletedAt)
    }

    @Test fun a_login_loses_only_its_2fa_whatever_the_dialog_offered() = runBlocking {
        // The pressed row may be stale; the stored entry has a password, so it stays.
        val repo = InMemoryCredentialRepository(listOf(entry(password = "hunter2")))

        val result = removeTwoFa(repo)("e1", IfOnlyTwoFa.DELETE_PERMANENTLY)

        assertEquals(AppResult.Success(Outcome.TWO_FA_REMOVED), result)
        repo.assertOnlyTwoFaRemoved()
        assertEquals("hunter2", repo.rows.getValue("e1").password)
        assertTrue(history.deleted.isEmpty())
    }

    @Test fun an_entry_holding_a_passkey_keeps_it_and_stays() = runBlocking {
        val repo = InMemoryCredentialRepository(listOf(entry()))
        passkeys.save(passkeyFor("e1"))

        val result = removeTwoFa(repo)("e1", IfOnlyTwoFa.DELETE_PERMANENTLY)

        assertEquals(AppResult.Success(Outcome.TWO_FA_REMOVED), result)
        repo.assertOnlyTwoFaRemoved()
        assertEquals(listOf("pk-e1"), passkeys.all.map { it.id })
        assertTrue(passkeys.deletedForCredential.isEmpty())
    }

    @Test fun a_website_notes_or_custom_field_each_keep_the_entry() = runBlocking {
        val kept = listOf(
            entry(url = "https://github.com"),
            entry(notes = "recovery codes in the safe"),
            entry(customFields = listOf(CustomField("PIN", "1234", isSensitive = true))),
        )
        for (stored in kept) {
            val repo = InMemoryCredentialRepository(listOf(stored))
            assertEquals(AppResult.Success(Outcome.TWO_FA_REMOVED), removeTwoFa(repo)("e1", IfOnlyTwoFa.MOVE_TO_BIN))
            repo.assertOnlyTwoFaRemoved()
        }
    }

    @Test fun a_bare_2fa_entry_moves_to_the_bin_when_the_dialog_said_so() = runBlocking {
        val repo = InMemoryCredentialRepository(listOf(entry()))

        val result = removeTwoFa(repo)("e1", IfOnlyTwoFa.MOVE_TO_BIN)

        assertEquals(AppResult.Success(Outcome.MOVED_TO_BIN), result)
        val binned = repo.rows.getValue("e1")
        assertNotNull(binned.deletedAt)
        // It goes to the bin whole, so restoring it brings the 2FA back.
        assertEquals(totp, binned.otpParams)
    }

    @Test fun a_bare_2fa_entry_is_deleted_for_good_when_the_bin_is_off() = runBlocking {
        val repo = InMemoryCredentialRepository(listOf(entry()))

        val result = removeTwoFa(repo)("e1", IfOnlyTwoFa.DELETE_PERMANENTLY)

        assertEquals(AppResult.Success(Outcome.DELETED), result)
        assertFalse("e1" in repo.rows)
        assertEquals(listOf("e1"), history.deleted)
    }

    @Test fun a_bare_2fa_entry_is_kept_when_the_dialog_promised_to_keep_it() = runBlocking {
        // The dialog showed "only the 2FA" (it was a login then); the entry stays even if it is bare now.
        val repo = InMemoryCredentialRepository(listOf(entry()))

        val result = removeTwoFa(repo)("e1", IfOnlyTwoFa.KEEP_ENTRY)

        assertEquals(AppResult.Success(Outcome.TWO_FA_REMOVED), result)
        repo.assertOnlyTwoFaRemoved()
    }

    @Test fun a_blank_title_does_not_block_removing_the_2fa() = runBlocking {
        val repo = InMemoryCredentialRepository(listOf(entry(title = "", password = "hunter2")))

        val result = removeTwoFa(repo)("e1", IfOnlyTwoFa.KEEP_ENTRY)

        assertEquals(AppResult.Success(Outcome.TWO_FA_REMOVED), result)
        repo.assertOnlyTwoFaRemoved()
    }

    @Test fun nothing_is_written_when_the_entry_or_its_2fa_is_already_gone() = runBlocking {
        val repo = InMemoryCredentialRepository(
            listOf(entry(id = "binned", deletedAt = 5L), entry(id = "plain", password = "p", otp = null)),
        )
        val useCase = removeTwoFa(repo)

        assertEquals(AppResult.Success(Outcome.NOTHING_TO_REMOVE), useCase("missing", IfOnlyTwoFa.DELETE_PERMANENTLY))
        assertEquals(AppResult.Success(Outcome.NOTHING_TO_REMOVE), useCase("binned", IfOnlyTwoFa.DELETE_PERMANENTLY))
        assertEquals(AppResult.Success(Outcome.NOTHING_TO_REMOVE), useCase("plain", IfOnlyTwoFa.DELETE_PERMANENTLY))
        assertTrue(repo.saved.isEmpty())
        assertEquals(setOf("binned", "plain"), repo.rows.keys)
        assertEquals(5L, repo.rows.getValue("binned").deletedAt)
    }

    @Test fun a_failed_passkey_check_changes_nothing() = runBlocking {
        val repo = InMemoryCredentialRepository(listOf(entry()))
        passkeys.failNextCount = VaultLockedException()

        val result = removeTwoFa(repo)("e1", IfOnlyTwoFa.DELETE_PERMANENTLY)

        assertTrue(result is AppResult.Error)
        assertTrue((result as AppResult.Error).exception is VaultLockedException)
        assertEquals(entry(), repo.rows.getValue("e1"))
        assertTrue(repo.saved.isEmpty())
    }

    @Test fun the_shared_rule_ignores_title_username_and_categories() {
        val bare = entry()
        assertFalse(bare.holdsMoreThanTwoFa(holdsPasskeys = false))
        assertTrue(bare.holdsMoreThanTwoFa(holdsPasskeys = true))
        assertTrue(bare.copy(password = "p").holdsMoreThanTwoFa(holdsPasskeys = false))
    }

    private class HistoryRecorder : CredentialHistoryRepository {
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
