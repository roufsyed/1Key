package com.roufsyed.onekey.feature.settings.presentation.viewmodel

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.isWrongCredential
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.security.AuthAttemptsStore
import com.roufsyed.onekey.core.security.AuthChanges
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.HardwareKeyIsolationProbe
import com.roufsyed.onekey.core.security.HardwareKeyIsolationStatus
import com.roufsyed.onekey.core.security.HardwareKeyIsolationTier
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_SECRET_KEY_PREFIX
import com.roufsyed.onekey.core.security.LockReason
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.core.security.SP_SK_GENERATED_AT
import com.roufsyed.onekey.core.security.SP_SK_LAST_KIT_DOWNLOAD_AT
import com.roufsyed.onekey.core.security.SP_SK_OPTED_OUT
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.SecretKeyKeystoreWrapper
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyDisableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyEnableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyRotateUseCase
import com.roufsyed.onekey.feature.secretkey.pdf.EmergencyKitPdfGenerator
import com.roufsyed.onekey.feature.secretkey.scan.bytesToCanonicalSk
import com.roufsyed.onekey.feature.secretkey.scan.formatCanonicalSkForPrint
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Named

private const val TAG = "SecretKeySettingsVM"

/**
 * Backup envelope version stamped into the QR `ver=` parameter. Locked at 5
 * to match the V5 envelope FLAGS encoding from Stage 4.
 */
private const val SK_QR_ENVELOPE_VERSION = 5

/**
 * Maximum number of wrong-password attempts the SK transition flows allow
 * before locking the vault and dumping the user back to the Lock screen.
 * Mirrors the policy used by the biometric-enable and KDF-migration flows
 * but uses a dedicated counter (challenger Issue 6) so a wrong attempt on
 * one SK action does not consume the budget for an unrelated security flow.
 */
private const val MAX_SK_ATTEMPTS = 3

/**
 * Storage-backing tier the SK Keystore alias resolved to. Mirrors the
 * shape used by [HardwareKeyIsolationStatus] but is sourced from the SK
 * alias' own KeyInfo so the UI distinguishes "SK in StrongBox" from
 * "vault key in StrongBox, SK fell back to TEE on this device". Defaults
 * to UNKNOWN until the SK Keystore alias has been minted.
 */
enum class SecretKeyStorageTier { UNKNOWN, STRONGBOX, TEE, SOFTWARE }

/**
 * The SK Keystore alias' storage tier before API 31, where its KeyInfo has no security level
 * and its isInsideSecureHardware ([insideSecureHardware]) is true for StrongBox and TEE alike.
 * The tier of the hardware isolation probe ([probe]) stands in for it, because the probe also
 * has the same-process StrongBox hint. While the probe has no result yet, or its result
 * describes the auth store key ([HardwareKeyIsolationStatus.passwordOnly]), the alias' own
 * [insideSecureHardware] decides: TEE or SOFTWARE.
 */
internal fun secretKeyStorageTierBelowApi31(
    probe: HardwareKeyIsolationStatus?,
    insideSecureHardware: Boolean,
): SecretKeyStorageTier =
    when (probe?.takeUnless { it.passwordOnly }?.tier) {
        HardwareKeyIsolationTier.STRONGBOX -> SecretKeyStorageTier.STRONGBOX
        HardwareKeyIsolationTier.TEE -> SecretKeyStorageTier.TEE
        HardwareKeyIsolationTier.SOFTWARE -> SecretKeyStorageTier.SOFTWARE
        null ->
            if (insideSecureHardware) SecretKeyStorageTier.TEE
            else SecretKeyStorageTier.SOFTWARE
    }

/**
 * Top-level state surface emitted to [com.roufsyed.onekey.feature.settings.presentation.screen.SettingsSecretKeyScreen].
 * Carries everything the screen needs to render its three states (off,
 * pending-kit, fully-enabled) without re-reading the wrapper or auth prefs.
 *
 *  - [isPresent] - true when SP_SECRET_KEY_ENABLED is set. Cold-start
 *    reflects what the wrapper sees after [SecretKeyKeystoreWrapper.activeBlob].
 *  - [generationDateMs] - wall-clock ms epoch when this SK took effect (the
 *    sign-up, an enable or a rotate). Null when none is stored, as after a
 *    Disable, a restore or a sign-up of an older version
 *    ([isEmergencyKitUpToDate] lists every case).
 *  - [lastKitDownloadAtMs] - wall-clock ms epoch of the most recent
 *    Emergency Kit save. Null when no save has occurred yet.
 *  - [storageBacking] - resolved tier for the SK Keystore alias.
 *  - [kitNotYetSavedAfterRotation] - true while SK is on and no kit saved
 *    on this device is known to hold it ([isEmergencyKitUpToDate], from the
 *    two times and the generation of the SK in use): after a sign-up or a
 *    restore with an SK, an enable or a rotate, until a kit is saved. False
 *    while SK is on only when [lastKitDownloadAtMs] is set. The status card
 *    of the Secret Key screen shows this same verdict, so the card and the
 *    reminder cannot disagree.
 *  - [corruptionDetected] - true when the wrapper reports the active blob
 *    is present but unwrapping fails (Keystore wiped under us, etc.).
 *    Cosmetic flag; the unlock path also surfaces a separate error.
 */
