package com.roufsyed.onekey.core.security

import android.app.Application
import android.content.Context
import android.util.Base64
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.InMemorySkWrapper.KeystoreCall
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.SecretKey

/**
 * What [KdfMigrator] does when a save to the auth store fails or is refused. Every save
 * goes through the [AuthStoreGuard], which undoes a failed save in memory and latches:
 * the change then reports an [AuthFailure], nothing more is saved until 1Key restarts,
 * and no Keystore alias is deleted or swept while the guard is latched.
 *
 * Runs the real migrator on [SimulatedDiskPrefs], which keeps memory and disk apart the
 * way the platform does. [TestCrypto] stands in for Argon2id, and [InMemorySkWrapper]
 * for the Keystore wrap of the Secret Key; it records each delete and sweep.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KdfMigratorFailedSaveTest {

    private lateinit var context: Context
    private lateinit var prefs: SimulatedDiskPrefs
    private lateinit var crypto: TestCrypto
    private lateinit var guard: AuthStoreGuard
    private lateinit var skWrapper: InMemorySkWrapper
    private lateinit var migrator: KdfMigrator

    private val password = "correct horse battery"
    private val oldSk = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it + 1).toByte() }
    private val newSk = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 3 + 7).toByte() }
    private val customParams = KdfParams(mCostKiB = 96 * 1024, tCost = 3, parallelism = 1)

    private val strengthActiveKeys = setOf(SP_PASSWORD_VERIFIER, SP_KDF_VERSION, SP_KDF_CUSTOM_M, SP_KDF_CUSTOM_T)
    private val strengthPendingKeys = setOf(
        SP_KDF_PENDING_VERSION,
        SP_KDF_PENDING_CUSTOM_M,
        SP_KDF_PENDING_CUSTOM_T,
        SP_KDF_PENDING_VERIFIER,
        SP_KDF_PENDING_DIGEST,
        SP_KDF_PENDING_STARTED_AT,
    )
    private val skActiveKeys = setOf(
        SP_PASSWORD_VERIFIER,
        SP_KDF_VERSION,
        SP_SECRET_KEY_ENABLED,
        SP_SECRET_KEY_WRAPPED,
        SP_SK_ACTIVE_ALIAS_VERSION,
    )
    private val skPendingKeys = setOf(
        SP_SK_PENDING_VERIFIER,
        SP_SK_PENDING_DIGEST,
        SP_SK_PENDING_STARTED_AT,
        SP_SK_PENDING_TRANSITION_TYPE,
        SP_SK_PENDING_ENABLED,
        SP_SK_PENDING_WRAPPED,
        SP_SK_PENDING_ALIAS_VERSION,
    )

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs = SimulatedDiskPrefs()
        crypto = TestCrypto()
        startProcess()
    }

    // -- Strength change ------------------------------------------------------

    @Test fun strength_change_whose_staging_save_fails_is_undone_latches_and_reports_AuthStorageWrite() = runBlocking {
        seedPasswordOnlyVault()
        val before = prefs.all
        prefs.failNextCommit()

        val result = migrator.migrateTo(customParams, KdfPreset.CUSTOM, password.toCharArray())

        assertFailure(result, AuthFailure.AuthStorageWrite::class.java, AuthFailure.AuthStorageWrite().message)
        assertEquals("Memory must hold what it held before the save", before, prefs.all)
        assertEquals("The disk must hold the same", before, prefs.onDisk())
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
    }

    @Test fun strength_change_whose_final_save_fails_keeps_the_staged_state_and_rolls_it_back_at_the_next_start() =
        runBlocking {
            seedPasswordOnlyVault()
            val activeBefore = prefs.all.filterKeys { it in strengthActiveKeys }
            failTheSaveAfterTheOneThatWrites(SP_KDF_PENDING_VERSION)

            val result = migrator.migrateTo(customParams, KdfPreset.CUSTOM, password.toCharArray())

            assertFailure(
                result,
                AuthFailure.AuthStorageWrite::class.java,
                "Could not change the encryption strength. Nothing was changed. " +
                    "Close 1Key completely and open it again.",
            )
            assertTrue(guard.latched)
            assertFalse(guard.failedClosed)
            assertEquals("The active config must not move", activeBefore, prefs.all.filterKeys { it in strengthActiveKeys })
            assertEquals("Memory must hold the staged change again", strengthPendingKeys, prefs.all.keys intersect strengthPendingKeys)
            assertEquals("Memory and disk must agree", prefs.all, prefs.onDisk())

            prefs.restart()
            startProcess()
            assertTrue(migrator.resumeIfPending())

            assertEquals(activeBefore, prefs.all.filterKeys { it in strengthActiveKeys })
            assertEquals(emptySet<String>(), prefs.all.keys intersect strengthPendingKeys)
            assertEquals(prefs.all, prefs.onDisk())
        }

    @Test fun strength_change_is_refused_before_any_work_while_the_guard_is_latched() = runBlocking {
        // No vault is set up, so a change that got past the guard would fail differently.
        latch()
        val before = prefs.all

        val result = migrator.migrateTo(customParams, KdfPreset.CUSTOM, password.toCharArray())

        assertFailure(result, AuthFailure.AuthStateReadOnly::class.java, AuthFailure.AuthStateReadOnly().message)
        assertEquals(before, prefs.all)
        assertEquals("Not even the recovery sweep may run", emptyList<KeystoreCall>(), skWrapper.keystoreCalls)
    }

    @Test fun strength_change_whose_recovery_save_fails_reports_AuthStorageWrite_and_keeps_the_staged_state() =
        runBlocking {
            seedPasswordOnlyVault()
            seedStagedStrengthChange()
            val before = prefs.all
            prefs.failNextCommit()

            val result = migrator.migrateTo(customParams, KdfPreset.CUSTOM, password.toCharArray())

            assertFailure(result, AuthFailure.AuthStorageWrite::class.java, AuthFailure.AuthStorageWrite().message)
            assertEquals(before, prefs.all)
            assertEquals(before, prefs.onDisk())
            assertTrue(guard.latched)
            assertEquals(emptyList<KeystoreCall>(), skWrapper.keystoreCalls)
        }

    @Test fun strength_change_reports_CorruptAuthState_when_a_value_it_saves_cannot_be_read() = runBlocking {
        seedPasswordOnlyVault()
        // A String key that holds an Int cannot be read back, so nothing may be written.
        assertTrue(prefs.edit().putInt(SP_KDF_PENDING_DIGEST, 7).commit())
        val before = prefs.all

        val result = migrator.migrateTo(customParams, KdfPreset.CUSTOM, password.toCharArray())

        assertFailure(result, AuthFailure.CorruptAuthState::class.java, AuthFailure.CorruptAuthState().message)
        assertEquals(before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertFalse("Nothing was written, so nothing needed undoing", guard.latched)
    }

    // -- Secret Key change ----------------------------------------------------

    @Test fun secret_key_change_whose_wrapped_key_save_fails_is_undone_and_reports_AuthStorageWrite() = runBlocking {
        seedPasswordOnlyVault()
        val before = prefs.all
        prefs.failNextCommit()

        val result = migrator.runSecretKeyTransition(password.toCharArray(), SecretKeyTransition.Enable(newSk.copyOf()))

        assertFailure(result, AuthFailure.AuthStorageWrite::class.java, AuthFailure.AuthStorageWrite().message)
        assertEquals(before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertTrue(guard.latched)
        assertNothingReachedTheKeystoreWhileLatched()
    }

    @Test fun secret_key_change_whose_staging_save_fails_is_undone_latches_and_deletes_no_alias() = runBlocking {
        seedPasswordOnlyVault()
        val activeBefore = prefs.all.filterKeys { it in skActiveKeys }
        failTheSaveAfterTheOneThatWrites(SP_SK_PENDING_ALIAS_VERSION)

        val result = migrator.runSecretKeyTransition(password.toCharArray(), SecretKeyTransition.Enable(newSk.copyOf()))

        assertFailure(result, AuthFailure.AuthStorageWrite::class.java, AuthFailure.AuthStorageWrite().message)
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
        assertEquals(activeBefore, prefs.all.filterKeys { it in skActiveKeys })
        assertFalse("The failed staging save must be undone", prefs.contains(SP_SK_PENDING_TRANSITION_TYPE))
        assertEquals(prefs.all, prefs.onDisk())
        assertEquals(
            "The new alias must be kept while the guard is latched",
            listOf(KeystoreCall("deleteAliasVersion(1)", reachedKeystore = false, whileLatched = true)),
            skWrapper.keystoreCalls.filter { it.whileLatched },
        )
    }

    @Test fun secret_key_change_whose_final_save_fails_keeps_the_old_key_and_both_aliases() = runBlocking {
        seedSecretKeyVault()
        val activeBefore = prefs.all.filterKeys { it in skActiveKeys }
        failTheSaveAfterTheOneThatWrites(SP_SK_PENDING_TRANSITION_TYPE)

        val result = migrator.runSecretKeyTransition(password.toCharArray(), SecretKeyTransition.Rotate(newSk.copyOf()))

        assertFailure(
            result,
            AuthFailure.AuthStorageWrite::class.java,
            "Could not update Secret Key. Nothing was changed. Close 1Key completely and open it again.",
        )
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
        assertEquals("The old Secret Key must stay active", activeBefore, prefs.all.filterKeys { it in skActiveKeys })
        assertEquals("Memory must hold the staged change again", skPendingKeys, prefs.all.keys intersect skPendingKeys)
        assertEquals(2, prefs.getInt(SP_SK_PENDING_ALIAS_VERSION, 0))
        assertEquals(prefs.all, prefs.onDisk())
        assertEquals(
            "Neither alias may be deleted while the guard is latched",
            listOf(KeystoreCall("deleteAliasVersion(2)", reachedKeystore = false, whileLatched = true)),
            skWrapper.keystoreCalls.filter { it.whileLatched },
        )

        prefs.restart()
        startProcess()
        assertTrue(migrator.resumeIfPending())

        assertEquals(activeBefore, prefs.all.filterKeys { it in skActiveKeys })
        assertEquals(emptySet<String>(), prefs.all.keys intersect skPendingKeys)
        assertEquals(prefs.all, prefs.onDisk())
        assertEquals(
            "Once the guard is clear again, the sweep runs and keeps the active alias",
            listOf(KeystoreCall("sweepOrphanAliases([1])", reachedKeystore = true, whileLatched = false)),
            skWrapper.keystoreCalls,
        )
    }

    @Test fun secret_key_change_is_refused_before_any_work_while_the_guard_is_latched() = runBlocking {
        latch()
        val before = prefs.all

        val result = migrator.runSecretKeyTransition(password.toCharArray(), SecretKeyTransition.Enable(newSk.copyOf()))

        assertFailure(result, AuthFailure.AuthStateReadOnly::class.java, AuthFailure.AuthStateReadOnly().message)
        assertEquals(before, prefs.all)
        assertEquals("Not even the recovery sweep may run", emptyList<KeystoreCall>(), skWrapper.keystoreCalls)
    }

    // -- Recovery -------------------------------------------------------------

    @Test fun recovery_whose_save_fails_throws_AuthStorageWrite_latches_and_keeps_the_staged_state() = runBlocking {
        seedPasswordOnlyVault()
        seedStagedStrengthChange()
        val before = prefs.all
        prefs.failNextCommit()

        val thrown = runCatching { migrator.resumeIfPending() }.exceptionOrNull()

        assertTrue("Expected AuthStorageWrite, got $thrown", thrown is AuthFailure.AuthStorageWrite)
        assertEquals(before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertTrue(guard.latched)
        assertEquals("The sweep must not run after a failed save", emptyList<KeystoreCall>(), skWrapper.keystoreCalls)
    }

    @Test fun recovery_does_not_sweep_the_Keystore_while_the_guard_is_latched() = runBlocking {
        seedSecretKeyVault()
        latch()

        assertFalse(migrator.resumeIfPending())

        assertEquals(
            listOf(KeystoreCall("sweepOrphanAliases([1])", reachedKeystore = false, whileLatched = true)),
            skWrapper.keystoreCalls,
        )
    }

    // -- helpers ----------------------------------------------------------------

    /** Builds one process's guard, wrapper and migrator over [prefs]. */
    private fun startProcess() {
        guard = AuthStoreGuard(prefs)
        skWrapper = InMemorySkWrapper(prefs, guard)
        migrator = KdfMigrator(prefs, crypto, FixedCapacity(context), skWrapper, guard)
    }

    private fun seedPasswordOnlyVault() {
        val salt = crypto.generateSalt()
        val key = crypto.deriveKeyFromPasswordArgon2id(password.toCharArray(), salt, KdfPreset.STANDARD.toKdfParams())
        assertTrue(
            prefs.edit()
                .putString(SP_PASSWORD_VERIFIER, verifier(salt, key))
                .putInt(SP_KDF_VERSION, KDF_V3_STANDARD)
                .commit(),
        )
    }

    private fun seedSecretKeyVault() {
        // The stand-in wrap keeps the Secret Key it was given; unwrap() returns it.
        val wrapped = skWrapper.wrap(oldSk, 1)
        val salt = crypto.generateSalt()
        val key = crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(
            password = password.toCharArray(),
            secretKey = oldSk,
            salt = salt,
            params = KdfPreset.STANDARD.toKdfParams(),
        )
        assertTrue(
            prefs.edit()
                .putString(SP_PASSWORD_VERIFIER, verifier(salt, key))
                .putInt(SP_KDF_VERSION, KDF_V3_STANDARD)
                .putBoolean(SP_SECRET_KEY_ENABLED, true)
                .putString(SP_SECRET_KEY_WRAPPED, wrapped)
                .putInt(SP_SK_ACTIVE_ALIAS_VERSION, 1)
                .commit(),
        )
    }

    /** A strength change that an earlier process staged and never finished. */
    private fun seedStagedStrengthChange() {
        assertTrue(
            prefs.edit()
                .putInt(SP_KDF_PENDING_VERSION, KDF_V3_CUSTOM)
                .putInt(SP_KDF_PENDING_CUSTOM_M, 96)
                .putInt(SP_KDF_PENDING_CUSTOM_T, 3)
                .putString(SP_KDF_PENDING_VERIFIER, "staged-verifier")
                .putString(SP_KDF_PENDING_DIGEST, "staged-digest")
                .putLong(SP_KDF_PENDING_STARTED_AT, System.currentTimeMillis())
                .commit(),
        )
    }

    private fun verifier(salt: ByteArray, key: SecretKey): String {
        val sealed = crypto.encryptString("VALID", key)
        return listOf(salt, sealed.ciphertext, sealed.iv)
            .joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }
    }

    /**
     * Makes the first save after the one that writes [key] fail, once. The guard's undo
     * writes the key again, so a flag keeps the failure from being queued twice.
     */
    private fun failTheSaveAfterTheOneThatWrites(key: String) {
        var armed = true
        prefs.registerOnSharedPreferenceChangeListener { _, changed ->
            if (armed && changed == key) {
                armed = false
                prefs.failNextCommit()
            }
        }
    }

    /** Fails one save, which latches [guard] until the process restarts. */
    private fun latch() {
        prefs.failNextCommit()
        assertFalse(guard.commit(AuthChanges().putBoolean(SP_SETUP_COMPLETE, true)))
        assertTrue(guard.latched)
    }

    private fun assertNothingReachedTheKeystoreWhileLatched() {
        assertEquals(
            emptyList<KeystoreCall>(),
            skWrapper.keystoreCalls.filter { it.whileLatched && it.reachedKeystore },
        )
    }

    private fun assertFailure(result: AppResult<Unit>, cause: Class<out AuthFailure>, message: String?) {
        assertTrue("Expected an error, got $result", result is AppResult.Error)
        val error = result as AppResult.Error
        assertTrue("Expected ${cause.simpleName}, got ${error.exception}", cause.isInstance(error.exception))
        assertEquals(message, error.message)
    }
}
