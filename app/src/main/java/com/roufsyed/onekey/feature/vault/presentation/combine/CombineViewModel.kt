package com.roufsyed.onekey.feature.vault.presentation.combine

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.data.snapshot.SnapshotState
import com.roufsyed.onekey.core.di.ApplicationScope
import com.roufsyed.onekey.core.di.DefaultDispatcher
import com.roufsyed.onekey.core.di.SnapshotStateFlow
import com.roufsyed.onekey.core.domain.combine.CombineChoices
import com.roufsyed.onekey.core.domain.combine.CombineEligibility
import com.roufsyed.onekey.core.domain.combine.CombinePlan
import com.roufsyed.onekey.core.domain.combine.CombineResolution
import com.roufsyed.onekey.core.domain.combine.KeepOtherQuestion
import com.roufsyed.onekey.core.domain.combine.KeptField
import com.roufsyed.onekey.core.domain.combine.Side
import com.roufsyed.onekey.core.domain.combine.WebsiteChoice
import com.roufsyed.onekey.core.domain.combine.resolve
import com.roufsyed.onekey.core.domain.model.CredentialSortOrder
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.usecase.CombineEntriesUseCase
import com.roufsyed.onekey.core.domain.usecase.CombineLoad
import com.roufsyed.onekey.core.domain.usecase.CombineOutcome
import com.roufsyed.onekey.core.presentation.message.AppMessage
import com.roufsyed.onekey.core.presentation.message.AppMessageCenter
import com.roufsyed.onekey.feature.vault.presentation.picker.CombineMatchRule
import com.roufsyed.onekey.feature.vault.presentation.picker.EntryPickerState
import com.roufsyed.onekey.feature.vault.presentation.picker.entryPickerContent
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Where the combine flow is. It is one route; its steps live here (plan section 9.1). */
sealed interface CombineStep {
    /** Choosing the other entry. */
    data object Picker : CombineStep

    /** Reviewing the combine described by [CombineUiState.review]. */
    data object Review : CombineStep

    /** The combine is being written. Nothing can change and Back is ignored. */
    data object Committing : CombineStep

    /** The entries were combined, or the entry the flow started from left the vault. The screen closes. */
    data object Done : CombineStep

    /** The entries could not be read. */
    data object Error : CombineStep
}

/** A question on the review whose answer was cleared because the entries changed. */
enum class ReviewQuestion { TITLE, SIGN_IN, WEBSITE, TWO_FA }

/**
 * The review of combining the survivor with [absorbedId]. [plan] and
 * [resolution] hold decrypted values, so they are null while the entries are
 * read and from the moment the vault locks; only the ids, the entries'
 * [revision] (ciphertext only) and the [choices] outlive a lock.
 */
data class ReviewState(
    val absorbedId: String,
    val plan: CombinePlan? = null,
    val resolution: CombineResolution? = null,
    val choices: CombineChoices = CombineChoices(),
    /**
     * The labels typed for the values the ticks keep as custom fields. A field
     * without one has its start label ([KeptField.startLabel]). A lock empties
     * them, as typed text, and another answer to a question empties that
     * question's labels: they named the value the earlier answer did not keep.
     */
    val labels: Map<KeptField, String> = emptyMap(),
    val revision: EntryRevision? = null,
    /** How long the recycle bin keeps the other entry, read when the review was shown. */
    val retention: RecycleBinRetention = RecycleBinRetention.DAYS_30,
    val cleared: Set<ReviewQuestion> = emptySet(),
    /** Shown at the top of the review, for example after the entries changed while the vault was locked. */
    val notice: String? = null,
    /**
     * The preview of the entry Combine saves shows instead of the review. It
     * opens only while [resolution] has a result, no answer or label changes
     * while it shows, and a lock or any outcome but a combine closes it, so it
     * never shows without a result. The preview is made from [plan],
     * [choices] and [resolution] where it is drawn, and never kept.
     */
    val previewing: Boolean = false,
)

data class CombineUiState(
    val step: CombineStep = CombineStep.Picker,
    /** The picker's search text, kept while the review is open. */
    val query: String = "",
    /** Shown above the picker, for example when the picked entry left the vault. */
    val pickerNotice: String? = null,
    val review: ReviewState? = null,
)

/**
 * Combines the entry the user started from (the survivor) with one they pick.
 * Choices live here, never in saved state. The commit runs in the
 * application scope, so it completes even if this view model is cleared, and
 * its outcome always goes to [AppMessageCenter] for the app-root snackbar.
 */
