package com.roufsyed.onekey.core.presentation.viewmodel

import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.testing.FakeUnlockSettings
import com.roufsyed.onekey.testing.FakeVault
import com.roufsyed.onekey.testing.newAppViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * What [AppViewModel] tells the redirect to the Lock screen. It has a copy of both answers for the
 * screens, and a copy can still be behind when the redirect decides.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModelTest {

    private val main = StandardTestDispatcher()
    private val vault = FakeVault()

    @Before fun setUp() = Dispatchers.setMain(main)

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun vaultOpen_is_the_vault_itself_and_not_the_copy_that_follows_it() = runTest(main) {
        val app = newAppViewModel(vault, FakeUnlockSettings())
        runCurrent()

        vault.open.value = true

        assertTrue(app.vaultOpen.first())
        assertFalse("The copy has not followed yet", app.isUnlocked.value)
    }

    @Test fun vaultExists_is_the_stored_answer_itself() = runTest(main) {
        val app = newAppViewModel(vault, FakeUnlockSettings())
        vault.setUp.value = true
        assertTrue(app.vaultExists.first())

        // "Delete vault" has cleared the auth store.
        vault.setUp.value = false

        assertFalse(app.vaultExists.first())
    }

    @Test fun keepsScreensOnLock_is_the_stored_setting_and_not_the_copy_that_follows_it() = runTest(main) {
        val app = newAppViewModel(
            vault,
            object : AppPreferencesRepository by FakeUnlockSettings() {
                // "Pick up where you left off" is on, and the flow has not loaded it yet.
                override fun isRestoreLastScreenOnUnlock(): Flow<Boolean> = flowOf(false)
                override suspend fun isRestoreLastScreenOnUnlockDirect(): Boolean = true
            },
        )

        assertTrue(app.keepsScreensOnLock())
    }
}
