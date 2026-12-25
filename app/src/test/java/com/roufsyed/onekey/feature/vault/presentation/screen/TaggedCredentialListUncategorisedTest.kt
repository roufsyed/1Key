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
import androidx.lifecycle.SavedStateHandle
import com.roufsyed.onekey.core.data.snapshot.FakeNotesSearch
import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.data.snapshot.SnapshotState
import com.roufsyed.onekey.core.domain.model.CredentialSortOrder
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.usecase.DeleteCredentialUseCase
import com.roufsyed.onekey.core.domain.usecase.HardDeleteCredentialUseCase
import com.roufsyed.onekey.core.domain.usecase.RestoreFromRecycleBinUseCase
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.PasskeyBadgesViewModel
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.TaggedCredentialListViewModel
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * The list that the home screen's Uncategorised row opens. Its + button opens the "What are you
 * saving?" type picker, as in All Items, and never gives the new credential a category named
 * after the list: the picked type fills in its own category, and Other none. With no credential
 * left in it, the list says so in its own words.
 *
 * The screen and its view model are the real ones, on a snapshot double. The tests drive the
 * screen through its semantics, as TalkBack does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TaggedCredentialListUncategorisedTest {

    private val main = StandardTestDispatcher()
    private val newCredentials = mutableListOf<Pair<CredentialType, String>>()
    private lateinit var activity: ComposedActivity

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        Dispatchers.resetMain()
    }

    @Test fun add_opens_the_type_picker_and_the_picked_type_fills_in_its_own_category() {
        show(emptyList())
        assertTrue("The list must be titled $UNCATEGORISED, with ${texts()}", UNCATEGORISED in texts())

        click(ADD_CREDENTIAL)
        assertTrue("The type picker must open, with ${texts()}", WHAT_ARE_YOU_SAVING in texts())
        assertEquals("Nothing may start before a type is picked", emptyList<Pair<CredentialType, String>>(), newCredentials)

        click("Login")
        assertEquals(listOf(CredentialType.LOGIN to "Login"), newCredentials)
    }

    @Test fun other_starts_a_credential_with_no_category() {
        show(emptyList())

        click(ADD_CREDENTIAL)
        click("Other")

        assertEquals(listOf(CredentialType.OTHER to ""), newCredentials)
    }

    @Test fun with_no_credential_left_without_a_category_the_list_says_so() {
        // The last credential of the list got a category.
        show(listOf(credential(tags = listOf("Login"))))

        assertTrue("No empty state, with ${texts()}", NO_UNCATEGORISED in texts())
        assertTrue("No empty state help, with ${texts()}", NO_UNCATEGORISED_HELP in texts())
    }

    // -- Harness ----------------------------------------------------------------------

    /** Shows the Uncategorised list over a vault of [credentials]. */
    private fun show(credentials: List<SnapshotCredential>) {
        val settings = object : AppPreferencesRepository by unused() {
            override fun isRecycleBinEnabled(): Flow<Boolean> = flowOf(true)
            override fun getRecycleBinRetention(): Flow<RecycleBinRetention> = flowOf(RecycleBinRetention.DAYS_30)
            override fun getCredentialSortOrder(): Flow<CredentialSortOrder> = flowOf(CredentialSortOrder.NEWEST_FIRST)
            override fun isHideTopBarOnScroll(): Flow<Boolean> = flowOf(false)
        }
        val viewModel = TaggedCredentialListViewModel(
            savedStateHandle = SavedStateHandle(mapOf("tagName" to TAG_UNCATEGORISED)),
            credentialRepository = unused(),
            deleteCredential = DeleteCredentialUseCase(unused()),
            hardDeleteCredential = HardDeleteCredentialUseCase(unused(), unused(), unused()),
            restoreFromRecycleBin = RestoreFromRecycleBinUseCase(unused(), unused(), unused()),
            appPrefs = settings,
            snapshotState = MutableStateFlow<SnapshotState>(SnapshotState.Loaded(credentials)),
            filterDispatcher = main,
            notesSearch = FakeNotesSearch(),
        )
        val passkeyBadges = PasskeyBadgesViewModel(FakePasskeyRepository())
        activity = ComposedActivity(main) {
            TaggedCredentialListScreen(
                onBack = {},
                onCredentialClick = {},
                onAddCredential = { type, initialTag -> newCredentials += type to initialTag },
                viewModel = viewModel,
                passkeyBadges = passkeyBadges,
            )
        }
        pass(1_000)
    }

    private fun credential(tags: List<String>) = SnapshotCredential(
        id = "1", title = "GitHub", username = "ann", url = "", tags = tags,
        isFavorite = false, type = CredentialType.LOGIN,
        createdAt = 1_000L, updatedAt = 1_000L, accessedAt = null, hasOtp = false,
    )

    /** Taps the last element named [name] that takes a tap: the one in the sheet, when the sheet is open. */
    private fun click(name: String) {
        val target = activity.semantics().lastOrNull { node ->
            SemanticsActions.OnClick in node.config &&
                (name in node.texts() || name in node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty())
        } ?: throw AssertionError("No $name on screen, with ${texts()}")
        target.config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    /**
     * Lets [millis] pass. Each frame is also laid out, as the Compose test rule does between the
     * frames it pumps: here no Choreographer frame comes to do it, and a LazyColumn composes its
     * items only when it is measured.
     */
    private fun pass(millis: Long) = repeat((millis / FRAME_MILLIS).toInt()) {
        activity.pass(FRAME_MILLIS)
        // The window of a new sheet comes up on the main looper.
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
        const val ADD_CREDENTIAL = "Add credential"
        const val WHAT_ARE_YOU_SAVING = "What are you saving?"
        const val NO_UNCATEGORISED = "No uncategorised credentials"
        const val NO_UNCATEGORISED_HELP = "Credentials without a category will show up here."
    }
}
