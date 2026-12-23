package com.roufsyed.onekey.core.security

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thrown by [VaultKeyHolder.requireKey] when the in-memory key has been cleared
 * (auto-lock fired, manual lock, vault reset). Callers that race against the
 * lock - e.g. a save() coroutine that started while unlocked but completes
 * after - pattern-match this type instead of the [Throwable.message] string so
 * a future copy edit doesn't silently break the routing.
 */
class VaultLockedException : IllegalStateException("Vault is locked")

/**
 * Synchronous callback into a snapshot/cache that holds decrypted bytes
 * derived from the vault key. [VaultKeyHolder.lock] invokes [onLockBeforeKeyZero]
 * **before** flipping the unlocked flag and **before** zeroing key material,
 * giving the snapshot a deterministic, dispatcher-independent moment to drop
 * its plaintext list reference.
 *
 * Implementation requirements:
 *  - MUST run synchronously on the lock() caller's thread. No suspending
 *    calls. No blocking I/O. No coroutine launches that the caller might
 *    expect to complete before lock() returns.
 *  - MUST be idempotent - `lock()` may be called multiple times (e.g.
 *    `ResetVaultUseCase` then auto-lock), and the hook fires every time.
 *  - SHOULD complete in microseconds - assigning a `MutableStateFlow.value`,
 *    cancelling a `Job`, nulling a reference. Anything heavier defeats the
 *    purpose of the synchronous contract.
 */
fun interface VaultLockHook {
    fun onLockBeforeKeyZero()
}

/** How a key compares with the key that [VaultKeyHolder] holds: see [VaultKeyHolder.compareWithHeldKey]. */
enum class HeldKeyComparison {
    /** No key is held: the vault is locked. */
    NO_KEY_HELD,

    /** The key has the same bytes as the key held. */
    SAME,

    /** The key has other bytes than the key held, or the bytes of one of the two cannot be read. */
    DIFFERENT,
}

/**
 * Holds the in-memory vault key after unlock. Never persisted to disk.
 *
 * On lock, we zero our explicit copy of the raw key bytes as a best-effort
 * mitigation against cold-memory attacks. The JVM cannot guarantee that the
 * [SecretKeySpec]'s internal array is zeroed before GC (Android's
 * [SecretKeySpec.destroy] is a no-op), so this explicit copy is the only key
 * material we can reliably clear.
 */
@Singleton
class VaultKeyHolder @Inject constructor() {

    /**
     * The key held: put in by [setKey], dropped by [lock]. `@Volatile`: [lock] runs on
     * whichever thread calls it, without the auth repository's lock, and an unlock on another
     * thread decides by [compareWithHeldKey] whether the vault is open, so it must see a key
     * that a lock has dropped as gone.
     */
    @Volatile private var _key: SecretKey? = null
    private var _keyBytes: ByteArray? = null
    private val _isUnlocked = MutableStateFlow(false)
    val isUnlocked: StateFlow<Boolean> = _isUnlocked.asStateFlow()

    /**
     * Optional synchronous hook invoked at the very top of [lock] - before
     * the `isUnlocked` flag flip and before key bytes are zeroed. Installed
     * by [com.roufsyed.onekey.core.data.snapshot.VaultSnapshotStore] during its DI
     * construction so the snapshot's plaintext list reference is dropped
     * on the lock() caller's thread, NOT asynchronously when the
     * `isUnlocked` StateFlow propagates to a downstream Default-thread
     * collector. See `VaultSnapshotStore`'s lock-clear semantics doc.
     *
     * `@Volatile` for write-visibility across the Hilt construction thread
     * and the eventual `lock()` caller thread (typically Main.immediate
     * via `AutoLockManager` / `AuthRepositoryImpl.lock`).
     *
     * `internal` so only the `:app` module can install it - discourages
     * accidental wide-scope hooks. Nullability is intentional: hook is
     * absent on cold-start before the snapshot store is wired, and lock()
     * must remain safe to call in that window.
     */
    @Volatile internal var snapshotHook: VaultLockHook? = null

    /**
     * Optional synchronous hook fired right after [snapshotHook] in [lock] - still
     * before the `isUnlocked` flag flip and before key bytes are zeroed. Installed
     * by the SyncEngine during its DI construction so that lock() cancels the sync
     * coroutine the engine has on record, which is not always the sync in flight
     * (see SyncEngine). The hook only cancels the sync coroutine's Job: it sets
     * no sync state and zeroes nothing itself. The coroutine's own cleanup zeroes
     * the per-sync derived backup key once the cancellation reaches it. Same
     * contract as [snapshotHook] - see [VaultLockHook].
     *
     * Two named hook slots beat a multi-listener registry because the lock path
     * is security-critical: `grep` finds every hook in a 5-second audit, no
     * hidden ordering, no registration-order surprises.
     */
    @Volatile internal var syncHook: VaultLockHook? = null

