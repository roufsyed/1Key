package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.model.Credential
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The website binding rule (plan section 5.4), with the plan's worked cases. */
class PasswordWebsiteBindingTest {

    private fun entry(password: String, url: String) = Credential(
        id = "x",
        title = "GitHub",
        username = "ann@example.com",
        password = password,
        url = url,
        notes = "",
        otpParams = null,
        tags = emptyList(),
        customFields = emptyList(),
        createdAt = 1L,
        updatedAt = 1L,
    )

    @Test
    fun no_password_binds_nothing() {
        assertFalse(newlyBindsPassword("", "https://github.com", listOf(entry("", ""))))
    }

    @Test
    fun no_readable_website_binds_nothing() {
        assertFalse(newlyBindsPassword("pw", "", listOf(entry("pw", ""))))
        assertFalse(newlyBindsPassword("pw", "   ", listOf(entry("pw", ""))))
    }

    @Test
    fun a_pair_an_entry_already_held_is_not_new_even_written_differently() {
        assertFalse(newlyBindsPassword("pw", "github.com", listOf(entry("pw", "https://www.github.com/login"))))
    }

    @Test
    fun password_entry_with_a_website_plus_a_2fa_entry_without_one_binds_nothing() {
        // Worked case (1).
        val inputs = listOf(entry("pw", "https://github.com"), entry("", ""))
        assertFalse(newlyBindsPassword("pw", "https://github.com", inputs))
    }

    @Test
    fun password_without_a_website_plus_a_passkey_entry_with_one_is_new() {
        // Worked case (2).
        val inputs = listOf(entry("pw", ""), entry("", "https://github.com"))
        assertTrue(newlyBindsPassword("pw", "https://github.com", inputs))
    }

    @Test
    fun a_look_alike_website_is_never_bound_silently() {
        // Worked case (3).
        val inputs = listOf(entry("pw", ""), entry("", "https://paypa1.com"))
        assertTrue(newlyBindsPassword("pw", "https://paypa1.com", inputs))
    }

    @Test
    fun an_app_address_and_a_website_with_the_same_name_are_different_sites() {
        val inputs = listOf(entry("pw", "androidapp://com.example.app"), entry("", "https://com.example.app"))
        assertTrue(newlyBindsPassword("pw", "https://com.example.app", inputs))
        assertFalse(newlyBindsPassword("pw", "ANDROIDAPP://com.example.app", inputs))
    }

    @Test
    fun an_unreadable_address_has_no_site() {
        val inputs = listOf(entry("pw", ""))
        assertFalse(newlyBindsPassword("pw", "https://exa mple.com", inputs))
        assertFalse(newlyBindsPassword("pw", "https://bücher.de", inputs))
    }

    @Test
    fun a_password_kept_for_one_website_is_new_on_another() {
        val inputs = listOf(entry("pw", "https://github.com"), entry("", "https://gitlab.com"))
        assertTrue(newlyBindsPassword("pw", "https://gitlab.com", inputs))
    }
}
