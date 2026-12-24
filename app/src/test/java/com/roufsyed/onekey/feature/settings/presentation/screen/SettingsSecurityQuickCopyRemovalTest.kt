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
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository.QuickCopyRemoval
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * When Settings > Security tells the user that the quick copy of the vault key stays for now
 * (message BE3 of the password-locked key plan): after a turn-off of Biometric Unlock and after a
 * removal of the PIN that leave both off, each only when the repository says that the removal of
 * the quick copy waits for a later master-password unlock. It is a long message, with a button that
 * dismisses it. After a removal of the PIN the message comes once the message that the PIN is
 * removed has gone. When nothing waits, the turn-off shows no message and the removal shows its
 * own message alone.
 *
 * The screen and its view model are the real ones; the repository is a double that answers each
 * switch-off and each removal of the PIN at once. The tests drive the screen through its
 * semantics, as TalkBack does, on a phone that can use a strong biometric.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsSecurityQuickCopyRemovalTest {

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

    @Test fun a_switch_off_that_leaves_the_quick_copy_waiting_shows_the_message() {
        val vault = AnsweringVault(QuickCopyRemoval.PENDING, pinOn = false, biometricOn = true)
        show(vault)

        click(biometricSwitch(ToggleableState.On))

        assertEquals("One switch-off", 1, vault.switchOffs.get())
        assertTrue("The message must show, with ${texts()}", QUICK_COPY_WAITS in texts())
        // A long message, which the user can dismiss: it is still there once a short one would be gone.
        pass(SHORT_MESSAGE_MILLIS + 1_000)
        assertTrue("The message stays, with ${texts()}", QUICK_COPY_WAITS in texts())
        click(dismissButton())
        assertFalse("The message is dismissed, with ${texts()}", QUICK_COPY_WAITS in texts())
    }

    @Test fun a_switch_off_that_leaves_nothing_waiting_shows_no_message() {
        val vault = AnsweringVault(QuickCopyRemoval.NONE_PENDING, pinOn = false, biometricOn = true)
        show(vault)

        click(biometricSwitch(ToggleableState.On))
        pass(1_000)

        assertEquals("One switch-off", 1, vault.switchOffs.get())
        assertFalse("No message, with ${texts()}", QUICK_COPY_WAITS in texts())
    }

    @Test fun a_removal_of_the_PIN_that_leaves_the_quick_copy_waiting_shows_the_message_after_its_own() {
        val vault = AnsweringVault(QuickCopyRemoval.PENDING, pinOn = true, biometricOn = false)
        show(vault)

        removePin()

        assertEquals("One removal", 1, vault.removals.get())
        assertTrue("The removal's own message first, with ${texts()}", PIN_REMOVED in texts())
        assertFalse("Not the other message yet, with ${texts()}", QUICK_COPY_WAITS in texts())
        passUntil("the message that the quick copy waits") { QUICK_COPY_WAITS in texts() }
        // The one fades out as the other comes in.
        pass(1_000)
        assertFalse("The removal's own message has gone, with ${texts()}", PIN_REMOVED in texts())
        assertTrue("The message stays, with ${texts()}", QUICK_COPY_WAITS in texts())
    }

    @Test fun a_removal_of_the_PIN_that_leaves_nothing_waiting_shows_its_own_message_alone() {
        val vault = AnsweringVault(QuickCopyRemoval.NONE_PENDING, pinOn = true, biometricOn = false)
        show(vault)

        removePin()

        assertEquals("One removal", 1, vault.removals.get())
        assertTrue("The removal's own message, with ${texts()}", PIN_REMOVED in texts())
        passUntil("the end of the removal's own message") { PIN_REMOVED !in texts() }
        pass(2_000)
        assertFalse("No other message, with ${texts()}", QUICK_COPY_WAITS in texts())
    }

    // -- Harness ----------------------------------------------------------------------

    /**
     * Shows Settings > Security with a real view model on [vault], with the setting of Biometric
     * Unlock that [vault] holds.
     */
    private fun show(vault: AnsweringVault) {
        // androidx.biometric asks the framework BiometricManager of the application, which Robolectric shadows.
        val biometrics = RuntimeEnvironment.getApplication().getSystemService(BiometricManager::class.java)
        Shadow.extract<ShadowBiometricManager>(checkNotNull(biometrics)).setCanAuthenticate(true)
        val prefs = object : AppPreferencesRepository by FakeSettings() {
            override fun isBiometricEnabled(): Flow<Boolean> = vault.biometricUnlock
        }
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
     * An open vault, with the PIN on while [pinSetup] holds true and Biometric Unlock on while
     * [biometricUnlock] does. Each switch-off of Biometric Unlock and each removal of the PIN
     * turns its setting off, as the repository does, is counted, and answers success with
     * [removal].
     */
    private class AnsweringVault(
        private val removal: QuickCopyRemoval,
        pinOn: Boolean,
        biometricOn: Boolean,
    ) : AuthRepository by unused() {
        val pinSetup = MutableStateFlow(pinOn)
        val biometricUnlock = MutableStateFlow(biometricOn)
        val switchOffs = AtomicInteger()
        val removals = AtomicInteger()

        override fun isPinSetup(): Flow<Boolean> = pinSetup
        override fun observeActiveKdfPreset(): Flow<KdfPreset> = flowOf(KdfPreset.STANDARD)
        override fun observeActiveKdfCustomParams(): Flow<Pair<Int, Int>?> = flowOf(null)
        override fun observeIsSecretKeyEnabled(): Flow<Boolean> = flowOf(false)
        override fun observeSecretKeyOptedOut(): Flow<Boolean> = flowOf(false)
        override suspend fun disableBiometricUnlock(): AppResult<QuickCopyRemoval> {
            switchOffs.incrementAndGet()
            biometricUnlock.value = false
            return AppResult.Success(removal)
        }
        override suspend fun removePinWithPassword(password: CharArray): AppResult<QuickCopyRemoval> {
            removals.incrementAndGet()
            pinSetup.value = false
            return AppResult.Success(removal)
        }
    }

    /** Removes the PIN as the user does: its row, the master password in the dialog, and the dialog's button. */
    private fun removePin() {
        click(button(REMOVE_PIN))
        assertTrue("The dialog must be open, with ${texts()}", REMOVE_PIN_TITLE in texts())
        type(PASSWORD)
        click(button(REMOVE_PIN))
        assertFalse("The dialog must close, with ${texts()}", REMOVE_PIN_TITLE in texts())
    }

    /** The switch of Biometric Unlock, which is in [state]: the first switch of the screen, once the row is there. */
    private fun biometricSwitch(state: ToggleableState): SemanticsNode {
        assertTrue("Settings must offer Biometric Unlock, with ${texts()}", BIOMETRIC_UNLOCK in texts())
        val switch = activity.semantics().firstOrNull { it.config.getOrNull(SemanticsProperties.Role) == Role.Switch }
            ?: throw AssertionError("No switch on screen, with ${texts()}")
        assertEquals("Biometric Unlock must be $state", state, switch.config[SemanticsProperties.ToggleableState])
        return switch
    }

    /** The button that dismisses the message on screen, which TalkBack reads by its description. */
    private fun dismissButton(): SemanticsNode =
        activity.semantics().lastOrNull { node ->
            SemanticsActions.OnClick in node.config &&
                DISMISS in node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        } ?: throw AssertionError("No $DISMISS on screen, with ${texts()}")

    /** The last element with [text] that takes a tap: the one in the dialog, when the dialog is open. */
    private fun button(text: String): SemanticsNode =
        activity.semantics().lastOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
            ?: throw AssertionError("No $text on screen, with ${texts()}")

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

    /** Lets time pass, a frame at a time, until [condition] holds; fails when it does not within [UNTIL_MILLIS]. */
    private fun passUntil(what: String, condition: () -> Boolean) {
        var passed = 0L
        while (!condition()) {
            assertTrue("No $what within $UNTIL_MILLIS ms, with ${texts()}", passed < UNTIL_MILLIS)
            pass(FRAME_MILLIS)
            passed += FRAME_MILLIS
        }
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
        const val BIOMETRIC_UNLOCK = "Biometric Unlock"
        const val REMOVE_PIN = "Remove PIN"
        const val REMOVE_PIN_TITLE = "Remove PIN?"
        const val MASTER_PASSWORD = "Master password"
        const val PIN_REMOVED = "PIN removed - your master password is now needed to unlock 1Key"
        const val QUICK_COPY_WAITS = "Quick unlock is off. 1Key will remove its quick unlock copy the next time " +
            "you unlock with your master password, once that is safe."

        /** The description of the button that dismisses a message, as Material3 gives it in English. */
        const val DISMISS = "Dismiss"

        /** How long Material3 shows a short message (SnackbarDuration.Short); a long one shows for 10 seconds. */
        const val SHORT_MESSAGE_MILLIS = 4_000L

        /** Longer than the message that the PIN is removed stays, and its way out. */
        const val UNTIL_MILLIS = 10_000L
    }
}
