package com.roufsyed.onekey.feature.settings.presentation.screen

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.children
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.roufsyed.onekey.core.data.repository.AuthRepositoryImpl
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.presentation.navigation.LockScreenBackHandler
import com.roufsyed.onekey.core.presentation.navigation.LockScreenRedirect
import com.roufsyed.onekey.core.presentation.navigation.Screen
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.auth.presentation.screen.OnboardingScreen
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthViewModel
import com.roufsyed.onekey.feature.settings.presentation.viewmodel.SettingsHighlightStore
import com.roufsyed.onekey.feature.settings.presentation.viewmodel.SettingsSearchViewModel
import com.roufsyed.onekey.feature.settings.presentation.viewmodel.SettingsViewModel
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FakeUnlockSettings
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.NoSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.VaultEntries
import com.roufsyed.onekey.testing.newAuthViewModel
import com.roufsyed.onekey.testing.newSettingsViewModel
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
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
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * "Delete vault" from Settings, from the tap to the screen that 1Key ends on: the first page of a new
 * sign-up, never a Lock screen for a vault that is gone. The delete locks the vault first, so the
 * Lock screen comes up while it runs, and without "Pick up where you left off" it drops the Settings
 * screen with its view model. The sign-up comes once no vault exists, from the redirect, whatever
 * became of the Settings screen.
 *
 * The Settings screen, its view model, the repository, [LockScreenRedirect] and the sign-up's
 * [OnboardingScreen] are the real ones, in a NavHost whose Lock and Vault screens are plain texts.
 * The doubles of AuthTestDoubles.kt stand in for the Keystore and Argon2id, and [VaultEntries] for
 * the tables of entries, whose delete a test can hold on its thread as a large vault holds it. The
 * tests drive the screens through their semantics, as TalkBack does. The repository and the deletes
 * work on real background threads: the tests wait for their results and never for a time.
 * SettingsViewModelDeleteVaultTest covers the view model's part alone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsDeleteVaultTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()

    /** "Pick up where you left off". */
    private var keepBackStack = false

    private lateinit var device: Device
    private lateinit var activity: ComposedActivity
    private lateinit var nav: NavHostController

    /** Every text that was on screen in any frame since the test last cleared it. */
    private val seen = mutableSetOf<String>()

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
    }

    @Test fun after_Delete_vault_1Key_ends_on_the_first_page_of_the_sign_up() {
        for (keep in listOf(false, true)) {
            startOver()
            keepBackStack = keep
            show()
            val settings = device.settingsScope()

            // As a large vault does, the delete stays on its entries for a while after the lock.
            device.entries.atTheEntries.holdNext()
            deleteVault()
            await("the delete of the entries") { device.entries.begun.isNotEmpty() }
            pass(1_000)
            val locked = if (keep) listOf(VAULT, SETTINGS, LOCK) else listOf(LOCK)
            assertEquals("Kept: $keep, while it deletes", locked, routes())
            assertEquals("Kept: $keep, the Settings view model is cleared", !keep, settings.isCancelled)

            device.entries.atTheEntries.release()
            awaitText(GET_STARTED)

            assertEquals("Kept: $keep", listOf(ONBOARDING), routes())
            assertFalse("Kept: $keep, the Lock screen, got ${texts()}", LOCK in texts())
            assertTheVaultIsGone("Kept: $keep")
        }
    }

    @Test fun Delete_vault_that_ends_while_1Key_is_in_the_background_shows_the_sign_up_on_the_return() {
        for (keep in listOf(false, true)) {
            startOver()
            keepBackStack = keep
            show()

            deleteVault(thenLeave = true)
            await("the delete", meanwhile = { activity.pass(FRAME_MILLIS) }) { device.vaultIsGone() }
            seen.clear()
            activity.comeBack()
            awaitText(GET_STARTED)

            assertEquals("Kept: $keep", listOf(ONBOARDING), routes())
            assertFalse("Kept: $keep, the Lock screen", LOCK in seen)
            assertTheVaultIsGone("Kept: $keep")
        }
    }

    /**
     * With "Pick up where you left off" the Settings screen stays under the Lock screen, and its view
     * model is cleared right after the lock only when the activity ends: Android closes 1Key in the
     * background while the delete runs, as it does at once with "Don't keep activities". The delete
     * runs to its end all the same, and the screens that Android brings back give way to the sign-up.
     */
    @Test fun Delete_vault_ends_on_the_sign_up_when_Android_closes_1Key_while_it_deletes() {
        startOver()
        keepBackStack = true
        show()
        val settings = device.settingsScope()
        device.entries.atTheEntries.holdNext()
        deleteVault()
        await("the delete of the entries") { device.entries.begun.isNotEmpty() }
        pass(1_000)
        assertEquals("While it deletes", listOf(VAULT, SETTINGS, LOCK), routes())

        activity.leave()
        val saved = activity.saveAndClose()
        assertTrue("The Settings view model is cleared", settings.isCancelled)
        device.entries.atTheEntries.release()
        await("the delete", meanwhile = { main.scheduler.runCurrent() }) { device.vaultIsGone() }

        show(saved)
        awaitText(GET_STARTED)

        assertEquals(listOf(ONBOARDING), routes())
        assertTheVaultIsGone("After the return")
    }

    /**
     * The save that clears the auth store fails, so the delete stops after the entries: the vault is
     * still there, empty, and stays behind the Lock screen that its lock brought up.
     */
    @Test fun a_delete_whose_reset_fails_leaves_the_vault_behind_the_Lock_screen_and_no_sign_up() {
        for (keep in listOf(false, true)) {
            startOver()
            keepBackStack = keep
            show()
            val tops = nav.tops()
            device.prefs.failNextCommit()

            deleteVault()
            await("the failed reset") { device.guard.latched }
            pass(1_000)

            assertEquals("Kept: $keep", if (keep) listOf(VAULT, SETTINGS, LOCK) else listOf(LOCK), routes())
            assertFalse("Kept: $keep, the sign-up came, $tops", ONBOARDING in tops)
            assertEquals("Kept: $keep, the entries", VaultEntries.ALL, device.entries.emptied.toList())
            assertTrue("Kept: $keep, the vault is left", runBlocking { device.vault.isSetupComplete().first() })
        }
    }

    /** Android closed 1Key after the vault was deleted, before 1Key had shown the sign-up. */
    @Test fun a_restored_back_stack_without_a_vault_goes_to_the_sign_up() {
        for (lockScreenSaved in listOf(false, true)) {
            startOver()
            keepBackStack = true
            show()
            if (lockScreenSaved) {
                runBlocking { device.vault.lock() }
                pass(1_000)
            }
            val saved = activity.saveAndClose()
            assertTrue(runBlocking { device.vault.resetVault() } is AppResult.Success)

            seen.clear()
            show(saved)
            awaitText(GET_STARTED)

            assertEquals("Lock screen saved: $lockScreenSaved", listOf(ONBOARDING), routes())
            // A restored Lock screen is drawn as it was saved before any code can run. Without one
            // in the saved screens, no Lock screen may come.
            if (!lockScreenSaved) assertFalse("The Lock screen", LOCK in seen)
        }
    }

    // ── what the user does ───────────────────────────────────────────────────

    /**
     * Settings > Delete Vault, the master password, "Delete Vault". With [thenLeave], the app goes
     * to the background right after the tap, before anything else happens.
     */
    private fun deleteVault(thenLeave: Boolean = false) {
        click(DELETE_VAULT)
        type("Master password", PASSWORD)
        tap(DELETE_VAULT)
        if (thenLeave) activity.leave() else pass(1_000)
    }

    // ── the app ──────────────────────────────────────────────────────────────

    /** Opens the app on Settings, over the Vault screen, or brings back what Android [saved] of it. */
    private fun show(saved: Bundle? = null) {
        activity = ComposedActivity(main, saved, onFrame = { seen += it.texts() }) {
            val controller = rememberNavController()
            SideEffect { nav = controller }
            LockScreenRedirect(
                navController = controller,
                vaultOpen = device.vault.isUnlocked(),
                vaultExists = remember { device.vault.isSetupComplete() },
                signUpState = { ViewModelProvider(it, device)[AuthViewModel::class.java].state },
                keepBackStack = { keepBackStack },
            )
            NavHost(controller, startDestination = VAULT) {
                composable(ONBOARDING) { entry ->
                    OnboardingScreen(
                        viewModel = viewModel<AuthViewModel>(entry, factory = device),
                        onSetupComplete = {},
                        onScanEmergencyKitQr = {},
                    )
                }
                composable(LOCK) {
                    LockScreenBackHandler(controller, leaveApp = {})
                    Text(LOCK)
                }
                composable(VAULT) { Text(VAULT) }
                // As in OneKeyNavGraph.
                composable(SETTINGS) { entry ->
                    SettingsScreen(
                        onBack = {},
                        showBack = false,
                        onSetupPin = {},
                        onChangePassword = {},
                        onGeneral = {},
                        onSecurity = {},
                        onAutofill = {},
                        onPasskeys = {},
                        onBackup = {},
                        onSync = {},
                        onPrivacyPolicy = {},
                        onFaq = {},
                        settingsVm = viewModel<SettingsViewModel>(entry, factory = device),
                        searchVm = viewModel<SettingsSearchViewModel>(entry, factory = device),
                    )
                }
            }
        }
        if (saved == null) {
            nav.navigate(SETTINGS)
        }
        pass(1_000)
    }

    /** A new device with a vault that is open, and the settings of the tests as they are at the start. */
    private fun startOver() {
        if (::activity.isInitialized) activity.close()
        keepBackStack = false
        seen.clear()
        device = Device()
        val setUp = runBlocking { device.vault.setupMasterPasswordOptingOutOfSecretKey(PASSWORD.toCharArray()) }
        assertTrue("$setUp", setUp is AppResult.Success)
    }

    /** The whole delete ran: every table, and the auth store is empty. */
    private fun assertTheVaultIsGone(what: String) {
        assertEquals("$what: the entries", VaultEntries.ALL, device.entries.emptied.toList())
        assertEquals("$what: the auth store", emptyMap<String, Any>(), device.prefs.onDisk())
        assertFalse("$what: a vault exists", runBlocking { device.vault.isSetupComplete().first() })
    }

    private fun newScope(dispatcher: CoroutineDispatcher) =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    /** The phone and the app's process: the vault, its entries, and the view models of the screens. */
    private inner class Device : ViewModelProvider.Factory {
        private val context: Context = RuntimeEnvironment.getApplication()

        /** The auth store. Its listeners hear no clear, as those of EncryptedSharedPreferences do not. */
        val prefs = SimulatedDiskPrefs(reportsClear = false)
        val guard = AuthStoreGuard(prefs)
        private val crypto = TestCrypto()
        private val skWrapper = InMemorySkWrapper(prefs, guard)
        private val scope = newScope(Dispatchers.IO)
        private val settings = PreferenceDataStoreFactory.create(scope = scope) {
            File(tempFolder.newFolder(), "settings.preferences_pb")
        }
        private val timings = PreferenceDataStoreFactory.create(scope = scope) {
            File(tempFolder.newFolder(), "timings.preferences_pb")
        }
        val entries = VaultEntries()
        val vault = AuthRepositoryImpl(
            dataStore = settings,
            authPrefs = prefs,
            guard = guard,
            crypto = crypto,
            vaultKeyCopies = vaultKeyCopiesOn(prefs, crypto),
            bootStamp = FakeBootStamp(context),
            keyHolder = VaultKeyHolder(),
            vaultVersionTracker = VaultVersionTracker(settings),
            syncEngine = NoSync,
            kdfMigrator = KdfMigrator(
                prefs, crypto, FixedCapacity(context), skWrapper, guard,
                vaultKeyCopiesOn(prefs, crypto), VaultKeyHolder(), FakeBootStamp(context),
            ),
            secretKeyWrapper = skWrapper,
            secretKeyHolder = SecretKeyHolder(),
            appScope = scope,
        )
        private var settingsViewModel: SettingsViewModel? = null

        /** The job of the scope of the Settings screen's view model. */
        fun settingsScope(): Job =
            checkNotNull(settingsViewModel) { "No Settings screen yet" }.viewModelScope.coroutineContext.job

        fun vaultIsGone(): Boolean = entries.emptied.size == VaultEntries.ALL.size && prefs.onDisk().isEmpty()

        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val viewModel: ViewModel = when (modelClass) {
                AuthViewModel::class.java -> newAuthViewModel(vault, FakeUnlockSettings(), settings, scope)
                SettingsViewModel::class.java ->
                    newSettingsViewModel(vault, entries, prefs, guard, scope, timings).also { settingsViewModel = it }
                SettingsSearchViewModel::class.java -> SettingsSearchViewModel(SettingsHighlightStore())
                else -> error("No $modelClass here")
            }
            return checkNotNull(modelClass.cast(viewModel))
        }
    }

    // ── what is on screen ────────────────────────────────────────────────────

    /**
     * Lets [millis] pass and notes in [seen] what every frame shows. Each frame is also laid out, as
     * the Compose test rule does between the frames it pumps: here no Choreographer frame comes to do
     * it, and the Settings screen's Scaffold composes its content only when it is measured.
     */
    private fun pass(millis: Long) = repeat((millis / FRAME_MILLIS).toInt()) {
        activity.pass(FRAME_MILLIS)
        // The window of a new dialog comes up on the main looper.
        shadowOf(Looper.getMainLooper()).idle()
        layOut()
        seen += texts()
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

    /** Waits until [condition] holds. Half a minute of real time is a deadlock guard only. */
    private fun await(what: String, meanwhile: () -> Unit = { pass(FRAME_MILLIS) }, condition: () -> Boolean) {
        val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!condition()) {
            if (System.nanoTime() > giveUp) throw AssertionError("Timed out waiting for $what, with ${texts()}")
            Thread.sleep(1)
            meanwhile()
        }
    }

    private fun awaitText(text: String) {
        await(text) { text in texts() }
        pass(1_000)
    }

    private fun texts(): List<String> = activity.texts()

    private fun ComposedActivity.texts(): List<String> = semantics().flatMap { it.texts() }

    private fun SemanticsNode.texts(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    /** The last element with [text] that takes a tap: the one in a dialog, when a dialog is open. */
    private fun button(text: String): SemanticsNode =
        activity.semantics().lastOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
            ?: throw AssertionError("No $text on screen, with ${texts()}")

    /** Taps [text] without letting time pass. */
    private fun tap(text: String) {
        val button = button(text)
        assertFalse("$text is enabled", SemanticsProperties.Disabled in button.config)
        button.config[SemanticsActions.OnClick].action!!()
    }

    private fun click(text: String) {
        tap(text)
        pass(1_000)
    }

    /** Types [text] into the field whose label starts with [label]. */
    private fun type(label: String, text: String) {
        val field = activity.semantics().lastOrNull { node ->
            SemanticsActions.SetText in node.config && node.texts().any { it.startsWith(label) }
        } ?: throw AssertionError("No field $label on screen, with ${texts()}")
        field.config[SemanticsActions.SetText].action!!(AnnotatedString(text))
        pass(1_000)
    }

    private fun routes(): List<String> = nav.currentBackStack.value.mapNotNull { it.destination.route }

    /** Each screen that comes on top from now on, as it comes, starting with the one on top now. */
    private fun NavHostController.tops(): List<String?> = mutableListOf<String?>().also { tops ->
        addOnDestinationChangedListener { _, destination, _ -> tops += destination.route }
    }

    private companion object {
        val LOCK = Screen.Lock.route
        val ONBOARDING = Screen.Onboarding.route
        val VAULT = Screen.Vault.route
        val SETTINGS = Screen.Settings.route

        const val PASSWORD = "correct horse battery"
        const val DELETE_VAULT = "Delete Vault"

        /** The first page of the sign-up. */
        const val GET_STARTED = "Get Started"
    }
}
