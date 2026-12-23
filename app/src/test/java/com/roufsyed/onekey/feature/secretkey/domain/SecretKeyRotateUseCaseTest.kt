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
import org.junit.Assert.assertNotEquals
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
 * Behavioural locks for [SecretKeyRotateUseCase].
 *
 * What this file pins:
 *  - Happy path returns Success carrying the FRESH SK (not the previous
 *    SK that was in the holder before the rotate). This is the "drop
 *    old SK on rotate" property surfaced at the use-case layer; the
 *    wrapper's `wrap()` does the matching deletion at the Keystore layer.
 *  - The transition the use case passes to the migrator is
 *    [SecretKeyTransition.Rotate] (NOT Enable) - distinguishing the two
 *    matters because the migrator's precondition check refuses Enable
 *    when an SK is already active and refuses Rotate when one is not.
 *  - After a successful rotate the holder serves the NEW SK (not the
 *    pre-rotate one). The OLD bytes are zeroed by [SecretKeyHolder.setBytes]
 *    before publishing the new reference.
 *  - The master-password CharArray is zeroed on every branch.
 *  - The fresh SK ByteArray returned to the caller is independent of the
 *    holder's internal copy (defensive-copy contract).
 *  - Migrator failure does NOT install the new SK into the holder; the
 *    pre-rotate SK stays live.
 *  - A caller cancelled while the rotate runs, as a lock that closes the
 *    Secret Key screen cancels the view model's scope, still gets the
 *    result, and the vault, still open, gets the new SK in its holder. A
 *    caller cancelled before the rotate starts never reaches the migrator,
 *    and the old SK stays.
 *  - A rotate that ends after the vault was locked keeps the new SK out of
 *    the holder, which the lock emptied; the caller still gets the new SK.
 *
 * The tests of a lock call the use case on a thread of their own, as the
 * view model calls it on the main thread, and the migrator double answers
 * from Dispatchers.Default, as the real one does, so its result comes back
 * across dispatchers as in the app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SecretKeyRotateUseCaseTest {

    private lateinit var authPrefs: SharedPreferences
    private lateinit var crypto: CryptoManager
    private lateinit var guard: AuthStoreGuard
    private lateinit var wrapper: SecretKeyKeystoreWrapper
    private lateinit var detector: DeviceCapacityDetector
    private lateinit var holder: SecretKeyHolder
    private lateinit var vaultKeyHolder: VaultKeyHolder
    private lateinit var recordingMigrator: RecordingMigrator
    private lateinit var useCase: SecretKeyRotateUseCase

    /** Stands in for the main thread, where the view model calls the use case. */
    private val main: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    /** Stands in for the view model's scope. */
    private val caller = CoroutineScope(SupervisorJob() + main)

    @Before fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        authPrefs = context.getSharedPreferences(
            "sk_rotate_use_case_test_${System.nanoTime()}",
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
        useCase = SecretKeyRotateUseCase(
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

    @Test fun happy_path_returns_fresh_sk_and_replaces_holder_contents() = runBlocking {
        val oldSk = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { 0xAA.toByte() }
        holder.setBytes(oldSk)
        assertTrue(holder.isPresent())

        recordingMigrator.responseFactory = { AppResult.Success(Unit) }
        val password = "correct horse battery staple".toCharArray()

        val result = useCase(password)

        assertTrue(result is AppResult.Success)
        val newSk = (result as AppResult.Success).data
        assertFalse(
            "Rotate must produce a DIFFERENT SK than the one in the holder " +
                "before the call (drop old SK on rotate)",
            newSk.contentEquals(oldSk),
        )

        // Holder must now serve the new SK, not the old one.
        holder.withBytes { sk ->
            assertArrayEquals(
                "Holder must serve the freshly-generated SK after rotate",
                newSk,
                sk,
            )
            assertFalse(
                "Holder must NOT serve the pre-rotate SK after a successful rotate",
                sk.contentEquals(oldSk),
            )
        }

        assertTrue(
            "Use case must invoke runSecretKeyTransition with Rotate (not Enable)",
            recordingMigrator.capturedTransition is SecretKeyTransition.Rotate,
        )
        assertArrayEquals(
            "Rotate.newSk handed to the migrator must match the use case's return",
            newSk,
            (recordingMigrator.capturedTransition as SecretKeyTransition.Rotate).newSk,
        )
        assertTrue(
            "Master password CharArray must be zeroed after success",
            password.all { it == ' ' },
        )
    }

    @Test fun two_rotates_produce_different_sks() = runBlocking {
        // Probabilistic guard: SecureRandom collisions on 128 bits are
        // negligible, so two consecutive rotates must surface as two
        // distinct SKs. A regression that hard-coded the SK would fail
        // this assertion.
        recordingMigrator.responseFactory = { AppResult.Success(Unit) }
        holder.setBytes(ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH))

        val first = (useCase("p1".toCharArray()) as AppResult.Success).data.copyOf()
        recordingMigrator.capturedTransition = null
        val second = (useCase("p2".toCharArray()) as AppResult.Success).data

        assertFalse(
            "Two consecutive rotates must produce different SK bytes (SecureRandom)",
            first.contentEquals(second),
        )
        assertNotEquals(
            "Returned array identity must differ on consecutive calls (defensive copy)",
            first,
            second,
        )
    }

    @Test fun migrator_failure_leaves_old_sk_in_holder() = runBlocking {
        val oldSk = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { 0xCC.toByte() }
        holder.setBytes(oldSk)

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
            "Holder must remain loaded with the OLD SK on rotate failure",
            holder.isPresent(),
        )
        holder.withBytes { sk ->
            assertArrayEquals(
                "Holder must still serve the pre-rotate SK after a failed rotate",
                oldSk,
                sk,
            )
        }
        assertTrue(
            "Master password CharArray must be zeroed on failure",
            password.all { it == ' ' },
        )
    }

    @Test fun returned_sk_is_independent_of_holder_internal_copy() = runBlocking {
        recordingMigrator.responseFactory = { AppResult.Success(Unit) }
        val result = useCase("p".toCharArray()) as AppResult.Success
        val returned = result.data

        // Mutate the returned array (simulating the caller zeroing it).
        // The holder MUST still serve the original SK bytes.
        val original = returned.copyOf()
        returned.fill(0)

        holder.withBytes { sk ->
            assertArrayEquals(
                "Returned SK and holder's defensive copy must be independent " +
                    "(use-case copyOf contract): caller zeroing the returned " +
                    "array does NOT zero the holder's bytes",
                original,
                sk,
            )
        }
    }

    @Test fun wrong_password_failure_routes_message_to_caller() = runBlocking {
        holder.setBytes(ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH))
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

    // -- A lock during the rotate ------------------------------------------------

    @Test fun a_caller_cancelled_while_the_rotate_runs_still_gets_its_result_and_the_open_vault_the_new_sk() {
        // A lock that closes the Secret Key screen cancels the view model's scope
        // while the migrator works, and the migrator saves the rotate all the same.
        val oldSk = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { 0xAA.toByte() }
        holder.setBytes(oldSk)
        val password = "correct horse battery staple".toCharArray()
        val results = CopyOnWriteArrayList<AppResult<ByteArray>>()
        val call = callHeldAfterTheRotate(password, results)

        caller.cancel()
        recordingMigrator.afterTheChange.release()
        awaitEnd(call)

        assertEquals("The cancelled caller must still get the result", 1, results.size)
        val newSk = (results.single() as AppResult.Success).data
        assertFalse("The rotate must make a new Secret Key", newSk.contentEquals(oldSk))
        holder.withBytes { sk ->
            assertArrayEquals("The open vault must hold the new Secret Key", newSk, sk)
        }
        assertTrue("Master password CharArray must be zeroed", password.all { it == ' ' })
    }

    @Test fun a_rotate_that_ends_after_a_lock_keeps_the_new_sk_out_of_the_holder() {
        holder.setBytes(ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { 0xAA.toByte() })
        val password = "correct horse battery staple".toCharArray()
        val results = CopyOnWriteArrayList<AppResult<ByteArray>>()
        val call = callHeldAfterTheRotate(password, results)

        lockTheVault()
        recordingMigrator.afterTheChange.release()
        awaitEnd(call)

        val newSk = (results.single() as AppResult.Success).data
        assertEquals(
            "The rotate stands, and the caller still gets the new Secret Key",
            SecretKeyHolder.SECRET_KEY_RAW_LENGTH,
            newSk.size,
        )
        assertFalse("The locked vault must hold no Secret Key, old or new", holder.isPresent())
        assertTrue("Master password CharArray must be zeroed", password.all { it == ' ' })
    }

    @Test fun a_caller_cancelled_before_the_rotate_starts_never_reaches_the_migrator() {
        val oldSk = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { 0xAA.toByte() }
        holder.setBytes(oldSk)
        val password = "correct horse battery staple".toCharArray()
        val results = CopyOnWriteArrayList<AppResult<ByteArray>>()

        val call = caller.launch {
            // As when a lock closed the screen before the rotate started.
            coroutineContext.job.cancel()
            results += useCase(password)
        }
        awaitEnd(call)

        assertTrue("Nothing may come back to the cancelled caller", results.isEmpty())
        assertNull("The migrator must not be called", recordingMigrator.capturedTransition)
        holder.withBytes { sk ->
            assertArrayEquals("The old Secret Key must stay in the holder", oldSk, sk)
        }
        assertTrue("Master password CharArray must be zeroed", password.all { it == ' ' })
    }

    /**
     * Calls the use case in a coroutine of [caller], as the view model does, and returns that
     * coroutine once the migrator double holds the rotate after its answer. What the call
     * returns is added to [results], also when the coroutine was cancelled meanwhile: nothing
     * suspends between the two.
     */
    private fun callHeldAfterTheRotate(password: CharArray, results: MutableList<AppResult<ByteArray>>): Job {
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
            capturedTransition = when (transition) {
                is SecretKeyTransition.Enable -> SecretKeyTransition.Enable(transition.newSk.copyOf())
                is SecretKeyTransition.Rotate -> SecretKeyTransition.Rotate(transition.newSk.copyOf())
                SecretKeyTransition.Disable -> SecretKeyTransition.Disable
            }
            masterPassword.fill(' ')
            responseFactory().also { afterTheChange.pass() }
        }
    }
}
