package com.roufsyed.onekey.feature.auth.presentation

import android.app.Application
import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.AuthFailure.QuickUnlockUnavailable.Method
import com.roufsyed.onekey.core.presentation.animation.UnlockOverlay
import com.roufsyed.onekey.core.presentation.util.BiometricPromptController
import com.roufsyed.onekey.core.presentation.viewmodel.AppViewModel
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.feature.auth.presentation.screen.LockScreen
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The two unlock screens, the Lock screen and the one that autofill and passkeys share, after a
 * PIN or biometric unlock found that it cannot work right now
 * ([AuthViewModel.quickUnlockUnavailable]). Each then offers only the master password, with the
 * failure's text: no PIN pad (test 31 of the password-locked key plan), no "Use PIN instead", no
 * biometric button and no biometric prompt of its own. That lasts as long as the view model,
 * through a rotation and a return to the app, until a master-password unlock. View models that
 * Android makes anew, as after it closed the app, offer the PIN pad again.
 *
 * The test activity is no FragmentActivity, which a biometric prompt needs, so a prompt that a
 * screen asks for of its own crashes the content. That is how the tests see such a request.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class QuickUnlockUnavailableScreenTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private val appScope = CoroutineScope(SupervisorJob() + main)
    private val vault = FakeVault()
    private val settings = FakeUnlockSettings()
    private val opens: suspend () -> AppResult<Unit> = {
        vault.open.value = true
        AppResult.Success(Unit)
    }

    @Before fun setUp() = Dispatchers.setMain(main)

    @After fun tearDown() {
        appScope.cancel()
        Dispatchers.resetMain()
    }

    @Test fun a_pin_unlock_that_cannot_work_leaves_only_the_master_password() = onEachUnlockScreen { screen ->
        screen.assertQuickUnlockOffered()
        vault.answer = { cannotWork(Method.PIN) }

        screen.typePin()

        screen.assertOnlyTheMasterPassword(PIN_UNAVAILABLE_TEXT)
    }

    @Test fun a_biometric_unlock_that_cannot_work_leaves_only_the_master_password() = onEachUnlockScreen { screen ->
        // The master password is chosen already, so "Use PIN instead" is there to go.
        screen.click(FORGOT_PIN)
        assertTrue("Use PIN instead, with ${screen.texts()}", USE_PIN_INSTEAD in screen.texts())
        vault.answer = { cannotWork(Method.BIOMETRIC) }

        screen.unlockWithBiometric()

        screen.assertOnlyTheMasterPassword(BIOMETRIC_UNAVAILABLE_TEXT)

        // The master password brings back what the user chose before.
        screen.unlockWithMasterPasswordAndLockAgain()
        assertFalse("The PIN pad", screen.hasField(PIN_LABEL))
        assertTrue("Use PIN instead, with ${screen.texts()}", USE_PIN_INSTEAD in screen.texts())
        assertTrue("The biometric button, with ${screen.texts()}", USE_BIOMETRIC in screen.texts())
    }

    @Test fun only_the_master_password_stays_through_a_rotation_and_a_return_to_the_app() = onEachUnlockScreen { screen ->
        vault.answer = { cannotWork(Method.PIN) }
        screen.typePin()

        screen.activity.rotate()
        screen.assertOnlyTheMasterPassword(PIN_UNAVAILABLE_TEXT)

        screen.activity.leave()
        screen.activity.pass(1_000)
        screen.activity.comeBack()
        screen.activity.pass(1_000)
        screen.assertOnlyTheMasterPassword(PIN_UNAVAILABLE_TEXT)
    }

    @Test fun no_biometric_prompt_of_its_own_while_quick_unlock_cannot_work() = onEachUnlockScreen { screen ->
        vault.answer = { cannotWork(Method.PIN) }
        screen.typePin()
        // The prompt of its own also waits for no error to show.
        screen.auth.clearError()

        assertFalse("A biometric prompt of its own", screen.asksForABiometricPromptOfItsOwn())

        // Nor after a return to the app, which lets the screen ask once more.
        screen.activity.leave()
        screen.activity.pass(1_000)
        screen.activity.comeBack()
        assertFalse("A biometric prompt of its own after a return", screen.asksForABiometricPromptOfItsOwn())
    }

    @Test fun no_biometric_prompt_of_its_own_after_a_biometric_unlock_that_cannot_work() = onEachUnlockScreen { screen ->
        vault.answer = { cannotWork(Method.BIOMETRIC) }
        screen.unlockWithBiometric()
        screen.auth.clearError()

        assertFalse("A biometric prompt of its own", screen.asksForABiometricPromptOfItsOwn())
    }

    @Test fun a_biometric_prompt_of_its_own_while_quick_unlock_works() = onEachUnlockScreen { screen ->
        assertTrue("A biometric prompt of its own", screen.asksForABiometricPromptOfItsOwn())
    }

    @Test fun a_master_password_unlock_brings_the_pin_pad_back() = onEachUnlockScreen { screen ->
        vault.answer = { cannotWork(Method.PIN) }
        screen.typePin()

        screen.unlockWithMasterPasswordAndLockAgain()

        screen.assertQuickUnlockOffered()
    }

    @Test fun new_view_models_after_android_closed_the_app_offer_the_pin_pad_again() = onEachUnlockScreen { screen ->
        vault.answer = { cannotWork(Method.PIN) }
        screen.typePin()

        screen.activity.leave()
        screen.open(saved = screen.activity.saveAndClose())

        screen.assertQuickUnlockOffered()
    }

    // -- Harness ----------------------------------------------------------------------

    /** Runs [check] on each of the two screens, in an activity and with view models of its own. */
    private fun onEachUnlockScreen(check: (UnlockScreen) -> Unit) {
        val screens = listOf(
            UnlockScreen("Lock screen", isLockScreen = true) { auth, app -> LockScreen(auth, app, onUnlocked = {}) },
            UnlockScreen("Autofill and passkeys", isLockScreen = false) { auth, app -> SharedUnlockScreen(auth, app) },
        )
        for (screen in screens) {
            vault.open.value = false
            vault.answer = opens
            screen.open()
            try {
                check(screen)
            } catch (e: AssertionError) {
                throw AssertionError("${screen.name}: ${e.message}", e)
            } finally {
                screen.activity.close()
            }
        }
    }

    /** One of the two screens, with what a test does on it and sees there. */
    private inner class UnlockScreen(
        val name: String,
        private val isLockScreen: Boolean,
        private val content: @Composable (AuthViewModel, AppViewModel) -> Unit,
    ) {
        private val attempts = PreferenceDataStoreFactory.create(scope = appScope) {
            File(tempFolder.root, "$name.preferences_pb")
        }
        lateinit var auth: AuthViewModel
        lateinit var activity: ComposedActivity

        /**
         * Shows the screen with new view models, as Android makes them for a new screen. [saved]
         * is what Android kept of an activity that it closed.
         */
        fun open(saved: Bundle? = null) {
            val auth = newAuthViewModel(vault, settings, attempts, appScope)
            val app = newAppViewModel(vault, settings)
            this.auth = auth
            activity = ComposedActivity(main, saved) {
                content(auth, app)
                UnlockOverlay(app)
            }
        }

        /** The PIN pad and the biometric button: what the screen offers while quick unlock works. */
        fun assertQuickUnlockOffered() {
            assertTrue("The PIN pad, with ${texts()}", hasField(PIN_LABEL))
            assertFalse("The master password field", hasField(PASSWORD_LABEL))
            assertTrue("The biometric button, with ${texts()}", USE_BIOMETRIC in texts())
            if (isLockScreen) assertTrue("The PIN subtitle, with ${texts()}", PIN_SUBTITLE in texts())
        }

        /** Only the master password, with [text]. */
        fun assertOnlyTheMasterPassword(text: String) {
            assertTrue("Quick unlock must be unavailable", auth.quickUnlockUnavailable.value)
            assertTrue("The text $text, with ${texts()}", text in texts())
            assertTrue("The master password field, with ${texts()}", hasField(PASSWORD_LABEL))
            assertFalse("The PIN pad", hasField(PIN_LABEL))
            assertFalse("Forgot PIN?", FORGOT_PIN in texts())
            assertFalse("Use PIN instead", USE_PIN_INSTEAD in texts())
            assertFalse("The biometric button", USE_BIOMETRIC in texts())
            if (isLockScreen) assertTrue("The master password subtitle, with ${texts()}", PASSWORD_SUBTITLE in texts())
        }

        /** Types the PIN into the PIN pad, which sends it at the sixth digit, and waits for the answer. */
        fun typePin() {
            val field = activity.semantics().lastOrNull { SemanticsActions.SetText in it.config && PIN_LABEL in it.texts() }
                ?: throw AssertionError("No PIN pad, with ${texts()}")
            field.config[SemanticsActions.SetText].action!!(AnnotatedString(PIN))
            await("the answer to the PIN") { auth.state.value is AuthUiState.Error }
        }

        /** A biometric unlock, as the screen starts it after the prompt matched. */
        fun unlockWithBiometric() {
            auth.unlockWithBiometric()
            await("the answer to the biometric unlock") { auth.state.value is AuthUiState.Error }
        }

        /** A master-password unlock that works, and a lock before the screen hands over. */
        fun unlockWithMasterPasswordAndLockAgain() {
            vault.answer = opens
            auth.unlockWithPassword(MASTER_PASSWORD.toCharArray())
            await("the unlock") { auth.state.value == AuthUiState.Unlocked }
            vault.open.value = false
            await("the lock") { auth.state.value == AuthUiState.Idle }
        }

        fun click(text: String) {
            val button = activity.semantics().lastOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
                ?: throw AssertionError("No $text, with ${texts()}")
            button.config[SemanticsActions.OnClick].action!!()
            activity.pass(1_000)
        }

        /**
         * Gives the window focus, which the screen's own biometric prompt waits for, and lets a
         * second pass. True when the screen asked for a prompt of its own meanwhile.
         */
        fun asksForABiometricPromptOfItsOwn(): Boolean {
            activity.focus()
            try {
                activity.pass(1_000)
            } catch (e: AssertionError) {
                val cause = e.cause
                if (cause is IllegalArgumentException && cause.message.orEmpty().startsWith(NO_FRAGMENT_ACTIVITY)) return true
                throw e
            }
            return false
        }

        fun hasField(label: String): Boolean =
            activity.semantics().any { SemanticsActions.SetText in it.config && label in it.texts() }

        fun texts(): List<String> = activity.semantics().flatMap { it.texts() }

        private fun SemanticsNode.texts(): List<String> =
            config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

        /** Lets frames pass until [condition] holds, also for work that runs on another thread, then a second. */
        private fun await(what: String, condition: () -> Boolean) {
            val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!condition()) {
                if (System.nanoTime() > giveUp) throw AssertionError("Timed out waiting for $what, with ${texts()}")
                Thread.sleep(1)
                activity.pass(FRAME_MILLIS)
            }
            activity.pass(1_000)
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
            onUnlocked = {},
            onAbort = {},
        )
    }

    /** A failure as the repository gives it: with the failure's own text. */
    private fun cannotWork(method: Method): AppResult<Unit> {
        val failure = AuthFailure.QuickUnlockUnavailable(method)
        return AppResult.Error(failure, failure.message)
    }

    private companion object {
        const val PIN = "123456"
        const val MASTER_PASSWORD = "master password"
        const val PIN_LABEL = "PIN"
        const val PASSWORD_LABEL = "Master Password"
        const val FORGOT_PIN = "Forgot PIN? Use master password"
        const val USE_PIN_INSTEAD = "Use PIN instead"
        const val USE_BIOMETRIC = "Use biometric"
        const val PIN_SUBTITLE = "Enter your PIN to open the vault."
        const val PASSWORD_SUBTITLE = "Type your master password to open the vault."
        const val PIN_UNAVAILABLE_TEXT = "PIN unlock is not available right now. Use your master password."
        const val BIOMETRIC_UNAVAILABLE_TEXT = "Biometric unlock is not available right now. Use your master password."

        /** How showBiometricPrompt refuses a host that is no FragmentActivity. */
        const val NO_FRAGMENT_ACTIVITY = "showBiometricPrompt requires a FragmentActivity host"
    }
}
