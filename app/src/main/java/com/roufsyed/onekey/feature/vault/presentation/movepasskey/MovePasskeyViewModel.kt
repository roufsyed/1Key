package com.roufsyed.onekey.feature.vault.presentation.movepasskey

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.data.snapshot.SnapshotState
import com.roufsyed.onekey.core.di.ApplicationScope
import com.roufsyed.onekey.core.di.DefaultDispatcher
import com.roufsyed.onekey.core.di.SnapshotStateFlow
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.CredentialSortOrder
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import com.roufsyed.onekey.core.domain.usecase.MovePasskeyUseCase
import com.roufsyed.onekey.core.domain.usecase.PasskeyMoveOutcome
import com.roufsyed.onekey.core.presentation.message.AppMessage
import com.roufsyed.onekey.core.presentation.message.AppMessageCenter
import com.roufsyed.onekey.core.presentation.message.PasskeyMoveMessages
import com.roufsyed.onekey.feature.vault.presentation.picker.EntryPickerState
import com.roufsyed.onekey.feature.vault.presentation.picker.PasskeyMatchRule
import com.roufsyed.onekey.feature.vault.presentation.picker.entryPickerContent
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

enum class MoveStep {
    /** Choosing the entry; the confirmation is open once one is picked. */
    PICKING,

    /** The move is being written. Picking and Back wait. */
    MOVING,

    /** Moved; the screen closes. */
    DONE,
}

/** The passkey being moved, as this screen sees it. */
sealed interface MovedPasskey {
    data object Loading : MovedPasskey

    data class Ready(val summary: PasskeySummary) : MovedPasskey

    /** It is no longer on the entry the move started from. */
    data object Gone : MovedPasskey
}

data class MovePasskeyUiState(
    val step: MoveStep = MoveStep.PICKING,
    /** The picker's search text. */
    val query: String = "",
    /** Why the last move did not happen, shown above the picker. */
    val notice: String? = null,
    /** The entry picked. The confirmation is open while it is set. */
    val pendingTargetId: String? = null,
)

/** How a move ended: [targetId] is the entry the passkey was moving to. */
data class MoveEnded(val outcome: PasskeyMoveOutcome, val targetId: String)

/** The confirmation for moving the passkey into one entry. */
data class MoveConfirm(
    val targetId: String,
    val text: String,
    /** False until the target's passkeys are read; Move waits for it. */
    val checked: Boolean,
    /** Why Move is disabled: the target already holds this passkey. */
    val blocker: String?,
    /** The target will hold more than one passkey for this account. */
    val warning: String?,
) {
    val canMove: Boolean get() = checked && blocker == null
}

/**
 * The confirmation for moving [moved] into [target], whose passkeys are
 * [targetPasskeys] (null until read). The WebAuthn ids are encrypted, so these
 * checks run here, not in SQL: the same WebAuthn id blocks the move, because
 * a second identical copy adds nothing; the same site (ignoring case) and user
 * name only warns.
 */
internal fun moveConfirm(moved: PasskeySummary, target: SnapshotCredential, targetPasskeys: List<PasskeySummary>?): MoveConfirm {
    val held = targetPasskeys.orEmpty()
    val sameKey = held.any { it.webauthnCredentialId.contentEquals(moved.webauthnCredentialId) }
    val sameAccount = held.count { it.rpId.equals(moved.rpId, ignoreCase = true) && it.userName == moved.userName }
    return MoveConfirm(
        targetId = target.id,
        text = MovePasskeyTexts.confirm(moved.userName, moved.rpId, target.title, target.username),
        checked = targetPasskeys != null,
        blocker = if (sameKey) MovePasskeyTexts.alreadyHolds(target.title) else null,
        warning = if (!sameKey && sameAccount > 0) {
            MovePasskeyTexts.sameAccount(target.title, sameAccount + 1, moved.userName, moved.rpId)
        } else {
            null
        },
    )
}

