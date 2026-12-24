package com.roufsyed.onekey.core.security

import android.os.Build
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Log
import com.roufsyed.onekey.core.di.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "HwKeyIsolation"
private const val ANDROID_KEYSTORE = "AndroidKeyStore"

/**
 * The alias of the Keystore key that encrypts the auth store: the key that MasterKeys makes
 * for EncryptedAuthPrefsModule (MasterKeys.AES256_GCM_SPEC). Its spec asks for AES-256-GCM
 * only: no StrongBox and no user authentication.
 */
@Suppress("DEPRECATION") // MasterKeys is what EncryptedAuthPrefsModule creates the key with.
private fun authStoreKeyAlias(): String =
    androidx.security.crypto.MasterKeys.AES256_GCM_SPEC.keystoreAlias

/**
 * Hardware-isolation tier of the Android Keystore key that wraps the vault or, while the vault is
 * master-password-only ([HardwareKeyIsolationStatus.passwordOnly]), of the key that encrypts the
 * auth store.
 *
 *  - [STRONGBOX] - Key lives in a dedicated tamper-resistant chip, physically
 *    separate from the main CPU. The strongest isolation Android exposes to
 *    apps. Available on recent Pixels and many flagships.
 *  - [TEE] - Key lives in a Trusted Execution Environment - a separate,
 *    secure-only mode of the main CPU. Standard hardware-backed protection
 *    on every modern Android device. Full-strength; the warning UI does
 *    NOT trigger on this tier.
 *  - [SOFTWARE] - Key is NOT in secure hardware. On a non-rooted physical
 *    device this should never happen; observed only on emulators or rooted
 *    devices where the Keystore HAL is missing or disabled. This is the
 *    only tier that surfaces a warning in Settings.
 *
 * Tier ordering for UI hierarchy: STRONGBOX > TEE > SOFTWARE. The first two
 * both display the green-check icon; only SOFTWARE shows the warning. While
 * the vault is master-password-only, Settings shows that status instead of
 * any tier.
 */
enum class HardwareKeyIsolationTier { STRONGBOX, TEE, SOFTWARE }

/**
 * Result of a single hardware-isolation probe.
 *
 * @property tier classification consumed by Settings UI to pick icon + dialog copy, except
 *   while [passwordOnly].
 * @property detail short human-readable diagnostic string. Not user-secret;
 *   intended for the explainer dialog's secondary line and for bug reports.
 *   Example: `"API 31; SecurityLevel=STRONGBOX"` or
 *   `"API 28; isInsideSecureHardware=true; lastKeyCreatedWithStrongBox=true"`.
 * @property passwordOnly true while the vault is master-password-only, as AuthRepositoryImpl
 *   last reported it ([HardwareKeyIsolationProbe.refresh]): no quick copy of the vault key is
 *   stored, and PIN and biometric unlock are off. [tier] and [detail] then describe the key
 *   that encrypts the auth store, which holds the password copy, and Settings shows the
 *   password-only status in place of the tier.
 */
data class HardwareKeyIsolationStatus(
    val tier: HardwareKeyIsolationTier,
    val detail: String,
    val passwordOnly: Boolean = false,
)

/**
 * What the probe reads of a key's [KeyInfo]: whether the key is inside secure hardware, and
 * its security level, which exists only on API 31+ (null below).
 */
internal data class KeyIsolationFacts(
    val insideSecureHardware: Boolean,
    val securityLevel: Int?,
)

/** Reads the [KeyIsolationFacts] of [key] from its [KeyInfo]; throws when the Keystore cannot give it. */
private fun readKeyIsolationFacts(key: SecretKey): KeyIsolationFacts {
    val factory = SecretKeyFactory.getInstance(key.algorithm, ANDROID_KEYSTORE)
    val keyInfo = factory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
    @Suppress("DEPRECATION") // isInsideSecureHardware is the only signal below API 31.
    val insideSecureHardware = keyInfo.isInsideSecureHardware
    val securityLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) keyInfo.securityLevel else null
    return KeyIsolationFacts(insideSecureHardware, securityLevel)
}

