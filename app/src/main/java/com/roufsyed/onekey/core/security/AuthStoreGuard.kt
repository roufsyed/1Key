package com.roufsyed.onekey.core.security

import android.content.SharedPreferences
import android.util.Log
import com.roufsyed.onekey.core.domain.model.AuthFailure
import kotlinx.coroutines.CancellationException
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

private const val TAG = "AuthStoreGuard"

/** The type of value the auth store keeps under a key. */
internal enum class AuthKeyType { STRING, BOOLEAN, INT, LONG }

/**
 * The type of every auth store key in AuthPrefKeys.kt. [AuthChanges] accepts only these
 * keys, each with its own type, and [AuthStoreGuard] reads each one with the getter for
 * its type.
 */
internal object AuthKeys {
    val types: Map<String, AuthKeyType> = mapOf(
        SP_SETUP_COMPLETE to AuthKeyType.BOOLEAN,
        SP_SALT to AuthKeyType.STRING,
        SP_WRAPPED_KEY_CT to AuthKeyType.STRING,
        SP_WRAPPED_KEY_IV to AuthKeyType.STRING,
        SP_PASSWORD_VERIFIER to AuthKeyType.STRING,
        SP_KDF_VERSION to AuthKeyType.INT,
        SP_PIN_HASH to AuthKeyType.STRING,
        SP_PIN_SALT to AuthKeyType.STRING,
        SP_PIN_KDF_VERSION to AuthKeyType.INT,
        SP_KEYSTORE_UPGRADED to AuthKeyType.BOOLEAN,
        SP_WRAPPED_KEY_CT_V2 to AuthKeyType.STRING,
        SP_WRAPPED_KEY_IV_V2 to AuthKeyType.STRING,
        SP_KDF_CUSTOM_M to AuthKeyType.INT,
        SP_KDF_CUSTOM_T to AuthKeyType.INT,
        SP_KDF_PENDING_VERSION to AuthKeyType.INT,
        SP_KDF_PENDING_CUSTOM_M to AuthKeyType.INT,
        SP_KDF_PENDING_CUSTOM_T to AuthKeyType.INT,
        SP_KDF_PENDING_VERIFIER to AuthKeyType.STRING,
        SP_KDF_PENDING_STARTED_AT to AuthKeyType.LONG,
        SP_KDF_PENDING_DIGEST to AuthKeyType.STRING,
        SP_SK_PENDING_VERIFIER to AuthKeyType.STRING,
        SP_SK_PENDING_DIGEST to AuthKeyType.STRING,
        SP_SK_PENDING_STARTED_AT to AuthKeyType.LONG,
        SP_SK_PENDING_TRANSITION_TYPE to AuthKeyType.INT,
        SP_SK_PENDING_ENABLED to AuthKeyType.BOOLEAN,
        SP_SECRET_KEY_WRAPPED to AuthKeyType.STRING,
        SP_SK_PENDING_WRAPPED to AuthKeyType.STRING,
        SP_SECRET_KEY_ENABLED to AuthKeyType.BOOLEAN,
        SP_SK_ACTIVE_ALIAS_VERSION to AuthKeyType.INT,
        SP_SK_PENDING_ALIAS_VERSION to AuthKeyType.INT,
        SP_SK_OPTED_OUT to AuthKeyType.BOOLEAN,
        SP_SK_GENERATED_AT to AuthKeyType.LONG,
        SP_SK_LAST_KIT_DOWNLOAD_AT to AuthKeyType.LONG,
    )
}

/**
 * One save to the auth store, for [AuthStoreGuard.commit]. Each put or remove takes a key
 * from [AuthKeys], a put only with that key's own type, and throws
 * [IllegalArgumentException] otherwise. Works like SharedPreferences.Editor: [clearAll]
 * applies first, then the puts and removes, and a later call for a key replaces an
 * earlier one.
 */
class AuthChanges {
    private val changes = LinkedHashMap<String, Any>()

    internal var clearsAll = false
        private set

    /** The keys this save puts or removes; [clearAll] reaches every other key as well. */
    internal val keys: Set<String> get() = changes.keys

    fun putString(key: String, value: String): AuthChanges = put(key, AuthKeyType.STRING, value)

    fun putBoolean(key: String, value: Boolean): AuthChanges = put(key, AuthKeyType.BOOLEAN, value)

    fun putInt(key: String, value: Int): AuthChanges = put(key, AuthKeyType.INT, value)

    fun putLong(key: String, value: Long): AuthChanges = put(key, AuthKeyType.LONG, value)

