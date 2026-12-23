package com.roufsyed.onekey.feature.settings.presentation.screen

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.children
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.roufsyed.onekey.core.data.repository.AuthRepositoryImpl
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.security.AuthAttemptsStore
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.AutoLockManager
import com.roufsyed.onekey.core.security.HardwareKeyIsolationProbe
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.core.security.SP_SECRET_KEY_ENABLED
import com.roufsyed.onekey.core.security.SP_SETUP_COMPLETE
import com.roufsyed.onekey.core.security.SP_SK_GENERATED_AT
import com.roufsyed.onekey.core.security.SP_SK_LAST_KIT_DOWNLOAD_AT
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyDisableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyEnableUseCase
import com.roufsyed.onekey.feature.secretkey.domain.SecretKeyRotateUseCase
import com.roufsyed.onekey.feature.secretkey.pdf.EmergencyKitPdfGenerator
import com.roufsyed.onekey.feature.secretkey.pdf.Page1Layout
import com.roufsyed.onekey.feature.secretkey.pdf.Page2Layout
import com.roufsyed.onekey.feature.settings.presentation.viewmodel.SecretKeySettingsEvent
import com.roufsyed.onekey.feature.settings.presentation.viewmodel.SecretKeySettingsViewModel
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FakeUnlockSettings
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * What the status card of Settings > Security > Secret Key says about the Emergency Kit:
 * "Secret Key Protection Enabled" with the date of the kit once the kit saved last on this device
 * holds the Secret Key in use, and otherwise "Save your Emergency Kit" with "Not yet exported". It
 * goes by two times in the auth store: when the Secret Key took effect, which the card also shows
 * as "Generated:", and when a kit was last saved.
 *
 * A sign-up with a Secret Key stores the time it took effect in the save that makes the vault, so
 * the kit that its kit page saves next counts. A vault made by a sign-up that did not store the time
 * yet, or by a restore with a Secret Key, which stores none, counts a kit saved on this device while
 * its Secret Key is still the one the set-up made. A rotate whose save of the times was lost, as a
 * lock made older versions skip it, leaves such a vault without a time and with the kit of the old
 * Secret Key: then no kit counts until a rotate stores a time. After a rotate the card asks for a new
 * kit until one is saved, for every vault.
 *
 * The Secret Key screen with its view model, the repository, the migrator and the use cases are the
 * real ones; the doubles of AuthTestDoubles.kt stand in for the Keystore and Argon2id. A kit is
 * saved with [SecretKeySettingsViewModel.saveKitToUri], which the kit page of the sign-up and the
 * kit page of Settings both call with the place the user picked; OnboardingScreenTest drives the
 * page of the sign-up. The tests read the screen through its semantics, as TalkBack does, and wait
 * for the work on background threads, never for a time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsSecretKeyKitCardTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()
    private val stores = mutableListOf<ViewModelStore>()

    private lateinit var context: Context
    private lateinit var device: Device
    private var activity: ComposedActivity? = null

    /** The vaults the card must handle, by what the auth store keeps of the time their Secret Key took effect. */
    private enum class Vault(val label: String) {
        SIGNED_UP("A vault from a sign-up with a Secret Key"),
        SIGNED_UP_WITHOUT_TIME("A vault from a sign-up that did not store the time yet"),
        RESTORED("A vault from a restore with a Secret Key"),
    }

    @Before fun setUp() {
        Dispatchers.setMain(main)
        context = RuntimeEnvironment.getApplication()
        shadowOf(context.contentResolver).registerOutputStreamSupplier(KIT_PLACE) { ByteArrayOutputStream() }
    }

    @After fun tearDown() {
        activity?.close()
        stores.forEach { it.clear() }
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
    }

    // -- what the set-ups store -------------------------------------------------------------------

    @Test fun a_sign_up_stores_the_time_its_Secret_Key_took_effect_in_the_save_that_makes_the_vault() {
        device = Device()
        val savesBefore = device.prefs.commitCount
        val startedAt = System.currentTimeMillis()

        val signUp = runBlocking {
            device.repo.setupMasterPasswordWithSecretKey(PASSWORD.toCharArray(), SECRET_KEY.copyOf())
        }

        val endedAt = System.currentTimeMillis()
        assertTrue("$signUp", signUp is AppResult.Success)
        assertEquals("One save makes the vault", savesBefore + 1, device.prefs.commitCount)
        val saved = device.prefs.onDisk()
        assertEquals("The vault", true, saved[SP_SETUP_COMPLETE])
        val tookEffect = saved[SP_SK_GENERATED_AT] as Long?
        assertTrue(
            "The time the Secret Key took effect, from $startedAt to $endedAt, got $tookEffect",
            tookEffect != null && tookEffect in startedAt..endedAt,
        )
    }

    @Test fun a_restore_with_a_Secret_Key_stores_no_time_for_it() {
        device = Device()
        val savesBefore = device.prefs.commitCount

        val restore = runBlocking {
            device.repo.setupWithSecretKeyFromBackup(PASSWORD.toCharArray(), SECRET_KEY.copyOf())
        }

        assertTrue("$restore", restore is AppResult.Success)
        assertEquals("One save makes the vault", savesBefore + 1, device.prefs.commitCount)
        val saved = device.prefs.onDisk()
        assertEquals("Secret Key is on", true, saved[SP_SECRET_KEY_ENABLED])
        assertFalse("A time for the Secret Key, got ${saved[SP_SK_GENERATED_AT]}", SP_SK_GENERATED_AT in saved)
    }

    @Test fun a_set_up_with_a_Secret_Key_keeps_no_times_saved_before_it() {
        for (vault in listOf(Vault.SIGNED_UP, Vault.RESTORED)) {
            activity?.close()
            activity = null
            device = Device()
            // Times that something before this set-up left in the auth store, such as another
            // set-up that ran first: they belong to another Secret Key.
            assertTrue(
                device.prefs.edit()
                    .putLong(SP_SK_GENERATED_AT, EARLIER)
                    .putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, EARLIER)
                    .commit(),
            )
            val startedAt = System.currentTimeMillis()

            val made = runSetUp(vault)

            assertTrue("${vault.label}: $made", made is AppResult.Success)
            val saved = device.prefs.onDisk()
            assertFalse(
                "${vault.label}: the earlier kit time, got ${saved[SP_SK_LAST_KIT_DOWNLOAD_AT]}",
                SP_SK_LAST_KIT_DOWNLOAD_AT in saved,
            )
            val tookEffect = saved[SP_SK_GENERATED_AT] as Long?
            if (vault == Vault.SIGNED_UP) {
                assertTrue(
                    "${vault.label}: the time of its own Secret Key, from $startedAt, got $tookEffect",
                    tookEffect != null && tookEffect >= startedAt,
                )
            } else {
                assertFalse("${vault.label}: the earlier time, got $tookEffect", SP_SK_GENERATED_AT in saved)
            }
            val settings = showSecretKeyScreen()
            assertCard("${vault.label}, no kit saved", settings, kitCounts = false, tookEffect = tookEffect)
        }
    }

    // -- the card ---------------------------------------------------------------------------------

    @Test fun the_kit_that_the_kit_page_of_the_sign_up_saved_counts_in_Settings() {
        for (vault in listOf(Vault.SIGNED_UP, Vault.SIGNED_UP_WITHOUT_TIME)) {
            val tookEffect = makeVault(vault)
            // The kit page that follows the Secret Key step, with a view model of its own.
            saveKit(Page())

            val settings = showSecretKeyScreen()

            assertCard("${vault.label}, after its kit page", settings, kitCounts = true, tookEffect = tookEffect)
        }
    }

    @Test fun without_a_kit_the_card_asks_for_one_until_Settings_saves_one() {
        for (vault in Vault.entries) {
            val tookEffect = makeVault(vault)
            val settings = showSecretKeyScreen()
            assertCard("${vault.label}, no kit saved", settings, kitCounts = false, tookEffect = tookEffect)

            // "Download kit again", then Save PDF: the kit page of Settings shares the view model of
            // the Secret Key screen (OneKeyNavGraph), which it goes back to.
            saveKit(settings)
            assertCard("${vault.label}, back from the kit page", settings, kitCounts = true, tookEffect = tookEffect)

            val reopened = showSecretKeyScreen()
            assertCard("${vault.label}, opened again", reopened, kitCounts = true, tookEffect = tookEffect)
        }
    }

    @Test fun after_a_rotate_the_card_asks_for_a_new_kit_until_one_is_saved() {
        for (vault in Vault.entries) {
            val tookEffect = makeVault(vault)
            saveKit(Page())
            val settings = showSecretKeyScreen()
            assertCard("${vault.label}, before the rotate", settings, kitCounts = true, tookEffect = tookEffect)
            val startedAt = System.currentTimeMillis()

            rotate(settings)

            val rotatedAt = device.prefs.onDisk()[SP_SK_GENERATED_AT] as Long?
            assertTrue(
                "${vault.label}: the time of the rotate, from $startedAt, got $rotatedAt",
                rotatedAt != null && rotatedAt >= startedAt,
            )
            assertCard("${vault.label}, rotated", settings, kitCounts = false, tookEffect = rotatedAt)
            val reopened = showSecretKeyScreen()
            assertCard("${vault.label}, rotated, opened again", reopened, kitCounts = false, tookEffect = rotatedAt)

            saveKit(reopened)
            assertCard("${vault.label}, the new kit saved", reopened, kitCounts = true, tookEffect = rotatedAt)
        }
    }

    @Test fun a_kit_saved_before_its_Secret_Key_took_effect_does_not_count() {
        val tookEffect = checkNotNull(makeVault(Vault.SIGNED_UP))
        // A kit time from before the Secret Key took effect, as a clock set back in between leaves
        // it, or as a kit of an earlier Secret Key would have it.
        assertTrue(device.prefs.edit().putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, tookEffect - 1).commit())

        val settings = showSecretKeyScreen()

        assertCard("A kit saved a millisecond before", settings, kitCounts = false, tookEffect = tookEffect)
    }

    @Test fun after_a_rotate_that_saved_no_times_no_kit_counts_until_a_rotate_saves_them() {
        for (vault in listOf(Vault.SIGNED_UP_WITHOUT_TIME, Vault.RESTORED)) {
            makeVault(vault)
            saveKit(Page())
            assertCard("${vault.label}, its kit saved", showSecretKeyScreen(), kitCounts = true, tookEffect = null)

            // The rotate that older versions made when a lock closed the Secret Key screen during
            // it, and that a failed save or the end of the process can still make: a new Secret Key
            // with the times of the old one, and so the time of the kit that holds the old one.
            rotateWithoutSavingTheTimes()

            val settings = showSecretKeyScreen()
            assertCard("${vault.label}, the kit of the old Secret Key", settings, kitCounts = false, tookEffect = null)

            // Without a time, a kit saved now cannot be told from the one saved before the rotate.
            saveKit(settings)
            assertCard("${vault.label}, a kit saved after it", settings, kitCounts = false, tookEffect = null)

            // A rotate that saves its time ends that.
            rotate(settings)
            val rotatedAt = device.prefs.onDisk()[SP_SK_GENERATED_AT] as Long?
            assertTrue("${vault.label}: the time of the rotate, got $rotatedAt", rotatedAt != null)
            assertCard("${vault.label}, rotated in Settings", settings, kitCounts = false, tookEffect = rotatedAt)
            saveKit(settings)
            assertCard("${vault.label}, the new kit saved", settings, kitCounts = true, tookEffect = rotatedAt)
        }
    }

    // -- the vault --------------------------------------------------------------------------------

    /**
     * A new device with [vault] on it, made and opened as the sign-up or the restore makes it, and
     * no kit saved. Returns what the auth store keeps as the time its Secret Key took effect.
     */
    private fun makeVault(vault: Vault): Long? {
        activity?.close()
        activity = null
        device = Device()
        val made = runSetUp(vault)
        assertTrue("${vault.label}: $made", made is AppResult.Success)
        if (vault == Vault.SIGNED_UP_WITHOUT_TIME) {
            // What such a sign-up saved: the same, without the time.
            assertTrue(device.prefs.edit().remove(SP_SK_GENERATED_AT).commit())
        }
        val tookEffect = device.prefs.onDisk()[SP_SK_GENERATED_AT] as Long?
        assertEquals("${vault.label}: a stored time, got $tookEffect", vault == Vault.SIGNED_UP, tookEffect != null)
        return tookEffect
    }

    /** Makes [vault] on [device] with the set-up that makes it: the sign-up or the restore. */
    private fun runSetUp(vault: Vault): AppResult<Unit> = runBlocking {
        when (vault) {
            Vault.SIGNED_UP, Vault.SIGNED_UP_WITHOUT_TIME ->
                device.repo.setupMasterPasswordWithSecretKey(PASSWORD.toCharArray(), SECRET_KEY.copyOf())
            Vault.RESTORED ->
                device.repo.setupWithSecretKeyFromBackup(PASSWORD.toCharArray(), SECRET_KEY.copyOf())
        }
    }

    /**
     * Rotates the Secret Key as the rotate of the Secret Key screen does, but without the save of the
     * times that the view model makes after it: the new Secret Key is in use, and the times stay as
     * they were.
     */
    private fun rotateWithoutSavingTheTimes() {
        val versionBefore = device.skWrapper.activeVersion()
        val timesBefore = times()
        val rotate = SecretKeyRotateUseCase(device.migrator, device.skHolder, device.skWrapper, device.keyHolder)

        val rotated = runBlocking { rotate(PASSWORD.toCharArray()) }

        assertTrue("$rotated", rotated is AppResult.Success)
        (rotated as AppResult.Success).data.fill(0)
        assertEquals("The generation of the new Secret Key", versionBefore + 1, device.skWrapper.activeVersion())
        assertEquals("The times as they were", timesBefore, times())
    }

    /** The two times on disk: when the Secret Key took effect and when a kit was last saved. */
    private fun times(): Map<String, Any> = device.prefs.onDisk().filterKeys {
        it == SP_SK_GENERATED_AT || it == SP_SK_LAST_KIT_DOWNLOAD_AT
    }

    /** The phone: the auth store, the stand-ins for the Keystore and Argon2id, and the repository. */
    private inner class Device {
        val prefs = SimulatedDiskPrefs()
        val guard = AuthStoreGuard(prefs)
        val crypto = TestCrypto()
        val skWrapper = InMemorySkWrapper(prefs, guard)
        val keyHolder = VaultKeyHolder()
        val skHolder = SecretKeyHolder()
        val scope = newScope(Dispatchers.IO)
        val migrator = KdfMigrator(
            prefs, crypto, FixedCapacity(context), skWrapper, guard,
            vaultKeyCopiesOn(prefs, crypto), keyHolder, FakeBootStamp(context),
        )
        val repo: AuthRepositoryImpl

        init {
            val settings = PreferenceDataStoreFactory.create(scope = scope) {
                File(tempFolder.newFolder(), "settings.preferences_pb")
            }
            val startUp = newScope(Dispatchers.IO)
            repo = AuthRepositoryImpl(
                dataStore = settings,
                authPrefs = prefs,
                guard = guard,
                crypto = crypto,
                vaultKeyCopies = vaultKeyCopiesOn(prefs, crypto),
                bootStamp = FakeBootStamp(context),
                keyHolder = keyHolder,
                vaultVersionTracker = VaultVersionTracker(settings),
                syncEngine = NoSync,
                kdfMigrator = migrator,
                secretKeyWrapper = skWrapper,
                secretKeyHolder = skHolder,
                appScope = startUp,
            )
            // The repository's start-up work ends before the test goes on, so that it saves nothing later.
            runBlocking { startUp.coroutineContext.job.children.toList().forEach { it.join() } }
        }
    }

    // -- the pages --------------------------------------------------------------------------------

    /**
     * The view model of a page that shows the Secret Key or saves its kit, a new one, as Hilt gives
     * each page its own, and every event it sends. The kit page of Settings has none of its own: it
     * shares the one of the Secret Key screen.
     */
    private inner class Page {
        val events: MutableList<SecretKeySettingsEvent> = CopyOnWriteArrayList()
        val vm: SecretKeySettingsViewModel

        init {
            val built = SecretKeySettingsViewModel(
                authRepository = device.repo,
                enableUseCase = SecretKeyEnableUseCase(
                    device.migrator, device.skHolder, device.skWrapper, device.keyHolder,
                ),
                disableUseCase = SecretKeyDisableUseCase(device.migrator, device.skHolder),
                rotateUseCase = SecretKeyRotateUseCase(
                    device.migrator, device.skHolder, device.skWrapper, device.keyHolder,
                ),
                wrapper = device.skWrapper,
                holder = device.skHolder,
                pdfGenerator = PlainKitPdfGenerator(),
                authAttemptsStore = AuthAttemptsStore(),
                lockReasonStore = LockReasonStore(FakeUnlockSettings(), device.scope),
                hardwareKeyIsolationProbe = HardwareKeyIsolationProbe(device.crypto, device.scope),
                autoLockManager = AutoLockManager(device.repo, FakeUnlockSettings()),
                authPrefs = device.prefs,
                authStoreGuard = device.guard,
            )
            val store = ViewModelStore().also { stores += it }
            vm = ViewModelProvider(
                store,
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T = built as T
                },
            )[SecretKeySettingsViewModel::class.java]
            newScope(main).launch(start = CoroutineStart.UNDISPATCHED) { vm.event.collect { events += it } }
        }
    }

    /** Opens Settings > Security > Secret Key, whose view model is a new one each time it opens. */
    private fun showSecretKeyScreen(): Page {
        val page = Page()
        activity?.close()
        activity = ComposedActivity(main, onFrame = { layOut(it) }) {
            SettingsSecretKeyScreen(
                onBack = {},
                onNavigateToEnableExplainer = {},
                onNavigateToSaveKitPrompt = {},
                vm = page.vm,
            )
        }
        await("the card of a vault with a Secret Key") { SECRET_KEY_ON in texts() }
        return page
    }

    /** Saves the kit to the place the user picked, as both kit pages do, with the view model of [page]. */
    private fun saveKit(page: Page) {
        val before = page.events.size
        page.vm.saveKitToUri(KIT_PLACE, context)
        val outcome = awaitOutcome("the kit", page, before) {
            it == SecretKeySettingsEvent.KitSaved || it is SecretKeySettingsEvent.KitSaveFailed
        }
        assertEquals("The kit is saved", SecretKeySettingsEvent.KitSaved, outcome)
        assertTrue("The time of the kit is stored", device.prefs.onDisk()[SP_SK_LAST_KIT_DOWNLOAD_AT] is Long)
    }

    /** Rotates the Secret Key with the master password, as the dialog of the Secret Key screen does. */
    private fun rotate(page: Page) {
        val before = page.events.size
        page.vm.rotate(PASSWORD.toCharArray())
        val outcome = awaitOutcome("the rotate", page, before) {
            it == SecretKeySettingsEvent.RotateSucceeded || it is SecretKeySettingsEvent.Error ||
                it is SecretKeySettingsEvent.WrongPassword || it == SecretKeySettingsEvent.VaultLocked
        }
        assertEquals("The rotate succeeds", SecretKeySettingsEvent.RotateSucceeded, outcome)
    }

    /**
     * Waits for the first event that [page] sends after its first [after] events and that [ends] the
     * call, its success or a failure, and returns it: a failure then shows in the test's message at
     * once.
     */
    private fun awaitOutcome(
        what: String,
        page: Page,
        after: Int,
        ends: (SecretKeySettingsEvent) -> Boolean,
    ): SecretKeySettingsEvent {
        var outcome: SecretKeySettingsEvent? = null
        await(what) {
            outcome = page.events.drop(after).firstOrNull(ends)
            outcome != null
        }
        return checkNotNull(outcome)
    }

    // -- what is on screen ------------------------------------------------------------------------

    /**
     * The status card on screen: [kitCounts] whether it counts the kit saved last as holding the
     * Secret Key, and the "Generated:" row with [tookEffect], or no such row when that is null. The
     * view model of [page] gives the same answer to whether a kit is still to be saved.
     */
    private fun assertCard(what: String, page: Page, kitCounts: Boolean, tookEffect: Long?) {
        val texts = texts()
        assertTrue("$what: the card of a vault with a Secret Key, got $texts", SECRET_KEY_ON in texts)
        if (kitCounts) {
            val kitSavedAt = device.prefs.onDisk()[SP_SK_LAST_KIT_DOWNLOAD_AT] as Long?
            assertTrue("$what: the kit counts, got $texts", KIT_COUNTS in texts)
            assertTrue(
                "$what: the date of the kit, got $texts",
                kitSavedAt != null && "Exported ${dateOf(kitSavedAt)}" in texts,
            )
            assertFalse("$what: the card asks for the kit, got $texts", ASKS_FOR_KIT in texts || NOT_EXPORTED in texts)
        } else {
            assertTrue("$what: the card asks for the kit, got $texts", ASKS_FOR_KIT in texts && NOT_EXPORTED in texts)
            assertFalse("$what: the kit counts, got $texts", KIT_COUNTS in texts)
        }
        if (tookEffect != null) {
            assertTrue("$what: the Generated row, got $texts", GENERATED in texts && dateOf(tookEffect) in texts)
        } else {
            assertFalse("$what: a Generated row, got $texts", GENERATED in texts)
        }
        assertEquals("$what: a kit still to be saved", !kitCounts, page.vm.state.value.kitNotYetSavedAfterRotation)
    }

    /** A date as the card shows it. */
    private fun dateOf(millis: Long): String =
        SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(Date(millis))

    private fun texts(): List<String> = checkNotNull(activity) { "No screen is open" }.semantics()
        .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }

    /** Waits until [condition] holds. Half a minute of real time is a deadlock guard only. */
    private fun await(what: String, condition: () -> Boolean) {
        val giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!condition()) {
            if (System.nanoTime() > giveUp) throw AssertionError("Timed out waiting for $what")
            Thread.sleep(1)
            pass(FRAME_MILLIS)
        }
        pass(1_000)
    }

    /** Lets [millis] pass on the screen, or runs what is due on the main thread while no screen is open. */
    private fun pass(millis: Long) {
        val shown = activity
        if (shown == null) {
            main.scheduler.runCurrent()
        } else {
            shown.pass(millis)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /**
     * Measures and places what changed, as the Compose test rule does between the frames it pumps:
     * here no Choreographer frame comes to do it, and the screen's Scaffold composes its content only
     * when it is measured.
     */
    private fun layOut(shown: ComposedActivity) {
        rootsIn(shown.activity.window.decorView).forEach { it.measureAndLayoutForTest() }
    }

    private fun rootsIn(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> view.children.toList().flatMap { rootsIn(it) }
        else -> emptyList()
    }

    private fun newScope(dispatcher: CoroutineDispatcher): CoroutineScope =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    /** Writes the title of the kit in place of a PDF: Robolectric cannot render one. */
    private class PlainKitPdfGenerator : EmergencyKitPdfGenerator() {
        override fun writePdf(page1: Page1Layout, page2: Page2Layout): ByteArray =
            "%PDF-1.4\n${page1.title.text}\n".toByteArray()
    }

    private companion object {
        const val PASSWORD = "correct horse battery"
        val SECRET_KEY = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 5 + 1).toByte() }
        val KIT_PLACE: Uri = Uri.parse("content://files.test/kit.pdf")

        /** A time long before any test runs. */
        const val EARLIER = 1_000L

        // The status card of the Secret Key screen
        const val SECRET_KEY_ON = "128-bit Secret Key active"
        const val KIT_COUNTS = "Secret Key Protection Enabled"
        const val ASKS_FOR_KIT = "Save your Emergency Kit"
        const val NOT_EXPORTED = "Not yet exported"
        const val GENERATED = "Generated:"
    }
}
