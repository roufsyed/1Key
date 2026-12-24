package com.roufsyed.onekey.feature.auth.presentation

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthViewModel
import com.roufsyed.onekey.testing.FakeUnlockSettings
import com.roufsyed.onekey.testing.FakeVault
import com.roufsyed.onekey.testing.newAuthViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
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
import org.robolectric.annotation.Config
import java.io.File

/**
 * [AuthViewModel.showSecurityUpdatePrompt]: the Lock screen asks for one master-password unlock to
 * finish the security update only while the vault has no password copy that such an unlock reads
 * ([AuthRepository.needsPasswordCopy]) and the periodic master-password check is off (D15-A of the
 * password-locked key plan). While that check is on, the prompt stays away whether or not the check
 * is due: the check itself asks for the master password once it is due. The prompt follows both
 * answers while the view model lives, and stays away until both have come.
 *
 * The view model's work runs on a test dispatcher that stands in for the main thread, and every
 * check lets all that is due there run first.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthViewModelSecurityUpdatePromptTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private val appScope = CoroutineScope(SupervisorJob() + main)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val vault = FakeVault()
    private val settings = RecheckSettings()
    private lateinit var attempts: DataStore<Preferences>

    @Before fun setUp() {
        Dispatchers.setMain(main)
        attempts = PreferenceDataStoreFactory.create(scope = ioScope) {
            File(tempFolder.root, "attempts.preferences_pb")
        }
    }

    @After fun tearDown() {
        appScope.cancel()
        ioScope.cancel()
        Dispatchers.resetMain()
    }

    @Test fun the_prompt_shows_only_while_a_password_copy_is_needed_and_the_recheck_is_off() {
        for (needed in listOf(false, true)) {
            for (recheckOn in listOf(false, true)) {
                vault.passwordCopyNeeded.value = needed
                settings.recheckEnabled.value = recheckOn

                val vm = newViewModel()

                assertEquals(
                    "Password copy ${if (needed) "needed" else "stored"}, recheck ${if (recheckOn) "on" else "off"}",
                    needed && !recheckOn,
                    vm.showSecurityUpdatePrompt.value,
                )
            }
        }
    }

    @Test fun while_the_recheck_is_on_the_prompt_stays_away_whether_or_not_the_check_is_due() {
        vault.passwordCopyNeeded.value = true
        settings.recheckEnabled.value = true

        // Last passed long ago: the check is due.
        settings.lastMasterPasswordAt.value = 0L
        val due = newViewModel()
        assertTrue("The check must be due", due.requiresMasterPasswordRecheck.value)
        assertFalse("No prompt while the check is due", due.showSecurityUpdatePrompt.value)

        // Just passed: the check is not due.
        settings.lastMasterPasswordAt.value = System.currentTimeMillis()
        val notDue = newViewModel()
        assertFalse("The check must not be due", notDue.requiresMasterPasswordRecheck.value)
        assertFalse("No prompt while the check is on and not due", notDue.showSecurityUpdatePrompt.value)
    }

    @Test fun the_prompt_goes_as_soon_as_the_password_copy_is_stored() {
        vault.passwordCopyNeeded.value = true
        val vm = newViewModel()
        assertTrue("Before the password copy is stored", vm.showSecurityUpdatePrompt.value)

        vault.passwordCopyNeeded.value = false
        main.scheduler.runCurrent()

        assertFalse("Once the password copy is stored", vm.showSecurityUpdatePrompt.value)
    }

    @Test fun the_prompt_follows_the_recheck_setting() {
        vault.passwordCopyNeeded.value = true
        val vm = newViewModel()
        assertTrue("Recheck off", vm.showSecurityUpdatePrompt.value)

        settings.recheckEnabled.value = true
        main.scheduler.runCurrent()
        assertFalse("Recheck turned on", vm.showSecurityUpdatePrompt.value)

        settings.recheckEnabled.value = false
        main.scheduler.runCurrent()
        assertTrue("Recheck turned off again", vm.showSecurityUpdatePrompt.value)
    }

    @Test fun no_prompt_before_the_recheck_setting_is_read_nor_when_it_comes_as_on() {
        vault.passwordCopyNeeded.value = true
        settings.recheckEnabled.value = null

        val vm = newViewModel()
        assertFalse("Before the recheck setting is read", vm.showSecurityUpdatePrompt.value)

        // On, as the real settings give it until their file has loaded.
        settings.recheckEnabled.value = true
        main.scheduler.runCurrent()
        assertFalse("The recheck setting read as on", vm.showSecurityUpdatePrompt.value)
    }

    // -- Harness ----------------------------------------------------------------------

    /** A new view model on [vault] and [settings], once all that is due on the main thread has run. */
    private fun newViewModel(): AuthViewModel =
        newAuthViewModel(vault, settings, attempts, appScope).also { main.scheduler.runCurrent() }

    /**
     * [FakeUnlockSettings] with the periodic master-password check that a test sets: off until a
     * test turns it on, and last passed long ago. While a test sets [recheckEnabled] to null,
     * whether the check is on has not been read yet.
     */
    private class RecheckSettings : AppPreferencesRepository by FakeUnlockSettings() {
        val recheckEnabled = MutableStateFlow<Boolean?>(false)
        val lastMasterPasswordAt = MutableStateFlow(0L)

        override fun isMasterPasswordRecheckEnabled(): Flow<Boolean> = recheckEnabled.filterNotNull()
        override fun getLastMasterPasswordTimestamp(): Flow<Long> = lastMasterPasswordAt
    }
}
