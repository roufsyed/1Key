package com.roufsyed.onekey.core.security

import android.app.Application
import android.content.Context
import android.util.Base64
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.isWrongCredential
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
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
import javax.crypto.spec.SecretKeySpec

/**
 * Which failures of [KdfMigrator]'s password check are a wrong master password (rule R11 of the
 * password-locked key plan). A password that does not open the stored password check fails a
 * strength change and each Secret Key change with [AuthFailure.WrongMasterPassword], the one
 * failure that the view models count. The right password never does, unless the stored check
 * opens to another text than the one 1Key seals in it. A check that fails before
 * it compares the password fails with a failure of its own, whether the password typed was
 * right or not.
 *
 * Runs the real migrator on [SimulatedDiskPrefs]. [TestCrypto] stands in for Argon2id, and
 * [InMemorySkWrapper] for the Keystore wrap of the Secret Key.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KdfMigratorWrongPasswordTest {

    private lateinit var context: Context

    // One device; newDevice() replaces them all.
    private lateinit var prefs: SimulatedDiskPrefs
    private lateinit var crypto: TestCrypto
    private lateinit var guard: AuthStoreGuard
    private lateinit var skWrapper: InMemorySkWrapper

    private val password = "correct horse battery"
    private val wrongPassword = "not the password"
    private val wrongPasswordText = "Incorrect master password. Please try again."
    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 3 + 7).toByte() }
    private val newSecretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 5 + 1).toByte() }
    private val customParams = KdfParams(mCostKiB = 96 * 1024, tCost = 3, parallelism = 1)

    /** A change that checks the master password first, and whether the vault it needs has a Secret Key. */
    private enum class Change(val label: String, val withASecretKey: Boolean) {
        STRENGTH("strength change", withASecretKey = false),
        STRENGTH_WITH_A_SECRET_KEY("strength change of a vault with a Secret Key", withASecretKey = true),
        ENABLE("Secret Key enable", withASecretKey = false),
        ROTATE("Secret Key rotate", withASecretKey = true),
        DISABLE("Secret Key disable", withASecretKey = true),
    }

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
    }

    @Test fun a_wrong_password_fails_each_change_as_a_wrong_master_password_and_saves_nothing() = runBlocking {
        for (change in Change.entries) {
            newDevice(withASecretKey = change.withASecretKey)
            val before = prefs.all

            val result = change.run(wrongPassword)

            assertWrongPassword(change.label, result, before)
        }
    }

    @Test fun a_check_that_the_right_password_opens_to_another_text_fails_as_a_wrong_master_password() = runBlocking {
        for (change in Change.entries) {
            newDevice(withASecretKey = change.withASecretKey, checkText = "NOT_VALID")
            val before = prefs.all

            val result = change.run(password)

            assertWrongPassword("${change.label}, the right password", result, before)
        }
    }

    @Test fun the_right_password_passes_the_check_of_each_change() = runBlocking {
        for (change in Change.entries) {
            newDevice(withASecretKey = change.withASecretKey)

            val result = change.run(password)

            assertTrue("${change.label}: expected success, got $result", result is AppResult.Success)
        }
    }

    @Test fun a_check_that_fails_before_it_compares_the_password_is_not_a_wrong_password() = runBlocking {
        class Case(val what: String, val text: String, val withASecretKey: Boolean, val damage: () -> Unit)
        val cases = listOf(
            Case("no password check is stored", "No master password is set up.", withASecretKey = false) {
                assertTrue(prefs.edit().remove(SP_PASSWORD_VERIFIER).commit())
            },
            Case(
                "the password check is damaged",
                "Stored verifier data is corrupted. Try resetting the vault.",
                withASecretKey = false,
            ) {
                assertTrue(prefs.edit().putString(SP_PASSWORD_VERIFIER, "only_one_part").commit())
            },
            Case(
                "the Secret Key cannot be read",
                "Could not read Secret Key from this device's secure storage.",
                withASecretKey = true,
            ) {
                skWrapper.onUnwrap = { throw IllegalStateException("Keystore unavailable") }
            },
            Case("the guard is latched", AuthFailure.AuthStateReadOnly().message!!, withASecretKey = false) {
                latch()
            },
        )
        for (case in cases) {
            for (change in Change.entries.filter { it.withASecretKey == case.withASecretKey }) {
                for (typed in listOf(wrongPassword, password)) {
                    val what = "${change.label}, ${case.what}, the ${if (typed == password) "right" else "wrong"} password"
                    newDevice(withASecretKey = case.withASecretKey)
                    case.damage()

                    val result = change.run(typed)

                    assertTrue("$what: expected an error, got $result", result is AppResult.Error)
                    val failure = (result as AppResult.Error).exception
                    assertFalse("$what: it must not be a wrong credential, got $failure", failure.isWrongCredential())
                    assertEquals("$what: the text", case.text, result.message)
                }
            }
        }
    }

    // -- Helpers -----------------------------------------------------------------

    /** The change failed as a wrong master password, with its text, and saved nothing since [before]. */
    private fun assertWrongPassword(what: String, result: AppResult<Unit>, before: Map<String, *>) {
        assertTrue("$what: expected an error, got $result", result is AppResult.Error)
        val failure = (result as AppResult.Error).exception
        assertTrue("$what: expected WrongMasterPassword, got $failure", failure is AuthFailure.WrongMasterPassword)
        assertTrue("$what: it must be a wrong credential", failure.isWrongCredential())
        assertEquals("$what: the text", wrongPasswordText, result.message)
        assertEquals("$what: nothing may be saved", before, prefs.all)
    }

    /** Runs this change on a migrator of the current device, with [typed] as the master password. */
    private suspend fun Change.run(typed: String): AppResult<Unit> {
        val migrator = KdfMigrator(
            prefs, crypto, FixedCapacity(context), skWrapper, guard,
            vaultKeyCopiesOn(prefs, crypto), VaultKeyHolder(), FakeBootStamp(context),
        )
        val typedPassword = typed.toCharArray()
        return when (this) {
            Change.STRENGTH, Change.STRENGTH_WITH_A_SECRET_KEY ->
                migrator.migrateTo(customParams, KdfPreset.CUSTOM, typedPassword)
            Change.ENABLE ->
                migrator.runSecretKeyTransition(typedPassword, SecretKeyTransition.Enable(newSecretKey.copyOf()))
            Change.ROTATE ->
                migrator.runSecretKeyTransition(typedPassword, SecretKeyTransition.Rotate(newSecretKey.copyOf()))
            Change.DISABLE ->
                migrator.runSecretKeyTransition(typedPassword, SecretKeyTransition.Disable)
        }
    }

    /**
     * A new device with a vault whose password check [password] opens, at the Standard strength,
     * and a quick copy of its vault key, from which a strength change seals the password copy.
     * With [withASecretKey] the check mixes in [secretKey], which the wrapper double holds.
     * [checkText] is what the check holds: any other than "VALID" makes a check that only other
     * code could have saved.
     */
    private fun newDevice(withASecretKey: Boolean, checkText: String = "VALID") {
        prefs = SimulatedDiskPrefs()
        crypto = TestCrypto()
        guard = AuthStoreGuard(prefs)
        skWrapper = InMemorySkWrapper(prefs, guard)
        val salt = crypto.generateSalt()
        val params = KdfPreset.STANDARD.toKdfParams()
        val key = if (withASecretKey) {
            crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(password.toCharArray(), secretKey, salt, params)
        } else {
            crypto.deriveKeyFromPasswordArgon2id(password.toCharArray(), salt, params)
        }
        val sealed = crypto.encryptString(checkText, key)
        val verifier = listOf(salt, sealed.ciphertext, sealed.iv)
            .joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }
        val quickCopy = crypto.wrapKey(SecretKeySpec(ByteArray(32) { 9 }, "AES"), crypto.createUpgradedKeystoreKey())
        val vault = prefs.edit()
            .putString(SP_PASSWORD_VERIFIER, verifier)
            .putInt(SP_KDF_VERSION, KDF_V3_STANDARD)
            .putString(SP_WRAPPED_KEY_CT_V2, Base64.encodeToString(quickCopy.ciphertext, Base64.NO_WRAP))
            .putString(SP_WRAPPED_KEY_IV_V2, Base64.encodeToString(quickCopy.iv, Base64.NO_WRAP))
            .putBoolean(SP_KEYSTORE_UPGRADED, true)
        if (withASecretKey) {
            // The stand-in wrap keeps the Secret Key it was given; unwrap() returns it.
            vault.putBoolean(SP_SECRET_KEY_ENABLED, true)
                .putString(SP_SECRET_KEY_WRAPPED, skWrapper.wrap(secretKey, 1))
                .putInt(SP_SK_ACTIVE_ALIAS_VERSION, 1)
        }
        assertTrue("The vault must reach the disk", vault.commit())
    }

    /** Fails one save; [guard] then latches and refuses every change until a restart. */
    private fun latch() {
        prefs.failNextCommit()
        assertFalse(guard.commit(AuthChanges().putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, 1L)))
        assertTrue(guard.latched)
    }
}
