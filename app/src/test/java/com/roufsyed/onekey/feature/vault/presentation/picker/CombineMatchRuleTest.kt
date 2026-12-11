package com.roufsyed.onekey.feature.vault.presentation.picker

import com.roufsyed.onekey.feature.vault.presentation.picker.EntryPickerContentTest.Companion.row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The strict "Matches" rule of the combine picker (plan section 9.2). */
class CombineMatchRuleTest {

    @Test fun the_same_site_matches_whatever_the_titles() {
        val rule = CombineMatchRule(row("s", "GitHub", url = "https://github.com"))
        assertTrue(rule.matches(row("c", "Work code", url = "https://www.github.com/login")))
        assertTrue(rule.matches(row("c", "Work code", url = "github.com")))
    }

    @Test fun a_different_readable_site_never_matches_even_with_the_same_title() {
        val rule = CombineMatchRule(row("s", "PayPal", url = "https://paypal.com"))
        assertFalse(rule.matches(row("c", "PayPal", url = "https://paypa1.com")))
        assertFalse(rule.matches(row("c", "PayPal", url = "https://accounts.paypal.com")))
    }

    @Test fun user_info_before_an_at_sign_is_not_the_site() {
        val rule = CombineMatchRule(row("s", "PayPal", url = "https://paypal.com"))
        assertFalse(rule.matches(row("c", "PayPal", url = "https://paypal.com@evil.com")))
    }

    @Test fun an_app_and_a_website_with_the_same_name_are_different_sites() {
        val rule = CombineMatchRule(row("s", "Example", url = "androidapp://com.example.app"))
        assertFalse(rule.matches(row("c", "Example", url = "https://com.example.app")))
        assertTrue(rule.matches(row("c", "Other", url = "androidapp://com.example.app")))
    }

    @Test fun without_a_website_equal_cut_titles_match_ignoring_case() {
        val rule = CombineMatchRule(row("s", "GitHub", url = "https://github.com"))
        assertTrue(rule.matches(row("c", "github - ann@example.com")))
        val noSite = CombineMatchRule(row("s", "GitHub - ann"))
        assertTrue(noSite.matches(row("c", "GITHUB")))
        assertTrue("an address autofill can't read still counts as a website", noSite.matches(row("c", "GitHub", url = "exa mple")))
    }

    @Test fun without_a_website_the_title_may_name_the_other_sites_brand() {
        val noSite = CombineMatchRule(row("s", "GitHub - ann@example.com"))
        assertTrue(noSite.matches(row("c", "Sign in", url = "https://github.com/login")))
        val withSite = CombineMatchRule(row("s", "Sign in", url = "https://github.com"))
        assertTrue(withSite.matches(row("c", "github")))
    }

    @Test fun two_websites_where_one_cannot_be_read_never_match() {
        val rule = CombineMatchRule(row("s", "GitHub", url = "https://github.com"))
        assertFalse(rule.matches(row("c", "GitHub", url = "exa mple")))
    }

    @Test fun a_look_alike_can_match_only_an_entry_without_a_website() {
        // Section 5.4 then makes the review ask about the look-alike website.
        val noSite = CombineMatchRule(row("s", "PayPal"))
        assertTrue(noSite.matches(row("c", "PayPal", url = "https://paypa1.com")))
    }

    @Test fun no_substring_or_empty_title_ever_matches() {
        val rule = CombineMatchRule(row("s", "GitHub"))
        assertFalse(rule.matches(row("c", "Git")))
        assertFalse(rule.matches(row("c", "GitHub Enterprise")))
        assertFalse(CombineMatchRule(row("s", " - ann")).matches(row("c", " - bob")))
        assertFalse(CombineMatchRule(row("s", "")).matches(row("c", "")))
    }

    @Test fun equal_usernames_come_first_then_the_most_recent() {
        val rule = CombineMatchRule(row("s", "GitHub", username = "ann@example.com", url = "https://github.com"))
        val newest = row("n", "GitHub", username = "bob", url = "https://github.com", updatedAt = 9)
        val sameUser = row("u", "GitHub", username = " ANN@example.com ", url = "https://github.com", updatedAt = 1)
        val middle = row("m", "GitHub", url = "https://github.com", updatedAt = 5)
        assertEquals(listOf("u", "n", "m"), listOf(newest, sameUser, middle).sortedWith(rule.order).map { it.id })
    }

    @Test fun the_anchor_host_is_its_readable_site() {
        assertEquals("github.com", CombineMatchRule(row("s", "GitHub", url = "https://www.github.com/x")).anchorHost)
        assertNull(CombineMatchRule(row("s", "GitHub")).anchorHost)
    }
}
