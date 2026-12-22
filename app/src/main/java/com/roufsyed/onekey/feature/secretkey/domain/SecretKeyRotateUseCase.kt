package com.roufsyed.onekey.feature.secretkey.domain

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.SecretKeyKeystoreWrapper
import com.roufsyed.onekey.core.security.SecretKeyTransition
import com.roufsyed.onekey.core.security.VaultKeyHolder
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import javax.inject.Inject

/**
 * Replaces the active Secret Key with a fresh 128-bit value. Mirrors
 * [SecretKeyEnableUseCase] but uses the Rotate transition so the migrator
 * validates that an SK is already active. The wrapper's `wrap()` deletes the
 * prior Keystore alias before creating the new one, satisfying the
 * "drop old SK on rotate" property locked by the design.
 *
 * Existing backup files written before the rotate continue to require the
 * OLD SK; this use case does NOT mutate any export artefacts. The Settings
 * banner that nags the user to export a fresh kit after rotate is owned by
 * [com.roufsyed.onekey.feature.settings.presentation.viewmodel.SecretKeySettingsViewModel].
 *
 * # Memory hygiene
 *
 * Identical contract to [SecretKeyEnableUseCase]:
 *  - Caller's [masterPassword] zeroed in finally.
 *  - Local SK working copy zeroed in finally.
 *  - While the vault is open, the holder receives an independent defensive
 *    copy of the new SK ([holdNewSecretKeyWhileUnlocked]).
 *  - Returned ByteArray is a separate defensive copy the caller owns and
 *    MUST zero after rendering the kit.
 *
 * The OLD SK in the holder is zeroed in place either way: by
 * [SecretKeyHolder.setBytes] as the new SK takes its place, or, when a lock
 * came first, by that lock's [SecretKeyHolder.clear]. So a successful rotate
 * leaves no copy of the previous SK in the holder.
 */
class SecretKeyRotateUseCase @Inject constructor(
    private val migrator: KdfMigrator,
    private val holder: SecretKeyHolder,
    private val wrapper: SecretKeyKeystoreWrapper,
    private val vaultKeyHolder: VaultKeyHolder,
) {

    /**
     * Generates a fresh SK, runs the Rotate transition, and on success
     * installs the new SK into the holder while the vault is open. Returns
     * a defensive copy of the fresh SK so the caller can render a new
     * Emergency Kit.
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
     * @return [AppResult.Success] carrying the fresh 16-byte ByteArray that
     *         the caller MUST zero after rendering the kit. On failure the
     *         active SK is untouched and the prior Keystore alias remains
     *         intact (the wrapper's deletion only happens inside `wrap()`
     *         which the migrator only calls after the precondition check
     *         passes).
     */
    suspend operator fun invoke(masterPassword: CharArray): AppResult<ByteArray> {
        val skRaw = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH).also {
            SecureRandom().nextBytes(it)
        }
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
                    transition = SecretKeyTransition.Rotate(newSk = skRaw),
                )
            }
            when (migrateResult) {
                is AppResult.Success -> {
                    // While the vault is open, setBytes zeroes the old SK
                    // held in the holder as the new one takes its place.
                    // Copies made earlier outside the holder, such as a
                    // reader's own copy while its block runs, are not
                    // reached by this. After a lock the holder stays empty.
                    holdNewSecretKeyWhileUnlocked(holder, vaultKeyHolder, skRaw)
                    AppResult.Success(skRaw.copyOf())
                }
                is AppResult.Error -> {
                    // The migrator's rollback path covers this on the
                    // happy-failure side, but a future migrator change
                    // that throws before reaching rollbackSk would
                    // leave a freshly-minted pending alias orphaned.
                    // Sweep removes every 1key_secret_key_v* alias
                    // except the one still pointed at by the active
                    // version - rotation failure keeps that intact.
                    runCatching {
                        wrapper.sweepOrphanAliases(keepVersions = setOf(wrapper.activeVersion()))
                    }
                    migrateResult
                }
            }
        } finally {
            skRaw.fill(0)
            masterPassword.fill(' ')
        }
    }
}
