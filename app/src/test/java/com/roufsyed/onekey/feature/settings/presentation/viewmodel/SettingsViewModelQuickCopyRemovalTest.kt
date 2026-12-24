package com.roufsyed.onekey.feature.settings.presentation.viewmodel

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository.QuickCopyRemoval
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.VaultEntries
import com.roufsyed.onekey.testing.newSettingsViewModel
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * When [SettingsViewModel] tells the Settings screen that the quick copy of the vault key stays
 * until a later master-password unlock may remove it ([SettingsEvent.QuickCopyRemovalPending],
 * for message BE3 of the password-locked key plan): after a removal of the PIN and after a
 * turn-off of Biometric Unlock, each only when the repository says that the removal of the quick
 * copy waits ([QuickCopyRemoval.PENDING]). After a removal of the PIN it comes right after
 * [SettingsEvent.PinRemoved]. When nothing waits, each sends what it sent before: the removal
 * [SettingsEvent.PinRemoved] alone, and the turn-off nothing.
 *
 * The view model's work runs on a test dispatcher that stands in for the main thread, and has run
 * to its end before each check; the repository is a double that answers each call at once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsViewModelQuickCopyRemovalTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()
    private val vault = AnsweringVault()
    private val events = mutableListOf<SettingsEvent>()
    private lateinit var vm: SettingsViewModel

    @Before fun setUp() {
        Dispatchers.setMain(main)
        val authPrefs = SimulatedDiskPrefs()
        val timings = PreferenceDataStoreFactory.create(scope = newScope(Dispatchers.IO)) {
            File(tempFolder.root, "timings.preferences_pb")
        }
        vm = newSettingsViewModel(vault, VaultEntries(), authPrefs, AuthStoreGuard(authPrefs), newScope(main), timings)
        newScope(main).launch(start = CoroutineStart.UNDISPATCHED) { vm.event.collect { events += it } }
        main.scheduler.runCurrent()
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
    }

    @Test fun a_removal_of_the_PIN_that_leaves_the_quick_copy_waiting_says_so_after_PinRemoved() {
        vault.removal = QuickCopyRemoval.PENDING

        vm.removePinWithVerification(PASSWORD.toCharArray())
        main.scheduler.runCurrent()

        assertEquals("One removal", 1, vault.removals.get())
        assertEquals(listOf(SettingsEvent.PinRemoved, SettingsEvent.QuickCopyRemovalPending), events)
    }

    @Test fun a_removal_of_the_PIN_that_leaves_nothing_waiting_sends_PinRemoved_alone() {
        vault.removal = QuickCopyRemoval.NONE_PENDING

        vm.removePinWithVerification(PASSWORD.toCharArray())
        main.scheduler.runCurrent()

        assertEquals("One removal", 1, vault.removals.get())
        assertEquals(listOf(SettingsEvent.PinRemoved), events)
    }

    @Test fun a_switch_off_that_leaves_the_quick_copy_waiting_says_so() {
        vault.removal = QuickCopyRemoval.PENDING

        vm.disableBiometricUnlock()
        main.scheduler.runCurrent()

        assertEquals("One switch-off", 1, vault.switchOffs.get())
        assertEquals(listOf(SettingsEvent.QuickCopyRemovalPending), events)
    }

    @Test fun a_switch_off_that_leaves_nothing_waiting_sends_nothing() {
        vault.removal = QuickCopyRemoval.NONE_PENDING

        vm.disableBiometricUnlock()
        main.scheduler.runCurrent()

        assertEquals("One switch-off", 1, vault.switchOffs.get())
        assertEquals(emptyList<SettingsEvent>(), events)
    }

    // -- Harness ----------------------------------------------------------------------

    /**
     * An open vault that answers each removal of the PIN, and each switch-off of Biometric
     * Unlock, with success and [removal], and counts them.
     */
    private class AnsweringVault : AuthRepository by unused() {
        val removals = AtomicInteger()
        val switchOffs = AtomicInteger()
        @Volatile var removal = QuickCopyRemoval.NONE_PENDING

        override fun isPinSetup(): Flow<Boolean> = flowOf(true)
        override fun observeActiveKdfPreset(): Flow<KdfPreset> = flowOf(KdfPreset.STANDARD)
        override fun observeActiveKdfCustomParams(): Flow<Pair<Int, Int>?> = flowOf(null)
        override fun observeIsSecretKeyEnabled(): Flow<Boolean> = flowOf(false)
        override fun observeSecretKeyOptedOut(): Flow<Boolean> = flowOf(false)
        override suspend fun removePinWithPassword(password: CharArray): AppResult<QuickCopyRemoval> {
            removals.incrementAndGet()
            return AppResult.Success(removal)
        }
        override suspend fun disableBiometricUnlock(): AppResult<QuickCopyRemoval> {
            switchOffs.incrementAndGet()
            return AppResult.Success(removal)
        }
    }

    private fun newScope(dispatcher: CoroutineDispatcher): CoroutineScope =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    private companion object {
        const val PASSWORD = "correct horse battery"
    }
}
