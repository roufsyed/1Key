package com.roufsyed.onekey.feature.twofa.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roufsyed.onekey.core.di.DefaultDispatcher
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import com.roufsyed.onekey.core.domain.usecase.RemoveTwoFaUseCase
import com.roufsyed.onekey.core.domain.usecase.holdsMoreThanTwoFa
import com.roufsyed.onekey.core.security.SecureClipboardManager
import com.roufsyed.onekey.core.security.VaultLockedException
import com.roufsyed.onekey.feature.twofa.domain.OtpGenerator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/**
 * Marker for any 2FA list row, regardless of OTP type. The screen renders
 * [Rotating] entries with a countdown ring and [Hotp] entries with a
 * "Generate next code" button (added in C5). Both share the long-press ->
 * delete affordance.
 */
sealed class TwoFaListEntry {
    abstract val credential: Credential

    /** The entry also holds at least one passkey. */
    abstract val holdsPasskeys: Boolean

    /**
     * The entry is more than its 2FA, for example a login with a password or
     * a passkey ([holdsMoreThanTwoFa]). Remove then takes only the 2FA, and
     * the row is marked as belonging to a login.
     */
    val isLinkedCredential: Boolean
        get() = credential.holdsMoreThanTwoFa(holdsPasskeys)

    internal abstract fun withHoldsPasskeys(holdsPasskeys: Boolean): TwoFaListEntry
}

/**
 * Time-based row (TOTP, Steam). Code recomputes every second from the wall clock.
 * [nextCode] is the code for the period after this one, shown small beside the
 * current code so a user who is about to run out of time can type the next one
 * instead of waiting for the roll-over.
 */
data class RotatingOtpEntry(
    override val credential: Credential,
    val code: String,
    val nextCode: String,
    val remainingSeconds: Int,
    val progress: Float,
    override val holdsPasskeys: Boolean = false,
) : TwoFaListEntry() {
    override fun withHoldsPasskeys(holdsPasskeys: Boolean): RotatingOtpEntry =
        if (holdsPasskeys == this.holdsPasskeys) this else copy(holdsPasskeys = holdsPasskeys)
}

/**
 * Counter-based row (HOTP). [code] is null until the user taps "Generate next code"
 * for the first time after the screen mounts (C5 - codes are not held across
 * sessions because they're effectively burned once shown). [generating] gates the
 * row's button so a fast double-tap can't burn two counters.
 */
data class HotpListEntry(
    override val credential: Credential,
    val code: String? = null,
    val generating: Boolean = false,
    override val holdsPasskeys: Boolean = false,
) : TwoFaListEntry() {
    override fun withHoldsPasskeys(holdsPasskeys: Boolean): HotpListEntry =
        if (holdsPasskeys == this.holdsPasskeys) this else copy(holdsPasskeys = holdsPasskeys)
}

/**
 * Backwards-compat alias for the old `TotpEntry` name. The screen module still
 * imports `TotpEntry` from this file; rather than touch every reference, we keep
 * the alias as a stable public surface and let new code use [RotatingOtpEntry].
 */
