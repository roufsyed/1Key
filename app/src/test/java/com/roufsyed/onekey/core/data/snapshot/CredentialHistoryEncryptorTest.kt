package com.roufsyed.onekey.core.data.snapshot

import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.EncryptedData
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultLockedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

class CredentialHistoryEncryptorTest {

    private val crypto = CryptoManager()
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var encryptor: CredentialHistoryEncryptor

    private val other = Credential(
        id = "absorbed",
        title = "Other entry",
        username = "ann@example.com",
        password = "older secret",
        url = "https://example.com",
        notes = "notes are never kept in history",
        otpParams = null,
        tags = emptyList(),
        customFields = emptyList(),
        createdAt = 1_000L,
        updatedAt = 2_000L,
    )

    @Before
    fun setUp() {
        keyHolder = VaultKeyHolder().apply { setKey(SecretKeySpec(ByteArray(32) { (it + 3).toByte() }, "AES")) }
        encryptor = CredentialHistoryEncryptor(crypto, keyHolder)
    }

    private fun fieldKey(): SecretKey = crypto.deriveSubkey(keyHolder.requireKey(), "1key-field-enc-v1")
    private fun titleKey(): SecretKey = crypto.deriveSubkey(keyHolder.requireKey(), "1key-title-enc-v1")

    private fun open(ct: ByteArray?, iv: ByteArray?, key: SecretKey, aad: ByteArray): String =
        crypto.decrypt(EncryptedData(ct!!, iv!!), key, aad).toString(Charsets.UTF_8)

    @Test
    fun the_values_are_filed_under_the_given_entry_and_date() {
        val row = encryptor.encrypt(credentialId = "survivor", values = other, modifiedAt = 7L)

        UUID.fromString(row.id)
        assertEquals("survivor", row.credentialId)
        assertEquals(7L, row.modifiedAt)
        assertEquals(2, row.cipherVersion)
        assertEquals("", row.title)
        assertEquals("Other entry", open(row.titleEncrypted, row.ivTitle, titleKey(), historyTitleAad(row.id)))
        assertEquals("ann@example.com", open(row.usernameEncrypted, row.ivUsername, fieldKey(), historyFieldAad(row.id, "username")))
        assertEquals("older secret", open(row.passwordEncrypted, row.ivPassword, fieldKey(), historyFieldAad(row.id, "password")))
        assertEquals("https://example.com", open(row.urlEncrypted, row.ivUrl, fieldKey(), historyFieldAad(row.id, "url")))
    }

    @Test
    fun a_given_history_id_is_used_and_every_value_is_bound_to_it() {
        val row = encryptor.encrypt(credentialId = "survivor", values = other, modifiedAt = 7L, historyId = "h-1")

        assertEquals("h-1", row.id)
        assertEquals("older secret", open(row.passwordEncrypted, row.ivPassword, fieldKey(), "1k:v1|h:h-1|password".toByteArray()))
        val underAnotherId = runCatching {
            open(row.passwordEncrypted, row.ivPassword, fieldKey(), historyFieldAad("h-2", "password"))
        }
        assertEquals(true, underAnotherId.isFailure)
    }

    @Test
    fun only_an_empty_website_is_stored_as_none() {
        val row = encryptor.encrypt(credentialId = "survivor", values = other.copy(url = ""), modifiedAt = 7L)

        assertNull(row.urlEncrypted)
        assertNull(row.ivUrl)

        // A website of only spaces is kept, as history always did.
        val spaces = encryptor.encrypt(credentialId = "survivor", values = other.copy(url = "  "), modifiedAt = 7L)
        assertNotNull(spaces.urlEncrypted)
        assertNotNull(spaces.ivUrl)
    }

    @Test
    fun a_locked_vault_encrypts_nothing() {
        keyHolder.lock()

        assertThrows(VaultLockedException::class.java) {
            encryptor.encrypt(credentialId = "survivor", values = other, modifiedAt = 7L)
        }
    }
}
