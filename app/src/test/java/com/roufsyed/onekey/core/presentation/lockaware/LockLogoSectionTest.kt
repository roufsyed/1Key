package com.roufsyed.onekey.core.presentation.lockaware

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
import com.roufsyed.onekey.testing.ComposedActivity
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [LockLogoSection] when the vault locks again in the middle of the unlock animation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LockLogoSectionTest {

    /** Loading does nothing to the key, so the test starts from the position in which it is drawn first. */
    private var state by mutableStateOf<AuthUiState>(AuthUiState.Loading)
    private lateinit var activity: ComposedActivity

    @Before fun showLogo() {
        activity = ComposedActivity(StandardTestDispatcher()) { LockLogoSection(state) }
    }

    @After fun close() = activity.close()

    @Test fun the_key_is_back_at_rest_when_a_lock_cuts_the_unlock_animation_short() {
        val atRest = activity.boundsOf(KEY)
        state = AuthUiState.Unlocked
        activity.pass(240)
        assertNotEquals("During the animation", atRest, activity.boundsOf(KEY))

        state = AuthUiState.Idle
        activity.pass(100)

        assertEquals("After the lock", atRest, activity.boundsOf(KEY))
    }

    private companion object {
        const val KEY = "1Key app icon"
    }
}
