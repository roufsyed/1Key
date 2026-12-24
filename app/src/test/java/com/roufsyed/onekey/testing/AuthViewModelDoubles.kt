package com.roufsyed.onekey.testing

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.BackgroundLockTimeout
import com.roufsyed.onekey.core.domain.model.InactivityLockTimeout
import com.roufsyed.onekey.core.domain.model.MasterPasswordInterval
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.BiometricUnlockGate
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import com.roufsyed.onekey.core.domain.usecase.PurgeExpiredRecycleBinUseCase
import com.roufsyed.onekey.core.domain.usecase.RestoreFromRecycleBinUseCase
import com.roufsyed.onekey.core.domain.usecase.SetupFromBackupUseCase
import com.roufsyed.onekey.core.domain.usecase.SetupMasterPasswordUseCase
import com.roufsyed.onekey.core.domain.usecase.UnlockVaultUseCase
import com.roufsyed.onekey.core.presentation.message.AppMessageCenter
import com.roufsyed.onekey.core.presentation.viewmodel.AppViewModel
import com.roufsyed.onekey.core.security.AuthAttemptsStore
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.security.BiometricAttemptTracker
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.core.security.PasswordAttemptTracker
import com.roufsyed.onekey.core.security.PinAttemptTracker
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthViewModel
import com.roufsyed.onekey.feature.importexport.domain.VaultImporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import java.lang.reflect.Proxy

/*
 * What the tests of unlocking share: the vault and the settings in memory, and the real
 * AuthViewModel and AppViewModel on top of them.
 */

/**
 * A vault that opens for every unlock, unless a test sets another [answer]. It has its password
 * copy, unless a test sets [passwordCopyNeeded].
 */
internal class FakeVault : AuthRepository by unused() {
    val open = MutableStateFlow(false)
    val setUp = MutableStateFlow(false)
    val passwordCopyNeeded = MutableStateFlow(false)
    var answer: suspend () -> AppResult<Unit> = {
        open.value = true
        AppResult.Success(Unit)
    }

    override fun isUnlocked(): Flow<Boolean> = open
    override fun isSetupComplete(): Flow<Boolean> = setUp
    override fun isPinSetup(): Flow<Boolean> = flowOf(true)
    override fun needsPasswordCopy(): Flow<Boolean> = passwordCopyNeeded
    override suspend fun unlockWithPassword(password: CharArray): AppResult<Unit> = answer()
    override suspend fun unlockWithPin(pin: CharArray): AppResult<Unit> = answer()
    override suspend fun unlockWithBiometric(): AppResult<Unit> = answer()
    override suspend fun setupPin(pin: CharArray): AppResult<Unit> = AppResult.Success(Unit)
    override suspend fun setupMasterPasswordOptingOutOfSecretKey(password: CharArray): AppResult<Unit> {
        setUp.value = true
        open.value = true
        return AppResult.Success(Unit)
    }
    override suspend fun lock(): AppResult<Unit> {
        open.value = false
        return AppResult.Success(Unit)
    }
}

/** The settings that AuthViewModel and AppViewModel read. Biometric unlock is on, and nothing locks by itself. */
internal class FakeUnlockSettings : AppPreferencesRepository by unused() {
    private val lockReason = MutableStateFlow<String?>(null)
    override fun getLockReasonContext(): Flow<String?> = lockReason
    override suspend fun getLockReasonContextDirect(): String? = lockReason.value
    override suspend fun setLockReasonContext(context: String?) { lockReason.value = context }
    override fun isBiometricEnabled(): Flow<Boolean> = flowOf(true)
    override fun getBiometricUnlockGate(): Flow<BiometricUnlockGate> = flowOf(BiometricUnlockGate(true, false))
    override fun isMasterPasswordRecheckEnabled(): Flow<Boolean> = flowOf(false)
    override fun getMasterPasswordRecheckInterval(): Flow<MasterPasswordInterval> = flowOf(MasterPasswordInterval.WEEK_1)
    override fun getLastMasterPasswordTimestamp(): Flow<Long> = flowOf(0L)
    override suspend fun setLastMasterPasswordTimestamp(timestamp: Long) = Unit
    override fun getInactivityLockTimeout(): Flow<InactivityLockTimeout> = flowOf(InactivityLockTimeout.NEVER)
    // Never answers: these tests start no app, so to AutoLockManager every unlock is one in the background.
    override fun getBackgroundLockTimeout(): Flow<BackgroundLockTimeout> = flow { awaitCancellation() }
    override fun isShowFavourites(): Flow<Boolean> = flowOf(true)
    override fun isShowPasskeys(): Flow<Boolean> = flowOf(true)
    override fun isRestoreLastScreenOnUnlock(): Flow<Boolean> = flowOf(false)
    override fun getRecycleBinRetention(): Flow<RecycleBinRetention> = flowOf(RecycleBinRetention.NEVER)
}

/**
 * [attempts] keeps the count of wrong tries. [scope] stands for the app's own scope, and [autoLock]
 * for the app's own auto-lock. [credentials] and [passkeys] take the entries that a restore from a
 * backup imports.
 */
internal fun newAuthViewModel(
    vault: AuthRepository,
    settings: AppPreferencesRepository,
    attempts: DataStore<Preferences>,
    scope: CoroutineScope,
    importer: VaultImporter = unused(),
    autoLock: AutoLockManager = AutoLockManager(vault, settings),
    credentials: CredentialRepository = unused(),
    passkeys: PasskeyRepository = unused(),
) = AuthViewModel(
    authRepository = vault,
    appPrefs = settings,
    setupMasterPassword = SetupMasterPasswordUseCase(vault),
    unlockVault = UnlockVaultUseCase(vault),
    setupFromBackup = SetupFromBackupUseCase(vault, importer, credentials, passkeys),
    lockReasonStore = LockReasonStore(settings, scope),
    autoLockManager = autoLock,
    authAttemptsStore = AuthAttemptsStore(),
    passwordAttemptTracker = PasswordAttemptTracker(attempts),
    pinAttemptTracker = PinAttemptTracker(attempts),
    biometricAttemptTracker = BiometricAttemptTracker(attempts),
    secretKeyHolder = SecretKeyHolder(),
    importer = importer,
)

internal fun newAppViewModel(vault: AuthRepository, settings: AppPreferencesRepository) = AppViewModel(
    authRepository = vault,
    appPrefs = settings,
    purgeExpiredRecycleBin = PurgeExpiredRecycleBinUseCase(unused(), unused(), settings, unused()),
    restoreFromRecycleBin = RestoreFromRecycleBinUseCase(unused(), unused(), unused()),
    syncEngine = NoSync,
    messageCenter = AppMessageCenter(),
    credentialRepository = unused(),
)

/** Stands in for a [T] that the test never calls. A call fails with the name of the function. */
internal inline fun <reified T> unused(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        throw UnsupportedOperationException("unused: ${method.name}")
    } as T
