package com.roufsyed.onekey.feature.vault.presentation.combine

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.data.snapshot.SnapshotState
import com.roufsyed.onekey.core.domain.combine.CombineChoices
import com.roufsyed.onekey.core.domain.combine.KeepOtherQuestion
import com.roufsyed.onekey.core.domain.combine.KeptField
import com.roufsyed.onekey.core.domain.combine.Side
import com.roufsyed.onekey.core.domain.combine.WebsiteChoice
import com.roufsyed.onekey.core.domain.combine.WebsiteDecisionKind
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.CombineCommit
import com.roufsyed.onekey.core.domain.model.CombineCommitResult
import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialSortOrder
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.EntryNotActiveException
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.model.PasskeyMoveResult
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.CombineRepository
import com.roufsyed.onekey.core.domain.usecase.CombineEntriesUseCase
import com.roufsyed.onekey.core.domain.usecase.CombineOutcome
import com.roufsyed.onekey.core.presentation.message.AppMessage
import com.roufsyed.onekey.core.presentation.message.AppMessageCenter
import com.roufsyed.onekey.feature.vault.presentation.picker.EntryPickerState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

/** The combine flow's steps, the lock, reloads after a change, and the commit outliving the screen (plan sections 6.7, 9.1, 9.5). */
@OptIn(ExperimentalCoroutinesApi::class)
class CombineViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val repo = FakeCombineRepository()
    private val prefs = Prefs()
    private val auth = Auth()
    private val messages = AppMessageCenter()
    private val snapshot = MutableStateFlow<SnapshotState>(
        SnapshotState.Loaded(listOf(row("s", "GitHub"), row("a", "GitHub"), row("n", "GitHub notes", CredentialType.SECURE_NOTE))),
    )
    private val appScope = CoroutineScope(SupervisorJob() + dispatcher)

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After fun tearDown() {
        appScope.cancel()
        Dispatchers.resetMain()
    }

    @Test fun picking_an_entry_shows_the_review_of_both() = runTest(dispatcher) {
        prefs.retention.value = RecycleBinRetention.ONE_YEAR
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()

        assertEquals(CombineStep.Review, vm.state.value.step)
        val review = vm.state.value.review!!
        assertEquals("a", review.plan!!.absorbed.id)
        assertNotNull("the passwords differ, so the sign-in is a question", review.plan!!.signInDecision)
        assertNull(review.resolution!!.result)
        assertEquals("read when the review is shown", RecycleBinRetention.ONE_YEAR, review.retention)
    }

    @Test fun the_picker_hides_this_entry_and_types_that_cannot_be_combined() = runTest(dispatcher) {
        val vm = newViewModel()
        backgroundScope.launch { vm.picker.collect {} }
        runCurrent()
        val all = (vm.picker.value as EntryPickerState.Ready).content.all
        assertEquals(listOf("a"), all.map { it.id })

        vm.setQuery("git")
        runCurrent()
        assertEquals(1, (vm.picker.value as EntryPickerState.Ready).content.hiddenByType)
    }

    @Test fun back_from_the_review_returns_to_the_picker_with_the_search_kept() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.setQuery("git")
        vm.pick("a")
        runCurrent()

        assertTrue(vm.back())
        assertEquals(CombineStep.Picker, vm.state.value.step)
        assertEquals("git", vm.state.value.query)
        assertNull(vm.state.value.review)
        assertFalse("Back on the picker closes the flow", vm.back())
    }

    @Test fun combining_writes_once_reports_and_closes() = runTest(dispatcher) {
        val vm = newViewModel()
        val closes = closesOf(vm)
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        val gate = CompletableDeferred<Unit>().also { repo.commitGate = it }

        vm.combine()
        vm.combine()
        runCurrent()
        assertEquals(CombineStep.Committing, vm.state.value.step)
        assertTrue("Back is ignored while combining", vm.back())
        assertEquals(CombineStep.Committing, vm.state.value.step)

        gate.complete(Unit)
        runCurrent()
        assertEquals(1, repo.commits.size)
        assertEquals("pw-2", repo.commits.single().result.password)
        assertEquals(CombineStep.Done, vm.state.value.step)
        assertNull(vm.state.value.review)
        assertEquals(1, closes.size)
        assertEquals(listOf(AppMessage.CombineEnded(CombineOutcome.Combined("s"))), messages.pending.value)
    }

    @Test fun combine_does_nothing_while_a_question_is_open() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.combine()
        runCurrent()
        assertEquals(CombineStep.Review, vm.state.value.step)
        assertTrue(repo.commits.isEmpty())
    }

    @Test fun the_commit_finishes_and_reports_after_the_screen_is_gone() = runTest(dispatcher) {
        val store = ViewModelStore()
        val vm = newViewModel(store)
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.SURVIVOR)
        val gate = CompletableDeferred<Unit>().also { repo.commitGate = it }
        vm.combine()
        runCurrent()

        store.clear()
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, repo.commits.size)
        assertEquals(listOf(AppMessage.CombineEnded(CombineOutcome.Combined("s"))), messages.pending.value)
    }

    @Test fun a_lock_drops_what_was_decrypted_and_keeps_ids_revision_and_choices() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        val revision = vm.state.value.review!!.revision

        auth.unlocked.value = false
        runCurrent()
        val locked = vm.state.value.review!!
        assertNull(locked.plan)
        assertNull(locked.resolution)
        assertEquals("a", locked.absorbedId)
        assertSame(revision, locked.revision)
        assertEquals(Side.ABSORBED, locked.choices.signIn)
    }

    @Test fun unlock_with_nothing_changed_keeps_every_choice() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        auth.unlocked.value = false
        runCurrent()

        auth.unlocked.value = true
        runCurrent()
        val review = vm.state.value.review!!
        assertNotNull(review.plan)
        assertEquals(Side.ABSORBED, review.choices.signIn)
        assertNotNull(review.resolution!!.result)
        assertNull(review.notice)
        assertTrue(review.cleared.isEmpty())
    }

    @Test fun unlock_after_a_change_clears_every_choice_and_says_so() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        auth.unlocked.value = false
        runCurrent()

        repo.source = source(repo.source.survivor, repo.source.absorbed.copy(notes = "new"))
        auth.unlocked.value = true
        runCurrent()
        val review = vm.state.value.review!!
        assertEquals(CombineChoices(), review.choices)
        assertEquals(CombineViewModel.CHANGED_WHILE_LOCKED, review.notice)
        assertEquals(setOf(ReviewQuestion.SIGN_IN), review.cleared)
    }

    @Test fun a_change_found_by_the_commit_keeps_the_choices_whose_values_are_unchanged() = runTest(dispatcher) {
        repo.source = source(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-2"))
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseTitle(Side.ABSORBED)
        vm.chooseSignIn(Side.ABSORBED)

        repo.commitResult = CombineCommitResult.CHANGED
        repo.source = source(repo.source.survivor, repo.source.absorbed.copy(notes = "new"))
        vm.combine()
        runCurrent()

        assertEquals(listOf(AppMessage.CombineEnded(CombineOutcome.Changed)), messages.pending.value)
        assertEquals(CombineStep.Review, vm.state.value.step)
        val review = vm.state.value.review!!
        assertSame(repo.source.revision, review.revision)
        assertEquals(Side.ABSORBED, review.choices.title)
        assertEquals(Side.ABSORBED, review.choices.signIn)
        assertTrue(review.cleared.isEmpty())
    }

    @Test fun a_changed_password_clears_that_choice_until_it_is_made_again() = runTest(dispatcher) {
        repo.source = source(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-2"))
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseTitle(Side.ABSORBED)
        vm.chooseSignIn(Side.ABSORBED)

        repo.commitResult = CombineCommitResult.CHANGED
        repo.source = source(repo.source.survivor, repo.source.absorbed.copy(password = "pw-3"))
        vm.combine()
        runCurrent()
        val review = vm.state.value.review!!
        assertEquals(Side.ABSORBED, review.choices.title)
        assertNull(review.choices.signIn)
        assertEquals(setOf(ReviewQuestion.SIGN_IN), review.cleared)

        vm.chooseSignIn(Side.SURVIVOR)
        assertTrue(vm.state.value.review!!.cleared.isEmpty())
    }

    @Test fun a_changed_website_clears_the_website_answer() = runTest(dispatcher) {
        repo.source = source(
            entry("s", "Git", password = "pw", url = "https://github.com"),
            entry("a", "Git", password = "pw", url = "https://gitlab.com"),
        )
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        assertEquals(WebsiteDecisionKind.DIFFERENT, vm.state.value.review!!.resolution!!.websiteDecision!!.kind)
        vm.chooseWebsite(WebsiteChoice.ABSORBED)

        repo.commitResult = CombineCommitResult.CHANGED
        repo.source = source(repo.source.survivor, repo.source.absorbed.copy(url = "https://gitlab.org"))
        vm.combine()
        runCurrent()
        val review = vm.state.value.review!!
        assertNull(review.choices.website)
        assertEquals(setOf(ReviewQuestion.WEBSITE), review.cleared)
    }

    @Test fun a_password_moved_to_another_website_needs_its_confirmation() = runTest(dispatcher) {
        repo.source = source(
            entry("s", "Git", password = "pw-1", url = "https://github.com"),
            entry("a", "Git", password = "pw-2", url = "https://gitlab.com"),
        )
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        vm.chooseWebsite(WebsiteChoice.SURVIVOR)
        var resolution = vm.state.value.review!!.resolution!!
        assertEquals(WebsiteDecisionKind.DIFFERENT, resolution.websiteDecision!!.kind)
        assertEquals("gitlab.com", resolution.siteConsent!!.savedForHost)
        assertNull(resolution.result)

        vm.confirmSite(true)
        resolution = vm.state.value.review!!.resolution!!
        assertTrue(resolution.siteConfirmed)
        assertEquals("https://github.com", resolution.result!!.url)

        vm.chooseSignIn(Side.SURVIVOR)
        assertFalse("another sign-in unticks the confirmation", vm.state.value.review!!.resolution!!.siteConfirmed)
    }

    @Test fun a_website_new_to_the_kept_password_is_a_question_of_its_own() = runTest(dispatcher) {
        repo.source = source(
            entry("s", "GitHub", password = "pw-1", url = "https://github.com"),
            entry("a", "GitHub", password = "pw-2"),
        )
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        assertTrue(vm.state.value.review!!.resolution!!.websiteWaitsForSignIn)

        vm.chooseSignIn(Side.ABSORBED)
        var resolution = vm.state.value.review!!.resolution!!
        assertEquals(WebsiteDecisionKind.NEW_FOR_PASSWORD, resolution.websiteDecision!!.kind)
        assertNull(resolution.siteConsent)
        assertNull(resolution.result)

        vm.chooseWebsite(WebsiteChoice.SURVIVOR)
        resolution = vm.state.value.review!!.resolution!!
        assertEquals("https://github.com", resolution.result!!.url)
    }

    @Test fun a_recycle_bin_change_keeps_every_choice_and_shows_the_new_fate() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)

        prefs.binEnabled.value = false
        vm.combine()
        runCurrent()
        assertEquals(listOf(AppMessage.CombineEnded(CombineOutcome.RecycleBinChanged)), messages.pending.value)
        val review = vm.state.value.review!!
        assertEquals(CombineStep.Review, vm.state.value.step)
        assertFalse(review.plan!!.recycleBinEnabled)
        assertEquals(Side.ABSORBED, review.choices.signIn)
        assertTrue(repo.commits.isEmpty())
    }

    @Test fun a_failed_commit_returns_to_the_review_with_the_choices() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        repo.commitResult = CombineCommitResult.FAILED

        vm.combine()
        runCurrent()
        assertEquals(CombineStep.Review, vm.state.value.step)
        assertEquals(Side.ABSORBED, vm.state.value.review!!.choices.signIn)
        assertNotNull(vm.state.value.review!!.plan)
        assertEquals(listOf(AppMessage.CombineEnded(CombineOutcome.Failed)), messages.pending.value)
    }

    @Test fun a_lock_during_the_commit_reviews_again_after_unlock() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        val gate = CompletableDeferred<Unit>().also { repo.commitGate = it }
        vm.combine()
        runCurrent()

        auth.unlocked.value = false
        runCurrent()
        assertNull(vm.state.value.review!!.plan)
        repo.commitResult = CombineCommitResult.VAULT_LOCKED
        gate.complete(Unit)
        runCurrent()
        assertEquals(CombineStep.Review, vm.state.value.step)
        assertNull("nothing is read while locked", vm.state.value.review!!.plan)

        auth.unlocked.value = true
        runCurrent()
        val review = vm.state.value.review!!
        assertNotNull(review.plan)
        assertEquals(Side.ABSORBED, review.choices.signIn)
        assertEquals(listOf(AppMessage.CombineEnded(CombineOutcome.VaultLocked)), messages.pending.value)
    }

    @Test fun a_change_found_while_locked_clears_the_choices_after_unlock() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        val gate = CompletableDeferred<Unit>().also { repo.commitGate = it }
        vm.combine()
        runCurrent()
        auth.unlocked.value = false
        runCurrent()

        repo.commitResult = CombineCommitResult.CHANGED
        repo.source = source(repo.source.survivor, repo.source.absorbed.copy(notes = "new"))
        gate.complete(Unit)
        runCurrent()
        auth.unlocked.value = true
        runCurrent()

        val review = vm.state.value.review!!
        assertNotNull(review.plan)
        assertEquals(CombineChoices(), review.choices)
        assertEquals(setOf(ReviewQuestion.SIGN_IN), review.cleared)
        assertNull("the app-wide message already says what happened", review.notice)
    }

    @Test fun a_close_the_screen_has_not_taken_waits_through_a_lock() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        vm.combine()
        runCurrent()
        assertEquals(CombineStep.Done, vm.state.value.step)

        // The screen is away, as when 1Key is in the background, and the vault locks before it is back.
        auth.unlocked.value = false
        runCurrent()
        val closes = closesOf(vm)
        runCurrent()
        assertTrue("nothing navigates while locked", closes.isEmpty())

        auth.unlocked.value = true
        runCurrent()
        assertEquals(1, closes.size)
    }

    @Test fun a_combine_that_ends_while_locked_closes_after_unlock() = runTest(dispatcher) {
        val vm = newViewModel()
        val closes = closesOf(vm)
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        val gate = CompletableDeferred<Unit>().also { repo.commitGate = it }
        vm.combine()
        runCurrent()
        auth.unlocked.value = false
        runCurrent()

        gate.complete(Unit)
        runCurrent()
        assertEquals(CombineStep.Done, vm.state.value.step)
        assertTrue(closes.isEmpty())

        auth.unlocked.value = true
        runCurrent()
        assertEquals(1, closes.size)
    }

    @Test fun a_lock_during_the_read_after_a_change_is_not_blamed_for_the_change() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        repo.commitResult = CombineCommitResult.CHANGED
        repo.source = source(repo.source.survivor, repo.source.absorbed.copy(notes = "new"))
        repo.loadGate = CompletableDeferred()
        vm.combine()
        runCurrent()

        auth.unlocked.value = false
        runCurrent()
        repo.loadGate = null
        auth.unlocked.value = true
        runCurrent()

        val review = vm.state.value.review!!
        assertNotNull(review.plan)
        assertEquals(CombineChoices(), review.choices)
        assertEquals(setOf(ReviewQuestion.SIGN_IN), review.cleared)
        assertNull("the change was found before the lock", review.notice)
    }

    @Test fun the_other_entry_gone_returns_to_the_picker_and_says_so() = runTest(dispatcher) {
        repo.loadResult = AppResult.Error(EntryNotActiveException("a"))
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        assertEquals(CombineStep.Picker, vm.state.value.step)
        assertEquals(CombineViewModel.ABSORBED_GONE, vm.state.value.pickerNotice)
        assertNull(vm.state.value.review)
    }

    @Test fun this_entry_gone_closes_the_flow_and_says_why() = runTest(dispatcher) {
        repo.loadResult = AppResult.Error(EntryNotActiveException("s"))
        val vm = newViewModel()
        val closes = closesOf(vm)
        vm.pick("a")
        runCurrent()
        assertEquals(CombineStep.Done, vm.state.value.step)
        assertEquals(1, closes.size)
        assertEquals(listOf<AppMessage>(AppMessage.CombineEntryGone), messages.pending.value)
    }

    @Test fun entries_that_cannot_be_read_show_the_error_and_back_returns_to_the_picker() = runTest(dispatcher) {
        repo.loadResult = AppResult.Error(IllegalStateException("unreadable"))
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        assertEquals(CombineStep.Error, vm.state.value.step)
        assertTrue(vm.back())
        assertEquals(CombineStep.Picker, vm.state.value.step)
    }

    @Test fun a_2fa_key_that_cannot_be_kept_cannot_be_chosen() = runTest(dispatcher) {
        repo.source = source(
            entry("s", "GitHub", otp = OtpParams(OtpType.TOTP, "JBSWY3DPEHPK3PXP")),
            entry("a", "GitHub", otp = OtpParams(OtpType.TOTP, "otpauth://totp/GitHub")),
        )
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        assertFalse(vm.state.value.review!!.plan!!.twoFaDecision!!.absorbed.selectable)

        vm.chooseTwoFa(Side.ABSORBED)
        assertNull(vm.state.value.review!!.choices.twoFa)
        vm.chooseTwoFa(Side.SURVIVOR)
        assertEquals(Side.SURVIVOR, vm.state.value.review!!.choices.twoFa)
    }

    // ---- Keeping the other value as a custom field ----

    @Test fun the_review_starts_with_nothing_ticked_and_no_label() = runTest(dispatcher) {
        repo.source = source(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-2"))
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        val review = vm.state.value.review!!
        assertEquals(
            "the choices before keeping a value existed",
            CombineChoices(title = Side.SURVIVOR, signIn = null, website = null, twoFa = null, confirmedSite = null),
            review.choices,
        )
        assertEquals("nothing ticked", emptySet<KeepOtherQuestion>(), review.choices.keepOther)
        assertTrue(review.labels.isEmpty())
        assertFalse(review.resolution!!.keepOther.getValue(KeepOtherQuestion.TITLE).ticked)
    }

    @Test fun a_ticked_value_with_its_label_is_written_once_per_tap() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.SIGN_IN, true)
        var review = vm.state.value.review!!
        assertEquals(setOf(KeepOtherQuestion.SIGN_IN), review.choices.keepOther)
        assertTrue(review.resolution!!.keepOther.getValue(KeepOtherQuestion.SIGN_IN).ticked)
        assertEquals("the label starts as the field's own name, which is refused", 1, review.resolution!!.labelsToSet)
        assertNull(review.resolution!!.result)
        vm.combine()
        runCurrent()
        assertEquals(CombineStep.Review, vm.state.value.step)
        assertTrue(repo.commits.isEmpty())

        vm.setKeptLabel(KeptField.PASSWORD, "Old password")
        review = vm.state.value.review!!
        assertEquals(mapOf(KeptField.PASSWORD to "Old password"), review.labels)
        assertEquals(listOf(CustomField("Old password", "pw-2", true)), review.resolution!!.result!!.customFields)

        vm.combine()
        vm.combine()
        runCurrent()
        assertEquals(1, repo.commits.size)
        val written = repo.commits.single().result
        assertEquals("pw-1", written.password)
        assertEquals(listOf(CustomField("Old password", "pw-2", true)), written.customFields)
    }

    @Test fun another_answer_resets_its_labels_and_keeps_its_tick() = runTest(dispatcher) {
        repo.source = source(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-2"))
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.TITLE, true)
        vm.keepOther(KeepOtherQuestion.SIGN_IN, true)
        vm.setKeptLabel(KeptField.TITLE, "Old title")
        vm.setKeptLabel(KeptField.PASSWORD, "Old password")
        assertNotNull(vm.state.value.review!!.resolution!!.result)

        vm.chooseSignIn(Side.SURVIVOR)
        assertEquals("the same answer keeps its label", "Old password", vm.state.value.review!!.labels[KeptField.PASSWORD])

        vm.chooseSignIn(Side.ABSORBED)
        var review = vm.state.value.review!!
        assertEquals(setOf(KeepOtherQuestion.TITLE, KeepOtherQuestion.SIGN_IN), review.choices.keepOther)
        assertEquals("only the sign-in's label goes", mapOf(KeptField.TITLE to "Old title"), review.labels)
        assertEquals(1, review.resolution!!.labelsToSet)
        assertNull(review.resolution!!.result)

        vm.chooseTitle(Side.ABSORBED)
        review = vm.state.value.review!!
        assertEquals(setOf(KeepOtherQuestion.TITLE, KeepOtherQuestion.SIGN_IN), review.choices.keepOther)
        assertTrue(review.labels.isEmpty())
        assertEquals(2, review.resolution!!.labelsToSet)
    }

    @Test fun a_lock_keeps_the_ticks_and_forgets_the_labels() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.SIGN_IN, true)
        vm.setKeptLabel(KeptField.PASSWORD, "Old password")

        auth.unlocked.value = false
        runCurrent()
        val locked = vm.state.value.review!!
        assertEquals(setOf(KeepOtherQuestion.SIGN_IN), locked.choices.keepOther)
        assertTrue("typed text goes with the lock", locked.labels.isEmpty())
        vm.setKeptLabel(KeptField.PASSWORD, "Typed while locked")
        assertTrue("nothing is typed while locked", vm.state.value.review!!.labels.isEmpty())

        auth.unlocked.value = true
        runCurrent()
        val review = vm.state.value.review!!
        assertEquals(setOf(KeepOtherQuestion.SIGN_IN), review.choices.keepOther)
        assertTrue(review.labels.isEmpty())
        assertEquals("the label is set again after unlock", 1, review.resolution!!.labelsToSet)
        assertNull(review.resolution!!.result)
        assertTrue(review.cleared.isEmpty())
    }

    @Test fun a_change_found_by_the_commit_clears_the_tick_and_label_of_the_changed_question_only() = runTest(dispatcher) {
        repo.source = source(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-2"))
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.TITLE, true)
        vm.keepOther(KeepOtherQuestion.SIGN_IN, true)
        vm.setKeptLabel(KeptField.TITLE, "Old title")
        vm.setKeptLabel(KeptField.PASSWORD, "Old password")

        repo.commitResult = CombineCommitResult.CHANGED
        repo.source = source(repo.source.survivor, repo.source.absorbed.copy(password = "pw-3"))
        vm.combine()
        runCurrent()
        val review = vm.state.value.review!!
        assertNull(review.choices.signIn)
        assertEquals(setOf(KeepOtherQuestion.TITLE), review.choices.keepOther)
        assertEquals(mapOf(KeptField.TITLE to "Old title"), review.labels)
        assertEquals(setOf(ReviewQuestion.SIGN_IN), review.cleared)
    }

    @Test fun a_change_to_other_values_keeps_the_ticks_and_labels() = runTest(dispatcher) {
        repo.source = source(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-2"))
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.TITLE, true)
        vm.keepOther(KeepOtherQuestion.SIGN_IN, true)
        vm.setKeptLabel(KeptField.TITLE, "Old title")
        vm.setKeptLabel(KeptField.PASSWORD, "Old password")

        repo.commitResult = CombineCommitResult.CHANGED
        repo.source = source(repo.source.survivor, repo.source.absorbed.copy(notes = "new"))
        vm.combine()
        runCurrent()
        val review = vm.state.value.review!!
        assertSame(repo.source.revision, review.revision)
        assertEquals(setOf(KeepOtherQuestion.TITLE, KeepOtherQuestion.SIGN_IN), review.choices.keepOther)
        assertEquals(mapOf(KeptField.TITLE to "Old title", KeptField.PASSWORD to "Old password"), review.labels)
        assertNotNull(review.resolution!!.result)
        assertTrue(review.cleared.isEmpty())
    }

    @Test fun a_changed_title_clears_a_tick_on_the_preselected_title_and_says_so() = runTest(dispatcher) {
        repo.source = source(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-2"))
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.TITLE, true)
        vm.setKeptLabel(KeptField.TITLE, "Old title")

        repo.commitResult = CombineCommitResult.CHANGED
        repo.source = source(repo.source.survivor, repo.source.absorbed.copy(title = "GitHub (old)"))
        vm.combine()
        runCurrent()
        val review = vm.state.value.review!!
        assertEquals(Side.SURVIVOR, review.choices.title)
        assertTrue(review.choices.keepOther.isEmpty())
        assertTrue(review.labels.isEmpty())
        assertEquals(setOf(ReviewQuestion.TITLE), review.cleared)
        assertFalse(review.resolution!!.keepOther.getValue(KeepOtherQuestion.TITLE).ticked)

        vm.keepOther(KeepOtherQuestion.TITLE, true)
        assertTrue("a tick answers the question again", vm.state.value.review!!.cleared.isEmpty())
    }

    @Test fun a_changed_website_or_password_clears_the_website_tick_with_its_answer() = runTest(dispatcher) {
        repo.source = source(
            entry("s", "Git", password = "pw-1", url = "https://github.com"),
            entry("a", "Git", password = "pw-2", url = "https://gitlab.com"),
        )
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.SURVIVOR)
        vm.chooseWebsite(WebsiteChoice.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.WEBSITE, true)
        vm.setKeptLabel(KeptField.WEBSITE, "Old website")
        assertEquals(
            listOf(CustomField("Old website", "https://gitlab.com", false)),
            vm.state.value.review!!.resolution!!.result!!.customFields,
        )

        repo.commitResult = CombineCommitResult.CHANGED
        repo.source = source(repo.source.survivor, repo.source.absorbed.copy(url = "https://gitlab.org"))
        vm.combine()
        runCurrent()
        var review = vm.state.value.review!!
        assertNull(review.choices.website)
        assertTrue(review.choices.keepOther.isEmpty())
        assertTrue(review.labels.isEmpty())
        assertEquals(setOf(ReviewQuestion.WEBSITE), review.cleared)

        // The website answer was given for one password, so a new password clears it and its tick.
        vm.chooseWebsite(WebsiteChoice.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.WEBSITE, true)
        vm.setKeptLabel(KeptField.WEBSITE, "Old website")
        assertNotNull(vm.state.value.review!!.resolution!!.result)
        repo.source = source(repo.source.survivor, repo.source.absorbed.copy(password = "pw-3"))
        vm.combine()
        runCurrent()
        review = vm.state.value.review!!
        assertNull(review.choices.website)
        assertTrue(review.choices.keepOther.isEmpty())
        assertTrue(review.labels.isEmpty())
        assertEquals(setOf(ReviewQuestion.SIGN_IN, ReviewQuestion.WEBSITE), review.cleared)
    }

    @Test fun a_recycle_bin_change_keeps_the_ticks_and_labels() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.SIGN_IN, true)
        vm.setKeptLabel(KeptField.PASSWORD, "Old password")

        prefs.binEnabled.value = false
        vm.combine()
        runCurrent()
        assertEquals(listOf(AppMessage.CombineEnded(CombineOutcome.RecycleBinChanged)), messages.pending.value)
        val review = vm.state.value.review!!
        assertFalse(review.plan!!.recycleBinEnabled)
        assertEquals(setOf(KeepOtherQuestion.SIGN_IN), review.choices.keepOther)
        assertEquals(mapOf(KeptField.PASSWORD to "Old password"), review.labels)
        assertNotNull(review.resolution!!.result)
        assertTrue(repo.commits.isEmpty())
    }

    @Test fun a_change_while_locked_clears_every_tick_and_flags_the_ticked_title() = runTest(dispatcher) {
        repo.source = source(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-2"))
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.keepOther(KeepOtherQuestion.TITLE, true)
        vm.setKeptLabel(KeptField.TITLE, "Old title")
        auth.unlocked.value = false
        runCurrent()

        repo.source = source(repo.source.survivor, repo.source.absorbed.copy(notes = "new"))
        auth.unlocked.value = true
        runCurrent()
        val review = vm.state.value.review!!
        assertEquals(CombineChoices(), review.choices)
        assertTrue(review.labels.isEmpty())
        assertEquals(setOf(ReviewQuestion.TITLE), review.cleared)
        assertEquals(CombineViewModel.CHANGED_WHILE_LOCKED, review.notice)
    }

    @Test fun a_box_without_room_cannot_be_ticked_and_a_ticked_one_can_always_be_unticked() = runTest(dispatcher) {
        // 18 fields leave room for two. Keeping this entry's pair keeps one other value; keeping the other pair, two.
        repo.source = source(
            entry("s", "GitHub", password = "pw-1", username = "ann", fields = fields("s", 18)),
            entry("a", "GitHub work", password = "pw-2", username = ""),
        )
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.TITLE, true)
        vm.keepOther(KeepOtherQuestion.SIGN_IN, true)
        assertEquals(setOf(KeepOtherQuestion.TITLE, KeepOtherQuestion.SIGN_IN), vm.state.value.review!!.choices.keepOther)

        vm.chooseSignIn(Side.ABSORBED)
        var review = vm.state.value.review!!
        assertEquals("the ticks stay", setOf(KeepOtherQuestion.TITLE, KeepOtherQuestion.SIGN_IN), review.choices.keepOther)
        assertTrue(review.resolution!!.keptFieldsDontFit)

        vm.keepOther(KeepOtherQuestion.TITLE, false)
        review = vm.state.value.review!!
        assertEquals(setOf(KeepOtherQuestion.SIGN_IN), review.choices.keepOther)
        assertFalse(review.resolution!!.keptFieldsDontFit)
        assertFalse(review.resolution!!.keepOther.getValue(KeepOtherQuestion.TITLE).fits)

        vm.keepOther(KeepOtherQuestion.TITLE, true)
        assertEquals("no room: the tick is refused", setOf(KeepOtherQuestion.SIGN_IN), vm.state.value.review!!.choices.keepOther)
    }

    // ---- The preview of the entry Combine saves ----

    @Test fun the_preview_opens_only_from_the_review_once_combine_is_enabled() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.openPreview()
        assertEquals(CombineStep.Picker, vm.state.value.step)
        assertNull(vm.state.value.review)

        vm.pick("a")
        runCurrent()
        vm.openPreview()
        assertFalse("the sign-in is still open", vm.state.value.review!!.previewing)

        vm.chooseSignIn(Side.ABSORBED)
        vm.openPreview()
        assertEquals(CombineStep.Review, vm.state.value.step)
        assertTrue(vm.state.value.review!!.previewing)
    }

    @Test fun the_preview_does_not_open_while_combining_from_the_review() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        val gate = CompletableDeferred<Unit>().also { repo.commitGate = it }
        vm.combine()
        runCurrent()

        vm.openPreview()
        assertEquals(CombineStep.Committing, vm.state.value.step)
        assertFalse(vm.state.value.review!!.previewing)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, repo.commits.size)
    }

    @Test fun back_from_the_preview_returns_to_the_review_as_it_was() = runTest(dispatcher) {
        repo.source = source(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-2"))
        val vm = newViewModel()
        vm.setQuery("git")
        vm.pick("a")
        runCurrent()
        vm.chooseTitle(Side.ABSORBED)
        vm.chooseSignIn(Side.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.SIGN_IN, true)
        vm.setKeptLabel(KeptField.PASSWORD, "Old password")
        val review = vm.state.value.review!!
        vm.openPreview()
        assertTrue(vm.state.value.review!!.previewing)

        assertTrue(vm.back())
        assertEquals(CombineStep.Review, vm.state.value.step)
        assertEquals("every answer, tick and label as it was", review, vm.state.value.review)

        assertTrue("Back on the review still returns to the picker", vm.back())
        assertEquals(CombineStep.Picker, vm.state.value.step)
        assertEquals("git", vm.state.value.query)
    }

    @Test fun nothing_on_the_review_changes_while_the_preview_shows() = runTest(dispatcher) {
        repo.source = source(
            entry("s", "Git", password = "pw-1", url = "https://github.com", otp = OtpParams(OtpType.TOTP, "JBSWY3DPEHPK3PXP")),
            entry("a", "Git (work)", password = "pw-2", url = "https://gitlab.com", otp = OtpParams(OtpType.TOTP, "KRSXG5CTMVRXEZLU")),
        )
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseTitle(Side.ABSORBED)
        vm.chooseSignIn(Side.SURVIVOR)
        vm.chooseWebsite(WebsiteChoice.SURVIVOR)
        vm.chooseTwoFa(Side.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.SIGN_IN, true)
        vm.setKeptLabel(KeptField.PASSWORD, "Old password")
        vm.openPreview()
        val shown = vm.state.value.review!!
        assertTrue(shown.previewing)

        vm.chooseTitle(Side.SURVIVOR)
        vm.chooseSignIn(Side.ABSORBED)
        vm.chooseWebsite(WebsiteChoice.ABSORBED)
        vm.confirmSite(true)
        vm.chooseTwoFa(Side.ABSORBED)
        vm.keepOther(KeepOtherQuestion.SIGN_IN, false)
        vm.setKeptLabel(KeptField.PASSWORD, "Another label")
        assertEquals("the preview shows what Combine writes", shown, vm.state.value.review)
    }

    @Test fun combine_on_the_preview_writes_once_what_the_review_would() = runTest(dispatcher) {
        val vm = newViewModel()
        val closes = closesOf(vm)
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.SIGN_IN, true)
        vm.setKeptLabel(KeptField.PASSWORD, "Old password")
        val expected = vm.state.value.review!!.resolution!!.result!!
        vm.openPreview()
        val gate = CompletableDeferred<Unit>().also { repo.commitGate = it }

        vm.combine()
        vm.combine()
        runCurrent()
        assertEquals(CombineStep.Committing, vm.state.value.step)
        assertTrue("the preview stays while combining", vm.state.value.review!!.previewing)
        assertTrue("Back is ignored while combining", vm.back())
        assertEquals(CombineStep.Committing, vm.state.value.step)
        assertTrue(vm.state.value.review!!.previewing)

        gate.complete(Unit)
        runCurrent()
        assertEquals(1, repo.commits.size)
        val written = repo.commits.single().result
        assertEquals(expected, written)
        assertEquals("pw-1", written.password)
        assertEquals(listOf(CustomField("Old password", "pw-2", true)), written.customFields)
        assertEquals(CombineStep.Done, vm.state.value.step)
        assertNull(vm.state.value.review)
        assertEquals(1, closes.size)
        assertEquals(listOf(AppMessage.CombineEnded(CombineOutcome.Combined("s"))), messages.pending.value)
    }

    @Test fun a_change_found_by_combine_on_the_preview_shows_the_review_with_the_changed_answer_cleared() = runTest(dispatcher) {
        repo.source = source(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub (work)", password = "pw-2"))
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseTitle(Side.ABSORBED)
        vm.chooseSignIn(Side.ABSORBED)
        vm.openPreview()

        repo.commitResult = CombineCommitResult.CHANGED
        repo.source = source(repo.source.survivor, repo.source.absorbed.copy(password = "pw-3"))
        vm.combine()
        runCurrent()
        assertEquals(listOf(AppMessage.CombineEnded(CombineOutcome.Changed)), messages.pending.value)
        assertEquals(CombineStep.Review, vm.state.value.step)
        val review = vm.state.value.review!!
        assertFalse("the review shows again, not the preview", review.previewing)
        assertSame(repo.source.revision, review.revision)
        assertEquals(Side.ABSORBED, review.choices.title)
        assertNull(review.choices.signIn)
        assertEquals(setOf(ReviewQuestion.SIGN_IN), review.cleared)
        assertNull("the app-wide message already says what happened", review.notice)

        vm.openPreview()
        assertFalse("Preview waits for the sign-in again", vm.state.value.review!!.previewing)
    }

    @Test fun a_recycle_bin_change_found_by_combine_on_the_preview_shows_the_review() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        vm.openPreview()

        prefs.binEnabled.value = false
        vm.combine()
        runCurrent()
        assertEquals(listOf(AppMessage.CombineEnded(CombineOutcome.RecycleBinChanged)), messages.pending.value)
        assertEquals(CombineStep.Review, vm.state.value.step)
        val review = vm.state.value.review!!
        assertFalse("the review shows the new fate, not the preview", review.previewing)
        assertFalse(review.plan!!.recycleBinEnabled)
        assertEquals(Side.ABSORBED, review.choices.signIn)
        assertTrue(repo.commits.isEmpty())
    }

    @Test fun combine_on_the_preview_not_ready_yet_shows_the_review() = runTest(dispatcher) {
        reviewShowsAgainAfter(CombineCommitResult.NOT_READY, CombineOutcome.NotReady)
    }

    @Test fun combine_on_the_preview_refused_by_a_lock_shows_the_review() = runTest(dispatcher) {
        reviewShowsAgainAfter(CombineCommitResult.VAULT_LOCKED, CombineOutcome.VaultLocked)
    }

    @Test fun combine_on_the_preview_that_fails_shows_the_review() = runTest(dispatcher) {
        reviewShowsAgainAfter(CombineCommitResult.FAILED, CombineOutcome.Failed)
    }

    @Test fun a_lock_closes_the_preview_and_unlock_shows_the_review() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.SIGN_IN, true)
        vm.setKeptLabel(KeptField.PASSWORD, "Old password")
        vm.openPreview()

        auth.unlocked.value = false
        runCurrent()
        var review = vm.state.value.review!!
        assertFalse("nothing of the preview waits while locked", review.previewing)
        assertNull(review.plan)
        vm.openPreview()
        assertFalse(vm.state.value.review!!.previewing)

        auth.unlocked.value = true
        runCurrent()
        review = vm.state.value.review!!
        assertEquals(CombineStep.Review, vm.state.value.step)
        assertNotNull(review.plan)
        assertFalse("the review shows after unlock", review.previewing)
        assertEquals(Side.SURVIVOR, review.choices.signIn)
        assertEquals(setOf(KeepOtherQuestion.SIGN_IN), review.choices.keepOther)
        vm.openPreview()
        assertFalse("the label goes with the lock and is set again first", vm.state.value.review!!.previewing)

        vm.setKeptLabel(KeptField.PASSWORD, "Old password")
        vm.openPreview()
        assertTrue(vm.state.value.review!!.previewing)
    }

    @Test fun a_lock_while_combining_from_the_preview_shows_the_review_after_unlock() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.ABSORBED)
        vm.openPreview()
        val gate = CompletableDeferred<Unit>().also { repo.commitGate = it }
        vm.combine()
        runCurrent()

        auth.unlocked.value = false
        runCurrent()
        assertFalse(vm.state.value.review!!.previewing)
        repo.commitResult = CombineCommitResult.VAULT_LOCKED
        gate.complete(Unit)
        runCurrent()
        auth.unlocked.value = true
        runCurrent()
        val review = vm.state.value.review!!
        assertEquals(CombineStep.Review, vm.state.value.step)
        assertNotNull(review.plan)
        assertFalse(review.previewing)
        assertEquals(Side.ABSORBED, review.choices.signIn)

        vm.openPreview()
        assertTrue("Preview opens again once Combine is enabled", vm.state.value.review!!.previewing)
    }

    /** Combine on the preview that writes nothing shows the review again with every answer, tick and label. */
    private fun TestScope.reviewShowsAgainAfter(result: CombineCommitResult, outcome: CombineOutcome) {
        val vm = newViewModel()
        vm.pick("a")
        runCurrent()
        vm.chooseSignIn(Side.SURVIVOR)
        vm.keepOther(KeepOtherQuestion.SIGN_IN, true)
        vm.setKeptLabel(KeptField.PASSWORD, "Old password")
        val review = vm.state.value.review!!
        vm.openPreview()
        repo.commitResult = result

        vm.combine()
        runCurrent()
        assertEquals(listOf(AppMessage.CombineEnded(outcome)), messages.pending.value)
        assertEquals(CombineStep.Review, vm.state.value.step)
        assertEquals("the review as it was, not the preview", review, vm.state.value.review)
        assertTrue(repo.commits.isEmpty())
    }

    private fun TestScope.newViewModel(store: ViewModelStore? = null): CombineViewModel {
        val built = CombineViewModel(
            savedStateHandle = SavedStateHandle(mapOf(CombineViewModel.SURVIVOR_ID_ARG to "s")),
            combineEntries = CombineEntriesUseCase(repo, prefs, MutableStateFlow(false)),
            messageCenter = messages,
            appScope = appScope,
            snapshotState = snapshot,
            filterDispatcher = dispatcher,
            preferences = prefs,
            authRepository = auth,
        )
        val vm = if (store == null) {
            built
        } else {
            ViewModelProvider(
                store,
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T = built as T
                },
            )[CombineViewModel::class.java]
        }
        runCurrent()
        return vm
    }

    private fun TestScope.closesOf(vm: CombineViewModel): List<Unit> {
        val closes = mutableListOf<Unit>()
        backgroundScope.launch { vm.closeRequests.toList(closes) }
        return closes
    }

    private class FakeCombineRepository : CombineRepository {
        /** The same username, different passwords: the sign-in is a question. */
        var source = source(entry("s", "GitHub", password = "pw-1"), entry("a", "GitHub", password = "pw-2"))
        var loadResult: AppResult<CombineSource>? = null
        var commitResult = CombineCommitResult.COMBINED
        var commitGate: CompletableDeferred<Unit>? = null
        var loadGate: CompletableDeferred<Unit>? = null
        val commits = mutableListOf<CombineCommit>()

        override suspend fun load(survivorId: String, absorbedId: String): AppResult<CombineSource> {
            loadGate?.await()
            return loadResult ?: AppResult.Success(source)
        }

        override suspend fun commit(request: CombineCommit): CombineCommitResult {
            commitGate?.await()
            if (commitResult == CombineCommitResult.COMBINED) commits += request
            return commitResult
        }

        override suspend fun movePasskey(passkeyId: String, fromCredentialId: String, toCredentialId: String): PasskeyMoveResult =
            error("unused")
    }

    private class Prefs : AppPreferencesRepository by unused() {
        val binEnabled = MutableStateFlow(true)
        val retention = MutableStateFlow(RecycleBinRetention.DAYS_30)
        override fun isRecycleBinEnabled(): Flow<Boolean> = binEnabled
        override fun getRecycleBinRetention(): Flow<RecycleBinRetention> = retention
        override fun getCredentialSortOrder(): Flow<CredentialSortOrder> = flowOf(CredentialSortOrder.ALPHABETICAL)
    }

    private class Auth : AuthRepository by unused() {
        val unlocked = MutableStateFlow(true)
        override fun isUnlocked(): Flow<Boolean> = unlocked
    }

    private companion object {
        inline fun <reified T> unused(): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            throw UnsupportedOperationException("unused: ${method.name}")
        } as T

        /** Each call is a new read: its revision equals no other. */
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

        fun row(id: String, title: String, type: CredentialType = CredentialType.LOGIN) = SnapshotCredential(
            id = id,
            title = title,
            username = "ann@example.com",
            url = "",
            tags = emptyList(),
            isFavorite = false,
            type = type,
            createdAt = 10L,
            updatedAt = 20L,
            accessedAt = null,
            hasOtp = false,
        )
    }
}
