package com.roufsyed.onekey.core.data.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [AppPreferencesRepositoryImpl] on a real DataStore in a temporary file, at the moment right
 * after a cold start when its flows still report the defaults.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppPreferencesRepositoryImplTest {

    @get:Rule val tempFolder = TemporaryFolder()

    @Test fun pick_up_where_you_left_off_is_read_from_the_store_before_the_flow_has_loaded() = runTest {
        val store = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            File(tempFolder.root, "settings.preferences_pb")
        }
        // The copy behind the flows loads on this scope, and nothing runs its scheduler.
        val notStarted = CoroutineScope(StandardTestDispatcher(TestCoroutineScheduler()))
        val settings = AppPreferencesRepositoryImpl(store, notStarted)
        assertFalse("Off by default", settings.isRestoreLastScreenOnUnlockDirect())

        settings.setRestoreLastScreenOnUnlock(true)

        assertTrue(settings.isRestoreLastScreenOnUnlockDirect())
        assertFalse("The flow has not loaded", settings.isRestoreLastScreenOnUnlock().first())
    }
}