    fun setKey(key: SecretKey) {
        // Zero any previously held copy before overwriting.
        _keyBytes?.fill(0)

        // SecretKeySpec.encoded() returns a defensive copy; we hold our own copy
        // so we can zero it on lock. We zero encoded()'s return value immediately
        // after copying since we only need _keyBytes going forward.
        val encoded = (key as? SecretKeySpec)?.encoded
        if (encoded != null) {
            _keyBytes = encoded.copyOf()
            encoded.fill(0)
        }

        _key = key
        _isUnlocked.value = true
    }

    fun requireKey(): SecretKey = _key ?: throw VaultLockedException()

    /**
     * Compares [key] with the key held now, without handing out the bytes of either: the
     * result says only whether a key is held and, if so, whether [key] has the same bytes.
     * An unlock that runs while the vault is open uses it to keep the key that is open.
     *
     * The bytes are compared by [constantTimeEquals], in a time that depends on their
     * lengths only, so the time a comparison takes does not tell how many of the first
     * bytes match. Each key's bytes are read through a copy of its own, and this zeroes both
     * copies before it returns or throws. Only a [SecretKeySpec] is read: it hands out a copy
     * of its bytes, which [setKey] relies on too. A key of another kind, held or given, counts
     * as [HeldKeyComparison.DIFFERENT], because it cannot be shown to be the key held.
     *
     * The held key is read once. In the app, the auth repository makes every [setKey] call
     * under its auth lock, and calls this under that lock too, so no key can be put in
     * meanwhile. Only a [lock] on another thread can take the key away. The key is volatile,
     * so when this reads it after such a lock dropped it, it reports
     * [HeldKeyComparison.NO_KEY_HELD]; otherwise it compares the key it read, whose own bytes
     * [lock] does not zero (it zeroes only this holder's copy of them).
     */
    fun compareWithHeldKey(key: SecretKey): HeldKeyComparison {
        val held = _key ?: return HeldKeyComparison.NO_KEY_HELD
        var heldBytes: ByteArray? = null
        var keyBytes: ByteArray? = null
        try {
            heldBytes = (held as? SecretKeySpec)?.encoded
            keyBytes = (key as? SecretKeySpec)?.encoded
            return if (heldBytes != null && keyBytes != null && constantTimeEquals(heldBytes, keyBytes)) {
                HeldKeyComparison.SAME
            } else {
                HeldKeyComparison.DIFFERENT
            }
        } finally {
            heldBytes?.fill(0)
            keyBytes?.fill(0)
        }
    }

    fun lock() {
        // STEP 1 - Synchronous snapshot hook on the lock() caller's thread.
        // Runs BEFORE the flag flip and BEFORE key bytes are zeroed. Used by
        // VaultSnapshotStore to drop its plaintext list reference and cancel
        // its upstream decryption job dispatcher-independently. See the
        // [VaultLockHook] KDoc - hook implementations MUST NOT suspend or
        // block; this happens on Main.immediate in the typical path.
        snapshotHook?.onLockBeforeKeyZero()

        // STEP 1b - Synchronous sync hook. Fires immediately after the snapshot
        // hook and only cancels the sync coroutine that the SyncEngine holds in
        // currentJob. That coroutine stops no later than its next check for
        // cancellation (the key derivation, the file writes and the rename make
        // none) and zeroes its per-sync derived backup key in its own cleanup,
        // which can be after the vault key is gone. Order between the two hooks
        // is irrelevant (they touch independent state), but pinning sync second
        // matches the doc ordering and makes lock() trivially auditable.
        syncHook?.onLockBeforeKeyZero()

        // STEP 2 - Flip the unlocked flag. Subscribers gated on isUnlocked
        // (the credential observers in CredentialRepositoryImpl) get the
        // false signal asynchronously on their own dispatcher and switch to
        // emptyList(). The snapshot store does NOT rely on this StateFlow
        // emission for its lock semantics - that's what STEP 1 is for.
        _isUnlocked.value = false

        // STEP 3 - Zero key bytes. Any in-flight decryption loop on a worker
        // thread that captured a SecretKey reference before STEP 2 still
        // holds a usable reference (defensive copy via SecretKeySpec); it
        // either completes its current row safely or hits the next
        // keyHolder.isUnlocked.value check inside the decrypt loop and
        // bails via VaultLockedException.
        _keyBytes?.fill(0)
        _keyBytes = null
        _key = null
    }

    fun isUnlocked(): Boolean = _key != null
}

/**
 * Whether [a] and [b] hold the same bytes, in a time that depends on their lengths only. The
 * loop runs over every index of the longer array and never ends early: it collects each
 * difference into one value, which is read only once the loop is done. A local loop rather
 * than MessageDigest.isEqual: Android's sources of isEqual for API 30 to 35 never stop at the
 * first byte that differs, but those for API 26 to 29, which 1Key runs on too, were not
 * checked. VaultKeyCopies.sameKey uses it too.
 */
internal fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
    var difference = a.size xor b.size
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = if (i < a.size) a[i].toInt() else 0
        val y = if (i < b.size) b[i].toInt() else 0
        difference = difference or (x xor y)
    }
    return difference == 0
}
