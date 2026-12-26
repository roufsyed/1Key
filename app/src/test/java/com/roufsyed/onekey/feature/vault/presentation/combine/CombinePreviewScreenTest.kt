package com.roufsyed.onekey.feature.vault.presentation.combine

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.core.view.children
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.DialogNavigator
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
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
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.CombineRepository
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.usecase.CombineEntriesUseCase
import com.roufsyed.onekey.core.presentation.message.AppMessageCenter
import com.roufsyed.onekey.core.presentation.navigation.LockScreenRedirect
import com.roufsyed.onekey.core.presentation.navigation.Screen
import com.roufsyed.onekey.core.presentation.navigation.leaveLockScreen
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.PasskeyBadgesViewModel
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Preview beside or above Combine on the review, and the preview it opens of the one entry Combine
 * saves: the real screen and view model over two entries kept in memory, with every question asked.
 * The tests drive the screen through its semantics, as TalkBack does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "h2000dp")
class CombinePreviewScreenTest {

    private val main = StandardTestDispatcher()
    private val appScope = CoroutineScope(SupervisorJob() + main)
    private val entries = Entries()

    /** Whether the vault is open, for the view model and, under the Lock screen, for LockScreenRedirect. */
    private val vaultOpen = MutableStateFlow(true)
    private lateinit var viewModel: CombineViewModel
    private lateinit var nav: NavHostController
    private lateinit var activity: ComposedActivity
    private var closes = 0

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        appScope.cancel()
        Dispatchers.resetMain()
    }

    /**
     * A phone 411dp wide, where Preview fits beside Combine at the normal font size with the fonts
     * measured as on a device. This test measures each letter as a pixel, which would fit them side by
     * side on any phone.
     */
    @Config(qualifiers = "w411dp-h2000dp")
    @Test fun preview_sits_beside_combine_and_both_wait_for_the_last_answer() {
        review()
        val preview = button(PREVIEW)
        val combine = button(COMBINE)
        assertTrue("Preview is not before Combine", preview.boundsInRoot.right <= combine.boundsInRoot.left)
        assertEquals("Preview and Combine are not side by side", preview.boundsInRoot.center.y, combine.boundsInRoot.center.y, 1f)
        assertBar(enabled = false, reason = "Choose a value for 3 fields to continue.")

        choose("Title", OTHER)
        choose(PAIR, THIS)
        toggle(PAIR)
        assertBar(enabled = false, reason = "Choose a value for 2 fields to continue.")
        choose("Website", OTHER)
        assertBar(enabled = false, reason = "Choose a value for 1 field to continue.")
        choose("2FA", OTHER)
        assertBar(enabled = false, reason = "Tick \"$CONSENT\" to continue.")
        click(CONSENT)
        assertBar(enabled = false, reason = "Choose new labels for the custom fields you keep to continue.")
        type(OTHER_USERNAME, "Old username")
        assertBar(enabled = false, reason = "Choose a new label for the custom field you keep to continue.")
        type(OTHER_PASSWORD, "Old password")
        assertBar(enabled = true, reason = null)

        // Combine on the review is as it was: while it writes, Preview waits too.
        entries.gate = CompletableDeferred()
        click(COMBINE)
        assertTrue("No spinner text, with ${texts()}", COMBINING in texts())
        assertFalse("Combining is enabled", isEnabled(COMBINING))
        assertFalse("Preview is enabled while combining", isEnabled(PREVIEW))
        assertFalse("A reason while combining, with ${texts()}", texts().any { it.endsWith(" to continue.") })
        entries.gate!!.complete(Unit)
        pass(1_000)
        assertEquals(1, entries.commits.size)
        assertEquals(1, closes)
    }

    @Test fun preview_shows_the_one_entry_with_each_value_tagged_and_what_else_happens() {
        review()
        answerEverything()

        click(PREVIEW)

        assertEquals("The top bar's title", 1, activity.semantics().count { it.texts() == listOf(PREVIEW) })
        assertFalse("The review's title stays, with ${texts()}", "Combine entries" in texts())
        assertTrue("No intro, with ${texts()}", INTRO in texts())
        assertTrue("The intro is not at the top", node(INTRO).positionInRoot.y < node(rowTexts().first()).positionInRoot.y)
        assertEquals(
            listOf(
                listOf("Title", "GitHub (work)", OTHER),
                listOf("Username", "ann@example.com", THIS),
                listOf("Password", THIS),
                listOf("Website", "gitlab.com", OTHER),
                listOf("2FA", "6-digit code, every 30 seconds", OTHER),
                listOf("Notes", "This entry's notes, then the other entry's notes", BOTH),
                listOf("Categories", "Work, Home", BOTH),
                listOf("Custom fields", "PIN", THIS),
                listOf("Custom fields", "Recovery", OTHER),
                listOf("Custom fields", "Old username", OTHER),
                listOf("Custom fields", "Old password", OTHER),
                listOf("Passkeys", "github.com (ann)", THIS),
                listOf("Passkeys", "gitlab.com (ann-work)", OTHER),
            ),
            rowTexts(),
        )
        val labels = unmerged().filter { SemanticsActions.GetTextLayoutResult in it.config && it.texts().singleOrNull() in ROW_LABELS }
        assertEquals("Labels drawn once each", ROW_LABELS.size, labels.size)
        assertFalse("A row label is a heading", labels.any { SemanticsProperties.Heading in it.config })

        assertEquals("The headings", listOf(WHAT_ELSE, HISTORY_HEADING), headings())
        val lastRow = node(rowTexts().last()).positionInRoot.y
        assertTrue("The entry is not above what else happens", lastRow < heading(WHAT_ELSE).positionInRoot.y)
        val fate = CombineTexts.fate(recycleBinEnabled = true, retention = RecycleBinRetention.DAYS_30, absorbedHasPasskeys = true)
        // The other entry's header, then the 2FA the answer gives up. The letter of its monogram sits beside its texts.
        val whatElse = textsUnder(WHAT_ELSE).flatten()
        assertEquals(
            listOf(OTHER, "GitHub (work)", "ann@work.example", "gitlab.com") + fate + "The 2FA from this entry is deleted for good.",
            whatElse.filter { it != MONOGRAM },
        )
        assertEquals("The other entry's monogram", 1, whatElse.count { it == MONOGRAM })
        assertEquals(
            listOf(
                listOf(CombineTexts.HISTORY),
                listOf("GitHub", "ann@example.com - github.com", THIS),
                listOf("GitHub (work)", "ann@work.example - gitlab.com", OTHER),
                listOf("The other entry's history moves to this entry too."),
                listOf("History keeps the 20 newest changes; 3 older ones will be removed."),
            ),
            textsUnder(HISTORY_HEADING),
        )

        assertEquals("Only Back and Combine take a tap", listOf("Back", COMBINE), tappable().map { it.name() })
        assertFalse("A reason under Combine, with ${texts()}", texts().any { it.endsWith(" to continue.") })
    }

    /** With the fonts measured as on a device, the dots are the review's fixed eight, never as many as the password's letters. */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun the_password_shows_the_fixed_dots_and_reads_as_hidden() {
        review()
        answerEverything()
        click(PREVIEW)

        val row = activity.semantics().single { it.texts() == listOf("Password", THIS) }
        assertEquals(listOf(HIDDEN), row.config.getOrNull(SemanticsProperties.ContentDescription))
        val dots = unmerged().single { it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(HIDDEN) }
        assertFalse("The dots reach TalkBack as text", SemanticsProperties.Text in dots.config)
        val context = activity.activity
        val measurer = TextMeasurer(createFontFamilyResolver(context), Density(context), LayoutDirection.Ltr)
        val style = Typography().bodyMedium
        val eight = measurer.measure("••••••••", style).size.width
        assertNotEquals("Too few letters to tell", eight, measurer.measure("•".repeat(PASSWORD.length), style).size.width)
        assertEquals("The dots' width in pixels", eight, dots.size.width)
    }

    @Test fun nothing_secret_shows_on_the_preview() {
        review()
        answerEverything()
        assertTrue("The check finds no 2FA code on the review, with ${everyText()}", everyText().any { CODE.containsMatchIn(it) })

        click(PREVIEW)

        val shown = everyText()
        assertTrue("No preview, with $shown", INTRO in shown)
        // The page is handed the decrypted entries, so every property is read, not only the texts.
        val values = everyValue()
        assertTrue("Only the texts are read", values.any { it.startsWith("ScrollAxisRange(") })
        SECRETS.forEach { secret -> assertTrue("$secret shows, with $values", values.none { secret in it }) }
        assertTrue("A 2FA code shows, with $shown", shown.none { CODE.containsMatchIn(it) })
        assertTrue("A text box on the preview", unmerged().none { SemanticsActions.SetText in it.config })
    }

    /**
     * An entry the combine leaves without a username or a website, with a custom field without a
     * label, from an entry without a title.
     */
    @Test fun the_preview_names_what_has_no_value_label_or_title() {
        review(plain(UNTITLED, GITHUB))
        choose(PAIR, THIS)
        choose("Website", "No website")
        assertTrue("Combine after the last answer, with ${texts()}", isEnabled(COMBINE))

        click(PREVIEW)

        assertEquals(
            listOf(
                listOf("Title", "GitHub", OTHER),
                listOf("Username", "No username"),
                listOf("Password", THIS),
                listOf("Website", "No website"),
                listOf("Custom fields", "Unnamed field", THIS),
            ),
            rowTexts(),
        )
        assertEquals(
            listOf(
                listOf(CombineTexts.HISTORY),
                listOf("No title", "No website", THIS),
                listOf("GitHub", "bob - github.com", OTHER),
            ),
            textsUnder(HISTORY_HEADING),
        )
        val values = everyValue()
        listOf(UNTITLED.password, GITHUB.password, "field-unnamed-secret").forEach { secret ->
            assertTrue("$secret shows, with $values", values.none { secret in it })
        }
    }

    /**
     * Combine keeps its place when the preview opens, and nothing that takes a tap is where Preview
     * was: the second tap of a double tap on Preview lands on the preview, never on Combine.
     */
    @Test fun combine_keeps_its_place_on_the_preview_and_nothing_takes_a_tap_where_preview_was() {
        review()
        answerEverything()
        val previewAt = button(PREVIEW).boundsInRoot
        val combineAt = button(COMBINE).boundsInRoot

        click(PREVIEW)

        assertTrue("No preview, with ${texts()}", INTRO in texts())
        assertEquals("Combine moved", combineAt, button(COMBINE).boundsInRoot)
        val there = tappable().filter { it.boundsInRoot.overlaps(previewAt) }
        assertTrue("Where Preview was: ${there.map { it.name() }}", there.isEmpty())
    }

    /** A phone 411dp wide with normal text, with the fonts measured as on a device: Preview sits beside Combine. */
    @Config(qualifiers = "w411dp-h891dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun on_a_common_phone_preview_sits_beside_combine_with_each_label_on_one_line_and_nothing_moves() {
        review()
        answerEverything()
        assertEquals(1f, textLayoutOf(textNode(PREVIEW)).layoutInput.density.fontScale, 0f)

        assertTheBarHolds(windowBarWidth(), ::assertSideBySide)
    }

    /**
     * Right to left, as in an Arabic locale, on a phone 411dp wide with the fonts measured as on a
     * device: the bar mirrors, with Preview in the start half on the right and Combine in the end half
     * on the left, and holds as it does left to right.
     */
    @Config(qualifiers = "ar-w411dp-h891dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun right_to_left_preview_sits_on_the_right_of_combine_and_nothing_moves() {
        review()
        answerEverything()
        assertEquals("The layout's direction", LayoutDirection.Rtl, textLayoutOf(textNode(PREVIEW)).layoutInput.layoutDirection)

        assertTheBarHolds(windowBarWidth()) { preview, combine, barWidth ->
            assertSideBySide(preview.mirrored(), combine.mirrored(), barWidth)
        }
    }

    /** A phone 320dp wide at twice the font size, with the fonts measured as on a device: Preview goes above Combine. */
    @Config(qualifiers = "w320dp-h640dp", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun at_320dp_and_twice_the_font_size_preview_goes_above_combine_with_each_label_on_one_line_and_nothing_moves() {
        review()
        answerEverything()
        assertEquals(2f, textLayoutOf(textNode(PREVIEW)).layoutInput.density.fontScale, 0f)

        assertTheBarHolds(windowBarWidth(), ::assertStacked)
    }

    /**
     * Preview sits beside Combine exactly when each label fits on one line in its half, "Combining..."
     * with its spinner too. The narrowest bar where they do comes from the labels as the screen draws
     * them, with the fonts measured as on a device, and from the room the buttons give them. There the
     * two sit side by side with each label on one line, also while Combine writes. A pixel narrower,
     * Preview goes above Combine, which keeps its place on the preview, as the bar keeps its height. So
     * it does where "Combine" fits its half but "Combining..." with its spinner does not, also while
     * Combine writes.
     */
    @Config(qualifiers = "w600dp-h2000dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun preview_sits_beside_combine_exactly_when_each_label_fits_on_one_line_in_its_half() {
        val screenWidth = mutableStateOf(600.dp)
        review(width = screenWidth)
        answerEverything()
        assertEquals("Pixels are dp", 1f, activity.activity.resources.displayMetrics.density, 0f)

        // The room each button gives its label, and the spinner with its gap, as the screen draws them.
        val previewLabel = textLayoutOf(textNode(PREVIEW))
        val combineLabel = textLayoutOf(textNode(COMBINE))
        val inset = button(PREVIEW).size.width - previewLabel.layoutInput.constraints.maxWidth
        val combineInset = button(COMBINE).size.width - combineLabel.layoutInput.constraints.maxWidth
        assertEquals("What Combine keeps around its label", inset, combineInset)
        assertTrue("No room around the labels", inset > 0)
        // The screen starts at the window's left edge, so the bar starts where its padding ends.
        val barPadding = button(PREVIEW).boundsInRoot.left
        entries.gate = CompletableDeferred()
        entries.result = CombineCommitResult.FAILED
        click(COMBINE)
        val combiningLabel = textLayoutOf(textNode(COMBINING))
        val spinner = button(COMBINING).size.width - inset - combiningLabel.layoutInput.constraints.maxWidth
        assertTrue("No spinner beside Combining", spinner > 0)
        entries.gate!!.complete(Unit)
        pass(1_000)

        // Each label as wide as on one line, measured as the screen measures it.
        val measurer = previewLabel.layoutInput.let { TextMeasurer(it.fontFamilyResolver, it.density, it.layoutDirection) }
        fun oneLine(label: TextLayoutResult) = measurer.measure(label.layoutInput.text, label.layoutInput.style).size.width
        val preview = oneLine(previewLabel)
        val combine = oneLine(combineLabel)
        val combining = spinner + oneLine(combiningLabel)
        assertTrue("Combining with its spinner is not wider than Combine", combining > combine)
        // Preview has the start half, rounded down, and Combine the rest, 8 apart.
        fun fits(bar: Int, combineContent: Int): Boolean {
            val previewWidth = (bar - 8) / 2
            return previewWidth - inset >= preview && bar - 8 - previewWidth - inset >= combineContent
        }
        val narrowest = (1..600).first { fits(it, max(combine, combining)) }
        val narrowestForCombine = (1..600).first { fits(it, combine) }
        assertTrue("Combine needs as wide a bar as Combining", narrowestForCombine < narrowest)
        fun showBar(width: Int) {
            screenWidth.value = (width + 2 * barPadding).dp
            pass(1_000)
        }

        showBar(narrowest)
        val sideBySideAt = button(COMBINE).boundsInRoot
        assertSideBySide(button(PREVIEW).boundsInRoot, sideBySideAt, narrowest.toFloat())
        assertOneLine(PREVIEW)
        assertOneLine(COMBINE)
        entries.gate = CompletableDeferred()
        click(COMBINE)
        assertOneLine(COMBINING)
        assertEquals("Combine moved when the tap started it", sideBySideAt, button(COMBINING).boundsInRoot)
        entries.gate!!.complete(Unit)
        pass(1_000)

        showBar(narrowest - 1)
        val previewAt = button(PREVIEW).boundsInRoot
        val stackedAt = button(COMBINE).boundsInRoot
        val barTopAt = barTop()
        assertStacked(previewAt, stackedAt, (narrowest - 1).toFloat())
        click(PREVIEW)
        assertTrue("No preview, with ${texts()}", INTRO in texts())
        assertEquals("Combine moved on the preview", stackedAt, button(COMBINE).boundsInRoot)
        assertEquals("The bar's top moved on the preview", barTopAt, barTop(), 0f)
        assertNothingAt(previewAt)
        tapBackArrow()

        showBar(narrowestForCombine)
        val combineOnlyAt = button(COMBINE).boundsInRoot
        assertStacked(button(PREVIEW).boundsInRoot, combineOnlyAt, narrowestForCombine.toFloat())
        entries.gate = CompletableDeferred()
        click(COMBINE)
        assertEquals("Combine moved when the tap started it", combineOnlyAt, button(COMBINING).boundsInRoot)
        assertStacked(button(PREVIEW).boundsInRoot, button(COMBINING).boundsInRoot, narrowestForCombine.toFloat())
        entries.gate!!.complete(Unit)
        pass(1_000)
        assertEquals("Combine moved after the failed write", combineOnlyAt, button(COMBINE).boundsInRoot)
    }

    /** A phone's window, where the review and the preview both scroll. */
    @Config(qualifiers = "w360dp-h640dp")
    @Test fun back_returns_to_the_review_as_it_was_and_the_preview_opens_at_its_top() {
        review()
        answerEverything()
        val reviewRange = scrollable().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("The review fits the window", reviewRange.maxValue() > 0f)
        scrollBy(reviewRange.maxValue() / 2)
        val reviewAt = scrollValue()
        assertTrue("The review did not scroll", reviewAt > 0f)

        click(PREVIEW)
        assertTrue("No preview, with ${texts()}", INTRO in texts())
        assertEquals("The preview opens at its top", 0f, scrollValue(), 0f)
        scrollBy(200f)
        assertTrue("The preview did not scroll", scrollValue() > 0f)

        assertTrue(activity.pressBack())
        pass(1_000)
        assertFalse("The preview stays, with ${texts()}", INTRO in texts())
        assertEquals("The review's place", reviewAt, scrollValue(), 0f)
        assertTrue(isSelected("Title", OTHER) && isSelected(PAIR, THIS) && isSelected("Website", OTHER) && isSelected("2FA", OTHER))
        assertEquals(ToggleableState.On, keepRowUnder(PAIR).config[SemanticsProperties.ToggleableState])
        assertEquals(ToggleableState.On, activity.semantics().single { CONSENT in it.texts() }.config[SemanticsProperties.ToggleableState])
        assertEquals("Old username", valueOf(OTHER_USERNAME))
        assertEquals("Old password", valueOf(OTHER_PASSWORD))
        assertBar(enabled = true, reason = null)

        click(PREVIEW)
        assertEquals("The preview opens at its top again", 0f, scrollValue(), 0f)
        tapBackArrow()
        assertFalse("The preview stays, with ${texts()}", INTRO in texts())
        assertEquals("The review's place", reviewAt, scrollValue(), 0f)

        assertTrue(activity.pressBack())
        pass(1_000)
        assertEquals("Back on the review", CombineStep.Picker, viewModel.state.value.step)
    }

    /** A review with live 2FA codes, scrolled to its end: Back from the preview returns to its end. */
    @Config(qualifiers = "w360dp-h640dp")
    @Test fun back_returns_to_the_end_of_a_review_with_2fa_codes() {
        review()
        answerEverything()
        scrollBy(scrollable().config[SemanticsProperties.VerticalScrollAxisRange].maxValue())
        val reviewAt = scrollValue()
        assertTrue("The review did not scroll", reviewAt > 0f)

        click(PREVIEW)
        assertTrue(activity.pressBack())
        pass(1_000)

        assertFalse("The preview stays, with ${texts()}", INTRO in texts())
        assertEquals("The review's place", reviewAt, scrollValue(), 0f)
    }

    /**
     * A review with live 2FA codes, scrolled to its end, comes back at the same place after a lock.
     * The Lock screen covers this screen as in the app: LockScreenRedirect puts its route on top in a
     * NavHost, which takes this screen out of the composition and brings back its saved state. The
     * unlock reads the entries again before the Lock screen goes, as its animation leaves them time
     * to be, or after it when they are slow to read, and then the screen comes back reading.
     */
    @Config(qualifiers = "w360dp-h640dp")
    @Test fun a_lock_and_an_unlock_return_to_the_end_of_a_review_with_2fa_codes() {
        review(underLockScreen = true)
        // Every question answered and no value also kept: a lock empties the labels typed for those.
        choose("Title", OTHER)
        choose(PAIR, THIS)
        choose("Website", OTHER)
        choose("2FA", OTHER)
        click(CONSENT)
        assertBar(enabled = true, reason = null)
        scrollBy(scrollable().config[SemanticsProperties.VerticalScrollAxisRange].maxValue())
        val reviewAt = scrollValue()
        assertTrue("The review did not scroll", reviewAt > 0f)

        lock()
        vaultOpen.value = true
        pass(1_000)
        assertNotNull("The entries are not read again", viewModel.state.value.review?.plan)
        leaveLockScreen()
        assertEquals("The review's place after the first unlock", reviewAt, scrollValue(), 0f)

        lock()
        entries.loadGate = CompletableDeferred()
        vaultOpen.value = true
        pass(1_000)
        leaveLockScreen()
        assertTrue("The screen is not reading, with ${texts()}", CombineTexts.READING in texts())
        entries.loadGate!!.complete(Unit)
        pass(1_000)
        assertEquals("The review's place after the second unlock", reviewAt, scrollValue(), 0f)
        assertBar(enabled = true, reason = null)
    }

    @Test fun combine_on_the_preview_writes_once_what_the_review_would_and_closes() {
        review()
        answerEverything()
        val expected = viewModel.state.value.review!!.resolution!!.result!!
        click(PREVIEW)
        entries.gate = CompletableDeferred()

        click(COMBINE)

        assertTrue("The preview went while combining, with ${texts()}", INTRO in texts())
        assertTrue("No spinner text, with ${texts()}", COMBINING in texts())
        assertFalse("Combining is enabled", isEnabled(COMBINING))
        assertTrue("Back is enabled while combining", SemanticsProperties.Disabled in backArrow().config)
        assertTrue(activity.pressBack())
        pass(1_000)
        assertTrue("Back left the preview while combining, with ${texts()}", INTRO in texts())
        // A second tap that reaches the button writes nothing more.
        button(COMBINING).config[SemanticsActions.OnClick].action!!()
        pass(1_000)

        entries.gate!!.complete(Unit)
        pass(1_000)
        assertEquals(1, entries.commits.size)
        assertEquals(expected, entries.commits.single().result)
        assertEquals(1, closes)
    }

    /**
     * The narrowest phone at twice the font size, with the fonts measured as on a device: Preview,
     * Combine and Combining on the bar, and every text of the preview, wrap instead of being cut off.
     */
    @Config(qualifiers = "w320dp-h640dp", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun at_320dp_and_twice_the_font_size_the_bar_and_the_preview_show_every_text_in_full() {
        review()
        answerEverything()
        val density = activity.activity.resources.displayMetrics.density
        val width = activity.activity.window.decorView.width
        assertEquals("The window's width in dp", 320f, width / density, 0.5f)
        assertEquals(2f, activity.activity.resources.configuration.fontScale, 0f)
        assertEquals("The font scale the screen draws with", 2f, textLayoutOf(textNode(PREVIEW)).layoutInput.density.fontScale, 0f)
        showsInFull(textNode(PREVIEW), width)
        showsInFull(textNode(COMBINE), width)

        // Combine on the review: the commit fails, so the review shows again with every answer.
        entries.gate = CompletableDeferred()
        entries.result = CombineCommitResult.FAILED
        click(COMBINE)
        showsInFull(textNode(COMBINING), width)
        entries.gate!!.complete(Unit)
        pass(1_000)

        click(PREVIEW)
        // The other entry's monogram letter sits in its fixed 40dp box, as on the review: not a value.
        val shown = unmerged().filter { SemanticsActions.GetTextLayoutResult in it.config && it.texts() != listOf(MONOGRAM) }
        assertTrue("No preview, with ${texts()}", INTRO in shown.flatMap { it.texts() })
        shown.forEach { showsInFull(it, width) }

        entries.gate = CompletableDeferred()
        entries.result = CombineCommitResult.COMBINED
        click(COMBINE)
        showsInFull(textNode(COMBINING), width)
        entries.gate!!.complete(Unit)
        pass(1_000)
        assertEquals(1, entries.commits.size)
    }

    /**
     * At twice the font size, with the fonts measured as on a device: a field's tag sits at the end of
     * its label's line, and its value under both has the row's full width; so do a history row's tag
     * and its username and site. In a list each value has its own tag on its own line, under the
     * label. TalkBack reads each of them as the label, the value, then the tag.
     */
    @Config(qualifiers = "w320dp-h640dp", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun at_twice_the_font_size_tags_sit_beside_labels_or_list_values_and_values_have_the_full_width() {
        review()
        answerEverything()
        click(PREVIEW)
        assertEquals(2f, textLayoutOf(textNode(INTRO)).layoutInput.density.fontScale, 0f)

        listOf(
            listOf("Title", "GitHub (work)", OTHER),
            listOf("Username", "ann@example.com", THIS),
            listOf("Website", "gitlab.com", OTHER),
            listOf("2FA", "6-digit code, every 30 seconds", OTHER),
            listOf("Notes", "This entry's notes, then the other entry's notes", BOTH),
            listOf("Categories", "Work, Home", BOTH),
            listOf("GitHub", "ann@example.com - github.com", THIS),
            listOf("GitHub (work)", "ann@work.example - gitlab.com", OTHER),
        ).forEach { (label, value, tag) ->
            val row = node(listOf(label, value, tag))
            val labelNode = textIn(row, label)
            val valueNode = textIn(row, value)
            assertTagOnTheTopLine(row, labelNode, valueNode, textIn(row, tag))
            // The row less its padding, which is as far in from its end as from its start.
            val inset = labelNode.box().left - row.box().left
            val laidOutIn = textLayoutOf(valueNode).layoutInput.constraints.maxWidth
            assertEquals("The width $value is laid out in", row.size.width - 2 * inset, laidOutIn.toFloat(), 0.5f)
        }
        val password = node(listOf("Password", THIS))
        val dots = unmerged().single { it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(HIDDEN) }
        assertTagOnTheTopLine(password, textIn(password, "Password"), dots, textIn(password, THIS))

        listOf(
            listOf("Custom fields", "PIN", THIS),
            listOf("Custom fields", "Recovery", OTHER),
            listOf("Custom fields", "Old username", OTHER),
            listOf("Custom fields", "Old password", OTHER),
            listOf("Passkeys", "github.com (ann)", THIS),
            listOf("Passkeys", "gitlab.com (ann-work)", OTHER),
        ).forEach { (label, value, tag) ->
            val line = node(listOf(label, value, tag))
            val v = textIn(line, value).box()
            val tagText = textIn(line, tag)
            val t = tagText.box()
            assertTrue("$tag is not on the line of $value: $t, $v", t.top >= v.top && t.top < v.bottom && t.left >= v.right)
            val lineEnd = line.box().right - (v.left - line.box().left)
            assertEquals("The end of $tag on the line of $value", lineEnd, outline(tagText).right, 0.5f)
            // The label is drawn above the first value only, with nothing beside it.
            val drawnLabel = unmerged().filter {
                it.texts() == listOf(label) && SemanticsActions.GetTextLayoutResult in it.config && line.box().encloses(it.box())
            }
            if (value == "PIN" || value == "github.com (ann)") {
                val l = drawnLabel.single().box()
                assertTrue("$label is not above $value: $l, $v", l.bottom <= v.top)
                assertTrue("$tag is on the line of $label: $t, $l", t.top >= l.bottom)
            } else {
                assertTrue("$label is drawn again beside $value", drawnLabel.isEmpty())
            }
        }
    }

    /**
     * Right to left, as in an Arabic locale, the rows mirror: the label and the value start on the
     * right, and each tag sits at the end of its line, on the left. The fonts are measured as on a device.
     */
    @Config(qualifiers = "+ar")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun right_to_left_the_rows_mirror_with_each_tag_on_the_left_of_its_line() {
        review()
        answerEverything()
        click(PREVIEW)

        val website = node(listOf("Website", "gitlab.com", OTHER))
        val label = textIn(website, "Website").box()
        val value = textIn(website, "gitlab.com").box()
        val tagText = textIn(website, OTHER)
        val tag = tagText.box()
        assertTrue("The tag is not on the left of the label's line: $tag, $label", tag.right <= label.left && tag.top < label.bottom)
        assertEquals(
            "The end of the tag on the label's line",
            website.box().left + (website.box().right - label.right),
            outline(tagText).left,
            0.5f,
        )
        assertEquals("The label and the value do not start at the same edge", label.right, value.right, 0.5f)
        assertTrue("The value is not under the tag: $value, $tag", value.top >= tag.bottom)

        val history = node(listOf("GitHub", "ann@example.com - github.com", THIS))
        val title = textIn(history, "GitHub").box()
        val historyTagText = textIn(history, THIS)
        val historyTag = historyTagText.box()
        assertTrue(
            "The tag is not on the left of the title's line: $historyTag, $title",
            historyTag.right <= title.left && historyTag.top < title.bottom,
        )
        assertEquals(
            "The end of the tag on the title's line",
            history.box().left + (history.box().right - title.right),
            outline(historyTagText).left,
            0.5f,
        )

        val line = node(listOf("Custom fields", "Recovery", OTHER))
        val lineValue = textIn(line, "Recovery").box()
        val lineTagText = textIn(line, OTHER)
        val lineTag = lineTagText.box()
        assertTrue(
            "The tag is not on the left of the value's line: $lineTag, $lineValue",
            lineTag.right <= lineValue.left && lineTag.top < lineValue.bottom,
        )
        assertEquals(
            "The end of the tag on the value's line",
            line.box().left + (line.box().right - lineValue.right),
            outline(lineTagText).left,
            0.5f,
        )
    }

    // -- Harness ----------------------------------------------------------------------

    /**
     * Opens the review of combining [CombineSource.survivor] with [CombineSource.absorbed]: by default
     * [SURVIVOR] with [ABSORBED]. With [underLockScreen] the screen is shown as the app shows it, in a
     * NavHost where a lock puts the Lock screen on top ([UnderLockScreen]). With [width] the screen is
     * that wide, at the window's left edge, and follows it when it changes.
     */
    private fun review(source: CombineSource = sample(), underLockScreen: Boolean = false, width: State<Dp>? = null) {
        entries.source = source
        val prefs = Prefs()
        viewModel = CombineViewModel(
            savedStateHandle = SavedStateHandle(mapOf(CombineViewModel.SURVIVOR_ID_ARG to source.survivor.id)),
            combineEntries = CombineEntriesUseCase(entries, prefs, MutableStateFlow(false)),
            messageCenter = AppMessageCenter(),
            appScope = appScope,
            snapshotState = MutableStateFlow(SnapshotState.Loaded(listOf(row(source.survivor), row(source.absorbed)))),
            filterDispatcher = main,
            preferences = prefs,
            authRepository = Vault(vaultOpen),
        )
        val passkeyBadges = PasskeyBadgesViewModel(FakePasskeyRepository())
        val screen = @Composable { CombineScreen(onClose = { closes++ }, viewModel = viewModel, passkeyBadges = passkeyBadges) }
        if (underLockScreen) {
            nav = NavHostController(RuntimeEnvironment.getApplication()).apply {
                navigatorProvider.addNavigator(ComposeNavigator())
                navigatorProvider.addNavigator(DialogNavigator())
            }
        }
        val shown = @Composable { if (underLockScreen) UnderLockScreen(screen) else screen() }
        activity = ComposedActivity(main) {
            if (width == null) {
                shown()
            } else {
                Box(Modifier.fillMaxSize()) { Box(Modifier.width(width.value).fillMaxHeight()) { shown() } }
            }
        }
        if (underLockScreen) nav.navigate(Screen.Combine.createRoute(source.survivor.id))
        viewModel.pick(source.absorbed.id)
        pass(1_000)
        assertTrue("No review, with ${texts()}", activity.semantics().any { PAIR in it.texts() })
    }

    /** [SURVIVOR] and [ABSORBED], each with a passkey, with history the combine takes over what history keeps. */
    private fun sample() = CombineSource(
        survivor = SURVIVOR,
        absorbed = ABSORBED,
        survivorPasskeys = listOf(passkey("pk-s", SURVIVOR.id, "github.com", "ann", keyId = 1)),
        absorbedPasskeys = listOf(passkey("pk-a", ABSORBED.id, "gitlab.com", "ann-work", keyId = 2)),
        // With the two rows the combine adds, 3 more than history keeps.
        survivorHistoryCount = 18,
        absorbedHistoryCount = 3,
        survivorHistoryPasswords = emptySet(),
        absorbedHistoryPasswords = emptySet(),
        revision = object : EntryRevision {},
    )

    /** [survivor] and [absorbed] without passkeys or history. */
    private fun plain(survivor: Credential, absorbed: Credential) = CombineSource(
        survivor = survivor,
        absorbed = absorbed,
        survivorPasskeys = emptyList(),
        absorbedPasskeys = emptyList(),
        survivorHistoryCount = 0,
        absorbedHistoryCount = 0,
        survivorHistoryPasswords = emptySet(),
        absorbedHistoryPasswords = emptySet(),
        revision = object : EntryRevision {},
    )

    /**
     * Answers every question: the other title, this sign-in with the other username and password
     * kept as custom fields, the other website with its confirmation, and the other 2FA.
     */
    private fun answerEverything() {
        choose("Title", OTHER)
        choose(PAIR, THIS)
        toggle(PAIR)
        choose("Website", OTHER)
        choose("2FA", OTHER)
        click(CONSENT)
        type(OTHER_USERNAME, "Old username")
        type(OTHER_PASSWORD, "Old password")
        assertTrue("Combine after the last answer, with ${texts()}", isEnabled(COMBINE))
    }

    /**
     * [screen] at the Combine route of a NavHost over the Vault screen, as in the app, where
     * LockScreenRedirect puts the Lock screen on top while [vaultOpen] is false. The screens stay
     * under it, as with "Pick up where you left off": without that setting a lock closes them.
     */
    @Composable
    private fun UnderLockScreen(screen: @Composable () -> Unit) {
        LockScreenRedirect(
            navController = nav,
            vaultOpen = vaultOpen,
            vaultExists = flowOf(true),
            signUpState = { error("No sign-up here") },
            keepBackStack = { true },
        )
        NavHost(nav, startDestination = Screen.Vault.route) {
            composable(Screen.Vault.route) { Text("Vault") }
            composable(
                route = Screen.Combine.route,
                arguments = listOf(navArgument(CombineViewModel.SURVIVOR_ID_ARG) { type = NavType.StringType }),
            ) { screen() }
            composable(Screen.Lock.route) { Text("Locked") }
        }
    }

    /** Locks the vault: the Lock screen comes on top and this screen leaves the composition. */
    private fun lock() {
        vaultOpen.value = false
        pass(1_000)
        assertEquals("On top", Screen.Lock.route, nav.currentDestination?.route)
        assertTrue("The screen is still there, with ${texts()}", CombineTexts.TOP_BAR !in texts())
    }

    /** What the Lock screen does once the vault is open, with "Pick up where you left off". */
    private fun leaveLockScreen() {
        nav.leaveLockScreen(keepBackStack = true)
        pass(1_000)
        assertEquals("On top", Screen.Combine.route, nav.currentDestination?.route)
    }

    /** Preview and Combine are both [enabled] or both not, with [reason] under them or none. */
    private fun assertBar(enabled: Boolean, reason: String?) {
        assertEquals("Preview enabled", enabled, isEnabled(PREVIEW))
        assertEquals("Combine enabled", enabled, isEnabled(COMBINE))
        val reasons = texts().filter { it.endsWith(" to continue.") }
        assertEquals("The reason under the bar", listOfNotNull(reason), reasons)
    }

    /**
     * With every question answered: Preview and Combine as [assertArrangement] has them in a bar
     * [barWidth] wide, with each label on one line, on the review and while Combine writes. Neither
     * moves when a tap starts Combine or when the review comes back after a failed write, and the
     * spinner shows only while Combine writes. On the preview Combine keeps its place, also while it
     * writes, and the bar its height, and nothing where Preview was takes a tap, takes focus or is read.
     */
    private fun assertTheBarHolds(barWidth: Float, assertArrangement: (preview: Rect, combine: Rect, barWidth: Float) -> Unit) {
        val previewAt = button(PREVIEW).boundsInRoot
        val combineAt = button(COMBINE).boundsInRoot
        val barTopAt = barTop()
        assertArrangement(previewAt, combineAt, barWidth)
        assertOneLine(PREVIEW)
        assertOneLine(COMBINE)
        assertEquals("Spinners before the tap", 0, spinners())

        entries.gate = CompletableDeferred()
        entries.result = CombineCommitResult.FAILED
        click(COMBINE)
        assertEquals("Spinners while Combine writes", 1, spinners())
        assertOneLine(COMBINING)
        assertEquals("Combine moved when the tap started it", combineAt, button(COMBINING).boundsInRoot)
        assertEquals("Preview moved when the tap started Combine", previewAt, button(PREVIEW).boundsInRoot)
        entries.gate!!.complete(Unit)
        pass(1_000)
        assertEquals("Spinners after the failed write", 0, spinners())
        assertEquals("Combine moved after the failed write", combineAt, button(COMBINE).boundsInRoot)
        assertEquals("Preview moved after the failed write", previewAt, button(PREVIEW).boundsInRoot)

        click(PREVIEW)
        assertTrue("No preview, with ${texts()}", INTRO in texts())
        assertEquals("Combine moved on the preview", combineAt, button(COMBINE).boundsInRoot)
        assertEquals("The bar's top moved on the preview", barTopAt, barTop(), 0f)
        assertNothingAt(previewAt)
        entries.gate = CompletableDeferred()
        entries.result = CombineCommitResult.COMBINED
        click(COMBINE)
        assertOneLine(COMBINING)
        assertEquals("Combine moved on the preview when the tap started it", combineAt, button(COMBINING).boundsInRoot)
        assertNothingAt(previewAt)
        entries.gate!!.complete(Unit)
        pass(1_000)
        assertEquals(1, entries.commits.size)
    }

    /** Preview in the start half of a bar [barWidth] wide and Combine in the end half, 8dp apart. */
    private fun assertSideBySide(preview: Rect, combine: Rect, barWidth: Float) {
        assertEquals("Preview and Combine are not side by side: $preview, $combine", preview.center.y, combine.center.y, 0.5f)
        assertEquals("The bar's width", barWidth, combine.right - preview.left, 0.5f)
        assertEquals("The gap between Preview and Combine", 8 * density(), combine.left - preview.right, 0.5f)
        // An odd pixel goes to Combine.
        assertTrue("Preview and Combine are not halves: $preview, $combine", combine.width - preview.width in 0f..1f)
    }

    /** Preview above Combine, 8dp apart, both as wide as a bar [barWidth] wide. */
    private fun assertStacked(preview: Rect, combine: Rect, barWidth: Float) {
        assertTrue("Preview is not above Combine: $preview, $combine", preview.bottom < combine.top)
        assertEquals("The gap between Preview and Combine", 8 * density(), touchArea(combine).top - touchArea(preview).bottom, 0.5f)
        assertEquals("Preview and Combine do not start together", preview.left, combine.left, 0.5f)
        assertEquals("Preview's width", barWidth, preview.width, 0.5f)
        assertEquals("Combine's width", barWidth, combine.width, 0.5f)
    }

    /**
     * Where the button drawn at [button] takes touches, as Material3 lays it out: at least 48dp tall
     * around it, with the odd pixel above. TalkBack and the bounds here have the button as drawn.
     */
    private fun touchArea(button: Rect): Rect {
        val height = max(button.height, (48 * density()).roundToInt().toFloat())
        val above = ((height - button.height) / 2f).roundToInt()
        return Rect(button.left, button.top - above, button.right, button.top - above + height)
    }

    /**
     * Where the bar starts: the page above it, the review or the preview, scrolls in all the room the
     * bar leaves, so the page's bottom edge is the bar's top.
     */
    private fun barTop(): Float = scrollable().boundsInRoot.bottom

    /** How wide the bar is in the window: the window less the bar's 16dp padding on each side. */
    private fun windowBarWidth(): Float = activity.activity.window.decorView.width - 2 * 16 * density()

    /** Where this place would be left to right: mirrored across the window. */
    private fun Rect.mirrored(): Rect {
        val window = activity.activity.window.decorView.width.toFloat()
        return Rect(window - right, top, window - left, bottom)
    }

    private fun density(): Float = activity.activity.resources.displayMetrics.density

    private fun assertOneLine(text: String) = assertEquals("$text in lines", 1, textLayoutOf(textNode(text)).lineCount)

    /** The spinners on screen. The 2FA codes on the review count down in a ring that shows how far, not a spinner. */
    private fun spinners(): Int =
        unmerged().count { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) == ProgressBarRangeInfo.Indeterminate }

    /** Nothing at [place] takes a tap, takes focus or is read by TalkBack, merged or on its own. */
    private fun assertNothingAt(place: Rect) {
        val there = (activity.semantics() + unmerged()).filter { node ->
            val config = node.config
            node.boundsInRoot.overlaps(place) &&
                (
                    SemanticsActions.OnClick in config || SemanticsActions.RequestFocus in config ||
                        SemanticsProperties.Focused in config || SemanticsProperties.Text in config ||
                        SemanticsProperties.ContentDescription in config
                    )
        }
        assertTrue("At $place: ${there.map { it.name() }}", there.isEmpty())
    }

    /** The preview's rows, top to bottom, each as TalkBack reads it. */
    private fun rowTexts(): List<List<String>> = activity.semantics()
        .filter { it.texts().firstOrNull() in ROW_LABELS }
        .sortedBy { it.positionInRoot.y }
        .map { it.texts() }

    private fun node(texts: List<String>): SemanticsNode = activity.semantics().single { it.texts() == texts }

    private fun node(text: String): SemanticsNode = node(listOf(text))

    private fun headings(): List<String> = activity.semantics()
        .filter { SemanticsProperties.Heading in it.config }
        .sortedBy { it.positionInRoot.y }
        .flatMap { it.texts() }

    private fun heading(text: String): SemanticsNode =
        activity.semantics().singleOrNull { SemanticsProperties.Heading in it.config && text in it.texts() }
            ?: throw AssertionError("No heading $text, with ${headings()}")

    /** The elements below the heading [text] and above the next heading, top to bottom. */
    private fun under(text: String): List<SemanticsNode> {
        val nodes = activity.semantics()
        val top = heading(text).positionInRoot.y
        val next = nodes.filter { SemanticsProperties.Heading in it.config }.map { it.positionInRoot.y }.filter { it > top }.minOrNull()
        return nodes
            .filter { it.positionInRoot.y > top && (next == null || it.positionInRoot.y < next) }
            .sortedBy { it.positionInRoot.y }
    }

    /** The texts of the preview's part headed [text], each element's together, without the bar's button. */
    private fun textsUnder(text: String): List<List<String>> =
        under(text).filter { SemanticsActions.OnClick !in it.config }.map { it.texts() }.filter { it.isNotEmpty() }

    private fun SemanticsNode.isRadio(): Boolean = config.getOrNull(SemanticsProperties.Role) == Role.RadioButton

    /** The answer labelled [option] of the question headed [heading]. */
    private fun option(heading: String, option: String): SemanticsNode =
        under(heading).firstOrNull { it.isRadio() && option in it.texts() }
            ?: throw AssertionError("No answer $option under $heading, with ${under(heading).map { it.texts() }}")

    private fun choose(heading: String, option: String) {
        option(heading, option).config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    private fun isSelected(heading: String, option: String): Boolean =
        option(heading, option).config.getOrNull(SemanticsProperties.Selected) == true

    private fun keepRowUnder(heading: String): SemanticsNode =
        activity.semantics().filter { KEEP_OTHER in it.texts() && SemanticsProperties.ToggleableState in it.config }
            .filter { it.positionInRoot.y > this.heading(heading).positionInRoot.y }
            .minBy { it.positionInRoot.y }

    /** Ticks or unticks the box to also keep the value not chosen, under the question headed [heading]. */
    private fun toggle(heading: String) {
        keepRowUnder(heading).config[SemanticsActions.OnClick].action!!()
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
        activity.semantics().singleOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
            ?: throw AssertionError("No single $text on screen, with ${texts()}")

    private fun isEnabled(text: String): Boolean = SemanticsProperties.Disabled !in button(text).config

    private fun backArrow(): SemanticsNode = activity.semantics()
        .single { SemanticsActions.OnClick in it.config && it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf("Back") }

    private fun tapBackArrow() {
        val arrow = backArrow()
        assertFalse("Back is disabled", SemanticsProperties.Disabled in arrow.config)
        arrow.config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    /** The elements that take a tap, top to bottom. */
    private fun tappable(): List<SemanticsNode> =
        activity.semantics().filter { SemanticsActions.OnClick in it.config }.sortedBy { it.positionInRoot.y }

    private fun SemanticsNode.name(): String =
        (config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + texts()).joinToString(" ")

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

    /** The review's or the preview's scrolling column; they never show together. */
    private fun scrollable(): SemanticsNode = activity.semantics().single { SemanticsProperties.VerticalScrollAxisRange in it.config }

    private fun scrollValue(): Float = scrollable().config[SemanticsProperties.VerticalScrollAxisRange].value()

    private fun scrollBy(pixels: Float) {
        scrollable().config[SemanticsActions.ScrollBy].action!!(0f, pixels)
        pass(1_000)
    }

    /** Every element, each text on its own, as the layout draws them. */
    private fun unmerged(): List<SemanticsNode> =
        rootsIn(activity.activity.window.decorView).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }

    /** The only text drawn as [text]. */
    private fun textNode(text: String): SemanticsNode =
        unmerged().singleOrNull { it.texts() == listOf(text) && SemanticsActions.GetTextLayoutResult in it.config }
            ?: throw AssertionError("No single text $text, with ${texts()}")

    private fun textLayoutOf(node: SemanticsNode): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        return layouts.single()
    }

    /** The text [text] as the layout draws it inside [row]. */
    private fun textIn(row: SemanticsNode, text: String): SemanticsNode {
        val bounds = row.box()
        return unmerged().singleOrNull {
            it.texts() == listOf(text) && SemanticsActions.GetTextLayoutResult in it.config && bounds.encloses(it.box())
        } ?: throw AssertionError("No single text $text in the row ${row.texts()}")
    }

    /**
     * In [row], [tag] sits at the end of the line of [top], as far in from the row's end as [top] is
     * from its start, and [below] under both.
     */
    private fun assertTagOnTheTopLine(row: SemanticsNode, top: SemanticsNode, below: SemanticsNode, tag: SemanticsNode) {
        val t = tag.box()
        val l = top.box()
        val v = below.box()
        val name = row.texts()
        assertTrue("In $name the tag is not on the top line: $t, $l", t.top >= l.top && t.top < l.bottom && t.left >= l.right)
        assertEquals("In $name the end of the tag", row.box().right - (l.left - row.box().left), outline(tag).right, 0.5f)
        assertTrue("In $name the value is not under the top line and the tag: $v, $l, $t", v.top >= l.bottom && v.top >= t.bottom)
    }

    /** The tag whose text is [tagText], to the edges of its outline, inside which its text is padded. */
    private fun outline(tagText: SemanticsNode): Rect = tagText.parent!!.box()

    /** Where this element is, also past the window's edge: the preview scrolls. */
    private fun SemanticsNode.box(): Rect = Rect(positionInRoot, size.toSize())

    private fun Rect.encloses(other: Rect): Boolean =
        other.left >= left && other.top >= top && other.right <= right && other.bottom <= bottom

    /**
     * The text of [node] shows to its end, inside the window and inside its own height. Semantics
     * lays the text out again at the widest it may be, where a shorter line reads as overflowing,
     * so the visible end of its last line tells instead.
     */
    private fun showsInFull(node: SemanticsNode, windowWidth: Int) {
        val layout = textLayoutOf(node)
        val text = layout.layoutInput.text.text
        assertFalse("\"$text\" is cut off", (0 until layout.lineCount).any { layout.isLineEllipsized(it) })
        assertEquals("\"$text\" shows to its end", text.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        assertTrue("\"$text\" runs off the window", node.positionInRoot.x + node.size.width <= windowWidth)
        assertTrue(
            "\"$text\" is cut at the bottom: ${node.size.height} < ${layout.multiParagraph.height}",
            node.size.height >= floor(layout.multiParagraph.height),
        )
    }

    /** Every text, description and value on screen, merged as TalkBack reads it and each on its own. */
    private fun everyText(): List<String> = (activity.semantics() + unmerged()).flatMap { node ->
        val config = node.config
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            listOfNotNull(config.getOrNull(SemanticsProperties.EditableText)?.text) +
            config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
            listOfNotNull(config.getOrNull(SemanticsProperties.StateDescription))
    }

    /** The value of every semantics property on screen as text, merged as TalkBack reads it and each on its own. */
    private fun everyValue(): List<String> =
        (activity.semantics() + unmerged()).flatMap { node -> node.config.map { (_, value) -> value.toString() } }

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

    /**
     * Both entries, as one read gives them, and each combine written; a commit waits for [gate] when
     * set, and a read for [loadGate].
     */
    private class Entries : CombineRepository {
        lateinit var source: CombineSource
        var gate: CompletableDeferred<Unit>? = null
        var loadGate: CompletableDeferred<Unit>? = null
        var result = CombineCommitResult.COMBINED
        val commits = mutableListOf<CombineCommit>()

        override suspend fun load(survivorId: String, absorbedId: String): AppResult<CombineSource> {
            loadGate?.await()
            return AppResult.Success(source)
        }

        override suspend fun commit(request: CombineCommit): CombineCommitResult {
            gate?.await()
            if (result == CombineCommitResult.COMBINED) commits += request
            return result
        }

        override suspend fun movePasskey(passkeyId: String, fromCredentialId: String, toCredentialId: String): PasskeyMoveResult =
            error("unused")
    }

    private class Prefs : AppPreferencesRepository by unused() {
        override fun isRecycleBinEnabled(): Flow<Boolean> = flowOf(true)
        override fun getRecycleBinRetention(): Flow<RecycleBinRetention> = flowOf(RecycleBinRetention.DAYS_30)
        override fun getCredentialSortOrder(): Flow<CredentialSortOrder> = flowOf(CredentialSortOrder.ALPHABETICAL)
    }

    /** A vault that is open while [open] says so. */
    private class Vault(private val open: Flow<Boolean>) : AuthRepository by unused() {
        override fun isUnlocked(): Flow<Boolean> = open
    }

    private companion object {
        const val PREVIEW = "Preview"
        const val COMBINE = "Combine"
        const val COMBINING = "Combining..."
        const val INTRO = "This is the one entry you'll have after you tap Combine."
        const val WHAT_ELSE = "What else happens"
        const val HISTORY_HEADING = "Saved in this entry's history"
        const val THIS = "This entry"
        const val OTHER = "Other entry"
        const val BOTH = "Both"
        const val HIDDEN = "Sensitive value hidden"
        const val PAIR = "Username and password"
        const val KEEP_OTHER = "Also keep the other one as a custom field"
        const val OTHER_USERNAME = "Label for the other username"
        const val OTHER_PASSWORD = "Label for the other password"
        const val CONSENT = "Use this password on gitlab.com"
        const val PASSWORD = "pw-this-secret-1"

        /** The letter of the other entry's monogram, in the header under "What else happens". */
        const val MONOGRAM = "G"

        val ROW_LABELS = setOf("Title", "Username", "Password", "Website", "2FA", "Notes", "Categories", "Custom fields", "Passkeys")

        /** A 6-digit code as the 2FA list shows it, with or without the space in the middle. */
        val CODE = Regex("""\d{3} ?\d{3}""")

        val TOTP = OtpParams(OtpType.TOTP, "JBSWY3DPEHPK3PXP")
        val OTHER_TOTP = OtpParams(OtpType.TOTP, "KRSXG5CTMVRXEZLU")

        val SURVIVOR = Credential(
            id = "s",
            title = "GitHub",
            username = "ann@example.com",
            password = PASSWORD,
            url = "https://github.com",
            notes = "notes-this-secret",
            otpParams = TOTP,
            tags = listOf("Work"),
            customFields = listOf(CustomField("PIN", "field-this-secret", isSensitive = true)),
            createdAt = 10L,
            updatedAt = 20L,
        )

        val ABSORBED = Credential(
            id = "a",
            title = "GitHub (work)",
            username = "ann@work.example",
            password = "pw-other-secret-2",
            url = "https://gitlab.com",
            notes = "notes-other-secret",
            otpParams = OTHER_TOTP,
            tags = listOf("Home"),
            customFields = listOf(CustomField("Recovery", "field-other-secret", isSensitive = true)),
            createdAt = 10L,
            updatedAt = 20L,
        )

        /** An entry without a title, a username or a website, with a custom field without a label. */
        val UNTITLED = Credential(
            id = "s",
            title = " ",
            username = "",
            password = "pw-untitled-1",
            url = "",
            notes = "",
            otpParams = null,
            tags = emptyList(),
            customFields = listOf(CustomField("", "field-unnamed-secret", isSensitive = false)),
            createdAt = 10L,
            updatedAt = 20L,
        )

        val GITHUB = Credential(
            id = "a",
            title = "GitHub",
            username = "bob",
            password = "pw-github-2",
            url = "https://github.com",
            notes = "",
            otpParams = null,
            tags = emptyList(),
            customFields = emptyList(),
            createdAt = 10L,
            updatedAt = 20L,
        )

        /** What the preview must never show: passwords, notes, custom field values and 2FA setup keys. */
        val SECRETS = listOf(
            SURVIVOR.password, ABSORBED.password, SURVIVOR.notes, ABSORBED.notes,
            "field-this-secret", "field-other-secret", TOTP.secret, OTHER_TOTP.secret,
        )

        fun passkey(id: String, owner: String, rpId: String, userName: String, keyId: Byte) = PasskeySummary(
            id = id,
            credentialId = owner,
            rpId = rpId,
            rpName = rpId,
            userName = userName,
            userDisplayName = userName,
            webauthnCredentialId = byteArrayOf(keyId),
            origin = PasskeyOrigin.Browser("https://$rpId"),
            createdAt = 10L,
            lastUsedAt = null,
            backedUpAt = null,
        )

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
