package com.roufsyed.onekey.feature.sync.data

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.roufsyed.onekey.core.di.ApplicationScope
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.domain.usecase.ExportVaultUseCase
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import com.roufsyed.onekey.core.domain.usecase.ExportFormat
import com.roufsyed.onekey.core.security.BackupKeyMaterial
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultLockHook
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.importexport.domain.BackupEncryption
import com.roufsyed.onekey.feature.importexport.domain.VaultExporter
import com.roufsyed.onekey.feature.sync.domain.SyncCompletionNotifier
import com.roufsyed.onekey.feature.sync.domain.SyncEngine
import com.roufsyed.onekey.feature.sync.domain.SyncFailureReason
import com.roufsyed.onekey.feature.sync.domain.SyncState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Production implementation of [SyncEngine].
 *
 * Pipeline (Dispatchers.IO):
 *  1. Read [AppPreferencesRepository.getSyncGateDirect] - if disabled, exit early.
 *  2. `mutex.tryLock()` - if a sync is already in flight (autofill unlock race), log
 *     and drop this attempt. Lock acquired here is held for the whole sync.
 *  3. Derive backup key via [CryptoManager.deriveBackupKey] - this zeros the password
 *     once its Argon2id runs, but not the Secret Key.
 *  4. Transition state to [SyncState.Syncing].
 *  5. Resolve the SAF tree URI; sweep stale `.part` files (recovery for prior crashes).
 *  6. Probe URI by writing+deleting a 1-byte sentinel - confirms write access.
 *  7. Collect active + recycle-bin credentials, serialise via [VaultExporter.serializeForSync].
 *  8. Encrypt via [BackupEncryption.encryptWithKey] with the pre-derived key.
 *  9. Write to `vault-backup.1key.part`, atomic-rename to `vault-backup.1key`.
 *  10. State -> [SyncState.Synced], fire optional completion notification, persist
 *      last-success timestamp.
 *  11. `finally`: zero key+salt, release mutex, clear current job pointer.
 *
 * Once [maybeTriggerSync] has returned, the engine owns the password and the Secret
 * Key copy it was given and zeroes both on every path: a `finally` around steps 1-11
 * zeroes them whenever the coroutine body runs, and a completion handler zeroes them
 * when a cancellation (a vault lock) ends the coroutine before its body starts, which
 * then runs none of these steps.
 *
 * Vault-lock safety: the engine installs a [VaultLockHook] on [VaultKeyHolder.syncHook]
 * in its init block. On lock(), the hook fires synchronously and cancels the sync
 * coroutine held in [currentJob]; that coroutine's NonCancellable cleanup zeros the
 * derived key once the cancellation reaches it. No partial file ever lands at
 * `vault-backup.1key` because the rename is the commit point. A lock during the file
 * writes or the rename lets them finish (they make no check for cancellation); a
 * `.part` is left only when the process dies before the rename or a delete fails,
 * and a later sync's start-of-run sweep tries to delete it.
 *
 * Concurrent attempts: a second attempt can start while a sync is in flight, for
 * example when two master-password unlocks run at about the same time, one in the
 * main app and one shown over another app (autofill, passkeys); when a
 * re-authentication runs a master-password unlock while the vault is open (in
 * Settings: turning on biometric unlock, removing the PIN, Forgot PIN and deleting
 * the vault contents; and the checks before an export); or when a master-password
 * unlock follows a lock before the earlier sync has stopped. [mutex] lets one sync
 * run at a time: the second attempt sees `tryLock() == false` and drops its sync
 * instead of queueing it. It still replaces [currentJob] with its own job, which then
 * ends, so a lock no longer cancels the sync in flight.
 *
 * Logging: the warnings give only the class name of an exception. Its message can name
 * the sync folder or a file in it, and passing the exception to Log.w would print the
 * message, the stack trace and the causes.
 *
 * The internal constructor lets a test run the coroutine on its own [ioDispatcher];
 * Hilt uses the other one, which passes [Dispatchers.IO].
 */