data class SecretKeyUiState(
    val isPresent: Boolean = false,
    val generationDateMs: Long? = null,
    val lastKitDownloadAtMs: Long? = null,
    val storageBacking: SecretKeyStorageTier = SecretKeyStorageTier.UNKNOWN,
    val kitNotYetSavedAfterRotation: Boolean = false,
    val corruptionDetected: Boolean = false,
    val optedOut: Boolean = false,
)

/**
 * The Secret Key for the Emergency Kit screens to show, from the view model's last read
 * of the in-memory [SecretKeyHolder] or from the Secret Key that an enable or rotate
 * just made.
 */
sealed interface KitSecretKeyPreview {

    /**
     * Not read yet, or dropped when Secret Key was turned off or the Emergency Kit screens went
     * away. Shown as "Loading...".
     */
    data object Loading : KitSecretKeyPreview

    /**
     * The Secret Key in the printed form the kit uses. [toString] leaves it out, so a log
     * line or a test message that prints this state cannot print the Secret Key.
     */
    data class Loaded(val printedForm: String) : KitSecretKeyPreview {
        override fun toString(): String = "Loaded"
    }

    /**
     * The holder held no Secret Key when it was read, or the read threw, so there is no
     * Secret Key to show and no kit can be saved. The save prompt shows [message] in place
     * of the Secret Key.
     */
    data object NotLoaded : KitSecretKeyPreview {
        val message: String = AuthFailure.SecretKeyNotLoaded.MESSAGE
    }
}

/**
 * One-shot events the screen consumes (toast / snackbar / navigation). The
 * VM emits via [MutableSharedFlow] with extraBufferCapacity=1 so a single
 * pending event survives configuration changes. Patterns mirror
 * [SettingsViewModel.event] / [SettingsEvent].
 */
sealed class SecretKeySettingsEvent {
    object EnableSucceeded : SecretKeySettingsEvent()
    object DisableSucceeded : SecretKeySettingsEvent()
    object RotateSucceeded : SecretKeySettingsEvent()
    data class WrongPassword(val attemptsRemaining: Int) : SecretKeySettingsEvent()
    object VaultLocked : SecretKeySettingsEvent()
    data class Error(val message: String) : SecretKeySettingsEvent()

    object KitSaved : SecretKeySettingsEvent()
    data class KitSaveFailed(val message: String) : SecretKeySettingsEvent()
    object PrintNotYetSupported : SecretKeySettingsEvent()
}

/**
 * Drives the Secret Key Settings surface. Composes three use cases (Enable
 * / Disable / Rotate), the in-memory holder, the on-disk wrapper, the PDF
 * generator, and the auth repository's MP-recheck helpers behind a
 * StateFlow-shaped UI contract.
 *
 * # Scope
 *
 * Stage 5 owns the use cases, the screens, and this VM. The wiring into
 * NavGraph is done here (Stage 5) but the related onboarding branch
 * (Issue 9) is Stage 7 work. This VM does NOT touch the onboarding flow.
 *
 * # Why a dedicated VM (not folded into SettingsViewModel)
 *
 * SettingsViewModel is already 600 lines and orchestrates a dozen unrelated
 * security flags. Folding the SK lifecycle in would push it past 1000
 * lines and entangle the SK lockout counter with the existing biometric
 * counter. A dedicated VM keeps the SK state machine inspectable in
 * isolation and lets the use-case orchestration share an instance scope
 * with the screen.
 *
 * # Lockout counter
 *
 * Per challenger Issue 6 this flow uses the dedicated SK counter on
 * [AuthAttemptsStore.incrementSecretKey] / [AuthAttemptsStore.resetSecretKey].
 * A user who fails three biometric-enable attempts can still attempt an
 * SK enable; conversely, three wrong SK attempts do not consume the
 * biometric budget. The two counters share the lockout policy (vault
 * locks on the third strike) but the budgets are independent.
 *
 * # A lock during a change
 *
 * A lock can close the Secret Key screen while an enable, disable or rotate
 * runs (unless "Pick up where you left off" is on, the screens are dropped
 * when the Lock screen comes up), and that cancels this view model's scope.
 * The use cases still finish a change that has started and return its
 * result. So each success path saves the change's metadata before anything
 * that can suspend, and the Secret Key screen that opens next shows what the
 * change left, including the reminder to save a kit for a new Secret Key.
 * Everything after that save is for the screen, so a success path whose
 * scope was cancelled stops right after it: an enable or a rotate zeroes the
 * new Secret Key it got back without making a printed form of it, and none
 * refreshes [state] or sends an event. A failure that comes back to a
 * cancelled scope is not handled ([handleTransitionError]).
 *
 * # Memory hygiene
 *
 * All three use cases zero the master-password CharArray in their finally
 * blocks. The VM does an additional `password.fill(' ')` after the use case
 * returns so any path through the VM (success, error, lockout) zeros the
 * array exactly once more. Idempotent re-zero is cheap and shields
 * against a future use-case refactor that drops its own finally.
 *
 * The fresh SK ByteArray returned by Enable / Rotate is consumed inline by
 * [bytesToCanonicalSk], or not at all when the scope was cancelled, and
 * zeroed before the function returns. The canonical printed-form String
 * emitted to the screen does NOT contain the raw bytes; it carries the
 * Crockford base32 encoding which is what the user sees on the PDF.
 */
