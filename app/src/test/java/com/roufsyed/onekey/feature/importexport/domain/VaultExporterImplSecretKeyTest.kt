package com.roufsyed.onekey.feature.importexport.domain

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.usecase.ExportFormat
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.testing.TestCrypto
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.AEADBadTagException
import javax.crypto.SecretKey

/**
 * What an encrypted export writes, by whether Secret Key is on and whether the
 * in-memory [SecretKeyHolder] holds it (edge case 56 of the password-locked key
 * plan):
 *  - Secret Key on and none held: refused with [AuthFailure.SecretKeyNotLoaded],
 *    and nothing is written. Never a backup that the password alone protects.
 *  - Secret Key on and held: a V5 backup with FLAGS bit 0 set, which opens only
 *    with that Secret Key.
 *  - Secret Key off: a V5 backup with FLAGS 0x00, which the password alone
 *    opens, whether or not the holder holds a Secret Key.
 *  - A failure while encrypting with the Secret Key keeps its own error: only
 *    an empty holder gets the refusal text.
 *
 * The exporter reads the holder once, with [SecretKeyHolder.withBytesOrNull],
 * so there is no separate check that a clear() could fall after. No test here
 * can observe that single read: nothing can be put between two reads of the
 * holder, a final class whose read is a final AtomicReference.get(). These
 * tests cover the empty holder instead, and SourceGuardTest checks that the
 * exporter makes no other read of the holder.
 *
 * [TestCrypto] stands in for Argon2id, whose native library the host JVM lacks.
 * Its keys depend on the password, the salt and the Secret Key, which is all
 * these checks need.
 */
class VaultExporterImplSecretKeyTest {

    @get:Rule val tmp = TemporaryFolder()

