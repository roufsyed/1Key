package com.roufsyed.onekey.feature.auth.presentation.viewmodel

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.isWrongCredential
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.BiometricUnlockGate
import com.roufsyed.onekey.core.domain.usecase.SetupFromBackupUseCase
import com.roufsyed.onekey.core.domain.usecase.SetupMasterPasswordUseCase
import com.roufsyed.onekey.core.domain.usecase.UnlockVaultUseCase
import com.roufsyed.onekey.core.security.AuthAttemptsStore
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.security.BiometricAttemptTracker
import com.roufsyed.onekey.core.security.LockReason
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.core.security.PasswordAttemptTracker
import com.roufsyed.onekey.core.security.PinAttemptTracker
import com.roufsyed.onekey.core.security.PinAttemptTracker.Companion.lockoutDurationMs
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.feature.importexport.domain.EncryptedParseResult
import com.roufsyed.onekey.feature.importexport.domain.ImportResult
import com.roufsyed.onekey.feature.importexport.domain.VaultImporter
import com.roufsyed.onekey.feature.secretkey.scan.canonicalSkToBytes
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.SecureRandom
import javax.inject.Inject

@Immutable
sealed class AuthUiState {
    data object Idle : AuthUiState()
    data object Loading : AuthUiState()
    data object Unlocked : AuthUiState()
    data class Error(val message: String) : AuthUiState()
    data object SetupComplete : AuthUiState()

    /**
     * Restore-from-backup detected a V5 envelope whose FLAGS bit 0 is set
     * (the backup was produced with the Secret Key feature enabled) and the
     * caller did not supply an SK on this attempt. The Onboarding screen
     * pivots to the SK scanner so the user can scan their Emergency Kit;
     * the [pendingUri] / [pendingPassword] are preserved so the retry
     * after scan does not require re-picking the file or retyping the
     * password.
     *
     * Memory hygiene: [pendingPassword] is a defensive copy that the VM
     * owns. The restore-with-SK retry consumes (zeros) the array; if the
     * user cancels the SK scanner pivot, [clearPendingSecretKeyRestore]
     * zeros the array and drops the state.
     *
     * [error] carries the human-readable message from the most recent
     * failed retry attempt (wrong Secret Key, malformed input, corrupted
     * backup), so the SK input UI can surface it in supportingText on
     * the same pivot state without dropping the user back to a generic
     * Error state and losing the preserved file / password context. Null
     * on the initial pivot.
     */
    data class SecretKeyRequiredForRestore(
        val pendingUri: Uri,
        val pendingPassword: CharArray,
        val backupCreatedAtMs: Long,
        val backupVaultVersion: Int,
        val error: String? = null,
    ) : AuthUiState() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SecretKeyRequiredForRestore) return false
            // Reference equality on pendingPassword; deep equality would
            // require iterating the zeroed CharArray and the only sensible
            // identity check here is "the same in-flight retry context".
            return pendingUri == other.pendingUri &&
                pendingPassword === other.pendingPassword &&
                backupCreatedAtMs == other.backupCreatedAtMs &&
                backupVaultVersion == other.backupVaultVersion &&
                error == other.error
        }
        override fun hashCode(): Int {
            // Reference-based hash to match equals - matches the "same
            // in-flight retry context" identity semantics above.
            var r = pendingUri.hashCode()
            r = 31 * r + System.identityHashCode(pendingPassword)
            r = 31 * r + backupCreatedAtMs.hashCode()
            r = 31 * r + backupVaultVersion
            r = 31 * r + (error?.hashCode() ?: 0)
            return r
        }
    }
}

/**
 * What a restore from a backup could not bring back (see [AuthViewModel.restoreGaps]).
 *
 * @property unsavedPasskeys passkeys of the backup that could not be saved
 *   ([ImportResult.unsavedPasskeys]).
 * @property unreadablePasskeys passkeys of the backup that could not be read
 *   ([ImportResult.unreadablePasskeys]).
 * @property unreadEntries entries of the backup that could not be read ([ImportResult.failed]).
 */
@Immutable
data class RestoreGaps(val unsavedPasskeys: Int, val unreadablePasskeys: Int, val unreadEntries: Int)

sealed class AuthEvent {
    /** Three wrong PINs in a row - LockScreen forces the master-password fallback. */
    data object PinAttemptsExhausted : AuthEvent()
    /**
     * A PIN or biometric unlock failed because that unlock cannot work right now
     * ([AuthFailure.QuickUnlockUnavailable]), and [AuthViewModel.quickUnlockUnavailable] turned
     * on. Nothing was counted.
     */
    data object QuickUnlockUnavailable : AuthEvent()
    /** Settings → Change PIN: current PIN matched. Advance to "enter new PIN". */
    data object CurrentPinVerified : AuthEvent()
    /** Settings → Change PIN: wrong current PIN, [remaining] attempts left this session. */
    data class CurrentPinFailed(val remaining: Int) : AuthEvent()
    /** Settings → Change PIN: the check of the current PIN failed for another reason than a
     * wrong PIN, which [message] gives. Not counted. */
    data class CurrentPinCheckError(val message: String) : AuthEvent()
    /** Settings → Change PIN: 3 wrong current PINs. Soft cap - vault stays unlocked, but
     * the PIN field disables and the user is pointed at the Forgot-PIN escape hatch. */
    data object CurrentPinExhausted : AuthEvent()
    /** Settings → Change PIN → Forgot PIN: master password matched. Skip current-PIN
     * verification and go straight to "enter new PIN". */
    data object MasterPasswordVerifiedForPinChange : AuthEvent()
    /** Settings → Change PIN → Forgot PIN: wrong master password. */
    data class PinChangeMasterPasswordFailed(val remaining: Int) : AuthEvent()
    /** Settings → Change PIN → Forgot PIN: the check of the master password failed for another
     * reason than a wrong password, which [message] gives. Not counted, and the vault stays open. */
    data class PinChangeMasterPasswordCheckError(val message: String) : AuthEvent()
    /** Settings → Change PIN → Forgot PIN: 3 wrong master passwords (across all sensitive
     * verify flows in this session). Vault is locked, user is bounced to LockScreen. */
    data object PinChangeVaultLocked : AuthEvent()
}

