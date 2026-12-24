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
import com.roufsyed.onekey.core.security.SP_KEYSTORE_UPGRADED
import com.roufsyed.onekey.core.security.SP_PASSWORD_VERIFIER
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_ENABLED
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_WRAPPED
import com.roufsyed.onekey.core.security.SP_SETUP_COMPLETE
import com.roufsyed.onekey.core.security.SP_SK_ACTIVE_ALIAS_VERSION
import com.roufsyed.onekey.core.security.SP_SK_GENERATED_AT
import com.roufsyed.onekey.core.security.SP_SK_LAST_KIT_DOWNLOAD_AT
import com.roufsyed.onekey.core.security.SP_SK_OPTED_OUT
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_CT_V2
import com.roufsyed.onekey.core.security.SP_WRAPPED_KEY_IV_V2
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyDisableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyEnableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyRotateUseCase
import com.roufsyed.onekey.feature.secretkey.pdf.EmergencyKitPdfGenerator
import com.roufsyed.onekey.feature.secretkey.pdf.Page1Layout
import com.roufsyed.onekey.feature.secretkey.pdf.Page2Layout
import com.roufsyed.onekey.feature.secretkey.scan.bytesToCanonicalSk
import com.roufsyed.onekey.feature.secretkey.scan.formatCanonicalSkForPrint
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.NoSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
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
import javax.crypto.spec.SecretKeySpec

