package com.roufsyed.onekey.feature.autofill.presentation

import android.app.Application
import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.data.snapshot.SnapshotState
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.BackgroundLockTimeout
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.ConditionalSaveResult
import com.roufsyed.onekey.core.domain.model.EditableCredential
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.CredentialSortOrder
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.InactivityLockTimeout
import com.roufsyed.onekey.core.domain.model.MasterPasswordInterval
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import com.roufsyed.onekey.core.domain.model.ThemeMode
import com.roufsyed.onekey.core.domain.model.Tag
import com.roufsyed.onekey.core.domain.model.TagWithCount
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.BiometricUnlockGate
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.domain.repository.TagRepository
import com.roufsyed.onekey.feature.autofill.domain.AutofillScenario
import com.roufsyed.onekey.feature.autofill.domain.PackageMatcher
import com.roufsyed.onekey.feature.autofill.domain.ParsedFields
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Behavioural locks for [AutofillUnlockViewModel] after the snapshot-store
 * convergence. The VM derives `searchResults` from a shared
 * `StateFlow<SnapshotState>` (`@SnapshotStateFlow`) rather than its own
 * decrypt-all-on-unlock cache, so tests drive the snapshot directly via a
 * `MutableStateFlow<SnapshotState>`. Highlights:
 *
 *  - seed search query from the form host on first entry,
 *  - debounce typing through a single filter pass,
 *  - lock collapses search results to Idle (via snapshot store's sync hook)
 *    and asynchronously clears `_matches` (full Credential from PackageMatcher)
 *    plus `_crossHostFor` (lean SnapshotCredential),
 *  - cross-host policy: same-host fills immediately, mismatched routes through
 *    `crossHostFor` confirm pane, native-app fills always route through confirm,
 *  - Snapshot Loading / Bypassed states render distinct UI without ever
 *    flashing "no results" during the transient first-decrypt window.
 *
 * Robolectric is needed because [ParsedFields] is `@Parcelize` and gets read
 * out of a real [Bundle] inside the VM. `application = Application::class`
 * bypasses HiltAndroidApp's eager EncryptedSharedPreferences provisioning,
 * which Robolectric's shadow KeyStore cannot resolve.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AutofillUnlockViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var auth: FakeAuthRepository
    private lateinit var repo: FakeCredentialRepository
    private lateinit var tags: FakeTagRepository
    private lateinit var prefs: FakeAppPreferencesRepository
    private lateinit var matcher: PackageMatcher
    private lateinit var snapshot: MutableStateFlow<SnapshotState>

    @Before fun setup() {
        Dispatchers.setMain(testDispatcher)
        auth = FakeAuthRepository()
        repo = FakeCredentialRepository()
        tags = FakeTagRepository()
        prefs = FakeAppPreferencesRepository()
        matcher = PackageMatcher(repo)
        snapshot = MutableStateFlow(SnapshotState.Locked)
    }

    @After fun teardown() {
        Dispatchers.resetMain()
    }

    // ── initial state ────────────────────────────────────────────────────────

    @Test fun initial_is_Invalid_when_extra_missing() {
        val vm = buildVm(parsed = null)
        assertTrue(vm.initial is AutofillUnlockViewModel.InitialState.Invalid)
    }

    @Test fun initial_is_Ready_when_extra_present() {
        val vm = buildVm(parsed = parsed(webDomain = "example.com"))
        assertTrue(vm.initial is AutofillUnlockViewModel.InitialState.Ready)
    }

    // ── search-query seeding (SavedStateHandle) ──────────────────────────────

    @Test fun search_query_seeded_with_webDomain_when_startInSearch() = runTest(testDispatcher) {
        val vm = buildVm(parsed = parsed(webDomain = "mail.google.com"), startInSearch = true)
        assertEquals("mail.google.com", vm.searchQuery.value)
    }

    @Test fun search_query_seeded_with_packageName_when_no_webDomain() = runTest(testDispatcher) {
        val vm = buildVm(parsed = parsed(webDomain = null, pkg = "com.acme.app"), startInSearch = true)
        assertEquals("com.acme.app", vm.searchQuery.value)
    }

    @Test fun search_query_not_seeded_when_already_persisted() = runTest(testDispatcher) {
        // Simulate process death: SavedStateHandle re-creation pre-loaded
        // with a prior query the user typed.
        val saved = SavedStateHandle(
            mapOf(
                AutofillUnlockActivity.EXTRA_PARSED_FIELDS to parsed(webDomain = "google.com"),
                AutofillUnlockActivity.EXTRA_START_IN_SEARCH to true,
                "autofill_search_query" to "github",
            )
        )
        val vm = AutofillUnlockViewModel(matcher, auth, snapshot, tags, prefs, testDispatcher, saved)
        assertEquals("github typed by the user must outlive the seed", "github", vm.searchQuery.value)
    }

    @Test fun search_query_not_seeded_when_not_startInSearch() = runTest(testDispatcher) {
        val vm = buildVm(parsed = parsed(webDomain = "github.com"), startInSearch = false)
        assertEquals("", vm.searchQuery.value)
    }

    // ── snapshot-state mapping ──────────────────────────────────────────────

    @Test fun snapshot_Locked_collapses_searchResults_to_Idle_preserving_query() = runTest(testDispatcher) {
        snapshot.value = SnapshotState.Loaded(listOf(snap("1", "GitHub", url = "https://github.com")))
        val vm = buildVm(parsed = parsed(webDomain = "github.com"), startInSearch = true)
        vm.onSearchQueryChanged("git")
        advanceUntilIdle()
        assertTrue(vm.searchResults.value is AutofillUnlockViewModel.SearchState.Loaded)

        // Snapshot store's sync hook flips Locked on the lock() caller's thread.
        snapshot.value = SnapshotState.Locked
        advanceUntilIdle()
        assertTrue(vm.searchResults.value is AutofillUnlockViewModel.SearchState.Idle)
        // Query MUST be preserved across the relock so the user doesn't retype.
        assertEquals("git", vm.searchQuery.value)
    }

    @Test fun snapshot_Loading_with_active_query_yields_Loading() = runTest(testDispatcher) {
        snapshot.value = SnapshotState.Loading
        val vm = buildVm(parsed = parsed(webDomain = "github.com"), startInSearch = true)
        vm.onSearchQueryChanged("g")
        advanceUntilIdle()
        // CRITICAL: never flash Loaded(emptyList()) during first-decrypt.
        assertTrue(
            "Loading state must surface a spinner, not the empty-list state",
            vm.searchResults.value is AutofillUnlockViewModel.SearchState.Loading,
        )
    }

    @Test fun snapshot_Bypassed_yields_Bypassed() = runTest(testDispatcher) {
        snapshot.value = SnapshotState.Bypassed
        val vm = buildVm(parsed = parsed(webDomain = "github.com"), startInSearch = true)
        vm.onSearchQueryChanged("g")
        advanceUntilIdle()
        assertTrue(vm.searchResults.value is AutofillUnlockViewModel.SearchState.Bypassed)
    }

    @Test fun snapshot_Loaded_with_nonblank_query_no_match_yields_Loaded_empty() = runTest(testDispatcher) {
        snapshot.value = SnapshotState.Loaded(listOf(snap("1", "GitHub", url = "https://github.com")))
        val vm = buildVm(parsed = parsed(webDomain = "evil.example.com"), startInSearch = true)
        vm.onSearchQueryChanged("xyz")
        advanceUntilIdle()
        val state = vm.searchResults.value
        assertTrue("must be Loaded(empty), NOT Idle", state is AutofillUnlockViewModel.SearchState.Loaded)
        assertEquals(0, (state as AutofillUnlockViewModel.SearchState.Loaded).credentials.size)
    }

    @Test fun snapshot_Loaded_to_Locked_to_Loaded_re_emits_results() = runTest(testDispatcher) {
        snapshot.value = SnapshotState.Loaded(listOf(snap("1", "GitHub", url = "https://github.com")))
        val vm = buildVm(parsed = parsed(webDomain = "github.com"), startInSearch = true)
        vm.onSearchQueryChanged("git")
        advanceUntilIdle()
        assertTrue(vm.searchResults.value is AutofillUnlockViewModel.SearchState.Loaded)

        snapshot.value = SnapshotState.Locked
        advanceUntilIdle()
        assertTrue(vm.searchResults.value is AutofillUnlockViewModel.SearchState.Idle)

        snapshot.value = SnapshotState.Loaded(listOf(snap("1", "GitHub", url = "https://github.com")))
        advanceUntilIdle()
        val state = vm.searchResults.value
        assertTrue(state is AutofillUnlockViewModel.SearchState.Loaded)
        assertEquals(1, (state as AutofillUnlockViewModel.SearchState.Loaded).credentials.size)
    }

    @Test fun vm_passes_through_active_only_snapshot_contract() = runTest(testDispatcher) {
        // SnapshotState.Loaded is contractually active-only (the snapshot store
        // applies `deleted_at IS NULL` upstream). The VM must NOT re-filter:
        // anything it sees in the Loaded list goes into results unchanged.
        snapshot.value = SnapshotState.Loaded(listOf(snap("alive", "GitHub", url = "https://github.com")))
        val vm = buildVm(parsed = parsed(webDomain = "github.com"), startInSearch = true)
        vm.onSearchQueryChanged("github")
        advanceUntilIdle()
        val ids = (vm.searchResults.value as AutofillUnlockViewModel.SearchState.Loaded)
            .credentials.map { it.id }
        assertEquals(listOf("alive"), ids)
    }

    // ── auth-lock clears VM-local plaintext (crossHostFor) ──────────────────

    @Test fun auth_lock_clears_crossHostFor() = runTest(testDispatcher) {
        // Seed crossHostFor via a cross-host search tap on the active form.
        val vm = buildVm(parsed = parsed(webDomain = "github.com"))
        val crossHost = snap("x", "Mismatched", url = "https://example.com")
        val fillNow = vm.resolveSearchCandidate(crossHost)
        assertFalse(fillNow)
        assertNotNull(vm.crossHostFor.value)

        // Lock fires. The VM's auth observer must clear _crossHostFor so the
        // PII (title/url) doesn't linger in the next unlock cycle.
        auth.unlocked.value = false
        advanceUntilIdle()
        assertNull(vm.crossHostFor.value)
    }

    // Note: a dedicated `_matches`-clear-on-lock unit test isn't here because
    // PackageMatcher.findMatches hops to `Dispatchers.Default` internally,
    // so awaiting a Loaded state would race the lock signal under
    // `runTest(testDispatcher)`. The clear is in the SAME `onEach { if
    // (!unlocked) { ... } }` block that [auth_lock_clears_crossHostFor]
    // exercises; the matches write is structurally inseparable from the
    // crossHostFor write. A future PR that injects PackageMatcher's
    // dispatcher (or converges it onto the snapshot) restores virtual-time
    // determinism and a direct test becomes feasible.

    // ── debounce + filter ────────────────────────────────────────────────────

    @Test fun debounce_collapses_rapid_typing_into_one_emission() = runTest(testDispatcher) {
        snapshot.value = SnapshotState.Loaded(
            listOf(
                snap("1", "Google", "alice", "https://google.com"),
                snap("2", "Gmail", "bob", "https://accounts.google.com"),
            )
        )
        val vm = buildVm(parsed = parsed(webDomain = "mail.google.com"), startInSearch = true)
        // Rapid burst of keystrokes well within the 150 ms debounce window.
        vm.onSearchQueryChanged("g")
        advanceTimeBy(20)
        vm.onSearchQueryChanged("go")
        advanceTimeBy(20)
        vm.onSearchQueryChanged("goo")
        advanceTimeBy(20)
        vm.onSearchQueryChanged("googl")
        advanceTimeBy(50)
        vm.onSearchQueryChanged("google")
        advanceUntilIdle()
        val results = vm.searchResults.value as AutofillUnlockViewModel.SearchState.Loaded
        // Both credentials contain "google" in their host (substring band).
        assertEquals(2, results.credentials.size)
    }

    // ── filter ranking + ordering ───────────────────────────────────────────

    @Test fun search_ordering_exact_host_first_then_substring_then_title() = runTest(testDispatcher) {
        snapshot.value = SnapshotState.Loaded(
            listOf(
                snap("title-only", "Google Drive", "u", "https://drive.example.com"),
                snap("substring", "Mail at Google", "u", "https://mail.google.com"),
                snap("exact", "Accounts", "u", "https://accounts.google.com"),
            )
        )
        val vm = buildVm(parsed = parsed(webDomain = "accounts.google.com"), startInSearch = true)
        vm.onSearchQueryChanged("google")
        advanceUntilIdle()
        val ids = (vm.searchResults.value as AutofillUnlockViewModel.SearchState.Loaded)
            .credentials.map { it.id }
        assertEquals(listOf("exact", "substring", "title-only"), ids)
    }

    @Test fun empty_query_with_all_filter_returns_full_vault_recency_sorted() = runTest(testDispatcher) {
        // Twelve creds with descending updatedAt; with "All" selected and an
        // empty query we expose the full set ordered by recency, no preview
        // cap - the chip is labelled "All", so it must actually return all.
        val all = (1..12).map { n ->
            snap("$n", "Title$n", "u", "https://site$n.example.com", updatedAt = n.toLong())
        }
        snapshot.value = SnapshotState.Loaded(all)
        val vm = buildVm(parsed = parsed(webDomain = "site1.example.com"))
        advanceUntilIdle()
        val results = (vm.searchResults.value as AutofillUnlockViewModel.SearchState.Loaded).credentials
        assertEquals(12, results.size)
        // Most-recent first.
        assertEquals("12", results.first().id)
        // Least-recent last.
        assertEquals("1", results.last().id)
    }

    // ── cross-host policy ────────────────────────────────────────────────────

    @Test fun resolveSearchCandidate_returns_true_for_same_host() = runTest(testDispatcher) {
        val vm = buildVm(parsed = parsed(webDomain = "github.com"))
        val ok = vm.resolveSearchCandidate(snap("1", "GitHub", "u", "https://github.com/login"))
        assertTrue(ok)
        assertNull(vm.crossHostFor.value)
    }

    @Test fun resolveSearchCandidate_sets_crossHostFor_on_host_mismatch() = runTest(testDispatcher) {
        val vm = buildVm(parsed = parsed(webDomain = "mail.google.com"))
        val cred = snap("1", "Google", "u", "https://accounts.google.com")
        val ok = vm.resolveSearchCandidate(cred)
        assertFalse("cross-host search picks must NOT auto-fill", ok)
        assertSame(cred, vm.crossHostFor.value)
    }

    @Test fun resolveSearchCandidate_treats_native_app_fills_as_cross_host() = runTest(testDispatcher) {
        // No webDomain means no safe host comparison is possible. Every
        // search-chosen credential should route through confirmation.
        val vm = buildVm(parsed = parsed(webDomain = null, pkg = "com.acme.app"))
        val ok = vm.resolveSearchCandidate(snap("1", "Acme", "u", "https://acme.example.com"))
        assertFalse(ok)
        assertNotNull(vm.crossHostFor.value)
    }

    @Test fun confirmCrossHost_returns_snapshotCredential_without_clearing() = runTest(testDispatcher) {
        // Read-without-clear: the cross-host pane stays mounted (with its
        // `fetching` spinner) while the activity fetches the full Credential
        // by id. The actual clear happens implicitly when the activity
        // finishes after Dataset delivery and the VM is reclaimed; clearing
        // here would unmount the pane and briefly expose SearchSurface.
        val vm = buildVm(parsed = parsed(webDomain = "mail.google.com"))
        val cred = snap("1", "Google", "u", "https://accounts.google.com")
        vm.resolveSearchCandidate(cred)
        val out = vm.confirmCrossHost()
        assertSame(cred, out)
        assertSame(
            "crossHostFor must remain set after confirm so the pane stays mounted",
            cred,
            vm.crossHostFor.value,
        )
    }

    @Test fun cancelCrossHost_clears_without_returning_credential() = runTest(testDispatcher) {
        val vm = buildVm(parsed = parsed(webDomain = "mail.google.com"))
        vm.resolveSearchCandidate(snap("1", "Google", "u", "https://accounts.google.com"))
        vm.cancelCrossHost()
        assertNull(vm.crossHostFor.value)
    }

    // ── tag filtering ────────────────────────────────────────────────────────

    @Test fun availableTags_is_empty_when_category_filter_pref_off() = runTest(testDispatcher) {
        prefs.categoryFilterEnabled.value = false
        tags.tagsWithCounts.value = listOf(tagWithCount("Banking", 3))
        val vm = buildVm(parsed = parsed(webDomain = "github.com"))
        advanceUntilIdle()
        assertTrue("Pref-off must hide tags from the chip row", vm.availableTags.value.isEmpty())
    }

    @Test fun availableTags_surfaces_repository_list_when_pref_on() = runTest(testDispatcher) {
        prefs.categoryFilterEnabled.value = true
        tags.tagsWithCounts.value = listOf(tagWithCount("Banking", 5), tagWithCount("Work", 2))
        val vm = buildVm(parsed = parsed(webDomain = "github.com"))
        advanceUntilIdle()
        assertEquals(listOf("Banking", "Work"), vm.availableTags.value.map { it.tag.name })
    }

    @Test fun tag_filter_narrows_results_by_membership() = runTest(testDispatcher) {
        prefs.categoryFilterEnabled.value = true
        snapshot.value = SnapshotState.Loaded(
            listOf(
                snap("1", "Chase", "u", "https://chase.com", tags = listOf("Banking")),
                snap("2", "GitHub", "u", "https://github.com", tags = listOf("Work")),
                snap("3", "HSBC", "u", "https://hsbc.com", tags = listOf("Banking")),
            )
        )
        val vm = buildVm(parsed = parsed(webDomain = "chase.com"), startInSearch = true)
        vm.onSearchQueryChanged("")
        vm.onTagSelected("Banking")
        advanceUntilIdle()
        val ids = (vm.searchResults.value as AutofillUnlockViewModel.SearchState.Loaded)
            .credentials.map { it.id }
        assertEquals(listOf("1", "3"), ids)
    }

    @Test fun tag_and_query_combine_with_AND_semantics() = runTest(testDispatcher) {
        prefs.categoryFilterEnabled.value = true
        snapshot.value = SnapshotState.Loaded(
            listOf(
                snap("1", "Chase", "u", "https://chase.com", tags = listOf("Banking")),
                snap("2", "Chase Cards", "u", "https://creditcards.chase.com", tags = listOf("Cards")),
                snap("3", "HSBC", "u", "https://hsbc.com", tags = listOf("Banking")),
            )
        )
        val vm = buildVm(parsed = parsed(webDomain = "chase.com"), startInSearch = true)
        vm.onSearchQueryChanged("chase")
        vm.onTagSelected("Banking")
        advanceUntilIdle()
        val ids = (vm.searchResults.value as AutofillUnlockViewModel.SearchState.Loaded)
            .credentials.map { it.id }
        assertEquals(
            "Tag AND query: only Chase under Banking, not Chase Cards under Cards",
            listOf("1"),
            ids,
        )
    }

    @Test fun tag_filter_preserves_exact_host_ordering() = runTest(testDispatcher) {
        prefs.categoryFilterEnabled.value = true
        snapshot.value = SnapshotState.Loaded(
            listOf(
                snap("title-only", "Drive at Acme", "u", "https://drive.example.com", tags = listOf("Work")),
                snap("substring", "Mail at Acme", "u", "https://mail.acme.com", tags = listOf("Work")),
                snap("exact", "Acme Login", "u", "https://accounts.acme.com", tags = listOf("Work")),
            )
        )
        val vm = buildVm(parsed = parsed(webDomain = "accounts.acme.com"), startInSearch = true)
        vm.onTagSelected("Work")
        vm.onSearchQueryChanged("acme")
        advanceUntilIdle()
        val ids = (vm.searchResults.value as AutofillUnlockViewModel.SearchState.Loaded)
            .credentials.map { it.id }
        assertEquals(listOf("exact", "substring", "title-only"), ids)
    }

    @Test fun tag_change_applies_to_results() = runTest(testDispatcher) {
        prefs.categoryFilterEnabled.value = true
        snapshot.value = SnapshotState.Loaded(
            listOf(
                snap("1", "Chase", "u", "https://chase.com", tags = listOf("Banking")),
                snap("2", "GitHub", "u", "https://github.com", tags = listOf("Work")),
            )
        )
        // startInSearch = false so the query stays empty: we're asserting that
        // the tag selection alone narrows the result list.
        val vm = buildVm(parsed = parsed(webDomain = "chase.com"), startInSearch = false)
        advanceUntilIdle()
        vm.onTagSelected("Work")
        advanceUntilIdle()
        val ids = (vm.searchResults.value as AutofillUnlockViewModel.SearchState.Loaded)
            .credentials.map { it.id }
        assertEquals(listOf("2"), ids)
    }

    @Test fun tag_selection_survives_process_death() = runTest(testDispatcher) {
        prefs.categoryFilterEnabled.value = true
        tags.tagsWithCounts.value = listOf(tagWithCount("Banking", 1))
        val vm = buildVm(
            parsed = parsed(webDomain = "chase.com"),
            seededSavedState = mapOf("autofill_selected_tag" to "Banking"),
        )
        assertEquals("Banking", vm.selectedTag.value)
    }

    @Test fun pref_off_clears_retained_tag_selection() = runTest(testDispatcher) {
        prefs.categoryFilterEnabled.value = true
        val vm = buildVm(
            parsed = parsed(webDomain = "chase.com"),
            seededSavedState = mapOf("autofill_selected_tag" to "Banking"),
        )
        advanceUntilIdle()
        assertEquals("Banking", vm.selectedTag.value)

        // User toggles the pref off: retained selection becomes meaningless.
        prefs.categoryFilterEnabled.value = false
        advanceUntilIdle()
        assertNull(vm.selectedTag.value)
    }

    @Test fun empty_query_with_active_tag_shows_all_tag_members_alphabetical() = runTest(testDispatcher) {
        prefs.categoryFilterEnabled.value = true
        val withTag = (1..12).map { n ->
            snap("$n", "Z${'a' + n - 1}", "u", "https://x$n.example.com", tags = listOf("Big"))
        }
        val outOfTag = snap("noise", "Out of tag", "u", "https://elsewhere.example.com", tags = listOf("Other"))
        snapshot.value = SnapshotState.Loaded(withTag + outOfTag)
        val vm = buildVm(parsed = parsed(webDomain = "x1.example.com"), startInSearch = true)
        vm.onSearchQueryChanged("")
        vm.onTagSelected("Big")
        advanceUntilIdle()
        val list = (vm.searchResults.value as AutofillUnlockViewModel.SearchState.Loaded).credentials
        assertEquals("All 12 in-tag entries, no 8-cap", 12, list.size)
        // Alphabetical by title, case-insensitive.
        assertEquals("Za", list.first().title)
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private fun buildVm(
        parsed: ParsedFields?,
        startInSearch: Boolean = false,
        seededSavedState: Map<String, Any?> = emptyMap(),
    ): AutofillUnlockViewModel {
        val saved = SavedStateHandle().also { h ->
            if (parsed != null) h[AutofillUnlockActivity.EXTRA_PARSED_FIELDS] = parsed
            h[AutofillUnlockActivity.EXTRA_START_IN_SEARCH] = startInSearch
            seededSavedState.forEach { (k, v) -> h[k] = v }
        }
        return AutofillUnlockViewModel(matcher, auth, snapshot, tags, prefs, testDispatcher, saved)
    }

    private fun parsed(
        webDomain: String?,
        pkg: String = "com.example",
    ): ParsedFields = ParsedFields(
        username = null,
        password = null,
        email = null,
        scenario = AutofillScenario.LOGIN,
        packageName = pkg,
        webDomain = webDomain,
    )

    /** Snapshot projection helper. Active-only by construction (no deletedAt). */
    private fun snap(
        id: String,
        title: String,
        username: String = "u",
        url: String = "",
        tags: List<String> = emptyList(),
        updatedAt: Long = 0L,
    ): SnapshotCredential = SnapshotCredential(
        id = id, title = title, username = username, url = url, tags = tags,
        isFavorite = false, type = CredentialType.LOGIN,
        createdAt = 0L, updatedAt = updatedAt, accessedAt = null, hasOtp = false,
    )

    /** Used only by [auth_lock_clears_matches_and_crossHostFor] via PackageMatcher. */
    private fun credential(
        id: String,
        title: String,
        username: String,
        url: String,
    ): Credential = Credential(
        id = id, title = title, username = username, password = "p",
        url = url, notes = "", otpParams = null,
        tags = emptyList(), customFields = emptyList(),
        createdAt = 0L, updatedAt = 0L,
        deletedAt = null,
    )

    private fun tagWithCount(name: String, count: Int): TagWithCount =
        TagWithCount(
            tag = Tag(name = name, color = 0, icon = "", isDefault = false),
            count = count,
        )

    private class FakeTagRepository : TagRepository {
        val tagsWithCounts = MutableStateFlow<List<TagWithCount>>(emptyList())

        override fun observeTags(): Flow<List<Tag>> =
            error("unused: VM only reads observeTagsWithCounts")
        override fun observeTagsWithCounts(): Flow<List<TagWithCount>> = tagsWithCounts
        override suspend fun getTags(): AppResult<List<Tag>> = error("unused")
        override suspend fun addTag(tag: Tag): AppResult<Unit> = error("unused")
        override suspend fun deleteTag(name: String): AppResult<Unit> = error("unused")
    }

    /**
     * Minimal preferences fake: the autofill VM only reads
     * `isAutofillCategoryFilterEnabled()` and
     * `isAutofillSaveUrlOnCrossHostEnabled()`. Everything else throws so any
     * accidental new dependency is loud rather than silent.
     */
    private class FakeAppPreferencesRepository : AppPreferencesRepository {
        val categoryFilterEnabled = MutableStateFlow(false)
        val saveUrlOnCrossHostEnabled = MutableStateFlow(false)
        override fun isAutofillCategoryFilterEnabled(): Flow<Boolean> = categoryFilterEnabled
        override suspend fun setAutofillCategoryFilterEnabled(enabled: Boolean) {
            categoryFilterEnabled.value = enabled
        }
        override fun isAutofillSaveUrlOnCrossHostEnabled(): Flow<Boolean> = saveUrlOnCrossHostEnabled
        override suspend fun setAutofillSaveUrlOnCrossHostEnabled(enabled: Boolean) {
            saveUrlOnCrossHostEnabled.value = enabled
        }

        override fun getThemeMode(): Flow<ThemeMode> = error("unused")
        override suspend fun setThemeMode(mode: ThemeMode) = error("unused")
        override fun isBiometricEnabled(): Flow<Boolean> = error("unused")
        override fun isScreenshotsEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setScreenshotsEnabled(enabled: Boolean) = error("unused")
        override fun getBackgroundLockTimeout(): Flow<BackgroundLockTimeout> = error("unused")
        override suspend fun setBackgroundLockTimeout(timeout: BackgroundLockTimeout) = error("unused")
        override fun getInactivityLockTimeout(): Flow<InactivityLockTimeout> = error("unused")
        override suspend fun setInactivityLockTimeout(timeout: InactivityLockTimeout) = error("unused")
        override fun isMasterPasswordRecheckEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setMasterPasswordRecheckEnabled(enabled: Boolean) = error("unused")
        override fun getMasterPasswordRecheckInterval(): Flow<MasterPasswordInterval> = error("unused")
        override suspend fun setMasterPasswordRecheckInterval(interval: MasterPasswordInterval) = error("unused")
        override fun getLastMasterPasswordTimestamp(): Flow<Long> = error("unused")
        override suspend fun setLastMasterPasswordTimestamp(timestamp: Long) = error("unused")
        override fun isShowFavourites(): Flow<Boolean> = error("unused")
        override suspend fun setShowFavourites(show: Boolean) = error("unused")
        override fun isShowPasskeys(): Flow<Boolean> = error("unused")
        override suspend fun setShowPasskeys(show: Boolean) = error("unused")
        override fun getCredentialSortOrder(): Flow<CredentialSortOrder> = error("unused")
        override suspend fun setCredentialSortOrder(order: CredentialSortOrder) = error("unused")
        override fun isHideTopBarOnScroll(): Flow<Boolean> = error("unused")
        override suspend fun setHideTopBarOnScroll(enabled: Boolean) = error("unused")
        override fun isNotesRenderMarkdownEnabled(): Flow<Boolean> = flowOf(true)
        override suspend fun setNotesRenderMarkdownEnabled(enabled: Boolean) = error("unused")
        override fun isVaultFooterVisible(): Flow<Boolean> = error("unused")
        override suspend fun setVaultFooterVisible(visible: Boolean) = error("unused")
        override fun getRecycleBinRetention(): Flow<RecycleBinRetention> = error("unused")
        override suspend fun setRecycleBinRetention(retention: RecycleBinRetention) = error("unused")
        override fun isRecycleBinEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setRecycleBinEnabled(enabled: Boolean) = error("unused")
        override fun isRestoreLastScreenOnUnlock(): Flow<Boolean> = error("unused")
        override suspend fun isRestoreLastScreenOnUnlockDirect(): Boolean = error("unused")
        override suspend fun setRestoreLastScreenOnUnlock(enabled: Boolean) = error("unused")
        override fun isAutofillEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setAutofillEnabled(enabled: Boolean) = error("unused")
        override fun getLockReasonContext(): Flow<String?> = error("unused")
        override suspend fun getLockReasonContextDirect(): String? = error("unused")
        override suspend fun setLockReasonContext(context: String?) = error("unused")
        override fun getAcknowledgedAttestationReason(): Flow<String?> = error("unused")
        override suspend fun setAcknowledgedAttestationReason(reason: String) = error("unused")
        override fun getBiometricUnlockGate(): Flow<BiometricUnlockGate> = error("unused")
        override fun isSyncEnabled(): Flow<Boolean> = flowOf(false)
        override suspend fun setSyncEnabled(enabled: Boolean) = Unit
        override fun getSyncLocationUri(): Flow<String?> = flowOf(null)
        override suspend fun setSyncLocationUri(uri: String?) = Unit
        override fun isSyncCompletionNotificationEnabled(): Flow<Boolean> = flowOf(false)
        override suspend fun setSyncCompletionNotificationEnabled(enabled: Boolean) = Unit
        override fun getSyncLastSuccessAt(): Flow<Long> = flowOf(0L)
        override suspend fun setSyncLastSuccessAt(timestamp: Long) = Unit
        override suspend fun getSyncGateDirect(): com.roufsyed.onekey.core.domain.repository.SyncGate =
            com.roufsyed.onekey.core.domain.repository.SyncGate(enabled = false, locationUri = null)
    }

    private class FakeAuthRepository : AuthRepository {
        val unlocked = MutableStateFlow(false)
        override fun isUnlocked(): Flow<Boolean> = unlocked

        override fun isSetupComplete(): Flow<Boolean> = flowOf(true)
        override suspend fun setupMasterPassword(password: CharArray): AppResult<Unit> = error("unused")
        override suspend fun setupMasterPasswordWithSecretKey(
            password: CharArray,
            secretKey: ByteArray,
        ): AppResult<Unit> = error("unused")
        override suspend fun setupMasterPasswordOptingOutOfSecretKey(
            password: CharArray,
        ): AppResult<Unit> = error("unused")
        override suspend fun setupWithSecretKeyFromBackup(
            password: CharArray,
            secretKey: ByteArray,
        ): AppResult<Unit> = error("unused")
        override suspend fun unlockWithPassword(password: CharArray): AppResult<Unit> = error("unused")
        override suspend fun unlockWithPin(pin: CharArray): AppResult<Unit> = error("unused")
        override suspend fun unlockWithBiometric(): AppResult<Unit> = error("unused")
        override suspend fun verifyPin(pin: CharArray): AppResult<Unit> = error("unused")
        override suspend fun verifyMasterPassword(password: CharArray): AppResult<Unit> = error("unused")
        override suspend fun setupPin(pin: CharArray): AppResult<Unit> = error("unused")
        override suspend fun enableBiometricUnlock(password: CharArray): AppResult<Unit> = error("unused")
        override suspend fun disableBiometricUnlock(): AppResult<AuthRepository.QuickCopyRemoval> = error("unused")
        override suspend fun removePinWithPassword(password: CharArray): AppResult<AuthRepository.QuickCopyRemoval> =
            error("unused")
        override suspend fun changePassword(oldPassword: CharArray, newPassword: CharArray): AppResult<Unit> = error("unused")
        override suspend fun lock(): AppResult<Unit> = error("unused")
        override fun isPinSetup(): Flow<Boolean> = flowOf(false)
        override suspend fun resetPin(): AppResult<Unit> = error("unused")
        override suspend fun resetVault(): AppResult<Unit> = error("unused")
        override suspend fun clearAll(): AppResult<Unit> = error("unused")
        override fun observeActiveKdfPreset(): Flow<com.roufsyed.onekey.core.security.KdfPreset> = error("unused")
        override fun observeActiveKdfCustomParams(): Flow<Pair<Int, Int>?> = error("unused")
        override suspend fun activeKdfParams(): com.roufsyed.onekey.core.security.KdfParams = error("unused")
        override suspend fun isSecretKeyEnabled(): Boolean = error("unused")
        override fun observeIsSecretKeyEnabled(): Flow<Boolean> = error("unused")
        override fun observeSecretKeyOptedOut(): Flow<Boolean> = error("unused")
        override fun needsPasswordCopy(): Flow<Boolean> = error("unused")
    }

    /**
     * Only [PackageMatcher.findMatches] consumes this fake post-PR2. The VM
     * itself no longer holds a [CredentialRepository] reference. `allCredentials`
     * is the seed for the exact-host matcher path; everything else throws.
     */
    private class FakeCredentialRepository : CredentialRepository {
        var allCredentials: List<Credential> = emptyList()

        override suspend fun getAllCredentials(): AppResult<List<Credential>> =
            AppResult.Success(allCredentials)

        override fun observeCredential(id: String): Flow<Credential?> = error("unused")
        override fun observeCredentialIncludingDeleted(id: String): Flow<Credential?> = error("unused")
        override suspend fun getCredential(id: String): AppResult<Credential> = error("unused")
        override suspend fun getForUpdate(id: String): AppResult<EditableCredential> = error("unused")
        override suspend fun saveIfUnchanged(credential: Credential, revision: EntryRevision): AppResult<ConditionalSaveResult> = error("unused")
        override suspend fun saveCredential(credential: Credential): AppResult<Unit> = error("unused")
        override suspend fun deleteCredential(id: String): AppResult<Unit> = error("unused")
        override suspend fun hardDeleteCredential(id: String): AppResult<Unit> = error("unused")
        override suspend fun restoreCredential(id: String): AppResult<Unit> = error("unused")
        override suspend fun purgeFromRecycleBin(id: String): AppResult<Unit> = error("unused")
        override suspend fun emptyRecycleBin(): AppResult<Int> = error("unused")
        override suspend fun purgeRecycleBinOlderThan(cutoff: Long): AppResult<Int> = error("unused")
        override fun observeRecycleBin(): Flow<List<Credential>> = flowOf(emptyList())
        override fun observeRecycleBinCount(): Flow<Int> = flowOf(0)
        override suspend fun getAllInRecycleBin(): AppResult<List<Credential>> = error("unused")
        override suspend fun importCredentials(credentials: List<Credential>): AppResult<Int> = error("unused")
        override fun observeCount(): Flow<Int> = flowOf(0)
        override fun observeCountForTag(tag: String): Flow<Int> = flowOf(0)
        override fun observeFavoriteCount(): Flow<Int> = flowOf(0)
        override fun observeUncategorisedCount(): Flow<Int> = flowOf(0)
        override fun observeFavorites(): Flow<List<Credential>> = flowOf(emptyList())
        override fun observeCredentials(query: String, tag: String, sortOrder: CredentialSortOrder): Flow<List<Credential>> = flowOf(emptyList())
        override fun observeFavoritesSorted(sortOrder: CredentialSortOrder): Flow<List<Credential>> = flowOf(emptyList())
        override fun observeRotatingOtp(): Flow<List<Credential>> = flowOf(emptyList())
        override fun observeHotpEntries(): Flow<List<Credential>> = flowOf(emptyList())
        override suspend fun incrementHotpCounter(credentialId: String): AppResult<Long?> = error("unused")
        override suspend fun toggleFavorite(id: String, isFavorite: Boolean): AppResult<Unit> = error("unused")
        override suspend fun deleteAllCredentials(): AppResult<Unit> = error("unused")
        override suspend fun markAccessed(id: String): AppResult<Unit> = error("unused")
    }
}
