package com.roufsyed.onekey.core.presentation.navigation

import android.app.Application
import android.os.Bundle
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.DialogNavigator
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
import com.roufsyed.onekey.testing.ComposedActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [LockScreenRedirect] and [LockScreenBackHandler] in a NavHost of plain texts. NavHost has a Back
 * handler of its own, which closes the screen on top, so only a test with a NavHost can tell that
 * Back does not uncover the screen under the Lock screen. LockScreenRedirectTest covers the orders
 * in which a lock, an unlock and a new screen can come. LockScreenRedirectInstrumentedTest covers
 * more of this on a device, but it is run by hand. OnboardingScreenTest covers the real sign-up.
 * Also [openSecretKeyScanner], which has to leave the scanner on top as NavHost first showed it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LockScreenRedirectCompositionTest {

    private val main = StandardTestDispatcher()
    private val vaultOpen = MutableStateFlow(true)
    private val signUp = MutableStateFlow<AuthUiState>(AuthUiState.Idle)

    /** "Pick up where you left off". */
    private var keepBackStack = false
    private var timesLeft = 0
    private lateinit var nav: NavHostController
    private lateinit var activity: ComposedActivity

    /** The owner that each scanner was first shown with. The real scanner binds its camera to it. */
    private val scannerOwners = mutableListOf<LifecycleOwner>()

    @Before fun setUp() = Dispatchers.setMain(main)

    @After fun tearDown() {
        activity.close()
        Dispatchers.resetMain()
    }

    @Test fun a_lock_in_the_background_shows_the_Lock_screen_on_the_return() {
        show(VAULT, SETTINGS)

        activity.leave()
        vaultOpen.value = false
        activity.pass(1_000)
        assertEquals("In the background", listOf(VAULT, SETTINGS), routes())

        activity.comeBack()
        activity.pass(1_000)
        assertEquals("After the return", listOf(LOCK), routes())
    }

    @Test fun a_sign_up_that_finishes_in_the_background_is_covered_on_the_return() {
        vaultOpen.value = false
        show(ONBOARDING)
        signUp.value = AuthUiState.Loading

        activity.leave()
        // The new vault opens, auto-lock locks it at once, and only then the sign-up is done.
        vaultOpen.value = true
        activity.pass(1_000)
        vaultOpen.value = false
        activity.pass(1_000)
        signUp.value = AuthUiState.SetupComplete
        activity.pass(1_000)
        assertEquals("In the background", listOf(ONBOARDING), routes())

        activity.comeBack()
        activity.pass(1_000)
        assertEquals("After the return", listOf(ONBOARDING, LOCK), routes())

        assertTrue("Back is handled", activity.pressBack())
        activity.pass(1_000)
        assertEquals("Times the app was left", 1, timesLeft)
        assertEquals("After Back", listOf(ONBOARDING, LOCK), routes())
    }

    @Test fun a_restored_screen_is_covered_when_the_vault_is_locked() {
        keepBackStack = true
        show(VAULT, SETTINGS)
        val saved = nav.saveState()
        activity.close()

        // Android closed the app. The new process starts at the Lock screen, but the restored back stack wins.
        vaultOpen.value = false
        show(LOCK, restored = saved)

        assertEquals(listOf(VAULT, SETTINGS, LOCK), routes())
    }

    @Test fun back_leaves_the_app_instead_of_uncovering_the_screen_under_the_Lock_screen() {
        keepBackStack = true
        show(VAULT, SETTINGS)
        vaultOpen.value = false
        activity.pass(1_000)

        assertTrue("Back is handled", activity.pressBack())
        activity.pass(1_000)
        assertEquals("Times the app was left", 1, timesLeft)
        assertEquals(listOf(VAULT, SETTINGS, LOCK), routes())

        // On the return from the background every Back handler registers again, and the last one wins.
        activity.leave()
        activity.comeBack()
        activity.pressBack()
        activity.pass(1_000)
        assertEquals("Times the app was left", 2, timesLeft)
        assertEquals(listOf(VAULT, SETTINGS, LOCK), routes())
    }

    @Test fun back_is_left_to_the_system_with_nothing_under_the_Lock_screen() {
        show(VAULT, SETTINGS)
        vaultOpen.value = false
        activity.pass(1_000)
        assertEquals(listOf(LOCK), routes())

        assertFalse("Back is handled", activity.pressBack())
    }

    /**
     * A second request leaves the scanner on top as it was first shown: the owner that its camera is
     * bound to follows the app and ends with the scanner. Here before any vault exists, as in a restore.
     */
    @Test fun the_scanner_asked_for_again_stays_as_it_was_first_shown() {
        vaultOpen.value = false
        show(ONBOARDING)
        val signUp = nav.currentBackStackEntry!!
        nav.openSecretKeyScanner(signUp)
        activity.pass(1_000)

        nav.openSecretKeyScanner(signUp)
        activity.pass(1_000)
        assertEquals(listOf(ONBOARDING, SCANNER), routes())
        assertEquals("Scanners shown", 1, scannerOwners.size)
        val owner = scannerOwners.single()

        activity.leave()
        assertEquals("In the background", Lifecycle.State.CREATED, owner.lifecycle.currentState)
        activity.comeBack()
        activity.pass(1_000)
        assertTrue("Back is handled", activity.pressBack())
        activity.pass(1_000)
        assertEquals("After Back", listOf(ONBOARDING), routes())
        assertEquals("After Back", Lifecycle.State.DESTROYED, owner.lifecycle.currentState)
    }

    // ── harness ──────────────────────────────────────────────────────────────

    /** Shows [start] and [others], or the screens in [restored], and lets the last one come up. */
    private fun show(start: String, vararg others: String, restored: Bundle? = null) {
        nav = NavHostController(RuntimeEnvironment.getApplication()).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            navigatorProvider.addNavigator(DialogNavigator())
            restored?.let { restoreState(it) }
        }
        activity = ComposedActivity(main) {
            LockScreenRedirect(nav, vaultOpen, signUpState = { signUp }, keepBackStack = { keepBackStack })
            NavHost(nav, startDestination = start) {
                for (route in listOf(ONBOARDING, VAULT, SETTINGS)) composable(route) { Text(route) }
                composable(LOCK) {
                    LockScreenBackHandler(nav, leaveApp = { timesLeft++ })
                    Text(LOCK)
                }
                composable(SCANNER) {
                    val owner = LocalLifecycleOwner.current
                    remember { scannerOwners += owner }
                    Text(SCANNER)
                }
            }
        }
        others.forEach { nav.navigate(it) }
        activity.pass(1_000)
    }

    private fun routes(): List<String> = nav.currentBackStack.value.mapNotNull { it.destination.route }

    private companion object {
        val LOCK = Screen.Lock.route
        val ONBOARDING = Screen.Onboarding.route
        val VAULT = Screen.Vault.route
        val SETTINGS = Screen.Settings.route
        val SCANNER = Screen.SecretKeyImportScanner.route
    }
}
