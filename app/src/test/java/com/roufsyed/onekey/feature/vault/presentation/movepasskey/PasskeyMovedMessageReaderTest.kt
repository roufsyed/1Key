package com.roufsyed.onekey.feature.vault.presentation.movepasskey

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialHistoryEntry
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.CredentialHistoryRepository
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.usecase.InMemoryCredentialRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/** What the entry a passkey left reads to say where it went, and when it offers Delete (plan section 7.6). */
class PasskeyMovedMessageReaderTest {

    private val unlocked = MutableStateFlow(true)
    private val source = entry("s", "github.com")
    private val passkeys = FakePasskeyRepository()
    private val history = History(unlocked)
    private val reader = PasskeyMovedMessageReader(
        credentialRepository = InMemoryCredentialRepository(listOf(source, entry("t", "GitHub"))),
        passkeyRepository = passkeys,
        historyRepository = history,
        authRepository = Auth(unlocked),
    )

    @Test fun an_entry_with_nothing_left_offers_delete_and_names_where_the_passkey_went() = runTest {
        assertEquals(
            PasskeyMovedMessage("Passkey moved to \"GitHub\". Nothing else is left in this entry.", offersDelete = true),
            reader.read(source, "t"),
        )
    }

    @Test fun an_old_password_in_the_history_means_no_delete() = runTest {
        history.rows += old("s", password = "hunter2")
        assertEquals(PasskeyMovedMessage("Passkey moved to \"GitHub\"", offersDelete = false), reader.read(source, "t"))
    }

    @Test fun history_without_an_old_password_here_still_offers_delete() = runTest {
        history.rows += old("s", password = "")
        history.rows += old("another entry", password = "hunter2")
        assertTrue(reader.read(source, "t").offersDelete)
    }

    @Test fun a_passkey_still_on_the_entry_means_no_delete() = runTest {
        passkeys.save(passkey("p2", "s"))
        assertFalse(reader.read(source, "t").offersDelete)
    }

    @Test fun history_read_while_locked_tells_nothing_so_no_delete() = runTest {
        history.rows += old("s", password = "hunter2")
        unlocked.value = false
        assertFalse(reader.read(source, "t").offersDelete)
    }

    @Test fun an_entry_that_can_no_longer_be_read_is_not_named() = runTest {
        assertEquals("Passkey moved. Nothing else is left in this entry.", reader.read(source, "gone").text)
    }

    /** Like the real history: nothing while locked. */
    private class History(private val unlocked: Flow<Boolean>) : CredentialHistoryRepository {
        val rows = mutableListOf<CredentialHistoryEntry>()
        override suspend fun snapshotCredential(credential: Credential): AppResult<Unit> = AppResult.Success(Unit)
        override fun observeHistory(credentialId: String): Flow<List<CredentialHistoryEntry>> =
            unlocked.map { open -> if (open) rows.filter { it.credentialId == credentialId } else emptyList() }
        override suspend fun deleteForCredential(credentialId: String): AppResult<Unit> = AppResult.Success(Unit)
        override suspend fun deleteAll(): AppResult<Unit> = AppResult.Success(Unit)
    }

    private class Auth(private val unlocked: Flow<Boolean>) : AuthRepository by unused() {
        override fun isUnlocked(): Flow<Boolean> = unlocked
    }

    private fun old(credentialId: String, password: String) = CredentialHistoryEntry(
        id = "h${history.rows.size}",
        credentialId = credentialId,
        title = "github.com",
        username = "octocat",
        password = password,
        url = "https://github.com",
        modifiedAt = 1L,
    )

    private companion object {
        inline fun <reified T> unused(): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            throw UnsupportedOperationException("unused: ${method.name}")
        } as T

        fun entry(id: String, title: String) = Credential(
            id = id,
            title = title,
            username = "octocat",
            password = "",
            url = "https://github.com",
            notes = "",
            otpParams = null,
            tags = emptyList(),
            customFields = emptyList(),
            createdAt = 1L,
            updatedAt = 1L,
        )

        fun passkey(id: String, credentialId: String) = Passkey(
            id = id,
            credentialId = credentialId,
            rpId = "github.com",
            rpName = "GitHub",
            userName = "octocat",
            userDisplayName = "",
            userHandle = byteArrayOf(1),
            webauthnCredentialId = ByteArray(16) { 7 },
            privateKeyPkcs8 = ByteArray(4),
            prfSecret = null,
            origin = PasskeyOrigin.Browser("https://github.com"),
            createdAt = 0L,
            lastUsedAt = null,
            backedUpAt = null,
        )
    }
}
