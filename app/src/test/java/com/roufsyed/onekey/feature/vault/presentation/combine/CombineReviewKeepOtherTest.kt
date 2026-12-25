package com.roufsyed.onekey.feature.vault.presentation.combine

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.lifecycle.SavedStateHandle
import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.data.snapshot.SnapshotState
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.CombineCommit
import com.roufsyed.onekey.core.domain.model.CombineCommitResult
import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialSortOrder
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.model.PasskeyMoveResult
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.CombineRepository
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.usecase.CombineEntriesUseCase
import com.roufsyed.onekey.core.presentation.message.AppMessageCenter
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.PasskeyBadgesViewModel
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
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
import kotlin.math.roundToInt

/**
 * The review's box to also keep the value not chosen as a custom field, and the box for its
 * label: the real screen and view model over two entries kept in memory. The tests drive the
 * screen through its semantics, as TalkBack does. The window is tall, so the whole review is laid
 * out at once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "h2000dp")
class CombineReviewKeepOtherTest {

    private val main = StandardTestDispatcher()
    private val appScope = CoroutineScope(SupervisorJob() + main)
    private val entries = Entries()
    private lateinit var activity: ComposedActivity

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        appScope.cancel()
        Dispatchers.resetMain()
    }

    @Test fun the_row_shows_unticked_under_a_question_once_it_has_an_answer_and_never_under_2fa() {
        review(
            entry("s", "GitHub", password = "pw-1", url = "https://github.com", otp = TOTP),
            entry("a", "GitHub (work)", password = "pw-2", url = "https://gitlab.com", otp = OTHER_TOTP),
        )
        assertEquals("The title starts answered", listOf(ToggleableState.Off), keepRowsUnder("Title").map { it.toggleState() })
        assertTrue("A row before the password has an answer", keepRowsUnder("Password").isEmpty())
        assertTrue("A row before the website has an answer", keepRowsUnder("Website").isEmpty())

        choose("Password", "This entry")
        choose("Website", "This entry")
        choose("2FA", "This entry")

        assertEquals(listOf(ToggleableState.Off), keepRowsUnder("Title").map { it.toggleState() })
        assertEquals(listOf(ToggleableState.Off), keepRowsUnder("Password").map { it.toggleState() })
        assertEquals(listOf(ToggleableState.Off), keepRowsUnder("Website").map { it.toggleState() })
        assertTrue("A row under 2FA", keepRowsUnder("2FA").isEmpty())
        assertEquals("Rows in all, with ${texts()}", 3, activity.semantics().count { KEEP_OTHER in it.texts() })
        // Each row follows its question's answers.
        val password = keepRowsUnder("Password").single().positionInRoot.y
        assertTrue(under("Password").filter { it.isRadio() }.all { it.positionInRoot.y < password })
    }

    @Test fun ticking_shows_the_label_box_with_the_fields_name_and_why_it_must_change() {
        review(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-1"))
        assertTrue("Combine with the title preselected", isEnabled(COMBINE))
        assertFalse("A label box before the tick, with ${texts()}", hasField(LABEL))
        assertFalse(KEEP_OTHER_NO_ROOM in texts())

        click(KEEP_OTHER)

        assertEquals(ToggleableState.On, keepRowsUnder("Title").single().toggleState())
        assertEquals("Title", valueOf(LABEL))
        assertTrue("No reason in the box, with ${field(LABEL).texts()}", "Choose a label other than Title." in field(LABEL).texts())
        assertTrue("The box shows no error", isError(LABEL))
        assertFalse("Combine with the label still to set", isEnabled(COMBINE))
        assertTrue("No reason under Combine, with ${texts()}", ONE_LABEL in texts())

        type(LABEL, "Old title")
        assertFalse("The error stays, with ${texts()}", "Choose a label other than Title." in texts())
        assertFalse(isError(LABEL))
        assertTrue("Combine with a new label", isEnabled(COMBINE))
        assertFalse("The reason stays, with ${texts()}", ONE_LABEL in texts())

        type(LABEL, " ")
        assertTrue("No reason in the box, with ${field(LABEL).texts()}", "Enter a label." in field(LABEL).texts())
        assertTrue(isError(LABEL))
        assertFalse(isEnabled(COMBINE))

        type(LABEL, " title ")
        assertTrue("Choose a label other than Title." in field(LABEL).texts())

        click(KEEP_OTHER)
        assertFalse("A label box after the untick, with ${texts()}", hasField(LABEL))
        assertTrue("Combine after the untick", isEnabled(COMBINE))
    }

    @Test fun a_new_label_leaves_combine_disabled_while_a_question_is_open() {
        review(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-2"))
        click(KEEP_OTHER)
        type(LABEL, "Old title")
        assertFalse(isError(LABEL))
        assertFalse("Combine with the password open", isEnabled(COMBINE))
        assertTrue("No reason, with ${texts()}", "Choose a value for 1 field to continue." in texts())

        choose("Password", "This entry")
        assertTrue("Combine once nothing is open", isEnabled(COMBINE))
    }

    @Test fun without_room_the_row_is_disabled_and_says_why() {
        // 20 custom fields together: none is left for the other title.
        review(entry("s", "GitHub", fields = fields("s", 10)), entry("a", "GitHub (work)", fields = fields("a", 10)))
        val row = keepRowsUnder("Title").single()

        assertTrue("The row is enabled", SemanticsProperties.Disabled in row.config)
        assertEquals(ToggleableState.Off, row.toggleState())
        assertTrue("No reason, with ${row.texts()}", KEEP_OTHER_NO_ROOM in row.texts())
        assertTrue("Nothing ticked, nothing changes for Combine", isEnabled(COMBINE))
    }

    @Test fun a_ticked_box_that_no_longer_fits_says_why_and_can_still_be_unticked() {
        // 18 custom fields leave room for 2. Keeping this entry's pair keeps only the other password;
        // keeping the other entry's pair keeps this username and this password.
        review(
            entry("s", "GitHub", password = "pw-1", username = "ann", fields = fields("s", 18)),
            entry("a", "GitHub (work)", password = "pw-2", username = ""),
        )
        choose(PAIR, "This entry")
        toggle("Title")
        toggle(PAIR)
        assertTrue("No reason, with ${texts()}", TWO_LABELS in texts())

        choose(PAIR, "Other entry")

        for (heading in listOf("Title", PAIR)) {
            val row = keepRowsUnder(heading).single()
            assertEquals("The tick under $heading", ToggleableState.On, row.toggleState())
            assertFalse("The ticked row under $heading is disabled", SemanticsProperties.Disabled in row.config)
            assertTrue("No reason under $heading, with ${row.texts()}", KEEP_OTHER_NO_ROOM in row.texts())
        }
        assertFalse("Combine with too many custom fields", isEnabled(COMBINE))
        assertTrue("No reason, with ${texts()}", TOO_MANY in texts())

        toggle("Title")

        val title = keepRowsUnder("Title").single()
        assertEquals(ToggleableState.Off, title.toggleState())
        assertTrue("The unticked row without room is enabled", SemanticsProperties.Disabled in title.config)
        assertTrue("No reason under the title, with ${title.texts()}", KEEP_OTHER_NO_ROOM in title.texts())
        val signIn = keepRowsUnder(PAIR).single()
        assertFalse("No room under the sign-in, with ${signIn.texts()}", KEEP_OTHER_NO_ROOM in signIn.texts())
        assertFalse(TOO_MANY in texts())
        assertTrue("No reason, with ${texts()}", TWO_LABELS in texts())
    }

    /**
     * A wide screen, with the fonts measured as on a device: the row's text takes one line, and the
     * row is still as tall as the least touch target.
     */
    @Config(qualifiers = "w600dp-h2000dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun on_a_wide_screen_the_row_on_one_line_is_still_a_full_touch_target() {
        review(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-1"))
        val density = activity.activity.resources.displayMetrics.density
        val text = unmerged().single { it.texts() == listOf(KEEP_OTHER) }
        assertEquals("The row's text in lines", 1, textLayoutOf(text).lineCount)

        val row = keepRowsUnder("Title").single()
        assertTrue("The row is ${row.size.height / density}dp tall", row.size.height / density >= MIN_TOUCH_TARGET_DP)
    }

    @Test fun the_username_and_password_question_keeps_the_other_pair_in_one_or_two_labelled_boxes() {
        // The other entry has no username, so keeping this entry's pair keeps only the other password.
        review(entry("s", "GitHub", password = "pw-1", username = "ann"), entry("a", "GitHub", password = "pw-2", username = ""))
        choose(PAIR, "This entry")
        click(KEEP_OTHER)
        assertEquals("Password", valueOf(LABEL))
        assertTrue("Choose a label other than Password." in field(LABEL).texts())
        assertFalse(hasField(OTHER_USERNAME) || hasField(OTHER_PASSWORD))
        type(LABEL, "Old password")

        choose(PAIR, "Other entry")

        assertEquals("The tick stays", ToggleableState.On, keepRowsUnder(PAIR).single().toggleState())
        assertFalse("One box for two values, with ${texts()}", hasField(LABEL))
        assertEquals("Username", valueOf(OTHER_USERNAME))
        assertEquals("Password", valueOf(OTHER_PASSWORD))
        assertTrue(isError(OTHER_USERNAME) && isError(OTHER_PASSWORD))
        assertTrue("Choose a label other than Username." in field(OTHER_USERNAME).texts())
        assertTrue("Choose a label other than Password." in field(OTHER_PASSWORD).texts())
        assertTrue("The username's box first", field(OTHER_USERNAME).positionInRoot.y < field(OTHER_PASSWORD).positionInRoot.y)
        assertTrue("The boxes are under the question", under(PAIR).count { SemanticsActions.SetText in it.config } == 2)
        assertTrue("No reason, with ${texts()}", TWO_LABELS in texts())

        type(OTHER_USERNAME, "Old username")
        type(OTHER_PASSWORD, "Old password")
        assertTrue(isEnabled(COMBINE))
    }

    @Test fun a_focused_label_box_keeps_its_focus_when_the_other_pair_gains_a_value() {
        // The other entry has no username: keeping this entry's pair keeps one value, the other's two.
        review(entry("s", "GitHub", password = "pw-1", username = "ann"), entry("a", "GitHub", password = "pw-2", username = ""))
        choose(PAIR, "This entry")
        click(KEEP_OTHER)
        activity.focus()
        field(LABEL).config[SemanticsActions.OnClick].action!!()
        pass(1_000)
        assertTrue("The label box for the other password has no focus", isFocused(LABEL))

        choose(PAIR, "Other entry")

        assertTrue("The label box for the other password lost its focus", isFocused(OTHER_PASSWORD))
        assertFalse("The label box for the other username took the focus", isFocused(OTHER_USERNAME))
    }

    @Test fun a_pasted_line_break_keeps_the_label_box_one_line_tall_and_is_saved_as_a_space() {
        review(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-1"))
        click(KEEP_OTHER)
        type(LABEL, "Old title")
        val height = field(LABEL).size.height

        type(LABEL, "Old\ntitle")

        assertEquals("The label box's height", height, field(LABEL).size.height)
        assertFalse("The box shows an error, with ${field(LABEL).texts()}", isError(LABEL))
        assertTrue("Combine with a line break in the label", isEnabled(COMBINE))
        click(COMBINE)
        assertEquals(
            listOf(CustomField("Old title", "GitHub (work)", false)),
            entries.commits.single().result.customFields,
        )
    }

    /**
     * The narrowest phone, with the fonts measured as on a device: the row's text wraps instead of
     * being cut off, and the label box keeps its full height.
     */
    @Config(qualifiers = "w320dp-h640dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun at_320dp_the_row_text_wraps_and_the_label_box_keeps_its_full_height() {
        review(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-1"))
        click(KEEP_OTHER)
        val density = activity.activity.resources.displayMetrics.density
        val width = activity.activity.window.decorView.width
        assertEquals("The window's width in dp", 320f, width / density, 0.5f)

        val text = unmerged().single { it.texts() == listOf(KEEP_OTHER) }
        val layout = textLayoutOf(text)
        assertTrue("The row's text on ${layout.lineCount} line", layout.lineCount >= 2)
        assertFalse("The row's text is cut off", (0 until layout.lineCount).any { layout.isLineEllipsized(it) } || layout.hasVisualOverflow)
        assertEquals("The row's text shows to its end", KEEP_OTHER.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        assertTrue("The row's text runs off the window: ${text.boundsInRoot}", text.boundsInRoot.right <= width)

        val box = field(LABEL)
        assertTrue("The label box is ${box.size.height / density}dp tall", box.size.height / density >= MIN_FIELD_HEIGHT_DP)
        assertTrue("The label box runs off the window", box.positionInRoot.x + box.size.width <= width)
        assertEquals("Title", valueOf(LABEL))

        // The box shows the reason under its text in full and inside it, and keeps the height it has
        // without one: a box too short keeps its reason whole and squeezes the part with the text.
        // Semantics lays the reason out again at the widest it may be, where a shorter line reads as
        // overflowing, so its visible end tells instead.
        val reasonText = "Choose a label other than Title."
        val reason = unmerged().single { it.texts() == listOf(reasonText) }
        val reasonLayout = textLayoutOf(reason)
        assertFalse("The box's reason is cut off", (0 until reasonLayout.lineCount).any { reasonLayout.isLineEllipsized(it) })
        assertEquals(
            "The box's reason shows to its end",
            reasonText.length,
            reasonLayout.getLineEnd(reasonLayout.lineCount - 1, visibleEnd = true),
        )
        val reasonTop = reason.positionInRoot.y - box.positionInRoot.y
        assertTrue("The box's reason runs out of the box", reasonTop + reason.size.height <= box.size.height)
        type(LABEL, "Old title")
        val heightWithoutReason = field(LABEL).size.height
        assertTrue("The box gives up height for its reason: $reasonTop < $heightWithoutReason", reasonTop >= heightWithoutReason)
    }

    @Test fun a_focused_label_box_stays_above_the_keyboard_and_nothing_moves_without_one() {
        review(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-1"))
        click(KEEP_OTHER)
        activity.focus()
        field(LABEL).config[SemanticsActions.OnClick].action!!()
        pass(1_000)
        assertTrue("The label box has no focus", field(LABEL).config.getOrNull(SemanticsProperties.Focused) == true)
        val root = composeRoot()
        // Insets as the window gives them without a keyboard, so only the keyboard changes below.
        showKeyboard(root, 0)
        pass(1_000)
        val viewportBefore = scrollable().size.height

        // A keyboard whose top is at the box's top: the box would be under it.
        val keyboard = (root.height - field(LABEL).positionInRoot.y).roundToInt()
        showKeyboard(root, keyboard)
        pass(1_000)

        val keyboardTop = root.height - keyboard
        val box = field(LABEL)
        val viewport = scrollable()
        assertEquals("The review ends at the keyboard", keyboardTop.toFloat(), viewport.boundsInRoot.bottom, 1f)
        assertTrue(
            "The box is under the keyboard: ${box.positionInRoot.y + box.size.height} > $keyboardTop",
            box.positionInRoot.y + box.size.height <= keyboardTop + 1f,
        )
        assertTrue("The box is above the review: ${box.positionInRoot.y}", box.positionInRoot.y >= viewport.boundsInRoot.top - 1f)

        showKeyboard(root, 0)
        pass(1_000)
        assertEquals("The review without a keyboard", viewportBefore, scrollable().size.height)
    }

    // -- Harness ----------------------------------------------------------------------

    /** Opens the review of combining [survivor] with [absorbed]. */
    private fun review(survivor: Credential, absorbed: Credential) {
        entries.source = source(survivor, absorbed)
        val prefs = Prefs()
        val viewModel = CombineViewModel(
            savedStateHandle = SavedStateHandle(mapOf(CombineViewModel.SURVIVOR_ID_ARG to survivor.id)),
            combineEntries = CombineEntriesUseCase(entries, prefs, MutableStateFlow(false)),
            messageCenter = AppMessageCenter(),
            appScope = appScope,
            snapshotState = MutableStateFlow(SnapshotState.Loaded(listOf(row(survivor), row(absorbed)))),
            filterDispatcher = main,
            preferences = prefs,
            authRepository = Unlocked(),
        )
        val passkeyBadges = PasskeyBadgesViewModel(FakePasskeyRepository())
        activity = ComposedActivity(main) {
            CombineScreen(onClose = {}, viewModel = viewModel, passkeyBadges = passkeyBadges)
        }
        viewModel.pick(absorbed.id)
        pass(1_000)
        assertTrue("No review, with ${texts()}", activity.semantics().any { "Title" in it.texts() || PAIR in it.texts() })
    }

    /** The elements below the question headed [heading] and above the next heading, top to bottom. */
    private fun under(heading: String): List<SemanticsNode> {
        val nodes = activity.semantics()
        val headings = nodes.filter { SemanticsProperties.Heading in it.config }.sortedBy { it.positionInRoot.y }
        val top = headings.singleOrNull { heading in it.texts() }
            ?: throw AssertionError("No heading $heading, with ${headings.map { it.texts() }}")
        val next = headings.firstOrNull { it.positionInRoot.y > top.positionInRoot.y }
        return nodes
            .filter { it.positionInRoot.y > top.positionInRoot.y && (next == null || it.positionInRoot.y < next.positionInRoot.y) }
            .sortedBy { it.positionInRoot.y }
    }

    private fun keepRowsUnder(heading: String): List<SemanticsNode> =
        under(heading).filter { KEEP_OTHER in it.texts() && SemanticsProperties.ToggleableState in it.config }

    private fun SemanticsNode.toggleState(): ToggleableState? = config.getOrNull(SemanticsProperties.ToggleableState)

    private fun SemanticsNode.isRadio(): Boolean = config.getOrNull(SemanticsProperties.Role) == Role.RadioButton

    /** Picks the answer labelled [option] of the question headed [heading]. */
    private fun choose(heading: String, option: String) {
        val target = under(heading).firstOrNull { it.isRadio() && option in it.texts() }
            ?: throw AssertionError("No answer $option under $heading, with ${under(heading).map { it.texts() }}")
        target.config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    /** Ticks or unticks the box under the question headed [heading]. */
    private fun toggle(heading: String) {
        val row = keepRowsUnder(heading).single()
        assertFalse("The box under $heading is disabled", SemanticsProperties.Disabled in row.config)
        row.config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    /** Taps the only element named [name] that takes a tap. */
    private fun click(name: String) {
        val target = activity.semantics().singleOrNull { SemanticsActions.OnClick in it.config && name in it.texts() }
            ?: throw AssertionError("No single $name on screen, with ${texts()}")
        assertFalse("$name is disabled", SemanticsProperties.Disabled in target.config)
        target.config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    private fun button(text: String): SemanticsNode =
        activity.semantics().lastOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
            ?: throw AssertionError("No $text on screen, with ${texts()}")

    private fun isEnabled(text: String): Boolean = SemanticsProperties.Disabled !in button(text).config

    private fun hasField(label: String): Boolean =
        activity.semantics().any { SemanticsActions.SetText in it.config && label in it.texts() }

    /** The text field labelled [label]. */
    private fun field(label: String): SemanticsNode =
        activity.semantics().singleOrNull { SemanticsActions.SetText in it.config && label in it.texts() }
            ?: throw AssertionError("No single field $label on screen, with ${texts()}")

    /** Replaces what the field labelled [label] holds with [text], as a paste over a selection does. */
    private fun type(label: String, text: String) {
        field(label).config[SemanticsActions.SetText].action!!(AnnotatedString(text))
        pass(1_000)
    }

    private fun valueOf(label: String): String? = field(label).config.getOrNull(SemanticsProperties.EditableText)?.text

    private fun isError(label: String): Boolean = SemanticsProperties.Error in field(label).config

    private fun isFocused(label: String): Boolean = field(label).config.getOrNull(SemanticsProperties.Focused) == true

    /** The review's scrolling list, whose height is the space the review has. */
    private fun scrollable(): SemanticsNode = activity.semantics().single { SemanticsProperties.VerticalScrollAxisRange in it.config }

    private fun composeRoot(): View = rootsIn(activity.activity.window.decorView).single() as View

    /** Tells the screen that a keyboard [height] pixels tall shows, or none when 0, as Android does when one opens. */
    private fun showKeyboard(root: View, height: Int) {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, height))
            .setVisible(WindowInsetsCompat.Type.ime(), height > 0)
            .build()
        ViewCompat.dispatchApplyWindowInsets(root, insets)
    }

    /** Every element, each text on its own, as the layout draws them. */
    private fun unmerged(): List<SemanticsNode> =
        rootsIn(activity.activity.window.decorView).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }

    private fun textLayoutOf(node: SemanticsNode): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        return layouts.single()
    }

    /**
     * Lets [millis] pass. Each frame is also laid out, as the Compose test rule does between the
     * frames it pumps: here no Choreographer frame comes to do it.
     */
    private fun pass(millis: Long) = repeat((millis / FRAME_MILLIS).toInt()) {
        activity.pass(FRAME_MILLIS)
        shadowOf(Looper.getMainLooper()).idle()
        rootsIn(activity.activity.window.decorView).forEach { it.measureAndLayoutForTest() }
    }

    private fun rootsIn(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> view.children.toList().flatMap { rootsIn(it) }
        else -> emptyList()
    }

    private fun texts(): List<String> = activity.semantics().flatMap { it.texts() }

    private fun SemanticsNode.texts(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    /** Both entries, as one read gives them, and each combine written. */
    private class Entries : CombineRepository {
        lateinit var source: CombineSource
        val commits = mutableListOf<CombineCommit>()

        override suspend fun load(survivorId: String, absorbedId: String): AppResult<CombineSource> = AppResult.Success(source)

        override suspend fun commit(request: CombineCommit): CombineCommitResult {
            commits += request
            return CombineCommitResult.COMBINED
        }

        override suspend fun movePasskey(passkeyId: String, fromCredentialId: String, toCredentialId: String): PasskeyMoveResult =
            error("unused")
    }

    private class Prefs : AppPreferencesRepository by unused() {
        override fun isRecycleBinEnabled(): Flow<Boolean> = flowOf(true)
        override fun getRecycleBinRetention(): Flow<RecycleBinRetention> = flowOf(RecycleBinRetention.DAYS_30)
        override fun getCredentialSortOrder(): Flow<CredentialSortOrder> = flowOf(CredentialSortOrder.ALPHABETICAL)
    }

    private class Unlocked : AuthRepository by unused() {
        override fun isUnlocked(): Flow<Boolean> = MutableStateFlow(true)
    }

    private companion object {
        const val KEEP_OTHER = "Also keep the other one as a custom field"
        const val KEEP_OTHER_NO_ROOM = "No room: an entry can hold 20 custom fields."
        const val LABEL = "Label"
        const val OTHER_USERNAME = "Label for the other username"
        const val OTHER_PASSWORD = "Label for the other password"
        const val PAIR = "Username and password"
        const val COMBINE = "Combine"
        const val ONE_LABEL = "Choose a new label for the custom field you keep to continue."
        const val TWO_LABELS = "Choose new labels for the custom fields you keep to continue."
        const val TOO_MANY = "Too many custom fields: an entry can hold 20. Untick a box above to continue."

        /** An outlined text field's least height (Material 3). */
        const val MIN_FIELD_HEIGHT_DP = 56f

        /** The least touch target (Material 3, Android's accessibility guidance). */
        const val MIN_TOUCH_TARGET_DP = 48f

        val TOTP = OtpParams(OtpType.TOTP, "JBSWY3DPEHPK3PXP")
        val OTHER_TOTP = OtpParams(OtpType.TOTP, "KRSXG5CTMVRXEZLU")

        fun source(s: Credential, a: Credential) = CombineSource(
            survivor = s,
            absorbed = a,
            survivorPasskeys = emptyList(),
            absorbedPasskeys = emptyList(),
            survivorHistoryCount = 0,
            absorbedHistoryCount = 0,
            survivorHistoryPasswords = emptySet(),
            absorbedHistoryPasswords = emptySet(),
            revision = object : EntryRevision {},
        )

        fun entry(
            id: String,
            title: String,
            password: String = "",
            url: String = "",
            otp: OtpParams? = null,
            username: String = "ann@example.com",
            fields: List<CustomField> = emptyList(),
        ) = Credential(
            id = id,
            title = title,
            username = username,
            password = password,
            url = url,
            notes = "",
            otpParams = otp,
            tags = emptyList(),
            customFields = fields,
            createdAt = 10L,
            updatedAt = 20L,
        )

        fun fields(prefix: String, count: Int) = (1..count).map { CustomField("$prefix$it", "v", false) }

        fun row(entry: Credential) = SnapshotCredential(
            id = entry.id,
            title = entry.title,
            username = entry.username,
            url = entry.url,
            tags = emptyList(),
            isFavorite = false,
            type = CredentialType.LOGIN,
            createdAt = 10L,
            updatedAt = 20L,
            accessedAt = null,
            hasOtp = entry.otpParams != null,
        )
    }
}
