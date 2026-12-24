package com.roufsyed.onekey.feature.settings.presentation.screen

import android.app.Application
import android.os.Looper
import android.security.keystore.KeyProperties
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.children
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.HardwareKeyIsolationProbe
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.KeyIsolationFacts
import com.roufsyed.onekey.testing.ComposedActivity
import com.roufsyed.onekey.testing.ComposedActivity.Companion.FRAME_MILLIS
import com.roufsyed.onekey.testing.FakeSettings
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.VaultEntries
import com.roufsyed.onekey.testing.newSettingsViewModel
import com.roufsyed.onekey.testing.unused
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * What the Hardware key isolation row of Settings > Security and its dialog show while the vault
 * is master-password-only (HardwareKeyIsolationStatus.passwordOnly): no quick copy of the vault
 * key is stored, and PIN and biometric unlock are off. The probe then classifies the key that
 * encrypts the auth store, which cannot open the vault key on its own, so the row says "Master
 * password only" with a key icon in place of the tier, and the dialog says why. Otherwise both
 * show the tier of the quick copy's key, as before.
 *
 * The screen, its view model and the probe are the real ones. The probe runs on a phone whose
 * quick copy key is in StrongBox and whose auth store key is in the TEE, so a row that showed the
 * auth store key's tier would read "Hardware-backed (TEE)". The tests drive the screen through
 * its semantics, as TalkBack does.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsSecurityHardwareIsolationTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val main = StandardTestDispatcher()
    private val scopes = mutableListOf<CoroutineScope>()
    private lateinit var activity: ComposedActivity
    private lateinit var probe: HardwareKeyIsolationProbe

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() {
        if (::activity.isInitialized) activity.close()
        scopes.forEach { it.cancel() }
        Dispatchers.resetMain()
    }

    @Test fun while_the_vault_is_master_password_only_the_row_and_its_dialog_say_so() {
        show(passwordOnly = true)

        val row = hardwareRow()
        assertEquals("The row's text", listOf(HARDWARE_KEY_ISOLATION, PASSWORD_ONLY), row.texts())
        assertEquals(
            "The row's icon",
            listOf(PASSWORD_ONLY),
            row.config.getOrNull(SemanticsProperties.ContentDescription),
        )
        assertFalse("No tier, with ${texts()}", texts().any { it in ROW_TIER_TEXTS })

        click(row)

        assertTrue("The dialog must be open, with ${texts()}", CLOSE in texts())
        assertTrue("The dialog must say why, with ${texts()}", PASSWORD_ONLY_EXPLAINED in texts())
        assertFalse("No tier, with ${texts()}", texts().any { it in DIALOG_TIER_TEXTS })
    }

    @Test fun otherwise_the_row_and_its_dialog_show_the_tier_as_before_until_the_state_changes() {
        show(passwordOnly = false)

        val row = hardwareRow()
        assertEquals("The row's text", listOf(HARDWARE_KEY_ISOLATION, STRONGBOX), row.texts())
        assertEquals(
            "The row's icon",
            listOf(SECURE_HARDWARE),
            row.config.getOrNull(SemanticsProperties.ContentDescription),
        )
        click(row)
        assertTrue("The dialog must show the tier, with ${texts()}", STRONGBOX_EXPLAINED in texts())
        assertFalse("Not master-password-only, with ${texts()}", PASSWORD_ONLY_EXPLAINED in texts())
        click(button(CLOSE))
        assertFalse("Close must close the dialog", CLOSE in texts())

        // AuthRepositoryImpl reports that the vault became master-password-only, as when the last
        // quick unlock is turned off, while the screen is open.
        probe.refresh(passwordOnly = true)
        awaitProbeResult(passwordOnly = true)

        assertEquals("The row's text", listOf(HARDWARE_KEY_ISOLATION, PASSWORD_ONLY), hardwareRow().texts())
        click(hardwareRow())
        assertTrue("The dialog must say why, with ${texts()}", PASSWORD_ONLY_EXPLAINED in texts())
    }

    // -- Harness ----------------------------------------------------------------------

    /**
     * Shows Settings > Security with a real view model whose probe was last told [passwordOnly],
     * as AuthRepositoryImpl tells it at start, and waits for the probe's result.
     */
    private fun show(passwordOnly: Boolean) {
        val crypto = AuthStoreKeyCrypto()
        crypto.createUpgradedKeystoreKey()
        val appScope = newScope(main)
        probe = HardwareKeyIsolationProbe(
            crypto = crypto,
            appScope = appScope,
            sdkInt = 34,
            keyFacts = { key -> if (key === AUTH_STORE_KEY) TEE_FACTS else STRONGBOX_FACTS },
            strongBoxHint = { false },
        )
        probe.refresh(passwordOnly)
        val authPrefs = SimulatedDiskPrefs()
        val timings = PreferenceDataStoreFactory.create(scope = newScope(Dispatchers.IO)) {
            File(tempFolder.root, "timings.preferences_pb")
        }
        val settings = newSettingsViewModel(
            auth = OpenVault(),
            entries = VaultEntries(),
            authPrefs = authPrefs,
            guard = AuthStoreGuard(authPrefs),
            scope = appScope,
            timings = timings,
            settings = QuickUnlocksOff(),
            hardwareKeyIsolationProbe = probe,
        )
        activity = ComposedActivity(main) {
            SettingsSecurityScreen(
                onBack = {},
                onSetupPin = {},
                onChangePassword = {},
                onEncryptionStrength = {},
                onSecretKey = {},
                settingsVm = settings,
            )
        }
        awaitProbeResult(passwordOnly)
    }

    /**
     * Waits for the probe, which works on Dispatchers.IO, to publish a result for [passwordOnly],
     * then draws the frames that show it.
     */
    private fun awaitProbeResult(passwordOnly: Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (probe.status.value?.passwordOnly != passwordOnly) {
            check(System.nanoTime() < deadline) { "The probe published no result for passwordOnly=$passwordOnly" }
            Thread.sleep(5)
        }
        pass(1_000)
    }

    /** An open vault with no PIN, the standard strength and no Secret Key. */
    private class OpenVault : AuthRepository by unused() {
        override fun isPinSetup(): Flow<Boolean> = flowOf(false)
        override fun observeActiveKdfPreset(): Flow<KdfPreset> = flowOf(KdfPreset.STANDARD)
        override fun observeActiveKdfCustomParams(): Flow<Pair<Int, Int>?> = flowOf(null)
        override fun observeIsSecretKeyEnabled(): Flow<Boolean> = flowOf(false)
        override fun observeSecretKeyOptedOut(): Flow<Boolean> = flowOf(false)
    }

    /** The settings of [FakeSettings], with Biometric Unlock off. */
    private class QuickUnlocksOff : AppPreferencesRepository by FakeSettings() {
        override fun isBiometricEnabled(): Flow<Boolean> = flowOf(false)
    }

    /** The Keystore of [TestCrypto], which also holds the auth store key, [AUTH_STORE_KEY]. */
    private class AuthStoreKeyCrypto : TestCrypto() {
        override fun loadKeystoreKey(alias: String): SecretKey? =
            if (alias == AUTH_STORE_KEY_ALIAS) AUTH_STORE_KEY else super.loadKeystoreKey(alias)
    }

    /** The row of Hardware key isolation: the element with its title that takes a tap. */
    private fun hardwareRow(): SemanticsNode =
        activity.semantics().singleOrNull { SemanticsActions.OnClick in it.config && HARDWARE_KEY_ISOLATION in it.texts() }
            ?: throw AssertionError("No row $HARDWARE_KEY_ISOLATION on screen, with ${texts()}")

    /** The last element with [text] that takes a tap: the one in the dialog, when the dialog is open. */
    private fun button(text: String): SemanticsNode =
        activity.semantics().lastOrNull { SemanticsActions.OnClick in it.config && text in it.texts() }
            ?: throw AssertionError("No $text on screen, with ${texts()}")

    private fun click(node: SemanticsNode) {
        assertFalse("${node.texts()} must be enabled", SemanticsProperties.Disabled in node.config)
        node.config[SemanticsActions.OnClick].action!!()
        pass(1_000)
    }

    /** Lets [millis] pass. */
    private fun pass(millis: Long) = repeat((millis / FRAME_MILLIS).toInt()) {
        activity.pass(FRAME_MILLIS)
        // The window of a new dialog comes up on the main looper.
        shadowOf(Looper.getMainLooper()).idle()
        layOut()
    }

    /** Measures and places what changed in the activity's window and in every open dialog. */
    private fun layOut() {
        val windows = listOf(activity.activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.map { it.window!!.decorView }
        windows.flatMap { rootsIn(it) }.forEach { it.measureAndLayoutForTest() }
    }

    private fun rootsIn(view: View): List<ViewRootForTest> = when (view) {
        is ViewRootForTest -> listOf(view)
        is ViewGroup -> view.children.toList().flatMap { rootsIn(it) }
        else -> emptyList()
    }

    private fun texts(): List<String> = activity.semantics().flatMap { it.texts() }

    private fun SemanticsNode.texts(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun newScope(dispatcher: CoroutineDispatcher): CoroutineScope =
        CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    private companion object {
        /** The alias under which MasterKeys keeps the auth store key (MasterKey.DEFAULT_MASTER_KEY_ALIAS). */
        const val AUTH_STORE_KEY_ALIAS = "_androidx_security_master_key_"
        val AUTH_STORE_KEY: SecretKey = SecretKeySpec(ByteArray(32) { 1 }, "AES")
        val TEE_FACTS = KeyIsolationFacts(
            insideSecureHardware = true,
            securityLevel = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT,
        )
        val STRONGBOX_FACTS = KeyIsolationFacts(
            insideSecureHardware = true,
            securityLevel = KeyProperties.SECURITY_LEVEL_STRONGBOX,
        )

        const val HARDWARE_KEY_ISOLATION = "Hardware key isolation"
        const val PASSWORD_ONLY = "Master password only"
        const val PASSWORD_ONLY_EXPLAINED = "Master password only. PIN and biometric unlock are off, " +
            "so no Keystore key can open your vault key on its own."
        const val STRONGBOX = "Hardware-isolated (StrongBox)"
        const val SECURE_HARDWARE = "Secure hardware"
        const val STRONGBOX_EXPLAINED = "Your device has a dedicated secure chip (StrongBox). " +
            "1Key stores the vault wrapping key inside it. " +
            "Even a compromise of the main CPU cannot extract the key. " +
            "This is the strongest isolation Android offers."
        const val CLOSE = "Close"

        val ROW_TIER_TEXTS = setOf(
            STRONGBOX,
            "Hardware-backed (TEE)",
            "Software fallback (no hardware support)",
            "Checking...",
        )
        val DIALOG_TIER_TEXTS = setOf(
            STRONGBOX_EXPLAINED,
            "Your device uses a Trusted Execution Environment (TEE). " +
                "The TEE is a separate secure mode of the main CPU. " +
                "Regular apps, 1Key included, cannot read keys stored there. " +
                "This is the standard hardware-backed protection on Android.",
            "On this device the vault wrapping key is not in secure hardware. " +
                "Android's software keystore is being used as a fallback. " +
                "This usually means the device is rooted or running on an emulator. " +
                "We recommend installing 1Key on a non-rooted device for full protection.",
            "Checking your device's secure hardware...",
        )
    }
}
