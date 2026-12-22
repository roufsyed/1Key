package com.roufsyed.onekey.feature.importexport.presentation.screen

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import com.roufsyed.onekey.core.domain.usecase.ExportVaultUseCase
import com.roufsyed.onekey.core.domain.usecase.ImportVaultUseCase
import com.roufsyed.onekey.core.domain.usecase.InMemoryCredentialRepository
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.importexport.domain.FailedEntry
import com.roufsyed.onekey.feature.importexport.domain.ParsedImport
import com.roufsyed.onekey.feature.importexport.domain.VaultImporter
import com.roufsyed.onekey.feature.importexport.presentation.viewmodel.ImportExportViewModel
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
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit

/**
 * The "Import complete" page of an import from Settings > Backup & Import, and what its card
 * says about the passkeys: a row for those added, one for those that could not be saved and one
 * for those that the importer could not read, each only when its count is above zero, and the
 * card itself when any of its rows has something to say. A passkey that the vault already holds
 * is neither added nor counted as not saved. TalkBack reads the passkey rows as it reads the row
 * of the imported credentials.
 *
 * The screen, its view model and the import use case are the real ones. The vault's entries and
 * passkeys are kept in memory, and the importer hands over a file that it has read already. The
 * tests go through the import as a user does, from the file to the page, and read the page through
 * its semantics, as TalkBack does. The view model works on real background threads: the tests wait
 * for its results and never for a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ImportCompletePageTest {

    private val main = StandardTestDispatcher()
    private lateinit var activity: ComposedActivity

    @Before fun setUp() {
        Dispatchers.setMain(main)
        shadowOf(RuntimeEnvironment.getApplication().contentResolver)
            .registerInputStreamSupplier(FILE) { ByteArrayInputStream(byteArrayOf(1)) }
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        Dispatchers.resetMain()
    }

    /** As on the device: the logins of the file are in the vault already, their passkeys are not. */
    @Test fun passkeys_added_to_entries_already_in_the_vault_get_their_row() {
        importAll(
            file = listOf(login("a", 1), login("b", 2, 3)),
            vault = listOf(login("a"), login("b")),
        )

        assertEquals(listOf(IMPORTED, "0", SKIPPED, "2", PASSKEYS_ADDED, "3"), card())
    }

    @Test fun passkeys_that_could_not_be_saved_get_their_row() {
        importAll(file = listOf(login("a", 1), login("b", 2, 3)), refused = setOf(3))

        assertEquals(listOf(IMPORTED, "2", PASSKEYS_ADDED, "2", PASSKEYS_NOT_SAVED, "1"), card())
    }

    /** TalkBack reads the label and the count of each passkey row on their own, as those of "Imported", and no icon. */
    @Test fun talkback_reads_the_passkey_rows_as_it_reads_the_imported_row() {
        importAll(file = listOf(login("a", 1), login("b", 2, 3)), refused = setOf(3), unreadablePasskeys = 4)

        assertEquals(
            listOf(
                listOf(IMPORTED), listOf("2"),
                listOf(PASSKEYS_ADDED), listOf("2"),
                listOf(PASSKEYS_NOT_SAVED), listOf("1"),
                listOf(PASSKEYS_NOT_READ), listOf("4"),
            ),
            cardElements(),
        )
    }

    @Test fun passkeys_added_alone_bring_up_the_card() {
        importAll(file = listOf(login("a", 1), login("b", 2, 3)))

        assertEquals(listOf(IMPORTED, "2", PASSKEYS_ADDED, "3"), card())
    }

    @Test fun passkeys_that_could_not_be_saved_alone_bring_up_the_card() {
        importAll(file = listOf(login("a", 1), login("b", 2, 3)), refused = setOf(1, 2, 3))

        assertEquals(listOf(IMPORTED, "2", PASSKEYS_NOT_SAVED, "3"), card())
    }

    @Test fun passkeys_already_in_the_vault_are_neither_added_nor_not_saved() {
        val passkeys = FakePasskeyRepository()
        runBlocking {
            passkeys.save(passkey("a", 1))
            passkeys.save(passkey("b", 2))
        }

        importAll(
            file = listOf(login("a", 1), login("b", 2)),
            vault = listOf(login("a"), login("b")),
            passkeys = passkeys,
            // Every save fails, so a passkey that the import would write shows as not saved.
            refused = setOf(1, 2),
        )

        assertEquals(listOf(IMPORTED, "0", SKIPPED, "2"), card())
    }

    @Test fun an_import_without_passkeys_shows_the_page_as_before() {
        importAll(file = listOf(login("a"), login("b")))

        assertEquals("No card", listOf(IMPORT_COMPLETE, "2", "credentials imported", DONE, "View Vault"), page())
    }

    /**
     * The last row, after the passkeys added and those that could not be saved. The row of the
     * entries that could not be read counts no passkey.
     */
    @Test fun passkeys_that_could_not_be_read_get_their_row() {
        importAll(
            file = listOf(login("a", 1), login("b", 2, 3)),
            unreadableEntries = 1,
            refused = setOf(3),
            unreadablePasskeys = 4,
        )

        assertEquals(
            listOf(
                IMPORTED, "2",
                FAILED_TO_PARSE, "1",
                PASSKEYS_ADDED, "2",
                PASSKEYS_NOT_SAVED, "1",
                PASSKEYS_NOT_READ, "4",
            ),
            card(),
        )
    }

    @Test fun passkeys_that_could_not_be_read_alone_bring_up_the_card() {
        importAll(file = listOf(login("a"), login("b")), unreadablePasskeys = 1)

        assertEquals(listOf(IMPORTED, "2", PASSKEYS_NOT_READ, "1"), card())
    }

    // ── what the user does ───────────────────────────────────────────────────

    /**
     * Shows the Backup & Import screen over a vault that holds [vault] and the passkeys in
     * [passkeys], picks a file that holds [file], [unreadableEntries] entries and
     * [unreadablePasskeys] passkeys that the importer could not read, imports all of it, and
     * waits for the "Import complete" page. Each save of a passkey whose WebAuthn id is in
     * [refused] fails.
     */
    private fun importAll(
        file: List<Credential>,
        vault: List<Credential> = emptyList(),
        passkeys: FakePasskeyRepository = FakePasskeyRepository(),
        refused: Set<Int> = emptySet(),
        unreadableEntries: Int = 0,
        unreadablePasskeys: Int = 0,
    ) {
        val failed = List(unreadableEntries) { FailedEntry(rowIndex = file.size + 1 + it, reason = "Missing title") }
        val importer = object : VaultImporter by unused() {
            override suspend fun isEncrypted(path: String): Boolean = false
            override suspend fun parse(path: String): AppResult<ParsedImport> =
                AppResult.Success(ParsedImport(file, failed, unreadablePasskeys))
        }
        val vaultPasskeys = object : PasskeyRepository by passkeys {
            override suspend fun save(passkey: Passkey): AppResult<Passkey> =
                if (passkey.webauthnCredentialId.single().toInt() in refused) {
                    AppResult.Error(IllegalStateException("This passkey cannot be saved"))
                } else {
                    passkeys.save(passkey)
                }
        }
        val credentials = InMemoryCredentialRepository(vault)
        // The import never asks whether the vault is open. A locked one keeps AutoLockManager's
        // timers off, which would read the settings that these tests leave unused(). The view
        // model reads whether the Secret Key is on, for the note under "Encrypt export": here it
        // is off.
        val lockedVault = object : AuthRepository by unused() {
            override fun isUnlocked(): Flow<Boolean> = flowOf(false)
            override fun observeIsSecretKeyEnabled(): Flow<Boolean> = flowOf(false)
            override suspend fun isSecretKeyEnabled(): Boolean = false
        }
        val settings = object : AppPreferencesRepository by unused() {
            override fun isSyncEnabled(): Flow<Boolean> = flowOf(false)
        }
        val viewModel = ImportExportViewModel(
            exportVault = ExportVaultUseCase(credentials, unused(), VaultVersionTracker(unused()), lockedVault, vaultPasskeys),
            importVault = ImportVaultUseCase(credentials, importer, vaultPasskeys),
            autoLockManager = AutoLockManager(lockedVault, settings, AppProcess().lifecycle),
            authRepository = lockedVault,
            appPreferencesRepository = settings,
        )
        activity = ComposedActivity(main) { BackupScreen(onBack = {}, viewModel = viewModel) }

        // What the file picker hands to the screen.
        viewModel.import(FILE, activity.activity)
        val confirm = if (file.size == 1) "Import 1 Credential" else "Import ${file.size} Credentials"
        awaitText(confirm)
        click(confirm)
        awaitText(IMPORT_COMPLETE)
    }

    // ── what is on screen ────────────────────────────────────────────────────

    /** What the "Import complete" page shows, from its title down to its buttons. */
    private fun page(): List<String> {
        val texts = texts()
        val start = texts.indexOf(IMPORT_COMPLETE)
        if (start < 0) throw AssertionError("No $IMPORT_COMPLETE, with $texts")
        return texts.drop(start)
    }

    /** The rows of the card under the count, each as its label and its count, or nothing without a card. */
    private fun card(): List<String> {
        val page = page()
        val start = page.indexOf(IMPORTED)
        if (start < 0) return emptyList()
        return page.subList(start, page.indexOf(DONE))
    }

    /**
     * The card as TalkBack goes through it: what each of its elements says, its content
     * description first. A row that a tap opens is one element, with its label and its count.
     */
    private fun cardElements(): List<List<String>> {
        val elements = activity.semantics()
            .map { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + it.texts() }
            .filter { it.isNotEmpty() }
        val title = elements.indexOfFirst { IMPORT_COMPLETE in it }
        if (title < 0) throw AssertionError("No $IMPORT_COMPLETE, with $elements")
        val page = elements.drop(title)
        val start = page.indexOfFirst { IMPORTED in it }
        val end = page.indexOfFirst { DONE in it }
        if (start < 0 || end < start) throw AssertionError("No card, with $page")
        return page.subList(start, end)
    }

    /** Lets [millis] pass. */
    private fun pass(millis: Long) = repeat((millis / FRAME_MILLIS).toInt()) {
        activity.pass(FRAME_MILLIS)
        // The window of a new dialog comes up on the main looper.
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Waits until [text] is on screen, then lets the animations end. Half a minute of real time is a deadlock guard only. */
    private fun awaitText(text: String) {
        val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (text !in texts()) {
            if (System.nanoTime() > giveUp) throw AssertionError("Timed out waiting for $text, with ${texts()}")
            Thread.sleep(1)
            pass(FRAME_MILLIS)
        }
        pass(2_000)
    }

    private fun texts(): List<String> = activity.semantics().flatMap { it.texts() }

    private fun SemanticsNode.texts(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun click(text: String) {
        val button = activity.semantics().lastOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
            ?: throw AssertionError("No $text on screen, with ${texts()}")
        button.config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    /** Stands in for ProcessLifecycleOwner: the app is in the foreground. */
    private class AppProcess : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.STARTED }
        override val lifecycle: Lifecycle get() = registry
    }

    private companion object {
        val FILE: Uri = Uri.parse("content://files.test/backup.json")

        const val IMPORT_COMPLETE = "Import complete"
        const val DONE = "Done"
        const val IMPORTED = "Imported"
        const val SKIPPED = "Skipped (already in vault)"
        const val FAILED_TO_PARSE = "Failed to parse"
        const val PASSKEYS_ADDED = "Passkeys added"
        const val PASSKEYS_NOT_SAVED = "Passkeys that couldn't be saved"
        const val PASSKEYS_NOT_READ = "Passkeys that couldn't be read"

        /** A login whose passkeys have the WebAuthn ids [webauthnIds]. */
        fun login(id: String, vararg webauthnIds: Int) = Credential(
            id = id, title = id, username = "ann", password = "pw", url = "https://example.com", notes = "",
            otpParams = null, tags = emptyList(), customFields = emptyList(), createdAt = 1L, updatedAt = 1L,
            passkeys = webauthnIds.map { passkey(id, it) },
        )

        fun passkey(loginId: String, webauthnId: Int) = Passkey(
            id = "", credentialId = loginId, rpId = "example.com", rpName = "Example",
            userName = "ann", userDisplayName = "Ann", userHandle = byteArrayOf(1),
            webauthnCredentialId = byteArrayOf(webauthnId.toByte()), privateKeyPkcs8 = byteArrayOf(2), prfSecret = null,
            origin = PasskeyOrigin.Browser("https://example.com"), createdAt = 1L, lastUsedAt = null, backedUpAt = 1L,
        )
    }
}
