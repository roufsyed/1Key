package com.roufsyed.onekey.testing

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.BootStamp
import com.roufsyed.onekey.core.security.CapacitySnapshot
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.DeviceCapacityDetector
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V1
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V2
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.SecretKeyKeystoreWrapper
import com.roufsyed.onekey.core.security.VaultKeyCopies
import com.roufsyed.onekey.feature.sync.domain.SyncEngine
import com.roufsyed.onekey.feature.sync.domain.SyncState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Test doubles for the tests that run the real auth code on Robolectric, in one
 * file so those tests can share them. Robolectric has no AndroidKeyStore, and
 * Argon2id needs a native library the host JVM lacks, so these stand in for the
 * Keystore keys, the Secret Key wrap and Argon2id. The file also holds a fixed
 * device capacity, a boot stamp that a test sets, the stored copies of the vault
 * key on those doubles, two sync engines that never sync (one zeroes what it is
 * handed, one keeps it), SharedPreferences whose writes to disk can be made to
 * fail, and a gate that holds a caller part-way through a double.
 */

/**
 * How long a wait at a [Gate] may last before it fails the test. Twice the 30 seconds that
 * the tests which use a gate give a call to finish: when such a call waits for a caller that
 * a gate holds, the call's own guard fires first and the failure names that call.
 */
private const val GATE_DEADLOCK_GUARD_SECONDS = 60L

/**
 * A place inside a test double where a test can hold a caller, to act while that caller
 * is part-way through its work.
 *
 * [holdNext] arms the gate: the next caller to reach it waits there, on its own thread,
 * until the test calls [release]. Every other caller passes straight through, so a gate
 * that was armed once never holds a second caller. [awaitHeld] returns once the caller
 * waits at the gate, so a test never sleeps to give it time to get there.
 *
 * Each wait fails with an AssertionError after [GATE_DEADLOCK_GUARD_SECONDS], so a test
 * that goes wrong fails and cannot hang the suite. That bound is a deadlock guard only:
 * no test may rely on the time passing.
 *
 * @param place where the gate stands, for the failure texts.
 */
internal class Gate(private val place: String) {

    private class Hold {
        val reached = CountDownLatch(1)
        val released = CountDownLatch(1)
    }

    /** The hold that the next caller takes; null while callers pass straight through. */
    private val armed = AtomicReference<Hold?>()

    /** The hold that [holdNext] made last: the one [awaitHeld] and [release] act on. */
    @Volatile private var latest: Hold? = null

    /**
     * Arms the gate: the next caller to reach it is held until [release]. A caller that
     * an earlier [holdNext] asked for must have been released first.
     */
    fun holdNext() {
        val previous = latest
        check(previous == null || previous.released.count == 0L) {
            "The gate in $place still holds or waits for a caller"
        }
        val hold = Hold()
        latest = hold
        armed.set(hold)
    }

    /** Returns once the caller that [holdNext] asked for waits at the gate. */
    fun awaitHeld() {
        if (!latestHold().reached.await(GATE_DEADLOCK_GUARD_SECONDS, TimeUnit.SECONDS)) {
            throw AssertionError("No caller reached the gate in $place")
        }
    }

    /**
     * Lets the held caller go on. When no caller has reached the gate yet, the one that
     * [holdNext] asked for will pass straight through.
     */
    fun release() {
        latestHold().released.countDown()
    }

    /** Called by the double at the place where the gate stands. */
    fun pass() {
        val hold = armed.getAndSet(null) ?: return
        hold.reached.countDown()
        if (!hold.released.await(GATE_DEADLOCK_GUARD_SECONDS, TimeUnit.SECONDS)) {
            throw AssertionError("The caller held at the gate in $place was never released")
        }
    }

    private fun latestHold(): Hold = checkNotNull(latest) { "holdNext() was not called for the gate in $place" }
}