/**
 * What [SecretKeySettingsViewModel] does when a save of Secret Key metadata fails or is
 * refused. Each of those saves follows the change it describes (a Secret Key change, or a
 * kit file written), so it does not stop the flow: the guard undoes a failed save in
 * memory and latches, and the view model logs it and carries on, showing what the save
 * meant to write rather than the old values.
 *
 * The Emergency Kit tests further down pin the state that the view model gives the kit's
 * save prompt, and what a save does, with and without a Secret Key in memory (edge case 56
 * of the password-locked key plan). The state is Loading until the prompt first reads the
 * holder, and again once the prompt has gone (EmergencyKitSavePromptScreenTest). A read
 * that finds no Secret Key, or that throws, gives NotLoaded with the text for a Secret Key
 * that is not loaded, never Loading and never a Secret Key read earlier, and a later read
 * that finds the Secret Key gives it again. Turning Secret Key off drops it from the
 * state, and the state's own text never shows it. A save with no Secret Key writes nothing
 * and reports that text. How the screen shows each state is not tested here.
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

    // -- Emergency Kit preview and save, with and without the Secret Key --------

    @Test fun kit_prompt_shows_loading_until_it_first_reads_the_secret_key() {
        holder.setBytes(secretKey.copyOf())
        val vm = readyViewModel()

        assertEquals(
            "Nothing is read before the prompt asks",
            KitSecretKeyPreview.Loading,
            vm.kitSecretKeyPreview.value,
        )

        vm.refreshCanonicalKitPrintedForm()

        val preview = vm.kitSecretKeyPreview.value
        assertTrue("The first read must end the loading, got $preview", preview is KitSecretKeyPreview.Loaded)
    }

    @Test fun kit_prompt_shows_the_held_secret_key_in_its_printed_form() {
        holder.setBytes(secretKey.copyOf())
        val vm = readyViewModel()

        vm.refreshCanonicalKitPrintedForm()

        val preview = vm.kitSecretKeyPreview.value
        assertTrue("Expected the Secret Key, got $preview", preview is KitSecretKeyPreview.Loaded)
        assertEquals(
            "The prompt shows the Secret Key in the form the kit prints",
            formatCanonicalSkForPrint(bytesToCanonicalSk(secretKey)),
            (preview as KitSecretKeyPreview.Loaded).printedForm,
        )
    }

    @Test fun kit_preview_leaves_the_secret_key_out_of_its_text() {
        // A log line or a test message that prints the state must not print the Secret Key.
        val loaded = KitSecretKeyPreview.Loaded(formatCanonicalSkForPrint(bytesToCanonicalSk(secretKey)))

        assertEquals("Loaded", loaded.toString())
    }

    @Test fun kit_prompt_says_the_secret_key_is_not_loaded_when_the_holder_is_empty() {
        // As after a PIN or biometric unlock whose Secret Key read failed.
        val vm = readyViewModel()

        vm.refreshCanonicalKitPrintedForm()

        val preview = vm.kitSecretKeyPreview.value
        assertTrue("Expected not loaded, got $preview", preview is KitSecretKeyPreview.NotLoaded)
        assertEquals(SECRET_KEY_NOT_LOADED_TEXT, (preview as KitSecretKeyPreview.NotLoaded).message)
    }

    @Test fun kit_prompt_stops_showing_the_secret_key_once_the_holder_is_empty() {
        // The prompt showed the Secret Key. Then the vault locked, and the unlock that
        // brought the user back could not load the Secret Key. The prompt reads the holder
        // again when it comes back, and must not keep showing the Secret Key it read before.
        holder.setBytes(secretKey.copyOf())
        val vm = readyViewModel()
        vm.refreshCanonicalKitPrintedForm()
        assertTrue(vm.kitSecretKeyPreview.value is KitSecretKeyPreview.Loaded)
        holder.clear()

        vm.refreshCanonicalKitPrintedForm()

        assertEquals(KitSecretKeyPreview.NotLoaded, vm.kitSecretKeyPreview.value)
    }

    @Test fun kit_prompt_shows_the_secret_key_once_the_holder_holds_it_again() {
        // The prompt said the Secret Key is not loaded. The user then unlocked with the
        // master password, as that text asks, which put the Secret Key back in the holder.
        // The prompt reads the holder again when it comes back, on the same view model.
        val vm = readyViewModel()
        vm.refreshCanonicalKitPrintedForm()
        assertEquals(KitSecretKeyPreview.NotLoaded, vm.kitSecretKeyPreview.value)
        holder.setBytes(secretKey.copyOf())

        vm.refreshCanonicalKitPrintedForm()

        assertEquals(
            "The prompt must show the Secret Key once the holder holds it",
            KitSecretKeyPreview.Loaded(formatCanonicalSkForPrint(bytesToCanonicalSk(secretKey))),
            vm.kitSecretKeyPreview.value,
        )
    }

    @Test fun kit_prompt_counts_a_read_that_throws_as_not_loaded() {
        // No real Secret Key makes the read throw: setBytes takes 16 bytes only, and any
        // 16 bytes format. A held value of the wrong length, put past setBytes, makes the
        // formatting throw in its place.
        holdPastSetBytes(ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH - 1))
        assertEquals(
            "The holder must hold a value, so that only a throw can make the read not loaded",
            SecretKeyHolder.SECRET_KEY_RAW_LENGTH - 1,
            holder.withBytesOrNull { it.size },
        )
        val vm = readyViewModel()

        vm.refreshCanonicalKitPrintedForm()

        assertEquals(KitSecretKeyPreview.NotLoaded, vm.kitSecretKeyPreview.value)
    }

    @Test fun kit_prompt_drops_the_secret_key_when_secret_key_is_turned_off() {
        // A Secret Key that is turned off still opens, with the master password, the
        // backups made while it was on, so the view model must not keep it after a disable.
        holder.setBytes(secretKey.copyOf())
        val vm = readyViewModel()
        vm.refreshCanonicalKitPrintedForm()
        assertTrue(vm.kitSecretKeyPreview.value is KitSecretKeyPreview.Loaded)

        vm.disable(password.toCharArray())
        awaitEvent(SecretKeySettingsEvent.DisableSucceeded)

        assertEquals(KitSecretKeyPreview.Loading, vm.kitSecretKeyPreview.value)
    }

    @Test fun kit_save_with_the_holder_empty_reports_that_the_secret_key_is_not_loaded_and_writes_nothing() {
        // The kit tests above, on the same doubles, see the kit that a save writes, so
        // the "nothing" asserted here is real.
        val vm = readyViewModel()
        val kitFile = registerKitFile()
        val before = prefs.all

        vm.saveKitToUri(kitUri, context)
        awaitEvent(SecretKeySettingsEvent.KitSaveFailed(SECRET_KEY_NOT_LOADED_TEXT))

        assertEquals(
            "The save must report only that the Secret Key is not loaded",
            listOf(SecretKeySettingsEvent.KitSaveFailed(SECRET_KEY_NOT_LOADED_TEXT)),
            events.toList(),
        )
        assertEquals("Nothing may reach the file the user picked", 0, kitFile.size())
        assertEquals("No kit stamp may be saved", before, prefs.all)
        assertEquals(before, prefs.onDisk())
        assertFalse(guard.latched)
        assertEquals("The kit saved before still counts", kitSavedAt, vm.lastKitDownloadAt.value)
        assertFalse(vm.isSavingKit.value)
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
        val migrator = KdfMigrator(
            prefs, crypto, FixedCapacity(context), skWrapper, guard,
            vaultKeyCopiesOn(prefs, crypto), VaultKeyHolder(), FakeBootStamp(context),
        )
        // Never opened, so an enable or a rotate here leaves the Secret Key holder as it was
        // (holdNewSecretKeyWhileUnlocked). No test here reads the holder after one.
        val keyHolder = VaultKeyHolder()
        val repo = AuthRepositoryImpl(
            dataStore = dataStore,
            authPrefs = prefs,
            guard = guard,
            crypto = crypto,
            vaultKeyCopies = vaultKeyCopiesOn(prefs, crypto),
            bootStamp = FakeBootStamp(context),
            keyHolder = keyHolder,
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
            enableUseCase = SecretKeyEnableUseCase(migrator, holder, skWrapper, keyHolder),
            disableUseCase = SecretKeyDisableUseCase(migrator, holder),
            rotateUseCase = SecretKeyRotateUseCase(migrator, holder, skWrapper, keyHolder),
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
        // The quick copy of the vault key, from which a Secret Key change seals the password copy.
        val quickCopy = crypto.wrapKey(SecretKeySpec(ByteArray(32) { 9 }, "AES"), crypto.createUpgradedKeystoreKey())
        assertTrue(
            prefs.edit()
                .putString(SP_PASSWORD_VERIFIER, verifier)
                .putInt(SP_KDF_VERSION, KDF_V3_STANDARD)
                .putBoolean(SP_SECRET_KEY_ENABLED, true)
                .putString(SP_SECRET_KEY_WRAPPED, wrapped)
                .putInt(SP_SK_ACTIVE_ALIAS_VERSION, 1)
                .putLong(SP_SK_GENERATED_AT, generatedAt)
                .putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, kitSavedAt)
                .putString(SP_WRAPPED_KEY_CT_V2, Base64.encodeToString(quickCopy.ciphertext, Base64.NO_WRAP))
                .putString(SP_WRAPPED_KEY_IV_V2, Base64.encodeToString(quickCopy.iv, Base64.NO_WRAP))
                .putBoolean(SP_KEYSTORE_UPGRADED, true)
                .commit(),
        )
    }

    private fun registerKitFile(): ByteArrayOutputStream {
        val kitFile = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStream(kitUri, kitFile)
        return kitFile
    }

    /** Puts [value] in the holder's own field, past setBytes, which refuses a value of the wrong length. */
    private fun holdPastSetBytes(value: ByteArray) {
        SecretKeyHolder::class.java.getDeclaredField("skBytes").apply { isAccessible = true }.set(holder, value)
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

        /** The text for a Secret Key that is not loaded, word for word. */
        const val SECRET_KEY_NOT_LOADED_TEXT =
            "1Key couldn't load your Secret Key. Unlock with your master password, then try again."
    }
}