    fun remove(key: String): AuthChanges {
        require(key in AuthKeys.types) { "Not an auth store key: $key" }
        changes[key] = Removed
        return this
    }

    /** Removes every key in the store, including keys this build does not know. */
    fun clearAll(): AuthChanges {
        clearsAll = true
        return this
    }

    internal fun applyTo(editor: SharedPreferences.Editor): SharedPreferences.Editor {
        if (clearsAll) editor.clear()
        for ((key, value) in changes) {
            when (value) {
                Removed -> editor.remove(key)
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                else -> error("Unexpected auth store value")
            }
        }
        return editor
    }

    private fun put(key: String, type: AuthKeyType, value: Any): AuthChanges {
        require(AuthKeys.types[key] == type) { "Not a ${type.name} auth store key: $key" }
        changes[key] = value
        return this
    }

    private object Removed
}

/**
 * The only way to write the auth store (the `@Named("auth")` EncryptedSharedPreferences,
 * which keeps its data in a SharedPreferencesImpl).
 *
 * A failed SharedPreferences.commit() is not harmless on its own. SharedPreferencesImpl
 * changes its in-memory map before it writes the file, so a commit that fails leaves its
 * change in memory: every later read sees it, and the next commit that does reach the
 * disk writes the whole map, the failed change included. So [commit]:
 *  1. reads what every key the save touches holds now, and writes nothing if a read
 *     fails ([AuthFailure.CorruptAuthState]);
 *  2. applies the change and commits, treating a throw like a false result;
 *  3. on a failure, restores the values it read with a second commit, which puts them
 *     back in memory even if its own write fails as well, then reads the keys again;
 *  4. latches ([latched]), and also fails closed ([failedClosed]) if putting the values
 *     back threw or the keys read back differ;
 *  5. rethrows a [CancellationException] only after all of that.
 *
 * Saves through the guard run one at a time, under a lock inside the guard, so no other
 * save can start between a failed save and its undo and write the failed change to disk.
 */
