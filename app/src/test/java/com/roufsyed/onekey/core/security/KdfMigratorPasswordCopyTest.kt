package com.roufsyed.onekey.core.security

import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.roufsyed.onekey.core.data.repository.AuthRepositoryImpl
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.isWrongCredential
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.InMemorySkWrapper.KeystoreCall
import com.roufsyed.onekey.testing.NoSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * The strength change ([KdfMigrator.migrateTo]) with the two stored copies of the vault key: the
 * password copy (vk_pw_copy), opened with K from the master password and, when the vault has one,
 * the Secret Key; and the quick copy, opened with a Keystore key. The change checks the
 * password first, with its one read of the Secret Key, then takes the vault key from the password
 * copy, else the quick copy, else the key held, and stops with nothing staged when any two of
 * these disagree or none is there. Phase 1 then stages the new password check and a new password
 * copy, both from one derivation of K at the new strength, Phase 1c reads both back and opens
 * them, and Phase 2 moves both, with the boot stamp of that save (vk_pw_since) when the vault key
 * did not come from the password copy, and removes every staged key. When the change stops after
 * Phase 1, recovery removes them all at the next start. After a change, the master password opens
 * the vault through the password copy alone, at the new strength.
 *
 * A Secret Key change ([KdfMigrator.runSecretKeyTransition]), turning it on, off or replacing it,
 * seals the password copy again in the same way: it takes the vault key by the same rule, with K
 * of the old check, seals a new password copy under K of the new check, at the strength that the
 * store keeps, stages it in the save that stages the new check, reads it back and opens it in
 * Phase 1g, and moves it in Phase 2, with the boot stamp only when the vault key did not come from
 * the password copy. After a change, the master password with the new Secret Key, or with none
 * once it is off, opens the vault through the password copy alone, and the old one does not.
 *
 * Runs the real migrator, repository and [VaultKeyCopies] on [SimulatedDiskPrefs], which keeps
 * memory and disk apart and counts the saves, with [StrengthCrypto], a [TestCrypto] whose K
 * depends on the Argon2id parameters, for the Keystore keys and Argon2id, [InMemorySkWrapper] for
 * the Secret Key wrap and [FakeBootStamp] for the boot stamps. Each vault is stored the way the
 * version of 1Key that made it left it, and 1Key is then started on it. A restart of the phone is
 * a higher boot count and a clock that starts again, and it starts 1Key anew.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KdfMigratorPasswordCopyTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private val scopes = mutableListOf<CoroutineScope>()
    private var devices = 0

    // One device; newDevice() replaces them all.
    private lateinit var prefs: SimulatedDiskPrefs
    private lateinit var crypto: StrengthCrypto
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var bootStamp: FakeBootStamp

    /** The Secret Key that the Keystore of the device keeps wrapped, across restarts; null when none. */
    private var keystoreSecretKey: ByteArray? = null

    // One process on that device; startProcess() replaces them all.
    private lateinit var guard: AuthStoreGuard
    private lateinit var skWrapper: InMemorySkWrapper
    private lateinit var copies: VaultKeyCopies
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var skHolder: SecretKeyHolder
    private lateinit var migrator: KdfMigrator
    private lateinit var repo: AuthRepositoryImpl

    private val password = "correct horse battery"
    private val wrongPassword = "correct horse battery staple"
    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 7 + 3).toByte() }

    /** The Secret Key that turning the Secret Key on, or replacing it, puts in place. */
    private val newSecretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 11 + 5).toByte() }

    /** Which pairs of the quick copy a stored vault has. */
    private enum class Quick(val label: String) {
        NONE("no quick copy"),
        V1("the quick copy on the legacy Keystore key"),
        V2("the quick copy on the upgraded Keystore key"),
    }

    /**
     * A vault as a version of 1Key left it in the auth store.
     *
     * @property kdfVersion the stored kdf_version. [KDF_LEGACY_PBKDF2] is the PBKDF2 check of the
     *   oldest versions, which never comes with a Secret Key or a password copy;
     *   [KDF_V3_CUSTOM] comes with the custom values of [CUSTOM_PARAMS].
     * @property withPasswordCopy whether the vault has a password copy, with the boot stamp of
     *   the moment it is stored. Vaults made before the password copy have none.
     */
    private data class Vault(
        val kdfVersion: Int = KDF_V3_STANDARD,
        val withSecretKey: Boolean = false,
        val quick: Quick = Quick.V2,
        val withPasswordCopy: Boolean = true,
    ) {
        val label: String
            get() = "kdf_version $kdfVersion, " +
                (if (withSecretKey) "with a Secret Key, " else "without a Secret Key, ") +
                "${quick.label}, " +
                (if (withPasswordCopy) "with a password copy" else "without a password copy")
    }

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        runBlocking { newDevice() }
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    // -- Phase 1 stages, Phase 2 swaps --------------------------------------------------------

    @Test fun migrateTo_stagesThenSwaps() = runBlocking {
        // A locked vault with both copies, at the Standard strength, from an earlier boot.
        val vaultKey = storeVault(Vault())
        nextBoot()
        val oldK = kOf(password)
        val stored = prefs.onDisk()
        val staging = watchTheStagingSave()
        val before = seen()
        val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()

        assertSuccess("the change", changeStrength(KdfPreset.HARDENED))

        assertEquals(
            "Two derivations: the check of the password, and one K of the new strength for the check and the copy",
            derivations + 2,
            crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get(),
        )

        // Phase 1 staged the new check and the new password copy, and moved nothing.
        val staged = checkNotNull(staging.get()) { "No save staged a password copy" }
        assertEquals("Phase 1 adds the staged keys and changes nothing else", STAGED_KEYS, changedKeys(stored, staged))
        val newK = stagedK(staged)
        assertTrue(
            "The staged check opens with K of the new strength",
            checkOpens(staged.string(SP_KDF_PENDING_VERIFIER), newK),
        )
        assertCopyOpensTo("the staged password copy", staged.string(SP_KDF_PENDING_VK_PW_COPY), newK, vaultKey)

        // Phase 2 moved both, with the new kdf_version, and removed every staged key.
        val after = prefs.onDisk()
        assertEquals("Two saves: the one that stages and the one that swaps", before.saves + 2, prefs.commitCount)
        assertEquals(
            "The new check, its kdf_version and the new password copy",
            setOf(SP_PASSWORD_VERIFIER, SP_KDF_VERSION, SP_VK_PW_COPY),
            changedKeys(stored, after),
        )
        assertEquals("The check that Phase 1 staged", staged[SP_KDF_PENDING_VERIFIER], after[SP_PASSWORD_VERIFIER])
        assertEquals("The password copy that Phase 1 staged", staged[SP_KDF_PENDING_VK_PW_COPY], after[SP_VK_PW_COPY])
        assertEquals("The new strength", KDF_V3_HARDENED, after[SP_KDF_VERSION])
        assertEquals(
            "The vault key came from the password copy, so its boot stamp stays",
            stored[SP_VK_PW_SINCE],
            after[SP_VK_PW_SINCE],
        )
        assertEquals("Memory as the disk", after, prefs.all)
        assertNoKeystoreWork("the change", before)
        assertFalse("The change does not open the vault", keyHolder.isUnlocked())
        assertEquals(
            "K of the old strength opens the password copy no more",
            CopyOpen.Broken(clearly = true, BrokenReason.TAG),
            copies.openPasswordCopy(oldK),
        )

        // With the quick copy gone and no key held, the master password opens the vault through
        // the password copy alone, at the new strength.
        removeTheQuickCopy()
        assertOpened("the master password, through the password copy alone", unlock(password), vaultKey)
    }

    @Test fun migrateTo_deathAfterPhase1_rollsBack() = runBlocking {
        val vaultKey = storeVault(Vault())
        val stored = prefs.onDisk()
        val staging = watchTheStagingSave()
        assertSuccess("the change", changeStrength(KdfPreset.HARDENED))
        val staged = checkNotNull(staging.get()) { "No save staged a password copy" }
        assertEquals("Phase 1 staged the new password copy", STAGED_KEYS, changedKeys(stored, staged))

        // The process dies right after Phase 1 reached the disk. 1Key starts again on that disk,
        // and its recovery removes every staged key, the staged password copy among them.
        dieWithOnDisk(staged)

        assertEquals("No staged key is left", emptySet<String>(), prefs.onDisk().keys intersect STAGED_KEYS)
        assertEquals("The vault as it was stored", stored, prefs.onDisk())
        assertEquals("Memory as the disk", prefs.onDisk(), prefs.all)
        // The old strength and the old password copy still open the vault.
        assertTrue("The check opens with K of the old strength", checkOpens(kOf(password)))
        assertPasswordCopyOpensTo("the old password copy", vaultKey)
        removeTheQuickCopy()
        assertOpened("the master password, through the old password copy alone", unlock(password), vaultKey)
    }

    @Test fun migrateTo_phase2Fails_revertedThenRolledBack() = runBlocking {
        val vaultKey = storeVault(Vault())
        val stored = prefs.onDisk()
        failTheSaveAfterTheOneThatWrites(SP_KDF_PENDING_VK_PW_COPY)

        val result = changeStrength(KdfPreset.HARDENED)

        assertFailure(
            "the change",
            result,
            AuthFailure.AuthStorageWrite::class.java,
            "Could not change the encryption strength. Nothing was changed. Close 1Key completely and open it again.",
        )
        assertTrue("The guard latches", guard.latched)
        assertFalse("And put memory back", guard.failedClosed)
        // Memory holds the Phase 1 state again: the vault as it was, and every staged key.
        assertEquals("Memory: the vault and what Phase 1 staged", STAGED_KEYS, changedKeys(stored, prefs.all))
        assertEquals("The disk holds the same", prefs.all, prefs.onDisk())

        // The next start rolls the staged change back.
        restart()
        assertEquals("The vault as it was stored", stored, prefs.onDisk())
        assertEquals("Memory as the disk", prefs.onDisk(), prefs.all)
        assertTrue("The check opens with K of the old strength", checkOpens(kOf(password)))
        assertPasswordCopyOpensTo("the old password copy", vaultKey)
        removeTheQuickCopy()
        assertOpened("the master password, through the old password copy alone", unlock(password), vaultKey)
    }

    @Test fun migrateTo_legacy_writesFirstCopy() = runBlocking {
        // Edge case 45: vaults from before the password copy, locked: one with a PBKDF2 check on
        // the legacy Keystore key, and two with an Argon2id check on the upgraded one, at
        // kdf_version 1, which every sign-up stored, and at 30. The one at 30 also open, as a PIN
        // or biometric unlock leaves it: such an unlock opens the vault from the quick copy and
        // seals no password copy.
        class Case(val vault: Vault, val open: Boolean)
        val cases = listOf(
            Case(Vault(kdfVersion = KDF_LEGACY_PBKDF2, quick = Quick.V1, withPasswordCopy = false), open = false),
            Case(Vault(kdfVersion = KDF_LEGACY_ARGON2ID, withPasswordCopy = false), open = false),
            Case(Vault(withPasswordCopy = false), open = false),
            Case(Vault(withPasswordCopy = false), open = true),
        )
        for (case in cases) {
            val vault = case.vault
            val what = "${vault.label}, ${if (case.open) "open" else "locked"}"
            newDevice()
            val vaultKey = storeVault(vault)
            nextBoot()
            if (case.open) keyHolder.setKey(SecretKeySpec(vaultKey, "AES"))
            val held = if (case.open) keyHolder.requireKey() else null
            val stored = prefs.onDisk()
            val staging = watchTheStagingSave()
            val before = seen()

            assertSuccess(what, changeStrength(KdfPreset.HARDENED))

            val staged = checkNotNull(staging.get()) { "$what: no save staged a password copy" }
            assertEquals("$what: Phase 1 staged the first password copy", STAGED_KEYS, changedKeys(stored, staged))
            assertEquals(
                "$what: the new check, its kdf_version, the first password copy and its boot stamp",
                setOf(SP_PASSWORD_VERIFIER, SP_KDF_VERSION, SP_VK_PW_COPY, SP_VK_PW_SINCE),
                changedKeys(stored, prefs.onDisk()),
            )
            assertEquals("$what: the boot stamp of that save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
            assertTrue("$what: the new check opens with K of the new strength", checkOpens(kOf(password)))
            assertPasswordCopyOpensTo(what, vaultKey)
            assertEquals(
                "$what: the quick copy stays as it was",
                stored.filterKeys { it in QUICK_COPY_KEYS },
                quickCopyOnDisk(),
            )
            assertNoKeystoreWork(what, before)
            if (held == null) {
                assertFalse("$what: the change does not open the vault", keyHolder.isUnlocked())
            } else {
                assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
            }

            removeTheQuickCopy()
            assertOpened("$what: the master password, through the password copy alone", unlock(password), vaultKey)
        }
    }

    @Test fun migrateTo_secretKey_newCopyOpensOnlyWithThePasswordAndTheSecretKey() = runBlocking {
        val vaultKey = storeVault(Vault(withSecretKey = true))
        val oldK = kOf(password)
        val reads = skWrapper.unwrapped.size
        val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()

        assertSuccess("the change", changeStrength(KdfPreset.HARDENED))

        assertEquals("The Secret Key is read once", reads + 1, skWrapper.unwrapped.size)
        assertTrue("And zeroed", skWrapper.unwrapped.all { copy -> copy.all { it == 0.toByte() } })
        assertEquals(
            "Two derivations: the check of the password, and one K of the new strength for the check and the copy",
            derivations + 2,
            crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get(),
        )
        assertTrue("The new check opens with K from the password and the Secret Key", checkOpens(kOf(password)))
        assertFalse("Not without the Secret Key", checkOpens(kOf(password, withTheSecretKey = false)))
        assertPasswordCopyOpensTo("the new password copy", vaultKey)
        val tagFails = CopyOpen.Broken(clearly = true, BrokenReason.TAG)
        assertEquals(
            "Not with K from the password alone",
            tagFails,
            copies.openPasswordCopy(kOf(password, withTheSecretKey = false)),
        )
        assertEquals("Not with K of the old strength", tagFails, copies.openPasswordCopy(oldK))

        removeTheQuickCopy()
        assertOpened(
            "the master password, through the password copy alone",
            unlock(password),
            vaultKey,
            withSecretKey = true,
        )
    }

    @Test fun migrateTo_toAndFromCustom_storesTheValuesTheNewCopyIsSealedFor() = runBlocking {
        class Case(val what: String, val vault: Vault, val preset: KdfPreset, val params: KdfParams)
        val cases = listOf(
            Case("to a custom strength", Vault(), KdfPreset.CUSTOM, NEW_CUSTOM_PARAMS),
            Case("from a custom strength", Vault(kdfVersion = KDF_V3_CUSTOM), KdfPreset.HARDENED, HARDENED_PARAMS),
            Case(
                "from one custom strength to another",
                Vault(kdfVersion = KDF_V3_CUSTOM),
                KdfPreset.CUSTOM,
                NEW_CUSTOM_PARAMS,
            ),
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            val vaultKey = storeVault(case.vault)
            val stored = prefs.onDisk()
            val staging = watchTheStagingSave()

            assertSuccess(what, changeStrength(case.preset, case.params))

            val toCustom = case.preset == KdfPreset.CUSTOM
            val staged = checkNotNull(staging.get()) { "$what: no save staged a password copy" }
            assertEquals(
                "$what: what Phase 1 staged",
                STAGED_KEYS + if (toCustom) setOf(SP_KDF_PENDING_CUSTOM_M, SP_KDF_PENDING_CUSTOM_T) else emptySet(),
                changedKeys(stored, staged),
            )
            assertEquals(
                "$what: the kdf_version",
                KdfMigrator.presetToKdfVersionInt(case.preset),
                prefs.onDisk()[SP_KDF_VERSION],
            )
            val expectedCustomValues = if (toCustom) {
                mapOf(SP_KDF_CUSTOM_M to case.params.mCostKiB / 1024, SP_KDF_CUSTOM_T to case.params.tCost)
            } else {
                emptyMap()
            }
            assertEquals("$what: the custom values", expectedCustomValues, customValuesOnDisk())
            // K depends on the parameters, so these open only when the stored values give the
            // parameters that the change sealed the check and the password copy with.
            assertTrue("$what: the new check opens with K of the stored strength", checkOpens(kOf(password)))
            assertPasswordCopyOpensTo(what, vaultKey)

            removeTheQuickCopy()
            assertOpened("$what: the master password, through the password copy alone", unlock(password), vaultKey)
        }
    }

    // -- Where the vault key came from ------------------------------------------------------

    @Test fun migrateTo_bootStampOnlyWhenTheKeyDidNotComeFromThePasswordCopy() = runBlocking {
        // From the password copy, on a locked vault with and without the quick copy, at
        // kdf_version 1, which every sign-up stores, and at 30, and on an open vault: the boot
        // stamp stays.
        class FromPasswordCopy(val what: String, val vault: Vault, val open: Boolean)
        val fromPasswordCopy = listOf(
            FromPasswordCopy("both copies, locked", Vault(), open = false),
            FromPasswordCopy("the password copy alone, locked", Vault(quick = Quick.NONE), open = false),
            FromPasswordCopy(
                "both copies, locked, kdf_version 1",
                Vault(kdfVersion = KDF_LEGACY_ARGON2ID),
                open = false,
            ),
            FromPasswordCopy(
                "the password copy alone, locked, kdf_version 1",
                Vault(kdfVersion = KDF_LEGACY_ARGON2ID, quick = Quick.NONE),
                open = false,
            ),
            FromPasswordCopy("both copies, open", Vault(), open = true),
        )
        for (case in fromPasswordCopy) {
            val what = "from the password copy, ${case.what}"
            newDevice()
            val vaultKey = storeVault(case.vault)
            if (case.open) assertOpened("$what: the unlock", unlock(password), vaultKey)
            val stamp = prefs.onDisk()[SP_VK_PW_SINCE]
            // Later in this boot, without a restart, so that an open vault stays open.
            bootStamp.stamp = "7:3660000"

            assertSuccess(what, changeStrength(KdfPreset.HARDENED))

            assertEquals("$what: the boot stamp stays", stamp, prefs.onDisk()[SP_VK_PW_SINCE])
            assertNotEquals("$what: not the stamp of this moment", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
            assertPasswordCopyOpensTo(what, vaultKey)
        }

        // From the quick copy: a password copy whose tag fails.
        newDevice()
        var vaultKey = storeVault(Vault())
        breakThePasswordCopy()
        nextBoot()
        assertSuccess("from the quick copy", changeStrength(KdfPreset.HARDENED))
        assertEquals("From the quick copy: the boot stamp of the save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
        assertPasswordCopyOpensTo("from the quick copy", vaultKey)

        // From the quick copy: a password copy that fails to open for a reason that may pass,
        // which the change replaces all the same.
        newDevice()
        vaultKey = storeVault(Vault())
        nextBoot()
        val quickCopyBefore = quickCopyOnDisk()
        crypto.nextPasswordCopyOpenError = IllegalStateException("Simulated: the copy cannot be opened now")
        val notClearly = "from the quick copy, the password copy not clearly broken"
        assertSuccess(notClearly, changeStrength(KdfPreset.HARDENED))
        assertNull("$notClearly: the change's open of the password copy failed", crypto.nextPasswordCopyOpenError)
        assertEquals("$notClearly: the boot stamp of the save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
        assertPasswordCopyOpensTo(notClearly, vaultKey)
        assertEquals("$notClearly: the quick copy stays as it was", quickCopyBefore, quickCopyOnDisk())

        // From the key held: an open vault whose two copies both fail to open.
        newDevice()
        vaultKey = storeVault(Vault())
        assertOpened("the unlock", unlock(password), vaultKey)
        val held = keyHolder.requireKey()
        breakThePasswordCopy()
        crypto.loseAlias(KEYSTORE_ALIAS_V2)
        bootStamp.stamp = "7:3660000"
        assertSuccess("from the key held", changeStrength(KdfPreset.HARDENED))
        assertTrue(
            "From the key held: its log line, got ${migratorLogs()}",
            migratorLogs().contains("No stored copy of the vault key opened: the strength change uses the key held"),
        )
        assertSame("The open vault keeps the key it holds", held, keyHolder.requireKey())
        assertEquals("From the key held: the boot stamp of the save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
        assertPasswordCopyOpensTo("from the key held", vaultKey)
    }

    @Test fun migrateTo_copiesDisagree_storedCopyMismatch_nothingStaged() = runBlocking {
        class Case(val what: String, val vault: Vault, val passwordCopyDiffers: Boolean, val held: Held)
        val cases = listOf(
            Case("the two copies disagree, locked", Vault(), passwordCopyDiffers = true, held = Held.NONE),
            Case(
                "the two copies disagree, open with the quick copy's key",
                Vault(),
                passwordCopyDiffers = true,
                held = Held.THE_VAULT_KEY,
            ),
            Case(
                "the two copies disagree, open with the password copy's key",
                Vault(),
                passwordCopyDiffers = true,
                held = Held.THE_PASSWORD_COPY_KEY,
            ),
            Case(
                "both copies and the key held disagree",
                Vault(),
                passwordCopyDiffers = false,
                held = Held.ANOTHER_KEY,
            ),
            Case(
                "the password copy alone and the key held disagree",
                Vault(quick = Quick.NONE),
                passwordCopyDiffers = false,
                held = Held.ANOTHER_KEY,
            ),
            Case(
                "the quick copy alone and the key held disagree",
                Vault(withPasswordCopy = false),
                passwordCopyDiffers = false,
                held = Held.ANOTHER_KEY,
            ),
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            val vaultKey = newVaultKey()
            val passwordCopyKey = if (case.passwordCopyDiffers) newVaultKey() else vaultKey
            storeVault(case.vault, vaultKey = vaultKey, passwordCopyKey = passwordCopyKey)
            when (case.held) {
                Held.NONE -> Unit
                // The unlock goes on with the quick copy's key when the copies disagree.
                Held.THE_VAULT_KEY -> assertOpened("$what: the unlock", unlock(password), vaultKey)
                Held.THE_PASSWORD_COPY_KEY -> keyHolder.setKey(SecretKeySpec(passwordCopyKey, "AES"))
                Held.ANOTHER_KEY -> keyHolder.setKey(SecretKeySpec(newVaultKey(), "AES"))
            }
            val heldBefore = if (case.held == Held.NONE) null else keyHolder.requireKey()
            val before = seen()
            val derivations = crypto.argon2idCalls.get()

            val result = changeStrength(KdfPreset.HARDENED)

            assertFailure(what, result, AuthFailure.StoredCopyMismatch())
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals("$what: no key derived for the new strength", derivations + 1, crypto.argon2idCalls.get())
            if (heldBefore == null) {
                assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())
            } else {
                assertSame("$what: the open vault keeps the key it holds", heldBefore, keyHolder.requireKey())
            }
        }

        // Nothing changed: the master password still opens the vault whose copies disagree, at
        // its old strength, with the quick copy's key.
        newDevice()
        val vaultKey = storeVault(Vault(), passwordCopyKey = newVaultKey())
        assertFailure("the change", changeStrength(KdfPreset.HARDENED), AuthFailure.StoredCopyMismatch())
        assertEquals("The old strength", KDF_V3_STANDARD, prefs.onDisk()[SP_KDF_VERSION])
        assertOpened("the master password", unlock(password), vaultKey)
    }

    @Test fun migrateTo_lockedVaultNoCopyOpens_failsAsTheUnlockDoes_nothingStaged() = runBlocking {
        val upgradedKeyLost = "V2 Keystore key not found - vault may need repair"
        val legacyKeyLost = "Keystore key not found - vault may need repair"
        class Case(val vault: Vault, val lostAlias: String, val text: String)
        val cases = listOf(
            Case(Vault(), KEYSTORE_ALIAS_V2, upgradedKeyLost),
            Case(Vault(withSecretKey = true), KEYSTORE_ALIAS_V2, upgradedKeyLost),
            Case(Vault(quick = Quick.V1), KEYSTORE_ALIAS_V1, legacyKeyLost),
            Case(Vault(withPasswordCopy = false), KEYSTORE_ALIAS_V2, upgradedKeyLost),
            Case(
                Vault(kdfVersion = KDF_LEGACY_PBKDF2, quick = Quick.V1, withPasswordCopy = false),
                KEYSTORE_ALIAS_V1,
                legacyKeyLost,
            ),
        )
        for (case in cases) {
            val what = case.vault.label
            newDevice()
            storeVault(case.vault)
            if (case.vault.withPasswordCopy) breakThePasswordCopy()
            crypto.loseAlias(case.lostAlias)
            val before = seen()

            val result = changeStrength(KdfPreset.HARDENED)

            assertTrue("$what: expected an error, got $result", result is AppResult.Error)
            assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertEquals("$what: the text of the unlock", case.text, result.message)
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())

            // The unlock in the same state fails with the same text.
            val unlockResult = unlock(password)
            assertTrue("$what: the unlock fails too, got $unlockResult", unlockResult is AppResult.Error)
            assertEquals(
                "$what: the same text as the unlock",
                (unlockResult as AppResult.Error).message,
                result.message,
            )
        }
    }

    // -- Phase 1c and the wrong password ----------------------------------------------------

    @Test fun migrateTo_stagedCopyDoesNotReadBackOrReopen_rolledBack() = runBlocking {
        class Case(val what: String, val text: String, val spoil: () -> Unit)
        val cases = listOf(
            Case(
                "the staged password copy does not read back as written",
                "Staged encryption settings did not match what was written.",
            ) {
                replaceWhatTheNextSaveStoresUnder(SP_KDF_PENDING_VK_PW_COPY)
            },
            // The next open of a password copy once Phase 1 has staged one, that of the staged
            // copy, fails.
            Case(
                "the staged password copy does not reopen",
                "Could not verify the new encryption settings. Try again.",
            ) {
                var armed = true
                prefs.registerOnSharedPreferenceChangeListener { store, key ->
                    if (armed && key == SP_KDF_PENDING_VK_PW_COPY && store.contains(key)) {
                        armed = false
                        crypto.nextPasswordCopyOpenError = IllegalStateException("Simulated: the copy does not open")
                    }
                }
            },
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            val vaultKey = storeVault(Vault())
            val stored = prefs.onDisk()
            val staging = watchTheStagingSave()
            case.spoil()

            val result = changeStrength(KdfPreset.HARDENED)

            assertTrue("$what: expected an error, got $result", result is AppResult.Error)
            assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertEquals("$what: the text", case.text, result.message)
            assertNotNull("$what: Phase 1 staged the password copy", staging.get())
            assertNull("$what: no open of a password copy is left to fail", crypto.nextPasswordCopyOpenError)
            assertFalse("$what: no save failed, so the change cleans up after itself", guard.latched)
            assertEquals("$what: nothing the change staged is left, under any name", stored, prefs.onDisk())
            assertEquals("$what: memory as the disk", prefs.onDisk(), prefs.all)

            assertTrue("$what: the check opens with K of the old strength", checkOpens(kOf(password)))
            assertPasswordCopyOpensTo("$what: the old password copy", vaultKey)
            removeTheQuickCopy()
            assertOpened("$what: the master password, through the old password copy alone", unlock(password), vaultKey)
        }
    }

    @Test fun migrateTo_newCopyFailsAProof_nothingStaged() = runBlocking {
        class Case(
            val what: String,
            val vault: Vault,
            val preset: KdfPreset,
            val params: KdfParams,
            val proof: PasswordCopyProof,
            val fail: () -> Unit = {},
        )
        val cases = listOf(
            // A vault without a password copy, so that no open of a password copy comes before
            // that of the proof.
            Case(
                "the new password copy does not reopen",
                Vault(withPasswordCopy = false),
                KdfPreset.HARDENED,
                HARDENED_PARAMS,
                PasswordCopyProof.REOPEN,
            ) {
                crypto.passwordCopyOpenError = IllegalStateException("Simulated: the copy cannot be opened now")
            },
            // 100,000 KiB is no whole number of MiB, so the custom values to store, in MiB, give
            // other parameters than those that K is derived with.
            Case(
                "the custom values to store do not give the parameters",
                Vault(),
                KdfPreset.CUSTOM,
                KdfParams(mCostKiB = 100_000, tCost = 3, parallelism = 1),
                PasswordCopyProof.PARAMS,
            ),
        )
        for (case in cases) {
            val what = case.what
            newDevice()
            val vaultKey = storeVault(case.vault)
            case.fail()
            val before = seen()
            val changed = watchChangedKeys()

            val result = changeStrength(case.preset, case.params)

            assertTrue("$what: expected an error, got $result", result is AppResult.Error)
            assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertEquals("$what: the text", PasswordCopyProofException(case.proof).message, result.message)
            assertEquals("$what: nothing staged, nothing changed", emptySet<String>(), changed)
            assertEquals("$what: the disk as it was", before.disk, prefs.onDisk())
            assertEquals("$what: memory as the disk", prefs.onDisk(), prefs.all)
            assertNoKeystoreWork(what, before)
            assertFalse("$what: no save failed", guard.latched)

            crypto.passwordCopyOpenError = null
            assertTrue("$what: the check opens with K of the old strength", checkOpens(kOf(password)))
            assertOpened("$what: the master password", unlock(password), vaultKey)
        }
    }

    @Test fun migrateTo_wrongPassword_nothingStaged() = runBlocking {
        val vaults = listOf(
            Vault(),
            Vault(withSecretKey = true),
            Vault(kdfVersion = KDF_LEGACY_PBKDF2, quick = Quick.V1, withPasswordCopy = false),
        )
        for (vault in vaults) {
            val what = vault.label
            newDevice()
            storeVault(vault)
            val before = seen()
            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()
            val reads = skWrapper.unwrapped.size
            val copiesOpened = crypto.passwordCopyOpens.get() to crypto.keystoreLoads.get()

            val result = changeStrength(KdfPreset.HARDENED, typed = wrongPassword)

            assertFailure(what, result, AuthFailure.WrongMasterPassword())
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals(
                "$what: only the derivation of the check",
                derivations + 1,
                crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get(),
            )
            assertEquals(
                "$what: neither copy of the vault key is opened",
                copiesOpened,
                crypto.passwordCopyOpens.get() to crypto.keystoreLoads.get(),
            )
            assertEquals(
                "$what: the Secret Key is read once, for the check, when the vault has one",
                reads + if (vault.withSecretKey) 1 else 0,
                skWrapper.unwrapped.size,
            )
            assertTrue("$what: and zeroed", skWrapper.unwrapped.all { copy -> copy.all { it == 0.toByte() } })
        }
    }

    // -- Secret Key change ------------------------------------------------------------------

    @Test fun skEnable_relocks() = runBlocking { assertRelocks(SkChange.ENABLE) }

    @Test fun skDisable_relocks() = runBlocking { assertRelocks(SkChange.DISABLE) }

    @Test fun skRotate_relocks() = runBlocking { assertRelocks(SkChange.ROTATE) }

    @Test fun skChange_phase2Fails_revertedThenRolledBack() = runBlocking {
        for (change in SkChange.entries) {
            val what = change.label
            newDevice()
            val vaultKey = storeVault(Vault(withSecretKey = change.secretKeyBefore))
            val stored = prefs.onDisk()
            val staging = watchTheStagingSave(SP_SK_PENDING_VK_PW_COPY)
            failTheSaveAfterTheOneThatWrites(SP_SK_PENDING_VK_PW_COPY)
            val keystoreCalls = skWrapper.keystoreCalls.size

            val result = changeSecretKey(change)

            assertFailure(
                what,
                result,
                AuthFailure.AuthStorageWrite::class.java,
                "Could not update Secret Key. Nothing was changed. Close 1Key completely and open it again.",
            )
            assertTrue("$what: the guard latches", guard.latched)
            assertFalse("$what: and put memory back", guard.failedClosed)
            // Memory holds the Phase 1 state again: the vault as it was, and every staged key, the
            // staged password copy among them.
            val staged = checkNotNull(staging.get()) { "$what: no save staged a password copy" }
            assertEquals("$what: memory as Phase 1 left it", staged, prefs.all)
            assertEquals(
                "$what: the vault and what Phase 1 staged",
                skStagedKeys(change),
                changedKeys(stored, prefs.all),
            )
            assertEquals("$what: the disk holds the same", prefs.all, prefs.onDisk())
            // Both aliases stay: the old one is deleted only after a final save that is in, and the
            // delete of the new one is skipped while the guard is latched.
            val newAliasDelete = KeystoreCall(
                "deleteAliasVersion(${activeAliasBefore(change) + 1})",
                reachedKeystore = false,
                whileLatched = true,
            )
            assertEquals(
                "$what: no alias deleted",
                listOf(sweepThatRan(keeping = activeAliasBefore(change))) +
                    if (change.secretKeyAfter) listOf(newAliasDelete) else emptyList(),
                skWrapper.keystoreCalls.drop(keystoreCalls),
            )

            // The next start rolls the staged change back, the staged password copy with it, and
            // sweeps, keeping the active alias.
            restart()
            assertEquals("$what: the vault as it was stored", stored, prefs.onDisk())
            assertEquals("$what: memory as the disk", prefs.onDisk(), prefs.all)
            assertEquals(
                "$what: the sweep keeps the active alias",
                listOf(sweepThatRan(keeping = activeAliasBefore(change))),
                skWrapper.keystoreCalls,
            )
            assertTrue("$what: the check opens with K of the old Secret Key", checkOpens(kOf(password)))
            assertPasswordCopyOpensTo("$what: the old password copy", vaultKey)
            removeTheQuickCopy()
            assertOpened(
                "$what: the master password, through the old password copy alone",
                unlock(password),
                vaultKey,
                withSecretKey = change.secretKeyBefore,
            )
        }
    }

    @Test fun skChange_deathAfterPhase1_rollsBack() = runBlocking {
        for (change in SkChange.entries) {
            val what = change.label
            newDevice()
            val vaultKey = storeVault(Vault(withSecretKey = change.secretKeyBefore))
            val stored = prefs.onDisk()
            val staging = watchTheStagingSave(SP_SK_PENDING_VK_PW_COPY)
            assertSuccess(what, changeSecretKey(change))
            val staged = checkNotNull(staging.get()) { "$what: no save staged a password copy" }
            assertEquals(
                "$what: Phase 1 staged the new password copy",
                skStagedKeys(change),
                changedKeys(stored, staged),
            )

            // The process dies right after Phase 1 reached the disk, so the Keystore still wraps the
            // old Secret Key under the active alias, or none. 1Key starts again on that disk, and its
            // recovery removes every staged key, the staged password copy among them.
            keystoreSecretKey = oldSecretKeyOf(change)?.copyOf()
            dieWithOnDisk(staged)

            assertEquals(
                "$what: no staged key is left",
                emptySet<String>(),
                prefs.onDisk().keys intersect PENDING_AUTH_KEYS,
            )
            assertEquals("$what: the vault as it was stored", stored, prefs.onDisk())
            assertEquals("$what: memory as the disk", prefs.onDisk(), prefs.all)
            assertTrue("$what: the check opens with K of the old Secret Key", checkOpens(kOf(password)))
            assertPasswordCopyOpensTo("$what: the old password copy", vaultKey)
            removeTheQuickCopy()
            assertOpened(
                "$what: the master password, through the old password copy alone",
                unlock(password),
                vaultKey,
                withSecretKey = change.secretKeyBefore,
            )
        }
    }

    @Test fun skChange_withoutPasswordCopy_writesFirstCopy() = runBlocking {
        // Vaults from before the password copy, locked, and open as a PIN or biometric unlock leaves
        // them: such an unlock opens the vault from the quick copy and seals no password copy.
        for (change in SkChange.entries) {
            for (open in listOf(false, true)) {
                val what = "${change.label}, ${if (open) "open" else "locked"}"
                newDevice()
                val vaultKey = storeVault(Vault(withSecretKey = change.secretKeyBefore, withPasswordCopy = false))
                nextBoot()
                if (open) keyHolder.setKey(SecretKeySpec(vaultKey, "AES"))
                val held = if (open) keyHolder.requireKey() else null
                val stored = prefs.onDisk()
                val staging = watchTheStagingSave(SP_SK_PENDING_VK_PW_COPY)
                val before = seen()

                assertSuccess(what, changeSecretKey(change))

                val staged = checkNotNull(staging.get()) { "$what: no save staged a password copy" }
                assertEquals(
                    "$what: Phase 1 staged the first password copy",
                    skStagedKeys(change),
                    changedKeys(stored, staged),
                )
                assertEquals(
                    "$what: the new check, the Secret Key state, the first password copy and its boot stamp",
                    skSwappedKeys(change) + SP_VK_PW_SINCE,
                    changedKeys(stored, prefs.onDisk()),
                )
                assertEquals("$what: the boot stamp of that save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
                assertTrue("$what: the new check opens with K of the new Secret Key", checkOpens(kOf(password)))
                assertPasswordCopyOpensTo(what, vaultKey)
                assertEquals(
                    "$what: the quick copy stays as it was",
                    stored.filterKeys { it in QUICK_COPY_KEYS },
                    quickCopyOnDisk(),
                )
                assertNoKeystoreWork(what, before)
                if (held == null) {
                    assertFalse("$what: the change does not open the vault", keyHolder.isUnlocked())
                } else {
                    assertSame("$what: the open vault keeps the key it holds", held, keyHolder.requireKey())
                }

                removeTheQuickCopy()
                assertOpened(
                    "$what: the master password, through the password copy alone",
                    unlock(password),
                    vaultKey,
                    withSecretKey = change.secretKeyAfter,
                    heldSecretKey = newSecretKey,
                )
            }
        }
    }

    @Test fun skChange_bootStampOnlyWhenTheKeyDidNotComeFromThePasswordCopy() = runBlocking {
        // From the password copy, alone on a locked vault and beside the quick copy on an open one:
        // the boot stamp stays. Both copies on a locked vault are in the relock tests.
        class FromPasswordCopy(val what: String, val quick: Quick, val open: Boolean)
        val fromPasswordCopy = listOf(
            FromPasswordCopy("the password copy alone, locked", Quick.NONE, open = false),
            FromPasswordCopy("both copies, open", Quick.V2, open = true),
        )
        for (change in SkChange.entries) {
            for (case in fromPasswordCopy) {
                val what = "${change.label}, from the password copy, ${case.what}"
                newDevice()
                val vaultKey = storeVault(Vault(withSecretKey = change.secretKeyBefore, quick = case.quick))
                if (case.open) {
                    assertOpened(
                        "$what: the unlock",
                        unlock(password),
                        vaultKey,
                        withSecretKey = change.secretKeyBefore,
                    )
                }
                val stamp = prefs.onDisk()[SP_VK_PW_SINCE]
                // Later in this boot, without a restart, so that an open vault stays open.
                bootStamp.stamp = "7:3660000"

                assertSuccess(what, changeSecretKey(change))

                assertEquals("$what: the boot stamp stays", stamp, prefs.onDisk()[SP_VK_PW_SINCE])
                assertNotEquals("$what: not the stamp of this moment", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
                assertPasswordCopyOpensTo(what, vaultKey)
            }

            // From the quick copy: a password copy whose tag fails.
            val fromQuick = "${change.label}, from the quick copy"
            newDevice()
            var vaultKey = storeVault(Vault(withSecretKey = change.secretKeyBefore))
            breakThePasswordCopy()
            nextBoot()
            assertSuccess(fromQuick, changeSecretKey(change))
            assertEquals("$fromQuick: the boot stamp of the save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
            assertPasswordCopyOpensTo(fromQuick, vaultKey)

            // From the quick copy: a password copy that fails to open for a reason that may pass,
            // which the change replaces all the same.
            val notClearly = "${change.label}, from the quick copy, the password copy not clearly broken"
            newDevice()
            vaultKey = storeVault(Vault(withSecretKey = change.secretKeyBefore))
            nextBoot()
            val quickCopyBefore = quickCopyOnDisk()
            crypto.nextPasswordCopyOpenError = IllegalStateException("Simulated: the copy cannot be opened now")
            assertSuccess(notClearly, changeSecretKey(change))
            assertNull("$notClearly: the change's open of the password copy failed", crypto.nextPasswordCopyOpenError)
            assertEquals("$notClearly: the boot stamp of the save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
            assertPasswordCopyOpensTo(notClearly, vaultKey)
            assertEquals("$notClearly: the quick copy stays as it was", quickCopyBefore, quickCopyOnDisk())

            // From the key held: an open vault whose two copies both fail to open.
            val fromHeld = "${change.label}, from the key held"
            newDevice()
            vaultKey = storeVault(Vault(withSecretKey = change.secretKeyBefore))
            assertOpened("$fromHeld: the unlock", unlock(password), vaultKey, withSecretKey = change.secretKeyBefore)
            val held = keyHolder.requireKey()
            breakThePasswordCopy()
            crypto.loseAlias(KEYSTORE_ALIAS_V2)
            bootStamp.stamp = "7:3660000"
            assertSuccess(fromHeld, changeSecretKey(change))
            assertTrue(
                "$fromHeld: its log line, got ${migratorLogs()}",
                migratorLogs().contains(
                    "No stored copy of the vault key opened: the Secret Key change uses the key held",
                ),
            )
            assertSame("$fromHeld: the open vault keeps the key it holds", held, keyHolder.requireKey())
            assertEquals("$fromHeld: the boot stamp of the save", bootStamp.now(), prefs.onDisk()[SP_VK_PW_SINCE])
            assertPasswordCopyOpensTo(fromHeld, vaultKey)
        }
    }

    @Test fun skChange_sealsAtTheStoredStrength() = runBlocking {
        // At a custom strength, whose values the store keeps beside kdf_version, at a fixed one above
        // Standard, and at kdf_version 1, which every sign-up stored. The change leaves the strength
        // as it is, and seals the new check and the new password copy at it.
        val cases = listOf(
            SkChange.ENABLE to Vault(kdfVersion = KDF_V3_CUSTOM),
            SkChange.DISABLE to Vault(kdfVersion = KDF_V3_CUSTOM, withSecretKey = true),
            SkChange.ROTATE to Vault(kdfVersion = KDF_V3_CUSTOM, withSecretKey = true),
            SkChange.ENABLE to Vault(kdfVersion = KDF_V3_HARDENED),
            SkChange.ROTATE to Vault(kdfVersion = KDF_V3_HARDENED, withSecretKey = true),
            SkChange.ENABLE to Vault(kdfVersion = KDF_LEGACY_ARGON2ID),
        )
        for ((change, vault) in cases) {
            val what = "${change.label}, ${vault.label}"
            newDevice()
            val vaultKey = storeVault(vault)
            val stored = prefs.onDisk()

            assertSuccess(what, changeSecretKey(change))

            assertEquals("$what: the strength stays", stored[SP_KDF_VERSION], prefs.onDisk()[SP_KDF_VERSION])
            assertEquals(
                "$what: and so do the custom values",
                stored.filterKeys { it == SP_KDF_CUSTOM_M || it == SP_KDF_CUSTOM_T },
                customValuesOnDisk(),
            )
            // K depends on the parameters, so these open only when the change sealed the check and
            // the password copy with the parameters that the stored values give.
            assertTrue("$what: the new check opens with K of the stored strength", checkOpens(kOf(password)))
            assertPasswordCopyOpensTo(what, vaultKey)

            removeTheQuickCopy()
            assertOpened(
                "$what: the master password, through the password copy alone",
                unlock(password),
                vaultKey,
                withSecretKey = change.secretKeyAfter,
                heldSecretKey = newSecretKey,
            )
        }
    }

    @Test fun skChange_copiesDisagree_storedCopyMismatch_nothingStaged() = runBlocking {
        class Case(
            val what: String,
            val quick: Quick = Quick.V2,
            val withPasswordCopy: Boolean = true,
            val passwordCopyDiffers: Boolean,
            val held: Held,
        )
        val cases = listOf(
            Case("the two copies disagree, locked", passwordCopyDiffers = true, held = Held.NONE),
            Case(
                "the two copies disagree, open with the quick copy's key",
                passwordCopyDiffers = true,
                held = Held.THE_VAULT_KEY,
            ),
            Case(
                "the two copies disagree, open with the password copy's key",
                passwordCopyDiffers = true,
                held = Held.THE_PASSWORD_COPY_KEY,
            ),
            Case("both copies and the key held disagree", passwordCopyDiffers = false, held = Held.ANOTHER_KEY),
            Case(
                "the password copy alone and the key held disagree",
                quick = Quick.NONE,
                passwordCopyDiffers = false,
                held = Held.ANOTHER_KEY,
            ),
            Case(
                "the quick copy alone and the key held disagree",
                withPasswordCopy = false,
                passwordCopyDiffers = false,
                held = Held.ANOTHER_KEY,
            ),
        )
        for (change in SkChange.entries) {
            for (case in cases) {
                val what = "${change.label}, ${case.what}"
                newDevice()
                val vaultKey = newVaultKey()
                val passwordCopyKey = if (case.passwordCopyDiffers) newVaultKey() else vaultKey
                val vault = Vault(
                    withSecretKey = change.secretKeyBefore,
                    quick = case.quick,
                    withPasswordCopy = case.withPasswordCopy,
                )
                storeVault(vault, vaultKey = vaultKey, passwordCopyKey = passwordCopyKey)
                when (case.held) {
                    Held.NONE -> Unit
                    // The unlock goes on with the quick copy's key when the copies disagree.
                    Held.THE_VAULT_KEY -> assertOpened(
                        "$what: the unlock",
                        unlock(password),
                        vaultKey,
                        withSecretKey = vault.withSecretKey,
                    )
                    Held.THE_PASSWORD_COPY_KEY -> keyHolder.setKey(SecretKeySpec(passwordCopyKey, "AES"))
                    Held.ANOTHER_KEY -> keyHolder.setKey(SecretKeySpec(newVaultKey(), "AES"))
                }
                val heldBefore = if (case.held == Held.NONE) null else keyHolder.requireKey()
                val before = seen()
                val derivations = crypto.argon2idCalls.get()
                val aliasWork = watchTheSecretKeyAliasWork()

                val result = changeSecretKey(change)

                assertFailure(what, result, AuthFailure.StoredCopyMismatch())
                assertNothingSaved(what, before)
                assertNoKeystoreWork(what, before)
                assertEquals(
                    "$what: no key derived for the new Secret Key",
                    derivations + 1,
                    crypto.argon2idCalls.get(),
                )
                assertEquals(
                    "$what: no alias made or deleted, only the sweep of its recovery step",
                    listOf("sweepOrphanAliases([${activeAliasBefore(change)}])"),
                    aliasWork,
                )
                if (heldBefore == null) {
                    assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())
                } else {
                    assertSame("$what: the open vault keeps the key it holds", heldBefore, keyHolder.requireKey())
                }
            }
        }
    }

    @Test fun skChange_lockedVaultNoCopyOpens_failsAsTheUnlockDoes_nothingStaged() = runBlocking {
        val upgradedKeyLost = "V2 Keystore key not found - vault may need repair"
        val legacyKeyLost = "Keystore key not found - vault may need repair"
        class Case(val quick: Quick, val withPasswordCopy: Boolean, val lostAlias: String, val text: String)
        val cases = listOf(
            Case(Quick.V2, withPasswordCopy = true, KEYSTORE_ALIAS_V2, upgradedKeyLost),
            Case(Quick.V1, withPasswordCopy = true, KEYSTORE_ALIAS_V1, legacyKeyLost),
            Case(Quick.V2, withPasswordCopy = false, KEYSTORE_ALIAS_V2, upgradedKeyLost),
        )
        for (change in SkChange.entries) {
            for (case in cases) {
                val vault = Vault(
                    withSecretKey = change.secretKeyBefore,
                    quick = case.quick,
                    withPasswordCopy = case.withPasswordCopy,
                )
                val what = "${change.label}, ${vault.label}"
                newDevice()
                storeVault(vault)
                if (vault.withPasswordCopy) breakThePasswordCopy()
                crypto.loseAlias(case.lostAlias)
                val before = seen()
                val aliasWork = watchTheSecretKeyAliasWork()

                val result = changeSecretKey(change)

                assertTrue("$what: expected an error, got $result", result is AppResult.Error)
                assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
                assertEquals("$what: the text of the unlock", case.text, result.message)
                assertNothingSaved(what, before)
                assertNoKeystoreWork(what, before)
                assertEquals(
                    "$what: no alias made or deleted, only the sweep of its recovery step",
                    listOf("sweepOrphanAliases([${activeAliasBefore(change)}])"),
                    aliasWork,
                )
                assertFalse("$what: the vault stays locked", keyHolder.isUnlocked())

                // The unlock in the same state fails with the same text.
                val unlockResult = unlock(password)
                assertTrue("$what: the unlock fails too, got $unlockResult", unlockResult is AppResult.Error)
                assertEquals(
                    "$what: the same text as the unlock",
                    (unlockResult as AppResult.Error).message,
                    result.message,
                )
            }
        }
    }

    @Test fun skChange_stagedCopyDoesNotReadBackOrReopen_rolledBack() = runBlocking {
        class Case(val what: String, val text: String, val spoil: () -> Unit)
        val cases = listOf(
            Case(
                "the staged password copy does not read back as written",
                "Could not verify staged Secret Key settings. Try again.",
            ) {
                replaceWhatTheNextSaveStoresUnder(SP_SK_PENDING_VK_PW_COPY)
            },
            // The next open of a password copy once Phase 1 has staged one, that of the staged copy,
            // fails.
            Case(
                "the staged password copy does not reopen",
                "Could not verify the new Secret Key settings. Try again.",
            ) {
                var armed = true
                prefs.registerOnSharedPreferenceChangeListener { store, key ->
                    if (armed && key == SP_SK_PENDING_VK_PW_COPY && store.contains(key)) {
                        armed = false
                        crypto.nextPasswordCopyOpenError = IllegalStateException("Simulated: the copy does not open")
                    }
                }
            },
        )
        for (change in SkChange.entries) {
            for (case in cases) {
                val what = "${change.label}, ${case.what}"
                newDevice()
                val vaultKey = storeVault(Vault(withSecretKey = change.secretKeyBefore))
                val stored = prefs.onDisk()
                val staging = watchTheStagingSave(SP_SK_PENDING_VK_PW_COPY)
                case.spoil()
                val keystoreCalls = skWrapper.keystoreCalls.size

                val result = changeSecretKey(change)

                assertTrue("$what: expected an error, got $result", result is AppResult.Error)
                assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
                assertEquals("$what: the text", case.text, result.message)
                assertNotNull("$what: Phase 1 staged the password copy", staging.get())
                assertNull("$what: no open of a password copy is left to fail", crypto.nextPasswordCopyOpenError)
                assertFalse("$what: no save failed, so the change cleans up after itself", guard.latched)
                assertEquals("$what: nothing the change staged is left, under any name", stored, prefs.onDisk())
                assertEquals("$what: memory as the disk", prefs.onDisk(), prefs.all)
                // The new alias, when there is one, is deleted, so the change leaves none behind.
                val newAliasDelete = KeystoreCall(
                    "deleteAliasVersion(${activeAliasBefore(change) + 1})",
                    reachedKeystore = true,
                    whileLatched = false,
                )
                assertEquals(
                    "$what: the sweep of its recovery step, then the delete of the new alias",
                    listOf(sweepThatRan(keeping = activeAliasBefore(change))) +
                        if (change.secretKeyAfter) listOf(newAliasDelete) else emptyList(),
                    skWrapper.keystoreCalls.drop(keystoreCalls),
                )

                assertTrue("$what: the check opens with K of the old Secret Key", checkOpens(kOf(password)))
                assertPasswordCopyOpensTo("$what: the old password copy", vaultKey)
                removeTheQuickCopy()
                assertOpened(
                    "$what: the master password, through the old password copy alone",
                    unlock(password),
                    vaultKey,
                    withSecretKey = change.secretKeyBefore,
                )
            }
        }
    }

    @Test fun skChange_newCopyFailsAProof_nothingStaged() = runBlocking {
        for (change in SkChange.entries) {
            val what = change.label
            newDevice()
            // A vault without a password copy, so that no open of a password copy comes before that
            // of the proof.
            val vaultKey = storeVault(Vault(withSecretKey = change.secretKeyBefore, withPasswordCopy = false))
            crypto.passwordCopyOpenError = IllegalStateException("Simulated: the copy cannot be opened now")
            val before = seen()
            val changed = watchChangedKeys()
            val aliasWork = watchTheSecretKeyAliasWork()

            val result = changeSecretKey(change)

            assertTrue("$what: expected an error, got $result", result is AppResult.Error)
            assertFalse("$what: not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
            assertEquals(
                "$what: the text",
                PasswordCopyProofException(PasswordCopyProof.REOPEN).message,
                result.message,
            )
            assertEquals("$what: nothing staged, nothing changed", emptySet<String>(), changed)
            assertEquals("$what: the disk as it was", before.disk, prefs.onDisk())
            assertEquals("$what: memory as the disk", prefs.onDisk(), prefs.all)
            assertNoKeystoreWork(what, before)
            assertFalse("$what: no save failed", guard.latched)
            // The new password copy is sealed and proven before the new Secret Key is wrapped, so
            // its failure makes no alias and leaves none behind.
            assertEquals(
                "$what: no alias made or deleted, only the sweep of its recovery step",
                listOf("sweepOrphanAliases([${activeAliasBefore(change)}])"),
                aliasWork,
            )

            crypto.passwordCopyOpenError = null
            assertTrue("$what: the check opens with K of the old Secret Key", checkOpens(kOf(password)))
            assertOpened(
                "$what: the master password",
                unlock(password),
                vaultKey,
                withSecretKey = change.secretKeyBefore,
            )
        }
    }

    @Test fun skChange_wrongPassword_nothingStaged() = runBlocking {
        for (change in SkChange.entries) {
            val what = change.label
            newDevice()
            storeVault(Vault(withSecretKey = change.secretKeyBefore))
            val before = seen()
            val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()
            val reads = skWrapper.unwrapped.size
            val copiesOpened = crypto.passwordCopyOpens.get() to crypto.keystoreLoads.get()
            val aliasWork = watchTheSecretKeyAliasWork()

            val result = changeSecretKey(change, typed = wrongPassword)

            assertFailure(what, result, AuthFailure.WrongMasterPassword())
            assertNothingSaved(what, before)
            assertNoKeystoreWork(what, before)
            assertEquals(
                "$what: only the derivation of the check",
                derivations + 1,
                crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get(),
            )
            assertEquals(
                "$what: neither copy of the vault key is opened",
                copiesOpened,
                crypto.passwordCopyOpens.get() to crypto.keystoreLoads.get(),
            )
            assertEquals(
                "$what: the Secret Key is read once, for the check, when the vault has one",
                reads + if (change.secretKeyBefore) 1 else 0,
                skWrapper.unwrapped.size,
            )
            assertTrue("$what: and zeroed", skWrapper.unwrapped.all { copy -> copy.all { it == 0.toByte() } })
            assertEquals(
                "$what: no alias made or deleted, only the sweep of its recovery step",
                listOf("sweepOrphanAliases([${activeAliasBefore(change)}])"),
                aliasWork,
            )
        }
    }

    @Test fun skEnable_pbkdf2Check_failsWhereItDerivesTheNewCheck_nothingStaged() = runBlocking {
        // A vault whose check is still the PBKDF2 one of the oldest versions. Turning the Secret Key
        // on there fails when it derives the new check, after the check of the password and the
        // choice of the vault key, so before any password copy is sealed for it.
        storeVault(Vault(kdfVersion = KDF_LEGACY_PBKDF2, quick = Quick.V1, withPasswordCopy = false))
        val stored = prefs.onDisk()
        val aliasWork = watchTheSecretKeyAliasWork()

        val result = changeSecretKey(SkChange.ENABLE)

        assertTrue("Expected an error, got $result", result is AppResult.Error)
        assertFalse("Not a failed attempt", (result as AppResult.Error).exception.isWrongCredential())
        assertEquals(
            "The text of that derivation",
            "Secret Key is enabled but the active verifier is still on PBKDF2; " +
                "complete the silent verifier migration first.",
            result.message,
        )
        assertEquals("Nothing staged, nothing changed", stored, prefs.onDisk())
        assertEquals("Memory as the disk", prefs.onDisk(), prefs.all)
        assertFalse("No save failed", guard.latched)
        assertEquals(
            "No alias made or deleted, only the sweep of its recovery step",
            listOf("sweepOrphanAliases([0])"),
            aliasWork,
        )
    }

    // -- Helpers ----------------------------------------------------------------------------

    /** What a strength change or a Secret Key change finds held when it starts. */
    private enum class Held { NONE, THE_VAULT_KEY, THE_PASSWORD_COPY_KEY, ANOTHER_KEY }

    /**
     * Changes the encryption strength to [preset] with [params], with [typed] as the master
     * password in an array of its own, which the change must zero whatever it returns.
     */
    private suspend fun changeStrength(
        preset: KdfPreset,
        params: KdfParams = preset.toKdfParams(),
        typed: String = password,
    ): AppResult<Unit> {
        val typedPassword = typed.toCharArray()
        val result = migrator.migrateTo(params, preset, typedPassword)
        assertTrue("The password must be zeroed", typedPassword.all { it == ' ' })
        return result
    }

    private suspend fun unlock(typed: String): AppResult<Unit> = repo.unlockWithPassword(typed.toCharArray())

    /** A Secret Key change, and whether the vault has a Secret Key before it and after it. */
    private enum class SkChange(val label: String, val secretKeyBefore: Boolean, val secretKeyAfter: Boolean) {
        ENABLE("turning the Secret Key on", secretKeyBefore = false, secretKeyAfter = true),
        DISABLE("turning the Secret Key off", secretKeyBefore = true, secretKeyAfter = false),
        ROTATE("replacing the Secret Key", secretKeyBefore = true, secretKeyAfter = true),
    }

    /**
     * Runs [change] with [typed] as the master password in an array of its own, which the change
     * must zero whatever it returns, and with [newSecretKey], in an array of its own, as the new
     * Secret Key. Once the change has succeeded, the Keystore of the device wraps the new Secret
     * Key, or none once it is off; until then it keeps the one it had.
     */
    private suspend fun changeSecretKey(change: SkChange, typed: String = password): AppResult<Unit> {
        val typedPassword = typed.toCharArray()
        val transition = when (change) {
            SkChange.ENABLE -> SecretKeyTransition.Enable(newSecretKey.copyOf())
            SkChange.DISABLE -> SecretKeyTransition.Disable
            SkChange.ROTATE -> SecretKeyTransition.Rotate(newSecretKey.copyOf())
        }
        val result = migrator.runSecretKeyTransition(typedPassword, transition)
        assertTrue("The password must be zeroed", typedPassword.all { it == ' ' })
        if (result is AppResult.Success) keystoreSecretKey = newSecretKeyOf(change)?.copyOf()
        return result
    }

    /**
     * [change] on a locked vault with both copies, from an earlier boot. Phase 1 stages the new
     * check and, in the same save, a new password copy sealed under K of that check; Phase 2 moves
     * both, keeps the boot stamp, as the vault key came from the password copy, and removes every
     * staged key. Afterwards the master password with the new Secret Key, or with none once it is
     * off, opens the vault through the password copy alone, and K with the old one opens the
     * password copy no more.
     */
    private suspend fun assertRelocks(change: SkChange) {
        val what = change.label
        val vaultKey = storeVault(Vault(withSecretKey = change.secretKeyBefore))
        nextBoot()
        val oldK = kOf(password)
        val stored = prefs.onDisk()
        val staging = watchTheStagingSave(SP_SK_PENDING_VK_PW_COPY)
        val before = seen()
        val derivations = crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get()
        val reads = skWrapper.unwrapped.size
        val keystoreCalls = skWrapper.keystoreCalls.size

        assertSuccess(what, changeSecretKey(change))

        assertEquals(
            "$what: two derivations, the check of the password and one K of the new check for the check and the copy",
            derivations + 2,
            crypto.pbkdf2Calls.get() + crypto.argon2idCalls.get(),
        )
        assertEquals(
            "$what: the old Secret Key is read once, for the check, when the vault has one",
            reads + if (change.secretKeyBefore) 1 else 0,
            skWrapper.unwrapped.size,
        )
        assertTrue("$what: and zeroed", skWrapper.unwrapped.all { copy -> copy.all { it == 0.toByte() } })

        // Phase 1 staged the new check and the new password copy, and moved nothing.
        val staged = checkNotNull(staging.get()) { "$what: no save staged a password copy" }
        assertEquals(
            "$what: Phase 1 adds the staged keys and changes nothing else",
            skStagedKeys(change),
            changedKeys(stored, staged),
        )
        val newK = skStagedK(staged, newSecretKeyOf(change))
        assertTrue(
            "$what: the staged check opens with K of the new Secret Key",
            checkOpens(staged.string(SP_SK_PENDING_VERIFIER), newK),
        )
        assertCopyOpensTo("$what: the staged password copy", staged.string(SP_SK_PENDING_VK_PW_COPY), newK, vaultKey)

        // Phase 2 moved both and removed every staged key. The count of saves also shows that the
        // password copy was staged in the save that staged the check, not in a save of its own.
        val after = prefs.onDisk()
        assertEquals(
            "$what: the save of a new wrapped Secret Key, if any, then the one that stages and the one that swaps",
            before.saves + if (change.secretKeyAfter) 3 else 2,
            prefs.commitCount,
        )
        assertEquals(
            "$what: the new check, the Secret Key state and the new password copy",
            skSwappedKeys(change),
            changedKeys(stored, after),
        )
        assertEquals(
            "$what: the check that Phase 1 staged",
            staged[SP_SK_PENDING_VERIFIER],
            after[SP_PASSWORD_VERIFIER],
        )
        assertEquals(
            "$what: the password copy that Phase 1 staged",
            staged[SP_SK_PENDING_VK_PW_COPY],
            after[SP_VK_PW_COPY],
        )
        assertEquals(
            "$what: the vault key came from the password copy, so its boot stamp stays",
            stored[SP_VK_PW_SINCE],
            after[SP_VK_PW_SINCE],
        )
        assertEquals("$what: memory as the disk", after, prefs.all)
        assertNoKeystoreWork(what, before)
        val oldAliasDelete = KeystoreCall("deleteAliasVersion(1)", reachedKeystore = true, whileLatched = false)
        assertEquals(
            "$what: the sweep of its recovery step and, once the final save is in, the delete of the alias it replaced",
            listOf(sweepThatRan(keeping = activeAliasBefore(change))) +
                if (change.secretKeyBefore) listOf(oldAliasDelete) else emptyList(),
            skWrapper.keystoreCalls.drop(keystoreCalls),
        )
        assertFalse("$what: the change does not open the vault", keyHolder.isUnlocked())
        val tagFails = CopyOpen.Broken(clearly = true, BrokenReason.TAG)
        assertEquals(
            "$what: K from before the change opens the password copy no more",
            tagFails,
            copies.openPasswordCopy(oldK),
        )
        assertEquals(
            "$what: nor does K of the new check with the old Secret Key, or with none when there was none",
            tagFails,
            copies.openPasswordCopy(kOfTheCheckWith(oldSecretKeyOf(change))),
        )

        // With the quick copy gone and no key held, the master password and the new Secret Key, or
        // none once it is off, open the vault through the password copy alone.
        removeTheQuickCopy()
        assertOpened(
            "$what: the master password, through the password copy alone",
            unlock(password),
            vaultKey,
            withSecretKey = change.secretKeyAfter,
            heldSecretKey = newSecretKey,
        )
    }

    /** The Secret Key of the vault before [change]: [secretKey], or null when it has none. */
    private fun oldSecretKeyOf(change: SkChange): ByteArray? = if (change.secretKeyBefore) secretKey else null

    /** The Secret Key of the vault after [change]: [newSecretKey], or null when it has none. */
    private fun newSecretKeyOf(change: SkChange): ByteArray? = if (change.secretKeyAfter) newSecretKey else null

    /** The version of the active Secret Key alias before [change]: 1 when the vault has a Secret Key, else 0. */
    private fun activeAliasBefore(change: SkChange): Int = if (change.secretKeyBefore) 1 else 0

    /** The keys that Phase 1 of [change] adds: [SK_STAGED_KEYS], with [SK_STAGED_WRAP_KEYS] for a new Secret Key. */
    private fun skStagedKeys(change: SkChange): Set<String> =
        SK_STAGED_KEYS + if (change.secretKeyAfter) SK_STAGED_WRAP_KEYS else emptySet()

    /**
     * The keys whose values Phase 2 of [change] changes when the vault key came from the password
     * copy: the check, the Secret Key state and the password copy.
     */
    private fun skSwappedKeys(change: SkChange): Set<String> =
        setOf(SP_PASSWORD_VERIFIER, SP_SECRET_KEY_WRAPPED, SP_SK_ACTIVE_ALIAS_VERSION, SP_VK_PW_COPY) +
            if (change.secretKeyBefore != change.secretKeyAfter) setOf(SP_SECRET_KEY_ENABLED) else emptySet()

    /**
     * The sweep that a recovery step runs while the guard is clear, keeping the active alias
     * version [keeping]. Robolectric has no AndroidKeyStore, so the record notes that the sweep
     * reached the Keystore.
     */
    private fun sweepThatRan(keeping: Int) =
        KeystoreCall("sweepOrphanAliases([$keeping])", reachedKeystore = true, whileLatched = false)

    /** The name of each wrap, delete and sweep of a Secret Key alias that this process asks for from now on. */
    private fun watchTheSecretKeyAliasWork(): List<String> {
        val work = CopyOnWriteArrayList<String>()
        skWrapper.onKeystoreWork = { call -> work += call }
        return work
    }

    /**
     * Stores [vault] with the vault key [vaultKey], the way the version of 1Key that made it
     * left it, then starts 1Key on it. A password copy holds [passwordCopyKey], which only a
     * test of copies that disagree sets apart from [vaultKey]. Returns [vaultKey].
     */
    private suspend fun storeVault(
        vault: Vault,
        vaultKey: ByteArray = newVaultKey(),
        passwordCopyKey: ByteArray = vaultKey,
    ): ByteArray {
        require(vault.kdfVersion != KDF_LEGACY_PBKDF2 || (!vault.withSecretKey && !vault.withPasswordCopy)) {
            "No vault has a Secret Key or a password copy beside a PBKDF2 check"
        }
        if (vault.withSecretKey) keystoreSecretKey = secretKey.copyOf()
        val salt = crypto.generateSalt()
        val k = keyOfTheCheck(vault.kdfVersion, salt, if (vault.withSecretKey) secretKey else null)
        val sealed = crypto.encryptString("VALID", k)
        val verifier = encode(salt, sealed.ciphertext, sealed.iv)
        val edit = prefs.edit()
            .putBoolean(SP_SETUP_COMPLETE, true)
            .putString(SP_PASSWORD_VERIFIER, verifier)
            .putInt(SP_KDF_VERSION, vault.kdfVersion)
        if (vault.kdfVersion == KDF_V3_CUSTOM) {
            edit.putInt(SP_KDF_CUSTOM_M, CUSTOM_PARAMS.mCostKiB / 1024).putInt(SP_KDF_CUSTOM_T, CUSTOM_PARAMS.tCost)
        }
        val key = SecretKeySpec(vaultKey, "AES")
        if (vault.quick == Quick.V1) {
            val wrapped = crypto.wrapKey(key, crypto.getOrCreateLegacyKeystoreKey())
            edit.putString(SP_WRAPPED_KEY_CT, encode(wrapped.ciphertext))
                .putString(SP_WRAPPED_KEY_IV, encode(wrapped.iv))
        }
        if (vault.quick == Quick.V2) {
            val wrapped = crypto.wrapKey(key, crypto.createUpgradedKeystoreKey())
            edit.putString(SP_WRAPPED_KEY_CT_V2, encode(wrapped.ciphertext))
                .putString(SP_WRAPPED_KEY_IV_V2, encode(wrapped.iv))
                .putBoolean(SP_KEYSTORE_UPGRADED, true)
        }
        if (vault.withPasswordCopy) {
            val spec = PasswordCopySpec.forParams(vault.kdfVersion, paramsOf(vault.kdfVersion))
            val passwordCopy = copies.sealPasswordCopyOnly(k, verifier, spec, SecretKeySpec(passwordCopyKey, "AES"))
            edit.putString(SP_VK_PW_COPY, passwordCopy).putString(SP_VK_PW_SINCE, bootStamp.now())
        }
        if (vault.withSecretKey) {
            edit.putBoolean(SP_SECRET_KEY_ENABLED, true)
                .putString(SP_SECRET_KEY_WRAPPED, skWrapper.wrap(secretKey.copyOf(), 1))
                .putInt(SP_SK_ACTIVE_ALIAS_VERSION, 1)
        }
        assertTrue("The vault must reach the disk", edit.commit())
        restart()
        return vaultKey
    }

    /** K of a password check of [kdfVersion] with [salt]: PBKDF2's for [KDF_LEGACY_PBKDF2], otherwise Argon2id's. */
    private fun keyOfTheCheck(kdfVersion: Int, salt: ByteArray, secretKey: ByteArray?): SecretKey = when {
        kdfVersion == KDF_LEGACY_PBKDF2 -> crypto.deriveKeyFromPassword(password.toCharArray(), salt)
        secretKey != null -> crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(
            password.toCharArray(),
            secretKey,
            salt,
            paramsOf(kdfVersion),
        )
        else -> crypto.deriveKeyFromPasswordArgon2id(password.toCharArray(), salt, paramsOf(kdfVersion))
    }

    /** The Argon2id parameters of [kdfVersion], with [CUSTOM_PARAMS] for [KDF_V3_CUSTOM]. */
    private fun paramsOf(kdfVersion: Int): KdfParams =
        kdfParamsForStoredVersion(kdfVersion) { CUSTOM_PARAMS.mCostKiB / 1024 to CUSTOM_PARAMS.tCost }

    /**
     * K as an unlock derives it from the stored state for [typed]: with the salt of the stored
     * check, the Argon2id parameters of the stored kdf_version and custom values, and the Secret
     * Key when [withTheSecretKey].
     */
    private fun kOf(
        typed: String,
        withTheSecretKey: Boolean = prefs.getBoolean(SP_SECRET_KEY_ENABLED, false),
    ): SecretKey {
        val salt = Base64.decode(storedCheck().split(":")[0], Base64.NO_WRAP)
        val params = kdfParamsForStoredVersion(prefs.getInt(SP_KDF_VERSION, KDF_LEGACY_PBKDF2)) {
            prefs.getInt(SP_KDF_CUSTOM_M, -1) to prefs.getInt(SP_KDF_CUSTOM_T, -1)
        }
        return deriveK(typed, salt, params, withTheSecretKey)
    }

    /**
     * K of the check that [staged], what the disk held after Phase 1, stages for the master
     * password: with the salt of the staged check, the parameters of the staged kdf_version and
     * custom values, and the Secret Key when the vault has it on.
     */
    private fun stagedK(staged: Map<String, Any>): SecretKey {
        val salt = Base64.decode(staged.string(SP_KDF_PENDING_VERIFIER).split(":")[0], Base64.NO_WRAP)
        val params = kdfParamsForStoredVersion(staged.getValue(SP_KDF_PENDING_VERSION) as Int) {
            staged.getValue(SP_KDF_PENDING_CUSTOM_M) as Int to staged.getValue(SP_KDF_PENDING_CUSTOM_T) as Int
        }
        return deriveK(password, salt, params, withTheSecretKey = staged[SP_SECRET_KEY_ENABLED] == true)
    }

    /**
     * K of the check that [staged], what the disk held after Phase 1 of a Secret Key change, stages
     * for the master password: with the salt of the staged check, the parameters of the stored
     * strength, which the change leaves as it is, and [secretKey] as the new Secret Key, or none
     * when it is null.
     */
    private fun skStagedK(staged: Map<String, Any>, secretKey: ByteArray?): SecretKey {
        val salt = Base64.decode(staged.string(SP_SK_PENDING_VERIFIER).split(":")[0], Base64.NO_WRAP)
        val params = kdfParamsForStoredVersion(staged.getValue(SP_KDF_VERSION) as Int) {
            staged.getValue(SP_KDF_CUSTOM_M) as Int to staged.getValue(SP_KDF_CUSTOM_T) as Int
        }
        return passwordK(salt, params, secretKey)
    }

    /**
     * K as an unlock derives it from the stored check and strength for the master password, but
     * with [secretKey] as the Secret Key, or with none when it is null, whatever the Keystore
     * keeps: K of a Secret Key that a change replaced or turned off.
     */
    private fun kOfTheCheckWith(secretKey: ByteArray?): SecretKey {
        val salt = Base64.decode(storedCheck().split(":")[0], Base64.NO_WRAP)
        val params = kdfParamsForStoredVersion(prefs.getInt(SP_KDF_VERSION, KDF_LEGACY_PBKDF2)) {
            prefs.getInt(SP_KDF_CUSTOM_M, -1) to prefs.getInt(SP_KDF_CUSTOM_T, -1)
        }
        return passwordK(salt, params, secretKey)
    }

    /** K of the master password with [salt] and [params], and with [secretKey] when it is not null. */
    private fun passwordK(salt: ByteArray, params: KdfParams, secretKey: ByteArray?): SecretKey =
        if (secretKey == null) {
            crypto.deriveKeyFromPasswordArgon2id(password.toCharArray(), salt, params)
        } else {
            crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(password.toCharArray(), secretKey, salt, params)
        }

    private fun deriveK(typed: String, salt: ByteArray, params: KdfParams, withTheSecretKey: Boolean): SecretKey =
        if (withTheSecretKey) {
            val keystoreSecretKey = checkNotNull(keystoreSecretKey) { "The Keystore wraps no Secret Key" }
            crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(typed.toCharArray(), keystoreSecretKey, salt, params)
        } else {
            crypto.deriveKeyFromPasswordArgon2id(typed.toCharArray(), salt, params)
        }

    /** Whether the stored password check opens to "VALID" under [k]. */
    private fun checkOpens(k: SecretKey): Boolean = checkOpens(storedCheck(), k)

    /** The stored password check. */
    private fun storedCheck(): String =
        checkNotNull(prefs.getString(SP_PASSWORD_VERIFIER, null)) { "No password check stored" }

    /** Whether [verifier], a password check as the store keeps it, opens to "VALID" under [k]. */
    private fun checkOpens(verifier: String, k: SecretKey): Boolean {
        val parts = verifier.split(":")
        check(parts.size == 3) { "The password check is not in three parts" }
        val sealed = EncryptedData(Base64.decode(parts[1], Base64.NO_WRAP), Base64.decode(parts[2], Base64.NO_WRAP))
        return runCatching { crypto.decryptString(sealed, k) }.getOrNull() == "VALID"
    }

    /** Changes the last byte of the stored password copy, inside its tag, so that its tag fails. */
    private fun breakThePasswordCopy() {
        val blob = Base64.decode(checkNotNull(prefs.getString(SP_VK_PW_COPY, null)), Base64.NO_WRAP)
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 1).toByte()
        assertTrue(prefs.edit().putString(SP_VK_PW_COPY, Base64.encodeToString(blob, Base64.NO_WRAP)).commit())
    }

    /**
     * Removes the quick copy, both pairs and ks_upgraded, from the auth store, and restarts 1Key,
     * so that no key is held and only the password copy is left to open the vault.
     */
    private suspend fun removeTheQuickCopy() {
        val edit = prefs.edit()
        QUICK_COPY_KEYS.forEach { edit.remove(it) }
        assertTrue("The quick copy must be gone from the disk", edit.commit())
        restart()
        assertEquals("No quick copy", emptyMap<String, Any>(), quickCopyOnDisk())
    }

    /**
     * Notes what the disk holds right after the first save that stages a password copy under
     * [stagedCopyKey]: the save of Phase 1, of a strength change by default. Listeners hear
     * about a save before it returns, once it is on disk.
     */
    private fun watchTheStagingSave(
        stagedCopyKey: String = SP_KDF_PENDING_VK_PW_COPY,
    ): AtomicReference<Map<String, Any>?> {
        val staged = AtomicReference<Map<String, Any>?>()
        prefs.registerOnSharedPreferenceChangeListener { store, key ->
            if (key == stagedCopyKey && store.contains(key)) staged.compareAndSet(null, prefs.onDisk())
        }
        return staged
    }

    /** Every key that a save changes from now on, in memory, whether or not it reaches the disk. */
    private fun watchChangedKeys(): Set<String> {
        val changed = CopyOnWriteArraySet<String>()
        prefs.registerOnSharedPreferenceChangeListener { _, key -> if (key != null) changed += key }
        return changed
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

    /**
     * The process dies with [disk] on the disk of the auth store. 1Key then starts again on it,
     * with the Keystore, the Secret Key wrap and the settings of the device as they are.
     */
    private suspend fun dieWithOnDisk(disk: Map<String, Any>) {
        prefs = SimulatedDiskPrefs()
        val edit = prefs.edit()
        for ((key, value) in disk) {
            when (value) {
                is String -> edit.putString(key, value)
                is Int -> edit.putInt(key, value)
                is Long -> edit.putLong(key, value)
                is Boolean -> edit.putBoolean(key, value)
                else -> error("No value of this type is kept in the auth store: $key")
            }
        }
        assertTrue("The disk of the dead process", edit.commit())
        assertEquals(disk, prefs.onDisk())
        restart()
    }

    private fun newVaultKey(): ByteArray = ByteArray(32).also(SecureRandom()::nextBytes)

    /** Each part as Base64 (NO_WRAP), joined with ':'. */
    private fun encode(vararg parts: ByteArray): String =
        parts.joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }

    private fun Map<String, Any>.string(key: String): String = getValue(key) as String

    /** The five keys of the quick copy that the disk holds: both pairs and ks_upgraded. */
    private fun quickCopyOnDisk(): Map<String, Any> = prefs.onDisk().filterKeys { it in QUICK_COPY_KEYS }

    /** The custom KDF values that the disk holds. */
    private fun customValuesOnDisk(): Map<String, Any> =
        prefs.onDisk().filterKeys { it == SP_KDF_CUSTOM_M || it == SP_KDF_CUSTOM_T }

    /** The keys whose values differ between [before] and [after], removed or added ones among them. */
    private fun changedKeys(before: Map<String, *>, after: Map<String, *>): Set<String> =
        (before.keys + after.keys).filterTo(HashSet()) { before[it] != after[it] }

    /** What the doubles held at one moment. */
    private class Seen(
        val disk: Map<String, Any>,
        val saves: Int,
        val keysCreated: List<String>,
        val keysDeleted: List<String>,
    )

    private fun seen() = Seen(prefs.onDisk(), prefs.commitCount, crypto.keysCreated, crypto.keysDeleted)

    /** No save since [seen], and memory holds what the disk holds. */
    private fun assertNothingSaved(what: String, seen: Seen) {
        assertEquals("$what: no save", seen.saves, prefs.commitCount)
        assertEquals("$what: the disk as it was", seen.disk, prefs.onDisk())
        assertEquals("$what: memory as the disk", prefs.onDisk(), prefs.all)
    }

    /** No Keystore key made or deleted since [seen]. */
    private fun assertNoKeystoreWork(what: String, seen: Seen) {
        assertEquals("$what: no Keystore key made", seen.keysCreated, crypto.keysCreated)
        assertEquals("$what: no Keystore key deleted", seen.keysDeleted, crypto.keysDeleted)
    }

    /**
     * The vault is open with [vaultKey], and the Secret Key holder holds [heldSecretKey] when
     * [withSecretKey], and nothing otherwise.
     */
    private fun assertOpened(
        what: String,
        result: AppResult<Unit>,
        vaultKey: ByteArray,
        withSecretKey: Boolean = false,
        heldSecretKey: ByteArray = secretKey,
    ) {
        assertTrue("$what: expected success, got $result", result is AppResult.Success)
        assertTrue("$what: the vault must be open", keyHolder.isUnlocked())
        assertArrayEquals("$what: with its own key", vaultKey, keyHolder.requireKey().encoded)
        if (withSecretKey) {
            assertArrayEquals("$what: the Secret Key must be held", heldSecretKey, skHolder.withBytes { it.copyOf() })
        } else {
            assertFalse("$what: no Secret Key may be held", skHolder.isPresent())
        }
    }

    /** The call failed as [expected] does: an [AuthFailure] of its class, with its text. */
    private fun assertFailure(what: String, result: AppResult<Unit>, expected: AuthFailure) =
        assertFailure(what, result, expected.javaClass, expected.message)

    /** The call failed with an [AuthFailure] of [cause], not counted as a failed attempt, with [text]. */
    private fun assertFailure(what: String, result: AppResult<Unit>, cause: Class<out AuthFailure>, text: String?) {
        assertTrue("$what: expected an error, got $result", result is AppResult.Error)
        val failure = (result as AppResult.Error).exception
        assertEquals("$what: the failure", cause, failure.javaClass)
        assertEquals("$what: the text", text, result.message)
        assertEquals(
            "$what: a failed attempt only for a wrong password",
            failure is AuthFailure.WrongMasterPassword,
            failure.isWrongCredential(),
        )
    }

    private fun assertSuccess(what: String, result: AppResult<*>) {
        assertTrue("$what: expected success, got $result", result is AppResult.Success)
    }

    /** [encoded], a password copy, opens under [k] to [vaultKey]. */
    private fun assertCopyOpensTo(what: String, encoded: String, k: SecretKey, vaultKey: ByteArray) {
        val opened = copies.openPasswordCopyFrom(encoded, k)
        assertTrue("$what: the password copy must open, got $opened", opened is CopyOpen.Opened)
        assertArrayEquals("$what: to the vault key", vaultKey, (opened as CopyOpen.Opened).key.encoded)
    }

    /** The stored password copy opens with K from the master password to [vaultKey]. */
    private fun assertPasswordCopyOpensTo(what: String, vaultKey: ByteArray) {
        val stored = checkNotNull(prefs.onDisk()[SP_VK_PW_COPY] as String?) { "$what: no password copy on disk" }
        assertCopyOpensTo(what, stored, kOf(password), vaultKey)
    }

    private fun migratorLogs(): List<String> = ShadowLog.getLogsForTag("KdfMigrator").map { it.msg }

    /** A new device with nothing stored, an empty Keystore, and 1Key started on it. Its logs start empty. */
    private suspend fun newDevice() {
        ShadowLog.clear()
        prefs = SimulatedDiskPrefs()
        crypto = StrengthCrypto()
        bootStamp = FakeBootStamp(context)
        keystoreSecretKey = null
        // DataStore creates the file on first write, so it must not exist yet.
        val file = File(tempFolder.root, "strength_password_copy_${devices++}.preferences_pb")
        dataStore = PreferenceDataStoreFactory.create(scope = newScope(), produceFile = { file })
        startProcess()
    }

    /** Restarts 1Key on the device: memory is read again from the disk. */
    private suspend fun restart() {
        prefs.restart()
        startProcess()
    }

    /** The device restarts: the next boot count, a clock that starts again, and 1Key started anew. */
    private suspend fun nextBoot() {
        bootStamp.stamp = "${bootStamp.stamp.substringBefore(':').toInt() + 1}:60000"
        restart()
    }

    /**
     * Starts a process on the device as it is: a new guard, migrator, repository and in-memory
     * state, with the Secret Key that the Keystore keeps. The migrator shares the stored copies,
     * the key held and the boot stamp with the repository, as in the app. Waits for the start-up
     * work, and for the recovery that follows it.
     */
    private suspend fun startProcess() {
        guard = AuthStoreGuard(prefs)
        skWrapper = InMemorySkWrapper(prefs, guard)
        keystoreSecretKey?.let { skWrapper.wrap(it, 1) }
        copies = VaultKeyCopies(prefs, crypto, Build.VERSION.SDK_INT) { true }
        keyHolder = VaultKeyHolder()
        skHolder = SecretKeyHolder()
        migrator = KdfMigrator(prefs, crypto, EveryPreset(context), skWrapper, guard, copies, keyHolder, bootStamp)
        val appScope = newScope()
        repo = AuthRepositoryImpl(
            dataStore = dataStore,
            authPrefs = prefs,
            guard = guard,
            crypto = crypto,
            vaultKeyCopies = copies,
            bootStamp = bootStamp,
            keyHolder = keyHolder,
            vaultVersionTracker = VaultVersionTracker(dataStore),
            syncEngine = NoSync,
            kdfMigrator = migrator,
            secretKeyWrapper = skWrapper,
            secretKeyHolder = skHolder,
            appScope = appScope,
        )
        appScope.coroutineContext.job.children.toList().forEach { it.join() }
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    /** A phone on which every fixed strength may be chosen. */
    private class EveryPreset(context: Context) : DeviceCapacityDetector(context) {
        override fun snapshot() = CapacitySnapshot(
            totalRamMb = 8_192L,
            isLowRamDevice = false,
            availableCores = 8,
            socModel = "unknown",
            maxArgon2MemoryMb = 1024,
            recommendedPreset = KdfPreset.HARDENED,
            enabledPresets = KdfPreset.entries.filter { it != KdfPreset.CUSTOM }.toSet(),
        )
    }

    /**
     * [TestCrypto] with a K that depends on the Argon2id parameters, as in
     * AuthRepositoryPasswordCopyFlowsTest: the two derivations that take them also hash every
     * field of the [KdfParams] into K, so a check or copy made with other parameters than those
     * that the stored kdf_version stands for opens neither in an unlock nor with [kOf].
     *
     * It counts each decryption with an AAD, which only a password copy has, in
     * [passwordCopyOpens], and each load of a Keystore key, which only an open of the quick copy
     * makes, in [keystoreLoads]. While [passwordCopyOpenError] is set, each decryption with an
     * AAD throws it: a failure that is not a tag failure. [nextPasswordCopyOpenError] is thrown
     * by the next such decryption only, which then clears it.
     */
    private class StrengthCrypto : TestCrypto() {
        val passwordCopyOpens = AtomicInteger()
        val keystoreLoads = AtomicInteger()
        @Volatile var passwordCopyOpenError: Exception? = null
        @Volatile var nextPasswordCopyOpenError: Exception? = null

        override fun deriveKeyFromPasswordArgon2id(password: CharArray, salt: ByteArray, params: KdfParams): SecretKey =
            withParams(super.deriveKeyFromPasswordArgon2id(password, salt, params), params)

        override fun deriveKeyFromPasswordWithSecretKeyArgon2id(
            password: CharArray,
            secretKey: ByteArray,
            salt: ByteArray,
            params: KdfParams,
        ): SecretKey =
            withParams(super.deriveKeyFromPasswordWithSecretKeyArgon2id(password, secretKey, salt, params), params)

        override fun loadKeystoreKey(alias: String): SecretKey? {
            keystoreLoads.incrementAndGet()
            return super.loadKeystoreKey(alias)
        }

        override fun decrypt(data: EncryptedData, key: SecretKey, aad: ByteArray?): ByteArray {
            if (aad != null) {
                passwordCopyOpens.incrementAndGet()
                passwordCopyOpenError?.let { throw it }
                nextPasswordCopyOpenError?.let {
                    nextPasswordCopyOpenError = null
                    throw it
                }
            }
            return super.decrypt(data, key, aad)
        }

        /** A key made with SHA-256 from [key]'s bytes and every field of [params]. */
        private fun withParams(key: SecretKey, params: KdfParams): SecretKey {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(key.encoded)
            for (field in intArrayOf(params.mCostKiB, params.tCost, params.parallelism, params.hashLengthBytes)) {
                digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(field).array())
            }
            return SecretKeySpec(digest.digest(), "AES")
        }
    }

    private companion object {
        /** The custom strength of the stored vaults of [KDF_V3_CUSTOM]: 1 GiB and 16 iterations, above every preset. */
        val CUSTOM_PARAMS = KdfParams(mCostKiB = 1024 * 1024, tCost = 16, parallelism = 1)

        /** The custom strength that a change moves to: 96 MiB and 3 iterations. */
        val NEW_CUSTOM_PARAMS = KdfParams(mCostKiB = 96 * 1024, tCost = 3, parallelism = 1)

        val HARDENED_PARAMS = KdfPreset.HARDENED.toKdfParams()

        /** The keys that Phase 1 of a change to a fixed strength adds. */
        val STAGED_KEYS = setOf(
            SP_KDF_PENDING_VERSION,
            SP_KDF_PENDING_VERIFIER,
            SP_KDF_PENDING_DIGEST,
            SP_KDF_PENDING_STARTED_AT,
            SP_KDF_PENDING_VK_PW_COPY,
        )

        /** The keys that Phase 1 of a Secret Key change adds, the staged password copy among them. */
        val SK_STAGED_KEYS = setOf(
            SP_SK_PENDING_VERIFIER,
            SP_SK_PENDING_DIGEST,
            SP_SK_PENDING_STARTED_AT,
            SP_SK_PENDING_TRANSITION_TYPE,
            SP_SK_PENDING_ENABLED,
            SP_SK_PENDING_VK_PW_COPY,
        )

        /** The keys that the save of a new wrapped Secret Key adds before Phase 1: it, and its alias version. */
        val SK_STAGED_WRAP_KEYS = setOf(SP_SK_PENDING_WRAPPED, SP_SK_PENDING_ALIAS_VERSION)

        val QUICK_COPY_KEYS = setOf(
            SP_WRAPPED_KEY_CT,
            SP_WRAPPED_KEY_IV,
            SP_WRAPPED_KEY_CT_V2,
            SP_WRAPPED_KEY_IV_V2,
            SP_KEYSTORE_UPGRADED,
        )
    }
}
