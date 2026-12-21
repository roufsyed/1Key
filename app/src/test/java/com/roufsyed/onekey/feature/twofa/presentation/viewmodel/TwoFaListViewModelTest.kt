package com.roufsyed.onekey.feature.twofa.presentation.viewmodel

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.BackgroundLockTimeout
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialHistoryEntry
import com.roufsyed.onekey.core.domain.model.CredentialSortOrder
import com.roufsyed.onekey.core.domain.model.InactivityLockTimeout
import com.roufsyed.onekey.core.domain.model.MasterPasswordInterval
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import com.roufsyed.onekey.core.domain.model.ThemeMode
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.BiometricUnlockGate
import com.roufsyed.onekey.core.domain.repository.CredentialHistoryRepository
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.repository.SyncGate
import com.roufsyed.onekey.core.domain.usecase.DeleteCredentialUseCase
import com.roufsyed.onekey.core.domain.usecase.HardDeleteCredentialUseCase
import com.roufsyed.onekey.core.domain.usecase.InMemoryCredentialRepository
import com.roufsyed.onekey.core.domain.usecase.RemoveTwoFaUseCase
import com.roufsyed.onekey.core.security.SecureClipboardManager
import com.roufsyed.onekey.core.security.VaultLockedException
import com.roufsyed.onekey.feature.twofa.domain.OtpGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The 2FA tab marks an entry that holds a passkey as part of a login, and its
 * Remove keeps such an entry. Robolectric only supplies the Context that
 * SecureClipboardManager needs; nothing here touches the clipboard.
 *
 * The rotating-code loop ticks forever on the test scheduler. These tests
 * advance with runCurrent() and never with advanceUntilIdle(), and each runs
 * inside [runWithVm], which cancels the ViewModel's scope when the body ends:
 * runTest drains the scheduler after the body, which would otherwise never
 * return, even after a failed assertion.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TwoFaListViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val passkeys = FakePasskeyRepository()
    private val prefs = PrefsFor2faTab()

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun twoFaOnly(id: String, type: OtpType = OtpType.TOTP) = Credential(
        id = id, title = "Account $id", username = "octocat", password = "", url = "", notes = "",
        otpParams = OtpParams(type = type, secret = "JBSWY3DPEHPK3PXP"), tags = emptyList(), customFields = emptyList(),
        createdAt = 1L, updatedAt = 1L,
    )

    private fun passkeyFor(credentialId: String) = Passkey(
        id = "pk-$credentialId", credentialId = credentialId, rpId = "github.com", rpName = "GitHub",
        userName = "octocat", userDisplayName = "", userHandle = byteArrayOf(1), webauthnCredentialId = byteArrayOf(2),
        privateKeyPkcs8 = byteArrayOf(3), prfSecret = null, origin = PasskeyOrigin.Browser("https://github.com"),
        createdAt = 0L, lastUsedAt = null, backedUpAt = null,
    )

    private fun vm(repo: InMemoryCredentialRepository) = TwoFaListViewModel(
        credentialRepository = repo,
        otpGenerator = OtpGenerator(),
        removeTwoFa = RemoveTwoFaUseCase(
            credentialRepository = repo,
            passkeyRepository = passkeys,
            deleteCredential = DeleteCredentialUseCase(repo),
            hardDeleteCredential = HardDeleteCredentialUseCase(repo, NoHistory(), passkeys),
        ),
        secureClipboard = SecureClipboardManager(RuntimeEnvironment.getApplication()),
        passkeyRepository = passkeys,
        appPrefs = prefs,
        computeDispatcher = dispatcher,
    )

    private fun TwoFaListViewModel.entry(id: String): TwoFaListEntry =
        entries.value!!.single { it.credential.id == id }

    private fun runWithVm(
        repo: InMemoryCredentialRepository,
        body: suspend TestScope.(TwoFaListViewModel) -> Unit,
    ) = runTest(dispatcher) {
        val vm = vm(repo)
        try {
            body(vm)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test fun an_entry_holding_a_passkey_is_shown_as_part_of_a_login() {
        val repo = InMemoryCredentialRepository(listOf(twoFaOnly("a"), twoFaOnly("b"), twoFaOnly("h", OtpType.HOTP)))
        runBlocking {
            passkeys.save(passkeyFor("a"))
            passkeys.save(passkeyFor("h"))
        }
        runWithVm(repo) { vm ->
            runCurrent()

            assertTrue(vm.entry("a").holdsPasskeys)
            assertTrue(vm.entry("a").isLinkedCredential)
            assertFalse(vm.entry("b").isLinkedCredential)
            // Counter-based rows go through their own flow; the mark must reach them too.
            assertTrue(vm.entry("h") is HotpListEntry)
            assertTrue(vm.entry("h").isLinkedCredential)
        }
    }

    @Test fun remove_on_an_entry_holding_a_passkey_takes_only_the_2fa() {
        val repo = InMemoryCredentialRepository(listOf(twoFaOnly("a")))
        runBlocking { passkeys.save(passkeyFor("a")) }
        prefs.binEnabled.value = false
        runWithVm(repo) { vm ->
            runCurrent()

            vm.removeTotp(vm.entry("a"))
            runCurrent()

            val stored = repo.rows.getValue("a")
            assertNull(stored.otpParams)
            assertNull(stored.deletedAt)
            assertEquals(listOf("pk-a"), passkeys.all.map { it.id })
        }
    }

    @Test fun remove_on_a_bare_2fa_entry_follows_the_recycle_bin_setting() {
        val repo = InMemoryCredentialRepository(listOf(twoFaOnly("a"), twoFaOnly("b")))
        runWithVm(repo) { vm ->
            runCurrent()

            vm.removeTotp(vm.entry("a"))
            runCurrent()
            assertNotNull("bin on: the entry waits in the recycle bin", repo.rows.getValue("a").deletedAt)

            prefs.binEnabled.value = false
            runCurrent()
            vm.removeTotp(vm.entry("b"))
            runCurrent()
            assertFalse("bin off: the entry is gone for good", "b" in repo.rows)
        }
    }

    @Test fun a_failed_remove_tells_the_user_and_a_lock_does_not() {
        val repo = InMemoryCredentialRepository(listOf(twoFaOnly("a")))
        runWithVm(repo) { vm ->
            val messages = mutableListOf<String>()
            backgroundScope.launch { vm.messages.collect { messages += it } }
            runCurrent()

            passkeys.failNextCount = IllegalStateException("disk I/O error")
            vm.removeTotp(vm.entry("a"))
            runCurrent()
            assertEquals(listOf("Couldn't remove the 2FA. Try again."), messages)
            assertNotNull(repo.rows.getValue("a").otpParams)

            passkeys.failNextCount = VaultLockedException()
            vm.removeTotp(vm.entry("a"))
            runCurrent()
            assertEquals("a lock routes to the lock screen; no message", 1, messages.size)
            assertNotNull(repo.rows.getValue("a").otpParams)
        }
    }

    private class NoHistory : CredentialHistoryRepository {
        override suspend fun snapshotCredential(credential: Credential): AppResult<Unit> = AppResult.Success(Unit)
        override fun observeHistory(credentialId: String): Flow<List<CredentialHistoryEntry>> = flowOf(emptyList())
        override suspend fun deleteForCredential(credentialId: String): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun deleteAll(): AppResult<Unit> = AppResult.Success(Unit)
    }

    /** Only the top-bar and recycle-bin preferences are read; everything else is unreachable from this ViewModel. */
    private class PrefsFor2faTab : AppPreferencesRepository {
        val binEnabled = MutableStateFlow(true)

        override fun isHideTopBarOnScroll(): Flow<Boolean> = flowOf(true)
        override fun isRecycleBinEnabled(): Flow<Boolean> = binEnabled
        override fun getRecycleBinRetention(): Flow<RecycleBinRetention> = flowOf(RecycleBinRetention.DAYS_30)

        override suspend fun setHideTopBarOnScroll(enabled: Boolean) = error("unused")
        override fun getCredentialSortOrder(): Flow<CredentialSortOrder> = error("unused")
        override suspend fun setCredentialSortOrder(order: CredentialSortOrder) = error("unused")
        override suspend fun setRecycleBinEnabled(enabled: Boolean) = error("unused")
        override fun isNotesRenderMarkdownEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setNotesRenderMarkdownEnabled(enabled: Boolean) = error("unused")
        override fun isVaultFooterVisible(): Flow<Boolean> = error("unused")
        override suspend fun setVaultFooterVisible(visible: Boolean) = error("unused")
        override fun getThemeMode(): Flow<ThemeMode> = error("unused")
        override suspend fun setThemeMode(mode: ThemeMode) = error("unused")
        override fun isBiometricEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setBiometricEnabled(enabled: Boolean) = error("unused")
        override fun isScreenshotsEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setScreenshotsEnabled(enabled: Boolean) = error("unused")
        override fun getBackgroundLockTimeout(): Flow<BackgroundLockTimeout> = error("unused")
        override suspend fun setBackgroundLockTimeout(timeout: BackgroundLockTimeout) = error("unused")
        override fun getInactivityLockTimeout(): Flow<InactivityLockTimeout> = error("unused")
        override suspend fun setInactivityLockTimeout(timeout: InactivityLockTimeout) = error("unused")
        override fun isMasterPasswordRecheckEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setMasterPasswordRecheckEnabled(enabled: Boolean) = error("unused")
        override fun getMasterPasswordRecheckInterval(): Flow<MasterPasswordInterval> = error("unused")
        override suspend fun setMasterPasswordRecheckInterval(interval: MasterPasswordInterval) = error("unused")
        override fun getLastMasterPasswordTimestamp(): Flow<Long> = error("unused")
        override suspend fun setLastMasterPasswordTimestamp(timestamp: Long) = error("unused")
        override fun isShowFavourites(): Flow<Boolean> = error("unused")
        override suspend fun setShowFavourites(show: Boolean) = error("unused")
        override fun isShowPasskeys(): Flow<Boolean> = error("unused")
        override suspend fun setShowPasskeys(show: Boolean) = error("unused")
        override suspend fun setRecycleBinRetention(retention: RecycleBinRetention) = error("unused")
        override fun isRestoreLastScreenOnUnlock(): Flow<Boolean> = error("unused")
        override suspend fun isRestoreLastScreenOnUnlockDirect(): Boolean = error("unused")
        override suspend fun setRestoreLastScreenOnUnlock(enabled: Boolean) = error("unused")
        override fun isAutofillEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setAutofillEnabled(enabled: Boolean) = error("unused")
        override fun isAutofillCategoryFilterEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setAutofillCategoryFilterEnabled(enabled: Boolean) = error("unused")
        override fun isAutofillSaveUrlOnCrossHostEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setAutofillSaveUrlOnCrossHostEnabled(enabled: Boolean) = error("unused")
        override fun getLockReasonContext(): Flow<String?> = error("unused")
        override suspend fun getLockReasonContextDirect(): String? = error("unused")
        override suspend fun setLockReasonContext(context: String?) = error("unused")
        override fun getAcknowledgedAttestationReason(): Flow<String?> = error("unused")
        override suspend fun setAcknowledgedAttestationReason(reason: String) = error("unused")
        override fun getBiometricUnlockGate(): Flow<BiometricUnlockGate> = error("unused")
        override fun isSyncEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setSyncEnabled(enabled: Boolean) = error("unused")
        override fun getSyncLocationUri(): Flow<String?> = error("unused")
        override suspend fun setSyncLocationUri(uri: String?) = error("unused")
        override fun isSyncCompletionNotificationEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setSyncCompletionNotificationEnabled(enabled: Boolean) = error("unused")
        override fun getSyncLastSuccessAt(): Flow<Long> = error("unused")
        override suspend fun setSyncLastSuccessAt(timestamp: Long) = error("unused")
        override suspend fun getSyncGateDirect(): SyncGate = error("unused")
    }
}
