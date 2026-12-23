package com.roufsyed.onekey.core.data.repository

import android.app.Application
import android.content.Context
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.isWrongCredential
import com.roufsyed.onekey.core.security.AuthChanges
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.KDF_LEGACY_ARGON2ID
import com.roufsyed.onekey.core.security.KDF_LEGACY_PBKDF2
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V1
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
import com.roufsyed.onekey.core.security.SP_VK_PW_COPY
import com.roufsyed.onekey.core.security.SP_VK_PW_SINCE
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.KeepingSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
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
import org.junit.Assert.assertSame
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
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * A master-password unlock opens the vault only after every step that can fail has run: the
 * password check, the open of the stored copies of the vault key, and the one save of the
 * upgrades of an older vault, whose failure never fails the unlock. Then the Secret Key holder
 * gets the Secret Key and the key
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
 * path. A stored PIN check that cannot be read fails a PIN unlock with QuickUnlockUnavailable,
 * before any key is derived: the PIN unlock cannot work, while the master-password unlock, which
 * reads none of it, still opens the vault. The PIN check of Settings fails as before then. An
 * auth store that refuses every unlock still refuses the PIN unlock first, with its own text: the
 * master password would meet the same refusal.
 *
 * An unlock can also run while the vault is open: Settings and Backup check the master password
 * that way, and the Lock screen and the autofill screens can ask for an unlock while another
 * screen has opened the vault. Such an unlock keeps the key that the vault holds, the very same
 * key object, and the key holder keeps its copy of that key's bytes. The rest of the unlock runs
 * as on a locked vault; the Secret Key goes into its holder only while the vault stays open. A
 * stored vault key that opens to another key than the one held fails the unlock with
 * StoredCopyMismatch, and the unlock changes nothing: no save, no Keystore key made or deleted,
 * no holder touched, no sync, and the vault stays open with the key it holds (rule R10 of the
 * password-locked key plan). The unlock compares the keys after the password or PIN check: a
 * lock that comes after the comparison stays, while one that comes during the check leaves no
 * key to compare, and the unlock then opens the vault again, as it opens a locked vault.
 *
 * A password or PIN that does not open its stored check fails each check of it with
 * WrongMasterPassword or WrongPin, the only failures that the view models count as failed
 * attempts (rule R11). So does a stored check that opens to another text than the one 1Key
 * seals in it. No other failure is one: neither those that come before the comparison,
 * whether the password or PIN was right or not, nor those after a match.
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
    private lateinit var bootStamp: FakeBootStamp
    private val scopes = mutableListOf<CoroutineScope>()
    private var devices = 0

    // One process; startProcess() replaces them all.
    private lateinit var guard: AuthStoreGuard
    private lateinit var skWrapper: InMemorySkWrapper
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var skHolder: SecretKeyHolder
    private lateinit var sync: KeepingSync
    private lateinit var repo: AuthRepositoryImpl

    /**
     * Runs in each read of the Secret Key holder between its read of the Secret Key held and its
     * copy, while the reader holds the holder's monitor (see [PausedReader]).
     */
    @Volatile private var betweenReadAndCopy: () -> Unit = {}

    private val password = "correct horse battery"
    private val newPassword = "staple battery horse"
    private val wrongPassword = "not the password"
    private val wrongPasswordText = "Incorrect master password. Please try again."
    private val pin = "123456"
    private val wrongPin = "000000"
    private val wrongPinText = "Incorrect PIN. Please try again."
    private val pinUnavailableText = "PIN unlock is not available right now. Use your master password."
    private val storedCopyMismatchText =
        "1Key found a problem with a stored copy of your vault key. " +
            "Nothing was changed, and your vault stays open."
    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 7 + 3).toByte() }
    private val otherSecretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 11 + 5).toByte() }

    /** The two unlocks that open the vault without the master password. */
    private enum class Unlock(val label: String) {
        PIN("PIN unlock"),
        BIOMETRIC("biometric unlock"),
    }

    /** The three unlocks: with the master password, the PIN or biometrics. */
    private enum class AnyUnlock(val label: String) {
        PASSWORD("password unlock"),
        PIN("PIN unlock"),
        BIOMETRIC("biometric unlock"),
    }

    /** What an unlock must leave as it was when the stored vault key opens to another key than the one held. */
    private class DeviceState(
        val memory: Map<String, Any?>,
        val disk: Map<String, Any>,
        val saves: Int,
        val keysCreated: List<String>,
        val logs: Int,
        val secretKeyAliasCalls: Int,
        val heldKeyBytes: ByteArray?,
        val heldSecretKey: ByteArray?,
    )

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
            // Both on the legacy Keystore key, ready for the move to the upgraded key. The
            // password-only one also has the PBKDF2 password check of older versions: its
            // unlock upgrades that check, with a new password copy, and leaves the move to a
            // later unlock, as no password copy opened in this one. The unlock of the other
            // makes the move.
            val vaultKey = if (withASecretKey) {
                lockedVaultWithASecretKey(onTheLegacyKey = true)
            } else {
                lockedPasswordOnlyVault(onTheLegacyKey = true, withAPbkdf2Check = true)
            }
            readyForTheMove()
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
            val expected = if (withASecretKey) {
                listOf(
                    "a Keystore key created under $KEYSTORE_ALIAS_V2: vault open false, Secret Key held false",
                    "a save of $SP_KEYSTORE_UPGRADED: vault open false, Secret Key held false",
                )
            } else {
                listOf("a save of $SP_PASSWORD_VERIFIER: vault open false, Secret Key held false")
            }
            assertEquals("$what: the upgrades must run before the vault opens", expected, steps)
            if (withASecretKey) {
                assertEquals("$what: the move must be saved", true, prefs.onDisk()[SP_KEYSTORE_UPGRADED])
            } else {
                // KDF_LEGACY_ARGON2ID is the code the upgrade saves for an Argon2id check.
                assertEquals("$what: the upgrade must be saved", KDF_LEGACY_ARGON2ID, prefs.onDisk()[SP_KDF_VERSION])
            }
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
                lockedPasswordOnlyVault(onTheLegacyKey = true).also {
                    readyForTheMove()
                    prefs.failNextCommit()
                }
            },
            Case(
                "the save of the Keystore upgrade fails on a vault with a Secret Key",
                withASecretKey = true,
                aSaveFails = true,
            ) {
                lockedVaultWithASecretKey(onTheLegacyKey = true).also {
                    readyForTheMove()
                    prefs.failNextCommit()
                }
            },
            // A vault from before the password copy, whose unlock seals one.
            Case("the save of a new password copy fails", withASecretKey = false, aSaveFails = true) {
                lockedPasswordOnlyVault().also {
                    assertTrue(prefs.edit().remove(SP_VK_PW_COPY).remove(SP_VK_PW_SINCE).commit())
                    prefs.failNextCommit()
                }
            },
            Case("no upgraded Keystore key can be made", withASecretKey = false, aSaveFails = false) {
                lockedPasswordOnlyVault(onTheLegacyKey = true).also {
                    readyForTheMove()
                    crypto.failUpgradedKey = true
                }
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
                    "no stored copy of the vault key opens",
                    "V2 Keystore key not found - vault may need repair",
                    secretKeyReads = 1,
                    theReadThrows = false,
                ) {
                    assertTrue(prefs.edit().remove(SP_VK_PW_COPY).remove(SP_VK_PW_SINCE).commit())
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
            Case("no PIN check is stored", pinUnavailableText, derivations = 0) {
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

    // -- A PIN unlock that cannot work -------------------------------------------

    @Test fun a_pin_unlock_whose_stored_pin_check_cannot_be_read_sends_the_user_to_the_master_password() = runBlocking {
        /**
         * [thrown] is the class of what the read throws. [checkText] is the text with which the PIN
         * check of Settings still fails, or null where that text is the JVM's own.
         */
        class Case(val what: String, val thrown: String, val checkText: String?, val damage: () -> Unit)
        val cases = listOf(
            Case("no salt is stored", "IllegalStateException", "PIN not set up") {
                assertTrue(prefs.edit().remove(SP_PIN_SALT).commit())
            },
            Case("no PIN check is stored", "IllegalStateException", "PIN hash missing") {
                assertTrue(prefs.edit().remove(SP_PIN_HASH).commit())
            },
            // A single character is less than one byte of Base64.
            Case("the salt is not Base64", "IllegalArgumentException", "bad base-64") {
                assertTrue(prefs.edit().putString(SP_PIN_SALT, "A").commit())
            },
            Case("the PIN check is not in two parts", "IllegalArgumentException", "Corrupted PIN hash data") {
                assertTrue(prefs.edit().putString(SP_PIN_HASH, "AAAA").commit())
            },
            // The double throws for a value of another type, as SharedPreferencesImpl does. It
            // stands for any read that throws, such as the SecurityException of
            // EncryptedSharedPreferences for a value that it cannot decrypt.
            Case("the store cannot read a part of the PIN check", "ClassCastException", null) {
                assertTrue(prefs.edit().putString(SP_PIN_KDF_VERSION, "2").commit())
            },
        )
        for (case in cases) {
            newDevice()
            val vaultKey = lockedVaultWithAPin()
            case.damage()
            val read = CopyOnWriteArrayList<CharArray>()
            crypto.onDerivation = { input -> read += input }
            val logsBefore = repositoryLogs().size
            val typed = pin.toCharArray()

            val result = repo.unlockWithPin(typed)

            assertFailedWithNothingOpen(case.what, result, pinUnavailableText)
            val failure = (result as AppResult.Error).exception
            assertTrue("${case.what}: expected QuickUnlockUnavailable, got $failure", failure is AuthFailure.QuickUnlockUnavailable)
            assertEquals(
                "${case.what}: the unlock that cannot work",
                AuthFailure.QuickUnlockUnavailable.Method.PIN,
                (failure as AuthFailure.QuickUnlockUnavailable).method,
            )
            assertFalse("${case.what}: it must not be a wrong credential", failure.isWrongCredential())
            assertTrue("${case.what}: no key may be derived from the PIN", read.isEmpty())
            assertTrue("${case.what}: the typed PIN must be zeroed", typed.isZeroed())
            assertEquals(
                "${case.what}: only the class of what was thrown may be logged",
                listOf("PIN check not readable: ${case.thrown}" to null),
                repositoryLogs().drop(logsBefore),
            )

            val check = repo.verifyPin(pin.toCharArray())
            assertTrue("${case.what}, PIN check: expected an error, got $check", check is AppResult.Error)
            val checkFailure = (check as AppResult.Error).exception
            assertEquals("${case.what}, PIN check: what it throws", case.thrown, checkFailure.javaClass.simpleName)
            if (case.checkText != null) assertEquals("${case.what}, PIN check: the text", case.checkText, check.message)

            val unlock = repo.unlockWithPassword(password.toCharArray())
            assertOpened("${case.what}, then a master-password unlock", unlock, vaultKey, withASecretKey = true)
        }
    }

    @Test fun an_auth_store_that_refuses_every_unlock_keeps_its_own_text_when_the_pin_check_cannot_be_read() = runBlocking {
        // The master-password unlock meets the same refusal, so the PIN unlock must not send the
        // user there: the refusal comes before the read of the PIN check.
        lockedVaultWithAPin()
        assertTrue(prefs.edit().remove(SP_PIN_SALT).commit())
        failClosed()
        val readOnlyText = AuthFailure.AuthStateReadOnly().message!!
        val typed = pin.toCharArray()

        val result = repo.unlockWithPin(typed)

        assertFailedWithNothingOpen("the PIN unlock", result, readOnlyText)
        val failure = (result as AppResult.Error).exception
        assertTrue("The PIN unlock: expected AuthStateReadOnly, got $failure", failure is AuthFailure.AuthStateReadOnly)
        assertTrue("The typed PIN must be zeroed", typed.isZeroed())
        val unlock = repo.unlockWithPassword(password.toCharArray())
        assertFailedWithNothingOpen("then a master-password unlock", unlock, readOnlyText)
    }

    // -- An unlock while the vault is open (R10) ---------------------------------

    @Test fun reauth_neverReplacesHeldKey() = runBlocking {
        for (unlock in AnyUnlock.entries) {
            val what = "a ${unlock.label} while the vault is open"
            newDevice()
            val vaultKey = lockedVaultWithAPin()
            assertTrue("$what: the first unlock", repo.unlockWithPassword(password.toCharArray()) is AppResult.Success)
            val heldKey = keyHolder.requireKey()
            val heldBytes = checkNotNull(heldKeyBytes()) { "$what: the key holder keeps no copy of the key's bytes" }
            val heldBytesBefore = heldBytes.copyOf()

            val result = unlock.attempt()

            assertTrue("$what: expected success, got $result", result is AppResult.Success)
            assertTrue("$what: the vault must stay open", keyHolder.isUnlocked())
            assertSame("$what: with the very key object it held", heldKey, keyHolder.requireKey())
            assertSame("$what: the key holder must keep its copy of that key's bytes", heldBytes, heldKeyBytes())
            assertArrayEquals("$what: and that copy must not be zeroed", heldBytesBefore, heldBytes)
            assertArrayEquals("$what: the vault's own key", vaultKey, heldBytes)
        }
    }

    @Test fun a_password_unlock_while_the_vault_is_open_with_another_key_fails_and_changes_nothing() = runBlocking {
        class Case(
            val what: String,
            val withASecretKey: Boolean,
            /** Makes the locked vault; returns the key that its stored vault key opens to. */
            val lockedVault: suspend () -> ByteArray,
        )
        val cases = listOf(
            // The upgrade of the PBKDF2 password check is due, with a new password copy.
            Case("an older password-only vault", withASecretKey = false) {
                lockedPasswordOnlyVault(onTheLegacyKey = true, withAPbkdf2Check = true)
            },
            // The move off the legacy Keystore key is due, which makes a new Keystore key and
            // deletes the old one, and the password check reads the Secret Key, which must then
            // not go into its holder.
            Case("an older vault with a Secret Key", withASecretKey = true) {
                lockedVaultWithASecretKey(onTheLegacyKey = true)
            },
        )
        for (case in cases) {
            newDevice()
            val storedVaultKey = case.lockedVault()
            readyForTheMove()
            val heldKey = openWithAnotherKey(storedVaultKey)
            val before = deviceState()
            val typed = password.toCharArray()

            val result = repo.unlockWithPassword(typed)

            assertStoppedByTheMismatch(case.what, result, heldKey, before)
            assertTrue("${case.what}: the typed password must be zeroed", typed.isZeroed())
            assertEquals(
                "${case.what}: reads of the Secret Key",
                if (case.withASecretKey) 1 else 0,
                skWrapper.unwrapped.size,
            )
            assertTrue("${case.what}: the Secret Key it read must be zeroed", skWrapper.unwrapped.all { it.isZeroed() })
        }
    }

    @Test fun a_pin_unlock_while_the_vault_is_open_with_another_key_fails_and_changes_nothing() = runBlocking {
        // With the PIN check of older versions, whose upgrade the unlock would otherwise save.
        val heldKey = openWithAnotherKey(lockedVaultWithAPin(withAPbkdf2Pin = true))
        val before = deviceState()
        val typed = pin.toCharArray()

        val result = repo.unlockWithPin(typed)

        assertStoppedByTheMismatch("PIN unlock", result, heldKey, before)
        assertTrue("The typed PIN must be zeroed", typed.isZeroed())
        assertTrue("It must not read the Secret Key", skWrapper.unwrapped.isEmpty())
    }

    @Test fun a_biometric_unlock_while_the_vault_is_open_with_another_key_fails_and_changes_nothing() = runBlocking {
        val heldKey = openWithAnotherKey(lockedVaultWithASecretKey())
        val before = deviceState()

        val result = repo.unlockWithBiometric()

        assertStoppedByTheMismatch("biometric unlock", result, heldKey, before)
        assertTrue("It must not read the Secret Key", skWrapper.unwrapped.isEmpty())
    }

    @Test fun a_password_unlock_while_the_vault_is_open_still_upgrades_fills_the_secret_key_holder_and_syncs() =
        runBlocking {
            class Case(
                val what: String,
                val withASecretKey: Boolean,
                /** Whether the unlock moves the vault to the upgraded Keystore key. */
                val moves: Boolean,
                /** Makes the locked vault; returns its vault key. */
                val lockedVault: suspend () -> ByteArray,
            )
            val cases = listOf(
                // The upgrade of the PBKDF2 password check is due. The move off the legacy
                // Keystore key waits for an unlock whose password copy opened.
                Case("an older password-only vault", withASecretKey = false, moves = false) {
                    lockedPasswordOnlyVault(onTheLegacyKey = true, withAPbkdf2Check = true)
                },
                // The move off the legacy Keystore key is due. The encrypted export checks the
                // master password before it runs, and needs that check to fill the Secret Key
                // holder.
                Case("an older vault with a Secret Key", withASecretKey = true, moves = true) {
                    lockedVaultWithASecretKey(onTheLegacyKey = true)
                },
            )
            for (case in cases) {
                val what = "${case.what}: a password unlock while the vault is open"
                newDevice()
                val vaultKey = case.lockedVault()
                readyForTheMove()
                // A biometric unlock opens the vault without any upgrade, and its read of the Secret
                // Key fails, so the vault is open with an empty Secret Key holder (owner decision
                // D7-A).
                openWithAnEmptySecretKeyHolder()
                val heldKey = keyHolder.requireKey()
                val typed = password.toCharArray()

                val result = repo.unlockWithPassword(typed)

                assertOpened(what, result, vaultKey, case.withASecretKey)
                assertSame("$what: the vault must keep the key object it held", heldKey, keyHolder.requireKey())
                if (!case.withASecretKey) {
                    // KDF_LEGACY_ARGON2ID is the code the upgrade saves for an Argon2id check.
                    assertEquals(
                        "$what: the password check upgrade must still be saved",
                        KDF_LEGACY_ARGON2ID,
                        prefs.onDisk()[SP_KDF_VERSION],
                    )
                }
                assertEquals(
                    "$what: the move to the upgraded Keystore key must still be saved",
                    case.moves,
                    prefs.onDisk()[SP_KEYSTORE_UPGRADED],
                )
                assertEquals(
                    "$what: with the upgraded Keystore key that it made",
                    if (case.moves) listOf(KEYSTORE_ALIAS_V1, KEYSTORE_ALIAS_V2) else listOf(KEYSTORE_ALIAS_V1),
                    crypto.keysCreated,
                )
                val handed = sync.handed.single()
                assertEquals("$what: the sync must get the password", password, String(handed.password))
                if (case.withASecretKey) {
                    assertArrayEquals("$what: and the Secret Key", secretKey, handed.secretKey)
                    assertTrue("$what: the Secret Key it read must be zeroed", skWrapper.unwrapped.single().isZeroed())
                } else {
                    assertNull("$what: and no Secret Key", handed.secretKey)
                }
                assertTrue("$what: the typed password must be zeroed", typed.isZeroed())
            }
        }

    @Test fun a_pin_or_biometric_unlock_while_the_vault_is_open_fills_the_secret_key_holder() = runBlocking {
        for (unlock in Unlock.entries) {
            val what = "a ${unlock.label} while the vault is open"
            newDevice()
            // With the PIN check of older versions, which only a PIN unlock upgrades.
            val vaultKey = lockedVaultWithAPin(withAPbkdf2Pin = true)
            openWithAnEmptySecretKeyHolder()
            val heldKey = keyHolder.requireKey()

            val result = unlock.attempt()

            assertOpened(what, result, vaultKey, withASecretKey = true)
            assertSame("$what: the vault must keep the key object it held", heldKey, keyHolder.requireKey())
            assertEquals(
                "$what: the PIN check, which a PIN unlock still upgrades",
                if (unlock == Unlock.PIN) KDF_LEGACY_ARGON2ID else KDF_LEGACY_PBKDF2,
                prefs.onDisk()[SP_PIN_KDF_VERSION],
            )
            assertTrue("$what: the Secret Key it read must be zeroed", skWrapper.unwrapped.single().isZeroed())
        }
    }

    @Test fun a_lock_after_the_comparison_of_an_unlock_while_the_vault_is_open_stays_and_leaves_no_secret_key_held() =
        runBlocking {
            for (unlock in AnyUnlock.entries) {
                val what = "a ${unlock.label} while the vault is open"
                newDevice()
                if (unlock == AnyUnlock.PASSWORD) {
                    // On the legacy Keystore key and ready for the move, the password unlock
                    // moves the vault to the upgraded key after it compared the stored copies
                    // with the key held and before it fills the Secret Key holder. The lock
                    // comes as the move makes its Keystore key.
                    lockedVaultWithASecretKey(onTheLegacyKey = true)
                    readyForTheMove()
                    assertTrue("$what: the first unlock", repo.unlockWithBiometric() is AppResult.Success)
                    crypto.onKeyGenerated = { lockDuringTheUnlock() }
                } else {
                    // A PIN or biometric unlock reads the Secret Key after that comparison: the
                    // lock comes during that read.
                    lockedVaultWithAPin()
                    assertTrue("$what: the first unlock", repo.unlockWithBiometric() is AppResult.Success)
                    skWrapper.onUnwrap = { lockDuringTheUnlock() }
                }
                assertTrue("$what: sanity, the first unlock filled the holder", skHolder.isPresent())

                val result = unlock.attempt()

                assertTrue("$what: expected success, got $result", result is AppResult.Success)
                assertFalse("$what: the lock must stay: the vault is not opened again", keyHolder.isUnlocked())
                assertFalse("$what: and no Secret Key may be held", skHolder.isPresent())
            }
        }

    @Test fun a_lock_before_the_comparison_of_an_unlock_while_the_vault_is_open_leaves_the_vault_open_again() =
        runBlocking {
            // The comparison comes after the password or PIN check. A lock while the check derives
            // its key leaves no key held at the comparison, so the unlock runs as on a locked vault
            // and opens it again, with the key of its stored copy. A biometric unlock has no step
            // before the comparison that a lock could fall in.
            for (unlock in listOf(AnyUnlock.PASSWORD, AnyUnlock.PIN)) {
                val what = "a ${unlock.label} while the vault is open"
                newDevice()
                val vaultKey = lockedVaultWithAPin()
                assertTrue("$what: the first unlock", repo.unlockWithBiometric() is AppResult.Success)
                val heldKey = keyHolder.requireKey()
                crypto.onDerivation = { lockDuringTheUnlock() }

                val result = unlock.attempt()

                assertOpened(what, result, vaultKey, withASecretKey = true)
                assertNotSame("$what: with a new key object, from its stored copy", heldKey, keyHolder.requireKey())
            }
        }

    @Test fun the_put_of_an_unlock_while_the_vault_is_open_clears_the_holder_when_a_lock_comes_during_it() {
        // The second of the two checks of the put (AuthRepositoryImpl.putInSecretKeyHolder). A
        // biometric unlock runs on the thread that calls it, so the test sees that thread wait for
        // the paused reader inside SecretKeyHolder.setBytes, after the first check found the vault
        // open. Then the vault is marked locked. A real lock clears the Secret Key holder first;
        // that clear is left out here, because it would wait for the paused reader too, and the
        // put replaces what the holder holds anyway.
        runBlocking {
            lockedVaultWithAPin()
            assertTrue("The first unlock", repo.unlockWithBiometric() is AppResult.Success)
        }
        val pausedReader = PausedReader()
        val result = try {
            val unlock = FutureTask(Callable { runBlocking { repo.unlockWithBiometric() } })
            val unlocker = Thread(unlock, "unlocker").apply { start() }
            assertEquals(
                "The unlock must find the vault open and wait for the reader to put the Secret Key in",
                Thread.State.BLOCKED,
                awaitBlockedInThePutOrTerminated(unlocker),
            )
            keyHolder.lock()
            pausedReader.resume()
            unlock.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            pausedReader.resume()
        }

        assertTrue("Expected success, got $result", result is AppResult.Success)
        assertFalse("The lock must stay", keyHolder.isUnlocked())
        assertFalse("and no Secret Key may be held", skHolder.isPresent())
    }

    @Test fun the_put_of_an_unlock_while_the_vault_is_open_puts_nothing_in_once_the_vault_is_locked() {
        // The first of the two checks of the put (AuthRepositoryImpl.putInSecretKeyHolder). The
        // holder cannot show a Secret Key that was put in and cleared again at once; here a put
        // would wait for the paused reader, and the test would see that. The vault is marked locked
        // while the unlock reads the Secret Key, after its comparison and before its put. A real
        // lock clears the Secret Key holder first; that clear is left out here, because it would
        // wait for the paused reader, so the holder still holds another Secret Key, which shows
        // that nothing was put in.
        runBlocking {
            lockedVaultWithAPin()
            assertTrue("The first unlock", repo.unlockWithBiometric() is AppResult.Success)
        }
        skHolder.setBytes(otherSecretKey)
        skWrapper.onUnwrap = { keyHolder.lock() }
        val pausedReader = PausedReader()
        val unlock = FutureTask(Callable { runBlocking { repo.unlockWithBiometric() } })
        val unlockerState = try {
            val unlocker = Thread(unlock, "unlocker").apply { start() }
            awaitBlockedInThePutOrTerminated(unlocker)
        } finally {
            pausedReader.resume()
        }

        assertEquals("With the vault locked, nothing may be put in the holder", Thread.State.TERMINATED, unlockerState)
        val result = unlock.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertTrue("Expected success, got $result", result is AppResult.Success)
        assertFalse("The lock must stay", keyHolder.isUnlocked())
        skHolder.withBytes { assertArrayEquals("The holder must be left as it was", otherSecretKey, it) }
    }

    @Test fun an_unlock_of_a_locked_vault_still_opens_it_with_the_key_of_its_stored_copy() = runBlocking {
        for (unlock in AnyUnlock.entries) {
            newDevice()
            val vaultKey = lockedVaultWithAPin()

            val result = unlock.attempt()

            assertOpened("a ${unlock.label} of a locked vault", result, vaultKey, withASecretKey = true)
        }
    }

    // -- Only a wrong password or PIN is a wrong credential (R11) ------------------

    @Test fun a_wrong_password_fails_each_password_check_as_a_wrong_master_password() = runBlocking {
        class Case(val what: String, val lockedVault: suspend () -> Unit)
        val cases = listOf(
            Case("password-only vault") { lockedPasswordOnlyVault() },
            Case("vault with a Secret Key") { lockedVaultWithASecretKey() },
            Case("vault with the password check of older versions") { lockedPasswordOnlyVault(withAPbkdf2Check = true) },
        )
        for (case in cases) {
            newDevice()
            case.lockedVault()
            val checks = listOf(
                Check("unlock") { repo.unlockWithPassword(wrongPassword.toCharArray()) },
                Check("password check") { repo.verifyMasterPassword(wrongPassword.toCharArray()) },
                Check("password change") { repo.changePassword(wrongPassword.toCharArray(), newPassword.toCharArray()) },
            )

            for (check in checks) {
                assertWrongCredential(
                    "${case.what}, ${check.what}",
                    check.attempt(),
                    AuthFailure.WrongMasterPassword::class.java,
                    wrongPasswordText,
                )
            }
            assertFalse("${case.what}: the vault must stay locked", keyHolder.isUnlocked())
            val right = repo.unlockWithPassword(password.toCharArray())
            assertTrue("${case.what}: the right password must still open it, got $right", right is AppResult.Success)
        }
    }

    @Test fun a_wrong_pin_fails_each_pin_check_as_a_wrong_pin() = runBlocking {
        for (withAPbkdf2Pin in listOf(false, true)) {
            val what = if (withAPbkdf2Pin) "PIN check of older versions" else "PIN check"
            newDevice()
            lockedVaultWithAPin(withAPbkdf2Pin = withAPbkdf2Pin)
            val checks = listOf(
                Check("unlock") { repo.unlockWithPin(wrongPin.toCharArray()) },
                Check("check") { repo.verifyPin(wrongPin.toCharArray()) },
            )

            for (check in checks) {
                assertWrongCredential("$what, ${check.what}", check.attempt(), AuthFailure.WrongPin::class.java, wrongPinText)
            }
            assertFalse("$what: the vault must stay locked", keyHolder.isUnlocked())
            val right = repo.unlockWithPin(pin.toCharArray())
            assertTrue("$what: the right PIN must still open it, got $right", right is AppResult.Success)
        }
    }

    @Test fun a_failure_after_the_right_password_or_pin_matched_is_not_a_wrong_credential() = runBlocking {
        lockedVaultWithAPin()
        assertTrue(prefs.edit().remove(SP_VK_PW_COPY).remove(SP_VK_PW_SINCE).commit())
        crypto.loseAlias(KEYSTORE_ALIAS_V2)
        val lostKeyText = "V2 Keystore key not found - vault may need repair"
        val unlocks = listOf(
            Check("password unlock") { repo.unlockWithPassword(password.toCharArray()) },
            Check("PIN unlock") { repo.unlockWithPin(pin.toCharArray()) },
        )
        for (unlock in unlocks) {
            assertNotAWrongCredential("${unlock.what}, the stored copies are lost", unlock.attempt(), lostKeyText)
            assertFalse("${unlock.what}: the vault must stay locked", keyHolder.isUnlocked())
        }

        // The vault is open with another key than the one its stored copy opens to (R10).
        newDevice()
        val held = openWithAnotherKey(lockedVaultWithAPin())
        for (unlock in unlocks) {
            assertNotAWrongCredential("${unlock.what}, the vault is open with another key", unlock.attempt(), storedCopyMismatchText)
            assertSame("${unlock.what}: the vault must stay open with the key it holds", held, keyHolder.requireKey())
        }
    }

    @Test fun a_failure_before_the_comparison_is_not_a_wrong_credential_even_for_a_wrong_guess() = runBlocking {
        class Case(val what: String, val text: String, val check: Check, val damage: () -> Unit)
        val unlockWithPassword = Check("password unlock") { repo.unlockWithPassword(wrongPassword.toCharArray()) }
        val checkPassword = Check("password check") { repo.verifyMasterPassword(wrongPassword.toCharArray()) }
        val unlockWithPin = Check("PIN unlock") { repo.unlockWithPin(wrongPin.toCharArray()) }
        val checkPin = Check("PIN check") { repo.verifyPin(wrongPin.toCharArray()) }
        val noPasswordCheck = { assertTrue(prefs.edit().remove(SP_PASSWORD_VERIFIER).commit()) }
        val noPinCheck = { assertTrue(prefs.edit().remove(SP_PIN_HASH).commit()) }
        val unreadableSecretKey = { skWrapper.onUnwrap = { throw IllegalStateException("Keystore unavailable") } }
        val readOnly = AuthFailure.AuthStateReadOnly().message!!
        val cases = listOf(
            Case("no password check is stored", "No verifier stored", unlockWithPassword, noPasswordCheck),
            Case("no password check is stored", "No verifier stored", checkPassword, noPasswordCheck),
            Case("the Secret Key cannot be read", "Keystore unavailable", unlockWithPassword, unreadableSecretKey),
            Case("the Secret Key cannot be read", "Keystore unavailable", checkPassword, unreadableSecretKey),
            Case("no PIN check is stored", pinUnavailableText, unlockWithPin, noPinCheck),
            Case("no PIN check is stored", "PIN hash missing", checkPin, noPinCheck),
        ) + listOf(unlockWithPassword, checkPassword, unlockWithPin, checkPin).map {
            Case("the auth store failed closed", readOnly, it) { failClosed() }
        }
        for (case in cases) {
            val what = "${case.check.what}, ${case.what}"
            newDevice()
            lockedVaultWithAPin()
            case.damage()

            assertNotAWrongCredential(what, case.check.attempt(), case.text)
            assertFalse("$what: the vault must stay locked", keyHolder.isUnlocked())
        }
    }

    @Test fun a_stored_check_that_the_right_password_or_pin_opens_to_another_text_fails_as_a_wrong_one() = runBlocking {
        lockedPasswordOnlyVault()
        usePbkdf2PasswordCheck(text = "NOT_VALID")
        val passwordChecks = listOf(
            Check("unlock") { repo.unlockWithPassword(password.toCharArray()) },
            Check("password check") { repo.verifyMasterPassword(password.toCharArray()) },
            Check("password change") { repo.changePassword(password.toCharArray(), newPassword.toCharArray()) },
        )
        for (check in passwordChecks) {
            assertWrongCredential(
                "the right password, ${check.what}",
                check.attempt(),
                AuthFailure.WrongMasterPassword::class.java,
                wrongPasswordText,
            )
        }
        assertFalse("The right password must not open the vault", keyHolder.isUnlocked())

        newDevice()
        lockedVaultWithAPin()
        usePbkdf2PinCheck(text = "NOT_PIN_VALID")
        val pinChecks = listOf(
            Check("unlock") { repo.unlockWithPin(pin.toCharArray()) },
            Check("check") { repo.verifyPin(pin.toCharArray()) },
        )
        for (check in pinChecks) {
            assertWrongCredential("the right PIN, ${check.what}", check.attempt(), AuthFailure.WrongPin::class.java, wrongPinText)
        }
        assertFalse("The right PIN must not open the vault", keyHolder.isUnlocked())
    }

    // -- Helpers -----------------------------------------------------------------

    /** A password or PIN check of the repository, and what it is called in a test message. */
    private class Check(val what: String, val attempt: suspend () -> AppResult<Unit>)

    /** The check failed as a wrong password or PIN: with a failure of [type], and [text]. */
    private fun assertWrongCredential(what: String, result: AppResult<Unit>, type: Class<out AuthFailure>, text: String) {
        assertTrue("$what: expected an error, got $result", result is AppResult.Error)
        val failure = (result as AppResult.Error).exception
        assertTrue("$what: expected ${type.simpleName}, got $failure", type.isInstance(failure))
        assertTrue("$what: it must be a wrong credential", failure.isWrongCredential())
        assertEquals("$what: the text", text, result.message)
    }

    /** The check failed with [text], and not as a wrong password or PIN. */
    private fun assertNotAWrongCredential(what: String, result: AppResult<Unit>, text: String) {
        assertTrue("$what: expected an error, got $result", result is AppResult.Error)
        val failure = (result as AppResult.Error).exception
        assertFalse("$what: it must not be a wrong credential, got $failure", failure.isWrongCredential())
        assertEquals("$what: the text", text, result.message)
    }

    /** Fails one save and its undo, as a full disk could; [guard] then fails closed and refuses every check. */
    private fun failClosed() {
        prefs.failNextCommit()
        prefs.throwOnNextCommit(IllegalStateException("simulated write error"))
        assertFalse(guard.commit(AuthChanges().putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, 1L)))
        assertTrue(guard.failedClosed)
    }

    /**
     * Signs up a vault with a Secret Key through the repository, locks it and returns its
     * vault key. With [onTheLegacyKey] the vault is on the legacy Keystore key, as sign-up
     * leaves it on a phone that cannot make the upgraded key; the phone can make that key
     * afterwards, so a password unlock moves the vault to it once [readyForTheMove] has run.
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

    /**
     * Readies a vault on the legacy Keystore key for the move to the upgraded key at its next
     * password unlock: biometric unlock on, and a later boot than the save of its password
     * copy.
     */
    private suspend fun readyForTheMove() {
        dataStore.edit { it[KEY_BIOMETRIC_ENABLED] = true }
        bootStamp.stamp = "8:1000"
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

    /**
     * Swaps the password check for the PBKDF2 one that older versions saved. [text] is what
     * it holds: any other than "VALID" makes a check that only other code could have saved.
     */
    private fun usePbkdf2PasswordCheck(text: String = "VALID") {
        val salt = crypto.generateSalt()
        val key = crypto.deriveKeyFromPassword(password.toCharArray(), salt)
        assertTrue(
            prefs.edit()
                .putString(SP_PASSWORD_VERIFIER, verifier(salt, key, text))
                .putInt(SP_KDF_VERSION, KDF_LEGACY_PBKDF2)
                .commit(),
        )
    }

    /**
     * Swaps the PIN check for the PBKDF2 one that older versions saved. [text] is what it
     * holds: any other than "PIN_VALID" makes a check that only other code could have saved.
     */
    private fun usePbkdf2PinCheck(text: String = "PIN_VALID") {
        val salt = crypto.generateSalt()
        val sealed = crypto.encryptString(text, crypto.deriveKeyFromPassword(pin.toCharArray(), salt))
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

    private fun verifier(salt: ByteArray, key: SecretKey, text: String = "VALID"): String {
        val sealed = crypto.encryptString(text, key)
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

    private suspend fun AnyUnlock.attempt(): AppResult<Unit> = when (this) {
        AnyUnlock.PASSWORD -> repo.unlockWithPassword(password.toCharArray())
        AnyUnlock.PIN -> repo.unlockWithPin(pin.toCharArray())
        AnyUnlock.BIOMETRIC -> repo.unlockWithBiometric()
    }

    /**
     * Opens the locked vault with another key than the one its stored vault key opens to,
     * [storedVaultKey], as a stored copy that went wrong would leave it, and puts another Secret
     * Key than the vault's in the Secret Key holder. Returns the key that the vault then holds.
     */
    private fun openWithAnotherKey(storedVaultKey: ByteArray): SecretKey {
        val other = SecretKeySpec(ByteArray(storedVaultKey.size) { (storedVaultKey[it] + 1).toByte() }, "AES")
        keyHolder.setKey(other)
        skHolder.setBytes(otherSecretKey)
        return other
    }

    /**
     * Opens the locked vault with a biometric unlock, which makes no upgrade and whose read of the
     * Secret Key fails, so the Secret Key holder stays empty. What the doubles saw is then forgotten.
     */
    private suspend fun openWithAnEmptySecretKeyHolder() {
        skWrapper.onUnwrap = { throw IllegalStateException("Keystore unavailable") }
        assertTrue("The opening unlock", repo.unlockWithBiometric() is AppResult.Success)
        skWrapper.onUnwrap = null
        assertTrue("The vault must be open", keyHolder.isUnlocked())
        assertFalse("with no Secret Key held", skHolder.isPresent())
        skWrapper.unwrapped.clear()
        sync.handed.clear()
    }

    /**
     * Locks the vault from inside a double, on the thread of the unlock that called the double,
     * while that unlock holds the auth lock. lock() does not wait for the auth lock, as when an
     * auto-lock fires during an unlock.
     */
    private fun lockDuringTheUnlock() {
        runBlocking { assertTrue("The lock", repo.lock() is AppResult.Success) }
    }

    /**
     * A reader of the Secret Key holder, paused on a thread of its own between its read of the
     * Secret Key held and its copy: it holds the holder's monitor until [resume], so a put into
     * the holder waits for it there, and the test sees that wait as the putting thread being
     * BLOCKED. Only this one reader pauses. The holder must hold a Secret Key, or the reader would
     * find none to copy.
     */
    private inner class PausedReader {
        private val paused = CountDownLatch(1)
        private val resumed = CountDownLatch(1)

        init {
            check(skHolder.isPresent()) { "The Secret Key holder holds no Secret Key for the reader" }
            betweenReadAndCopy = {
                betweenReadAndCopy = {}
                paused.countDown()
                assertTrue("The reader was never resumed", resumed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            }
            Thread({ skHolder.withBytesOrNull { it.copyOf() } }, "reader").start()
            assertTrue("The reader never reached its copy", paused.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        }

        fun resume() = resumed.countDown()
    }

    /**
     * Waits until [thread] is blocked in SecretKeyHolder.setBytes, waiting for the holder's
     * monitor, or has finished, and returns which. How long either takes does not matter: a thread
     * that waits to enter a synchronized block stays BLOCKED until the monitor is free, and the
     * paused reader holds it. A finished thread is joined first, so what it did is seen by the
     * caller.
     */
    private fun awaitBlockedInThePutOrTerminated(thread: Thread): Thread.State {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        while (true) {
            if (thread.state == Thread.State.TERMINATED) {
                thread.join()
                return Thread.State.TERMINATED
            }
            val inThePut = thread.stackTrace.any {
                it.className == SecretKeyHolder::class.java.name && it.methodName == "setBytes"
            }
            if (thread.state == Thread.State.BLOCKED && inThePut) return Thread.State.BLOCKED
            check(System.nanoTime() < deadline) { "${thread.name} neither waited in the put nor finished" }
            Thread.sleep(1)
        }
    }

    /**
     * The key holder's own copy of the bytes of the key it holds, which setKey zeroes before it
     * puts a new key in. Private to the holder, so read by reflection, as
     * VaultKeyHolderLockOrderTest does.
     */
    private fun heldKeyBytes(): ByteArray? =
        VaultKeyHolder::class.java.getDeclaredField("_keyBytes")
            .apply { isAccessible = true }
            .get(keyHolder) as ByteArray?

    private fun deviceState() = DeviceState(
        memory = prefs.all,
        disk = prefs.onDisk(),
        saves = prefs.commitCount,
        keysCreated = crypto.keysCreated,
        logs = repositoryLogs().size,
        secretKeyAliasCalls = skWrapper.keystoreCalls.size,
        heldKeyBytes = heldKeyBytes()?.copyOf(),
        heldSecretKey = skHolder.withBytesOrNull { it.copyOf() },
    )

    /**
     * The unlock failed with StoredCopyMismatch and changed nothing since [before]: the vault is
     * still open with [heldKey], and the key holder keeps its copy of that key's bytes; the auth
     * store holds what it held, in memory and on disk, and no save was made; no Keystore key was
     * created or deleted; the Secret Key holder holds what it held; and no sync was asked for.
     * Robolectric has no AndroidKeyStore, so a vault Keystore key delete fails there and the
     * repository logs it: that the repository logged nothing shows that none was tried
     * (AuthRepositoryImplKeystoreKeyTest checks that such a delete does show in the log).
     */
    private fun assertStoppedByTheMismatch(
        what: String,
        result: AppResult<Unit>,
        heldKey: SecretKey,
        before: DeviceState,
    ) {
        assertTrue("$what: expected an error, got $result", result is AppResult.Error)
        val error = result as AppResult.Error
        assertTrue("$what: the failure, got ${error.exception}", error.exception is AuthFailure.StoredCopyMismatch)
        assertEquals("$what: the text", storedCopyMismatchText, error.message)
        assertTrue("$what: the vault must stay open", keyHolder.isUnlocked())
        assertSame("$what: with the key object it held", heldKey, keyHolder.requireKey())
        assertArrayEquals("$what: whose bytes the key holder keeps", before.heldKeyBytes, heldKeyBytes())
        assertEquals("$what: nothing may be saved", before.saves, prefs.commitCount)
        assertEquals("$what: the auth store must stay as it was in memory", before.memory, prefs.all)
        assertEquals("$what: and on disk", before.disk, prefs.onDisk())
        assertFalse("$what: the guard must not latch", guard.latched)
        assertEquals("$what: no Keystore key may be created", before.keysCreated, crypto.keysCreated)
        assertEquals(
            "$what: no Secret Key alias may be deleted",
            before.secretKeyAliasCalls,
            skWrapper.keystoreCalls.size,
        )
        assertEquals(
            "$what: nothing may be logged, so no vault Keystore key was deleted",
            emptyList<Pair<String, Throwable?>>(),
            repositoryLogs().drop(before.logs),
        )
        assertArrayEquals(
            "$what: the Secret Key holder must keep what it held",
            before.heldSecretKey,
            skHolder.withBytesOrNull { it.copyOf() },
        )
        assertTrue("$what: no sync may be asked for", sync.handed.isEmpty())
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
        bootStamp = FakeBootStamp(context)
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
        skHolder = SecretKeyHolder(betweenReadAndCopy = { betweenReadAndCopy() })
        sync = KeepingSync()
        val appScope = newScope()
        repo = AuthRepositoryImpl(
            dataStore = dataStore,
            authPrefs = prefs,
            guard = guard,
            crypto = crypto,
            vaultKeyCopies = vaultKeyCopiesOn(prefs, crypto),
            bootStamp = bootStamp,
            keyHolder = keyHolder,
            vaultVersionTracker = VaultVersionTracker(dataStore),
            syncEngine = sync,
            kdfMigrator = KdfMigrator(
                prefs, crypto, FixedCapacity(context), skWrapper, guard,
                vaultKeyCopiesOn(prefs, crypto), keyHolder, bootStamp,
            ),
            secretKeyWrapper = skWrapper,
            secretKeyHolder = skHolder,
            appScope = appScope,
        )
        appScope.coroutineContext.job.children.toList().forEach { it.join() }
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    private companion object {
        /** How long a step that must happen may take before the test fails rather than hangs. */
        const val TIMEOUT_SECONDS = 10L
    }
}