/**
 * Counts PBKDF2 and Argon2id calls, and stands in for Argon2id and for the Android
 * Keystore that holds the two keys which wrap the vault key.
 *
 * This Keystore starts empty and holds software keys. It imitates the platform in four
 * ways:
 *  - A load never creates a key, and returns null when the alias holds none, as
 *    `AndroidKeyStoreSpi.engineGetKey` does.
 *  - A load can also return null while the key is still there: see [falseMissing]. On
 *    API 26-30 `android.security.KeyStore.contains` returns false when its call to the
 *    keystore service fails, and `AndroidKeyStoreSpi.engineGetKey` then returns null.
 *  - Get-or-create returns the key that a load reports, and generates one only when the
 *    load reports none, as `CryptoManager.getOrCreateKeystoreKey` does. As there, the
 *    check and the generate are two steps that nothing joins into one: two callers can
 *    both find the alias empty and both generate. [keyGenerationGate] stands between
 *    the two steps.
 *  - Generating under an alias that still holds a key puts a new key there, and the old
 *    key is gone for good, so whatever it wrapped no longer opens. On API 26-30
 *    `AndroidKeyStoreKeyGeneratorSpi.engineGenerateKey` deletes the alias, with
 *    `Credentials.deleteAllTypesForAlias`, before it generates. On API 31+ keystore2
 *    moves the alias to the new key and marks the old key unreferenced (`rebind_alias`
 *    in its database.rs).
 *
 * Tests read [keysCreated], [keysDeleted] and [keyUnder] to see what was done to the keys.
 * Open so that a test can add a fault of its own.
 */
internal open class TestCrypto : CryptoManager() {
    val pbkdf2Calls = AtomicInteger()
    val argon2idCalls = AtomicInteger()

    /**
     * Holds a caller inside a key derivation. Every PBKDF2 and Argon2id call passes this
     * gate after it was counted in [pbkdf2Calls] or [argon2idCalls] and has run
     * [onDerivation], and before it makes its key. So a test that arms it finds the caller
     * where the real derivation spends its time: after the reads that led to the
     * derivation, and before any save that follows it.
     */
    val derivationGate = Gate("a key derivation")

    /**
     * Runs on the caller's thread at each PBKDF2 and Argon2id call, with the very password or
     * PIN array that the call was handed, once the call is counted and before it passes
     * [derivationGate]. With it a test sees each array that a derivation reads, to check
     * later whether the code zeroed it, and can make a derivation throw.
     */
    @Volatile var onDerivation: ((input: CharArray) -> Unit)? = null

    /**
     * Stands between the two steps of get-or-create: a caller that found no key under its
     * alias passes this gate before it generates one. A test that arms it can let a
     * second caller find the same alias still empty.
     */
    val keyGenerationGate = Gate("get-or-create, between its check and its generate")

    /**
     * Runs on the caller's thread each time get-or-create generates a Keystore key, once that
     * key is in place, with the alias it is under. With it a test can check what holds at
     * that moment, such as whether a lock is held.
     */
    @Volatile var onKeyGenerated: ((alias: String) -> Unit)? = null

    /** While set, [createUpgradedKeystoreKey] throws without loading or making a key. */
    @Volatile var failUpgradedKey = false

    private val keystoreLock = Any()
    private val keys = HashMap<String, SecretKey>()
    private val falselyMissing = HashSet<String>()
    private val created = ArrayList<String>()
    private val deleted = ArrayList<String>()

    /** The alias of every Keystore key generated so far, in order. */
    val keysCreated: List<String> get() = synchronized(keystoreLock) { created.toList() }

    /**
     * The alias of every Keystore key delete asked for so far, in order. Each delete then goes
     * on to [CryptoManager.deleteKeystoreKey], which throws KeyStoreException here, as
     * Robolectric has no AndroidKeyStore: the caller sees a delete that failed, and the key
     * stays under its alias.
     */
    val keysDeleted: List<String> get() = synchronized(keystoreLock) { deleted.toList() }

    /** The key that [alias] holds, whatever a load would report; null when it holds none. */
    fun keyUnder(alias: String): SecretKey? = synchronized(keystoreLock) { keys[alias] }

    /** The key under [alias] is gone for good. */
    fun loseAlias(alias: String) {
        synchronized(keystoreLock) {
            checkNotNull(keys.remove(alias)) { "No key under $alias to lose" }
            falselyMissing -= alias
        }
    }

