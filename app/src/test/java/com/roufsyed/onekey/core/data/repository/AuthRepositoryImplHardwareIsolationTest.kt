package com.roufsyed.onekey.core.data.repository

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.HardwareKeyIsolationProbe
import com.roufsyed.onekey.core.security.HardwareKeyIsolationStatus
import com.roufsyed.onekey.core.security.HardwareKeyIsolationTier
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V1
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V2
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.KeyIsolationFacts
import com.roufsyed.onekey.core.security.SP_KEYSTORE_UPGRADED
import com.roufsyed.onekey.core.security.SP_PIN_HASH
import com.roufsyed.onekey.core.security.SP_VK_PW_COPY
import com.roufsyed.onekey.core.security.SP_VK_PW_SINCE
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_CT
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_CT_V2
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_IV
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_IV_V2
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.NoSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * What AuthRepositoryImpl tells the hardware isolation check of Settings
 * (HardwareKeyIsolationProbe.refresh): whether the vault is master-password-only, that is set
 * up, with no entry of either pair of the quick copy stored, and PIN and biometric unlock both
 * off. It reports once at start, after its start-up work, and after every operation that can
 * change that. A sign-up, a restore, an unlock or a turn-on of biometric unlock that seals or
 * moves the quick copy, a PIN set, a turn-on of biometric unlock, a reset and a clear of
 * everything report false; an unlock that removes the quick copy reports true; a turn-off of
 * biometric unlock and a removal of the PIN, which may remove the quick copy as well, report
 * what the store then says. It never reports true while an entry of the quick copy is stored,
 * nor while PIN or biometric unlock is on or cannot be read.
 *
 * Runs the real repository on [SimulatedDiskPrefs], [TestCrypto] for the Keystore keys and
 * Argon2id, and a real DataStore; [FaultyPrefs] and [FaultyDataStore] can make their reads, or
 * a save of the DataStore, fail. Each report is recorded in the order it came, per process.
 * Vaults are made by the real sign-up, then changed in the store the way a downgrade or a lost
 * quick copy leaves them, and 1Key is started on them. Two tests start 1Key through the
 * constructor that Hilt uses instead, to show that its reports reach a real
 * [HardwareKeyIsolationProbe].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthRepositoryImplHardwareIsolationTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private val scopes = mutableListOf<CoroutineScope>()
    private var devices = 0

    // One device; newDevice() replaces them all.
    private lateinit var disk: SimulatedDiskPrefs
    private lateinit var prefs: FaultyPrefs
    private lateinit var crypto: TestCrypto
    private lateinit var dataStore: FaultyDataStore
    private lateinit var bootStamp: FakeBootStamp

    // One process on that device; startProcess() replaces them all.
    private lateinit var repo: AuthRepositoryImpl

    /** What the repository of this process reported, in order. */
    private var reports: List<Boolean> = emptyList()

    private val password = "correct horse battery"
    private val pin = "246810"
    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 7 + 3).toByte() }

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        runBlocking { newDevice() }
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    // -- At start ----------------------------------------------------------------------------

    @Test fun start_reports_false_without_a_vault() {
        assertEquals(listOf(false), reports)
    }

    @Test fun start_reports_false_while_a_quick_copy_is_stored_with_PIN_and_biometric_off() = runBlocking {
        signUp()
        restart()

        assertEquals(listOf(false), reports)
    }

    @Test fun start_reports_true_for_a_vault_with_no_quick_copy_and_PIN_and_biometric_off() = runBlocking {
        // With the Keystore key of the quick copy left over (T3), and without it (S3).
        for (keyLeftOver in listOf(true, false)) {
            newDevice()
            signUp()
            removeFromTheStore(QUICK_COPY_ENTRIES)
            if (!keyLeftOver) loseTheQuickCopyKeys()
            restart()

            assertEquals("Keystore key left over: $keyLeftOver", listOf(true), reports)
        }
    }

    @Test fun start_reports_false_while_PIN_or_biometric_unlock_is_on_without_a_quick_copy() = runBlocking {
        signUp()
        assertSuccess("the PIN set", setupPin())
        removeFromTheStore(QUICK_COPY_ENTRIES)
        restart()
        assertEquals("PIN unlock on", listOf(false), reports)

        newDevice()
        signUp()
        removeFromTheStore(QUICK_COPY_ENTRIES)
        dataStore.edit { it[KEY_BIOMETRIC_ENABLED] = true }
        restart()
        assertEquals("Biometric unlock on", listOf(false), reports)
    }

    @Test fun start_reports_false_with_any_entry_of_either_pair_stored() = runBlocking {
        // Each entry alone: half a pair of either pair.
        for (entry in QUICK_COPY_ENTRIES) {
            newDevice()
            signUp()
            removeFromTheStore(QUICK_COPY_ENTRIES - entry)
            disk.edit().putString(entry, "left over").commit()
            restart()

            assertEquals(entry, listOf(false), reports)
        }
        // A whole pair, but not the one that ks_upgraded names.
        newDevice()
        signUp()
        val v2 = disk.onDisk()
        removeFromTheStore(QUICK_COPY_ENTRIES)
        disk.edit()
            .putString(SP_WRAPPED_KEY_CT, v2.getValue(SP_WRAPPED_KEY_CT_V2) as String)
            .putString(SP_WRAPPED_KEY_IV, v2.getValue(SP_WRAPPED_KEY_IV_V2) as String)
            .putBoolean(SP_KEYSTORE_UPGRADED, true)
            .commit()
        restart()
        assertEquals("the other pair", listOf(false), reports)
    }

    @Test fun start_reports_false_when_a_setting_or_the_quick_copy_cannot_be_read() = runBlocking {
        // A vault with no quick copy and PIN and biometric off, each time with one read failing.
        newPasswordOnlyVault()
        // The read of the start-up work succeeds; the next, that of the biometric setting, fails.
        dataStore.failReadsAfter(1)
        restart()
        assertEquals("biometric setting unreadable", listOf(false), reports)

        newPasswordOnlyVault()
        prefs.unreadable = setOf(SP_PIN_HASH)
        restart()
        assertEquals("PIN setting unreadable", listOf(false), reports)

        newPasswordOnlyVault()
        prefs.unreadable = setOf(SP_WRAPPED_KEY_CT_V2)
        restart()
        assertEquals("quick copy unreadable", listOf(false), reports)
    }

    // -- After each operation ----------------------------------------------------------------

    @Test fun every_sign_up_and_the_restore_report_false() = runBlocking {
        val signUps = mapOf<String, suspend () -> AppResult<Unit>>(
            "setupMasterPassword" to { repo.setupMasterPassword(password.toCharArray()) },
            "setupMasterPasswordOptingOutOfSecretKey" to {
                repo.setupMasterPasswordOptingOutOfSecretKey(password.toCharArray())
            },
            "setupMasterPasswordWithSecretKey" to {
                repo.setupMasterPasswordWithSecretKey(password.toCharArray(), secretKey.copyOf())
            },
            "setupWithSecretKeyFromBackup" to {
                repo.setupWithSecretKeyFromBackup(password.toCharArray(), secretKey.copyOf())
            },
        )
        for ((name, signUp) in signUps) {
            newDevice()
            assertEquals("$name: before", listOf(false), reports)

            assertSuccess(name, signUp())

            assertEquals(name, listOf(false, false), reports)
        }
    }

    @Test fun an_unlock_reports_false_after_it_seals_or_moves_the_quick_copy_and_nothing_otherwise() = runBlocking {
        // The quick copy is missing while PIN unlock is on: the unlock seals it again.
        signUp()
        assertSuccess("the PIN set", setupPin())
        removeFromTheStore(QUICK_COPY_ENTRIES)
        restart()
        assertSuccess("the unlock that seals the quick copy", unlock())
        assertEquals("sealed", listOf(false, false), reports)
        assertTrue("The quick copy is stored again", SP_WRAPPED_KEY_CT_V2 in disk.onDisk())

        // The quick copy is on the legacy key, PIN unlock is on, and the password copy is from
        // an earlier boot: the unlock moves the quick copy to the upgraded key.
        newDevice()
        crypto.failUpgradedKey = true
        signUp()
        crypto.failUpgradedKey = false
        assertSuccess("the PIN set", setupPin())
        assertTrue("The quick copy is on the legacy key", SP_WRAPPED_KEY_CT in disk.onDisk())
        nextBoot()
        assertSuccess("the unlock that moves the quick copy", unlock())
        assertEquals("moved", listOf(false, false), reports)
        assertTrue("The quick copy moved", SP_WRAPPED_KEY_CT_V2 in disk.onDisk() && SP_WRAPPED_KEY_CT !in disk.onDisk())

        // Only the password copy is sealed again: no report.
        newDevice()
        signUp()
        removeFromTheStore(setOf(SP_VK_PW_COPY, SP_VK_PW_SINCE))
        restart()
        assertSuccess("the unlock that seals the password copy", unlock())
        assertTrue("The password copy is stored again", SP_VK_PW_COPY in disk.onDisk())
        assertEquals("password copy only", listOf(false), reports)

        // Nothing to repair: no report.
        newDevice()
        signUp()
        restart()
        assertSuccess("the unlock", unlock())
        assertEquals("nothing repaired", listOf(false), reports)
    }

    @Test fun an_unlock_that_removes_the_quick_copy_reports_true() = runBlocking {
        // PIN and biometric unlock off, and the password copy from an earlier boot: the unlock
        // removes the quick copy, and reports true at once.
        signUp()
        nextBoot()
        assertEquals("at start, with the quick copy", listOf(false), reports)

        assertSuccess("the unlock", unlock())

        assertTrue("The quick copy is gone", disk.onDisk().keys.none { it in QUICK_COPY_ENTRIES })
        assertEquals(listOf(false, true), reports)
    }

    @Test fun a_PIN_set_reports_false() = runBlocking {
        newPasswordOnlyVault()
        assertEquals(listOf(true), reports)

        // Refused on the locked vault: nothing changed, so nothing is reported.
        assertTrue("A locked vault gets no PIN", setupPin() is AppResult.Error)
        assertEquals("after the refused PIN set", listOf(true), reports)

        // No quick copy and no quick unlock: the unlock repairs nothing.
        assertSuccess("the unlock", unlock())
        assertEquals("after the unlock", listOf(true), reports)

        assertSuccess("the PIN set", setupPin())
        assertEquals(listOf(true, false), reports)
    }

    @Test fun a_turn_on_of_biometric_unlock_reports_false_also_when_its_setting_cannot_be_saved() = runBlocking {
        newPasswordOnlyVault()
        assertSuccess("the unlock", unlock())

        assertSuccess("the turn-on", enableBiometric())

        assertEquals("the turn-on seals a quick copy, then saves the setting", listOf(true, false, false), reports)
        assertEquals("Biometric unlock on", true, dataStore.data.first()[KEY_BIOMETRIC_ENABLED])

        // The setting cannot be saved: the quick copy that the turn-on sealed stays.
        newPasswordOnlyVault()
        assertSuccess("the unlock", unlock())
        dataStore.failNextSave()

        val result = enableBiometric()

        assertEquals(
            "the turn-on fails",
            "Could not turn on biometric unlock. Try again.",
            (result as? AppResult.Error)?.message,
        )
        assertTrue("The quick copy is stored", SP_WRAPPED_KEY_CT_V2 in disk.onDisk())
        assertEquals("not master-password-only", listOf(true, false), reports)
    }

    @Test fun a_turn_off_of_biometric_unlock_reports_what_the_store_then_says() = runBlocking {
        // A quick copy is stored.
        signUp()
        dataStore.edit { it[KEY_BIOMETRIC_ENABLED] = true }
        restart()
        assertSuccess("the turn-off", repo.disableBiometricUnlock())
        assertEquals("with a quick copy", listOf(false, false), reports)

        // No quick copy and no PIN.
        newDevice()
        signUp()
        removeFromTheStore(QUICK_COPY_ENTRIES)
        dataStore.edit { it[KEY_BIOMETRIC_ENABLED] = true }
        restart()
        assertSuccess("the turn-off", repo.disableBiometricUnlock())
        assertEquals("without a quick copy", listOf(false, true), reports)
    }

    @Test fun a_removal_of_the_PIN_reports_what_the_store_then_says() = runBlocking {
        val removals = mapOf<String, suspend () -> AppResult<*>>(
            "removePinWithPassword" to { repo.removePinWithPassword(password.toCharArray()) },
            "resetPin" to { repo.resetPin() },
        )
        for ((name, removal) in removals) {
            // A quick copy is stored.
            newDevice()
            signUp()
            assertSuccess("the PIN set", setupPin())
            assertSuccess(name, removal())
            assertEquals("$name, with a quick copy", listOf(false, false, false, false), reports)

            // No quick copy, and the vault still open in this process.
            newDevice()
            signUp()
            assertSuccess("the PIN set", setupPin())
            removeFromTheStore(QUICK_COPY_ENTRIES)
            assertSuccess(name, removal())
            assertEquals("$name, without a quick copy", listOf(false, false, false, true), reports)
        }
    }

    @Test fun a_removal_of_the_PIN_that_removes_the_quick_copy_reports_true() = runBlocking {
        // Biometric unlock off, and the password copy from an earlier boot: the removal of the
        // PIN with the master password removes the quick copy in the same save, and reports true.
        signUp()
        assertSuccess("the PIN set", setupPin())
        nextBoot()
        assertSuccess("the PIN unlock", repo.unlockWithPin(pin.toCharArray()))
        assertEquals("at start, with the quick copy", listOf(false), reports)

        assertSuccess("the removal", repo.removePinWithPassword(password.toCharArray()))

        assertTrue("The quick copy is gone", disk.onDisk().keys.none { it in QUICK_COPY_ENTRIES })
        assertEquals(listOf(false, true), reports)
    }

    @Test fun a_reset_and_a_clear_of_everything_report_false() = runBlocking {
        val clears = mapOf<String, suspend () -> AppResult<Unit>>(
            "resetVault" to { repo.resetVault() },
            "clearAll" to { repo.clearAll() },
        )
        for ((name, clear) in clears) {
            newPasswordOnlyVault()
            assertEquals("$name: before", listOf(true), reports)

            assertSuccess(name, clear())

            assertEquals(name, listOf(true, false), reports)
        }
    }

    // -- Through the constructor that Hilt uses ----------------------------------------------

    @Test fun the_constructor_that_Hilt_uses_reports_to_the_hardware_isolation_probe() = runBlocking {
        val probe = HardwareKeyIsolationProbe(
            crypto = WithAuthStoreKey(crypto),
            appScope = newScope(),
            sdkInt = 34,
            keyFacts = { key -> if (key === AUTH_STORE_KEY) TEE_FACTS else STRONGBOX_FACTS },
            strongBoxHint = { false },
        )
        // A vault with no quick copy and PIN and biometric off, and 1Key started on it through
        // the constructor that Hilt uses; then Settings starts the probe.
        signUp()
        removeFromTheStore(QUICK_COPY_ENTRIES)
        restart(probe)
        probe.start()

        val atStart = awaitProbeResult(probe) { it.passwordOnly }
        assertEquals("the auth store key's tier, at start", HardwareKeyIsolationTier.TEE, atStart.tier)

        assertSuccess("the unlock", unlock())
        assertSuccess("the PIN set", setupPin())

        val afterPinSet = awaitProbeResult(probe) { !it.passwordOnly }
        assertEquals("the quick copy key's tier, after the PIN set", HardwareKeyIsolationTier.STRONGBOX, afterPinSet.tier)
    }

    @Test fun an_unlock_that_removes_the_quick_copy_shows_password_only_without_a_restart() = runBlocking {
        val probe = HardwareKeyIsolationProbe(
            crypto = WithAuthStoreKey(crypto),
            appScope = newScope(),
            sdkInt = 34,
            keyFacts = { key -> if (key === AUTH_STORE_KEY) TEE_FACTS else STRONGBOX_FACTS },
            strongBoxHint = { false },
        )
        // A vault with its quick copy and PIN and biometric off, and 1Key started on it through
        // the constructor that Hilt uses, in a later boot than its password copy; then Settings
        // starts the probe.
        signUp()
        nextBoot(probe)
        probe.start()

        val atStart = awaitProbeResult(probe) { !it.passwordOnly }
        assertEquals("the quick copy key's tier, at start", HardwareKeyIsolationTier.STRONGBOX, atStart.tier)

        assertSuccess("the unlock that removes the quick copy", unlock())

        val afterTheUnlock = awaitProbeResult(probe) { it.passwordOnly }
        assertEquals("the auth store key's tier, after the unlock", HardwareKeyIsolationTier.TEE, afterTheUnlock.tier)
    }

    // -- Harness -----------------------------------------------------------------------------

    /** Signs up with [password]; the vault is then open, with a quick copy. */
    private suspend fun signUp() = assertSuccess("the sign-up", repo.setupMasterPassword(password.toCharArray()))

    private suspend fun setupPin(): AppResult<Unit> = repo.setupPin(pin.toCharArray())

    private suspend fun unlock(): AppResult<Unit> = repo.unlockWithPassword(password.toCharArray())

    private suspend fun enableBiometric(): AppResult<Unit> = repo.enableBiometricUnlock(password.toCharArray())

    /**
     * A new device with a master-password-only vault, locked: a sign-up whose quick copy is then
     * gone from the store, with PIN and biometric unlock off, and 1Key started again on it.
     */
    private suspend fun newPasswordOnlyVault() {
        newDevice()
        signUp()
        removeFromTheStore(QUICK_COPY_ENTRIES)
        restart()
    }

    /** Removes [keys] from the auth store, from memory and disk, behind the repository's back. */
    private fun removeFromTheStore(keys: Set<String>) {
        val edit = disk.edit()
        keys.forEach { edit.remove(it) }
        assertTrue("The store must reach the disk", edit.commit())
    }

    /** The Keystore keys of the quick copy are gone for good. */
    private fun loseTheQuickCopyKeys() {
        for (alias in listOf(KEYSTORE_ALIAS_V1, KEYSTORE_ALIAS_V2)) {
            if (crypto.keyUnder(alias) != null) crypto.loseAlias(alias)
        }
    }

    private fun assertSuccess(what: String, result: AppResult<*>) {
        assertTrue("$what must succeed, got $result", result is AppResult.Success)
    }

    /** A new device with nothing stored, an empty Keystore, and 1Key started on it. */
    private suspend fun newDevice() {
        disk = SimulatedDiskPrefs()
        prefs = FaultyPrefs(disk)
        crypto = TestCrypto()
        bootStamp = FakeBootStamp(context)
        // DataStore creates the file on first write, so it must not exist yet.
        val file = File(tempFolder.root, "hardware_isolation_${devices++}.preferences_pb")
        dataStore = FaultyDataStore(PreferenceDataStoreFactory.create(scope = newScope(), produceFile = { file }))
        startProcess()
    }

    /** Restarts 1Key on the device: memory is read again from the disk. For [probe], see [startProcess]. */
    private suspend fun restart(probe: HardwareKeyIsolationProbe? = null) {
        disk.restart()
        startProcess(probe)
    }

    /**
     * The device restarts: the next boot count, a clock that starts again, and 1Key started anew.
     * For [probe], see [startProcess].
     */
    private suspend fun nextBoot(probe: HardwareKeyIsolationProbe? = null) {
        bootStamp.stamp = "${bootStamp.stamp.substringBefore(':').toInt() + 1}:60000"
        restart(probe)
    }

    /**
     * Starts a process on the device as it is, and waits for its start-up work and first report.
     * With [probe], the process is made through the constructor that Hilt uses, which reports to
     * [probe]; [reports] then records nothing.
     */
    private suspend fun startProcess(probe: HardwareKeyIsolationProbe? = null) {
        val guard = AuthStoreGuard(prefs)
        val skWrapper = InMemorySkWrapper(prefs, guard)
        val keyHolder = VaultKeyHolder()
        val copies = vaultKeyCopiesOn(prefs, crypto)
        val kdfMigrator = KdfMigrator(
            prefs, crypto, FixedCapacity(context), skWrapper, guard,
            copies, keyHolder, bootStamp,
        )
        val processReports = CopyOnWriteArrayList<Boolean>()
        reports = processReports
        val appScope = newScope()
        repo = if (probe == null) {
            AuthRepositoryImpl(
                dataStore = dataStore,
                authPrefs = prefs,
                guard = guard,
                crypto = crypto,
                vaultKeyCopies = copies,
                bootStamp = bootStamp,
                keyHolder = keyHolder,
                vaultVersionTracker = VaultVersionTracker(dataStore),
                syncEngine = NoSync,
                kdfMigrator = kdfMigrator,
                secretKeyWrapper = skWrapper,
                secretKeyHolder = SecretKeyHolder(),
                appScope = appScope,
                reportPasswordOnly = { processReports += it },
            )
        } else {
            AuthRepositoryImpl(
                dataStore = dataStore,
                authPrefs = prefs,
                guard = guard,
                crypto = crypto,
                vaultKeyCopies = copies,
                bootStamp = bootStamp,
                keyHolder = keyHolder,
                vaultVersionTracker = VaultVersionTracker(dataStore),
                syncEngine = NoSync,
                kdfMigrator = kdfMigrator,
                secretKeyWrapper = skWrapper,
                secretKeyHolder = SecretKeyHolder(),
                appScope = appScope,
                hardwareKeyIsolationProbe = probe,
            )
        }
        appScope.coroutineContext.job.children.toList().forEach { it.join() }
    }

    /** Waits until [probe] publishes a result that [accept]s, and returns it. */
    private suspend fun awaitProbeResult(
        probe: HardwareKeyIsolationProbe,
        accept: (HardwareKeyIsolationStatus) -> Boolean,
    ): HardwareKeyIsolationStatus = withTimeout(5_000) { probe.status.filterNotNull().first { accept(it) } }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    /**
     * The auth store as the repository sees it: [store] itself, except that asking whether it
     * holds a key of [unreadable] throws SecurityException, as a read from an auth store whose
     * key cannot be used would.
     */
    private class FaultyPrefs(private val store: SimulatedDiskPrefs) : SharedPreferences by store {
        @Volatile var unreadable: Set<String> = emptySet()

        override fun contains(key: String): Boolean {
            if (key in unreadable) throw SecurityException("Simulated: the auth store cannot be read")
            return store.contains(key)
        }
    }

    /**
     * The DataStore of the device: [store] itself, except that after [failReadsAfter] every read
     * of its data throws an IOException, and the save that [failNextSave] asked for throws one
     * and writes nothing.
     */
    private class FaultyDataStore(private val store: DataStore<Preferences>) : DataStore<Preferences> {
        private val readsLeft = AtomicInteger(Int.MAX_VALUE)
        private val failNext = AtomicBoolean()

        /** After [reads] more reads that succeed, every read throws an IOException. */
        fun failReadsAfter(reads: Int) = readsLeft.set(reads)

        /** The next save throws an IOException and writes nothing. */
        fun failNextSave() = failNext.set(true)

        override val data: Flow<Preferences> = flow {
            if (readsLeft.getAndDecrement() <= 0) throw IOException("Simulated: the DataStore cannot be read")
            emitAll(store.data)
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            if (failNext.getAndSet(false)) throw IOException("Simulated: the DataStore cannot be written")
            return store.updateData(transform)
        }
    }

    /**
     * The Keystore of the device as the probe reads it: the keys of [device], and the auth store
     * key, [AUTH_STORE_KEY], under the alias that MasterKeys gives it, which [TestCrypto] does not
     * hold.
     */
    private class WithAuthStoreKey(private val device: TestCrypto) : CryptoManager() {
        override fun loadKeystoreKey(alias: String): SecretKey? =
            if (alias == AUTH_STORE_KEY_ALIAS) AUTH_STORE_KEY else device.loadKeystoreKey(alias)
    }

    private companion object {
        /** Every entry of the two pairs of the quick copy. */
        val QUICK_COPY_ENTRIES = setOf(SP_WRAPPED_KEY_CT, SP_WRAPPED_KEY_IV, SP_WRAPPED_KEY_CT_V2, SP_WRAPPED_KEY_IV_V2)

        /** The alias under which MasterKeys keeps the auth store key (MasterKey.DEFAULT_MASTER_KEY_ALIAS). */
        const val AUTH_STORE_KEY_ALIAS = "_androidx_security_master_key_"
        val AUTH_STORE_KEY: SecretKey = SecretKeySpec(ByteArray(32) { 1 }, "AES")

        /** What the probe reads of the auth store key: a key in the TEE. */
        val TEE_FACTS = KeyIsolationFacts(
            insideSecureHardware = true,
            securityLevel = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT,
        )

        /** What the probe reads of every other key: a key in StrongBox. */
        val STRONGBOX_FACTS = KeyIsolationFacts(
            insideSecureHardware = true,
            securityLevel = KeyProperties.SECURITY_LEVEL_STRONGBOX,
        )
    }
}
