package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.security.VaultLockedException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Editing a passkey's names: the rule runs before anything is written, then the write's result. */
class EditPasskeyNamesUseCaseTest {

    private val passkeys = FakePasskeyRepository()
    private val edit = EditPasskeyNamesUseCase(passkeys)

    private val renamed = PasskeyNames(rpName = "Work GitHub", userName = "octocat", userDisplayName = "Octo Cat")

    private suspend fun storedPasskey(): PasskeySummary {
        val passkey = Passkey(
            id = "p1",
            credentialId = "c1",
            rpId = "github.com",
            rpName = "GitHub",
            userName = "octocat",
            userDisplayName = "Octo Cat",
            userHandle = ByteArray(16) { 7 },
            webauthnCredentialId = ByteArray(32) { 9 },
            privateKeyPkcs8 = ByteArray(16) { 3 },
            prfSecret = null,
            origin = PasskeyOrigin.Browser("https://github.com"),
            createdAt = 1_000L,
            lastUsedAt = null,
            backedUpAt = null,
        )
        return (passkeys.save(passkey) as AppResult.Success).data.toSummary()
    }

    @Test fun writes_the_names_on_one_line_and_trimmed() = runTest {
        val passkey = storedPasskey()

        val outcome = edit(passkey, PasskeyNames(rpName = " Work\nGitHub ", userName = "octo ", userDisplayName = "\tThe Octocat"))

        assertEquals(PasskeyNamesEditOutcome.SAVED, outcome)
        val written = PasskeyNames(rpName = "Work GitHub", userName = "octo", userDisplayName = "The Octocat")
        assertEquals(listOf("p1" to written), passkeys.nameUpdates)
        assertEquals(written, PasskeyNames.of(passkeys.all.single().toSummary()))
    }

    @Test fun names_the_rule_refuses_are_never_written() = runTest {
        val passkey = storedPasskey()

        val noAccount = edit(passkey, PasskeyNames(rpName = "Work GitHub", userName = " ", userDisplayName = "\n"))
        val unchanged = edit(passkey, PasskeyNames(rpName = " GitHub ", userName = "octocat", userDisplayName = "Octo Cat"))

        assertEquals(PasskeyNamesEditOutcome.FAILED, noAccount)
        assertEquals(PasskeyNamesEditOutcome.FAILED, unchanged)
        assertTrue(passkeys.nameUpdates.isEmpty())
    }

    @Test fun a_passkey_gone_or_on_a_binned_entry_ends_as_gone() = runTest {
        val passkey = storedPasskey()
        passkeys.isOwnerActive = { false }

        assertEquals(PasskeyNamesEditOutcome.GONE, edit(passkey, renamed))
        assertEquals("GitHub", passkeys.all.single().rpName)

        passkeys.isOwnerActive = { true }
        passkeys.deleteById(passkey.id)
        assertEquals(PasskeyNamesEditOutcome.GONE, edit(passkey, renamed))
        assertTrue(passkeys.all.isEmpty())
    }

    @Test fun a_locked_vault_is_told_apart_from_a_failed_write() = runTest {
        val passkey = storedPasskey()

        passkeys.failNextUpdateNames = VaultLockedException()
        assertEquals(PasskeyNamesEditOutcome.VAULT_LOCKED, edit(passkey, renamed))
        passkeys.failNextUpdateNames = IllegalStateException("disk full")
        assertEquals(PasskeyNamesEditOutcome.FAILED, edit(passkey, renamed))
        assertEquals("GitHub", passkeys.all.single().rpName)
    }
}
