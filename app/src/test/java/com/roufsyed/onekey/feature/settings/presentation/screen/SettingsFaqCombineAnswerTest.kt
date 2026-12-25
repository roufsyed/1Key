package com.roufsyed.onekey.feature.settings.presentation.screen

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.roufsyed.onekey.testing.ComposedActivity
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The FAQ answer "What happens to the entry I combine?" word for word, with the one sentence that
 * says a value not chosen can also be kept as a custom field, except for 2FA. The screen is the
 * real one, read through its semantics, as TalkBack does. The FAQ shows an answer only once its
 * question is tapped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsFaqCombineAnswerTest {

    private lateinit var activity: ComposedActivity

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
    }

    @Test fun the_combine_answer_says_the_other_value_can_also_be_kept_as_a_custom_field() {
        activity = ComposedActivity(StandardTestDispatcher()) { SettingsFaqScreen(onBack = {}) }

        val question = activity.semantics().singleOrNull { SemanticsActions.OnClick in it.config && QUESTION in it.texts() }
            ?: throw AssertionError("No question \"$QUESTION\" on screen, with ${texts()}")
        question.config[SemanticsActions.OnClick].action!!()
        activity.pass(1_000)

        val answer = texts().singleOrNull { it.startsWith(ANSWER_START) }
            ?: throw AssertionError("No answer to \"$QUESTION\", with ${texts()}")
        assertEquals(ANSWER, answer)
    }

    private fun texts(): List<String> = activity.semantics().flatMap { it.texts() }

    private fun SemanticsNode.texts(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private companion object {
        const val QUESTION = "What happens to the entry I combine?"
        const val ANSWER_START = "The entry you started from stays."

        /** The answer as it was, with the new sentence right after "...you choose which to keep." */
        const val ANSWER = "The entry you started from stays. Where both entries have a title, sign-in, website or " +
            "2FA and they differ, you choose which to keep. Except for 2FA, you can also keep the other one as " +
            "a custom field, with a label you choose. Everything else from the other entry is added: its " +
            "passkeys, history, notes, categories and custom fields, and anything this entry lacks. 1Key asks " +
            "first before giving a password a website it was never saved with.\n\n" +
            "A title, username, password or website you don't keep is saved in this entry's history. A 2FA " +
            "you don't keep is not, and the review warns you.\n\n" +
            "If the recycle bin is on, the other entry then moves to the bin and stays as long as the bin " +
            "keeps deleted items. To get it back as a separate entry, restore it, and if 1Key says it's " +
            "already in your vault, choose Keep both. It comes back without its passkeys. If the bin is off, " +
            "it is deleted permanently. The review says which applies before you tap Combine."
    }
}