    /** The next load of [alias] reports no key, once, although the key is still there. */
    fun falseMissing(alias: String) {
        synchronized(keystoreLock) {
            check(alias in keys) { "No key under $alias to report as missing" }
            falselyMissing += alias
        }
    }

    override fun getOrCreateLegacyKeystoreKey(): SecretKey = getOrCreateKey(KEYSTORE_ALIAS_V1)

    override fun createUpgradedKeystoreKey(): SecretKey {
        if (failUpgradedKey) throw java.security.ProviderException("No upgraded key in this test")
        return getOrCreateKey(KEYSTORE_ALIAS_V2)
    }

    override fun loadKeystoreKey(alias: String): SecretKey? = synchronized(keystoreLock) { reportedKey(alias) }

    override fun deleteKeystoreKey(alias: String) {
        synchronized(keystoreLock) { deleted += alias }
        super.deleteKeystoreKey(alias)
    }

    /**
     * Returns the key that a load of [alias] reports, and generates one when the load
     * reports none. The check and the generate are two separate steps, as they are in
     * `CryptoManager.getOrCreateKeystoreKey`: a second caller can find the alias empty
     * between the two, and the key that is generated last then takes the place of the
     * other. Only a lock that the callers share prevents that. [keyGenerationGate]
     * stands between the two steps.
     */
    private fun getOrCreateKey(alias: String): SecretKey {
        synchronized(keystoreLock) { reportedKey(alias) }?.let { return it }
        keyGenerationGate.pass()
        val key = synchronized(keystoreLock) { generateKey(alias) }
        onKeyGenerated?.invoke(alias)
        return key
    }

    /** What the Keystore reports [alias] to hold. Uses up a queued false report. */
    private fun reportedKey(alias: String): SecretKey? =
        if (falselyMissing.remove(alias)) null else keys[alias]

    /**
     * Puts a new random key under [alias], in place of any key there. Random, as a real
     * Keystore key is, so no other alias and no other [TestCrypto] ever holds the same key.
     */
    private fun generateKey(alias: String): SecretKey {
        created += alias
        val material = ByteArray(32)
        SecureRandom().nextBytes(material)
        return SecretKeySpec(material, "AES").also { keys[alias] = it }
    }

    override fun deriveKeyFromPassword(password: CharArray, salt: ByteArray): SecretKey {
        pbkdf2Calls.incrementAndGet()
        onDerivation?.invoke(password)
        derivationGate.pass()
        return super.deriveKeyFromPassword(password, salt)
    }

    override fun deriveKeyFromPasswordArgon2id(password: CharArray, salt: ByteArray): SecretKey =
        fastKey(password, salt, null)

    override fun deriveKeyFromPasswordArgon2id(password: CharArray, salt: ByteArray, params: KdfParams): SecretKey =
        fastKey(password, salt, null)

    override fun deriveKeyFromPasswordWithSecretKeyArgon2id(
        password: CharArray,
        secretKey: ByteArray,
        salt: ByteArray,
        params: KdfParams,
    ): SecretKey = fastKey(password, salt, secretKey)

    private fun fastKey(password: CharArray, salt: ByteArray, secretKey: ByteArray?): SecretKey {
        argon2idCalls.incrementAndGet()
        onDerivation?.invoke(password)
        derivationGate.pass()
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(String(password).toByteArray())
        digest.update(salt)
        secretKey?.let(digest::update)
        return SecretKeySpec(digest.digest(), "AES")
    }
}

/**
 * Keeps the Secret Key in memory in place of the Keystore wrap, and records every
 * Keystore delete and sweep the code asks for in [keystoreCalls]. Robolectric has no
 * AndroidKeyStore, so a delete or sweep that gets past the wrapper's own checks throws
 * KeyStoreException; the record notes that, and the exception still reaches the caller.
 * Each copy of the Secret Key that [unwrap] hands out is kept in [unwrapped], so a test
 * can check that the code zeroed it.
 */
