package com.roufsyed.onekey.feature.settings.presentation.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.roufsyed.onekey.core.data.repository.AuthRepositoryImpl
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.security.AuthAttemptsStore
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.security.BootStamp
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.DeviceCapacityDetector
import com.roufsyed.onekey.core.security.HardwareKeyIsolationProbe
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.core.security.SP_PASSWORD_VERIFIER
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_ENABLED
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_WRAPPED
import com.roufsyed.onekey.core.security.SP_SK_ACTIVE_ALIAS_VERSION
import com.roufsyed.onekey.core.security.SP_SK_GENERATED_AT
import com.roufsyed.onekey.core.security.SP_SK_LAST_KIT_DOWNLOAD_AT
import com.roufsyed.onekey.core.security.SP_SK_OPTED_OUT
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.SecretKeyKeystoreWrapper
import com.roufsyed.onekey.core.security.SecretKeyTransition
import com.roufsyed.onekey.core.security.VaultKeyCopies
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyDisableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyEnableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyRotateUseCase
import com.roufsyed.onekey.feature.secretkey.pdf.EmergencyKitPdfGenerator
import com.roufsyed.onekey.feature.secretkey.scan.bytesToCanonicalSk
import com.roufsyed.onekey.feature.secretkey.scan.formatCanonicalSkForPrint
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FakeUnlockSettings
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.Gate
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.NoSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds

