package com.roufsyed.onekey.feature.vault.presentation.screen

import android.app.Application
import android.app.Dialog
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.children
import com.roufsyed.onekey.core.data.wordlist.AssetWordlistProvider
import com.roufsyed.onekey.core.domain.usecase.GeneratePasswordUseCase
import com.roufsyed.onekey.core.security.SecureClipboardManager
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.PasswordGeneratorViewModel
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import kotlin.time.Duration.Companion.seconds

/**
 * The password generator and the Allow Screenshots setting: the generator's own window always
 * blocks screenshots, and the app's window keeps what the setting gave it, while the generator is
 * open and after it closes. The sheet and its view model are the real ones. The activity's window
 * blocks screenshots when they are not allowed, as MainActivity sets it from the setting.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "h2000dp")
class PasswordGeneratorSheetScreenshotTest {

    private val main = StandardTestDispatcher()
    private lateinit var activity: ComposedActivity
    private lateinit var viewModel: PasswordGeneratorViewModel

    /** Whether the entry form shows the generator, as its "Generate password" button sets it. */
    private var generatorShown by mutableStateOf(false)

    /** The password the generator handed to the form, if any. */
    private var usedPassword: String? = null

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        Dispatchers.resetMain()
    }

    @Test fun with_screenshots_not_allowed_the_app_window_still_blocks_them_after_use_this_password() {
        open(screenshotsAllowed = false)
        assertTrue("The app window lets screenshots through before the generator opens", appWindowIsSecure())

        openGenerator()
        assertTrue("The generator's window lets screenshots through", generatorWindowIsSecure())
        assertTrue("The app window lets screenshots through while the generator is open", appWindowIsSecure())

        awaitPassword()
        click(USE_THIS_PASSWORD)
        assertGeneratorClosed()
        assertTrue("The form did not get the generated password", usedPassword == viewModel.currentPassword())
        assertTrue("The app window lets screenshots through after the generator closed", appWindowIsSecure())
    }

    @Test fun with_screenshots_not_allowed_the_app_window_still_blocks_them_after_back() {
        open(screenshotsAllowed = false)
        openGenerator()
        assertTrue("The generator's window lets screenshots through", generatorWindowIsSecure())
        assertTrue("The app window lets screenshots through while the generator is open", appWindowIsSecure())

        pressBackInGenerator()
        assertGeneratorClosed()
        assertNull("Back handed a password to the form", usedPassword)
        assertTrue("The app window lets screenshots through after the generator closed", appWindowIsSecure())
    }

    @Test fun with_screenshots_not_allowed_the_app_window_still_blocks_them_when_the_form_drops_the_generator() {
        open(screenshotsAllowed = false)
        openGenerator()
        assertTrue("The generator's window lets screenshots through", generatorWindowIsSecure())
        assertTrue("The app window lets screenshots through while the generator is open", appWindowIsSecure())

        // The form stops showing the generator without the generator closing itself, as when the
        // vault locks or the user leaves the form.
        generatorShown = false
        pass(1_000)
        assertGeneratorClosed()
        assertTrue("The app window lets screenshots through after the generator closed", appWindowIsSecure())
    }

    @Test fun with_screenshots_allowed_only_the_generators_window_blocks_them() {
        open(screenshotsAllowed = true)
        assertFalse("The app window blocks screenshots before the generator opens", appWindowIsSecure())

        openGenerator()
        assertTrue("The generator's window lets screenshots through", generatorWindowIsSecure())
        assertFalse("The app window blocks screenshots while the generator is open", appWindowIsSecure())

        awaitPassword()
        click(USE_THIS_PASSWORD)
        assertGeneratorClosed()
        assertFalse("The app window blocks screenshots after the generator closed", appWindowIsSecure())
    }

    // -- Harness ----------------------------------------------------------------------

    /**
     * Shows the part of the entry form that opens the generator, as CredentialDetailScreen does,
     * in an activity whose window blocks screenshots unless [screenshotsAllowed]. MainActivity sets
     * that flag before its content is there.
     */
    private fun open(screenshotsAllowed: Boolean) {
        val app = RuntimeEnvironment.getApplication()
        viewModel = PasswordGeneratorViewModel(
            generatePassword = GeneratePasswordUseCase(AssetWordlistProvider(app)),
            clipboardManager = SecureClipboardManager(app),
        )
        activity = ComposedActivity(
            main,
            beforeContent = { if (!screenshotsAllowed) it.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) },
        ) {
            if (generatorShown) {
                PasswordGeneratorSheet(
                    onUsePassword = { usedPassword = it },
                    onDismiss = { generatorShown = false },
                    viewModel = viewModel,
                )
            }
        }
        pass(1_000)
    }

    /** Opens the generator, as the form's "Generate password" button does. */
    private fun openGenerator() {
        generatorShown = true
        pass(1_000)
    }

    /**
     * Waits for the generator's first password, which its view model makes on a background thread,
     * and lets the sheet show it: "Use This Password" takes a tap only then.
     */
    private fun awaitPassword() {
        runBlocking { withTimeout(30.seconds) { viewModel.state.first { it.password.isNotEmpty() } } }
        pass(1_000)
    }

    /** Presses Back in the generator's window, where the sheet's own Back handling is. */
    private fun pressBackInGenerator() {
        val back = (generatorDialog() as ComponentDialog).onBackPressedDispatcher
        assertTrue("The generator does not handle Back", back.hasEnabledCallbacks())
        back.onBackPressed()
        pass(1_000)
    }

    private fun assertGeneratorClosed() {
        assertFalse("The form still shows the generator", generatorShown)
        assertTrue("The generator's window is still showing", ShadowDialog.getShownDialogs().none { it.isShowing })
    }

    private fun appWindowIsSecure(): Boolean = activity.activity.window.isSecure()

    private fun generatorWindowIsSecure(): Boolean = generatorDialog().window!!.isSecure()

    /** The dialog that the sheet is drawn in: the only one showing. */
    private fun generatorDialog(): Dialog = ShadowDialog.getShownDialogs().single { it.isShowing }

    private fun Window.isSecure(): Boolean =
        (attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0

    /** Taps the element named [text] that takes a tap. */
    private fun click(text: String) {
        val tappable = activity.semantics().filter { SemanticsActions.OnClick in it.config }
        val target = tappable.lastOrNull { text in it.texts() }
            ?: throw AssertionError("No $text to tap, with ${tappable.flatMap { it.texts() }}")
        assertFalse("$text is disabled", SemanticsProperties.Disabled in target.config)
        target.config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    /**
     * Lets [millis] pass. Each frame is also laid out, as the Compose test rule does between the
     * frames it pumps: here no Choreographer frame comes to do it.
     */
    private fun pass(millis: Long) = repeat((millis / FRAME_MILLIS).toInt()) {
        activity.pass(FRAME_MILLIS)
        // The window of a new dialog comes up on the main looper.
        shadowOf(Looper.getMainLooper()).idle()
        layOut()
    }

    /** Measures and places what changed in the activity's window and in every open dialog. */
    private fun layOut() {
        val windows = listOf(activity.activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.map { it.window!!.decorView }
        windows.flatMap { rootsIn(it) }.forEach { it.measureAndLayoutForTest() }
    }

    private fun rootsIn(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> view.children.toList().flatMap { rootsIn(it) }
        else -> emptyList()
    }

    private fun SemanticsNode.texts(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private companion object {
        const val USE_THIS_PASSWORD = "Use This Password"
    }
}
