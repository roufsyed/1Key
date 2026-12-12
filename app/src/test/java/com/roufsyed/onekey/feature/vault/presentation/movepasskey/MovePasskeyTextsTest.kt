package com.roufsyed.onekey.feature.vault.presentation.movepasskey

import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The confirmation's text and its checks against the target's passkeys (plan sections 7.3 and 7.4). */
class MovePasskeyTextsTest {

    @Test fun the_confirmation_names_the_account_the_site_and_the_entry() {
        assertEquals(
            "The passkey for octocat on github.com moves to \"GitHub\" (me@example.com). " +
                "It signs in exactly as before; nothing changes on the site.",
            MovePasskeyTexts.confirm("octocat", "github.com", "GitHub", "me@example.com"),
        )
        assertEquals(
            "The passkey for github.com moves to \"GitHub\". It signs in exactly as before; nothing changes on the site.",
            MovePasskeyTexts.confirm("", "github.com", "GitHub", " "),
        )
        assertEquals(
            "The passkey for octocat on github.com moves to the chosen entry. " +
                "It signs in exactly as before; nothing changes on the site.",
            MovePasskeyTexts.confirm("octocat", "github.com", "", ""),
        )
    }

    @Test fun the_helper_names_the_site_once_it_is_read() {
        assertEquals("Choose the entry this passkey belongs in.", MovePasskeyTexts.helper(null))
        assertEquals(
            "Choose the entry this passkey belongs in. It keeps working on github.com as before.",
            MovePasskeyTexts.helper("github.com"),
        )
    }

    @Test fun an_entry_holding_this_very_passkey_blocks_the_move() {
        val confirm = moveConfirm(moved, target, listOf(summary("other", key = 7)))
        assertEquals("\"GitHub\" already holds this passkey.", confirm.blocker)
        assertNull("the block says it all", confirm.warning)
        assertFalse(confirm.canMove)
    }

    @Test fun an_entry_holding_another_passkey_for_the_account_warns_with_the_count() {
        val one = moveConfirm(moved, target, listOf(summary("a", key = 1, rpId = "GitHub.com")))
        assertEquals("\"GitHub\" will hold two passkeys for octocat on github.com.", one.warning)
        assertNull(one.blocker)
        assertTrue(one.canMove)

        val two = moveConfirm(moved, target, listOf(summary("a", key = 1), summary("b", key = 2)))
        assertEquals("\"GitHub\" will hold 3 passkeys for octocat on github.com.", two.warning)
    }

    @Test fun another_account_or_site_is_no_concern() {
        val confirm = moveConfirm(
            moved,
            target,
            listOf(summary("a", key = 1, userName = "hubot"), summary("b", key = 2, rpId = "gitlab.com")),
        )
        assertNull(confirm.blocker)
        assertNull(confirm.warning)
        assertTrue(confirm.canMove)
    }

    @Test fun move_waits_until_the_target_passkeys_are_read() {
        val confirm = moveConfirm(moved, target, targetPasskeys = null)
        assertFalse(confirm.checked)
        assertFalse(confirm.canMove)
        assertEquals("t", confirm.targetId)
    }

    @Test fun a_target_without_a_title_is_called_the_chosen_entry() {
        val untitled = target.copy(title = "")
        assertEquals("The chosen entry already holds this passkey.", moveConfirm(moved, untitled, listOf(summary("x", key = 7))).blocker)
    }

    private companion object {
        val moved = summary("p", key = 7)
        val target = SnapshotCredential(
            id = "t",
            title = "GitHub",
            username = "me@example.com",
            url = "https://github.com",
            tags = emptyList(),
            isFavorite = false,
            type = CredentialType.LOGIN,
            createdAt = 10L,
            updatedAt = 20L,
            accessedAt = null,
            hasOtp = false,
        )

        fun summary(id: String, key: Int, rpId: String = "github.com", userName: String = "octocat") = PasskeySummary(
            id = id,
            credentialId = "x",
            rpId = rpId,
            rpName = "GitHub",
            userName = userName,
            userDisplayName = "",
            webauthnCredentialId = ByteArray(16) { key.toByte() },
            origin = PasskeyOrigin.Browser("https://$rpId"),
            createdAt = 0L,
            lastUsedAt = null,
            backedUpAt = null,
        )
    }
}
