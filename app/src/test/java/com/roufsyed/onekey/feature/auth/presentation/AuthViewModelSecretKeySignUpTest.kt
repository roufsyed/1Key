package com.roufsyed.onekey.feature.auth.presentation

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.roufsyed.onekey.core.data.repository.AuthRepositoryImpl
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.core.security.VaultVersionTracker
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthViewModel
import com.roufsyed.onekey.feature.secretkey.scan.canonicalSkToBytes
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FakeUnlockSettings
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.Gate
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.NoSync
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.newAuthViewModel
import com.roufsyed.onekey.testing.unused
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * "Save & Continue" on the Secret Key step of the sign-up: [AuthViewModel.setupWithSecretKey].
 *
 * The set-up runs on a background thread, and it goes on when its screen closes: once it holds
 * the auth lock, nothing in it suspends, so the cancelled scope of the view model cannot stop it.
 * Back and the screen closing (onCleared) zero the pending Secret Key that the step shows, and the
 * set-up reads the Secret Key it was handed more than once: for the password check first, then
 * for the wrap and the holder. So it works on a copy of its own, and every read finds the Secret
 * Key that the step showed. The copy is zeroed once the set-up has ended, however it ends. The
 * pending Secret Key goes only after a success, so after a failure the step still shows the
 * Secret Key that the next try saves.
 *
 * The view model's coroutines run on an unconfined Main dispatcher, as Dispatchers.Main.immediate
 * runs a coroutine that a tap launches: at once, up to its first suspension. The set-up itself
 * runs on the real Dispatchers.Default. A [Gate] holds it at an exact point, and the tests wait
 * for its coroutine to end, never for a time. The view model sits in a [ViewModelStore], as in an
 * activity, so [ViewModelStore.clear] ends it as Android does when the activity goes: it cancels
 * the view model's scope, then runs onCleared.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthViewModelSecretKeySignUpTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var appScope: CoroutineScope
    private lateinit var attempts: DataStore<Preferences>
    private val store = ViewModelStore()
    private val scopes = mutableListOf<CoroutineScope>()

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        attempts = PreferenceDataStoreFactory.create(scope = appScope) {
            File(tempFolder.root, "attempts.preferences_pb")
        }
    }

    @After fun tearDown() {
        store.clear()
        scopes.forEach { it.cancel() }
        appScope.cancel()
        Dispatchers.resetMain()
    }

    // -- Every read finds the Secret Key that the step showed ---------------------

    @Test fun a_set_up_that_runs_on_after_its_screen_closed_reads_the_Secret_Key_that_the_step_showed() = runBlocking {
        val vault = TwoReadSetUp()
        val vm = viewModelOn(vault)
        val shown = secretKeyShownBy(vm)
        val pending = checkNotNull(pendingSecretKeyOf(vm))

        val setUp = saveAndContinue(vm, vault.betweenTheReads)
        store.clear()
        vault.betweenTheReads.release()
        awaitEnd(setUp)

        assertTrue("The screen closing zeroed the pending Secret Key", pending.isZeroed())
        assertBothReadsFound(shown, vault)
    }

    @Test fun a_set_up_that_runs_on_after_Back_reads_the_Secret_Key_that_the_step_showed() = runBlocking {
        val vault = TwoReadSetUp()
        val vm = viewModelOn(vault)
        val shown = secretKeyShownBy(vm)
        val pending = checkNotNull(pendingSecretKeyOf(vm))

        val setUp = saveAndContinue(vm, vault.betweenTheReads)
        vm.clearPendingSecretKey()
        vault.betweenTheReads.release()
        awaitEnd(setUp)

        assertTrue("Back zeroed the pending Secret Key", pending.isZeroed())
        assertBothReadsFound(shown, vault)
        assertEquals(AuthUiState.SetupComplete, vm.state.value)
    }

    // -- The set-up's copy is zeroed once the set-up has ended --------------------

    @Test fun the_copy_is_zeroed_after_a_set_up_that_succeeded() = runBlocking {
        checkTheCopyIsZeroedAfter { AppResult.Success(Unit) }
    }

    @Test fun the_copy_is_zeroed_after_a_set_up_that_failed() = runBlocking {
        checkTheCopyIsZeroedAfter { AppResult.Error(IllegalStateException("The save failed"), "The save failed") }
    }

    @Test fun the_copy_is_zeroed_after_a_set_up_that_threw() = runBlocking {
        // The repository passes on only a CancellationException (runCatchingResult) and an Error.
        // An Error would go to the handlers of uncaught exceptions, and kotlinx-coroutines-test can
        // hand it from there to a later test that uses runTest.
        checkTheCopyIsZeroedAfter { throw CancellationException("The set-up stopped") }
    }

    @Test fun the_copy_is_zeroed_after_a_set_up_whose_screen_closed() = runBlocking {
        val vault = TwoReadSetUp()
        val vm = viewModelOn(vault)
        secretKeyShownBy(vm)

        val setUp = saveAndContinue(vm, vault.betweenTheReads)
        store.clear()
        vault.betweenTheReads.release()
        awaitEnd(setUp)

        assertTrue("The array the set-up was handed is zeroed", vault.handed.single().isZeroed())
    }

    /** A set-up whose repository ends with [answer] reads the Secret Key whole and zeroes its copy. */
    private suspend fun checkTheCopyIsZeroedAfter(answer: () -> AppResult<Unit>) {
        val vault = TwoReadSetUp()
        vault.answer = answer
        val vm = viewModelOn(vault)
        val shown = secretKeyShownBy(vm)

        runToTheEnd(vm, vault)

        assertBothReadsFound(shown, vault)
        assertTrue("The array the set-up was handed is zeroed", vault.handed.single().isZeroed())
    }

    // -- The pending Secret Key goes only after a success -------------------------

    @Test fun a_set_up_that_succeeded_drops_the_pending_Secret_Key_and_zeroes_it() = runBlocking {
        val vault = TwoReadSetUp()
        val vm = viewModelOn(vault)
        secretKeyShownBy(vm)
        val pending = checkNotNull(pendingSecretKeyOf(vm))

        runToTheEnd(vm, vault)

        assertEquals(AuthUiState.SetupComplete, vm.state.value)
        assertNull("The pending Secret Key is dropped", pendingSecretKeyOf(vm))
        assertTrue("and zeroed", pending.isZeroed())
        assertNull("The step shows no Secret Key", vm.pendingSecretKeyCanonical.value)
    }

    @Test fun after_a_set_up_that_failed_the_step_shows_the_same_Secret_Key_and_the_next_try_saves_it() = runBlocking {
        val vault = TwoReadSetUp()
        vault.answer = { AppResult.Error(IllegalStateException("The save failed"), "The save failed") }
        val vm = viewModelOn(vault)
        val shown = secretKeyShownBy(vm)
        val shownText = vm.pendingSecretKeyCanonical.value

        runToTheEnd(vm, vault)

        assertEquals(AuthUiState.Error("The save failed"), vm.state.value)
        assertEquals("The step shows the same Secret Key", shownText, vm.pendingSecretKeyCanonical.value)
        assertArrayEquals("and keeps it whole", shown, pendingSecretKeyOf(vm))

        vault.answer = { AppResult.Success(Unit) }
        runToTheEnd(vm, vault)

        assertEquals(AuthUiState.SetupComplete, vm.state.value)
        assertEquals("Reads of the two tries", 4, vault.reads.size)
        vault.reads.forEachIndexed { i, read -> assertArrayEquals("Read ${i + 1}", shown, read) }
    }

    // -- From end to end, on the real repository ----------------------------------

    @Test fun a_vault_set_up_after_the_screen_closed_opens_with_its_password_and_the_Secret_Key_shown() = runBlocking {
        val device = newDevice()
        val vm = viewModelOn(device.repo)
        val shown = secretKeyShownBy(vm)
        // As on a slow phone: the screen closes once the key derivation for the password check
        // has read the Secret Key, and before the wrap reads it.
        val atTheWrap = Gate("the wrap of the Secret Key")
        device.skWrapper.onKeystoreWork = { call -> if (call.startsWith("wrap")) atTheWrap.pass() }

        val setUp = saveAndContinue(vm, atTheWrap)
        store.clear()
        atTheWrap.release()
        awaitEnd(setUp)
        assertTrue("The set-up opened the vault", device.keyHolder.isUnlocked())
        assertArrayEquals(
            "The holder, which the Emergency Kit page reads, has the Secret Key that the step showed",
            shown,
            device.skHolder.withBytes { it.copyOf() },
        )
        assertTrue("The vault locks", device.repo.lock() is AppResult.Success)

        val unlock = device.repo.unlockWithPassword(PASSWORD.toCharArray())

        assertTrue("The master password opens the vault, got $unlock", unlock is AppResult.Success)
        assertArrayEquals("with the Secret Key that the step showed", shown, device.skHolder.withBytes { it.copyOf() })
    }

    // -- Helpers --------------------------------------------------------------------

    /**
     * A view model on [vault], kept in [store] as an activity keeps it, so that
     * [ViewModelStore.clear] ends it as Android does when the activity goes.
     */
    private fun viewModelOn(vault: AuthRepository): AuthViewModel {
        val built = newAuthViewModel(vault, FakeUnlockSettings(), attempts, appScope)
        return ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = built as T
            },
        )[AuthViewModel::class.java]
    }

    /**
     * Reaches the Secret Key step, as the password step does it: hands over the master password,
     * then has the Secret Key made. Returns the Secret Key that the step shows, as bytes.
     */
    private fun secretKeyShownBy(vm: AuthViewModel): ByteArray {
        vm.keepPendingMasterPassword(PASSWORD.toCharArray())
        vm.ensurePendingSecretKey()
        val shown = checkNotNull(vm.pendingSecretKeyCanonical.value) { "The step shows no Secret Key" }
        return canonicalSkToBytes(shown)
    }

    /**
     * Taps "Save & Continue" and returns the set-up's coroutine once [hold] holds the set-up. That
     * coroutine is the one child of the view model's scope that the tap adds.
     */
    private fun saveAndContinue(vm: AuthViewModel, hold: Gate): Job {
        val scope = vm.viewModelScope.coroutineContext.job
        val before = scope.children.toSet()
        hold.holdNext()
        assertTrue("A set-up started", vm.setupWithSecretKey())
        hold.awaitHeld()
        return (scope.children.toSet() - before).single()
    }

    /** Taps "Save & Continue" and lets the set-up run to its end. */
    private suspend fun runToTheEnd(vm: AuthViewModel, vault: TwoReadSetUp) {
        val setUp = saveAndContinue(vm, vault.betweenTheReads)
        vault.betweenTheReads.release()
        awaitEnd(setUp)
    }

    /** Waits until [setUp] has ended, its finally included. The bound only keeps a broken test from hanging. */
    private suspend fun awaitEnd(setUp: Job) = withTimeout(30.seconds) { setUp.join() }

    /** Both reads of the set-up found the Secret Key [shown], whole. */
    private fun assertBothReadsFound(shown: ByteArray, vault: TwoReadSetUp) {
        assertEquals("Reads of the Secret Key", 2, vault.reads.size)
        vault.reads.forEachIndexed { i, read ->
            assertFalse("Read ${i + 1} found zeros", read.isZeroed())
            assertArrayEquals("Read ${i + 1}", shown, read)
        }
    }

    /** The view model's pending Secret Key itself, which is private, so read by reflection. */
    private fun pendingSecretKeyOf(vm: AuthViewModel): ByteArray? =
        AuthViewModel::class.java.getDeclaredField("pendingSecretKey")
            .apply { isAccessible = true }
            .get(vm) as ByteArray?

    private fun ByteArray.isZeroed() = all { it == 0.toByte() }

    /** The real auth repository, and the doubles under it that a test looks at. */
    private class Device(
        val repo: AuthRepositoryImpl,
        val skWrapper: InMemorySkWrapper,
        val keyHolder: VaultKeyHolder,
        val skHolder: SecretKeyHolder,
    )

    /**
     * A new device with nothing stored, and the real repository started on it on the doubles of
     * AuthTestDoubles.kt, as AuthRepositoryImplUnlockTest starts it. Waits for its start-up work.
     */
    private suspend fun newDevice(): Device {
        val context: Context = RuntimeEnvironment.getApplication()
        val prefs = SimulatedDiskPrefs()
        val crypto = TestCrypto()
        val guard = AuthStoreGuard(prefs)
        val skWrapper = InMemorySkWrapper(prefs, guard)
        val keyHolder = VaultKeyHolder()
        val skHolder = SecretKeyHolder()
        // DataStore creates the file on first write, so it must not exist yet.
        val dataStore = PreferenceDataStoreFactory.create(scope = newScope()) {
            File(tempFolder.root, "auth.preferences_pb")
        }
        val startUp = newScope()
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
            kdfMigrator = KdfMigrator(
                prefs, crypto, FixedCapacity(context), skWrapper, guard,
                vaultKeyCopiesOn(prefs, crypto), keyHolder, FakeBootStamp(context),
            ),
            secretKeyWrapper = skWrapper,
            secretKeyHolder = skHolder,
            appScope = startUp,
        )
        startUp.coroutineContext.job.children.toList().forEach { it.join() }
        return Device(repo, skWrapper, keyHolder, skHolder)
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }

    /**
     * Stands in for the repository's set-up with a Secret Key. The real one reads the Secret Key it
     * was handed for the password check first, whose key derivation copies it at once, and later
     * for the wrap and the holder, which copy it only when they run. This double reads it twice, on
     * the thread it runs on: once for the password check, and once for the later reads.
     * [betweenTheReads] can hold it in between. It ends with [answer].
     */
    private class TwoReadSetUp : AuthRepository by unused() {
        val betweenTheReads = Gate("the set-up, between its two reads of the Secret Key")

        /** Each array that a set-up was handed, as it is now. */
        val handed: MutableList<ByteArray> = CopyOnWriteArrayList()

        /** What each read found, in order. */
        val reads: MutableList<ByteArray> = CopyOnWriteArrayList()

        @Volatile var answer: () -> AppResult<Unit> = { AppResult.Success(Unit) }

        override fun isSetupComplete(): Flow<Boolean> = flowOf(false)
        override fun isUnlocked(): Flow<Boolean> = flowOf(false)
        override fun isPinSetup(): Flow<Boolean> = flowOf(false)
        override fun needsPasswordCopy(): Flow<Boolean> = flowOf(false)

        override suspend fun setupMasterPasswordWithSecretKey(
            password: CharArray,
            secretKey: ByteArray,
        ): AppResult<Unit> {
            handed += secretKey
            reads += secretKey.copyOf()
            betweenTheReads.pass()
            reads += secretKey.copyOf()
            return answer()
        }
    }

    private companion object {
        const val PASSWORD = "correct horse battery"
    }
}