internal class InMemorySkWrapper(
    prefs: SharedPreferences,
    private val guard: AuthStoreGuard,
) : SecretKeyKeystoreWrapper(prefs, guard) {

    /** One delete or sweep: whether it reached the Keystore, and whether the guard was latched. */
    data class KeystoreCall(val call: String, val reachedKeystore: Boolean, val whileLatched: Boolean)

    val keystoreCalls: MutableList<KeystoreCall> = CopyOnWriteArrayList()
    val unwrapped: MutableList<ByteArray> = CopyOnWriteArrayList()

    /**
     * Runs on the caller's thread each time [unwrap] hands out a copy of the Secret Key,
     * once that copy is in [unwrapped]. With it a test acts at one exact read of the Secret
     * Key, part-way through the code that reads it.
     */
    @Volatile var onUnwrap: (() -> Unit)? = null

    /**
     * Runs on the caller's thread at each wrap, and at each delete and sweep before it is
     * tried, with the name of the call. A wrap stands in for the Keystore key that the real
     * wrapper creates for the Secret Key. With it a test can check what holds at that moment,
     * such as whether a lock is held.
     */
    @Volatile var onKeystoreWork: ((call: String) -> Unit)? = null

    private var held: ByteArray? = null

    override fun wrap(skRaw: ByteArray, targetVersion: Int): String {
        onKeystoreWork?.invoke("wrap($targetVersion)")
        held = skRaw.copyOf()
        return "in-memory-v$targetVersion"
    }

    override fun unwrap(): ByteArray? = held?.copyOf()?.also {
        unwrapped += it
        onUnwrap?.invoke()
    }

    override fun deleteAliasVersion(version: Int) =
        record("deleteAliasVersion($version)") { super.deleteAliasVersion(version) }

    override fun deleteAllSkAliases() = record("deleteAllSkAliases") { super.deleteAllSkAliases() }

    override fun sweepOrphanAliases(keepVersions: Set<Int>) =
        record("sweepOrphanAliases($keepVersions)") { super.sweepOrphanAliases(keepVersions) }

    private fun record(call: String, delete: () -> Unit) {
        onKeystoreWork?.invoke(call)
        val whileLatched = guard.latched
        try {
            delete()
        } catch (e: KeyStoreException) {
            keystoreCalls += KeystoreCall(call, reachedKeystore = true, whileLatched = whileLatched)
            throw e
        }
        keystoreCalls += KeystoreCall(call, reachedKeystore = false, whileLatched = whileLatched)
    }
}

internal class FixedCapacity(context: Context) : DeviceCapacityDetector(context) {
    override fun snapshot() = CapacitySnapshot(
        totalRamMb = 4_096L,
        isLowRamDevice = false,
        availableCores = 4,
        socModel = "unknown",
        maxArgon2MemoryMb = 256,
        recommendedPreset = KdfPreset.STANDARD,
        enabledPresets = setOf(KdfPreset.STANDARD),
    )
}

/**
 * A boot stamp that a test sets in place of the phone's boot count and clock.
 * [BootStamp.isLaterBoot] compares with it too, as it reads this moment through [now].
 */
internal class FakeBootStamp(context: Context) : BootStamp(context) {

    /** What [now] gives. */
    @Volatile var stamp: String = "7:3600000"

    override fun now(): String = stamp
}

/**
 * The real [VaultKeyCopies] on [prefs] and [crypto], with the API level that the test runs
 * on, for a phone that has a secure lock screen.
 */
internal fun vaultKeyCopiesOn(prefs: SharedPreferences, crypto: CryptoManager): VaultKeyCopies =
    VaultKeyCopies(prefs, crypto, Build.VERSION.SDK_INT) { true }

internal object NoSync : SyncEngine {
    override val state: StateFlow<SyncState> = MutableStateFlow(SyncState.Idle)

    override fun maybeTriggerSync(password: CharArray, secretKey: ByteArray?) {
        // The real engine consumes both buffers.
        password.fill(' ')
        secretKey?.fill(0)
    }

    override fun dismissChip() = Unit
}