@Singleton
class SyncEngineImpl internal constructor(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val appPrefs: AppPreferencesRepository,
    private val crypto: CryptoManager,
    private val credentialRepository: CredentialRepository,
    private val vaultExporter: VaultExporter,
    private val vaultVersionTracker: VaultVersionTracker,
    keyHolder: VaultKeyHolder,
    private val notifier: SyncCompletionNotifier,
    private val passkeyRepository: PasskeyRepository,
    private val ioDispatcher: CoroutineDispatcher,
) : SyncEngine {

    @Inject constructor(
        @ApplicationContext context: Context,
        @ApplicationScope appScope: CoroutineScope,
        appPrefs: AppPreferencesRepository,
        crypto: CryptoManager,
        credentialRepository: CredentialRepository,
        vaultExporter: VaultExporter,
        vaultVersionTracker: VaultVersionTracker,
        keyHolder: VaultKeyHolder,
        notifier: SyncCompletionNotifier,
        passkeyRepository: PasskeyRepository,
    ) : this(
        context, appScope, appPrefs, crypto, credentialRepository, vaultExporter,
        vaultVersionTracker, keyHolder, notifier, passkeyRepository, Dispatchers.IO,
    )

    private val _state = MutableStateFlow<SyncState>(SyncState.Idle)
    override val state: StateFlow<SyncState> = _state.asStateFlow()

    /**
     * Serialises sync attempts across all unlock paths (main-app, autofill). `tryLock`
     * is used to drop the second concurrent attempt instead of queueing it.
     */
    private val mutex = Mutex()

    /**
     * The job that [VaultLockHook] cancels synchronously on lock(): the job of the
     * latest [maybeTriggerSync] call, or null once a sync's cleanup has cleared it. It
     * is not always the sync in flight, and a lock then does not cancel that sync. Each
     * call sets it right after start(), so a lock between the two does not cancel the
     * new job. Each call sets it even when its coroutine then ends without syncing (sync
     * is off or has no folder, or another sync holds [mutex]), and such a coroutine
     * never clears it. A sync's cleanup sets it to null, even when it already holds a
     * newer job. `@Volatile` because different threads use it: [maybeTriggerSync] sets
     * it on its caller's thread, the sync coroutine clears it on Dispatchers.IO, and the
     * hook reads it on the lock() caller's thread (typically Main.immediate from
     * AutoLockManager).
     */
    @Volatile private var currentJob: Job? = null

    init {
        // Install the synchronous lock hook. Fires from VaultKeyHolder.lock() on
        // the lock() caller's thread, before key zeroing. Hook implementations
        // MUST be non-suspending and microsecond-fast - we just cancel the job and
        // let the coroutine's cleanup run on its own dispatcher.
        keyHolder.syncHook = VaultLockHook {
            currentJob?.cancel(CancellationException("vault locked"))
        }
    }

    override fun maybeTriggerSync(password: CharArray, secretKey: ByteArray?) {
        // Always launch - even if sync is disabled, we need a suspending context to read
        // the gate. Once this function has returned, the engine owns `password` AND
        // `secretKey` and zeroes both on every path: the outer finally in the coroutine
        // body, and the completion handler below for a coroutine cancelled before its
        // body starts. LAZY puts that handler in place before the body can run, so
        // start() is the last call here that can throw. If it throws, the caller keeps
        // both buffers and zeroes them (AuthRepositoryImpl.startSync explains why that
        // is safe).
        val job = appScope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            try {
                // Step 1 - gate read. Race-free direct read so a recent setSyncEnabled is
                // visible without StateFlow propagation lag.
                val gate = appPrefs.getSyncGateDirect()
                if (!gate.enabled || gate.locationUri == null) return@launch

                // Step 2 - mutex tryLock. tryLock returns false immediately if another
                // sync is in flight (e.g. autofill unlock fired sync 50ms ago).
                if (!mutex.tryLock()) {
                    Log.i(TAG, "Sync already in flight; dropping this attempt")
                    return@launch
                }

                var material: BackupKeyMaterial? = null
                try {
                    // Step 3 - derive backup key. This zeros `password` once its
                    // Argon2id runs. The SK (when non-null) is mixed into the
                    // Argon2id input so the resulting backup is tied to BOTH master
                    // password and Secret Key. CryptoManager.deriveBackupKey does
                    // NOT zero the SK byte array - that ownership stays with this
                    // method, and the outer finally below zeroes it and `password`
                    // on every exit path.
                    material = crypto.deriveBackupKey(password, secretKey)

                    // Step 4 - flip to Syncing AFTER mutex is held + key is derived, so
                    // a quick check on state.value can never observe Syncing without an
                    // associated in-flight job.
                    _state.value = SyncState.Syncing

                    runSync(gate.locationUri, material, requiresSecretKey = secretKey != null)
                } catch (e: CancellationException) {
                    // Vault-lock cancellation OR a structured cancellation from elsewhere.
                    _state.value = SyncState.Failed(SyncFailureReason.VAULT_LOCKED)
                    throw e // propagate so the launched job ends in cancelled state
                } catch (e: SecurityException) {
                    Log.w(TAG, "Sync failed: storage permission revoked: ${e.javaClass.simpleName}")
                    _state.value = SyncState.Failed(SyncFailureReason.STORAGE_ACCESS_REVOKED)
                } catch (e: IOException) {
                    val reason = if (e.message?.contains("No space", ignoreCase = true) == true) {
                        SyncFailureReason.STORAGE_FULL
                    } else {
                        SyncFailureReason.INTERNAL_ERROR
                    }
                    Log.w(TAG, "Sync failed: I/O error: ${e.javaClass.simpleName}")
                    _state.value = SyncState.Failed(reason)
                } catch (e: Exception) {
                    Log.w(TAG, "Sync failed: unexpected error: ${e.javaClass.simpleName}")
                    _state.value = SyncState.Failed(SyncFailureReason.INTERNAL_ERROR)
                } finally {
                    withContext(NonCancellable) {
                        // Zero key + salt regardless of branch. salt is not secret but we zero
                        // it for defensive habit consistency with VaultKeyHolder semantics.
                        material?.key?.fill(0)
                        material?.salt?.fill(0)
                        if (mutex.isLocked) {
                            runCatching { mutex.unlock() }
                        }
                        currentJob = null
                    }
                }
            } finally {
                // `password` and `secretKey` are OURS to zero - the unlock path passed us
                // fresh copies and entrusted us with the cleanup. This runs on every way
                // out of the body: the early returns, a gate read that throws or is
                // cancelled, and every exit of the sync above, where deriveBackupKey
                // zeroed the password only if its Argon2id ran, never the Secret Key.
                // Nothing here suspends, so unlike the cleanup above it needs no
                // NonCancellable.
                password.fill(' ')
                secretKey?.fill(0)
            }
        }
        // A cancellation (a vault lock after this function has returned but before the
        // dispatcher runs the body) can end the coroutine before its body starts, and
        // then no finally runs, so this zeroes both buffers on a cancellation. It runs
        // only once the coroutine has completed, not as soon as it is cancelled, so never
        // while the body can still read them. After a cancellation inside the body it
        // zeroes them a second time, which is harmless. It leaves the other endings
        // alone: a body that ran has zeroed them in its finally, and a failed start()
        // throws to the caller, which zeroes them itself.
        job.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                password.fill(' ')
                secretKey?.fill(0)
            }
        }
        job.start()
        currentJob = job
    }

    override fun dismissChip() {
        when (_state.value) {
            is SyncState.Synced, is SyncState.Failed -> _state.value = SyncState.Idle
            else -> Unit // ignore X presses during Syncing (the chip never shows X then anyway)
        }
    }

    private suspend fun runSync(
        uriString: String,
        material: BackupKeyMaterial,
        requiresSecretKey: Boolean,
    ) {
        val treeUri = Uri.parse(uriString)
        val tree = DocumentFile.fromTreeUri(context, treeUri)
            ?: run {
                _state.value = SyncState.Failed(SyncFailureReason.STORAGE_NOT_FOUND)
                return
            }
        if (!tree.exists() || !tree.isDirectory) {
            _state.value = SyncState.Failed(SyncFailureReason.STORAGE_NOT_FOUND)
            return
        }

        // The sweep deletes every file in the folder whose name ends in .part, not only
        // the one this engine writes. A run leaves its own behind only when the process
        // dies after creating it and before the rename, or when one of the best-effort
        // deletes below fails. The sweep logs how many it finds, with Log.i.
        sweepStaleParts(tree)

        // Probe: write+delete a tiny sentinel. Catches SAF permission revocation BEFORE
        // we burn cycles encrypting only to fail at write time.
        if (!probeWriteAccess(tree)) {
            _state.value = SyncState.Failed(SyncFailureReason.STORAGE_ACCESS_REVOKED)
            return
        }

        // Collect plaintext. Active + recycle-bin so a restore preserves the bin.
        val activeResult = credentialRepository.getAllCredentials()
        val binResult = credentialRepository.getAllInRecycleBin()
        if (activeResult is AppResult.Error || binResult is AppResult.Error) {
            _state.value = SyncState.Failed(SyncFailureReason.INTERNAL_ERROR)
            return
        }
        // Passkeys ride the sync file too (it is always encrypted). Same join as
        // the encrypted manual export, per-row isolated inside the repository.
        val (all, passkeyIds) = ExportVaultUseCase.attachPasskeys(
            (activeResult as AppResult.Success).data + (binResult as AppResult.Success).data,
            passkeyRepository,
        )
        val plaintext = vaultExporter.serializeForSync(all, ExportFormat.JSON)
        val vaultVersion = vaultVersionTracker.getVersion()

        // Encrypt with pre-derived key (skips Argon2id - we already paid that
        // cost above in deriveBackupKey). When SK is enabled on this device,
        // the pre-derived key was derived from MP || SK and the envelope
        // version is V5 with FLAGS=1 so a new-device restore must supply
        // the Emergency Kit alongside MP. When SK is disabled, the envelope
        // version is V4 with no FLAGS byte (legacy compatible).
        val encryptedBytes = BackupEncryption.encryptWithKey(
            plaintext = plaintext,
            key = material.key,
            salt = material.salt,
            format = ExportFormat.JSON,
            crypto = crypto,
            createdAtMs = System.currentTimeMillis(),
            vaultVersion = vaultVersion,
            requiresSecretKey = requiresSecretKey,
        )

        // Write to .part first, then atomic rename. Never overwrites the live
        // vault-backup.1key directly.
        val partFile = tree.findFile(PART_FILENAME)?.also { runCatching { it.delete() } }
            ?: null
        // Re-create after sweep ensures we own a fresh document.
        val newPart = tree.createFile(MIME_OCTET_STREAM, PART_FILENAME)
            ?: run {
                _state.value = SyncState.Failed(SyncFailureReason.INTERNAL_ERROR)
                return
            }

        try {
            context.contentResolver.openOutputStream(newPart.uri, "w")?.use { out ->
                out.write(encryptedBytes)
                out.flush()
            } ?: run {
                runCatching { newPart.delete() }
                _state.value = SyncState.Failed(SyncFailureReason.STORAGE_ACCESS_REVOKED)
                return
            }
        } catch (t: Throwable) {
            // Cleanup the .part before propagating - finally block also zeroes key.
            withContext(NonCancellable) {
                runCatching { newPart.delete() }
            }
            throw t
        }

        // Delete the prior vault-backup.1key first - most SAF providers refuse
        // rename onto an existing document. Best-effort: if delete fails the rename
        // will fail too and we'll surface the error.
        tree.findFile(FINAL_FILENAME)?.let { runCatching { it.delete() } }

        // The rename is the commit point: only a .part whose write has finished gets the
        // final name. If the rename fails, the .part is deleted; it lingers only when that
        // delete fails too, and a later sync's sweepStaleParts then tries to delete it.
        if (!newPart.renameTo(FINAL_FILENAME)) {
            withContext(NonCancellable) {
                runCatching { newPart.delete() }
            }
            _state.value = SyncState.Failed(SyncFailureReason.INTERNAL_ERROR)
            return
        }

        // Success.
        appPrefs.setSyncLastSuccessAt(System.currentTimeMillis())
        passkeyRepository.markBackedUp(passkeyIds)
        _state.value = SyncState.Synced

        // Optional completion notification (gated by the user preference).
        if (appPrefs.isSyncCompletionNotificationEnabled().first()) {
            runCatching { notifier.notifyCompletion() }
                .onFailure { Log.w(TAG, "Notification post failed; ignored: ${it.javaClass.simpleName}") }
        }
    }

    private fun sweepStaleParts(tree: DocumentFile) {
        val stale = tree.listFiles().filter { it.name?.endsWith(".part") == true }
        if (stale.isEmpty()) return
        Log.i(TAG, "Sweeping ${stale.size} stale .part file(s) - prior sync left a leak")
        stale.forEach { runCatching { it.delete() } }
    }

    private fun probeWriteAccess(tree: DocumentFile): Boolean {
        val probe = tree.createFile(MIME_OCTET_STREAM, PROBE_FILENAME) ?: return false
        return try {
            context.contentResolver.openOutputStream(probe.uri, "w")?.use { out ->
                out.write(0)
                out.flush()
            } ?: return false
            true
        } catch (_: Exception) {
            false
        } finally {
            runCatching { probe.delete() }
        }
    }

    private companion object {
        const val TAG = "SyncEngine"
        const val FINAL_FILENAME = "vault-backup.1key"
        const val PART_FILENAME = "vault-backup.1key.part"
        const val PROBE_FILENAME = "1key-sync-probe.tmp"
        const val MIME_OCTET_STREAM = "application/octet-stream"
    }
}
