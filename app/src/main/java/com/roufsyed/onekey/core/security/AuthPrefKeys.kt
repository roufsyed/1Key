package com.roufsyed.onekey.core.security

// ── Auth store key names ──────────────────────────────────────────────────
//
// Every key of the auth store: the "onekey_auth" EncryptedSharedPreferences
// that EncryptedAuthPrefsModule provides as @Named("auth"). Each name is
// defined here once, and AuthStoreGuard's type table lists every one of
// them. The values are the names stored on disk: renaming one orphans the
// data that existing installs saved under it.

// ── Setup, Keystore-wrapped vault key, password check and PIN ─────────────
//
// These names must match the legacy DataStore names: AuthRepositoryImpl's
// one-time migration builds its DataStore keys from them.

internal const val SP_SETUP_COMPLETE    = "setup_complete"
// Written by older versions, which made the vault key with PBKDF2 from the master
// password. Nothing reads it; it is only named so dropUnusedVaultSalt can delete it.
internal const val SP_SALT              = "vault_salt"
internal const val SP_WRAPPED_KEY_CT    = "wrapped_key_ct"
internal const val SP_WRAPPED_KEY_IV    = "wrapped_key_iv"
internal const val SP_PASSWORD_VERIFIER = "password_verifier"
internal const val SP_KDF_VERSION       = "kdf_version"
internal const val SP_PIN_HASH          = "pin_hash"
internal const val SP_PIN_SALT          = "pin_salt"
internal const val SP_PIN_KDF_VERSION   = "pin_kdf_version"
internal const val SP_KEYSTORE_UPGRADED = "ks_upgraded"
internal const val SP_WRAPPED_KEY_CT_V2 = "wrapped_key_ct_v2"
internal const val SP_WRAPPED_KEY_IV_V2 = "wrapped_key_iv_v2"

// ── Password copy of the vault key ────────────────────────────────────────
//
// The vault key sealed with a key that comes from the master password (and the
// Secret Key while it is on), in the format that VaultKeyCopies writes and
// reads. Unlike the two wrapped pairs above, it is not sealed with a Keystore
// key of its own; like every value here, the auth store's encryption covers it.

internal const val SP_VK_PW_COPY        = "vk_pw_copy"
// The boot stamp (BootStamp) of the save that first stored the password copy, or last
// sealed it again from another copy than itself.
internal const val SP_VK_PW_SINCE       = "vk_pw_since"

// ── Custom KDF parameters ─────────────────────────────────────────────────
//
// The (m in MiB, t) pair of the Custom preset (KDF_V3_CUSTOM), which the
// version int in SP_KDF_VERSION does not encode.

internal const val SP_KDF_CUSTOM_M      = "kdf_custom_m"
internal const val SP_KDF_CUSTOM_T      = "kdf_custom_t"

// ── Pending (staging) keys ────────────────────────────────────────────────
//
// Phase 1 writes the proposed new verifier + new KDF identity, and the
// password copy of the vault key sealed again for them, into these
// pending keys. Phase 2 atomically copies them into the active keys and
// removes the pending ones in a single SharedPreferences.commit().
//
// On any failure (Phase 1 throws, app dies between Phase 1 and Phase 2, etc.)
// the active keys are still pointing at the OLD config; the pending keys are
// dormant data the recovery path (`resumeIfPending`) discards on next launch.
//
// `_started_at` is a debug breadcrumb only. The crash window is sub-second in
// practice (Phase 2 is one synchronous SharedPreferences write), but the
// timestamp lets logcat tell us "this pending state has been hanging around
// for 6 hours" if a real user lands in that state.
//
// `_digest` is an integrity sanity-check on the staged verifier blob. The
// verifier ciphertext is already GCM-authenticated under the new verifier key,
// so corrupting it would just cause Phase 2 to fail verification. The digest
// is belt-and-braces: if a non-atomic disk failure clipped the staged blob
// across an EncryptedSharedPreferences boundary (the underlying file is one
// XML doc; we don't expect a half-written value to survive Android's atomic
// rename, but defence in depth costs little). The change itself checks the
// digest: before its Phase 2 commit it reads the staged blob and the digest
// back, and rolls back when either is not what it wrote. Recovery does not
// check the digest: it rolls back by removing every pending key.