/**
 * Moves one passkey from the entry the user started on to one they pick. Any
 * active entry of any type can take it. The move runs in the application
 * scope, so it completes even if this view model is cleared. Its outcome is
 * shown exactly once: by this screen, which takes it only while it is in
 * front, or by the app-root snackbar when the screen is gone before taking it,
 * for example after a lock took the user back to the vault list.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class MovePasskeyViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val movePasskey: MovePasskeyUseCase,
    private val passkeyRepository: PasskeyRepository,
    private val messageCenter: AppMessageCenter,
    @ApplicationScope private val appScope: CoroutineScope,
    @SnapshotStateFlow snapshotState: StateFlow<@JvmSuppressWildcards SnapshotState>,
    @DefaultDispatcher filterDispatcher: CoroutineDispatcher,
    preferences: AppPreferencesRepository,
    authRepository: AuthRepository,
) : ViewModel() {

    private val sourceId: String = checkNotNull(savedStateHandle.get<String>(CREDENTIAL_ID_ARG))
    private val passkeyId: String = checkNotNull(savedStateHandle.get<String>(PASSKEY_ID_ARG))

    private val _state = MutableStateFlow(MovePasskeyUiState())
    val state: StateFlow<MovePasskeyUiState> = _state.asStateFlow()

    private val _ended = MutableStateFlow<MoveEnded?>(null)

    /**
     * A move that ended and that the screen has not taken yet. The screen
     * takes it with [taken], and only while it is in front: a move closes it,
     * anything else shows its reason. It is set only while the vault is
     * unlocked; a lock takes it back until unlock. It stays here until taken,
     * so a screen that leaves the front at the wrong moment never loses it,
     * and one never taken goes to the app-root snackbar when this view model
     * is cleared.
     */
    val ended: StateFlow<MoveEnded?> = _ended.asStateFlow()

    /**
     * The passkey, read from its entry. A list read while locked has no
     * passkeys, so a passkey missing from it is gone only when the passkey
     * itself now has another owner or none.
     */
    val passkey: StateFlow<MovedPasskey> = passkeyRepository.observeForCredential(sourceId)
        .mapLatest { passkeys ->
            passkeys.firstOrNull { it.id == passkeyId }?.let { MovedPasskey.Ready(it) }
                ?: when (val owner = passkeyRepository.ownerOf(passkeyId)) {
                    is AppResult.Success -> if (owner.data == sourceId) MovedPasskey.Loading else MovedPasskey.Gone
                    is AppResult.Error -> MovedPasskey.Loading
                }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MovedPasskey.Loading)

    private val rpId: Flow<String?> = passkey.map { (it as? MovedPasskey.Ready)?.summary?.rpId }.distinctUntilChanged()

    val picker: StateFlow<EntryPickerState> = combine(
        snapshotState,
        _state.map { it.query }.distinctUntilChanged(),
        preferences.getCredentialSortOrder(),
        rpId,
    ) { snapshot, query, sortOrder, rpId -> pickerState(snapshot, query, sortOrder, rpId) }
        .flowOn(filterDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), EntryPickerState.Loading)

    private class TargetPasskeys(val targetId: String, val passkeys: List<PasskeySummary>?)

    private val targetPasskeys: Flow<TargetPasskeys?> = _state.map { it.pendingTargetId }
        .distinctUntilChanged()
        .flatMapLatest { targetId ->
            if (targetId == null) {
                flowOf(null)
            } else {
                passkeyRepository.observeForCredential(targetId)
                    .map<List<PasskeySummary>, TargetPasskeys?> { TargetPasskeys(targetId, it) }
                    .onStart { emit(TargetPasskeys(targetId, passkeys = null)) }
            }
        }

    /** The open confirmation; null while none is open or the passkey or the entry picked is not read. */
    val confirm: StateFlow<MoveConfirm?> = combine(targetPasskeys, snapshotState, passkey) { target, snapshot, moved ->
        val summary = (moved as? MovedPasskey.Ready)?.summary ?: return@combine null
        val pending = target ?: return@combine null
        val entry = (snapshot as? SnapshotState.Loaded)?.credentials?.firstOrNull { it.id == pending.targetId }
            ?: return@combine null
        moveConfirm(summary, entry, pending.passkeys)
    }
        .flowOn(filterDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private var unlocked = false
    private var cleared = false

    /** An outcome that arrived while the vault was locked, or one the screen had not taken when it locked. */
    private var held: MoveEnded? = null

    init {
        authRepository.isUnlocked()
            .distinctUntilChanged()
            .onEach { isUnlocked ->
                unlocked = isUnlocked
                if (isUnlocked) offerHeld() else locked()
            }
            .launchIn(viewModelScope)
    }

    fun setQuery(query: String) {
        _state.update { it.copy(query = query) }
    }

    /** Opens the confirmation for moving into [targetId]. */
    fun pick(targetId: String) {
        if (!unlocked || targetId == sourceId || _state.value.step != MoveStep.PICKING) return
        _state.update { it.copy(pendingTargetId = targetId, notice = null) }
    }

    fun cancel() {
        _state.update { it.copy(pendingTargetId = null) }
    }

    /** Moves the passkey into the entry being confirmed, when its checks allow it. A second tap does nothing. */
    fun move() {
        val current = _state.value
        val confirm = confirm.value
        if (!unlocked || current.step != MoveStep.PICKING) return
        if (confirm == null || confirm.targetId != current.pendingTargetId || !confirm.canMove) return
        val targetId = confirm.targetId
        _state.update { it.copy(step = MoveStep.MOVING, pendingTargetId = null) }
        appScope.launch {
            val outcome = try {
                movePasskey(passkeyId, sourceId, targetId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PasskeyMoveOutcome.FAILED
            }
            // Handed over on the main thread, where this view model's state and
            // its clearing live, so the outcome goes to exactly one place.
            withContext(Dispatchers.Main.immediate) { arrived(MoveEnded(outcome, targetId)) }
        }
    }

    /**
     * The screen, in front, showed [ended]: it closed for a move, and for
     * anything else the reason now shows above the picker.
     */
    fun taken(ended: MoveEnded) {
        if (_ended.value != ended) return
        _ended.value = null
        if (ended.outcome != PasskeyMoveOutcome.MOVED) {
            _state.update { it.copy(step = MoveStep.PICKING, notice = noticeFor(ended.outcome)) }
        }
    }

    private fun arrived(ended: MoveEnded) {
        when {
            cleared -> postToAppRoot(ended)
            !unlocked -> held = ended
            else -> offer(ended)
        }
    }

    private fun offer(ended: MoveEnded) {
        if (ended.outcome == PasskeyMoveOutcome.MOVED) _state.update { it.copy(step = MoveStep.DONE) }
        _ended.value = ended
    }

    private fun locked() {
        // The confirmation never stays open, or opens again, across a lock.
        _state.update { it.copy(pendingTargetId = null) }
        // An outcome the screen has not taken waits for unlock, so nothing navigates while locked.
        _ended.value?.let { untaken ->
            held = untaken
            _ended.value = null
        }
    }

    private fun offerHeld() {
        val waiting = held ?: return
        held = null
        offer(waiting)
    }

    private fun postToAppRoot(ended: MoveEnded) {
        messageCenter.post(AppMessage.PasskeyMoveEnded(ended.outcome, ended.targetId))
    }

    override fun onCleared() {
        cleared = true
        // An outcome the screen never took goes to the app root instead; a
        // move still running posts its own when it ends.
        val untaken = held ?: _ended.value
        held = null
        _ended.value = null
        untaken?.let(::postToAppRoot)
    }

    private fun pickerState(snapshot: SnapshotState, query: String, sortOrder: CredentialSortOrder, rpId: String?): EntryPickerState =
        when (snapshot) {
            SnapshotState.Locked, SnapshotState.Loading -> EntryPickerState.Loading
            SnapshotState.Bypassed -> EntryPickerState.TooLarge
            is SnapshotState.Loaded -> if (rpId == null) {
                EntryPickerState.Loading
            } else {
                EntryPickerState.Ready(
                    entryPickerContent(
                        credentials = snapshot.credentials,
                        anchorId = sourceId,
                        query = query,
                        sortOrder = sortOrder,
                        // Sign-in ignores the type, and every type shows its passkeys.
                        canPick = { true },
                        matchRule = PasskeyMatchRule(rpId),
                    ),
                )
            }
        }

    private fun noticeFor(outcome: PasskeyMoveOutcome): String? = when (outcome) {
        PasskeyMoveOutcome.MOVED -> null
        PasskeyMoveOutcome.CHANGED -> PasskeyMoveMessages.CHANGED
        PasskeyMoveOutcome.NOT_READY -> PasskeyMoveMessages.NOT_READY
        PasskeyMoveOutcome.FAILED -> PasskeyMoveMessages.FAILED
    }

    companion object {
        const val CREDENTIAL_ID_ARG = "credentialId"
        const val PASSKEY_ID_ARG = "passkeyId"
    }
}
