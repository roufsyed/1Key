package com.roufsyed.onekey.feature.auth.presentation

import android.app.Application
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
import com.roufsyed.onekey.feature.auth.presentation.screen.LockScreen
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthViewModel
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
import org.junit.Assert.assertThrows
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
 * The Lock screen while it asks for one master-password unlock to finish the security update
 * ([AuthViewModel.showSecurityUpdatePrompt], D15-A of the password-locked key plan): it shows the
 * prompt's text above the unlock controls and leaves them as they are, the PIN pad, "Forgot PIN?
 * Use master password", "Use PIN instead", the biometric button and the biometric prompt of its own
 * among them. A PIN still opens the vault, and the biometric button still starts a biometric
 * prompt. When only the master password is offered, the prompt stays above it. Once the vault has
 * its password copy, the prompt is gone.
 *
 * The vault has a PIN, biometric unlock is on and the periodic master-password check is off, as in
 * [QuickUnlockUnavailableScreenTest]. The test activity is no FragmentActivity, which a biometric
 * prompt needs, so a prompt that the screen asks for of its own crashes the content, and a tap on
 * the biometric button throws at once. That is how the tests see such a request.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SecurityUpdatePromptScreenTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private val appScope = CoroutineScope(SupervisorJob() + main)
    private val vault = FakeVault()
    private val settings = FakeUnlockSettings()
    private lateinit var auth: AuthViewModel
    private lateinit var activity: ComposedActivity

    @Before fun setUp() = Dispatchers.setMain(main)

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        appScope.cancel()
        Dispatchers.resetMain()
    }

    @Test fun the_prompt_shows_above_the_pin_pad_and_leaves_the_pin_and_biometric_unlocks_as_they_are() {
        vault.passwordCopyNeeded.value = true

        open()

        assertTrue("The prompt, with ${texts()}", PROMPT in texts())
        assertTrue("The PIN pad, with ${texts()}", hasField(PIN_LABEL))
        assertTrue("Forgot PIN?, with ${texts()}", FORGOT_PIN in texts())
        assertFalse("The master password field", hasField(PASSWORD_LABEL))
        assertTrue("The biometric button, with ${texts()}", USE_BIOMETRIC in texts())
        assertTrue("The PIN subtitle, with ${texts()}", PIN_SUBTITLE in texts())
        assertTrue(
            "The prompt above the PIN pad",
            textNode(PROMPT).boundsInRoot.bottom <= field(PIN_LABEL).boundsInRoot.top,
        )
    }

    @Test fun the_screen_still_asks_for_a_biometric_prompt_of_its_own_beside_the_prompt() {
        vault.passwordCopyNeeded.value = true
        open()
        assertTrue("The prompt, with ${texts()}", PROMPT in texts())

        assertTrue("A biometric prompt of its own", asksForABiometricPromptOfItsOwn())
    }

    @Test fun a_pin_still_opens_the_vault_beside_the_prompt() {
        vault.passwordCopyNeeded.value = true
        open()
        assertTrue("The prompt, with ${texts()}", PROMPT in texts())

        typePin()
        await("the unlock") { auth.state.value == AuthUiState.Unlocked }

        assertTrue("The vault must be open", vault.open.value)
    }

    @Test fun the_biometric_button_still_starts_a_biometric_prompt_beside_the_prompt() {
        vault.passwordCopyNeeded.value = true
        open()
        assertTrue("The prompt, with ${texts()}", PROMPT in texts())

        val refused = assertThrows(IllegalArgumentException::class.java) { click(USE_BIOMETRIC) }

        assertTrue(
            "The refusal of a biometric prompt, with ${refused.message}",
            refused.message.orEmpty().startsWith(NO_FRAGMENT_ACTIVITY),
        )
    }

    @Test fun the_prompt_stays_above_the_master_password_when_a_pin_unlock_cannot_work() {
        vault.passwordCopyNeeded.value = true
        open()
        vault.answer = {
            val failure = AuthFailure.QuickUnlockUnavailable(Method.PIN)
            AppResult.Error(failure, failure.message)
        }

        typePin()
        await("the answer to the PIN") { auth.state.value is AuthUiState.Error }

        assertTrue("Quick unlock must be unavailable", auth.quickUnlockUnavailable.value)
        assertTrue("The prompt, with ${texts()}", PROMPT in texts())
        assertTrue("The failure's text, with ${texts()}", PIN_UNAVAILABLE_TEXT in texts())
        assertTrue("The master password field, with ${texts()}", hasField(PASSWORD_LABEL))
        assertFalse("The PIN pad", hasField(PIN_LABEL))
        assertTrue(
            "The prompt above the master password field",
            textNode(PROMPT).boundsInRoot.bottom <= field(PASSWORD_LABEL).boundsInRoot.top,
        )
    }

    @Test fun the_prompt_stays_beside_the_master_password_and_use_pin_instead() {
        vault.passwordCopyNeeded.value = true
        open()

        click(FORGOT_PIN)

        assertTrue("The prompt, with ${texts()}", PROMPT in texts())
        assertTrue("The master password field, with ${texts()}", hasField(PASSWORD_LABEL))
        assertTrue("Use PIN instead, with ${texts()}", USE_PIN_INSTEAD in texts())
        assertTrue("The biometric button, with ${texts()}", USE_BIOMETRIC in texts())
    }

    @Test fun the_prompt_is_gone_once_a_master_password_unlock_has_stored_the_password_copy() {
        vault.passwordCopyNeeded.value = true
        open()
        assertTrue("Before the unlock, with ${texts()}", PROMPT in texts())
        // As the repository does: the master-password unlock stores the password copy.
        vault.answer = {
            vault.passwordCopyNeeded.value = false
            vault.open.value = true
            AppResult.Success(Unit)
        }

        auth.unlockWithPassword(MASTER_PASSWORD.toCharArray())
        await("the unlock") { auth.state.value == AuthUiState.Unlocked }
        vault.open.value = false
        await("the lock") { auth.state.value == AuthUiState.Idle }

        assertFalse("The prompt, with ${texts()}", PROMPT in texts())
        assertTrue("The PIN pad, with ${texts()}", hasField(PIN_LABEL))
        assertTrue("The biometric button, with ${texts()}", USE_BIOMETRIC in texts())
    }

    @Test fun no_prompt_while_the_vault_has_its_password_copy() {
        open()

        assertFalse("The prompt, with ${texts()}", PROMPT in texts())
        assertTrue("The PIN pad, with ${texts()}", hasField(PIN_LABEL))
        assertTrue("The biometric button, with ${texts()}", USE_BIOMETRIC in texts())
    }

    // -- Harness ----------------------------------------------------------------------

    /** Shows the Lock screen with new view models, as Android makes them for a new screen. */
    private fun open() {
        val attempts = PreferenceDataStoreFactory.create(scope = appScope) {
            File(tempFolder.root, "attempts.preferences_pb")
        }
        val auth = newAuthViewModel(vault, settings, attempts, appScope)
        val app = newAppViewModel(vault, settings)
        this.auth = auth
        activity = ComposedActivity(main) {
            LockScreen(auth, app, onUnlocked = {})
            UnlockOverlay(app)
        }
    }

    private fun click(text: String) {
        val button = activity.semantics().lastOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
            ?: throw AssertionError("No $text, with ${texts()}")
        button.config[SemanticsActions.OnClick].action!!()
        activity.pass(1_000)
    }

    /** Types the PIN into the PIN pad, which sends it at the sixth digit. */
    private fun typePin() {
        field(PIN_LABEL).config[SemanticsActions.SetText].action!!(AnnotatedString(PIN))
    }

    /**
     * Gives the window focus, which the screen's own biometric prompt waits for, and lets a second
     * pass. True when the screen asked for a prompt of its own meanwhile.
     */
    private fun asksForABiometricPromptOfItsOwn(): Boolean {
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

    private fun field(label: String): SemanticsNode =
        activity.semantics().lastOrNull { SemanticsActions.SetText in it.config && label in it.texts() }
            ?: throw AssertionError("No field $label, with ${texts()}")

    private fun textNode(text: String): SemanticsNode =
        activity.semantics().lastOrNull { text in it.texts() } ?: throw AssertionError("No $text, with ${texts()}")

    private fun hasField(label: String): Boolean =
        activity.semantics().any { SemanticsActions.SetText in it.config && label in it.texts() }

    private fun texts(): List<String> = activity.semantics().flatMap { it.texts() }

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

    private companion object {
        const val PROMPT = "Unlock with your master password once to finish a security update."
        const val PIN = "123456"
        const val MASTER_PASSWORD = "master password"
        const val PIN_LABEL = "PIN"
        const val PASSWORD_LABEL = "Master Password"
        const val FORGOT_PIN = "Forgot PIN? Use master password"
        const val USE_PIN_INSTEAD = "Use PIN instead"
        const val USE_BIOMETRIC = "Use biometric"
        const val PIN_SUBTITLE = "Enter your PIN to open the vault."
        const val PIN_UNAVAILABLE_TEXT = "PIN unlock is not available right now. Use your master password."

        /** How showBiometricPrompt refuses a host that is no FragmentActivity. */
        const val NO_FRAGMENT_ACTIVITY = "showBiometricPrompt requires a FragmentActivity host"
    }
}
