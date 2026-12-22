package com.roufsyed.onekey.feature.importexport.presentation.screen

import android.app.Application
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.usecase.ExportVaultUseCase
import com.roufsyed.onekey.core.domain.usecase.ImportVaultUseCase
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.importexport.presentation.viewmodel.ImportExportViewModel
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.CompletableDeferred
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
import org.robolectric.annotation.Config

/**
 * The note under "Encrypt export" on the Backup & Import screen, which says what a restore of an
 * encrypted export asks for: the master password, and while the Secret Key is on, the Secret Key
 * too, with where to find it.
 *
 * The screen and its view model are the real ones. The auth repository is a double that keeps
 * apart the two ways it reports the setting: [AuthRepository.observeIsSecretKeyEnabled] reports a
 * change as soon as it is saved, also one whose save failed and that the guard then undoes, while
 * [AuthRepository.isSecretKeyEnabled] waits for the auth lock, which a Secret Key change holds to
 * its end, and so reports what the change left. The tests read the screen through its semantics,
 * as TalkBack does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EncryptedExportNoteTest {

    private val main = StandardTestDispatcher()
    private lateinit var activity: ComposedActivity

    /** What the auth store holds now. */
    private val stored = MutableStateFlow(false)

    /** What the last finished change left. */
    private var finished = false

    /** Free, unless a test holds it as a running Secret Key change does. */
    private var authLock = CompletableDeferred(Unit)

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        Dispatchers.resetMain()
    }

    @Test fun while_the_secret_key_is_on_the_note_names_it_and_where_to_find_it() {
        stored.value = true
        finished = true
        show()

        assertEquals(listOf(NOTE_WITH_SECRET_KEY), notes())
    }

    @Test fun while_the_secret_key_is_off_the_note_names_only_the_master_password() {
        show()

        assertEquals(listOf(NOTE_WITHOUT_SECRET_KEY), notes())
    }

    /**
     * How the Backup screen can open while a change runs: a change started on the Secret Key
     * screen asks for the auth lock as it starts, and runs to its end after that screen has gone.
     * The lock is granted first come, first served, so the note's first read, made as the screen
     * opens, waits for the change, and the note then shows what the change left.
     */
    @Test fun a_secret_key_change_still_running_as_the_screen_opens_shows_in_the_note_once_it_has_finished() {
        authLock = CompletableDeferred()
        show()
        assertEquals("The change still runs", listOf(NOTE_WITHOUT_SECRET_KEY), notes())

        stored.value = true
        activity.pass(1_000)
        assertEquals("Saved, the change still runs", listOf(NOTE_WITHOUT_SECRET_KEY), notes())

        finished = true
        authLock.complete(Unit)
        activity.pass(1_000)
        assertEquals("The change has finished", listOf(NOTE_WITH_SECRET_KEY), notes())
    }

    /**
     * After its first read, the note reads the setting again after each change that the flow
     * reports, so a change that takes the auth lock only after the note has shown changes the
     * note once it has finished, in both directions.
     */
    @Test fun a_secret_key_turned_on_or_off_while_the_screen_is_open_changes_the_note_once_the_change_has_finished() {
        show()

        for (on in listOf(true, false)) {
            authLock = CompletableDeferred()
            stored.value = on
            activity.pass(1_000)
            assertEquals("Turned on: $on, the change still runs", listOf(note(on = !on)), notes())

            finished = on
            authLock.complete(Unit)
            activity.pass(1_000)
            assertEquals("Turned on: $on, the change has finished", listOf(note(on)), notes())
        }
    }

    @Test fun a_secret_key_whose_save_failed_never_shows_in_the_note() {
        show()
        authLock = CompletableDeferred()

        stored.value = true
        activity.pass(1_000)
        assertEquals("Saved in memory only", listOf(NOTE_WITHOUT_SECRET_KEY), notes())

        // The guard puts the old setting back, and the change gives the auth lock back.
        stored.value = false
        authLock.complete(Unit)
        activity.pass(1_000)
        assertEquals("Undone", listOf(NOTE_WITHOUT_SECRET_KEY), notes())
    }

    /** Shows the Backup & Import screen, with encryption on, as it opens. */
    private fun show() {
        // A locked vault keeps AutoLockManager's timers off, which would read the settings that
        // these tests leave unused(). The note does not depend on whether the vault is locked.
        val vault = object : AuthRepository by unused() {
            override fun isUnlocked(): Flow<Boolean> = flowOf(false)
            override fun observeIsSecretKeyEnabled(): Flow<Boolean> = stored
            override suspend fun isSecretKeyEnabled(): Boolean {
                authLock.await()
                return finished
            }
        }
        val settings = object : AppPreferencesRepository by unused() {
            override fun isSyncEnabled(): Flow<Boolean> = flowOf(false)
        }
        val viewModel = ImportExportViewModel(
            exportVault = ExportVaultUseCase(unused(), unused(), VaultVersionTracker(unused()), vault, unused()),
            importVault = ImportVaultUseCase(unused(), unused(), unused()),
            autoLockManager = AutoLockManager(vault, settings),
            authRepository = vault,
            appPreferencesRepository = settings,
        )
        activity = ComposedActivity(main) { BackupScreen(onBack = {}, viewModel = viewModel) }
    }

    /** Every note on screen about what a restore asks for. */
    private fun notes(): List<String> = activity.semantics()
        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
        .map { it.text }
        .filter { it.startsWith("Encrypted with AES-256-GCM.") }

    private fun note(on: Boolean) = if (on) NOTE_WITH_SECRET_KEY else NOTE_WITHOUT_SECRET_KEY

    private companion object {
        /** The owner's approved text, verbatim (plan section 10, EX1, 2026-12-22). */
        const val NOTE_WITH_SECRET_KEY =
            "Encrypted with AES-256-GCM. You'll need your master password and your Secret Key (it's on your Emergency Kit) to restore from this backup."

        /** The note as it was before EX1, unchanged while the Secret Key is off. */
        const val NOTE_WITHOUT_SECRET_KEY =
            "Encrypted with AES-256-GCM. You'll need your master password to restore from this backup."
    }
}
