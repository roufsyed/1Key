package com.roufsyed.onekey.feature.auth.presentation.screen

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Parcelable
import android.os.PowerManager
import android.util.SparseArray
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.roufsyed.onekey.core.data.repository.AuthRepositoryImpl
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.BackgroundLockTimeout
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.InactivityLockTimeout
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import com.roufsyed.onekey.core.domain.usecase.InMemoryCredentialRepository
import com.roufsyed.onekey.core.presentation.navigation.LockScreenBackHandler
import com.roufsyed.onekey.core.presentation.navigation.LockScreenRedirect
import com.roufsyed.onekey.core.presentation.navigation.Screen
import com.roufsyed.onekey.core.presentation.navigation.leaveLockScreen
import com.roufsyed.onekey.core.presentation.navigation.openSecretKeyScanner
import com.roufsyed.onekey.core.security.AuthAttemptsStore
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.security.HardwareKeyIsolationProbe
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.core.security.SP_SETUP_COMPLETE
import com.roufsyed.onekey.core.security.ScreenOffLockReceiver
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthViewModel
import com.roufsyed.onekey.feature.importexport.domain.EncryptedParseResult
import com.roufsyed.onekey.feature.importexport.domain.FailedEntry
import com.roufsyed.onekey.feature.importexport.domain.ParsedImport
import com.roufsyed.onekey.feature.importexport.domain.VaultImporter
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
import com.roufsyed.onekey.testing.newAuthViewModel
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
import kotlinx.coroutines.flow.emitAll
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
import org.junit.Assert.assertNull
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.ObjectOutputStream
import java.io.OutputStream
import java.io.Serializable
import java.lang.reflect.Modifier
import java.security.KeyStoreException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The last two pages of a sign-up on [OnboardingScreen], the Emergency Kit and "Your vault is ready":
 * which of them a set-up ends on, and what a lock, a restart of the app and a rotation make of them.
 * Both need the open vault, so a lock covers them with the Lock screen, and the unlock has to bring
 * the page back as it was, with the Secret Key. LockScreenRedirectTest covers the orders in which a
 * lock and the end of a sign-up can come. Also the scanner that a restore's Secret Key dialog opens,
 * before there is a vault, and what "Your vault is ready" says after a restore that could not bring
 * back everything.
 *
 * It also covers the Secret Key step before them, whose two buttons need the master password that
 * the view model keeps from the password step: after a rotation, after Android closed the app, after
 * a set-up that failed, and when they are tapped twice.
 *
 * The screen, its view models, the repository, both auto-locks and [LockScreenRedirect] are the real
 * ones, in a NavHost whose Lock, Vault and scanner screens are plain texts. The doubles of
 * AuthTestDoubles.kt stand in for the Keystore and Argon2id. The tests drive the pages through their
 * semantics, as TalkBack does. The repository works on real background threads: the tests wait for
 * its results and never for a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OnboardingScreenTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()

    /** "Pick up where you left off". */
    private var keepBackStack: suspend () -> Boolean = { false }
    private var idleTimeout = InactivityLockTimeout.NEVER

    /** What the backup file that a restore picks turns out to be, with a Secret Key for it or without. */
    private var backup: (secretKey: ByteArray?) -> EncryptedParseResult = { EMPTY_BACKUP }

    /** Holds back the stored answer to whether a vault exists, until it is complete. */
    private var storedAnswer = CompletableDeferred(Unit)

    /** Holds back a restore with a Secret Key after it made the vault, until it is complete. */
    private var entriesRestored = CompletableDeferred(Unit)

    /** The WebAuthn ids of the passkeys that the vault refuses to save in a restore. */
    private var refusedPasskeys = emptySet<Int>()

    private lateinit var device: Device
    private lateinit var app: App
    private lateinit var activity: ComposedActivity
    private lateinit var nav: NavHostController

    /** Every text that was on screen in any frame since the test last cleared it. */
    private val seen = mutableSetOf<String>()

    /** Each set-up of the Secret Key step since the test began or started over, in order. */
    private val setUps = CopyOnWriteArrayList<SetUp>()

    @Before fun setUp() {
        Dispatchers.setMain(main)
        device = Device()
        app = App()
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
    }

    // ── locks ────────────────────────────────────────────────────────────────

    @Test fun every_lock_covers_the_kit_page_and_the_unlock_returns_to_it_as_it_was() {
        signUpWithSecretKey()
        saveKit()
        click(CONFIRM)
        assertKitPage(saved = true, confirmed = true)
        seen.clear()

        val locks = mapOf<String, () -> Unit>(
            "Home" to {
                leave()
                comeBack()
            },
            "Screen off" to {
                turnScreenOff()
                leave()
                comeBack()
            },
            "Idle" to { stayIdle() },
        )
        for ((how, lock) in locks) for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            lock()
            assertEquals("$how, kept: $keep", listOf(ONBOARDING, LOCK), routes())
            assertFalse("$how: the printed Secret Key is gone", kitPreview() is KitSecretKeyPreview.Loaded)

            unlock()
            assertEquals("$how, kept: $keep", listOf(ONBOARDING), routes())
            assertKitPage(saved = true, confirmed = true)
        }
        assertNoStepShowed()

        click(FINISH)
        click(OPEN_VAULT)
        assertEquals(listOf(VAULT), routes())
    }

    /** Auto-lock locks a vault that opens in the background at once, before the sign-up is done. */
    @Test fun a_sign_up_that_was_left_while_it_made_the_vault_goes_on_with_the_kit_page_after_the_unlock() {
        show()
        goToTheSecretKeyStep()
        device.crypto.derivationGate.holdNext()
        click(SAVE_AND_CONTINUE)
        device.crypto.derivationGate.awaitHeld()

        leave()
        device.crypto.derivationGate.release()
        await("the end of the set-up") { signUp().state.value == AuthUiState.SetupComplete }
        pass(1_000)
        assertFalse("Open", app.isOpen())
        assertEquals("In the background", listOf(ONBOARDING), routes())
        comeBack()
        assertEquals("After the return", listOf(ONBOARDING, LOCK), routes())

        unlock()
        assertKitPage(saved = false, confirmed = false)
    }

    @Test fun the_kit_page_reads_the_Secret_Key_again_when_it_never_left_the_screen() {
        signUpWithSecretKey()
        // The Lock screen waits for the setting, so the page is still up when the vault opens again.
        val setting = CompletableDeferred<Boolean>()
        keepBackStack = { setting.await() }
        lock()
        pass(1_000)
        assertEquals("Locked", listOf(ONBOARDING), routes())
        assertTrue("${texts()}", LOADING in texts())
        assertFalse("Save", isEnabled(SAVE))

        openVault()
        setting.complete(true)
        pass(1_000)

        assertEquals("Open again", listOf(ONBOARDING), routes())
        assertKitPage(saved = false, confirmed = false)
        saveKit()
    }

    @Test fun every_lock_covers_the_ready_page_too_and_the_unlock_returns_to_it() {
        for (withSecretKey in listOf(false, true)) {
            startOver()
            if (withSecretKey) {
                signUpWithSecretKey()
                saveKit()
                click(CONFIRM)
                click(FINISH)
                assertFalse("The printed Secret Key after the kit page", kitPreview() is KitSecretKeyPreview.Loaded)
            } else {
                signUpWithoutSecretKey()
                assertFalse("The kit page of a vault without a Secret Key", KIT_PAGE in seen)
            }
            assertTrue("${texts()}", READY_PAGE in texts())
            seen.clear()

            for (keep in listOf(false, true)) {
                keepBackStack = { keep }
                leave()
                comeBack()
                assertEquals("Secret Key: $withSecretKey, kept: $keep", listOf(ONBOARDING, LOCK), routes())
                if (withSecretKey) {
                    assertFalse("The printed Secret Key while locked", kitPreview() is KitSecretKeyPreview.Loaded)
                }

                unlock()
                assertEquals("Secret Key: $withSecretKey, kept: $keep", listOf(ONBOARDING), routes())
                assertTrue("${texts()}", READY_PAGE in texts())
            }
            assertFalse("Secret Key: $withSecretKey, the kit page", KIT_PAGE in seen)
            assertNoStepShowed()
        }
    }

    @Test fun back_on_the_kit_page_still_asks_before_it_leaves_after_an_unlock() {
        signUpWithSecretKey()
        leave()
        comeBack()
        unlock()

        assertTrue("Back is handled", activity.pressBack())
        pass(1_000)
        assertTrue("${texts()}", LEAVE_QUESTION in texts())
        click("Continue saving")
        assertFalse("${texts()}", LEAVE_QUESTION in texts())
        assertKitPage(saved = false, confirmed = false)

        activity.pressBack()
        pass(1_000)
        click("Leave anyway")
        assertTrue("${texts()}", READY_PAGE in texts())
    }

    // ── an activity or an app that Android closed ────────────────────────────

    @Test fun after_a_restart_the_unlock_returns_to_the_kit_page_as_it_was() {
        for (keep in listOf(false, true)) {
            startOver()
            keepBackStack = { keep }
            signUpWithSecretKey()
            saveKit()
            click(CONFIRM)

            leave()
            reopen()
            assertEquals("Kept: $keep", listOf(ONBOARDING, LOCK), routes())

            unlock()
            assertEquals("Kept: $keep", listOf(ONBOARDING), routes())
            assertKitPage(saved = true, confirmed = true)
        }
    }

    @Test fun after_a_restart_on_the_Lock_screen_the_unlock_returns_to_the_kit_page_too() {
        for (keep in listOf(false, true)) {
            startOver()
            keepBackStack = { keep }
            signUpWithSecretKey()
            leave()
            comeBack()

            leave()
            restart()
            assertEquals("Kept: $keep", listOf(ONBOARDING, LOCK), routes())

            unlock()
            learnWhetherAVaultExists()
            assertNoStepShowed()
            assertEquals("Kept: $keep", listOf(ONBOARDING), routes())
            assertKitPage(saved = false, confirmed = false)
        }
    }

    /** A set-up that has begun is finished even without its screen, which "Don't keep activities" closes. */
    @Test fun a_sign_up_that_comes_back_before_its_vault_is_made_goes_on_with_the_kit_page() {
        show()
        goToTheSecretKeyStep()
        device.crypto.derivationGate.holdNext()
        click(SAVE_AND_CONTINUE)
        device.crypto.derivationGate.awaitHeld()

        leave()
        restart(wholeApp = false)
        learnWhetherAVaultExists()
        // There is no vault yet, and the master password went with the activity's view model.
        assertTrue("There is no vault yet, got ${texts()}", PASSWORD_STEP in texts())
        device.crypto.derivationGate.release()
        await("the vault", meanwhile = {}) { app.isOpen() }
        pass(1_000)

        assertFalse("${texts()}", PASSWORD_STEP in texts())
        assertFalse("The Secret Key step", SECRET_KEY_STEP in seen)
        assertKitPage(saved = false, confirmed = false)
        // The closed activity's view model zeroed its password while the set-up waited to read it.
        assertTheVaultOpensWith(PASSWORD)
    }

    /**
     * The user of the new activity can type the master password again, and so reach the Secret Key
     * step with a Secret Key of its own, before the old activity's set-up has made the vault.
     */
    @Test fun a_sign_up_that_comes_back_drops_a_password_typed_again_once_its_vault_is_made() {
        show()
        goToTheSecretKeyStep()
        val first = secretKeyOnTheStep()
        device.crypto.derivationGate.holdNext()
        click(SAVE_AND_CONTINUE)
        device.crypto.derivationGate.awaitHeld()

        leave()
        restart(wholeApp = false)
        learnWhetherAVaultExists()
        enterPassword()
        click(CREATE_VAULT)
        val second = secretKeyOnTheStep()
        assertNotEquals("The new activity's Secret Key", first, second)
        val typedAgain = checkNotNull(pendingMasterPasswordOf(signUp()))
        device.crypto.derivationGate.release()
        await("the vault", meanwhile = {}) { app.isOpen() }
        pass(1_000)

        assertFalse("${texts()}", SECRET_KEY_STEP in texts())
        assertKitPage(saved = false, confirmed = false)
        assertEquals("The Secret Key saved", first, printedSecretKey())
        assertTrue("The password typed again is zeroed", typedAgain.isZeroed())
        assertNull("and dropped", pendingMasterPasswordOf(signUp()))
        assertEquals("Set-ups", listOf(PASSWORD), setUps.map { it.typed })
        assertTheVaultOpensWith(PASSWORD)
    }

    @Test fun after_a_restart_a_sign_up_with_no_kit_left_to_confirm_hands_over_to_the_vault() {
        val signUps = mapOf<String, () -> Unit>(
            "Confirmed kit" to {
                signUpWithSecretKey()
                saveKit()
                click(CONFIRM)
                click(FINISH)
            },
            "No Secret Key" to { signUpWithoutSecretKey() },
        )
        for ((which, signUp) in signUps) for (keep in listOf(false, true)) {
            startOver()
            keepBackStack = { keep }
            signUp()

            leave()
            reopen()
            assertEquals("$which, kept: $keep", if (keep) listOf(VAULT, LOCK) else listOf(LOCK), routes())
            assertFalse("$which: the kit page", KIT_PAGE in seen)

            unlock()
            assertEquals("$which, kept: $keep", listOf(VAULT), routes())
        }
    }

    @Test fun the_kit_page_takes_the_file_pickers_answer_when_only_the_activity_was_closed() {
        signUpWithSecretKey()
        val request = openPicker(SAVE)
        leave()
        assertTrue("The picker keeps the vault open", app.isOpen())

        reopen(wholeApp = false) { it.answer(request, KIT_PLACE) }
        awaitText(SAVE_AGAIN)

        assertEquals(listOf(ONBOARDING), routes())
        assertEquals(listOf(printedSecretKey()), device.kits())
        assertKitPage(saved = true, confirmed = false)
        assertFalse("The Lock screen", LOCK in seen)
        leave()
        assertFalse("The picker no longer keeps the vault open", app.isOpen())
    }

    @Test fun a_sign_up_that_hands_over_ends_a_file_pickers_hold_on_auto_lock() {
        signUpWithoutSecretKey()
        app.autoLock.suppressForPicker()
        leave()
        assertTrue("The picker keeps the vault open", app.isOpen())

        reopen(wholeApp = false)

        assertEquals(listOf(VAULT), routes())
        leave()
        assertFalse("The picker no longer keeps the vault open", app.isOpen())
    }

    // ── the place that was picked for the kit ────────────────────────────────

    @Test fun a_place_picked_while_the_vault_is_locked_gets_the_kit_after_the_unlock() {
        for (closed in listOf(false, true)) {
            startOver()
            signUpWithSecretKey()
            val request = openPicker(SAVE)
            leave()
            turnScreenOff()
            assertFalse("Open", app.isOpen())

            if (closed) {
                reopen { it.answer(request, KIT_PLACE) }
            } else {
                activity.activity.answer(request, KIT_PLACE)
                comeBack()
            }
            assertEquals("App closed: $closed", listOf(ONBOARDING, LOCK), routes())
            assertEquals("Written while locked, app closed: $closed", emptyList<String>(), device.kits())
            assertFalse("Said to be saved", KIT_SAVED in seen || SAVE_AGAIN in seen)

            unlock()
            awaitText(SAVE_AGAIN)
            assertEquals("App closed: $closed", listOf(printedSecretKey()), device.kits())
            assertKitPage(saved = true, confirmed = false)
        }
    }

    @Test fun a_place_gets_the_kit_once_each_time_it_is_picked() {
        signUpWithSecretKey()
        saveKit()

        leave()
        comeBack()
        unlock()
        activity.rotate()
        awaitText(SAVE_AGAIN)
        assertEquals("After an unlock and a rotation", 1, device.kits().size)

        saveKit(SAVE_AGAIN)
        assertEquals("Picked again", 2, device.kits().size)
    }

    @Test fun a_file_picker_cancelled_while_the_vault_is_locked_saves_nothing_after_the_unlock() {
        signUpWithSecretKey()
        val request = openPicker(SAVE)
        leave()
        turnScreenOff()
        activity.activity.answer(request, place = null)
        comeBack()

        unlock()

        assertKitPage(saved = false, confirmed = false)
        assertEquals(emptyList<String>(), device.kits())
    }

    /** The write after the unlock can fail, for example when the place may no longer be written after a restart. */
    @Test fun a_place_that_cannot_be_written_after_the_unlock_does_not_count_as_saved() {
        for (closed in listOf(false, true)) {
            startOver()
            signUpWithSecretKey()
            val request = openPicker(SAVE)
            leave()
            turnScreenOff()
            device.failNextWrite()

            if (closed) {
                reopen { it.answer(request, KIT_PLACE) }
            } else {
                activity.activity.answer(request, KIT_PLACE)
                comeBack()
            }
            unlock()
            awaitText(WRITE_ERROR)

            assertKitPage(saved = false, confirmed = false)
            assertFalse("App closed: $closed, said to be saved", KIT_SAVED in seen || SAVE_AGAIN in seen)
            assertEquals("App closed: $closed", emptyList<String>(), device.kits())

            saveKit()
            assertEquals("App closed: $closed, picked again", listOf(printedSecretKey()), device.kits())
        }
    }

    // ── a set-up after one that failed ───────────────────────────────────────

    @Test fun a_vault_without_a_new_Secret_Key_has_no_kit_page_after_a_set_up_with_one_failed() {
        val starts = mapOf<String, () -> Unit>(
            "Skip" to {
                enterPassword()
                click(CREATE_VAULT)
                skipSecretKey()
            },
            "Restore" to { restore() },
            "Restore with a Secret Key" to {
                restoreUpToTheSecretKey()
                click(RESTORE)
            },
        )
        for ((how, start) in starts) {
            startOver()
            show()
            goToTheSecretKeyStep()
            device.failNextWrap()
            click(SAVE_AND_CONTINUE)
            awaitText(WRAP_ERROR)
            click("Back")

            start()

            awaitText(READY_PAGE)
            assertFalse("$how: the kit page", KIT_PAGE in seen)
        }
    }

    @Test fun a_new_Secret_Key_has_its_kit_page_after_a_restore_failed() {
        backup = { EncryptedParseResult.Failure(IllegalArgumentException(), "Wrong password") }
        show()
        goToThePasswordStep()
        restore()
        awaitText("Wrong password")
        click("Cancel")

        enterPassword()
        click(PRIVACY)
        click(CREATE_VAULT)
        click(SAVE_AND_CONTINUE)

        awaitText(KIT_PAGE)
        assertKitPage(saved = false, confirmed = false)
    }

    /** The vault of a restore is there before its entries, so to leave the page then would cut it short. */
    @Test fun a_restore_whose_dialog_was_cancelled_as_it_began_still_ends_on_the_ready_page() {
        show()
        goToThePasswordStep()
        restoreUpToTheSecretKey()
        entriesRestored = CompletableDeferred()

        // The dialog is up until the next frame, and both taps come before it.
        val cancel = button("Cancel")
        button(RESTORE).config[SemanticsActions.OnClick].action!!()
        main.scheduler.runCurrent()
        assertEquals("The restore has begun", AuthUiState.Loading, signUp().state.value)
        cancel.config[SemanticsActions.OnClick].action!!()
        await("the vault") { app.isOpen() }
        pass(1_000)
        assertEquals("While the entries are missing", listOf(ONBOARDING), routes())

        entriesRestored.complete(Unit)
        awaitText(READY_PAGE)
    }

    // ── a restore that could not bring back everything ───────────────────────

    @Test fun the_ready_page_says_what_a_restore_could_not_bring_back() {
        class Case(val refused: Set<Int>, val unreadableEntries: Int, val unreadablePasskeys: Int, val notes: List<String>)
        val cases = listOf(
            Case(refused = setOf(2), unreadableEntries = 1, unreadablePasskeys = 0, notes = listOf(ONE_PASSKEY_NOT_SAVED, ONE_ENTRY_NOT_READ)),
            // The entries sentence counts the entries only, and the passkey that could not be read has its own.
            Case(
                refused = setOf(1, 3), unreadableEntries = 1, unreadablePasskeys = 1,
                notes = listOf(TWO_PASSKEYS_NOT_SAVED, ONE_PASSKEY_NOT_READ, ONE_ENTRY_NOT_READ),
            ),
            Case(refused = setOf(1, 2), unreadableEntries = 0, unreadablePasskeys = 0, notes = listOf(TWO_PASSKEYS_NOT_SAVED)),
            Case(refused = emptySet(), unreadableEntries = 0, unreadablePasskeys = 1, notes = listOf(ONE_PASSKEY_NOT_READ)),
            Case(refused = emptySet(), unreadableEntries = 0, unreadablePasskeys = 2, notes = listOf(TWO_PASSKEYS_NOT_READ)),
            // A plural with another number than 2, so a text that does not carry the real one shows.
            Case(refused = setOf(1, 2, 3), unreadableEntries = 3, unreadablePasskeys = 0, notes = listOf(THREE_PASSKEYS_NOT_SAVED, THREE_ENTRIES_NOT_READ)),
            // All three, each with its own number.
            Case(
                refused = setOf(3), unreadableEntries = 2, unreadablePasskeys = 3,
                notes = listOf(ONE_PASSKEY_NOT_SAVED, THREE_PASSKEYS_NOT_READ, TWO_ENTRIES_NOT_READ),
            ),
        )
        for (case in cases) for (withSecretKey in listOf(false, true)) {
            startOver()
            refusedPasskeys = case.refused
            restoreUpToTheReadyPage(backupOf(case.unreadableEntries, case.unreadablePasskeys), withSecretKey)

            assertRestoreNotes("${case.notes}, Secret Key: $withSecretKey", case.notes)
        }
    }

    @Test fun a_restore_that_brought_back_everything_has_the_ready_page_of_a_new_vault() {
        signUpWithoutSecretKey()
        val newVault = texts()
        for (withSecretKey in listOf(false, true)) {
            startOver()
            restoreUpToTheReadyPage(backupOf(), withSecretKey)

            assertEquals("Secret Key: $withSecretKey", newVault, texts())
            // The comparison alone would miss such a text if a new vault's page showed it too.
            assertEquals("Secret Key: $withSecretKey", emptyList<String>(), texts().filter(::isRestoreNote))
            assertEquals("Passkeys", 3, device.passkeys.all.size)
        }
    }

    @Test fun a_sign_up_that_makes_a_new_vault_never_says_what_a_restore_could_not_bring_back() {
        for (withSecretKey in listOf(false, true)) {
            startOver()
            if (withSecretKey) {
                signUpWithSecretKey()
                saveKit()
                click(CONFIRM)
                click(FINISH)
            } else {
                signUpWithoutSecretKey()
            }

            assertTrue("Secret Key: $withSecretKey, ${texts()}", READY_PAGE in texts())
            assertEquals("Secret Key: $withSecretKey", emptyList<String>(), seen.filter(::isRestoreNote))
        }
    }

    /** The view model that keeps it stays under the Lock screen, and a new activity takes it over. */
    @Test fun what_a_restore_could_not_bring_back_stays_on_the_ready_page_over_a_rotation_and_a_lock() {
        val notes = listOf(ONE_PASSKEY_NOT_SAVED, ONE_ENTRY_NOT_READ)
        refusedPasskeys = setOf(3)
        restoreUpToTheReadyPage(backupOf(unreadableEntries = 1), withSecretKey = false)
        assertRestoreNotes("After the restore", notes)

        activity.rotate()
        pass(1_000)
        assertRestoreNotes("After a rotation", notes)

        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            leave()
            comeBack()
            assertEquals("Kept: $keep", listOf(ONBOARDING, LOCK), routes())

            unlock()
            assertEquals("Kept: $keep", listOf(ONBOARDING), routes())
            assertRestoreNotes("After the unlock, kept: $keep", notes)
        }
    }

    /** Nothing about it is saved: it was in memory only, with the page that showed it. */
    @Test fun after_a_restart_a_restore_hands_over_to_the_vault_without_the_ready_page() {
        for (keep in listOf(false, true)) for (wholeApp in listOf(true, false)) {
            startOver()
            keepBackStack = { keep }
            refusedPasskeys = setOf(1)
            restoreUpToTheReadyPage(backupOf(unreadableEntries = 2), withSecretKey = false)
            assertRestoreNotes("Kept: $keep, whole app: $wholeApp", listOf(ONE_PASSKEY_NOT_SAVED, TWO_ENTRIES_NOT_READ))

            leave()
            reopen(wholeApp)
            assertEquals("Kept: $keep, whole app: $wholeApp", if (keep) listOf(VAULT, LOCK) else listOf(LOCK), routes())

            unlock()
            assertEquals("Kept: $keep, whole app: $wholeApp", listOf(VAULT), routes())
            assertFalse("Kept: $keep, whole app: $wholeApp: the ready page", READY_PAGE in seen)
        }
    }

    // ── rotations, and a new sign-up ─────────────────────────────────────────

    @Test fun a_rotation_changes_nothing_on_the_kit_page_on_the_Lock_screen_over_it_or_right_after_the_unlock() {
        signUpWithSecretKey()
        saveKit()
        click(CONFIRM)
        seen.clear()
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }

            activity.rotate()
            assertKitPage(saved = true, confirmed = true)

            leave()
            comeBack()
            activity.rotate()
            assertEquals("Locked, kept: $keep", listOf(ONBOARDING, LOCK), routes())

            openVault()
            nav.leaveLockScreen(keep)
            activity.rotate()
            assertEquals("Open, kept: $keep", listOf(ONBOARDING), routes())
            assertKitPage(saved = true, confirmed = true)
        }
        assertNoStepShowed()
    }

    @Test fun a_sign_up_after_Delete_vault_starts_from_the_first_page() {
        signUpWithSecretKey()
        saveKit()
        click(CONFIRM)
        click(FINISH)
        click(OPEN_VAULT)

        runBlocking { app.vault.resetVault() }
        nav.navigate(ONBOARDING) { popUpTo(nav.graph.id) { inclusive = true } }
        seen.clear()
        pass(1_000)

        assertEquals(listOf(ONBOARDING), routes())
        assertEquals("Pages", emptySet<String>(), seen intersect setOf(SECRET_KEY_STEP, KIT_PAGE, READY_PAGE))
        goToTheSecretKeyStep()
        click(SAVE_AND_CONTINUE)
        awaitText(KIT_PAGE)
        assertKitPage(saved = false, confirmed = false)
    }

    // ── the Secret Key scanner ───────────────────────────────────────────────

    /**
     * The dialog that asks for the Secret Key stays up until the scanner has come in over it, so a
     * quick second tap on Scan reaches it too. Before any vault exists, a second scanner went under a
     * Lock screen that nothing could unlock.
     */
    @Test fun a_double_tap_on_Scan_opens_one_scanner_and_Back_returns_to_the_dialog() {
        for (keep in listOf(false, true)) {
            startOver()
            keepBackStack = { keep }
            show()
            goToThePasswordStep()
            restoreUpToTheSecretKey()

            tapIcon(SCAN)
            pass(2 * FRAME_MILLIS)
            // The dialog is still up.
            tapIcon(SCAN)
            pass(1_000)
            assertEquals("Kept: $keep", listOf(ONBOARDING, SCANNER), routes())
            assertFalse("Kept: $keep, the Lock screen", LOCK in seen)

            assertTrue("Back is handled", activity.pressBack())
            pass(1_000)
            assertEquals("Kept: $keep, after Back", listOf(ONBOARDING), routes())
            assertTrue("Kept: $keep, the dialog, got ${texts()}", SECRET_KEY_DIALOG in texts())
        }
    }

    // ── the Secret Key step ──────────────────────────────────────────────────

    /** A rotation, or a switch to dark mode, makes a new activity, which takes over the view model. */
    @Test fun after_a_rotation_on_the_Secret_Key_step_both_buttons_work_with_the_password_and_the_Secret_Key_shown() {
        for (button in listOf(SAVE_AND_CONTINUE, SKIP)) {
            startOver()
            show()
            goToTheSecretKeyStep()
            val shown = secretKeyOnTheStep()

            activity.rotate()
            assertEquals("$button: the Secret Key after the rotation", shown, secretKeyOnTheStep())
            press(button)

            assertGoesOnAfter(button, shown)
            assertEquals("$button: set-ups", listOf(PASSWORD), setUps.map { it.typed })
            assertTheVaultOpensWith(PASSWORD)
        }
    }

    @Test fun the_dialog_of_the_Secret_Key_step_stays_open_over_a_rotation_and_works() {
        show()
        goToTheSecretKeyStep()
        click(SKIP)

        activity.rotate()

        assertTrue("${texts()}", SKIP_QUESTION in texts())
        click(UNDERSTAND)
        click(SKIP_CONFIRM)
        awaitText(READY_PAGE)
        assertEquals("Set-ups", listOf(PASSWORD), setUps.map { it.typed })
    }

    /** The password step stays as it was: it keeps nothing over a rotation, and the user types again. */
    @Test fun a_rotation_on_the_password_step_empties_its_fields_as_before() {
        show()
        goToThePasswordStep()
        enterPassword()
        click(PRIVACY)
        assertTrue("Before the rotation", isEnabled(CREATE_VAULT))

        activity.rotate()

        assertFalse("After the rotation", isEnabled(CREATE_VAULT))
        assertNull("Kept", pendingMasterPasswordOf(signUp()))
        enterPassword()
        click(CREATE_VAULT)
        click(SAVE_AND_CONTINUE)
        awaitText(KIT_PAGE)
        assertEquals("Set-ups", listOf(PASSWORD), setUps.map { it.typed })
    }

    /** Android closed the app, or only the activity, as "Don't keep activities" does. */
    @Test fun after_Android_closed_the_app_on_the_Secret_Key_step_the_password_step_shows_at_once() {
        for (wholeApp in listOf(true, false)) for (dialogOpen in listOf(false, true)) {
            val case = "Whole app: $wholeApp, dialog open: $dialogOpen"
            startOver()
            show()
            goToTheSecretKeyStep()
            if (dialogOpen) click(SKIP)
            val kept = checkNotNull(pendingMasterPasswordOf(signUp()))

            leave()
            restart(wholeApp)
            learnWhetherAVaultExists()

            assertTrue("$case: the view model that kept the password zeroed it", kept.isZeroed())
            assertTrue("$case, got ${texts()}", PASSWORD_STEP in texts())
            val shownSince = seen intersect setOf(SECRET_KEY_STEP, SKIP_QUESTION)
            assertEquals("$case: shown since", emptySet<String>(), shownSince)
            assertNull("$case: a Secret Key made", signUp().pendingSecretKeyCanonical.value)
            assertNull("$case: a Secret Key made", pendingSecretKeyOf(signUp()))

            // The privacy box is ticked still: it is part of the saved state.
            enterPassword()
            click(CREATE_VAULT)
            val shown = secretKeyOnTheStep()
            click(SAVE_AND_CONTINUE)
            assertGoesOnAfter(SAVE_AND_CONTINUE, shown)
            assertEquals("$case: set-ups", listOf(PASSWORD), setUps.map { it.typed })
        }
    }

    /** The check of what Android keeps, in [restart], finds a master password that is in it. */
    @Test fun the_check_of_what_Android_keeps_finds_a_master_password_that_is_in_it() {
        // The type arguments keep Kotlin from making each of them a Unit, which these lambdas return.
        val ways = mapOf<String, @Composable () -> Unit>(
            "rememberSaveable, a String" to { rememberSaveable<String> { PASSWORD } },
            "rememberSaveable, a CharArray" to { rememberSaveable<CharArray> { PASSWORD.toCharArray() } },
            "rememberSaveable, a state of a String" to {
                rememberSaveable<MutableState<String>> { mutableStateOf(PASSWORD) }
            },
            "rememberSaveable, a state of a CharArray" to {
                rememberSaveable<MutableState<CharArray>> { mutableStateOf(PASSWORD.toCharArray()) }
            },
            "SavedStateHandle, a String" to { viewModel<Keeper> { Keeper(createSavedStateHandle(), PASSWORD) } },
            "SavedStateHandle, a CharArray" to {
                viewModel<Keeper> { Keeper(createSavedStateHandle(), PASSWORD.toCharArray()) }
            },
        )
        for ((way, keep) in ways) {
            val scratch = ComposedActivity(main) {
                NavHost(rememberNavController(), startDestination = ONBOARDING) {
                    composable(ONBOARDING) {
                        keep()
                        Text(ONBOARDING)
                    }
                }
            }
            scratch.leave()
            assertTrue(way, holds(scratch.saveAndClose(), PASSWORD))
        }
    }

    @Test fun after_a_set_up_that_failed_both_buttons_try_again_with_the_same_password_and_Secret_Key() {
        for (first in listOf(SAVE_AND_CONTINUE, SKIP)) for (next in listOf(SAVE_AND_CONTINUE, SKIP)) {
            val case = "$first, then $next"
            startOver()
            show()
            goToTheSecretKeyStep()
            val shown = secretKeyOnTheStep()
            device.failNextDerivation()

            press(first)
            awaitText(DERIVATION_ERROR)

            assertTrue("$case, got ${texts()}", SECRET_KEY_STEP in texts())
            assertEquals("$case: the Secret Key shown", shown, secretKeyOnTheStep())
            assertTrue("$case: the copy of the try that failed is zeroed", setUps.single().password.isZeroed())

            press(next)

            assertGoesOnAfter(next, shown)
            assertEquals("$case: set-ups", listOf(PASSWORD, PASSWORD), setUps.map { it.typed })
            assertTrue("$case: the copies are zeroed", setUps.all { it.password.isZeroed() })
            assertTheVaultOpensWith(PASSWORD)
        }
    }

    @Test fun two_quick_taps_start_one_set_up() {
        val tapsTwice = mapOf<String, () -> Unit>(
            SAVE_AND_CONTINUE to {
                val saveAndContinue = button(SAVE_AND_CONTINUE)
                saveAndContinue.tap()
                saveAndContinue.tap()
            },
            SKIP to {
                click(SKIP)
                click(UNDERSTAND)
                val skip = button(SKIP_CONFIRM)
                skip.tap()
                skip.tap()
            },
        )
        for ((button, tapTwice) in tapsTwice) {
            startOver()
            show()
            goToTheSecretKeyStep()
            val shown = secretKeyOnTheStep()

            tapTwice()

            assertGoesOnAfter(button, shown)
            assertEquals("$button, twice: set-ups", listOf(PASSWORD), setUps.map { it.typed })
        }
    }

    /**
     * Both buttons can be tapped before the first tap disables them. The dialog of Skip then opens over
     * the set-up that runs.
     */
    @Test fun a_Skip_confirmed_while_Save_and_Continue_runs_starts_nothing_and_the_kit_page_follows() {
        show()
        goToTheSecretKeyStep()
        val skip = button(SKIP)
        device.crypto.derivationGate.holdNext()
        button(SAVE_AND_CONTINUE).tap()
        skip.tap()
        device.crypto.derivationGate.awaitHeld()
        pass(1_000)
        assertTrue("${texts()}", SKIP_QUESTION in texts())

        click(UNDERSTAND)
        click(SKIP_CONFIRM)
        device.crypto.derivationGate.release()

        await("the end of the set-up") { KIT_PAGE in texts() || READY_PAGE in texts() }
        pass(1_000)
        assertKitPage(saved = false, confirmed = false)
        assertEquals("Set-ups", listOf(PASSWORD), setUps.map { it.typed })
    }

    @Test fun Back_on_the_Secret_Key_step_zeroes_the_password_and_the_set_up_saves_the_one_typed_next() {
        show()
        goToTheSecretKeyStep()
        val first = checkNotNull(pendingMasterPasswordOf(signUp()))
        assertEquals("Kept", PASSWORD, String(first))

        click("Back")

        assertTrue("Zeroed", first.isZeroed())
        assertNull("Dropped", pendingMasterPasswordOf(signUp()))
        // Nor does a restore that fails in between leave one for the sign-up that follows.
        backup = { EncryptedParseResult.Failure(IllegalArgumentException(), "Wrong password") }
        restore()
        awaitText("Wrong password")
        click("Cancel")
        assertNull("After the restore", pendingMasterPasswordOf(signUp()))

        enterPassword(OTHER_PASSWORD)
        click(CREATE_VAULT)
        click(SAVE_AND_CONTINUE)
        awaitText(KIT_PAGE)
        assertEquals("Set-ups", listOf(OTHER_PASSWORD), setUps.map { it.typed })
        assertTheVaultOpensWith(OTHER_PASSWORD)
    }

    /**
     * The password page still takes taps while it slides out to the Secret Key step, so a restore
     * can begin as the step comes in. The restore drops the master password, so once it failed both
     * buttons of the step lead back to the password step.
     */
    @Test fun after_a_restore_begun_as_the_Secret_Key_step_came_in_failed_both_buttons_lead_to_the_password_step() {
        for (button in listOf(SAVE_AND_CONTINUE, SKIP)) {
            startOver()
            backup = { EncryptedParseResult.Failure(IllegalArgumentException(), "Wrong password") }
            show()
            goToThePasswordStep()
            enterPassword()
            click(PRIVACY)
            // Both taps come before the next frame.
            val restoreFromBackup = button(RESTORE_FROM_BACKUP)
            button(CREATE_VAULT).tap()
            val kept = checkNotNull(pendingMasterPasswordOf(signUp()))
            restoreFromBackup.tap()
            val picker = checkNotNull(shadowOf(activity.activity).nextStartedActivityForResult) { "No file picker" }
            activity.activity.answer(picker.requestCode, BACKUP_FILE)
            pass(1_000)
            type("Backup password", PASSWORD)
            click(RESTORE)
            awaitText("Wrong password")
            assertTrue("$button: the restore zeroed the master password", kept.isZeroed())
            click("Cancel")
            assertTrue("$button, got ${texts()}", SECRET_KEY_STEP in texts())

            press(button)

            assertTrue("$button, got ${texts()}", PASSWORD_STEP in texts())
            assertNull("$button: a Secret Key", pendingSecretKeyOf(signUp()))
            enterPassword()
            click(CREATE_VAULT)
            val shown = secretKeyOnTheStep()
            click(SAVE_AND_CONTINUE)
            assertGoesOnAfter(SAVE_AND_CONTINUE, shown)
            assertEquals("$button: set-ups", listOf(PASSWORD), setUps.map { it.typed })
        }
    }

    /** The password page still takes taps while it slides out to the Secret Key step, Back among them. */
    @Test fun Back_on_the_password_page_as_the_Secret_Key_step_comes_in_zeroes_the_password() {
        show()
        goToThePasswordStep()
        enterPassword()
        click(PRIVACY)
        // Both taps come before the next frame.
        val back = button("Back")
        button(CREATE_VAULT).tap()
        val kept = checkNotNull(pendingMasterPasswordOf(signUp()))
        back.tap()
        pass(1_000)

        assertTrue("${texts()}", PRIVACY_STEP in texts())
        assertTrue("Zeroed", kept.isZeroed())
        assertNull("Dropped", pendingMasterPasswordOf(signUp()))
        assertNull("The Secret Key", pendingSecretKeyOf(signUp()))
    }

    @Test fun a_sign_up_after_Delete_vault_saves_the_password_typed_for_it() {
        show()
        goToTheSecretKeyStep()
        val first = checkNotNull(pendingMasterPasswordOf(signUp()))
        click(SAVE_AND_CONTINUE)
        awaitText(KIT_PAGE)
        assertTrue("The password of the set-up that worked is zeroed", first.isZeroed())
        assertNull("and dropped", pendingMasterPasswordOf(signUp()))
        saveKit()
        click(CONFIRM)
        click(FINISH)
        click(OPEN_VAULT)

        runBlocking { app.vault.resetVault() }
        nav.navigate(ONBOARDING) { popUpTo(nav.graph.id) { inclusive = true } }
        pass(1_000)
        assertNull("Kept by the new sign-up", pendingMasterPasswordOf(signUp()))
        goToThePasswordStep()
        enterPassword(OTHER_PASSWORD)
        click(PRIVACY)
        click(CREATE_VAULT)
        click(SAVE_AND_CONTINUE)
        awaitText(KIT_PAGE)

        assertEquals("Set-ups", listOf(PASSWORD, OTHER_PASSWORD), setUps.map { it.typed })
        assertTheVaultOpensWith(OTHER_PASSWORD)
    }

    // ── what the user does ───────────────────────────────────────────────────

    /** Signs up with a Secret Key, up to the kit page. */
    private fun signUpWithSecretKey() {
        show()
        goToTheSecretKeyStep()
        click(SAVE_AND_CONTINUE)
        awaitText(KIT_PAGE)
        assertKitPage(saved = false, confirmed = false)
    }

    /** Signs up without a Secret Key, up to the ready page. */
    private fun signUpWithoutSecretKey() {
        show()
        goToTheSecretKeyStep()
        skipSecretKey()
        awaitText(READY_PAGE)
    }

    private fun goToThePasswordStep() {
        // Nothing shows until the sign-up has read whether a vault exists, on a background thread.
        awaitText(GET_STARTED)
        click(GET_STARTED)
        click("Continue")
    }

    private fun goToTheSecretKeyStep() {
        goToThePasswordStep()
        enterPassword()
        click(PRIVACY)
        click(CREATE_VAULT)
    }

    private fun enterPassword(password: String = PASSWORD) {
        type("Master Password", password)
        type("Confirm Password", password)
    }

    private fun skipSecretKey() {
        click(SKIP)
        click(UNDERSTAND)
        click(SKIP_CONFIRM)
    }

    /** Uses [button] of the Secret Key step: Save & Continue, or Skip with its dialog. */
    private fun press(button: String) = when (button) {
        SAVE_AND_CONTINUE -> click(SAVE_AND_CONTINUE)
        SKIP -> skipSecretKey()
        else -> throw IllegalArgumentException("No $button on the Secret Key step")
    }

    private fun restore() {
        val request = openPicker(RESTORE_FROM_BACKUP)
        activity.activity.answer(request, BACKUP_FILE)
        pass(1_000)
        type("Backup password", PASSWORD)
        click(RESTORE)
    }

    /**
     * Restores a backup that needs a Secret Key, up to the dialog that asks for it, and types it
     * there. With that Secret Key, the backup turns out to be [backupWithTheKey].
     */
    private fun restoreUpToTheSecretKey(backupWithTheKey: EncryptedParseResult = EMPTY_BACKUP) {
        backup = { secretKey -> if (secretKey == null) NEEDS_SECRET_KEY else backupWithTheKey }
        restore()
        awaitText(SECRET_KEY_DIALOG)
        type("Secret Key (e.g.", formatCanonicalSkForPrint(bytesToCanonicalSk(ByteArray(16) { 7 })))
    }

    /**
     * Opens the app and restores [file] from the password step, up to the ready page: a backup
     * that needs a Secret Key if [withSecretKey], with the Secret Key typed when it is asked for.
     */
    private fun restoreUpToTheReadyPage(file: EncryptedParseResult, withSecretKey: Boolean) {
        show()
        goToThePasswordStep()
        if (withSecretKey) {
            restoreUpToTheSecretKey(file)
            click(RESTORE)
        } else {
            backup = { file }
            restore()
        }
        awaitText(READY_PAGE)
    }

    /** Taps [button] and picks [KIT_PLACE]. The button has no text while a save runs. */
    private fun saveKit(button: String = SAVE) {
        val request = openPicker(button)
        leave()
        activity.activity.answer(request, KIT_PLACE)
        comeBack()
        awaitText(SAVE_AGAIN)
    }

    /** Taps [button] and returns the number under which the file picker that it opens has to answer. */
    private fun openPicker(button: String): Int {
        click(button)
        return checkNotNull(shadowOf(activity.activity).nextStartedActivityForResult) { "No file picker" }.requestCode
    }

    /** The file picker's answer to [request]: the picked [place], or null for a cancel. */
    private fun ComponentActivity.answer(request: Int, place: Uri?) {
        val result = if (place != null) Activity.RESULT_OK else Activity.RESULT_CANCELED
        val known = activityResultRegistry.dispatchResult(request, result, place?.let { Intent().setData(it) })
        assertTrue("The activity knows the request", known)
    }

    private fun leave() {
        activity.leave()
        app.process.goToTheBackground()
        pass(1_000)
    }

    private fun comeBack() {
        screen(on = true)
        app.process.comeToTheForeground()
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
        app.autoLock.acquireInactivitySuppression()
        app.autoLock.releaseInactivitySuppression()
        activity.pass(30_000)
        pass(1_000)
        idleTimeout = InactivityLockTimeout.NEVER
    }

    private fun lock() = runBlocking { app.vault.lock() }

    private fun openVault() {
        val result = runBlocking { app.vault.unlockWithPassword(PASSWORD.toCharArray()) }
        assertTrue("$result", result is AppResult.Success)
    }

    /** Unlocks with the master password, and leaves the Lock screen as its unlock does. */
    private fun unlock() {
        openVault()
        nav.leaveLockScreen(keepBackStack = runBlocking { keepBackStack() })
        pass(1_000)
    }

    // ── the app ──────────────────────────────────────────────────────────────

    /** Opens the app, or brings back what Android [saved] of it. */
    private fun show(saved: Bundle? = null, beforeContent: (ComponentActivity) -> Unit = {}) {
        screen(on = true)
        app.process.comeToTheForeground()
        // Also the frames that a new activity or a rotation draws before the test goes on.
        activity = ComposedActivity(main, saved, beforeContent, onFrame = { seen += it.texts() }) {
            // As in MainActivity: read once in each activity, also in the one that a rotation makes.
            val start = remember { if (device.prefs.getBoolean(SP_SETUP_COMPLETE, false)) LOCK else ONBOARDING }
            val controller = rememberNavController()
            SideEffect { nav = controller }
            LockScreenRedirect(
                navController = controller,
                vaultOpen = app.vault.isUnlocked(),
                vaultExists = remember { app.vault.isSetupComplete() },
                signUpState = { signUp(it).state },
                keepBackStack = { keepBackStack() },
            )
            NavHost(controller, startDestination = start) {
                composable(ONBOARDING) { SignUp(it) }
                composable(LOCK) {
                    LockScreenBackHandler(controller, leaveApp = {})
                    Text(LOCK)
                }
                composable(VAULT) { Text(VAULT) }
                composable(SCANNER) { Text(SCANNER) }
            }
        }
    }

    @Composable private fun SignUp(entry: NavBackStackEntry) {
        val viewModel = viewModel<AuthViewModel>(entry, factory = app)
        // The kit page asks Hilt for its view model, which this test runs without. Hilt takes the
        // one that is in the store already, so it is made when the page asks for the store.
        val store = remember(entry) {
            object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore
                    get() {
                        ViewModelProvider(entry, app)[SecretKeySettingsViewModel::class.java]
                        return entry.viewModelStore
                    }
            }
        }
        CompositionLocalProvider(LocalViewModelStoreOwner provides store) {
            OnboardingScreen(
                viewModel = viewModel,
                onSetupComplete = { nav.navigate(VAULT) { popUpTo(ONBOARDING) { inclusive = true } } },
                onScanEmergencyKitQr = { nav.openSecretKeyScanner(entry) },
            )
        }
    }

    /** [restart] with the sign-up of a vault that exists on top. */
    private fun reopen(wholeApp: Boolean = true, beforeContent: (ComponentActivity) -> Unit = {}) {
        restart(wholeApp, beforeContent)
        learnWhetherAVaultExists()
        assertNoStepShowed()
    }

    /**
     * Android closes the activity in the background, with [wholeApp] or alone, and the user comes
     * back to it. The master password is kept in memory only, never in what Android keeps.
     */
    private fun restart(wholeApp: Boolean = true, beforeContent: (ComponentActivity) -> Unit = {}) {
        val saved = activity.saveAndClose()
        // Looked for before the new activity reads it, and failed after there is one to close.
        val keptAPassword = listOf(PASSWORD, OTHER_PASSWORD).any { holds(saved, it) }
        if (wholeApp) {
            device.prefs.restart()
            app = App()
        }
        storedAnswer = CompletableDeferred()
        seen.clear()
        show(saved, beforeContent)
        assertFalse("A master password in what Android keeps", keptAPassword)
    }

    /**
     * Whether [text] is anywhere in [value], as a String or a CharArray, however deep: in the
     * Bundles, lists, maps and arrays that a Bundle holds after a trip through a Parcel, in the value
     * of a Compose state (what `rememberSaveable { mutableStateOf(..) }` keeps), in the fields of any
     * other Parcelable (a SavedStateHandle's Bundle sits in one), and in the bytes of any other
     * Serializable, as UTF-8 or UTF-16. [seen] keeps it from going round in a circle.
     */
    @Suppress("DEPRECATION") // Bundle.get: the check has to see every value, whatever its type.
    private fun holds(
        value: Any?,
        text: String,
        seen: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap()),
    ): Boolean {
        if (value == null || !seen.add(value)) return false
        return when (value) {
            is CharSequence -> text in value.toString()
            is CharArray -> text in String(value)
            is ByteArray -> value.holdsTheBytesOf(text)
            is State<*> -> holds(value.value, text, seen)
            is Bundle -> value.keySet().any { holds(value.get(it), text, seen) }
            is Map<*, *> -> value.entries.any { holds(it.key, text, seen) || holds(it.value, text, seen) }
            is Iterable<*> -> value.any { holds(it, text, seen) }
            is Array<*> -> value.any { holds(it, text, seen) }
            is SparseArray<*> -> (0 until value.size()).any { holds(value.valueAt(it), text, seen) }
            is Parcelable -> fieldValuesOf(value).any { holds(it, text, seen) }
            is Serializable -> serialized(value).holdsTheBytesOf(text)
            else -> false
        }
    }

    /** What the fields of [value] hold, those of its superclasses included, static ones left out. */
    private fun fieldValuesOf(value: Any): List<Any?> =
        generateSequence<Class<*>>(value.javaClass) { it.superclass }
            .takeWhile { it != Any::class.java }
            .flatMap { it.declaredFields.asSequence() }
            .filterNot { Modifier.isStatic(it.modifiers) }
            .map { field -> field.apply { isAccessible = true }.get(value) }
            .toList()

    private fun ByteArray.holdsTheBytesOf(text: String): Boolean =
        listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE).any { charset ->
            val part = text.toByteArray(charset)
            (0..size - part.size).any { start -> part.indices.all { this[start + it] == part[it] } }
        }

    private fun serialized(value: Serializable): ByteArray =
        ByteArrayOutputStream().also { bytes -> ObjectOutputStream(bytes).use { it.writeObject(value) } }.toByteArray()

    /** The sign-up that came back reads whether a vault exists. Until then nothing may show. */
    private fun learnWhetherAVaultExists() {
        assertEquals("Before it is known whether a vault exists", emptyList<String>(), texts())
        storedAnswer.complete(Unit)
        await("the stored answer") { app.knowsWhetherAVaultExists() }
        pass(1_000)
    }

    /** The steps are over once the vault exists, so none of them may show again, not for a moment. */
    private fun assertNoStepShowed() =
        assertEquals("Steps", emptySet<String>(), seen intersect setOf(GET_STARTED, CREATE_VAULT, SECRET_KEY_STEP))

    /** A new device, with the settings of the tests as they are at the start. */
    private fun startOver() {
        if (::activity.isInitialized) activity.close()
        backup = { EMPTY_BACKUP }
        refusedPasskeys = emptySet()
        storedAnswer = CompletableDeferred(Unit)
        seen.clear()
        setUps.clear()
        device = Device()
        app = App()
    }

    /**
     * A set-up of the Secret Key step: the master password array that it handed the repository, and
     * what that array held then.
     */
    private class SetUp(val password: CharArray, val typed: String)

    /** Notes [password] in [setUps] as a set-up hands it to the repository. */
    private fun handedOver(password: CharArray): CharArray = password.also { setUps += SetUp(it, String(it)) }

    private fun signUp(entry: NavBackStackEntry = nav.getBackStackEntry(ONBOARDING)): AuthViewModel =
        ViewModelProvider(entry, app)[AuthViewModel::class.java]

    private fun kitPreview(): KitSecretKeyPreview =
        ViewModelProvider(nav.getBackStackEntry(ONBOARDING), app)[SecretKeySettingsViewModel::class.java]
            .kitSecretKeyPreview.value

    private fun newScope(dispatcher: CoroutineDispatcher) =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    /** What stays when Android closes the app. */
    private inner class Device {
        val context: Context = RuntimeEnvironment.getApplication()
        val prefs = SimulatedDiskPrefs()
        val guard = AuthStoreGuard(prefs)
        val crypto = TestCrypto()
        val skWrapper = InMemorySkWrapper(prefs, guard)
        val settings = PreferenceDataStoreFactory.create(scope = newScope(Dispatchers.IO)) {
            File(tempFolder.newFolder(), "settings.preferences_pb")
        }

        /** The entries that a restore imports, and their passkeys. */
        val credentials = InMemoryCredentialRepository()
        val passkeys = FakePasskeyRepository()
        private val writes = CopyOnWriteArrayList<ByteArrayOutputStream>()
        private val nextWriteFails = AtomicBoolean(false)

        init {
            val resolver = shadowOf(context.contentResolver)
            resolver.registerOutputStreamSupplier(KIT_PLACE) {
                if (nextWriteFails.getAndSet(false)) UnwritableStream() else ByteArrayOutputStream().also { writes += it }
            }
            resolver.registerInputStreamSupplier(BACKUP_FILE) { ByteArrayInputStream(byteArrayOf(1)) }
        }

        /** What was written to [KIT_PLACE], one text for each time it was opened and could be written. */
        fun kits(): List<String> = writes.map { it.toString() }

        /**
         * The next write to [KIT_PLACE] fails. It fails in the stream: Robolectric's resolver catches
         * the SecurityException and FileNotFoundException with which Android refuses to open a place,
         * and hands out a stream that drops what is written instead.
         */
        fun failNextWrite() = nextWriteFails.set(true)

        /** The next key derivation fails, so the set-up that makes it saves nothing. */
        fun failNextDerivation() {
            crypto.onDerivation = {
                crypto.onDerivation = null
                throw IllegalStateException(DERIVATION_ERROR)
            }
        }

        /** The Keystore cannot wrap the next Secret Key. */
        fun failNextWrap() {
            skWrapper.onKeystoreWork = { call ->
                if (call.startsWith("wrap")) {
                    skWrapper.onKeystoreWork = null
                    throw KeyStoreException(WRAP_ERROR)
                }
            }
        }
    }

    /** The app's process on [device]: what it keeps in memory, and the view models. */
    private inner class App : ViewModelProvider.Factory {
        val process = Process()
        private val scope = newScope(Dispatchers.IO)
        private val keyHolder = VaultKeyHolder()
        private val secretKeyHolder = SecretKeyHolder()
        private val migrator = KdfMigrator(
            device.prefs, device.crypto, FixedCapacity(device.context), device.skWrapper, device.guard,
            vaultKeyCopiesOn(device.prefs, device.crypto), keyHolder, FakeBootStamp(device.context),
        )
        val vault: AuthRepository = AuthRepositoryImpl(
            dataStore = device.settings,
            authPrefs = device.prefs,
            guard = device.guard,
            crypto = device.crypto,
            vaultKeyCopies = vaultKeyCopiesOn(device.prefs, device.crypto),
            bootStamp = FakeBootStamp(device.context),
            keyHolder = keyHolder,
            vaultVersionTracker = VaultVersionTracker(device.settings),
            syncEngine = NoSync,
            kdfMigrator = migrator,
            secretKeyWrapper = device.skWrapper,
            secretKeyHolder = secretKeyHolder,
            appScope = scope,
        )
        val autoLock = AutoLockManager(vault, LockSettings(), process.lifecycle)
        private var newestSignUp: AuthViewModel? = null

        init {
            ScreenOffLockReceiver(device.context, vault, keyHolder, newScope(main)).register()
        }

        fun isOpen(): Boolean = keyHolder.isUnlocked()

        fun knowsWhetherAVaultExists(): Boolean = newestSignUp?.setupWasAlreadyComplete?.value != null

        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val viewModel = when (modelClass) {
                AuthViewModel::class.java -> newSignUp().also { newestSignUp = it }
                SecretKeySettingsViewModel::class.java -> newKitViewModel()
                else -> error("A sign-up has no $modelClass")
            }
            return checkNotNull(modelClass.cast(viewModel))
        }

        private fun newSignUp(): AuthViewModel {
            val slowVault = object : AuthRepository by vault {
                override fun isSetupComplete(): Flow<Boolean> = flow {
                    storedAnswer.await()
                    emitAll(vault.isSetupComplete())
                }

                override suspend fun setupWithSecretKeyFromBackup(password: CharArray, secretKey: ByteArray) =
                    vault.setupWithSecretKeyFromBackup(password, secretKey).also { entriesRestored.await() }

                override suspend fun setupMasterPasswordWithSecretKey(password: CharArray, secretKey: ByteArray) =
                    vault.setupMasterPasswordWithSecretKey(handedOver(password), secretKey)

                override suspend fun setupMasterPasswordOptingOutOfSecretKey(password: CharArray) =
                    vault.setupMasterPasswordOptingOutOfSecretKey(handedOver(password))
            }
            val importer = object : VaultImporter by unused() {
                override suspend fun parseEncrypted(path: String, password: CharArray, secretKey: ByteArray?) =
                    backup(secretKey)
            }
            val passkeys = object : PasskeyRepository by device.passkeys {
                override suspend fun save(passkey: Passkey): AppResult<Passkey> =
                    if (passkey.webauthnCredentialId.single().toInt() in refusedPasskeys) {
                        AppResult.Error(IllegalStateException("No passkey with this id is saved in this test"))
                    } else {
                        device.passkeys.save(passkey)
                    }
            }
            // The app's auto-lock, which also knows of the kit page's file picker.
            return newAuthViewModel(
                slowVault, FakeUnlockSettings(), device.settings, scope, importer, autoLock, device.credentials, passkeys,
            )
        }

        private fun newKitViewModel() = SecretKeySettingsViewModel(
            authRepository = vault,
            enableUseCase = SecretKeyEnableUseCase(migrator, secretKeyHolder, device.skWrapper, keyHolder),
            disableUseCase = SecretKeyDisableUseCase(migrator, secretKeyHolder),
            rotateUseCase = SecretKeyRotateUseCase(migrator, secretKeyHolder, device.skWrapper, keyHolder),
            wrapper = device.skWrapper,
            holder = secretKeyHolder,
            pdfGenerator = PlainKitPdfGenerator(),
            authAttemptsStore = AuthAttemptsStore(),
            lockReasonStore = LockReasonStore(FakeUnlockSettings(), scope),
            hardwareKeyIsolationProbe = HardwareKeyIsolationProbe(device.crypto, scope),
            autoLockManager = autoLock,
            authPrefs = device.prefs,
            authStoreGuard = device.guard,
        )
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

    /** A place that opens but takes nothing, as a full disk does. */
    private class UnwritableStream : OutputStream() {
        override fun write(b: Int) {
            throw IOException(WRITE_ERROR)
        }
    }

    /** Keeps [password] where no view model may keep a master password, for the check of [restart]. */
    private class Keeper(handle: SavedStateHandle, password: Any) : ViewModel() {
        init {
            handle[KEPT] = password
        }
    }

    // ── what is on screen ────────────────────────────────────────────────────

    /** Lets [millis] pass and notes in [seen] what every frame shows. */
    private fun pass(millis: Long) = repeat((millis / FRAME_MILLIS).toInt()) {
        activity.pass(FRAME_MILLIS)
        // The window of a new dialog comes up on the main looper.
        shadowOf(Looper.getMainLooper()).idle()
        seen += texts()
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

    private fun button(text: String): SemanticsNode =
        activity.semantics().lastOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
            ?: throw AssertionError("No $text on screen, with ${texts()}")

    private fun isEnabled(button: String): Boolean = SemanticsProperties.Disabled !in button(button).config

    private fun click(text: String) {
        assertTrue("$text is enabled", isEnabled(text))
        button(text).tap()
        pass(1_000)
    }

    /** Taps the button whose icon is described as [description], without letting time pass. */
    private fun tapIcon(description: String) {
        val button = activity.semantics().lastOrNull { node ->
            SemanticsActions.OnClick in node.config &&
                description in node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        } ?: throw AssertionError("No $description on screen, with ${texts()}")
        assertFalse("$description is enabled", SemanticsProperties.Disabled in button.config)
        button.config[SemanticsActions.OnClick].action!!()
    }

    /** Taps the button, with no frame after it: a tap that came first may have disabled it, unseen yet. */
    private fun SemanticsNode.tap() {
        config[SemanticsActions.OnClick].action!!()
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

    /** The Secret Key of the vault, as the kit prints it. */
    private fun printedSecretKey(): String = formatCanonicalSkForPrint(bytesToCanonicalSk(device.skWrapper.unwrap()!!))

    /** The Secret Key that the Secret Key step shows, as the kit prints it. */
    private fun secretKeyOnTheStep(): String {
        val shown = checkNotNull(signUp().pendingSecretKeyCanonical.value) { "No Secret Key, with ${texts()}" }
        assertTrue("The step shows $shown, got ${texts()}", shown in texts())
        return shown
    }

    /**
     * The sign-up goes on to the page after [button] of the Secret Key step: the kit page with the
     * Secret Key [shown] on the step, or the ready page of a vault without a Secret Key.
     */
    private fun assertGoesOnAfter(button: String, shown: String) {
        if (button == SAVE_AND_CONTINUE) {
            awaitText(KIT_PAGE)
            assertKitPage(saved = false, confirmed = false)
            assertEquals("The Secret Key saved", shown, printedSecretKey())
        } else {
            awaitText(READY_PAGE)
            assertNull("A Secret Key saved", device.skWrapper.unwrap())
        }
    }

    /** The vault locks, and [password] opens it again. */
    private fun assertTheVaultOpensWith(password: String) {
        lock()
        val result = runBlocking { app.vault.unlockWithPassword(password.toCharArray()) }
        assertTrue("$result", result is AppResult.Success)
    }

    /** The master password that [vm] keeps for the Secret Key step: the private array, read by reflection. */
    private fun pendingMasterPasswordOf(vm: AuthViewModel): CharArray? =
        privateFieldOf(vm, "pendingMasterPassword") as CharArray?

    /** The Secret Key that [vm] made for the Secret Key step: the private array, read by reflection. */
    private fun pendingSecretKeyOf(vm: AuthViewModel): ByteArray? =
        privateFieldOf(vm, "pendingSecretKey") as ByteArray?

    private fun privateFieldOf(vm: AuthViewModel, name: String): Any? =
        AuthViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm)

    private fun CharArray.isZeroed() = all { it == ' ' }

    /**
     * The ready page is on screen, and of the texts that say what a restore could not bring back,
     * it shows [notes], in this order, and no other.
     */
    private fun assertRestoreNotes(message: String, notes: List<String>) {
        val texts = texts()
        assertTrue("$message: the ready page, got $texts", READY_PAGE in texts)
        assertEquals(message, notes, texts.filter(::isRestoreNote))
    }

    /** Whether [text] says, in any wording, what a restore could not bring back. */
    private fun isRestoreNote(text: String) = "couldn't be saved" in text || "couldn't be read" in text

    /** The kit page with the vault's Secret Key, ready to save. */
    private fun assertKitPage(saved: Boolean, confirmed: Boolean) {
        val texts = texts()
        assertTrue("The kit page, got $texts", KIT_PAGE in texts)
        assertTrue("The Secret Key, got $texts", printedSecretKey() in texts)
        assertTrue("Save", isEnabled(if (saved) SAVE_AGAIN else SAVE))
        val checkbox = activity.semantics().single { SemanticsProperties.ToggleableState in it.config }
        assertEquals("Confirmed", ToggleableState(confirmed), checkbox.config[SemanticsProperties.ToggleableState])
        assertEquals("Finish setup", saved && confirmed, isEnabled(FINISH))
    }

    private companion object {
        val LOCK = Screen.Lock.route
        val ONBOARDING = Screen.Onboarding.route
        val VAULT = Screen.Vault.route
        val SCANNER = Screen.SecretKeyImportScanner.route

        const val PASSWORD = "correct horse battery"
        const val OTHER_PASSWORD = "another master password"
        const val KEPT = "kept"
        const val DERIVATION_ERROR = "No key derivation in this test"
        const val WRAP_ERROR = "No key for the Secret Key in this test"
        const val WRITE_ERROR = "No space for the kit in this test"
        val KIT_PLACE: Uri = Uri.parse("content://files.test/kit.pdf")
        val BACKUP_FILE: Uri = Uri.parse("content://files.test/backup.1key")
        val EMPTY_BACKUP = EncryptedParseResult.Success(ParsedImport(emptyList(), emptyList()))
        val NEEDS_SECRET_KEY = EncryptedParseResult.SecretKeyRequired(createdAtMs = 1L, vaultVersion = 5)

        // The steps
        const val GET_STARTED = "Get Started"
        const val PRIVACY_STEP = "Your privacy matters"
        const val PRIVACY = "I've read and agree to the Privacy Policy"
        const val PASSWORD_STEP = "Create your master password"
        const val RESTORE_FROM_BACKUP = "Restore from encrypted 1Key backup"
        const val CREATE_VAULT = "Create Vault"
        const val RESTORE = "Restore"
        const val SECRET_KEY_DIALOG = "Secret Key required"
        const val SCAN = "Scan QR from Emergency Kit"
        const val SECRET_KEY_STEP = "Your Secret Key"
        const val SAVE_AND_CONTINUE = "Save & Continue"
        const val SKIP = "Continue without Secret Key"
        const val SKIP_QUESTION = "Are you sure?"
        const val UNDERSTAND = "I understand the risks"
        const val SKIP_CONFIRM = "Skip Secret Key"

        // The last two pages
        const val KIT_PAGE = "Save your Emergency Kit"
        const val LOADING = "Loading..."
        const val SAVE = "Save Emergency Kit (PDF)"
        const val SAVE_AGAIN = "Save Emergency Kit again"
        const val KIT_SAVED = "Emergency Kit saved"
        const val CONFIRM = "I have saved my Emergency Kit somewhere safe."
        const val FINISH = "Finish setup"
        const val LEAVE_QUESTION = "Leave without saving?"
        const val READY_PAGE = "Your vault is ready"
        const val OPEN_VAULT = "Open Vault"

        // What the ready page says after a restore that could not bring back everything
        const val ONE_PASSKEY_NOT_SAVED =
            "1 passkey couldn't be saved. To add it, import the same backup again from Settings > Backup & Import."
        const val TWO_PASSKEYS_NOT_SAVED =
            "2 passkeys couldn't be saved. To add them, import the same backup again from Settings > Backup & Import."
        const val THREE_PASSKEYS_NOT_SAVED =
            "3 passkeys couldn't be saved. To add them, import the same backup again from Settings > Backup & Import."
        const val ONE_PASSKEY_NOT_READ = "1 passkey in the backup couldn't be read."
        const val TWO_PASSKEYS_NOT_READ = "2 passkeys in the backup couldn't be read."
        const val THREE_PASSKEYS_NOT_READ = "3 passkeys in the backup couldn't be read."
        const val ONE_ENTRY_NOT_READ = "1 entry in the backup couldn't be read."
        const val TWO_ENTRIES_NOT_READ = "2 entries in the backup couldn't be read."
        const val THREE_ENTRIES_NOT_READ = "3 entries in the backup couldn't be read."

        /**
         * A backup of two logins, with three passkeys between them, that also holds
         * [unreadableEntries] entries and [unreadablePasskeys] passkeys that cannot be read.
         */
        fun backupOf(unreadableEntries: Int = 0, unreadablePasskeys: Int = 0) = EncryptedParseResult.Success(
            ParsedImport(
                credentials = listOf(login("one", 1), login("two", 2, 3)),
                failed = List(unreadableEntries) { FailedEntry(rowIndex = 3 + it, reason = "Missing title") },
                unreadablePasskeys = unreadablePasskeys,
            ),
        )

        /** A login whose passkeys have the WebAuthn ids [webauthnIds]. */
        fun login(id: String, vararg webauthnIds: Int) = Credential(
            id = id, title = id, username = "ann", password = "pw", url = "https://example.com", notes = "",
            otpParams = null, tags = emptyList(), customFields = emptyList(), createdAt = 1L, updatedAt = 1L,
            passkeys = webauthnIds.map { webauthnId ->
                Passkey(
                    id = "", credentialId = id, rpId = "example.com", rpName = "Example",
                    userName = "ann", userDisplayName = "Ann", userHandle = byteArrayOf(1),
                    webauthnCredentialId = byteArrayOf(webauthnId.toByte()), privateKeyPkcs8 = byteArrayOf(2),
                    prfSecret = null, origin = PasskeyOrigin.Browser("https://example.com"), createdAt = 1L,
                    lastUsedAt = null, backedUpAt = 1L,
                )
            },
        )
    }
}