@HiltViewModel
class CombineViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val combineEntries: CombineEntriesUseCase,
    private val messageCenter: AppMessageCenter,
    @ApplicationScope private val appScope: CoroutineScope,
    @SnapshotStateFlow snapshotState: StateFlow<@JvmSuppressWildcards SnapshotState>,
    @DefaultDispatcher filterDispatcher: CoroutineDispatcher,
    private val preferences: AppPreferencesRepository,
    authRepository: AuthRepository,
) : ViewModel() {

    private val survivorId: String = checkNotNull(savedStateHandle.get<String>(SURVIVOR_ID_ARG))

    private val _state = MutableStateFlow(CombineUiState())
    val state: StateFlow<CombineUiState> = _state.asStateFlow()

    private val closeEvents = Channel<Unit>(Channel.CONFLATED)

    /**
     * One event when the flow should close. Collect it only while the screen
     * is showing, so nothing navigates under the Lock screen. It is sent only
     * while the vault is unlocked: a lock takes back one the screen has not
     * collected yet, such as while 1Key was in the background, and sends it
     * again after unlock.
     */
    val closeRequests: Flow<Unit> = closeEvents.receiveAsFlow()

    /** The survivor as the vault list holds it, for the picker's texts; null until the list is read. */
    val survivor: StateFlow<SnapshotCredential?> = snapshotState
        .map { snapshot -> (snapshot as? SnapshotState.Loaded)?.credentials?.firstOrNull { it.id == survivorId } }
        .flowOn(filterDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val picker: StateFlow<EntryPickerState> = combine(
        snapshotState,
        _state.map { it.query }.distinctUntilChanged(),
        preferences.getCredentialSortOrder(),
    ) { snapshot, query, sortOrder -> pickerState(snapshot, query, sortOrder) }
        .flowOn(filterDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), EntryPickerState.Loading)

    private var unlocked = false
    private var loadJob: Job? = null

    /** The flow should close; the vault locked first, so the close waits for unlock. */
    private var closeAfterUnlock = false

    /**
     * A commit found the entries changed, and the review read after it is not
     * shown yet. A read after unlock then reports that change, not one made
     * while 1Key was locked.
     */
    private var changeNotShown = false

    init {
        authRepository.isUnlocked()
            .distinctUntilChanged()
            .onEach { isUnlocked ->
                unlocked = isUnlocked
                if (isUnlocked) reloadAfterUnlock() else dropDecrypted()
            }
            .launchIn(viewModelScope)
    }

    fun setQuery(query: String) {
        _state.update { it.copy(query = query) }
    }

    fun pick(absorbedId: String) {
        if (_state.value.step != CombineStep.Picker || absorbedId == survivorId) return
        changeNotShown = false
        _state.update { it.copy(step = CombineStep.Review, pickerNotice = null, review = ReviewState(absorbedId)) }
        load(previous = null, reason = LoadReason.FIRST)
    }

    /**
     * Back: from the preview to the review as it was, and from the review to
     * the picker, keeping the search. Ignored while committing. False when the
     * flow should close.
     */
    fun back(): Boolean = when (_state.value.step) {
        CombineStep.Committing -> true
        CombineStep.Review, CombineStep.Error -> {
            if (_state.value.review?.previewing == true) closePreview() else backToPicker(notice = null)
            true
        }
        CombineStep.Picker, CombineStep.Done -> false
    }

    /** Shows the preview of the entry Combine saves: only from the review, once Combine is enabled there. */
    fun openPreview() {
        _state.update { state ->
            val review = state.review
            if (state.step != CombineStep.Review || review?.plan == null || review.resolution?.result == null) return@update state
            state.copy(review = review.copy(previewing = true))
        }
    }

    fun chooseTitle(side: Side) = answer(ReviewQuestion.TITLE) { _, choices -> choices.withTitle(side) }

    fun chooseSignIn(side: Side) = answer(ReviewQuestion.SIGN_IN) { plan, choices -> choices.withSignIn(plan, side) }

    fun chooseWebsite(choice: WebsiteChoice) = answer(ReviewQuestion.WEBSITE) { _, choices -> choices.withWebsite(choice) }

    fun confirmSite(confirmed: Boolean) = answer(null) { _, choices -> choices.withSiteConfirmed(confirmed) }

    fun chooseTwoFa(side: Side) = answer(ReviewQuestion.TWO_FA) { plan, choices ->
        if (plan.twoFaDecision?.option(side)?.selectable == true) choices.withTwoFa(side) else choices
    }

    /**
     * Ticks or unticks also keeping [question]'s value not chosen, as a custom
     * field. A box can be ticked only while its question offers a value that
     * fits in the entry; a ticked box can always be unticked.
     */
    fun keepOther(question: KeepOtherQuestion, keep: Boolean) = answer(question.reviewQuestion) { plan, choices ->
        val allowed = !keep || resolve(plan, choices).keepOther[question]?.fits == true
        if (allowed) choices.withKeepOther(question, keep) else choices
    }

    /** The label typed for [field], a value a tick keeps as a custom field. */
    fun setKeptLabel(field: KeptField, label: String) {
        _state.update { state ->
            val review = state.review
            val plan = review?.plan
            if (state.step != CombineStep.Review || plan == null || review.previewing) return@update state
            val labels = review.labels + (field to label)
            state.copy(review = review.copy(labels = labels, resolution = resolve(plan, review.choices, labels)))
        }
    }

    /** Starts the combine when the review allows it. A second tap does nothing. */
    fun combine() {
        val current = _state.value
        val review = current.review ?: return
        val plan = review.plan ?: return
        if (current.step != CombineStep.Review || review.resolution?.result == null) return
        val choices = review.choices
        val labels = review.labels
        _state.update { it.copy(step = CombineStep.Committing) }
        val outcome = CompletableDeferred<CombineOutcome>()
        appScope.launch {
            val result = try {
                combineEntries.commit(plan, choices, labels)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CombineOutcome.Failed
            }
            messageCenter.post(AppMessage.CombineEnded(result))
            outcome.complete(result)
        }.invokeOnCompletion { cause -> if (cause != null) outcome.complete(CombineOutcome.Failed) }
        viewModelScope.launch { committed(outcome.await(), plan) }
    }

    private fun committed(outcome: CombineOutcome, plan: CombinePlan) {
        // The plan the choices were made on, unless a lock dropped it meanwhile.
        val stillHeld = _state.value.review?.plan != null
        when (outcome) {
            is CombineOutcome.Combined -> {
                _state.update { it.copy(step = CombineStep.Done, review = null) }
                requestClose()
            }
            // Every outcome but a combine shows the review again, not the preview.
            CombineOutcome.Changed, CombineOutcome.RecycleBinChanged -> {
                changeNotShown = true
                _state.update {
                    it.copy(step = CombineStep.Review, review = it.review?.copy(plan = null, resolution = null, previewing = false))
                }
                // While locked, the unlock reads again.
                if (unlocked) load(previous = plan.takeIf { stillHeld }, reason = LoadReason.CHANGED)
            }
            CombineOutcome.NotReady, CombineOutcome.VaultLocked, CombineOutcome.Failed -> {
                _state.update { it.copy(step = CombineStep.Review, review = it.review?.copy(previewing = false)) }
                if (!stillHeld && unlocked) load(previous = null, reason = LoadReason.UNLOCK)
            }
        }
    }

    private fun answer(question: ReviewQuestion?, change: (CombinePlan, CombineChoices) -> CombineChoices) {
        _state.update { state ->
            val review = state.review
            val plan = review?.plan
            if (state.step != CombineStep.Review || plan == null || review.previewing) return@update state
            val choices = change(plan, review.choices)
            // Another answer keeps another value as a custom field, so its label is set again.
            val labels = review.labels - answersChanged(review.choices, choices).flatMap { it.fields }
            state.copy(
                review = review.copy(
                    choices = choices,
                    labels = labels,
                    resolution = resolve(plan, choices, labels),
                    cleared = review.cleared - setOfNotNull(question),
                ),
            )
        }
    }

    /**
     * Reads both entries again and shows the review. [previous] is the plan
     * the current choices were made on, when it is still held.
     */
    private fun load(previous: CombinePlan?, reason: LoadReason) {
        val absorbedId = _state.value.review?.absorbedId ?: return
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            when (val loaded = combineEntries.load(survivorId, absorbedId)) {
                is CombineLoad.Ready -> show(loaded.plan, previous, reason)
                is CombineLoad.Gone -> if (loaded.side == Side.SURVIVOR) survivorGone() else backToPicker(ABSORBED_GONE)
                // The vault locked while reading: the unlock reads again.
                CombineLoad.VaultLocked -> Unit
                CombineLoad.Failed -> _state.update { if (it.review?.absorbedId == absorbedId) it.copy(step = CombineStep.Error) else it }
            }
        }
    }

    private suspend fun show(plan: CombinePlan, previous: CombinePlan?, reason: LoadReason) {
        val retention = preferences.getRecycleBinRetention().first()
        // A read that finished after the vault locked is dropped; the unlock reads again.
        if (!unlocked) return
        var shown = false
        _state.update { state ->
            val review = state.review
            shown = state.step == CombineStep.Review && review != null && review.absorbedId == plan.absorbed.id
            if (!shown || review == null) return@update state
            val carried = carryChoices(review, plan, previous, reason)
            state.copy(
                review = review.copy(
                    plan = plan,
                    resolution = resolve(plan, carried.choices, carried.labels),
                    choices = carried.choices,
                    labels = carried.labels,
                    revision = plan.source.revision,
                    retention = retention,
                    cleared = carried.cleared,
                    notice = carried.notice,
                ),
            )
        }
        if (shown) changeNotShown = false
    }

    private fun dropDecrypted() {
        loadJob?.cancel()
        // A close the screen has not taken yet waits for unlock, so nothing navigates while locked.
        if (closeEvents.tryReceive().isSuccess) closeAfterUnlock = true
        // The typed labels go too, and the preview closes; the ticks name questions only and stay.
        _state.update { state ->
            state.copy(review = state.review?.copy(plan = null, resolution = null, labels = emptyMap(), previewing = false))
        }
    }

    private fun reloadAfterUnlock() {
        if (closeAfterUnlock) {
            closeAfterUnlock = false
            closeEvents.trySend(Unit)
            return
        }
        val state = _state.value
        if (state.step == CombineStep.Review && state.review != null && state.review.plan == null) {
            load(previous = null, reason = if (changeNotShown) LoadReason.CHANGED else LoadReason.UNLOCK)
        }
    }

    /** Closes the flow now, or after unlock when the vault is locked. */
    private fun requestClose() {
        if (unlocked) closeEvents.trySend(Unit) else closeAfterUnlock = true
    }

    private fun closePreview() {
        _state.update { state -> state.copy(review = state.review?.copy(previewing = false)) }
    }

    private fun backToPicker(notice: String?) {
        loadJob?.cancel()
        changeNotShown = false
        _state.update { it.copy(step = CombineStep.Picker, review = null, pickerNotice = notice) }
    }

    private fun survivorGone() {
        val step = _state.value.step
        if (step == CombineStep.Committing || step == CombineStep.Done) return
        loadJob?.cancel()
        messageCenter.post(AppMessage.CombineEntryGone)
        _state.update { it.copy(step = CombineStep.Done, review = null) }
        requestClose()
    }

    private fun pickerState(snapshot: SnapshotState, query: String, sortOrder: CredentialSortOrder): EntryPickerState =
        when (snapshot) {
            SnapshotState.Locked, SnapshotState.Loading -> EntryPickerState.Loading
            SnapshotState.Bypassed -> EntryPickerState.TooLarge
            is SnapshotState.Loaded -> {
                val anchor = snapshot.credentials.firstOrNull { it.id == survivorId }
                EntryPickerState.Ready(
                    entryPickerContent(
                        credentials = snapshot.credentials,
                        anchorId = survivorId,
                        query = query,
                        sortOrder = sortOrder,
                        canPick = CombineEligibility::canCombine,
                        matchRule = anchor?.let(::CombineMatchRule),
                    ),
                )
            }
        }

    internal enum class LoadReason { FIRST, UNLOCK, CHANGED }

    companion object {
        const val SURVIVOR_ID_ARG = "survivorId"
        internal const val ABSORBED_GONE = "The other entry is no longer in the vault."
        internal const val CHANGED_WHILE_LOCKED = "One of these entries changed while 1Key was locked. Check the choices again."
    }
}

