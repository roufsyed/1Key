package com.roufsyed.onekey.feature.vault.presentation.screen

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.children
import com.roufsyed.onekey.core.data.snapshot.FakeNotesSearch
import com.roufsyed.onekey.core.data.snapshot.SnapshotState
import com.roufsyed.onekey.core.domain.model.Tag
import com.roufsyed.onekey.core.domain.model.TagWithCount
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.repository.TagRepository
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.PasskeyBadgesViewModel
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.VaultViewModel
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * The Uncategorised row of the home screen: shown only while some credentials have no category,
 * with their count, below the categories and above the Recycle Bin. A tap on it opens the list of
 * those credentials. A category of the user's with the same name keeps its own row and list.
 *
 * The screen and its view model are the real ones; the counts come from a repository double whose
 * count of credentials with no category the tests set. The tests read the screen through its
 * semantics, as TalkBack does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VaultScreenUncategorisedRowTest {

    private val main = StandardTestDispatcher()
    private val uncategorisedCount = MutableStateFlow(0)
    private val openedLists = mutableListOf<String>()
    private lateinit var activity: ComposedActivity

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        Dispatchers.resetMain()
    }

    @Test fun the_row_is_hidden_while_every_credential_has_a_category() {
        show(uncategorised = 0)

        assertNull("No Uncategorised row, with ${texts()}", rowOrNull(UNCATEGORISED))
        // The rows around it are there: the row is hidden, not the list.
        row(CATEGORY)
        row(RECYCLE_BIN)
    }

    @Test fun the_row_shows_its_count_below_the_categories_and_above_the_recycle_bin() {
        show(uncategorised = 2)

        val uncategorised = row(UNCATEGORISED)
        assertEquals(listOf(UNCATEGORISED, "2"), uncategorised.texts())
        assertTrue(
            "The row must come after the last category",
            uncategorised.boundsInRoot.top >= row(CATEGORY).boundsInRoot.bottom,
        )
        assertTrue(
            "The row must come before the Recycle Bin",
            uncategorised.boundsInRoot.bottom <= row(RECYCLE_BIN).boundsInRoot.top,
        )
    }

    @Test fun the_row_comes_and_goes_with_the_credentials_that_have_no_category() {
        show(uncategorised = 0)
        assertNull("No Uncategorised row, with ${texts()}", rowOrNull(UNCATEGORISED))

        uncategorisedCount.value = 1
        pass(1_000)
        assertEquals(listOf(UNCATEGORISED, "1"), row(UNCATEGORISED).texts())

        // Its last credential gets a category.
        uncategorisedCount.value = 0
        pass(1_000)
        assertNull("The row must leave, with ${texts()}", rowOrNull(UNCATEGORISED))
    }

    @Test fun a_tap_on_the_row_opens_the_list_of_the_credentials_with_no_category() {
        show(uncategorised = 3)

        row(UNCATEGORISED).config[SemanticsActions.OnClick].action!!()
        pass(1_000)

        assertEquals(listOf(TAG_UNCATEGORISED), openedLists)
    }

    @Test fun a_category_of_the_users_named_Uncategorised_keeps_its_own_row_and_list() {
        // A category that someone made by hand, with the same name. Both rows show, each opens
        // its own list, and the row of the credentials with no category stays below the categories.
        show(
            uncategorised = 2,
            categories = listOf(
                category(CATEGORY, count = 1, isDefault = true),
                category(UNCATEGORISED, count = 1),
            ),
        )

        val rows = rows(UNCATEGORISED)
        assertEquals(
            "Their category, then the row of the credentials with no category",
            listOf(listOf(UNCATEGORISED, "1"), listOf(UNCATEGORISED, "2")),
            rows.map { it.texts() },
        )
        assertTrue(
            "The row must come before the Recycle Bin",
            rows.last().boundsInRoot.bottom <= row(RECYCLE_BIN).boundsInRoot.top,
        )

        rows.forEach { it.config[SemanticsActions.OnClick].action!!() }
        pass(1_000)

        assertEquals(listOf(UNCATEGORISED, TAG_UNCATEGORISED), openedLists)
    }

    // -- Harness ----------------------------------------------------------------------

    /** Shows the home screen with [categories], the Recycle Bin on, and [uncategorised] credentials with no category. */
    private fun show(
        uncategorised: Int,
        categories: List<TagWithCount> = listOf(category(CATEGORY, count = 1, isDefault = true)),
    ) {
        uncategorisedCount.value = uncategorised
        val tags = object : TagRepository by unused() {
            override fun observeTagsWithCounts(): Flow<List<TagWithCount>> = flowOf(categories)
        }
        val credentials = object : CredentialRepository by unused() {
            override fun observeCount(): Flow<Int> = flowOf(4)
            override fun observeFavoriteCount(): Flow<Int> = flowOf(0)
            override fun observeUncategorisedCount(): Flow<Int> = uncategorisedCount
            override fun observeRecycleBinCount(): Flow<Int> = flowOf(0)
        }
        val settings = object : AppPreferencesRepository by unused() {
            override fun isHideTopBarOnScroll(): Flow<Boolean> = flowOf(false)
            override fun isVaultFooterVisible(): Flow<Boolean> = flowOf(false)
            override fun isRecycleBinEnabled(): Flow<Boolean> = flowOf(true)
        }
        val viewModel = VaultViewModel(
            tagRepository = tags,
            credentialRepository = credentials,
            snapshotState = MutableStateFlow<SnapshotState>(SnapshotState.Locked),
            appPrefs = settings,
            notesSearch = FakeNotesSearch(),
        )
        val passkeyBadges = PasskeyBadgesViewModel(FakePasskeyRepository())
        activity = ComposedActivity(main) {
            VaultScreen(
                onAddClick = {},
                onTagClick = { openedLists += it },
                onCredentialClick = {},
                onRecycleBinClick = {},
                viewModel = viewModel,
                passkeyBadges = passkeyBadges,
            )
        }
        pass(1_000)
    }

    private fun category(name: String, count: Int, isDefault: Boolean = false) =
        TagWithCount(Tag(name = name, color = 0, icon = "", isDefault = isDefault), count)

    /** The rows of the list that take a tap and start with [name], from the top down. */
    private fun rows(name: String): List<SemanticsNode> = activity.semantics()
        .filter { SemanticsActions.OnClick in it.config && it.texts().firstOrNull() == name }
        .sortedBy { it.boundsInRoot.top }

    /** The one row of the list that takes a tap and starts with [name], or null when there is none. */
    private fun rowOrNull(name: String): SemanticsNode? {
        val found = rows(name)
        assertTrue("More than one $name row, with ${texts()}", found.size <= 1)
        return found.singleOrNull()
    }

    private fun row(name: String): SemanticsNode =
        rowOrNull(name) ?: throw AssertionError("No $name row, with ${texts()}")

    /**
     * Lets [millis] pass. Each frame is also laid out, as the Compose test rule does between the
     * frames it pumps: here no Choreographer frame comes to do it, and a LazyColumn composes its
     * items only when it is measured.
     */
    private fun pass(millis: Long) = repeat((millis / FRAME_MILLIS).toInt()) {
        activity.pass(FRAME_MILLIS)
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

    private fun SemanticsNode.texts(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private companion object {
        const val UNCATEGORISED = "Uncategorised"
        const val CATEGORY = "Login"
        const val RECYCLE_BIN = "Recycle Bin"
    }
}