@HiltViewModel
class SecretKeySettingsViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val enableUseCase: SecretKeyEnableUseCase,
    private val disableUseCase: SecretKeyDisableUseCase,
    private val rotateUseCase: SecretKeyRotateUseCase,
    private val wrapper: SecretKeyKeystoreWrapper,
    private val holder: SecretKeyHolder,
    private val pdfGenerator: EmergencyKitPdfGenerator,
    private val authAttemptsStore: AuthAttemptsStore,
    private val lockReasonStore: LockReasonStore,
    private val hardwareKeyIsolationProbe: HardwareKeyIsolationProbe,
    private val autoLockManager: AutoLockManager,
    @Named("auth") private val authPrefs: SharedPreferences,
    private val authStoreGuard: AuthStoreGuard,
) : ViewModel() {

    /**
     * Tells the inactivity/background timer that a system file picker
     * (SAF for the kit save) is about to open. The SAF picker
     * foregrounds the system Files app, which sends 1Key to the
     * background long enough for the standard background-lock timer
     * to fire. That would zero the in-memory Secret Key bytes BEFORE
     * the SAF callback returns, so the PDF generation in
     * [saveKitToUri] would have no SK plaintext to render. Mirrors
     * [com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthViewModel.notifyPickerLaunched]
     * and the same pattern in the Backup screen.
     *
     * Call IMMEDIATELY before launching the SAF picker. Match with
     * [notifyPickerDone] on the result callback (both null and
     * non-null URI branches).
     */
    fun notifyPickerLaunched() {
        autoLockManager.suppressForPicker()
    }

    /**
     * Companion to [notifyPickerLaunched]. Call from the SAF
     * `ActivityResultLauncher` callback regardless of whether the user
     * picked a URI or cancelled. Idempotent: multiple calls are safe.
     */
    fun notifyPickerDone() {
        autoLockManager.clearPickerSuppression()
    }

    private val _state = MutableStateFlow(SecretKeyUiState())
    /** Top-level UI state. Composed by the Secret Key Settings screen. */
    val state: StateFlow<SecretKeyUiState> = _state.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    /**
     * True while an enable / disable / rotate transition is in flight.
     * Disables the screen's action buttons so a double-tap or sleep-wake
     * cannot kick off a second migration mid-flight.
     */
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _isSavingKit = MutableStateFlow(false)
    /** True while a kit-save coroutine is writing to the user-chosen URI. */
    val isSavingKit: StateFlow<Boolean> = _isSavingKit.asStateFlow()

    private val _kitSecretKeyPreview = MutableStateFlow<KitSecretKeyPreview>(KitSecretKeyPreview.Loading)
    /**
     * The Secret Key for the Emergency Kit screens to show. Starts as
     * [KitSecretKeyPreview.Loading]. [refreshCanonicalKitPrintedForm] sets it from what the
     * holder holds then. Both Emergency Kit screens, the save prompt and the onboarding kit
     * page, follow the vault with [followVaultForKitPreview], and the end of the last one that
     * is up sets Loading. A successful enable or rotate sets the new Secret Key, and a
     * successful disable sets Loading again, unless this view model was cleared before the
     * change ended.
     */
    val kitSecretKeyPreview: StateFlow<KitSecretKeyPreview> = _kitSecretKeyPreview.asStateFlow()

    /** How many calls of [followVaultForKitPreview] run now. Only the main thread changes it. */
    private var kitPreviewFollowers = 0

    private val _lastKitDownloadAt = MutableStateFlow<Long?>(null)
    /**
     * Last-kit-download timestamp as a separate StateFlow so the save
     * prompt's Done-button gate observes it directly without re-deriving
     * from [state]. Mirrors [SecretKeyUiState.lastKitDownloadAtMs].
     */
    val lastKitDownloadAt: StateFlow<Long?> = _lastKitDownloadAt.asStateFlow()

    private val _event = MutableSharedFlow<SecretKeySettingsEvent>(extraBufferCapacity = 1)
    val event: SharedFlow<SecretKeySettingsEvent> = _event.asSharedFlow()

    private val _enableRequested = MutableStateFlow(false)
    /**
     * Set to true when the user dismisses the pre-enable explainer with
     * "Continue", signalling that [SettingsSecretKeyScreen] should mount
     * the master-password reauth dialog. The dialog calls
     * [clearEnableRequested] once it lands, so a back-out from the dialog
     * does not re-trigger when the user revisits the screen.
     *
     * Lives on the VM (not in screen-local `remember`) because the
     * explainer is a separate composable and the navigation pop returns
     * focus to a fresh SettingsSecretKeyScreen instance whose local
     * remember state has been recreated. The VM survives across the pop.
     */
    val enableRequested: StateFlow<Boolean> = _enableRequested.asStateFlow()

    /**
     * Called by the explainer screen's Continue handler (via NavGraph)
     * to signal the user has acknowledged the explainer and now wants
     * to enter their master password. Idempotent: a repeated call
     * before [clearEnableRequested] is a no-op.
     */
    fun markEnableRequested() {
        _enableRequested.value = true
    }

    /**
     * Called by [SettingsSecretKeyScreen] once the reauth dialog has
     * landed (or been dismissed) so the flag does not re-fire on a
     * subsequent recomposition.
     */
    fun clearEnableRequested() {
        _enableRequested.value = false
    }

    init {
        // Cold-start sync: pull the current isPresent / generation date /
        // last-kit-download bookkeeping out of auth prefs.
        refreshState()
        // The HW isolation probe is also kicked from SettingsViewModel.init;
        // calling start() here is idempotent so a user who entered the SK
        // screen without first opening top-level Settings still gets a
        // probe result.
        hardwareKeyIsolationProbe.start()
    }

    /**
     * Re-reads the wrapper / authPrefs and republishes [state]. Called from
     * [init] and after each successful transition. Reads are cheap enough
     * (one EncryptedSharedPreferences fetch per field) that we do not
     * memoise.
     *
     * @param unsaved the metadata a transition meant to save when that save did not
     *   reach storage. The guard has then put the old values back in memory, so they
     *   are not read back: an old kit stamp would count as a kit saved for the new
     *   Secret Key.
     */
    private fun refreshState(unsaved: UnsavedMetadata? = null) {
        viewModelScope.launch {
            val isPresent = authRepository.isSecretKeyEnabled()
            val generationDateMs =
                if (unsaved != null) unsaved.generatedAtMs else readLongOrNull(SP_SK_GENERATED_AT)
            // Every transition removes the kit stamp.
            val lastKitDownloadAtMs =
                if (unsaved != null) null else readLongOrNull(SP_SK_LAST_KIT_DOWNLOAD_AT)
            val kitNotYetSavedAfterRotation = isPresent &&
                !isEmergencyKitUpToDate(generationDateMs, lastKitDownloadAtMs, wrapper.activeVersion())
            val corruptionDetected = isPresent && runCatching { wrapper.activeBlob() }
                .getOrNull() == null
            val storageBacking = if (isPresent) resolveStorageTier() else SecretKeyStorageTier.UNKNOWN
            _state.value = SecretKeyUiState(
                isPresent = isPresent,
                generationDateMs = generationDateMs,
                lastKitDownloadAtMs = lastKitDownloadAtMs,
                storageBacking = storageBacking,
                kitNotYetSavedAfterRotation = kitNotYetSavedAfterRotation,
                corruptionDetected = corruptionDetected,
                optedOut = !isPresent &&
                    (unsaved?.optedOut ?: authPrefs.getBoolean(SP_SK_OPTED_OUT, false)),
            )
            _lastKitDownloadAt.value = lastKitDownloadAtMs
        }
    }

    /**
     * The Secret Key metadata a transition meant to save, for [refreshState] when that
     * save did not reach storage. A transition also always removes the kit stamp.
     *
     * @property generatedAtMs the generation time it meant to save, or null when it
     *   meant to remove it.
     * @property optedOut the opt-out flag it meant to leave, or null when it does not
     *   change the flag.
     */
    private class UnsavedMetadata(val generatedAtMs: Long?, val optedOut: Boolean?)

    /**
     * Resolves the SK Keystore alias' storage tier. Uses [KeyInfo] +
     * SecurityLevel on API 31+ and falls back to a "TEE or STRONGBOX based
     * on the HW isolation probe" heuristic on older versions where the SK
     * alias may not advertise its tier independently
     * ([secretKeyStorageTierBelowApi31]; not while the vault is
     * master-password-only).
     *
     * On any error (alias missing despite SP flag, exception reading
     * KeyInfo), returns [SecretKeyStorageTier.UNKNOWN] so the screen's
     * subtitle text shows "Checking..." rather than a misleading tier.
     */
    @Suppress("DEPRECATION") // isInsideSecureHardware is the right fallback signal here.
    private fun resolveStorageTier(): SecretKeyStorageTier {
        return try {
            // The active SK alias is named "$KEYSTORE_ALIAS_SECRET_KEY_PREFIX$N"
            // where N is the current generation counter (B1 counter-alias
            // scheme). The first-enable case lands on v1, rotations land
            // on v2, v3, etc. Using the wrapper's active version keeps
            // this resolver correct across rotations - the previous
            // hardcoded v1 constant returned UNKNOWN as soon as the user
            // rotated even once.
            val activeVersion = wrapper.activeVersion()
            if (activeVersion < 1) return SecretKeyStorageTier.UNKNOWN
            val aliasName = "$KEYSTORE_ALIAS_SECRET_KEY_PREFIX$activeVersion"

            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val secretKey = keyStore.getKey(aliasName, null) as? javax.crypto.SecretKey
                ?: return SecretKeyStorageTier.UNKNOWN
            val factory = javax.crypto.SecretKeyFactory.getInstance(secretKey.algorithm, "AndroidKeyStore")
            val keyInfo = factory.getKeySpec(secretKey, android.security.keystore.KeyInfo::class.java)
                as android.security.keystore.KeyInfo

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Mirrors HardwareKeyIsolationProbe.classifyApi31Plus so
                // the two probes agree on the same device. Critically,
                // handle SECURITY_LEVEL_UNKNOWN_SECURE (treat as TEE -
                // we know it is secure hardware, just not which kind)
                // and SECURITY_LEVEL_UNKNOWN (fall back to the
                // isInsideSecureHardware Boolean). On many devices the
                // OS reports UNKNOWN_SECURE even when the key is in
                // TEE; the previous else->UNKNOWN branch left the UI
                // stuck on "Checking..." indefinitely.
                when (keyInfo.securityLevel) {
                    android.security.keystore.KeyProperties.SECURITY_LEVEL_STRONGBOX ->
                        SecretKeyStorageTier.STRONGBOX
                    android.security.keystore.KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ->
                        SecretKeyStorageTier.TEE
                    android.security.keystore.KeyProperties.SECURITY_LEVEL_SOFTWARE ->
                        SecretKeyStorageTier.SOFTWARE
                    android.security.keystore.KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE ->
                        SecretKeyStorageTier.TEE
                    android.security.keystore.KeyProperties.SECURITY_LEVEL_UNKNOWN ->
                        if (keyInfo.isInsideSecureHardware) SecretKeyStorageTier.TEE
                        else SecretKeyStorageTier.SOFTWARE
                    else ->
                        // Future-proofing: any new SECURITY_LEVEL_* constant
                        // (e.g. a future StrongBox-plus tier) lands here. Map
                        // conservatively via the legacy boolean.
                        if (keyInfo.isInsideSecureHardware) SecretKeyStorageTier.TEE
                        else SecretKeyStorageTier.SOFTWARE
                }
            } else {
                // Pre-API 31 KeyInfo lacks securityLevel. The
                // isInsideSecureHardware boolean is true for BOTH
                // StrongBox and TEE - it cannot distinguish them by
                // itself. HardwareKeyIsolationProbe has a richer
                // heuristic that combines isInsideSecureHardware with a
                // same-process StrongBox-creation flag, so we defer to
                // it. On StrongBox-capable Pixels running Android 9 or
                // 10 this preserves the STRONGBOX label that the
                // simplified isInsideSecureHardware path would have
                // collapsed to TEE.
                //
                // The probe is started in [init], so its status flow is
                // typically already populated by the time the SK
                // settings screen mounts. If the probe has not finished
                // yet (status == null), fall back to the legacy boolean
                // - better to claim TEE than show "Checking..." on a
                // tier the probe could not classify in time. While the
                // vault is master-password-only, the probe's tier is that
                // of the auth store key, so the legacy boolean decides
                // then too.
                secretKeyStorageTierBelowApi31(
                    hardwareKeyIsolationProbe.status.value,
                    keyInfo.isInsideSecureHardware,
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not resolve SK storage tier", t)
            SecretKeyStorageTier.UNKNOWN
        }
    }

    // ── Enable ─────────────────────────────────────────────────────────────

    /**
     * Runs [SecretKeyEnableUseCase] with the user-supplied master password.
     * On success records the generation timestamp, refreshes [state], and
     * emits [SecretKeySettingsEvent.EnableSucceeded] so the screen can
     * navigate to [com.roufsyed.onekey.feature.settings.presentation.screen.EmergencyKitSavePromptScreen].
     * The timestamp is recorded also when a lock closed the screen meanwhile
     * (see "A lock during a change" in the class KDoc).
     *
     * @param password caller-owned CharArray. The VM zeros it in finally.
     */
    fun enable(password: CharArray) {
        if (_isBusy.value) return
        viewModelScope.launch {
            try {
                _isBusy.value = true
                when (val result = enableUseCase(password)) {
                    is AppResult.Success -> {
                        // Nothing from here to the metadata save suspends, so
                        // the save runs also when a lock cancelled this scope
                        // meanwhile.
                        authAttemptsStore.resetSecretKey()
                        // Stamp the generation timestamp. The post-success
                        // SP commit in the migrator does not write this -
                        // it is metadata for the Settings UI, not for the
                        // crypto path - so we own it here, in a save of
                        // its own.
                        val generatedAt = System.currentTimeMillis()
                        val saved = saveSecretKeyMetadata(
                            AuthChanges()
                                .putLong(SP_SK_GENERATED_AT, generatedAt)
                                .remove(SP_SK_LAST_KIT_DOWNLOAD_AT)
                                .remove(SP_SK_OPTED_OUT),
                        )
                        // The rest is for the screen. When this scope was
                        // cancelled meanwhile, the screen is gone: stop here.
                        if (!isActive) {
                            result.data.fill(0)
                            return@launch
                        }
                        _kitSecretKeyPreview.value = KitSecretKeyPreview.Loaded(
                            formatCanonicalSkForPrint(bytesToCanonicalSk(result.data)),
                        )
                        result.data.fill(0)
                        refreshState(
                            if (saved) null else UnsavedMetadata(generatedAtMs = generatedAt, optedOut = false),
                        )
                        _event.emit(SecretKeySettingsEvent.EnableSucceeded)
                    }
                    is AppResult.Error -> handleTransitionError(result)
                }
            } finally {
                password.fill(' ')
                _isBusy.value = false
            }
        }
    }

    // ── Disable ────────────────────────────────────────────────────────────

    /**
     * Runs [SecretKeyDisableUseCase] with the user-supplied master password.
     * On success clears the generation / kit-download timestamps, marks
     * the opted-out flag, and refreshes [state]. The timestamps and the flag
     * are saved also when a lock closed the screen meanwhile (see "A lock
     * during a change" in the class KDoc).
     */
    fun disable(password: CharArray) {
        if (_isBusy.value) return
        viewModelScope.launch {
            try {
                _isBusy.value = true
                when (val result = disableUseCase(password)) {
                    is AppResult.Success -> {
                        // Nothing from here to the metadata save suspends, so
                        // the save runs also when a lock cancelled this scope
                        // meanwhile.
                        authAttemptsStore.resetSecretKey()
                        val saved = saveSecretKeyMetadata(
                            AuthChanges()
                                .remove(SP_SK_GENERATED_AT)
                                .remove(SP_SK_LAST_KIT_DOWNLOAD_AT)
                                .putBoolean(SP_SK_OPTED_OUT, true),
                        )
                        // The rest is for the screen. When this scope was
                        // cancelled meanwhile, the screen is gone: stop here.
                        if (!isActive) return@launch
                        _kitSecretKeyPreview.value = KitSecretKeyPreview.Loading
                        refreshState(if (saved) null else UnsavedMetadata(generatedAtMs = null, optedOut = true))
                        _event.emit(SecretKeySettingsEvent.DisableSucceeded)
                    }
                    is AppResult.Error -> handleTransitionError(result)
                }
            } finally {
                password.fill(' ')
                _isBusy.value = false
            }
        }
    }

    // ── Rotate ─────────────────────────────────────────────────────────────

    /**
     * Runs [SecretKeyRotateUseCase] with the user-supplied master password.
     * On success the new generation timestamp is written and the
     * kit-download timestamp is cleared, so [SecretKeyUiState.kitNotYetSavedAfterRotation]
     * flips true until the user saves a fresh kit. Both are saved also when
     * a lock closed the screen meanwhile (see "A lock during a change" in the
     * class KDoc).
     */
    fun rotate(password: CharArray) {
        if (_isBusy.value) return
        viewModelScope.launch {
            try {
                _isBusy.value = true
                when (val result = rotateUseCase(password)) {
                    is AppResult.Success -> {
                        // Nothing from here to the metadata save suspends, so
                        // the save runs also when a lock cancelled this scope
                        // meanwhile.
                        authAttemptsStore.resetSecretKey()
                        val generatedAt = System.currentTimeMillis()
                        val saved = saveSecretKeyMetadata(
                            AuthChanges()
                                .putLong(SP_SK_GENERATED_AT, generatedAt)
                                .remove(SP_SK_LAST_KIT_DOWNLOAD_AT),
                        )
                        // The rest is for the screen. When this scope was
                        // cancelled meanwhile, the screen is gone: stop here.
                        if (!isActive) {
                            result.data.fill(0)
                            return@launch
                        }
                        _kitSecretKeyPreview.value = KitSecretKeyPreview.Loaded(
                            formatCanonicalSkForPrint(bytesToCanonicalSk(result.data)),
                        )
                        result.data.fill(0)
                        refreshState(
                            if (saved) null else UnsavedMetadata(generatedAtMs = generatedAt, optedOut = null),
                        )
                        _event.emit(SecretKeySettingsEvent.RotateSucceeded)
                    }
                    is AppResult.Error -> handleTransitionError(result)
                }
            } finally {
                password.fill(' ')
                _isBusy.value = false
            }
        }
    }

    /**
     * Common error path for enable / disable / rotate. Only a wrong master
     * password ([isWrongCredential], which the migrator's
     * [com.roufsyed.onekey.core.security.KdfMigrator.runSecretKeyTransition]
     * gives as [AuthFailure.WrongMasterPassword]) goes through the lockout
     * policy.
     *
     * Any other error is treated as a generic transition failure and
     * emitted via [SecretKeySettingsEvent.Error] with its own message, so
     * the screen can snackbar it without consuming the lockout budget.
     *
     * A failure that comes back after a lock closed the screen and cancelled
     * this view model's scope is left unhandled: nothing is counted and
     * nothing is shown.
     */
    private suspend fun handleTransitionError(error: AppResult.Error) {
        currentCoroutineContext().ensureActive()
        if (!error.exception.isWrongCredential()) {
            _event.emit(SecretKeySettingsEvent.Error(error.message.orEmpty().ifBlank { "Could not update Secret Key." }))
            return
        }
        val attempts = authAttemptsStore.incrementSecretKey()
        if (attempts >= MAX_SK_ATTEMPTS) {
            authAttemptsStore.resetSecretKey()
            lockReasonStore.set(LockReason.TooManyFailedAttempts("Secret Key change"))
            authRepository.lock()
            _event.emit(SecretKeySettingsEvent.VaultLocked)
        } else {
            _event.emit(SecretKeySettingsEvent.WrongPassword(MAX_SK_ATTEMPTS - attempts))
        }
    }

    // ── Emergency Kit save / print ────────────────────────────────────────

    /**
     * Refreshes the canonical printed-form SK string. Reads the in-memory
     * holder once, via [SecretKeyHolder.withBytesOrNull], formats inside the
     * lambda so the bytes are zeroed before this method returns, and
     * publishes the result on [kitSecretKeyPreview].
     *
     * When the holder holds no SK, as after a PIN or biometric unlock that
     * could not load it, the result is [KitSecretKeyPreview.NotLoaded], so
     * the save prompt says why it cannot save rather than showing
     * "Loading..." for good. A read that throws is NotLoaded too: the read
     * has finished, and there is no SK to show or save after it either.
     */
    fun refreshCanonicalKitPrintedForm() {
        val printedForm = runCatching {
            holder.withBytesOrNull { sk -> formatCanonicalSkForPrint(bytesToCanonicalSk(sk)) }
        }.getOrNull()
        _kitSecretKeyPreview.value =
            if (printedForm != null) KitSecretKeyPreview.Loaded(printedForm) else KitSecretKeyPreview.NotLoaded
    }

    /**
     * Calls [refreshCanonicalKitPrintedForm] now and with every lock and unlock of the vault,
     * until cancelled: a lock drops the printed form, and an unlock brings it back. The vault
     * empties the holder before it says that it is locked, and fills it before it says that it
     * is open, so each read finds what belongs to the state it follows. The end of this call
     * drops the printed form as well, because no lock after it would, unless another call still
     * runs: two kit pages of this view model can be up at once for a moment, one coming in
     * while the other one goes, and the one that goes must not empty the one that stays. Both
     * Emergency Kit screens call this from a LaunchedEffect, so each call starts and ends on
     * the main thread.
     */
    suspend fun followVaultForKitPreview() {
        kitPreviewFollowers++
        try {
            authRepository.isUnlocked().collect { refreshCanonicalKitPrintedForm() }
        } finally {
            kitPreviewFollowers--
            if (kitPreviewFollowers == 0) _kitSecretKeyPreview.value = KitSecretKeyPreview.Loading
        }
    }

    /**
     * Writes the Emergency Kit PDF to [uri]. The holder's `withBytesOrNull`
     * lambda is the only place the raw SK is exposed; the PDF generator
     * receives the bare canonical form (already Crockford-encoded), not
     * the raw bytes, so the renderer never sees an unmasked SK.
     *
     * When the holder holds no SK, nothing is written, and
     * [SecretKeySettingsEvent.KitSaveFailed] carries
     * [AuthFailure.SecretKeyNotLoaded.MESSAGE].
     *
     * On success the kit-download timestamp is committed and
     * [SecretKeySettingsEvent.KitSaved] is emitted. When that timestamp
     * cannot be saved, the kit file is still written, so the save still
     * counts for [lastKitDownloadAt] and KitSaved is still emitted.
     */
    fun saveKitToUri(uri: Uri, context: Context) {
        if (_isSavingKit.value) return
        viewModelScope.launch {
            try {
                _isSavingKit.value = true
                val bytes = withContext(Dispatchers.IO) { generateKitBytes(context) }
                    ?: run {
                        _event.emit(SecretKeySettingsEvent.KitSaveFailed(AuthFailure.SecretKeyNotLoaded.MESSAGE))
                        return@launch
                    }
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { os ->
                        os.write(bytes)
                        os.flush()
                    } ?: error("Could not open output stream for selected location")
                }
                val now = System.currentTimeMillis()
                val stampSaved = saveSecretKeyMetadata(
                    AuthChanges().putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, now),
                )
                _lastKitDownloadAt.value = now
                // refreshState re-reads the stored timestamp, which would
                // undo the line above when the save failed and keep the
                // prompt's Done button off although the kit was written.
                if (stampSaved) refreshState()
                _event.emit(SecretKeySettingsEvent.KitSaved)
            } catch (t: Throwable) {
                Log.w(TAG, "Save Emergency Kit failed", t)
                _event.emit(
                    SecretKeySettingsEvent.KitSaveFailed(
                        t.message ?: "Could not save Emergency Kit.",
                    )
                )
            } finally {
                _isSavingKit.value = false
            }
        }
    }

    /**
     * Returns a defensive copy of the PDF bytes for an external caller that
     * needs the file content (e.g. a Print path that does not use SAF).
     * Returns null when the holder has no SK loaded, or when rendering
     * fails.
     *
     * Nothing calls it yet: [requestPrintKit] only fires a "not yet
     * supported" event, and the actual platform-print wiring lands in a
     * future stage. The function is exposed now so the Stage 5 surface
     * area is stable; future stages can call [exportKitPdfBytes] without
     * a new entry point.
     */
    fun exportKitPdfBytes(context: Context): ByteArray? {
        return runCatching { generateKitBytes(context) }.getOrNull()
    }

    /**
     * Stage-5 placeholder for the print path. The platform-print integration
     * is deferred to a future stage; this method emits a
     * [SecretKeySettingsEvent.PrintNotYetSupported] event so the screen can
     * surface a "Coming soon" snackbar without crashing.
     */
    fun requestPrintKit() {
        viewModelScope.launch {
            _event.emit(SecretKeySettingsEvent.PrintNotYetSupported)
        }
    }

    /**
     * Re-download path the screen calls when a user wants to save the kit
     * again (e.g. they realised the first save was to the wrong location).
     * Identical to [saveKitToUri] - the post-success event is the same,
     * the screen surfaces the same toast. Kept as a separate entry point
     * so a future change can layer (e.g.) a "confirm overwriting" dialog
     * on top of the redownload path without affecting the first-save path.
     */
    fun redownloadKit(uri: Uri, context: Context) {
        saveKitToUri(uri, context)
    }

    /**
     * Default filename for the SAF "create document" picker. Uses the
     * generation date when one is available so a user with multiple kits
     * saved on disk can tell them apart. Returns "1key_emergency_kit.pdf"
     * when no generation timestamp is known.
     */
    fun defaultKitFilename(): String {
        val ts = _state.value.generationDateMs ?: return "1key_emergency_kit.pdf"
        val fmt = SimpleDateFormat("yyyyMMdd", Locale.US)
        return "1key_emergency_kit_${fmt.format(Date(ts))}.pdf"
    }

    /**
     * Human-readable wall-clock format for the "Last saved" line on the
     * save prompt and the Settings screen. Uses the device's default locale
     * for the date, the system 24h preference for the time. Matches the
     * existing app-wide convention of ISO-style year-month-day with HH:mm
     * (no seconds - the precision is not useful here).
     */
    fun formatKitDownloadAt(ms: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        return fmt.format(Date(ms))
    }

    /**
     * Renders the kit PDF bytes inside the holder's `withBytesOrNull` lambda.
     * The Crockford-encoded canonical string is a non-secret transit form
     * (it carries the same entropy as the raw bytes, but only the lambda
     * has the raw bytes themselves). Returns null when the holder holds no
     * SK, so the caller can report that it is not loaded. That one read
     * both decides and supplies the SK, so a clear() (a vault lock, for
     * one) cannot fall between a check and the use and make this throw.
     */
    private fun generateKitBytes(context: Context): ByteArray? {
        return holder.withBytesOrNull { sk ->
            val canonical = bytesToCanonicalSk(sk)
            pdfGenerator.generate(
                secretKeyDisplay = canonical,
                envelopeVersion = SK_QR_ENVELOPE_VERSION,
                appVersionName = appVersionName(context),
                generatedAt = Date(),
                deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
            )
        }
    }

    private fun appVersionName(context: Context): String {
        return try {
            val pkg = context.packageManager.getPackageInfo(context.packageName, 0)
            pkg.versionName ?: "unknown"
        } catch (t: Throwable) {
            "unknown"
        }
    }

    private fun readLongOrNull(key: String): Long? {
        return if (authPrefs.contains(key)) authPrefs.getLong(key, 0L) else null
    }

    /**
     * Saves Secret Key metadata through the guard, after the Secret Key
     * change or the kit file it describes has already happened. A save that
     * fails or is refused is logged by class name and does not stop the
     * flow: that change stands either way. The guard has then undone a
     * failed save in memory and latched, so nothing more is saved until
     * 1Key restarts.
     *
     * @return true when the save reached storage.
     */
    private fun saveSecretKeyMetadata(changes: AuthChanges): Boolean {
        val saved = try {
            authStoreGuard.commit(changes)
        } catch (e: AuthFailure) {
            Log.w(TAG, "Secret Key metadata not saved: ${e.javaClass.simpleName}")
            return false
        }
        if (!saved) Log.w(TAG, "Secret Key metadata not saved: the save did not reach storage")
        return saved
    }

    /**
     * Resolved HW isolation status used by the screen's storage-backing
     * tile. Re-exposed here (instead of injecting both VMs) so the SK
     * screen does not need a parallel SettingsViewModel instance just to
     * read this single StateFlow.
     */
    val hardwareKeyIsolationStatus: StateFlow<HardwareKeyIsolationStatus?>
        get() = hardwareKeyIsolationProbe.status
}