internal class CarriedChoices(
    val choices: CombineChoices,
    val cleared: Set<ReviewQuestion>,
    val notice: String?,
    val labels: Map<KeptField, String>,
)

/**
 * The choices to keep on a newly read [plan]. Unchanged entries keep every
 * choice. After a change, a choice is kept only when the values it chose
 * between are unchanged, and the rest are cleared and flagged; without the
 * old values (a lock dropped them) every choice is cleared. A website answer
 * and its confirmation were given for one password on one website, so they
 * go whenever either entry's password or website changed. A tick to keep the
 * value not chosen, and the labels typed for it, go with its question's
 * answer: they were given for the value that answer leaves.
 */
internal fun carryChoices(
    review: ReviewState,
    plan: CombinePlan,
    previous: CombinePlan?,
    reason: CombineViewModel.LoadReason,
): CarriedChoices {
    val old = review.choices
    if (review.revision == null || reason == CombineViewModel.LoadReason.FIRST) {
        return CarriedChoices(CombineChoices(), emptySet(), null, emptyMap())
    }
    if (plan.source.revision == review.revision) return CarriedChoices(old, review.cleared, review.notice, review.labels)
    if (previous == null) {
        val cleared = answered(old)
        val notice = if (reason == CombineViewModel.LoadReason.UNLOCK) CombineViewModel.CHANGED_WHILE_LOCKED else null
        return CarriedChoices(CombineChoices(), review.cleared + cleared, notice, emptyMap())
    }
    val cleared = mutableSetOf<ReviewQuestion>()
    val titleKept = titleValues(previous) == titleValues(plan)
    // The title starts answered, so its tick can be the only choice made there.
    val titleChosen = old.title != Side.SURVIVOR || KeepOtherQuestion.TITLE in old.keepOther
    if (!titleKept && plan.titleDecision != null && titleChosen) cleared += ReviewQuestion.TITLE
    val signInKept = signInValues(previous) == signInValues(plan)
    if (!signInKept && old.signIn != null) cleared += ReviewQuestion.SIGN_IN
    val websiteKept = websiteValues(previous) == websiteValues(plan)
    if (!websiteKept && old.website != null) cleared += ReviewQuestion.WEBSITE
    val twoFaKept = twoFaValues(previous) == twoFaValues(plan)
    if (!twoFaKept && old.twoFa != null) cleared += ReviewQuestion.TWO_FA
    val keptQuestions = setOfNotNull(
        KeepOtherQuestion.TITLE.takeIf { titleKept },
        KeepOtherQuestion.SIGN_IN.takeIf { signInKept },
        KeepOtherQuestion.WEBSITE.takeIf { websiteKept },
    )
    val choices = CombineChoices(
        title = if (titleKept) old.title else Side.SURVIVOR,
        signIn = old.signIn.takeIf { signInKept },
        website = old.website.takeIf { websiteKept },
        twoFa = old.twoFa.takeIf { twoFaKept },
        confirmedSite = old.confirmedSite.takeIf { websiteKept && signInKept },
        keepOther = old.keepOther intersect keptQuestions,
    )
    val labels = review.labels.filterKeys { field -> keptQuestions.any { field in it.fields } }
    return CarriedChoices(choices, review.cleared + cleared, null, labels)
}

