package com.roufsyed.onekey.feature.autofill.presentation

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.children
import com.roufsyed.onekey.core.domain.model.Tag
import com.roufsyed.onekey.core.domain.model.TagWithCount
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The category chips of the autofill search screen, with a category named "__all__": the internal
 * key of the "All" chip. The entry editor saves a new category under the name typed, trimmed. The
 * category gets a chip of its own next to "All"; a tap on it filters the search by that category,
 * and a tap on "All" clears the filter.
 *
 * A lazy row crashes when it composes two items with the same key at the same time
 * (SubcomposeLayout: "Key ... was already used"). The three chips here fit the window, so they are
 * composed at the same time. The chip row is the real one; the test keeps the selection that the
 * search screen keeps in its view model, and the chip row shows it and reports the taps. The tests
 * read the chips through their semantics, as TalkBack does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AutofillCategoryChipsTest {

    /** The category the search is filtered by, null for "All". */
    private var selected by mutableStateOf<String?>(null)
    private lateinit var activity: ComposedActivity

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
    }

    @Test fun the_category_gets_a_chip_of_its_own_next_to_All() {
        show()

        assertEquals(listOf(listOf(ALL), listOf(LOGIN), listOf(CATEGORY)), chips().map { it.texts() })
        assertEquals("Only All is on", listOf(true, false, false), chips().map { it.isOn() })
    }

    @Test fun a_tap_on_the_category_filters_by_it_and_a_tap_on_All_clears_the_filter() {
        show()

        tap(CATEGORY)
        assertEquals("__all__", selected)
        assertEquals("Only the category is on", listOf(false, false, true), chips().map { it.isOn() })

        tap(ALL)
        assertNull(selected)
        assertEquals("Only All is on", listOf(true, false, false), chips().map { it.isOn() })
    }

    // -- Harness ----------------------------------------------------------------------

    /** Shows the chips of the categories "Login" and "__all__", in the order of the categories table. */
    private fun show() {
        val categories = listOf(
            TagWithCount(Tag(name = "Login", color = 0, icon = "", isDefault = true), 1),
            TagWithCount(Tag(name = "__all__", color = 0, icon = ""), 2),
        )
        activity = ComposedActivity(StandardTestDispatcher()) {
            TagChipRow(tags = categories, selected = selected, onSelect = { selected = it })
        }
        pass(1_000)
    }

    /** The chips from left to right. */
    private fun chips(): List<SemanticsNode> = activity.semantics()
        .filter { SemanticsActions.OnClick in it.config }
        .sortedBy { it.boundsInRoot.left }

    private fun tap(label: String) {
        val chip = chips().singleOrNull { it.texts() == listOf(label) }
            ?: throw AssertionError("No single $label chip, with ${chips().map { it.texts() }}")
        chip.config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    private fun SemanticsNode.isOn(): Boolean? = config.getOrNull(SemanticsProperties.Selected)

    /**
     * Lets [millis] pass. Each frame is also laid out, as the Compose test rule does between the
     * frames it pumps: here no Choreographer frame comes to do it, and a LazyRow composes its
     * items only when it is measured.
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

    private fun SemanticsNode.texts(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private companion object {
        const val ALL = "All"
        const val LOGIN = "Login (1)"
        const val CATEGORY = "__all__ (2)"
    }
}
