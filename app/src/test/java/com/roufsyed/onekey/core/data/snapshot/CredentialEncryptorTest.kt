package com.roufsyed.onekey.core.data.snapshot

import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.EncryptedData
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultLockedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.util.UUID
import javax.crypto.spec.SecretKeySpec

class CredentialEncryptorTest {

    private val crypto = CryptoManager()
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var encryptor: CredentialEncryptor
    private lateinit var decryptor: CredentialDecryptor

    private val entry = Credential(
        id = "c1",
        title = "Example",
        username = "ann@example.com",
        password = "secret",
        url = "https://example.com",
        notes = "a note",
        otpParams = OtpParams(OtpType.HOTP, "JBSWY3DPEHPK3PXP", counter = 3L),
        tags = listOf("work"),
        customFields = listOf(CustomField("PIN", "1234", isSensitive = true)),
        createdAt = 1_000L,
        updatedAt = 2_000L,
        accessedAt = 1_500L,
    )

    @Before
    fun setUp() {
        keyHolder = VaultKeyHolder().apply { setKey(SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")) }
        encryptor = CredentialEncryptor(crypto, keyHolder)
        decryptor = CredentialDecryptor(crypto, keyHolder)
    }

    @Test
    fun the_row_is_dated_with_the_time_passed_in() {
        val row = encryptor.encrypt(entry, now = 42L)

        assertEquals(42L, row.updatedAt)
        assertEquals(1_000L, row.createdAt)
        assertEquals(1_500L, row.accessedAt)
        assertEquals(entry.copy(updatedAt = 42L), decryptor.decrypt(row))
    }

    @Test
    fun a_new_entry_takes_the_time_passed_in_for_every_missing_date() {
        val row = encryptor.encrypt(entry.copy(createdAt = 0L, accessedAt = null), now = 42L)

        assertEquals(42L, row.updatedAt)
        assertEquals(42L, row.createdAt)
        assertEquals(42L, row.accessedAt)
    }

    @Test
    fun a_blank_id_gets_a_new_one_that_every_value_is_bound_to() {
        val row = encryptor.encrypt(entry.copy(id = ""), now = 42L)

        UUID.fromString(row.id)
        assertEquals(entry.copy(id = row.id, updatedAt = 42L), decryptor.decrypt(row))
        assertNull(decryptor.decryptOrNull(row.copy(id = "c1")))
    }

    @Test
    fun the_password_is_bound_to_the_entry_and_its_field() {
        val row = encryptor.encrypt(entry, now = 42L)
        val fieldKey = crypto.deriveSubkey(keyHolder.requireKey(), "1key-field-enc-v1")

        val password = crypto.decrypt(EncryptedData(row.passwordEncrypted, row.ivPassword), fieldKey, fieldAad("c1", "password"))

        assertEquals("secret", password.toString(Charsets.UTF_8))
    }

    @Test
    fun a_locked_vault_encrypts_nothing() {
        keyHolder.lock()

        assertThrows(VaultLockedException::class.java) { encryptor.encrypt(entry, now = 42L) }
    }

    @Test
    fun notes_with_a_nul_are_refused() {
        assertThrows(IllegalArgumentException::class.java) {
            encryptor.encrypt(entry.copy(notes = "before\u0000after"), now = 42L)
        }
    }
}
