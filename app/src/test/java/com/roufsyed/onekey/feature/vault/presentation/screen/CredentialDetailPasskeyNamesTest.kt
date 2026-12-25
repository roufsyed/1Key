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
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.children
import androidx.lifecycle.SavedStateHandle
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialHistoryEntry
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import com.roufsyed.onekey.core.domain.model.Tag
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.CredentialHistoryRepository
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.repository.NotesDisplayPrefsRepository
import com.roufsyed.onekey.core.domain.repository.TagRepository
import com.roufsyed.onekey.core.domain.usecase.DeleteCredentialUseCase
import com.roufsyed.onekey.core.domain.usecase.EditPasskeyNamesUseCase
import com.roufsyed.onekey.core.domain.usecase.GetCredentialUseCase
import com.roufsyed.onekey.core.domain.usecase.HardDeleteCredentialUseCase
import com.roufsyed.onekey.core.domain.usecase.InMemoryCredentialRepository
import com.roufsyed.onekey.core.domain.usecase.PasskeyNames
import com.roufsyed.onekey.core.domain.usecase.PasskeyNamesEditOutcome
import com.roufsyed.onekey.core.domain.usecase.RestoreFromRecycleBinUseCase
import com.roufsyed.onekey.core.domain.usecase.SaveCredentialUseCase
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.security.SecureClipboardManager
import com.roufsyed.onekey.core.security.VaultLockedException
import com.roufsyed.onekey.feature.vault.presentation.movepasskey.PasskeyMovedMessageReader
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.CredentialDetailViewModel
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * Editing a passkey's names from the entry view, with the real screen and view model over an
 * entry and a passkey kept in memory: where the edit button is offered, that the names reach the
 * passkey cleaned up, and that the card then shows them. The dialog itself is in
 * PasskeysSectionEditNamesTest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "h2000dp")
class CredentialDetailPasskeyNamesTest {

    private val main = StandardTestDispatcher()
    private val passkeys = FakePasskeyRepository()
    private lateinit var activity: ComposedActivity

    @Before fun setUp() {
        Dispatchers.setMain(main)
        runBlocking { check(passkeys.save(PASSKEY) is AppResult.Success) }
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        Dispatchers.resetMain()
    }

    @Test fun the_names_saved_from_a_passkeys_card_are_cleaned_up_and_shown_on_it() {
        open(ENTRY)
        assertTrue("The card before, with ${texts()}", "GitHub" in texts() && "Octo Cat · octocat" in texts())

        click(EDIT)
        type("Site name", "  Work GitHub ")
        type("Username", "octo\ncat")
        click("Save")

        assertEquals(
            listOf("p1" to PasskeyNames(rpName = "Work GitHub", userName = "octo cat", userDisplayName = "Octo Cat")),
            passkeys.nameUpdates,
        )
        assertFalse("The dialog stays open, with ${texts()}", "Edit passkey names" in texts())
        assertTrue("The card after, with ${texts()}", "Work GitHub" in texts() && "Octo Cat · octo cat" in texts())
        assertFalse("The old names stay, with ${texts()}", "GitHub" in texts() || "Octo Cat · octocat" in texts())
    }

    @Test fun a_passkey_of_an_entry_in_the_recycle_bin_has_no_edit_button() {
        open(ENTRY.copy(deletedAt = 5_000L))

        assertTrue("No card, with ${descriptions()}", DELETE in descriptions())
        assertFalse("$EDIT in the recycle bin", EDIT in descriptions())
    }

    @Test fun the_view_model_saves_the_names_by_the_rule_and_says_how_it_ended() = runTest(main) {
        val viewModel = viewModel(ENTRY)
        val passkey = passkeys.all.single().toSummary()
        val renamed = PasskeyNames(rpName = "Personal GitHub", userName = "octocat", userDisplayName = "Octo Cat")

        assertEquals(
            PasskeyNamesEditOutcome.SAVED,
            viewModel.savePasskeyNames(passkey, PasskeyNames(rpName = " Work GitHub ", userName = "octocat", userDisplayName = "Octo Cat")),
        )
        assertEquals(
            listOf("p1" to PasskeyNames(rpName = "Work GitHub", userName = "octocat", userDisplayName = "Octo Cat")),
            passkeys.nameUpdates,
        )

        // Without an account name or a username: refused before anything is written.
        assertEquals(
            PasskeyNamesEditOutcome.FAILED,
            viewModel.savePasskeyNames(passkey, PasskeyNames(rpName = "Work GitHub", userName = " ", userDisplayName = "")),
        )
        assertEquals(1, passkeys.nameUpdates.size)

        passkeys.failNextUpdateNames = VaultLockedException()
        assertEquals(PasskeyNamesEditOutcome.VAULT_LOCKED, viewModel.savePasskeyNames(passkey, renamed))
        passkeys.failNextUpdateNames = IllegalStateException("disk full")
        assertEquals(PasskeyNamesEditOutcome.FAILED, viewModel.savePasskeyNames(passkey, renamed))
        passkeys.isOwnerActive = { false }
        assertEquals(PasskeyNamesEditOutcome.GONE, viewModel.savePasskeyNames(passkey, renamed))
        assertEquals("Work GitHub", passkeys.all.single().rpName)
    }

