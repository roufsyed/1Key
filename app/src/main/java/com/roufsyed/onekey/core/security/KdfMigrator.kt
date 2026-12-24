package com.roufsyed.onekey.core.security

import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import javax.crypto.BadPaddingException
import javax.crypto.SecretKey
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

private const val TAG_MIGRATOR = "KdfMigrator"

// Transition type codes persisted to SP_SK_PENDING_TRANSITION_TYPE.
private const val SK_TRANSITION_NONE    = -1
private const val SK_TRANSITION_ENABLE  = 0
private const val SK_TRANSITION_DISABLE = 1
private const val SK_TRANSITION_ROTATE  = 2

// ── KDF version integer codes ─────────────────────────────────────────────
//
// Stored as an `Int` in SP_KDF_VERSION. Legacy values 0 (PBKDF2) and 1
// (Argon2id with Standard params) remain readable so this code never breaks
// existing installs. New writes always use the explicit preset codes 30+.
//
// The mapping is documented in detail in the design's `kdf_version_storage`
// note. Custom (34) requires a side-table read of SP_KDF_CUSTOM_M /
// SP_KDF_CUSTOM_T because (m, t) aren't encoded in the version int.

internal const val KDF_LEGACY_PBKDF2   = 0
internal const val KDF_LEGACY_ARGON2ID = 1
internal const val KDF_V3_STANDARD      = 30
internal const val KDF_V3_STANDARD_PLUS = 31
internal const val KDF_V3_HARDENED      = 32
internal const val KDF_V3_MAXIMUM       = 33
internal const val KDF_V3_CUSTOM        = 34

/**
 * Stale-staging cutoff. Recovery treats any pending blob older than this as
 * "almost certainly aborted" and rolls back without further analysis. Below
 * the cutoff we still roll back - rolling forward requires the master
 * password which we don't have during process start - but we log at a louder
 * level so post-mortems can spot recent crashes.
 */
private const val STALE_PENDING_AGE_MS = 24L * 60L * 60L * 1000L  // 24 hours

/**
 * Every pending key of the auth store: the keys a strength change
 * ([KdfMigrator.migrateTo]) or a Secret Key transition
 * ([KdfMigrator.runSecretKeyTransition]) stages before its final save.
 * Recovery removes all of them in one save whenever any one of them is
 * present, so every key that stages something must be listed here: one that
 * is not would outlive an interrupted change for good.
 *
 * Only recovery reads this list. The final save of a change and the helper
 * of its failure paths ([KdfMigrator.clearPendingKeys],
 * [KdfMigrator.clearSkPendingKeys]) each name the keys they remove, so a
 * key added here must be added to those two as well.
 *
 * KdfMigratorFailedSaveTest finds the pending keys of AuthPrefKeys.kt by
 * name: it fails when a constant whose name contains PENDING, or whose
 * stored name contains "pending", is missing here.
 */
internal val PENDING_AUTH_KEYS: Set<String> = setOf(
    // Strength change.
    SP_KDF_PENDING_VERSION,
    SP_KDF_PENDING_CUSTOM_M,
    SP_KDF_PENDING_CUSTOM_T,
    SP_KDF_PENDING_VERIFIER,
    SP_KDF_PENDING_DIGEST,
    SP_KDF_PENDING_STARTED_AT,
    SP_KDF_PENDING_VK_PW_COPY,
    // Secret Key transition.
    SP_SK_PENDING_VERIFIER,
    SP_SK_PENDING_DIGEST,
    SP_SK_PENDING_STARTED_AT,
    SP_SK_PENDING_TRANSITION_TYPE,
    SP_SK_PENDING_ENABLED,
    SP_SK_PENDING_VK_PW_COPY,
    // Secret Key transition, saved by SecretKeyKeystoreWrapper.persistPending.
    SP_SK_PENDING_WRAPPED,
    SP_SK_PENDING_ALIAS_VERSION,
)

/**
 * Sealed enumeration of the three Secret Key state transitions the migrator
 * can run on behalf of the SK use cases.
 *
 *  - [Enable] - SK was off, becomes on. `newSk` is the freshly-generated
 *    16-byte plaintext to wrap, stage, and commit.
 *  - [Disable] - SK was on, becomes off. The active SK blob is wiped, the
 *    verifier is re-derived from MP alone, and the Keystore alias is removed.
 *  - [Rotate] - SK was on, stays on with a different SK. `newSk` is the
 *    freshly-generated replacement. The OLD SK is dropped (the wrapper's
 *    `wrap()` deletes the previous alias before creating the new one) and
 *    the verifier is re-derived under the new SK.
 *
 * The use cases own SK plaintext generation and call
 * [KdfMigrator.runSecretKeyTransition] which performs the wrap, the two-phase
 * commit, and the SP swap atomically. Keeping SK generation in the use case
 * (not the migrator) lets the use case validate inputs and update the
 * [SecretKeyHolder] post-success without exposing the plaintext bytes to a
 * generic crypto layer.
 */
sealed class SecretKeyTransition {
    object Disable : SecretKeyTransition()

    /** The 16-byte freshly-generated Secret Key plaintext to install. */
    data class Enable(val newSk: ByteArray) : SecretKeyTransition() {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Enable && newSk.contentEquals(other.newSk))
        override fun hashCode(): Int = newSk.contentHashCode()
    }

    /** The 16-byte freshly-generated Secret Key plaintext that replaces the active SK. */
    data class Rotate(val newSk: ByteArray) : SecretKeyTransition() {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Rotate && newSk.contentEquals(other.newSk))
        override fun hashCode(): Int = newSk.contentHashCode()
    }
}

