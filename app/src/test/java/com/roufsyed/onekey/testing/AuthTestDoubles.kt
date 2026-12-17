package com.roufsyed.onekey.testing

import android.content.Context
import android.content.SharedPreferences
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.CapacitySnapshot
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.DeviceCapacityDetector
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V1
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V2
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.SecretKeyKeystoreWrapper
import com.roufsyed.onekey.feature.sync.domain.SyncEngine
import com.roufsyed.onekey.feature.sync.domain.SyncState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Test doubles for the tests that run the real auth code on Robolectric, in one
 * file so those tests can share them. Robolectric has no AndroidKeyStore, and
 * Argon2id needs a native library the host JVM lacks, so these stand in for the
 * Keystore keys, the Secret Key wrap and Argon2id. The file also holds a fixed
 * device capacity, a sync engine that never syncs, and SharedPreferences whose
 * writes to disk can be made to fail.
 */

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
 *    load reports none, as `CryptoManager.getOrCreateKeystoreKey` does.
 *  - Generating under an alias that still holds a key puts a new key there, and the old
 *    key is gone for good, so whatever it wrapped no longer opens. On API 26-30
 *    `AndroidKeyStoreKeyGeneratorSpi.engineGenerateKey` deletes the alias, with
 *    `Credentials.deleteAllTypesForAlias`, before it generates. On API 31+ keystore2
 *    moves the alias to the new key and marks the old key unreferenced (`rebind_alias`
 *    in its database.rs).
 *
 * Tests read [keysCreated] and [keyUnder] to see what was done to the keys.
 */
internal class TestCrypto : CryptoManager() {
    val pbkdf2Calls = AtomicInteger()
    val argon2idCalls = AtomicInteger()

    /** While set, [createUpgradedKeystoreKey] throws without loading or making a key. */
    @Volatile var failUpgradedKey = false

    private val keystoreLock = Any()
    private val keys = HashMap<String, SecretKey>()
    private val falselyMissing = HashSet<String>()
    private val created = ArrayList<String>()

    /** The alias of every Keystore key generated so far, in order. */
    val keysCreated: List<String> get() = synchronized(keystoreLock) { created.toList() }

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

    private fun getOrCreateKey(alias: String): SecretKey =
        synchronized(keystoreLock) { reportedKey(alias) ?: generateKey(alias) }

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
    private var held: ByteArray? = null

    override fun wrap(skRaw: ByteArray, targetVersion: Int): String {
        held = skRaw.copyOf()
        return "in-memory-v$targetVersion"
    }

    override fun unwrap(): ByteArray? = held?.copyOf()?.also { unwrapped += it }

    override fun deleteAliasVersion(version: Int) =
        record("deleteAliasVersion($version)") { super.deleteAliasVersion(version) }

    override fun deleteAllSkAliases() = record("deleteAllSkAliases") { super.deleteAllSkAliases() }

    override fun sweepOrphanAliases(keepVersions: Set<Int>) =
        record("sweepOrphanAliases($keepVersions)") { super.sweepOrphanAliases(keepVersions) }

    private fun record(call: String, delete: () -> Unit) {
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
 * SharedPreferences that keeps memory and disk apart, the way SharedPreferencesImpl
 * does: commit() changes the in-memory map first and then writes the whole map to the
 * file. So a commit that fails leaves its change in memory, and the next commit that
 * reaches the disk writes that change too. Listeners hear about a commit whether or not
 * it reached the disk, and a commit with nothing new for the disk returns true without
 * writing. Getters throw ClassCastException for a value of another type.
 *
 * Tests queue failures with [failNextCommit] and [throwOnNextCommit], read the disk
 * with [onDisk], count the saves with [commitCount], and start a new process with
 * [restart].
 *
 * Unlike SharedPreferencesImpl, listeners run on the thread that commits
 * (SharedPreferencesImpl posts them to the main thread when commit() runs on another
 * thread), and apply() writes at once, like commit(). The app reaches its auth store
 * through EncryptedSharedPreferences, which keeps its own listeners and calls them on
 * the committing thread before commit() returns, also when commit() throws. Tests that
 * act from a listener rely only on it running before commit() returns, which holds for
 * this class and for EncryptedSharedPreferences.
 */
internal class SimulatedDiskPrefs : SharedPreferences {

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
    private val failures = ArrayDeque<Failure>()
    private val listeners = LinkedHashSet<SharedPreferences.OnSharedPreferenceChangeListener>()

    /**
     * How many saves were made since this object was created: every commit() and apply()
     * of an editor, whether or not it changed anything or reached the disk.
     */
    val commitCount: Int get() = synchronized(lock) { commits }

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

    override fun getAll(): Map<String, *> = synchronized(lock) { HashMap(memory) }

    override fun getString(key: String, defValue: String?): String? =
        synchronized(lock) { memory[key] as String? ?: defValue }

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        synchronized(lock) { memory[key] as MutableSet<String>? ?: defValues }

    override fun getInt(key: String, defValue: Int): Int =
        synchronized(lock) { memory[key] as Int? ?: defValue }

    override fun getLong(key: String, defValue: Long): Long =
        synchronized(lock) { memory[key] as Long? ?: defValue }

    override fun getFloat(key: String, defValue: Float): Float =
        synchronized(lock) { memory[key] as Float? ?: defValue }

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        synchronized(lock) { memory[key] as Boolean? ?: defValue }

    override fun contains(key: String): Boolean = synchronized(lock) { memory.containsKey(key) }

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
        // null for a clear, then each changed key, the last one first.
        if (clear) toNotify.forEach { it.onSharedPreferenceChanged(this, null) }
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