@Singleton
class AuthStoreGuard @Inject constructor(
    @Named("auth") private val authPrefs: SharedPreferences,
) {
    private val lock = Any()

    @Volatile private var isLatched = false
    @Volatile private var isFailedClosed = false

    /**
     * True once a save has failed in this process. Until 1Key restarts, the guard
     * refuses every save with [AuthFailure.AuthStateReadOnly], and [mayDeleteKeys] is
     * false. Unless [failedClosed] is also true, memory again holds what it held before
     * the failed save.
     */
    val latched: Boolean get() = isLatched

    /**
     * True when the guard could not confirm that a failed save was undone in memory, so
     * reads may still see part of it. Nothing may rely on the store until 1Key restarts,
     * so unlocks and changes must fail with [AuthFailure.AuthStateReadOnly]. Implies
     * [latched].
     */
    val failedClosed: Boolean get() = isFailedClosed

    /**
     * Saves [changes] in one commit.
     *
     * @return true when the save reached storage; false when it did not. The guard is then
     *   [latched], and the save was undone in memory unless [failedClosed] is also true.
     * @throws AuthFailure.AuthStateReadOnly when the guard was already latched; nothing
     *   was written.
     * @throws AuthFailure.CorruptAuthState when a key the save touches could not be read;
     *   nothing was written.
     * @throws CancellationException when the commit threw it, after the undo; or when a
     *   read threw it, with nothing written.
     */
    fun commit(changes: AuthChanges): Boolean = synchronized(lock) {
        requireWritable()
        val before = try {
            snapshot(changes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Auth store save refused: could not read a value (${e.javaClass.name})")
            throw AuthFailure.CorruptAuthState()
        }
        var thrown: Throwable? = null
        val saved = try {
            changes.applyTo(authPrefs.edit()).commit()
        } catch (t: Throwable) {
            thrown = t
            false
        }
        if (saved) return@synchronized true
        undo(before, thrown)
        if (thrown is CancellationException) throw thrown
        false
    }

    /**
     * Saves the one-time copy of the auth keys out of the legacy DataStore
     * (AuthRepositoryImpl.migrateFromDataStoreIfNeeded). Unlike [commit], a failure is
     * neither undone nor latched: the copied values stay in memory, so this process keeps
     * using them and the next save that reaches the disk writes them too. A throw from
     * commit() reaches the caller unchanged.
     *
     * @return the result of commit(): true when the copy reached storage.
     * @throws AuthFailure.AuthStateReadOnly when the guard is latched; nothing was written.
     */
    fun commitDataStoreEraCopy(changes: AuthChanges): Boolean = synchronized(lock) {
        requireWritable()
        val saved = changes.applyTo(authPrefs.edit()).commit()
        if (!saved) Log.w(TAG, "DataStore-era copy did not reach storage; kept in memory")
        saved
    }

    /**
     * Throws [AuthFailure.AuthStateReadOnly] when the guard is [latched]. A flow that must
     * save calls this before its slow work, so it fails before deriving any key.
     */
    fun requireWritable() {
        if (isLatched) throw AuthFailure.AuthStateReadOnly()
    }

    /**
     * Whether a Keystore delete or sweep may run: only while no save has failed in this
     * process. On top of this, a caller deletes a key only after the save that stopped
     * referencing it returned true.
     */
    fun mayDeleteKeys(): Boolean = !isLatched

    /** The keys a save touches, and the value of each one present before it. */
    private class Snapshot(val keys: Set<String>, val clearsAll: Boolean, val values: Map<String, Any?>)

    private fun snapshot(changes: AuthChanges): Snapshot {
        if (!changes.clearsAll) {
            val keys = changes.keys.toSet()
            return Snapshot(keys, clearsAll = false, values = readTyped(keys))
        }
        // clear() also removes keys this build does not know, which have no type in
        // AuthKeys, so a clearing save reads every key with the type it is stored as.
        val all = HashMap(authPrefs.all)
        check(all.values.all(::isRestorable)) { "Auth store value of an unexpected type" }
        return Snapshot(all.keys + changes.keys, clearsAll = true, values = all)
    }

    private fun readBack(before: Snapshot): Map<String, Any?> =
        if (before.clearsAll) authPrefs.all.filterKeys { it in before.keys } else readTyped(before.keys)

    private fun readTyped(keys: Set<String>): Map<String, Any> {
        val values = HashMap<String, Any>()
        for (key in keys) {
            if (authPrefs.contains(key)) values[key] = readTyped(key, AuthKeys.types.getValue(key))
        }
        return values
    }

    private fun readTyped(key: String, type: AuthKeyType): Any {
        // A value of another type makes SharedPreferencesImpl throw ClassCastException,
        // but EncryptedSharedPreferences returns the default instead. So a present String
        // must not read as null, and each primitive is read with two different defaults:
        // only a stored value of the expected type comes back the same both times.
        val value: Any? = when (type) {
            AuthKeyType.STRING -> authPrefs.getString(key, null)
            AuthKeyType.BOOLEAN ->
                authPrefs.getBoolean(key, false).takeIf { it == authPrefs.getBoolean(key, true) }
            AuthKeyType.INT -> authPrefs.getInt(key, 0).takeIf { it == authPrefs.getInt(key, 1) }
            AuthKeyType.LONG -> authPrefs.getLong(key, 0L).takeIf { it == authPrefs.getLong(key, 1L) }
        }
        return checkNotNull(value) { "Auth store value of an unexpected type" }
    }

    private fun undo(before: Snapshot, thrown: Throwable?) {
        isLatched = true
        val restored = try {
            val editor = authPrefs.edit()
            for (key in before.keys) {
                if (before.values.containsKey(key)) {
                    editor.putStored(key, before.values[key])
                } else {
                    editor.remove(key)
                }
            }
            // SharedPreferencesImpl puts the values back in memory before it writes the
            // file, so memory is restored even when this write fails too: its result
            // does not matter, only what the keys read back.
            editor.commit()
            readBack(before) == before.values
        } catch (t: Throwable) {
            false
        }
        if (!restored) isFailedClosed = true
        Log.w(
            TAG,
            "Auth store save failed (${thrown?.javaClass?.name ?: "commit returned false"}); " +
                "memory restored: $restored; no more auth store changes until 1Key restarts",
        )
    }

    private fun isRestorable(value: Any?): Boolean = when (value) {
        null, is String, is Boolean, is Int, is Long, is Float -> true
        is Set<*> -> value.all { it is String }
        else -> false
    }

    private fun SharedPreferences.Editor.putStored(key: String, value: Any?) {
        when (value) {
            null -> putString(key, null)
            is String -> putString(key, value)
            is Boolean -> putBoolean(key, value)
            is Int -> putInt(key, value)
            is Long -> putLong(key, value)
            is Float -> putFloat(key, value)
            is Set<*> -> putStringSet(key, value.mapTo(HashSet()) { it as String })
            else -> error("Auth store value of an unexpected type")
        }
    }
}
