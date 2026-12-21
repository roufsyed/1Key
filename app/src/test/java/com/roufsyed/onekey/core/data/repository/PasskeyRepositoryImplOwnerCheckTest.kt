package com.roufsyed.onekey.core.data.repository

import android.app.Application
import androidx.room.Room
import com.roufsyed.onekey.core.data.local.database.OneKeyDatabase
import com.roufsyed.onekey.core.data.snapshot.CredentialDecryptor
import com.roufsyed.onekey.core.data.snapshot.CredentialEncryptor
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.Passkey
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultLockedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.SecureRandom
import javax.crypto.spec.SecretKeySpec

/**
 * [PasskeyRepositoryImpl.saveIfOwnerActive] and [PasskeyRepositoryImpl.ownerOf]
 * against a real in-memory Room database, where the owner check reads the
 * real credentials table inside the same transaction as the insert.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PasskeyRepositoryImplOwnerCheckTest {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var db: OneKeyDatabase
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var credentials: CredentialRepositoryImpl
    private lateinit var passkeys: PasskeyRepositoryImpl

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OneKeyDatabase::class.java).build()
        val crypto = CryptoManager()
        val keyBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        keyHolder = VaultKeyHolder().apply { setKey(SecretKeySpec(keyBytes, "AES")) }
        credentials = CredentialRepositoryImpl(
            dao = db.credentialDao(),
            keyHolder = keyHolder,
            decryptor = CredentialDecryptor(crypto, keyHolder),
            encryptor = CredentialEncryptor(crypto, keyHolder),
            appScope = appScope,
        )
        passkeys = PasskeyRepositoryImpl(db.passkeyDao(), crypto, keyHolder)
    }

    @After
    fun tearDown() {
        // CredentialRepositoryImpl's count flows query the database in coroutines of this
        // scope: wait until those have ended, so that none of them uses the closed database.
        runBlocking { appScope.coroutineContext.job.cancelAndJoin() }
        db.close()
    }

    private suspend fun seedEntry(id: String = "c1") {
        val entry = Credential(
            id = id,
            title = "Example",
            username = "ann@example.com",
            password = "",
            url = "https://example.com",
            notes = "",
            otpParams = null,
            tags = emptyList(),
            customFields = emptyList(),
            createdAt = 1_000L,
            updatedAt = 1_000L,
        )
        assertTrue(credentials.saveCredential(entry) is AppResult.Success)
    }

    private fun passkey(credentialId: String = "c1") = Passkey(
        id = "",
        credentialId = credentialId,
        rpId = "example.com",
        rpName = "Example",
        userName = "ann@example.com",
        userDisplayName = "Ann",
        userHandle = ByteArray(16) { 7 },
        webauthnCredentialId = ByteArray(32) { 9 },
        privateKeyPkcs8 = ByteArray(16) { 3 },
        prfSecret = null,
        origin = PasskeyOrigin.Browser("https://example.com"),
        createdAt = 1_000L,
        lastUsedAt = null,
        backedUpAt = null,
    )

    @Test
    fun saves_into_an_active_entry() = runTest {
        seedEntry()

        val saved = (passkeys.saveIfOwnerActive(passkey()) as AppResult.Success).data

        assertNotNull(saved)
        assertEquals("c1", (passkeys.ownerOf(saved!!.id) as AppResult.Success).data)
        assertEquals(1, db.passkeyDao().getAll().size)
    }

    @Test
    fun writes_nothing_when_the_entry_is_in_the_recycle_bin() = runTest {
        seedEntry()
        credentials.deleteCredential("c1")

        assertEquals(AppResult.Success(null), passkeys.saveIfOwnerActive(passkey()))

        assertTrue(db.passkeyDao().getAll().isEmpty())
    }

    @Test
    fun writes_nothing_when_the_entry_is_gone() = runTest {
        assertEquals(AppResult.Success(null), passkeys.saveIfOwnerActive(passkey("missing")))

        assertTrue(db.passkeyDao().getAll().isEmpty())
    }

    @Test
    fun a_locked_vault_writes_nothing() = runTest {
        seedEntry()
        keyHolder.lock()

        val result = passkeys.saveIfOwnerActive(passkey())

        assertTrue((result as AppResult.Error).exception is VaultLockedException)
        assertTrue(db.passkeyDao().getAll().isEmpty())
    }

    @Test
    fun owner_lookup_follows_a_move_and_works_while_locked() = runTest {
        seedEntry("c1")
        seedEntry("c2")
        val saved = (passkeys.saveIfOwnerActive(passkey()) as AppResult.Success).data!!
        passkeys.reassignCredential("c1", "c2")
        keyHolder.lock()

        assertEquals(AppResult.Success("c2"), passkeys.ownerOf(saved.id))

        passkeys.deleteById(saved.id)
        assertEquals(AppResult.Success(null), passkeys.ownerOf(saved.id))
    }
}
