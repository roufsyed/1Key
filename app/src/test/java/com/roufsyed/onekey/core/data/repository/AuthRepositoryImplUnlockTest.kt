package com.roufsyed.onekey.core.data.repository

import android.app.Application
import android.content.Context
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.security.AuthChanges
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.KDF_LEGACY_ARGON2ID
import com.roufsyed.onekey.core.security.KDF_LEGACY_PBKDF2
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V2
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.SP_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_KEYSTORE_UPGRADED
import com.roufsyed.onekey.core.security.SP_PASSWORD_VERIFIER
import com.roufsyed.onekey.core.security.SP_PIN_HASH
import com.roufsyed.onekey.core.security.SP_PIN_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_PIN_SALT
import com.roufsyed.onekey.core.security.SP_SK_LAST_KIT_DOWNLOAD_AT
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.KeepingSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey

/**
 * A master-password unlock opens the vault only after every step that can fail has run: the
 * password check, the open of the stored vault key, and the upgrades of an older vault, whose
 * failure never fails the unlock. Then the Secret Key holder gets the Secret Key and the key
 * holder the vault key. So the result and the vault agree: the unlock either succeeds with the
 * vault open, or fails with nothing open. Nothing that comes after the vault opens can fail it,
 * the start of the sync included.
 *
 * The unlock reads the Secret Key once. That one copy serves the password check, the Secret
 * Key holder and the sync, which gets a copy of its own. The unlock zeroes the typed password
 * and the Secret Key it read on every path, and the copies for the sync unless the sync engine
 * took them, which then owns them.
 *
 * The result and the vault agree on a PIN or biometric unlock too. A PIN unlock runs the PIN
 * check, the open of the stored vault key and the upgrade of an older PIN check, whose failure
 * never fails the unlock; a biometric unlock runs only the open. Then the Secret Key is read for
 * its holder, best effort: a Secret Key that cannot be read stays out of the holder and does not
 * fail the unlock (owner decision D7-A). Only after that does the vault open, as in the
 * master-password unlock. A PIN unlock zeroes the typed PIN and its own copy of it on every
 * path.
 *
 * Runs the real repository on [SimulatedDiskPrefs], whose saves can be made to fail.
 * [TestCrypto] stands in for the Keystore keys and Argon2id, [InMemorySkWrapper] for the
 * Keystore wrap of the Secret Key, and [KeepingSync] for the sync engine.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthRepositoryImplUnlockTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var prefs: SimulatedDiskPrefs
    private lateinit var crypto: TestCrypto
    private lateinit var dataStore: DataStore<Preferences>
    private val scopes = mutableListOf<CoroutineScope>()
    private var devices = 0

    // One process; startProcess() replaces them all.
    private lateinit var guard: AuthStoreGuard
    private lateinit var skWrapper: InMemorySkWrapper
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var skHolder: SecretKeyHolder
    private lateinit var sync: KeepingSync
    private lateinit var repo: AuthRepositoryImpl

    private val password = "correct horse battery"
    private val newPassword = "staple battery horse"
    private val wrongPassword = "not the password"
    private val wrongPasswordText = "Incorrect master password. Please try again."
    private val pin = "123456"
    private val wrongPin = "000000"
    private val wrongPinText = "Incorrect PIN. Please try again."
    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 7 + 3).toByte() }

    /** The two unlocks that open the vault without the master password. */
    private enum class Unlock(val label: String) {
        PIN("PIN unlock"),
        BIOMETRIC("biometric unlock"),
    }

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        runBlocking { newDevice() }
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    // -- One read of the Secret Key ----------------------------------------------

    @Test fun a_password_unlock_reads_the_secret_key_once_and_gives_the_sync_a_copy_of_its_own() = runBlocking {
        val vaultKey = lockedVaultWithASecretKey()
        failEveryReadOfTheSecretKeyAfterTheNext()
        val typed = password.toCharArray()

        val result = repo.unlockWithPassword(typed)

        assertOpened("unlock", result, vaultKey, withASecretKey = true)
        val read = skWrapper.unwrapped.single()
        assertTrue("The Secret Key it read must be zeroed", read.isZeroed())
        assertTrue("The typed password must be zeroed", typed.isZeroed())
        val handed = sync.handed.single()
        // The engine owns what it was handed and reads it later, in its own coroutine: the
        // unlock must not have zeroed it.
        assertEquals("The sync must get the password", password, String(handed.password))
        assertArrayEquals("and the Secret Key", secretKey, handed.secretKey)
        assertNotSame("in a copy of its own", read, handed.secretKey)
    }

    @Test fun a_password_unlock_that_starts_no_sync_reads_the_secret_key_once() = runBlocking {
        val vaultKey = lockedVaultWithASecretKey()
        latch()
        failEveryReadOfTheSecretKeyAfterTheNext()
        val typed = password.toCharArray()

        val result = repo.unlockWithPassword(typed)

        assertOpened("unlock while latched", result, vaultKey, withASecretKey = true)
        assertTrue("The Secret Key it read must be zeroed", skWrapper.unwrapped.single().isZeroed())
        assertTrue("The typed password must be zeroed", typed.isZeroed())
        assertTrue("No sync may start while the guard is latched", sync.handed.isEmpty())
    }

    // -- Every step after the stored key opened ----------------------------------

    @Test fun an_unlock_whose_secret_key_the_holder_rejects_fails_with_nothing_open() = runBlocking {
        // A Secret Key of 15 bytes, and a password check made with it. Real Argon2id refuses
        // such a key (CryptoManager.deriveKeyFromPasswordWithSecretKeyArgon2id requires 16
        // bytes), so the check would fail first; TestCrypto does not, and that lets this
        // unlock reach the Secret Key holder, which throws on it after the stored vault key
        // has opened.
        lockedVaultWithASecretKey()
        useSecretKey(secretKey.copyOf(SecretKeyHolder.SECRET_KEY_RAW_LENGTH - 1))
        val typed = password.toCharArray()

        val result = repo.unlockWithPassword(typed)

        assertFailedWithNothingOpen("unlock", result, "Secret Key must be 16 bytes, was 15")
        // The real derivation refuses such a key with the same text, before the vault key is
        // opened. So the test also checks that the holder threw: were TestCrypto ever to check
        // the length too, the test would otherwise pass without proving that the holder comes
        // before setKey.
        assertTrue(
            "The Secret Key holder must be what refused the key",
            (result as AppResult.Error).exception.stackTrace.any {
                it.className == SecretKeyHolder::class.java.name && it.methodName == "setBytes"
            },
        )
        assertTrue("The Secret Key it read must be zeroed", skWrapper.unwrapped.single().isZeroed())
        assertTrue("The typed password must be zeroed", typed.isZeroed())
    }

    @Test fun an_unlock_opens_the_vault_only_after_its_upgrades() = runBlocking {
        for (withASecretKey in listOf(false, true)) {
            val what = if (withASecretKey) "vault with a Secret Key" else "password-only vault"
            newDevice()
            // Both on the legacy Keystore key, and the password-only one also with the PBKDF2
            // password check of older versions: its unlock has both upgrades to make, and the
            // unlock of the other the Keystore one.
            val vaultKey = if (withASecretKey) {
                lockedVaultWithASecretKey(onTheLegacyKey = true)
            } else {
                lockedPasswordOnlyVault(onTheLegacyKey = true, withAPbkdf2Check = true)
            }
            val steps = CopyOnWriteArrayList<String>()
            fun note(step: String) {
                steps += "$step: vault open ${keyHolder.isUnlocked()}, Secret Key held ${skHolder.isPresent()}"
            }
            prefs.registerOnSharedPreferenceChangeListener { _, key ->
                if (key == SP_PASSWORD_VERIFIER || key == SP_KEYSTORE_UPGRADED) note("a save of $key")
            }
            crypto.onKeyGenerated = { alias -> note("a Keystore key created under $alias") }

            val result = repo.unlockWithPassword(password.toCharArray())

            assertOpened(what, result, vaultKey, withASecretKey)
            val expected = buildList {
                if (!withASecretKey) add("a save of $SP_PASSWORD_VERIFIER: vault open false, Secret Key held false")
                add("a Keystore key created under $KEYSTORE_ALIAS_V2: vault open false, Secret Key held false")
                add("a save of $SP_KEYSTORE_UPGRADED: vault open false, Secret Key held false")
            }
            assertEquals("$what: the upgrades must run before the vault opens", expected, steps)
            assertEquals("$what: the upgrades must be saved", true, prefs.onDisk()[SP_KEYSTORE_UPGRADED])
        }
    }

    @Test fun an_unlock_whose_upgrades_fail_still_opens_the_vault() = runBlocking {
        class Case(
            val what: String,
            val withASecretKey: Boolean,
            /** Whether a save fails, so that the guard latches and no sync starts. */
            val aSaveFails: Boolean,
            /** Makes the locked vault and the failure; returns the vault key. */
            val prepare: suspend () -> ByteArray,
        )
        val cases = listOf(
            Case("the save of the password check upgrade fails", withASecretKey = false, aSaveFails = true) {
                lockedPasswordOnlyVault(withAPbkdf2Check = true).also { prefs.failNextCommit() }
            },
            Case("the save of the Keystore upgrade fails", withASecretKey = false, aSaveFails = true) {
                lockedPasswordOnlyVault(onTheLegacyKey = true).also { prefs.failNextCommit() }
            },
            Case(
                "the save of the Keystore upgrade fails on a vault with a Secret Key",
                withASecretKey = true,
                aSaveFails = true,
            ) {
                lockedVaultWithASecretKey(onTheLegacyKey = true).also { prefs.failNextCommit() }
            },
            // The first save fails, and the guard then refuses the second upgrade.
            Case("both upgrades fail", withASecretKey = false, aSaveFails = true) {
                lockedPasswordOnlyVault(onTheLegacyKey = true, withAPbkdf2Check = true)
                    .also { prefs.failNextCommit() }
            },
            Case("no upgraded Keystore key can be made", withASecretKey = false, aSaveFails = false) {
                lockedPasswordOnlyVault(onTheLegacyKey = true).also { crypto.failUpgradedKey = true }
            },
        )
        for (case in cases) {
            newDevice()
            val vaultKey = case.prepare()
            val before = prefs.all

            val result = repo.unlockWithPassword(password.toCharArray())

            assertOpened(case.what, result, vaultKey, case.withASecretKey)
            assertEquals("${case.what}: nothing may stay changed in memory", before, prefs.all)
            assertEquals("${case.what}: nor on disk", before, prefs.onDisk())
            assertEquals("${case.what}: the guard latches only on a failed save", case.aSaveFails, guard.latched)
            assertEquals(
                "${case.what}: a sync starts only while no save has failed",
                if (case.aSaveFails) 0 else 1,
                sync.handed.size,
            )
        }
    }

    @Test fun an_unlock_that_upgrades_an_older_password_check_keeps_the_typed_password_for_the_check_and_the_sync() =
        runBlocking {
            // The upgrade reads the typed password itself, not a copy, and the copy for the
            // sync is made after it. An upgrade that zeroed the password would hand the sync
            // spaces, and the backup it writes would not open with the real password. An
            // upgrade that derived from a zeroed password would save a check that the real
            // password no longer opens.
            val vaultKey = lockedPasswordOnlyVault(withAPbkdf2Check = true)

            val result = repo.unlockWithPassword(password.toCharArray())

            assertOpened("the unlock that upgrades", result, vaultKey, withASecretKey = false)
            // KDF_LEGACY_ARGON2ID is the code the upgrade saves for an Argon2id check.
            assertEquals("The password check must be upgraded", KDF_LEGACY_ARGON2ID, prefs.onDisk()[SP_KDF_VERSION])
            assertEquals("The sync must get the typed password", password, String(sync.handed.single().password))

            lockForTheTest()
            val next = repo.unlockWithPassword(password.toCharArray())
            assertOpened("the next unlock, on the upgraded check", next, vaultKey, withASecretKey = false)
            lockForTheTest()
            val wrong = repo.unlockWithPassword(wrongPassword.toCharArray())
            assertFailedWithNothingOpen("a wrong password, on the upgraded check", wrong, wrongPasswordText)
        }

    @Test fun an_unlock_whose_sync_fails_to_start_still_succeeds_and_zeroes_what_the_sync_was_handed() = runBlocking {
        for (withASecretKey in listOf(false, true)) {
            val what = if (withASecretKey) "vault with a Secret Key" else "password-only vault"
            newDevice()
            val vaultKey = if (withASecretKey) lockedVaultWithASecretKey() else lockedPasswordOnlyVault()
            // As when the dispatcher of the sync refuses the coroutine: starting the engine's
            // coroutine throws, and the coroutine that would zero the buffers never runs.
            sync.failToStart = RejectedExecutionException("The sync dispatcher was shut down")
            val logsBefore = repositoryLogs().size
            val typed = password.toCharArray()

            val result = repo.unlockWithPassword(typed)

            assertOpened(what, result, vaultKey, withASecretKey)
            val handed = sync.handed.single()
            assertTrue("$what: the password the sync was handed must be zeroed", handed.password.isZeroed())
            if (withASecretKey) {
                assertTrue("$what: and the Secret Key", checkNotNull(handed.secretKey).isZeroed())
            } else {
                assertNull("$what: no Secret Key", handed.secretKey)
            }
            assertTrue("$what: the typed password must be zeroed", typed.isZeroed())
            assertTrue("$what: the Secret Key it read must be zeroed", skWrapper.unwrapped.all { it.isZeroed() })
            assertEquals(
                "$what: only the class of what was thrown may be logged",
                listOf("Sync not started: RejectedExecutionException" to null),
                repositoryLogs().drop(logsBefore),
            )
        }
    }

    // -- Zeroing on the paths that open nothing ----------------------------------

    @Test fun a_wrong_password_fails_with_nothing_open_and_zeroes_the_password_and_the_secret_key() = runBlocking {
        for (withASecretKey in listOf(false, true)) {
            val what = if (withASecretKey) "vault with a Secret Key" else "password-only vault"
            newDevice()
            if (withASecretKey) lockedVaultWithASecretKey() else lockedPasswordOnlyVault()
            val typed = wrongPassword.toCharArray()

            val result = repo.unlockWithPassword(typed)

            assertFailedWithNothingOpen(what, result, wrongPasswordText)
            assertTrue("$what: the typed password must be zeroed", typed.isZeroed())
            assertEquals("$what: Secret Key reads", if (withASecretKey) 1 else 0, skWrapper.unwrapped.size)
            assertTrue("$what: the Secret Key it read must be zeroed", skWrapper.unwrapped.all { it.isZeroed() })
        }
    }

    @Test fun every_failure_before_the_vault_opens_opens_nothing_and_zeroes_the_password_and_the_secret_key() =
        runBlocking {
            class Case(
                val what: String,
                val text: String,
                /** How many reads of the Secret Key the wrapper double saw. */
                val secretKeyReads: Int,
                /**
                 * Whether that read threw. It then handed out no copy, though the double kept
                 * the one it had made, so nobody can zero that one.
                 */
                val theReadThrows: Boolean,
                /** Damages the locked vault with a Secret Key. */
                val damage: suspend () -> Unit,
            )
            val cases = listOf(
                Case("no password check is stored", "No verifier stored", secretKeyReads = 0, theReadThrows = false) {
                    assertTrue(prefs.edit().remove(SP_PASSWORD_VERIFIER).commit())
                },
                // An unreadable Secret Key fails the unlock before anything opens, as before.
                Case(
                    "the Secret Key cannot be read",
                    "Keystore unavailable",
                    secretKeyReads = 1,
                    theReadThrows = true,
                ) {
                    skWrapper.onUnwrap = { throw IllegalStateException("Keystore unavailable") }
                },
                // The next process finds no Secret Key in the wrapper, as the real wrapper does
                // when no wrapped key or no alias version is stored; this double starts every
                // process empty. The check then runs without it, and fails as a wrong password,
                // as before.
                Case("the Secret Key is gone", wrongPasswordText, secretKeyReads = 0, theReadThrows = false) {
                    restart()
                },
                // The key derivation of the password check throws, before it returns a key.
                Case(
                    "the derivation of the password check throws",
                    "Argon2id failed",
                    secretKeyReads = 1,
                    theReadThrows = false,
                ) {
                    crypto.onDerivation = { throw IllegalStateException("Argon2id failed") }
                },
                Case(
                    "the stored vault key cannot be opened",
                    "V2 Keystore key not found - vault may need repair",
                    secretKeyReads = 1,
                    theReadThrows = false,
                ) {
                    crypto.loseAlias(KEYSTORE_ALIAS_V2)
                },
            )
            for (case in cases) {
                newDevice()
                lockedVaultWithASecretKey()
                case.damage()
                val typed = password.toCharArray()

                val result = repo.unlockWithPassword(typed)

                assertFailedWithNothingOpen(case.what, result, case.text)
                assertTrue("${case.what}: the typed password must be zeroed", typed.isZeroed())
                assertEquals("${case.what}: reads of the Secret Key", case.secretKeyReads, skWrapper.unwrapped.size)
                if (!case.theReadThrows) {
                    assertTrue(
                        "${case.what}: the Secret Key it read must be zeroed",
                        skWrapper.unwrapped.all { it.isZeroed() },
                    )
                }
            }
        }

    @Test fun a_password_unlock_whose_password_check_throws_an_error_zeroes_the_password_and_the_secret_key() =
        runBlocking {
            lockedVaultWithASecretKey()
            // An Error passes every catch of Exception, on its way to the caller.
            crypto.onDerivation = { throw OutOfMemoryError("No memory for Argon2id") }
            val typed = password.toCharArray()

            val thrown = runCatching { repo.unlockWithPassword(typed) }.exceptionOrNull()

            assertTrue("The Error must reach the caller, got $thrown", thrown is OutOfMemoryError)
            assertFalse("The vault must stay locked", keyHolder.isUnlocked())
            assertFalse("No Secret Key may be held", skHolder.isPresent())
            assertTrue("No sync may be asked for", sync.handed.isEmpty())
            assertFalse("The lock must be free", guard.mutex.isLocked)
            assertTrue("The typed password must be zeroed", typed.isZeroed())
            assertTrue("And the Secret Key it read", skWrapper.unwrapped.single().isZeroed())
        }

    // -- The other two callers of the password check ----------------------------

    @Test fun the_password_check_and_the_password_change_keep_what_they_do_on_a_vault_with_a_secret_key() =
        runBlocking {
            lockedVaultWithASecretKey()

            // The public check works on a copy: the caller keeps its array, right or wrong.
            val checked = password.toCharArray()
            assertTrue(repo.verifyMasterPassword(checked) is AppResult.Success)
            assertEquals("The caller keeps its password", password, String(checked))
            val wrong = wrongPassword.toCharArray()
            val wrongCheck = repo.verifyMasterPassword(wrong)
            assertEquals(wrongPasswordText, (wrongCheck as AppResult.Error).message)
            assertEquals("The caller keeps its password", wrongPassword, String(wrong))

            // The change zeroes both arrays, and the new password then opens the vault.
            val old = password.toCharArray()
            val new = newPassword.toCharArray()
            assertTrue(repo.changePassword(old, new) is AppResult.Success)
            assertTrue("Both passwords must be zeroed", old.isZeroed() && new.isZeroed())

            assertTrue("Every copy of the Secret Key must be zeroed", skWrapper.unwrapped.all { it.isZeroed() })
            assertTrue("No sync may start", sync.handed.isEmpty())
            val oldUnlock = repo.unlockWithPassword(password.toCharArray())
            assertEquals(wrongPasswordText, (oldUnlock as AppResult.Error).message)
            assertTrue(repo.unlockWithPassword(newPassword.toCharArray()) is AppResult.Success)
            assertTrue(keyHolder.isUnlocked())
        }

    // -- PIN and biometric unlocks -----------------------------------------------

    @Test fun pinUnlock_skUnreadable_stillOpens() = runBlocking {
        val vaultKey = lockedVaultWithAPin()
        // The double throws once it has made its copy, and hands that copy to nobody, so
        // nobody can zero it.
        skWrapper.onUnwrap = { throw IllegalStateException("Keystore unavailable") }
        val logsBefore = repositoryLogs().size
        val typed = pin.toCharArray()

        val result = repo.unlockWithPin(typed)

        assertOpened("PIN unlock", result, vaultKey, withASecretKey = false)
        assertEquals("The unlock must have tried to read the Secret Key", 1, skWrapper.unwrapped.size)
        assertEquals(
            "Only the class of what was thrown may be logged",
            listOf("Secret Key not loaded: IllegalStateException" to null),
            repositoryLogs().drop(logsBefore),
        )
        assertTrue("The typed PIN must be zeroed", typed.isZeroed())
    }

    @Test fun biometricUnlock_skUnreadable_stillOpens() = runBlocking {
        val vaultKey = lockedVaultWithASecretKey()
        // As in pinUnlock_skUnreadable_stillOpens, nobody can zero the copy the double made.
        skWrapper.onUnwrap = { throw IllegalStateException("Keystore unavailable") }
        val logsBefore = repositoryLogs().size

        val result = repo.unlockWithBiometric()

        assertOpened("biometric unlock", result, vaultKey, withASecretKey = false)
        assertEquals("The unlock must have tried to read the Secret Key", 1, skWrapper.unwrapped.size)
        assertEquals(
            "Only the class of what was thrown may be logged",
            listOf("Secret Key not loaded: IllegalStateException" to null),
            repositoryLogs().drop(logsBefore),
        )
    }

    @Test fun a_pin_or_biometric_unlock_whose_secret_key_the_holder_rejects_still_opens_the_vault() = runBlocking {
        for (unlock in Unlock.entries) {
            val what = unlock.label
            newDevice()
            val vaultKey = lockedVaultWithAPin()
            // A Secret Key of 15 bytes in the wrapper: the holder throws on it, right before
            // the vault opens. The real wrap refuses such a key (SecretKeyKeystoreWrapper.wrap
            // requires 16 bytes), so this stands in for any throw of the holder.
            skWrapper.wrap(secretKey.copyOf(SecretKeyHolder.SECRET_KEY_RAW_LENGTH - 1), targetVersion = 1)
            val logsBefore = repositoryLogs().size

            val result = unlock.attempt()

            assertOpened(what, result, vaultKey, withASecretKey = false)
            assertEquals(
                "$what: only the class of what was thrown may be logged",
                listOf("Secret Key not loaded: IllegalArgumentException" to null),
                repositoryLogs().drop(logsBefore),
            )
            assertTrue("$what: the Secret Key it read must be zeroed", skWrapper.unwrapped.single().isZeroed())
        }
    }

    @Test fun a_pin_or_biometric_unlock_reads_the_secret_key_after_any_upgrade_and_opens_the_vault_last() =
        runBlocking {
            for (unlock in Unlock.entries) {
                val what = unlock.label
                newDevice()
                // With the PIN check of older versions, which a PIN unlock upgrades.
                val vaultKey = lockedVaultWithAPin(withAPbkdf2Pin = true)
                val steps = CopyOnWriteArrayList<String>()
                fun note(step: String) {
                    steps += "$step: vault open ${keyHolder.isUnlocked()}, Secret Key held ${skHolder.isPresent()}"
                }
                prefs.registerOnSharedPreferenceChangeListener { _, key ->
                    if (key == SP_PIN_HASH) note("a save of $key")
                }
                skWrapper.onUnwrap = { note("a read of the Secret Key") }
                // Unconfined, so the note of the open is taken inside setKey, before anything
                // that comes after it runs.
                val watch = newScope().launch(Dispatchers.Unconfined) {
                    keyHolder.isUnlocked.collect { unlocked -> if (unlocked) note("the open") }
                }

                val result = unlock.attempt()
                watch.cancel()

                assertOpened(what, result, vaultKey, withASecretKey = true)
                val expected = buildList {
                    if (unlock == Unlock.PIN) add("a save of $SP_PIN_HASH: vault open false, Secret Key held false")
                    add("a read of the Secret Key: vault open false, Secret Key held false")
                    add("the open: vault open true, Secret Key held true")
                }
                assertEquals("$what: the steps, in order", expected, steps)
            }
        }

    @Test fun a_biometric_unlock_whose_stored_vault_key_cannot_be_opened_fails_before_it_reads_the_secret_key() =
        runBlocking {
            // For the PIN unlock this is a case of every_pin_unlock_zeroes_the_typed_pin_and_each_copy_of_it.
            lockedVaultWithASecretKey()
            crypto.loseAlias(KEYSTORE_ALIAS_V2)

            val result = repo.unlockWithBiometric()

            assertFailedWithNothingOpen(
                "a biometric unlock whose stored vault key cannot be opened",
                result,
                "V2 Keystore key not found - vault may need repair",
            )
            assertTrue("It must not have read the Secret Key", skWrapper.unwrapped.isEmpty())
        }

    @Test fun a_pin_unlock_whose_pin_check_upgrade_fails_still_opens_the_vault() = runBlocking {
        class Case(
            val what: String,
            /** Whether the guard is latched once the unlock has run. */
            val latched: Boolean,
            /** Makes the upgrade fail. */
            val fail: () -> Unit,
        )
        val cases = listOf(
            Case("the save of the upgrade fails", latched = true) { prefs.failNextCommit() },
            Case("a save failed earlier, so the guard refuses the upgrade", latched = true) { latch() },
            Case("the derivation of the upgrade throws", latched = false) {
                // The first key derivation of the unlock is the PIN check, the second the upgrade.
                val derivations = AtomicInteger()
                crypto.onDerivation = {
                    if (derivations.incrementAndGet() == 2) throw IllegalStateException("Argon2id failed")
                }
            },
        )
        for (case in cases) {
            newDevice()
            val vaultKey = lockedVaultWithAPin(withAPbkdf2Pin = true)
            case.fail()
            val before = prefs.all
            val typed = pin.toCharArray()

            val result = repo.unlockWithPin(typed)

            assertOpened(case.what, result, vaultKey, withASecretKey = true)
            assertEquals("${case.what}: nothing may stay changed in memory", before, prefs.all)
            assertEquals("${case.what}: nor on disk", before, prefs.onDisk())
            assertEquals("${case.what}: the guard latches only on a failed save", case.latched, guard.latched)
            assertTrue("${case.what}: the typed PIN must be zeroed", typed.isZeroed())
            assertTrue("${case.what}: the Secret Key it read must be zeroed", skWrapper.unwrapped.single().isZeroed())
        }
    }

    @Test fun a_pin_unlock_that_upgrades_an_older_pin_check_saves_a_check_that_the_pin_opens() = runBlocking {
        // The PIN check reads a copy of the typed PIN and zeroes it; the upgrade then reads the
        // typed PIN itself. An upgrade that read the zeroed copy would save a check made from
        // spaces, and the PIN would no longer open the vault.
        val vaultKey = lockedVaultWithAPin(withAPbkdf2Pin = true)

        val result = repo.unlockWithPin(pin.toCharArray())

        assertOpened("the PIN unlock that upgrades", result, vaultKey, withASecretKey = true)
        // KDF_LEGACY_ARGON2ID is the code the upgrade saves for an Argon2id check.
        assertEquals("The PIN check must be upgraded", KDF_LEGACY_ARGON2ID, prefs.onDisk()[SP_PIN_KDF_VERSION])

        lockForTheTest()
        val next = repo.unlockWithPin(pin.toCharArray())
        assertOpened("the next PIN unlock, on the upgraded check", next, vaultKey, withASecretKey = true)
        lockForTheTest()
        val wrong = repo.unlockWithPin(wrongPin.toCharArray())
        assertFailedWithNothingOpen("a wrong PIN, on the upgraded check", wrong, wrongPinText)
    }

    @Test fun every_pin_unlock_zeroes_the_typed_pin_and_each_copy_of_it() = runBlocking {
        class Case(
            val what: String,
            /** The text of the error, or null when the unlock opens the vault. */
            val text: String?,
            val typed: String = pin,
            /** Whether the PIN check is the PBKDF2 one of older versions, which the unlock upgrades. */
            val withAPbkdf2Pin: Boolean = false,
            /** How many key derivations read the PIN. */
            val derivations: Int,
            /** The one of them that throws, counted from 1; 0 for none. */
            val throwingDerivation: Int = 0,
            /** Damages the locked vault. */
            val damage: () -> Unit = {},
        )
        val cases = listOf(
            Case("an unlock", text = null, derivations = 1),
            Case("an unlock that upgrades the PIN check", text = null, withAPbkdf2Pin = true, derivations = 2),
            Case(
                "the derivation of the upgrade throws",
                text = null,
                withAPbkdf2Pin = true,
                derivations = 2,
                throwingDerivation = 2,
            ),
            Case("a wrong PIN", wrongPinText, typed = wrongPin, derivations = 1),
            // The PIN check fails before it derives a key.
            Case("no PIN check is stored", "PIN not set up", derivations = 0) {
                assertTrue(prefs.edit().remove(SP_PIN_SALT).remove(SP_PIN_HASH).remove(SP_PIN_KDF_VERSION).commit())
            },
            // The PIN check fails before it zeroes the copy it was handed.
            Case("the derivation of the PIN check throws", "Argon2id failed", derivations = 1, throwingDerivation = 1),
            Case(
                "the stored vault key cannot be opened",
                "V2 Keystore key not found - vault may need repair",
                derivations = 1,
            ) {
                crypto.loseAlias(KEYSTORE_ALIAS_V2)
            },
        )
        for (case in cases) {
            newDevice()
            val vaultKey = lockedVaultWithAPin(case.withAPbkdf2Pin)
            case.damage()
            val read = CopyOnWriteArrayList<CharArray>()
            crypto.onDerivation = { input ->
                read += input
                if (read.size == case.throwingDerivation) throw IllegalStateException("Argon2id failed")
            }
            val typed = case.typed.toCharArray()

            val result = repo.unlockWithPin(typed)

            if (case.text == null) {
                assertOpened(case.what, result, vaultKey, withASecretKey = true)
            } else {
                assertFailedWithNothingOpen(case.what, result, case.text)
            }
            assertTrue("${case.what}: the typed PIN must be zeroed", typed.isZeroed())
            assertEquals("${case.what}: key derivations that read the PIN", case.derivations, read.size)
            assertTrue("${case.what}: each copy of the PIN they read must be zeroed", read.all { it.isZeroed() })
        }
    }

    @Test fun a_pin_unlock_whose_pin_check_throws_an_error_zeroes_the_pin_and_its_copy() = runBlocking {
        lockedVaultWithAPin()
        val read = CopyOnWriteArrayList<CharArray>()
        // An Error passes every catch of Exception, on its way to the caller.
        crypto.onDerivation = { input ->
            read += input
            throw OutOfMemoryError("No memory for Argon2id")
        }
        val typed = pin.toCharArray()

        val thrown = runCatching { repo.unlockWithPin(typed) }.exceptionOrNull()

        assertTrue("The Error must reach the caller, got $thrown", thrown is OutOfMemoryError)
        assertFalse("The vault must stay locked", keyHolder.isUnlocked())
        assertFalse("No Secret Key may be held", skHolder.isPresent())
        assertFalse("The lock must be free", guard.mutex.isLocked)
        assertTrue("The typed PIN must be zeroed", typed.isZeroed())
        assertTrue("And the copy that the PIN check read", read.single().isZeroed())
    }

    // -- Helpers -----------------------------------------------------------------

    /**
     * Signs up a vault with a Secret Key through the repository, locks it and returns its
     * vault key. With [onTheLegacyKey] the vault is on the legacy Keystore key, as sign-up
     * leaves it on a phone that cannot make the upgraded key; the phone can make that key
     * afterwards, so the next password unlock moves the vault to it.
     */
    private suspend fun lockedVaultWithASecretKey(onTheLegacyKey: Boolean = false): ByteArray {
        crypto.failUpgradedKey = onTheLegacyKey
        val signUp = repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf())
        assertTrue("sign-up: expected success, got $signUp", signUp is AppResult.Success)
        crypto.failUpgradedKey = false
        return lockForTheTest()
    }

    /**
     * Signs up a password-only vault through the repository, locks it and returns its vault
     * key. [onTheLegacyKey] as for [lockedVaultWithASecretKey]. With [withAPbkdf2Check] the
     * password check is the PBKDF2 one of older versions.
     */
    private suspend fun lockedPasswordOnlyVault(
        onTheLegacyKey: Boolean = false,
        withAPbkdf2Check: Boolean = false,
    ): ByteArray {
        crypto.failUpgradedKey = onTheLegacyKey
        val signUp = repo.setupMasterPassword(password.toCharArray())
        assertTrue("sign-up: expected success, got $signUp", signUp is AppResult.Success)
        crypto.failUpgradedKey = false
        if (withAPbkdf2Check) usePbkdf2PasswordCheck()
        return lockForTheTest()
    }

    /**
     * As [lockedVaultWithASecretKey], with [pin] set up before the lock. With [withAPbkdf2Pin]
     * the PIN check is the PBKDF2 one of older versions, which the next PIN unlock upgrades.
     */
    private suspend fun lockedVaultWithAPin(withAPbkdf2Pin: Boolean = false): ByteArray {
        val signUp = repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf())
        assertTrue("sign-up: expected success, got $signUp", signUp is AppResult.Success)
        val pinSetup = repo.setupPin(pin.toCharArray())
        assertTrue("PIN setup: expected success, got $pinSetup", pinSetup is AppResult.Success)
        if (withAPbkdf2Pin) usePbkdf2PinCheck()
        return lockForTheTest()
    }

    /** Locks the vault and returns its key. What the doubles saw so far is forgotten. */
    private suspend fun lockForTheTest(): ByteArray {
        val vaultKey = keyHolder.requireKey().encoded
        assertTrue(repo.lock() is AppResult.Success)
        skWrapper.unwrapped.clear()
        sync.handed.clear()
        return vaultKey
    }

    /**
     * Every read of the Secret Key after the next one throws, as a Keystore that fails
     * between two reads would. An unlock that read it twice would fail.
     */
    private fun failEveryReadOfTheSecretKeyAfterTheNext() {
        val next = skWrapper.unwrapped.size + 1
        skWrapper.onUnwrap = { check(skWrapper.unwrapped.size <= next) { "Keystore unavailable" } }
    }

    /** Puts [key] in place of the vault's Secret Key, with a password check made with it. */
    private fun useSecretKey(key: ByteArray) {
        skWrapper.wrap(key, targetVersion = 1)
        val salt = crypto.generateSalt()
        val checkKey = crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(
            password = password.toCharArray(),
            secretKey = key,
            salt = salt,
            params = KdfPreset.STANDARD.toKdfParams(),
        )
        assertTrue(prefs.edit().putString(SP_PASSWORD_VERIFIER, verifier(salt, checkKey)).commit())
    }

    /** Swaps the password check for the PBKDF2 one that older versions saved. */
    private fun usePbkdf2PasswordCheck() {
        val salt = crypto.generateSalt()
        val key = crypto.deriveKeyFromPassword(password.toCharArray(), salt)
        assertTrue(
            prefs.edit()
                .putString(SP_PASSWORD_VERIFIER, verifier(salt, key))
                .putInt(SP_KDF_VERSION, KDF_LEGACY_PBKDF2)
                .commit(),
        )
    }

    /** Swaps the PIN check for the PBKDF2 one that older versions saved. */
    private fun usePbkdf2PinCheck() {
        val salt = crypto.generateSalt()
        val sealed = crypto.encryptString("PIN_VALID", crypto.deriveKeyFromPassword(pin.toCharArray(), salt))
        val pinHash = listOf(sealed.ciphertext, sealed.iv)
            .joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }
        assertTrue(
            prefs.edit()
                .putString(SP_PIN_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(SP_PIN_HASH, pinHash)
                .putInt(SP_PIN_KDF_VERSION, KDF_LEGACY_PBKDF2)
                .commit(),
        )
    }

    private fun verifier(salt: ByteArray, key: SecretKey): String {
        val sealed = crypto.encryptString("VALID", key)
        return listOf(salt, sealed.ciphertext, sealed.iv)
            .joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }
    }

    /** Fails one save, as a failed save of the kit time would; [guard] then latches. */
    private fun latch() {
        prefs.failNextCommit()
        assertFalse(guard.commit(AuthChanges().putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, 1L)))
        assertTrue(guard.latched)
    }

    private suspend fun Unlock.attempt(): AppResult<Unit> = when (this) {
        Unlock.PIN -> repo.unlockWithPin(pin.toCharArray())
        Unlock.BIOMETRIC -> repo.unlockWithBiometric()
    }

    /**
     * The unlock succeeded, and the vault is open to [vaultKey]. With [withASecretKey] the
     * holder holds the vault's Secret Key; without, it holds no Secret Key.
     */
    private fun assertOpened(what: String, result: AppResult<Unit>, vaultKey: ByteArray, withASecretKey: Boolean) {
        assertTrue("$what: expected success, got $result", result is AppResult.Success)
        assertTrue("$what: the vault must be open", keyHolder.isUnlocked())
        assertArrayEquals("$what: to its own key", vaultKey, keyHolder.requireKey().encoded)
        if (withASecretKey) {
            assertArrayEquals("$what: the Secret Key must be held", secretKey, skHolder.withBytes { it.copyOf() })
        } else {
            assertFalse("$what: no Secret Key may be held", skHolder.isPresent())
        }
    }

    /**
     * The unlock failed with [text] and opened nothing: the vault is locked, no Secret Key is
     * held, and no sync was asked for.
     */
    private fun assertFailedWithNothingOpen(what: String, result: AppResult<Unit>, text: String) {
        assertTrue("$what: expected an error, got $result", result is AppResult.Error)
        assertEquals("$what: the text", text, (result as AppResult.Error).message)
        assertFalse("$what: the vault must stay locked", keyHolder.isUnlocked())
        assertFalse("$what: no Secret Key may be held", skHolder.isPresent())
        assertTrue("$what: no sync may be asked for", sync.handed.isEmpty())
    }

    private fun CharArray.isZeroed() = all { it == ' ' }

    private fun ByteArray.isZeroed() = all { it == 0.toByte() }

    /**
     * What the repository logged: each text with the throwable that came with it. A throwable
     * would reach logcat with its message and stack trace, so the tests expect none.
     */
    private fun repositoryLogs(): List<Pair<String, Throwable?>> =
        ShadowLog.getLogsForTag("AuthRepositoryImpl").map { it.msg to it.throwable }

    /** A new device with nothing stored, an empty Keystore and 1Key started on it. */
    private suspend fun newDevice() {
        prefs = SimulatedDiskPrefs()
        crypto = TestCrypto()
        // DataStore creates the file on first write, so it must not exist yet.
        val file = File(tempFolder.root, "auth_unlock_test_${devices++}.preferences_pb")
        dataStore = PreferenceDataStoreFactory.create(scope = newScope(), produceFile = { file })
        startProcess()
    }

    /** Restarts the process: memory is read again from the disk. */
    private suspend fun restart() {
        prefs.restart()
        startProcess()
    }

    /**
     * Starts a process on the storage as it is: a new guard, repository and in-memory state.
     * The Secret Key wrapper double starts empty. Waits for the repository's start-up work.
     */
    private suspend fun startProcess() {
        guard = AuthStoreGuard(prefs)
        skWrapper = InMemorySkWrapper(prefs, guard)
        keyHolder = VaultKeyHolder()
        skHolder = SecretKeyHolder()
        sync = KeepingSync()
        val appScope = newScope()
        repo = AuthRepositoryImpl(
            dataStore = dataStore,
            authPrefs = prefs,
            guard = guard,
            crypto = crypto,
            keyHolder = keyHolder,
            vaultVersionTracker = VaultVersionTracker(dataStore),
            syncEngine = sync,
            kdfMigrator = KdfMigrator(prefs, crypto, FixedCapacity(context), skWrapper, guard),
            secretKeyWrapper = skWrapper,
            secretKeyHolder = skHolder,
            appScope = appScope,
        )
        appScope.coroutineContext.job.children.toList().forEach { it.join() }
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
}
