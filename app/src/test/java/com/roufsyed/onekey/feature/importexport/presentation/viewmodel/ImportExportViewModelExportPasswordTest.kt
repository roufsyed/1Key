package com.roufsyed.onekey.feature.importexport.presentation.viewmodel

import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.BackgroundLockTimeout
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.ConditionalSaveResult
import com.roufsyed.onekey.core.domain.model.EditableCredential
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.CredentialSortOrder
import com.roufsyed.onekey.core.domain.model.InactivityLockTimeout
import com.roufsyed.onekey.core.domain.model.MasterPasswordInterval
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import com.roufsyed.onekey.core.domain.model.ThemeMode
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.BiometricUnlockGate
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.domain.repository.SyncGate
import com.roufsyed.onekey.core.domain.usecase.ExportFormat
import com.roufsyed.onekey.core.domain.usecase.ExportVaultUseCase
import com.roufsyed.onekey.core.domain.usecase.ImportVaultUseCase
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.importexport.domain.EncryptedExportContext
import com.roufsyed.onekey.feature.importexport.domain.EncryptedParseResult
import com.roufsyed.onekey.feature.importexport.domain.ParsedImport
import com.roufsyed.onekey.feature.importexport.domain.VaultExporter
import com.roufsyed.onekey.feature.importexport.domain.VaultExporterImpl
import com.roufsyed.onekey.feature.importexport.domain.VaultImporter
import com.roufsyed.onekey.testing.TestCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Regression test for the export-password loss bug introduced on 2026-05-09 in
 * commit 102bda9 ("Add Argon2id backup KDF, password strength gating, secure
 * password fields, and unlock lockout").
 *
 * Symptom: the BackupScreen's `ExportPasswordVerified` event handler called
 * `viewModel.setPendingExportPassword(exportPasswordState.consume())` AFTER
 * the verify-button click had already called `consume()` once. The second
 * `consume()` returns an empty `CharArray` because [com.roufsyed.onekey.core.presentation
 * .lockaware.SecurePasswordFieldState.consume] clears the field state on the
 * first read. As a result every encrypted export taken between 2026-05-09 and
 * the fix was encrypted under `Argon2id("" || SK?, salt, params)` rather than
 * the user's master password, and the AEAD tag failed on every restore attempt
 * with the real password ("Wrong password or corrupted backup").
 *
 * The fix moves password ownership into the VM: `verifyPasswordForExport`
 * snapshots the caller's `CharArray` BEFORE `unlockWithPassword` zeroes it,
 * and on `Success` transfers the snapshot into `pendingExportPassword` -
 * the SAF-picker callback then reads the real bytes instead of the empty
 * array a UI-layer `consume()` would have produced.
 *
 * This test pins that VM-level transfer. Reflection is used to read the
 * private `pendingExportPassword` field because there is no public surface
 * that exposes it without also consuming it via `exportEncrypted` (which
 * requires an Android `Uri`/`Context` round-trip and would broaden the test
 * past the invariant it locks).
 *
 * The Secret Key tests further down pin what an encrypted export does while
 * Secret Key is on but not loaded in memory (edge case 56 of the
 * password-locked key plan): the screen state carries the refusal text,
 * nothing reaches the file the user picked, and no passkey is marked backed
 * up. They run that round-trip through the real export use case and
 * exporter, with [TestCrypto] in place of Argon2id.
 *
 * The tests after them pin the message after an encrypted export, through
 * the same round-trip: it names the Secret Key and where to find it exactly
 * when the backup it saved needs the Secret Key to restore.
 *
 * The tests under "Only a wrong password counts" pin which failed checks of
 * the master password count toward the lock: only a wrong password. Any other
 * failure shows its own text and counts nothing, and a right password resets
 * the count, as before.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ImportExportViewModelExportPasswordTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var appScope: CoroutineScope
    private lateinit var auth: FakeAuthRepository
    private lateinit var appPrefs: FakeAppPreferencesRepository
    private lateinit var credentialRepository: FakeCredentialRepository
    private lateinit var passkeys: FakePasskeyRepository
    private lateinit var vaultExporter: FakeVaultExporter
    private lateinit var vaultImporter: FakeVaultImporter
    private lateinit var vaultVersionStore: DataStore<Preferences>

    @Before fun setup() {
        // UnconfinedTestDispatcher so viewModelScope.launch lands inline. The
        // VM's `withContext(Dispatchers.Default)` hops to the REAL default
        // dispatcher; waitFor below polls real time to bridge that.
        Dispatchers.setMain(UnconfinedTestDispatcher())
        appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        auth = FakeAuthRepository()
        appPrefs = FakeAppPreferencesRepository()
        credentialRepository = FakeCredentialRepository()
        passkeys = FakePasskeyRepository()
        vaultExporter = FakeVaultExporter()
        vaultImporter = FakeVaultImporter()
        vaultVersionStore = freshStore("vault_version.preferences_pb")
    }

    @After fun teardown() {
        appScope.cancel()
        Dispatchers.resetMain()
    }

    // ── The regression lock ──────────────────────────────────────────────────

    @Test
    fun successful_verify_transfers_caller_password_into_pendingExportPassword() = runBlocking {
        val vm = buildVm()
        val seenEvents = mutableListOf<ImportExportEvent>()
        val eventJob = appScope.launch { vm.events.collect { seenEvents.add(it) } }

        val typed = "CorrectHorseBatteryStaple1!".toCharArray()
        vm.verifyPasswordForExport(typed)

        waitFor { seenEvents.any { it is ImportExportEvent.ExportPasswordVerified } }
        assertTrue(
            "verifyPasswordForExport must emit ExportPasswordVerified on a valid + correct " +
                "password - the rest of the assertions depend on having reached the success branch",
            seenEvents.any { it is ImportExportEvent.ExportPasswordVerified },
        )

        val pending = readPendingExportPassword(vm)
        assertNotNull(
            "After a successful verify the VM MUST own a non-null pending export password " +
                "snapshot. If this is null, the SAF-picker callback in BackupScreen will " +
                "fall through `pw = pendingExportPassword ?: return` and the export is " +
                "silently dropped on the floor.",
            pending,
        )
        assertEquals(
            "pendingExportPassword MUST equal the caller's typed password verbatim. The bug " +
                "this test guards against produced an empty CharArray here - the export then " +
                "encrypted the backup under Argon2id(\"\" || SK?, salt) instead of the real " +
                "MP, making every restore attempt fail with AEADBadTagException. If you ever " +
                "make BackupScreen's ExportPasswordVerified handler call setPendingExportPassword " +
                "(state.consume()) again, this test will fail because the field state has " +
                "ALREADY been cleared by the verify-button's consume() at submit time.",
            "CorrectHorseBatteryStaple1!",
            String(pending!!),
        )

        eventJob.cancel()
    }

    @Test
    fun snapshot_is_independent_of_callers_array_zero_in_unlockWithPassword() = runBlocking {
        // The real AuthRepository.unlockWithPassword zeroes its CharArray argument
        // as part of verifyMasterPassword's memory-hygiene contract. The FakeAuthRepository
        // below mirrors that behaviour. The snapshot the VM transfers into
        // pendingExportPassword MUST be a copy taken BEFORE that zero, not a reference -
        // otherwise the SAF-picker callback reads all-zero bytes and we're back to the bug.
        val vm = buildVm()
        val seenEvents = mutableListOf<ImportExportEvent>()
        val eventJob = appScope.launch { vm.events.collect { seenEvents.add(it) } }

        val typed = "CorrectHorseBatteryStaple1!".toCharArray()
        vm.verifyPasswordForExport(typed)
        waitFor { seenEvents.any { it is ImportExportEvent.ExportPasswordVerified } }

        // The fake confirmed unlockWithPassword zeroed its argument (this is the contract
        // the real implementation also keeps).
        assertTrue(
            "FakeAuthRepository.unlockWithPassword is expected to mirror the real impl and " +
                "zero its caller-owned CharArray. If this assertion fails, the test no longer " +
                "exercises the regression - the snapshot looks correct only because the source " +
                "array was never zeroed.",
            auth.lastUnlockPasswordWasZeroed,
        )

        val pending = readPendingExportPassword(vm)!!
        assertEquals(
            "pendingExportPassword survived the unlockWithPassword zero - it MUST be a " +
                "defensive copy taken before the call, not the caller's array",
            "CorrectHorseBatteryStaple1!",
            String(pending),
        )

        eventJob.cancel()
    }

    @Test
    fun weak_password_path_does_not_leave_a_pending_export_password() = runBlocking {
        val vm = buildVm()
        val seenEvents = mutableListOf<ImportExportEvent>()
        val eventJob = appScope.launch { vm.events.collect { seenEvents.add(it) } }

        vm.verifyPasswordForExport("abc".toCharArray())  // too short

        waitFor { seenEvents.any { it is ImportExportEvent.ExportPasswordTooWeak } }
        assertEquals(
            "Weak-password branch returns BEFORE the snapshot is taken, so pendingExportPassword " +
                "must remain null. If a stale snapshot leaks here, a subsequent SAF-picker " +
                "callback would encrypt the export with the prior session's password.",
            null,
            readPendingExportPassword(vm),
        )
        eventJob.cancel()
    }

    @Test
    fun wrong_password_path_does_not_leave_a_pending_export_password() = runBlocking {
        auth.unlockResult = AppResult.Error(AuthFailure.WrongMasterPassword())
        val vm = buildVm()
        val seenEvents = mutableListOf<ImportExportEvent>()
        val eventJob = appScope.launch { vm.events.collect { seenEvents.add(it) } }

        vm.verifyPasswordForExport("CorrectHorseBatteryStaple1!".toCharArray())

        waitFor {
            seenEvents.any { it is ImportExportEvent.ExportPasswordFailed } ||
                seenEvents.any { it is ImportExportEvent.ExportVaultLocked }
        }
        assertEquals(
            "On a wrong-password unlock, the snapshot MUST be zeroed in finally (transferred=false " +
                "branch). pendingExportPassword stays null so the next verify attempt starts " +
                "from a clean slate.",
            null,
            readPendingExportPassword(vm),
        )
        eventJob.cancel()
    }

    // ── Only a wrong password counts (rule R11 of the password-locked key plan) ──

    @Test
    fun wrong_passwords_count_and_the_third_locks_the_export_as_before() = runBlocking {
        auth.unlockResult = failedWith(AuthFailure.WrongMasterPassword())
        val vm = buildVm()
        val seen = collectEvents(vm)

        repeat(3) { verifyForExportAndAwait(vm, seen) }

        assertEquals(
            listOf(
                ImportExportEvent.ExportPasswordFailed(2),
                ImportExportEvent.ExportPasswordFailed(1),
                ImportExportEvent.ExportVaultLocked,
            ),
            seen.toList(),
        )
    }

    @Test
    fun other_failures_of_the_export_check_show_their_text_and_count_nothing() = runBlocking {
        // A failure of a type of its own, one of no such type with a text, and one without a text.
        val failures = listOf(
            failedWith(AuthFailure.StoredCopyMismatch()) to AuthFailure.StoredCopyMismatch().message!!,
            failedWith(IllegalStateException("Keystore unavailable")) to "Keystore unavailable",
            AppResult.Error(IllegalStateException()) to "Export failed",
        )
        val vm = buildVm()
        val seen = collectEvents(vm)

        for ((answer, _) in failures + failures) {
            auth.unlockResult = answer
            verifyForExportAndAwait(vm, seen)
        }
        auth.unlockResult = failedWith(AuthFailure.WrongMasterPassword())
        verifyForExportAndAwait(vm, seen)

        assertEquals(
            (failures + failures).map { ImportExportEvent.ExportPasswordCheckError(it.second) } +
                ImportExportEvent.ExportPasswordFailed(2),
            seen.toList(),
        )
        assertEquals("No failed check may leave a password for the export", null, readPendingExportPassword(vm))
    }

    @Test
    fun a_right_password_resets_the_count_of_wrong_ones() = runBlocking {
        val vm = buildVm()
        val seen = collectEvents(vm)

        auth.unlockResult = failedWith(AuthFailure.WrongMasterPassword())
        verifyForExportAndAwait(vm, seen)
        auth.unlockResult = AppResult.Success(Unit)
        verifyForExportAndAwait(vm, seen)
        auth.unlockResult = failedWith(AuthFailure.WrongMasterPassword())
        verifyForExportAndAwait(vm, seen)

        assertEquals(
            listOf(
                ImportExportEvent.ExportPasswordFailed(2),
                ImportExportEvent.ExportPasswordVerified,
                ImportExportEvent.ExportPasswordFailed(2),
            ),
            seen.toList(),
        )
    }

    @Test
    fun the_check_before_a_plain_export_says_wrong_password_only_for_a_wrong_password() = runBlocking {
        // This check counts nothing, as before. A failure without a text of its own shows
        // "Wrong password" only when it is a wrong password.
        val cases = listOf(
            failedWith(AuthFailure.WrongMasterPassword()) to "Incorrect master password. Please try again.",
            AppResult.Error(AuthFailure.WrongMasterPassword()) to "Wrong password",
            failedWith(AuthFailure.StoredCopyMismatch()) to AuthFailure.StoredCopyMismatch().message!!,
            AppResult.Error(IllegalStateException()) to "Export failed",
        )
        val vm = buildVm()
        val seen = collectEvents(vm)

        for ((answer, _) in cases) {
            auth.unlockResult = answer
            val expected = seen.size + 1
            vm.verifyPasswordForPlainExport("CorrectHorseBatteryStaple1!".toCharArray())
            waitFor { seen.size >= expected }
        }

        assertEquals(cases.map { ImportExportEvent.PlainExportDenied(it.second) }, seen.toList())
    }

    // ── Encrypted export while Secret Key is not loaded ──────────────────────

    @Test
    fun encrypted_export_without_the_secret_key_loaded_shows_the_text_and_saves_nothing() = runBlocking {
        auth.secretKeyEnabled = true
        val saved = givenAnEntryWithAPasskeyAndAPickedFile()
        val vm = buildVm(exporter = VaultExporterImpl(TestCrypto(), SecretKeyHolder()))

        exportEncryptedAndWait(vm)

        assertEquals(ImportExportUiState.Error(SECRET_KEY_NOT_LOADED_TEXT), vm.uiState.value)
        assertEquals("Nothing may reach the file the user picked", 0, saved.size())
        assertTrue(
            "A refused export must not mark any passkey backed up, got ${passkeys.markedBackedUp}",
            passkeys.markedBackedUp.isEmpty(),
        )
    }

    @Test
    fun encrypted_export_with_the_secret_key_loaded_saves_the_backup_and_marks_its_passkey() = runBlocking {
        // The counterpart of the test above, on the same doubles: they do see what is
        // saved and what is marked, so the "nothing" asserted there is real.
        auth.secretKeyEnabled = true
        val saved = givenAnEntryWithAPasskeyAndAPickedFile()
        val holder = SecretKeyHolder()
        holder.setBytes(ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it + 1).toByte() })
        val vm = buildVm(exporter = VaultExporterImpl(TestCrypto(), holder))

        exportEncryptedAndWait(vm)

        assertTrue("Expected Success, got ${vm.uiState.value}", vm.uiState.value is ImportExportUiState.Success)
        val backup = saved.toByteArray()
        // FLAGS follows the 8-byte MAGIC, VERSION and FORMAT (BackupEncryption's KDoc).
        assertEquals("FLAGS bit 0 must say that the Secret Key is needed", 0x01.toByte(), backup[10])
        assertEquals(listOf(listOf(PASSKEY_ID)), passkeys.markedBackedUp)
    }

    // ── The message after an encrypted export ────────────────────────────────

    @Test
    fun the_message_after_an_encrypted_export_names_the_secret_key_while_it_is_on() = runBlocking {
        auth.secretKeyEnabled = true
        val saved = givenAnEntryWithAPasskeyAndAPickedFile()
        val holder = SecretKeyHolder()
        holder.setBytes(ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it + 1).toByte() })
        val vm = buildVm(exporter = VaultExporterImpl(TestCrypto(), holder))

        exportEncryptedAndWait(vm)

        assertEquals("The backup needs the Secret Key", 0x01.toByte(), saved.toByteArray()[10])
        assertEquals(ImportExportUiState.Success(SAVED_WITH_SECRET_KEY_TEXT), vm.uiState.value)
    }

    @Test
    fun the_message_after_an_encrypted_export_names_only_the_master_password_while_the_secret_key_is_off() =
        runBlocking {
            auth.secretKeyEnabled = false
            val saved = givenAnEntryWithAPasskeyAndAPickedFile()
            val vm = buildVm(exporter = VaultExporterImpl(TestCrypto(), SecretKeyHolder()))

            exportEncryptedAndWait(vm)

            assertEquals("The backup needs only the master password", 0x00.toByte(), saved.toByteArray()[10])
            assertEquals(ImportExportUiState.Success(SAVED_WITHOUT_SECRET_KEY_TEXT), vm.uiState.value)
        }

    // ── helpers ──────────────────────────────────────────────────────────────

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private val pickedFile: Uri = Uri.parse("content://test.documents/document/backup.1key")

    private val entry = Credential(
        id = "cred-1", title = "GitHub", username = "rouf", password = "pw", url = "https://github.com",
        notes = "", otpParams = null, tags = listOf("Login"), customFields = emptyList(),
        createdAt = 1L, updatedAt = 2L,
    )

    // The export only base64-encodes the private key, so any bytes stand in for one.
    private val passkey = Passkey(
        id = PASSKEY_ID, credentialId = "cred-1", rpId = "github.com", rpName = "GitHub",
        userName = "rouf", userDisplayName = "Rouf", userHandle = ByteArray(16) { 1 },
        webauthnCredentialId = ByteArray(32) { 2 }, privateKeyPkcs8 = ByteArray(32) { 3 },
        prfSecret = null, origin = PasskeyOrigin.Browser("https://github.com"),
        createdAt = 1L, lastUsedAt = null, backedUpAt = null,
    )

    /**
     * One entry with one passkey for the export to carry, and a file the user picked.
     * Returns the stream that receives what is saved to that file.
     */
    private suspend fun givenAnEntryWithAPasskeyAndAPickedFile(): ByteArrayOutputStream {
        credentialRepository.active = listOf(entry)
        passkeys.save(passkey)
        val saved = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStream(pickedFile, saved)
        return saved
    }

    /** Runs an encrypted JSON export to [pickedFile], as the picker callback does, until it ends. */
    private suspend fun exportEncryptedAndWait(vm: ImportExportViewModel) {
        vm.setPendingExportPassword("CorrectHorseBatteryStaple1!".toCharArray())
        vm.exportEncrypted(pickedFile, ExportFormat.JSON, context)
        waitFor {
            val state = vm.uiState.value
            state is ImportExportUiState.Success || state is ImportExportUiState.Error
        }
    }

    /** A failure as the repository gives it: with the failure's own message as its text. */
    private fun failedWith(failure: Throwable) = AppResult.Error(failure, failure.message)

    /** Collects every event of [vm] from now on, in order. */
    private fun collectEvents(vm: ImportExportViewModel): List<ImportExportEvent> {
        val seen = CopyOnWriteArrayList<ImportExportEvent>()
        appScope.launch { vm.events.collect { seen += it } }
        return seen
    }

    /** Runs the check before an encrypted export with a strong password, and waits for its one event. */
    private suspend fun verifyForExportAndAwait(vm: ImportExportViewModel, seen: List<ImportExportEvent>) {
        val expected = seen.size + 1
        vm.verifyPasswordForExport("CorrectHorseBatteryStaple1!".toCharArray())
        waitFor { seen.size >= expected }
    }

    private fun readPendingExportPassword(vm: ImportExportViewModel): CharArray? {
        val field = ImportExportViewModel::class.java.getDeclaredField("pendingExportPassword")
        field.isAccessible = true
        return field.get(vm) as? CharArray
    }

    private suspend fun waitFor(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(20)
        }
    }

    private fun freshStore(name: String): DataStore<Preferences> {
        val file = tempFolder.newFile(name)
        file.delete()
        return PreferenceDataStoreFactory.create(scope = appScope, produceFile = { file })
    }

    private fun buildVm(exporter: VaultExporter = vaultExporter): ImportExportViewModel {
        val vaultVersionTracker = VaultVersionTracker(vaultVersionStore)
        val exportVaultUseCase = ExportVaultUseCase(
            repository = credentialRepository,
            exporter = exporter,
            vaultVersionTracker = vaultVersionTracker,
            authRepository = auth,
            passkeyRepository = passkeys,
        )
        val importVaultUseCase = ImportVaultUseCase(
            repository = credentialRepository,
            importer = vaultImporter,
            passkeyRepository = FakePasskeyRepository(),
        )
        val autoLockManager = AutoLockManager(auth, appPrefs)
        return ImportExportViewModel(
            exportVault = exportVaultUseCase,
            importVault = importVaultUseCase,
            autoLockManager = autoLockManager,
            authRepository = auth,
            appPreferencesRepository = appPrefs,
        )
    }

    // ── fakes ────────────────────────────────────────────────────────────────

    /**
     * Mirrors the real [com.roufsyed.onekey.core.data.repository.AuthRepositoryImpl.unlockWithPassword]
     * memory contract: the caller-owned password CharArray is zeroed in place as part
     * of verifyMasterPassword. The flag [lastUnlockPasswordWasZeroed] lets the test
     * assert the contract still holds so the "snapshot survives the zero" invariant
     * is being exercised end-to-end.
     */
    private class FakeAuthRepository : AuthRepository {
        var unlockResult: AppResult<Unit> = AppResult.Success(Unit)
        var lastUnlockPasswordWasZeroed: Boolean = false
        var secretKeyEnabled: Boolean = false

        override suspend fun unlockWithPassword(password: CharArray): AppResult<Unit> {
            val outcome = unlockResult
            password.fill(' ')
            lastUnlockPasswordWasZeroed = password.all { it == ' ' }
            return outcome
        }

        override fun isUnlocked(): Flow<Boolean> = flowOf(false)
        override fun isSetupComplete(): Flow<Boolean> = flowOf(true)
        override fun isPinSetup(): Flow<Boolean> = flowOf(false)

        override suspend fun setupMasterPassword(password: CharArray): AppResult<Unit> =
            error("unused")
        override suspend fun setupMasterPasswordWithSecretKey(
            password: CharArray,
            secretKey: ByteArray,
        ): AppResult<Unit> = error("unused")
        override suspend fun setupMasterPasswordOptingOutOfSecretKey(
            password: CharArray,
        ): AppResult<Unit> = error("unused")
        override suspend fun setupWithSecretKeyFromBackup(
            password: CharArray,
            secretKey: ByteArray,
        ): AppResult<Unit> = error("unused")
        override suspend fun unlockWithPin(pin: CharArray): AppResult<Unit> = error("unused")
        override suspend fun unlockWithBiometric(): AppResult<Unit> = error("unused")
        override suspend fun verifyPin(pin: CharArray): AppResult<Unit> = error("unused")
        override suspend fun verifyMasterPassword(password: CharArray): AppResult<Unit> =
            error("unused")
        override suspend fun setupPin(pin: CharArray): AppResult<Unit> = error("unused")
        override suspend fun enableBiometricUnlock(password: CharArray): AppResult<Unit> = error("unused")
        override suspend fun disableBiometricUnlock(): AppResult<AuthRepository.QuickCopyRemoval> = error("unused")
        override suspend fun removePinWithPassword(password: CharArray): AppResult<AuthRepository.QuickCopyRemoval> =
            error("unused")
        override suspend fun changePassword(
            oldPassword: CharArray,
            newPassword: CharArray,
        ): AppResult<Unit> = error("unused")
        override suspend fun lock(): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun resetPin(): AppResult<Unit> = error("unused")
        override suspend fun resetVault(): AppResult<Unit> = error("unused")
        override suspend fun clearAll(): AppResult<Unit> = error("unused")
        override fun observeActiveKdfPreset(): Flow<KdfPreset> = flowOf(KdfPreset.STANDARD)
        override fun observeActiveKdfCustomParams(): Flow<Pair<Int, Int>?> = flowOf(null)
        override suspend fun activeKdfParams(): KdfParams = KdfPreset.STANDARD.toKdfParams()
        override suspend fun isSecretKeyEnabled(): Boolean = secretKeyEnabled
        override fun observeIsSecretKeyEnabled(): Flow<Boolean> = flowOf(false)
        override fun observeSecretKeyOptedOut(): Flow<Boolean> = flowOf(false)
        override fun needsPasswordCopy(): Flow<Boolean> = error("unused")
    }

    private class FakeAppPreferencesRepository : AppPreferencesRepository {
        override fun isSyncEnabled(): Flow<Boolean> = flowOf(false)
        override suspend fun setSyncEnabled(enabled: Boolean) = Unit
        override fun getSyncLocationUri(): Flow<String?> = flowOf(null)
        override suspend fun setSyncLocationUri(uri: String?) = Unit
        override fun isSyncCompletionNotificationEnabled(): Flow<Boolean> = flowOf(false)
        override suspend fun setSyncCompletionNotificationEnabled(enabled: Boolean) = Unit
        override fun getSyncLastSuccessAt(): Flow<Long> = flowOf(0L)
        override suspend fun setSyncLastSuccessAt(timestamp: Long) = Unit
        override suspend fun getSyncGateDirect(): SyncGate = SyncGate(enabled = false, locationUri = null)
        override fun getBackgroundLockTimeout(): Flow<BackgroundLockTimeout> =
            flowOf(BackgroundLockTimeout.IMMEDIATE)
        override fun getInactivityLockTimeout(): Flow<InactivityLockTimeout> =
            flowOf(InactivityLockTimeout.THIRTY_SECONDS)

        override fun getThemeMode(): Flow<ThemeMode> = error("unused")
        override suspend fun setThemeMode(mode: ThemeMode) = error("unused")
        override fun isBiometricEnabled(): Flow<Boolean> = error("unused")
        override fun isScreenshotsEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setScreenshotsEnabled(enabled: Boolean) = error("unused")
        override suspend fun setBackgroundLockTimeout(timeout: BackgroundLockTimeout) = error("unused")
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
        override fun getCredentialSortOrder(): Flow<CredentialSortOrder> = error("unused")
        override suspend fun setCredentialSortOrder(order: CredentialSortOrder) = error("unused")
        override fun isHideTopBarOnScroll(): Flow<Boolean> = error("unused")
        override suspend fun setHideTopBarOnScroll(enabled: Boolean) = error("unused")
        override fun isNotesRenderMarkdownEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setNotesRenderMarkdownEnabled(enabled: Boolean) = error("unused")
        override fun isVaultFooterVisible(): Flow<Boolean> = error("unused")
        override suspend fun setVaultFooterVisible(visible: Boolean) = error("unused")
        override fun getRecycleBinRetention(): Flow<RecycleBinRetention> = error("unused")
        override suspend fun setRecycleBinRetention(retention: RecycleBinRetention) = error("unused")
        override fun isRecycleBinEnabled(): Flow<Boolean> = error("unused")
        override suspend fun setRecycleBinEnabled(enabled: Boolean) = error("unused")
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
    }

    /**
     * The export use case calls [getAllCredentials] + [getAllInRecycleBin] at the
     * start of every encrypted export. The export-password tests never trigger an
     * export - only verify - so they leave [active] empty; the Secret Key tests put
     * in the entry their passkey belongs to. The recycle bin stays empty.
     */
    private class FakeCredentialRepository : CredentialRepository {
        var active: List<Credential> = emptyList()

        override suspend fun getAllCredentials(): AppResult<List<Credential>> = AppResult.Success(active)
        override suspend fun getAllInRecycleBin(): AppResult<List<Credential>> = AppResult.Success(emptyList())

        override fun observeCredential(id: String): Flow<Credential?> = flowOf(null)
        override fun observeCredentialIncludingDeleted(id: String): Flow<Credential?> = flowOf(null)
        override suspend fun getCredential(id: String): AppResult<Credential> = error("unused")
        override suspend fun getForUpdate(id: String): AppResult<EditableCredential> = error("unused")
        override suspend fun saveIfUnchanged(credential: Credential, revision: EntryRevision): AppResult<ConditionalSaveResult> = error("unused")
        override suspend fun saveCredential(credential: Credential): AppResult<Unit> = error("unused")
        override suspend fun deleteCredential(id: String): AppResult<Unit> = error("unused")
        override suspend fun hardDeleteCredential(id: String): AppResult<Unit> = error("unused")
        override suspend fun restoreCredential(id: String): AppResult<Unit> = error("unused")
        override suspend fun purgeFromRecycleBin(id: String): AppResult<Unit> = error("unused")
        override suspend fun emptyRecycleBin(): AppResult<Int> = error("unused")
        override suspend fun purgeRecycleBinOlderThan(cutoff: Long): AppResult<Int> = error("unused")
        override fun observeRecycleBin(): Flow<List<Credential>> = flowOf(emptyList())
        override fun observeRecycleBinCount(): Flow<Int> = flowOf(0)
        override suspend fun importCredentials(credentials: List<Credential>): AppResult<Int> = error("unused")
        override fun observeCount(): Flow<Int> = flowOf(0)
        override fun observeCountForTag(tag: String): Flow<Int> = flowOf(0)
        override fun observeFavoriteCount(): Flow<Int> = flowOf(0)
        override fun observeUncategorisedCount(): Flow<Int> = flowOf(0)
        override fun observeFavorites(): Flow<List<Credential>> = flowOf(emptyList())
        @Suppress("OVERRIDE_DEPRECATION")
        override fun observeCredentials(
            query: String,
            tag: String,
            sortOrder: CredentialSortOrder,
        ): Flow<List<Credential>> = flowOf(emptyList())
        @Suppress("OVERRIDE_DEPRECATION")
        override fun observeFavoritesSorted(sortOrder: CredentialSortOrder): Flow<List<Credential>> =
            flowOf(emptyList())
        override fun observeRotatingOtp(): Flow<List<Credential>> = flowOf(emptyList())
        override fun observeHotpEntries(): Flow<List<Credential>> = flowOf(emptyList())
        override suspend fun incrementHotpCounter(credentialId: String): AppResult<Long?> = error("unused")
        override suspend fun toggleFavorite(id: String, isFavorite: Boolean): AppResult<Unit> = error("unused")
        override suspend fun deleteAllCredentials(): AppResult<Unit> = error("unused")
        override suspend fun markAccessed(id: String): AppResult<Unit> = error("unused")
    }

    private class FakeVaultExporter : VaultExporter {
        override suspend fun export(
            credentials: List<Credential>,
            format: ExportFormat,
            path: String,
        ): AppResult<Unit> = error("unused")

        override suspend fun exportEncrypted(
            credentials: List<Credential>,
            password: CharArray,
            format: ExportFormat,
            path: String,
            context: EncryptedExportContext,
            createdAtMs: Long,
            vaultVersion: Int,
        ): AppResult<Unit> = error("unused")

        override fun serializeForSync(
            credentials: List<Credential>,
            format: ExportFormat,
        ): ByteArray = error("unused")
    }

    private class FakeVaultImporter : VaultImporter {
        override suspend fun isEncrypted(path: String): Boolean = error("unused")
        override suspend fun parse(path: String): AppResult<ParsedImport> = error("unused")
        override suspend fun parseEncrypted(
            path: String,
            password: CharArray,
            secretKey: ByteArray?,
        ): EncryptedParseResult = error("unused")
    }

    private companion object {
        /** The owner's approved text, verbatim (plan section 10, owner decisions 2026-12-17). */
        const val SECRET_KEY_NOT_LOADED_TEXT =
            "1Key couldn't load your Secret Key. Unlock with your master password, then try again."

        /** The second sentence is the owner's approved text, verbatim (plan section 10, EX1, 2026-12-22). */
        const val SAVED_WITH_SECRET_KEY_TEXT = "Your encrypted backup has been saved successfully. " +
            "Keep it somewhere safe - you'll need your master password and your Secret Key (it's on your Emergency Kit) to restore from it."

        /** The message as it was before EX1, unchanged while the Secret Key is off. */
        const val SAVED_WITHOUT_SECRET_KEY_TEXT = "Your encrypted backup has been saved successfully. " +
            "Keep it somewhere safe - you'll need your master password to restore from it."

        const val PASSKEY_ID = "pk-1"
    }
}
