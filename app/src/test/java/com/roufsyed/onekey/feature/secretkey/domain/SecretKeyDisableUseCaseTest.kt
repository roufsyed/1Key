package com.roufsyed.onekey.feature.secretkey.domain

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.BootStamp
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.DeviceCapacityDetector
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.SecretKeyKeystoreWrapper
import com.roufsyed.onekey.core.security.SecretKeyTransition
import com.roufsyed.onekey.core.security.VaultKeyCopies
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.Gate
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds

/**
 * Behavioural locks for [SecretKeyDisableUseCase].
 *
 * What this file pins:
 *  - Happy path returns Success and clears the in-memory holder. The
 *    on-disk wipe + Keystore alias delete is the migrator's
 *    responsibility (tested in KdfMigrator + SecretKeyTransition).
 *  - The transition the use case passes to the migrator is
 *    [SecretKeyTransition.Disable] (the singleton).
 *  - Migrator failure does NOT clear the holder - the active SK is
 *    untouched and a subsequent `holder.withBytes` continues to serve
 *    the live SK.
 *  - The master-password CharArray is zeroed on every branch.
 *  - A caller cancelled while the disable runs, as a lock that closes the
 *    Secret Key screen cancels the view model's scope, still gets the
 *    result, and the holder is cleared. A caller cancelled before the
 *    disable starts never reaches the migrator, and the SK stays.
 *
 * Follows the same RecordingMigrator pattern as [SecretKeyEnableUseCaseTest]
 * to bypass the production Argon2id path. The tests of a lock call the use
 * case on a thread of their own, as the view model calls it on the main
 * thread, and the migrator double answers from Dispatchers.Default, as the
 * real one does, so its result comes back across dispatchers as in the app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SecretKeyDisableUseCaseTest {

    private lateinit var authPrefs: SharedPreferences
    private lateinit var crypto: CryptoManager
    private lateinit var guard: AuthStoreGuard
    private lateinit var wrapper: SecretKeyKeystoreWrapper
    private lateinit var detector: DeviceCapacityDetector
    private lateinit var holder: SecretKeyHolder
    private lateinit var recordingMigrator: RecordingMigrator
    private lateinit var useCase: SecretKeyDisableUseCase

    /** Stands in for the main thread, where the view model calls the use case. */
    private val main: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    /** Stands in for the view model's scope. */
    private val caller = CoroutineScope(SupervisorJob() + main)

    @Before fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        authPrefs = context.getSharedPreferences(
            "sk_disable_use_case_test_${System.nanoTime()}",
            Context.MODE_PRIVATE,
        )
        authPrefs.edit().clear().commit()
        crypto = CryptoManager()
        guard = AuthStoreGuard(authPrefs)
        wrapper = SecretKeyKeystoreWrapper(authPrefs, guard)
        detector = DeviceCapacityDetector(context)
        holder = SecretKeyHolder()
        recordingMigrator = RecordingMigrator(
            authPrefs, crypto, detector, wrapper, guard,
            vaultKeyCopiesOn(authPrefs, crypto), VaultKeyHolder(), FakeBootStamp(context),
        )
        useCase = SecretKeyDisableUseCase(
            migrator = recordingMigrator,
            holder = holder,
        )
    }

    @After fun tearDown() {
        caller.cancel()
        main.close()
    }

    @Test fun happy_path_returns_success_and_clears_holder() = runBlocking {
        // Seed the holder with a current SK to simulate an unlocked vault.
        holder.setBytes(ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { 0xAB.toByte() })
        assertTrue("Pre-condition: holder must be loaded before disable", holder.isPresent())

        recordingMigrator.responseFactory = { AppResult.Success(Unit) }
        val password = "correct horse battery staple".toCharArray()

        val result = useCase(password)

        assertTrue(
            "Use case must surface migrator success as AppResult.Success",
            result is AppResult.Success,
        )
        assertFalse(
            "Holder must be cleared after a successful disable",
            holder.isPresent(),
        )
        assertTrue(
            "Master password CharArray must be zeroed after success",
            password.all { it == ' ' },
        )
        assertTrue(
            "Use case must invoke runSecretKeyTransition with Disable",
            recordingMigrator.capturedTransition === SecretKeyTransition.Disable,
        )
    }

    @Test fun migrator_failure_leaves_holder_intact() = runBlocking {
        // Seed an SK so we can confirm the holder is NOT cleared on failure.
        holder.setBytes(ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { 0xCC.toByte() })
        recordingMigrator.responseFactory = {
            AppResult.Error(
                IllegalStateException("simulated failure"),
                "Could not stage the new Secret Key settings. Try again.",
            )
        }
        val password = "anything".toCharArray()

        val result = useCase(password)

        assertTrue(result is AppResult.Error)
        assertTrue(
            "Holder must remain loaded when the migrator fails - the active " +
                "SK is untouched and the unlocked session continues",
            holder.isPresent(),
        )
        assertTrue(
            "Master password CharArray must be zeroed on failure",
            password.all { it == ' ' },
        )
    }

    @Test fun wrong_password_failure_routes_message_to_caller() = runBlocking {
        // The VM counts a failed attempt by the failure's type (isWrongCredential),
        // so the use case must hand on the migrator's failure itself.
        val wrongPassword = AuthFailure.WrongMasterPassword()
        recordingMigrator.responseFactory = { AppResult.Error(wrongPassword, wrongPassword.message) }
        val password = "wrong".toCharArray()

        val result = useCase(password)
        assertTrue(result is AppResult.Error)
        val err = result as AppResult.Error
        assertSame(
            "Wrong-password failure must round-trip so the VM can count it as a failed attempt",
            wrongPassword,
            err.exception,
        )
        assertEquals("Incorrect master password. Please try again.", err.message)
        assertTrue(
            "Master password CharArray must be zeroed on wrong-password",
            password.all { it == ' ' },
        )
    }

    // -- A lock during the disable -----------------------------------------------

    @Test fun a_caller_cancelled_while_the_disable_runs_still_gets_its_result_and_the_holder_is_cleared() {
        // A lock that closes the Secret Key screen cancels the view model's scope
        // while the migrator works, and the migrator saves the disable all the same.
        // The vault stays open here, so only the disable can empty the holder.
        holder.setBytes(ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { 0xAB.toByte() })
        val password = "correct horse battery staple".toCharArray()
        val results = CopyOnWriteArrayList<AppResult<Unit>>()
        recordingMigrator.afterTheChange.holdNext()
        val call = caller.launch { results += useCase(password) }
        recordingMigrator.afterTheChange.awaitHeld()

        caller.cancel()
        recordingMigrator.afterTheChange.release()
        awaitEnd(call)

        assertEquals(
            "The cancelled caller must still get the result",
            listOf(AppResult.Success(Unit)),
            results.toList(),
        )
        assertFalse("The old Secret Key must not stay in the holder", holder.isPresent())
        assertTrue("Master password CharArray must be zeroed", password.all { it == ' ' })
    }

    @Test fun a_caller_cancelled_before_the_disable_starts_never_reaches_the_migrator() {
        val sk = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { 0xAB.toByte() }
        holder.setBytes(sk)
        val password = "correct horse battery staple".toCharArray()
        val results = CopyOnWriteArrayList<AppResult<Unit>>()

        val call = caller.launch {
            // As when a lock closed the screen before the disable started.
            coroutineContext.job.cancel()
            results += useCase(password)
        }
        awaitEnd(call)

        assertTrue("Nothing may come back to the cancelled caller", results.isEmpty())
        assertNull("The migrator must not be called", recordingMigrator.capturedTransition)
        holder.withBytes { held ->
            assertArrayEquals("The Secret Key must stay in the holder", sk, held)
        }
        assertTrue("Master password CharArray must be zeroed", password.all { it == ' ' })
    }

    /** Waits until [call] has ended. The bound only keeps a broken test from hanging. */
    private fun awaitEnd(call: Job) = runBlocking { withTimeout(30.seconds) { call.join() } }

    /**
     * Records the transition the use case passes and answers with [responseFactory], on
     * Dispatchers.Default, as the real migrator does. [afterTheChange] can hold it there once
     * it has its answer: the point where the real migrator has saved the change and its
     * result is on its way back to the caller.
     */
    private class RecordingMigrator(
        authPrefs: SharedPreferences,
        crypto: CryptoManager,
        detector: DeviceCapacityDetector,
        wrapper: SecretKeyKeystoreWrapper,
        guard: AuthStoreGuard,
        copies: VaultKeyCopies,
        keyHolder: VaultKeyHolder,
        bootStamp: BootStamp,
    ) : KdfMigrator(authPrefs, crypto, detector, wrapper, guard, copies, keyHolder, bootStamp) {
        @Volatile var responseFactory: () -> AppResult<Unit> = { AppResult.Success(Unit) }
        @Volatile var capturedTransition: SecretKeyTransition? = null
        val afterTheChange = Gate("the migrator double, after its answer")

        override suspend fun runSecretKeyTransition(
            masterPassword: CharArray,
            transition: SecretKeyTransition,
        ): AppResult<Unit> = withContext(Dispatchers.Default) {
            capturedTransition = transition
            masterPassword.fill(' ')
            responseFactory().also { afterTheChange.pass() }
        }
    }
}
