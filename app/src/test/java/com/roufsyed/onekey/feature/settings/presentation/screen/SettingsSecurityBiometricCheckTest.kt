package com.roufsyed.onekey.feature.settings.presentation.screen

import android.app.Application
import android.hardware.biometrics.BiometricManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.children
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.map
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import com.roufsyed.onekey.testing.FakeSettings
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.VaultEntries
import com.roufsyed.onekey.testing.newSettingsViewModel
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * What the master password dialog of Settings > Security > Biometric Unlock does when the check
 * of the password fails for another reason than a wrong password (rule R11 of the password-locked
 * key plan): it shows the failure's text, never a wrong-password text, and takes input again. The
 * dialog refuses to close while it checks. Before, every check ended with a right password, a
 * wrong one or a lock, and each of those stops the spinner; a check that ends otherwise would
 * leave the dialog with its spinner and nothing to tap. Turning Biometric Unlock off shows the
 * text of a failure in the same way.
 *
 * It also covers when the screen offers Biometric Unlock (decision D9 of the plan): while the
 * phone can use a strong biometric, and while biometric unlock is on even when the phone cannot,
 * so that it can be turned off in 1Key. Before, the row went away whenever the phone could not
 * use one, so biometric unlock that was on stayed on with no switch to turn it off.
 *
 * The screen and its view model are the real ones; the repository is a double that answers each
 * check and each switch-off at once. The tests drive the screen through its semantics, as
 * TalkBack does. Robolectric reports a strong biometric unless a test has it report that the
 * phone cannot use one; while it reports one, the screen offers Biometric Unlock.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsSecurityBiometricCheckTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()
    private lateinit var activity: ComposedActivity

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
    }

    @Test fun a_check_that_fails_for_another_reason_shows_its_text_and_the_dialog_takes_input_again() {
        val failure = AuthFailure.AuthStateReadOnly()
        val failureText = checkNotNull(failure.message)
        val vault = AnsweringVault(AppResult.Error(failure, failureText))
        show(vault)

        click(biometricSwitch())
        assertTrue("The dialog must be open", CONFIRM_TITLE in texts())
        type(PASSWORD)
        click(button(ENABLE_BIOMETRIC))

        assertEquals("One check", 1, vault.checks.get())
        assertTrue("The failure's text must show, with ${texts()}", failureText in texts())
        assertFalse(
            "No wrong-password text, with ${texts()}",
            texts().any { it.startsWith("Incorrect password") },
        )
        assertTrue("The dialog must stay for another try", CONFIRM_TITLE in texts())
        assertTrue("The button's text must be back, with ${texts()}", ENABLE_BIOMETRIC in texts())
        assertEnabled(CANCEL)

        type(PASSWORD)
        assertEnabled(ENABLE_BIOMETRIC)
        click(button(CANCEL))
        assertFalse("Cancel must close the dialog", CONFIRM_TITLE in texts())
    }

    @Test fun a_switch_off_that_fails_shows_its_text() {
        val failure = IOException("simulated write error")
        val failureText = checkNotNull(failure.message)
        val vault = AnsweringVault(AppResult.Error(failure, failureText))
        show(vault, prefs = FakeSettings())

        click(biometricSwitch(ToggleableState.On))

        assertEquals("One switch-off", 1, vault.switchOffs.get())
        assertEquals("No check of the master password", 0, vault.checks.get())
        assertFalse("No dialog", CONFIRM_TITLE in texts())
        assertTrue("The failure's text must show, with ${texts()}", failureText in texts())
    }

    @Test fun with_no_usable_biometric_the_switch_shows_while_biometric_unlock_is_on_and_can_only_turn_it_off() {
        // The setting, which the switch-off saves as off, as the repository does.
        val biometricUnlock = MutableStateFlow(true)
        val vault = AnsweringVault(AppResult.Success(Unit), onSwitchOff = { biometricUnlock.value = false })
        val prefs = object : AppPreferencesRepository by FakeSettings() {
            override fun isBiometricEnabled(): Flow<Boolean> = biometricUnlock
        }
        show(vault, prefs, canUseBiometric = false)

        click(biometricSwitch(ToggleableState.On))

        assertEquals("One switch-off", 1, vault.switchOffs.get())
        assertEquals("No check of the master password", 0, vault.checks.get())
        assertFalse("No dialog", CONFIRM_TITLE in texts())
        assertTrue("The screen must still be there, with ${texts()}", SETUP_PIN in texts())
        assertFalse(
            "Nothing may offer to turn biometric unlock on again, with ${texts()}",
            BIOMETRIC_UNLOCK in texts(),
        )
    }

    @Test fun with_no_usable_biometric_the_row_is_not_there_while_biometric_unlock_is_off() {
        show(AnsweringVault(AppResult.Success(Unit)), canUseBiometric = false)

        assertTrue("The screen must be there, with ${texts()}", SETUP_PIN in texts())
        assertFalse("No Biometric Unlock, with ${texts()}", BIOMETRIC_UNLOCK in texts())
    }

    // -- Harness ----------------------------------------------------------------------

    /**
     * Shows Settings > Security with a real view model on [vault] and [prefs], on a phone that
     * can use a strong biometric when [canUseBiometric] is true, and otherwise reports that it
     * cannot.
     */
    private fun show(
        vault: AuthRepository,
        prefs: AppPreferencesRepository = BiometricUnlockOff(),
        canUseBiometric: Boolean = true,
    ) {
        // androidx.biometric asks the framework BiometricManager of the application, which Robolectric shadows.
        val biometrics = RuntimeEnvironment.getApplication().getSystemService(BiometricManager::class.java)
        Shadow.extract<ShadowBiometricManager>(checkNotNull(biometrics)).setCanAuthenticate(canUseBiometric)
        val authPrefs = SimulatedDiskPrefs()
        val timings = PreferenceDataStoreFactory.create(scope = newScope(Dispatchers.IO)) {
            File(tempFolder.root, "timings.preferences_pb")
        }
        val settings = newSettingsViewModel(
            auth = vault,
            entries = VaultEntries(),
            authPrefs = authPrefs,
            guard = AuthStoreGuard(authPrefs),
            scope = newScope(main),
            timings = timings,
            settings = prefs,
        )
        activity = ComposedActivity(main) {
            SettingsSecurityScreen(
                onBack = {},
                onSetupPin = {},
                onChangePassword = {},
                onEncryptionStrength = {},
                onSecretKey = {},
                settingsVm = settings,
            )
        }
        pass(1_000)
    }

    /**
     * Answers each check of the master password, and each switch-off of Biometric Unlock, with
     * [answer], and counts them; each switch-off also runs [onSwitchOff]. The vault is open.
     */
    private class AnsweringVault(
        private val answer: AppResult<Unit>,
        private val onSwitchOff: () -> Unit = {},
    ) : AuthRepository by unused() {
        val checks = AtomicInteger()
        val switchOffs = AtomicInteger()

        override fun isPinSetup(): Flow<Boolean> = flowOf(false)
        override fun observeActiveKdfPreset(): Flow<KdfPreset> = flowOf(KdfPreset.STANDARD)
        override fun observeActiveKdfCustomParams(): Flow<Pair<Int, Int>?> = flowOf(null)
        override fun observeIsSecretKeyEnabled(): Flow<Boolean> = flowOf(false)
        override fun observeSecretKeyOptedOut(): Flow<Boolean> = flowOf(false)
        override suspend fun enableBiometricUnlock(password: CharArray): AppResult<Unit> {
            checks.incrementAndGet()
            return answer
        }
        override suspend fun disableBiometricUnlock(): AppResult<AuthRepository.QuickCopyRemoval> {
            switchOffs.incrementAndGet()
            onSwitchOff()
            return answer.map { AuthRepository.QuickCopyRemoval.NONE_PENDING }
        }
    }

    /** The settings of [FakeSettings], with Biometric Unlock off. */
    private class BiometricUnlockOff : AppPreferencesRepository by FakeSettings() {
        override fun isBiometricEnabled(): Flow<Boolean> = flowOf(false)
    }

    /** The switch of Biometric Unlock, which is in [state]: the first switch of the screen, once the row is there. */
    private fun biometricSwitch(state: ToggleableState = ToggleableState.Off): SemanticsNode {
        assertTrue("Settings must offer Biometric Unlock, with ${texts()}", BIOMETRIC_UNLOCK in texts())
        val switch = activity.semantics().firstOrNull { it.config.getOrNull(SemanticsProperties.Role) == Role.Switch }
            ?: throw AssertionError("No switch on screen, with ${texts()}")
        assertEquals("Biometric Unlock must be $state", state, switch.config[SemanticsProperties.ToggleableState])
        return switch
    }

    /** The last element with [text] that takes a tap: the one in the dialog, when the dialog is open. */
    private fun button(text: String): SemanticsNode =
        activity.semantics().lastOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
            ?: throw AssertionError("No $text on screen, with ${texts()}")

    private fun assertEnabled(text: String) {
        assertFalse("$text must be enabled", SemanticsProperties.Disabled in button(text).config)
    }

    private fun click(node: SemanticsNode) {
        assertFalse("${node.texts()} must be enabled", SemanticsProperties.Disabled in node.config)
        node.config[SemanticsActions.OnClick].action!!()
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

    private fun texts(): List<String> = activity.semantics().flatMap { it.texts() }

    private fun SemanticsNode.texts(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun newScope(dispatcher: CoroutineDispatcher): CoroutineScope =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    private companion object {
        const val PASSWORD = "correct horse battery"
        const val SETUP_PIN = "Setup / Change PIN"
        const val BIOMETRIC_UNLOCK = "Biometric Unlock"
        const val CONFIRM_TITLE = "Confirm Master Password"
        const val MASTER_PASSWORD = "Master password"
        const val ENABLE_BIOMETRIC = "Enable Biometric"
        const val CANCEL = "Cancel"
    }
}
