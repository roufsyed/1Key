package com.roufsyed.onekey.feature.settings.presentation.screen

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.roufsyed.onekey.testing.ComposedActivity
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The texts of the FAQ and the Privacy Policy, the pages that the settings search lists under Help,
 * that say how the vault key is locked, as the owner's answers of 2026-12-25 set them: on Privacy
 * Policy, the item about the vault key (answer 2B, its bracket widened so it is also true for an
 * older vault that has no password copy yet), and in the FAQ answer "How is my master password
 * protected on this device?", the exceptions to the rule that the key of the quick unlock copy can
 * be used only while the phone is unlocked (answer 3C).
 *
 * The screens are the real ones, read through their semantics, as TalkBack does. The FAQ shows an
 * answer only once its question is tapped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsHelpPagesTextsTest {

    private lateinit var activity: ComposedActivity

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
    }

    @Test fun the_privacy_page_says_that_the_vault_key_is_locked_in_up_to_two_ways() {
        activity = ComposedActivity(StandardTestDispatcher()) { SettingsPrivacyPolicyScreen(onBack = {}) }

        assertTrue("The item about the vault key, with ${texts()}", VAULT_KEY_ITEM in texts())
    }

    @Test fun the_FAQ_names_the_exceptions_to_the_unlocked_phone_rule_of_the_quick_unlock_key() {
        activity = ComposedActivity(StandardTestDispatcher()) { SettingsFaqScreen(onBack = {}) }

        click(question(PROTECTED_QUESTION))

        val answer = texts().singleOrNull { it.startsWith(PROTECTED_ANSWER_START) }
            ?: throw AssertionError("No answer to \"$PROTECTED_QUESTION\", with ${texts()}")
        assertTrue("The rule with its exceptions, in: $answer", UNLOCKED_DEVICE_RULE in answer)
    }

    /** The question [text] of the FAQ, which opens its answer when tapped. */
    private fun question(text: String): SemanticsNode =
        activity.semantics().singleOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
            ?: throw AssertionError("No question \"$text\" on screen, with ${texts()}")

    private fun click(node: SemanticsNode) {
        node.config[SemanticsActions.OnClick].action!!()
        activity.pass(1_000)
    }

    private fun texts(): List<String> = activity.semantics().flatMap { it.texts() }

    private fun SemanticsNode.texts(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private companion object {
        /**
         * The owner's answer 2B, with its bracket widened as the FAQ's matching paragraph is, so it is also true
         * for an older vault that has no password copy yet.
         */
        const val VAULT_KEY_ITEM = "Random vault key, locked in up to two ways. The vault key is 256 random " +
            "bits made on this device, not derived from your master password (vaults created by earlier " +
            "versions keep their original key, and have the copy that opens with your master password once " +
            "you have unlocked with that password after the update - see below). One copy opens only with " +
            "your master password " +
            "(and your Secret Key, if it is on). While PIN or biometric unlock is on, 1Key also keeps a copy " +
            "that a key inside the Android Keystore (TEE / StrongBox on supported devices) alone can open, " +
            "so those quick unlocks work. On Android 9+ that key additionally requires the device to be " +
            "unlocked, unless the phone has no PIN, pattern or password, or had none when that key was " +
            "made, or the quick unlock copy is on 1Key's older kind of key, which has no such rule."

        const val PROTECTED_QUESTION = "How is my master password protected on this device?"
        const val PROTECTED_ANSWER_START = "1Key never stores your master password."

        /** The sentence of that answer, with the exceptions of the owner's answer 3C, word for word. */
        const val UNLOCKED_DEVICE_RULE = "On Android 9 and above, the key that wraps the quick unlock copy " +
            "additionally requires the device screen to be unlocked before it can be used, so even with " +
            "the phone in hand, an attacker cannot use the quick unlock copy to unwrap the vault key on a " +
            "locked device - unless the phone has no PIN, pattern or password, or had none when that key " +
            "was made, or the quick unlock copy is on 1Key's older kind of key, which has no such rule."
    }
}
