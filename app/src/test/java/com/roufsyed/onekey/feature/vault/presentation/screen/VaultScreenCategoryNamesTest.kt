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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * Categories named like the internal keys of the home screen's fixed rows: "all", "favorites",
 * "section_header", "_uncategorised", "recycle_bin" and "privacy_footer". The entry editor saves a
 * new category under the name typed, trimmed. Each such category gets a row of its own with its
 * own name and count, the fixed rows stay as they are, and a tap on the category "favorites" opens
 * that category, not Favorites.
 *
 * A lazy list crashes when it composes two items with the same key at the same time
 * (SubcomposeLayout: "Key ... was already used"). The test device's screen is 1000 dp tall, enough
 * for the whole list, so every row is composed at the same time. The home screen and its view
 * model are the real ones; the categories and the counts come from repository doubles. The tests
 * read the home screen through its semantics, as TalkBack does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "h1000dp")
class VaultScreenCategoryNamesTest {

    private val main = StandardTestDispatcher()
    private val openedLists = mutableListOf<String>()
    private lateinit var activity: ComposedActivity

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        Dispatchers.resetMain()
    }

    @Test fun every_fixed_row_and_every_category_shows_once_with_its_own_name_and_count() {
        show()

        assertEquals(
            listOf(
                listOf("All Items", "51"),
                listOf("Favorites", "2"),
                listOf("Categories"),
                listOf("Login", "1"),
                listOf("_uncategorised", "5"),
                listOf("all", "6"),
                listOf("favorites", "7"),
                listOf("privacy_footer", "8"),
                listOf("recycle_bin", "10"),
                listOf("section_header", "11"),
                listOf("Uncategorised", "3"),
                listOf("Recycle Bin", "4"),
                listOf(FOOTER),
            ),
            list(),
        )
    }

    @Test fun a_tap_on_the_category_favorites_opens_it_and_a_tap_on_Favorites_opens_the_favorites() {
        show()

        row("favorites").config[SemanticsActions.OnClick].action!!()
        row("Favorites").config[SemanticsActions.OnClick].action!!()
        pass(1_000)

        assertEquals(listOf("favorites", TAG_FAVORITES), openedLists)
    }

    // -- Harness ----------------------------------------------------------------------

    /**
     * Shows the home screen with [CATEGORIES], three credentials with no category, the Recycle Bin
     * on with four credentials in it, and the footer on: every fixed row of the list is there.
     */
    private fun show() {
        val tags = object : TagRepository by unused() {
            override fun observeTagsWithCounts(): Flow<List<TagWithCount>> = flowOf(CATEGORIES)
        }
        val credentials = object : CredentialRepository by unused() {
            override fun observeCount(): Flow<Int> = flowOf(51)
            override fun observeFavoriteCount(): Flow<Int> = flowOf(2)
            override fun observeUncategorisedCount(): Flow<Int> = flowOf(3)
            override fun observeRecycleBinCount(): Flow<Int> = flowOf(4)
        }
        val settings = object : AppPreferencesRepository by unused() {
            override fun isHideTopBarOnScroll(): Flow<Boolean> = flowOf(false)
            override fun isVaultFooterVisible(): Flow<Boolean> = flowOf(true)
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

    /** What the list shows from the top down: the texts of each of its elements. */
    private fun list(): List<List<String>> = activity.semantics()
        .filter { it.texts().isNotEmpty() && it.texts() != listOf(TITLE) }
        .sortedBy { it.boundsInRoot.top }
        .map { it.texts() }

    /** The one row of the list that takes a tap and starts with [name]. */
    private fun row(name: String): SemanticsNode {
        val found = activity.semantics()
            .filter { SemanticsActions.OnClick in it.config && it.texts().firstOrNull() == name }
        assertEquals("Rows named $name, with ${texts()}", 1, found.size)
        return found.single()
    }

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
        const val TITLE = "1Key"
        const val FOOTER = "Your vault is encrypted and stored only on this device."

        /**
         * In the order of the categories table, which sorts by name with SQLite's default
         * collation: upper case, then "_", then lower case. The counts add up to 48 credentials
         * with one category each; with the three that have none, All Items counts 51.
         */
        val CATEGORIES = listOf(
            category("Login", count = 1, isDefault = true),
            category("_uncategorised", count = 5),
            category("all", count = 6),
            category("favorites", count = 7),
            category("privacy_footer", count = 8),
            category("recycle_bin", count = 10),
            category("section_header", count = 11),
        )

        fun category(name: String, count: Int, isDefault: Boolean = false) =
            TagWithCount(Tag(name = name, color = 0, icon = "", isDefault = isDefault), count)
    }
}