/**
 * An enable, rotate or disable of the Secret Key that a vault lock interrupts, through the view
 * model of the Secret Key screen.
 *
 * A change that has started runs to its end and its final save commits, whatever happens to the
 * screen: the use cases call the migrator in NonCancellable, and its locked work makes no check
 * for cancellation. A lock can close the screen meanwhile: unless "Pick up where you left off" is
 * on, the screens are dropped when the Lock screen comes up, and the view model's scope is
 * cancelled. The change's last steps must still run. The metadata it saves (the generation time,
 * the kit time, the opt-out flag) must be as after an uninterrupted change, so the screen that
 * opens next shows what the change left, the reminder to save a kit for a new Secret Key
 * included. And the new Secret Key must not go into the holder of the locked vault: the next
 * unlock reads it from its wrapped blob.
 *
 * Most cases lock the vault at one of three moments of the change: during its key derivation,
 * before its final save; while its final save commits; and after the change returned, while its
 * result is on its way back to the view model. A [Gate] holds the change there. Other cases lock
 * it earlier: the test holds the auth lock, and the change, started, waits to begin its locked
 * work with none of that work done. The tests wait for gates and coroutines, never for a length
 * of time. Then the screen either closes, and its view model, cleared, must make no printed
 * Secret Key and send no event; or the screen is still on top when the change ends, as while the
 * app is in the background, where the Lock screen comes up only on return, and its view model
 * lives on. A change that no lock interrupts works as before.
 *
 * Runs the real view model, use cases, migrator and [AuthRepositoryImpl] on [SimulatedDiskPrefs],
 * with [TestCrypto] for Argon2id and the vault's Keystore keys and [InMemorySkWrapper] for the
 * Keystore wrap of the Secret Key. The view model's work runs on one thread that stands in for
 * the main thread, and the migrator's on Dispatchers.Default, as in the app. Each view model sits
 * in a [ViewModelStore], so [ViewModelStore.clear] ends it as Android does when its screen goes:
 * it cancels the view model's scope.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SecretKeySettingsViewModelLockTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()
    private val stores = mutableListOf<ViewModelStore>()
    private var devices = 0

    private lateinit var context: Context

    /** The three changes, and the event each sends its screen when it succeeds. */
    private enum class Change(val succeeded: SecretKeySettingsEvent) {
        ENABLE(SecretKeySettingsEvent.EnableSucceeded),
        ROTATE(SecretKeySettingsEvent.RotateSucceeded),
        DISABLE(SecretKeySettingsEvent.DisableSucceeded),
    }

    /** Where a change is held while the vault locks. */
    private enum class Moment(val label: String) {
        DERIVATION("during its key derivation, before its final save"),
        FINAL_SAVE("while its final save commits"),
        RETURN("after it returned, on the way back to the view model"),
    }

    @Before fun setUp() {
        Dispatchers.setMain(main)
        context = RuntimeEnvironment.getApplication()
    }

    @After fun tearDown() {
        stores.forEach { it.clear() }
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
        main.close()
    }

    // -- A lock during the change ----------------------------------------------------

    @Test fun an_enable_that_a_lock_interrupts_saves_as_without_the_lock_and_keeps_the_secret_key_out_of_the_holder() {
        lockDuringEveryMoment(Change.ENABLE)
    }

    @Test fun a_rotate_that_a_lock_interrupts_saves_as_without_the_lock_and_keeps_the_secret_key_out_of_the_holder() {
        lockDuringEveryMoment(Change.ROTATE)
    }

    @Test fun a_disable_that_a_lock_interrupts_saves_as_without_the_lock_and_leaves_the_holder_empty() {
        lockDuringEveryMoment(Change.DISABLE)
    }

    @Test fun an_enable_that_a_lock_interrupts_before_its_locked_work_still_runs_to_its_end() {
        lockWhileItWaitsForTheAuthLock(Change.ENABLE)
    }

    @Test fun a_rotate_that_a_lock_interrupts_before_its_locked_work_still_runs_to_its_end() {
        lockWhileItWaitsForTheAuthLock(Change.ROTATE)
    }

    @Test fun a_disable_that_a_lock_interrupts_before_its_locked_work_still_runs_to_its_end() {
        lockWhileItWaitsForTheAuthLock(Change.DISABLE)
    }

    @Test fun a_change_whose_screen_closes_while_the_vault_stays_open_ends_as_without_that() {
        // An activity that Android ends ("Don't keep activities"), with no background lock.
        for (change in Change.entries) {
            val case = "$change, the screen closes while the vault stays open"
            val device = Device(change, Moment.DERIVATION)
            val screen = Screen(device)
            val startedAt = System.currentTimeMillis()

            val run = screen.startHeld(change, PASSWORD)
            screen.close()
            device.gate.release()
            awaitEnd(run)
            awaitMain()

            assertSavedAsAnUninterruptedChange(device, change, startedAt, case)
            assertTrue("$case: the vault stays open", device.keyHolder.isUnlocked())
            assertHolderAfterTheChange(device, change, case)
            assertTheClosedScreensViewModelDidNothingMore(screen, case)
            assertTheScreenOpenedNextShows(device, change, case)
        }
    }

    @Test fun a_wrong_password_whose_check_ends_after_the_screen_closed_is_not_counted() {
        val device = Device(Change.ROTATE, Moment.DERIVATION)
        val screen = Screen(device)

        val run = screen.startHeld(Change.ROTATE, WRONG_PASSWORD)
        device.lock()
        screen.close()
        device.gate.release()
        awaitEnd(run)

        assertEquals("The rotate must not happen", 1, device.prefs.getInt(SP_SK_ACTIVE_ALIAS_VERSION, 0))
        assertEquals(
            "The wrong password must not be counted: the next one is the first",
            1,
            device.attempts.incrementSecretKey(),
        )
    }

    // -- No lock ---------------------------------------------------------------------

    @Test fun a_wrong_password_while_the_screen_is_open_is_counted_and_shown_as_before() {
        val device = Device(Change.ROTATE)
        val screen = Screen(device)

        awaitEnd(screen.start(Change.ROTATE, WRONG_PASSWORD))
        awaitMain()

        assertEquals("The rotate must not happen", 1, device.prefs.getInt(SP_SK_ACTIVE_ALIAS_VERSION, 0))
        assertEquals(
            "The screen hears of the wrong password",
            listOf(SecretKeySettingsEvent.WrongPassword(attemptsRemaining = 2)),
            screen.events.toList(),
        )
        assertEquals(
            "The wrong password is counted: the next one is the second",
            2,
            device.attempts.incrementSecretKey(),
        )
    }

    @Test fun a_change_that_no_lock_interrupts_works_as_before() {
        for (change in Change.entries) {
            val case = "$change, no lock"
            val device = Device(change)
            val screen = Screen(device)
            val startedAt = System.currentTimeMillis()

            awaitEnd(screen.start(change, PASSWORD))
            awaitMain()

            assertSavedAsAnUninterruptedChange(device, change, startedAt, case)
            assertHolderAfterTheChange(device, change, case)
            assertEquals("$case: the screen hears of the change", listOf(change.succeeded), screen.events.toList())
            assertTheStateShows(screen.vm.state.value, device, change, case)
            val expectedPreview = when (change) {
                Change.ENABLE, Change.ROTATE ->
                    KitSecretKeyPreview.Loaded(formatCanonicalSkForPrint(bytesToCanonicalSk(device.wrappedSecretKey())))
                Change.DISABLE -> KitSecretKeyPreview.Loading
            }
            assertEquals("$case: the kit's preview", expectedPreview, screen.vm.kitSecretKeyPreview.value)
        }
    }

    // -- Helpers ---------------------------------------------------------------------

    /** [lockDuring] at each moment, with the screen closing and with it staying. */
    private fun lockDuringEveryMoment(change: Change) {
        for (moment in Moment.entries) {
            for (screenCloses in listOf(true, false)) lockDuring(change, moment, screenCloses)
        }
    }

    /**
     * Runs [change] on a new device and locks the vault at [moment]. With [screenCloses] the
     * screen then goes, as when the Lock screen comes up with "Pick up where you left off" off;
     * without, the screen is still on top when the change ends, as while the app is in the
     * background, and its view model lives on. Checks what the change leaves, then the next
     * unlock, and then the Secret Key screen that opens after it.
     */
    private fun lockDuring(change: Change, moment: Moment, screenCloses: Boolean) {
        val case = "$change, locked ${moment.label}, the screen " + if (screenCloses) "closes" else "stays"
        val device = Device(change, moment)
        val screen = Screen(device)
        val startedAt = System.currentTimeMillis()

        val run = screen.startHeld(change, PASSWORD)
        device.lock()
        if (screenCloses) screen.close()
        device.gate.release()
        awaitEnd(run)
        awaitMain()

        assertWhatTheChangeLeavesAfterTheLock(device, screen, change, startedAt, screenCloses, case)
    }

    /**
     * Runs [change] while the test holds the auth lock, as another call does while it derives a
     * key, and locks the vault once the change has started and waits to begin its locked work,
     * none of which it has done. Then the screen closes, or stays, as in [lockDuring]. Once the
     * auth lock is free, the change still runs to its end and leaves what a change that a lock
     * interrupts later leaves.
     */
    private fun lockWhileItWaitsForTheAuthLock(change: Change) {
        for (screenCloses in listOf(true, false)) {
            val case = "$change, locked while it waits for the auth lock, the screen " +
                if (screenCloses) "closes" else "stays"
            val device = Device(change)
            val screen = Screen(device)
            val startedAt = System.currentTimeMillis()
            val before = device.prefs.all

            runBlocking { device.guard.mutex.lock() }
            val run = try {
                screen.start(change, PASSWORD).also {
                    // The main thread has run the tap: the change has started and waits.
                    awaitMain()
                    device.lock()
                    if (screenCloses) screen.close()
                    assertEquals("$case: the change waits with none of its work done", before, device.prefs.all)
                }
            } finally {
                device.guard.mutex.unlock()
            }
            awaitEnd(run)
            awaitMain()

            assertWhatTheChangeLeavesAfterTheLock(device, screen, change, startedAt, screenCloses, case)
        }
    }

    /**
     * What [change] leaves when the vault locked before it ended: the change and its metadata,
     * saved as by an uninterrupted change; a locked vault that holds no Secret Key; and, as the
     * case may be, a closed screen whose view model did nothing more, or a screen still on top
     * that heard of the change and shows it. Then the next unlock, and the Secret Key screen
     * that opens after it.
     */
    private fun assertWhatTheChangeLeavesAfterTheLock(
        device: Device,
        screen: Screen,
        change: Change,
        startedAt: Long,
        screenCloses: Boolean,
        case: String,
    ) {
        assertSavedAsAnUninterruptedChange(device, change, startedAt, case)
        assertFalse("$case: the vault stays locked", device.keyHolder.isUnlocked())
        assertFalse("$case: the locked vault must hold no Secret Key", device.skHolder.isPresent())
        if (screenCloses) {
            assertTheClosedScreensViewModelDidNothingMore(screen, case)
        } else {
            assertEquals("$case: the screen hears of the change", listOf(change.succeeded), screen.events.toList())
            assertTheStateShows(screen.vm.state.value, device, change, case)
        }
        assertTheNextUnlockLoadsTheChange(device, change, case)
        assertTheScreenOpenedNextShows(device, change, case)
    }

    /**
     * The view model of a screen that closed while the change ran stops once it has saved the
     * change's metadata: it makes no printed Secret Key and sends no event.
     */
    private fun assertTheClosedScreensViewModelDidNothingMore(screen: Screen, case: String) {
        assertEquals(
            "$case: the view model of the closed screen makes no printed Secret Key",
            KitSecretKeyPreview.Loading,
            screen.vm.kitSecretKeyPreview.value,
        )
        assertEquals(
            "$case: the view model of the closed screen sends no event",
            emptyList<SecretKeySettingsEvent>(),
            screen.sent.toList(),
        )
    }

    /** What [change] saves when it ends: the change itself, and its metadata, on disk. */
    private fun assertSavedAsAnUninterruptedChange(device: Device, change: Change, startedAt: Long, case: String) {
        val prefs = device.prefs
        assertFalse("$case: no save may fail", device.guard.latched)
        assertEquals("$case: all that was saved must be on disk", prefs.all, prefs.onDisk())
        when (change) {
            Change.ENABLE -> {
                assertTrue("$case: Secret Key is on", prefs.getBoolean(SP_SECRET_KEY_ENABLED, false))
                assertTrue("$case: the generation time is saved", prefs.getLong(SP_SK_GENERATED_AT, 0L) >= startedAt)
                assertFalse("$case: no kit counts for the new Secret Key", prefs.contains(SP_SK_LAST_KIT_DOWNLOAD_AT))
                assertFalse("$case: the opt-out is gone", prefs.contains(SP_SK_OPTED_OUT))
            }
            Change.ROTATE -> {
                assertEquals("$case: the new Secret Key is active", 2, prefs.getInt(SP_SK_ACTIVE_ALIAS_VERSION, 0))
                assertTrue(
                    "$case: the generation time is the rotate's",
                    prefs.getLong(SP_SK_GENERATED_AT, 0L) >= startedAt,
                )
                assertFalse(
                    "$case: the kit saved for the old Secret Key no longer counts",
                    prefs.contains(SP_SK_LAST_KIT_DOWNLOAD_AT),
                )
            }
            Change.DISABLE -> {
                assertFalse("$case: Secret Key is off", prefs.getBoolean(SP_SECRET_KEY_ENABLED, true))
                assertFalse("$case: the wrapped Secret Key is gone", prefs.contains(SP_SECRET_KEY_WRAPPED))
                assertFalse("$case: no generation time is left", prefs.contains(SP_SK_GENERATED_AT))
                assertFalse("$case: no kit time is left", prefs.contains(SP_SK_LAST_KIT_DOWNLOAD_AT))
                assertTrue("$case: the opt-out is saved", prefs.getBoolean(SP_SK_OPTED_OUT, false))
            }
        }
    }

    /** The holder of a vault that is still open after [change]: the new Secret Key, or none after a disable. */
    private fun assertHolderAfterTheChange(device: Device, change: Change, case: String) {
        when (change) {
            Change.ENABLE, Change.ROTATE -> assertArrayEquals(
                "$case: the open vault holds the new Secret Key",
                device.wrappedSecretKey(),
                device.skHolder.withBytes { it.copyOf() },
            )
            Change.DISABLE -> assertFalse("$case: no Secret Key is held", device.skHolder.isPresent())
        }
    }

    /** The master password opens the vault, which then holds the Secret Key that [change] left. */
    private fun assertTheNextUnlockLoadsTheChange(device: Device, change: Change, case: String) {
        val unlock = runBlocking { device.repo.unlockWithPassword(PASSWORD.toCharArray()) }
        assertTrue("$case: the master password opens the vault, got $unlock", unlock is AppResult.Success)
        when (change) {
            Change.ENABLE, Change.ROTATE -> {
                val newSk = device.wrappedSecretKey()
                assertFalse("$case: the change made a new Secret Key", newSk.contentEquals(OLD_SK))
                assertArrayEquals(
                    "$case: the unlock loads the new Secret Key from its blob",
                    newSk,
                    device.skHolder.withBytes { it.copyOf() },
                )
            }
            Change.DISABLE -> assertFalse("$case: the unlock loads no Secret Key", device.skHolder.isPresent())
        }
    }

    /** What the Secret Key screen shows when it opens next, on a new view model. */
    private fun assertTheScreenOpenedNextShows(device: Device, change: Change, case: String) {
        assertTheStateShows(Screen(device).vm.state.value, device, change, "$case, the screen opened next")
    }

    /** [state] shows what [change] left: for a new Secret Key, that no kit is saved for it yet. */
    private fun assertTheStateShows(state: SecretKeyUiState, device: Device, change: Change, case: String) {
        when (change) {
            Change.ENABLE, Change.ROTATE -> {
                assertTrue("$case: Secret Key shows as on", state.isPresent)
                assertEquals(
                    "$case: the generation time shown",
                    device.prefs.getLong(SP_SK_GENERATED_AT, 0L),
                    state.generationDateMs,
                )
                assertNull("$case: no kit is saved for it", state.lastKitDownloadAtMs)
                assertTrue("$case: the screen asks for a kit for the new Secret Key", state.kitNotYetSavedAfterRotation)
            }
            Change.DISABLE -> {
                assertFalse("$case: Secret Key shows as off", state.isPresent)
                assertTrue("$case: the opt-out shows", state.optedOut)
                assertNull("$case: no generation time shows", state.generationDateMs)
            }
        }
    }

    /** Waits until [run] has ended, its finally included. The bound only keeps a broken test from hanging. */
    private fun awaitEnd(run: Job) = runBlocking { withTimeout(30.seconds) { run.join() } }

    /** Waits until the main thread has run everything queued on it so far. */
    private fun awaitMain() = runBlocking { withContext(main) {} }

    private fun newScope(dispatcher: CoroutineDispatcher): CoroutineScope =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    /**
     * A new device, with a vault set up for [change] through the real repository and open: a
     * password-only vault whose user skipped the Secret Key at sign-up for an enable, and for a
     * rotate or a disable a vault with [OLD_SK] and a kit saved for it. [gate] holds the change at
     * [moment].
     */
    private inner class Device(change: Change, moment: Moment? = null) {
        val prefs = SimulatedDiskPrefs()
        val crypto = TestCrypto()
        val guard = AuthStoreGuard(prefs)
        val skWrapper = InMemorySkWrapper(prefs, guard)
        val keyHolder = VaultKeyHolder()
        val skHolder = SecretKeyHolder()
        val attempts = AuthAttemptsStore()
        val scope = newScope(Dispatchers.IO)

        /** Holds the change in its final save, once that save has reached the disk. */
        private val finalSave = Gate("the final save of the change, once on disk")

        /** Holds the change after it returned, on its way back to the view model. */
        private val afterTheChange = Gate("the change, after it returned")

        val migrator: KdfMigrator = if (moment == Moment.RETURN) {
            HoldingMigrator(
                prefs, crypto, FixedCapacity(context), skWrapper, guard,
                vaultKeyCopiesOn(prefs, crypto), keyHolder, FakeBootStamp(context), afterTheChange,
            )
        } else {
            KdfMigrator(
                prefs, crypto, FixedCapacity(context), skWrapper, guard,
                vaultKeyCopiesOn(prefs, crypto), keyHolder, FakeBootStamp(context),
            )
        }

        val repo: AuthRepositoryImpl

        private val heldAt: Gate? = when (moment) {
            Moment.DERIVATION -> crypto.derivationGate
            Moment.FINAL_SAVE -> finalSave
            Moment.RETURN -> afterTheChange
            null -> null
        }

        /** Where this device holds the change; only a device made with a moment has one. */
        val gate: Gate get() = checkNotNull(heldAt) { "This device holds no change" }

        init {
            // DataStore creates the file on first write, so it must not exist yet.
            val file = File(tempFolder.root, "sk_lock_test_${devices++}.preferences_pb")
            val dataStore = PreferenceDataStoreFactory.create(scope = newScope(Dispatchers.IO), produceFile = { file })
            val startUp = newScope(Dispatchers.IO)
            repo = AuthRepositoryImpl(
                dataStore = dataStore,
                authPrefs = prefs,
                guard = guard,
                crypto = crypto,
                vaultKeyCopies = vaultKeyCopiesOn(prefs, crypto),
                bootStamp = FakeBootStamp(context),
                keyHolder = keyHolder,
                vaultVersionTracker = VaultVersionTracker(dataStore),
                syncEngine = NoSync,
                kdfMigrator = migrator,
                secretKeyWrapper = skWrapper,
                secretKeyHolder = skHolder,
                appScope = startUp,
            )
            runBlocking {
                startUp.coroutineContext.job.children.toList().forEach { it.join() }
                val signUp = when (change) {
                    Change.ENABLE -> repo.setupMasterPasswordOptingOutOfSecretKey(PASSWORD.toCharArray())
                    Change.ROTATE, Change.DISABLE ->
                        repo.setupMasterPasswordWithSecretKey(PASSWORD.toCharArray(), OLD_SK.copyOf())
                }
                assertTrue("sign-up: expected success, got $signUp", signUp is AppResult.Success)
            }
            if (change != Change.ENABLE) {
                assertTrue(
                    prefs.edit()
                        .putLong(SP_SK_GENERATED_AT, OLD_GENERATED_AT)
                        .putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, OLD_KIT_SAVED_AT)
                        .commit(),
                )
            }
            // The final save of a change is the save that writes the new password check.
            prefs.registerOnSharedPreferenceChangeListener { _, key ->
                if (key == SP_PASSWORD_VERIFIER) finalSave.pass()
            }
        }

        /** Locks the vault, as an auto-lock, the screen going off or the Lock button does. */
        fun lock() {
            assertTrue(runBlocking { repo.lock() } is AppResult.Success)
        }

        /** The Secret Key in the wrapped blob: the one that the last enable or rotate made. */
        fun wrappedSecretKey(): ByteArray = checkNotNull(skWrapper.unwrap()) { "No Secret Key is wrapped" }
    }

    /** The Secret Key screen, with a view model of its own, as the navigation graph gives it one. */
    private inner class Screen(private val device: Device) {
        private val store = ViewModelStore().also { stores += it }
        private val eventScope = newScope(main)
        val events: MutableList<SecretKeySettingsEvent> = CopyOnWriteArrayList()

        /**
         * Every event that the view model sends, also after its screen went. No screen listens
         * that long: this shows what the view model does once its screen is gone.
         */
        val sent: MutableList<SecretKeySettingsEvent> = CopyOnWriteArrayList()
        val vm: SecretKeySettingsViewModel

        init {
            val built = SecretKeySettingsViewModel(
                authRepository = device.repo,
                enableUseCase = SecretKeyEnableUseCase(
                    device.migrator, device.skHolder, device.skWrapper, device.keyHolder,
                ),
                disableUseCase = SecretKeyDisableUseCase(device.migrator, device.skHolder),
                rotateUseCase = SecretKeyRotateUseCase(
                    device.migrator, device.skHolder, device.skWrapper, device.keyHolder,
                ),
                wrapper = device.skWrapper,
                holder = device.skHolder,
                pdfGenerator = EmergencyKitPdfGenerator(),
                authAttemptsStore = device.attempts,
                lockReasonStore = LockReasonStore(FakeUnlockSettings(), device.scope),
                hardwareKeyIsolationProbe = HardwareKeyIsolationProbe(device.crypto, device.scope),
                autoLockManager = AutoLockManager(device.repo, FakeUnlockSettings()),
                authPrefs = device.prefs,
                authStoreGuard = device.guard,
            )
            vm = ViewModelProvider(
                store,
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T = built as T
                },
            )[SecretKeySettingsViewModel::class.java]
            eventScope.launch(start = CoroutineStart.UNDISPATCHED) { vm.event.collect { events += it } }
            newScope(main).launch(start = CoroutineStart.UNDISPATCHED) { vm.event.collect { sent += it } }
            // The view model's first read of the store.
            awaitMain()
        }

        /**
         * Confirms [change] with [password] in its dialog, on the main thread as the app does, and
         * returns the coroutine that runs it. That coroutine waits on the one main thread until
         * this has read it, so it cannot end, and leave the scope's children, before that.
         */
        fun start(change: Change, password: String): Job = runBlocking(main) {
            val scope = vm.viewModelScope.coroutineContext.job
            val before = scope.children.toSet()
            when (change) {
                Change.ENABLE -> vm.enable(password.toCharArray())
                Change.ROTATE -> vm.rotate(password.toCharArray())
                Change.DISABLE -> vm.disable(password.toCharArray())
            }
            (scope.children.toSet() - before).single()
        }

        /** As [start], and returns once the device's gate holds the change. */
        fun startHeld(change: Change, password: String): Job {
            device.gate.holdNext()
            val run = start(change, password)
            device.gate.awaitHeld()
            return run
        }

        /**
         * The screen goes, as the Lock screen drops it: what it collected ends with it, and then
         * [ViewModelStore.clear] cancels the view model's scope, as Android does.
         */
        fun close() {
            eventScope.cancel()
            store.clear()
        }
    }

    /**
     * The real migrator, with [afterTheChange] right after a Secret Key change returns, still on
     * Dispatchers.Default: the change has saved all it saves, and its result has yet to reach the
     * view model's thread.
     */
    private class HoldingMigrator(
        prefs: SharedPreferences,
        crypto: CryptoManager,
        capacity: DeviceCapacityDetector,
        skWrapper: SecretKeyKeystoreWrapper,
        guard: AuthStoreGuard,
        copies: VaultKeyCopies,
        keyHolder: VaultKeyHolder,
        bootStamp: BootStamp,
        private val afterTheChange: Gate,
    ) : KdfMigrator(prefs, crypto, capacity, skWrapper, guard, copies, keyHolder, bootStamp) {

        override suspend fun runSecretKeyTransition(
            masterPassword: CharArray,
            transition: SecretKeyTransition,
        ): AppResult<Unit> = withContext(Dispatchers.Default) {
            realTransition(masterPassword, transition).also { afterTheChange.pass() }
        }

        private suspend fun realTransition(masterPassword: CharArray, transition: SecretKeyTransition) =
            super.runSecretKeyTransition(masterPassword, transition)
    }

    private companion object {
        const val PASSWORD = "correct horse battery"
        const val WRONG_PASSWORD = "not the password"
        val OLD_SK = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 3 + 5).toByte() }
        const val OLD_GENERATED_AT = 1_000L
        const val OLD_KIT_SAVED_AT = 2_000L
    }
}
