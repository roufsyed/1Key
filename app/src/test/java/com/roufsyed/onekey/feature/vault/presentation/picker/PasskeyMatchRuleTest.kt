package com.roufsyed.onekey.feature.vault.presentation.picker

import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.domain.model.CredentialType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The matches of the move-passkey picker: the save sheet's site rule, nothing looser (plan section 7.2). */
class PasskeyMatchRuleTest {

    private val rule = PasskeyMatchRule("github.com")

    @Test fun an_entry_whose_website_is_the_passkey_site_matches() {
        assertTrue(rule.matches(row(url = "https://github.com/login")))
        assertTrue(rule.matches(row(url = "github.com")))
        assertTrue("www. is not part of the site", rule.matches(row(url = "https://www.github.com")))
        assertTrue("case is not part of the site", rule.matches(row(url = "https://GitHub.com")))
    }

    @Test fun www_is_dropped_from_the_passkey_site_too() {
        assertTrue(PasskeyMatchRule("www.github.com").matches(row(url = "https://github.com")))
    }

    @Test fun other_sites_and_entries_without_a_website_never_match() {
        assertFalse("another host of the same company", rule.matches(row(url = "https://gist.github.com")))
        assertFalse("a look-alike", rule.matches(row(url = "https://github.com.example.net")))
        assertFalse(rule.matches(row(url = "https://gitlab.com")))
        assertFalse("a title is never matched", rule.matches(row(title = "github.com", url = "")))
    }

    @Test fun the_most_recently_changed_come_first() {
        val older = row(id = "older", url = "https://github.com", updatedAt = 10L)
        val newer = row(id = "newer", url = "https://github.com", updatedAt = 20L)
        assertEquals(listOf("newer", "older"), listOf(older, newer).sortedWith(rule.order).map { it.id })
    }

    private fun row(id: String = "e", title: String = "Entry", url: String, updatedAt: Long = 20L) = SnapshotCredential(
        id = id,
        title = title,
        username = "ann@example.com",
        url = url,
        tags = emptyList(),
        isFavorite = false,
        type = CredentialType.LOGIN,
        createdAt = 10L,
        updatedAt = updatedAt,
        accessedAt = null,
        hasOtp = false,
    )
}
