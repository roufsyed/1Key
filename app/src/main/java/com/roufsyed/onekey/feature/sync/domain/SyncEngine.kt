package com.roufsyed.onekey.feature.sync.domain

import kotlinx.coroutines.flow.StateFlow

/**
 * Coordinates the Sync-on-Master-Password-Unlock feature.
 *
 * Called from [com.roufsyed.onekey.core.data.repository.AuthRepositoryImpl] at the moment of
 * a successful master-password unlock. The contract is intentionally narrow:
 *
 *  - [maybeTriggerSync] takes the master password the user just typed (as a fresh
 *    `password.copyOf()`). The engine reads sync preferences directly from
 *    [com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository.getSyncGateDirect],
 *    and IF sync is enabled with a configured location, derives a one-shot backup
 *    encryption key via [com.roufsyed.onekey.core.security.CryptoManager.deriveBackupKey].
 *    Once [maybeTriggerSync] has returned, the engine owns the password CharArray and
 *    zeroes it in place on every path, once its sync coroutine no longer needs it (so
 *    not necessarily by the time [maybeTriggerSync] returns). When [maybeTriggerSync]
 *    throws, the engine has not taken the password and the caller zeroes it. The
 *    derived key lives only inside the engine for the duration of the sync coroutine,
 *    then is zeroed in a `finally` block.
 *
 *  - [state] is a hot [StateFlow] consumed by the top-bar chip (via AppViewModel)
 *    and the Settings -> Sync screen.
 *
 *  - [dismissChip] resets the state to [SyncState.Idle] - used by the chip's X
 *    button and the auto-dismiss timer for `Synced` and `Failed` states.
 *
 * Lock-clear safety: the engine installs a [com.roufsyed.onekey.core.security.VaultLockHook]
 * on [com.roufsyed.onekey.core.security.VaultKeyHolder.syncHook] at construction time.
 * When the vault locks while a sync is in flight, the hook fires synchronously on
 * the lock() caller's thread and cancels the sync coroutine that the engine has on
 * record. That is not always the sync in flight, and then the lock does not cancel
 * it: a new sync goes on record only just after it starts, an attempt that ends
 * without syncing (sync is off or has no folder, or a sync is already in flight)
 * still replaces the record, and a sync that finishes clears the record even when
 * the record already names a newer sync. A cancelled coroutine stops no later than
 * its next check for cancellation. The key derivation, the file writes and the rename
 * make no such check, so a lock during them lets them finish first. If the coroutine
 * stops at such a check after it has read the sync preferences, its `catch` reports
 * `SyncState.Failed(VAULT_LOCKED)` and its `finally` block zeros the derived key and
 * its salt. One exception: a lock while the sync decrypts the recycle-bin entries it
 * has read makes the decrypt of the next entry fail, so the sync reports
 * `SyncState.Failed(INTERNAL_ERROR)`, and nothing after that can throw the
 * cancellation; its `finally` block still zeros the key and the salt. If the
 * coroutine stops before its body starts or while it reads the sync preferences, no
 * state is reported: the state stays as it was. No partial `vault-backup.1key` file
 * is ever exposed - sync writes to `vault-backup.1key.part` first, then atomically
 * renames.
 */
interface SyncEngine {

    val state: StateFlow<SyncState>

    /**
     * Fire-and-forget: starts the sync coroutine and returns at once, so the unlock
     * flow returns to UI immediately. The coroutine reads the sync gate and, if sync
     * is enabled, derives the backup key and writes the backup. Consumes [password]
     * once this has returned: the engine zeroes the CharArray in place on every path
     * once the coroutine no longer needs it, including when a vault lock cancels the
     * coroutine before it starts. When this throws, it has taken neither [password]
     * nor [secretKey], and the caller zeroes both.
     *
     * **Consumes [secretKey] when non-null:** the engine zeros the byte array on
     * the same paths as [password], so the unlock path can pass a fresh
     * defensive copy of the unwrapped SK without owning the
     * cleanup. Null when Secret Key is disabled on this device, in which
     * case the engine writes a V4 envelope unchanged from the pre-SK
     * behaviour. When non-null, the engine writes a V5 envelope with
     * `FLAGS = requires_secret_key` so a new-device restore must supply
     * the Emergency Kit alongside the master password.
     */
    fun maybeTriggerSync(password: CharArray, secretKey: ByteArray? = null)

    /**
     * Resets `state` to `Idle`. Idempotent. No-op if the current state is
     * [SyncState.Syncing] (a sync in flight cannot be cancelled by the user; the
     * UI's chip does not show an X during `Syncing`).
     */
    fun dismissChip()
}
