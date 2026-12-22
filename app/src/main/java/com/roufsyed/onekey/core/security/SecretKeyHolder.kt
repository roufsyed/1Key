package com.roufsyed.onekey.core.security

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Holds the in-memory 16-byte Secret Key (SK) plaintext while the vault is
 * unlocked. The SK is mixed into the Argon2id KDF input alongside the master
 * password (`K = Argon2id(MP || SK, salt, params)`) and is required to derive
 * the verifier and to encrypt/decrypt V5 backup envelopes that carry the
 * `requires_secret_key` FLAGS bit.
 *
 * Lifecycle:
 *  - [setBytes] puts an SK in. The auth repository calls it when it sets up
 *    a vault with a new SK or with the SK that a restored backup needs
 *    (`setupMasterPasswordWithSecretKey`, `setupWithSecretKeyFromBackup`),
 *    and when an unlock reads the SK from its Keystore-wrapped blob: the
 *    master-password unlock (`unlockWithPassword`) and, best effort, the PIN
 *    and biometric unlocks (`loadSecretKeyIntoHolderIfEnabled`).
 *    `SecretKeyEnableUseCase` and `SecretKeyRotateUseCase` call it with the
 *    new SK once Secret Key is turned on or rotated, while the vault is
 *    open. The holder keeps a defensive copy.
 *  - While the vault is unlocked, the app reads the SK through
 *    [withBytesOrNull], which returns null when no SK is held; [withBytes]
 *    throws instead. The lambda receives the raw 16 bytes; the holder makes
 *    a fresh defensive copy for each call so different call sites cannot
 *    interfere with each other's lambda state.
 *  - [clear] zeroes the held bytes and drops the reference. Wired in at the
 *    same time as [VaultKeyHolder.lock], so each lock zeroes and drops the
 *    SK held then, mirroring how the vault key bytes are wiped. Turning
 *    Secret Key off clears it too, without locking the vault. A block that
 *    is still running keeps its own copy until it returns (see Threading).
 *
 * The SK is never persisted by this class - persistence (Keystore-wrapped
 * blob in EncryptedSharedPreferences) is owned by
 * [SecretKeyKeystoreWrapper]. Separating in-memory and on-disk concerns
 * matches the project's "two named hook slots beat a multi-listener
 * registry" auditability stance: a grep for `withBytes`, which matches
 * `withBytesOrNull` too, finds every SK reader in seconds, no hidden
 * indirection.
 *
 * Memory hygiene contract:
 *  - The block passed to [withBytes] or [withBytesOrNull] MUST NOT escape
 *    the parameter reference. The array is overwritten with zeros once the
 *    block returns or throws, before the call returns. Any retained
 *    reference becomes a zero-filled array. The app's readers pass the bytes
 *    to `BackupEncryption.encrypt` (the encrypted export), which hands them
 *    to [CryptoManager.deriveKeyFromPasswordWithSecretKeyArgon2id], or to
 *    `bytesToCanonicalSk` (the Emergency Kit preview and PDF); none of them
 *    retains the reference.
 *  - [setBytes] copies its argument; the caller may safely zero its own
 *    array immediately after the call returns.
 *  - [clear] zeroes the holder's copy in place. The JVM may have made other
 *    copies during GC compaction, but the explicit zero is the only
 *    cleanup we can reliably do from Kotlin.
 *
 * Threading: a reader's read-and-copy and a writer's swap-and-zero
 * ([setBytes], [clear]) take turns under one private monitor, [monitor]. A
 * reader therefore copies the whole SK that was held when it read, or finds
 * none; it never copies an SK that a writer is zeroing or replacing. Only
 * that read-and-copy runs under the monitor: the block runs after it, on the
 * reader's own copy. So a writer waits only while a reader copies 16 bytes,
 * [isPresent] checks for an SK or another writer swaps, never for a reader's
 * block (an Argon2id derivation, a PDF render). That matters for [clear],
 * which the auth repository's lock() calls, on the main thread when an
 * auto-lock timer fires. A block that is still running when [clear] or
 * [setBytes] zeroes the held SK keeps its own copy, whole, until it returns.
 * Under the monitor the app's code waits for nothing and takes no other lock,
 * so it cannot deadlock. The monitor also makes each write visible to every
 * later reader, whichever thread it runs on.
 *
 * The internal constructor lets a test pause a reader under the monitor,
 * between its read of the held SK and its copy ([betweenReadAndCopy]); Hilt
 * uses the other one, which passes a no-op.
 */