/**
 * KDF preset migrator: re-derives the master-password verifier under new
 * Argon2id parameters using a two-phase commit pattern so a crash, OOM, or
 * power loss at any point leaves the vault in a recoverable state.
 *
 * # Why two-phase commit (rather than a single overwrite)
 *
 * Naive "overwrite the verifier and KDF version in one edit" would be
 * superficially atomic (SharedPreferences.commit() renames a temp file over
 * the live one, so the rename is OS-atomic). It is NOT, however,
 * **derivationally** atomic: deriving the new verifier from the new params
 * takes 1-4 seconds of Argon2id work, during which the app could be killed
 * (OOM, user backgrounded then OS reclaim, device reboot). If we crash mid-
 * derivation we'd lose the in-flight new verifier - fine - but if we crash
 * mid-write between "verifier overwrite" and "KDF version overwrite"
 * we'd have an irrecoverable mismatch even without the rename guarantee, and
 * a subtler bug class with it (recovery code can't tell whether to roll the
 * mismatched version forward or back).
 *
 * The two-phase pattern moves both writes into a single Phase 2 edit() that
 * either lands as one or not at all. Phase 1 does the slow work (the
 * Argon2id derivation) entirely on staging keys; Phase 2 is a microsecond
 * file rename. The crash surface is the union of:
 *  - "Phase 1 didn't finish" -> staging is dormant or absent; recovery wipes.
 *  - "Phase 2 didn't land" -> staging is fully populated, active is OLD;
 *    recovery wipes (same path).
 *  - "Phase 2 landed" -> active is NEW, staging is gone; done.
 *
 * There is no intermediate state on disk after recovery completes. The
 * "rolled back" outcome is indistinguishable from "user never attempted the
 * migration" - which is the strongest form of safety because nothing
 * downstream (sync, backup, key wrapping) has to know recovery ran.
 *
 * # Rollback strategy
 *
 * Recovery (see [resumeIfPending]) ALWAYS rolls backward. It would be
 * tempting to roll forward when the staged verifier is well-formed and
 * recent, but rolling forward needs to re-derive a verification key from
 * the user's master password - which we do not have during process start.
 * (We would have to either prompt the user during cold boot, which is a UX
 * boundary violation, or persist the new key in cleartext somewhere, which
 * defeats the whole point of the KDF.)
 *
 * Rolling backward is always safe because the active config never moved.
 * The user simply re-attempts the migration from Settings if they want it,
 * and a one-shot UI snackbar surfaces the rollback so it's not silent.
 *
 * # Intermediate-key persistence
 *
 * Cleartext key material is NEVER persisted on disk during migration. The
 * derived `newVerifierKey` only exists in JVM heap, used to encrypt the
 * `"VALID"` plaintext into a fresh GCM ciphertext and to seal the password
 * copy of the vault key (see "Vault key handling"), then discarded. The
 * staging blob written to SharedPreferences is just the verifier salt + the
 * encrypted-VALID ciphertext + the GCM IV - the same shape and same secrecy
 * level as the active verifier blob - and the staged password copy, which
 * has the shape of the active one.
 *
 * In particular this migrator does NOT persist:
 *  - The new vault key (none is derived; the vault key is unchanged by KDF
 *    migration - see the design's `migration_semantics` section. Only its
 *    password copy is sealed again, under a key that comes from the new
 *    verifier key).
 *  - The new verifier key (only the verifier ciphertext, which is what GCM
 *    decrypt re-derives from the password on the unlock path, and the
 *    password copy sealed under a key that comes from it).
 *  - The user's master password (zeroed in the use case's `finally` block;
 *    never stored).
 *
 * Compare with a key-rotation design like LUKS or Bitlocker: those persist
 * a re-encrypted unlock blob, but it is itself a ciphertext under the new
 * KEK and so is not "cleartext key material on disk". We hold to the same
 * line: every staged byte on disk is either encrypted under a key derived
 * from the user's password, or it is a non-secret (salt, IV, version int,
 * timestamp).
 *
 * # Integrity check on the staged blob
 *
 * Phase 1 also writes a SHA-256 digest of the encoded staging verifier blob
 * (salt:ct:iv string) into `SP_KDF_PENDING_DIGEST`. Before the Phase 2
 * commit, the staged blob and the digest are read back, and the change is
 * rolled back when either is not what Phase 1 wrote. Recovery does not check
 * the digest: it rolls back by removing every pending key. The check is
 * defence in depth against:
 *  - Disk corruption that survives the EncryptedSharedPreferences atomic
 *    rename (extremely rare; the underlying file is one XML doc).
 *  - A future code change that accidentally writes an inconsistent set of
 *    pending keys (e.g. updates the version but not the verifier).
 *
 * The verifier ciphertext is already GCM-authenticated, so the digest is
 * redundant from a confidentiality/authenticity standpoint. Its job is
 * structural: "are the pending keys the ones Phase 1 wrote, or has
 * something written over a subset of them?"
 *
 * # Vault key handling
 *
 * The vault key itself never changes here, so no credential row is
 * decrypted or re-encrypted. Of its two stored copies, the quick copy
 * (SP_WRAPPED_KEY_CT[_V2]) is wrapped by a Keystore key, but the password
 * copy (SP_VK_PW_COPY) is sealed with a key that comes from the verifier
 * key (see [VaultKeyCopies]). So a strength change and a Secret Key
 * transition each seal the password copy again under the new verifier
 * key, in the same two-phase pattern as the verifier:
 *  - Before anything is staged, each takes the vault key from the password
 *    copy, opened with the old verifier key, else from the quick copy,
 *    else from the key held, and stops with nothing staged when two of
 *    these hold different keys or none is there ([vaultKeyForChange]).
 *  - Phase 1 stages the new password copy beside the new verifier, under
 *    SP_KDF_PENDING_VK_PW_COPY for a strength change and under
 *    SP_SK_PENDING_VK_PW_COPY for a Secret Key transition. The round trip
 *    (Phase 1c, Phase 1g) reads it back and opens it with the new verifier
 *    key, and Phase 2 moves it to SP_VK_PW_COPY in the save that moves the
 *    verifier, with the boot stamp of that save (SP_VK_PW_SINCE) when the
 *    vault key did not come from the password copy. Recovery removes it
 *    with the other staged keys.
 *
 * A Secret Key transition seals the copy at the strength that the auth
 * store keeps, which it leaves as it is. The quick copy is never sealed,
 * moved or removed here.
 *
 * # Locking
 *
 * [migrateTo], [runSecretKeyTransition] and [resumeIfPending] each take
 * [AuthStoreGuard.mutex], the one lock for auth state, and hold it for all
 * of their work. This class has no lock of its own. So a strength change, a
 * Secret Key transition and recovery never overlap, with each other or with
 * anything else that holds that lock, and whichever runs second reads the
 * state the first one saved: recovery at start-up and a change the user
 * starts cannot race. The lock is not reentrant, so the private helpers
 * here never take it, and nothing that runs under it calls back into one
 * of the three.
 */
