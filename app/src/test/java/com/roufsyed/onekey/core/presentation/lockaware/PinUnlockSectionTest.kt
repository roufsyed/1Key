package com.roufsyed.onekey.core.presentation.lockaware

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
import com.roufsyed.onekey.testing.ComposedActivity
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What [PinUnlockSection] does with the typed digits when the vault locks again after it accepted
 * them. Digits left in the field would open the vault from the keyboard's Done key, for whoever
 * holds the phone then. The tests drive the field through its semantics, as TalkBack does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PinUnlockSectionTest {

    private var state by mutableStateOf<AuthUiState>(AuthUiState.Idle)
    private val submitted = mutableListOf<String>()
    private lateinit var activity: ComposedActivity

    @Before fun showSection() {
        activity = ComposedActivity(StandardTestDispatcher()) {
            PinUnlockSection(
                state = state,
                lockoutUntilMs = null,
                onPinSubmit = { submitted += it },
                onFallbackToPassword = {},
            )
        }
    }

    @After fun close() = activity.close()

    @Test fun the_digits_stay_through_the_unlock_and_go_when_the_vault_locks_again() {
        type("123456")
        assertEquals("Sent at the sixth digit", listOf("123456"), submitted)
        show(AuthUiState.Loading)
        show(AuthUiState.Unlocked)
        assertEquals("Dots during the unlock animation", 6, digits())

        show(AuthUiState.Idle)

        assertEmptyAndReady()
    }

    @Test fun the_digits_go_when_the_vault_locked_again_before_the_unlock_showed() {
        type("123456")
        show(AuthUiState.Loading)
        assertEquals("Dots while it is checked", 6, digits())

        show(AuthUiState.Idle)

        assertEmptyAndReady()
    }

    @Test fun the_digits_go_when_the_app_was_left_before_the_check_showed() {
        type("123456")

        // The check, the unlock and the next lock all happen while the app is away, where the
        // state on screen stands still.
        leaveTheAppAndReturn()

        assertEmptyAndReady()
    }

    @Test fun the_dots_stay_when_the_app_was_left_while_the_PIN_is_checked_or_just_accepted() {
        type("123456")
        for (next in listOf(AuthUiState.Loading, AuthUiState.Unlocked)) {
            show(next)
            leaveTheAppAndReturn()
            assertEquals("Dots at $next", 6, digits())
        }
    }

    @Test fun digits_that_are_being_typed_stay() {
        for (typed in listOf("1", "12", "123", "1234", "12345")) {
            type(typed)
            assertEquals(typed.length, digits())
        }
        leaveTheAppAndReturn()
        assertEquals("After a look at another app", 5, digits())
    }

    /** Done sends nothing, and the field takes a new PIN. */
    private fun assertEmptyAndReady() {
        assertEquals("Digits left", 0, digits())
        field().config[SemanticsActions.OnImeAction].action!!()
        assertEquals("Sent by Done", listOf("123456"), submitted)
        type("654321")
        assertEquals("Sent after typing again", listOf("123456", "654321"), submitted)
    }

    // Each step is followed by a second, longer than any animation of the section except the
    // endless one of the progress circle.

    private fun show(next: AuthUiState) {
        state = next
        activity.pass(1_000)
    }

    private fun leaveTheAppAndReturn() {
        activity.leave()
        activity.pass(1_000)
        activity.comeBack()
        activity.pass(1_000)
    }

    private fun type(digits: String) {
        field().config[SemanticsActions.SetText].action!!(AnnotatedString(digits))
        activity.pass(1_000)
    }

    private fun digits(): Int = field().config[SemanticsProperties.EditableText].length

    private fun field(): SemanticsNode = activity.semantics().single { SemanticsActions.SetText in it.config }
}