private fun answered(choices: CombineChoices): Set<ReviewQuestion> = buildSet {
    // A tick needs an answer, and only the title starts answered.
    if (choices.title != Side.SURVIVOR || KeepOtherQuestion.TITLE in choices.keepOther) add(ReviewQuestion.TITLE)
    if (choices.signIn != null) add(ReviewQuestion.SIGN_IN)
    if (choices.website != null) add(ReviewQuestion.WEBSITE)
    if (choices.twoFa != null) add(ReviewQuestion.TWO_FA)
}

/** The questions that can keep a value, whose answers differ between [old] and [new]. */
private fun answersChanged(old: CombineChoices, new: CombineChoices): List<KeepOtherQuestion> = listOfNotNull(
    KeepOtherQuestion.TITLE.takeIf { old.title != new.title },
    KeepOtherQuestion.SIGN_IN.takeIf { old.signIn != new.signIn },
    KeepOtherQuestion.WEBSITE.takeIf { old.website != new.website },
)

/** The review question a tick sits under, whose "This changed" flag it answers. */
private val KeepOtherQuestion.reviewQuestion: ReviewQuestion
    get() = when (this) {
        KeepOtherQuestion.TITLE -> ReviewQuestion.TITLE
        KeepOtherQuestion.SIGN_IN -> ReviewQuestion.SIGN_IN
        KeepOtherQuestion.WEBSITE -> ReviewQuestion.WEBSITE
    }

private fun titleValues(plan: CombinePlan) = plan.titleDecision?.let { it.survivorTitle to it.absorbedTitle }

private fun signInValues(plan: CombinePlan) = plan.signInDecision?.let { decision ->
    listOf(decision.kind.name, decision.survivor.username, decision.survivor.password, decision.absorbed.username, decision.absorbed.password)
}

private fun websiteValues(plan: CombinePlan) =
    listOf(plan.survivor.url, plan.absorbed.url, plan.survivor.password, plan.absorbed.password)

private fun twoFaValues(plan: CombinePlan) = plan.twoFaDecision?.let { it.survivor.params to it.absorbed.params }