internal const val SP_KDF_PENDING_VERSION    = "kdf_pending_version"
internal const val SP_KDF_PENDING_CUSTOM_M   = "kdf_pending_custom_m"
internal const val SP_KDF_PENDING_CUSTOM_T   = "kdf_pending_custom_t"
internal const val SP_KDF_PENDING_VERIFIER   = "kdf_pending_verifier"
internal const val SP_KDF_PENDING_STARTED_AT = "kdf_pending_started_at"
internal const val SP_KDF_PENDING_DIGEST     = "kdf_pending_digest"
internal const val SP_KDF_PENDING_VK_PW_COPY = "kdf_pending_vk_pw_copy"

// ── Secret Key transition (staging) keys ───────────────────────────────────
//
// The Secret Key (SK) transitions (Enable / Disable / Rotate) reuse the same
// two-phase commit pattern as KDF preset migration but with a disjoint set of
// pending keys. Sharing keys would let a concurrent KDF migration and SK
// transition stomp on each other's staging state - the auth lock
// (AuthStoreGuard.mutex) serialises them, but the SP entries are also
// independent so neither change can overwrite what the other staged. Recovery
// rolls both back together: it removes every pending key of both sets, the
// ones listed in `PENDING_AUTH_KEYS`, in one save.
//
// `_transition_type` is an Int code (0=Enable, 1=Disable, 2=Rotate). Only
// the recovery path (`resumePendingInternal`) uses it, to log which
// transition was interrupted. The Phase 2 commit does not: it goes by the
// transition it was asked to run. Persisted as Int rather than a string so a
// non-malicious bit flip cannot map to an unintended transition (the only
// valid values are 0, 1, 2).

internal const val SP_SK_PENDING_VERIFIER        = "sk_pending_verifier"
internal const val SP_SK_PENDING_DIGEST          = "sk_pending_digest"
internal const val SP_SK_PENDING_STARTED_AT      = "sk_pending_started_at"
internal const val SP_SK_PENDING_TRANSITION_TYPE = "sk_pending_transition_type"
internal const val SP_SK_PENDING_ENABLED         = "sk_pending_enabled"
internal const val SP_SK_PENDING_VK_PW_COPY      = "sk_pending_vk_pw_copy"

// ── Secret Key wrap state (SecretKeyKeystoreWrapper) ──────────────────────

/**
 * SharedPreferences key for the currently-active wrapped Secret Key blob.
 * Stored as a base64 string of `IV (12 bytes) || ciphertext (16 bytes) ||
 * GCM auth tag (16 bytes)`. Lives in the existing `onekey_auth`
 * EncryptedSharedPreferences namespace, so the underlying bytes on disk
 * are encrypted-at-rest by the Jetpack security library before they ever
 * reach the filesystem.
 */
internal const val SP_SECRET_KEY_WRAPPED = "secret_key_wrapped"

/**
 * SharedPreferences key for the pending wrapped Secret Key blob written
 * during Phase 1 of a Secret Key transition (enable / disable / rotate).
 * Phase 2 copies the pending blob into [SP_SECRET_KEY_WRAPPED] in the same
 * synchronous `edit().commit()` that swaps the verifier, so a crash
 * between the two phases leaves the active SK pointing at the OLD value.
 */
internal const val SP_SK_PENDING_WRAPPED = "sk_pending_wrapped"

