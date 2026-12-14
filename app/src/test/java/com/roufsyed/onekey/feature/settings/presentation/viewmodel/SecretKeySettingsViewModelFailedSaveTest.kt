package com.roufsyed.onekey.feature.settings.presentation.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.roufsyed.onekey.core.data.repository.AppPreferencesRepositoryImpl
import com.roufsyed.onekey.core.data.repository.AuthRepositoryImpl
import com.roufsyed.onekey.core.security.AuthAttemptsStore
import com.roufsyed.onekey.core.security.AuthChanges
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.security.HardwareKeyIsolationProbe
import com.roufsyed.onekey.core.security.KDF_V3_STANDARD
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.core.security.SP_KDF_VERSION
import com.roufsyed.onekey.core.security.SP_PASSWORD_VERIFIER
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_ENABLED
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_WRAPPED
import com.roufsyed.onekey.core.security.SP_SETUP_COMPLETE
import com.roufsyed.onekey.core.security.SP_SK_ACTIVE_ALIAS_VERSION
import com.roufsyed.onekey.core.security.SP_SK_GENERATED_AT
import com.roufsyed.onekey.core.security.SP_SK_LAST_KIT_DOWNLOAD_AT
import com.roufsyed.onekey.core.security.SP_SK_OPTED_OUT
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyDisableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyEnableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyRotateUseCase
import com.roufsyed.onekey.feature.secretkey.pdf.EmergencyKitPdfGenerator
import com.roufsyed.onekey.feature.secretkey.pdf.Page1Layout
import com.roufsyed.onekey.feature.secretkey.pdf.Page2Layout
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.NoSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * What [SecretKeySettingsViewModel] does when a save of Secret Key metadata fails or is
 * refused. Each of those saves follows the change it describes (a Secret Key change, or a
 * kit file written), so it does not stop the flow: the guard undoes a failed save in
 * memory and latches, and the view model logs it and carries on, showing what the save
 * meant to write rather than the old values.
 *
 * Runs the real view model, use cases, migrator and [AuthRepositoryImpl] on
 * [SimulatedDiskPrefs]. [TestCrypto] stands in for Argon2id and [InMemorySkWrapper] for
 * the Keystore wrap of the Secret Key. The view model's work runs on one thread that
 * stands in for the main thread, so a test can wait until it has run everything it queued.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SecretKeySettingsViewModelFailedSaveTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()
    private val events = CopyOnWriteArrayList<SecretKeySettingsEvent>()

    private lateinit var context: Context
    private lateinit var prefs: SimulatedDiskPrefs
    private lateinit var guard: AuthStoreGuard
    private lateinit var crypto: TestCrypto
    private lateinit var skWrapper: InMemorySkWrapper
    private lateinit var holder: SecretKeyHolder

    private val password = "correct horse battery"
    private val secretKey = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it + 1).toByte() }
    private val generatedAt = 1_000L
    private val kitSavedAt = 2_000L
    private val kitUri: Uri = Uri.parse("content://kit.test/emergency_kit.pdf")

    @Before fun setUp() {
        Dispatchers.setMain(main)
        context = RuntimeEnvironment.getApplication()
        prefs = SimulatedDiskPrefs()
        guard = AuthStoreGuard(prefs)
        crypto = TestCrypto()
        skWrapper = InMemorySkWrapper(prefs, guard)
        holder = SecretKeyHolder()
        seedSecretKeyVault()
    }

    @After fun tearDown() {
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
        main.close()
    }

    @Test fun rotate_carries_on_when_its_metadata_save_fails_and_the_guard_undoes_it_and_latches() {
        val vm = readyViewModel()
        failTheSaveAfterTheOneThatWrites(SP_SECRET_KEY_WRAPPED)

        vm.rotate(password.toCharArray())
        awaitEvent(SecretKeySettingsEvent.RotateSucceeded)

        assertEquals("The rotate itself stands", 2, prefs.getInt(SP_SK_ACTIVE_ALIAS_VERSION, 0))
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
        assertEquals("The failed metadata save must be undone", generatedAt, prefs.getLong(SP_SK_GENERATED_AT, 0L))
        assertEquals(kitSavedAt, prefs.getLong(SP_SK_LAST_KIT_DOWNLOAD_AT, 0L))
        assertEquals(prefs.all, prefs.onDisk())
        assertMetadataNotSavedWasLogged()
        // The screen shows what the save meant to write, not the old values the guard
        // put back: the old kit was made for the old Secret Key, so the save prompt must
        // still ask for a new one.
        assertNull("No kit is saved for the new Secret Key", vm.lastKitDownloadAt.value)
        val state = vm.state.value
        assertNull(state.lastKitDownloadAtMs)
        assertTrue("The new Secret Key is shown as made now", (state.generationDateMs ?: 0L) > generatedAt)
        assertTrue("A new kit is still asked for", state.kitNotYetSavedAfterRotation)
    }

    @Test fun disable_carries_on_when_its_metadata_save_fails_and_shows_the_opt_out() {
        val vm = readyViewModel()
        failTheSaveAfterTheOneThatWrites(SP_SECRET_KEY_ENABLED)

        vm.disable(password.toCharArray())
        awaitEvent(SecretKeySettingsEvent.DisableSucceeded)

        assertFalse("The disable itself stands", prefs.getBoolean(SP_SECRET_KEY_ENABLED, true))
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
        assertEquals("The failed metadata save must be undone", generatedAt, prefs.getLong(SP_SK_GENERATED_AT, 0L))
        assertFalse(prefs.contains(SP_SK_OPTED_OUT))
        assertEquals(prefs.all, prefs.onDisk())
        assertMetadataNotSavedWasLogged()
        assertNull(vm.lastKitDownloadAt.value)
        val state = vm.state.value
        assertFalse(state.isPresent)
        assertNull(state.generationDateMs)
        assertTrue("The opt-out is shown, as the save meant to record it", state.optedOut)
    }

    @Test fun kit_save_carries_on_when_its_timestamp_save_fails_and_still_counts_the_written_kit() {
        val vm = readyViewModel()
        holder.setBytes(secretKey.copyOf())
        val kitFile = registerKitFile()
        prefs.failNextCommit()

        vm.saveKitToUri(kitUri, context)
        awaitEvent(SecretKeySettingsEvent.KitSaved)

        assertTrue("The kit must be written", kitFile.size() > 0)
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
        assertEquals("The failed timestamp save must be undone", kitSavedAt, prefs.getLong(SP_SK_LAST_KIT_DOWNLOAD_AT, 0L))
        assertEquals(prefs.all, prefs.onDisk())
        assertKitCountsForTheSavePrompt(vm)
        assertMetadataNotSavedWasLogged()
    }

    @Test fun kit_save_while_the_guard_is_latched_saves_no_timestamp_but_counts_the_written_kit() {
        val vm = readyViewModel()
        holder.setBytes(secretKey.copyOf())
        val kitFile = registerKitFile()
        latch()
        val before = prefs.all

        vm.saveKitToUri(kitUri, context)
        awaitEvent(SecretKeySettingsEvent.KitSaved)

        assertTrue("The kit must be written", kitFile.size() > 0)
        assertEquals("A latched guard must refuse the timestamp save", before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertKitCountsForTheSavePrompt(vm)
        assertMetadataNotSavedWasLogged()
    }

    // -- helpers ----------------------------------------------------------------

    /** Builds the view model, collects its events, and waits for its first read of the store. */
    private fun readyViewModel(): SecretKeySettingsViewModel {
        val vm = buildViewModel()
        newScope(main).launch(start = CoroutineStart.UNDISPATCHED) {
            vm.event.collect { events += it }
        }
        waitFor("the first read of the store") { vm.lastKitDownloadAt.value == kitSavedAt }
        return vm
    }

    private fun buildViewModel(): SecretKeySettingsViewModel {
        val appScope = newScope(Dispatchers.IO)
        // DataStore creates the file on first write, so it must not exist yet.
        val file = File(tempFolder.root, "prefs.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = appScope, produceFile = { file })
        val migrator = KdfMigrator(prefs, crypto, FixedCapacity(context), skWrapper, guard)
        val repo = AuthRepositoryImpl(
            dataStore = dataStore,
            authPrefs = prefs,
            guard = guard,
            crypto = crypto,
            keyHolder = VaultKeyHolder(),
            vaultVersionTracker = VaultVersionTracker(dataStore),
            syncEngine = NoSync,
            kdfMigrator = migrator,
            secretKeyWrapper = skWrapper,
            secretKeyHolder = holder,
            appScope = appScope,
        )
        val appPrefs = AppPreferencesRepositoryImpl(dataStore, appScope)
        return SecretKeySettingsViewModel(
            authRepository = repo,
            enableUseCase = SecretKeyEnableUseCase(migrator, holder, skWrapper),
            disableUseCase = SecretKeyDisableUseCase(migrator, holder),
            rotateUseCase = SecretKeyRotateUseCase(migrator, holder, skWrapper),
            wrapper = skWrapper,
            holder = holder,
            pdfGenerator = PlainKitPdfGenerator(),
            authAttemptsStore = AuthAttemptsStore(),
            lockReasonStore = LockReasonStore(appPrefs, appScope),
            hardwareKeyIsolationProbe = HardwareKeyIsolationProbe(crypto, appScope),
            autoLockManager = AutoLockManager(repo, appPrefs),
            authPrefs = prefs,
            authStoreGuard = guard,
        )
    }

    private fun seedSecretKeyVault() {
        // The stand-in wrap keeps the Secret Key it was given; unwrap() returns it.
        val wrapped = skWrapper.wrap(secretKey, 1)
        val salt = crypto.generateSalt()
        val key = crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(
            password = password.toCharArray(),
            secretKey = secretKey,
            salt = salt,
            params = KdfPreset.STANDARD.toKdfParams(),
        )
        val sealed = crypto.encryptString("VALID", key)
        val verifier = listOf(salt, sealed.ciphertext, sealed.iv)
            .joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }
        assertTrue(
            prefs.edit()
                .putString(SP_PASSWORD_VERIFIER, verifier)
                .putInt(SP_KDF_VERSION, KDF_V3_STANDARD)
                .putBoolean(SP_SECRET_KEY_ENABLED, true)
                .putString(SP_SECRET_KEY_WRAPPED, wrapped)
                .putInt(SP_SK_ACTIVE_ALIAS_VERSION, 1)
                .putLong(SP_SK_GENERATED_AT, generatedAt)
                .putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, kitSavedAt)
                .commit(),
        )
    }

    private fun registerKitFile(): ByteArrayOutputStream {
        val kitFile = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStream(kitUri, kitFile)
        return kitFile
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

    /** Waits for [event], then until the view model's thread has run everything queued so far. */
    private fun awaitEvent(event: SecretKeySettingsEvent) {
        waitFor("$event") { event in events }
        runBlocking { withContext(main) {} }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val met = runBlocking {
            withTimeoutOrNull(TIMEOUT_MS) {
                while (!condition()) delay(10)
                true
            }
        }
        assertTrue("Timed out waiting for $what", met == true)
    }

    /** The save prompt's Done button needs a kit saved on this device. */
    private fun assertKitCountsForTheSavePrompt(vm: SecretKeySettingsViewModel) {
        val shown = vm.lastKitDownloadAt.value
        assertTrue("The written kit must count, got $shown", shown != null && shown > kitSavedAt)
    }

    private fun assertMetadataNotSavedWasLogged() {
        val logged = ShadowLog.getLogsForTag("SecretKeySettingsVM").map { it.msg }
        assertTrue(
            "Expected the failed save to be logged, got $logged",
            logged.any { it.startsWith("Secret Key metadata not saved") },
        )
    }

    private fun newScope(dispatcher: CoroutineDispatcher): CoroutineScope =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    /** Writes the kit's text in place of a PDF: Robolectric cannot render one. */
    private class PlainKitPdfGenerator : EmergencyKitPdfGenerator() {
        override fun writePdf(page1: Page1Layout, page2: Page2Layout): ByteArray =
            "%PDF-1.4\n${page1.title.text}\n".toByteArray()
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}
