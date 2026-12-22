package com.roufsyed.onekey.core.presentation.navigation

import android.app.Application
import android.net.Uri
import android.os.Bundle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [showLockScreenWhenLocked] and [showSignUpWhenNoVault], the redirect's two parts, on a real
 * NavController, without a composition, and the ways in which a late tap or late work could take
 * the Lock screen away or open the Secret Key scanner over it, or bring up a Lock screen that nothing
 * can unlock (see [openSecretKeyScanner]). Without a vault, after "Delete vault", the sign-up takes
 * the place of every other screen, the Lock screen too. What the redirect
 * resumes with waits until [runCurrent], as it waits for the main thread in the app, so each test
 * decides what has happened by the time the redirect looks. LockScreenRedirectCompositionTest covers
 * the composable around it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LockScreenRedirectTest {

    private val vaultOpen = MutableStateFlow(true)

    /** Whether a vault exists. "Delete vault" clears the one there is, and a set-up makes one. */
    private val vaultExists = MutableStateFlow(true)

    /** "Pick up where you left off". */
    private var keepBackStack: suspend () -> Boolean = { false }

    /** The state of each sign-up, by its onboarding entry's id. In the app the entry's view model holds it. */
    private val signUps = mutableMapOf<String, MutableStateFlow<AuthUiState>>()

    // ── locks ────────────────────────────────────────────────────────────────

    @Test fun a_lock_shows_the_Lock_screen_and_drops_the_screens() = runTest {
        val nav = controller(VAULT, SETTINGS, SECURITY).also { redirect(it) }
        assertEquals("While open", listOf(VAULT, SETTINGS, SECURITY), nav.routes())

        vaultOpen.value = false
        runCurrent()

        assertEquals(listOf(LOCK), nav.routes())
    }

    @Test fun a_lock_keeps_the_screens_with_pick_up_where_you_left_off() = runTest {
        keepBackStack = { true }
        val nav = controller(VAULT, SETTINGS, SECURITY).also { redirect(it) }

        vaultOpen.value = false
        runCurrent()

        assertEquals(listOf(VAULT, SETTINGS, SECURITY, LOCK), nav.routes())
    }

    @Test fun a_lock_leaves_the_Lock_screen_and_onboarding_as_they_are() = runTest {
        for (screen in listOf(LOCK, ONBOARDING)) {
            vaultOpen.value = true
            val nav = controller(screen).also { redirect(it) }
            val entry = nav.currentBackStackEntry!!.id

            vaultOpen.value = false
            runCurrent()

            assertEquals(listOf(screen), nav.routes())
            assertEquals("The same $screen", entry, nav.currentBackStackEntry!!.id)
        }
    }

    // ── screens that come up while the vault is locked ───────────────────────

    @Test fun a_restored_back_stack_is_covered_when_the_vault_is_locked() = runTest {
        val saved = controller(VAULT, SETTINGS).saveState()
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = false
            // A new process starts at the Lock screen, but the restored back stack wins.
            val nav = controller(LOCK, restored = saved)
            assertEquals("Restored", listOf(VAULT, SETTINGS), nav.routes())

            redirect(nav)

            assertEquals(if (keep) listOf(VAULT, SETTINGS, LOCK) else listOf(LOCK), nav.routes())
        }
    }

    @Test fun a_restored_back_stack_stays_when_the_vault_is_open() = runTest {
        val nav = controller(LOCK, restored = controller(VAULT, SETTINGS).saveState())

        redirect(nav)

        assertEquals(listOf(VAULT, SETTINGS), nav.routes())
    }

    @Test fun the_end_of_onboarding_goes_to_the_Lock_screen_when_the_new_vault_is_locked() = runTest {
        vaultOpen.value = false
        val nav = controller(ONBOARDING).also { redirect(it) }

        nav.navigate(VAULT) { popUpTo(ONBOARDING) { inclusive = true } }
        runCurrent()

        assertEquals(listOf(LOCK), nav.routes())
    }

    @Test fun a_screen_that_a_pop_uncovers_right_after_the_lock_is_covered() = runTest {
        keepBackStack = { true }
        val nav = controller(VAULT, SETTINGS, SECURITY).also { redirect(it) }

        vaultOpen.value = false
        nav.popBackStack()
        runCurrent()

        assertEquals(listOf(VAULT, SETTINGS, LOCK), nav.routes())
    }

    @Test fun the_scanner_stays_over_onboarding_and_goes_under_the_Lock_screen_over_Backup() = runTest {
        vaultOpen.value = false
        val signUp = controller(ONBOARDING).also { redirect(it) }
        signUp.navigate(SCANNER)
        runCurrent()
        assertEquals("From onboarding", listOf(ONBOARDING, SCANNER), signUp.routes())

        vaultOpen.value = true
        val import = controller(VAULT, BACKUP).also { redirect(it) }
        import.navigate(SCANNER)
        runCurrent()
        assertEquals("From Backup, open", listOf(VAULT, BACKUP, SCANNER), import.routes())

        vaultOpen.value = false
        runCurrent()
        assertEquals("From Backup, locked", listOf(LOCK), import.routes())
    }

    // ── a sign-up ────────────────────────────────────────────────────────────

    @Test fun a_lock_leaves_a_sign_up_alone_that_is_not_finished() = runTest {
        for (state in UNFINISHED) for (scannerOnTop in listOf(false, true)) {
            vaultOpen.value = false
            val nav = controller(ONBOARDING).also { redirect(it) }
            nav.signUp().value = state
            if (scannerOnTop) nav.navigate(SCANNER)
            runCurrent()
            val entries = nav.entries()

            // A restore opens its new vault before it is done, and it can still fail after that.
            vaultOpen.value = true
            runCurrent()
            vaultOpen.value = false
            runCurrent()

            assertEquals("$state, scanner on top: $scannerOnTop", entries, nav.entries())
        }
    }

    @Test fun every_lock_covers_a_finished_sign_up_and_the_unlock_returns_to_it() = runTest {
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = true
            val nav = controller(ONBOARDING).also { redirect(it) }
            nav.signUp().value = AuthUiState.SetupComplete
            runCurrent()
            val signUp = nav.entries()
            assertEquals("While open", listOf(ONBOARDING), nav.routes())

            repeat(2) {
                vaultOpen.value = false
                runCurrent()
                assertEquals("Locked, kept: $keep", listOf(ONBOARDING, LOCK), nav.routes())

                vaultOpen.value = true
                nav.leaveLockScreen(keepBackStack = keep)
                runCurrent()
                assertEquals("The same sign-up, kept: $keep", signUp, nav.entries())
            }
        }
    }

    /** Auto-lock locks a vault that opens in the background at once, before its sign-up is done. */
    @Test fun a_sign_up_that_finishes_after_its_vault_locked_is_covered() = runTest {
        for (keep in listOf(false, true)) for (lockNoticedFirst in listOf(true, false)) {
            keepBackStack = { keep }
            vaultOpen.value = false
            val nav = controller(ONBOARDING).also { redirect(it) }
            nav.signUp().value = AuthUiState.Loading
            runCurrent()

            vaultOpen.value = true
            vaultOpen.value = false
            if (lockNoticedFirst) runCurrent()
            assertEquals("Not finished", listOf(ONBOARDING), nav.routes())
            nav.signUp().value = AuthUiState.SetupComplete
            runCurrent()

            assertEquals("Kept: $keep, lock first: $lockNoticedFirst", listOf(ONBOARDING, LOCK), nav.routes())
        }
    }

    /** The view model of a restored sign-up is a new one, which reads whether it was finished. */
    @Test fun a_restored_sign_up_is_covered_once_it_turns_out_to_be_finished() = runTest {
        val saved = controller(ONBOARDING).saveState()
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = false
            signUps.clear()
            val nav = controller(LOCK, restored = saved).also { redirect(it) }
            assertEquals("Not known yet", listOf(ONBOARDING), nav.routes())

            nav.signUp().value = AuthUiState.SetupComplete
            runCurrent()

            assertEquals("Kept: $keep", listOf(ONBOARDING, LOCK), nav.routes())
        }
    }

    /** Two quick taps in the dialog that asks for the Secret Key can start a restore and open the scanner. */
    @Test fun a_lock_closes_the_scanner_over_a_finished_sign_up() = runTest {
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = true
            val nav = controller(ONBOARDING, SCANNER).also { redirect(it) }
            nav.previousBackStackEntry!!.signUp().value = AuthUiState.SetupComplete
            runCurrent()
            assertEquals("While open", listOf(ONBOARDING, SCANNER), nav.routes())

            vaultOpen.value = false
            runCurrent()

            assertEquals("Kept: $keep", listOf(ONBOARDING, LOCK), nav.routes())
        }
    }

    @Test fun a_sign_up_that_was_left_while_the_setting_is_read_is_gone() = runTest {
        for (keep in listOf(false, true)) {
            val setting = CompletableDeferred<Boolean>()
            keepBackStack = { setting.await() }
            vaultOpen.value = true
            val nav = controller(ONBOARDING).also { redirect(it) }
            nav.signUp().value = AuthUiState.SetupComplete
            vaultOpen.value = false
            runCurrent()
            assertEquals("Not known yet", listOf(ONBOARDING), nav.routes())

            // The setting's answer is first in line, before the new screen is noticed.
            setting.complete(keep)
            nav.navigate(VAULT) { popUpTo(ONBOARDING) { inclusive = true } }
            runCurrent()

            assertEquals(if (keep) listOf(VAULT, LOCK) else listOf(LOCK), nav.routes())
        }
    }

    /**
     * The sign-up that made the vault is finished. The one that "Delete vault" brings is a new one,
     * which a lock leaves alone until it is finished too.
     */
    @Test fun the_sign_up_after_Delete_vault_is_not_taken_for_the_finished_one() = runTest {
        val nav = controller(ONBOARDING).also { redirect(it) }
        nav.signUp().value = AuthUiState.SetupComplete
        nav.navigate(VAULT) { popUpTo(ONBOARDING) { inclusive = true } }
        runCurrent()

        // "Delete vault": its lock, then the end of the vault.
        vaultOpen.value = false
        vaultExists.value = false
        runCurrent()
        assertEquals("After Delete vault", listOf(ONBOARDING), nav.routes())

        // The new sign-up makes a vault, which locks before the sign-up is done.
        nav.signUp().value = AuthUiState.Loading
        vaultExists.value = true
        vaultOpen.value = true
        runCurrent()
        vaultOpen.value = false
        runCurrent()

        assertEquals(listOf(ONBOARDING), nav.routes())
    }

    // ── no vault ─────────────────────────────────────────────────────────────

    /** "Delete vault" locks the vault first, and clears the auth store once it has deleted the entries. */
    @Test fun after_Delete_vault_the_Lock_screen_gives_way_to_a_new_sign_up() = runTest {
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = true
            vaultExists.value = true
            val nav = controller(VAULT, SETTINGS).also { redirect(it) }

            vaultOpen.value = false
            runCurrent()
            val locked = if (keep) listOf(VAULT, SETTINGS, LOCK) else listOf(LOCK)
            assertEquals("While it deletes, kept: $keep", locked, nav.routes())

            vaultExists.value = false
            runCurrent()

            assertEquals("Kept: $keep", listOf(ONBOARDING), nav.routes())
        }
    }

    /** A small vault: the delete can be done before the setting has been read. */
    @Test fun a_vault_that_is_gone_before_the_setting_is_read_gets_no_Lock_screen() = runTest {
        for (keep in listOf(false, true)) {
            val setting = CompletableDeferred<Boolean>()
            keepBackStack = { setting.await() }
            vaultOpen.value = true
            vaultExists.value = true
            val nav = controller(VAULT, SETTINGS).also { redirect(it) }
            val tops = nav.tops()
            vaultOpen.value = false
            runCurrent()
            assertEquals("Not known yet", listOf(VAULT, SETTINGS), nav.routes())

            vaultExists.value = false
            setting.complete(keep)
            runCurrent()

            assertEquals("Kept: $keep", listOf(ONBOARDING), nav.routes())
            assertEquals("Kept: $keep, the screens that came on top", listOf(SETTINGS, ONBOARDING), tops)
        }
    }

    /** Android closed 1Key after its vault was deleted, before 1Key showed the sign-up. */
    @Test fun a_back_stack_restored_without_a_vault_goes_to_the_sign_up_and_no_Lock_screen_comes() = runTest {
        val saved = listOf(
            controller(LOCK).saveState(),
            controller(VAULT, SETTINGS).saveState(),
            controller(VAULT, SETTINGS, LOCK).saveState(),
            controller(VAULT, BACKUP, SCANNER).saveState(),
        )
        for (state in saved) for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = false
            vaultExists.value = false
            // With no vault the app starts at the sign-up, but the restored back stack wins.
            val nav = controller(ONBOARDING, restored = state)
            val restored = nav.routes()
            val tops = nav.tops()

            redirect(nav)

            val what = "$restored, kept: $keep"
            assertEquals(what, listOf(ONBOARDING), nav.routes())
            assertEquals("$what, the screens that came on top", listOf(restored.last(), ONBOARDING), tops)
        }
    }

    /**
     * The Lock screen's part alone, as it can be when it decides before the sign-up's part has
     * replaced the screens: a locked vault that does not exist gets no Lock screen from it.
     */
    @Test fun the_Lock_part_alone_brings_up_no_Lock_screen_without_a_vault() = runTest {
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = false
            vaultExists.value = false
            val nav = controller(VAULT, SETTINGS)
            backgroundScope.launch { lockPartOn(nav) }
            runCurrent()
            assertEquals("No vault, kept: $keep", listOf(VAULT, SETTINGS), nav.routes())

            // Once a vault exists, its lock is covered as always.
            vaultExists.value = true
            runCurrent()
            val locked = if (keep) listOf(VAULT, SETTINGS, LOCK) else listOf(LOCK)
            assertEquals("A vault, kept: $keep", locked, nav.routes())
        }
    }

    @Test fun the_Lock_part_alone_brings_up_no_Lock_screen_for_a_vault_gone_while_the_setting_is_read() = runTest {
        for (keep in listOf(false, true)) {
            val setting = CompletableDeferred<Boolean>()
            keepBackStack = { setting.await() }
            vaultOpen.value = true
            vaultExists.value = true
            val nav = controller(VAULT, SETTINGS)
            backgroundScope.launch { lockPartOn(nav) }
            runCurrent()
            vaultOpen.value = false
            runCurrent()

            vaultExists.value = false
            setting.complete(keep)
            runCurrent()

            assertEquals("Kept: $keep", listOf(VAULT, SETTINGS), nav.routes())
        }
    }

    @Test fun without_a_vault_the_sign_up_stays_with_its_scanner_whatever_it_shows() = runTest {
        for (state in UNFINISHED) for (scannerOnTop in listOf(false, true)) {
            vaultOpen.value = false
            vaultExists.value = false
            val nav = controller(ONBOARDING).also { redirect(it) }
            val signUp = nav.currentBackStackEntry!!
            nav.signUp().value = state
            // Two quick taps on Scan, as a restore's dialog that asks for the Secret Key can take them.
            if (scannerOnTop) repeat(2) { nav.openSecretKeyScanner(signUp) }
            runCurrent()

            val what = "$state, scanner on top: $scannerOnTop"
            assertEquals(what, if (scannerOnTop) listOf(ONBOARDING, SCANNER) else listOf(ONBOARDING), nav.routes())
            assertSame("$what, the same sign-up", signUp, nav.getBackStackEntry(ONBOARDING))
        }
    }

    /** The set-up saves the vault before the sign-up's last pages, the kit page and "Your vault is ready". */
    @Test fun the_sign_up_that_makes_the_vault_stays_through_its_last_pages() = runTest {
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = false
            vaultExists.value = false
            val nav = controller(ONBOARDING).also { redirect(it) }
            val signUp = nav.entries()
            nav.signUp().value = AuthUiState.Loading
            runCurrent()

            // The set-up saves the vault and opens it, and the sign-up goes on to its last pages.
            vaultExists.value = true
            vaultOpen.value = true
            runCurrent()
            nav.signUp().value = AuthUiState.SetupComplete
            runCurrent()
            assertEquals("The last pages, kept: $keep", signUp, nav.entries())

            // From here on there is a vault: a lock covers the sign-up, and the unlock returns to it.
            vaultOpen.value = false
            runCurrent()
            assertEquals("Locked, kept: $keep", listOf(ONBOARDING, LOCK), nav.routes())
            vaultOpen.value = true
            nav.leaveLockScreen(keepBackStack = keep)
            runCurrent()
            assertEquals("The same sign-up, kept: $keep", signUp, nav.entries())

            // "Open Vault".
            nav.navigate(VAULT) { popUpTo(ONBOARDING) { inclusive = true } }
            runCurrent()
            assertEquals("Kept: $keep", listOf(VAULT), nav.routes())
        }
    }

    /**
     * Without a vault, a screen that comes up after the sign-up gives way to a new sign-up again. An
     * unlock on the Lock screen that the delete's lock brought up can end after the sign-up has taken
     * its place: the vault was open again for a moment, and the unlock's hand-over opens the Vault screen.
     */
    @Test fun a_screen_that_comes_up_over_the_sign_up_without_a_vault_gives_way_to_it_again() = runTest {
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = false
            vaultExists.value = false
            val nav = controller(ONBOARDING).also { redirect(it) }
            val first = nav.currentBackStackEntry
            val tops = nav.tops()

            nav.leaveLockScreen(keepBackStack = keep)
            runCurrent()
            assertEquals("After the hand-over, kept: $keep", listOf(ONBOARDING), nav.routes())
            val second = nav.currentBackStackEntry
            assertNotSame("A new sign-up, kept: $keep", first, second)

            nav.navigate(VAULT)
            runCurrent()

            assertEquals("Kept: $keep", listOf(ONBOARDING), nav.routes())
            assertNotSame("Another new sign-up, kept: $keep", second, nav.currentBackStackEntry)
            val expected = listOf(ONBOARDING, VAULT, ONBOARDING, VAULT, ONBOARDING)
            assertEquals("Kept: $keep, the screens that came on top", expected, tops)
        }
    }

    // ── unlocks ──────────────────────────────────────────────────────────────

    @Test fun an_unlock_returns_to_the_last_screen_or_starts_at_the_Vault_screen() = runTest {
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = true
            val nav = controller(VAULT, SETTINGS).also { redirect(it) }
            vaultOpen.value = false
            runCurrent()

            vaultOpen.value = true
            nav.leaveLockScreen(keepBackStack = keep)
            runCurrent()

            assertEquals(if (keep) listOf(VAULT, SETTINGS) else listOf(VAULT), nav.routes())
        }
    }

    @Test fun an_unlock_starts_at_the_Vault_screen_when_the_app_started_at_the_Lock_screen() = runTest {
        for (keep in listOf(false, true)) {
            vaultOpen.value = false
            val nav = controller(LOCK).also { redirect(it) }

            vaultOpen.value = true
            nav.leaveLockScreen(keepBackStack = keep)
            runCurrent()

            assertEquals("Kept: $keep", listOf(VAULT), nav.routes())
        }
    }

    @Test fun an_unlock_is_never_sent_back_whichever_change_is_noticed_first() = runTest {
        for (vaultFirst in listOf(true, false)) {
            vaultOpen.value = false
            val nav = controller(LOCK).also { redirect(it) }

            vaultOpen.value = true
            if (vaultFirst) runCurrent()
            nav.leaveLockScreen(keepBackStack = false)
            runCurrent()

            assertEquals("Vault noticed first: $vaultFirst", listOf(VAULT), nav.routes())
        }
    }

    @Test fun an_unlock_that_a_lock_overtook_ends_on_the_Lock_screen() = runTest {
        vaultOpen.value = false
        val nav = controller(LOCK).also { redirect(it) }

        // Open for less time than it takes to notice, then the unlock screen hands over.
        vaultOpen.value = true
        vaultOpen.value = false
        nav.leaveLockScreen(keepBackStack = false)
        runCurrent()

        assertEquals(listOf(LOCK), nav.routes())
    }

    @Test fun a_vault_that_is_open_again_is_not_taken_for_locked() = runTest {
        val nav = controller(VAULT, SETTINGS).also { redirect(it) }

        vaultOpen.value = false
        vaultOpen.value = true
        runCurrent()

        assertEquals(listOf(VAULT, SETTINGS), nav.routes())
    }

    // ── while the setting is read ────────────────────────────────────────────

    @Test fun the_screens_are_kept_or_dropped_only_once_the_setting_is_known() = runTest {
        val setting = CompletableDeferred<Boolean>()
        keepBackStack = { setting.await() }
        val nav = controller(VAULT, SETTINGS).also { redirect(it) }

        vaultOpen.value = false
        runCurrent()
        assertEquals("Not known yet", listOf(VAULT, SETTINGS), nav.routes())

        setting.complete(true)
        runCurrent()
        assertEquals(listOf(VAULT, SETTINGS, LOCK), nav.routes())
    }

    @Test fun a_vault_opened_while_the_setting_is_read_is_left_alone_until_the_next_lock() = runTest {
        val setting = CompletableDeferred<Boolean>()
        keepBackStack = { setting.await() }
        val nav = controller(VAULT, SETTINGS).also { redirect(it) }
        vaultOpen.value = false
        runCurrent()

        vaultOpen.value = true
        setting.complete(false)
        runCurrent()
        assertEquals("Open again", listOf(VAULT, SETTINGS), nav.routes())

        vaultOpen.value = false
        runCurrent()
        assertEquals("Next lock", listOf(LOCK), nav.routes())
    }

    /**
     * "Delete vault" locks the vault first, and the sign-up replaces the screens once the vault is
     * gone. Here the setting's answer is first in line, before the end of the vault is noticed.
     */
    @Test fun onboarding_that_comes_up_while_the_setting_is_read_stays() = runTest {
        val setting = CompletableDeferred<Boolean>()
        keepBackStack = { setting.await() }
        val nav = controller(VAULT, SETTINGS).also { redirect(it) }
        val tops = nav.tops()
        vaultOpen.value = false
        runCurrent()

        setting.complete(false)
        vaultExists.value = false
        runCurrent()

        assertEquals(listOf(ONBOARDING), nav.routes())
        assertEquals("The screens that came on top", listOf(SETTINGS, ONBOARDING), tops)
    }

    // ── one Lock screen, and it stays ────────────────────────────────────────

    @Test fun a_screen_that_comes_up_over_the_Lock_screen_goes_again() = runTest {
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = true
            val nav = controller(VAULT, SETTINGS).also { redirect(it) }
            vaultOpen.value = false
            runCurrent()
            val locked = nav.routes()
            val lockEntry = nav.currentBackStackEntry!!.id

            nav.navigate(EMERGENCY_KIT)
            runCurrent()

            assertEquals("Kept: $keep", locked, nav.routes())
            assertEquals("The same Lock screen", lockEntry, nav.currentBackStackEntry!!.id)
        }
    }

    @Test fun work_that_ends_under_the_Lock_screen_leaves_it_up_and_its_own_screen_goes_after_the_unlock() = runTest {
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = true
            val nav = controller(VAULT, SETTINGS, SETUP_PIN).also { redirect(it) }
            val pinScreen = nav.currentBackStackEntry!!
            val whenSaved = { nav.popIfOnTop(pinScreen) }
            assertTrue("Before the lock", nav.isOnTop(pinScreen))
            vaultOpen.value = false
            runCurrent()

            whenSaved()
            runCurrent()

            assertFalse("Under the Lock screen", nav.isOnTop(pinScreen))
            assertEquals(if (keep) listOf(VAULT, SETTINGS, SETUP_PIN, LOCK) else listOf(LOCK), nav.routes())
            if (!keep) continue

            vaultOpen.value = true
            nav.leaveLockScreen(keepBackStack = true)
            whenSaved()
            runCurrent()

            assertEquals("After the unlock", listOf(VAULT, SETTINGS), nav.routes())
        }
    }

    @Test fun a_second_tap_on_Back_leaves_the_screen_below_alone() {
        val nav = controller(VAULT, SETTINGS, SECURITY)
        val security = nav.currentBackStackEntry!!

        // The first one closes the screen, which still takes taps while it fades out.
        repeat(2) { nav.popIfOnTop(security) }

        assertEquals(listOf(VAULT, SETTINGS), nav.routes())
    }

    // ── the bottom bar, which takes taps until it has slid out ───────────────

    @Test fun a_tab_tapped_right_after_a_lock_does_not_save_the_Lock_screen_with_the_tab_it_leaves() = runTest {
        keepBackStack = { true }
        val nav = controller(VAULT).also { redirect(it) }
        nav.navigateToTab(SETTINGS)
        vaultOpen.value = false
        runCurrent()

        nav.navigateToTab(TWO_FA)
        runCurrent()
        assertEquals("Locked", listOf(VAULT, SETTINGS, LOCK), nav.routes())

        vaultOpen.value = true
        nav.leaveLockScreen(keepBackStack = true)
        nav.navigateToTab(TWO_FA)
        nav.navigateToTab(SETTINGS)
        runCurrent()
        assertEquals("Open, back on the tab from before the lock", listOf(VAULT, SETTINGS), nav.routes())
    }

    /** The sign-up that "Delete vault" brings takes the place of Settings, whose bar slides out after it. */
    @Test fun a_tab_tapped_right_after_Delete_vault_leaves_onboarding_alone() = runTest {
        val nav = controller(VAULT, SETTINGS).also { redirect(it) }
        vaultOpen.value = false
        vaultExists.value = false
        runCurrent()
        val signUp = nav.currentBackStackEntry

        nav.navigateToTab(TWO_FA)
        runCurrent()

        assertEquals(listOf(ONBOARDING), nav.routes())
        assertSame("The same sign-up", signUp, nav.currentBackStackEntry)
    }

    @Test fun a_tab_tapped_right_after_another_screen_opened_still_opens() {
        val nav = controller(VAULT, SETTINGS, SECURITY)

        nav.navigateToTab(TWO_FA)

        assertEquals(listOf(VAULT, TWO_FA), nav.routes())
    }

    // ── the Secret Key dialog, which takes taps until its screen has gone ────

    /**
     * Two quick taps on Scan in the dialog that asks for the Secret Key, which is still up while the
     * scanner fades in over it. Before any vault exists, a second scanner, over the first one and not
     * over onboarding, went under a Lock screen that nothing could unlock. The scanner on top stays the
     * same entry: one put in its place would show the scanner again (see [openSecretKeyScanner]).
     */
    @Test fun two_requests_for_the_scanner_from_the_sign_up_open_one_and_no_Lock_screen() = runTest {
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = false
            val nav = controller(ONBOARDING).also { redirect(it) }
            val signUp = nav.currentBackStackEntry!!
            nav.signUp().value = ASKING_FOR_THE_SECRET_KEY

            nav.openSecretKeyScanner(signUp)
            val scanner = nav.currentBackStackEntry
            nav.openSecretKeyScanner(signUp)
            runCurrent()

            assertEquals("Kept: $keep", listOf(ONBOARDING, SCANNER), nav.routes())
            assertSame("The same scanner, kept: $keep", scanner, nav.currentBackStackEntry)
        }
    }

    @Test fun back_from_that_scanner_returns_to_the_sign_up_and_the_next_request_opens_it_again() = runTest {
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = false
            val nav = controller(ONBOARDING).also { redirect(it) }
            val signUp = nav.currentBackStackEntry!!
            nav.signUp().value = ASKING_FOR_THE_SECRET_KEY
            nav.openSecretKeyScanner(signUp)
            val scanner = nav.currentBackStackEntry!!
            nav.openSecretKeyScanner(signUp)
            runCurrent()

            // The scanner's Back arrow.
            nav.popIfOnTop(scanner)
            runCurrent()
            assertEquals("Back, kept: $keep", listOf(ONBOARDING), nav.routes())
            assertSame("The sign-up that asked, kept: $keep", signUp, nav.currentBackStackEntry)

            nav.openSecretKeyScanner(signUp)
            runCurrent()
            assertEquals("Asked for again, kept: $keep", listOf(ONBOARDING, SCANNER), nav.routes())
        }
    }

    /** Backup asks for the scanner in the same way, for an import into the open vault. */
    @Test fun two_requests_for_the_scanner_from_Backup_open_one_and_Back_returns_to_Backup() = runTest {
        val nav = controller(VAULT, SETTINGS, BACKUP).also { redirect(it) }
        val backup = nav.currentBackStackEntry!!

        nav.openSecretKeyScanner(backup)
        val scanner = nav.currentBackStackEntry!!
        nav.openSecretKeyScanner(backup)
        runCurrent()
        assertEquals(listOf(VAULT, SETTINGS, BACKUP, SCANNER), nav.routes())
        assertSame("The same scanner", scanner, nav.currentBackStackEntry)

        // The scanner's Back arrow.
        nav.popIfOnTop(scanner)
        runCurrent()
        assertEquals("Back", listOf(VAULT, SETTINGS, BACKUP), nav.routes())
        assertSame("The Backup screen that asked", backup, nav.currentBackStackEntry)
    }

    /**
     * A lock brings up the Lock screen while Backup's dialog asks for the Secret Key, and a tap on
     * Scan still reaches the dialog while Backup fades out. It opens no scanner, not even for the
     * moment until the redirect would close it again: only the screen on top opens the scanner.
     */
    @Test fun a_tap_on_Scan_after_a_lock_opens_no_scanner_over_the_Lock_screen() = runTest {
        for (keep in listOf(false, true)) {
            keepBackStack = { keep }
            vaultOpen.value = true
            val nav = controller(VAULT, SETTINGS, BACKUP).also { redirect(it) }
            val backup = nav.currentBackStackEntry!!
            vaultOpen.value = false
            runCurrent()
            val locked = if (keep) listOf(VAULT, SETTINGS, BACKUP, LOCK) else listOf(LOCK)
            assertEquals("Locked, kept: $keep", locked, nav.routes())

            nav.openSecretKeyScanner(backup)
            assertEquals("Right after the tap, kept: $keep", locked, nav.routes())
            runCurrent()
            assertEquals("Kept: $keep", locked, nav.routes())
        }
    }

    // ── harness ──────────────────────────────────────────────────────────────

    /** A back stack of [start] and [others], or the one in [restored]. */
    private fun controller(start: String, vararg others: String, restored: Bundle? = null): NavHostController =
        NavHostController(RuntimeEnvironment.getApplication()).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            restored?.let { restoreState(it) }
            graph = createGraph(startDestination = start) {
                for (route in ROUTES) composable(route) {}
            }
            others.forEach { navigate(it) }
        }

    /**
     * Runs the redirect on [nav], both its parts as LockScreenRedirect runs them, until the test ends,
     * up to where it waits for something.
     */
    private fun TestScope.redirect(nav: NavHostController) {
        backgroundScope.launch {
            launch { nav.showSignUpWhenNoVault(vaultExists) }
            lockPartOn(nav)
        }
        runCurrent()
    }

    /** The redirect's Lock screen part alone on [nav]. */
    private suspend fun lockPartOn(nav: NavHostController) =
        nav.showLockScreenWhenLocked(vaultOpen, vaultExists, { it.signUp() }, { keepBackStack() })

    /** The sign-up that the onboarding on top shows. */
    private fun NavHostController.signUp() = currentBackStackEntry!!.signUp()

    private fun NavBackStackEntry.signUp(): MutableStateFlow<AuthUiState> {
        assertEquals("Only onboarding has a sign-up", ONBOARDING, destination.route)
        return signUps.getOrPut(id) { MutableStateFlow(AuthUiState.Idle) }
    }

    private fun NavHostController.routes(): List<String> =
        currentBackStack.value.mapNotNull { it.destination.route }

    /** Each screen on the back stack with the id of its entry, which tells it from another one at the same route. */
    private fun NavHostController.entries(): List<String> =
        currentBackStack.value.filter { it.destination.route != null }.map { "${it.destination.route} ${it.id}" }

    /** Each screen that comes on top from now on, as it comes, starting with the one on top now. */
    private fun NavHostController.tops(): List<String?> = mutableListOf<String?>().also { tops ->
        addOnDestinationChangedListener { _, destination, _ -> tops += destination.route }
    }

    private companion object {
        val LOCK = Screen.Lock.route
        val ONBOARDING = Screen.Onboarding.route
        val VAULT = Screen.Vault.route
        val TWO_FA = Screen.TwoFaList.route
        val SETTINGS = Screen.Settings.route
        val SECURITY = Screen.SettingsSecurity.route
        val SETUP_PIN = Screen.SetupPin.route
        val EMERGENCY_KIT = Screen.SettingsSecretKeyEmergencyKit.route
        val BACKUP = Screen.Backup.route
        val SCANNER = Screen.SecretKeyImportScanner.route
        val ROUTES =
            listOf(LOCK, ONBOARDING, VAULT, TWO_FA, SETTINGS, SECURITY, SETUP_PIN, EMERGENCY_KIT, BACKUP, SCANNER)

        /** The sign-up while its dialog asks for the Secret Key of the backup that it restores. */
        val ASKING_FOR_THE_SECRET_KEY =
            AuthUiState.SecretKeyRequiredForRestore(Uri.EMPTY, CharArray(0), backupCreatedAtMs = 1L, backupVaultVersion = 5)

        /** The states of a sign-up that has not started, still works, asks for something or ended with an error. */
        val UNFINISHED = listOf(
            AuthUiState.Idle,
            AuthUiState.Loading,
            ASKING_FOR_THE_SECRET_KEY,
            AuthUiState.Error("Restore failed"),
        )
    }
}
