package com.roufsyed.onekey.core.presentation.navigation

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.NavOptionsBuilder
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [LockScreenRedirect] and [LockScreenBackHandler] in a small NavHost of plain texts, without
 * Hilt, a vault or any app data. LockScreenRedirectTest, on the JVM, covers the orders in which
 * a lock, an unlock and a new screen can come. This class covers what needs a composition: a
 * restored back stack, the way into the background and back, the Back button, and a tap on a
 * screen that fades out.
 *
 * Instrumented tests are compile-only in CI; run on a device by hand.
 */
@RunWith(AndroidJUnit4::class)
class LockScreenRedirectInstrumentedTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val restoration = StateRestorationTester(composeRule)

    private var vaultOpen = MutableStateFlow(true)

    /** A vault exists in every test here. */
    private val vaultExists = MutableStateFlow(true)

    /** The state of the sign-up on the onboarding screen. */
    private var signUp = MutableStateFlow<AuthUiState>(AuthUiState.Idle)

    /** "Pick up where you left off". */
    private var keepBackStack = false
    private val pinSaved = MutableStateFlow(false)
    private var timesLeft = 0
    private lateinit var navController: NavHostController

    @Composable
    private fun App(startDestination: String) {
        val controller = rememberNavController()
        SideEffect { navController = controller }
        LockScreenRedirect(
            controller,
            vaultOpen,
            vaultExists,
            signUpState = { signUp },
            keepBackStack = { keepBackStack },
        )
        NavHost(controller, startDestination) {
            for (route in listOf(ONBOARDING, VAULT, SETTINGS, BACKUP, SCANNER)) {
                composable(route) { Text(route) }
            }
            composable(LOCK) {
                LockScreenBackHandler(controller, leaveApp = { timesLeft++ })
                Text(LOCK)
            }
            // Closes when its work is done or on a tap, as the real screen for a new PIN does.
            composable(SETUP_PIN) { entry ->
                val saved by pinSaved.collectAsStateWithLifecycle()
                LaunchedEffect(saved) { if (saved) controller.popIfOnTop(entry) }
                Column {
                    Button(onClick = { controller.popIfOnTop(entry) }) { Text(CLOSE) }
                    Text(SETUP_PIN)
                }
            }
        }
    }

    // ── a lock on a screen ───────────────────────────────────────────────────

    @Test
    fun a_lock_shows_the_Lock_screen_with_nothing_under_it() {
        launch(VAULT, SETTINGS)
        assertOnTop(SETTINGS, under = VAULT)

        vaultOpen.value = false

        assertOnTop(LOCK, under = null)
        composeRule.onNodeWithText(SETTINGS).assertDoesNotExist()
    }

    @Test
    fun a_lock_shows_the_Lock_screen_over_the_last_screen_with_pick_up_where_you_left_off() {
        keepBackStack = true
        launch(VAULT, SETTINGS)

        vaultOpen.value = false

        assertOnTop(LOCK, under = SETTINGS)
        composeRule.onNodeWithText(SETTINGS).assertDoesNotExist()
    }

    @Test
    fun a_lock_in_the_background_leaves_the_screens_alone_until_the_return() {
        launch(VAULT, SETTINGS)

        inBackground {
            vaultOpen.value = false
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.runOnUiThread { assertEquals("On top in the background", SETTINGS, routeOnTop()) }
        }

        assertOnTop(LOCK, under = null)
    }

    // ── a restored back stack ────────────────────────────────────────────────

    @Test
    fun a_restored_screen_is_covered_when_the_vault_is_locked() {
        launch(VAULT, SETTINGS)

        restoreInNewProcess(vaultOpen = false)

        assertOnTop(LOCK, under = null)
    }

    @Test
    fun a_restored_screen_is_covered_and_kept_with_pick_up_where_you_left_off() {
        keepBackStack = true
        launch(VAULT, SETTINGS)

        restoreInNewProcess(vaultOpen = false)

        assertOnTop(LOCK, under = SETTINGS)
    }

    @Test
    fun a_restored_screen_stays_when_the_vault_is_open() {
        launch(VAULT, SETTINGS)

        restoreInNewProcess(vaultOpen = true)

        assertOnTop(SETTINGS, under = VAULT)
    }

    // ── a new screen while the vault is locked ───────────────────────────────

    @Test
    fun the_end_of_onboarding_goes_to_the_Lock_screen_when_the_new_vault_is_locked() {
        vaultOpen.value = false
        launch(ONBOARDING)
        assertOnTop(ONBOARDING, under = null)

        go(VAULT) { popUpTo(ONBOARDING) { inclusive = true } }

        assertOnTop(LOCK, under = null)
    }

    @Test
    fun the_scanner_from_onboarding_stays_without_an_open_vault() {
        vaultOpen.value = false
        launch(ONBOARDING)

        go(SCANNER)

        assertOnTop(SCANNER, under = ONBOARDING)
    }

    @Test
    fun the_scanner_from_Backup_is_covered_by_a_lock() {
        keepBackStack = true
        launch(VAULT, BACKUP, SCANNER)
        assertOnTop(SCANNER, under = BACKUP)

        vaultOpen.value = false

        assertOnTop(LOCK, under = SCANNER)
    }

    @Test
    fun a_screen_that_comes_up_over_the_Lock_screen_goes_again() {
        keepBackStack = true
        launch(VAULT, SETTINGS)
        vaultOpen.value = false
        assertOnTop(LOCK, under = SETTINGS)

        go(BACKUP)

        assertOnTop(LOCK, under = SETTINGS)
    }

    // ── a sign-up ────────────────────────────────────────────────────────────

    @Test
    fun a_lock_covers_a_finished_sign_up_and_the_unlock_returns_to_it() {
        launch(ONBOARDING)
        signUp.value = AuthUiState.SetupComplete
        assertOnTop(ONBOARDING, under = null)

        for (keep in listOf(false, true)) {
            keepBackStack = keep
            vaultOpen.value = false
            assertOnTop(LOCK, under = ONBOARDING)

            unlock()
            assertOnTop(ONBOARDING, under = null)
        }
    }

    @Test
    fun a_sign_up_that_finishes_in_the_background_is_covered_on_the_return() {
        vaultOpen.value = false
        launch(ONBOARDING)
        signUp.value = AuthUiState.Loading

        inBackground {
            // The new vault opens, auto-lock locks it at once, and only then the sign-up is done.
            vaultOpen.value = true
            vaultOpen.value = false
            signUp.value = AuthUiState.SetupComplete
        }

        assertOnTop(LOCK, under = ONBOARDING)
    }

    @Test
    fun a_sign_up_that_is_not_finished_is_left_alone() {
        vaultOpen.value = false
        launch(ONBOARDING)

        for (state in listOf(AuthUiState.Loading, AuthUiState.Error("Restore failed"))) {
            signUp.value = state
            inBackground {
                vaultOpen.value = true
                vaultOpen.value = false
            }
            assertOnTop(ONBOARDING, under = null)
        }
    }

    @Test
    fun a_restored_sign_up_is_covered_once_it_turns_out_to_be_finished() {
        launch(ONBOARDING)
        signUp.value = AuthUiState.SetupComplete

        restoreInNewProcess(vaultOpen = false)
        assertOnTop(ONBOARDING, under = null)
        signUp.value = AuthUiState.SetupComplete
        assertOnTop(LOCK, under = ONBOARDING)

        unlock()
        assertOnTop(ONBOARDING, under = null)
    }

    // ── Back on the Lock screen ──────────────────────────────────────────────

    @Test
    fun back_leaves_the_app_instead_of_uncovering_the_screen_under_the_Lock_screen() {
        keepBackStack = true
        launch(VAULT, SETTINGS)
        vaultOpen.value = false
        assertOnTop(LOCK, under = SETTINGS)

        pressBack()
        assertEquals("Times the app was left", 1, timesLeft)
        assertOnTop(LOCK, under = SETTINGS)

        // On the way back from the background, every Back callback registers again.
        inBackground {}
        pressBack()
        assertEquals("Times the app was left", 2, timesLeft)
        assertOnTop(LOCK, under = SETTINGS)
    }

    @Test
    fun back_leaves_the_app_instead_of_uncovering_a_finished_sign_up() {
        launch(ONBOARDING)
        signUp.value = AuthUiState.SetupComplete
        vaultOpen.value = false
        assertOnTop(LOCK, under = ONBOARDING)

        pressBack()

        assertEquals("Times the app was left", 1, timesLeft)
        assertOnTop(LOCK, under = ONBOARDING)
    }

    @Test
    fun back_is_left_to_the_system_with_nothing_under_the_Lock_screen() {
        launch(VAULT, SETTINGS)
        vaultOpen.value = false
        assertOnTop(LOCK, under = null)

        composeRule.runOnIdle {
            assertFalse(composeRule.activity.onBackPressedDispatcher.hasEnabledCallbacks())
        }
    }

    // ── work that ends under the Lock screen ─────────────────────────────────

    @Test
    fun work_that_ends_in_the_background_after_a_lock_leaves_the_Lock_screen_up() {
        launch(VAULT, SETTINGS, SETUP_PIN)

        inBackground {
            vaultOpen.value = false
            pinSaved.value = true
        }

        assertOnTop(LOCK, under = null)
    }

    @Test
    fun a_screen_whose_work_ended_under_the_Lock_screen_goes_after_the_unlock() {
        keepBackStack = true
        launch(VAULT, SETTINGS, SETUP_PIN)
        inBackground {
            vaultOpen.value = false
            pinSaved.value = true
        }
        assertOnTop(LOCK, under = SETUP_PIN)

        unlock()

        assertOnTop(SETTINGS, under = VAULT)
    }

    // ── a tap that ends after a lock ─────────────────────────────────────────

    @Test
    fun a_finger_lifted_from_a_button_while_its_screen_fades_out_leaves_the_Lock_screen_up() {
        launch(VAULT, SETUP_PIN)
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithText(CLOSE).performTouchInput { down(center) }
        composeRule.mainClock.advanceTimeByFrame()

        vaultOpen.value = false
        composeRule.mainClock.advanceTimeBy(100)
        composeRule.runOnUiThread { assertEquals("On top during the fade", LOCK, routeOnTop()) }
        composeRule.onNodeWithText(CLOSE).performTouchInput { up() }
        composeRule.mainClock.autoAdvance = true

        assertOnTop(LOCK, under = null)
    }

    // ── harness ──────────────────────────────────────────────────────────────

    private var startDestination = VAULT

    private fun launch(start: String, vararg others: String) {
        startDestination = start
        restoration.setContent { App(startDestination) }
        others.forEach { go(it) }
    }

    /**
     * Android closed the app and restores it: the vault and the sign-up are new ones, and
     * MainActivity starts at the Lock screen, which the restored back stack overrides.
     */
    private fun restoreInNewProcess(vaultOpen: Boolean) {
        this.vaultOpen = MutableStateFlow(vaultOpen)
        signUp = MutableStateFlow(AuthUiState.Idle)
        startDestination = LOCK
        restoration.emulateSavedInstanceStateRestore()
    }

    private fun inBackground(whileThere: () -> Unit) {
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        whileThere()
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }

    private fun go(route: String, options: NavOptionsBuilder.() -> Unit = {}) {
        composeRule.runOnUiThread { navController.navigate(route, options) }
        composeRule.waitForIdle()
    }

    /** What the Lock screen does after its unlock animation. */
    private fun unlock() {
        vaultOpen.value = true
        composeRule.runOnUiThread { navController.leaveLockScreen(keepBackStack) }
    }

    private fun pressBack() =
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }

    private fun assertOnTop(route: String, under: String?) {
        composeRule.onNodeWithText(route).assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals("On top", route, routeOnTop())
            assertEquals("Under $route", under, navController.previousBackStackEntry?.destination?.route)
        }
    }

    private fun routeOnTop() = navController.currentBackStackEntry?.destination?.route

    private companion object {
        val LOCK = Screen.Lock.route
        val ONBOARDING = Screen.Onboarding.route
        val VAULT = Screen.Vault.route
        val SETTINGS = Screen.Settings.route
        val BACKUP = Screen.Backup.route
        val SCANNER = Screen.SecretKeyImportScanner.route
        val SETUP_PIN = Screen.SetupPin.route
        const val CLOSE = "Close"
    }
}