/**
 * SharedPreferences boolean key marking whether the Secret Key feature is
 * currently active on this device. `true` means [SP_SECRET_KEY_WRAPPED] is
 * populated and the unlock path mixes the unwrapped SK into the Argon2id
 * input; `false` means the device is running the MP-only verifier and the
 * SK Keystore alias should be absent.
 *
 * Lives in the existing `onekey_auth` EncryptedSharedPreferences namespace
 * so the flag, the wrapped SK blob, the verifier, and the wrapped vault
 * key are all in the same atomic-on-disk file. Phase 2 of an SK transition
 * flips this in the same `edit().commit()` that swaps the verifier and the
 * SK blob, so observers never see a half-state.
 */
internal const val SP_SECRET_KEY_ENABLED = "secret_key_enabled"

/**
 * SharedPreferences int key for the generation number of the alias under
 * which [SP_SECRET_KEY_WRAPPED] is encrypted. 0 means "no SK installed";
 * `>=1` means the active alias is
 * `"${KEYSTORE_ALIAS_SECRET_KEY_PREFIX}${value}"`. Phase 2 of a Secret
 * Key transition copies [SP_SK_PENDING_ALIAS_VERSION] into this key in
 * the same `edit().commit()` that swaps the wrapped blob, so observers
 * never see a blob/version mismatch.
 *
 * The counter is monotonically increasing across the lifetime of the
 * install. Disable resets it to 0 (deleting the active alias as part of
 * the post-commit GC); a subsequent Enable starts at 1 again. Rotate
 * goes N -> N+1.
 */
internal const val SP_SK_ACTIVE_ALIAS_VERSION = "sk_active_alias_version"

/**
 * SharedPreferences int key for the generation number of the alias that
 * Phase 1 of an in-flight SK transition just minted. 0 means "no
 * transition pending". Written by [SecretKeyKeystoreWrapper.persistPending]
 * alongside the new wrapped blob; copied into [SP_SK_ACTIVE_ALIAS_VERSION]
 * by Phase 2; cleared by [SecretKeyKeystoreWrapper.clearPending] (rollback),
 * by recovery ([KdfMigrator.resumeIfPending]), or by the Phase 2 commit
 * (success).
 */
internal const val SP_SK_PENDING_ALIAS_VERSION = "sk_pending_alias_version"

// ── Secret Key settings (Settings > Secret Key) ───────────────────────────

/**
 * SharedPreferences boolean key set when the user explicitly opts out of
 * Secret Key (via the Settings disable path or the onboarding skip dialog).
 * Drives the "you opted out" surface of the Settings > Secret Key screen;
 * cleared on every successful Enable.
 */
internal const val SP_SK_OPTED_OUT = "sk_opted_out"

/**
 * SharedPreferences key for the wall-clock timestamp (ms epoch) at which
 * the SK in use took effect. The sign-up with an SK and Settings' Enable
 * and Rotate store it; a restore with an SK, Disable and "Delete vault"
 * remove it. Lets the Secret Key screen render "Generated <date>" so a
 * user knows roughly when this SK was minted, and the screen counts an
 * Emergency Kit saved at or after it as holding this SK
 * (isEmergencyKitUpToDate, which also covers a vault without it).
 *
 * The timestamp is wall-clock, not monotonic. A device-time backjump would
 * surface as a "Generated in the future" subtitle, and a kit saved before
 * the clock passes this time again does not count as holding this SK. The
 * SK itself is unaffected by clock skew.
 */
internal const val SP_SK_GENERATED_AT = "sk_generated_at"

/**
 * SharedPreferences key for the wall-clock timestamp of the most recent
 * successful Emergency Kit save on this device (PDF written to a
 * user-chosen URI). Enable, Rotate, Disable, both set-ups with an SK and
 * "Delete vault" remove it. The Secret Key screen decides from it, from
 * [SP_SK_GENERATED_AT] and from [SP_SK_ACTIVE_ALIAS_VERSION] whether the
 * kit saved last holds the SK in use (isEmergencyKitUpToDate).
 */
internal const val SP_SK_LAST_KIT_DOWNLOAD_AT = "sk_last_kit_download_at"
