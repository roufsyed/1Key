package com.roufsyed.onekey.core.presentation.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [mayShowWhileLocked] for every [Screen] the app has, over every other one, with a finished sign-up and without. */
class MayShowWhileLockedTest {

    /** All of them, found by reflection, so that a new screen is covered without a change here. */
    private val routes: List<String> = Screen::class.java.declaredClasses
        .filter { Screen::class.java.isAssignableFrom(it) }
        .map { (it.getField("INSTANCE").get(null) as Screen).route }

    @Test fun the_search_for_screens_finds_them() {
        val known = listOf(Screen.Lock, Screen.Onboarding, Screen.SecretKeyImportScanner, Screen.Vault, Screen.Backup)
        assertTrue("$routes", routes.containsAll(known.map { it.route }))
    }

    @Test fun only_the_Lock_screen_and_an_unfinished_sign_up_show_while_locked_whatever_is_under_them() {
        for (finished in listOf(false, true)) {
            for (route in routes - Screen.SecretKeyImportScanner.route) {
                val expected = route == Screen.Lock.route || route == Screen.Onboarding.route && !finished
                for (previous in routes + null) {
                    assertEquals(
                        "$route over $previous, sign-up finished: $finished",
                        expected,
                        mayShowWhileLocked(route, previous, finished),
                    )
                }
            }
        }
    }

    @Test fun the_Secret_Key_scanner_shows_while_locked_only_when_an_unfinished_sign_up_opened_it() {
        for (finished in listOf(false, true)) {
            for (previous in routes + null) {
                assertEquals(
                    "Scanner over $previous, sign-up finished: $finished",
                    previous == Screen.Onboarding.route && !finished,
                    mayShowWhileLocked(Screen.SecretKeyImportScanner.route, previous, finished),
                )
            }
        }
    }

    @Test fun a_route_the_rule_does_not_know_needs_an_open_vault() {
        for (route in listOf("a_new_screen", "onboarding/new", "")) {
            assertFalse(route, mayShowWhileLocked(route, previousRoute = Screen.Onboarding.route, signUpFinished = false))
        }
    }

    @Test fun without_a_route_there_is_nothing_to_cover() {
        assertTrue(mayShowWhileLocked(route = null, previousRoute = null, signUpFinished = false))
    }
}
