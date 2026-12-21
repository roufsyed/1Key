package com.roufsyed.onekey.core.data.repository

import android.app.Application
import androidx.room.Room
import com.roufsyed.onekey.core.data.local.database.OneKeyDatabase
import com.roufsyed.onekey.core.data.local.entity.CredentialEntity
import com.roufsyed.onekey.core.data.snapshot.CredentialDecryptor
import com.roufsyed.onekey.core.data.snapshot.CredentialEncryptor
import com.roufsyed.onekey.core.data.snapshot.CredentialHistoryEncryptor
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.CardTheme
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.OtpAlgorithm
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.notes.notesNormalize
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.EncryptedData
import com.roufsyed.onekey.core.security.VaultKeyHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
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
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * How an entry and its history are written to disk: every stored column, and
 * the decrypted values read back through the normal read paths. The same
 * expectations hold before and after the encryption code moved into the
 * shared encryptors, so rows written by either version decrypt identically.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EncryptedWritePathTest {

    private val keyBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val crypto = CryptoManager()
    private lateinit var db: OneKeyDatabase
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var decryptor: CredentialDecryptor
    private lateinit var credentials: CredentialRepositoryImpl
    private lateinit var history: CredentialHistoryRepositoryImpl

    private val full = Credential(
        id = "full",
        title = "Example mail",
        username = "ann@example.com",
        password = "pässwörd ends with a space ",
        url = "https://mail.example.com/login",
        notes = "line one\r\nline two",
        otpParams = OtpParams(OtpType.TOTP, "JBSWY3DPEHPK3PXP", OtpAlgorithm.SHA256, digits = 8, period = 60L),
        tags = listOf("work", "mail"),
        customFields = listOf(
            CustomField("PIN", "1234", isSensitive = true),
            CustomField("", "a value without a label", isSensitive = false),
        ),
        isFavorite = true,
        createdAt = 1_000L,
        updatedAt = 2_000L,
        type = CredentialType.SERVER,
        accessedAt = 1_500L,
        importedAt = 900L,
        cardTheme = CardTheme.MIDNIGHT,
    )

    private val counterBased = full.copy(
        id = "hotp",
        otpParams = OtpParams(OtpType.HOTP, "GEZDGNBVGY3TQOJQ", counter = 7L),
        tags = emptyList(),
        customFields = emptyList(),
    )

    private val steam = full.copy(id = "steam", otpParams = OtpParams(OtpType.STEAM, "JBSWY3DPEHPK3PXP"))

    private val inTheBin = full.copy(id = "binned", deletedAt = 3_000L)

    private val bare = Credential(
        id = "bare",
        title = "",
        username = "",
        password = "",
        url = "",
        notes = "",
        otpParams = null,
        tags = emptyList(),
        customFields = emptyList(),
        createdAt = 0L,
        updatedAt = 0L,
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OneKeyDatabase::class.java).build()
        keyHolder = VaultKeyHolder().apply { setKey(SecretKeySpec(keyBytes.copyOf(), "AES")) }
        decryptor = CredentialDecryptor(crypto, keyHolder)
        credentials = CredentialRepositoryImpl(
            dao = db.credentialDao(),
            keyHolder = keyHolder,
            decryptor = decryptor,
            encryptor = CredentialEncryptor(crypto, keyHolder),
            appScope = appScope,
        )
        history = CredentialHistoryRepositoryImpl(
            dao = db.credentialHistoryDao(),
            crypto = crypto,
            keyHolder = keyHolder,
            encryptor = CredentialHistoryEncryptor(crypto, keyHolder),
        )
    }

    @After
    fun tearDown() {
        // CredentialRepositoryImpl's count flows query the database in coroutines of this
        // scope: wait until those have ended, so that none of them uses the closed database.
        runBlocking { appScope.coroutineContext.job.cancelAndJoin() }
        db.close()
    }

    private suspend fun raw(id: String): CredentialEntity = db.credentialDao().getByIdIncludingDeleted(id)!!

    /** Saves [input] and checks every stored column and the decrypted result. Returns the stored row. */
    private suspend fun saveAndCheck(input: Credential): CredentialEntity {
        val before = System.currentTimeMillis()
        assertTrue(credentials.saveCredential(input) is AppResult.Success)
        val after = System.currentTimeMillis()
        val row = if (input.id.isBlank()) db.credentialDao().getAll().single() else raw(input.id)

        if (input.id.isBlank()) UUID.fromString(row.id) else assertEquals(input.id, row.id)
        assertEquals(2, row.cipherVersion)
        assertEquals("", row.title)
        assertNotNull(row.titleEncrypted)
        assertNotNull(row.ivTitle)
        assertEquals("", row.url)
        assertNotNull(row.urlEncrypted)
        assertNotNull(row.ivUrl)
        assertTrue(row.updatedAt in before..after)
        assertEquals(if (input.createdAt == 0L) row.updatedAt else input.createdAt, row.createdAt)
        assertEquals(input.accessedAt ?: row.updatedAt, row.accessedAt)
        assertEquals(input.importedAt, row.importedAt)
        assertEquals(input.isFavorite, row.isFavorite)
        assertEquals(input.type.name, row.type)
        assertEquals(input.cardTheme.name, row.cardTheme)
        assertEquals(input.deletedAt, row.deletedAt)
        assertEquals(input.tags, row.tags)

        val otp = input.otpParams
        assertEquals(otp != null, row.totpSecretEncrypted != null)
        assertEquals(otp != null, row.ivTotp != null)
        assertEquals((otp?.type ?: OtpType.TOTP).name, row.otpType)
        assertEquals((otp?.algorithm ?: OtpAlgorithm.SHA1).name, row.totpAlgorithm)
        assertEquals(otp?.digits ?: OtpParams.DEFAULT_DIGITS, row.totpDigits)
        assertEquals(otp?.period ?: OtpParams.DEFAULT_PERIOD_SECONDS, row.totpPeriod)
        assertEquals(if (otp?.type == OtpType.HOTP) otp.counter else null, row.hotpCounter)

        assertEquals(input.customFields.map { it.isSensitive }, row.customFields.map { it.isSensitive })
        row.customFields.forEach { field ->
            assertEquals("", field.key)
            assertNotNull(field.keyEncrypted)
            assertNotNull(field.keyIv)
        }

        val expected = input.copy(
            id = row.id,
            notes = notesNormalize(input.notes),
            createdAt = row.createdAt,
            updatedAt = row.updatedAt,
            accessedAt = row.accessedAt,
        )
        assertEquals(expected, decryptor.decrypt(row))
        return row
    }

    @Test
    fun an_entry_with_every_field_is_stored_and_read_back() = runTest {
        saveAndCheck(full)
    }

    @Test
    fun a_counter_based_2fa_keeps_its_counter() = runTest {
        assertEquals(7L, saveAndCheck(counterBased).hotpCounter)
    }

    @Test
    fun a_steam_2fa_is_stored_as_steam() = runTest {
        assertEquals("STEAM", saveAndCheck(steam).otpType)
    }

    @Test
    fun an_entry_in_the_bin_stays_in_the_bin() = runTest {
        assertEquals(3_000L, saveAndCheck(inTheBin).deletedAt)
    }

    @Test
    fun an_empty_new_entry_gets_an_id_and_todays_dates() = runTest {
        saveAndCheck(bare.copy(id = ""))
    }

    @Test
    fun an_empty_entry_with_an_id_keeps_it() = runTest {
        saveAndCheck(bare)
    }

    @Test
    fun every_value_is_bound_to_its_entry_and_its_place() = runTest {
        val row = saveAndCheck(full)

        assertNull("the same ciphertext under another id", decryptor.decryptOrNull(row.copy(id = "other")))
        assertNull(
            "the password moved into the username's place",
            decryptor.decryptOrNull(row.copy(usernameEncrypted = row.passwordEncrypted, ivUsername = row.ivPassword)),
        )
        assertNull(
            "custom fields swapped",
            decryptor.decryptOrNull(row.copy(customFields = row.customFields.reversed())),
        )
    }

    /**
     * The on-disk format spelled out with literal key labels and bindings, not
     * the shared helpers, so a change that moved both the write and the read
     * side to a new format would still fail here: rows already on users'
     * devices must keep decrypting.
     */
    @Test
    fun stored_values_use_the_documented_keys_and_bindings() = runTest {
        val row = saveAndCheck(full)
        history.snapshotCredential(full)
        val h = db.credentialHistoryDao().observeHistory("full").first().single()
        val vaultKey = keyHolder.requireKey()
        val fieldKey = crypto.deriveSubkey(vaultKey, "1key-field-enc-v1")
        val titleKey = crypto.deriveSubkey(vaultKey, "1key-title-enc-v1")
        fun open(ct: ByteArray?, iv: ByteArray?, key: SecretKey, aad: String): String =
            crypto.decrypt(EncryptedData(ct!!, iv!!), key, aad.toByteArray(Charsets.UTF_8)).toString(Charsets.UTF_8)

        assertEquals(full.title, open(row.titleEncrypted, row.ivTitle, titleKey, "1k:v2|full|title"))
        assertEquals(full.username, open(row.usernameEncrypted, row.ivUsername, fieldKey, "1k:v1|full|username"))
        assertEquals(full.password, open(row.passwordEncrypted, row.ivPassword, fieldKey, "1k:v1|full|password"))
        assertEquals(full.url, open(row.urlEncrypted, row.ivUrl, fieldKey, "1k:v1|full|url"))
        assertEquals(notesNormalize(full.notes), open(row.notesEncrypted, row.ivNotes, fieldKey, "1k:v1|full|notes"))
        assertEquals(full.otpParams!!.secret, open(row.totpSecretEncrypted, row.ivTotp, fieldKey, "1k:v1|full|totp"))
        val pin = row.customFields[0]
        assertEquals("PIN", open(pin.keyEncrypted, pin.keyIv, fieldKey, "1k:v1|full|cf|0|k"))
        assertEquals("1234", open(pin.valueEncrypted, pin.iv, fieldKey, "1k:v1|full|cf|0|v"))

        assertEquals(full.title, open(h.titleEncrypted, h.ivTitle, titleKey, "1k:v2|h:${h.id}|title"))
        assertEquals(full.username, open(h.usernameEncrypted, h.ivUsername, fieldKey, "1k:v1|h:${h.id}|username"))
        assertEquals(full.password, open(h.passwordEncrypted, h.ivPassword, fieldKey, "1k:v1|h:${h.id}|password"))
        assertEquals(full.url, open(h.urlEncrypted, h.ivUrl, fieldKey, "1k:v1|h:${h.id}|url"))
    }

    @Test
    fun a_history_row_holds_the_tracked_fields_dated_by_the_entry() = runTest {
        assertTrue(history.snapshotCredential(full.copy(updatedAt = 5_000L)) is AppResult.Success)

        val stored = db.credentialHistoryDao().observeHistory("full").first().single()
        assertEquals("full", stored.credentialId)
        assertEquals(5_000L, stored.modifiedAt)
        assertEquals(2, stored.cipherVersion)
        assertEquals("", stored.title)
        assertNotNull(stored.titleEncrypted)
        assertNotNull(stored.urlEncrypted)

        val entry = history.observeHistory("full").first().single()
        assertEquals(stored.id, entry.id)
        assertEquals("full", entry.credentialId)
        assertEquals(full.title, entry.title)
        assertEquals(full.username, entry.username)
        assertEquals(full.password, entry.password)
        assertEquals(full.url, entry.url)
        assertEquals(5_000L, entry.modifiedAt)
    }

    @Test
    fun a_history_row_of_a_never_saved_entry_is_dated_now_and_stores_no_empty_website() = runTest {
        val before = System.currentTimeMillis()
        assertTrue(history.snapshotCredential(bare) is AppResult.Success)
        val after = System.currentTimeMillis()

        val stored = db.credentialHistoryDao().observeHistory("bare").first().single()
        assertTrue(stored.modifiedAt in before..after)
        assertNull(stored.urlEncrypted)
        assertNull(stored.ivUrl)
        val entry = history.observeHistory("bare").first().single()
        assertEquals("", entry.url)
        assertEquals("", entry.title)
    }

    @Test
    fun a_history_row_is_bound_to_its_own_id() = runTest {
        history.snapshotCredential(full)
        val stored = db.credentialHistoryDao().observeHistory("full").first().single()
        db.credentialHistoryDao().insert(stored.copy(id = "copied"))

        val readable = history.observeHistory("full").first()

        assertEquals(listOf(stored.id), readable.map { it.id })
    }

    @Test
    fun history_keeps_the_newest_twenty_rows() = runTest {
        (1..21).forEach { n -> history.snapshotCredential(full.copy(updatedAt = n * 1_000L)) }

        val dates = history.observeHistory("full").first().map { it.modifiedAt }

        assertEquals((21 downTo 2).map { it * 1_000L }, dates)
    }
}
