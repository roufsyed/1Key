package com.roufsyed.onekey.core.data.repository

import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import com.roufsyed.onekey.core.di.ApplicationScope
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.runCatchingResult
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.security.AuthChanges
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.BootStamp
import com.roufsyed.onekey.core.security.CopyOpen
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.EncryptedData
import com.roufsyed.onekey.core.security.HardwareKeyIsolationProbe
import com.roufsyed.onekey.core.security.HeldKeyComparison
import com.roufsyed.onekey.core.security.KDF_LEGACY_ARGON2ID
import com.roufsyed.onekey.core.security.KDF_LEGACY_PBKDF2
import com.roufsyed.onekey.core.security.KDF_V3_CUSTOM
import com.roufsyed.onekey.core.security.KDF_V3_HARDENED
import com.roufsyed.onekey.core.security.KDF_V3_MAXIMUM
import com.roufsyed.onekey.core.security.KDF_V3_STANDARD
import com.roufsyed.onekey.core.security.KDF_V3_STANDARD_PLUS
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V1
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V2
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.PasswordCopyProof
import com.roufsyed.onekey.core.security.PasswordCopyProofException
import com.roufsyed.onekey.core.security.PasswordCopySpec
import com.roufsyed.onekey.core.security.PasswordMaterial
import com.roufsyed.onekey.core.security.QuickCopyOpen
import com.roufsyed.onekey.core.security.QuickPair
import com.roufsyed.onekey.core.security.QuickSealMode
import com.roufsyed.onekey.core.security.SP_KDF_CUSTOM_M
import com.roufsyed.onekey.core.security.SP_KDF_CUSTOM_T
import com.roufsyed.onekey.core.security.SP_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_KEYSTORE_UPGRADED
import com.roufsyed.onekey.core.security.SP_PASSWORD_VERIFIER
import com.roufsyed.onekey.core.security.SP_PIN_HASH
import com.roufsyed.onekey.core.security.SP_PIN_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_PIN_SALT
import com.roufsyed.onekey.core.security.SP_SALT
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_ENABLED
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_WRAPPED
import com.roufsyed.onekey.core.security.SP_SETUP_COMPLETE
import com.roufsyed.onekey.core.security.SP_SK_ACTIVE_ALIAS_VERSION
import com.roufsyed.onekey.core.security.SP_SK_GENERATED_AT
import com.roufsyed.onekey.core.security.SP_SK_LAST_KIT_DOWNLOAD_AT
import com.roufsyed.onekey.core.security.SP_SK_OPTED_OUT
import com.roufsyed.onekey.core.security.SP_VK_PW_COPY
import com.roufsyed.onekey.core.security.SP_VK_PW_SINCE
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_CT
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_CT_V2
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_IV
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_IV_V2
import com.roufsyed.onekey.core.security.SealedQuickCopy
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.SecretKeyKeystoreWrapper
import com.roufsyed.onekey.core.security.VaultKeyCopies
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultLockedException
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.core.security.kdfParamsForStoredVersion
import com.roufsyed.onekey.feature.sync.domain.SyncEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.crypto.BadPaddingException
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

// ── Legacy DataStore keys - read-only, used only during the one-time migration ──
// Built from the auth store key names in AuthPrefKeys.kt, which match them.

private val DS_SETUP_COMPLETE    = booleanPreferencesKey(SP_SETUP_COMPLETE)
private val DS_SALT              = stringPreferencesKey(SP_SALT)
private val DS_WRAPPED_KEY_CT    = stringPreferencesKey(SP_WRAPPED_KEY_CT)
private val DS_WRAPPED_KEY_IV    = stringPreferencesKey(SP_WRAPPED_KEY_IV)
private val DS_PASSWORD_VERIFIER = stringPreferencesKey(SP_PASSWORD_VERIFIER)
private val DS_KDF_VERSION       = intPreferencesKey(SP_KDF_VERSION)
private val DS_PIN_HASH          = stringPreferencesKey(SP_PIN_HASH)
private val DS_PIN_SALT          = stringPreferencesKey(SP_PIN_SALT)
private val DS_PIN_KDF_VERSION   = intPreferencesKey(SP_PIN_KDF_VERSION)
private val DS_KEYSTORE_UPGRADED = booleanPreferencesKey(SP_KEYSTORE_UPGRADED)
private val DS_WRAPPED_KEY_CT_V2 = stringPreferencesKey(SP_WRAPPED_KEY_CT_V2)
private val DS_WRAPPED_KEY_IV_V2 = stringPreferencesKey(SP_WRAPPED_KEY_IV_V2)

private const val KDF_PBKDF2   = 0
private const val KDF_ARGON2ID = 1

private const val TAG = "AuthRepositoryImpl"

/**
 * What a reset that the auth store guard stopped reports. ResetVaultUseCase deletes every
 * entry before it calls [AuthRepositoryImpl.resetVault], so the reset must not say that
 * nothing changed.
 */
private const val RESET_INCOMPLETE_MESSAGE =
    "Your entries were deleted, but 1Key could not finish the reset. " +
        "Close 1Key completely and open it again, then try again."

/**
 * What [AuthRepositoryImpl.setupPin] reports when the vault is locked, when a quick copy is
 * stored whose pair in use is missing or clearly broken and no password copy is stored, or when
 * a new quick copy cannot be sealed. It has saved nothing then.
 */
private const val PIN_NOT_SET_MESSAGE = "Could not set the PIN. Nothing was changed."

/**
 * What [AuthRepositoryImpl.enableBiometricUnlock] reports when the vault is locked (when it was
 * locked while the key was derived, only if a stored copy opened), when the quick copy in use is
 * missing or clearly broken and it could not seal a new one, or when the biometric setting could
 * not be saved. The setting stays as it was then.
 */
private const val BIOMETRIC_NOT_ON_MESSAGE = "Could not turn on biometric unlock. Try again."

/**
 * What [AuthRepositoryImpl.removePinWithPassword] reports when the vault is locked (when it was
 * locked while the key was derived, only if a stored copy opened). It has saved nothing then.
 */
private const val PIN_NOT_REMOVED_MESSAGE = "Could not remove the PIN. Nothing was changed."

/**
 * Sign-up, unlock, the password and PIN checks and changes, and reset, on the auth store
 * and the Keystore keys that it refers to.
 *
 * # Locking
 *
 * Every suspend function of [AuthRepository] except [lock] takes [AuthStoreGuard.mutex],
 * the one lock for auth state, which the entry points of [KdfMigrator] take as well. Each
 * waits for the start-up work first ([migrationComplete]) and then holds the lock for all
 * it does: its reads of the store, its key work and its saves. So no step of another
 * holder falls between two of its own.
 *
 * The lock is not reentrant: a holder that takes it again waits for itself. So each public
 * function takes it once, no private function takes it, and nothing that runs under it
 * calls a public function of this class or an entry point of [KdfMigrator]. A body that
 * two public functions share is a private function ([createPasswordOnlyVault]).
 *
 * What does not take the lock:
 *  - [lock]. It only drops the keys held in memory, and locking the vault must never wait
 *    for a holder that is deriving a key.
 *  - The Flow observers. They report the store as it changes.
 *  - The start-up work in `init`. Every function here that takes the lock waits until that
 *    work is done, so none of them runs beside it. Recovery of an interrupted change comes
 *    after it and runs under the lock, which [KdfMigrator.resumeIfPending] takes itself.
 *
 * A master-password unlock starts its sync only after it has given the lock back.
 *
 * Hilt uses the other constructor, which reports the master-password-only state
 * ([reportPasswordOnlyState]) to [HardwareKeyIsolationProbe.refresh].
 */