/**
 * A sync engine that keeps the very buffers each sync is handed and zeroes none of them,
 * as the real engine leaves them for the coroutine it launches. So a test sees what the
 * repository handed over, and whether anyone zeroed those buffers afterwards: the
 * repository must not, once the engine has them.
 *
 * While [failToStart] is set, [maybeTriggerSync] keeps the buffers and then throws it, as
 * SyncEngineImpl rethrows a failure to start its coroutine, whose block then never
 * starts, so nothing in the engine zeroes them. In the app, kotlinx-coroutines has
 * by then also handed that failure to the uncaught exception handler, which ends the
 * process on Android; this double leaves that step out.
 */
internal class KeepingSync : SyncEngine {

    /** The two buffers of one sync, as they were handed over. */
    class Handed(val password: CharArray, val secretKey: ByteArray?)

    /** Every sync that was asked for, in order. */
    val handed: MutableList<Handed> = CopyOnWriteArrayList()

    /** When set, each call throws it once it has kept the buffers. */
    @Volatile var failToStart: Exception? = null

    override val state: StateFlow<SyncState> = MutableStateFlow(SyncState.Idle)

    override fun maybeTriggerSync(password: CharArray, secretKey: ByteArray?) {
        handed += Handed(password, secretKey)
        failToStart?.let { throw it }
    }

    override fun dismissChip() = Unit
}

/**
 * SharedPreferences that keeps memory and disk apart, the way SharedPreferencesImpl
 * does: commit() changes the in-memory map first and then writes the whole map to the
 * file. So a commit that fails leaves its change in memory, and the next commit that
 * reaches the disk writes that change too. Listeners hear about a commit whether or not
 * it reached the disk, and a commit with nothing new for the disk returns true without
 * writing. Getters throw ClassCastException for a value of another type.
 *
 * Tests queue failures with [failNextCommit] and [throwOnNextCommit], read the disk
 * with [onDisk], count the saves with [commitCount] and the reads with [readCount], and
 * start a new process with [restart].
 *
 * Unlike SharedPreferencesImpl, listeners run on the thread that commits
 * (SharedPreferencesImpl posts them to the main thread when commit() runs on another
 * thread), and apply() writes at once, like commit(). The app reaches its auth store
 * through EncryptedSharedPreferences, which keeps its own listeners and calls them on
 * the committing thread before commit() returns, also when commit() throws. Tests that
 * act from a listener rely only on it running before commit() returns, which holds for
 * this class and for EncryptedSharedPreferences.
 *
 * @param reportsClear whether listeners hear a clear(), with a null key, as those of
 *   SharedPreferencesImpl do in an app that targets API 30 or later.
 *   EncryptedSharedPreferences tells its listeners only about the keys that an edit names,
 *   never about a clear(): false stands for it.
 */
internal class SimulatedDiskPrefs(private val reportsClear: Boolean = true) : SharedPreferences {

    private sealed interface Failure {
        object ReturnFalse : Failure
        class Throw(val error: Throwable) : Failure
    }

    private val lock = Any()
    private var memory = HashMap<String, Any>()
    private var disk = HashMap<String, Any>()
    private var memoryGeneration = 0L
    private var diskGeneration = 0L
    private var commits = 0
    private var reads = 0
    private val failures = ArrayDeque<Failure>()
    private val listeners = LinkedHashSet<SharedPreferences.OnSharedPreferenceChangeListener>()

    /**
     * How many saves were made since this object was created: every commit() and apply()
     * of an editor, whether or not it changed anything or reached the disk.
     */
    val commitCount: Int get() = synchronized(lock) { commits }

    /**
     * How many reads were made since this object was created: every call of a getter, of
     * contains() and of getAll(). [onDisk] is not one of them.
     */
    val readCount: Int get() = synchronized(lock) { reads }

    /** The next commit that has something to write changes memory only and returns false. */
    fun failNextCommit() = synchronized(lock) { failures.addLast(Failure.ReturnFalse) }

    /** The next commit that has something to write changes memory only and throws [error]. */
    fun throwOnNextCommit(error: Throwable) = synchronized(lock) { failures.addLast(Failure.Throw(error)) }