@HiltViewModel
class AuthViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val appPrefs: AppPreferencesRepository,
    private val setupMasterPassword: SetupMasterPasswordUseCase,
    private val unlockVault: UnlockVaultUseCase,
    private val setupFromBackup: SetupFromBackupUseCase,
    private val lockReasonStore: LockReasonStore,
    private val autoLockManager: AutoLockManager,
    private val authAttemptsStore: AuthAttemptsStore,
    private val passwordAttemptTracker: PasswordAttemptTracker,
    private val pinAttemptTracker: PinAttemptTracker,
    private val biometricAttemptTracker: BiometricAttemptTracker,
    // SK collaborators for the onboarding ceremony + restore-from-backup-with-SK
    // flows. The holder is populated after a successful SK-enabled setup so
    // EmergencyKitSavePromptScreen can render the canonical printed form
    // straight from the in-memory bytes.
    private val secretKeyHolder: SecretKeyHolder,
    private val importer: VaultImporter,
) : ViewModel() {

    fun notifyPickerLaunched() { autoLockManager.suppressForPicker() }
    fun notifyPickerDone() { autoLockManager.clearPickerSuppression() }

    val lockReason: StateFlow<LockReason?> = lockReasonStore.reason
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * Single atomic source for the auto-biometric decision so the two underlying prefs
     * (`biometric_enabled`, `lock_reason_context`) can never be observed in a transient
     * mismatched state during cold-start DataStore hydration.
     */
    val biometricUnlockGate: StateFlow<BiometricUnlockGate> = appPrefs.getBiometricUnlockGate()
        .stateIn(viewModelScope, SharingStarted.Eagerly, BiometricUnlockGate(false, false))

    /**
     * Epoch-ms when the current master-password lockout expires, or null if no lockout
     * is in effect. May be in the past once the window has elapsed - the UI compares
     * against [System.currentTimeMillis] to decide whether to show the countdown.
     */
    val passwordLockoutUntilMs: StateFlow<Long?> = passwordAttemptTracker.lockoutUntilMs
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * Same shape as [passwordLockoutUntilMs] but for the PIN. Persisted across process
     * death via [PinAttemptTracker], so a swipe-from-recents between attempts cannot
     * reset the counter. The LockScreen consumes this to disable the PIN field and
     * surface a countdown while the lockout window is active.
     */
    val pinLockoutUntilMs: StateFlow<Long?> = pinAttemptTracker.lockoutUntilMs
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _state = MutableStateFlow<AuthUiState>(AuthUiState.Idle)
    val state: StateFlow<AuthUiState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<AuthEvent>(extraBufferCapacity = 1)
    val events: SharedFlow<AuthEvent> = _events.asSharedFlow()

    /**
     * "X biometric attempts remaining" surface for the UI. Reads through
     * [BiometricAttemptTracker] (DataStore-backed) so the count is shared
     * across LockScreen and the autofill activities - preventing the
     * "rotate between surfaces to triple the budget" attack that an
     * in-memory ViewModel field would allow.
     */
    val biometricAttemptsRemaining: StateFlow<Int> = biometricAttemptTracker.failureCount
        .map { (BiometricAttemptTracker.MAX_FAILURES - it).coerceAtLeast(0) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, BiometricAttemptTracker.MAX_FAILURES)

    // Local counter for the in-vault Settings→Change PIN current-PIN verification.
    // The vault is already unlocked here so the threat shape is different from
    // LockScreen PIN entry - a session-scoped counter is sufficient. (LockScreen
    // PIN attempts are tracked persistently via PinAttemptTracker.)
    private var currentPinAttemptsRemaining = MAX_CURRENT_PIN_ATTEMPTS

    val isSetupComplete: StateFlow<Boolean> = authRepository.isSetupComplete()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * Whether there is a vault that this view model did not make, or null until that is read. It
     * keeps its last answer once [state] leaves Idle, so the vault that a sign-up or a restore
     * makes here never counts. A rotation does not replace this view model. True on an onboarding
     * screen means that Android closed the app or the activity, and the restored back stack
     * brought the vault's sign-up back. It can turn true after the screen is back, because a
     * set-up that has begun is finished even without its screen.
     */
    val setupWasAlreadyComplete: StateFlow<Boolean?> = combine(
        authRepository.isSetupComplete(),
        _state,
    ) { complete, state -> complete.takeIf { state == AuthUiState.Idle } }
        .takeWhile { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * Takes up the finished sign-up of a vault that this view model did not make (see
     * [setupWasAlreadyComplete]): [state] becomes SetupComplete, as at the end of a set-up here,
     * and a master password typed here since is no longer needed (see [pendingMasterPassword]).
     * Without such a vault, nothing happens.
     */
    fun resumeFinishedSetup() {
        if (setupWasAlreadyComplete.value == true &&
            _state.compareAndSet(AuthUiState.Idle, AuthUiState.SetupComplete)
        ) {
            clearPendingMasterPassword()
        }
    }

    val isUnlocked: StateFlow<Boolean> = authRepository.isUnlocked()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val isPinSetup: StateFlow<Boolean> = authRepository.isPinSetup()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val isBiometricEnabled: StateFlow<Boolean> = appPrefs.isBiometricEnabled()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // True when the user must re-enter their master password regardless of PIN/biometric state.
    val requiresMasterPasswordRecheck: StateFlow<Boolean> = combine(
        appPrefs.isMasterPasswordRecheckEnabled(),
        appPrefs.getMasterPasswordRecheckInterval(),
        appPrefs.getLastMasterPasswordTimestamp(),
    ) { enabled, interval, lastTimestamp ->
        enabled && (System.currentTimeMillis() - lastTimestamp) >= interval.millis
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _quickUnlockUnavailable = MutableStateFlow(false)

    /**
     * Whether a PIN or biometric unlock here failed because that unlock cannot work right now
     * ([AuthFailure.QuickUnlockUnavailable]). While it is true, the unlock screens offer only the
     * master password: no PIN pad, no biometric prompt or button, and no "Use PIN instead". A
     * successful master-password unlock here turns it off. It is kept in this view model only:
     * a rotation keeps it, and a new view model, such as after Android closed the app or for
     * another autofill or passkey request, starts without it.
     */
    val quickUnlockUnavailable: StateFlow<Boolean> = _quickUnlockUnavailable.asStateFlow()

    /**
     * Whether the Lock screen asks for one master-password unlock to finish the security update:
     * true while the vault has no password copy that such an unlock reads
     * ([AuthRepository.needsPasswordCopy]) and the periodic master-password check is off. While
     * that check is on, it asks for the master password itself once it is due, and this stays
     * false. It turns false as soon as a password copy is stored. The prompt only informs: the
     * PIN and biometric unlocks stay as they are.
     */
    val showSecurityUpdatePrompt: StateFlow<Boolean> = combine(
        authRepository.needsPasswordCopy(),
        appPrefs.isMasterPasswordRecheckEnabled(),
    ) { needsPasswordCopy, recheckEnabled -> needsPasswordCopy && !recheckEnabled }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setup(password: CharArray) {
        viewModelScope.launch {
            _state.value = AuthUiState.Loading
            // One Argon2id derivation for the verifier (the vault key is random) -
            // keep it off Main so the Loading spinner actually paints and the button
            // visibly transitions.
            val result = withContext(Dispatchers.Default) { setupMasterPassword(password) }
            if (result is AppResult.Success) {
                appPrefs.setLastMasterPasswordTimestamp(System.currentTimeMillis())
            }
            _state.value = when (result) {
                is AppResult.Success -> AuthUiState.SetupComplete
                is AppResult.Error -> AuthUiState.Error(result.message ?: "Setup failed")
            }
        }
    }

    // ── Secret Key onboarding ceremony ───────────────────────────────────────

    /**
     * Fresh 16 raw bytes generated on first reach of the SK ceremony step. The
     * value is retained across recompositions / page transitions inside the
     * onboarding flow so the canonical preview the user sees on the ceremony
     * step is the same value that gets committed when they tap Save & Continue.
     *
     * Stored as a [ByteArray] so we can zero it deterministically on commit
     * (the array is consumed by [setupWithSecretKey] or
     * [setupSkippingSecretKey]). Process death drops this field; the
     * onboarding screen handles that case by regenerating on next reach of
     * the SK step.
     */
    private var pendingSecretKey: ByteArray? = null

    private val _pendingSecretKeyCanonical = MutableStateFlow<String?>(null)
    /**
     * Canonical printed form of the [pendingSecretKey] for display on the
     * SK ceremony step. Mirrors the format the Emergency Kit PDF uses
     * (`A3-XXXXX-XXXXX-XXXXX-XXXXX-XXXXXX`). Null until
     * [ensurePendingSecretKey] runs.
     *
     * The canonical String is a non-secret transit form (it carries the
     * same entropy as the raw bytes, but only this VM holds the raw bytes
     * themselves). Recomposition-safe to store in a StateFlow.
     */
    val pendingSecretKeyCanonical: StateFlow<String?> = _pendingSecretKeyCanonical.asStateFlow()

    /**
     * Idempotent: on first call generates a fresh 16-byte SK via SecureRandom
     * and publishes its canonical printed form on [pendingSecretKeyCanonical].
     * Subsequent calls are no-ops so a recomposition that re-runs the
     * LaunchedEffect cannot rotate the SK out from under a user mid-ceremony.
     *
     * Called from the SK ceremony step's first composition. The actual setup
     * commit happens later via [setupWithSecretKey] or [setupSkippingSecretKey].
     */
    fun ensurePendingSecretKey() {
        if (pendingSecretKey != null) return
        val raw = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH)
        SecureRandom().nextBytes(raw)
        pendingSecretKey = raw
        // Canonical form is needed for display; the raw bytes themselves
        // stay in pendingSecretKey for the eventual setup commit.
        _pendingSecretKeyCanonical.value =
            com.roufsyed.onekey.feature.secretkey.scan.formatCanonicalSkForPrint(
                com.roufsyed.onekey.feature.secretkey.scan.bytesToCanonicalSk(raw),
            )
    }

    /**
     * Drops the pending SK without setting up the vault. Used by the
     * onboarding back-stack when the user navigates back from the SK step
     * (e.g. to revise their master password) - the SK is regenerated on
     * the next reach of the ceremony step. Idempotent.
     */
    fun clearPendingSecretKey() {
        pendingSecretKey?.fill(0)
        pendingSecretKey = null
        _pendingSecretKeyCanonical.value = null
    }

    /**
     * The master password typed on the sign-up's password step, for the set-up that the Secret
     * Key step starts: [setupWithSecretKey] ("Save & Continue") or [setupSkippingSecretKey]. It is
     * kept here, in memory only, and never saved. So a new activity with this view model, after
     * a rotation or a switch to dark mode, still finds it, and a set-up that failed can be tried
     * again without typing it again. After Android closed the app, or only its activity, the view
     * model that comes next has none, and the sign-up shows the password step again.
     *
     * This view model owns the array. Each set-up hands the repository a copy of its own, which
     * is zeroed once that set-up has ended, so the password stays whole for another try. The
     * password itself is zeroed and dropped as soon as it is no longer needed: after a set-up
     * that worked, on Back from the Secret Key step and from the password step
     * ([clearPendingMasterPassword]), when a new one takes its place, when a restore from a
     * backup starts instead, when a sign-up that is finished already is taken up
     * ([resumeFinishedSetup]), and when this view model is cleared. Like [pendingSecretKey], it
     * is read and written on the main thread only.
     */
    private var pendingMasterPassword: CharArray? = null

    /** Whether a master password is kept for the Secret Key step (see [pendingMasterPassword]). */
    val hasPendingMasterPassword: Boolean get() = pendingMasterPassword != null

    /**
     * Keeps [password], typed on the password step, for the Secret Key step (see
     * [pendingMasterPassword]). This view model owns the array from now on. A password that was
     * kept before is zeroed.
     */
    fun keepPendingMasterPassword(password: CharArray) {
        pendingMasterPassword?.fill(' ')
        pendingMasterPassword = password
    }

    /**
     * Zeroes and drops the kept master password, as Back to the password step does.
     * Idempotent. A set-up that runs keeps its own copy.
     */
    fun clearPendingMasterPassword() {
        pendingMasterPassword?.fill(' ')
        pendingMasterPassword = null
    }

    /**
     * The last set-up that the Secret Key step started. While it is active, neither
     * [setupWithSecretKey] nor [setupSkippingSecretKey] starts another.
     */
    private var setupJob: Job? = null

    /**
     * Completes onboarding with the SK feature enabled, with the master password that
     * [keepPendingMasterPassword] handed over. Returns whether it started the set-up. It starts
     * none while another set-up of the Secret Key step runs, so two quick taps start one, nor
     * without a kept master password.
     *
     * The repository gets copies of the kept password and of the [pendingSecretKey] that only
     * this set-up uses: Back ([clearPendingMasterPassword], [clearPendingSecretKey]) and the
     * screen closing ([onCleared]) zero the kept ones, also while the set-up runs on, and the
     * set-up still saves the SK that the step showed. Both copies are zeroed once the set-up has
     * ended, however it ends. The kept password and the pending SK themselves are dropped only
     * on success; a call made after that finds no password and starts nothing.
     *
     * On success:
     *  - The vault is set up under the SK-aware verifier
     *    (`K = Argon2id(MP || SK, salt, params)`).
     *  - The SK is wrapped under a fresh Keystore alias and persisted.
     *  - SP_SECRET_KEY_ENABLED is flipped to true.
     *  - The in-memory SK is installed into [SecretKeyHolder] so the
     *    Emergency Kit save prompt can render the printed form.
     *  - [AuthUiState.SetupComplete] is emitted; the onboarding screen
     *    navigates to the kit save flow.
     *  - The pending SK and the kept password are dropped, as Back drops
     *    them.
     *
     * Failure modes:
     *  - No pending SK (programmer error: caller forgot
     *    [ensurePendingSecretKey]) - surfaces as
     *    [AuthUiState.Error] with a generic message, and starts nothing.
     *  - Argon2id / Keystore / SP write failure - same as
     *    [setupMasterPasswordWithSecretKey]. The pending SK and the kept
     *    password stay, so the step still shows the SK that another try
     *    saves, with the same password. After an SP write failure, though,
     *    the auth store's guard refuses every save until 1Key restarts
     *    (AuthStoreGuard.latched), so another try fails too.
     */
    fun setupWithSecretKey(): Boolean {
        if (setupJob?.isActive == true) return false
        val keptPassword = pendingMasterPassword ?: return false
        val keptSk = pendingSecretKey ?: run {
            _state.value = AuthUiState.Error(
                "Internal error: no Secret Key was generated. Please go back and try again.",
            )
            return false
        }
        // This set-up's own copies, made on the main thread. Back and onCleared
        // zero and drop the kept password and the pending SK on the main thread,
        // each in one step, so a copy is never of a zeroed one, and zeroing them
        // later leaves the copies whole.
        val password = keptPassword.copyOf()
        val sk = keptSk.copyOf()
        // UNDISPATCHED: the coroutine runs at once, up to its first suspension,
        // also in a scope that is cancelled already, so the try below is entered
        // before this returns and its finally zeroes the copies on every path.
        setupJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            _state.value = AuthUiState.Loading
            try {
                // Argon2id verifier + vault key wrap (~600-1600ms) - off Main
                // so the Loading spinner paints. The repo zeros the password
                // copy only once its save has succeeded; the finally below
                // zeros it on every path.
                val result = withContext(Dispatchers.Default) {
                    if (password.size < 8) {
                        AppResult.Error(IllegalArgumentException("Master password must be at least 8 characters"))
                    } else {
                        authRepository.setupMasterPasswordWithSecretKey(password, sk)
                    }
                }
                _state.value = when (result) {
                    is AppResult.Success -> {
                        appPrefs.setLastMasterPasswordTimestamp(System.currentTimeMillis())
                        // The repo installs the SK into the holder. The kit
                        // save page reads it from there through
                        // SecretKeySettingsViewModel, so this VM drops its
                        // own copy below.
                        AuthUiState.SetupComplete
                    }
                    is AppResult.Error -> AuthUiState.Error(result.message ?: "Setup failed")
                }
                if (result is AppResult.Success) {
                    // The holder has its own copy of the SK now: drop the
                    // pending SK and the password, as Back does.
                    clearPendingSecretKey()
                    clearPendingMasterPassword()
                }
            } finally {
                // withContext returns or throws only once its block has
                // ended, also when this coroutine was cancelled, so the
                // repository no longer reads the copies.
                sk.fill(0)
                password.fill(' ')
            }
        }
        return true
    }

    /**
     * Completes onboarding WITHOUT the SK feature, with the master password that
     * [keepPendingMasterPassword] handed over. Records the user's explicit
     * opt-out (`sk_opted_out=true`) so the Settings screen surfaces the
     * "you opted out" tile. Returns whether it started the set-up, which it
     * does as [setupWithSecretKey] does: one set-up at a time, only with a
     * kept master password, and on a copy of it.
     *
     * Called from the OnboardingScreen after the user confirms the
     * [SecretKeySkipOnboardingDialog]. The pending SK never reaches the
     * Keystore on this path. It is zeroed and dropped with the kept password
     * once the MP-only setup has worked; after a failure both stay, so the
     * step still shows the SK that "Save & Continue" would save.
     */
    fun setupSkippingSecretKey(): Boolean {
        if (setupJob?.isActive == true) return false
        // This set-up's own copy, made on the main thread, as in setupWithSecretKey.
        val password = pendingMasterPassword?.copyOf() ?: return false
        // UNDISPATCHED, as in setupWithSecretKey, so the finally zeroes the copy.
        setupJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            _state.value = AuthUiState.Loading
            try {
                val result = withContext(Dispatchers.Default) {
                    if (password.size < 8) {
                        AppResult.Error(IllegalArgumentException("Master password must be at least 8 characters"))
                    } else {
                        authRepository.setupMasterPasswordOptingOutOfSecretKey(password)
                    }
                }
                if (result is AppResult.Success) {
                    appPrefs.setLastMasterPasswordTimestamp(System.currentTimeMillis())
                }
                _state.value = when (result) {
                    is AppResult.Success -> AuthUiState.SetupComplete
                    is AppResult.Error -> AuthUiState.Error(result.message ?: "Setup failed")
                }
                if (result is AppResult.Success) {
                    // The opt-out flag is the only persistent state: the SK
                    // bytes never reached the Keystore. Drop them and the
                    // password, as Back does.
                    clearPendingSecretKey()
                    clearPendingMasterPassword()
                }
            } finally {
                // As in setupWithSecretKey: the repository no longer reads the copy.
                password.fill(' ')
            }
        }
        return true
    }

    fun unlockWithPassword(password: CharArray) {
        viewModelScope.launch {
            // Defense-in-depth: honor the lockout even if called programmatically while
            // the UI button is disabled. This stops automated callers from bypassing
            // the per-attempt Argon2id cost by retrying before the window expires.
            //
            // Read DataStore directly - the [passwordLockoutUntilMs] StateFlow lags
            // a concurrent [recordFailure] DataStore commit (the StateFlow collector
            // runs on `viewModelScope`, which is one dispatcher hop behind the write).
            // A fresh `.first()` on the underlying Flow guarantees a current value
            // with no race window.
            val lockoutUntil = passwordAttemptTracker.lockoutUntilMs.first()
            if (lockoutUntil != null && System.currentTimeMillis() < lockoutUntil) {
                password.fill(' ')
                val remainingSecs = ((lockoutUntil - System.currentTimeMillis()) / 1000).coerceAtLeast(1L)
                _state.value = AuthUiState.Error("Too many failed attempts. Try again in ${remainingSecs}s.")
                return@launch
            }

            _state.value = AuthUiState.Loading
            // Argon2id/PBKDF2 verifier check (~300-800ms) - keep off Main so the button
            // properly shows its spinner instead of freezing the UI on first tap.
            val result = withContext(Dispatchers.Default) { unlockVault.withPassword(password) }
            when (result) {
                is AppResult.Success -> {
                    passwordAttemptTracker.reset()
                    // Master password is the canonical "user has proved identity" signal.
                    // Reset the PIN AND biometric trackers too so the user isn't carrying
                    // lockout state forward into the next session.
                    pinAttemptTracker.reset()
                    biometricAttemptTracker.reset()
                    appPrefs.setLastMasterPasswordTimestamp(System.currentTimeMillis())
                    // Successful master-password proof: release the biometric block set
                    // by a prior too-many-failures auto-lock.
                    lockReasonStore.clear()
                    // And offer the PIN and biometric unlock again.
                    _quickUnlockUnavailable.value = false
                }
                is AppResult.Error -> {
                    // Only a wrong password counts. Any other failure came before the password
                    // was compared, or after it matched, and shows its own message below.
                    if (result.exception.isWrongCredential()) passwordAttemptTracker.recordFailure()
                }
            }
            when (result) {
                is AppResult.Success -> showUnlockedWhileOpen()
                is AppResult.Error -> _state.value = AuthUiState.Error(
                    result.message ?: if (result.exception.isWrongCredential()) "Invalid password" else "Unknown error"
                )
            }
        }
    }

    fun unlockWithPin(pin: CharArray) {
        viewModelScope.launch {
            // Defense-in-depth lockout check. The LockScreen UI also disables the PIN
            // field while the lockout window is active, but the repository must refuse
            // independently - otherwise an automated caller (or a future code path that
            // bypasses the UI) could brute-force at full Argon2id throughput.
            //
            // Read DataStore directly via `.first()` - the [pinLockoutUntilMs]
            // StateFlow lags a concurrent [recordFailure] commit, which would let a
            // fast retry slip through the gap on a fresh-per-Activity VM whose
            // StateFlow seed is `null` until the first upstream emission lands.
            val lockoutUntil = pinAttemptTracker.lockoutUntilMs.first()
            if (lockoutUntil != null && System.currentTimeMillis() < lockoutUntil) {
                pin.fill(' ')
                val remainingSecs = ((lockoutUntil - System.currentTimeMillis()) / 1000).coerceAtLeast(1L)
                _state.value = AuthUiState.Error("Too many wrong PINs. Try again in ${remainingSecs}s.")
                return@launch
            }

            _state.value = AuthUiState.Loading
            val result = withContext(Dispatchers.Default) { unlockVault.withPin(pin) }
            when (result) {
                is AppResult.Success -> {
                    pinAttemptTracker.reset()
                    showUnlockedWhileOpen()
                }
                is AppResult.Error -> {
                    val failure = result.exception
                    if (failure is AuthFailure.QuickUnlockUnavailable) {
                        switchToMasterPassword(failure)
                        return@launch
                    }
                    if (!failure.isWrongCredential()) {
                        // Not a wrong PIN: it came before the PIN was compared, or after it
                        // matched. It counts nothing and keeps the PIN pad up.
                        _state.value = AuthUiState.Error(result.message ?: "Unknown error")
                        return@launch
                    }
                    val cumulative = pinAttemptTracker.recordFailure()
                    if (cumulative >= MAX_PIN_ATTEMPTS) {
                        // Persistent across process death (via PinAttemptTracker) AND
                        // forces the master-password fallback for the rest of the session
                        // (via LockReason). The two layers compose: the tracker ensures
                        // brute-force can't bypass the limit by killing the app; the lock
                        // reason ensures the user is bounced to master password until they
                        // prove identity that way (which clears both).
                        lockReasonStore.set(LockReason.TooManyFailedPinAttempts)
                        authRepository.lock()
                        _events.emit(AuthEvent.PinAttemptsExhausted)
                        // Compute the lockout duration directly from the just-returned
                        // cumulative count rather than reading pinLockoutUntilMs.value -
                        // the StateFlow may briefly lag the DataStore commit, which would
                        // make the message say "please use your master password" without
                        // a countdown even when one is in effect. Using `cumulative`
                        // gives a deterministic, race-free message.
                        val lockoutMs = lockoutDurationMs(cumulative)
                        val remainingSecs = if (lockoutMs != null) (lockoutMs / 1000L).coerceAtLeast(1L) else 0L
                        _state.value = AuthUiState.Error(
                            if (remainingSecs > 0) "Too many wrong PINs. Try again in ${remainingSecs}s, or use your master password."
                            else "Too many wrong PINs - please use your master password."
                        )
                    } else {
                        val remaining = MAX_PIN_ATTEMPTS - cumulative
                        _state.value = AuthUiState.Error(
                            if (remaining == 1) "Wrong PIN - 1 attempt remaining."
                            else "Wrong PIN - $remaining attempts remaining."
                        )
                    }
                }
            }
        }
    }

    /**
     * Unlocks the vault using a successful biometric authentication that the caller
     * has already obtained via [androidx.biometric.BiometricPrompt].
     *
     * Threat-model note - **biometric is a SOFT GATE**, not a cryptographic one.
     * The wrap key in `AuthRepositoryImpl.unlockWithBiometric` is wrapped with
     * `setUserAuthenticationRequired(false)` (`CryptoManager.kt`), which means the
     * Keystore will unwrap it any time the calling process can load it - no
     * `CryptoObject` is bound to the BiometricPrompt. We rely on the prompt's UX
     * confirmation, the lock-reason gate, and the [BiometricAttemptTracker] to
     * approximate the security a hardware-bound key would provide.
     *
     * Future upgrade: if this ever moves to `setUserAuthenticationRequired(true)`
     * plus a `BiometricPrompt.CryptoObject`, callers MUST also handle
     * [java.security.KeyPermanentlyInvalidatedException], which the OS throws when
     * the user enrols a new fingerprint/face after vault setup. Until then, that
     * exception cannot fire on the current path and no catch is needed.
     */
    fun unlockWithBiometric() {
        viewModelScope.launch {
            // Defensive - if a stale BiometricPrompt completes after we've already locked
            // out for too-many-failures, refuse the unlock. The button is hidden on
            // LockScreen when lockReason is set, but the in-flight prompt can still fire.
            //
            // Use [LockReasonStore.latest] (DataStore-direct read), NOT `reason.value`
            // (the StateFlow). The store's `set` is suspend and commits to DataStore;
            // the StateFlow collector on `appScope` propagates the new value
            // *asynchronously*. A concurrent [recordBiometricFailure] that just hit
            // the 3-strike threshold could land in DataStore before this method runs
            // but not yet be visible in `reason.value` - leaving a race window where
            // a fast biometric success unlocks the vault despite the just-set reason.
            // `.latest()` closes that window.
            if (lockReasonStore.latest() != null) {
                _state.value = AuthUiState.Error(
                    "Use your master password - biometric is paused after recent failures."
                )
                return@launch
            }
            _state.value = AuthUiState.Loading
            when (val result = authRepository.unlockWithBiometric()) {
                is AppResult.Success -> {
                    biometricAttemptTracker.reset()
                    showUnlockedWhileOpen()
                }
                is AppResult.Error -> {
                    val failure = result.exception
                    if (failure is AuthFailure.QuickUnlockUnavailable) {
                        switchToMasterPassword(failure)
                    } else {
                        _state.value = AuthUiState.Error(result.message ?: "Biometric unlock failed")
                    }
                }
            }
        }
    }

    /**
     * Ends a PIN or biometric unlock that [failure] stopped because that unlock cannot work right
     * now: turns [quickUnlockUnavailable] on, shows the failure's text and sends
     * [AuthEvent.QuickUnlockUnavailable]. It counts nothing: the unlock checked nothing that the
     * user gave.
     */
    private suspend fun switchToMasterPassword(failure: AuthFailure.QuickUnlockUnavailable) {
        _quickUnlockUnavailable.value = true
        _state.value = AuthUiState.Error(failure.method.text)
        _events.emit(AuthEvent.QuickUnlockUnavailable)
    }

    /**
     * Ends an unlock that succeeded: [AuthUiState.Unlocked] for as long as the vault is open.
     * If it is locked again, already by now or later, the state goes back to [AuthUiState.Idle],
     * ready for another try. A state that something else has set meanwhile, such as an error or
     * a completed set-up, stays.
     *
     * It reads the vault's own state, a StateFlow, and not [isUnlocked], which follows a moment
     * later and could still say locked here. If the vault locks and opens again before this
     * notices, it is open, and Unlocked is still right.
     */
    private suspend fun showUnlockedWhileOpen() {
        val vaultOpen = authRepository.isUnlocked()
        if (vaultOpen.first()) {
            _state.value = AuthUiState.Unlocked
            vaultOpen.first { open -> !open }
            _state.compareAndSet(AuthUiState.Unlocked, AuthUiState.Idle)
        } else {
            _state.compareAndSet(AuthUiState.Loading, AuthUiState.Idle)
        }
    }

    /**
     * Whether the vault is open right now. The unlock screens ask before they hand over to the
     * screen after them: their copy of [state] stands still while the app is in the background,
     * and their unlock animation can end there, after a lock. If the vault is locked, the state
     * goes back to [AuthUiState.Idle] here, so the screen is never left waiting for a handover.
     */
    suspend fun confirmStillOpen(): Boolean {
        val open = authRepository.isUnlocked().first()
        if (!open) _state.compareAndSet(AuthUiState.Unlocked, AuthUiState.Idle)
        return open
    }

    /**
     * Called by LockScreen on each `onAuthenticationFailed` from the BiometricPrompt
     * (wrong finger / wrong face). Mirrors the PIN exhaustion shape: count down, surface
     * an "X remaining" message that the user sees when they dismiss the prompt, on zero
     * persist a lock reason, force the master-password fallback, and reset the counter.
     */
    fun recordBiometricFailure() {
        viewModelScope.launch {
            // Once we've already escalated to a lock reason, additional failures from a
            // still-visible BiometricPrompt are noise - the user is in master-password-only
            // mode and the count is meaningless. Don't decrement past the threshold.
            // Read DataStore directly for the same reason `unlockWithBiometric` does.
            if (lockReasonStore.latest() != null) return@launch

            val cumulative = biometricAttemptTracker.recordFailure()
            if (cumulative >= BiometricAttemptTracker.MAX_FAILURES) {
                // Set the lock reason BEFORE locking so any concurrent reader of
                // [LockReasonStore.latest] post-lock sees the new value. Both
                // primitives are DataStore-backed and `set` is suspend, so this
                // sequence is race-free for downstream readers.
                //
                // Do NOT reset the tracker here. Matches PinAttemptTracker semantics:
                // the persistent record of "user crossed the threshold" must survive
                // until a successful master-password proof clears it. Resetting at
                // threshold would let a forced restart show "3 attempts remaining"
                // again and (with the lock-reason gating) silently waste real budget
                // on every retry burst.
                lockReasonStore.set(LockReason.TooManyFailedBiometricAttempts)
                authRepository.lock()
                _state.value = AuthUiState.Error(
                    "Too many wrong biometric attempts - please use your master password."
                )
            } else {
                val remaining = BiometricAttemptTracker.MAX_FAILURES - cumulative
                _state.value = AuthUiState.Error(
                    if (remaining == 1)
                        "Wrong biometric - 1 attempt remaining."
                    else
                        "Wrong biometric - $remaining attempts remaining."
                )
            }
        }
    }

    /**
     * Settings → Change PIN, step 0: confirms the user knows the current PIN before
     * we let them change it. Pure verification - no vault key touched. Local-counter
     * lockout (3 attempts) that disables the PIN field for this session but keeps the
     * vault unlocked, since the user is already authenticated to the vault. Only a wrong
     * PIN counts; any other failure is sent with its own message ([AuthEvent.CurrentPinCheckError]).
     */
    fun verifyCurrentPin(pin: CharArray) {
        viewModelScope.launch {
            _state.value = AuthUiState.Loading
            val result = withContext(Dispatchers.Default) { authRepository.verifyPin(pin) }
            _state.value = AuthUiState.Idle
            when (result) {
                is AppResult.Success -> {
                    currentPinAttemptsRemaining = MAX_CURRENT_PIN_ATTEMPTS
                    _events.emit(AuthEvent.CurrentPinVerified)
                }
                is AppResult.Error -> {
                    if (!result.exception.isWrongCredential()) {
                        _events.emit(AuthEvent.CurrentPinCheckError(result.message ?: "Unknown error"))
                        return@launch
                    }
                    currentPinAttemptsRemaining--
                    if (currentPinAttemptsRemaining <= 0) {
                        currentPinAttemptsRemaining = MAX_CURRENT_PIN_ATTEMPTS
                        _events.emit(AuthEvent.CurrentPinExhausted)
                    } else {
                        _events.emit(AuthEvent.CurrentPinFailed(currentPinAttemptsRemaining))
                    }
                }
            }
        }
    }

    /**
     * Settings → Change PIN → Forgot PIN: verify the master password to bypass the
     * current-PIN check. Mirrors removePinWithVerification's lockout shape - uses the
     * shared AuthAttemptsStore so navigating Security ↔ top-level Settings can't reset
     * the count, three wrong attempts persist a lock reason and lock the vault. Only a
     * wrong password counts; any other failure is sent with its own message
     * ([AuthEvent.PinChangeMasterPasswordCheckError]).
     */
    fun verifyMasterPasswordForPinChange(password: CharArray) {
        viewModelScope.launch {
            _state.value = AuthUiState.Loading
            try {
                val result = withContext(Dispatchers.Default) {
                    authRepository.unlockWithPassword(password)
                }
                // Settings runs this with the vault open, and an unlock of an open vault
                // keeps the key it holds. This is a check, not an unlock, so the state goes
                // back to Idle rather than on to Unlocked.
                _state.value = AuthUiState.Idle
                when (result) {
                    is AppResult.Success -> {
                        authAttemptsStore.resetBiometricEnable()
                        _events.emit(AuthEvent.MasterPasswordVerifiedForPinChange)
                    }
                    is AppResult.Error -> {
                        if (!result.exception.isWrongCredential()) {
                            _events.emit(AuthEvent.PinChangeMasterPasswordCheckError(result.message ?: "Unknown error"))
                            return@launch
                        }
                        val attempts = authAttemptsStore.incrementBiometricEnable()
                        if (attempts >= MAX_BIOMETRIC_ATTEMPTS) {
                            authAttemptsStore.resetBiometricEnable()
                            lockReasonStore.set(LockReason.TooManyFailedAttempts("PIN change"))
                            authRepository.lock()
                            _events.emit(AuthEvent.PinChangeVaultLocked)
                        } else {
                            _events.emit(
                                AuthEvent.PinChangeMasterPasswordFailed(MAX_BIOMETRIC_ATTEMPTS - attempts)
                            )
                        }
                    }
                }
            } finally {
                password.fill(' ')
            }
        }
    }

    fun setupPin(pin: CharArray) {
        viewModelScope.launch {
            _state.value = AuthUiState.Loading
            val result = withContext(Dispatchers.Default) { authRepository.setupPin(pin) }
            _state.value = when (result) {
                is AppResult.Success -> AuthUiState.SetupComplete
                is AppResult.Error -> AuthUiState.Error(result.message ?: "Failed to set PIN")
            }
        }
    }

    fun lock() {
        viewModelScope.launch { authRepository.lock() }
    }

    fun setBiometricError(message: String) { _state.value = AuthUiState.Error(message) }

    fun clearError() { if (_state.value is AuthUiState.Error) _state.value = AuthUiState.Idle }

    private companion object {
        const val MAX_PIN_ATTEMPTS = 3
        const val MAX_BIOMETRIC_ATTEMPTS = 3
        const val MAX_CURRENT_PIN_ATTEMPTS = 3
    }

    private val _restoreGaps = MutableStateFlow<RestoreGaps?>(null)

    /**
     * What the restore from a backup that made this sign-up's vault could not bring back, for the
     * "Your vault is ready" page. Null until such a restore has worked, so a sign-up that made a
     * new vault has none. Each restore sets it right before [state] becomes SetupComplete. It is
     * kept in memory only, in this view model, which a rotation keeps, and a lock too: the sign-up
     * stays under the Lock screen. After Android closed the app it is gone, and the sign-up that
     * comes back then hands over to the vault without that page.
     */
    val restoreGaps: StateFlow<RestoreGaps?> = _restoreGaps.asStateFlow()

    /**
     * What [restoreGaps] says after a restore that imported [result]. A passkey that could not be
     * read counts on its own, not with the passkeys that could not be saved: importing the same
     * backup again would not read it either.
     */
    private fun restoreGapsOf(result: ImportResult) = RestoreGaps(
        unsavedPasskeys = result.unsavedPasskeys,
        unreadablePasskeys = result.unreadablePasskeys,
        unreadEntries = result.failed.size,
    )

    /**
     * Decrypts an encrypted 1Key backup, creates the vault using the backup password as the
     * master password, and imports the credentials - all in one step for onboarding.
     *
     * The [password] CharArray is zeroed inside [setupFromBackup] (by AuthRepository) and again
     * in the finally block as a safety net. The restore takes the place of a sign-up with a
     * typed master password, so a kept one is zeroed and dropped at once (see
     * [pendingMasterPassword]).
     */
    fun restoreFromEncryptedBackup(uri: Uri, password: CharArray, context: Context) {
        clearPendingMasterPassword()
        viewModelScope.launch {
            _state.value = AuthUiState.Loading
            val tmpFile = File(context.cacheDir, "restore.1key")
            // Defensive copy of the password so we can preserve it for the
            // SK-required pivot path WITHOUT relying on the caller's array
            // surviving the zeroing inside setupFromBackup.
            val passwordSnapshot = password.copyOf()
            var pivotedToSkRequired = false
            try {
                // Detect a missing or revoked URI explicitly so the user sees a clean message
                // instead of a cryptic decryption failure further down the pipeline.
                val copied = withContext(Dispatchers.IO) {
                    runCatching {
                        val input = context.contentResolver.openInputStream(uri) ?: return@runCatching false
                        input.use { inp -> tmpFile.outputStream().use { os -> inp.copyTo(os) } }
                        true
                    }.getOrDefault(false)
                }
                if (!copied) {
                    _state.value = AuthUiState.Error(
                        "Couldn't read the backup file. It may have been moved, deleted, or the app no longer has permission."
                    )
                    return@launch
                }

                // Peek the encrypted-parse result FIRST so we can pivot to
                // SK-needed before any vault state is written. parseEncrypted
                // distinguishes SecretKeyRequired from a plain Failure; the
                // SK-required branch is a control-flow pivot, not an error.
                val parseResult = withContext(Dispatchers.Default) {
                    importer.parseEncrypted(tmpFile.absolutePath, password.copyOf(), secretKey = null)
                }
                when (parseResult) {
                    is EncryptedParseResult.SecretKeyRequired -> {
                        // Pivot to the SK scanner UI. Preserve the password and
                        // uri so the retry after scan does not require the user
                        // to re-type or re-pick. The tmpFile is deleted here -
                        // the retry path re-reads the original URI which is
                        // still valid for the SAF session.
                        pivotedToSkRequired = true
                        _state.value = AuthUiState.SecretKeyRequiredForRestore(
                            pendingUri = uri,
                            pendingPassword = passwordSnapshot,
                            backupCreatedAtMs = parseResult.createdAtMs,
                            backupVaultVersion = parseResult.vaultVersion,
                        )
                    }
                    is EncryptedParseResult.Failure -> {
                        _state.value = AuthUiState.Error(parseResult.message)
                    }
                    is EncryptedParseResult.Success -> {
                        // Decryption succeeded with no SK requirement (V4 or
                        // V5-FLAGS=0 envelope). Set up the MP-only vault and
                        // import the credentials. We fall back to the
                        // SetupFromBackupUseCase path so the existing
                        // password-snapshot-then-setup logic stays canonical;
                        // the use case re-parses but the second parse is
                        // cheap relative to the Argon2id cost of setup.
                        when (val result = withContext(Dispatchers.Default) {
                            setupFromBackup(password, tmpFile.absolutePath)
                        }) {
                            is AppResult.Success -> {
                                appPrefs.setLastMasterPasswordTimestamp(System.currentTimeMillis())
                                _restoreGaps.value = restoreGapsOf(result.data)
                                _state.value = AuthUiState.SetupComplete
                            }
                            is AppResult.Error ->
                                _state.value = AuthUiState.Error(result.message ?: "Restore failed")
                        }
                    }
                }
            } finally {
                withContext(Dispatchers.IO) { tmpFile.delete() }
                if (!pivotedToSkRequired) {
                    // Zero both copies. On the SK-required pivot the snapshot
                    // is the one preserved in the UI state for retry; zeroing
                    // it here would break that flow. The retry path
                    // (restoreFromEncryptedBackupWithSecretKey) is responsible
                    // for zeroing the snapshot when it finishes.
                    passwordSnapshot.fill(' ')
                }
                password.fill(' ')
            }
        }
    }

    /**
     * Restore-from-backup-with-SK retry. Called from the OnboardingScreen
     * after the user scans their Emergency Kit QR (or types the SK by hand).
     *
     * Contract: [canonicalSk] is the bare 26-character Crockford base32
     * canonical SK string (no dashes, no prefix). The VM decodes it into
     * raw bytes, parses the backup file with the SK, and on success calls
     * [AuthRepository.setupWithSecretKeyFromBackup] to commit the vault key,
     * verifier, and wrapped-SK blob in a single edit().commit(). It then
     * imports the backup with [SetupFromBackupUseCase.importEntries], the step
     * that the restore without a Secret Key uses too.
     *
     * The [pendingPassword] / [pendingUri] are pulled from the current
     * [AuthUiState.SecretKeyRequiredForRestore]; this method refuses to run
     * when the state is anything else.
     *
     * Memory hygiene:
     *  - The decoded raw SK bytes are zeroed in finally.
     *  - The pendingPassword from the state is zeroed in finally.
     *  - On Malformed / WrongVersion / wrong-password we surface an error
     *    and KEEP the SecretKeyRequiredForRestore state so the user can
     *    retry the scan without re-uploading the file.
     */
    fun restoreFromEncryptedBackupWithSecretKey(
        canonicalSk: String,
        context: Context,
    ) {
        val current = _state.value
        if (current !is AuthUiState.SecretKeyRequiredForRestore) {
            return
        }
        val uri = current.pendingUri
        // Work on a defensive copy so the finally's password.fill(' ') below
        // does NOT poison the snapshot we re-emit on retry-failure. The
        // prior snapshot (current.pendingPassword) is zeroed immediately so
        // only ONE live copy of the master password exists at a time, in our
        // local `password` variable. On retry-failure we publish a fresh
        // copy via current.copy(pendingPassword = password.copyOf(), ...);
        // on Success the local copy is the last to die in the finally.
        val password = current.pendingPassword.copyOf()
        current.pendingPassword.fill(' ')
        viewModelScope.launch {
            _state.value = AuthUiState.Loading
            val tmpFile = File(context.cacheDir, "restore_sk.1key")
            var skBytes: ByteArray? = null
            try {
                // Decode the canonical SK string into raw bytes. Failure here
                // (bad QR scan, hand-typed typo) is a recoverable error - the
                // file and password stay alive for the next retry.
                val decoded = try {
                    canonicalSkToBytes(canonicalSk)
                } catch (e: IllegalArgumentException) {
                    // Restore the pivot state with the malformed-SK message
                    // attached so the SK input UI can render it in
                    // supportingText. Allocate a fresh password copy so the
                    // re-emitted state does not alias our local working
                    // buffer (which the finally below zeros).
                    _state.value = current.copy(
                        pendingPassword = password.copyOf(),
                        error = e.message ?: "The Secret Key value couldn't be read. Please scan again.",
                    )
                    return@launch
                }
                skBytes = decoded

                val copied = withContext(Dispatchers.IO) {
                    runCatching {
                        val input = context.contentResolver.openInputStream(uri) ?: return@runCatching false
                        input.use { inp -> tmpFile.outputStream().use { os -> inp.copyTo(os) } }
                        true
                    }.getOrDefault(false)
                }
                if (!copied) {
                    // The file went away between the original pick and this
                    // retry. This is unrecoverable from the pivot state, so
                    // drop to a plain Error - the user has to re-pick.
                    _state.value = AuthUiState.Error(
                        "Couldn't read the backup file. It may have been moved, deleted, or the app no longer has permission."
                    )
                    return@launch
                }
                // Parse the file with the SK. parseEncrypted's contract
                // zeros its password argument; pass a copy so the original
                // remains alive for setupWithSecretKeyFromBackup.
                val parseResult = withContext(Dispatchers.Default) {
                    importer.parseEncrypted(
                        path = tmpFile.absolutePath,
                        password = password.copyOf(),
                        secretKey = decoded,
                    )
                }
                when (parseResult) {
                    is EncryptedParseResult.SecretKeyRequired -> {
                        // SK didn't match the FLAGS bit - should not happen
                        // here because we passed an SK; treat as a corrupt
                        // file but keep the pivot alive so the user can
                        // retry with a different Secret Key. Re-emit the
                        // pivot with a fresh password copy so a subsequent
                        // retry holds clean bytes.
                        _state.value = current.copy(
                            pendingPassword = password.copyOf(),
                            error = "The backup is corrupted or the Secret Key was rejected.",
                        )
                    }
                    is EncryptedParseResult.Failure -> {
                        _state.value = current.copy(
                            pendingPassword = password.copyOf(),
                            error = parseResult.message,
                        )
                    }
                    is EncryptedParseResult.Success -> {
                        // Commit the SK-enabled vault state. Use a fresh
                        // password copy because setupWithSecretKeyFromBackup
                        // zeros its argument internally.
                        val setupResult = withContext(Dispatchers.Default) {
                            authRepository.setupWithSecretKeyFromBackup(
                                password = password.copyOf(),
                                secretKey = decoded,
                            )
                        }
                        when (setupResult) {
                            is AppResult.Success -> {
                                // Import the parsed credentials and their
                                // passkeys into the freshly-set-up vault.
                                val importResult = withContext(Dispatchers.Default) {
                                    setupFromBackup.importEntries(parseResult.parsed)
                                }
                                if (importResult is AppResult.Error) {
                                    _state.value = AuthUiState.Error(
                                        importResult.message ?: "Restore failed",
                                    )
                                    return@launch
                                }
                                appPrefs.setLastMasterPasswordTimestamp(System.currentTimeMillis())
                                _restoreGaps.value = restoreGapsOf((importResult as AppResult.Success).data)
                                _state.value = AuthUiState.SetupComplete
                            }
                            is AppResult.Error -> {
                                _state.value = current.copy(
                                    pendingPassword = password.copyOf(),
                                    error = setupResult.message ?: "Restore failed",
                                )
                            }
                        }
                    }
                }
            } finally {
                withContext(Dispatchers.IO) { tmpFile.delete() }
                skBytes?.fill(0)
                // Zero this method's local working copy. The pivot snapshot
                // held by the UI state is either (a) a fresh copy emitted on
                // retry-failure, or (b) zeroed at function entry on Success.
                // Either way, this fill does NOT touch any other live copy.
                password.fill(' ')
            }
        }
    }

    /**
     * Cancels the SK-required-restore pivot and returns the UI to Idle. Zeros
     * the preserved password CharArray so the next attempt requires a fresh
     * type-in. Called when the user dismisses the SK scanner without scanning.
     */
    fun clearPendingSecretKeyRestore() {
        val current = _state.value
        if (current is AuthUiState.SecretKeyRequiredForRestore) {
            current.pendingPassword.fill(' ')
        }
        _state.value = AuthUiState.Idle
    }

    /**
     * Clears the `error` field on the current SK-required pivot state while
     * keeping the file / password snapshot alive. Called when the user starts
     * typing a fresh Secret Key value after a failed retry so the supportingText
     * disappears as soon as they edit the input. No-op if the state is anything
     * other than [AuthUiState.SecretKeyRequiredForRestore].
     */
    fun clearSkRestoreError() {
        val current = _state.value as? AuthUiState.SecretKeyRequiredForRestore ?: return
        if (current.error != null) {
            _state.value = current.copy(error = null)
        }
    }

    override fun onCleared() {
        super.onCleared()
        pendingSecretKey?.fill(0)
        pendingSecretKey = null
        clearPendingMasterPassword()
        val current = _state.value
        if (current is AuthUiState.SecretKeyRequiredForRestore) {
            current.pendingPassword.fill(' ')
        }
    }
}