@Singleton
class AuthRepositoryImpl internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val authPrefs: SharedPreferences,
    // Every write to authPrefs goes through the guard. After a save that failed, it has
    // undone that save in memory and refuses further saves until 1Key restarts; this class
    // then deletes no Keystore key and starts no sync.
    private val guard: AuthStoreGuard,
    private val crypto: CryptoManager,
    // The stored copies of the vault key, and the boot stamp that a save keeps with a new
    // password copy, which a later unlock compares with this boot.
    private val vaultKeyCopies: VaultKeyCopies,
    private val bootStamp: BootStamp,
    private val keyHolder: VaultKeyHolder,
    private val vaultVersionTracker: VaultVersionTracker,
    private val syncEngine: SyncEngine,
    private val kdfMigrator: KdfMigrator,
    // Secret Key wrapper and holder. The wrapper owns the on-disk
    // wrapped-SK blob via the existing `auth` EncryptedSharedPreferences
    // namespace; the holder owns the in-memory plaintext that lives only
    // while the vault is unlocked. Both are no-ops on vaults where the
    // SK feature has never been enabled (the unlock path branches on
    // SP_SECRET_KEY_ENABLED).
    private val secretKeyWrapper: SecretKeyKeystoreWrapper,
    private val secretKeyHolder: SecretKeyHolder,
    appScope: CoroutineScope,
    // Told whether the vault is master-password-only, once at start and after every
    // operation that can change that, always under the auth lock ([reportPasswordOnlyState]).
    private val reportPasswordOnly: (Boolean) -> Unit = {},
) : AuthRepository {

    @Inject constructor(
        dataStore: DataStore<Preferences>,
        @Named("auth") authPrefs: SharedPreferences,
        guard: AuthStoreGuard,
        crypto: CryptoManager,
        vaultKeyCopies: VaultKeyCopies,
        bootStamp: BootStamp,
        keyHolder: VaultKeyHolder,
        vaultVersionTracker: VaultVersionTracker,
        syncEngine: SyncEngine,
        kdfMigrator: KdfMigrator,
        secretKeyWrapper: SecretKeyKeystoreWrapper,
        secretKeyHolder: SecretKeyHolder,
        @ApplicationScope appScope: CoroutineScope,
        hardwareKeyIsolationProbe: HardwareKeyIsolationProbe,
    ) : this(
        dataStore = dataStore,
        authPrefs = authPrefs,
        guard = guard,
        crypto = crypto,
        vaultKeyCopies = vaultKeyCopies,
        bootStamp = bootStamp,
        keyHolder = keyHolder,
        vaultVersionTracker = vaultVersionTracker,
        syncEngine = syncEngine,
        kdfMigrator = kdfMigrator,
        secretKeyWrapper = secretKeyWrapper,
        secretKeyHolder = secretKeyHolder,
        appScope = appScope,
        reportPasswordOnly = hardwareKeyIsolationProbe::refresh,
    )

    /**
     * Completed once the one-time DataStore->EncryptedSharedPreferences migration has
     * run (or was skipped because no legacy data existed). All auth reads await this
     * before accessing [authPrefs] so they never see a partially-migrated state, and
     * every function of this class that takes the auth lock awaits it before it takes
     * the lock.
     */
    private val migrationComplete = CompletableDeferred<Unit>()

    init {
        // Start-up work. It does not take the auth lock (AuthStoreGuard.mutex): every
        // function of this class that takes the lock waits for migrationComplete first,
        // so none of them runs beside it. KdfMigrator's entry points take the lock without
        // that wait, so they must not be called before this work is done: recovery waits
        // for it below, and the user starts a change of encryption strength or Secret Key
        // from Settings, after an unlock, which waits for it too. The work makes at most
        // two saves to the auth store, each a single step, and creates or deletes no
        // Keystore key: the one-time copy, made only while the auth store has no vault set
        // up, and the removal of a salt that nothing reads.
        appScope.launch(Dispatchers.IO) {
            try {
                migrateFromDataStoreIfNeeded()
            } finally {
                // Before any auth read can run. runCatching so a failure here can
                // never keep auth waiting; the next launch tries again.
                runCatching { dropUnusedVaultSalt() }
                migrationComplete.complete(Unit)
            }
        }
        // After the DataStore migration completes, sweep any KDF migration
        // that was interrupted between Phase 1 (staged) and Phase 2 (commit)
        // - e.g. process killed mid-migrate. resumeIfPending() takes the guard's
        // lock (AuthStoreGuard.mutex) itself and is idempotent, so racing a
        // user-initiated migrateTo() is safe. This coroutine holds no lock when
        // it calls it: the lock is not reentrant, so a caller that held it would
        // wait for itself. runCatching shields the init from a recovery error so
        // the rest of auth still bootstraps; the user can retry from Settings if
        // recovery fails.
        appScope.launch(Dispatchers.IO) {
            migrationComplete.await()
            runCatching { kdfMigrator.resumeIfPending() }
        }
        // The first report of whether the vault is master-password-only, once the store
        // that it reads is migrated. Under the lock, as every other report, so that it reads
        // no state between two saves of an operation, and the reports arrive in the order of
        // the states they describe.
        appScope.launch(Dispatchers.IO) {
            migrationComplete.await()
            guard.mutex.withLock { reportPasswordOnlyState() }
        }
    }

    /**
     * One-time migration: copies auth keys from the legacy plaintext DataStore into
     * [authPrefs] (EncryptedSharedPreferences), then removes them from DataStore.
     *
     * The idempotency invariant is "no plaintext auth keys remain in DataStore" - i.e.
     * the goal state, not an intermediate state. Older versions of this code keyed the
     * skip on `authPrefs.contains(SP_SETUP_COMPLETE)`, which meant a failure of the
     * cleanup step (after the encrypted-store write succeeded) would leave the legacy
     * blobs in DataStore *forever*: every subsequent run would short-circuit on the
     * encrypted-store check and never retry the cleanup. The plaintext blobs the M4
     * hardening is built to remove would silently persist.
     *
     * The fix: drive the skip off the source state. If any DataStore auth key is
     * present, run the migration. The two phases - copy and clear - are each
     * individually idempotent, so re-running on a partially-migrated state finishes
     * the job. Cleanup failures throw and surface in logcat (rather than being
     * swallowed by `runCatching`); the next launch retries.
     */
    private suspend fun migrateFromDataStoreIfNeeded() {
        val old = dataStore.data.first()
        val hasLegacyKeys = old[DS_SETUP_COMPLETE] != null ||
            old[DS_SALT] != null ||
            old[DS_WRAPPED_KEY_CT] != null ||
            old[DS_WRAPPED_KEY_IV] != null ||
            old[DS_PASSWORD_VERIFIER] != null ||
            old[DS_KDF_VERSION] != null ||
            old[DS_PIN_HASH] != null ||
            old[DS_PIN_SALT] != null ||
            old[DS_PIN_KDF_VERSION] != null ||
            old[DS_KEYSTORE_UPGRADED] != null ||
            old[DS_WRAPPED_KEY_CT_V2] != null ||
            old[DS_WRAPPED_KEY_IV_V2] != null
        if (!hasLegacyKeys) return

        // Phase 1 - copy. Skip when there's nothing valid to copy (no setup-complete
        // marker in DataStore) OR when the encrypted store already has the data.
        // SharedPreferences.commit() is synchronous and atomic at the file-system
        // rename level: either the entire batch lands or none of it does.
        //
        // Important: the half-state "marker missing but other keys present" is a
        // corruption case (e.g. a partial reset). Skipping the copy in that state is
        // correct - there's no valid auth state to migrate - but we MUST NOT skip the
        // cleanup phase below. An earlier version of this fix used `?: return` here,
        // which exited the whole function and left the orphan plaintext keys in
        // DataStore forever (re-audit Finding R1).
        val setupComplete = old[DS_SETUP_COMPLETE]
        val needsCopy = setupComplete != null && !authPrefs.contains(SP_SETUP_COMPLETE)
        if (needsCopy) {
            // The one save the guard neither undoes nor latches on: if the copy does not
            // reach storage, memory keeps it, so this process can still open the vault,
            // and the next save that reaches the disk writes it too.
            guard.commitDataStoreEraCopy(
                AuthChanges().apply {
                    putBoolean(SP_SETUP_COMPLETE, setupComplete!!)
                    // DS_SALT is not copied: nothing reads the vault salt (see
                    // dropUnusedVaultSalt). Phase 2 still removes it from DataStore.
                    old[DS_WRAPPED_KEY_CT]?.let    { putString(SP_WRAPPED_KEY_CT, it) }
                    old[DS_WRAPPED_KEY_IV]?.let    { putString(SP_WRAPPED_KEY_IV, it) }
                    old[DS_PASSWORD_VERIFIER]?.let { putString(SP_PASSWORD_VERIFIER, it) }
                    old[DS_KDF_VERSION]?.let       { putInt(SP_KDF_VERSION, it) }
                    old[DS_PIN_HASH]?.let          { putString(SP_PIN_HASH, it) }
                    old[DS_PIN_SALT]?.let          { putString(SP_PIN_SALT, it) }
                    old[DS_PIN_KDF_VERSION]?.let   { putInt(SP_PIN_KDF_VERSION, it) }
                    old[DS_KEYSTORE_UPGRADED]?.let { putBoolean(SP_KEYSTORE_UPGRADED, it) }
                    old[DS_WRAPPED_KEY_CT_V2]?.let { putString(SP_WRAPPED_KEY_CT_V2, it) }
                    old[DS_WRAPPED_KEY_IV_V2]?.let { putString(SP_WRAPPED_KEY_IV_V2, it) }
                },
            )
        }

        // Phase 2 - clear. ALWAYS run when legacy keys exist; do NOT swallow errors.
        // Idempotent: removing a key that's already absent is a no-op, so this is safe
        // to run even when phase 1 was skipped (half-state cleanup) or when phase 1
        // already wrote to the encrypted store on a previous launch (cleanup retry).
        // If this throws (transient I/O, disk full), the failure surfaces in logcat,
        // migrationComplete still completes via the init block's `finally`, and the
        // migration retries on the next launch (when hasLegacyKeys re-evaluates true).
        // This is what makes the goal-state idempotency work: we don't trust an
        // intermediate flag to tell us we're done, we look at the actual data.
        dataStore.edit { p ->
            p.remove(DS_SETUP_COMPLETE)
            p.remove(DS_SALT)
            p.remove(DS_WRAPPED_KEY_CT)
            p.remove(DS_WRAPPED_KEY_IV)
            p.remove(DS_PASSWORD_VERIFIER)
            p.remove(DS_KDF_VERSION)
            p.remove(DS_PIN_HASH)
            p.remove(DS_PIN_SALT)
            p.remove(DS_PIN_KDF_VERSION)
            p.remove(DS_KEYSTORE_UPGRADED)
            p.remove(DS_WRAPPED_KEY_CT_V2)
            p.remove(DS_WRAPPED_KEY_IV_V2)
        }
    }

    /**
     * Deletes the salt that older versions saved when they made the vault key with
     * PBKDF2 from the master password. Nothing reads it: every unlock checks the
     * password with Argon2id and then takes the vault key from the Keystore. Kept, it
     * would only let someone who can read this store test guesses at the first master
     * password against the vault key at PBKDF2 speed, skipping Argon2id and the Secret
     * Key. Idempotent; runs on every start. A save that fails is undone and logged by
     * the guard, which then latches, and the next start tries again.
     */
    private fun dropUnusedVaultSalt() {
        if (authPrefs.contains(SP_SALT)) guard.commit(AuthChanges().remove(SP_SALT))
    }

    /**
     * The key of a new vault and what its save stores of it.
     *
     * @property vaultKey the vault key.
     * @property quickCopy the quick copy, proven by [VaultKeyCopies.sealQuickCopy].
     * @property verifier the password check, for password_verifier.
     * @property passwordCopy the password copy, for vk_pw_copy; null when it failed its
     *   reopen proof and the vault is made without it.
     */
    private class NewVault(
        val vaultKey: javax.crypto.SecretKey,
        val quickCopy: SealedQuickCopy,
        val verifier: String,
        val passwordCopy: String?,
    )

    /**
     * Makes the key for a new vault, its quick copy, its password check and its password
     * copy. One function for every sign-up path, so they cannot drift apart.
     *
     * The key is random ([CryptoManager.generateVaultKey]), not derived from the master
     * password, so sign-up stores no salt for it. The quick copy comes from
     * [VaultKeyCopies.sealQuickCopy] in [QuickSealMode.SIGN_UP], which proves it by opening
     * it as an unlock does. On API 28+ it is under the upgraded key, which only works while
     * the phone is unlocked, so a new vault never waits on the legacy key (no unlocked-device
     * flag) for its first master-password unlock. If no proven copy can be made under the
     * upgraded key, the vault starts on the legacy key, and a master-password unlock in a later
     * boot tries the upgraded key again while PIN or biometric unlock is on
     * ([unlockWithPassword]). If no proven copy can be made at all, this throws.
     *
     * The password check and the password copy come from one Argon2id derivation of K with a
     * new salt and the Standard parameters, which kdf_version 1 stands for
     * ([VaultKeyCopies.buildPasswordMaterial]): K from [password] and, when it is not null,
     * [secretKey]. When the copy failed its reopen proof ([PasswordCopyProof.REOPEN]), the
     * vault is made without the copy, as vaults were made before it, and the check alone is
     * made again with a new salt: one more Argon2id run. Any other failure throws.
     *
     * Saves nothing and zeroes neither array: their owners do.
     */
    private fun newVault(password: CharArray, secretKey: ByteArray?): NewVault {
        val vaultKey = crypto.generateVaultKey()
        val quickCopy = vaultKeyCopies.sealQuickCopy(vaultKey, QuickSealMode.SIGN_UP)
        val spec = PasswordCopySpec.forParams(KDF_ARGON2ID, KdfPreset.STANDARD.toKdfParams())
        return try {
            val material = vaultKeyCopies.buildPasswordMaterial(password, secretKey, spec, vaultKey)
            NewVault(vaultKey, quickCopy, material.verifier, material.passwordCopy)
        } catch (e: PasswordCopyProofException) {
            if (e.proof != PasswordCopyProof.REOPEN) throw e
            Log.w(TAG, "The new vault is made without its password copy: ${e.javaClass.simpleName}")
            NewVault(vaultKey, quickCopy, passwordCheckAlone(password, secretKey), passwordCopy = null)
        }
    }

    /**
     * A password check alone, as vaults were made before the password copy: "VALID" sealed
     * with K from [password] and, when it is not null, [secretKey], a new salt and the
     * parameters of kdf_version 1, derived as an unlock derives it ([deriveVerifierKey]).
     */
    private fun passwordCheckAlone(password: CharArray, secretKey: ByteArray?): String {
        val salt = crypto.generateSalt()
        val key = deriveVerifierKey(password, salt, KDF_ARGON2ID, secretKey)
        return encodeVerifier(salt, crypto.encryptString("VALID", key))
    }

    /**
     * Puts what every new vault's save stores: setup complete, the quick copy with
     * ks_upgraded naming its pair, the password check with its KDF version and, when [vault]
     * has one, the password copy with the boot stamp of this save. When it has none, the save
     * removes any password copy and boot stamp that an earlier vault on this phone left, as a
     * second try of a restore finds them, so the new vault has no password copy at all. The
     * save also removes the other pair of the quick copy: an earlier vault on this phone may
     * have left it with its own vault key, as a second try of a restore finds it, and an
     * unlock reads the other pair when the pair in use fails. No Keystore key is deleted.
     */
    private fun AuthChanges.putNewVault(vault: NewVault): AuthChanges {
        putBoolean(SP_SETUP_COMPLETE, true)
        vaultKeyCopies.putQuickCopy(this, vault.quickCopy)
        remove(vault.quickCopy.pair.other.ciphertextKey)
        remove(vault.quickCopy.pair.other.ivKey)
        putString(SP_PASSWORD_VERIFIER, vault.verifier)
        putInt(SP_KDF_VERSION, KDF_ARGON2ID)
        if (vault.passwordCopy != null) {
            vaultKeyCopies.putPasswordCopy(this, vault.passwordCopy)
            putString(SP_VK_PW_SINCE, bootStamp.now())
        } else {
            remove(SP_VK_PW_COPY)
            remove(SP_VK_PW_SINCE)
        }
        return this
    }

    /**
     * Reads the store again whenever its listener reports a change and after every save that
     * cleared the store, which the listener does not report ([AuthStoreGuard.clears]). So it
     * also says when [resetVault] has removed the vault. The first value comes only once both
     * are listened to, so no change falls between them.
     *
     * A save that fails stays in memory until the guard has undone it, and a read on another
     * thread can see it there. [resetVault] and [clearAll] save in their caller's context,
     * which for "Delete vault" is the main thread, where the redirect that acts on this reads
     * as well: so the redirect never takes a clear that failed for a vault that is gone.
     */
    override fun isSetupComplete(): Flow<Boolean> = flow {
        migrationComplete.await()
        emitAll(
            combine(authPrefs.watchBoolean(SP_SETUP_COMPLETE, false), guard.clears) { _, _ ->
                authPrefs.getBoolean(SP_SETUP_COMPLETE, false)
            },
        )
    }.distinctUntilChanged()

    // ── Setup ─────────────────────────────────────────────────────────────────

    override suspend fun setupMasterPassword(password: CharArray): AppResult<Unit> =
        runCatchingResult {
            migrationComplete.await()
            guard.mutex.withLock { createPasswordOnlyVault(password, optedOut = false) }
        }

    /**
     * Creates and opens a vault that the master password alone protects: all that
     * [setupMasterPassword] does and, with [optedOut], all that
     * [setupMasterPasswordOptingOutOfSecretKey] does, whose opt-out flag goes in the same
     * save as the vault. It does not take the auth lock: its caller holds it.
     */
    private fun createPasswordOnlyVault(password: CharArray, optedOut: Boolean) {
        guard.requireWritable()

        val vault = newVault(password, secretKey = null)

        // The vault opens only after this save reached storage. A save that failed
        // was undone in memory, so setup stays incomplete and the vault stays locked.
        val changes = AuthChanges().putNewVault(vault)
        if (optedOut) changes.putBoolean(SP_SK_OPTED_OUT, true)
        save(changes)
        // The new vault stores a quick copy (putNewVault): not master-password-only.
        reportPasswordOnly(false)

        password.fill(' ')
        keyHolder.setKey(vault.vaultKey)
    }

    override suspend fun setupMasterPasswordWithSecretKey(
        password: CharArray,
        secretKey: ByteArray,
    ): AppResult<Unit> = runCatchingResult {
        migrationComplete.await()
        guard.mutex.withLock {
            guard.requireWritable()
            require(secretKey.size == SecretKeyHolder.SECRET_KEY_RAW_LENGTH) {
                "Secret Key must be ${SecretKeyHolder.SECRET_KEY_RAW_LENGTH} bytes, was ${secretKey.size}"
            }

            // The vault key is random and comes from neither the password nor the
            // SK; the SK mixes into the verifier and the password copy only. The
            // vault is made as every other vault is (newVault), so the unlock path
            // is shared.
            //
            // Verifier and password copy ARE SK-aware: K = Argon2id(MP || SK, salt,
            // Standard params). New installs land on Argon2id Standard which uses the
            // KDF_ARGON2ID legacy code in the version int - the SK feature gates
            // off SP_SECRET_KEY_ENABLED rather than off a new KDF version code,
            // so existing recovery and migration paths stay valid (the SK status
            // is a separate dimension from the KDF version dimension).
            val vault = newVault(password, secretKey)

            // Wrap the SK under a fresh Keystore alias (v1, this being the
            // first SK ever installed on this device) BEFORE committing the
            // active config. If the wrap fails (keystore error, OOM, etc.)
            // we abort before any SP write so the user can retry.
            val skAliasVersion = 1
            val wrappedSkBlob = secretKeyWrapper.wrap(secretKey, skAliasVersion)

            // One save so setup-complete, vault key wrap, verifier, and SK
            // enabled state all land atomically. A crash between individual
            // writes would leave the vault in an inconsistent state where
            // (e.g.) SP_SETUP_COMPLETE is true but the verifier blob is
            // missing - bricking the next unlock attempt. As in
            // setupMasterPassword, the vault opens only after the save reached
            // storage.
            save(
                AuthChanges()
                    .putNewVault(vault)
                    .putBoolean(SP_SECRET_KEY_ENABLED, true)
                    .putString(SP_SECRET_KEY_WRAPPED, wrappedSkBlob)
                    .putInt(SP_SK_ACTIVE_ALIAS_VERSION, skAliasVersion)
                    // The time this Secret Key takes effect, and no Emergency Kit
                    // saved for it yet, as Enable and Rotate in Settings store them
                    // for theirs. Settings > Secret Key shows the time as the
                    // generation date, and counts a kit saved at or after it, such
                    // as the one the next page of the sign-up saves, as holding
                    // this Secret Key.
                    .putLong(SP_SK_GENERATED_AT, System.currentTimeMillis())
                    .remove(SP_SK_LAST_KIT_DOWNLOAD_AT),
            )
            // The new vault stores a quick copy (putNewVault): not master-password-only.
            reportPasswordOnly(false)

            password.fill(' ')
            // Install the SK into the in-memory holder so subsequent reads
            // (Emergency Kit PDF render, V5 backup writes) can call
            // `holder.withBytesOrNull { sk -> ... }` for the duration of this
            // unlocked session. The holder copies its input, so the caller's
            // array is independent. It comes before setKey, as in the unlocks:
            // a lock that follows the open at once, such as the auto-lock of a
            // vault that opens in the background, then clears it too. Its length
            // check cannot fail here: the length was checked above.
            secretKeyHolder.setBytes(secretKey)
            keyHolder.setKey(vault.vaultKey)
        }
    }

    override suspend fun setupMasterPasswordOptingOutOfSecretKey(
        password: CharArray,
    ): AppResult<Unit> = runCatchingResult {
        migrationComplete.await()
        // The lock is not reentrant, so this shares createPasswordOnlyVault with
        // setupMasterPassword and does not call that function.
        guard.mutex.withLock {
            // The regular MP-only setup, with the opt-out flag in its one save:
            // when that save fails, it throws, and neither the vault nor the flag
            // is saved. We do NOT touch SP_SECRET_KEY_ENABLED (left at its default
            // false). sk_opted_out is metadata-only - it controls the Settings
            // screen "you opted out" surface and nothing else. A future Enable from
            // Settings clears this flag (SecretKeySettingsViewModel.enable
            // already does the remove() in its post-success commit).
            createPasswordOnlyVault(password, optedOut = true)
        }
    }

    override suspend fun setupWithSecretKeyFromBackup(
        password: CharArray,
        secretKey: ByteArray,
    ): AppResult<Unit> = runCatchingResult {
        migrationComplete.await()
        guard.mutex.withLock {
            guard.requireWritable()
            require(secretKey.size == SecretKeyHolder.SECRET_KEY_RAW_LENGTH) {
                "Secret Key must be ${SecretKeyHolder.SECRET_KEY_RAW_LENGTH} bytes, was ${secretKey.size}"
            }

            // A new random vault key, made exactly as in
            // setupMasterPasswordWithSecretKey (newVault) - SK does not mix into
            // the vault key, only the verifier and the password copy. We MUST make
            // the vault here (not via setupMasterPassword) so the wrapped key,
            // verifier and password copy are committed in a single save - the
            // regular setupMasterPassword would write its own MP-only verifier
            // that the SK-aware unlock path would then fail to validate against.
            //
            // SK-aware, under Argon2id Standard, matching the shape produced by
            // setupMasterPasswordWithSecretKey. The backup's own KDF params have
            // already been used to DECRYPT the backup file; those params do not
            // need to match this device's verifier params - the verifier is local
            // to this device.
            val vault = newVault(password, secretKey)

            // Wrap the SK under a fresh local Keystore alias (v1, this being
            // the first SK ever installed on THIS device for THIS vault;
            // the source kit's original alias version is irrelevant - what
            // matters is the local generation counter). Mirrors the
            // setupMasterPasswordWithSecretKey contract: a wrap failure
            // aborts BEFORE any SP write so a partial state cannot survive.
            val skAliasVersion = 1
            val wrappedSkBlob = secretKeyWrapper.wrap(secretKey, skAliasVersion)

            // One save so SETUP_COMPLETE, vault key wrap, verifier, KDF
            // version, SK flag, and wrapped SK blob all land atomically.
            // Process death between writes would otherwise brick the next
            // unlock. As in setupMasterPassword, the vault opens only after the
            // save reached storage. Unlike setupMasterPasswordWithSecretKey, it
            // stores no generation time (SP_SK_GENERATED_AT): this Secret Key was
            // made before the backup, at a time this device does not know.
            // Settings > Secret Key then shows no generation date, and counts an
            // Emergency Kit saved on this device as holding it until a rotate
            // replaces it.
            save(
                AuthChanges()
                    .putNewVault(vault)
                    .putBoolean(SP_SECRET_KEY_ENABLED, true)
                    .putString(SP_SECRET_KEY_WRAPPED, wrappedSkBlob)
                    .putInt(SP_SK_ACTIVE_ALIAS_VERSION, skAliasVersion)
                    // The user just demonstrated they have the SK from the kit; a
                    // previously-set opt-out flag (from a different vault on the
                    // same device) would now be stale.
                    .remove(SP_SK_OPTED_OUT)
                    // Likewise a generation time or an Emergency Kit time saved
                    // before this set-up, which would describe another Secret Key.
                    .remove(SP_SK_GENERATED_AT)
                    .remove(SP_SK_LAST_KIT_DOWNLOAD_AT),
            )
            // The new vault stores a quick copy (putNewVault): not master-password-only.
            reportPasswordOnly(false)

            password.fill(' ')
            // Install the SK into the in-memory holder so the unlocked session
            // can write fresh V5 backups and render the Emergency Kit without a
            // re-unlock. Before setKey, as in setupMasterPasswordWithSecretKey.
            secretKeyHolder.setBytes(secretKey)
            keyHolder.setKey(vault.vaultKey)
        }
    }

    // ── Unlock ────────────────────────────────────────────────────────────────

    /**
     * Opens the vault with the master password. Under the auth lock, in this order: the
     * password check, which reads the Secret Key once when the vault has one; the opening of
     * the two stored copies of the vault key, the password copy with the key of that check
     * and the quick copy with its Keystore key, neither of which creates a key; the choice of
     * the vault key from what they gave, which, when the vault is open already, keeps the key
     * held ([chooseVaultKey]); one save of what an older or damaged vault lacks, and of the
     * removal of a quick copy that PIN and biometric unlock no longer use, whose failure never
     * fails the unlock ([saveUnlockRepairs]); then the vault opens, the Secret Key holder first
     * and [VaultKeyHolder.setKey] last; and, unless the guard is latched, the copies for the
     * sync. The sync starts once the lock is given back ([startSync]).
     *
     * So an unlock of a locked vault either fails with nothing opened, or opens the vault
     * and succeeds: once the vault is open, nothing can turn the result into an error, the
     * start of the sync included. Only a throw can still reach the caller then: an Error, or
     * the CancellationException that a caller cancelled meanwhile gets in place of the result.
     *
     * When the vault is open already, as when Settings and Backup check the master password,
     * it keeps the key it holds and is not opened again ([chooseVaultKey]); the rest runs as
     * for a locked vault, and the Secret Key goes into its holder only while the vault stays
     * open ([putInSecretKeyHolder]). When a stored copy opens to another key than the one
     * held, the unlock fails with [AuthFailure.StoredCopyMismatch] before it saves, deletes or
     * puts anything in a holder, and starts no sync.
     *
     * Zeroes [password] on every path once the lock is held, and every copy it makes: the
     * Secret Key it read, and the copies for the sync unless the sync engine took them. A
     * call cancelled before it holds the lock does nothing, and [password] stays the
     * caller's.
     */
    override suspend fun unlockWithPassword(password: CharArray): AppResult<Unit> =
        withContext(Dispatchers.Default) {
            runCatchingResult {
                migrationComplete.await()
                val forSync = guard.mutex.withLock {
                    refuseWhileFailedClosed(password)

                    // The one read of the Secret Key in this unlock; null when the vault has
                    // none. The password check, the Secret Key holder and the copy for the
                    // sync all use it, and the finally below zeroes it.
                    var secretKey: ByteArray? = null
                    // The copies that this unlock hands to sync once it has given the lock
                    // back. Until syncSecrets holds them, the finally below zeroes them.
                    var passwordForSync: CharArray? = null
                    var secretKeyForSync: ByteArray? = null
                    var syncSecrets: SyncSecrets? = null
                    try {
                        val kdfVersion = authPrefs.getInt(SP_KDF_VERSION, KDF_PBKDF2)
                        val verifier = readPasswordVerifier()
                        secretKey = unwrapSecretKeyIfEnabled()
                        val passwordCheckKey = checkMasterPassword(password, kdfVersion, verifier, secretKey)

                        // Both stored copies of the vault key, opened only now that the check
                        // has passed, so that no failure of theirs can read as a wrong
                        // password. Neither open creates a Keystore key. A password copy
                        // beside a PBKDF2 check is not read: only the key of an Argon2id
                        // check seals one.
                        val passwordCopy = if (kdfVersion == KDF_PBKDF2) {
                            null
                        } else {
                            vaultKeyCopies.openPasswordCopy(passwordCheckKey)
                        }
                        val quickCopy = vaultKeyCopies.openQuickCopy()
                        // When the vault is open already, it keeps the key it holds. A copy
                        // that opened to another key stops the unlock here, before anything
                        // is saved, deleted or put in a holder.
                        val chosen = chooseVaultKey(passwordCopy, quickCopy)

                        // What an older or damaged vault lacks, and the removal of a quick copy
                        // that PIN and biometric unlock no longer use, in one save that never
                        // fails the unlock. The upgrade of a PBKDF2 check derives from the
                        // caller's password array itself: the derivations read it and never
                        // zero it.
                        saveUnlockRepairs(password, secretKey, kdfVersion, verifier, passwordCheckKey, chosen)

                        // The vault opens only now, after every step that can fail. The
                        // Secret Key holder comes first because it throws on a key of the
                        // wrong length, and setKey cannot throw: the unlock either fails
                        // with nothing opened or opens both. The rest of the session reads
                        // the Secret Key from the holder for V5 backups and the Emergency
                        // Kit. A vault that was open already keeps its key.
                        if (secretKey != null) putInSecretKeyHolder(secretKey, chosen.alreadyOpen)
                        if (!chosen.alreadyOpen) keyHolder.setKey(chosen.vaultKey)

                        // What a sync needs is taken here, while the lock is held: a copy of
                        // the password and a copy of the Secret Key read above. The sync
                        // itself starts only after the lock is released (see startSync).
                        //
                        // Nothing is taken while the guard is latched: a save failed in
                        // this process, perhaps the save of this unlock, and the backup a
                        // sync writes replaces the previous one, so syncing waits for a
                        // restart.
                        if (!guard.latched) {
                            passwordForSync = password.copyOf()
                            secretKeyForSync = secretKey?.copyOf()
                            syncSecrets = SyncSecrets(passwordForSync, secretKeyForSync)
                        }
                        syncSecrets
                    } finally {
                        password.fill(' ')
                        secretKey?.fill(0)
                        if (syncSecrets == null) {
                            passwordForSync?.fill(' ')
                            secretKeyForSync?.fill(0)
                        }
                    }
                }
                // LAST, and only once the lock has been given back: the sync engine is
                // never called under the auth lock. The user sees the unlock succeed
                // immediately and the sync runs in the background.
                if (forSync != null) startSync(forSync)
            }
        }

    /**
     * The copies a master-password unlock takes for the sync engine while it holds the
     * auth lock: the password and, when Secret Key is enabled, the SK bytes. Whoever
     * holds this object owns both buffers, until [SyncEngine.maybeTriggerSync] has
     * returned with them, which gives them to the engine, or [zero] has run.
     */
    private class SyncSecrets(val password: CharArray, val secretKey: ByteArray?) {
        fun zero() {
            password.fill(' ')
            secretKey?.fill(0)
        }
    }

    /**
     * Starts the sync of a master-password unlock that has succeeded and has given the
     * auth lock back: nothing here runs under that lock. The engine starts its own
     * coroutine and returns at once, and once that call has returned the engine owns both
     * buffers of [secrets] and zeroes both on every path: whether or not it syncs, when
     * its read of the sync preferences fails, and when a vault lock cancels the coroutine
     * before it starts or during that read (SyncEngineImpl.maybeTriggerSync).
     *
     * No sync starts while the guard is latched. The unlock read the latch under the
     * lock, but a save may have failed since, so it is read again here, where the sync
     * would start. When the guard is latched by now, this zeroes both buffers itself.
     *
     * The vault is open by now, so nothing here may fail the unlock. An engine that
     * throws has not taken the buffers: SyncEngineImpl.maybeTriggerSync creates its
     * coroutine without starting it, and starting it is the last thing it does that can
     * throw. When the dispatcher cannot start the coroutine, kotlinx-coroutines completes
     * that coroutine with the failure and then rethrows it, and from then on the block,
     * where the engine zeroes the buffers, no longer starts. Nothing else will zero them
     * then, so this does, whatever was thrown. An Exception is logged by its class name
     * and goes no further; an Error still propagates.
     *
     * With SyncEngineImpl that catch is a safeguard only. Dispatchers.IO refuses a
     * coroutine only once it was shut down, which 1Key never does, though starting a
     * thread for it can still fail. And kotlinx-coroutines hands a failed start to the
     * thread's uncaught exception handler before it rethrows the failure, because the
     * application scope has no handler of its own; on Android that ends the process
     * before the failure reaches this function. That also rules out a race between this
     * zeroing and the block: Dispatchers.IO queues the block before it starts a thread,
     * so a thread that is already running could start the block before the failure
     * completes the coroutine. The catch keeps the result true to the open vault for an
     * engine that throws without that.
     */
    private fun startSync(secrets: SyncSecrets) {
        if (guard.latched) {
            secrets.zero()
            return
        }
        var handedOver = false
        try {
            syncEngine.maybeTriggerSync(secrets.password, secrets.secretKey)
            handedOver = true
        } catch (e: Exception) {
            Log.w(TAG, "Sync not started: ${e.javaClass.simpleName}")
        } finally {
            if (!handedOver) secrets.zero()
        }
    }

    /**
     * Opens the vault after the biometric prompt that the caller showed has passed. Under the
     * auth lock, in this order: the open of the stored vault key, and when the vault is open
     * already its comparison with the key held ([requireSameKeyIfOpen]); the Secret Key goes
     * into its holder, best effort ([loadSecretKeyIntoHolderIfEnabled]); and last the vault
     * opens ([VaultKeyHolder.setKey]). A vault that was open already keeps the key it holds
     * and is not opened again.
     *
     * So an unlock of a locked vault either fails with nothing opened, or opens the vault and
     * succeeds: once the vault is open, nothing can turn the result into an error. Only an
     * Error can still reach the caller then, as a throw.
     */
    override suspend fun unlockWithBiometric(): AppResult<Unit> = runCatchingResult {
        migrationComplete.await()
        guard.mutex.withLock {
            refuseWhileFailedClosed()
            val vaultKey = unwrapStoredKey()
            val alreadyOpen = requireSameKeyIfOpen(vaultKey)
            loadSecretKeyIntoHolderIfEnabled(alreadyOpen)
            if (!alreadyOpen) keyHolder.setKey(vaultKey)
        }
    }

    /**
     * Whether the vault is open already, and when it is, a check that the key it holds has the
     * bytes of [vaultKey], the key that a stored copy of the vault key has just opened to. An
     * unlock can run while the vault is open: Settings and Backup check the master password
     * that way, and the Lock screen and the autofill screens can ask for an unlock while
     * another screen has opened the vault. Such an unlock keeps the key that is open, which
     * code that reads the vault may be using, and never replaces it, not even with the same
     * bytes. A stored copy that opened to another key can then never take the place of the
     * key that the open vault reads and saves its entries with.
     *
     * The keys are compared in a time that depends on their lengths only, and their bytes are
     * not handed out ([VaultKeyHolder.compareWithHeldKey]).
     *
     * @return true when the vault is open with the bytes of [vaultKey], false when no key is
     *   held.
     * @throws AuthFailure.StoredCopyMismatch when the vault is open with another key. Each
     *   unlock asks right after a stored copy opened and before it saves, deletes or puts
     *   anything in a holder, so an unlock that this stops changes nothing, and the vault
     *   stays open with the key it holds.
     */
    private fun requireSameKeyIfOpen(vaultKey: javax.crypto.SecretKey): Boolean =
        when (keyHolder.compareWithHeldKey(vaultKey)) {
            HeldKeyComparison.NO_KEY_HELD -> false
            HeldKeyComparison.SAME -> true
            HeldKeyComparison.DIFFERENT -> throw AuthFailure.StoredCopyMismatch()
        }

    /**
     * Puts [secretKey], which an unlock has read, in its holder. When the unlock is about to
     * open the vault ([vaultAlreadyOpen] false), the holder gets it right before
     * [VaultKeyHolder.setKey], and a key of the wrong length throws before anything is open.
     *
     * When the vault was open already, the unlock does not open it again, so a lock since the
     * comparison with the key held ([requireSameKeyIfOpen]) stays in force, and the Secret Key
     * must not end up in the holder of the vault it locked: the holder gets it only while the
     * vault is open. [lock], which does not wait for the auth lock, clears the Secret Key
     * holder first and then marks the vault locked ([VaultKeyHolder.isUnlocked] turns false).
     * If a lock marked the vault locked before the first check, nothing goes in; if it marks
     * it locked between the two checks, the second check finds that and clears the holder; if
     * it clears the holder after [SecretKeyHolder.setBytes], that clear zeroes this Secret
     * Key. Only a lock on another thread whose clear comes before setBytes and whose mark
     * comes after the second check would leave the Secret Key held. A Secret Key enable or
     * rotate makes the same two checks (holdNewSecretKeyWhileUnlocked).
     */
    private fun putInSecretKeyHolder(secretKey: ByteArray, vaultAlreadyOpen: Boolean) {
        if (!vaultAlreadyOpen) {
            secretKeyHolder.setBytes(secretKey)
            return
        }
        if (!keyHolder.isUnlocked.value) return
        secretKeyHolder.setBytes(secretKey)
        if (!keyHolder.isUnlocked.value) secretKeyHolder.clear()
    }

    /**
     * Puts the Secret Key in its holder, when Secret Key is enabled on this device, for a PIN or
     * biometric unlock: right before the unlock opens the vault, or, when it found the vault
     * open already ([vaultAlreadyOpen]), only while the vault stays open
     * ([putInSecretKeyHolder]). The rest of the session reads it from there, as the Emergency
     * Kit and the encrypted backup export do. It comes before the open, as in the
     * master-password unlock: a lock that follows the open at once, such as the auto-lock of a
     * vault that opens in the background, then clears it with the vault key.
     *
     * Best effort: every step that can fail the unlock has passed by now, so a Secret Key
     * that cannot be read, or that the holder refuses, does not fail the unlock. The holder
     * then does not get it, the vault opens, or stays open, all the same, and the failure is
     * logged by its class name only; an Error still propagates. When Secret Key is enabled but
     * the wrapper holds no key, the holder does not get one either, and nothing is logged, as
     * before. The bytes read are zeroed on every path; the holder keeps a copy of its own.
     */
    private fun loadSecretKeyIntoHolderIfEnabled(vaultAlreadyOpen: Boolean) {
        var secretKey: ByteArray? = null
        try {
            secretKey = unwrapSecretKeyIfEnabled() ?: return
            putInSecretKeyHolder(secretKey, vaultAlreadyOpen)
        } catch (e: Exception) {
            Log.w(TAG, "Secret Key not loaded: ${e.javaClass.simpleName}")
        } finally {
            secretKey?.fill(0)
        }
    }

    // ── The copies of the vault key in a master-password unlock ───────────────

    /**
     * The vault key that a master-password unlock goes on with, and what its copies gave.
     *
     * @property vaultKey the vault key; the key held when the vault was open already.
     * @property alreadyOpen whether the vault was open already, with the bytes of [vaultKey].
     * @property passwordCopy what the password copy gave; null when it was not read, beside a
     *   PBKDF2 check.
     * @property quickCopy what the quick copy gave.
     * @property passwordCopyMatched whether the password copy opened in this unlock, to
     *   [vaultKey].
     * @property copiesDiffer whether the two copies opened to different keys. [vaultKey] is
     *   then the quick copy's, and the unlock saves nothing.
     */
    private class ChosenVaultKey(
        val vaultKey: javax.crypto.SecretKey,
        val alreadyOpen: Boolean,
        val passwordCopy: CopyOpen?,
        val quickCopy: QuickCopyOpen,
        val passwordCopyMatched: Boolean,
        val copiesDiffer: Boolean,
    )

    /**
     * Chooses the vault key of a master-password unlock from what [passwordCopy] and
     * [quickCopy] gave:
     *  - When the vault is open already, every copy that opened must hold the key it holds,
     *    which it keeps ([requireSameKeyIfOpen]). When no copy opened, the key held is the
     *    vault key, so an open vault whose copies all fail to open stays open.
     *  - Two copies that opened to the same key give that key, and one copy that opened gives
     *    its key.
     *  - Two copies that opened to different keys give the quick copy's, the copy that every
     *    unlock used before the password copy existed, and the unlock saves nothing.
     *  - When no copy opened and no key is held, the unlock fails with the text it has always
     *    given when the Keystore key of the quick copy in use is not found: the upgraded
     *    key's text when ks_upgraded names it, otherwise the legacy key's.
     *
     * @throws AuthFailure.StoredCopyMismatch when the vault is open with another key than a
     *   copy that opened. Nothing has been saved, deleted or put in a holder then.
     */
    private fun chooseVaultKey(passwordCopy: CopyOpen?, quickCopy: QuickCopyOpen): ChosenVaultKey {
        val fromPassword = (passwordCopy as? CopyOpen.Opened)?.key
        val fromQuick = quickCopy.opened?.key
        if (fromPassword != null && fromQuick != null && !vaultKeyCopies.sameKey(fromPassword, fromQuick)) {
            // The key held can be at most one of the two, so an open vault stops here.
            if (keyHolder.compareWithHeldKey(fromQuick) != HeldKeyComparison.NO_KEY_HELD) {
                throw AuthFailure.StoredCopyMismatch()
            }
            Log.w(TAG, "The password copy and the quick copy opened to different keys: the quick copy's is used")
            return ChosenVaultKey(
                vaultKey = fromQuick,
                alreadyOpen = false,
                passwordCopy = passwordCopy,
                quickCopy = quickCopy,
                passwordCopyMatched = false,
                copiesDiffer = true,
            )
        }
        val opened = fromPassword ?: fromQuick
        if (opened != null) {
            return ChosenVaultKey(
                vaultKey = opened,
                alreadyOpen = requireSameKeyIfOpen(opened),
                passwordCopy = passwordCopy,
                quickCopy = quickCopy,
                passwordCopyMatched = fromPassword != null,
                copiesDiffer = false,
            )
        }
        val held = try {
            keyHolder.requireKey()
        } catch (_: VaultLockedException) {
            null
        }
        if (held != null) {
            Log.w(TAG, "No stored copy of the vault key opened: the open vault keeps the key it holds")
            return ChosenVaultKey(
                vaultKey = held,
                alreadyOpen = true,
                passwordCopy = passwordCopy,
                quickCopy = quickCopy,
                passwordCopyMatched = false,
                copiesDiffer = false,
            )
        }
        error(
            if (quickCopy.referencedPair == QuickPair.V2) {
                "V2 Keystore key not found - vault may need repair"
            } else {
                "Keystore key not found - vault may need repair"
            },
        )
    }

    /** What the save of a master-password unlock changes, as its log line names it. */
    private enum class UnlockRepair {
        /** A PBKDF2 password check moved to Argon2id, with a new password copy. */
        PASSWORD_CHECK_UPGRADED,

        /** A password copy sealed again in place of one that was missing or clearly broken. */
        PASSWORD_COPY_SEALED,

        /** A quick copy sealed again in place of one that was missing or clearly broken. */
        QUICK_COPY_SEALED,

        /** The quick copy moved from the legacy Keystore key to the upgraded one. */
        QUICK_COPY_MOVED,

        /** The whole quick copy removed, as PIN and biometric unlock are both off ([planQuickCopyRemoval]). */
        QUICK_COPY_REMOVED,
    }

    /**
     * What one guarded save is to store, as [planUnlockRepairs] planned it.
     *
     * @property changes the changes to save.
     * @property repairs what the changes are, as the log line of the save names them.
     * @property retiredPairs the pairs of the quick copy whose Keystore aliases the save stops
     *   using, for the deletes after a save that succeeded ([deleteRetiredKeys]); empty when it
     *   stops using none.
     */
    private class PlannedRepairs(
        val changes: AuthChanges,
        val repairs: List<UnlockRepair>,
        val retiredPairs: List<QuickPair>,
    )

    /**
     * Plans, for one guarded save, what [vault] showed that an older or damaged vault lacks,
     * and the removal of a quick copy that PIN and biometric unlock no longer use. Plans
     * nothing while the guard is latched, or when the two copies opened to different keys:
     *  - A PBKDF2 password check moves to Argon2id, with a new password copy and the boot
     *    stamp of this save ([upgradedPasswordCheck]).
     *  - Beside any other check, a password copy that is missing or clearly broken is sealed
     *    again with [passwordCheckKey], with the boot stamp of this save
     *    ([resealedPasswordCopy]).
     *  - The quick copy changes only in an operation in which the password copy opened to the
     *    vault key ([planQuickCopy]). [biometricTurningOn] is true when the operation turns
     *    biometric unlock on ([enableBiometricUnlock]), and that setting then counts as on.
     *
     * A step that fails is left out, and logged by its class name.
     *
     * @return what to save; null when there is nothing to save.
     */
    private suspend fun planUnlockRepairs(
        password: CharArray,
        secretKey: ByteArray?,
        kdfVersion: Int,
        verifier: PasswordVerifier,
        passwordCheckKey: javax.crypto.SecretKey,
        vault: ChosenVaultKey,
        biometricTurningOn: Boolean,
    ): PlannedRepairs? {
        if (guard.latched || vault.copiesDiffer) return null
        val changes = AuthChanges()
        val repairs = mutableListOf<UnlockRepair>()
        planPasswordCopy(password, secretKey, kdfVersion, verifier, passwordCheckKey, vault, changes, repairs)
        val retiredPairs = if (vault.passwordCopyMatched) {
            planQuickCopy(vault, changes, repairs, biometricTurningOn)
        } else {
            emptyList()
        }
        if (repairs.isEmpty()) return null
        return PlannedRepairs(changes, repairs, retiredPairs)
    }

    /**
     * Puts in [changes] the password copy that [vault] showed to be due, when one can be made,
     * and adds what it did to [repairs]. For [planUnlockRepairs], and for the PIN removal
     * ([removePinWithPassword]), which repairs the password copy alone:
     *  - A PBKDF2 password check moves to Argon2id, with a new password copy and the boot
     *    stamp of this save ([upgradedPasswordCheck]).
     *  - Beside any other check, a password copy that is missing or clearly broken is sealed
     *    again with [passwordCheckKey], with the boot stamp of this save
     *    ([resealedPasswordCopy]).
     *
     * A step that fails puts nothing in [changes], and is logged by its class name.
     */
    private fun planPasswordCopy(
        password: CharArray,
        secretKey: ByteArray?,
        kdfVersion: Int,
        verifier: PasswordVerifier,
        passwordCheckKey: javax.crypto.SecretKey,
        vault: ChosenVaultKey,
        changes: AuthChanges,
        repairs: MutableList<UnlockRepair>,
    ) {
        if (kdfVersion == KDF_PBKDF2) {
            val material = upgradedPasswordCheck(password, secretKey, vault.vaultKey)
            if (material != null) {
                changes.putString(SP_PASSWORD_VERIFIER, material.verifier)
                    .putInt(SP_KDF_VERSION, KDF_ARGON2ID)
                    .putString(SP_VK_PW_SINCE, bootStamp.now())
                vaultKeyCopies.putPasswordCopy(changes, material.passwordCopy)
                repairs += UnlockRepair.PASSWORD_CHECK_UPGRADED
            }
        } else if (vault.passwordCopy?.isAbsentOrClearlyBroken() == true) {
            val passwordCopy = resealedPasswordCopy(kdfVersion, verifier, passwordCheckKey, vault.vaultKey)
            if (passwordCopy != null) {
                vaultKeyCopies.putPasswordCopy(changes, passwordCopy)
                changes.putString(SP_VK_PW_SINCE, bootStamp.now())
                repairs += UnlockRepair.PASSWORD_COPY_SEALED
            }
        }
    }

    /**
     * Saves, in one guarded save, what [planUnlockRepairs] plans for a master-password unlock.
     *
     * Never fails the unlock. A save that fails leaves the store as it was, latches the guard
     * and deletes no key, and the unlock goes on with [vault]'s key. After a save that
     * succeeded, the Keystore aliases that it stopped using are deleted ([deleteRetiredKeys]),
     * and what it did to the quick copy is reported ([reportQuickCopyChange]).
     *
     * Nothing suspends after the save, here or in the unlock before the vault opens, so no
     * cancellation can come between the save, the deletes and the open.
     */
    private suspend fun saveUnlockRepairs(
        password: CharArray,
        secretKey: ByteArray?,
        kdfVersion: Int,
        verifier: PasswordVerifier,
        passwordCheckKey: javax.crypto.SecretKey,
        vault: ChosenVaultKey,
    ) {
        val planned = planUnlockRepairs(
            password, secretKey, kdfVersion, verifier, passwordCheckKey, vault, biometricTurningOn = false,
        ) ?: return

        val saved = try {
            guard.commit(planned.changes)
        } catch (e: Exception) {
            Log.w(TAG, "The unlock's save was refused: ${e.javaClass.simpleName}")
            false
        }
        Log.i(TAG, "Unlock save ${if (saved) "done" else "failed"}: ${planned.repairs.joinToString { it.name }}")
        if (saved) {
            deleteRetiredKeys(planned.retiredPairs)
            reportQuickCopyChange(planned.repairs)
        }
    }

    /**
     * Deletes the Keystore alias of each of [pairs], which a save that succeeded stopped
     * using, while the guard is clear; does nothing when [pairs] is empty. A delete that fails
     * is only logged, by the class name of its failure, and that alias then wraps nothing that
     * the store refers to.
     */
    private fun deleteRetiredKeys(pairs: List<QuickPair>) {
        if (pairs.isEmpty() || !mayDeleteVaultKeys()) return
        for (pair in pairs) {
            runCatching { crypto.deleteKeystoreKey(pair.alias) }
                .onFailure {
                    val which = if (pair == QuickPair.V1) "Legacy" else "Upgraded"
                    Log.w(TAG, "$which vault key delete failed: ${it.javaClass.simpleName}")
                }
        }
    }

    /**
     * A password check for kdf_version 1, made with Argon2id from [password] and, when it is
     * not null, [secretKey], with a new salt and the Standard parameters, together with a
     * password copy of [vaultKey] ([VaultKeyCopies.buildPasswordMaterial]); null when that
     * fails. For a vault whose check is still PBKDF2's, which never has a Secret Key. An
     * OutOfMemoryError is caught around this derivation only: a phone that cannot run it
     * keeps the PBKDF2 check and still opens.
     */
    private fun upgradedPasswordCheck(
        password: CharArray,
        secretKey: ByteArray?,
        vaultKey: javax.crypto.SecretKey,
    ): PasswordMaterial? {
        val spec = PasswordCopySpec.forParams(KDF_ARGON2ID, KdfPreset.STANDARD.toKdfParams())
        return try {
            vaultKeyCopies.buildPasswordMaterial(password, secretKey, spec, vaultKey)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "The password check was not upgraded: ${e.javaClass.simpleName}")
            null
        } catch (e: Exception) {
            Log.w(TAG, "The password check was not upgraded: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * A new password copy of [vaultKey] for a vault whose check stays as it is: sealed with
     * [passwordCheckKey], the key that has just opened [verifier], and proven against the KDF
     * values stored for [kdfVersion] ([VaultKeyCopies.sealPasswordCopyOnly]); null when that
     * fails.
     */
    private fun resealedPasswordCopy(
        kdfVersion: Int,
        verifier: PasswordVerifier,
        passwordCheckKey: javax.crypto.SecretKey,
        vaultKey: javax.crypto.SecretKey,
    ): String? = try {
        val spec = PasswordCopySpec.forParams(kdfVersion, paramsForKdfVersion(kdfVersion))
        vaultKeyCopies.sealPasswordCopyOnly(passwordCheckKey, verifier.encoded, spec, vaultKey)
    } catch (e: Exception) {
        Log.w(TAG, "The password copy was not sealed again: ${e.javaClass.simpleName}")
        null
    }

    /**
     * Puts in [changes] what a master-password unlock, or turning on biometric unlock
     * ([enableBiometricUnlock]), does to the quick copy, when it does anything, and adds what it
     * did to [repairs]. Only for an operation in which the password copy opened to [vault]'s key:
     * besides sign-up and a PIN set that finds neither pair stored ([setupPin]), only such an
     * operation may generate a Keystore key under the alias of the quick copy, which destroys
     * any key there. While PIN or biometric unlock is on, biometric unlock counting as on when
     * [biometricTurningOn], and neither setting failed to read ([readQuickSignals]):
     *  - A quick copy that is missing or clearly broken is sealed again
     *    ([QuickSealMode.STRICT]).
     *  - A quick copy on the legacy key moves to the upgraded key on API 28+, once the
     *    password copy is from an earlier boot ([passwordCopyFromAnEarlierBoot]): the upgraded
     *    pair with ks_upgraded naming it, and the legacy pair removed. The move seals with the
     *    upgraded key only ([QuickSealMode.UPGRADE]), never with the legacy key, which the
     *    copy being moved still needs: on API 26-30 a get-or-create of that key can replace
     *    it. When no upgraded copy can be made, nothing moves.
     *
     * While both settings are off, as a master-password unlock reads them, the whole quick copy
     * is removed ([planQuickCopyRemoval]) once the password copy is from an earlier boot and the
     * quick copy opened to the same key or never opens again ([openedOrClearlyBroken]). A
     * setting that cannot be read keeps the quick copy as it is.
     *
     * The settings are read only when the copies show that a quick copy is due or may go.
     *
     * @return the pairs whose Keystore aliases the save stops using, for the deletes after that
     *   save: the legacy pair when it moves the quick copy off it, both pairs when it removes the
     *   quick copy; otherwise none.
     */
    private suspend fun planQuickCopy(
        vault: ChosenVaultKey,
        changes: AuthChanges,
        repairs: MutableList<UnlockRepair>,
        biometricTurningOn: Boolean,
    ): List<QuickPair> {
        val quickCopy = vault.quickCopy
        val pair = quickCopy.referencedPair ?: return emptyList()
        val reseal = quickCopy.referenced.isAbsentOrClearlyBroken()
        val onTheLegacyKey = !reseal && pair == QuickPair.V1 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        // A turn-on of biometric unlock counts that setting as on, so it never removes the quick copy.
        val mayGoByItsCopies = !biometricTurningOn && quickCopy.openedOrClearlyBroken()
        val fromAnEarlierBoot = (onTheLegacyKey || mayGoByItsCopies) && passwordCopyFromAnEarlierBoot()
        val move = onTheLegacyKey && fromAnEarlierBoot
        val mayGo = mayGoByItsCopies && fromAnEarlierBoot
        if (!reseal && !move && !mayGo) return emptyList()
        val signals = readQuickSignals(biometricTurningOn)
        if (mayGo && signals.bothOff) return planQuickCopyRemoval(changes, repairs)
        if (!(reseal || move) || !signals.allowNewQuickCopy) return emptyList()
        val sealed = try {
            vaultKeyCopies.sealQuickCopy(vault.vaultKey, if (move) QuickSealMode.UPGRADE else QuickSealMode.STRICT)
        } catch (e: Exception) {
            Log.w(TAG, "No quick copy was sealed: ${e.javaClass.simpleName}")
            return emptyList()
        }
        vaultKeyCopies.putQuickCopy(changes, sealed)
        if (!move) {
            repairs += UnlockRepair.QUICK_COPY_SEALED
            return emptyList()
        }
        changes.remove(QuickPair.V1.ciphertextKey).remove(QuickPair.V1.ivKey)
        repairs += UnlockRepair.QUICK_COPY_MOVED
        return listOf(QuickPair.V1)
    }

    /**
     * For a PIN removal ([removePinWithPassword]), whose save turns PIN unlock off: puts in
     * [changes] the removal of the whole quick copy ([planQuickCopyRemoval]) when biometric
     * unlock is off too, as read from the DataStore ([readBiometricSignal]), the password copy
     * opened in this operation to the vault key and is from an earlier boot
     * ([passwordCopyFromAnEarlierBoot]), and the quick copy opened to the same key or never
     * opens again ([openedOrClearlyBroken]). The setting is read only once the copies show
     * that, and a setting that cannot be read keeps the quick copy as it is.
     *
     * @return both pairs when the save removes the quick copy, for the deletes after that save;
     *   otherwise none.
     */
    private suspend fun planQuickCopyRemovalWithThePin(
        vault: ChosenVaultKey,
        changes: AuthChanges,
        repairs: MutableList<UnlockRepair>,
    ): List<QuickPair> {
        // The password copy opened to the vault key only when the two copies agree.
        if (!vault.passwordCopyMatched || !vault.quickCopy.openedOrClearlyBroken()) return emptyList()
        if (!passwordCopyFromAnEarlierBoot() || readBiometricSignal() != QuickSignal.OFF) return emptyList()
        return planQuickCopyRemoval(changes, repairs)
    }

    /**
     * Puts in [changes] the removal of the whole quick copy, both pairs and ks_upgraded, and adds
     * it to [repairs]. Only for an operation that found PIN and biometric unlock both off, or
     * turns the last of them off, and whose password copy, durable from an earlier boot, opened
     * to the vault key: that copy then still opens the vault, and the quick copy held the same
     * key or never opens again.
     *
     * @return both pairs: once the save has succeeded, their Keystore aliases wrap nothing that
     *   the store refers to.
     */
    private fun planQuickCopyRemoval(changes: AuthChanges, repairs: MutableList<UnlockRepair>): List<QuickPair> {
        vaultKeyCopies.removeQuickCopy(changes)
        repairs += UnlockRepair.QUICK_COPY_REMOVED
        return QuickPair.entries
    }

    /**
     * Whether this quick copy may go as far as it shows: it opened, from either pair, which
     * holds the key of the password copy when both opened ([chooseVaultKey]), or a pair of it is
     * stored and each pair is missing or clearly broken, so that it never opens again. A pair
     * that failed for a reason that may pass keeps it, and so does a ks_upgraded that could not
     * be read; with neither pair stored there is nothing to remove.
     */
    private fun QuickCopyOpen.openedOrClearlyBroken(): Boolean {
        if (opened != null) return true
        val other = other ?: return false
        return referenced.isAbsentOrClearlyBroken() && other.isAbsentOrClearlyBroken() &&
            (referenced is CopyOpen.Broken || other is CopyOpen.Broken)
    }

    /**
     * Whether the password copy was stored, or last sealed from another copy, in an earlier
     * boot than this one: its boot stamp, vk_pw_since, against this moment
     * ([BootStamp.isLaterBoot]). False when there is no stamp or it cannot be read.
     */
    private fun passwordCopyFromAnEarlierBoot(): Boolean {
        val since = try {
            authPrefs.getString(SP_VK_PW_SINCE, null)
        } catch (e: Exception) {
            Log.w(TAG, "The boot stamp of the password copy could not be read: ${e.javaClass.simpleName}")
            null
        }
        return since != null && bootStamp.isLaterBoot(since)
    }

    /** A quick unlock setting as a master-password unlock read it. */
    private enum class QuickSignal { ON, OFF, UNKNOWN }

    /** The two quick unlock settings as a master-password unlock read them. */
    private class QuickSignals(val pin: QuickSignal, val biometric: QuickSignal) {
        /** Whether a new quick copy may be made: one setting is on, and neither is unknown. */
        val allowNewQuickCopy: Boolean
            get() = pin != QuickSignal.UNKNOWN && biometric != QuickSignal.UNKNOWN &&
                (pin == QuickSignal.ON || biometric == QuickSignal.ON)

        /** Whether both settings were read, and both are off. */
        val bothOff: Boolean
            get() = pin == QuickSignal.OFF && biometric == QuickSignal.OFF
    }

    /**
     * Reads the two quick unlock settings. PIN unlock is on while the auth store holds a PIN
     * check. Biometric unlock is as [readBiometricSignal] reads it, except when
     * [biometricTurningOn]: the operation turns biometric unlock on, so it is on and the
     * DataStore is not read. A setting whose read throws is UNKNOWN, and the failure is logged
     * by its class name.
     */
    private suspend fun readQuickSignals(biometricTurningOn: Boolean): QuickSignals {
        val pin = try {
            if (authPrefs.contains(SP_PIN_HASH)) QuickSignal.ON else QuickSignal.OFF
        } catch (e: Exception) {
            Log.w(TAG, "The PIN setting could not be read: ${e.javaClass.simpleName}")
            QuickSignal.UNKNOWN
        }
        if (biometricTurningOn) return QuickSignals(pin, QuickSignal.ON)
        return QuickSignals(pin, readBiometricSignal())
    }

    /**
     * Reads the biometric setting. Biometric unlock is on while the DataStore says so, read
     * from the DataStore itself: the snapshot that AppPreferencesRepositoryImpl keeps starts out
     * empty, which would read as off. A read that throws gives UNKNOWN, and the failure is
     * logged by its class name.
     */
    private suspend fun readBiometricSignal(): QuickSignal = try {
        if (dataStore.data.first()[KEY_BIOMETRIC_ENABLED] == true) QuickSignal.ON else QuickSignal.OFF
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "The biometric setting could not be read: ${e.javaClass.simpleName}")
        QuickSignal.UNKNOWN
    }

    /**
     * Reports whether the vault is master-password-only ([reportPasswordOnly]): set up, with no
     * entry of either pair of the quick copy stored, and PIN and biometric unlock both off as
     * [readQuickSignals] reads them. So it never reports true while a stored quick copy could
     * open the vault key, nor while PIN or biometric unlock is on: a setting that cannot be read
     * is UNKNOWN, and a store that cannot be read reports false. Called under the auth lock
     * after what can turn the state on: the start, a switch-off of biometric unlock and a
     * removal of the PIN. A master-password unlock that removes the quick copy reports true
     * itself ([reportQuickCopyChange]), and what can only turn the state off reports false
     * itself, each right after its save.
     */
    private suspend fun reportPasswordOnlyState() {
        val noQuickCopy = try {
            authPrefs.getBoolean(SP_SETUP_COMPLETE, false) && !quickCopyEntryStored()
        } catch (e: Exception) {
            Log.w(TAG, "The quick copy entries could not be read: ${e.javaClass.simpleName}")
            false
        }
        val passwordOnly = noQuickCopy && readQuickSignals(biometricTurningOn = false).bothOff
        reportPasswordOnly(passwordOnly)
    }

    /**
     * Whether the quick copy waits for a later master-password unlock to remove it: an entry of
     * either pair of it is still stored, and PIN and biometric unlock are both off as
     * [readQuickSignals] reads them. For the result of a turn-off of biometric unlock or of a
     * removal of the PIN, under the auth lock after its save. The settings are read only while
     * an entry is stored. [AuthRepository.QuickCopyRemoval.NONE_PENDING] also when the store or
     * a setting cannot be read, so that the user is never told that quick unlock is off while
     * it may be on.
     */
    private suspend fun quickCopyRemovalAfterTurnOff(): AuthRepository.QuickCopyRemoval {
        val stored = try {
            quickCopyEntryStored()
        } catch (e: Exception) {
            Log.w(TAG, "The quick copy entries could not be read: ${e.javaClass.simpleName}")
            false
        }
        return if (stored && readQuickSignals(biometricTurningOn = false).bothOff) {
            AuthRepository.QuickCopyRemoval.PENDING
        } else {
            AuthRepository.QuickCopyRemoval.NONE_PENDING
        }
    }

    /** Whether the auth store holds an entry of either pair of the quick copy. Throws when it cannot be read. */
    private fun quickCopyEntryStored(): Boolean =
        QuickPair.entries.any { authPrefs.contains(it.ciphertextKey) || authPrefs.contains(it.ivKey) }

    /**
     * Reports what a save that succeeded did to the quick copy ([repairs]), without suspending:
     * false after it sealed or moved the quick copy, as a pair of it is then stored; true after
     * it removed the whole quick copy, which a save does only in an operation whose password
     * copy opened the vault and which found PIN and biometric unlock both off, or turned the
     * last of them off ([planQuickCopyRemoval]).
     */
    private fun reportQuickCopyChange(repairs: List<UnlockRepair>) {
        when {
            UnlockRepair.QUICK_COPY_REMOVED in repairs -> reportPasswordOnly(true)
            UnlockRepair.QUICK_COPY_SEALED in repairs || UnlockRepair.QUICK_COPY_MOVED in repairs ->
                reportPasswordOnly(false)
        }
    }

    /** Whether a copy of the vault key is missing or clearly broken: the only kind that may be sealed again. */
    private fun CopyOpen.isAbsentOrClearlyBroken(): Boolean =
        this is CopyOpen.Absent || (this is CopyOpen.Broken && clearly)

    // ── Change password ───────────────────────────────────────────────────────

    /**
     * Changes the master password. Under the auth lock, in this order: a new password equal
     * to the old one is refused before any key work, and so is any change while the guard is
     * latched; the old password is checked, with the one read of the Secret Key that this
     * change makes when the vault has one; the vault key comes from the two stored copies of
     * it and the key held, which must all agree ([vaultKeyForPasswordChange]); the new
     * password check and a new password copy of the vault key come from one derivation of K
     * from the new password, with that Secret Key when there is one and with the Argon2id
     * parameters of the new kdf_version, and both are proven before they are handed out
     * ([VaultKeyCopies.buildPasswordMaterial]); then one guarded save stores the two with that
     * kdf_version, and with the boot stamp of the save when the vault key did not come from
     * the password copy. Only after that save does the vault version move. The quick copy
     * stays as it is.
     *
     * A change that fails before its save saves nothing, and a save that fails was undone in
     * memory, so either way the old password stays the master password and the vault version
     * does not move. Only an old password that the stored password check does not accept fails
     * with [AuthFailure.WrongMasterPassword].
     *
     * Zeroes both passwords on every path once the lock is held, except when the read of the
     * stored kdf_version throws: both then stay the caller's. Zeroes the Secret Key it read on
     * every path.
     */
    override suspend fun changePassword(oldPassword: CharArray, newPassword: CharArray): AppResult<Unit> =
        withContext(Dispatchers.Default) {
            runCatchingResult {
                migrationComplete.await()
                guard.mutex.withLock {
                    // Refuse a no-op change before doing any KDF work. The UI also blocks
                    // submitting when current and new match, but defense in depth keeps any
                    // future entry point that bypasses the UI honest. Zero both arrays before
                    // throwing so the password material has the shortest possible lifetime.
                    if (oldPassword.contentEquals(newPassword)) {
                        oldPassword.fill(' ')
                        newPassword.fill(' ')
                        error("Your new password must be different from your current password.")
                    }

                    val kdfVersion = authPrefs.getInt(SP_KDF_VERSION, KDF_PBKDF2)
                    // The one read of the Secret Key in this change; null when the vault has
                    // none. The check of the old password, the new password check and the new
                    // password copy all use it: a check or copy made from the password alone
                    // would not open in the next unlock, which mixes the Secret Key in. The
                    // finally below zeroes it on every path.
                    var secretKey: ByteArray? = null
                    try {
                        // Refused while the guard is latched, before any KDF work; the
                        // finally block still zeroes both passwords.
                        guard.requireWritable()
                        val verifier = readPasswordVerifier()
                        secretKey = unwrapSecretKeyIfEnabled()
                        val oldPasswordKey = checkMasterPassword(oldPassword, kdfVersion, verifier, secretKey)
                        // Not needed once its check has passed.
                        oldPassword.fill(' ')

                        // Both stored copies of the vault key, opened only now that the check
                        // has passed, so that no failure of theirs can read as a wrong
                        // password. Neither open creates a Keystore key. A password copy
                        // beside a PBKDF2 check is not read: only the key of an Argon2id
                        // check seals one.
                        val passwordCopy = if (kdfVersion == KDF_PBKDF2) {
                            null
                        } else {
                            vaultKeyCopies.openPasswordCopy(oldPasswordKey)
                        }
                        val vault = vaultKeyForPasswordChange(passwordCopy, vaultKeyCopies.openQuickCopy())

                        // Preserve the user's active KDF preset across password
                        // change. The pre-SK implementation downgraded every user
                        // to the legacy KDF_ARGON2ID version int (Standard params)
                        // regardless of their preset; that silently weakened
                        // Hardened / Maximum users. Now we keep their version int
                        // and the matching params. The only path that upgrades the
                        // version int is the legacy PBKDF2 -> Argon2id silent
                        // migration, kept here for parity with pre-SK behaviour.
                        val newKdfVersion = if (kdfVersion == KDF_PBKDF2) KDF_ARGON2ID else kdfVersion

                        // The parameters of the new kdf_version, from the stored custom values
                        // for the custom strength. Those stay as they are: the save leaves them out.
                        val spec = PasswordCopySpec.forParams(newKdfVersion, paramsForKdfVersion(newKdfVersion))
                        val material =
                            vaultKeyCopies.buildPasswordMaterial(newPassword, secretKey, spec, vault.vaultKey)
                        val changes = AuthChanges()
                            .putString(SP_PASSWORD_VERIFIER, material.verifier)
                            .putInt(SP_KDF_VERSION, newKdfVersion)
                        vaultKeyCopies.putPasswordCopy(changes, material.passwordCopy)
                        if (!vault.fromPasswordCopy) changes.putString(SP_VK_PW_SINCE, bootStamp.now())

                        // A save that failed was undone in memory, so the old password
                        // still opens the vault and the vault version does not move.
                        save(changes)

                        vaultVersionTracker.increment()
                    } finally {
                        secretKey?.fill(0)
                        oldPassword.fill(' ')
                        newPassword.fill(' ')
                    }
                }
            }
        }

    /**
     * The vault key that a password change seals its new password copy with.
     *
     * @property vaultKey the vault key.
     * @property fromPasswordCopy whether the password copy opened to [vaultKey] in this change.
     *   When it did not, the change stores the boot stamp of its save with the new password
     *   copy.
     */
    private class PasswordChangeVaultKey(val vaultKey: javax.crypto.SecretKey, val fromPasswordCopy: Boolean)

    /**
     * Chooses the vault key of a password change from what [passwordCopy] and [quickCopy]
     * gave and the key held, and checks every one of the three that is there against the
     * others:
     *  - Two copies that opened must hold the same key, and when the vault is open, a copy
     *    that opened must hold the key it holds. Unlike a master-password unlock, which goes
     *    on with the quick copy's key when the two copies disagree and no key is held
     *    ([chooseVaultKey]), a change never seals a new password copy from one of two keys
     *    that disagree.
     *  - The vault key is the password copy's key when it opened, else the quick copy's, else
     *    the key held.
     *  - When no copy opened and no key is held, the change fails with the text that a
     *    master-password unlock gives then: the upgraded key's text when ks_upgraded names
     *    it, otherwise the legacy key's.
     *
     * The keys are compared in a time that depends on their lengths only
     * ([VaultKeyCopies.sameKey], [VaultKeyHolder.compareWithHeldKey]).
     *
     * @throws AuthFailure.StoredCopyMismatch when two of the three hold different keys.
     */
    private fun vaultKeyForPasswordChange(
        passwordCopy: CopyOpen?,
        quickCopy: QuickCopyOpen,
    ): PasswordChangeVaultKey {
        val fromPassword = (passwordCopy as? CopyOpen.Opened)?.key
        val fromQuick = quickCopy.opened?.key
        if (fromPassword != null && fromQuick != null && !vaultKeyCopies.sameKey(fromPassword, fromQuick)) {
            Log.w(TAG, "The password copy and the quick copy opened to different keys: no password change")
            throw AuthFailure.StoredCopyMismatch()
        }
        val opened = fromPassword ?: fromQuick
        if (opened != null) {
            if (keyHolder.compareWithHeldKey(opened) == HeldKeyComparison.DIFFERENT) {
                Log.w(TAG, "A copy of the vault key opened to another key than the key held: no password change")
                throw AuthFailure.StoredCopyMismatch()
            }
            return PasswordChangeVaultKey(opened, fromPasswordCopy = fromPassword != null)
        }
        val held = try {
            keyHolder.requireKey()
        } catch (_: VaultLockedException) {
            null
        }
        if (held != null) {
            Log.w(TAG, "No stored copy of the vault key opened: the password change uses the key held")
            return PasswordChangeVaultKey(held, fromPasswordCopy = false)
        }
        error(
            if (quickCopy.referencedPair == QuickPair.V2) {
                "V2 Keystore key not found - vault may need repair"
            } else {
                "Keystore key not found - vault may need repair"
            },
        )
    }

    // ── PIN ───────────────────────────────────────────────────────────────────

    /**
     * Sets [pin] as the PIN, and seals a quick copy of the vault key for the PIN to open when
     * none is stored. Under the auth lock, in this order: a change while the guard is latched,
     * and a PIN that is not six characters long, are refused; the vault key is the key held,
     * so a locked vault fails the PIN set, and what happens to the quick copy is decided from
     * it before any key is derived or made ([vaultKeyToSealForPin]); the PIN check comes from
     * one Argon2id derivation of [pin] with a new salt; a new quick copy of the key held is
     * sealed when one is due ([QuickSealMode.STRICT]), and the PIN set fails when none can be;
     * then one guarded save stores the PIN check, with that quick copy when one was sealed.
     *
     * A PIN set that fails has saved nothing, and a save that fails was undone in memory. None
     * destroys a Keystore key that a stored copy references. A quick copy that opens to another
     * key than the key held fails the PIN set with [AuthFailure.StoredCopyMismatch]; every
     * other failure of the decision, and a seal that fails, with [PIN_NOT_SET_MESSAGE].
     *
     * Zeroes [pin] when the decision fails, and once its key is derived. A PIN set refused
     * before the decision, or whose derivation throws, leaves [pin] to the caller.
     */
    override suspend fun setupPin(pin: CharArray): AppResult<Unit> = runCatchingResult {
        migrationComplete.await()
        guard.mutex.withLock {
            guard.requireWritable()

            require(pin.size == 6) { "PIN must be 6 digits" }
            val vaultKeyToSeal = try {
                vaultKeyToSealForPin()
            } catch (e: Exception) {
                pin.fill(' ')
                throw e
            }
            val salt = crypto.generateSalt()
            val pinKey = crypto.deriveKeyFromPasswordArgon2id(pin, salt)
            pin.fill(' ')
            val pinHash = crypto.encryptString("PIN_VALID", pinKey)

            val changes = AuthChanges()
                .putString(SP_PIN_SALT, salt.encodeBase64())
                .putString(SP_PIN_HASH, buildString {
                    append(pinHash.ciphertext.encodeBase64())
                    append(':')
                    append(pinHash.iv.encodeBase64())
                })
                .putInt(SP_PIN_KDF_VERSION, KDF_ARGON2ID)
            if (vaultKeyToSeal != null) {
                val sealed = try {
                    vaultKeyCopies.sealQuickCopy(vaultKeyToSeal, QuickSealMode.STRICT)
                } catch (e: Exception) {
                    Log.w(TAG, "No quick copy was sealed: ${e.javaClass.simpleName}; no PIN set")
                    error(PIN_NOT_SET_MESSAGE)
                }
                vaultKeyCopies.putQuickCopy(changes, sealed)
            }
            save(changes)
            // PIN unlock is on: not master-password-only.
            reportPasswordOnly(false)
        }
    }

    /**
     * What [setupPin] does with the quick copy, decided from the key held and from what the
     * quick copy gives ([VaultKeyCopies.openQuickCopy], which creates no Keystore key):
     *  - A locked vault fails the PIN set.
     *  - A pair that opens, the pair in use or the other pair, must hold the key held. A pair
     *    in use that opens stays as it is.
     *  - When neither pair is stored, a quick copy of the key held is sealed in the PIN's save.
     *    No stored copy references either alias then, so getting a key under one destroys no
     *    key that a stored copy needs, even when the generation fails.
     *  - Otherwise a pair in use that is missing or clearly broken is not sealed again: besides
     *    sign-up, only an operation in which the password copy opened to the vault key may
     *    generate a key under an alias that a stored pair may reference, and a PIN set opens no
     *    password copy. The PIN unlock opens the pair in use alone ([unwrapStoredKey]), so a PIN
     *    saved now could not open the vault, also when the other pair opens. Without a password
     *    copy the PIN set fails. With one the PIN is saved, and a master-password unlock whose
     *    password copy opens can seal the quick copy again ([planQuickCopy]).
     *  - Any other failure of the pair in use may pass: nothing is sealed for it, and the PIN
     *    is saved.
     *
     * @return the key held when a new quick copy of it is to be sealed; null when the quick
     *   copy stays as it is.
     * @throws IllegalStateException with [PIN_NOT_SET_MESSAGE] when the vault is locked, or when
     *   a pair is stored, the pair in use is missing or clearly broken, and no password copy
     *   can be read from the auth store ([passwordCopyStored]).
     * @throws AuthFailure.StoredCopyMismatch when a pair opens to another key than the key held.
     */
    private fun vaultKeyToSealForPin(): javax.crypto.SecretKey? {
        val vaultKey = try {
            keyHolder.requireKey()
        } catch (_: VaultLockedException) {
            Log.w(TAG, "The vault is locked: no PIN set")
            error(PIN_NOT_SET_MESSAGE)
        }
        val quickCopy = vaultKeyCopies.openQuickCopy()
        val opened = quickCopy.opened
        if (opened != null && !vaultKeyCopies.sameKey(opened.key, vaultKey)) {
            Log.w(TAG, "The quick copy opened to another key than the key held: no PIN set")
            throw AuthFailure.StoredCopyMismatch()
        }
        if (quickCopy.referenced is CopyOpen.Opened) return null
        if (quickCopy.referenced is CopyOpen.Absent && quickCopy.other is CopyOpen.Absent) return vaultKey
        if (quickCopy.referenced.isAbsentOrClearlyBroken() && !passwordCopyStored()) {
            Log.w(TAG, "The quick copy is missing or clearly broken and there is no password copy: no PIN set")
            error(PIN_NOT_SET_MESSAGE)
        }
        return null
    }

    /**
     * Whether the auth store holds a password copy, without opening it. False when the store
     * cannot be read, and the failure is logged by its class name.
     */
    private fun passwordCopyStored(): Boolean = try {
        authPrefs.getString(SP_VK_PW_COPY, null) != null
    } catch (e: Exception) {
        Log.w(TAG, "The password copy could not be read: ${e.javaClass.simpleName}")
        false
    }

    /**
     * Opens the vault with the PIN. Under the auth lock, in this order: the read of the stored
     * PIN check ([readStoredPinCheck]), a failure of which fails the unlock with
     * [AuthFailure.QuickUnlockUnavailable]; the PIN check; the open of the stored vault key, and
     * when the vault is open already its comparison with the key held ([requireSameKeyIfOpen]);
     * the upgrade of an older PIN check, whose failure never fails the unlock; the Secret Key
     * goes into its holder, best effort ([loadSecretKeyIntoHolderIfEnabled]); and last the vault
     * opens ([VaultKeyHolder.setKey]). A vault that was open already keeps the key it holds and
     * is not opened again. The comparison comes before the upgrade, so a stored vault key that
     * opens to another key saves nothing.
     *
     * So an unlock of a locked vault either fails with nothing opened, or opens the vault and
     * succeeds: once the vault is open, nothing can turn the result into an error. Only a
     * throw can still reach the caller then: an Error, or the CancellationException that a
     * caller cancelled meanwhile gets in place of the result.
     *
     * Zeroes [pin] on every path once the lock is held, and the copy of it that it makes. A
     * call cancelled before it holds the lock does nothing, and [pin] stays the caller's.
     */
    override suspend fun unlockWithPin(pin: CharArray): AppResult<Unit> = withContext(Dispatchers.Default) {
        runCatchingResult {
            migrationComplete.await()
            guard.mutex.withLock {
                refuseWhileFailedClosed(pin)

                // verifyPinInternal zeroes the PIN it is handed once it has derived its key,
                // and the upgrade of the PIN check below derives from the PIN after that. So
                // the check gets a copy, and the upgrade reads [pin]. The finally zeroes both
                // on every path, whichever step throws.
                var pinCopy: CharArray? = null
                try {
                    pinCopy = pin.copyOf()

                    // A stored PIN check that cannot be read stops the PIN unlock, and the PIN
                    // checks that read it too (verifyPin), but no other unlock: the
                    // master-password unlock reads none of it, so the failure sends the user
                    // there. The PIN was not checked, so the failure says nothing of it.
                    val storedPinCheck = try {
                        readStoredPinCheck()
                    } catch (e: Exception) {
                        Log.w(TAG, "PIN check not readable: ${e.javaClass.simpleName}")
                        throw AuthFailure.QuickUnlockUnavailable(AuthFailure.QuickUnlockUnavailable.Method.PIN)
                    }

                    // CRITICAL: must call the THROWING verifyPinInternal here, NOT the public
                    // verifyPin which returns AppResult<Unit>. The public overload exists for
                    // the in-vault Settings -> Change PIN flow that legitimately consumes the
                    // result. Calling it here discards the result, and runCatchingResult only
                    // catches exceptions - so any wrong PIN would silently flow through to
                    // unwrapStoredKey() and unlock the vault. Regression introduced by M4 (1aeb4cb)
                    // and fixed in b? - keep this comment to prevent the same swap recurring.
                    // The public verifyPin also takes the auth lock, which this call holds
                    // and which is not reentrant, so calling it here would never return.
                    verifyPinInternal(pinCopy, storedPinCheck)

                    val vaultKey = unwrapStoredKey()
                    // When the vault is open already, it keeps the key it holds. A stored
                    // vault key that opened to another key stops the unlock here, before the
                    // upgrade below can save anything.
                    val alreadyOpen = requireSameKeyIfOpen(vaultKey)

                    // The upgrade of an older PIN check. It is refused while the guard is
                    // latched and throws when its save fails, and it may not fail the unlock.
                    val pinKdfVersion = authPrefs.getInt(SP_PIN_KDF_VERSION, KDF_PBKDF2)
                    if (pinKdfVersion == KDF_PBKDF2) {
                        try {
                            migratePinVerifierToArgon2id(pin)
                        } catch (_: Exception) {
                        }
                    }

                    // The vault opens only now, after every step that can fail the unlock,
                    // and after the best-effort load of the Secret Key into its holder. A
                    // vault that was open already keeps its key.
                    loadSecretKeyIntoHolderIfEnabled(alreadyOpen)
                    if (!alreadyOpen) keyHolder.setKey(vaultKey)
                } finally {
                    pinCopy?.fill(' ')
                    pin.fill(' ')
                }
            }
        }
    }

    override suspend fun verifyPin(pin: CharArray): AppResult<Unit> = withContext(Dispatchers.Default) {
        runCatchingResult {
            migrationComplete.await()
            guard.mutex.withLock {
                refuseWhileFailedClosed(pin)
                verifyPinInternal(pin, readStoredPinCheck())
            }
        }
    }

    /**
     * Public reauth check used by Settings flows that already hold an
     * unlocked vault and just need to confirm the user still knows the
     * master password. Defensively copies [password] so the implementation
     * can zero its own array without disturbing the caller's copy
     * (mirrors [verifyPin]'s contract). The caller SHOULD still zero its
     * own array on return.
     *
     * Reads the stored KDF version itself; callers don't need to know
     * the encoding. Recognises legacy codes (0, 1) AND the v3 preset
     * codes (30-34) so this method works regardless of whether the user
     * has migrated to a non-Standard preset.
     */
    override suspend fun verifyMasterPassword(password: CharArray): AppResult<Unit> =
        withContext(Dispatchers.Default) {
            runCatchingResult {
                migrationComplete.await()
                guard.mutex.withLock {
                    // The caller's array survives this refusal too.
                    refuseWhileFailedClosed()
                    val kdfVersion = authPrefs.getInt(SP_KDF_VERSION, KDF_PBKDF2)
                    // Hand verifyMasterPassword a copy so the caller's array survives.
                    val copy = password.copyOf()
                    try {
                        verifyMasterPassword(copy, kdfVersion)
                    } finally {
                        copy.fill(' ')
                    }
                }
            }
        }

    // ── Biometric unlock ──────────────────────────────────────────────────────

    /**
     * Turns biometric unlock on for the open vault, once [password] passes the password check.
     * Under the auth lock, in this order: a turn-on while the guard is latched is refused, and
     * so is one while the vault is locked, before any key is derived; the password check, with
     * the one read of the Secret Key that this makes when the vault has one; the opening of the
     * two stored copies of the vault key, neither of which creates a key, and the comparison of
     * each copy that opened with the key held ([chooseVaultKey]); one guarded save of what a
     * master-password unlock repairs, with biometric unlock counting as on ([planUnlockRepairs]),
     * so that a password copy that is missing or clearly broken is sealed again, and so is such
     * a quick copy when the password copy opened in this call; and last, still under the lock,
     * the biometric setting saved as on in the DataStore. Nothing suspends between that save
     * and the setting, whose save cannot be cancelled. The vault is not opened again, and no
     * sync starts.
     *
     * Fails with [BIOMETRIC_NOT_ON_MESSAGE] when the vault is locked, and when it was locked
     * while the key was derived and a stored copy opened; when it was locked then and no stored
     * copy opens, it fails with the text of a master-password unlock that opens no copy
     * ([chooseVaultKey]). After its save, it fails with [BIOMETRIC_NOT_ON_MESSAGE] when the quick
     * copy in use is missing or clearly broken and was not sealed again, because the biometric
     * unlock opens that pair alone ([unwrapStoredKey]), and when the setting cannot be saved. A
     * copy that opened to another key than the key held fails it with
     * [AuthFailure.StoredCopyMismatch] before its save. The setting stays as it was on every
     * failure, and what a guarded save stored stays.
     *
     * Zeroes [password] on every path once the lock is held, and the Secret Key it read. A call
     * cancelled before it holds the lock does nothing, and [password] stays the caller's.
     */
    override suspend fun enableBiometricUnlock(password: CharArray): AppResult<Unit> =
        withContext(Dispatchers.Default) {
            runCatchingResult {
                migrationComplete.await()
                guard.mutex.withLock {
                    // The one read of the Secret Key in this call; null when the vault has none.
                    var secretKey: ByteArray? = null
                    try {
                        guard.requireWritable()
                        if (!keyHolder.isUnlocked.value) {
                            Log.w(TAG, "The vault is locked: biometric unlock not turned on")
                            error(BIOMETRIC_NOT_ON_MESSAGE)
                        }
                        val kdfVersion = authPrefs.getInt(SP_KDF_VERSION, KDF_PBKDF2)
                        val verifier = readPasswordVerifier()
                        secretKey = unwrapSecretKeyIfEnabled()
                        val passwordCheckKey = checkMasterPassword(password, kdfVersion, verifier, secretKey)

                        // The copies are opened as in the master-password unlock.
                        val passwordCopy = if (kdfVersion == KDF_PBKDF2) {
                            null
                        } else {
                            vaultKeyCopies.openPasswordCopy(passwordCheckKey)
                        }
                        val chosen = chooseVaultKey(passwordCopy, vaultKeyCopies.openQuickCopy())
                        if (!chosen.alreadyOpen) {
                            Log.w(TAG, "The vault was locked: biometric unlock not turned on")
                            error(BIOMETRIC_NOT_ON_MESSAGE)
                        }

                        val planned = planUnlockRepairs(
                            password, secretKey, kdfVersion, verifier, passwordCheckKey, chosen,
                            biometricTurningOn = true,
                        )
                        if (planned != null) {
                            save(planned.changes)
                            Log.i(TAG, "Biometric turn-on save done: ${planned.repairs.joinToString { it.name }}")
                            deleteRetiredKeys(planned.retiredPairs)
                            reportQuickCopyChange(planned.repairs)
                        }
                        // The biometric unlock opens the pair in use alone (unwrapStoredKey).
                        val quickCopySealed = planned?.repairs?.contains(UnlockRepair.QUICK_COPY_SEALED) == true
                        if (chosen.quickCopy.referenced.isAbsentOrClearlyBroken() && !quickCopySealed) {
                            Log.w(TAG, "No quick copy was sealed: biometric unlock not turned on")
                            error(BIOMETRIC_NOT_ON_MESSAGE)
                        }

                        // After the quick copy and under the lock, so that no other holder,
                        // such as a master-password unlock that reads the setting, runs between.
                        val settingSaved = withContext(NonCancellable) {
                            try {
                                dataStore.edit { it[KEY_BIOMETRIC_ENABLED] = true }
                                true
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "The biometric setting was not saved: ${e.javaClass.simpleName}")
                                false
                            }
                        }
                        if (!settingSaved) error(BIOMETRIC_NOT_ON_MESSAGE)
                        // Biometric unlock is on: not master-password-only.
                        reportPasswordOnly(false)
                    } finally {
                        password.fill(' ')
                        secretKey?.fill(0)
                    }
                }
            }
        }

    /**
     * Turns biometric unlock off: saves the biometric setting as off in the DataStore, under
     * the auth lock, so that it never falls between two steps of another holder, such as the
     * save of a quick copy and of the setting in [enableBiometricUnlock]. The quick copy of the
     * vault key stays, and nothing else is saved: while PIN unlock is off too, a later
     * master-password unlock removes it, once that is safe ([planQuickCopy]). Then, still under
     * the lock, it reports whether the vault is now master-password-only
     * ([reportPasswordOnlyState]), and returns whether that removal is pending
     * ([quickCopyRemovalAfterTurnOff]).
     */
    override suspend fun disableBiometricUnlock(): AppResult<AuthRepository.QuickCopyRemoval> =
        runCatchingResult {
            migrationComplete.await()
            guard.mutex.withLock {
                dataStore.edit { it[KEY_BIOMETRIC_ENABLED] = false }
                reportPasswordOnlyState()
                quickCopyRemovalAfterTurnOff()
            }
        }

    // ── Core verification helpers ─────────────────────────────────────────────

    /**
     * Checks [password] against the stored password check, with the Secret Key when the
     * vault has one. For the public password check; the password unlock and the password
     * change make the same steps themselves, because each uses its one read of the Secret
     * Key for more than the check. Once it has read the check and the Secret Key, it zeroes
     * [password] and that Secret Key before it returns or throws. When either read throws,
     * [password] is left to the caller, which zeroes it in a finally of its own.
     */
    private fun verifyMasterPassword(password: CharArray, kdfVersion: Int) {
        val verifier = readPasswordVerifier()
        val secretKey = unwrapSecretKeyIfEnabled()
        try {
            checkMasterPassword(password, kdfVersion, verifier, secretKey)
        } finally {
            secretKey?.fill(0)
            password.fill(' ')
        }
    }

    /**
     * The stored password check: the salt its key is derived with, "VALID" sealed with that
     * key, and the check as the store holds it ([encoded]), which a new password copy is
     * proven against.
     */
    private class PasswordVerifier(val salt: ByteArray, val sealed: EncryptedData, val encoded: String)

    /** Reads the stored password check. Throws when there is none or it is not in three parts. */
    private fun readPasswordVerifier(): PasswordVerifier {
        val verifierStr = authPrefs.getString(SP_PASSWORD_VERIFIER, null)
            ?: error("No verifier stored")
        val parts = verifierStr.split(":")
        require(parts.size == 3) { "Corrupted verifier data" }
        return PasswordVerifier(
            salt = parts[0].decodeBase64(),
            sealed = EncryptedData(ciphertext = parts[1].decodeBase64(), iv = parts[2].decodeBase64()),
            encoded = verifierStr,
        )
    }

    /**
     * Reads the Secret Key when Secret Key is enabled on this device: a fresh array, which
     * the caller zeroes. Null when it is not enabled, or when the wrapper holds no key.
     * Throws when the Keystore cannot unwrap it. With a Secret Key, the 16 bytes mix into
     * the Argon2id input of the password check, and every unlock puts them in the holder:
     * the password unlock from the same read that its check used, a PIN or biometric unlock
     * best effort. Without one, the check derives its key exactly as it did before Secret
     * Key existed.
     */
    private fun unwrapSecretKeyIfEnabled(): ByteArray? =
        if (authPrefs.getBoolean(SP_SECRET_KEY_ENABLED, false)) secretKeyWrapper.unwrap() else null

    /**
     * Derives the key of [verifier] from [password] and, when not null, [secretKey], and
     * opens [verifier] with it. Throws [AuthFailure.WrongMasterPassword] when that key does
     * not open it, or opens it to another text than "VALID": this comparison is the one step
     * here whose result depends on whether [password] is right. Zeroes neither array: their
     * owners do.
     *
     * @return the key that opened [verifier], K, which also opens the password copy.
     */
    private fun checkMasterPassword(
        password: CharArray,
        kdfVersion: Int,
        verifier: PasswordVerifier,
        secretKey: ByteArray?,
    ): javax.crypto.SecretKey {
        val verifierKey = deriveVerifierKey(password, verifier.salt, kdfVersion, secretKey)
        val plainVerifier = try {
            crypto.decryptString(verifier.sealed, verifierKey)
        } catch (_: BadPaddingException) {
            throw AuthFailure.WrongMasterPassword()
        }
        if (plainVerifier != "VALID") throw AuthFailure.WrongMasterPassword()
        return verifierKey
    }

    /**
     * Derives the verifier key for the stored [kdfVersion] code, optionally
     * mixing in the active Secret Key. Recognises both the legacy two-value
     * encoding (0=PBKDF2, 1=Argon2id Standard) and the v3 explicit-preset
     * encoding (30..34). For [KDF_V3_CUSTOM] the (m, t) parameters are read
     * from the SP_KDF_CUSTOM_M/T side-table; if those are absent we fall
     * back to Standard params and log - this matches the silent-migration
     * ethos of the rest of this repository.
     *
     * When [secretKey] is non-null it is mixed into the Argon2id input via
     * [CryptoManager.deriveKeyFromPasswordWithSecretKeyArgon2id]. The
     * caller owns the array lifetime and zeros it after this returns.
     * Passing a non-null [secretKey] with [KDF_LEGACY_PBKDF2] is rejected
     * because the SK feature only exists on Argon2id-era verifiers.
     */
    private fun deriveVerifierKey(
        password: CharArray,
        salt: ByteArray,
        kdfVersion: Int,
        secretKey: ByteArray? = null,
    ): javax.crypto.SecretKey {
        if (kdfVersion == KDF_LEGACY_PBKDF2) {
            check(secretKey == null) {
                "Secret Key cannot mix into PBKDF2 verifier; complete the silent verifier " +
                    "migration before enabling Secret Key."
            }
            return crypto.deriveKeyFromPassword(password, salt)
        }
        val params = paramsForKdfVersion(kdfVersion)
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

    // Through the resolver that VaultKeyCopies checks a password copy's stored values with,
    // so the two cannot drift apart. The custom (m, t) are read only for KDF_V3_CUSTOM.
    private fun paramsForKdfVersion(kdfVersion: Int): KdfParams =
        kdfParamsForStoredVersion(kdfVersion) {
            authPrefs.getInt(SP_KDF_CUSTOM_M, 64) to authPrefs.getInt(SP_KDF_CUSTOM_T, 3)
        }

    /** The stored PIN check: the salt of its key, the text sealed with that key, and its KDF. */
    private class StoredPinCheck(val salt: ByteArray, val sealed: EncryptedData, val kdfVersion: Int)

    /**
     * Reads the stored PIN check. Throws when it cannot: the salt or the check is missing, the
     * auth store cannot read one of its entries, the salt or a part of the check is not Base64,
     * or the check is not in two parts. Nothing else is checked here, such as whether a part is
     * empty or the KDF version is one that this code knows, and no key is derived. The
     * master-password unlock reads none of these entries.
     */
    private fun readStoredPinCheck(): StoredPinCheck {
        val saltB64  = authPrefs.getString(SP_PIN_SALT, null)  ?: error("PIN not set up")
        val hashStr  = authPrefs.getString(SP_PIN_HASH, null)  ?: error("PIN hash missing")
        val salt     = saltB64.decodeBase64()

        val parts = hashStr.split(":")
        require(parts.size == 2) { "Corrupted PIN hash data" }
        val ct = parts[0].decodeBase64()
        val iv = parts[1].decodeBase64()

        val pinKdfVersion = authPrefs.getInt(SP_PIN_KDF_VERSION, KDF_PBKDF2)
        return StoredPinCheck(salt, EncryptedData(ct, iv), pinKdfVersion)
    }

    /**
     * Checks [pin] against [stored]. Throws [AuthFailure.WrongPin] when the key derived from
     * [pin] does not open the check, or opens it to another text than "PIN_VALID": this
     * comparison is the one step here whose result depends on whether [pin] is right. Zeroes
     * [pin] once that key is derived. A throw before that, from the derivation, leaves [pin]
     * to the caller.
     */
    private fun verifyPinInternal(pin: CharArray, stored: StoredPinCheck) {
        val pinKey = when (stored.kdfVersion) {
            KDF_ARGON2ID -> crypto.deriveKeyFromPasswordArgon2id(pin, stored.salt)
            else         -> crypto.deriveKeyFromPassword(pin, stored.salt)
        }
        pin.fill(' ')

        val result = try {
            crypto.decryptString(stored.sealed, pinKey)
        } catch (_: BadPaddingException) {
            throw AuthFailure.WrongPin()
        }
        if (result != "PIN_VALID") throw AuthFailure.WrongPin()
    }

    // ── Silent KDF migration of the PIN check ─────────────────────────────────
    // Runs inside a PIN unlock that swallows its failure. Refused while the guard
    // is latched, before any key is derived, and throws when its save does not
    // reach storage. The password check moves to Argon2id in the master-password
    // unlock's own save (saveUnlockRepairs).

    private suspend fun migratePinVerifierToArgon2id(pin: CharArray) {
        guard.requireWritable()
        val newSalt   = crypto.generateSalt()
        val newPinKey = crypto.deriveKeyFromPasswordArgon2id(pin, newSalt)
        val newHash   = crypto.encryptString("PIN_VALID", newPinKey)
        save(
            AuthChanges()
                .putString(SP_PIN_SALT, newSalt.encodeBase64())
                .putString(SP_PIN_HASH, buildString {
                    append(newHash.ciphertext.encodeBase64())
                    append(':')
                    append(newHash.iv.encodeBase64())
                })
                .putInt(SP_PIN_KDF_VERSION, KDF_ARGON2ID),
        )
    }

    // ── Wrapped key loading ───────────────────────────────────────────────────

    /**
     * Opens the stored vault key with the Keystore key that wrapped it. The PIN and
     * biometric unlocks go through here; the master-password unlock opens the copies
     * of the vault key with [VaultKeyCopies] instead.
     *
     * It only loads that Keystore key and never creates one. Making a key under an
     * alias that already holds one destroys the old key, and on API 26-30 the Keystore
     * can report a key as missing while it is still there (see
     * [CryptoManager.loadKeystoreKey]). So an unlock that made the key it could not
     * load could destroy the only key that opens the vault. When the load finds no
     * key, this throws and the unlock fails; each unlock calls it before its first
     * save, so nothing has been created, saved or deleted. Only
     * [VaultKeyCopies.sealQuickCopy] creates the Keystore keys that wrap the vault
     * key: at sign-up, in a master-password unlock or a turn-on of biometric unlock
     * whose password copy opened ([planQuickCopy]), and in a PIN set that finds
     * neither pair of the quick copy stored ([setupPin]).
     */
    private fun unwrapStoredKey(): javax.crypto.SecretKey {
        val keystoreUpgraded = authPrefs.getBoolean(SP_KEYSTORE_UPGRADED, false)
        return if (keystoreUpgraded) {
            val ct   = authPrefs.getString(SP_WRAPPED_KEY_CT_V2, null)?.decodeBase64()
                ?: error("V2 vault key not found")
            val iv   = authPrefs.getString(SP_WRAPPED_KEY_IV_V2, null)?.decodeBase64()
                ?: error("V2 vault key IV not found")
            val v2Key = crypto.loadKeystoreKey(KEYSTORE_ALIAS_V2)
                ?: error("V2 Keystore key not found - vault may need repair")
            crypto.unwrapKey(EncryptedData(ct, iv), v2Key)
        } else {
            val ct   = authPrefs.getString(SP_WRAPPED_KEY_CT, null)?.decodeBase64()
                ?: error("Vault key not found")
            val iv   = authPrefs.getString(SP_WRAPPED_KEY_IV, null)?.decodeBase64()
                ?: error("Vault key IV not found")
            val v1Key = crypto.loadKeystoreKey(KEYSTORE_ALIAS_V1)
                ?: error("Keystore key not found - vault may need repair")
            crypto.unwrapKey(EncryptedData(ct, iv), v1Key)
        }
    }

    // ── Vault management ──────────────────────────────────────────────────────

    /**
     * Removes the PIN of the open vault, once [password] passes the password check. Under the
     * auth lock, in this order: a removal while the guard is latched is refused, and so is one
     * while the vault is locked, before any key is derived; the password check, with the one
     * read of the Secret Key that this makes when the vault has one; the opening of the two
     * stored copies of the vault key, neither of which creates a key, and the comparison of
     * each copy that opened with the key held ([chooseVaultKey]); and one guarded save that
     * removes the PIN check (pin_hash, pin_salt and pin_kdf_version) and stores the password
     * copy that a master-password unlock would repair ([planPasswordCopy]): a password copy that
     * is missing or clearly broken is sealed again, and a PBKDF2 password check moves to
     * Argon2id with a new password copy. When that seal fails, the save removes the PIN alone.
     *
     * The same save removes the whole quick copy when biometric unlock is off too, the password
     * copy opened in this call and is from an earlier boot, and the quick copy opened to the
     * same key or never opens again ([planQuickCopyRemovalWithThePin]); only after that save,
     * and while the guard is clear, are the Keystore aliases of both pairs deleted
     * ([deleteRetiredKeys]). Otherwise the quick copy stays as it is, and no Keystore key is
     * deleted. No Keystore key is made: [planQuickCopy] is left out, as it would count the PIN
     * that this save removes as on. The vault is not opened again, and no sync starts.
     *
     * Fails with [PIN_NOT_REMOVED_MESSAGE] when the vault is locked, and when it was locked while
     * the key was derived and a stored copy opened; when it was locked then and no stored copy
     * opens, it fails with the text of a master-password unlock that opens no copy
     * ([chooseVaultKey]). A copy that opened to another key than the key held fails it with
     * [AuthFailure.StoredCopyMismatch]. A removal that fails has saved nothing, and a save that
     * fails was undone in memory.
     *
     * Zeroes [password] on every path once the lock is held, and the Secret Key it read. A call
     * cancelled before it holds the lock does nothing, and [password] stays the caller's.
     *
     * @return whether the quick copy now waits for a later master-password unlock to remove it
     *   ([quickCopyRemovalAfterTurnOff]).
     */
    override suspend fun removePinWithPassword(password: CharArray): AppResult<AuthRepository.QuickCopyRemoval> =
        withContext(Dispatchers.Default) {
            runCatchingResult {
                migrationComplete.await()
                guard.mutex.withLock {
                    // The one read of the Secret Key in this call; null when the vault has none.
                    var secretKey: ByteArray? = null
                    try {
                        guard.requireWritable()
                        if (!keyHolder.isUnlocked.value) {
                            Log.w(TAG, "The vault is locked: no PIN removed")
                            error(PIN_NOT_REMOVED_MESSAGE)
                        }
                        val kdfVersion = authPrefs.getInt(SP_KDF_VERSION, KDF_PBKDF2)
                        val verifier = readPasswordVerifier()
                        secretKey = unwrapSecretKeyIfEnabled()
                        val passwordCheckKey = checkMasterPassword(password, kdfVersion, verifier, secretKey)

                        // The copies are opened as in the master-password unlock.
                        val passwordCopy = if (kdfVersion == KDF_PBKDF2) {
                            null
                        } else {
                            vaultKeyCopies.openPasswordCopy(passwordCheckKey)
                        }
                        val chosen = chooseVaultKey(passwordCopy, vaultKeyCopies.openQuickCopy())
                        if (!chosen.alreadyOpen) {
                            Log.w(TAG, "The vault was locked: no PIN removed")
                            error(PIN_NOT_REMOVED_MESSAGE)
                        }

                        val changes = AuthChanges()
                            .remove(SP_PIN_HASH)
                            .remove(SP_PIN_SALT)
                            .remove(SP_PIN_KDF_VERSION)
                        val repairs = mutableListOf<UnlockRepair>()
                        planPasswordCopy(
                            password, secretKey, kdfVersion, verifier, passwordCheckKey, chosen, changes, repairs,
                        )
                        val retiredPairs = planQuickCopyRemovalWithThePin(chosen, changes, repairs)
                        save(changes)
                        if (repairs.isNotEmpty()) {
                            Log.i(TAG, "PIN removal save done: ${repairs.joinToString { it.name }}")
                        }
                        // Only after the save that stopped using them, which save() confirmed.
                        deleteRetiredKeys(retiredPairs)
                    } finally {
                        password.fill(' ')
                        secretKey?.fill(0)
                    }
                    // Reached only after the save: whether the vault is now master-password-only,
                    // and whether the quick copy waits for a later master-password unlock.
                    reportPasswordOnlyState()
                    quickCopyRemovalAfterTurnOff()
                }
            }
        }

    override suspend fun resetPin(): AppResult<Unit> = runCatchingResult {
        migrationComplete.await()
        guard.mutex.withLock {
            save(
                AuthChanges()
                    .remove(SP_PIN_HASH)
                    .remove(SP_PIN_SALT)
                    .remove(SP_PIN_KDF_VERSION),
            )
            reportPasswordOnlyState()
        }
    }

    /**
     * A failure from the auth store guard reports [RESET_INCOMPLETE_MESSAGE] in place of
     * its own text, which is meant for a change that left everything as it was. Any other
     * failure keeps its own message.
     */
    override suspend fun resetVault(): AppResult<Unit> {
        val result = runCatchingResult {
            migrationComplete.await()
            guard.mutex.withLock {
                // While the guard is latched nothing is saved, so the reset stops here,
                // before any Keystore key is deleted.
                guard.requireWritable()
                // One save clears the whole auth store, the Secret Key rows included. When
                // it fails or is refused, the reset stops here with every Keystore key in
                // place: the guard has then undone the clear in memory, so memory and disk
                // still describe the vault, and its keys must stay to open it.
                save(AuthChanges().clearAll())
                // No vault is set up any more: not master-password-only.
                reportPasswordOnly(false)
                // Only now that nothing stored refers to them, the Keystore keys go, best
                // effort: a key left behind wraps nothing. Each delete runs only while no
                // save has failed in this process. deleteAllVaultKeys also drops the
                // Secret Key aliases, as a second try after the delete above.
                runCatching { secretKeyWrapper.deleteAllSkAliases() }
                    .onFailure { Log.w(TAG, "Secret Key alias delete failed: ${it.javaClass.simpleName}") }
                if (mayDeleteVaultKeys()) {
                    runCatching { crypto.deleteAllVaultKeys() }
                        .onFailure { Log.w(TAG, "Vault key delete failed: ${it.javaClass.simpleName}") }
                }
                dataStore.edit { it.clear() }
                secretKeyHolder.clear()
                keyHolder.lock()
            }
        }
        if (result is AppResult.Error && result.exception is AuthFailure) {
            return AppResult.Error(result.exception, RESET_INCOMPLETE_MESSAGE)
        }
        return result
    }

    override suspend fun lock(): AppResult<Unit> = runCatchingResult {
        // Not under the auth lock: this reads and saves no auth state, and locking the
        // vault must never wait for a call that is deriving a key under that lock.
        //
        // Drop the in-memory SK alongside the vault key. The on-disk wrapped
        // blob persists - the next unlock will re-read and re-install it.
        secretKeyHolder.clear()
        keyHolder.lock()
    }

    override fun isUnlocked(): Flow<Boolean> = keyHolder.isUnlocked

    override fun isPinSetup(): Flow<Boolean> = flow {
        migrationComplete.await()
        emitAll(authPrefs.watchString(SP_PIN_HASH).map { it != null })
    }.distinctUntilChanged()

    /**
     * Resolves the integer KDF version code to a [KdfPreset]. Legacy codes
     * (0, 1) are folded into [KdfPreset.STANDARD] since that is the semantic
     * config they represent. Unknown codes also fall back to STANDARD - this
     * is the same defensive default the rest of the file uses on the read
     * side; the picker will then offer the user a chance to apply a real
     * preset which will overwrite the unknown code on commit.
     */
    private fun kdfVersionIntToPreset(code: Int): KdfPreset = when (code) {
        KDF_LEGACY_PBKDF2, KDF_LEGACY_ARGON2ID, KDF_V3_STANDARD -> KdfPreset.STANDARD
        KDF_V3_STANDARD_PLUS -> KdfPreset.STANDARD_PLUS
        KDF_V3_HARDENED -> KdfPreset.HARDENED
        KDF_V3_MAXIMUM -> KdfPreset.MAXIMUM
        KDF_V3_CUSTOM -> KdfPreset.CUSTOM
        else -> KdfPreset.STANDARD
    }

    override fun observeActiveKdfPreset(): Flow<KdfPreset> = flow {
        migrationComplete.await()
        // We piggy-back on watchInt for the version key; whenever SP_KDF_VERSION
        // is written - by changePassword, the silent legacy migration, or
        // KdfMigrator's Phase 2 commit - the SharedPreferences listener fires
        // and the flow re-emits the resolved preset.
        emitAll(
            authPrefs.watchInt(SP_KDF_VERSION, KDF_PBKDF2).map { kdfVersionIntToPreset(it) }
        )
    }.distinctUntilChanged()

    override fun observeActiveKdfCustomParams(): Flow<Pair<Int, Int>?> = flow {
        migrationComplete.await()
        // Compose the custom-params view from three keys: the version int (to
        // know whether custom is even active), and the two side-table entries
        // SP_KDF_CUSTOM_M / SP_KDF_CUSTOM_T. A change to any of the three
        // recomputes the emitted pair. Using kotlinx.coroutines.flow.combine
        // here would pull in another flow operator import set; the explicit
        // map { } over watchInt(version) covers the common case (version
        // transitions are what flip the value on/off), and a separate
        // edge-trigger on m or t alone without a version change is impossible
        // because KdfMigrator's Phase 2 commit writes all three keys atomically
        // and the silent migrations never touch the custom side table.
        emitAll(
            authPrefs.watchInt(SP_KDF_VERSION, KDF_PBKDF2).map { code ->
                if (code == KDF_V3_CUSTOM) {
                    val mMiB = authPrefs.getInt(SP_KDF_CUSTOM_M, 64)
                    val tCost = authPrefs.getInt(SP_KDF_CUSTOM_T, 3)
                    mMiB to tCost
                } else {
                    null
                }
            }
        )
    }.distinctUntilChanged()

    override suspend fun activeKdfParams(): KdfParams {
        migrationComplete.await()
        // Under the auth lock, so the version and the custom (m, t) read after it come
        // from one saved state: never the version from before a strength change and
        // the custom values from after it, and never the values of a save that failed,
        // which stay in memory until the guard has undone it.
        return guard.mutex.withLock {
            val kdfVersion = authPrefs.getInt(SP_KDF_VERSION, KDF_PBKDF2)
            // PBKDF2 has no Argon2id parameter shape - surface Standard so the
            // V5 export branch always has well-formed (m, t, p). The actual
            // unlock path stays on PBKDF2 read until the silent migration fires.
            if (kdfVersion == KDF_LEGACY_PBKDF2) {
                KdfPreset.STANDARD.toKdfParams()
            } else {
                paramsForKdfVersion(kdfVersion)
            }
        }
    }

    override suspend fun isSecretKeyEnabled(): Boolean {
        migrationComplete.await()
        // Under the auth lock, so a caller that decides by this value (the encrypted
        // export) reads what a finished change left: never the value of a save that
        // failed, which stays in memory until the guard has undone it.
        return guard.mutex.withLock { authPrefs.getBoolean(SP_SECRET_KEY_ENABLED, false) }
    }

    override fun observeIsSecretKeyEnabled(): Flow<Boolean> = flow {
        // Mirror observeActiveKdfPreset: gate cold-start emission on the
        // one-time DataStore -> EncryptedSharedPreferences migration so the
        // very first emit reflects the post-migrated truth rather than the
        // pre-migrated default. The SharedPreferences listener fires for
        // every Enable / Disable / Rotate transition because those flows
        // commit the new value via the same authPrefs handle.
        migrationComplete.await()
        emitAll(authPrefs.watchBoolean(SP_SECRET_KEY_ENABLED, false))
    }.distinctUntilChanged()

    override fun observeSecretKeyOptedOut(): Flow<Boolean> = flow {
        // Symmetric with observeIsSecretKeyEnabled. Drives the Settings row
        // subtitle ("Off. Opted out at vault creation - tap to enable.")
        // when the user picked opt-out during onboarding or disabled SK
        // later. The setting is cleared by every successful Enable so
        // observers naturally re-render on the next state transition.
        migrationComplete.await()
        emitAll(authPrefs.watchBoolean(SP_SK_OPTED_OUT, false))
    }.distinctUntilChanged()

    /**
     * Reads the store again ([passwordCopyNeeded]) whenever its listener reports one of the
     * keys that the answer depends on ([watchKeys]), and after every save that cleared the
     * store, which the listener does not report ([AuthStoreGuard.clears]), as [isSetupComplete]
     * does. The first value comes only once both are listened to, so no change falls between
     * them.
     */
    override fun needsPasswordCopy(): Flow<Boolean> = flow {
        migrationComplete.await()
        emitAll(
            combine(authPrefs.watchKeys(SP_SETUP_COMPLETE, SP_KDF_VERSION, SP_VK_PW_COPY), guard.clears) { _, _ ->
                passwordCopyNeeded()
            },
        )
    }.distinctUntilChanged()

    /**
     * What [needsPasswordCopy] answers now: whether a vault is set up and either its password
     * check is the PBKDF2 one, beside which [unlockWithPassword] reads no password copy, or no
     * password copy is stored. A password copy counts as stored when its entry exists, which
     * reads no value. False when the store cannot be read.
     */
    private fun passwordCopyNeeded(): Boolean = try {
        authPrefs.getBoolean(SP_SETUP_COMPLETE, false) &&
            (authPrefs.getInt(SP_KDF_VERSION, KDF_PBKDF2) == KDF_PBKDF2 || !authPrefs.contains(SP_VK_PW_COPY))
    } catch (e: Exception) {
        Log.w(TAG, "Whether a password copy is needed could not be read: ${e.javaClass.simpleName}")
        false
    }

    override suspend fun clearAll(): AppResult<Unit> = runCatchingResult {
        migrationComplete.await()
        guard.mutex.withLock {
            // As in resetVault, nothing is cleared or deleted while the guard is
            // latched, and a clear that fails or is refused deletes no Keystore key.
            guard.requireWritable()
            save(AuthChanges().clearAll())
            // No vault is set up any more: not master-password-only.
            reportPasswordOnly(false)
            // The clear above removed the Secret Key rows; their Keystore aliases go
            // only after it reached storage, best effort, and only while no save has
            // failed in this process.
            runCatching { secretKeyWrapper.deleteAllSkAliases() }
                .onFailure { Log.w(TAG, "Secret Key alias delete failed: ${it.javaClass.simpleName}") }
            dataStore.edit { it.clear() }
            secretKeyHolder.clear()
            keyHolder.lock()
        }
    }

    // ── Auth store guard ──────────────────────────────────────────────────────

    /**
     * Saves [changes] through the guard.
     *
     * @throws AuthFailure.AuthStorageWrite when the save did not reach storage; the guard
     *   has then undone it in memory and latched.
     * @throws AuthFailure.AuthStateReadOnly when the guard was already latched; nothing
     *   was written.
     * @throws AuthFailure.CorruptAuthState when a value the save touches could not be
     *   read; nothing was written.
     */
    private fun save(changes: AuthChanges) {
        if (!guard.commit(changes)) throw AuthFailure.AuthStorageWrite()
    }

    /**
     * Throws [AuthFailure.AuthStateReadOnly] while the guard is fail-closed: memory may
     * still hold part of a save that failed, so no unlock or password check may rely on
     * the store until 1Key restarts. Zeroes [secret] first, which the refused unlock or
     * check would otherwise have zeroed.
     */
    private fun refuseWhileFailedClosed(secret: CharArray? = null) {
        if (!guard.failedClosed) return
        secret?.fill(' ')
        throw AuthFailure.AuthStateReadOnly()
    }

    /** Whether a vault Keystore key may be deleted now; logs when it may not. */
    private fun mayDeleteVaultKeys(): Boolean {
        val allowed = guard.mayDeleteKeys()
        if (!allowed) Log.w(TAG, "Vault key delete skipped: an auth store save failed earlier")
        return allowed
    }

    // ── Flow helpers ──────────────────────────────────────────────────────────

    private fun SharedPreferences.watchBoolean(key: String, default: Boolean): Flow<Boolean> =
        callbackFlow {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, k ->
                if (k == key) trySend(getBoolean(key, default))
            }
            registerOnSharedPreferenceChangeListener(listener)
            trySend(getBoolean(key, default))
            awaitClose { unregisterOnSharedPreferenceChangeListener(listener) }
        }

    private fun SharedPreferences.watchString(key: String): Flow<String?> =
        callbackFlow {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, k ->
                if (k == key) trySend(getString(key, null))
            }
            registerOnSharedPreferenceChangeListener(listener)
            trySend(getString(key, null))
            awaitClose { unregisterOnSharedPreferenceChangeListener(listener) }
        }

    private fun SharedPreferences.watchInt(key: String, default: Int): Flow<Int> =
        callbackFlow {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, k ->
                if (k == key) trySend(getInt(key, default))
            }
            registerOnSharedPreferenceChangeListener(listener)
            trySend(getInt(key, default))
            awaitClose { unregisterOnSharedPreferenceChangeListener(listener) }
        }

    /**
     * Sends once when collected, then each time the store's listener reports one of [keys]. It
     * reads no value: EncryptedSharedPreferences calls its listeners from inside the commit of
     * each save, on the saving thread, so the collector reads the store itself.
     */
    private fun SharedPreferences.watchKeys(vararg keys: String): Flow<Unit> =
        callbackFlow {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, k ->
                if (k in keys) trySend(Unit)
            }
            registerOnSharedPreferenceChangeListener(listener)
            trySend(Unit)
            awaitClose { unregisterOnSharedPreferenceChangeListener(listener) }
        }

    // ── Encoding helpers ──────────────────────────────────────────────────────

    private fun ByteArray.encodeBase64(): String =
        android.util.Base64.encodeToString(this, android.util.Base64.NO_WRAP)

    private fun String.decodeBase64(): ByteArray =
        android.util.Base64.decode(this, android.util.Base64.NO_WRAP)

    private fun encodeVerifier(salt: ByteArray, verifier: EncryptedData): String =
        "${salt.encodeBase64()}:${verifier.ciphertext.encodeBase64()}:${verifier.iv.encodeBase64()}"
}
