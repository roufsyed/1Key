package com.roufsyed.onekey.feature.auth.presentation.screen

import android.app.Application
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import com.roufsyed.onekey.testing.FakeUnlockSettings
import com.roufsyed.onekey.testing.newAuthViewModel
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * What Settings > Change PIN shows when a check fails for another reason than a wrong PIN or a
 * wrong master password (rule R11 of the password-locked key plan): the failure's text, in place
 * of a wrong-PIN or wrong-password text, with the field ready for another try. Covers the check of
 * the current PIN and, behind "Forgot PIN?", the check of the master password.
 *
 * The screen and its view model are the real ones; the repository is a double that answers each
 * check at once. The tests drive the screen through its semantics, as TalkBack does. The view
 * model checks on a real background thread: the tests wait for its result and never for a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SetupPinCheckErrorTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()
    private lateinit var activity: ComposedActivity

    private val failure = AuthFailure.AuthStateReadOnly()
    private val failureText = checkNotNull(failure.message)

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
    }

    @Test fun a_check_of_the_current_pin_that_fails_for_another_reason_shows_its_text_and_takes_the_pin_again() {
        val vault = AnsweringVault(AppResult.Error(failure, failureText))
        show(vault)

        type(PIN_LABEL, PIN)
        awaitText(failureText)

        assertEquals("One check", 1, vault.checks.get())
        assertFalse("No wrong-PIN text, with ${texts()}", texts().any { it.startsWith("Wrong PIN") })
        assertEquals("The PIN must be cleared", "", field(PIN_LABEL).config[SemanticsProperties.EditableText].text)
        assertFalse("The field must take the PIN again", SemanticsProperties.Disabled in field(PIN_LABEL).config)

        type(PIN_LABEL, "1")
        assertFalse("Typing again must clear the text", failureText in texts())
    }

    @Test fun a_check_of_the_master_password_for_a_forgotten_pin_that_fails_for_another_reason_shows_its_text() {
        val vault = AnsweringVault(AppResult.Error(failure, failureText))
        show(vault)

        click(FORGOT_PIN)
        type(MASTER_PASSWORD, PASSWORD)
        click(CONTINUE)
        awaitText(failureText)

        assertEquals("One check", 1, vault.checks.get())
        assertFalse(
            "No wrong-password text, with ${texts()}",
            texts().any { it.startsWith("Incorrect password") },
        )
        assertTrue("The dialog must stay for another try", USE_MASTER_PASSWORD in texts())
        assertEquals("The vault must not be locked", 0, vault.locks.get())

        type(MASTER_PASSWORD, PASSWORD)
        assertFalse("Typing again must clear the text", failureText in texts())
        click(CANCEL)
        assertFalse("Cancel must close the dialog", USE_MASTER_PASSWORD in texts())
    }

    // -- Harness ----------------------------------------------------------------------

    /** Shows Settings > Change PIN, at the check of the current PIN, with a real view model on [vault]. */
    private fun show(vault: AuthRepository) {
        val attempts = PreferenceDataStoreFactory.create(scope = newScope(Dispatchers.IO)) {
            File(tempFolder.root, "attempts.preferences_pb")
        }
        val viewModel = newAuthViewModel(vault, FakeUnlockSettings(), attempts, newScope(main))
        // The screen asks for the current PIN only when the view model knows a PIN is set up, as it
        // does by the time Settings opens the screen.
        main.scheduler.runCurrent()
        assertTrue("The view model must know the PIN is set up", viewModel.isPinSetup.value)
        activity = ComposedActivity(main) { SetupPinScreen(viewModel = viewModel, onPinSet = {}, onBack = {}) }
        pass(1_000)
        assertTrue("The screen must ask for the current PIN, with ${texts()}", CURRENT_PIN_STEP in texts())
    }

    /**
     * Answers each check of the PIN or the master password with [answer], counts the checks and
     * records each lock. The vault is open and has a PIN.
     */
    private class AnsweringVault(private val answer: AppResult<Unit>) : AuthRepository by unused() {
        val checks = AtomicInteger()
        val locks = AtomicInteger()

        override fun isUnlocked(): Flow<Boolean> = flowOf(true)
        override fun isSetupComplete(): Flow<Boolean> = flowOf(true)
        override fun isPinSetup(): Flow<Boolean> = flowOf(true)
        override fun needsPasswordCopy(): Flow<Boolean> = flowOf(false)
        override suspend fun verifyPin(pin: CharArray): AppResult<Unit> = check()
        override suspend fun unlockWithPassword(password: CharArray): AppResult<Unit> = check()
        override suspend fun lock(): AppResult<Unit> {
            locks.incrementAndGet()
            return AppResult.Success(Unit)
        }

        private fun check(): AppResult<Unit> {
            checks.incrementAndGet()
            return answer
        }
    }

    /** The last field whose label starts with [label]: the one in the dialog, when the dialog is open. */
    private fun field(label: String): SemanticsNode =
        activity.semantics().lastOrNull { node ->
            SemanticsActions.SetText in node.config && node.texts().any { it.startsWith(label) }
        } ?: throw AssertionError("No field $label on screen, with ${texts()}")

    private fun type(label: String, text: String) {
        field(label).config[SemanticsActions.SetText].action!!(AnnotatedString(text))
        pass(1_000)
    }

    /** Taps the last element with [text] that takes a tap: the one in the dialog, when the dialog is open. */
    private fun click(text: String) {
        val button = activity.semantics().lastOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
            ?: throw AssertionError("No $text on screen, with ${texts()}")
        assertFalse("$text must be enabled", SemanticsProperties.Disabled in button.config)
        button.config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    /** Lets [millis] pass. */
    private fun pass(millis: Long) = repeat((millis / FRAME_MILLIS).toInt()) {
        activity.pass(FRAME_MILLIS)
        // The window of a new dialog comes up on the main looper.
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Waits until [text] is on screen, then lets the animations end. Half a minute of real time is a deadlock guard only. */
    private fun awaitText(text: String) {
        val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (text !in texts()) {
            if (System.nanoTime() > giveUp) throw AssertionError("Timed out waiting for $text, with ${texts()}")
            Thread.sleep(1)
            pass(FRAME_MILLIS)
        }
        pass(1_000)
    }

    private fun texts(): List<String> = activity.semantics().flatMap { it.texts() }

    private fun SemanticsNode.texts(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun newScope(dispatcher: CoroutineDispatcher): CoroutineScope =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    private companion object {
        const val PIN = "123456"
        const val PASSWORD = "correct horse battery"
        const val PIN_LABEL = "PIN"
        const val MASTER_PASSWORD = "Master password"
        const val CURRENT_PIN_STEP = "Enter your current 6-digit PIN to continue"
        const val FORGOT_PIN = "Forgot PIN? Reset using master password"
        const val USE_MASTER_PASSWORD = "Use master password"
        const val CONTINUE = "Continue"
        const val CANCEL = "Cancel"
    }
}
