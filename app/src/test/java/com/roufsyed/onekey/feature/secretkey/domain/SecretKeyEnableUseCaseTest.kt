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
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds

/**
 * Behavioural locks for [SecretKeyEnableUseCase].
 *
 * The use case is a thin orchestrator over [KdfMigrator.runSecretKeyTransition]
 * and [SecretKeyHolder.setBytes]; the production migrator's path runs
 * Argon2id which Robolectric cannot drive on host JVM. We therefore inject
 * a recording subclass that captures the transition and short-circuits
 * the suspend boundary. The recording subclass extends the production
 * migrator (now declared `open`) so the use case sees the real type.
 *
 * What this file pins:
 *  - Happy-path: invoke() returns Success carrying a 16-byte ByteArray
 *    that is NOT the same instance as the SK installed into the holder
 *    (defensive copies).
 *  - The transition the use case passes to the migrator is
 *    [SecretKeyTransition.Enable] whose `newSk` matches the bytes the
 *    holder receives.
 *  - The master-password CharArray is zeroed on success.
 *  - On a migrator failure (wrong password, IO error), the use case
 *    returns Error WITHOUT installing the SK into the holder. The
 *    master-password CharArray is still zeroed.
 *  - The freshly-generated SK is non-zero (sanity check on SecureRandom
 *    usage; pinning that the local working copy reaches the migrator).
 *  - A caller cancelled while the change runs, as a lock that closes the
 *    Secret Key screen cancels the view model's scope, still gets the
 *    result, and the vault, still open, gets the new SK in its holder. A
 *    caller cancelled before the change starts never reaches the migrator.
 *  - A change that ends after the vault was locked keeps the new SK out of
 *    the holder; the caller still gets it.
 *
 * The tests of a lock call the use case on a thread of their own, as the
 * view model calls it on the main thread, and the migrator double answers
 * from Dispatchers.Default, as the real one does, so its result comes back
 * across dispatchers as in the app.
 *
 * # Why Robolectric?
 *
 * The use case never touches Android APIs directly, but the migrator
 * does (SharedPreferences). The recording subclass overrides
 * `runSecretKeyTransition` so we do not need a real SharedPreferences
 * roundtrip - but constructing a real KdfMigrator still needs an
 * authPrefs reference. Robolectric supplies a context with an in-memory
 * SharedPreferences so the constructor wiring is exercised end-to-end.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SecretKeyEnableUseCaseTest {

    private lateinit var authPrefs: SharedPreferences
    private lateinit var crypto: CryptoManager
    private lateinit var guard: AuthStoreGuard
    private lateinit var wrapper: SecretKeyKeystoreWrapper
    private lateinit var detector: DeviceCapacityDetector
    private lateinit var holder: SecretKeyHolder
    private lateinit var vaultKeyHolder: VaultKeyHolder
    private lateinit var recordingMigrator: RecordingMigrator
    private lateinit var useCase: SecretKeyEnableUseCase

    /** Stands in for the main thread, where the view model calls the use case. */
    private val main: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    /** Stands in for the view model's scope. */
    private val caller = CoroutineScope(SupervisorJob() + main)

    @Before fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        authPrefs = context.getSharedPreferences(
            "sk_enable_use_case_test_${System.nanoTime()}",
            Context.MODE_PRIVATE,
        )
        authPrefs.edit().clear().commit()
        crypto = CryptoManager()
        guard = AuthStoreGuard(authPrefs)
        wrapper = SecretKeyKeystoreWrapper(authPrefs, guard)
        detector = DeviceCapacityDetector(context)
        holder = SecretKeyHolder()
        // The Secret Key screen runs while the vault is open.
        vaultKeyHolder = VaultKeyHolder().apply { setKey(SecretKeySpec(ByteArray(32) { 1 }, "AES")) }
        recordingMigrator = RecordingMigrator(
            authPrefs, crypto, detector, wrapper, guard,
            vaultKeyCopiesOn(authPrefs, crypto), vaultKeyHolder, FakeBootStamp(context),
        )
        useCase = SecretKeyEnableUseCase(
            migrator = recordingMigrator,
            holder = holder,
            wrapper = wrapper,
            vaultKeyHolder = vaultKeyHolder,
        )
    }

    @After fun tearDown() {
        caller.cancel()
        main.close()
    }

    @Test fun happy_path_returns_success_and_installs_sk_into_holder() = runBlocking {
        recordingMigrator.responseFactory = { AppResult.Success(Unit) }

        val password = "correct horse battery staple".toCharArray()
        val result = useCase(password)

        assertTrue(
            "Use case must surface migrator success as AppResult.Success",
            result is AppResult.Success,
        )
        val returned = (result as AppResult.Success).data
        assertEquals(
            "Returned SK byte array must be exactly 16 bytes (locked design)",
            SecretKeyHolder.SECRET_KEY_RAW_LENGTH,
            returned.size,
        )

        // The holder must have an SK installed (isPresent=true).
        assertTrue(
            "Holder must report SK present after successful enable",
            holder.isPresent(),
        )

        // The returned bytes must equal what the holder serves AND what
        // the migrator received via SecretKeyTransition.Enable.newSk.
        holder.withBytes { sk ->
            assertArrayEquals(
                "Holder must serve the same bytes the use case returned",
                returned,
                sk,
            )
        }

        // The migrator must have been called with an Enable transition.
        val captured = recordingMigrator.capturedTransition
        assertTrue(
            "Use case must invoke runSecretKeyTransition with Enable",
            captured is SecretKeyTransition.Enable,
        )
        assertArrayEquals(
            "Enable.newSk must match the bytes the holder received",
            returned,
            (captured as SecretKeyTransition.Enable).newSk,
        )

        // Password must be zeroed on success.
        assertTrue(
            "Master password CharArray must be zeroed after success",
            password.all { it == ' ' },
        )
    }

    @Test fun migrator_failure_returns_error_and_does_not_install_holder() = runBlocking {
        recordingMigrator.responseFactory = {
            AppResult.Error(
                IllegalStateException("simulated migrator failure"),
                "Could not stage the new Secret Key settings. Try again.",
            )
        }

        val password = "correct horse battery staple".toCharArray()
        val result = useCase(password)

        assertTrue(
            "Use case must surface migrator failure as AppResult.Error",
            result is AppResult.Error,
        )
        assertFalse(
            "Holder must NOT have an SK installed when the migrator fails",
            holder.isPresent(),
        )

        // Password zeroed on the failure path too.
        assertTrue(
            "Master password CharArray must be zeroed after failure",
            password.all { it == ' ' },
        )
    }

    @Test fun wrong_password_failure_returns_error_with_user_facing_message() = runBlocking {
        // The migrator gives a wrong password as AuthFailure.WrongMasterPassword,
        // with its text as the message. The VM counts a failed attempt by that
        // type (isWrongCredential) and shows the message. The use case itself
        // does NOT inspect the failure - the VM owns that policy. We pin that
        // the failure and its message round-trip unchanged.
        val wrongPassword = AuthFailure.WrongMasterPassword()
        recordingMigrator.responseFactory = { AppResult.Error(wrongPassword, wrongPassword.message) }

        val password = "wrong-password".toCharArray()
        val result = useCase(password)

        assertTrue(result is AppResult.Error)
        assertSame(
            "Wrong-password failure must round-trip unchanged so the VM " +
                "can count it as a failed attempt",
            wrongPassword,
            (result as AppResult.Error).exception,
        )
        assertEquals(
            "Wrong-password message must round-trip unchanged",
            "Incorrect master password. Please try again.",
            result.message,
        )
        assertFalse(
            "Holder must NOT have an SK installed on wrong-password",
            holder.isPresent(),
        )
        assertTrue(
            "Master password CharArray must be zeroed on wrong-password",
            password.all { it == ' ' },
        )
    }

    @Test fun generates_fresh_sk_each_call_with_securerandom() = runBlocking {
        // Two successful enables should not produce the same SK bytes.
        // SecureRandom collisions on 128 bits are astronomically unlikely;
        // a regression that hard-codes the SK would surface as identical
        // bytes across calls.
        recordingMigrator.responseFactory = { AppResult.Success(Unit) }
        val firstResult = useCase("p1".toCharArray()) as AppResult.Success
        val firstSk = firstResult.data.copyOf()

        // Reset the holder so the second enable doesn't trip the
        // "already enabled" precondition - although the recording migrator
        // doesn't check, it keeps the call shape clean.
        holder.clear()
        recordingMigrator.capturedTransition = null

        val secondResult = useCase("p2".toCharArray()) as AppResult.Success
        val secondSk = secondResult.data

        // Probabilistic assertion: the two SKs must differ. A 1/2^128
        // probability of collision is below astronomical thresholds.
        assertFalse(
            "Two enable invocations must produce different SK bytes (SecureRandom)",
            firstSk.contentEquals(secondSk),
        )
    }

    // -- A lock during the change ------------------------------------------------

    @Test fun a_caller_cancelled_while_the_change_runs_still_gets_its_result_and_the_open_vault_the_new_sk() {
        // A lock that closes the Secret Key screen cancels the view model's scope
        // while the migrator works, and the migrator saves the change all the same.
        val password = "correct horse battery staple".toCharArray()
        val results = CopyOnWriteArrayList<AppResult<ByteArray>>()
        val call = callHeldAfterTheChange(password, results)

        caller.cancel()
        recordingMigrator.afterTheChange.release()
        awaitEnd(call)

        assertEquals("The cancelled caller must still get the result", 1, results.size)
        val returned = (results.single() as AppResult.Success).data
        holder.withBytes { sk ->
            assertArrayEquals("The open vault must hold the new Secret Key", returned, sk)
        }
        assertTrue("Master password CharArray must be zeroed", password.all { it == ' ' })
    }

    @Test fun a_change_that_ends_after_a_lock_keeps_the_new_sk_out_of_the_holder() {
        val password = "correct horse battery staple".toCharArray()
        val results = CopyOnWriteArrayList<AppResult<ByteArray>>()
        val call = callHeldAfterTheChange(password, results)

        lockTheVault()
        recordingMigrator.afterTheChange.release()
        awaitEnd(call)

        val returned = (results.single() as AppResult.Success).data
        assertEquals(
            "The change stands, and the caller still gets the new Secret Key",
            SecretKeyHolder.SECRET_KEY_RAW_LENGTH,
            returned.size,
        )
        assertFalse("The locked vault must hold no Secret Key", holder.isPresent())
        assertTrue("Master password CharArray must be zeroed", password.all { it == ' ' })
    }

    @Test fun a_caller_cancelled_before_the_change_starts_never_reaches_the_migrator() {
        val password = "correct horse battery staple".toCharArray()
        val results = CopyOnWriteArrayList<AppResult<ByteArray>>()

        val call = caller.launch {
            // As when a lock closed the screen before the change started.
            coroutineContext.job.cancel()
            results += useCase(password)
        }
        awaitEnd(call)

        assertTrue("Nothing may come back to the cancelled caller", results.isEmpty())
        assertNull("The migrator must not be called", recordingMigrator.capturedTransition)
        assertFalse("No Secret Key may be held", holder.isPresent())
        assertTrue("Master password CharArray must be zeroed", password.all { it == ' ' })
    }

    /**
     * Calls the use case in a coroutine of [caller], as the view model does, and returns that
     * coroutine once the migrator double holds the change after its answer. What the call
     * returns is added to [results], also when the coroutine was cancelled meanwhile: nothing
     * suspends between the two.
     */
    private fun callHeldAfterTheChange(password: CharArray, results: MutableList<AppResult<ByteArray>>): Job {
        recordingMigrator.afterTheChange.holdNext()
        val call = caller.launch { results += useCase(password) }
        recordingMigrator.afterTheChange.awaitHeld()
        return call
    }

    /** What AuthRepositoryImpl.lock() does: it clears the Secret Key holder, then locks the vault. */
    private fun lockTheVault() {
        holder.clear()
        vaultKeyHolder.lock()
    }

    /** Waits until [call] has ended. The bound only keeps a broken test from hanging. */
    private fun awaitEnd(call: Job) = runBlocking { withTimeout(30.seconds) { call.join() } }

    /**
     * Recording subclass of [KdfMigrator] that captures the transition
     * passed to [runSecretKeyTransition] and returns a caller-controlled
     * [AppResult]. Bypasses the production Argon2id path entirely; the
     * use case tests do not need the verifier round trip and the host
     * JVM cannot drive Argon2id anyway.
     *
     * The captured transition's `newSk` is a SNAPSHOT taken before the
     * use case's finally block zeros its local working copy - the use
     * case's defensive copy ([holder.setBytes] copies, the return value
     * is a separate copy) ensures the test can compare bytes after the
     * use case returns.
     *
     * It answers on Dispatchers.Default, as the real migrator does, and
     * [afterTheChange] can hold it there once it has its answer: the point
     * where the real migrator has saved the change and its result is on its
     * way back to the caller.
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
            // Snapshot the transition + bytes BEFORE the use case's finally
            // can zero the SK working copy. The Enable / Rotate sealed
            // variants copy their byte payload in the data-class equality
            // override, but the field itself is a reference; we snapshot
            // a copy to be defensive.
            capturedTransition = when (transition) {
                is SecretKeyTransition.Enable -> SecretKeyTransition.Enable(transition.newSk.copyOf())
                is SecretKeyTransition.Rotate -> SecretKeyTransition.Rotate(transition.newSk.copyOf())
                SecretKeyTransition.Disable -> SecretKeyTransition.Disable
            }
            // Mirror the production contract: zero the caller's password
            // even when the test response is a Success placeholder, so
            // the use case's finally pass is the only one that visibly
            // zeros the array (idempotent re-zero is fine).
            masterPassword.fill(' ')
            responseFactory().also { afterTheChange.pass() }
        }
    }
}