/**
 * Singleton probe that classifies the device's hardware-isolation tier for the
 * vault wrapping key or, while the vault is master-password-only, for the auth
 * store key.
 *
 * Lifecycle:
 *   - [start] is called by SettingsViewModel and SecretKeySettingsViewModel
 *     when they are made. It is safe to call multiple times; only the first
 *     call starts a probe.
 *   - [refresh] is called by AuthRepositoryImpl once at start, after its
 *     start-up work, and after every operation that can change whether the
 *     vault is master-password-only. Before [start] it only records that
 *     state, for [start] to probe with; after [start] it probes again.
 *   - The probe runs on [Dispatchers.IO] because [SecretKeyFactory.getKeySpec]
 *     touches the AndroidKeyStore provider and on some devices takes 50-200ms.
 *     Definitely not main-thread work.
 *   - Result is published via [status] as a `StateFlow<HardwareKeyIsolationStatus?>`.
 *     `null` means "no result yet": the first probe has not completed, or a
 *     [refresh] changed the password-only state and its probe has not
 *     completed. Consumers should render a short "Checking..." placeholder
 *     for that brief window.
 *
 * Caching:
 *   - A key's tier never changes mid-process; the OS does not move keys
 *     between secure-hardware tiers at runtime. We therefore keep the result
 *     until a [refresh], which probes again: the operation behind it may have
 *     created the key, replaced it, or changed which key the status describes.
 *     Only the probe launched last publishes; an older one that finishes
 *     later is dropped.
 *   - We do NOT persist the result to disk. On the next process start the
 *     probe re-derives the tier from `KeyInfo` metadata, which is the source
 *     of truth. (`CryptoManager.lastKeyCreatedWithStrongBox` is only used as
 *     a same-process hint on API 28-30 where `KeyInfo.securityLevel` does
 *     not exist; on API 31+ the per-key SecurityLevel is always definitive.)
 *
 * Classification logic:
 *   - API 31+ (S+): read `KeyInfo.securityLevel` directly.
 *     `SECURITY_LEVEL_STRONGBOX` -> STRONGBOX,
 *     `SECURITY_LEVEL_TRUSTED_ENVIRONMENT` -> TEE,
 *     `SECURITY_LEVEL_SOFTWARE` -> SOFTWARE,
 *     `SECURITY_LEVEL_UNKNOWN_SECURE` / `SECURITY_LEVEL_UNKNOWN` -> treat as
 *     TEE (we know it's secure hardware, just not which kind).
 *   - API 28-30 (P, Q, R): read `KeyInfo.isInsideSecureHardware`. If false
 *     -> SOFTWARE. If true we cannot distinguish StrongBox vs TEE from
 *     `KeyInfo` alone, so we consult [CryptoManager.lastKeyCreatedWithStrongBox].
 *     True (same process created the key under StrongBox) -> STRONGBOX,
 *     false -> TEE. After a process restart the flag is reset, so on API 28-30
 *     a pre-existing StrongBox key will report as TEE until the user resets
 *     their vault. This is a known limitation of those API levels; the
 *     security posture is unchanged.
 *   - API < 28 (O, O_MR1): no StrongBox possible. `isInsideSecureHardware`
 *     true -> TEE; false -> SOFTWARE.
 *   - Password-only ([HardwareKeyIsolationStatus.passwordOnly]): the key
 *     probed is the auth store key ([authStoreKeyAlias]), classified as
 *     above except on API 28-30, where `isInsideSecureHardware` alone decides
 *     (TEE or SOFTWARE). The StrongBox hint describes only the creation of the
 *     V1 and V2 keys, and MasterKeys never asks for StrongBox.
 *   - No key yet (brand-new install before `setupMasterPassword`): emit a
 *     best-effort placeholder based on the API level only.
 *     `detail` records "before vault setup" so the consumer knows the
 *     result is provisional. AuthRepositoryImpl reports the sign-up through
 *     [refresh], which probes again once [start] has been called; otherwise
 *     the next [start] probes the new key.
 *
 * Hilt uses the other constructor, which passes the phone's API level, reads
 * KeyInfo from the AndroidKeyStore provider, and takes the StrongBox hint
 * from [CryptoManager.lastKeyCreatedWithStrongBox].
 */