    private val crypto = TestCrypto()
    private val holder = SecretKeyHolder()
    private val exporter = VaultExporterImpl(crypto, holder)

    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 5 + 1).toByte() }
    private val credentials = listOf(
        Credential(
            id = "cred-1", title = "GitHub", username = "rouf", password = "pw", url = "https://github.com",
            notes = "", otpParams = null, tags = listOf("Login"), customFields = emptyList(),
            createdAt = 1L, updatedAt = 2L,
        ),
    )

    @Test fun secret_key_on_and_none_held_refuses_with_the_text_and_writes_nothing() = runBlocking {
        // An empty file, as the view model creates before it runs the export.
        val out = tmp.newFile("export_enc.1key")

        val result = export(out, secretKeyEnabled = true)

        assertRefused(result, out)
    }

    @Test fun secret_key_on_and_the_holder_emptied_after_it_was_loaded_refuses_the_same_way() = runBlocking {
        // The export's password check loads the Secret Key. A lock while the file picker
        // is open (a screen-off, for one) empties the holder, and a PIN or biometric
        // unlock whose Secret Key read fails leaves it empty (edge case 56).
        holder.setBytes(secretKey)
        holder.clear()
        val out = tmp.newFile("export_enc.1key")

        val result = export(out, secretKeyEnabled = true)

        assertRefused(result, out)
    }

    @Test fun secret_key_on_and_held_writes_a_v5_backup_that_needs_the_secret_key() = runBlocking {
        holder.setBytes(secretKey)
        val out = tmp.newFile("export_enc.1key")

        val result = export(out, secretKeyEnabled = true)

        assertTrue("Expected Success, got $result", result is AppResult.Success)
        val bytes = out.readBytes()
        assertEquals("VERSION", VERSION_V5, bytes[VERSION_OFFSET])
        assertEquals("FLAGS bit 0 must say that the Secret Key is needed", FLAGS_SECRET_KEY, bytes[FLAGS_OFFSET])
        assertThrows(
            "Without the Secret Key the backup must not open",
            BackupEncryption.SecretKeyRequiredException::class.java,
        ) {
            BackupEncryption.decrypt(bytes, PASSWORD.toCharArray(), secretKey = null, crypto = crypto)
        }
        val otherKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 5 + 2).toByte() }
        assertThrows(
            "With another Secret Key the backup must not open",
            AEADBadTagException::class.java,
        ) {
            BackupEncryption.decrypt(bytes, PASSWORD.toCharArray(), secretKey = otherKey, crypto = crypto)
        }
        val opened = BackupEncryption.decrypt(bytes, PASSWORD.toCharArray(), secretKey = secretKey, crypto = crypto)
        assertArrayEquals(exporter.serializeForSync(credentials, ExportFormat.JSON), opened.plaintext)
    }

    @Test fun secret_key_on_and_held_with_a_failing_encryption_reports_that_failure() = runBlocking {
        // The refusal is only for an empty holder. Any other failure keeps its own error, as
        // before: here an IllegalStateException from the key derivation, the type that
        // withBytes throws for an empty holder and that BackupEncryption's check() on the
        // IV length throws.
        val failure = IllegalStateException("simulated failure")
        val failingCrypto = object : CryptoManager() {
            override fun deriveKeyFromPasswordWithSecretKeyArgon2id(
                password: CharArray,
                secretKey: ByteArray,
                salt: ByteArray,
                params: KdfParams,
            ): SecretKey = throw failure
        }
        holder.setBytes(secretKey)
        val out = tmp.newFile("export_enc.1key")

        val result = export(out, secretKeyEnabled = true, exporter = VaultExporterImpl(failingCrypto, holder))

        assertTrue("Expected an Error, got $result", result is AppResult.Error)
        assertSame("The failure must reach the caller as it was thrown", failure, (result as AppResult.Error).exception)
        assertEquals("simulated failure", result.message)
        assertEquals("Nothing may be written to the export file", 0L, out.length())
    }

    @Test fun secret_key_off_and_none_held_writes_a_password_only_v5_backup() = runBlocking {
        assertPasswordOnlyBackup()
    }

    @Test fun secret_key_off_and_held_still_writes_a_password_only_v5_backup() = runBlocking {
        holder.setBytes(secretKey)

        assertPasswordOnlyBackup()
    }

    private suspend fun export(
        out: File,
        secretKeyEnabled: Boolean,
        exporter: VaultExporterImpl = this.exporter,
    ): AppResult<Unit> =
        exporter.exportEncrypted(
            credentials = credentials,
            password = PASSWORD.toCharArray(),
            format = ExportFormat.JSON,
            path = out.path,
            context = EncryptedExportContext(
                kdfParams = KdfPreset.STANDARD.toKdfParams(),
                secretKeyEnabled = secretKeyEnabled,
            ),
            createdAtMs = 1_700_000_000_000L,
            vaultVersion = 7,
        )

    private fun assertRefused(result: AppResult<Unit>, out: File) {
        assertTrue("Expected an Error, got $result", result is AppResult.Error)
        val error = result as AppResult.Error
        assertTrue(
            "Expected SecretKeyNotLoaded, got ${error.exception.javaClass.name}",
            error.exception is AuthFailure.SecretKeyNotLoaded,
        )
        assertEquals(REFUSAL_TEXT, error.message)
        assertEquals("Nothing may be written to the export file", 0L, out.length())
    }

    private suspend fun assertPasswordOnlyBackup() {
        val out = tmp.newFile("export_enc.1key")

        val result = export(out, secretKeyEnabled = false)

        assertTrue("Expected Success, got $result", result is AppResult.Success)
        val bytes = out.readBytes()
        assertEquals("VERSION", VERSION_V5, bytes[VERSION_OFFSET])
        assertEquals("FLAGS must be 0x00 with Secret Key off", FLAGS_NONE, bytes[FLAGS_OFFSET])
        val opened = BackupEncryption.decrypt(bytes, PASSWORD.toCharArray(), secretKey = null, crypto = crypto)
        assertArrayEquals(exporter.serializeForSync(credentials, ExportFormat.JSON), opened.plaintext)
    }

    private companion object {
        const val PASSWORD = "CorrectHorseBatteryStaple1!"

        /** The owner's approved text, verbatim (plan section 10, owner decisions 2026-12-17). */
        const val REFUSAL_TEXT =
            "1Key couldn't load your Secret Key. Unlock with your master password, then try again."

        // From the envelope layout in BackupEncryption's KDoc: MAGIC is 8 bytes, then
        // VERSION, FORMAT and, from V5 on, FLAGS.
        const val VERSION_OFFSET = 8
        const val FLAGS_OFFSET = 10
        const val VERSION_V5: Byte = 0x05
        const val FLAGS_NONE: Byte = 0x00
        const val FLAGS_SECRET_KEY: Byte = 0x01
    }
}
