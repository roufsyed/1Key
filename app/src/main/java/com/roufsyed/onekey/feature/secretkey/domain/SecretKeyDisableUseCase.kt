package com.roufsyed.onekey.feature.secretkey.domain

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.SecretKeyTransition
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Disables the Secret Key feature on this device: re-derives the verifier
 * under MP alone, drops the active wrapped SK blob, clears the
 * SP_SECRET_KEY_ENABLED flag, and removes the SK Keystore alias.
 *
 * The migrator's [KdfMigrator.runSecretKeyTransition] handles the two-phase
 * commit and the Keystore alias delete on the success path. On failure the
 * migrator's rollback path clears the staging keys; the active SK material
 * is untouched.
 *
 * # Memory hygiene
 *
 * The caller's [masterPassword] CharArray is zeroed in finally. The
 * in-memory holder is cleared on the success path: the old SK no longer
 * matches the active verifier, so nothing may use it. With Secret Key off,
 * the encrypted export locks its backup with the master password alone and
 * does not read the holder, and the Secret Key screen no longer offers the
 * Emergency Kit, whose reads of the holder would now find no SK.
 *
 * [SecretKeyHolder.clear] zeroes the pre-disable SK held in the holder in
 * place; after a lock that came first, the lock's own clear has done that
 * already. The migrator's guarded Phase 2 save removes the wrapped blob from
 * the auth store, and the old Keystore alias is then deleted best effort: a
 * delete that fails, or that the guard skips after a failed save, leaves the
 * alias for a later orphan sweep. Copies made earlier outside the holder,
 * such as a reader's own copy while its block runs, are not reached by any
 * of this.
 *
 * # Wrong-password handling
 *
 * Identical to [SecretKeyEnableUseCase]: the migrator surfaces wrong-password
 * as [AppResult.Error]. The VM owns the lockout counter via
 * [com.roufsyed.onekey.core.security.AuthAttemptsStore]; this use case is a thin
 * orchestrator.
 */
class SecretKeyDisableUseCase @Inject constructor(
    private val migrator: KdfMigrator,
    private val holder: SecretKeyHolder,
) {

    /**
     * Runs the Disable transition. On success the in-memory holder is
     * cleared so subsequent SK reads fail fast.
     *
     * A caller cancelled before the change starts stops it with nothing
     * changed. Once started, the change runs to its end even when the caller
     * is cancelled meanwhile, as when a lock closes the Secret Key screen,
     * and its result still reaches the caller: the migrator's final save
     * commits all the same, so the steps that follow a success, here and in
     * the caller, must not be lost.
     *
     * @param masterPassword caller-owned CharArray. Zeroed in finally
     *                       regardless of success or failure.
     */
    suspend operator fun invoke(masterPassword: CharArray): AppResult<Unit> {
        return try {
            // A caller cancelled before the change starts stops it here.
            currentCoroutineContext().ensureActive()
            // As in SecretKeyEnableUseCase: from here the change runs to its
            // end whatever happens to the caller. NonCancellable keeps a
            // cancellation of the caller from stopping it while it waits for
            // the migrator's thread and the auth lock, and from throwing its
            // result away on the way back. Nothing below suspends.
            val migrateResult = withContext(NonCancellable) {
                migrator.runSecretKeyTransition(
                    masterPassword = masterPassword,
                    transition = SecretKeyTransition.Disable,
                )
            }
            when (migrateResult) {
                is AppResult.Success -> {
                    // Drop the in-memory SK alongside the on-disk wipe so a
                    // subsequent `holder.withBytes` cannot accidentally
                    // hand out the SK that no longer matches the active
                    // verifier. The migrator handles the on-disk wipe and
                    // the Keystore alias delete; this clear() is the
                    // memory-side companion.
                    holder.clear()
                    AppResult.Success(Unit)
                }
                is AppResult.Error -> migrateResult
            }
        } finally {
            masterPassword.fill(' ')
        }
    }
}
