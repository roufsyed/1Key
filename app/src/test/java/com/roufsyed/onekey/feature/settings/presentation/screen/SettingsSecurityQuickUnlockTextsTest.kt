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
 * The texts of Settings > Security about the copy of the vault key that PIN and biometric unlock
 * use (Group B of section 9 of the password-locked key plan): the note under the PIN and biometric
 * rows, and the message that a removal of the PIN shows. Also the text of the Remove PIN row, the
 * plan's Group A text for that row, which the owner's answer 1A of 2026-12-25 brought into this
 * commit: it says only that the PIN stops unlocking, as biometric unlock, while it is on, still
 * unlocks once the PIN is gone.
 *
 * The note is there in every layout of those rows, below the last of them and above Change Master
 * Password. The message goes by the setting of Biometric Unlock, which is what keeps the quick copy:
 * while it is on, also when the phone cannot use a strong biometric now, the message names biometric
 * unlock; while it is off, also when it was turned off on this screen just before, it says that the
 * master password is needed. Only then may the message that the quick copy waits follow, as
 * SettingsSecurityQuickCopyRemovalTest also covers; that the repository never answers so while
 * biometric unlock is on is covered by AuthRepositoryPasswordCopyFlowsTest.removePin_keepsQuick_deletesNoKeys.
 *
 * The screen and its view model are the real ones; the repository is a double that answers each
 * switch-off of Biometric Unlock and each removal of the PIN at once. The tests drive the screen
 * through its semantics, as TalkBack does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsSecurityQuickUnlockTextsTest {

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

    @Test fun the_note_is_under_the_PIN_and_biometric_rows() {
        show(AnsweringVault(pinOn = true, biometricOn = false))

        assertNoteBetween(BIOMETRIC_UNLOCK, CHANGE_MASTER_PASSWORD)
        assertNoteBetween(REMOVE_PIN, CHANGE_MASTER_PASSWORD)
    }

    @Test fun the_note_is_there_without_a_PIN_and_without_the_biometric_row() {
        show(AnsweringVault(pinOn = false, biometricOn = false), canUseBiometric = false)

        assertFalse("No Biometric Unlock, with ${texts()}", BIOMETRIC_UNLOCK in texts())
        assertFalse("No Remove PIN, with ${texts()}", REMOVE_PIN in texts())
        assertNoteBetween(SETUP_PIN, CHANGE_MASTER_PASSWORD)
    }

    @Test fun the_Remove_PIN_row_says_only_that_the_PIN_stops_unlocking() {
        // Biometric unlock is on, so it still unlocks once the PIN is gone.
        show(AnsweringVault(pinOn = true, biometricOn = true))

        val row = button(REMOVE_PIN)

        assertTrue("The row's text, with ${row.texts()}", REMOVE_PIN_SUBTITLE in row.texts())
    }

    @Test fun a_removal_of_the_PIN_while_biometric_unlock_is_on_says_that_biometric_still_unlocks() {
        val vault = AnsweringVault(pinOn = true, biometricOn = true)
        show(vault)

        removePin()

        assertEquals("One removal", 1, vault.removals.get())
        assertTrue("The message for biometric unlock, with ${texts()}", PIN_REMOVED_BIOMETRIC in texts())
        assertFalse("Not the other message, with ${texts()}", PIN_REMOVED_PASSWORD in texts())
    }

    @Test fun a_removal_of_the_PIN_while_biometric_unlock_is_off_says_that_the_master_password_is_needed() {
        val vault = AnsweringVault(pinOn = true, biometricOn = false)
        show(vault)

        removePin()

        assertEquals("One removal", 1, vault.removals.get())
        assertTrue("The message for the master password, with ${texts()}", PIN_REMOVED_PASSWORD in texts())
        assertFalse("Not the other message, with ${texts()}", PIN_REMOVED_BIOMETRIC in texts())
    }

    @Test fun a_removal_of_the_PIN_after_the_phone_lost_its_biometric_still_names_biometric_unlock() {
        val vault = AnsweringVault(pinOn = true, biometricOn = true)
        show(vault)
        // The fingerprints are removed in Android's settings; the screen asks again when the app comes back.
        canAuthenticate(false)
        activity.leave()
        pass(1_000)
        activity.comeBack()
        pass(1_000)
        // Biometric unlock stays on, so its row stays, to turn it off (decision D9 of the plan).
        assertTrue("Settings must still offer Biometric Unlock, with ${texts()}", BIOMETRIC_UNLOCK in texts())

        removePin()

        // Fingerprints removed in Android change nothing in 1Key (edge case 18 of the plan): biometric
        // unlock stays on, so the message still names it.
        assertEquals("One removal", 1, vault.removals.get())
        assertTrue("The message for biometric unlock, with ${texts()}", PIN_REMOVED_BIOMETRIC in texts())
        assertFalse("Not the message for the master password, with ${texts()}", PIN_REMOVED_PASSWORD in texts())
    }

    @Test fun a_removal_of_the_PIN_after_a_switch_off_of_biometric_unlock_here_says_that_the_master_password_is_needed() {
        // The removal leaves the quick copy waiting, as the repository answers for a password copy
        // stored in this boot.
        val vault = AnsweringVault(pinOn = true, biometricOn = true, removal = QuickCopyRemoval.PENDING)
        show(vault)
        click(biometricSwitch(ToggleableState.On))
        assertEquals("One switch-off", 1, vault.switchOffs.get())
        assertFalse("No message after the switch-off, with ${texts()}", QUICK_COPY_WAITS in texts())

        removePin()

        assertEquals("One removal", 1, vault.removals.get())
        assertTrue("The message for the master password, with ${texts()}", PIN_REMOVED_PASSWORD in texts())
        assertFalse("Not the message for biometric unlock, with ${texts()}", PIN_REMOVED_BIOMETRIC in texts())
        passUntil("the message that the quick copy waits") { QUICK_COPY_WAITS in texts() }
        assertFalse("Never the message for biometric unlock, with ${texts()}", PIN_REMOVED_BIOMETRIC in texts())
    }

    // -- Harness ----------------------------------------------------------------------

    /**
     * Shows Settings > Security with a real view model on [vault], with the setting of Biometric
     * Unlock that [vault] holds, on a phone that can use a strong biometric when [canUseBiometric]
     * is true, and otherwise reports that it cannot.
     */
    private fun show(vault: AnsweringVault, canUseBiometric: Boolean = true) {
        canAuthenticate(canUseBiometric)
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
        // The view model reads the settings before the screen is drawn, as it does in the app, where
        // they are already loaded: the screen starts with the setting of Biometric Unlock.
        main.scheduler.runCurrent()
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

    /** Has the phone report that it can use a strong biometric, or that it cannot. */
    private fun canAuthenticate(can: Boolean) {
        // androidx.biometric asks the framework BiometricManager of the application, which Robolectric shadows.
        val biometrics = RuntimeEnvironment.getApplication().getSystemService(BiometricManager::class.java)
        Shadow.extract<ShadowBiometricManager>(checkNotNull(biometrics)).setCanAuthenticate(can)
    }

    /**
     * An open vault, with the PIN on while [pinSetup] holds true and Biometric Unlock on while
     * [biometricUnlock] does. Each switch-off of Biometric Unlock and each removal of the PIN turns
     * its setting off, as the repository does, and is counted. A switch-off answers success with
     * nothing waiting to remove the quick copy, the repository's answer while the PIN is on; a
     * removal of the PIN answers success with [removal].
     */
    private class AnsweringVault(
        pinOn: Boolean,
        biometricOn: Boolean,
        private val removal: QuickCopyRemoval = QuickCopyRemoval.NONE_PENDING,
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
            return AppResult.Success(QuickCopyRemoval.NONE_PENDING)
        }
        override suspend fun removePinWithPassword(password: CharArray): AppResult<QuickCopyRemoval> {
            removals.incrementAndGet()
            pinSetup.value = false
            return AppResult.Success(removal)
        }
    }

    /**
     * The note is on screen, below all of the element with the text [above] and above all of the
     * element with the text [below]. Positions without clipping: part of the screen is below the
     * fold until it is scrolled.
     */
    private fun assertNoteBetween(above: String, below: String) {
        val note = nodeWith(NOTE)
        val upper = nodeWith(above)
        val lower = nodeWith(below)
        assertTrue("The note must be below $above", upper.positionInRoot.y + upper.size.height <= note.positionInRoot.y)
        assertTrue("The note must be above $below", note.positionInRoot.y + note.size.height <= lower.positionInRoot.y)
    }

    /** The first element on screen with [text] among its texts. */
    private fun nodeWith(text: String): SemanticsNode =
        activity.semantics().firstOrNull { text in it.texts() }
            ?: throw AssertionError("No \"$text\" on screen, with ${texts()}")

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
        const val SETUP_PIN = "Setup / Change PIN"
        const val BIOMETRIC_UNLOCK = "Biometric Unlock"
        const val REMOVE_PIN = "Remove PIN"
        const val REMOVE_PIN_SUBTITLE = "Stop using a PIN for unlock"
        const val REMOVE_PIN_TITLE = "Remove PIN?"
        const val CHANGE_MASTER_PASSWORD = "Change Master Password"
        const val MASTER_PASSWORD = "Master password"
        const val NOTE = "PIN and biometric unlock use a copy of your vault key that this phone can " +
            "open without your master password. If you turn both off, 1Key removes that " +
            "copy when you remove the PIN or at a later unlock with your master password. " +
            "For a new or just-updated vault, this happens only after your phone has " +
            "restarted once. Removing fingerprints from Android does not remove this " +
            "copy - turn off Biometric Unlock in 1Key."
        const val PIN_REMOVED_BIOMETRIC = "PIN removed - unlock with biometric or your master password"
        const val PIN_REMOVED_PASSWORD = "PIN removed - your master password is now needed to unlock 1Key"
        const val QUICK_COPY_WAITS = "Quick unlock is off. 1Key will remove its quick unlock copy the next time " +
            "you unlock with your master password, once that is safe."

        /** Longer than a short message stays (4 seconds in Material3), and its way out. */
        const val UNTIL_MILLIS = 10_000L
    }
}
