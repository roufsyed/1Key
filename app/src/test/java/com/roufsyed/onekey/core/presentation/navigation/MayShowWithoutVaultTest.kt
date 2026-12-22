package com.roufsyed.onekey.core.presentation.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [mayShowWithoutVault] for every [Screen] the app has, over every other one. */
class MayShowWithoutVaultTest {

    /** All of them, found by reflection, so that a new screen is covered without a change here. */
    private val routes: List<String> = Screen::class.java.declaredClasses
        .filter { Screen::class.java.isAssignableFrom(it) }
        .map { (it.getField("INSTANCE").get(null) as Screen).route }

    @Test fun the_search_for_screens_finds_them() {
        val known = listOf(Screen.Lock, Screen.Onboarding, Screen.SecretKeyImportScanner, Screen.Vault, Screen.Settings)
        assertTrue("$routes", routes.containsAll(known.map { it.route }))
    }

    @Test fun only_the_sign_up_shows_without_a_vault_whatever_is_under_it() {
        for (route in routes - Screen.SecretKeyImportScanner.route) {
            for (previous in routes + null) {
                val expected = route == Screen.Onboarding.route
                assertEquals("$route over $previous", expected, mayShowWithoutVault(route, previous))
            }
        }
    }

    @Test fun the_Lock_screen_never_shows_without_a_vault() {
        for (previous in routes + null) {
            assertFalse("Over $previous", mayShowWithoutVault(Screen.Lock.route, previous))
        }
    }

    @Test fun the_Secret_Key_scanner_shows_without_a_vault_only_over_the_sign_up() {
        for (previous in routes + null) {
            assertEquals(
                "Scanner over $previous",
                previous == Screen.Onboarding.route,
                mayShowWithoutVault(Screen.SecretKeyImportScanner.route, previous),
            )
        }
    }

    @Test fun a_route_the_rule_does_not_know_needs_a_vault() {
        for (route in listOf("a_new_screen", "onboarding/new", "")) {
            assertFalse(route, mayShowWithoutVault(route, previousRoute = Screen.Onboarding.route))
        }
    }

    @Test fun without_a_route_there_is_nothing_to_replace() {
        assertTrue(mayShowWithoutVault(route = null, previousRoute = null))
    }
}
