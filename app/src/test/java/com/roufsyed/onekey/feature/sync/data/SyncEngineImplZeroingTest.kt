package com.roufsyed.onekey.feature.sync.data

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.os.BundleCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.FakePasskeyRepository
import com.roufsyed.onekey.core.domain.repository.SyncGate
import com.roufsyed.onekey.core.domain.usecase.ExportFormat
import com.roufsyed.onekey.core.domain.usecase.InMemoryCredentialRepository
import com.roufsyed.onekey.core.security.BackupKeyMaterial
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.importexport.domain.BackupEncryption
import com.roufsyed.onekey.feature.importexport.domain.VaultExporter
import com.roufsyed.onekey.feature.sync.domain.SyncCompletionNotifier
import com.roufsyed.onekey.feature.sync.domain.SyncFailureReason
import com.roufsyed.onekey.feature.sync.domain.SyncState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ContentProviderController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.util.concurrent.RejectedExecutionException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.CoroutineContext

/**
 * A master-password unlock hands the sync engine a copy of the password and, while Secret
 * Key is on, a copy of the Secret Key. Once maybeTriggerSync has returned, the engine must
 * zero both on every path, and never while its coroutine can still read them. When
 * maybeTriggerSync throws instead, it must leave both to the caller, which zeroes them.
 * The sync derives its backup key from these copies, with a new salt, and once the key
 * derivation has returned, the engine must zero that key and that salt too, on every path
 * the sync can end by. Each test takes one path and checks at the end both copies, how
 * many times the key derivation returned, and that each key and salt it returned is
 * zeroed. Where the engine logs what was thrown, the test also checks that the log holds
 * its class name and nothing else of it, because a message can name the folder the user
 * picked.
 *
 * The engine must not zero that key or that salt before it has encrypted the backup with
 * the key and put the salt in it: no restore could open that backup. Zeros at the end
 * cannot show zeros that came too early, so the tests of a sync that writes a V5 backup,
 * with the Secret Key, and a V4 backup, without it, also open that backup with the
 * restore's own code.
 *
 * Runs the real [SyncEngineImpl] on a test dispatcher, so a test decides when its
 * coroutine runs, and a vault lock can land before the coroutine body starts, while the
 * key derivation reads the copies, or while the backup is written. Argon2id needs a native
 * library the host JVM lacks, so a double stands in for the key derivations of the sync
 * and of the restore; the sync folder is a document tree kept in memory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SyncEngineImplZeroingTest {

    private val scheduler = TestCoroutineScheduler()
    private val uncaught = mutableListOf<Throwable>()
    private val appScope = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, e -> uncaught += e })
    private val settings = SyncSettings()
    private val crypto = RecordingCrypto()
    private val notifier = HeldNotifier()
    private val keyHolder = VaultKeyHolder()
    private lateinit var tree: DocumentTree
    private lateinit var engine: SyncEngineImpl

    /** The cause of each exception whose message holds [FOLDER_NAME]. Its own holds [DRIVE_NAME]. */
    private val driveError = IOException("$DRIVE_NAME does not answer")

    @Before fun setUp() {
        tree = ContentProviderController.of(DocumentTree()).create(TREE_AUTHORITY).get()
        engine = newEngine(StandardTestDispatcher(scheduler))
    }

    @After fun tearDown() {
        appScope.cancel()
    }

    @Test fun sync_turned_off_zeroes_both_copies() {
        settings.gate = { SyncGate(enabled = false, locationUri = null) }
        val (password, secretKey) = copies()

        engine.maybeTriggerSync(password, secretKey)
        scheduler.advanceUntilIdle()

        assertEquals(1, settings.gateReads)
        assertZeroed(password, secretKey)
        assertDerivedKeysZeroed(returned = 0)
        assertTrue("No key was derived", crypto.passwords.isEmpty())
        assertEquals(SyncState.Idle, engine.state.value)
    }

    @Test fun a_second_sync_while_one_is_running_zeroes_both_of_its_copies() {
        settings.gate = { SyncGate(enabled = true, locationUri = tree.treeUri.toString()) }
        settings.notifyOnCompletion = true
        notifier.release = CompletableDeferred()
        val (firstPassword, firstSecretKey) = copies()
        engine.maybeTriggerSync(firstPassword, firstSecretKey)
        scheduler.advanceUntilIdle()
        // The first sync now waits for its completion notice, still holding the sync lock.
        assertEquals(SyncState.Synced, engine.state.value)

        val (password, secretKey) = copies()
        engine.maybeTriggerSync(password, secretKey)
        scheduler.advanceUntilIdle()

        assertEquals("The second sync found the lock taken", 1, droppedAttempts())
        assertZeroed(password, secretKey)
        assertEquals("Only the first sync derived a key", 1, crypto.passwords.size)

        // The dropped sync left the first sync's lock alone, so a third one is dropped too.
        val (thirdPassword, thirdSecretKey) = copies()
        engine.maybeTriggerSync(thirdPassword, thirdSecretKey)
        scheduler.advanceUntilIdle()
        assertEquals("The third sync found the lock taken too", 2, droppedAttempts())
        assertZeroed(thirdPassword, thirdSecretKey)
        assertEquals("Still only the first sync derived a key", 1, crypto.passwords.size)

        notifier.release.complete(Unit)
        scheduler.advanceUntilIdle()
        assertZeroed(firstPassword, firstSecretKey)
        assertDerivedKeysZeroed(returned = 1)
        assertTheNextSyncRuns()
    }

    @Test fun a_gate_read_that_fails_zeroes_both_copies() {
        settings.gate = { throw IOException("The preferences cannot be read") }
        val (password, secretKey) = copies()

        engine.maybeTriggerSync(password, secretKey)
        scheduler.advanceUntilIdle()

        assertZeroed(password, secretKey)
        assertDerivedKeysZeroed(returned = 0)
        assertTrue("No key was derived", crypto.passwords.isEmpty())
        assertEquals(SyncState.Idle, engine.state.value)
        // As before this change, the failure still ends the coroutine and reaches the
        // scope's exception handling.
        assertTrue(uncaught.single() is IOException)
    }

    @Test fun a_lock_before_the_coroutine_body_starts_zeroes_both_copies() {
        settings.gate = { SyncGate(enabled = true, locationUri = tree.treeUri.toString()) }
        val (password, secretKey) = copies()

        engine.maybeTriggerSync(password, secretKey)
        // The coroutine waits in the test dispatcher's queue: its body has not started.
        keyHolder.lock()
        scheduler.advanceUntilIdle()

        assertEquals("The coroutine body never ran", 0, settings.gateReads)
        assertZeroed(password, secretKey)
        assertDerivedKeysZeroed(returned = 0)
        assertEquals(SyncState.Idle, engine.state.value)
        assertTrue(uncaught.isEmpty())
    }

    @Test fun a_lock_during_the_gate_read_zeroes_both_copies() {
        val gate = CompletableDeferred<SyncGate>()
        settings.gate = { gate.await() }
        val (password, secretKey) = copies()

        engine.maybeTriggerSync(password, secretKey)
        scheduler.advanceUntilIdle()
        assertEquals(1, settings.gateReads)
        assertArrayEquals("The coroutine can still read its copies", PASSWORD, password)
        assertArrayEquals(SECRET_KEY, secretKey)

        keyHolder.lock()
        scheduler.advanceUntilIdle()

        assertZeroed(password, secretKey)
        assertDerivedKeysZeroed(returned = 0)
        assertTrue("No key was derived", crypto.passwords.isEmpty())
        assertEquals(SyncState.Idle, engine.state.value)
        assertTrue(uncaught.isEmpty())
    }

    @Test fun a_lock_during_the_key_derivation_lets_it_read_both_copies_and_then_zeroes_them() {
        settings.gate = { SyncGate(enabled = true, locationUri = tree.treeUri.toString()) }
        // The vault locks once the key derivation has started, before it has read the
        // copies. The lock cancels the sync, which stops at its next check for
        // cancellation, before it writes.
        crypto.duringDerivation = { keyHolder.lock() }
        val (password, secretKey) = copies()

        engine.maybeTriggerSync(password, secretKey)
        scheduler.advanceUntilIdle()

        assertArrayEquals("The derivation read the whole password", PASSWORD, crypto.passwords.single())
        assertArrayEquals("and the whole Secret Key", SECRET_KEY, crypto.secretKeys.single())
        assertEquals(SyncState.Failed(SyncFailureReason.VAULT_LOCKED), engine.state.value)
        assertZeroed(password, secretKey)
        assertDerivedKeysZeroed(returned = 1)
        assertTrue("No backup was written", tree.fileNames().isEmpty())
        assertTrue(uncaught.isEmpty())

        crypto.duringDerivation = {}
        assertTheNextSyncRuns()
    }

    @Test fun a_lock_while_the_backup_is_written_zeroes_both_copies_and_the_derived_key() {
        settings.gate = { SyncGate(enabled = true, locationUri = tree.treeUri.toString()) }
        // The vault locks once the key derivation has returned, as the sync opens its new
        // backup file to write it. The lock cancels the sync, which stops at its next check
        // for cancellation.
        var returnedBeforeTheLock = -1
        tree.openForWriting = { name, file ->
            if (name == PART_NAME) {
                returnedBeforeTheLock = crypto.derived.size
                keyHolder.lock()
            }
            file
        }
        val (password, secretKey) = copies()

        engine.maybeTriggerSync(password, secretKey)
        scheduler.advanceUntilIdle()

        assertEquals("The key derivation had returned when the vault locked", 1, returnedBeforeTheLock)
        // The write and the rename make no check for cancellation, so this sync still saves
        // its backup, and the lock stops it at its next check, after the rename. The state
        // shows only that the sync ended through its cancellation path: the backup file is
        // not this test's subject.
        assertEquals(SyncState.Failed(SyncFailureReason.VAULT_LOCKED), engine.state.value)
        assertZeroed(password, secretKey)
        assertDerivedKeysZeroed(returned = 1)
        assertTrue(uncaught.isEmpty())

        tree.openForWriting = { _, file -> file }
        assertTheNextSyncRuns()
    }

    @Test fun a_sync_reads_both_copies_writes_a_v5_backup_and_zeroes_both() {
        settings.gate = { SyncGate(enabled = true, locationUri = tree.treeUri.toString()) }
        val (password, secretKey) = copies()

        engine.maybeTriggerSync(password, secretKey)
        scheduler.advanceUntilIdle()

        assertEquals(SyncState.Synced, engine.state.value)
        assertArrayEquals("The key came from the whole password", PASSWORD, crypto.passwords.single())
        assertArrayEquals("and the whole Secret Key", SECRET_KEY, crypto.secretKeys.single())
        assertZeroed(password, secretKey)
        assertDerivedKeysZeroed(returned = 1)
        assertEquals(listOf(BACKUP_NAME), tree.fileNames())
        val backup = tree.bytesOf(BACKUP_NAME)
        assertEquals("A V5 envelope", 0x05.toByte(), backup[VERSION_OFFSET])
        assertEquals("with the Secret Key flag", 0x01.toByte(), backup[FLAGS_OFFSET])
        assertTheBackupOpens(secretKey = SECRET_KEY.copyOf())
    }

    @Test fun a_sync_without_a_secret_key_writes_a_v4_backup_and_zeroes_the_password() {
        settings.gate = { SyncGate(enabled = true, locationUri = tree.treeUri.toString()) }
        val password = PASSWORD.copyOf()

        engine.maybeTriggerSync(password, null)
        scheduler.advanceUntilIdle()

        assertEquals(SyncState.Synced, engine.state.value)
        assertArrayEquals(PASSWORD, crypto.passwords.single())
        assertNull(crypto.secretKeys.single())
        assertZeroed(password, null)
        assertDerivedKeysZeroed(returned = 1)
        assertEquals(listOf(BACKUP_NAME), tree.fileNames())
        assertEquals("A V4 envelope", 0x04.toByte(), tree.bytesOf(BACKUP_NAME)[VERSION_OFFSET])
        assertTheBackupOpens(secretKey = null)
    }

    @Test fun a_sync_whose_folder_is_gone_zeroes_both_copies() {
        // No provider answers for this folder, so it reads as gone.
        val missingFolder = DocumentsContract.buildTreeDocumentUri(MISSING_AUTHORITY, ROOT_ID)
        settings.gate = { SyncGate(enabled = true, locationUri = missingFolder.toString()) }
        val (password, secretKey) = copies()

        engine.maybeTriggerSync(password, secretKey)
        scheduler.advanceUntilIdle()

        assertEquals(SyncState.Failed(SyncFailureReason.STORAGE_NOT_FOUND), engine.state.value)
        assertArrayEquals(PASSWORD, crypto.passwords.single())
        assertArrayEquals(SECRET_KEY, crypto.secretKeys.single())
        assertZeroed(password, secretKey)
        assertDerivedKeysZeroed(returned = 1)
    }

    @Test fun a_key_derivation_that_fails_zeroes_both_copies() {
        settings.gate = { SyncGate(enabled = true, locationUri = tree.treeUri.toString()) }
        // It fails before it has zeroed the password, as the real derivation does when
        // making the salt or the password's UTF-8 bytes fails: both come before its try.
        crypto.duringDerivation = { throw IllegalStateException("The derivation failed") }
        val (password, secretKey) = copies()

        engine.maybeTriggerSync(password, secretKey)
        scheduler.advanceUntilIdle()

        assertEquals(SyncState.Failed(SyncFailureReason.INTERNAL_ERROR), engine.state.value)
        assertLoggedByClassNameOnly("Sync failed: unexpected error: IllegalStateException")
        assertZeroed(password, secretKey)
        assertDerivedKeysZeroed(returned = 0)
        assertTrue("No backup was written", tree.fileNames().isEmpty())
        assertTrue(uncaught.isEmpty())

        crypto.duringDerivation = {}
        assertTheNextSyncRuns()
    }

    @Test fun a_revoked_storage_permission_is_logged_by_class_name_only_and_zeroes_both_copies() =
        assertFailedWrite(
            SyncFailureReason.STORAGE_ACCESS_REVOKED,
            "Sync failed: storage permission revoked: SecurityException",
        ) {
            throw SecurityException("Permission Denial: writing uri content://documents/tree/$FOLDER_NAME", driveError)
        }

    @Test fun a_full_device_is_logged_by_class_name_only_and_zeroes_both_copies() =
        assertFailedWrite(SyncFailureReason.STORAGE_FULL, "Sync failed: I/O error: IOException") {
            // The file opens and the write fails: on Android, opening it throws no plain IOException.
            RefusingStream(
                IOException("/storage/$FOLDER_NAME: write failed: ENOSPC (No space left on device)", driveError),
            )
        }

    @Test fun another_io_error_is_logged_by_class_name_only_and_zeroes_both_copies() =
        assertFailedWrite(SyncFailureReason.INTERNAL_ERROR, "Sync failed: I/O error: FileNotFoundException") {
            throw FileNotFoundException("/storage/$FOLDER_NAME: open failed: EACCES (Permission denied)")
                .apply { initCause(driveError) }
        }

    @Test fun an_unexpected_error_is_logged_by_class_name_only_and_zeroes_both_copies() =
        assertFailedWrite(
            SyncFailureReason.INTERNAL_ERROR,
            "Sync failed: unexpected error: IllegalStateException",
        ) {
            throw IllegalStateException("The provider of $FOLDER_NAME has died", driveError)
        }

    @Test fun running_out_of_memory_while_the_backup_is_written_zeroes_both_copies_and_the_derived_key() {
        settings.gate = { SyncGate(enabled = true, locationUri = tree.treeUri.toString()) }
        // An Error, here an OutOfMemoryError, as when the app runs out of memory. The engine
        // turns only exceptions into a failed sync, so the Error ends the coroutine and
        // reaches the scope's exception handling.
        val outOfMemory = OutOfMemoryError("No room for the backup")
        tree.openForWriting = { name, file -> if (name == PART_NAME) throw outOfMemory else file }
        val (password, secretKey) = copies()

        engine.maybeTriggerSync(password, secretKey)
        scheduler.advanceUntilIdle()

        assertSame(outOfMemory, uncaught.single())
        assertZeroed(password, secretKey)
        assertDerivedKeysZeroed(returned = 1)

        tree.openForWriting = { _, file -> file }
        assertTheNextSyncRuns()
    }

    @Test fun a_completion_notice_that_fails_is_logged_by_class_name_only_and_zeroes_both_copies() {
        settings.gate = { SyncGate(enabled = true, locationUri = tree.treeUri.toString()) }
        settings.notifyOnCompletion = true
        notifier.release = CompletableDeferred<Unit>().apply {
            completeExceptionally(IllegalStateException("No notice for $FOLDER_NAME", driveError))
        }
        val (password, secretKey) = copies()

        engine.maybeTriggerSync(password, secretKey)
        scheduler.advanceUntilIdle()

        assertEquals("The backup itself worked", SyncState.Synced, engine.state.value)
        assertEquals(listOf(BACKUP_NAME), tree.fileNames())
        assertLoggedByClassNameOnly("Notification post failed; ignored: IllegalStateException")
        assertZeroed(password, secretKey)
        assertDerivedKeysZeroed(returned = 1)
        assertTrue(uncaught.isEmpty())

        notifier.release = CompletableDeferred(Unit)
        assertTheNextSyncRuns()
    }

    @Test fun a_coroutine_that_cannot_start_throws_and_leaves_both_copies_to_the_caller() {
        settings.gate = { SyncGate(enabled = true, locationUri = tree.treeUri.toString()) }
        val refused = RejectedExecutionException("The dispatcher refused the coroutine")
        val refusingEngine = newEngine(RefusingDispatcher(refused))
        val (password, secretKey) = copies()

        val thrown = assertThrows(RejectedExecutionException::class.java) {
            refusingEngine.maybeTriggerSync(password, secretKey)
        }

        assertSame(refused, thrown)
        assertEquals("The coroutine body never ran", 0, settings.gateReads)
        assertDerivedKeysZeroed(returned = 0)
        assertArrayEquals("The caller still owns the whole password", PASSWORD, password)
        assertArrayEquals("and the whole Secret Key", SECRET_KEY, secretKey)
        // As in the app, kotlinx-coroutines hands the failure to the scope's exception
        // handling before it rethrows it; on Android that ends the process.
        assertSame(refused, uncaught.single())
    }

    private fun newEngine(ioDispatcher: CoroutineDispatcher) = SyncEngineImpl(
        context = RuntimeEnvironment.getApplication(),
        appScope = appScope,
        appPrefs = settings,
        crypto = crypto,
        credentialRepository = InMemoryCredentialRepository(),
        vaultExporter = EmptyVaultExporter(),
        vaultVersionTracker = VaultVersionTracker(EmptyPreferences()),
        keyHolder = keyHolder,
        notifier = notifier,
        passkeyRepository = FakePasskeyRepository(),
        ioDispatcher = ioDispatcher,
    )

    private fun copies(): Pair<CharArray, ByteArray> = PASSWORD.copyOf() to SECRET_KEY.copyOf()

    /** How many syncs found the sync lock taken and were dropped. */
    private fun droppedAttempts(): Int =
        ShadowLog.getLogsForTag(ENGINE_LOG_TAG).count { it.msg == "Sync already in flight; dropping this attempt" }

    /**
     * Runs a sync that cannot write its new backup file. [open] runs when the sync opens that
     * file: it throws, or returns a stream whose write throws. The sync must end with [reason],
     * log [logged], zero both copies and the key and the salt it derived, leave no file behind
     * and give the sync lock back.
     */
    private fun assertFailedWrite(reason: SyncFailureReason, logged: String, open: () -> OutputStream) {
        settings.gate = { SyncGate(enabled = true, locationUri = tree.treeUri.toString()) }
        tree.openForWriting = { name, file -> if (name == PART_NAME) open() else file }
        val (password, secretKey) = copies()

        engine.maybeTriggerSync(password, secretKey)
        scheduler.advanceUntilIdle()

        assertEquals(SyncState.Failed(reason), engine.state.value)
        assertLoggedByClassNameOnly(logged)
        assertZeroed(password, secretKey)
        assertDerivedKeysZeroed(returned = 1)
        assertTrue("No file was left behind", tree.fileNames().isEmpty())
        assertTrue(uncaught.isEmpty())

        tree.openForWriting = { _, file -> file }
        assertTheNextSyncRuns()
    }

    /**
     * Checks that the engine logged one warning, [text], and passed no throwable with it:
     * Android would print its message, its stack trace and its causes. The names that the
     * exceptions hold must not be in the log under any other tag either.
     */
    private fun assertLoggedByClassNameOnly(text: String) {
        assertEquals(
            "Only the class name of what was thrown may be logged",
            listOf(ShadowLog.LogItem(Log.WARN, ENGINE_LOG_TAG, text, null)),
            ShadowLog.getLogsForTag(ENGINE_LOG_TAG),
        )
        // The text of a log item holds its message and the whole stack trace of its throwable.
        val log = ShadowLog.getLogs().joinToString()
        assertFalse("The log holds the name in the message", FOLDER_NAME in log)
        assertFalse("The log holds the name in the message of the cause", DRIVE_NAME in log)
    }

    /**
     * Starts one more sync to an enabled folder and checks that it takes the sync lock and
     * runs to the end, so every sync before it has given that lock back. It must zero its
     * copies, and every key and salt derived in the test must be zeroed by then.
     */
    private fun assertTheNextSyncRuns() {
        settings.gate = { SyncGate(enabled = true, locationUri = tree.treeUri.toString()) }
        val derivedBefore = crypto.passwords.size
        val (password, secretKey) = copies()

        engine.maybeTriggerSync(password, secretKey)
        scheduler.advanceUntilIdle()

        assertEquals("The next sync derived a key", derivedBefore + 1, crypto.passwords.size)
        assertEquals(SyncState.Synced, engine.state.value)
        assertZeroed(password, secretKey)
        assertDerivedKeysZeroed(returned = derivedBefore + 1)
    }

    private fun assertZeroed(password: CharArray, secretKey: ByteArray?) {
        assertTrue("The password copy is zeroed", password.all { it == ' ' })
        if (secretKey != null) {
            assertTrue("The Secret Key copy is zeroed", secretKey.all { it == 0.toByte() })
        }
    }

    /**
     * Checks that the key derivation has returned [returned] times in this test, and that the
     * engine has zeroed the key and the salt of each.
     */
    private fun assertDerivedKeysZeroed(returned: Int) {
        assertEquals("How many times the key derivation returned", returned, crypto.derived.size)
        crypto.derived.forEach { material ->
            assertTrue("The derived key is zeroed", material.key.all { it == 0.toByte() })
            assertTrue("The salt is zeroed", material.salt.all { it == 0.toByte() })
        }
    }

    /**
     * Opens the sync's backup with the restore's own code, [BackupEncryption.decrypt], given
     * the password and [secretKey], and checks that it holds the vault that the sync
     * serialised. It fails when the sync encrypted the backup with a zeroed key or put a
     * zeroed salt in it (see [RecordingCrypto]), which [assertDerivedKeysZeroed] cannot see.
     */
    private fun assertTheBackupOpens(secretKey: ByteArray?) {
        val restored = BackupEncryption.decrypt(
            fileBytes = tree.bytesOf(BACKUP_NAME),
            password = PASSWORD.copyOf(),
            secretKey = secretKey,
            crypto = crypto,
        )
        assertEquals("The backup holds the vault", VAULT_JSON, restored.plaintext.toString(Charsets.UTF_8))
    }

    /**
     * Stands in for the Argon2id backup key derivation. Runs [duringDerivation] first, so a
     * test can lock the vault or fail the derivation before it reads the copies. Then keeps
     * a copy of each password and Secret Key it was given, so a test can show the engine
     * let it read both whole, and zeroes the password as the real derivation does. The
     * fixed key and salt have the sizes the backup envelope needs, and no byte of either is
     * zero. It keeps each key and salt it returns in [derived]: the very arrays the engine
     * gets, so a test can check that the engine zeroed them.
     *
     * Also stands in for the two key derivations that a restore of the sync's backups runs,
     * with and without a Secret Key. They give back the fixed key, but only for the fixed
     * salt, and fail the test for any other: a backup that the sync wrote with a zeroed salt
     * fails here, and one that it encrypted with a zeroed key fails the restore's check of
     * the AES-GCM tag.
     */
    private class RecordingCrypto : CryptoManager() {
        var duringDerivation: () -> Unit = {}
        val passwords = mutableListOf<CharArray>()
        val secretKeys = mutableListOf<ByteArray?>()
        val derived = mutableListOf<BackupKeyMaterial>()
        private val fixedSalt = ByteArray(32) { 1 }
        private val fixedKey = ByteArray(32) { 2 }

        override fun deriveBackupKey(password: CharArray, secretKey: ByteArray?): BackupKeyMaterial {
            duringDerivation()
            passwords += password.copyOf()
            secretKeys += secretKey?.copyOf()
            password.fill(' ')
            return BackupKeyMaterial(salt = fixedSalt.copyOf(), key = fixedKey.copyOf())
                .also { derived += it }
        }

        override fun deriveKeyFromPasswordArgon2id(password: CharArray, salt: ByteArray): SecretKey =
            fixedKeyFor(salt)

        override fun deriveKeyFromPasswordWithSecretKeyArgon2id(
            password: CharArray,
            secretKey: ByteArray,
            salt: ByteArray,
            params: KdfParams,
        ): SecretKey = fixedKeyFor(salt)

        private fun fixedKeyFor(salt: ByteArray): SecretKey {
            assertArrayEquals("The backup holds the salt that the key derivation gave out", fixedSalt, salt)
            return SecretKeySpec(fixedKey, "AES")
        }
    }

    /** A dispatcher that refuses every coroutine it is given, so none of them can start. */
    private class RefusingDispatcher(private val failure: RuntimeException) : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable): Unit = throw failure
    }

    /** The stream of an open file that fails every write with [failure], as a full device does. */
    private class RefusingStream(private val failure: IOException) : OutputStream() {
        override fun write(b: Int): Unit = throw failure
    }

    /**
     * The sync settings the engine reads; any other preference fails the test. [gate]
     * answers each gate read, so a test can return a gate, throw, or wait.
     */
    private class SyncSettings : AppPreferencesRepository by unused<AppPreferencesRepository>() {
        var gate: suspend () -> SyncGate = { error("Each test sets the gate") }
        var gateReads = 0
            private set
        var notifyOnCompletion = false

        override suspend fun getSyncGateDirect(): SyncGate {
            gateReads++
            return gate()
        }

        override fun isSyncCompletionNotificationEnabled(): Flow<Boolean> = flowOf(notifyOnCompletion)

        override suspend fun setSyncLastSuccessAt(timestamp: Long) = Unit
    }

    /**
     * Each completion notice waits for [release], so a test can hold a sync at its last
     * step while it still holds the engine's sync lock. Released from the start. A [release]
     * that completes with an exception makes the notice throw it.
     */
    private class HeldNotifier : SyncCompletionNotifier {
        var release = CompletableDeferred(Unit)

        override suspend fun notifyCompletion() {
            release.await()
        }
    }

    /**
     * Serialises any vault as an empty JSON list, which the engine only encrypts and
     * writes; any other call fails the test.
     */
    private class EmptyVaultExporter : VaultExporter by unused<VaultExporter>() {
        override fun serializeForSync(credentials: List<Credential>, format: ExportFormat): ByteArray =
            VAULT_JSON.toByteArray()
    }

    /**
     * The preferences behind [VaultVersionTracker]: empty, so the vault version reads 0,
     * and read without suspending, so the test dispatcher runs a whole sync at once. A
     * write fails the test.
     */
    private class EmptyPreferences : DataStore<Preferences> {
        override val data: Flow<Preferences> = flowOf(emptyPreferences())

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            error("unused")
    }

    /**
     * The folder the user picked for sync: a document tree kept in memory, with no
     * subfolders. It answers what DocumentFile asks of a tree (a query for one document or
     * for the folder's children, and the create, rename and delete calls of
     * DocumentsContract), and each file it creates is written through an output stream
     * registered with Robolectric's content resolver. A plain ContentProvider, because
     * DocumentsProvider refuses the query form that Robolectric's content resolver passes
     * on to a provider.
     */
    private class DocumentTree : ContentProvider() {

        private class Document(var name: String, val mimeType: String) {
            val bytes = ByteArrayOutputStream()
        }

        private val documents = linkedMapOf(ROOT_ID to Document("Backups", DocumentsContract.Document.MIME_TYPE_DIR))
        private var created = 0

        /** The tree URI the user granted, as the sync settings store it. */
        val treeUri: Uri = DocumentsContract.buildTreeDocumentUri(TREE_AUTHORITY, ROOT_ID)

        /**
         * Returns the stream for each file that is opened for writing, given the file's name and
         * the stream that fills the file, so a test can fail the open or the write.
         */
        var openForWriting: (name: String, file: OutputStream) -> OutputStream = { _, file -> file }

        fun fileNames(): List<String> = documents.filterKeys { it != ROOT_ID }.values.map { it.name }

        fun bytesOf(name: String): ByteArray = documents.values.single { it.name == name }.bytes.toByteArray()

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<String>?,
            selection: String?,
            selectionArgs: Array<String>?,
            sortOrder: String?,
        ): Cursor {
            val columns = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val ids = if (uri.lastPathSegment == CHILDREN) {
                documents.keys - ROOT_ID
            } else {
                listOf(DocumentsContract.getDocumentId(uri)).filter { it in documents }
            }
            return MatrixCursor(columns).apply {
                ids.forEach { id ->
                    val document = documents.getValue(id)
                    addRow(
                        columns.map { column ->
                            when (column) {
                                DocumentsContract.Document.COLUMN_DOCUMENT_ID -> id
                                DocumentsContract.Document.COLUMN_MIME_TYPE -> document.mimeType
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME -> document.name
                                else -> null
                            }
                        },
                    )
                }
            }
        }

        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            val args = checkNotNull(extras)
            val documentUri = checkNotNull(BundleCompat.getParcelable(args, EXTRA_URI, Uri::class.java))
            val id = DocumentsContract.getDocumentId(documentUri)
            val result = Bundle()
            when (method) {
                METHOD_CREATE_DOCUMENT -> {
                    val document = Document(
                        name = checkNotNull(args.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME)),
                        mimeType = checkNotNull(args.getString(DocumentsContract.Document.COLUMN_MIME_TYPE)),
                    )
                    val newId = "document-${++created}"
                    documents[newId] = document
                    val newUri = DocumentsContract.buildDocumentUriUsingTree(documentUri, newId)
                    // Opening a file for "w" starts it again from empty.
                    shadowOf(checkNotNull(context).contentResolver)
                        .registerOutputStreamSupplier(newUri) {
                            openForWriting(document.name, document.bytes.apply { reset() })
                        }
                    result.putParcelable(EXTRA_URI, newUri)
                }
                METHOD_RENAME_DOCUMENT ->
                    documents.getValue(id).name = checkNotNull(args.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME))
                METHOD_DELETE_DOCUMENT -> checkNotNull(documents.remove(id))
                else -> throw UnsupportedOperationException(method)
            }
            return result
        }

        override fun getType(uri: Uri): String? = null

        override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int =
            throw UnsupportedOperationException()

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int =
            throw UnsupportedOperationException()
    }

    private companion object {
        val PASSWORD = "Tr0ub4dor&3".toCharArray()
        val SECRET_KEY = ByteArray(16) { (it * 7 + 3).toByte() }

        // EmptyVaultExporter serialises any vault as this empty JSON list.
        const val VAULT_JSON = "[]"

        const val ENGINE_LOG_TAG = "SyncEngine"
        const val BACKUP_NAME = "vault-backup.1key"
        const val PART_NAME = "vault-backup.1key.part"

        // Names a user may have given: a test throws an exception that holds the first one in
        // its message and the second one in the message of its cause.
        const val FOLDER_NAME = "family-papers"
        const val DRIVE_NAME = "grey-usb-stick"

        // The backup envelope starts with an 8-byte magic, then the version byte, the
        // format byte and, in V5, the flags byte.
        const val VERSION_OFFSET = 8
        const val FLAGS_OFFSET = 10

        const val TREE_AUTHORITY = "com.roufsyed.onekey.test.synctree"
        const val MISSING_AUTHORITY = "com.roufsyed.onekey.test.nosuchtree"
        const val ROOT_ID = "root"
        const val CHILDREN = "children"

        // DocumentsContract's call protocol; the platform hides these constants
        // (DocumentsContract.EXTRA_URI and METHOD_*_DOCUMENT).
        const val EXTRA_URI = "uri"
        const val METHOD_CREATE_DOCUMENT = "android:createDocument"
        const val METHOD_RENAME_DOCUMENT = "android:renameDocument"
        const val METHOD_DELETE_DOCUMENT = "android:deleteDocument"

        /** A [T] whose every call fails the test; a double overrides the calls the engine makes. */
        inline fun <reified T : Any> unused(): T = Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java),
        ) { _, method, _ -> throw UnsupportedOperationException("unused: ${method.name}") } as T
    }
}
