package com.roufsyed.onekey.feature.settings.presentation.screen

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.children
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.roufsyed.onekey.core.data.repository.AuthRepositoryImpl
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.BackgroundLockTimeout
import com.roufsyed.onekey.core.domain.model.InactivityLockTimeout
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.presentation.navigation.LockScreenBackHandler
import com.roufsyed.onekey.core.presentation.navigation.LockScreenRedirect
import com.roufsyed.onekey.core.presentation.navigation.Screen
import com.roufsyed.onekey.core.presentation.navigation.isOnTop
import com.roufsyed.onekey.core.presentation.navigation.leaveLockScreen
import com.roufsyed.onekey.core.presentation.navigation.popIfOnTop
import com.roufsyed.onekey.core.security.AuthAttemptsStore
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.security.HardwareKeyIsolationProbe
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.core.security.SP_SK_GENERATED_AT
import com.roufsyed.onekey.core.security.ScreenOffLockReceiver
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyDisableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyEnableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyRotateUseCase
import com.roufsyed.onekey.feature.secretkey.pdf.EmergencyKitPdfGenerator
import com.roufsyed.onekey.feature.secretkey.pdf.Page1Layout
import com.roufsyed.onekey.feature.secretkey.pdf.Page2Layout
import com.roufsyed.onekey.feature.secretkey.scan.bytesToCanonicalSk
import com.roufsyed.onekey.feature.secretkey.scan.formatCanonicalSkForPrint
import com.roufsyed.onekey.feature.settings.presentation.viewmodel.KitSecretKeyPreview
import com.roufsyed.onekey.feature.settings.presentation.viewmodel.SecretKeySettingsViewModel
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FakeUnlockSettings
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.NoSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.unused
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The Emergency Kit page of Settings > Security > Secret Key ([EmergencyKitSavePromptScreen]), which
 * "Download kit again" opens and which comes right after an enable or a rotate. Its printed Secret
 * Key lives in the view model of the Secret Key screen under it, as in OneKeyNavGraph, so that view
 * model outlives the page. While the page is up it follows the vault: a lock drops the printed Secret
 * Key from the view model, also when "Pick up where you left off" keeps the page under the Lock
 * screen, and the unlock reads it again. Leaving the page drops it too, but not while a second kit
 * page stays. The page right after an enable or a rotate shows the new Secret Key, and Save, Print
 * and the confirmation work as before. A page opened after a rotate that a lock interrupted shows
 * what the unlock put in the holder, and a rotation of the phone leaves the page as it was.
 *
 * The two Secret Key screens, the enable explainer, their view model, the use cases, the repository,
 * both auto-locks and [LockScreenRedirect] are the real ones, in a NavHost whose Lock and Vault
 * screens are plain texts. The doubles of AuthTestDoubles.kt stand in for the Keystore and Argon2id.
 * The tests drive the screens through their semantics, as TalkBack does. The repository and the
 * Secret Key changes work on real background threads: the tests wait for their results and never for
 * a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EmergencyKitSavePromptScreenTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()

    /** "Pick up where you left off". */
    private var keepBackStack: suspend () -> Boolean = { true }
    private var idleTimeout = InactivityLockTimeout.NEVER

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

    // -- A lock while the page is up --------------------------------------------------

    @Test fun every_lock_drops_the_printed_Secret_Key_and_the_unlock_reads_it_again() {
        startOver()
        openTheKitPage()

        val locks = mapOf<String, () -> Unit>(
            "Home" to {
                leave()
                // No Lock screen comes up in the background, so the page is still up over the locked vault.
                assertEquals("Home, in the background", listOf(VAULT, SECRET_KEY, KIT), routes())
                assertNoPrintedSecretKeyInTheViewModel("Home, in the background")
                comeBack()
            },
            "Screen off" to {
                turnScreenOff()
                leave()
                comeBack()
            },
            "Idle" to { stayIdle() },
        )
        for ((how, lockTheVault) in locks) {
            lockTheVault()
            assertEquals(how, listOf(VAULT, SECRET_KEY, KIT, LOCK), routes())
            assertNoPrintedSecretKeyInTheViewModel(how)

            unlock()
            assertEquals(how, listOf(VAULT, SECRET_KEY, KIT), routes())
            assertKitPage(saved = false, confirmed = false)
        }

        // Save, Print and the confirmation work after those locks.
        saveKit()
        assertEquals("The kit", listOf(printedSecretKey()), device.kits())
        assertTrue("$seen", KIT_SAVED in seen)
        click(PRINT)
        awaitText(PRINT_SOON)
        confirm()
        assertKitPage(saved = true, confirmed = true)
    }

    @Test fun a_lock_drops_the_printed_Secret_Key_also_while_the_page_stays_up_and_the_open_vault_brings_it_back() {
        startOver()
        openTheKitPage()
        // The Lock screen waits for the setting, so the page is still up when the vault opens again.
        val setting = CompletableDeferred<Boolean>()
        keepBackStack = { setting.await() }

        lock()
        pass(1_000)
        assertEquals("Locked", listOf(VAULT, SECRET_KEY, KIT), routes())
        assertEquals("Locked", KitSecretKeyPreview.NotLoaded, secretKeyViewModel().kitSecretKeyPreview.value)
        val locked = texts()
        assertFalse("Locked: the printed Secret Key, got $locked", printedSecretKey() in locked)
        assertTrue("Locked: why there is none, got $locked", KitSecretKeyPreview.NotLoaded.message in locked)
        assertFalse("Locked: Save PDF", isEnabled(SAVE))

        openVault()
        setting.complete(true)
        pass(1_000)

        assertEquals("Open again", listOf(VAULT, SECRET_KEY, KIT), routes())
        assertKitPage(saved = false, confirmed = false)
        saveKit()
        assertEquals("The kit", listOf(printedSecretKey()), device.kits())
    }

    // -- Leaving the page -------------------------------------------------------------

    @Test fun leaving_the_page_drops_the_printed_Secret_Key() {
        startOver()
        openTheKitPage()

        assertTrue("Back is handled", activity.pressBack())
        pass(1_000)
        assertTrue("${texts()}", LEAVE_QUESTION in texts())
        click(LEAVE_ANYWAY)
        assertEquals("Back", listOf(VAULT, SECRET_KEY), routes())
        assertEquals("Back", KitSecretKeyPreview.Loading, secretKeyViewModel().kitSecretKeyPreview.value)

        click(DOWNLOAD_AGAIN)
        assertKitPage(saved = false, confirmed = false)
        saveKit()
        confirm()
        assertKitPage(saved = true, confirmed = true)
        click(DONE)
        assertEquals("Done", listOf(VAULT, SECRET_KEY), routes())
        assertEquals("Done", KitSecretKeyPreview.Loading, secretKeyViewModel().kitSecretKeyPreview.value)
    }

    /**
     * A second "Download kit again" that reaches the Secret Key screen while it still fades out
     * under the first kit page opens a second kit page over the first. Both pages take the view
     * model of the Secret Key screen, so a page that goes leaves the printed Secret Key to the page
     * that stays: when the first page goes under the second, and when Back on the second brings
     * the first back.
     */
    @Test fun a_kit_page_that_goes_leaves_the_printed_Secret_Key_to_the_kit_page_that_stays() {
        startOver()
        button(DOWNLOAD_AGAIN).config[SemanticsActions.OnClick].action!!()
        pass(4 * FRAME_MILLIS)
        assertEquals("The first kit page comes in", listOf(VAULT, SECRET_KEY, KIT), routes())
        click(DOWNLOAD_AGAIN)

        assertEquals("Two kit pages", listOf(VAULT, SECRET_KEY, KIT, KIT), routes())
        assertKitPage(saved = false, confirmed = false)

        assertTrue("Back is handled", activity.pressBack())
        pass(1_000)
        click(LEAVE_ANYWAY)
        assertEquals("Back to the first kit page", listOf(VAULT, SECRET_KEY, KIT), routes())
        assertKitPage(saved = false, confirmed = false)

        saveKit()
        assertEquals("The kit", listOf(printedSecretKey()), device.kits())
        confirm()
        click(DONE)
        assertEquals("Done", listOf(VAULT, SECRET_KEY), routes())
        assertEquals("Done", KitSecretKeyPreview.Loading, secretKeyViewModel().kitSecretKeyPreview.value)
    }

    // -- Right after an enable or a rotate --------------------------------------------

    @Test fun right_after_an_enable_the_page_shows_the_new_Secret_Key_and_saves_it() {
        startOver(withSecretKey = false)
        click(ENABLE)
        click(CONTINUE)
        type(MASTER_PASSWORD, PASSWORD)

        click(CONFIRM_ENABLE)

        assertThePageOfTheNewSecretKeyWorks()
    }

    @Test fun right_after_a_rotate_the_page_shows_the_new_Secret_Key_and_saves_it() {
        startOver()
        click(ROTATE)
        type(MASTER_PASSWORD, PASSWORD)
        seen.clear()

        click(CONFIRM_ROTATE)

        assertThePageOfTheNewSecretKeyWorks()
        assertNotEquals("A new Secret Key", printed(OLD_SECRET_KEY), printedSecretKey())
        assertFalse("The old Secret Key on the page", printed(OLD_SECRET_KEY) in seen)
    }

    /**
     * A rotate that a lock interrupted leaves the holder of the locked vault empty, and the next
     * unlock puts in it what it can read: the new Secret Key, or none when the read fails, as a PIN
     * or biometric unlock allows. With "Pick up where you left off" on, the view model of the Secret
     * Key screen, under the Lock screen, still got the rotate's result. The page opened after the
     * unlock shows what the holder holds, not that result.
     */
    @Test fun a_page_opened_after_a_rotate_that_a_lock_interrupted_shows_what_the_unlock_put_in_the_holder() {
        for (keep in listOf(true, false)) for (readable in listOf(true, false)) {
            val case = "Kept: $keep, Secret Key read at the unlock: $readable"
            startOver()
            keepBackStack = { keep }
            val viewModel = secretKeyViewModel()
            click(ROTATE)
            type(MASTER_PASSWORD, PASSWORD)
            device.crypto.derivationGate.holdNext()
            click(CONFIRM_ROTATE)
            device.crypto.derivationGate.awaitHeld()

            lock()
            pass(1_000)
            assertEquals(case, if (keep) listOf(VAULT, SECRET_KEY, LOCK) else listOf(LOCK), routes())
            device.crypto.derivationGate.release()
            // Once the rotate has ended, the view model saves the time of the new Secret Key, and
            // then it is no longer busy.
            await("the end of the rotate") { device.prefs.contains(SP_SK_GENERATED_AT) && !viewModel.isBusy.value }
            pass(1_000)

            if (readable) openVault() else openVaultWithoutTheSecretKey()
            leaveTheLockScreen()
            if (!keep) {
                nav.navigate(SECRET_KEY)
                pass(1_000)
            }
            click(DOWNLOAD_AGAIN)

            assertEquals(case, listOf(VAULT, SECRET_KEY, KIT), routes())
            assertNotEquals("$case: a new Secret Key", printed(OLD_SECRET_KEY), printedSecretKey())
            if (readable) {
                assertKitPage(saved = false, confirmed = false)
            } else {
                assertEquals(case, KitSecretKeyPreview.NotLoaded, secretKeyViewModel().kitSecretKeyPreview.value)
                val texts = texts()
                assertFalse("$case: the printed Secret Key, got $texts", printedSecretKey() in texts)
                assertTrue("$case: why there is none, got $texts", KitSecretKeyPreview.NotLoaded.message in texts)
                assertFalse("$case: Save PDF", isEnabled(SAVE))
            }
        }
    }

    // -- A rotation of the phone ------------------------------------------------------

    @Test fun a_rotation_of_the_phone_keeps_the_page_as_it_was() {
        startOver()
        openTheKitPage()
        saveKit()
        confirm()

        activity.rotate()
        pass(1_000)
        assertEquals("Open", listOf(VAULT, SECRET_KEY, KIT), routes())
        assertKitPage(saved = true, confirmed = true)

        lock()
        pass(1_000)
        activity.rotate()
        pass(1_000)
        assertEquals("Locked", listOf(VAULT, SECRET_KEY, KIT, LOCK), routes())
        assertNoPrintedSecretKeyInTheViewModel("Locked, after a rotation")

        unlock()
        activity.rotate()
        pass(1_000)
        assertEquals("Open again", listOf(VAULT, SECRET_KEY, KIT), routes())
        assertKitPage(saved = true, confirmed = true)
    }

    // -- What the user does -----------------------------------------------------------

    /** Settings > Security > Secret Key > "Download kit again". */
    private fun openTheKitPage() {
        click(DOWNLOAD_AGAIN)
        assertEquals(listOf(VAULT, SECRET_KEY, KIT), routes())
        assertKitPage(saved = false, confirmed = false)
    }

    /** Taps Save PDF and picks [KIT_PLACE]. The file picker takes the app to the background meanwhile. */
    private fun saveKit() {
        val written = device.kits().size
        val request = openPicker(SAVE)
        leave()
        activity.activity.answer(request, KIT_PLACE)
        comeBack()
        await("the kit") { device.kits().size > written && texts().any { it.startsWith(LAST_SAVED) } }
        pass(1_000)
    }

    /** Taps [button] and returns the number under which the file picker that it opens has to answer. */
    private fun openPicker(button: String): Int {
        click(button)
        return checkNotNull(shadowOf(activity.activity).nextStartedActivityForResult) { "No file picker" }.requestCode
    }

    /** The file picker's answer to [request]: the picked [place]. */
    private fun ComponentActivity.answer(request: Int, place: Uri) {
        val known = activityResultRegistry.dispatchResult(request, Activity.RESULT_OK, Intent().setData(place))
        assertTrue("The activity knows the request", known)
    }

    /** Ticks "I have saved my Emergency Kit somewhere safe." */
    private fun confirm() {
        checkbox().config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    private fun leave() {
        activity.leave()
        device.process.goToTheBackground()
        pass(1_000)
    }

    private fun comeBack() {
        screen(on = true)
        device.process.comeToTheForeground()
        activity.comeBack()
        pass(1_000)
    }

    private fun turnScreenOff() {
        screen(on = false)
        main.scheduler.runCurrent()
    }

    private fun screen(on: Boolean) {
        shadowOf(device.context.getSystemService(PowerManager::class.java)).turnScreenOn(on)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun stayIdle() {
        idleTimeout = InactivityLockTimeout.THIRTY_SECONDS
        // The timer read the setting when the vault opened. The end of a hold starts it again.
        device.autoLock.acquireInactivitySuppression()
        device.autoLock.releaseInactivitySuppression()
        activity.pass(30_000)
        pass(1_000)
        idleTimeout = InactivityLockTimeout.NEVER
    }

    private fun lock() = assertTrue(runBlocking { device.vault.lock() } is AppResult.Success)

    private fun openVault() {
        val result = runBlocking { device.vault.unlockWithPassword(PASSWORD.toCharArray()) }
        assertTrue("$result", result is AppResult.Success)
    }

    /**
     * Opens the vault as a biometric unlock does whose read of the Secret Key fails: the vault
     * opens all the same, and the holder stays empty.
     */
    private fun openVaultWithoutTheSecretKey() {
        device.skWrapper.onUnwrap = {
            device.skWrapper.onUnwrap = null
            throw IllegalStateException("No Keystore in this test")
        }
        val result = runBlocking { device.vault.unlockWithBiometric() }
        assertTrue("$result", result is AppResult.Success)
        assertFalse("A Secret Key in the holder", device.secretKeyHolder.isPresent())
    }

    /** Unlocks with the master password, and leaves the Lock screen as its unlock does. */
    private fun unlock() {
        openVault()
        leaveTheLockScreen()
    }

    private fun leaveTheLockScreen() {
        nav.leaveLockScreen(keepBackStack = runBlocking { keepBackStack() })
        pass(1_000)
    }

    // -- The app ----------------------------------------------------------------------

    /**
     * A new phone whose vault is open, with "Pick up where you left off" on, and 1Key on Settings >
     * Security > Secret Key. The vault has [OLD_SECRET_KEY], or, without [withSecretKey], no Secret Key:
     * its user skipped it at sign-up.
     */
    private fun startOver(withSecretKey: Boolean = true) {
        if (::activity.isInitialized) activity.close()
        keepBackStack = { true }
        seen.clear()
        device = Device(withSecretKey)
        show()
    }

    /** Opens the app on the Vault screen and goes to the Secret Key screen. */
    private fun show() {
        screen(on = true)
        device.process.comeToTheForeground()
        activity = ComposedActivity(main, onFrame = { seen += it.texts() }) {
            val controller = rememberNavController()
            SideEffect { nav = controller }
            LockScreenRedirect(
                navController = controller,
                vaultOpen = device.vault.isUnlocked(),
                vaultExists = remember { device.vault.isSetupComplete() },
                signUpState = { error("No sign-up in this test") },
                keepBackStack = { keepBackStack() },
            )
            NavHost(controller, startDestination = VAULT) {
                composable(LOCK) {
                    LockScreenBackHandler(controller, leaveApp = {})
                    Text(LOCK)
                }
                composable(VAULT) { Text(VAULT) }
                // As in OneKeyNavGraph.
                composable(SECRET_KEY) { entry ->
                    SettingsSecretKeyScreen(
                        onBack = { controller.popIfOnTop(entry) },
                        onNavigateToEnableExplainer = { controller.navigate(EXPLAINER) },
                        onNavigateToSaveKitPrompt = { controller.navigate(KIT) },
                        vm = viewModel<SecretKeySettingsViewModel>(entry, factory = device),
                    )
                }
                composable(EXPLAINER) { entry ->
                    val vm = viewModelOfTheSecretKeyScreen(controller, entry)
                    SecretKeyEnableExplainerScreen(
                        onContinue = {
                            if (controller.isOnTop(entry)) {
                                vm.markEnableRequested()
                                controller.popBackStack()
                            }
                        },
                        onCancel = { controller.popIfOnTop(entry) },
                    )
                }
                composable(KIT) { entry ->
                    EmergencyKitSavePromptScreen(
                        onDone = { controller.popIfOnTop(entry) },
                        onBack = { controller.popIfOnTop(entry) },
                        vm = viewModelOfTheSecretKeyScreen(controller, entry),
                    )
                }
            }
        }
        nav.navigate(SECRET_KEY)
        pass(1_000)
    }

    /** The view model of the Secret Key screen, for a screen over it, as OneKeyNavGraph gives it one. */
    @Composable
    private fun viewModelOfTheSecretKeyScreen(
        controller: NavController,
        entry: NavBackStackEntry,
    ): SecretKeySettingsViewModel {
        val secretKeyScreen = remember(entry) { controller.getBackStackEntry(SECRET_KEY) }
        return viewModel(secretKeyScreen, factory = device)
    }

    /** The view model that the Secret Key screen shares with the screens over it. */
    private fun secretKeyViewModel(): SecretKeySettingsViewModel =
        ViewModelProvider(nav.getBackStackEntry(SECRET_KEY), device)[SecretKeySettingsViewModel::class.java]

    private fun newScope(dispatcher: CoroutineDispatcher) =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    /**
     * The phone and the app's process, with a vault that is open: with [OLD_SECRET_KEY] when
     * [withSecretKey], and without a Secret Key otherwise.
     */
    private inner class Device(withSecretKey: Boolean) : ViewModelProvider.Factory {
        val context: Context = RuntimeEnvironment.getApplication()
        val prefs = SimulatedDiskPrefs()
        private val guard = AuthStoreGuard(prefs)
        val crypto = TestCrypto()
        val skWrapper = InMemorySkWrapper(prefs, guard)
        private val scope = newScope(Dispatchers.IO)
        private val settings = PreferenceDataStoreFactory.create(scope = scope) {
            File(tempFolder.newFolder(), "settings.preferences_pb")
        }
        private val keyHolder = VaultKeyHolder()
        val secretKeyHolder = SecretKeyHolder()
        private val migrator = KdfMigrator(
            prefs, crypto, FixedCapacity(context), skWrapper, guard,
            vaultKeyCopiesOn(prefs, crypto), keyHolder, FakeBootStamp(context),
        )
        val vault: AuthRepository = AuthRepositoryImpl(
            dataStore = settings,
            authPrefs = prefs,
            guard = guard,
            crypto = crypto,
            vaultKeyCopies = vaultKeyCopiesOn(prefs, crypto),
            bootStamp = FakeBootStamp(context),
            keyHolder = keyHolder,
            vaultVersionTracker = VaultVersionTracker(settings),
            syncEngine = NoSync,
            kdfMigrator = migrator,
            secretKeyWrapper = skWrapper,
            secretKeyHolder = secretKeyHolder,
            appScope = scope,
        )
        val process = Process()
        val autoLock = AutoLockManager(vault, LockSettings(), process.lifecycle)
        private val writes = CopyOnWriteArrayList<ByteArrayOutputStream>()

        init {
            ScreenOffLockReceiver(context, vault, keyHolder, newScope(main)).register()
            shadowOf(context.contentResolver).registerOutputStreamSupplier(KIT_PLACE) {
                ByteArrayOutputStream().also { writes += it }
            }
            val signUp = runBlocking {
                if (withSecretKey) {
                    vault.setupMasterPasswordWithSecretKey(PASSWORD.toCharArray(), OLD_SECRET_KEY.copyOf())
                } else {
                    vault.setupMasterPasswordOptingOutOfSecretKey(PASSWORD.toCharArray())
                }
            }
            assertTrue("sign-up: $signUp", signUp is AppResult.Success)
        }

        /** What was written to [KIT_PLACE], one text for each time it was opened. */
        fun kits(): List<String> = writes.map { it.toString() }

        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            check(modelClass == SecretKeySettingsViewModel::class.java) { "No $modelClass here" }
            val viewModel = SecretKeySettingsViewModel(
                authRepository = vault,
                enableUseCase = SecretKeyEnableUseCase(migrator, secretKeyHolder, skWrapper, keyHolder),
                disableUseCase = SecretKeyDisableUseCase(migrator, secretKeyHolder),
                rotateUseCase = SecretKeyRotateUseCase(migrator, secretKeyHolder, skWrapper, keyHolder),
                wrapper = skWrapper,
                holder = secretKeyHolder,
                pdfGenerator = PlainKitPdfGenerator(),
                authAttemptsStore = AuthAttemptsStore(),
                lockReasonStore = LockReasonStore(FakeUnlockSettings(), scope),
                hardwareKeyIsolationProbe = HardwareKeyIsolationProbe(crypto, scope),
                autoLockManager = autoLock,
                authPrefs = prefs,
                authStoreGuard = guard,
            )
            return checkNotNull(modelClass.cast(viewModel))
        }
    }

    /** Stands in for ProcessLifecycleOwner. */
    private class Process : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
        override val lifecycle: Lifecycle get() = registry

        fun comeToTheForeground() {
            registry.currentState = Lifecycle.State.STARTED
        }

        fun goToTheBackground() {
            registry.currentState = Lifecycle.State.CREATED
        }
    }

    /** The app's default for the background, and [idleTimeout]. */
    private inner class LockSettings : AppPreferencesRepository by unused() {
        override fun getBackgroundLockTimeout(): Flow<BackgroundLockTimeout> = flowOf(BackgroundLockTimeout.IMMEDIATE)
        override fun getInactivityLockTimeout(): Flow<InactivityLockTimeout> = flow { emit(idleTimeout) }
    }

    /** Writes the line with the Secret Key in place of a PDF: Robolectric cannot render one. */
    private class PlainKitPdfGenerator : EmergencyKitPdfGenerator() {
        override fun writePdf(page1: Page1Layout, page2: Page2Layout): ByteArray =
            page1.secretKeyLine.text.toByteArray()
    }

    // -- What is on screen ------------------------------------------------------------

    /** The Secret Key of the vault, as the kit prints it. */
    private fun printedSecretKey(): String = printed(checkNotNull(device.skWrapper.unwrap()) { "No Secret Key" })

    private fun printed(secretKey: ByteArray): String = formatCanonicalSkForPrint(bytesToCanonicalSk(secretKey))

    /** The kit page with the vault's Secret Key, ready to save, which the view model holds too. */
    private fun assertKitPage(saved: Boolean, confirmed: Boolean) {
        val texts = texts()
        assertTrue("The kit page, got $texts", CONFIRM in texts)
        assertTrue("The Secret Key, got $texts", printedSecretKey() in texts)
        assertEquals(
            "The printed Secret Key in the view model",
            KitSecretKeyPreview.Loaded(printedSecretKey()),
            secretKeyViewModel().kitSecretKeyPreview.value,
        )
        assertTrue("Save PDF", isEnabled(SAVE))
        assertEquals("Saved, got $texts", saved, texts.any { it.startsWith(LAST_SAVED) })
        assertEquals("Confirmed", ToggleableState(confirmed), checkbox().config[SemanticsProperties.ToggleableState])
        assertEquals("Done", saved && confirmed, isEnabled(DONE))
    }

    /**
     * The page that an enable or a rotate opens shows the new Secret Key. Save writes it, Print
     * answers, and once the kit is confirmed Done closes the page, which drops the printed Secret Key.
     */
    private fun assertThePageOfTheNewSecretKeyWorks() {
        await("the kit page") { routes().lastOrNull() == KIT }
        pass(1_000)
        assertEquals(listOf(VAULT, SECRET_KEY, KIT), routes())
        assertKitPage(saved = false, confirmed = false)

        saveKit()
        assertEquals("The kit", listOf(printedSecretKey()), device.kits())
        click(PRINT)
        awaitText(PRINT_SOON)
        confirm()
        assertKitPage(saved = true, confirmed = true)

        click(DONE)
        assertEquals(listOf(VAULT, SECRET_KEY), routes())
        assertEquals(KitSecretKeyPreview.Loading, secretKeyViewModel().kitSecretKeyPreview.value)
    }

    /** The view model of the Secret Key screens holds no printed Secret Key. */
    private fun assertNoPrintedSecretKeyInTheViewModel(case: String) {
        val preview = secretKeyViewModel().kitSecretKeyPreview.value
        assertFalse("$case: the printed Secret Key in the view model", preview is KitSecretKeyPreview.Loaded)
    }

    /**
     * Lets [millis] pass and notes in [seen] what every frame shows. Each frame is also laid out, as
     * the Compose test rule does between the frames it pumps: here no Choreographer frame comes to do
     * it, and the screens' Scaffolds compose their content only when they are measured.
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

    private fun isEnabled(button: String): Boolean = SemanticsProperties.Disabled !in button(button).config

    /** The kit page's "I have saved my Emergency Kit somewhere safe." box. */
    private fun checkbox(): SemanticsNode =
        activity.semantics().single { SemanticsProperties.ToggleableState in it.config }

    private fun click(text: String) {
        assertTrue("$text is enabled", isEnabled(text))
        button(text).config[SemanticsActions.OnClick].action!!()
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

    private companion object {
        val LOCK = Screen.Lock.route
        val VAULT = Screen.Vault.route
        val SECRET_KEY = Screen.SettingsSecretKey.route
        val EXPLAINER = Screen.SettingsSecretKeyEnableExplainer.route
        val KIT = Screen.SettingsSecretKeyEmergencyKit.route

        const val PASSWORD = "correct horse battery"
        val OLD_SECRET_KEY = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 3 + 5).toByte() }
        val KIT_PLACE: Uri = Uri.parse("content://files.test/kit.pdf")

        // The Secret Key screen, the explainer and their dialogs. The buttons that confirm a change
        // show an icon and then their text, which starts with two spaces.
        const val ENABLE = "Enable Secret Key"
        const val CONTINUE = "Continue"
        const val ROTATE = "Rotate Secret Key"
        const val MASTER_PASSWORD = "Master password"
        const val CONFIRM_ENABLE = "  Enable Secret Key"
        const val CONFIRM_ROTATE = "  Rotate Secret Key"
        const val DOWNLOAD_AGAIN = "Download kit again"

        // The kit page
        const val SAVE = "Save PDF"
        const val PRINT = "Print"
        const val DONE = "Done"
        const val CONFIRM = "I have saved my Emergency Kit somewhere safe."
        const val LAST_SAVED = "Last saved on this device: "
        const val KIT_SAVED = "Emergency Kit saved"
        const val PRINT_SOON = "Print support is coming soon. Save the PDF for now."
        const val LEAVE_QUESTION = "Leave without saving?"
        const val LEAVE_ANYWAY = "Leave anyway"
    }
}