    /** A copy of what is on disk. */
    fun onDisk(): Map<String, Any> = synchronized(lock) { HashMap(disk) }

    /** A new process: memory is read again from the disk; listeners and queued failures are gone. */
    fun restart() = synchronized(lock) {
        memory = HashMap(disk)
        memoryGeneration = diskGeneration
        listeners.clear()
        failures.clear()
    }

    override fun getAll(): Map<String, *> = read { HashMap(memory) }

    override fun getString(key: String, defValue: String?): String? =
        read { memory[key] as String? ?: defValue }

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        read { memory[key] as MutableSet<String>? ?: defValues }

    override fun getInt(key: String, defValue: Int): Int =
        read { memory[key] as Int? ?: defValue }

    override fun getLong(key: String, defValue: Long): Long =
        read { memory[key] as Long? ?: defValue }

    override fun getFloat(key: String, defValue: Float): Float =
        read { memory[key] as Float? ?: defValue }

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        read { memory[key] as Boolean? ?: defValue }

    override fun contains(key: String): Boolean = read { memory.containsKey(key) }

    /** Counts one read in [readCount], then reads memory under the lock. */
    private inline fun <T> read(value: () -> T): T = synchronized(lock) {
        reads++
        value()
    }

    override fun edit(): SharedPreferences.Editor = Editor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener,
    ) {
        synchronized(lock) { listeners += listener }
    }

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener,
    ) {
        synchronized(lock) { listeners -= listener }
    }

    private fun commitEdit(modified: Map<String, Any?>, clear: Boolean): Boolean {
        val keysModified = ArrayList<String>()
        val (failure, toNotify) = synchronized(lock) {
            commits++
            // Memory first, as commitToMemory does. A null value removes the key.
            var changesMade = false
            if (clear && memory.isNotEmpty()) {
                memory.clear()
                changesMade = true
            }
            for ((key, value) in modified) {
                if (value == null) {
                    if (!memory.containsKey(key)) continue
                    memory.remove(key)
                } else {
                    if (memory[key] == value) continue
                    memory[key] = value
                }
                changesMade = true
                keysModified += key
            }
            if (changesMade) memoryGeneration++
            // Then the whole map, but only when memory holds something the disk does not.
            val needsWrite = diskGeneration < memoryGeneration
            val queued = if (needsWrite) failures.removeFirstOrNull() else null
            if (needsWrite && queued == null) {
                disk = HashMap(memory)
                diskGeneration = memoryGeneration
            }
            queued to listeners.toList()
        }
        // A throw ends commit() before SharedPreferencesImpl would notify anyone.
        if (failure is Failure.Throw) throw failure.error
        // Otherwise listeners hear about the change whether or not it reached the disk:
        // null for a clear (see reportsClear), then each changed key, the last one first.
        if (clear && reportsClear) toNotify.forEach { it.onSharedPreferenceChanged(this, null) }
        for (key in keysModified.asReversed()) toNotify.forEach { it.onSharedPreferenceChanged(this, key) }
        return failure == null
    }

    private inner class Editor : SharedPreferences.Editor {
        private val modified = HashMap<String, Any?>()
        private var clear = false

        override fun putString(key: String, value: String?) = change(key, value)

        override fun putStringSet(key: String, values: MutableSet<String>?) =
            change(key, values?.let { HashSet(it) })

        override fun putInt(key: String, value: Int) = change(key, value)

        override fun putLong(key: String, value: Long) = change(key, value)

        override fun putFloat(key: String, value: Float) = change(key, value)

        override fun putBoolean(key: String, value: Boolean) = change(key, value)

        override fun remove(key: String) = change(key, null)

        override fun clear(): SharedPreferences.Editor {
            clear = true
            return this
        }

        override fun commit(): Boolean {
            val result = commitEdit(HashMap(modified), clear)
            modified.clear()
            clear = false
            return result
        }

        override fun apply() {
            commit()
        }

        private fun change(key: String, value: Any?): SharedPreferences.Editor {
            modified[key] = value
            return this
        }
    }
}