    // -- Harness ----------------------------------------------------------------------

    /** Opens [entry] in the entry view, with GitHub's passkey on it. */
    private fun open(entry: Credential) {
        val viewModel = viewModel(entry)
        activity = ComposedActivity(main) {
            CredentialDetailScreen(
                onBack = {},
                onDeleted = { _, _ -> },
                onSavedNew = {},
                onCombine = {},
                onMovePasskey = { _, _ -> },
                passkeyMovedTo = null,
                onPasskeyMovedEnded = {},
                viewModel = viewModel,
            )
        }
        pass(1_000)
    }

    /** The entry view's model for [entry], which holds GitHub's passkey. */
    private fun viewModel(entry: Credential): CredentialDetailViewModel {
        val credentials = InMemoryCredentialRepository(listOf(entry))
        return CredentialDetailViewModel(
            savedStateHandle = SavedStateHandle(mapOf("credentialId" to entry.id)),
            getCredential = GetCredentialUseCase(credentials),
            saveCredential = SaveCredentialUseCase(unused()),
            deleteCredential = DeleteCredentialUseCase(unused()),
            hardDeleteCredential = HardDeleteCredentialUseCase(unused(), unused(), unused()),
            restoreFromBin = RestoreFromRecycleBinUseCase(unused(), unused(), unused()),
            credentialRepository = credentials,
            historyRepository = NoHistory(),
            passkeyRepository = passkeys,
            tagRepository = NoTags(),
            secureClipboard = SecureClipboardManager(RuntimeEnvironment.getApplication()),
            autoLockManager = AutoLockManager(Locked(), Settings()),
            appPrefs = Settings(),
            notesDisplayPrefs = NotesDisplay(),
            passkeyMovedMessageReader = PasskeyMovedMessageReader(unused(), unused(), unused(), unused()),
            editPasskeyNames = EditPasskeyNamesUseCase(passkeys),
        )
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

    /** Replaces what the field labelled [label] holds with [text], as a paste over a selection does. */
    private fun type(label: String, text: String) {
        val field = activity.semantics().lastOrNull { SemanticsActions.SetText in it.config && label in it.texts() }
            ?: throw AssertionError("No field $label on screen, with ${texts()}")
        field.config[SemanticsActions.SetText].action!!(AnnotatedString(text))
        pass(1_000)
    }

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

    /** A vault that stays locked, so the auto-lock has no timer to run. */
    private class Locked : AuthRepository by unused() {
        override fun isUnlocked(): Flow<Boolean> = flowOf(false)
    }

    private class Settings : AppPreferencesRepository by unused() {
        override fun isRecycleBinEnabled(): Flow<Boolean> = flowOf(true)
        override fun getRecycleBinRetention(): Flow<RecycleBinRetention> = flowOf(RecycleBinRetention.DAYS_30)
        override fun isNotesRenderMarkdownEnabled(): Flow<Boolean> = flowOf(true)
    }

    private class NotesDisplay : NotesDisplayPrefsRepository by unused() {
        override fun observeIdsInPlainSourceMode(): Flow<Set<String>> = flowOf(emptySet())
        override fun observeAutoFlippedIds(): Flow<Set<String>> = flowOf(emptySet())
    }

    private class NoHistory : CredentialHistoryRepository by unused() {
        override fun observeHistory(credentialId: String): Flow<List<CredentialHistoryEntry>> = flowOf(emptyList())
    }

    private class NoTags : TagRepository by unused() {
        override fun observeTags(): Flow<List<Tag>> = flowOf(emptyList())
    }

    private companion object {
        val ENTRY = Credential(
            id = "c1",
            title = "Main account",
            username = "octocat",
            password = "correct horse",
            url = "https://github.com",
            notes = "",
            otpParams = null,
            tags = emptyList(),
            customFields = emptyList(),
            createdAt = 1_000L,
            updatedAt = 1_000L,
        )

        val PASSKEY = Passkey(
            id = "p1",
            credentialId = "c1",
            rpId = "github.com",
            rpName = "GitHub",
            userName = "octocat",
            userDisplayName = "Octo Cat",
            userHandle = ByteArray(16) { 7 },
            webauthnCredentialId = ByteArray(32) { 9 },
            privateKeyPkcs8 = ByteArray(16) { 3 },
            prfSecret = null,
            origin = PasskeyOrigin.Browser("https://github.com"),
            createdAt = 1_000L,
            lastUsedAt = null,
            backedUpAt = null,
        )

        const val EDIT = "Edit names of passkey for github.com"
        const val DELETE = "Delete passkey for github.com"
    }
}
