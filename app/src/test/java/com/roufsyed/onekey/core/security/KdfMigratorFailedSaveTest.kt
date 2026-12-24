package com.roufsyed.onekey.core.security

import android.app.Application
import android.content.Context
import android.util.Base64
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.InMemorySkWrapper.KeystoreCall
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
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
import org.robolectric.shadows.ShadowLog
import java.lang.reflect.Modifier
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * What [KdfMigrator] does when a save to the auth store fails or is refused. Every save
 * goes through the [AuthStoreGuard], which undoes a failed save in memory and latches:
 * the change then reports an [AuthFailure], nothing more is saved until 1Key restarts,
 * and no Keystore alias is deleted or swept while the guard is latched.
 *
 * Also what recovery does with the staged keys that such a failure, or the death of the
 * process, leaves on disk: when any pending key is present it removes every one of them
 * in one save, whether or not the marker of its change is there, and then sweeps.
 *
 * And what a change leaves staged when it fails while the guard is clear: nothing. It
 * removes everything it staged itself, so no staged key waits for recovery.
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

    private val strengthActiveKeys = setOf(
        SP_PASSWORD_VERIFIER,
        SP_KDF_VERSION,
        SP_KDF_CUSTOM_M,
        SP_KDF_CUSTOM_T,
        SP_VK_PW_COPY,
        SP_VK_PW_SINCE,
    )
    private val strengthPendingKeys = setOf(
        SP_KDF_PENDING_VERSION,
        SP_KDF_PENDING_CUSTOM_M,
        SP_KDF_PENDING_CUSTOM_T,
        SP_KDF_PENDING_VERIFIER,
        SP_KDF_PENDING_DIGEST,
        SP_KDF_PENDING_STARTED_AT,
        SP_KDF_PENDING_VK_PW_COPY,
    )
    private val skActiveKeys = setOf(
        SP_PASSWORD_VERIFIER,
        SP_KDF_VERSION,
        SP_SECRET_KEY_ENABLED,
        SP_SECRET_KEY_WRAPPED,
        SP_SK_ACTIVE_ALIAS_VERSION,
        SP_VK_PW_COPY,
        SP_VK_PW_SINCE,
    )
    private val skPendingKeys = setOf(
        SP_SK_PENDING_VERIFIER,
        SP_SK_PENDING_DIGEST,
        SP_SK_PENDING_STARTED_AT,
        SP_SK_PENDING_TRANSITION_TYPE,
        SP_SK_PENDING_ENABLED,
        SP_SK_PENDING_VK_PW_COPY,
        SP_SK_PENDING_WRAPPED,
        SP_SK_PENDING_ALIAS_VERSION,
    )
    private val everyPendingKey = strengthPendingKeys + skPendingKeys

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
            val vault = prefs.all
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

            assertEquals("Recovery must leave nothing the change staged, under any name", vault, prefs.all)
            assertEquals(vault, prefs.onDisk())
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
        // A String key that holds an Int cannot be read back, so nothing may be written. It
        // is a pending key, so the save that meets it is the clear that recovery makes before
        // the change starts.
        assertTrue(prefs.edit().putInt(SP_KDF_PENDING_DIGEST, 7).commit())
        val before = prefs.all
        val derivationsBefore = crypto.argon2idCalls.get()

        val result = migrator.migrateTo(customParams, KdfPreset.CUSTOM, password.toCharArray())

        assertFailure(result, AuthFailure.CorruptAuthState::class.java, AuthFailure.CorruptAuthState().message)
        assertEquals(before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertFalse("Nothing was written, so nothing needed undoing", guard.latched)
        assertEquals("The change must be refused before any key is derived", derivationsBefore, crypto.argon2idCalls.get())
    }

    @Test fun strength_change_whose_staged_verifier_does_not_read_back_removes_everything_it_staged() = runBlocking {
        seedPasswordOnlyVault()
        val vault = prefs.all
        replaceWhatTheNextSaveStoresUnder(SP_KDF_PENDING_VERIFIER)

        val result = migrator.migrateTo(customParams, KdfPreset.CUSTOM, password.toCharArray())

        assertTrue("Expected an error, got $result", result is AppResult.Error)
        assertEquals("Staged encryption settings did not match what was written.", (result as AppResult.Error).message)
        assertFalse("No save failed, so the change must clean up after itself", guard.latched)
        assertEquals("No staged key may wait for recovery, under any name", vault, prefs.all)
        assertEquals(vault, prefs.onDisk())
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
        val vault = prefs.all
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

        assertEquals("Recovery must leave nothing the change staged, under any name", vault, prefs.all)
        assertEquals(vault, prefs.onDisk())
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

    @Test fun secret_key_change_whose_recovery_save_fails_reports_AuthStorageWrite_and_keeps_the_staged_keys() =
        runBlocking {
            seedSecretKeyVault()
            seedStagedKeys(setOf(SP_SK_PENDING_WRAPPED, SP_SK_PENDING_ALIAS_VERSION))
            val before = prefs.all
            prefs.failNextCommit()

            val result = migrator.runSecretKeyTransition(password.toCharArray(), SecretKeyTransition.Rotate(newSk.copyOf()))

            assertFailure(result, AuthFailure.AuthStorageWrite::class.java, AuthFailure.AuthStorageWrite().message)
            assertEquals(before, prefs.all)
            assertEquals(before, prefs.onDisk())
            assertTrue(guard.latched)
            assertEquals(
                "The staged alias must be kept while the guard is latched, and no sweep may run",
                listOf(KeystoreCall("deleteAliasVersion(2)", reachedKeystore = false, whileLatched = true)),
                skWrapper.keystoreCalls,
            )
        }

    @Test fun secret_key_change_whose_staged_verifier_does_not_read_back_removes_everything_it_staged() = runBlocking {
        seedSecretKeyVault()
        val vault = prefs.all
        replaceWhatTheNextSaveStoresUnder(SP_SK_PENDING_VERIFIER)

        val result = migrator.runSecretKeyTransition(password.toCharArray(), SecretKeyTransition.Rotate(newSk.copyOf()))

        assertTrue("Expected an error, got $result", result is AppResult.Error)
        assertEquals("Could not verify staged Secret Key settings. Try again.", (result as AppResult.Error).message)
        assertFalse("No save failed, so the change must clean up after itself", guard.latched)
        assertEquals("No staged key may wait for recovery, under any name", vault, prefs.all)
        assertEquals(vault, prefs.onDisk())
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

    @Test fun resume_clearsOrphanPendingKeysWithoutVersionOrType() = runBlocking {
        seedSecretKeyVault()
        val vault = prefs.all
        // Every staged key of both changes, but neither marker that recovery used to go by.
        seedStagedKeys(everyPendingKey - SP_KDF_PENDING_VERSION - SP_SK_PENDING_TRANSITION_TYPE)
        val savesBefore = prefs.commitCount

        assertTrue(migrator.resumeIfPending())

        assertEquals("Only the vault's own keys may be left", vault, prefs.all)
        assertEquals(vault, prefs.onDisk())
        assertEquals("They must all go in one save", 1, prefs.commitCount - savesBefore)
        assertFalse(guard.latched)
        assertEquals("The sweep must still run", listOf(sweepThatRan(keeping = 1)), skWrapper.keystoreCalls)
    }

    @Test fun recovery_clears_each_kind_of_leftover_on_its_own_in_one_save() = runBlocking {
        val leftovers = listOf(
            // What each change stages, without the marker recovery used to go by.
            strengthPendingKeys - SP_KDF_PENDING_VERSION,
            skPendingKeys - SP_SK_PENDING_TRANSITION_TYPE,
            // What a Secret Key change leaves when its second staging save fails or the
            // process dies before it, and when only the first of the two saves that clean
            // up after a failed change reaches the disk.
            setOf(SP_SK_PENDING_WRAPPED, SP_SK_PENDING_ALIAS_VERSION),
        ) + everyPendingKey.map { setOf(it) }

        for (staged in leftovers) {
            prefs = SimulatedDiskPrefs()
            startProcess()
            seedSecretKeyVault()
            val vault = prefs.all
            seedStagedKeys(staged)
            val savesBefore = prefs.commitCount

            assertTrue("$staged: recovery must report it", migrator.resumeIfPending())

            assertEquals("$staged: saves", 1, prefs.commitCount - savesBefore)
            assertEquals("$staged: memory", vault, prefs.all)
            assertEquals("$staged: disk", vault, prefs.onDisk())
            assertEquals("$staged: the sweep", listOf(sweepThatRan(keeping = 1)), skWrapper.keystoreCalls)
            assertFalse("$staged: nothing is left to report", migrator.resumeIfPending())
        }
    }

    @Test fun recovery_goes_by_the_keys_that_are_present_whatever_they_hold() = runBlocking {
        seedPasswordOnlyVault()
        val vault = prefs.all
        // Each of these is present, but holds what an absent one reads as.
        assertTrue(
            prefs.edit()
                .putInt(SP_KDF_PENDING_VERSION, 0)
                .putInt(SP_SK_PENDING_TRANSITION_TYPE, -1)
                .putInt(SP_SK_PENDING_ALIAS_VERSION, 0)
                .commit(),
        )

        assertTrue(migrator.resumeIfPending())

        assertEquals(vault, prefs.all)
        assertEquals(vault, prefs.onDisk())
    }

    @Test fun recovery_clears_a_staged_strength_change_and_a_staged_secret_key_change_in_one_save() = runBlocking {
        seedSecretKeyVault()
        val vault = prefs.all
        seedStagedKeys(everyPendingKey)
        val savesBefore = prefs.commitCount

        assertTrue(migrator.resumeIfPending())

        assertEquals("Both changes must be rolled back by the same save", 1, prefs.commitCount - savesBefore)
        assertEquals(vault, prefs.all)
        assertEquals(vault, prefs.onDisk())
        assertEquals(listOf(sweepThatRan(keeping = 1)), skWrapper.keystoreCalls)
    }

    @Test fun recovery_sweeps_only_once_the_disk_holds_no_staged_key() = runBlocking {
        seedSecretKeyVault()
        seedStagedKeys(everyPendingKey)
        // The sweep deletes the alias that the staged keys name, so they must be gone first.
        val stagedOnDiskAtEachSweep = ArrayList<Set<String>>()
        val wrapper = object : SecretKeyKeystoreWrapper(prefs, guard) {
            override fun sweepOrphanAliases(keepVersions: Set<Int>) {
                stagedOnDiskAtEachSweep += prefs.onDisk().keys intersect everyPendingKey
            }
        }

        assertTrue(
            KdfMigrator(
                prefs, crypto, FixedCapacity(context), wrapper, guard,
                vaultKeyCopiesOn(prefs, crypto), VaultKeyHolder(), FakeBootStamp(context),
            ).resumeIfPending(),
        )

        assertEquals("One sweep, after the clear", listOf(emptySet<String>()), stagedOnDiskAtEachSweep)
    }

    @Test fun recovery_with_nothing_staged_saves_nothing_and_reports_nothing() = runBlocking {
        seedSecretKeyVault()
        val vault = prefs.all
        val savesBefore = prefs.commitCount

        assertFalse(migrator.resumeIfPending())

        assertEquals("No save may be made", 0, prefs.commitCount - savesBefore)
        assertEquals(vault, prefs.all)
        assertEquals(vault, prefs.onDisk())
        assertEquals(emptyList<String>(), clearLogs())
        assertEquals("The sweep still runs", listOf(sweepThatRan(keeping = 1)), skWrapper.keystoreCalls)
    }

    @Test fun recovery_leaves_every_other_auth_key_as_it_was() = runBlocking {
        // Every auth key that is not a pending key, each holding a value of its type.
        val editor = prefs.edit()
        for ((key, type) in AuthKeys.types - everyPendingKey) {
            when (type) {
                AuthKeyType.STRING -> editor.putString(key, "kept $key")
                AuthKeyType.BOOLEAN -> editor.putBoolean(key, true)
                AuthKeyType.INT -> editor.putInt(key, 3)
                AuthKeyType.LONG -> editor.putLong(key, 3L)
            }
        }
        assertTrue(editor.commit())
        val others = prefs.all
        seedStagedKeys(everyPendingKey)

        assertTrue(migrator.resumeIfPending())

        assertEquals(others, prefs.all)
        assertEquals(others, prefs.onDisk())
    }

    @Test fun recovery_of_keys_left_without_a_marker_whose_save_fails_keeps_them_all_and_latches() = runBlocking {
        seedSecretKeyVault()
        val vault = prefs.all
        seedStagedKeys(everyPendingKey - SP_KDF_PENDING_VERSION - SP_SK_PENDING_TRANSITION_TYPE)
        val before = prefs.all
        prefs.failNextCommit()

        val thrown = runCatching { migrator.resumeIfPending() }.exceptionOrNull()

        assertTrue("Expected AuthStorageWrite, got $thrown", thrown is AuthFailure.AuthStorageWrite)
        assertEquals("Memory must hold every staged key again", before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
        assertEquals("The sweep must not run after a failed save", emptyList<KeystoreCall>(), skWrapper.keystoreCalls)

        // The next start finds them all again and clears them.
        prefs.restart()
        startProcess()
        assertTrue(migrator.resumeIfPending())
        assertEquals(vault, prefs.all)
        assertEquals(vault, prefs.onDisk())
    }

    @Test fun recovery_of_staged_keys_is_refused_while_the_guard_is_latched_and_keeps_them() = runBlocking {
        seedSecretKeyVault()
        seedStagedKeys(setOf(SP_SK_PENDING_WRAPPED, SP_SK_PENDING_ALIAS_VERSION))
        latch()
        val before = prefs.all

        val thrown = runCatching { migrator.resumeIfPending() }.exceptionOrNull()

        assertTrue("Expected AuthStateReadOnly, got $thrown", thrown is AuthFailure.AuthStateReadOnly)
        assertEquals(before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertEquals("The sweep must not run after a refused save", emptyList<KeystoreCall>(), skWrapper.keystoreCalls)
    }

    @Test fun recovery_that_cannot_read_a_staged_value_throws_CorruptAuthState_and_clears_nothing() = runBlocking {
        seedPasswordOnlyVault()
        seedStagedStrengthChange()
        // A String key that holds an Int cannot be read back, so nothing may be written:
        // the one save would have removed it together with the staged strength change.
        assertTrue(prefs.edit().putInt(SP_SK_PENDING_WRAPPED, 7).commit())
        val before = prefs.all

        val thrown = runCatching { migrator.resumeIfPending() }.exceptionOrNull()

        assertTrue("Expected CorruptAuthState, got $thrown", thrown is AuthFailure.CorruptAuthState)
        assertEquals(before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertFalse("Nothing was written, so nothing needed undoing", guard.latched)
        assertEquals("The sweep must not run when the clear did not", emptyList<KeystoreCall>(), skWrapper.keystoreCalls)
    }

    @Test fun recovery_reads_the_staged_alias_version_before_it_clears_it() = runBlocking {
        seedSecretKeyVault()
        seedStagedKeys(setOf(SP_SK_PENDING_WRAPPED, SP_SK_PENDING_ALIAS_VERSION))

        assertTrue(migrator.resumeIfPending())

        assertEquals(listOf("Clearing every staged key (Secret Key alias staged: true)"), clearLogs())

        // A strength change stages no alias.
        ShadowLog.clear()
        seedStagedStrengthChange()

        assertTrue(migrator.resumeIfPending())

        assertEquals(listOf("Clearing every staged key (Secret Key alias staged: false)"), clearLogs())
    }

    @Test fun secret_key_change_whose_second_staging_save_never_lands_is_rolled_back_at_the_next_start() =
        runBlocking {
            seedPasswordOnlyVault()
            val vault = prefs.all
            // The save of the wrapped key reaches the disk and the staging save after it does
            // not. The disk then holds what it holds when the process dies between the two.
            failTheSaveAfterTheOneThatWrites(SP_SK_PENDING_ALIAS_VERSION)
            migrator.runSecretKeyTransition(password.toCharArray(), SecretKeyTransition.Enable(newSk.copyOf()))
            assertEquals(
                "Only the wrapped key and its alias version are staged, with no transition type",
                setOf(SP_SK_PENDING_WRAPPED, SP_SK_PENDING_ALIAS_VERSION),
                prefs.onDisk().keys - vault.keys,
            )

            prefs.restart()
            startProcess()
            assertTrue(migrator.resumeIfPending())

            assertEquals(vault, prefs.all)
            assertEquals(vault, prefs.onDisk())
            assertEquals(listOf(sweepThatRan(keeping = 0)), skWrapper.keystoreCalls)
            assertFalse("A second start has nothing left to roll back", migrator.resumeIfPending())
        }

    @Test fun strength_change_first_clears_the_keys_an_earlier_secret_key_change_left_staged() = runBlocking {
        seedPasswordOnlyVault()
        seedStagedKeys(setOf(SP_SK_PENDING_WRAPPED, SP_SK_PENDING_ALIAS_VERSION))

        val result = migrator.migrateTo(customParams, KdfPreset.CUSTOM, password.toCharArray())

        assertTrue("Expected success, got $result", result is AppResult.Success)
        assertEquals(emptySet<String>(), prefs.all.keys intersect everyPendingKey)
        assertEquals(prefs.all, prefs.onDisk())
    }

    @Test fun secret_key_change_first_clears_the_keys_an_earlier_strength_change_left_staged() = runBlocking {
        seedPasswordOnlyVault()
        seedStagedKeys(strengthPendingKeys - SP_KDF_PENDING_VERSION)

        val result = migrator.runSecretKeyTransition(password.toCharArray(), SecretKeyTransition.Enable(newSk.copyOf()))

        assertTrue("Expected success, got $result", result is AppResult.Success)
        assertEquals(emptySet<String>(), prefs.all.keys intersect everyPendingKey)
        assertEquals(prefs.all, prefs.onDisk())
    }

    @Test fun the_keys_recovery_clears_are_exactly_the_pending_keys_of_AuthPrefKeys() {
        // A pending key is an auth key whose constant or stored name says so.
        val pendingKeys = Class.forName("com.roufsyed.onekey.core.security.AuthPrefKeysKt").declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .filter { "PENDING" in it.name || "pending" in (it.get(null) as String) }
            .map { it.get(null) as String }
            .toSet()

        assertEquals("A pending key that recovery never clears stays staged for good", pendingKeys, PENDING_AUTH_KEYS)
        assertEquals("These tests must stage every pending key", pendingKeys, everyPendingKey)
    }

    // -- helpers ----------------------------------------------------------------

    /** Builds one process's guard, wrapper and migrator over [prefs]. */
    private fun startProcess() {
        guard = AuthStoreGuard(prefs)
        skWrapper = InMemorySkWrapper(prefs, guard)
        migrator = KdfMigrator(
            prefs, crypto, FixedCapacity(context), skWrapper, guard,
            vaultKeyCopiesOn(prefs, crypto), VaultKeyHolder(), FakeBootStamp(context),
        )
    }

    private fun seedPasswordOnlyVault() {
        val salt = crypto.generateSalt()
        val key = crypto.deriveKeyFromPasswordArgon2id(password.toCharArray(), salt, KdfPreset.STANDARD.toKdfParams())
        // The quick copy of the vault key, from which a strength change seals the password copy.
        val quickCopy = crypto.wrapKey(SecretKeySpec(ByteArray(32) { 9 }, "AES"), crypto.createUpgradedKeystoreKey())
        assertTrue(
            prefs.edit()
                .putString(SP_PASSWORD_VERIFIER, verifier(salt, key))
                .putInt(SP_KDF_VERSION, KDF_V3_STANDARD)
                .putString(SP_WRAPPED_KEY_CT_V2, Base64.encodeToString(quickCopy.ciphertext, Base64.NO_WRAP))
                .putString(SP_WRAPPED_KEY_IV_V2, Base64.encodeToString(quickCopy.iv, Base64.NO_WRAP))
                .putBoolean(SP_KEYSTORE_UPGRADED, true)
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
        // The quick copy of the vault key, from which a Secret Key change seals the password copy.
        val quickCopy = crypto.wrapKey(SecretKeySpec(ByteArray(32) { 9 }, "AES"), crypto.createUpgradedKeystoreKey())
        assertTrue(
            prefs.edit()
                .putString(SP_PASSWORD_VERIFIER, verifier(salt, key))
                .putInt(SP_KDF_VERSION, KDF_V3_STANDARD)
                .putBoolean(SP_SECRET_KEY_ENABLED, true)
                .putString(SP_SECRET_KEY_WRAPPED, wrapped)
                .putInt(SP_SK_ACTIVE_ALIAS_VERSION, 1)
                .putString(SP_WRAPPED_KEY_CT_V2, Base64.encodeToString(quickCopy.ciphertext, Base64.NO_WRAP))
                .putString(SP_WRAPPED_KEY_IV_V2, Base64.encodeToString(quickCopy.iv, Base64.NO_WRAP))
                .putBoolean(SP_KEYSTORE_UPGRADED, true)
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
                .putString(SP_KDF_PENDING_VK_PW_COPY, "staged-password-copy")
                .commit(),
        )
    }

    /** A Secret Key rotation (transition type 2) that an earlier process staged and never finished. */
    private fun seedStagedSecretKeyChange() {
        assertTrue(
            prefs.edit()
                .putString(SP_SK_PENDING_VERIFIER, "staged-sk-verifier")
                .putString(SP_SK_PENDING_DIGEST, "staged-sk-digest")
                .putLong(SP_SK_PENDING_STARTED_AT, System.currentTimeMillis())
                .putInt(SP_SK_PENDING_TRANSITION_TYPE, 2)
                .putBoolean(SP_SK_PENDING_ENABLED, true)
                .putString(SP_SK_PENDING_VK_PW_COPY, "staged-sk-password-copy")
                .putString(SP_SK_PENDING_WRAPPED, "staged-wrapped-key")
                .putInt(SP_SK_PENDING_ALIAS_VERSION, 2)
                .commit(),
        )
    }

    /** Stages [keys] and no other pending key, each with what a staged change holds under it. */
    private fun seedStagedKeys(keys: Set<String>) {
        seedStagedStrengthChange()
        seedStagedSecretKeyChange()
        val editor = prefs.edit()
        (everyPendingKey - keys).forEach { editor.remove(it) }
        assertTrue(editor.commit())
        assertEquals("The seeds must stage every key asked for", keys, prefs.all.keys intersect everyPendingKey)
    }

    /**
     * The sweep that recovery runs while the guard is clear, keeping the active alias
     * version [keeping]. Robolectric has no AndroidKeyStore, so the record notes that the
     * sweep reached the Keystore.
     */
    private fun sweepThatRan(keeping: Int) =
        KeystoreCall("sweepOrphanAliases([$keeping])", reachedKeystore = true, whileLatched = false)

    /** The line recovery logs each time it clears the staged keys. */
    private fun clearLogs(): List<String> =
        ShadowLog.getLogsForTag("KdfMigrator").map { it.msg }.filter { it.startsWith("Clearing every staged key") }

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

    /**
     * Replaces, once, what the next save stores under the String key [key], before that
     * save returns. The save itself succeeds, so the guard stays clear, and the migrator
     * then reads back a value it did not write.
     */
    private fun replaceWhatTheNextSaveStoresUnder(key: String) {
        var armed = true
        prefs.registerOnSharedPreferenceChangeListener { _, changed ->
            if (armed && changed == key) {
                armed = false
                assertTrue(prefs.edit().putString(key, "not what was staged").commit())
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
