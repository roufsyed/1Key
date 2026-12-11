package com.roufsyed.onekey.feature.vault.presentation.picker

import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.domain.combine.CombineEligibility
import com.roufsyed.onekey.core.domain.model.CredentialSortOrder
import com.roufsyed.onekey.core.domain.model.CredentialType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EntryPickerContentTest {

    private val anchor = row("s", "GitHub", username = "ann@example.com", url = "https://github.com")

    @Test fun the_anchor_and_types_that_cannot_be_picked_are_hidden() {
        val note = row("n", "GitHub recovery", type = CredentialType.SECURE_NOTE)
        val login = row("l", "Bank")
        val content = content(listOf(anchor, note, login))
        assertEquals(listOf("l"), content.all.ids())
        assertEquals("hidden entries are counted only for a search", 0, content.hiddenByType)
    }

    @Test fun a_search_counts_the_entries_it_finds_but_cannot_show() {
        val note = row("n", "GitHub recovery", type = CredentialType.SECURE_NOTE)
        val card = row("c", "GitHub card", type = CredentialType.CREDIT_CARD)
        val other = row("o", "Bank", type = CredentialType.OTHER)
        val content = content(listOf(anchor, note, card, other), query = "github")
        assertTrue(content.all.isEmpty())
        assertEquals("the anchor is never counted", 2, content.hiddenByType)
    }

    @Test fun the_search_reads_title_username_and_website_ignoring_case() {
        val byTitle = row("t", "My GITHUB")
        val byUsername = row("u", "Work", username = "github-bot")
        val byUrl = row("w", "Code", url = "https://gist.github.com")
        val miss = row("m", "Bank", username = "ann")
        val content = content(listOf(byTitle, byUsername, byUrl, miss), query = "GitHub")
        assertEquals(setOf("t", "u", "w"), content.all.ids().toSet())
    }

    @Test fun all_entries_follow_the_users_sort_order() {
        val b = row("b", "beta", updatedAt = 1)
        val a = row("a", "Alpha", updatedAt = 3)
        val c = row("c", "gamma", updatedAt = 2)
        assertEquals(listOf("a", "b", "c"), content(listOf(b, a, c), sortOrder = CredentialSortOrder.ALPHABETICAL).all.ids())
        assertEquals(listOf("a", "c", "b"), content(listOf(b, a, c), sortOrder = CredentialSortOrder.LAST_MODIFIED).all.ids())
    }

    @Test fun matches_come_from_the_rule_in_its_order_and_stay_in_all_entries() {
        val sameSite = row("m1", "GitHub work", url = "https://github.com/login", updatedAt = 1)
        val sameSiteNewer = row("m2", "GitHub old", url = "github.com", updatedAt = 9)
        val elsewhere = row("x", "GitLab", url = "https://gitlab.com")
        val content = content(listOf(anchor, sameSite, sameSiteNewer, elsewhere), matchRule = CombineMatchRule(anchor))
        assertEquals(listOf("m2", "m1"), content.matches.ids())
        assertEquals(setOf("m1", "m2", "x"), content.all.ids().toSet())
    }

    @Test fun matches_are_searched_and_never_hold_hidden_types() {
        val note = row("n", "GitHub notes", url = "https://github.com", type = CredentialType.SECURE_NOTE)
        val match = row("m", "Code", url = "https://github.com")
        val content = content(listOf(anchor, note, match), query = "code", matchRule = CombineMatchRule(anchor))
        assertEquals(listOf("m"), content.matches.ids())
        assertTrue(content(listOf(anchor, note, match), query = "zzz", matchRule = CombineMatchRule(anchor)).matches.isEmpty())
    }

    @Test fun without_a_rule_there_are_no_matches() {
        val content = content(listOf(anchor, row("m", "Code", url = "https://github.com")))
        assertTrue(content.matches.isEmpty())
    }

    @Test fun the_footer_names_every_type_that_cannot_be_combined() {
        assertEquals(
            "1 matching entry is not shown: Secure Note, Credit Card, Bank Account and Other entries can't be combined.",
            CombinePickerTexts.hiddenFooter(1),
        )
        assertEquals(
            "3 matching entries are not shown: Secure Note, Credit Card, Bank Account and Other entries can't be combined.",
            CombinePickerTexts.hiddenFooter(3),
        )
    }

    @Test fun the_matches_heading_names_the_site_or_else_the_title() {
        assertEquals("Matches for github.com", CombinePickerTexts.matchesHeader("github.com", "GitHub"))
        assertEquals("Matches for \"GitHub\"", CombinePickerTexts.matchesHeader(null, "GitHub"))
    }

    private fun content(
        rows: List<SnapshotCredential>,
        query: String = "",
        sortOrder: CredentialSortOrder = CredentialSortOrder.ALPHABETICAL,
        matchRule: EntryMatchRule? = null,
    ) = entryPickerContent(rows, anchorId = anchor.id, query = query, sortOrder = sortOrder, canPick = CombineEligibility::canCombine, matchRule = matchRule)

    private fun List<SnapshotCredential>.ids() = map { it.id }

    companion object {
        fun row(
            id: String,
            title: String,
            username: String = "",
            url: String = "",
            type: CredentialType = CredentialType.LOGIN,
            updatedAt: Long = 0,
        ) = SnapshotCredential(
            id = id,
            title = title,
            username = username,
            url = url,
            tags = emptyList(),
            isFavorite = false,
            type = type,
            createdAt = 0,
            updatedAt = updatedAt,
            accessedAt = null,
            hasOtp = false,
        )
    }
}