@Singleton
open class KdfMigrator @Inject constructor(
    @Named("auth") private val authPrefs: SharedPreferences,
    private val crypto: CryptoManager,
    private val deviceCapacityDetector: DeviceCapacityDetector,
    // Secret Key wrapper is injected so [runSecretKeyTransition] can wrap and
    // stage the new SK under the same lock, [AuthStoreGuard.mutex], that a
    // KDF preset migration holds.
    // The wrapper's `wrap()` deletes the prior Keystore alias before creating
    // the new one, matching the "drop old SK on rotate" property locked by
    // the design.
    private val secretKeyKeystoreWrapper: SecretKeyKeystoreWrapper,
    // Every save goes through the guard, which undoes a failed save in memory
    // and latches. While it is latched, changes are refused before they start,
    // and the wrapper deletes no Keystore alias. The guard also holds the lock
    // that the three entry points take (see "Locking" above).
    private val guard: AuthStoreGuard,
    // The stored copies of the vault key, the key of the open vault, and the
    // boot stamp that a save keeps with a password copy sealed from another
    // source than itself: [migrateTo] and [runSecretKeyTransition] seal the
    // password copy again (see "Vault key handling" above). Neither sets or
    // drops the key held.
    private val vaultKeyCopies: VaultKeyCopies,
    private val keyHolder: VaultKeyHolder,
    private val bootStamp: BootStamp,
) {

    /**
     * Re-derives the master-password verifier under [newParams] (which may
     * encode any of the four fixed presets or a custom (m, t) pair), seals
     * the password copy of the vault key again under the new verifier key,
     * and atomically swaps the active verifier + KDF version + password copy
     * on success.
     *
     * Two-phase commit:
     *  1. Verify the supplied [masterPassword] against the CURRENT (old)
     *     verifier under the CURRENT KDF params. Refuses with a clear error
     *     on wrong password without touching any staging state.
     *  2. Take the vault key from the password copy, opened with the key
     *     that step 1 derived, else from the quick copy, else from the key
     *     held, which must all agree (see "Vault key handling" above).
     *     Refuses without touching any staging state when two of them hold
     *     different keys or none is there.
     *  3. Derive the new verifier key from [masterPassword] + a fresh salt
     *     under [newParams], encrypt the "VALID" sentinel, seal the password
     *     copy of the vault key under the new key, prove both, and stage
     *     them + the new version int + (if [newParams] is custom) the
     *     custom (m, t) into the SP_KDF_PENDING_* keys.
     *  4. Re-read the staged blob, recompute its digest, confirm it matches
     *     what we wrote, and decrypt the staged ciphertext under the same
     *     derived key to make sure the round trip works (defence against a
     *     pathological SharedPreferences corruption). Re-read the staged
     *     password copy too, confirm it matches what we wrote, and open it
     *     under the same derived key to the vault key.
     *  5. Phase 2 commit: in ONE SharedPreferences.edit().commit() copy the
     *     pending values into the active keys, with the boot stamp of the
     *     save when the vault key did not come from the password copy, clear
     *     the pending keys, and return success.
     *
     * @param newParams Argon2id (m, t, p, hashLen) tuple for the new verifier
     *                  derivation. Use `KdfPreset.toKdfParams()` for fixed
     *                  presets or construct a `KdfParams` directly for custom.
     * @param newPreset Identity of the preset being applied. Determines the
     *                  KDF version int we write and whether to persist the
     *                  custom (m, t) side-table entries. Pass `KdfPreset.CUSTOM`
     *                  iff [newParams] reflects user-chosen custom values.
     * @param masterPassword The user-typed master password. Caller owns the
     *                       array but the migrator zeroes it (`fill(' ')`)
     *                       before returning, in success and failure paths.
     *
     * @return [AppResult.Success] only when the active config now reflects
     *         [newParams]. On any failure returns [AppResult.Error] with a
     *         user-actionable message and leaves the active config unchanged.
     *         A save that fails or is refused gives an [AuthFailure]; while
     *         the guard is latched the change is refused before any work.
     *         Two stored copies of the vault key, or a copy and the key held,
     *         that hold different keys give [AuthFailure.StoredCopyMismatch].
     *
     * Threading: the Argon2id derivation runs on [Dispatchers.Default]. The
     * SharedPreferences writes use the platform's built-in I/O. The whole
     * change runs under [AuthStoreGuard.mutex], which the caller must not
     * hold.
     */
    suspend fun migrateTo(
        newParams: KdfParams,
        newPreset: KdfPreset,
        masterPassword: CharArray,
    ): AppResult<Unit> = withContext(Dispatchers.Default) {
        guard.mutex.withLock {
            // The Secret Key that Phase 1a reads, kept for Phase 1b, so that
            // this change reads it once. Phase 1b zeroes it right after its
            // derivation, and the finally below on every path that ends
            // before that.
            val secretKeyRead = SecretKeyRead()
            try {
                // A latched guard refuses every save, so refuse the change
                // before any recovery or derivation work.
                guard.requireWritable()

                // First sweep any leftover pending state from a prior aborted
                // migration. We refuse to start a new migration on top of a
                // half-committed one: the recovery path strictly rolls back,
                // so the cleanup we do here is the only safe option.
                resumePendingInternal()

                // Defence-in-depth: refuse a disabled preset even if the UI
                // somehow tried to send one (e.g. a restored config from a
                // more powerful device). CUSTOM is always considered allowed
                // at this layer; its `m` is gated by the dialog UI.
                if (newPreset != KdfPreset.CUSTOM &&
                    newPreset !in deviceCapacityDetector.snapshot().enabledPresets
                ) {
                    return@withLock failure(
                        IllegalStateException(
                            "Preset ${newPreset.displayName} is not enabled on this device.",
                        ),
                        "Encryption strength '${newPreset.displayName}' requires more " +
                            "RAM than this device has.",
                    )
                }

                // Phase 1a: verify the existing password against the active
                // verifier under the active params. This is the cheapest way
                // to refuse a wrong-password attempt before we burn an
                // Argon2id derivation on the new params. It gives the key
                // that opened the active verifier, and keeps the Secret Key
                // it read in secretKeyRead.
                val verified = verifyAgainstActive(masterPassword, secretKeyRead)
                val oldVerifierKey = when (verified) {
                    is AppResult.Error -> return@withLock verified
                    is AppResult.Success -> verified.data
                }

                // The vault key that the new password copy seals, from both
                // stored copies and the key held, all opened read-only and
                // only now that the password has passed, so that no failure
                // of theirs reads as a wrong password. A password copy beside
                // a PBKDF2 verifier is not read: only the key of an Argon2id
                // verifier seals one.
                val kdfVersionNow = authPrefs.getInt(SP_KDF_VERSION, KDF_LEGACY_PBKDF2)
                val passwordCopy = if (kdfVersionNow == KDF_LEGACY_PBKDF2) {
                    null
                } else {
                    vaultKeyCopies.openPasswordCopy(oldVerifierKey)
                }
                val chosen = vaultKeyForChange(
                    change = "strength change",
                    passwordCopy = passwordCopy,
                    quickCopy = vaultKeyCopies.openQuickCopy(),
                )
                val vault = when (chosen) {
                    is AppResult.Error -> return@withLock chosen
                    is AppResult.Success -> chosen.data
                }

                // Phase 1b: derive the new verifier under newParams and the
                // CURRENT SK setting (KDF preset migration leaves SK status
                // unchanged): with MP||SK when Phase 1a read a Secret Key,
                // zeroing its bytes right after, else with MP alone (pre-SK
                // behaviour preserved).
                val skBytes: ByteArray? = secretKeyRead.bytes
                val newVerifierSalt = crypto.generateSalt()
                val newVerifierKey = try {
                    if (skBytes != null) {
                        crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(
                            password = masterPassword,
                            secretKey = skBytes,
                            salt = newVerifierSalt,
                            params = newParams,
                        )
                    } else {
                        crypto.deriveKeyFromPasswordArgon2id(
                            password = masterPassword,
                            salt = newVerifierSalt,
                            params = newParams,
                        )
                    }
                } finally {
                    skBytes?.fill(0)
                }
                val newVerifierBlob = crypto.encryptString("VALID", newVerifierKey)
                val encodedStaging = encodeVerifier(newVerifierSalt, newVerifierBlob)
                val digest = sha256(encodedStaging)
                // The password copy of the vault key, sealed under the new
                // verifier key. It is handed out only once the new verifier
                // opens under that key, the copy reopens to the vault key, and
                // the KDF values that Phase 2 stores give newParams again
                // (VaultKeyCopies' three proofs); otherwise it throws and
                // nothing is staged.
                val stagedPasswordCopy = vaultKeyCopies.sealPasswordCopyOnly(
                    k = newVerifierKey,
                    storedVerifier = encodedStaging,
                    spec = PasswordCopySpec.forParams(presetToKdfVersionInt(newPreset), newParams),
                    vaultKey = vault.vaultKey,
                )

                guard.commit(
                    AuthChanges().apply {
                        putInt(SP_KDF_PENDING_VERSION, presetToKdfVersionInt(newPreset))
                        if (newPreset == KdfPreset.CUSTOM) {
                            // mCostKiB -> MiB for storage parity with the slider
                            // (which exposes MiB) - on read we multiply back.
                            putInt(SP_KDF_PENDING_CUSTOM_M, newParams.mCostKiB / 1024)
                            putInt(SP_KDF_PENDING_CUSTOM_T, newParams.tCost)
                        } else {
                            // Defensive: clear any stale custom pending values
                            // from a prior aborted custom -> non-custom attempt.
                            remove(SP_KDF_PENDING_CUSTOM_M)
                            remove(SP_KDF_PENDING_CUSTOM_T)
                        }
                        putString(SP_KDF_PENDING_VERIFIER, encodedStaging)
                        putString(SP_KDF_PENDING_DIGEST, digest)
                        putLong(SP_KDF_PENDING_STARTED_AT, System.currentTimeMillis())
                        putString(SP_KDF_PENDING_VK_PW_COPY, stagedPasswordCopy)
                    },
                ).let { ok ->
                    if (!ok) {
                        // Phase 1 did not reach storage, so we cannot move to
                        // Phase 2. The guard undid the save in memory and
                        // latched, so nothing is staged and nothing more is
                        // saved until 1Key restarts.
                        val failed = AuthFailure.AuthStorageWrite()
                        return@withLock failure(failed, failed.message)
                    }
                }

                // Phase 1c: integrity round-trip.  Re-read the staged blob
                // through authPrefs, recompute its digest, and verify the
                // ciphertext decrypts under the same derived key. If the OS
                // gave us back a different blob than we wrote, we'd rather
                // abort here than poison the active state in Phase 2.
                val (reReadStaging, reReadDigest) = reReadStagingForVerify()
                    ?: return@withLock rollback(
                        IllegalStateException("Staging round-trip read returned null"),
                        "Could not verify staged encryption settings. Try again.",
                    )
                if (reReadStaging != encodedStaging || reReadDigest != digest) {
                    return@withLock rollback(
                        IllegalStateException("Staging round-trip mismatch"),
                        "Staged encryption settings did not match what was written.",
                    )
                }
                if (!decryptStagingRoundTrip(reReadStaging, newVerifierKey)) {
                    return@withLock rollback(
                        IllegalStateException("Staging ciphertext failed round-trip"),
                        "Could not verify the new encryption settings. Try again.",
                    )
                }
                // The staged password copy too: re-read it, confirm it is what
                // Phase 1 wrote, and open it under the same derived key to the
                // vault key it was sealed from.
                val reReadPasswordCopy = authPrefs.getString(SP_KDF_PENDING_VK_PW_COPY, null)
                    ?: return@withLock rollback(
                        IllegalStateException("Staged password copy read returned null"),
                        "Could not verify staged encryption settings. Try again.",
                    )
                if (reReadPasswordCopy != stagedPasswordCopy) {
                    return@withLock rollback(
                        IllegalStateException("Staged password copy mismatch"),
                        "Staged encryption settings did not match what was written.",
                    )
                }
                if (!passwordCopyOpensTo(reReadPasswordCopy, newVerifierKey, vault.vaultKey)) {
                    return@withLock rollback(
                        IllegalStateException("Staged password copy failed round-trip"),
                        "Could not verify the new encryption settings. Try again.",
                    )
                }

                // Phase 2: atomic swap. ONE edit().commit() does:
                //  - copy pending verifier into active verifier
                //  - copy pending version into active version
                //  - copy pending custom (m,t) into active custom (or clear)
                //  - copy the staged password copy into the active one, with
                //    the boot stamp of this save when the vault key did not
                //    come from the password copy
                //  - remove all pending keys
                //
                // SharedPreferences.commit() is synchronous and uses an
                // atomic temp-file rename, so the user sees either the OLD
                // config (active untouched + pending dormant) or the NEW
                // config (active replaced + pending gone). There is no
                // intermediate observable state.
                val phase2Ok = guard.commit(
                    AuthChanges().apply {
                        putString(SP_PASSWORD_VERIFIER, encodedStaging)
                        putInt(SP_KDF_VERSION, presetToKdfVersionInt(newPreset))
                        if (newPreset == KdfPreset.CUSTOM) {
                            putInt(SP_KDF_CUSTOM_M, newParams.mCostKiB / 1024)
                            putInt(SP_KDF_CUSTOM_T, newParams.tCost)
                        } else {
                            remove(SP_KDF_CUSTOM_M)
                            remove(SP_KDF_CUSTOM_T)
                        }
                        vaultKeyCopies.putPasswordCopy(this, stagedPasswordCopy)
                        if (!vault.fromPasswordCopy) putString(SP_VK_PW_SINCE, bootStamp.now())
                        remove(SP_KDF_PENDING_VERSION)
                        remove(SP_KDF_PENDING_CUSTOM_M)
                        remove(SP_KDF_PENDING_CUSTOM_T)
                        remove(SP_KDF_PENDING_VERIFIER)
                        remove(SP_KDF_PENDING_DIGEST)
                        remove(SP_KDF_PENDING_STARTED_AT)
                        remove(SP_KDF_PENDING_VK_PW_COPY)
                    },
                )

                if (!phase2Ok) {
                    // The guard undid the save in memory and latched, so
                    // memory holds the Phase 1 state again: the old active
                    // config plus the staged keys. Nothing more is saved
                    // until 1Key restarts, and recovery at the next start
                    // rolls the staged change back.
                    return@withLock failure(
                        AuthFailure.AuthStorageWrite(),
                        "Could not change the encryption strength. Nothing was changed. " +
                            "Close 1Key completely and open it again.",
                    )
                }

                AppResult.Success(Unit)
            } catch (ce: CancellationException) {
                // Coroutine cancellation is structurally distinct from a
                // migration failure - propagate so the calling scope's
                // cancellation semantics are preserved. Best-effort
                // rollback of any in-flight pending state runs first so
                // we don't leave the next launch a mess to clean up.
                runCatching { clearPendingKeys() }
                throw ce
            } catch (t: Throwable) {
                logFailure("Migration failed", t)
                runCatching { clearPendingKeys() }
                failure(t, t.message ?: "Could not change encryption strength.")
            } finally {
                // Always zero the master password before returning to the
                // caller, regardless of success/failure. The use case in the
                // ViewModel also zeroes its own snapshot defensively, so
                // this is the second zero-pass.
                masterPassword.fill(' ')
                secretKeyRead.bytes?.fill(0)
            }
        }
    }

    /**
     * Runs an enable / disable / rotate of the Secret Key feature under
     * [AuthStoreGuard.mutex], the same lock that serialises KDF preset
     * migrations (challenger Issue 10). The caller must not hold that lock.
     *
     * Sharing the lock matters because both transitions write to
     * SP_PASSWORD_VERIFIER. A naive parallel call could let one commit win
     * the SP rename while the other had a stale view of the active SK
     * setting, producing a verifier the user could not unlock with. Holding
     * the same lock guarantees that whichever transition runs second sees
     * the first's Phase-2 commit.
     *
     * Two-phase commit pattern mirrors [migrateTo]:
     *  1. Verify the master password under the CURRENT verifier (with the
     *     CURRENT SK setting if SP_SECRET_KEY_ENABLED).
     *  2. Take the vault key from the password copy, opened with the key
     *     that step 1 derived, else from the quick copy, else from the key
     *     held, which must all agree (see "Vault key handling" above).
     *     Refuses before anything is staged or wrapped when two of them hold
     *     different keys or none is there.
     *  3. Derive the new verifier under the FUTURE SK setting (with or
     *     without SK depending on [transition]), seal the password copy of
     *     the vault key under the new key, and prove both. Wrap the new SK
     *     (Enable / Rotate) via the wrapper, which deletes the prior
     *     Keystore alias and creates a fresh one (Issue 17). Stage
     *     everything via the SP_SK_PENDING_* keys.
     *  4. Round-trip-verify the staged blob by re-reading it through SP and
     *     decrypting under the derived key. Re-read the staged password copy
     *     too, confirm it matches what was written, and open it under the
     *     same derived key to the vault key.
     *  5. Phase 2: ONE edit().commit() copies pending -> active, with the
     *     boot stamp of the save when the vault key did not come from the
     *     password copy, and removes all SP_SK_PENDING_* keys. The active SK
     *     blob, the active verifier and the password copy flip atomically.
     *
     * On any failure the pending keys are cleaned up (including the wrapper's
     * pending blob) and, if the wrap step ran but Phase 2 never landed, the
     * Keystore alias is removed. Active state is untouched. Once a save has
     * failed, the guard is latched, so the cleanup save is refused and no
     * alias is deleted until 1Key restarts; recovery at the next start then
     * rolls back a staged transition and sweeps the unused alias. A save
     * that fails or is refused gives an [AuthFailure]; while the guard is
     * latched the transition is refused before any work. Two stored copies
     * of the vault key, or a copy and the key held, that hold different
     * keys give [AuthFailure.StoredCopyMismatch].
     *
     * @param masterPassword Caller-owned CharArray. Zeroed in the finally
     *                       block (filled with ' '), success and failure
     *                       alike. Caller should still zero its own copy
     *                       defensively after this returns.
     * @param transition Which transition to perform. [SecretKeyTransition.Enable]
     *                   and [SecretKeyTransition.Rotate] carry the new SK
     *                   bytes; [SecretKeyTransition.Disable] does not.
     */
    open suspend fun runSecretKeyTransition(
        masterPassword: CharArray,
        transition: SecretKeyTransition,
    ): AppResult<Unit> = withContext(Dispatchers.Default) {
        guard.mutex.withLock {
            try {
                // A latched guard refuses every save, so refuse the change
                // before any recovery or derivation work.
                guard.requireWritable()

                // Phase 0: sweep any leftover pending state from a prior
                // aborted transition (or migration). Starting on top of a
                // half-committed pending set would either confuse Phase 2's
                // copy or leak data from the abandoned attempt into this one.
                resumePendingInternal()

                // Phase 1a: refuse a transition that contradicts the current
                // SK state. Catches a UI bug that would re-Enable an already
                // enabled SK or Disable an already disabled one. The use
                // cases SHOULD have validated this; defence in depth here.
                val currentlyEnabled = authPrefs.getBoolean(SP_SECRET_KEY_ENABLED, false)
                val precondition = checkTransitionPrecondition(transition, currentlyEnabled)
                if (precondition != null) return@withLock precondition

                // Phase 1b: validate the new SK bytes BEFORE doing any
                // crypto work. The wrapper checks length again on wrap(),
                // but failing fast here keeps the error path short.
                when (transition) {
                    is SecretKeyTransition.Enable -> requireSk(transition.newSk)
                    is SecretKeyTransition.Rotate -> requireSk(transition.newSk)
                    SecretKeyTransition.Disable -> Unit
                }

                // Phase 1c: verify master password under the CURRENT SK
                // setting. verifyAgainstActive reads SP_SECRET_KEY_ENABLED
                // and unwraps the active SK when needed. It gives the key
                // that opened the active verifier.
                val verified = verifyAgainstActive(masterPassword)
                val oldVerifierKey = when (verified) {
                    is AppResult.Error -> return@withLock verified
                    is AppResult.Success -> verified.data
                }

                // The vault key that the new password copy seals, taken as
                // [migrateTo] takes it: from both stored copies and the key
                // held, all opened read-only and only now that the password
                // has passed, so that no failure of theirs reads as a wrong
                // password. A password copy beside a PBKDF2 verifier is not
                // read: only the key of an Argon2id verifier seals one.
                val kdfVersionNow = authPrefs.getInt(SP_KDF_VERSION, KDF_LEGACY_PBKDF2)
                val passwordCopy = if (kdfVersionNow == KDF_LEGACY_PBKDF2) {
                    null
                } else {
                    vaultKeyCopies.openPasswordCopy(oldVerifierKey)
                }
                val chosen = vaultKeyForChange(
                    change = "Secret Key change",
                    passwordCopy = passwordCopy,
                    quickCopy = vaultKeyCopies.openQuickCopy(),
                )
                val vault = when (chosen) {
                    is AppResult.Error -> return@withLock chosen
                    is AppResult.Success -> chosen.data
                }

                // Phase 1d: derive new verifier under the FUTURE SK setting.
                val futureSk: ByteArray? = when (transition) {
                    is SecretKeyTransition.Enable -> transition.newSk
                    is SecretKeyTransition.Rotate -> transition.newSk
                    SecretKeyTransition.Disable -> null
                }
                val newVerifierSalt = crypto.generateSalt()
                val newVerifierKey = try {
                    deriveActiveVerifierKey(masterPassword, newVerifierSalt, futureSk)
                } catch (badVersion: UnknownKdfVersionException) {
                    return@withLock failure(
                        badVersion,
                        "Stored encryption settings are not recognised by this build.",
                    )
                }
                val newVerifierBlob = crypto.encryptString("VALID", newVerifierKey)
                val encodedStaging = encodeVerifier(newVerifierSalt, newVerifierBlob)
                val digest = sha256(encodedStaging)
                // The password copy of the vault key, sealed under the new
                // verifier key. Its spec is the strength that the auth store
                // keeps, which the transition leaves as it is: the stored
                // kdf_version and the parameters that the new verifier key
                // was derived with. It is handed out only once the new
                // verifier opens under that key, the copy reopens to the
                // vault key, and the KDF values of the spec give those
                // parameters again through the unlock's resolver
                // (VaultKeyCopies' three proofs); otherwise it throws,
                // before the new SK is wrapped, and nothing is staged.
                val stagedPasswordCopy = vaultKeyCopies.sealPasswordCopyOnly(
                    k = newVerifierKey,
                    storedVerifier = encodedStaging,
                    spec = PasswordCopySpec.forParams(kdfVersionNow, paramsForVersion(kdfVersionNow)),
                    vaultKey = vault.vaultKey,
                )

                // Phase 1e: wrap the new SK (Enable / Rotate) under a
                // NEW versioned Keystore alias (activeVersion + 1). The
                // active alias is left untouched - critical so the active
                // SP_SECRET_KEY_WRAPPED blob remains decryptable if Phase
                // 2 never lands. The old alias is GC'd after Phase 2
                // commits successfully (post-commit block below).
                val oldActiveVersion = secretKeyKeystoreWrapper.activeVersion()
                val pendingVersion = oldActiveVersion + 1
                val wrappedSkBlob: String? = if (futureSk != null) {
                    try {
                        secretKeyKeystoreWrapper.wrap(futureSk, pendingVersion)
                    } catch (t: Throwable) {
                        Log.w(TAG_MIGRATOR, "Wrap of new Secret Key failed", t)
                        return@withLock failure(
                            t,
                            "Could not store the new Secret Key in this device's secure storage.",
                        )
                    }
                } else null

                // Phase 1f: stage. SP_SK_PENDING_WRAPPED and
                // SP_SK_PENDING_ALIAS_VERSION are written via the wrapper
                // helper in one guarded save, which throws when the save
                // fails; the rest of the pending keys are migrator-owned.
                if (wrappedSkBlob != null) {
                    secretKeyKeystoreWrapper.persistPending(wrappedSkBlob, pendingVersion)
                }
                val futureEnabled = transition !is SecretKeyTransition.Disable
                val transitionCode = transitionToCode(transition)
                val phase1Ok = guard.commit(
                    AuthChanges()
                        .putString(SP_SK_PENDING_VERIFIER, encodedStaging)
                        .putString(SP_SK_PENDING_DIGEST, digest)
                        .putLong(SP_SK_PENDING_STARTED_AT, System.currentTimeMillis())
                        .putInt(SP_SK_PENDING_TRANSITION_TYPE, transitionCode)
                        .putBoolean(SP_SK_PENDING_ENABLED, futureEnabled)
                        .putString(SP_SK_PENDING_VK_PW_COPY, stagedPasswordCopy),
                )
                if (!phase1Ok) {
                    val failed = AuthFailure.AuthStorageWrite()
                    return@withLock rollbackSk(
                        failed,
                        failed.message,
                        pendingVersionToCleanUp = if (wrappedSkBlob != null) pendingVersion else 0,
                    )
                }

                // Phase 1g: integrity round-trip on the staged verifier blob.
                val reReadStaging = authPrefs.getString(SP_SK_PENDING_VERIFIER, null)
                val reReadDigest = authPrefs.getString(SP_SK_PENDING_DIGEST, null)
                if (reReadStaging == null || reReadDigest == null ||
                    reReadStaging != encodedStaging || reReadDigest != digest) {
                    return@withLock rollbackSk(
                        IllegalStateException("SK staging round-trip mismatch"),
                        "Could not verify staged Secret Key settings. Try again.",
                        pendingVersionToCleanUp = if (wrappedSkBlob != null) pendingVersion else 0,
                    )
                }
                if (!decryptStagingRoundTrip(reReadStaging, newVerifierKey)) {
                    return@withLock rollbackSk(
                        IllegalStateException("SK staging ciphertext round-trip failed"),
                        "Could not verify the new Secret Key settings. Try again.",
                        pendingVersionToCleanUp = if (wrappedSkBlob != null) pendingVersion else 0,
                    )
                }
                // The staged password copy too: re-read it, confirm it is what
                // Phase 1 wrote, and open it under the same derived key to the
                // vault key it was sealed from.
                val reReadPasswordCopy = authPrefs.getString(SP_SK_PENDING_VK_PW_COPY, null)
                if (reReadPasswordCopy == null || reReadPasswordCopy != stagedPasswordCopy) {
                    return@withLock rollbackSk(
                        IllegalStateException("SK staged password copy round-trip mismatch"),
                        "Could not verify staged Secret Key settings. Try again.",
                        pendingVersionToCleanUp = if (wrappedSkBlob != null) pendingVersion else 0,
                    )
                }
                if (!passwordCopyOpensTo(reReadPasswordCopy, newVerifierKey, vault.vaultKey)) {
                    return@withLock rollbackSk(
                        IllegalStateException("SK staged password copy failed round-trip"),
                        "Could not verify the new Secret Key settings. Try again.",
                        pendingVersionToCleanUp = if (wrappedSkBlob != null) pendingVersion else 0,
                    )
                }

                // Phase 2: ONE edit().commit() that swaps verifier + SK
                // active blob + SK enabled bool + password copy, with the
                // boot stamp of this save when the vault key did not come
                // from the password copy, and removes all pending keys.
                // SharedPreferences' atomic rename guarantees the user
                // sees either the OLD config (active untouched + pending
                // dormant) or the NEW config (active replaced + pending
                // gone); never an intermediate state.
                val phase2Ok = guard.commit(
                    AuthChanges().apply {
                        putString(SP_PASSWORD_VERIFIER, encodedStaging)
                        putBoolean(SP_SECRET_KEY_ENABLED, futureEnabled)
                        if (wrappedSkBlob != null) {
                            putString(SP_SECRET_KEY_WRAPPED, wrappedSkBlob)
                            putInt(SP_SK_ACTIVE_ALIAS_VERSION, pendingVersion)
                        } else {
                            remove(SP_SECRET_KEY_WRAPPED)
                            remove(SP_SK_ACTIVE_ALIAS_VERSION)
                        }
                        vaultKeyCopies.putPasswordCopy(this, stagedPasswordCopy)
                        if (!vault.fromPasswordCopy) putString(SP_VK_PW_SINCE, bootStamp.now())
                        remove(SP_SK_PENDING_VERIFIER)
                        remove(SP_SK_PENDING_DIGEST)
                        remove(SP_SK_PENDING_STARTED_AT)
                        remove(SP_SK_PENDING_TRANSITION_TYPE)
                        remove(SP_SK_PENDING_ENABLED)
                        remove(SP_SK_PENDING_VK_PW_COPY)
                        remove(SP_SK_PENDING_WRAPPED)
                        remove(SP_SK_PENDING_ALIAS_VERSION)
                    },
                )
                if (!phase2Ok) {
                    // The guard undid the save in memory and latched, so
                    // memory holds the Phase 1 state again: the OLD
                    // wrapped blob still decrypts under the OLD active
                    // alias. While the guard is latched, rollbackSk's
                    // clear is refused and its alias delete is skipped,
                    // so the staged keys and the new alias stay until
                    // recovery at the next start removes them.
                    return@withLock rollbackSk(
                        AuthFailure.AuthStorageWrite(),
                        "Could not update Secret Key. Nothing was changed. " +
                            "Close 1Key completely and open it again.",
                        pendingVersionToCleanUp = if (wrappedSkBlob != null) pendingVersion else 0,
                    )
                }

                // Phase 2 commit succeeded: SP_SK_ACTIVE_ALIAS_VERSION
                // now points at the new alias (or 0 for Disable). The
                // OLD active alias is no longer referenced by any SP
                // value and is safe to garbage-collect. Failure here
                // is non-fatal because the active state is already
                // correct; an orphaned old alias only wastes one
                // Keystore slot until [resumePendingInternal] sweeps it.
                if (oldActiveVersion >= 1) {
                    runCatching { secretKeyKeystoreWrapper.deleteAliasVersion(oldActiveVersion) }
                }

                AppResult.Success(Unit)
            } catch (ce: CancellationException) {
                // Cancellation interrupted a Phase 1 step. Clean up
                // pending state and the freshly-minted pending alias
                // (if Phase 1e ran) so the next attempt starts clean.
                // The active state is intact.
                runCatching { clearSkPendingKeys() }
                throw ce
            } catch (t: Throwable) {
                logFailure("Secret Key transition failed", t)
                runCatching { clearSkPendingKeys() }
                // If a Phase 1e wrap landed before the failure, drop
                // the dormant pending alias so the next attempt starts
                // clean. The active alias is never touched here.
                val pendingV = secretKeyKeystoreWrapper.pendingVersion()
                if (pendingV >= 1) {
                    runCatching { secretKeyKeystoreWrapper.deleteAliasVersion(pendingV) }
                }
                failure(t, t.message ?: "Could not update Secret Key.")
            } finally {
                masterPassword.fill(' ')
            }
        }
    }

    private fun checkTransitionPrecondition(
        transition: SecretKeyTransition,
        currentlyEnabled: Boolean,
    ): AppResult<Unit>? = when (transition) {
        is SecretKeyTransition.Enable -> if (currentlyEnabled) failure(
            IllegalStateException("Secret Key is already enabled"),
            "Secret Key is already enabled on this device.",
        ) else null
        SecretKeyTransition.Disable -> if (!currentlyEnabled) failure(
            IllegalStateException("Secret Key is already disabled"),
            "Secret Key is already disabled on this device.",
        ) else null
        is SecretKeyTransition.Rotate -> if (!currentlyEnabled) failure(
            IllegalStateException("Secret Key must be enabled to rotate"),
            "Secret Key must be enabled before it can be rotated.",
        ) else null
    }

    private fun requireSk(sk: ByteArray) {
        require(sk.size == SecretKeyHolder.SECRET_KEY_RAW_LENGTH) {
            "Secret Key must be ${SecretKeyHolder.SECRET_KEY_RAW_LENGTH} bytes, was ${sk.size}"
        }
    }

    private fun transitionToCode(transition: SecretKeyTransition): Int = when (transition) {
        is SecretKeyTransition.Enable -> SK_TRANSITION_ENABLE
        SecretKeyTransition.Disable -> SK_TRANSITION_DISABLE
        is SecretKeyTransition.Rotate -> SK_TRANSITION_ROTATE
    }

    /**
     * Failure path for an in-flight SK transition. Clears the pending SK
     * keys and (when [pendingVersionToCleanUp] >= 1) deletes the Keystore
     * alias that the wrap step minted under that version. Active state
     * is never touched - by design, the active alias and the active
     * SP_SECRET_KEY_WRAPPED blob continue to decrypt as before.
     *
     * Pass 0 (the version sentinel for "no pending alias") when Phase 1
     * failed BEFORE the wrap step, so no Keystore work is wasted.
     */
    private fun rollbackSk(
        cause: Throwable,
        message: String?,
        pendingVersionToCleanUp: Int,
    ): AppResult<Unit> {
        runCatching { clearSkPendingKeys() }
        if (pendingVersionToCleanUp >= 1) {
            runCatching { secretKeyKeystoreWrapper.deleteAliasVersion(pendingVersionToCleanUp) }
        }
        return failure(cause, message)
    }

    /**
     * Recovery entry point invoked from `AuthRepositoryImpl.init` (alongside
     * the existing legacy-DataStore migration). If a half-committed
     * migration is on disk, this clears the pending state and leaves the
     * active config untouched. It runs under [AuthStoreGuard.mutex], so it
     * waits while another holder of that lock is at work, and the caller
     * must not hold that lock.
     *
     * Always safe to call: when no pending key is present, nothing is
     * saved. When any is present, the pending state is unconditionally
     * rolled back - we cannot roll forward without the master password.
     *
     * Returns `true` iff at least one pending key was present and the
     * pending state was rolled back (so the caller can surface a one-shot
     * snackbar / SettingsEvent). Returns `false` for the no-op path.
     *
     * @throws AuthFailure when the recovery save did not reach storage (the
     *   guard undid it in memory and latched), was refused because the guard
     *   was already latched, or could not read a value. The pending state
     *   then stays for the next start.
     */
    suspend fun resumeIfPending(): Boolean = guard.mutex.withLock {
        resumePendingInternal()
    }

    /**
     * Internal recovery helper. It does not take [AuthStoreGuard.mutex]: the
     * three entry points call it while they hold that lock.
     *
     * Rolls back whatever an interrupted strength change or Secret Key
     * transition left staged. When any key of [PENDING_AUTH_KEYS] is
     * present, it removes all of them, the keys of both changes, in ONE
     * guarded save, and leaves the active state byte-identical. It goes by
     * the keys themselves and not by a marker ([SP_KDF_PENDING_VERSION],
     * [SP_SK_PENDING_TRANSITION_TYPE]), because a staged key can be on disk
     * without its marker. Two cases leave [SP_SK_PENDING_WRAPPED] and
     * [SP_SK_PENDING_ALIAS_VERSION] there without
     * [SP_SK_PENDING_TRANSITION_TYPE]: the wrapper saved them and the save
     * that stages the rest then failed, or the process died before it; or
     * only the first of the two saves of [clearSkPendingKeys] reached the
     * disk. Returns `true` iff at least one pending key was present; when
     * none is, nothing is saved.
     *
     * SK orphan-alias sweep: a Phase-1 SK transition may have called
     * `wrapper.wrap(skRaw, pendingVersion)` (which mints a fresh
     * Keystore alias for that generation) without ever landing Phase 2
     * (which atomically commits the new active version pointer). Any
     * `1key_secret_key_v*` alias not matching the current active
     * version is orphaned and must be deleted so the user does not
     * accumulate dormant wrapping keys across rotate-then-rollback
     * cycles. We use [SecretKeyKeystoreWrapper.sweepOrphanAliases]
     * with the active version as the keep-set; SP keys stay untouched.
     * The wrapper skips the sweep while the guard is latched.
     *
     * @throws AuthFailure as [resumeIfPending] does; the sweep does not run.
     */
    private fun resumePendingInternal(): Boolean {
        val pendingVersion = authPrefs.getInt(SP_KDF_PENDING_VERSION, 0)
        val pendingSkTransition = authPrefs.getInt(SP_SK_PENDING_TRANSITION_TYPE, SK_TRANSITION_NONE)
        // Capture the pending SK alias version BEFORE the clear wipes it.
        val pendingSkAliasVersion = secretKeyKeystoreWrapper.pendingVersion()
        // The three values above only decide what is logged. Whether to
        // clear goes by the pending keys themselves, because a staged key
        // can be on disk without its marker.
        val anyPending = PENDING_AUTH_KEYS.any(authPrefs::contains)

        if (pendingVersion != 0) {
            val startedAt = authPrefs.getLong(SP_KDF_PENDING_STARTED_AT, 0L)
            val ageMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            if (ageMs > STALE_PENDING_AGE_MS) {
                Log.w(
                    TAG_MIGRATOR,
                    "Rolling back stale pending KDF migration (age=${ageMs}ms, version=$pendingVersion)",
                )
            } else {
                Log.i(
                    TAG_MIGRATOR,
                    "Rolling back interrupted KDF migration (age=${ageMs}ms, version=$pendingVersion)",
                )
            }
        }

        if (pendingSkTransition != SK_TRANSITION_NONE) {
            val startedAt = authPrefs.getLong(SP_SK_PENDING_STARTED_AT, 0L)
            val ageMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            if (ageMs > STALE_PENDING_AGE_MS) {
                Log.w(
                    TAG_MIGRATOR,
                    "Rolling back stale pending SK transition " +
                        "(age=${ageMs}ms, type=$pendingSkTransition)",
                )
            } else {
                Log.i(
                    TAG_MIGRATOR,
                    "Rolling back interrupted SK transition " +
                        "(age=${ageMs}ms, type=$pendingSkTransition)",
                )
            }
        }

        if (anyPending) {
            // Logged for every clear. With neither line above, the staged
            // keys had been left without their marker.
            Log.i(
                TAG_MIGRATOR,
                "Clearing every staged key (Secret Key alias staged: ${pendingSkAliasVersion > 0})",
            )
            clearAllPendingKeys()
        }

        // Orphan-alias sweep. Keeps the active alias intact; removes
        // every other 1key_secret_key_v* alias. This handles both the
        // "Phase 1e wrapped but never committed" case (the pending
        // alias is now orphaned) and the "Phase 2 committed but
        // post-commit GC of the old alias did not run" case. Cheap:
        // one Keystore.aliases() enumeration plus zero or one
        // deleteEntry calls in steady state.
        val activeVersion = secretKeyKeystoreWrapper.activeVersion()
        runCatching {
            secretKeyKeystoreWrapper.sweepOrphanAliases(keepVersions = setOf(activeVersion))
        }

        return anyPending
    }

    // ── Verification against active verifier ──────────────────────────────

    /**
     * Decrypts the active verifier blob using `masterPassword` under the
     * currently-active KDF params and (when enabled) the currently-active
     * Secret Key. Returns Success, with the key that opened the verifier,
     * only when the decrypted plaintext equals the literal "VALID". A key
     * that does not open the verifier, or opens it to another text, gives
     * [AuthFailure.WrongMasterPassword]: this comparison is the one step
     * here whose result depends on whether `masterPassword` is right.
     *
     * SK awareness: when [SP_SECRET_KEY_ENABLED] is true, the current SK is
     * unwrapped from the Keystore and mixed into the Argon2id input via
     * [CryptoManager.deriveKeyFromPasswordWithSecretKeyArgon2id]. Without
     * [keepSecretKey], the unwrapped SK bytes are zeroed in a finally block
     * immediately after the verifier key has been derived. With it, they
     * are put into [keepSecretKey] as soon as they are read, for a caller
     * that derives with them again, and that caller zeroes them. When SK is
     * not enabled, the derivation path is unchanged from the pre-SK
     * behaviour.
     */
    private fun verifyAgainstActive(
        masterPassword: CharArray,
        keepSecretKey: SecretKeyRead? = null,
    ): AppResult<SecretKey> {
        val verifierStr = authPrefs.getString(SP_PASSWORD_VERIFIER, null)
            ?: return failure(
                IllegalStateException("No verifier stored"),
                "No master password is set up.",
            )
        val parts = verifierStr.split(":")
        if (parts.size != 3) {
            return failure(
                IllegalStateException("Corrupted verifier"),
                "Stored verifier data is corrupted. Try resetting the vault.",
            )
        }
        val verSalt = decodeBase64(parts[0])
        val verCt   = decodeBase64(parts[1])
        val verIv   = decodeBase64(parts[2])

        // Resolve the active SK ONCE, before the verify loop, so we can zero
        // its bytes in finally regardless of which derivation branch ran,
        // unless keepSecretKey takes them: its caller zeroes them then.
        // The wrapper returns null when SK is not enabled on this device.
        val skEnabled = authPrefs.getBoolean(SP_SECRET_KEY_ENABLED, false)
        val activeSk: ByteArray? = if (skEnabled) {
            try {
                secretKeyKeystoreWrapper.unwrap()
            } catch (t: Throwable) {
                // A missing alias or a tamper-rejected unwrap means the
                // device cannot satisfy the SK-aware derivation. Surface as
                // an actionable error - the user can re-import their kit
                // to re-stage the SK on this device.
                Log.w(TAG_MIGRATOR, "Failed to unwrap active Secret Key during verify", t)
                return failure(t, "Could not read Secret Key from this device's secure storage.")
            }
        } else null
        keepSecretKey?.bytes = activeSk

        // We must NOT consume the caller's password here: migrateTo still
        // needs it for the Phase 1b new-verifier derivation. So we pass a
        // copy. The CryptoManager.deriveKey* APIs all explicitly do not
        // zero their input (caller-owns convention), so a copy is enough.
        val passwordCopy = masterPassword.copyOf()
        val verifierKey = try {
            deriveActiveVerifierKey(passwordCopy, verSalt, activeSk)
        } catch (badVersion: UnknownKdfVersionException) {
            return failure(
                badVersion,
                "Stored encryption settings are not recognised by this build.",
            )
        } finally {
            passwordCopy.fill(' ')
            if (keepSecretKey == null) activeSk?.fill(0)
        }

        return try {
            val plain = crypto.decryptString(EncryptedData(verCt, verIv), verifierKey)
            if (plain == "VALID") AppResult.Success(verifierKey) else wrongMasterPassword()
        } catch (_: BadPaddingException) {
            wrongMasterPassword()
        }
    }

    /**
     * The Secret Key bytes that [verifyAgainstActive] read, kept for a
     * caller that derives with them again; null while none were read. The
     * caller zeroes them.
     */
    private class SecretKeyRead {
        var bytes: ByteArray? = null
    }

    /**
     * The vault key that a strength change or a Secret Key transition seals
     * under the new verifier key, and whether it came from the password copy.
     */
    private class ChosenVaultKey(val vaultKey: SecretKey, val fromPasswordCopy: Boolean)

    /**
     * Chooses the vault key for [migrateTo] and [runSecretKeyTransition], by
     * the rule of the password change
     * (AuthRepositoryImpl.vaultKeyForPasswordChange): the password copy, else
     * the quick copy, else the key held, after the copies that opened were
     * checked against each other and against the key held. Either check that
     * finds two different keys gives [AuthFailure.StoredCopyMismatch]: the
     * change then stops before anything is staged and replaces nothing. With
     * no copy open and no key held, it fails with the text of a failed
     * unlock.
     *
     * @param change the change that asks, as its log lines name it.
     * @param passwordCopy the password copy opened with the key of the active
     *   verifier, or null when the active verifier is a PBKDF2 one.
     */
    private fun vaultKeyForChange(
        change: String,
        passwordCopy: CopyOpen?,
        quickCopy: QuickCopyOpen,
    ): AppResult<ChosenVaultKey> {
        val fromPassword = (passwordCopy as? CopyOpen.Opened)?.key
        val fromQuick = quickCopy.opened?.key
        if (fromPassword != null && fromQuick != null && !vaultKeyCopies.sameKey(fromPassword, fromQuick)) {
            Log.w(
                TAG_MIGRATOR,
                "The password copy and the quick copy opened to different keys: no $change",
            )
            return storedCopyMismatch()
        }
        val opened = fromPassword ?: fromQuick
        if (opened != null) {
            if (keyHolder.compareWithHeldKey(opened) == HeldKeyComparison.DIFFERENT) {
                Log.w(
                    TAG_MIGRATOR,
                    "A copy of the vault key opened to another key than the key held: no $change",
                )
                return storedCopyMismatch()
            }
            return AppResult.Success(ChosenVaultKey(opened, fromPasswordCopy = fromPassword != null))
        }
        val held = try {
            keyHolder.requireKey()
        } catch (_: VaultLockedException) {
            null
        }
        if (held != null) {
            Log.w(
                TAG_MIGRATOR,
                "No stored copy of the vault key opened: the $change uses the key held",
            )
            return AppResult.Success(ChosenVaultKey(held, fromPasswordCopy = false))
        }
        Log.w(
            TAG_MIGRATOR,
            "No stored copy of the vault key opened and no key is held: no $change",
        )
        val text = if (quickCopy.referencedPair == QuickPair.V2) {
            "V2 Keystore key not found - vault may need repair"
        } else {
            "Keystore key not found - vault may need repair"
        }
        return failure(IllegalStateException(text), text)
    }

    /** The failure of stored copies, or a copy and the key held, that hold different keys. */
    private fun storedCopyMismatch(): AppResult.Error {
        val mismatch = AuthFailure.StoredCopyMismatch()
        return failure(mismatch, mismatch.message)
    }

    /**
     * Whether [encoded], a password copy, opens under [k] to [vaultKey].
     * Nothing that it reads makes it throw.
     */
    private fun passwordCopyOpensTo(encoded: String, k: SecretKey, vaultKey: SecretKey): Boolean {
        val opened = vaultKeyCopies.openPasswordCopyFrom(encoded, k) as? CopyOpen.Opened ?: return false
        return vaultKeyCopies.sameKey(opened.key, vaultKey)
    }

    /** The failure of a master password that the active verifier does not accept. */
    private fun wrongMasterPassword(): AppResult.Error {
        val wrong = AuthFailure.WrongMasterPassword()
        return failure(wrong, wrong.message)
    }

    /**
     * Derives the verifier key under the currently-active KDF version,
     * optionally mixing in [secretKey]. Pulled out of [verifyAgainstActive]
     * so the SK transition path can share the same derivation table while
     * passing its own SK bytes (or null for Disable).
     *
     * Throws [UnknownKdfVersionException] when SP_KDF_VERSION holds a value
     * outside the known set; callers surface this as an [AppResult.Error]
     * with a user-facing message.
     */
    private fun deriveActiveVerifierKey(
        password: CharArray,
        salt: ByteArray,
        secretKey: ByteArray?,
    ): javax.crypto.SecretKey {
        val version = authPrefs.getInt(SP_KDF_VERSION, KDF_LEGACY_PBKDF2)
        // PBKDF2 (legacy verifier code 0) cannot be combined with SK because
        // the SK feature only exists on Argon2id-era verifiers. A device
        // that somehow has SK_ENABLED=true but is still on PBKDF2 is in an
        // inconsistent state - we refuse the derivation rather than silently
        // dropping the SK and producing a wrong verifier key.
        if (version == KDF_LEGACY_PBKDF2) {
            if (secretKey != null) {
                throw IllegalStateException(
                    "Secret Key is enabled but the active verifier is still on PBKDF2; " +
                        "complete the silent verifier migration first.",
                )
            }
            return crypto.deriveKeyFromPassword(password, salt)
        }
        val params = paramsForVersion(version)
        return if (secretKey != null) {
            crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(
                password = password,
                secretKey = secretKey,
                salt = salt,
                params = params,
            )
        } else {
            crypto.deriveKeyFromPasswordArgon2id(password, salt, params)
        }
    }

    /**
     * Resolves the stored KDF version int to a concrete [KdfParams] tuple
     * for use with the Argon2id derivation helpers. Throws
     * [UnknownKdfVersionException] for unrecognised codes; callers surface
     * the exception as an [AppResult.Error].
     */
    private fun paramsForVersion(version: Int): KdfParams = when (version) {
        KDF_LEGACY_ARGON2ID, KDF_V3_STANDARD -> KdfPreset.STANDARD.toKdfParams()
        KDF_V3_STANDARD_PLUS -> KdfPreset.STANDARD_PLUS.toKdfParams()
        KDF_V3_HARDENED -> KdfPreset.HARDENED.toKdfParams()
        KDF_V3_MAXIMUM -> KdfPreset.MAXIMUM.toKdfParams()
        KDF_V3_CUSTOM -> {
            val mMiB = authPrefs.getInt(SP_KDF_CUSTOM_M, 64)
            val tCost = authPrefs.getInt(SP_KDF_CUSTOM_T, 3)
            KdfParams(mCostKiB = mMiB * 1024, tCost = tCost, parallelism = 1)
        }
        else -> throw UnknownKdfVersionException(version)
    }

    /** Thrown by [paramsForVersion] when SP_KDF_VERSION holds an unrecognised code. */
    private class UnknownKdfVersionException(version: Int) :
        IllegalStateException("Unknown KDF version: $version")

    // ── Staging round-trip integrity helpers ──────────────────────────────

    private fun reReadStagingForVerify(): Pair<String, String>? {
        val staging = authPrefs.getString(SP_KDF_PENDING_VERIFIER, null) ?: return null
        val digest = authPrefs.getString(SP_KDF_PENDING_DIGEST, null) ?: return null
        return staging to digest
    }

    /**
     * Decrypts the staged verifier ciphertext under the just-derived verifier
     * key. Returns `true` iff the round trip succeeds AND the decrypted
     * plaintext matches the sentinel string "VALID".
     *
     * This is a paranoid check - the same derivation produced both the
     * key and the staging ciphertext seconds earlier, so a mismatch
     * indicates a bug in our staging code (or a `SharedPreferences`
     * corruption between write and re-read), not an actual security event.
     */
    private fun decryptStagingRoundTrip(
        encodedStaging: String,
        verifierKey: javax.crypto.SecretKey,
    ): Boolean {
        val parts = encodedStaging.split(":")
        if (parts.size != 3) return false
        return try {
            val ct = decodeBase64(parts[1])
            val iv = decodeBase64(parts[2])
            crypto.decryptString(EncryptedData(ct, iv), verifierKey) == "VALID"
        } catch (t: Throwable) {
            Log.w(TAG_MIGRATOR, "Staging decrypt round-trip failed", t)
            false
        }
    }

    // ── Pending-state lifecycle helpers ───────────────────────────────────

    /**
     * Removes every KDF preset migration staging key in one guarded save.
     * The failure paths of [migrateTo] use it; recovery removes these keys
     * together with the Secret Key ones ([clearAllPendingKeys]).
     *
     * @throws AuthFailure.AuthStorageWrite when the save did not reach
     *   storage; the guard undid it in memory and latched.
     * @throws AuthFailure.AuthStateReadOnly when the guard was already
     *   latched; nothing was written.
     * @throws AuthFailure.CorruptAuthState when a staging value could not
     *   be read; nothing was written.
     */
    private fun clearPendingKeys() {
        save(
            AuthChanges()
                .remove(SP_KDF_PENDING_VERSION)
                .remove(SP_KDF_PENDING_CUSTOM_M)
                .remove(SP_KDF_PENDING_CUSTOM_T)
                .remove(SP_KDF_PENDING_VERIFIER)
                .remove(SP_KDF_PENDING_DIGEST)
                .remove(SP_KDF_PENDING_STARTED_AT)
                .remove(SP_KDF_PENDING_VK_PW_COPY),
        )
    }

    /**
     * Removes every Secret Key transition staging key from `authPrefs`. Also
     * calls the wrapper's `clearPending` so the pending wrapped SK blob is
     * wiped as well, in a second save. The failure paths of
     * [runSecretKeyTransition] use it; recovery removes all of these keys
     * in one save ([clearAllPendingKeys]), including the two that stay when
     * only the first save here lands. Does NOT touch the Keystore alias -
     * the orphan-alias sweep in [resumePendingInternal] handles that with a
     * separate heuristic.
     *
     * @throws AuthFailure as [clearPendingKeys] does, for either save; when
     *   the first one fails, the second does not run.
     */
    private fun clearSkPendingKeys() {
        save(
            AuthChanges()
                .remove(SP_SK_PENDING_VERIFIER)
                .remove(SP_SK_PENDING_DIGEST)
                .remove(SP_SK_PENDING_STARTED_AT)
                .remove(SP_SK_PENDING_TRANSITION_TYPE)
                .remove(SP_SK_PENDING_ENABLED)
                .remove(SP_SK_PENDING_VK_PW_COPY),
        )
        // The wrapper removes the pending wrapped blob and its alias version,
        // in a save of its own.
        secretKeyKeystoreWrapper.clearPending()
    }

    /**
     * Recovery's clear: removes every key of [PENDING_AUTH_KEYS], the
     * staging keys of a strength change and of a Secret Key transition
     * alike, in one guarded save.
     *
     * @throws AuthFailure as [clearPendingKeys] does.
     */
    private fun clearAllPendingKeys() {
        save(AuthChanges().apply { PENDING_AUTH_KEYS.forEach { remove(it) } })
    }

    /** Saves [changes] through the guard, and throws when the save did not reach storage. */
    private fun save(changes: AuthChanges) {
        if (!guard.commit(changes)) throw AuthFailure.AuthStorageWrite()
    }

    /**
     * Logs why a strength change or Secret Key transition failed. An
     * [AuthFailure] is logged by class name only; any other throwable is
     * logged with its stack trace.
     */
    private fun logFailure(message: String, t: Throwable) {
        if (t is AuthFailure) {
            Log.w(TAG_MIGRATOR, "$message: ${t.javaClass.simpleName}")
        } else {
            Log.w(TAG_MIGRATOR, message, t)
        }
    }

    private fun rollback(cause: Throwable, message: String): AppResult<Unit> {
        runCatching { clearPendingKeys() }
        return failure(cause, message)
    }

    private fun failure(cause: Throwable, message: String?): AppResult.Error =
        AppResult.Error(cause, message)

    // ── Encoding & hashing helpers ────────────────────────────────────────

    private fun encodeVerifier(salt: ByteArray, ed: EncryptedData): String =
        "${encodeBase64(salt)}:${encodeBase64(ed.ciphertext)}:${encodeBase64(ed.iv)}"

    private fun encodeBase64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun decodeBase64(s: String): ByteArray =
        Base64.decode(s, Base64.NO_WRAP)

    private fun sha256(s: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val out = md.digest(s.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    companion object {
        /**
         * Maps a [KdfPreset] to the integer code stored in `SP_KDF_VERSION`.
         * Custom is encoded as [KDF_V3_CUSTOM]; the live (m, t) are recorded
         * separately in `SP_KDF_CUSTOM_M` and `SP_KDF_CUSTOM_T`.
         *
         * Exposed so the use case / tests can encode without re-implementing
         * the table, and so a future reader sees one place to change if the
         * codes ever shift.
         */
        fun presetToKdfVersionInt(preset: KdfPreset): Int = when (preset) {
            KdfPreset.STANDARD       -> KDF_V3_STANDARD
            KdfPreset.STANDARD_PLUS  -> KDF_V3_STANDARD_PLUS
            KdfPreset.HARDENED       -> KDF_V3_HARDENED
            KdfPreset.MAXIMUM        -> KDF_V3_MAXIMUM
            KdfPreset.CUSTOM         -> KDF_V3_CUSTOM
        }
    }
}
