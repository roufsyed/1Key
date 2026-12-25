package com.roufsyed.onekey.feature.vault.presentation.screen.passkey

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.view.children
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import com.roufsyed.onekey.core.domain.usecase.PasskeyNames
import com.roufsyed.onekey.core.domain.usecase.PasskeyNamesEditOutcome
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/**
 * The edit button on a passkey's card in the entry view and the dialog it opens for the passkey's
 * site name, account name and username. The section, its rows and the dialog are the real ones;
 * the save is a double that records what the dialog sends and ends as the test says. The tests
 * drive the screen through its semantics, as TalkBack does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PasskeysSectionEditNamesTest {

    private val main = StandardTestDispatcher()
    private lateinit var activity: ComposedActivity

    /** Each save the dialog asked for: the passkey and the names. */
    private val saves = mutableListOf<Pair<PasskeySummary, PasskeyNames>>()

    /** How each save ends; it may wait. */
    private var answer: suspend () -> PasskeyNamesEditOutcome = { PasskeyNamesEditOutcome.SAVED }

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        Dispatchers.resetMain()
    }

    @Test fun the_edit_button_shows_on_the_detailed_row_only_when_it_has_an_action() {
        var editable by mutableStateOf(true)
        var edits = 0
        activity = ComposedActivity(main) {
            PasskeyRow(
                passkey = GITHUB,
                onEdit = if (editable) ({ edits++ }) else null,
                onMove = {},
                onDelete = {},
                detailed = true,
            )
        }
        pass(1_000)
        assertTrue("No $EDIT, with ${descriptions()}", EDIT in descriptions())

        click(EDIT)
        assertEquals(1, edits)

        editable = false
        pass(1_000)
        assertFalse("$EDIT without an action", EDIT in descriptions())
        assertTrue("Move and Delete stay, with ${descriptions()}", MOVE in descriptions() && DELETE in descriptions())
    }

    @Test fun edit_opens_the_dialog_filled_with_the_stored_names() {
        show()

        click(EDIT)

        assertTrue("No dialog, with ${texts()}", TITLE in texts())
        assertTrue("No explanation, with ${texts()}", INTRO in texts())
        assertEquals("GitHub", valueOf(SITE_NAME))
        assertEquals("Octo Cat", valueOf(ACCOUNT_NAME))
        assertEquals("octocat", valueOf(USERNAME))
        val tops = listOf(SITE_NAME, ACCOUNT_NAME, USERNAME).map { field(it).positionInRoot.y }
        assertEquals("The fields, top to bottom: $tops", tops.sorted(), tops)
    }

    @Test fun a_pasted_line_break_keeps_each_field_one_line_tall_and_is_saved_as_a_space() {
        show()
        click(EDIT)
        val labels = listOf(SITE_NAME, ACCOUNT_NAME, USERNAME)
        val heights = labels.map { field(it).size.height }

        type(SITE_NAME, "Work\nGitHub")
        type(ACCOUNT_NAME, "Octo\r\nCat")
        type(USERNAME, "octo\ncat")

        assertEquals("The fields' heights", heights, labels.map { field(it).size.height })
        click(SAVE)
        assertEquals(
            listOf(GITHUB to PasskeyNames(rpName = "Work GitHub", userName = "octo cat", userDisplayName = "Octo Cat")),
            saves,
        )
    }

    @Test fun save_is_enabled_only_once_a_name_differs_from_the_stored_one_after_trimming() {
        show()
        click(EDIT)
        assertFalse("Save with nothing changed", isEnabled(SAVE))

        type(SITE_NAME, "  GitHub ")
        assertFalse("Save with only spaces added", isEnabled(SAVE))

        type(SITE_NAME, "Work GitHub")
        assertTrue("Save after a change", isEnabled(SAVE))

        type(SITE_NAME, "GitHub")
        assertFalse("Save after changing it back", isEnabled(SAVE))

        // The site name may be left blank: the card then shows the site's address.
        type(SITE_NAME, " ")
        assertTrue("Save with a blank site name", isEnabled(SAVE))
    }

    @Test fun without_an_account_name_or_a_username_save_is_disabled_and_the_username_field_says_why() {
        show()
        click(EDIT)

        type(ACCOUNT_NAME, "")
        assertFalse("An error with a username left, with ${texts()}", NEEDS_NAME in texts())
        type(USERNAME, "  ")

        assertTrue("The username field must say why, with ${field(USERNAME).texts()}", NEEDS_NAME in field(USERNAME).texts())
        assertTrue("The account name field shows an error", isError(ACCOUNT_NAME))
        assertTrue("The username field shows an error", isError(USERNAME))
        assertFalse("The site name field shows no error", isError(SITE_NAME))
        assertFalse("Save without an account name or a username", isEnabled(SAVE))

        type(ACCOUNT_NAME, "Octo")
        assertFalse("The error stays after an account name, with ${texts()}", NEEDS_NAME in texts())
        assertFalse(isError(ACCOUNT_NAME) || isError(USERNAME))
        assertTrue("Save with an account name", isEnabled(SAVE))
    }

    @Test fun save_sends_the_trimmed_names_of_that_passkey_and_closes_the_dialog() {
        // The second of two cards, so the dialog cannot fall back on the first passkey.
        show(passkeys = listOf(GITHUB, GITLAB))
        click("Edit names of passkey for gitlab.com")
        assertEquals("GitLab", valueOf(SITE_NAME))
        type(SITE_NAME, "  Work GitLab ")
        type(USERNAME, " octo ")

        click(SAVE)

        assertEquals(
            listOf(GITLAB to PasskeyNames(rpName = "Work GitLab", userName = "octo", userDisplayName = "Octo Cat")),
            saves,
        )
        assertFalse("The dialog stays open, with ${texts()}", TITLE in texts())
    }

    @Test fun cancel_closes_the_dialog_and_saves_nothing() {
        show()
        click(EDIT)
        type(SITE_NAME, "Work GitHub")

        click(CANCEL)

        assertTrue("Saved on Cancel: $saves", saves.isEmpty())
        assertFalse("The dialog stays open, with ${texts()}", TITLE in texts())
    }

    @Test fun a_failed_save_keeps_the_dialog_with_what_was_typed_and_says_so() {
        answer = { PasskeyNamesEditOutcome.FAILED }
        show()
        click(EDIT)
        type(SITE_NAME, "Work GitHub")

        click(SAVE)

        assertTrue("The dialog must stay open, with ${texts()}", TITLE in texts())
        assertTrue("No message, with ${texts()}", SAVE_FAILED in texts())
        assertEquals("Work GitHub", valueOf(SITE_NAME))
        assertTrue("Save again", isEnabled(SAVE))
        val message = activity.semantics().single { SAVE_FAILED in it.texts() }
        assertEquals("The message is in the error colour", ERROR_COLOUR, colourOf(message))

        // The next try starts without the old message.
        val retry = CompletableDeferred<PasskeyNamesEditOutcome>()
        answer = { retry.await() }
        click(SAVE)
        assertFalse("The old message while saving again, with ${texts()}", SAVE_FAILED in texts())
        retry.complete(PasskeyNamesEditOutcome.SAVED)
        pass(1_000)
        assertFalse("The dialog stays open, with ${texts()}", TITLE in texts())
        assertEquals(2, saves.size)
    }

    @Test fun a_passkey_that_is_gone_closes_the_dialog_without_a_message() {
        answer = { PasskeyNamesEditOutcome.GONE }
        show()
        click(EDIT)
        type(SITE_NAME, "Work GitHub")

        click(SAVE)

        assertFalse("The dialog stays open, with ${texts()}", TITLE in texts())
        assertFalse(SAVE_FAILED in texts())
    }

    @Test fun a_locked_vault_leaves_the_dialog_as_it_is() {
        answer = { PasskeyNamesEditOutcome.VAULT_LOCKED }
        show()
        click(EDIT)
        type(SITE_NAME, "Work GitHub")

        click(SAVE)

        assertTrue("The dialog must stay open, with ${texts()}", TITLE in texts())
        assertFalse("A message while locked, with ${texts()}", SAVE_FAILED in texts())
        assertEquals("Work GitHub", valueOf(SITE_NAME))
        assertTrue("Save again after the unlock", isEnabled(SAVE))
    }

    @Test fun one_tap_saves_once_and_save_waits_while_the_names_are_saved() {
        val written = CompletableDeferred<PasskeyNamesEditOutcome>()
        answer = { written.await() }
        show()
        click(EDIT)
        type(SITE_NAME, "Work GitHub")

        // Two taps before the next frame.
        val save = button(SAVE)
        save.config[SemanticsActions.OnClick].action!!()
        save.config[SemanticsActions.OnClick].action!!()
        pass(1_000)

        assertEquals(1, saves.size)
        assertFalse("Save while the names are saved", isEnabled(SAVE))
        written.complete(PasskeyNamesEditOutcome.SAVED)
        pass(1_000)
        assertFalse("The dialog stays open, with ${texts()}", TITLE in texts())
        assertEquals(1, saves.size)
    }

    @Test fun what_was_typed_stays_through_a_rotation_and_android_closing_the_app() {
        show()
        click(EDIT)
        type(SITE_NAME, "Work GitHub")
        type(USERNAME, "")

        activity.rotate()
        pass(1_000)
        assertTrue("The dialog after a rotation, with ${texts()}", TITLE in texts())
        assertEquals("Work GitHub", valueOf(SITE_NAME))
        assertEquals("", valueOf(USERNAME))
        assertEquals("Octo Cat", valueOf(ACCOUNT_NAME))

        activity.leave()
        show(saved = activity.saveAndClose())
        assertTrue("The dialog after Android closed the app, with ${texts()}", TITLE in texts())
        assertEquals("Work GitHub", valueOf(SITE_NAME))
        assertEquals("", valueOf(USERNAME))
        assertTrue("Save", isEnabled(SAVE))
    }

    /**
     * The narrowest phone, with the fonts measured as on a device: the card's three buttons keep
     * their 48dp each, and the site name keeps the rest of the row, shortened only when it does
     * not fit there.
     */
    @Config(qualifiers = "w320dp-h640dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun at_320dp_the_site_name_still_shows_beside_three_full_size_buttons() {
        val longName = "GitHub Enterprise Cloud for the Example Organisation"
        show(passkeys = listOf(GITHUB.withSiteName(longName), GITLAB))
        val density = activity.activity.resources.displayMetrics.density
        assertEquals("The window's width in dp", 320f, activity.activity.window.decorView.width / density, 0.5f)

        for ((site, rpId) in listOf(longName to "github.com", "GitLab" to "gitlab.com")) {
            val edit = activity.boundsOf("Edit names of passkey for $rpId")
            val move = activity.boundsOf("Move passkey for $rpId to another entry")
            val delete = activity.boundsOf("Delete passkey for $rpId")
            assertEquals("Edit to Move, in dp", 48f, (move.left - edit.left) / density, 0.5f)
            assertEquals("Move to Delete, in dp", 48f, (delete.left - move.left) / density, 0.5f)
            assertEquals("Delete's width, in dp", 40f, delete.width / density, 0.5f)
            assertTrue("Delete is cut off: $delete", delete.right <= activity.activity.window.decorView.width)

            val name = activity.semantics().single { site in it.texts() }
            val layout = textLayoutOf(name)
            assertTrue("The site name runs under Edit: ${name.boundsInRoot} and $edit", name.boundsInRoot.right <= edit.left)
            assertTrue("$site shows nothing", name.boundsInRoot.width > 0f && layout.getLineEnd(0, visibleEnd = true) > 0)
            assertEquals("Whether $site is shortened", site == longName, layout.isLineEllipsized(0))
        }
    }

    // -- Harness ----------------------------------------------------------------------

    /** Shows the entry view's passkey section with a move and an edit action, or what Android [saved] of it. */
    private fun show(passkeys: List<PasskeySummary> = listOf(GITHUB), saved: Bundle? = null) {
        activity = ComposedActivity(main, saved) {
            PasskeysSection(
                passkeys = passkeys,
                onDelete = {},
                onMove = {},
                onSaveNames = { passkey, names ->
                    saves += passkey to names
                    answer()
                },
            )
        }
        pass(1_000)
    }

    /** Taps the last element named [name] that takes a tap: the one in the dialog, when the dialog is open. */
    private fun click(name: String) {
        val target = activity.semantics().lastOrNull { node ->
            SemanticsActions.OnClick in node.config && (name in node.texts() || name in node.descriptions())
        } ?: throw AssertionError("No $name on screen, with ${texts()} and ${descriptions()}")
        assertFalse("$name is disabled", SemanticsProperties.Disabled in target.config)
        target.config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    private fun button(text: String): SemanticsNode =
        activity.semantics().lastOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
            ?: throw AssertionError("No $text on screen, with ${texts()}")

    private fun isEnabled(text: String): Boolean = SemanticsProperties.Disabled !in button(text).config

    /** The text field labelled [label]. */
    private fun field(label: String): SemanticsNode =
        activity.semantics().lastOrNull { SemanticsActions.SetText in it.config && label in it.texts() }
            ?: throw AssertionError("No field $label on screen, with ${texts()}")

    /** Replaces what the field labelled [label] holds with [text], as a paste over a selection does. */
    private fun type(label: String, text: String) {
        field(label).config[SemanticsActions.SetText].action!!(AnnotatedString(text))
        pass(1_000)
    }

    private fun valueOf(label: String): String? = field(label).config.getOrNull(SemanticsProperties.EditableText)?.text

    private fun isError(label: String): Boolean = SemanticsProperties.Error in field(label).config

    private fun textLayoutOf(node: SemanticsNode): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        return layouts.single()
    }

    private fun colourOf(node: SemanticsNode) = textLayoutOf(node).layoutInput.style.color

    /**
     * Lets [millis] pass. Each frame is also laid out, as the Compose test rule does between the
     * frames it pumps: here no Choreographer frame comes to do it.
     */
    private fun pass(millis: Long) = repeat((millis / FRAME_MILLIS).toInt()) {
        activity.pass(FRAME_MILLIS)
        // The window of a new dialog comes up on the main looper.
        shadowOf(Looper.getMainLooper()).idle()
        layOut()
    }

    /** Measures and places what changed in the activity's window and in every open dialog. */
    private fun layOut() {
        val windows = listOf(activity.activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.map { it.window!!.decorView }
        windows.flatMap { rootsIn(it) }.forEach { it.measureAndLayoutForTest() }
    }

    private fun rootsIn(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> view.children.toList().flatMap { rootsIn(it) }
        else -> emptyList()
    }

    private fun texts(): List<String> = activity.semantics().flatMap { it.texts() }

    private fun descriptions(): List<String> = activity.semantics().flatMap { it.descriptions() }

    private fun SemanticsNode.texts(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun SemanticsNode.descriptions(): List<String> =
        config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    private fun PasskeySummary.withSiteName(name: String) = PasskeySummary(
        id = id, credentialId = credentialId, rpId = rpId, rpName = name, userName = userName,
        userDisplayName = userDisplayName, webauthnCredentialId = webauthnCredentialId, origin = origin,
        createdAt = createdAt, lastUsedAt = lastUsedAt, backedUpAt = backedUpAt,
    )

    private companion object {
        val GITHUB = PasskeySummary(
            id = "p1",
            credentialId = "c1",
            rpId = "github.com",
            rpName = "GitHub",
            userName = "octocat",
            userDisplayName = "Octo Cat",
            webauthnCredentialId = byteArrayOf(1, 2, 3),
            origin = PasskeyOrigin.Browser("https://github.com"),
            createdAt = 1_000L,
            lastUsedAt = null,
            backedUpAt = null,
        )

        val GITLAB = PasskeySummary(
            id = "p2",
            credentialId = "c1",
            rpId = "gitlab.com",
            rpName = "GitLab",
            userName = "octocat",
            userDisplayName = "Octo Cat",
            webauthnCredentialId = byteArrayOf(4, 5, 6),
            origin = PasskeyOrigin.Browser("https://gitlab.com"),
            createdAt = 2_000L,
            lastUsedAt = null,
            backedUpAt = null,
        )

        const val EDIT = "Edit names of passkey for github.com"
        const val MOVE = "Move passkey for github.com to another entry"
        const val DELETE = "Delete passkey for github.com"
        const val TITLE = "Edit passkey names"
        const val INTRO = "Changes how this passkey is shown in 1Key and when Android asks which passkey to use. " +
            "The site is not told, and signing in works as before."
        const val SITE_NAME = "Site name"
        const val ACCOUNT_NAME = "Account name"
        const val USERNAME = "Username"
        const val NEEDS_NAME = "Enter an account name or a username."
        const val SAVE = "Save"
        const val CANCEL = "Cancel"
        const val SAVE_FAILED = "Couldn't save the names. Try again."

        /** The error colour of the theme the tests show the section in. */
        val ERROR_COLOUR = lightColorScheme().error
    }
}
