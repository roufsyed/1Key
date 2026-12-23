package com.roufsyed.onekey.feature.importexport.presentation.screen

import android.app.Application
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.usecase.ExportVaultUseCase
import com.roufsyed.onekey.core.domain.usecase.ImportVaultUseCase
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.importexport.presentation.viewmodel.ImportExportViewModel
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * What the master password dialog before an encrypted export does when the check of the password
 * fails for another reason than a wrong password (rule R11 of the password-locked key plan): it
 * shows the failure's text in place of a wrong-password text and takes input again. The dialog
 * refuses to close while it checks, so a check that ended without an event of its own would leave
 * it with its spinner and nothing to tap.
 *
 * The screen and its view model are the real ones; the repository is a double that answers each
 * check at once. The tests drive the screen through its semantics, as TalkBack does. The view
 * model checks on a real background thread: the tests wait for its result and never for a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupExportPasswordCheckTest {

    private val main = StandardTestDispatcher()
    private lateinit var activity: ComposedActivity

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        Dispatchers.resetMain()
    }

    @Test fun a_check_that_fails_for_another_reason_shows_its_text_and_the_dialog_takes_input_again() {
        val failure = AuthFailure.AuthStateReadOnly()
        val failureText = checkNotNull(failure.message)
        val vault = AnsweringVault(AppResult.Error(failure, failureText))
        show(vault)

        click(EXPORT_VAULT)
        type(PASSWORD)
        click(VERIFY)
        awaitText(failureText)

        assertEquals("One check", 1, vault.checks.get())
        assertFalse("No wrong-password text, with ${texts()}", texts().any { it.startsWith("Wrong password") })
        assertTrue("The dialog must stay for another try", ENCRYPT_BACKUP in texts())
        assertTrue("The button's text must be back, with ${texts()}", VERIFY in texts())
        assertEnabled(CANCEL)

        type(PASSWORD)
        assertFalse("Typing again must clear the text", failureText in texts())
        assertEnabled(VERIFY)
        click(CANCEL)
        assertFalse("Cancel must close the dialog", ENCRYPT_BACKUP in texts())
    }

    // -- Harness ----------------------------------------------------------------------

    /** Shows the Backup & Import screen with a real view model on [vault]. */
    private fun show(vault: AuthRepository) {
        val settings = object : AppPreferencesRepository by unused() {
            override fun isSyncEnabled(): Flow<Boolean> = flowOf(false)
        }
        val viewModel = ImportExportViewModel(
            exportVault = ExportVaultUseCase(unused(), unused(), VaultVersionTracker(unused()), vault, unused()),
            importVault = ImportVaultUseCase(unused(), unused(), unused()),
            autoLockManager = AutoLockManager(vault, settings, AppProcess().lifecycle),
            authRepository = vault,
            appPreferencesRepository = settings,
        )
        activity = ComposedActivity(main) { BackupScreen(onBack = {}, viewModel = viewModel) }
        pass(1_000)
    }

    /**
     * Answers each check of the master password with [answer], and counts the checks. The vault
     * reads as locked, which keeps AutoLockManager's timers off: they would read the settings that
     * these tests leave unused(). The view model reads whether the Secret Key is on, for the note
     * under "Encrypt export": here it is off.
     */
    private class AnsweringVault(private val answer: AppResult<Unit>) : AuthRepository by unused() {
        val checks = AtomicInteger()

        override fun isUnlocked(): Flow<Boolean> = flowOf(false)
        override fun observeIsSecretKeyEnabled(): Flow<Boolean> = flowOf(false)
        override suspend fun isSecretKeyEnabled(): Boolean = false
        override suspend fun unlockWithPassword(password: CharArray): AppResult<Unit> {
            checks.incrementAndGet()
            return answer
        }
    }

    /** Stands in for ProcessLifecycleOwner: the app is in the foreground. */
    private class AppProcess : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.STARTED }
        override val lifecycle: Lifecycle get() = registry
    }

    /** The last element with [text] that takes a tap: the one in the dialog, when the dialog is open. */
    private fun button(text: String): SemanticsNode =
        activity.semantics().lastOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
            ?: throw AssertionError("No $text on screen, with ${texts()}")

    private fun assertEnabled(text: String) {
        assertFalse("$text must be enabled", SemanticsProperties.Disabled in button(text).config)
    }

    private fun click(text: String) {
        assertEnabled(text)
        button(text).config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    /** Types [text] into the master password field of the dialog. */
    private fun type(text: String) {
        val field = activity.semantics().lastOrNull { node ->
            SemanticsActions.SetText in node.config && node.texts().any { it.startsWith(MASTER_PASSWORD) }
        } ?: throw AssertionError("No field $MASTER_PASSWORD on screen, with ${texts()}")
        field.config[SemanticsActions.SetText].action!!(AnnotatedString(text))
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

    private companion object {
        /** Strong enough for the check of the export password's strength, which comes first. */
        const val PASSWORD = "CorrectHorseBatteryStaple1!"
        const val EXPORT_VAULT = "Export Vault"
        const val ENCRYPT_BACKUP = "Encrypt Backup"
        const val MASTER_PASSWORD = "Master password"
        const val VERIFY = "Verify & Continue"
        const val CANCEL = "Cancel"
    }
}
