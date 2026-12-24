package com.roufsyed.onekey.core.security

import android.app.Application
import android.content.Context
import android.util.Base64
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.FixedCapacity
import com.roufsyed.onekey.testing.InMemorySkWrapper
import com.roufsyed.onekey.testing.InMemorySkWrapper.KeystoreCall
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.spec.SecretKeySpec

/**
 * [KdfMigrator]'s entry points keep each other out with [AuthStoreGuard.mutex], the one
 * lock for auth state, which belongs to the guard. So a strength change, a Secret Key
 * change and recovery never overlap: not on one migrator, and not on two migrators built
 * on the same guard, which a lock inside each migrator would let run at the same time.
 *
 * Each test holds a first entry point inside a key derivation, with the gate in
 * [TestCrypto], and then starts a second one undispatched, on a scope that uses
 * Dispatchers.Default. Started that way, the second runs on the test thread until it
 * first suspends. The one place where an entry point suspends is its wait for the lock:
 * `withContext(Dispatchers.Default)` does not dispatch a caller whose dispatcher that
 * already is, and nothing that runs under the lock suspends. The first test here pins
 * that. So when the start returns, the second entry point either waits for the lock with
 * none of its work done, or has run to its end. No sleep and no timeout decides which of
 * the two a test sees. The time bounds here only make a deadlock fail the test. One test
 * instead runs each entry point alone and notes every save and every step on a Secret Key
 * alias that the doubles see while the lock is free: there must be none.
 *
 * Runs the real migrator on [SimulatedDiskPrefs]. [TestCrypto] stands in for Argon2id,
 * and [InMemorySkWrapper] for the Keystore wrap of the Secret Key; it records each sweep.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KdfMigratorLockTest {

    private lateinit var context: Context
    private lateinit var scope: CoroutineScope

    // One process; newProcess() replaces them all.
    private lateinit var prefs: SimulatedDiskPrefs
    private lateinit var crypto: TestCrypto
    private lateinit var guard: AuthStoreGuard
    private lateinit var skWrapper: InMemorySkWrapper

    /** Every key that a save changed, in the order the saves were made. */
    private lateinit var savedKeys: MutableList<String?>

    private val password = "correct horse battery"
    private val newSk = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 3 + 7).toByte() }
    private val replacingSk = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it * 5 + 1).toByte() }
    private val customParams = KdfParams(mCostKiB = 96 * 1024, tCost = 3, parallelism = 1)

    /**
     * An entry point of the migrator, and the auth keys that no other entry point saves.
     * The password verifier is left out: both changes save it.
     */
    private enum class EntryPoint(val label: String, val ownKeys: Set<String>) {
        STRENGTH_CHANGE(
            label = "strength change",
            ownKeys = setOf(
                SP_KDF_VERSION,
                SP_KDF_CUSTOM_M,
                SP_KDF_CUSTOM_T,
                SP_KDF_PENDING_VERSION,
                SP_KDF_PENDING_CUSTOM_M,
                SP_KDF_PENDING_CUSTOM_T,
                SP_KDF_PENDING_VERIFIER,
                SP_KDF_PENDING_DIGEST,
                SP_KDF_PENDING_STARTED_AT,
                SP_KDF_PENDING_VK_PW_COPY,
            ),
        ),
        SECRET_KEY_CHANGE(
            label = "Secret Key change",
            ownKeys = setOf(
                SP_SECRET_KEY_ENABLED,
                SP_SECRET_KEY_WRAPPED,
                SP_SK_ACTIVE_ALIAS_VERSION,
                SP_SK_PENDING_VERIFIER,
                SP_SK_PENDING_DIGEST,
                SP_SK_PENDING_STARTED_AT,
                SP_SK_PENDING_TRANSITION_TYPE,
                SP_SK_PENDING_ENABLED,
                SP_SK_PENDING_VK_PW_COPY,
                SP_SK_PENDING_WRAPPED,
                SP_SK_PENDING_ALIAS_VERSION,
            ),
        ),

        /** Saves nothing when nothing is staged. */
        RECOVERY(label = "recovery", ownKeys = emptySet()),
    }

    /** What the doubles have seen so far: an entry point that has started adds to it. */
    private data class WorkDone(val saves: Int, val derivations: Int, val keystoreCalls: List<KeystoreCall>)

    /**
     * Each first entry point with each second one. Recovery is never the first: it derives
     * no key, so the gate cannot hold it. KdfMigratorTest.sharedLock_isUsed covers it.
     */
    private val pairs = listOf(
        EntryPoint.STRENGTH_CHANGE to EntryPoint.SECRET_KEY_CHANGE,
        EntryPoint.STRENGTH_CHANGE to EntryPoint.RECOVERY,
        EntryPoint.SECRET_KEY_CHANGE to EntryPoint.STRENGTH_CHANGE,
        EntryPoint.SECRET_KEY_CHANGE to EntryPoint.RECOVERY,
    )

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After fun tearDown() {
        scope.cancel()
    }

    @Test fun an_entry_point_that_need_not_wait_for_the_lock_runs_to_its_end_without_suspending() {
        // The tests below read "not finished when its undispatched start returns" as "it
        // waits for the lock". That is sound only while an entry point suspends nowhere
        // else: with the lock free, each one must have finished by then.
        for (entryPoint in EntryPoint.entries) {
            newProcess()
            val migrator = newMigrator()

            val call = scope.async(start = CoroutineStart.UNDISPATCHED) { entryPoint.runOn(migrator) }

            assertTrue("${entryPoint.label}: must have finished when its start returns", call.isCompleted)
            assertRan(entryPoint.label, entryPoint, runBlocking { call.await() })
        }
    }

    @Test fun a_second_entry_point_of_one_migrator_waits_until_the_first_has_finished() {
        for ((first, second) in pairs) {
            newProcess()
            val migrator = newMigrator()
            assertTheSecondWaitsUntilTheFirstHasFinished(first, migrator, second, migrator)
        }
    }

    @Test fun an_entry_point_of_a_second_migrator_on_the_same_guard_waits_until_the_first_has_finished() {
        for ((first, second) in pairs) {
            newProcess()
            assertTheSecondWaitsUntilTheFirstHasFinished(first, newMigrator(), second, newMigrator())
        }
    }

    @Test fun an_entry_point_does_all_of_its_work_while_it_holds_the_lock() {
        // The tests above hold an entry point in its first key derivation, which shows that it
        // has the lock by then. This one shows that it keeps the lock to its end. Each call
        // runs alone, and each finds what an interrupted change leaves staged, so that each
        // starts with the save of its recovery step. Every save it makes, and every wrap,
        // delete and sweep of a Secret Key alias it asks for, must come while the lock is
        // held. The Secret Key is turned on, replaced and turned off, so that each of the
        // three changes runs, and the last two delete the alias they replace.
        newProcess()
        val migrator = newMigrator()
        val callUnderWay = AtomicReference<String?>()
        val workSeen = CopyOnWriteArrayList<String>()
        val workOutsideTheLock = CopyOnWriteArrayList<String>()
        fun noteWork(work: String) {
            val call = callUnderWay.get() ?: return
            workSeen += "$call: $work"
            if (!guard.mutex.isLocked) workOutsideTheLock += "$call: $work"
        }
        prefs.registerOnSharedPreferenceChangeListener { _, key -> noteWork("a save of $key") }
        skWrapper.onKeystoreWork = { call -> noteWork("Secret Key alias: $call") }

        val calls = listOf<Pair<String, suspend () -> Any>>(
            "recovery" to { EntryPoint.RECOVERY.runOn(migrator) },
            "strength change" to { EntryPoint.STRENGTH_CHANGE.runOn(migrator) },
            "Secret Key change, on" to { EntryPoint.SECRET_KEY_CHANGE.runOn(migrator) },
            "Secret Key change, replaced" to {
                migrator.runSecretKeyTransition(password.toCharArray(), SecretKeyTransition.Rotate(replacingSk.copyOf()))
            },
            "Secret Key change, off" to {
                migrator.runSecretKeyTransition(password.toCharArray(), SecretKeyTransition.Disable)
            },
        )
        for ((what, call) in calls) {
            stageInterruptedChanges()
            callUnderWay.set(what)
            val result = try {
                runBlocking { withTimeout(DEADLOCK_GUARD_MS) { call() } }
            } finally {
                callUnderWay.set(null)
            }
            if (what == "recovery") {
                assertEquals("$what must have found the staged keys", true, result)
            } else {
                assertTrue("$what must succeed, got $result", result is AppResult.Success<*>)
            }
        }

        assertEquals("Work done while the auth lock was free", emptyList<String>(), workOutsideTheLock)
        // The doubles saw the last step of each call: the sweep of recovery, the last save of a
        // strength change and of turning the Secret Key on, and the delete of the alias that
        // replacing or turning off the Secret Key leaves unused.
        val lastSteps = listOf(
            "recovery: Secret Key alias: ${sweepKeeping(0).call}",
            "strength change: a save of $SP_KDF_VERSION",
            "Secret Key change, on: a save of $SP_SECRET_KEY_ENABLED",
            "Secret Key change, replaced: Secret Key alias: deleteAliasVersion(1)",
            "Secret Key change, off: Secret Key alias: deleteAliasVersion(2)",
        )
        assertEquals("Steps the doubles must have seen", emptyList<String>(), lastSteps - workSeen.toSet())
    }

    @Test fun an_entry_point_cancelled_while_it_waits_for_the_lock_never_runs_and_leaves_the_lock_free() {
        newProcess()
        val migrator = newMigrator()

        crypto.derivationGate.holdNext()
        val strengthChange = scope.async { EntryPoint.STRENGTH_CHANGE.runOn(migrator) }
        crypto.derivationGate.awaitHeld()
        val secretKeyChange = try {
            scope.async(start = CoroutineStart.UNDISPATCHED) { EntryPoint.SECRET_KEY_CHANGE.runOn(migrator) }.also {
                assertFalse("The Secret Key change must wait for the strength change", it.isCompleted)
                // Cancelled while it waits: the strength change is still held in its derivation.
                it.cancel()
            }
        } finally {
            crypto.derivationGate.release()
        }
        val strengthResult = runBlocking {
            withTimeout(DEADLOCK_GUARD_MS) {
                secretKeyChange.join()
                strengthChange.await()
            }
        }

        assertTrue("The Secret Key change must end as cancelled", secretKeyChange.isCancelled)
        assertTrue("The strength change must succeed, got $strengthResult", strengthResult is AppResult.Success<*>)
        assertEquals(
            "The cancelled change must not have saved anything",
            emptyList<String?>(),
            savedKeys.filter { it in EntryPoint.SECRET_KEY_CHANGE.ownKeys },
        )
        assertEquals(
            "The cancelled change must not have started: only the strength change swept",
            listOf(sweepKeeping(0)),
            skWrapper.keystoreCalls,
        )
        assertFalse("The Secret Key must still be off", prefs.getBoolean(SP_SECRET_KEY_ENABLED, false))
        assertFalse("The lock must be free", guard.mutex.isLocked)

        // And it is: the next entry point gets the lock and runs.
        val next = runBlocking { withTimeout(DEADLOCK_GUARD_MS) { EntryPoint.SECRET_KEY_CHANGE.runOn(migrator) } }
        assertTrue("The next change must succeed, got $next", next is AppResult.Success<*>)
        assertTrue(prefs.getBoolean(SP_SECRET_KEY_ENABLED, false))
    }

    // -- helpers ----------------------------------------------------------------

    /**
     * Holds [first] inside its first key derivation, where it has the lock, and starts
     * [second]. The second must then be waiting with none of its work done, and must run
     * only once the first has finished: after the first's last save, and on the state
     * that the first saved. That order alone would also hold if the first made its last
     * save after it gave the lock back: the second is queued on the thread that gave the
     * lock back, and often runs only once that thread is done.
     * [an_entry_point_does_all_of_its_work_while_it_holds_the_lock] covers that.
     */
    private fun assertTheSecondWaitsUntilTheFirstHasFinished(
        first: EntryPoint,
        firstMigrator: KdfMigrator,
        second: EntryPoint,
        secondMigrator: KdfMigrator,
    ) {
        val what = "${first.label}, then ${second.label}"

        crypto.derivationGate.holdNext()
        val firstCall = scope.async { first.runOn(firstMigrator) }
        crypto.derivationGate.awaitHeld()
        val secondCall = try {
            val before = workDone()
            scope.async(start = CoroutineStart.UNDISPATCHED) { second.runOn(secondMigrator) }.also {
                assertFalse("$what: the second must wait for the first", it.isCompleted)
                assertEquals("$what: the second must not have started", before, workDone())
                assertTrue("$what: the lock that the first holds must be the guard's Mutex", guard.mutex.isLocked)
            }
        } finally {
            crypto.derivationGate.release()
        }
        val (firstResult, secondResult) = runBlocking {
            withTimeout(DEADLOCK_GUARD_MS) { firstCall.await() to secondCall.await() }
        }

        assertRan(what, first, firstResult)
        assertRan(what, second, secondResult)
        if (second.ownKeys.isNotEmpty()) {
            val lastSaveOfFirst = savedKeys.indexOfLast { it in first.ownKeys }
            val firstSaveOfSecond = savedKeys.indexOfFirst { it in second.ownKeys }
            assertTrue(
                "$what: every save of the second must come after the last save of the first, got $savedKeys",
                lastSaveOfFirst in 0 until firstSaveOfSecond,
            )
        }
        val ran = setOf(first, second)
        if (EntryPoint.STRENGTH_CHANGE in ran) {
            assertEquals("$what: the new strength", KDF_V3_CUSTOM, prefs.getInt(SP_KDF_VERSION, -1))
            assertEquals("$what: the new memory cost", 96, prefs.getInt(SP_KDF_CUSTOM_M, -1))
            assertEquals("$what: the new time cost", 3, prefs.getInt(SP_KDF_CUSTOM_T, -1))
        }
        val secretKeyOn = EntryPoint.SECRET_KEY_CHANGE in ran
        assertEquals("$what: whether the Secret Key is on", secretKeyOn, prefs.getBoolean(SP_SECRET_KEY_ENABLED, false))
        assertStoredVerifierOpens(what, secretKey = newSk.takeIf { secretKeyOn })
        assertEquals("$what: nothing may stay staged", emptySet<String>(), prefs.all.keys intersect PENDING_AUTH_KEYS)
        assertEquals("$what: memory and disk must agree", prefs.all, prefs.onDisk())
        assertFalse("$what: the guard must not latch", guard.latched)
        assertFalse("$what: the lock must be free again", guard.mutex.isLocked)
    }

    /** Runs this entry point on [migrator]: the result of a change, or what recovery returned. */
    private suspend fun EntryPoint.runOn(migrator: KdfMigrator): Any = when (this) {
        EntryPoint.STRENGTH_CHANGE ->
            migrator.migrateTo(customParams, KdfPreset.CUSTOM, password.toCharArray())
        EntryPoint.SECRET_KEY_CHANGE ->
            migrator.runSecretKeyTransition(password.toCharArray(), SecretKeyTransition.Enable(newSk.copyOf()))
        EntryPoint.RECOVERY -> migrator.resumeIfPending()
    }

    /**
     * A change must have succeeded, and recovery must have found nothing staged. A change
     * that ran before recovery has removed what it staged by then, and a change whose
     * staged keys recovery removed part-way does not succeed.
     */
    private fun assertRan(what: String, entryPoint: EntryPoint, result: Any) {
        when (entryPoint) {
            EntryPoint.RECOVERY -> assertEquals("$what: what ${entryPoint.label} found staged", false, result)
            else -> assertTrue(
                "$what: the ${entryPoint.label} must succeed, got $result",
                result is AppResult.Success<*>,
            )
        }
    }

    private fun workDone() = WorkDone(
        saves = prefs.commitCount,
        derivations = crypto.argon2idCalls.get(),
        keystoreCalls = skWrapper.keystoreCalls.toList(),
    )

    /**
     * One process's store, guard and doubles, with a password-only vault in the store.
     * Every migrator of a test is built on them. [savedKeys] starts after the save that
     * made the vault.
     */
    private fun newProcess() {
        prefs = SimulatedDiskPrefs()
        crypto = TestCrypto()
        guard = AuthStoreGuard(prefs)
        skWrapper = InMemorySkWrapper(prefs, guard)
        seedPasswordOnlyVault()
        savedKeys = CopyOnWriteArrayList()
        prefs.registerOnSharedPreferenceChangeListener { _, key -> savedKeys.add(key) }
    }

    /** A migrator on the guard of this process. Two of them share that guard and nothing else. */
    private fun newMigrator() = KdfMigrator(
        prefs, crypto, FixedCapacity(context), skWrapper, guard,
        vaultKeyCopiesOn(prefs, crypto), VaultKeyHolder(), FakeBootStamp(context),
    )

    private fun seedPasswordOnlyVault() {
        val salt = crypto.generateSalt()
        val key = crypto.deriveKeyFromPasswordArgon2id(password.toCharArray(), salt, KdfPreset.STANDARD.toKdfParams())
        val sealed = crypto.encryptString("VALID", key)
        // The quick copy of the vault key, from which a strength change seals the password copy.
        val quickCopy = crypto.wrapKey(SecretKeySpec(ByteArray(32) { 9 }, "AES"), crypto.createUpgradedKeystoreKey())
        assertTrue(
            prefs.edit()
                .putString(SP_PASSWORD_VERIFIER, base64(salt, sealed.ciphertext, sealed.iv))
                .putInt(SP_KDF_VERSION, KDF_V3_STANDARD)
                .putString(SP_WRAPPED_KEY_CT_V2, base64(quickCopy.ciphertext))
                .putString(SP_WRAPPED_KEY_IV_V2, base64(quickCopy.iv))
                .putBoolean(SP_KEYSTORE_UPGRADED, true)
                .commit(),
        )
    }

    /** Leaves in the store what a strength change and a Secret Key change stage, as a process that died would. */
    private fun stageInterruptedChanges() {
        assertTrue(
            "The staged keys must reach the disk",
            prefs.edit()
                .putInt(SP_KDF_PENDING_VERSION, KDF_V3_CUSTOM)
                .putInt(SP_KDF_PENDING_CUSTOM_M, 96)
                .putInt(SP_KDF_PENDING_CUSTOM_T, 3)
                .putString(SP_KDF_PENDING_VERIFIER, "staged-verifier")
                .putString(SP_KDF_PENDING_DIGEST, "staged-digest")
                .putLong(SP_KDF_PENDING_STARTED_AT, System.currentTimeMillis())
                .putString(SP_KDF_PENDING_VK_PW_COPY, "staged-password-copy")
                .putString(SP_SK_PENDING_VERIFIER, "staged-sk-verifier")
                .putString(SP_SK_PENDING_DIGEST, "staged-sk-digest")
                .putLong(SP_SK_PENDING_STARTED_AT, System.currentTimeMillis())
                .putInt(SP_SK_PENDING_TRANSITION_TYPE, 0)
                .putBoolean(SP_SK_PENDING_ENABLED, true)
                .putString(SP_SK_PENDING_VK_PW_COPY, "staged-sk-password-copy")
                .putString(SP_SK_PENDING_WRAPPED, "staged-wrapped-key")
                .putInt(SP_SK_PENDING_ALIAS_VERSION, 1)
                .commit(),
        )
        assertEquals(
            "Every staged key must be in place",
            PENDING_AUTH_KEYS,
            prefs.onDisk().keys intersect PENDING_AUTH_KEYS,
        )
    }

    /** The stored password check opens with the password and, when given, [secretKey]. */
    private fun assertStoredVerifierOpens(what: String, secretKey: ByteArray?) {
        val (salt, ciphertext, iv) = checkNotNull(prefs.getString(SP_PASSWORD_VERIFIER, null))
            .split(":")
            .map { Base64.decode(it, Base64.NO_WRAP) }
        val key = if (secretKey != null) {
            crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(password.toCharArray(), secretKey, salt, customParams)
        } else {
            crypto.deriveKeyFromPasswordArgon2id(password.toCharArray(), salt, customParams)
        }
        val opened = runCatching { crypto.decryptString(EncryptedData(ciphertext, iv), key) }.getOrNull()
        assertEquals("$what: the stored password check must open", "VALID", opened)
    }

    /** Each part in Base64, joined with ":" as the store keeps a password check. */
    private fun base64(vararg parts: ByteArray): String =
        parts.joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }

    /**
     * The sweep that an entry point's rollback step runs, keeping the active alias version
     * [activeVersion]. Robolectric has no AndroidKeyStore, so the record notes that the
     * sweep reached the Keystore.
     */
    private fun sweepKeeping(activeVersion: Int) =
        KeystoreCall("sweepOrphanAliases([$activeVersion])", reachedKeystore = true, whileLatched = false)

    private companion object {
        /** Only so that a deadlock fails the test and cannot hang the suite. */
        const val DEADLOCK_GUARD_MS = 30_000L
    }
}