typealias TotpEntry = RotatingOtpEntry

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class TwoFaListViewModel @Inject constructor(
    private val credentialRepository: CredentialRepository,
    private val otpGenerator: OtpGenerator,
    private val removeTwoFa: RemoveTwoFaUseCase,
    private val secureClipboard: SecureClipboardManager,
    passkeyRepository: PasskeyRepository,
    appPrefs: AppPreferencesRepository,
    @DefaultDispatcher computeDispatcher: CoroutineDispatcher,
) : ViewModel() {

    val hideTopBarOnScroll: StateFlow<Boolean> = appPrefs.isHideTopBarOnScroll()
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** Words the Remove dialog and decides what Remove does to an entry that is only a 2FA. */
    val isRecycleBinEnabled: StateFlow<Boolean> = appPrefs.isRecycleBinEnabled()
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val recycleBinRetention: StateFlow<RecycleBinRetention> = appPrefs.getRecycleBinRetention()
        .stateIn(viewModelScope, SharingStarted.Eagerly, RecycleBinRetention.DAYS_30)

    private val _messages = Channel<String>(Channel.BUFFERED)

    /** One-shot texts for the screen's snackbar. */
    val messages: Flow<String> = _messages.receiveAsFlow()

    /**
     * Per-second recompute loop for rotating OTP types (TOTP, STEAM). Fed by the
     * DAO-level filter `observeRotatingOtp`, which excludes HOTP at the SQL layer
     * - HOTP is on a different cadence and gets its own flow below.
     */
    private val rotating: Flow<List<RotatingOtpEntry>> = credentialRepository.observeRotatingOtp()
        .transformLatest { credentials ->
            while (true) {
                // One clock read per tick so every row, and each row's next code,
                // agrees on which period "now" is.
                val now = System.currentTimeMillis()
                emit(credentials.mapNotNull { cred ->
                    val params = cred.otpParams ?: return@mapNotNull null
                    runCatching {
                        val current = otpGenerator.generate(params, now)
                        val next = otpGenerator.generate(params, now + params.period * MILLIS_PER_SECOND)
                        // Time-based variants always carry remainingSeconds / progress;
                        // the !! is the structural invariant.
                        RotatingOtpEntry(cred, current.code, next.code, current.remainingSeconds!!, current.progress!!)
                    }.getOrNull()
                })
                delay(TICK_MILLIS)
            }
        }
        .flowOn(computeDispatcher)

    /**
     * Per-credential transient UI state for HOTP rows: the most recently generated
     * code (visible until the user navigates away or taps generate again) and an
     * in-flight flag that disables the button while the atomic increment is in
     * Room's transaction queue. Keyed by credential id.
     *
     * Deliberately not persisted across process death - HOTP codes are single-use,
     * so showing a stale code from a prior session would be misleading at best.
     */
    private val hotpUiState = MutableStateFlow<Map<String, HotpRowState>>(emptyMap())

    /**
     * Mutexes that serialise concurrent "generate next code" taps for the same
     * credential. The DAO transaction already serialises on the SQLite level, but
     * a UI-level mutex lets us cleanly toggle the row's `generating` flag without
     * racing two coroutines that observe each other's intermediate states.
     *
     * ConcurrentHashMap because viewModelScope launches can read/write across
     * dispatchers; computeIfAbsent avoids constructing a Mutex per failed lookup.
     */
    private val hotpGenerateLocks = ConcurrentHashMap<String, Mutex>()

    private val hotp: Flow<List<HotpListEntry>> = combine(
        credentialRepository.observeHotpEntries(),
        hotpUiState,
    ) { credentials, uiState ->
        credentials.map { cred ->
            val state = uiState[cred.id]
            HotpListEntry(
                credential = cred,
                code = state?.lastCode,
                generating = state?.generating ?: false,
            )
        }
    }.flowOn(computeDispatcher)

    /**
     * Entries holding at least one passkey, from the same source as the vault
     * list's passkey badges. Such an entry keeps everything but its 2FA when
     * the 2FA is removed, and its row and the Remove dialog say so.
     */
    private val passkeyOwnerIds: Flow<Set<String>> = passkeyRepository.observeAllActive()
        .map { passkeys -> passkeys.mapTo(HashSet()) { it.credentialId } as Set<String> }
        .distinctUntilChanged()

    /**
     * Combined feed: rotating entries first (sorted by title at the SQL layer),
     * then HOTP entries (also title-sorted). Splitting them visually rather than
     * fully interleaving makes the cadence difference legible to the user - all
     * "ticking" codes are together, all "tap to advance" codes are together.
     */
    val entries: StateFlow<List<TwoFaListEntry>?> = combine(rotating, hotp, passkeyOwnerIds) { r, h, owners ->
        (r + h).map { it.withHoldsPasskeys(it.credential.id in owners) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Routes through SecureClipboardManager so the 30s clear survives navigation. */
    fun copyCode(code: String) {
        secureClipboard.copySecure("2FA Code", code)
    }

    /**
     * Removes the 2FA, or the whole entry when it is nothing but a 2FA. What
     * happens to such an entry follows what the dialog showed, read from the
     * same state it was drawn with; [RemoveTwoFaUseCase] then re-checks the
     * stored entry and never removes more than that.
     */
    fun removeTotp(entry: TwoFaListEntry) {
        val id = entry.credential.id
        val ifOnlyTwoFa = when {
            entry.isLinkedCredential -> RemoveTwoFaUseCase.IfOnlyTwoFa.KEEP_ENTRY
            isRecycleBinEnabled.value -> RemoveTwoFaUseCase.IfOnlyTwoFa.MOVE_TO_BIN
            else -> RemoveTwoFaUseCase.IfOnlyTwoFa.DELETE_PERMANENTLY
        }
        viewModelScope.launch {
            when (val result = removeTwoFa(id, ifOnlyTwoFa)) {
                is AppResult.Success -> {
                    // Drop any cached HOTP UI state for the removed row so a re-add of the
                    // same credential id (rare, but possible via import dedup) doesn't show
                    // the previous session's code.
                    hotpUiState.update { it - id }
                }
                is AppResult.Error -> {
                    // A lock fails before anything is written, and NavGraph is already
                    // routing to the lock screen, so a message would only flash behind it.
                    if (result.exception !is VaultLockedException) {
                        _messages.send("Couldn't remove the 2FA. Try again.")
                    }
                }
            }
        }
    }

    /**
     * Atomically advance the HOTP counter for [entry] and surface the resulting
     * code in the row's transient UI state. Pre-conditions checked here so a
     * misplaced caller can't desync the counter:
     *
     * - The entry must actually be a HOTP type (gate against future call sites).
     * - A generation already in flight returns immediately - repeated taps don't
     *   queue up; the user-facing button is disabled while [HotpListEntry.generating]
     *   is true, but defence-in-depth here catches anything that bypasses the UI.
     *
     * Vault locking mid-generate maps to [VaultLockedException] from the save
     * path; we swallow it because NavGraph routes to LockScreen on the next
     * recomposition. The counter has not been advanced (the transaction failed
     * before the UPDATE committed), so no desync.
     */
    fun generateNextHotpCode(entry: HotpListEntry) {
        val params = entry.credential.otpParams ?: return
        if (params.type != OtpType.HOTP) return

        val lock = hotpGenerateLocks.computeIfAbsent(entry.credential.id) { Mutex() }
        viewModelScope.launch {
            // tryLock so a fast double-tap drops the second invocation entirely
            // rather than queuing it. The user already has the first code on screen
            // by the time the second tap lands; advancing twice would burn a code.
            if (!lock.tryLock()) return@launch
            try {
                hotpUiState.update { state ->
                    state + (entry.credential.id to (state[entry.credential.id]
                        ?.copy(generating = true)
                        ?: HotpRowState(generating = true)))
                }
                val result = credentialRepository.incrementHotpCounter(entry.credential.id)
                when (result) {
                    is AppResult.Success -> {
                        val counter = result.data
                        if (counter == null) {
                            // Row vanished or wasn't HOTP - drop the spinner and bail.
                            hotpUiState.update { it.markIdle(entry.credential.id) }
                            return@launch
                        }
                        val code = runCatching {
                            otpGenerator.generate(params.copy(counter = counter))
                        }.getOrNull()?.code
                        hotpUiState.update { state ->
                            state + (entry.credential.id to HotpRowState(
                                lastCode = code,
                                generating = false,
                            ))
                        }
                        // Auto-copy on generation matches the row-tap behaviour for
                        // rotating entries - keeps the interaction model consistent
                        // ("tap = code is in your clipboard").
                        if (code != null) copyCode(code)
                    }
                    is AppResult.Error -> {
                        if (result.exception !is VaultLockedException) {
                            // Surface nothing user-visible for non-lock errors; HOTP
                            // failures are rare and the counter has not advanced (DAO
                            // transaction never committed). Logging hook would land
                            // here in a future commit.
                        }
                        hotpUiState.update { it.markIdle(entry.credential.id) }
                    }
                }
            } finally {
                lock.unlock()
            }
        }
    }

    private fun Map<String, HotpRowState>.markIdle(id: String): Map<String, HotpRowState> {
        val current = this[id] ?: return this
        return this + (id to current.copy(generating = false))
    }

    private data class HotpRowState(
        val lastCode: String? = null,
        val generating: Boolean = false,
    )

    private companion object {
        const val TICK_MILLIS = 1_000L
        const val MILLIS_PER_SECOND = 1_000L
    }
}