@Singleton
class SecretKeyHolder internal constructor(
    private val betweenReadAndCopy: () -> Unit,
) {

    @Inject constructor() : this(betweenReadAndCopy = {})

    /**
     * The monitor under which readers copy the held SK, [isPresent] checks for
     * one, and writers swap and zero it.
     */
    private val monitor = Any()

    /**
     * Defensive copy of the raw 16 SK bytes, or `null` when no SK has been
     * loaded into the holder (cold-start, or after [clear]). Read and written
     * only under [monitor].
     */
    private var skBytes: ByteArray? = null

    /**
     * Installs [sk] as the in-memory Secret Key. Copies the input - the
     * caller may safely [ByteArray.fill] its own array after this returns.
     *
     * If a prior SK was held, its bytes are zeroed in place as the new copy
     * takes over. This matters during a rotate operation: the old SK should
     * not linger in heap after the new one is staged. A reader that read the
     * prior SK has finished copying it by then (see Threading in the class
     * KDoc).
     *
     * @throws IllegalArgumentException if [sk] is not exactly 16 bytes. The
     *   128-bit length is fundamental to the 2SKD design (matches
     *   1Password's published SK size and the KDF input shape locked in
     *   the design doc); silently accepting other sizes would let a
     *   future bug propagate the wrong byte count into Argon2id.
     */
    fun setBytes(sk: ByteArray) {
        require(sk.size == SECRET_KEY_RAW_LENGTH) {
            "Secret Key must be $SECRET_KEY_RAW_LENGTH bytes, was ${sk.size}"
        }
        val copy = sk.copyOf()
        synchronized(monitor) {
            val previous = skBytes
            skBytes = copy
            previous?.fill(0)
        }
    }

    /**
     * Runs [block] with a fresh defensive copy of the SK bytes. The copy is
     * zeroed in `finally` before this method returns, regardless of whether
     * the block completed normally or threw. The copy is made in turn with
     * [setBytes] and [clear], so it is the whole SK that was held; [block]
     * runs after that, outside the holder's monitor.
     *
     * The generic return type `<R>` lets callers thread arbitrary results
     * out of the lambda without smuggling the bytes themselves out. The app
     * reads through [withBytesOrNull], whose call sites show the common
     * shapes:
     *  - `holder.withBytesOrNull { sk -> formatCanonicalSkForPrint(bytesToCanonicalSk(sk)) }`
     *    returns a String (the Emergency Kit preview).
     *  - `secretKeyHolder.withBytesOrNull { sk -> BackupEncryption.encrypt(..., secretKey = sk, ...) }`
     *    returns the encrypted backup, made with a key derived from the SK;
     *    the SK bytes themselves are zeroed before that result is observed.
     *
     * @throws IllegalStateException if no SK is held: the vault is locked,
     *   Secret Key is off, or an unlock could not load it. Callers that may
     *   legitimately have no SK available should use [withBytesOrNull]
     *   instead.
     */
    fun <R> withBytes(block: (ByteArray) -> R): R {
        val copy = copyOfHeld() ?: throw IllegalStateException("Secret Key is not loaded")
        return runThenZero(copy, block)
    }

    /**
     * Runs [block] as [withBytes] does, or returns null without running it
     * when no SK is held. One read of the held reference both decides
     * whether [block] runs and supplies the array that [block] gets a copy
     * of, so the check and the use cannot disagree: a [clear] before that
     * read makes this return null, and a [clear] after it waits until the
     * copy is made, so it can neither make this throw nor zero the SK while it
     * is being copied.
     * Checking [isPresent] and then calling [withBytes] gives no such
     * guarantee: a [clear] in between makes [withBytes] throw.
     *
     * [R] is non-null, so a null result always means that no SK was held.
     */
    fun <R : Any> withBytesOrNull(block: (ByteArray) -> R): R? {
        val copy = copyOfHeld() ?: return null
        return runThenZero(copy, block)
    }

    /**
     * Returns `true` when an SK has been installed via [setBytes] and is
     * still held (not [clear]ed). A [clear] can follow at any moment, so a
     * caller that goes on to use the SK should call [withBytesOrNull] rather
     * than this and then [withBytes].
     */
    fun isPresent(): Boolean = synchronized(monitor) { skBytes != null }

    /**
     * Zeroes the held SK bytes in place and drops the reference. Idempotent
     * - safe to call multiple times. After [clear], [isPresent] returns
     * `false`, [withBytes] throws and [withBytesOrNull] returns null.
     *
     * The auth repository calls it right before [VaultKeyHolder.lock] in
     * `lock()`, `resetVault()` and `clearAll()`. `SecretKeyDisableUseCase`
     * calls it once Secret Key is turned off, without locking the vault: the
     * old SK no longer matches the active verifier, so nothing may use it.
     * An enable or a rotate calls it when the vault was locked while it put
     * the new SK in (`holdNewSecretKeyWhileUnlocked`), and an unlock that
     * found the vault open already calls it when the vault was locked while
     * it put the SK it read in (the auth repository's `putInSecretKeyHolder`).
     * Those callers decide when; this class only owns the zero-and-drop
     * behaviour itself.
     *
     * It waits while a reader copies the held SK, never for a reader's
     * block, so a lock stays quick while an export or a kit render runs.
     */
    fun clear() {
        synchronized(monitor) {
            val previous = skBytes
            skBytes = null
            previous?.fill(0)
        }
    }

    /**
     * Reads the held SK and copies it, both under [monitor], so the copy is
     * the whole SK: a [setBytes] or [clear] that comes meanwhile waits until
     * the copy is made. Returns null when no SK is held.
     */
    private fun copyOfHeld(): ByteArray? = synchronized(monitor) {
        skBytes?.let { held ->
            betweenReadAndCopy()
            held.copyOf()
        }
    }

    /**
     * Runs [block] with [copy] and zeroes [copy] in `finally`, whether
     * [block] returns or throws. Inline, so no call runs, and none can
     * fail, between the caller getting [copy] and this `try`.
     */
    private inline fun <R> runThenZero(copy: ByteArray, block: (ByteArray) -> R): R =
        try {
            block(copy)
        } finally {
            copy.fill(0)
        }

    companion object {
        /**
         * Raw 16-byte (128-bit) length of the Secret Key plaintext. Locked
         * by the design doc and the 1Password 2SKD model this feature
         * mirrors. Public so test fixtures and the QR parser can share the
         * single definition.
         */
        const val SECRET_KEY_RAW_LENGTH: Int = 16
    }
}
