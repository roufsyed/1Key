package com.roufsyed.onekey.feature.auth.presentation

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.roufsyed.onekey.core.presentation.animation.UnlockOverlay
import com.roufsyed.onekey.core.presentation.animation.UnlockTransitionTimings
import com.roufsyed.onekey.core.presentation.util.BiometricPromptController
import com.roufsyed.onekey.core.presentation.viewmodel.AppViewModel
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.feature.auth.presentation.screen.LockScreen
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthViewModel
import com.roufsyed.onekey.feature.autofill.presentation.AutofillLockedSurface
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import com.roufsyed.onekey.testing.FakeUnlockSettings
import com.roufsyed.onekey.testing.FakeVault
import com.roufsyed.onekey.testing.newAppViewModel
import com.roufsyed.onekey.testing.newAuthViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The end of an unlock on the two screens that have one: the Lock screen, and the one that
 * autofill and passkeys share. After its animation, the screen hands over. That opens the app, or
 * tells a passkey request that the user was verified, so it must not happen for a vault that is
 * locked again by then. The screen, which slides away during the animation, has to come back then.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UnlockHandoverTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private val appScope = CoroutineScope(SupervisorJob() + main)
    private val vault = FakeVault()
    private val settings = FakeUnlockSettings()
    private var handovers = 0

    @Before fun setUp() = Dispatchers.setMain(main)

    @After fun tearDown() {
        appScope.cancel()
        Dispatchers.resetMain()
    }

    @Test fun an_unlock_hands_over_once_after_its_animation() = onEachUnlockScreen { activity, unlock ->
        val animation = UnlockTransitionTimings.LOGO_CELEBRATION_DELAY_MS + UnlockTransitionTimings.MORPH_EXPAND_DURATION_MS

        val frames = framesUntilHandover(activity, unlock)

        assertTrue("After $frames frames", frames * FRAME_MILLIS >= animation)
        activity.pass(2_000)
        assertEquals("Handovers", 1, handovers)
    }

    @Test fun an_unlock_does_not_hand_over_when_the_vault_locks_again_in_the_background() = onEachUnlockScreen { activity, unlock ->
        // From the last frame before the handover, where only a short wait is left that goes on in
        // the background, back to the start of the animation.
        for (frame in framesUntilHandover(activity, unlock) - 1 downTo 0 step 3) {
            startOver(activity)
            unlock()
            activity.pass(frame * FRAME_MILLIS)

            activity.leave()
            vault.open.value = false
            activity.pass(1_000)
            activity.comeBack()
            activity.pass(1_000)

            assertEquals("Handovers when left after $frame frames", 0, handovers)
        }

        framesUntilHandover(activity, unlock)
        assertEquals("Handovers of the next unlock", 1, handovers)
    }

    @Test fun the_screen_is_back_in_place_after_a_lock_during_the_animation() = onEachUnlockScreen { activity, unlock ->
        val inPlace = activity.boundsOf(KEY)
        val frames = framesUntilHandover(activity, unlock)
        startOver(activity)
        unlock()
        activity.pass((frames - 1) * FRAME_MILLIS)
        assertNotEquals("The key near the end of the animation", inPlace, activity.boundsOf(KEY))

        activity.leave()
        vault.open.value = false
        activity.pass(1_000)
        activity.comeBack()
        activity.pass(1_000)

        assertEquals("The key after the return", inPlace, activity.boundsOf(KEY))
    }

    // ── harness ──────────────────────────────────────────────────────────────

    private fun framesUntilHandover(activity: ComposedActivity, unlock: () -> Unit): Int {
        unlock()
        for (frame in 1..200) {
            activity.pass(FRAME_MILLIS)
            if (handovers > 0) return frame
        }
        throw AssertionError("No handover")
    }

    private fun startOver(activity: ComposedActivity) {
        vault.open.value = false
        activity.pass(1_000)
        handovers = 0
    }

    /** Runs [check] on each of the two screens, in an activity and with view models of its own. */
    private fun onEachUnlockScreen(check: (activity: ComposedActivity, unlock: () -> Unit) -> Unit) {
        val screens = mapOf<String, @Composable (AuthViewModel, AppViewModel) -> Unit>(
            "Lock screen" to { auth, app -> LockScreen(auth, app, onUnlocked = { handovers++ }) },
            "Autofill and passkeys" to { auth, app -> SharedUnlockScreen(auth, app) },
        )
        for ((name, screen) in screens) {
            vault.open.value = false
            handovers = 0
            val attempts = PreferenceDataStoreFactory.create(scope = appScope) {
                File(tempFolder.root, "$name.preferences_pb")
            }
            val auth = newAuthViewModel(vault, settings, attempts, appScope)
            val app = newAppViewModel(vault, settings)
            val activity = ComposedActivity(main) {
                screen(auth, app)
                UnlockOverlay(app)
            }
            try {
                // Biometric: that unlock runs on the test's own scheduler from start to end.
                check(activity) { auth.unlockWithBiometric() }
            } catch (e: AssertionError) {
                throw AssertionError("$name: ${e.message}", e)
            } finally {
                activity.close()
            }
        }
    }

    @Composable private fun SharedUnlockScreen(auth: AuthViewModel, app: AppViewModel) {
        val context = LocalContext.current
        AutofillLockedSurface(
            target = "example.com",
            headlineText = "Unlock 1Key",
            submitButtonLabel = "Unlock",
            authViewModel = auth,
            appViewModel = app,
            biometricController = remember { BiometricPromptController(context, AutoLockManager(vault, settings)) },
            onUnlocked = { handovers++ },
            onAbort = {},
        )
    }

    private companion object {
        /** The key at the top of both screens, by its content description. */
        const val KEY = "1Key app icon"
    }
}