@Singleton
class HardwareKeyIsolationProbe internal constructor(
    private val crypto: CryptoManager,
    private val appScope: CoroutineScope,
    private val sdkInt: Int,
    private val keyFacts: (SecretKey) -> KeyIsolationFacts,
    private val strongBoxHint: () -> Boolean,
) {

    @Inject constructor(
        crypto: CryptoManager,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(crypto, appScope, Build.VERSION.SDK_INT, ::readKeyIsolationFacts, { crypto.lastKeyCreatedWithStrongBox })

    private val _status = MutableStateFlow<HardwareKeyIsolationStatus?>(null)

    /**
     * Latest probe result, or `null` while no result is known: before the
     * first probe finishes, and after a [refresh] that changed the
     * password-only state until its probe finishes. The flow stays active for
     * the process lifetime so late subscribers see the latest value.
     */
    val status: StateFlow<HardwareKeyIsolationStatus?> = _status.asStateFlow()

    /** Guards [started], [passwordOnly] and [probesLaunched], and every write of [_status]. */
    private val lock = Any()

    /** Whether [start] has been called. */
    private var started = false

    /** The password-only state as the last [refresh] gave it; false before the first. */
    private var passwordOnly = false

    /** How many probes were launched. Only the probe launched last may publish its result. */
    private var probesLaunched = 0L

    /**
     * Starts the first probe on a background coroutine, for the password-only
     * state the last [refresh] gave (not password-only when none came yet).
     * Idempotent: only the first call probes; [refresh] keeps the result
     * current after that.
     */
    fun start() {
        val (probe, probePasswordOnly) = synchronized(lock) {
            if (started) return
            started = true
            ++probesLaunched to passwordOnly
        }
        launchProbe(probe, probePasswordOnly)
    }

    /**
     * Tells the probe whether the vault is master-password-only: no quick copy
     * of the vault key is stored, and PIN and biometric unlock are off.
     * AuthRepositoryImpl decides that; this class never reads the auth store.
     *
     * Before [start], this only records [passwordOnly], so it is not lost:
     * [start] probes for it. After [start], it probes again at once on a
     * background coroutine. When [passwordOnly] differs from that of the
     * result published, that result is dropped at once, so [status] is null
     * until the new one arrives and never describes the other key. Safe to
     * call with [start] and with itself from any thread: a probe launched
     * earlier, by either, never overwrites the result of one launched later.
     */
    fun refresh(passwordOnly: Boolean) {
        val probe = synchronized(lock) {
            this.passwordOnly = passwordOnly
            if (!started) return
            if (_status.value?.passwordOnly != passwordOnly) _status.value = null
            ++probesLaunched
        }
        launchProbe(probe, passwordOnly)
    }

    /** Runs probe number [probe] for [passwordOnly] and publishes its result only if no later probe was launched. */
    private fun launchProbe(probe: Long, passwordOnly: Boolean) {
        appScope.launch(Dispatchers.IO) {
            val result = probeOnce(passwordOnly)
            synchronized(lock) {
                if (probe == probesLaunched) _status.value = result
            }
        }
    }

    /**
     * Synchronous one-shot detection. Public for testing; production code
     * should use [start] and observe [status] instead.
     *
     * @param passwordOnly true to probe the auth store key, false to probe the
     *   V2 key, else the V1 key. A lookup that throws reports SOFTWARE, so this
     *   never throws.
     */
    internal fun probeOnce(passwordOnly: Boolean): HardwareKeyIsolationStatus {
        val keyToProbe: SecretKey? = try {
            if (passwordOnly) {
                crypto.loadKeystoreKey(authStoreKeyAlias())
            } else {
                crypto.loadKeystoreKey(KEYSTORE_ALIAS_V2)
                    ?: crypto.loadKeystoreKey(KEYSTORE_ALIAS_V1)
            }
        } catch (e: Exception) {
            // The probe runs on the app's scope, which has no handler for an
            // exception. If we cannot prove the key is in secure hardware, we
            // MUST NOT claim it is.
            Log.w(TAG, "Keystore lookup failed; reporting SOFTWARE: ${e.javaClass.simpleName}")
            return HardwareKeyIsolationStatus(
                tier = HardwareKeyIsolationTier.SOFTWARE,
                detail = "Keystore lookup failed: ${e.javaClass.simpleName}",
                passwordOnly = passwordOnly,
            )
        }

        if (keyToProbe == null && passwordOnly) {
            // The auth store is encrypted under this key, so it is missing only
            // when the Keystore lost it or failed to report it.
            return HardwareKeyIsolationStatus(
                tier = HardwareKeyIsolationTier.SOFTWARE,
                detail = "Auth store key not found; API $sdkInt",
                passwordOnly = true,
            )
        }

        if (keyToProbe == null) {
            // No key exists yet (brand-new install before setupMasterPassword).
            // Best-effort placeholder based on API level only. A refresh after
            // the sign-up probes again.
            val tier = if (sdkInt >= Build.VERSION_CODES.P) {
                // API 28+ supports StrongBox in principle, but we can't tell
                // whether THIS device has it without trying to create a key.
                // Conservative choice: TEE (the safer-to-claim baseline).
                HardwareKeyIsolationTier.TEE
            } else {
                HardwareKeyIsolationTier.TEE
            }
            return HardwareKeyIsolationStatus(
                tier = tier,
                detail = "Before vault setup; API $sdkInt",
            )
        }

        if (passwordOnly) {
            val status = classifyKey(keyToProbe, useStrongBoxHint = false)
            return status.copy(detail = "Auth store key; ${status.detail}", passwordOnly = true)
        }
        return classifyKey(keyToProbe, useStrongBoxHint = true)
    }

    private fun classifyKey(key: SecretKey, useStrongBoxHint: Boolean): HardwareKeyIsolationStatus {
        val facts: KeyIsolationFacts = try {
            keyFacts(key)
        } catch (e: Exception) {
            // KeyInfo extraction can fail on malformed/legacy keys. Treat as
            // SOFTWARE so the UI surfaces the warning - if we cannot prove the
            // key is in secure hardware, we MUST NOT claim it is.
            Log.w(TAG, "KeyInfo extraction failed; reporting SOFTWARE", e)
            return HardwareKeyIsolationStatus(
                tier = HardwareKeyIsolationTier.SOFTWARE,
                detail = "KeyInfo unavailable: ${e.javaClass.simpleName}",
            )
        }

        return if (sdkInt >= Build.VERSION_CODES.S) {
            classifyApi31Plus(facts)
        } else if (sdkInt >= Build.VERSION_CODES.P) {
            classifyApi28To30(facts, useStrongBoxHint)
        } else {
            classifyApiBelow28(facts)
        }
    }

    private fun classifyApi31Plus(facts: KeyIsolationFacts): HardwareKeyIsolationStatus {
        val level = facts.securityLevel
        val (tier, levelName) = when (level) {
            KeyProperties.SECURITY_LEVEL_STRONGBOX ->
                HardwareKeyIsolationTier.STRONGBOX to "STRONGBOX"
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ->
                HardwareKeyIsolationTier.TEE to "TRUSTED_ENVIRONMENT"
            KeyProperties.SECURITY_LEVEL_SOFTWARE ->
                HardwareKeyIsolationTier.SOFTWARE to "SOFTWARE"
            KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE ->
                HardwareKeyIsolationTier.TEE to "UNKNOWN_SECURE"
            KeyProperties.SECURITY_LEVEL_UNKNOWN ->
                // Unknown means we don't know - including whether it's even
                // secure hardware. Fall back to the isInsideSecureHardware
                // boolean as a tiebreaker.
                if (facts.insideSecureHardware) {
                    HardwareKeyIsolationTier.TEE to "UNKNOWN (in secure hw)"
                } else {
                    HardwareKeyIsolationTier.SOFTWARE to "UNKNOWN (not in secure hw)"
                }
            else ->
                // Future-proofing: any new SECURITY_LEVEL_* constant Google
                // adds (e.g. some StrongBox-plus tier) lands here. Conservative
                // mapping to TEE if isInsideSecureHardware is true.
                if (facts.insideSecureHardware) {
                    HardwareKeyIsolationTier.TEE to "UNRECOGNIZED($level)"
                } else {
                    HardwareKeyIsolationTier.SOFTWARE to "UNRECOGNIZED($level)"
                }
        }
        return HardwareKeyIsolationStatus(
            tier = tier,
            detail = "API $sdkInt; SecurityLevel=$levelName",
        )
    }

    private fun classifyApi28To30(
        facts: KeyIsolationFacts,
        useStrongBoxHint: Boolean,
    ): HardwareKeyIsolationStatus {
        if (!facts.insideSecureHardware) {
            return HardwareKeyIsolationStatus(
                tier = HardwareKeyIsolationTier.SOFTWARE,
                detail = "API $sdkInt; isInsideSecureHardware=false",
            )
        }
        if (!useStrongBoxHint) {
            // The auth store key: MasterKeys never asks for StrongBox, so a key
            // inside secure hardware is in the TEE.
            return HardwareKeyIsolationStatus(
                tier = HardwareKeyIsolationTier.TEE,
                detail = "API $sdkInt; isInsideSecureHardware=true",
            )
        }
        // Inside secure hardware, but we can't distinguish StrongBox vs TEE
        // from KeyInfo alone on these API levels. Use the same-process hint.
        val strongBoxHint = strongBoxHint()
        val tier = if (strongBoxHint) {
            HardwareKeyIsolationTier.STRONGBOX
        } else {
            HardwareKeyIsolationTier.TEE
        }
        return HardwareKeyIsolationStatus(
            tier = tier,
            detail = "API $sdkInt; " +
                "isInsideSecureHardware=true; " +
                "lastKeyCreatedWithStrongBox=$strongBoxHint",
        )
    }

    private fun classifyApiBelow28(facts: KeyIsolationFacts): HardwareKeyIsolationStatus {
        // StrongBox does not exist on API < 28; the SecurityLevel API does not
        // either. Only signal is isInsideSecureHardware.
        val tier = if (facts.insideSecureHardware) {
            HardwareKeyIsolationTier.TEE
        } else {
            HardwareKeyIsolationTier.SOFTWARE
        }
        return HardwareKeyIsolationStatus(
            tier = tier,
            detail = "API $sdkInt (< 28); " +
                "isInsideSecureHardware=${facts.insideSecureHardware}; " +
                "StrongBox unsupported on this Android version",
        )
    }
}
