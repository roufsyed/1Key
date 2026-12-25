package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rule for the names a passkey can be given: what is saved, and what is refused. */
class PasskeyNamesTest {

    private val stored = PasskeyNames(rpName = "GitHub", userName = "octocat", userDisplayName = "Octo Cat")

    @Test fun each_name_is_saved_trimmed() {
        val edited = PasskeyNames(rpName = "  Work GitHub ", userName = "\tocto  ", userDisplayName = " The Octocat\t")

        assertEquals(
            PasskeyNames(rpName = "Work GitHub", userName = "octo", userDisplayName = "The Octocat"),
            edited.toSaveOver(stored),
        )
    }

    @Test fun a_line_break_in_any_name_becomes_one_space() {
        val edited = PasskeyNames(rpName = "Work\nGitHub", userName = "octo\r\ncat", userDisplayName = "The\rOctocat")

        assertEquals(
            PasskeyNames(rpName = "Work GitHub", userName = "octo cat", userDisplayName = "The Octocat"),
            edited.toSaveOver(stored),
        )
    }

    @Test fun every_unicode_line_break_becomes_a_space() {
        val lineBreaks = listOf("\n", "\r", "\r\n", "\u000B", "\u000C", "\u0085", "\u2028", "\u2029")
        for (lineBreak in lineBreaks) {
            val label = lineBreak.map { "U+%04X".format(it.code) }.joinToString(" ")
            val edited = PasskeyNames(rpName = "Work${lineBreak}GitHub", userName = "octocat", userDisplayName = "Octo Cat")
            assertEquals(label, "Work GitHub", edited.toSaveOver(stored)?.rpName)
        }
    }

    @Test fun line_breaks_at_either_end_are_trimmed_away() {
        val edited = PasskeyNames(rpName = "\u2028Work GitHub\r\n", userName = "\noctocat", userDisplayName = "Octo Cat\u0085")

        assertEquals(
            PasskeyNames(rpName = "Work GitHub", userName = "octocat", userDisplayName = "Octo Cat"),
            edited.toSaveOver(stored),
        )
    }

    @Test fun names_without_a_username_or_an_account_name_are_refused() {
        for (blank in listOf("", "   ", "\n", " \r\n\t ", "\u2029")) {
            val edited = PasskeyNames(rpName = "GitHub", userName = blank, userDisplayName = blank)
            assertTrue(edited.needsAccountNameOrUsername)
            assertNull(edited.toSaveOver(stored))
        }
    }

    @Test fun a_username_or_an_account_name_alone_is_enough() {
        val usernameOnly = PasskeyNames(rpName = "GitHub", userName = "octocat", userDisplayName = " ")
        val accountNameOnly = PasskeyNames(rpName = "GitHub", userName = "\n", userDisplayName = "The Octocat")

        assertFalse(usernameOnly.needsAccountNameOrUsername)
        assertEquals(PasskeyNames(rpName = "GitHub", userName = "octocat", userDisplayName = ""), usernameOnly.toSaveOver(stored))
        assertFalse(accountNameOnly.needsAccountNameOrUsername)
        assertEquals(PasskeyNames(rpName = "GitHub", userName = "", userDisplayName = "The Octocat"), accountNameOnly.toSaveOver(stored))
    }

    @Test fun a_blank_site_name_is_allowed() {
        val edited = PasskeyNames(rpName = " \n ", userName = "octocat", userDisplayName = "Octo Cat")

        assertEquals(PasskeyNames(rpName = "", userName = "octocat", userDisplayName = "Octo Cat"), edited.toSaveOver(stored))
    }

    @Test fun names_that_trim_to_the_stored_ones_are_refused() {
        assertNull(stored.toSaveOver(stored))
        assertNull(PasskeyNames(rpName = " GitHub\n", userName = "octocat ", userDisplayName = "\tOcto Cat").toSaveOver(stored))
    }

    @Test fun a_stored_name_with_spaces_around_it_is_saved_trimmed() {
        val untrimmed = PasskeyNames(rpName = " GitHub ", userName = "octocat", userDisplayName = "Octo Cat")

        assertEquals(stored, untrimmed.toSaveOver(untrimmed))
    }

    @Test fun the_names_are_read_from_their_own_fields() {
        val passkey = PasskeySummary(
            id = "p1",
            credentialId = "c1",
            rpId = "github.com",
            rpName = "GitHub",
            userName = "octocat",
            userDisplayName = "Octo Cat",
            webauthnCredentialId = byteArrayOf(1, 2, 3),
            origin = PasskeyOrigin.Browser("https://github.com"),
            createdAt = 0L,
            lastUsedAt = null,
            backedUpAt = null,
        )

        assertEquals(stored, PasskeyNames.of(passkey))
    }
}
