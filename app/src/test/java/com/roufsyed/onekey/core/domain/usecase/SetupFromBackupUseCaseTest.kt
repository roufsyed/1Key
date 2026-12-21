package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.ConditionalSaveResult
import com.roufsyed.onekey.core.domain.model.EditableCredential
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.CredentialSortOrder
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.feature.importexport.domain.EncryptedParseResult
import com.roufsyed.onekey.feature.importexport.domain.FailedEntry
import com.roufsyed.onekey.feature.importexport.domain.ImportResult
import com.roufsyed.onekey.feature.importexport.domain.ParsedImport
import com.roufsyed.onekey.feature.importexport.domain.VaultImporter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression test for the SetupFromBackup zeroed-password bug.
 *
 * Background: [com.roufsyed.onekey.feature.importexport.domain.BackupEncryption.decrypt] zeros the caller's
 * password CharArray after deriving the KDF key. The historical bug in [SetupFromBackupUseCase]
 * was that the same CharArray was passed to both `parseEncrypted` (which zeroed it) and
 * then `setupMasterPassword` (which read all-spaces input and silently set up the vault
 * keyed to "N spaces" rather than the user's password).
 *
 * This test pins down the contract: even when `parseEncrypted` zeros its input,
 * `setupMasterPassword` must receive the original password byte-for-byte.
 *
 * It also checks the result of the import. AuthViewModelSecretKeyTest checks what the
 * import saves, for the restores with and without a Secret Key.
 */
class SetupFromBackupUseCaseTest {

    @Test
    fun `setupMasterPassword receives original password despite parseEncrypted zeroing its input`() = runBlocking {
        val originalPassword = "MyP@ss123!".toCharArray()
        val expectedSnapshot = originalPassword.copyOf()

        val fakeImporter = ZeroingFakeImporter()
        val capturingAuth = CapturingFakeAuth()
        val fakeCreds = NoopFakeCreds()

        val useCase = SetupFromBackupUseCase(capturingAuth, fakeImporter, fakeCreds, FakePasskeyRepository())
        val result = useCase(originalPassword, "/fake/path.1key")

        assertTrue(
            "use case should succeed when parseEncrypted and setupMasterPassword both succeed",
            result is AppResult.Success,
        )
        val captured = capturingAuth.capturedSetupPassword
        assertNotNull("setupMasterPassword should have been invoked exactly once", captured)
        // The exact assertion that catches the original bug:
        assertArrayEquals(
            "setupMasterPassword received the original password (not the zeroed copy)",
            expectedSnapshot,
            captured,
        )
        // And the importer should have been invoked, confirming we exercised the consume path:
        assertEquals(1, fakeImporter.parseEncryptedCalls)
        assertTrue(
            "the CharArray passed to parseEncrypted is expected to be zeroed by the contract",
            fakeImporter.lastReceivedPasswordAfterReturn?.all { it == ' ' } == true,
        )
    }

    @Test
    fun `wrong password (parseEncrypted error) does not invoke setupMasterPassword`() = runBlocking {
        val password = "wrong".toCharArray()
        val fakeImporter = object : ZeroingFakeImporter() {
            override suspend fun parseEncrypted(
                path: String,
                password: CharArray,
                secretKey: ByteArray?,
            ): EncryptedParseResult {
                // Mirror real implementation: zero even on failure.
                password.fill(' ')
                return EncryptedParseResult.Failure(
                    throwable = IllegalStateException("Wrong password"),
                    message = "Wrong password",
                )
            }
        }
        val capturingAuth = CapturingFakeAuth()
        val fakeCreds = NoopFakeCreds()

        val useCase = SetupFromBackupUseCase(capturingAuth, fakeImporter, fakeCreds, FakePasskeyRepository())
        val result = useCase(password, "/fake/path.1key")

        assertTrue("returns the importer's Error", result is AppResult.Error)
        assertEquals(
            "setupMasterPassword must NOT be invoked when decryption failed",
            null,
            capturingAuth.capturedSetupPassword,
        )
    }

    @Test
    fun `the result counts the passkeys that were saved and keeps the rows that could not be read`() = runBlocking {
        val unreadable = FailedEntry(rowIndex = 2, reason = "Missing title")
        val importer = ZeroingFakeImporter(ParsedImport(listOf(loginWithPasskeys(1, 2, 3)), listOf(unreadable)))
        val saved = FakePasskeyRepository()
        val passkeys = object : PasskeyRepository by saved {
            override suspend fun save(passkey: Passkey): AppResult<Passkey> =
                if (passkey.webauthnCredentialId.single() == 2.toByte()) {
                    AppResult.Error(IllegalStateException("This passkey cannot be saved"))
                } else {
                    saved.save(passkey)
                }
        }
        val useCase = SetupFromBackupUseCase(CapturingFakeAuth(), importer, InMemoryCredentialRepository(), passkeys)

        val result = useCase("MyP@ss123!".toCharArray(), "/fake/path.1key")

        assertEquals(
            AppResult.Success(
                ImportResult(imported = 1, skipped = emptyList(), failed = listOf(unreadable), importedPasskeys = 2),
            ),
            result,
        )
    }

    private fun loginWithPasskeys(vararg webauthnIds: Byte) = Credential(
        id = "login", title = "Example", username = "ann", password = "pw", url = "https://example.com", notes = "",
        otpParams = null, tags = emptyList(), customFields = emptyList(), createdAt = 1L, updatedAt = 1L,
        passkeys = webauthnIds.map { webauthnId ->
            Passkey(
                id = "", credentialId = "login", rpId = "example.com", rpName = "Example",
                userName = "ann", userDisplayName = "Ann", userHandle = byteArrayOf(1),
                webauthnCredentialId = byteArrayOf(webauthnId), privateKeyPkcs8 = byteArrayOf(2), prfSecret = null,
                origin = PasskeyOrigin.Browser("https://example.com"), createdAt = 1L, lastUsedAt = null, backedUpAt = 1L,
            )
        },
    )
}

// ── Fakes ─────────────────────────────────────────────────────────────────────

/** Fake importer that mirrors BackupEncryption.decrypt's contract: zeros the password
 *  parameter in place, then returns [parsed], which is empty unless a test gives one. */
private open class ZeroingFakeImporter(
    private val parsed: ParsedImport = ParsedImport(emptyList(), emptyList()),
) : VaultImporter {
    var parseEncryptedCalls: Int = 0
    var lastReceivedPasswordAfterReturn: CharArray? = null

    override suspend fun isEncrypted(path: String): Boolean = true
    override suspend fun parse(path: String): AppResult<ParsedImport> =
        error("parse is not part of the SetupFromBackup path")

    override suspend fun parseEncrypted(
        path: String,
        password: CharArray,
        secretKey: ByteArray?,
    ): EncryptedParseResult {
        parseEncryptedCalls++
        password.fill(' ')
        lastReceivedPasswordAfterReturn = password.copyOf()
        return EncryptedParseResult.Success(parsed)
    }
}

/** Fake AuthRepository that captures the password handed to setupMasterPassword. */
private class CapturingFakeAuth : AuthRepository {
    var capturedSetupPassword: CharArray? = null

    override suspend fun setupMasterPassword(password: CharArray): AppResult<Unit> {
        // Snapshot before any potential zeroing the real implementation might do.
        capturedSetupPassword = password.copyOf()
        return AppResult.Success(Unit)
    }

    override suspend fun setupMasterPasswordWithSecretKey(
        password: CharArray,
        secretKey: ByteArray,
    ): AppResult<Unit> = unused()

    override suspend fun setupMasterPasswordOptingOutOfSecretKey(
        password: CharArray,
    ): AppResult<Unit> = unused()

    override suspend fun setupWithSecretKeyFromBackup(
        password: CharArray,
        secretKey: ByteArray,
    ): AppResult<Unit> = unused()

    // ── unused in this test - fail loudly if accidentally invoked ──
    override fun isSetupComplete(): Flow<Boolean> = flowOf(false)
    override suspend fun unlockWithPassword(password: CharArray): AppResult<Unit> = unused()
    override suspend fun unlockWithPin(pin: CharArray): AppResult<Unit> = unused()
    override suspend fun unlockWithBiometric(): AppResult<Unit> = unused()
    override suspend fun verifyPin(pin: CharArray): AppResult<Unit> = unused()
    override suspend fun verifyMasterPassword(password: CharArray): AppResult<Unit> = unused()
    override suspend fun setupPin(pin: CharArray): AppResult<Unit> = unused()
    override suspend fun changePassword(oldPassword: CharArray, newPassword: CharArray): AppResult<Unit> = unused()
    override suspend fun lock(): AppResult<Unit> = unused()
    override fun isUnlocked(): Flow<Boolean> = flowOf(false)
    override fun isPinSetup(): Flow<Boolean> = flowOf(false)
    override suspend fun resetPin(): AppResult<Unit> = unused()
    override suspend fun resetVault(): AppResult<Unit> = unused()
    override suspend fun clearAll(): AppResult<Unit> = unused()
    override fun observeActiveKdfPreset(): Flow<KdfPreset> = unused()
    override fun observeActiveKdfCustomParams(): Flow<Pair<Int, Int>?> = unused()
    override suspend fun activeKdfParams(): KdfParams = unused()
    override suspend fun isSecretKeyEnabled(): Boolean = unused()
    override fun observeIsSecretKeyEnabled(): Flow<Boolean> = unused()
    override fun observeSecretKeyOptedOut(): Flow<Boolean> = unused()

    private fun unused(): Nothing = error("not used by SetupFromBackupUseCase")
}

/** Fake CredentialRepository - only [importCredentials] is reachable, and it's a no-op
 *  because the test's parsed import is empty. */
private class NoopFakeCreds : CredentialRepository {
    override suspend fun importCredentials(credentials: List<Credential>): AppResult<Int> =
        AppResult.Success(credentials.size)

    // ── unused ──
    override fun observeCredential(id: String): Flow<Credential?> = flowOf(null)
    override fun observeCredentialIncludingDeleted(id: String): Flow<Credential?> = flowOf(null)
    override suspend fun getCredential(id: String): AppResult<Credential> = unused()
    override suspend fun getForUpdate(id: String): AppResult<EditableCredential> = unused()
    override suspend fun saveIfUnchanged(credential: Credential, revision: EntryRevision): AppResult<ConditionalSaveResult> = unused()
    override suspend fun saveCredential(credential: Credential): AppResult<Unit> = unused()
    override suspend fun deleteCredential(id: String): AppResult<Unit> = unused()
    override suspend fun hardDeleteCredential(id: String): AppResult<Unit> = unused()
    override suspend fun restoreCredential(id: String): AppResult<Unit> = unused()
    override suspend fun purgeFromRecycleBin(id: String): AppResult<Unit> = unused()
    override suspend fun emptyRecycleBin(): AppResult<Int> = unused()
    override suspend fun purgeRecycleBinOlderThan(cutoff: Long): AppResult<Int> = unused()
    override fun observeRecycleBin(): Flow<List<Credential>> = flowOf(emptyList())
    override fun observeRecycleBinCount(): Flow<Int> = flowOf(0)
    override suspend fun getAllCredentials(): AppResult<List<Credential>> = unused()
    override suspend fun getAllInRecycleBin(): AppResult<List<Credential>> = unused()
    override fun observeCount(): Flow<Int> = flowOf(0)
    override fun observeCountForTag(tag: String): Flow<Int> = flowOf(0)
    override fun observeFavoriteCount(): Flow<Int> = flowOf(0)
    override fun observeFavorites(): Flow<List<Credential>> = flowOf(emptyList())
    override fun observeCredentials(query: String, tag: String, sortOrder: CredentialSortOrder): Flow<List<Credential>> = flowOf(emptyList())
    override fun observeFavoritesSorted(sortOrder: CredentialSortOrder): Flow<List<Credential>> = flowOf(emptyList())
    override fun observeRotatingOtp(): Flow<List<Credential>> = flowOf(emptyList())
    override fun observeHotpEntries(): Flow<List<Credential>> = flowOf(emptyList())
    override suspend fun incrementHotpCounter(credentialId: String): AppResult<Long?> = unused()
    override suspend fun toggleFavorite(id: String, isFavorite: Boolean): AppResult<Unit> = unused()
    override suspend fun deleteAllCredentials(): AppResult<Unit> = unused()
    override suspend fun markAccessed(id: String): AppResult<Unit> = unused()

    private fun unused(): Nothing = error("not used by SetupFromBackupUseCase")
}
