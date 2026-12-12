package com.roufsyed.onekey.feature.vault.presentation.movepasskey

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.data.snapshot.SnapshotState
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.CombineCommit
import com.roufsyed.onekey.core.domain.model.CombineCommitResult
import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.CredentialSortOrder
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyMoveResult
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.CombineRepository
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import com.roufsyed.onekey.core.domain.usecase.MovePasskeyUseCase
import com.roufsyed.onekey.core.domain.usecase.PasskeyMoveOutcome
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.filterNotNull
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

/** Moving one passkey: the picker, the checks, the lock, and the outcome outliving the screen (plan section 7). */
@OptIn(ExperimentalCoroutinesApi::class)
class MovePasskeyViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val passkeys = Passkeys()
    private val repo = MoveRepository(passkeys.inner)
    private val migrating = MutableStateFlow(false)
    private val auth = Auth()
    private val messages = AppMessageCenter()
    private val snapshot = MutableStateFlow<SnapshotState>(
        SnapshotState.Loaded(
            listOf(
                row("s", "github.com", url = "https://github.com"),
                row("t", "GitHub work", url = "https://github.com/login"),
                row("n", "Recovery codes", type = CredentialType.SECURE_NOTE),
                row("c", "Visa", type = CredentialType.CREDIT_CARD),
                row("g", "Gists", url = "https://gist.github.com"),
            ),
        ),
    )
    private val appScope = CoroutineScope(SupervisorJob() + dispatcher)

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After fun tearDown() {
        appScope.cancel()
        Dispatchers.resetMain()
    }

    @Test fun the_picker_offers_every_other_entry_with_the_passkey_site_first() = runTest(dispatcher) {
        val vm = newViewModel()
        val content = (vm.picker.value as EntryPickerState.Ready).content
        assertEquals(listOf("t"), content.matches.map { it.id })
        assertEquals("any type, never the entry it is on", setOf("t", "n", "c", "g"), content.all.map { it.id }.toSet())

        vm.setQuery("visa")
        runCurrent()
        val found = (vm.picker.value as EntryPickerState.Ready).content
        assertEquals(listOf("c"), found.all.map { it.id })
        assertEquals("no type is hidden", 0, found.hiddenByType)
    }

    @Test fun a_vault_too_large_for_the_list_cannot_be_picked_from() = runTest(dispatcher) {
        snapshot.value = SnapshotState.Bypassed
        val vm = newViewModel()
        assertEquals(EntryPickerState.TooLarge, vm.picker.value)
    }

    @Test fun picking_opens_the_confirmation_naming_the_passkey_and_the_entry() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("s")
        runCurrent()
        assertNull("the entry it is on is no target", vm.state.value.pendingTargetId)

        vm.pick("t")
        runCurrent()
        val confirm = vm.confirm.value!!
        assertEquals("t", confirm.targetId)
        assertEquals(
            "The passkey for octocat on github.com moves to \"GitHub work\" (ann@example.com). " +
                "It signs in exactly as before; nothing changes on the site.",
            confirm.text,
        )
        assertTrue(confirm.canMove)

        vm.cancel()
        runCurrent()
        assertNull(vm.confirm.value)
        assertTrue(repo.moves.isEmpty())
    }

    @Test fun move_waits_for_the_target_passkeys_and_refuses_a_second_copy() = runTest(dispatcher) {
        passkeys.inner.save(passkey("copy", "t"))
        passkeys.targetGate = CompletableDeferred()
        val vm = newViewModel()
        vm.pick("t")
        runCurrent()
        assertFalse("not read yet", vm.confirm.value!!.checked)
        vm.move()
        runCurrent()
        assertTrue(repo.moves.isEmpty())

        passkeys.targetGate!!.complete(Unit)
        runCurrent()
        assertEquals("\"GitHub work\" already holds this passkey.", vm.confirm.value!!.blocker)
        vm.move()
        runCurrent()
        assertTrue(repo.moves.isEmpty())
        assertEquals(MoveStep.PICKING, vm.state.value.step)
    }

    @Test fun moving_writes_once_and_closes_with_the_entry_it_moved_to() = runTest(dispatcher) {
        val vm = newViewModel()
        val moved = inFront(vm)
        vm.pick("t")
        runCurrent()
        val gate = CompletableDeferred<Unit>().also { repo.gate = it }

        vm.move()
        vm.move()
        runCurrent()
        assertEquals(MoveStep.MOVING, vm.state.value.step)
        assertNull("the confirmation closes", vm.state.value.pendingTargetId)
        vm.pick("g")
        runCurrent()
        assertNull("picking waits", vm.state.value.pendingTargetId)

        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(Triple("p", "s", "t")), repo.moves)
        assertEquals(MoveStep.DONE, vm.state.value.step)
        assertEquals(listOf("t"), moved)
        assertNull("taken", vm.ended.value)
        assertTrue("shown by the screen, not at the app root", messages.pending.value.isEmpty())
    }

    @Test fun a_move_that_did_not_happen_stays_on_the_picker_with_the_reason() = runTest(dispatcher) {
        val vm = newViewModel()
        val moved = inFront(vm)
        repo.result = PasskeyMoveResult.CHANGED
        vm.pick("t")
        runCurrent()
        vm.move()
        runCurrent()
        assertEquals(MoveStep.PICKING, vm.state.value.step)
        assertEquals("This passkey or one of the entries changed. Nothing was moved.", vm.state.value.notice)

        repo.result = PasskeyMoveResult.FAILED
        vm.pick("t")
        runCurrent()
        assertNull("picking again clears the reason", vm.state.value.notice)
        vm.move()
        runCurrent()
        assertEquals("Couldn't move this passkey. Nothing was moved.", vm.state.value.notice)

        migrating.value = true
        vm.pick("t")
        runCurrent()
        vm.move()
        runCurrent()
        assertEquals("1Key is still updating your vault. Try again in a moment.", vm.state.value.notice)
        assertEquals("the refusal while converting never reaches the vault", 2, repo.moves.size)
        assertTrue(moved.isEmpty())
        assertTrue(messages.pending.value.isEmpty())
    }

    @Test fun a_reason_waits_until_the_screen_is_in_front() = runTest(dispatcher) {
        val vm = newViewModel()
        repo.result = PasskeyMoveResult.CHANGED
        vm.pick("t")
        runCurrent()
        vm.move()
        runCurrent()
        assertEquals("not shown while the screen is away", MoveStep.MOVING, vm.state.value.step)
        assertNull(vm.state.value.notice)

        inFront(vm)
        runCurrent()
        assertEquals(MoveStep.PICKING, vm.state.value.step)
        assertEquals("This passkey or one of the entries changed. Nothing was moved.", vm.state.value.notice)
        assertTrue(messages.pending.value.isEmpty())
    }

    @Test fun a_reason_never_shown_goes_to_the_app_root_when_a_lock_closes_the_screen() = runTest(dispatcher) {
        val store = ViewModelStore()
        val vm = newViewModel(store)
        repo.result = PasskeyMoveResult.CHANGED
        vm.pick("t")
        runCurrent()
        // It ends while 1Key is in the background; then the vault locks and the lock clears the screens.
        vm.move()
        runCurrent()
        auth.unlocked.value = false
        runCurrent()

        store.clear()
        assertEquals(listOf(AppMessage.PasskeyMoveEnded(PasskeyMoveOutcome.CHANGED, "t")), messages.pending.value)
    }

    @Test fun a_screen_that_leaves_the_front_as_the_move_ends_loses_nothing() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("t")
        runCurrent()
        val taken = mutableListOf<MoveEnded>()
        val front = backgroundScope.launch { vm.ended.filterNotNull().collect { taken += it; vm.taken(it) } }
        vm.move()
        front.cancel()
        runCurrent()
        assertTrue(taken.isEmpty())
        assertEquals("still waiting for the screen", MoveEnded(PasskeyMoveOutcome.MOVED, "t"), vm.ended.value)

        val moved = inFront(vm)
        runCurrent()
        assertEquals(listOf("t"), moved)
    }

    @Test fun only_an_outcome_on_offer_can_be_taken() = runTest(dispatcher) {
        val vm = newViewModel()
        repo.result = PasskeyMoveResult.CHANGED
        vm.pick("t")
        runCurrent()
        vm.move()
        runCurrent()
        val offered = checkNotNull(vm.ended.value)
        auth.unlocked.value = false
        runCurrent()

        // The screen read it just before the lock took it back.
        vm.taken(offered)
        assertEquals("nothing shows under the lock", MoveStep.MOVING, vm.state.value.step)
        assertNull(vm.state.value.notice)
        auth.unlocked.value = true
        runCurrent()
        assertEquals("on offer again after unlock", offered, vm.ended.value)
    }

    @Test fun a_lock_closes_the_confirmation_for_good() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("t")
        runCurrent()
        auth.unlocked.value = false
        runCurrent()
        assertNull(vm.state.value.pendingTargetId)
        vm.pick("t")
        vm.move()
        runCurrent()
        assertNull("nothing is picked while locked", vm.state.value.pendingTargetId)

        auth.unlocked.value = true
        runCurrent()
        assertNull("it does not open again after unlock", vm.state.value.pendingTargetId)
        assertTrue(repo.moves.isEmpty())
    }

    @Test fun a_move_that_ends_while_locked_closes_the_screen_after_unlock() = runTest(dispatcher) {
        val vm = newViewModel()
        val moved = inFront(vm)
        vm.pick("t")
        runCurrent()
        val gate = CompletableDeferred<Unit>().also { repo.gate = it }
        vm.move()
        runCurrent()

        auth.unlocked.value = false
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals("the move itself does not wait", listOf(Triple("p", "s", "t")), repo.moves)
        assertTrue("nothing navigates while locked", moved.isEmpty())

        auth.unlocked.value = true
        runCurrent()
        assertEquals(listOf("t"), moved)
        assertTrue(messages.pending.value.isEmpty())
    }

    @Test fun an_outcome_not_taken_before_a_lock_waits_through_it() = runTest(dispatcher) {
        val vm = newViewModel()
        vm.pick("t")
        runCurrent()
        // The screen is in the background, so nothing takes the outcome.
        vm.move()
        runCurrent()
        assertEquals(MoveEnded(PasskeyMoveOutcome.MOVED, "t"), vm.ended.value)
        auth.unlocked.value = false
        runCurrent()
        assertNull("taken back by the lock", vm.ended.value)

        val moved = inFront(vm)
        runCurrent()
        assertTrue(moved.isEmpty())
        auth.unlocked.value = true
        runCurrent()
        assertEquals(listOf("t"), moved)
    }

    @Test fun a_move_that_ends_after_the_screen_is_gone_shows_at_the_app_root() = runTest(dispatcher) {
        endAfterTheScreenIsGone()
        assertEquals(listOf(Triple("p", "s", "t")), repo.moves)
        assertEquals(listOf(AppMessage.PasskeyMoveEnded(PasskeyMoveOutcome.MOVED, "t")), messages.pending.value)
    }

    @Test fun a_move_that_fails_after_the_screen_is_gone_says_so_at_the_app_root() = runTest(dispatcher) {
        repo.result = PasskeyMoveResult.CHANGED
        endAfterTheScreenIsGone()
        assertEquals(listOf(AppMessage.PasskeyMoveEnded(PasskeyMoveOutcome.CHANGED, "t")), messages.pending.value)
    }

    private suspend fun TestScope.endAfterTheScreenIsGone() {
        val store = ViewModelStore()
        val vm = newViewModel(store)
        vm.pick("t")
        runCurrent()
        val gate = CompletableDeferred<Unit>().also { repo.gate = it }
        vm.move()
        runCurrent()

        store.clear()
        assertTrue("nothing is posted before the move ends", messages.pending.value.isEmpty())
        gate.complete(Unit)
        runCurrent()
    }

    @Test fun an_outcome_held_through_a_lock_goes_to_the_app_root_when_the_lock_closes_the_screen() = runTest(dispatcher) {
        val store = ViewModelStore()
        val vm = newViewModel(store)
        vm.pick("t")
        runCurrent()
        val gate = CompletableDeferred<Unit>().also { repo.gate = it }
        vm.move()
        runCurrent()
        auth.unlocked.value = false
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        store.clear()
        assertEquals(listOf(AppMessage.PasskeyMoveEnded(PasskeyMoveOutcome.MOVED, "t")), messages.pending.value)
    }

    @Test fun an_outcome_never_taken_goes_to_the_app_root_when_the_screen_closes() = runTest(dispatcher) {
        val store = ViewModelStore()
        val vm = newViewModel(store)
        vm.pick("t")
        runCurrent()
        vm.move()
        runCurrent()

        store.clear()
        assertEquals(listOf(AppMessage.PasskeyMoveEnded(PasskeyMoveOutcome.MOVED, "t")), messages.pending.value)
    }

    @Test fun an_outcome_the_screen_showed_is_not_shown_again() = runTest(dispatcher) {
        val store = ViewModelStore()
        val vm = newViewModel(store)
        val moved = inFront(vm)
        vm.pick("t")
        runCurrent()
        vm.move()
        runCurrent()
        assertEquals(listOf("t"), moved)

        store.clear()
        assertTrue(messages.pending.value.isEmpty())
    }

    @Test fun a_passkey_no_longer_in_this_entry_is_gone() = runTest(dispatcher) {
        val vm = newViewModel()
        assertTrue(vm.passkey.value is MovedPasskey.Ready)

        passkeys.inner.save(passkey("p", "elsewhere"))
        runCurrent()
        assertEquals(MovedPasskey.Gone, vm.passkey.value)

        passkeys.inner.save(passkey("p", "s"))
        runCurrent()
        assertTrue(vm.passkey.value is MovedPasskey.Ready)

        passkeys.inner.deleteById("p")
        runCurrent()
        assertEquals(MovedPasskey.Gone, vm.passkey.value)
    }

    @Test fun a_passkey_missing_from_a_list_read_while_locked_is_not_gone() = runTest(dispatcher) {
        val vm = newViewModel()
        passkeys.listsHidden.value = true
        runCurrent()
        assertEquals(MovedPasskey.Loading, vm.passkey.value)
        assertEquals(EntryPickerState.Loading, vm.picker.value)

        passkeys.listsHidden.value = false
        runCurrent()
        assertTrue(vm.passkey.value is MovedPasskey.Ready)
    }

    private suspend fun TestScope.newViewModel(store: ViewModelStore? = null): MovePasskeyViewModel {
        if ((passkeys.inner.ownerOf("p") as AppResult.Success).data == null) passkeys.inner.save(passkey("p", "s"))
        val built = MovePasskeyViewModel(
            savedStateHandle = SavedStateHandle(
                mapOf(MovePasskeyViewModel.CREDENTIAL_ID_ARG to "s", MovePasskeyViewModel.PASSKEY_ID_ARG to "p"),
            ),
            movePasskey = MovePasskeyUseCase(repo, migrating),
            passkeyRepository = passkeys,
            messageCenter = messages,
            appScope = appScope,
            snapshotState = snapshot,
            filterDispatcher = dispatcher,
            preferences = Prefs(),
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
            )[MovePasskeyViewModel::class.java]
        }
        // What the screen collects while it shows.
        backgroundScope.launch { vm.passkey.collect {} }
        backgroundScope.launch { vm.picker.collect {} }
        backgroundScope.launch { vm.confirm.collect {} }
        runCurrent()
        return vm
    }

    /** The screen while it is in front: it takes each outcome, closing for a move. Gives the entries it closed for. */
    private fun TestScope.inFront(vm: MovePasskeyViewModel): List<String> {
        val moved = mutableListOf<String>()
        backgroundScope.launch {
            vm.ended.filterNotNull().collect { ended ->
                if (ended.outcome == PasskeyMoveOutcome.MOVED) moved += ended.targetId
                vm.taken(ended)
            }
        }
        return moved
    }

    /** The real list flows read nothing while locked; [listsHidden] does that. [targetGate] holds back entry "t"'s first read. */
    private class Passkeys(val inner: FakePasskeyRepository = FakePasskeyRepository()) : PasskeyRepository by inner {
        val listsHidden = MutableStateFlow(false)
        var targetGate: CompletableDeferred<Unit>? = null

        override fun observeForCredential(credentialId: String): Flow<List<PasskeySummary>> {
            val gate = targetGate
            val read = inner.observeForCredential(credentialId)
            val gated = if (credentialId == "t" && gate != null) flow { gate.await(); emitAll(read) } else read
            return combine(listsHidden, gated) { hidden, list -> if (hidden) emptyList() else list }
        }
    }

    /** The guarded move: records each call, and on MOVED moves the passkey in [passkeys]. */
    private class MoveRepository(private val passkeys: FakePasskeyRepository) : CombineRepository {
        var result = PasskeyMoveResult.MOVED
        var gate: CompletableDeferred<Unit>? = null
        val moves = mutableListOf<Triple<String, String, String>>()

        override suspend fun load(survivorId: String, absorbedId: String): AppResult<CombineSource> = error("unused")

        override suspend fun commit(request: CombineCommit): CombineCommitResult = error("unused")

        override suspend fun movePasskey(passkeyId: String, fromCredentialId: String, toCredentialId: String): PasskeyMoveResult {
            gate?.await()
            moves += Triple(passkeyId, fromCredentialId, toCredentialId)
            if (result == PasskeyMoveResult.MOVED) passkeys.save(passkey(passkeyId, toCredentialId))
            return result
        }
    }

    private class Prefs : AppPreferencesRepository by unused() {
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

        /** Every passkey here has the same WebAuthn id, so a second one on an entry is a copy. */
        fun passkey(id: String, credentialId: String) = Passkey(
            id = id,
            credentialId = credentialId,
            rpId = "github.com",
            rpName = "GitHub",
            userName = "octocat",
            userDisplayName = "",
            userHandle = byteArrayOf(1),
            webauthnCredentialId = ByteArray(16) { 7 },
            privateKeyPkcs8 = ByteArray(4),
            prfSecret = null,
            origin = PasskeyOrigin.Browser("https://github.com"),
            createdAt = 0L,
            lastUsedAt = null,
            backedUpAt = null,
        )

        fun row(id: String, title: String, type: CredentialType = CredentialType.LOGIN, url: String = "") = SnapshotCredential(
            id = id,
            title = title,
            username = "ann@example.com",
            url = url,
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
