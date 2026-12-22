package com.roufsyed.onekey.core.security

import android.app.Application
import android.content.SharedPreferences
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Modifier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * [AuthStoreGuard] on [SimulatedDiskPrefs], which keeps memory and disk apart the way
 * SharedPreferencesImpl does: a failed commit leaves its change in memory, and the next
 * commit that reaches the disk writes it. So every failure test checks memory and disk
 * separately. Runs on Robolectric because the guard logs through android.util.Log.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuthStoreGuardTest {

    private val prefs = SimulatedDiskPrefs()
    private val guard = AuthStoreGuard(prefs)

    /** A key of each type, all present: the state each failed save must leave behind. */
    private val before: Map<String, Any> = mapOf(
        SP_SETUP_COMPLETE to true,
        SP_PASSWORD_VERIFIER to "old-verifier",
        SP_KDF_VERSION to 3,
        SP_SK_GENERATED_AT to 1_000L,
        SP_PIN_SALT to "old-salt",
    )

    /** Changes or removes every key in [before], and adds one that was absent. */
    private fun changeEverything() = AuthChanges()
        .putBoolean(SP_SETUP_COMPLETE, false)
        .putString(SP_PASSWORD_VERIFIER, "new-verifier")
        .putInt(SP_KDF_VERSION, 4)
        .putLong(SP_SK_GENERATED_AT, 2_000L)
        .remove(SP_PIN_SALT)
        .putString(SP_PIN_HASH, "new-pin")

    @Test fun failedCommit_memoryRestored() {
        seed(before)
        prefs.failNextCommit()

        assertFalse(guard.commit(changeEverything()))

        assertUnchanged()
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
    }

    @Test fun throwingCommit_restoredAndLatched() {
        seed(before)
        prefs.throwOnNextCommit(IllegalStateException("simulated write error"))

        assertFalse(guard.commit(changeEverything()))

        assertUnchanged()
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
    }

    @Test fun revertFails_failClosed() {
        seed(before)
        prefs.failNextCommit()
        prefs.throwOnNextCommit(IllegalStateException("simulated write error"))

        assertFalse(guard.commit(changeEverything()))

        assertTrue(guard.failedClosed)
        assertTrue(guard.latched)
        assertEquals("disk", before, prefs.onDisk())
    }

    @Test fun laterSuccessfulSave_neverPersistsFailedState() {
        seed(before)
        prefs.failNextCommit()
        assertFalse(guard.commit(changeEverything()))

        // Any later commit that reaches the disk writes the whole map from memory, so it
        // would carry the failed change if memory still held it.
        assertTrue(prefs.edit().putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, 3_000L).commit())
        assertEquals(before + (SP_SK_LAST_KIT_DOWNLOAD_AT to 3_000L), prefs.onDisk())

        // So does the first save of the next process.
        prefs.restart()
        val nextProcess = AuthStoreGuard(prefs)
        assertTrue(nextProcess.commit(AuthChanges().putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, 4_000L)))
        assertEquals(before + (SP_SK_LAST_KIT_DOWNLOAD_AT to 4_000L), prefs.onDisk())
    }

    @Test fun dataStoreEraCopy_notReverted() {
        prefs.failNextCommit()
        val copied = mapOf(SP_SETUP_COMPLETE to true, SP_PASSWORD_VERIFIER to "copied-verifier")

        assertFalse(
            guard.commitDataStoreEraCopy(
                AuthChanges().putBoolean(SP_SETUP_COMPLETE, true).putString(SP_PASSWORD_VERIFIER, "copied-verifier"),
            ),
        )

        assertEquals("memory keeps the copy", copied, prefs.all)
        assertEquals("disk", emptyMap<String, Any>(), prefs.onDisk())
        assertFalse(guard.latched)
        assertTrue(guard.mayDeleteKeys())

        // The next save that reaches the disk writes the copy too.
        assertTrue(guard.commit(AuthChanges().putLong(SP_SK_GENERATED_AT, 1_000L)))
        assertEquals(copied + (SP_SK_GENERATED_AT to 1_000L), prefs.onDisk())
    }

    @Test fun dataStoreEraCopy_throwReachesCaller_notReverted() {
        val error = IllegalStateException("simulated write error")
        prefs.throwOnNextCommit(error)

        val thrown = assertThrows(IllegalStateException::class.java) {
            guard.commitDataStoreEraCopy(AuthChanges().putBoolean(SP_SETUP_COMPLETE, true))
        }

        assertSame(error, thrown)
        assertEquals(mapOf(SP_SETUP_COMPLETE to true), prefs.all)
        assertFalse(guard.latched)
    }

    @Test fun dataStoreEraCopy_refusedWhileLatched() {
        seed(before)
        prefs.failNextCommit()
        assertFalse(guard.commit(changeEverything()))

        assertThrows(AuthFailure.AuthStateReadOnly::class.java) {
            guard.commitDataStoreEraCopy(AuthChanges().putString(SP_PIN_HASH, "copied-pin"))
        }

        assertUnchanged()
    }

    @Test fun successfulSave_reachesDisk_guardStaysClear() {
        seed(before)

        assertTrue(guard.commit(changeEverything()))

        val after = mapOf(
            SP_SETUP_COMPLETE to false,
            SP_PASSWORD_VERIFIER to "new-verifier",
            SP_KDF_VERSION to 4,
            SP_SK_GENERATED_AT to 2_000L,
            SP_PIN_HASH to "new-pin",
        )
        assertEquals("memory", after, prefs.all)
        assertEquals("disk", after, prefs.onDisk())
        assertFalse(guard.latched)
        assertTrue(guard.mayDeleteKeys())
        guard.requireWritable()
    }

    @Test fun latched_refusesSavesAndKeyDeletes() {
        seed(before)
        prefs.failNextCommit()
        assertFalse(guard.commit(changeEverything()))

        assertThrows(AuthFailure.AuthStateReadOnly::class.java) {
            guard.commit(AuthChanges().putString(SP_PIN_HASH, "later-pin"))
        }
        assertThrows(AuthFailure.AuthStateReadOnly::class.java) { guard.requireWritable() }
        assertFalse(guard.mayDeleteKeys())
        assertUnchanged()
    }

    @Test fun revertWriteFails_memoryStillRestored() {
        seed(before)
        // The save and then the undo both fail to write. The undo still restores memory,
        // and the keys read back match, so the guard latches without failing closed.
        prefs.failNextCommit()
        prefs.failNextCommit()

        assertFalse(guard.commit(changeEverything()))

        assertUnchanged()
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
    }

    @Test fun readBackDiffers_failClosed() {
        seed(before)
        // Another writer changes a key right after the undo puts it back, so the keys the
        // guard reads back are not the ones it put back.
        prefs.registerOnSharedPreferenceChangeListener { store, key ->
            if (key == SP_PASSWORD_VERIFIER && store.getString(key, null) == "old-verifier") {
                store.edit().putString(SP_PASSWORD_VERIFIER, "other-writer").commit()
            }
        }
        prefs.failNextCommit()

        assertFalse(guard.commit(changeEverything()))

        assertTrue(guard.failedClosed)
        assertTrue(guard.latched)
    }

    @Test fun cancelledCommit_revertedThenRethrown() {
        seed(before)
        val cancellation = CancellationException("cancelled")
        prefs.throwOnNextCommit(cancellation)

        val thrown = assertThrows(CancellationException::class.java) { guard.commit(changeEverything()) }

        assertSame(cancellation, thrown)
        assertUnchanged()
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
    }

    @Test fun snapshotReadThrows_writesNothing() {
        // SharedPreferencesImpl's getters throw ClassCastException for a value of another type.
        val stored = mapOf<String, Any>(SP_KDF_VERSION to "3")
        seed(stored)

        assertThrows(AuthFailure.CorruptAuthState::class.java) {
            guard.commit(AuthChanges().putInt(SP_KDF_VERSION, 4).putString(SP_PIN_HASH, "new-pin"))
        }

        assertEquals("memory", stored, prefs.all)
        assertEquals("disk", stored, prefs.onDisk())
        assertFalse(guard.latched)
        // Nothing latched, so a save whose keys read cleanly still goes through.
        assertTrue(guard.commit(AuthChanges().putString(SP_PIN_HASH, "new-pin")))
    }

    @Test fun snapshotReadReturnsDefault_writesNothing() {
        // EncryptedSharedPreferences returns the default for a value of another type
        // instead of throwing, so the guard has to notice without an exception.
        val stored = mapOf<String, Any>(
            SP_PASSWORD_VERIFIER to 7,
            SP_SETUP_COMPLETE to "true",
            SP_KDF_VERSION to "3",
            SP_SK_GENERATED_AT to 5,
        )
        seed(stored)
        val lenientGuard = AuthStoreGuard(LenientPrefs(prefs))
        val saves = listOf(
            AuthChanges().putString(SP_PASSWORD_VERIFIER, "new-verifier"),
            AuthChanges().putBoolean(SP_SETUP_COMPLETE, true),
            AuthChanges().putInt(SP_KDF_VERSION, 4),
            AuthChanges().putLong(SP_SK_GENERATED_AT, 2_000L),
        )

        for (save in saves) {
            assertThrows(AuthFailure.CorruptAuthState::class.java) { lenientGuard.commit(save) }
        }

        assertEquals("memory", stored, prefs.all)
        assertEquals("disk", stored, prefs.onDisk())
        assertFalse(lenientGuard.latched)
    }

    @Test fun snapshotReadCancelled_rethrown_writesNothing() {
        seed(before)
        val cancellation = CancellationException("cancelled")
        val cancellingGuard = AuthStoreGuard(
            object : SharedPreferences by prefs {
                override fun getString(key: String, defValue: String?): String? = throw cancellation
            },
        )

        val thrown = assertThrows(CancellationException::class.java) { cancellingGuard.commit(changeEverything()) }

        assertSame(cancellation, thrown)
        assertUnchanged()
        assertFalse(cancellingGuard.latched)
    }

    @Test fun failedClearAll_restoresEveryKey() {
        // A reset must also put back keys this build does not know, types no auth key
        // uses, and a known key that holds a value of another type.
        val stored = before + mapOf(
            "unknown_string" to "kept",
            "unknown_float" to 1.5f,
            "unknown_set" to setOf("a", "b"),
            SP_PIN_KDF_VERSION to "2",
        )
        seed(stored)
        prefs.failNextCommit()

        assertFalse(guard.commit(AuthChanges().clearAll().putBoolean(SP_SK_OPTED_OUT, true)))

        assertEquals("memory", stored, prefs.all)
        assertEquals("disk", stored, prefs.onDisk())
        assertTrue(guard.latched)
        assertFalse(guard.failedClosed)
    }

    @Test fun clearAllSnapshotUnreadable_writesNothing() {
        seed(before)
        // EncryptedSharedPreferences.getAll() throws SecurityException for a value it
        // cannot decrypt; a value of a type no SharedPreferences writes cannot be put back.
        val unreadable = AuthStoreGuard(
            object : SharedPreferences by prefs {
                override fun getAll(): Map<String, *> = throw SecurityException("simulated")
            },
        )
        val unrestorable = AuthStoreGuard(
            object : SharedPreferences by prefs {
                override fun getAll(): Map<String, *> = prefs.all + ("odd" to Any())
            },
        )

        for (clearing in listOf(unreadable, unrestorable)) {
            assertThrows(AuthFailure.CorruptAuthState::class.java) { clearing.commit(AuthChanges().clearAll()) }
            assertFalse(clearing.latched)
        }

        assertUnchanged()
    }

    @Test fun clearAll_removesEveryKey() {
        seed(before + ("unknown_string" to "gone"))

        assertTrue(guard.commit(AuthChanges().clearAll()))

        assertEquals("memory", emptyMap<String, Any>(), prefs.all)
        assertEquals("disk", emptyMap<String, Any>(), prefs.onDisk())
    }

    /**
     * In the app no listener of the store hears a clear (EncryptedSharedPreferences), so the
     * guard counts the saves that clear the store, and only those that reach storage.
     */
    @Test fun clears_countsTheClearingSavesThatReachStorage() {
        seed(before)
        assertEquals("At the start", 0, guard.clears.value)

        assertTrue(guard.commit(changeEverything()))
        assertEquals("A save that clears nothing", 0, guard.clears.value)

        assertTrue(guard.commit(AuthChanges().clearAll()))
        assertEquals("A clear", 1, guard.clears.value)

        seed(before)
        prefs.failNextCommit()
        assertFalse(guard.commit(AuthChanges().clearAll()))
        assertEquals("A clear that failed", 1, guard.clears.value)

        assertThrows(AuthFailure.AuthStateReadOnly::class.java) { guard.commit(AuthChanges().clearAll()) }
        assertEquals("A clear that was refused", 1, guard.clears.value)
    }

    @Test fun saveOnAnotherThread_waitsForTheUndo_thenRefused() {
        seed(before)
        // The other save's result, or what it threw.
        val otherOutcome = AtomicReference<Any?>()
        val otherThread = Thread {
            otherOutcome.set(
                try {
                    guard.commit(AuthChanges().putString(SP_PIN_HASH, "other-thread"))
                } catch (e: Exception) {
                    e
                },
            )
        }
        val started = AtomicBoolean(false)
        // Runs inside the failed commit, while memory still holds the failed change.
        prefs.registerOnSharedPreferenceChangeListener { _, _ ->
            if (started.compareAndSet(false, true)) {
                otherThread.start()
                awaitWaitingOrDone(otherThread)
                // The undo's own write fails too, so a save that ran before the undo
                // would leave the failed change on disk.
                prefs.failNextCommit()
            }
        }
        prefs.failNextCommit()

        assertFalse(guard.commit(changeEverything()))
        otherThread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))

        val other = otherOutcome.get()
        assertTrue("the other save was refused, got $other", other is AuthFailure.AuthStateReadOnly)
        assertUnchanged()
    }

    @Test fun changes_rejectUnknownKeysAndWrongTypes() {
        assertThrows(IllegalArgumentException::class.java) { AuthChanges().putString("not_an_auth_key", "x") }
        assertThrows(IllegalArgumentException::class.java) { AuthChanges().remove("not_an_auth_key") }
        assertThrows(IllegalArgumentException::class.java) { AuthChanges().putInt(SP_PASSWORD_VERIFIER, 1) }
        assertThrows(IllegalArgumentException::class.java) { AuthChanges().putString(SP_KDF_VERSION, "3") }
        assertThrows(IllegalArgumentException::class.java) { AuthChanges().putBoolean(SP_KDF_VERSION, true) }
        assertThrows(IllegalArgumentException::class.java) { AuthChanges().putLong(SP_KDF_VERSION, 3L) }
    }

    @Test fun typeTable_listsEveryAuthPrefKey() {
        val names = Class.forName("com.roufsyed.onekey.core.security.AuthPrefKeysKt").declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .map { it.get(null) as String }

        assertEquals("no name is defined twice", names.size, names.toSet().size)
        assertEquals(names.toSet(), AuthKeys.types.keys)
    }

    @Test fun typeTable_matchesTheTypeEachKeyIsWrittenWith() {
        val notString = mapOf(
            SP_SETUP_COMPLETE to AuthKeyType.BOOLEAN,
            SP_KEYSTORE_UPGRADED to AuthKeyType.BOOLEAN,
            SP_SECRET_KEY_ENABLED to AuthKeyType.BOOLEAN,
            SP_SK_PENDING_ENABLED to AuthKeyType.BOOLEAN,
            SP_SK_OPTED_OUT to AuthKeyType.BOOLEAN,
            SP_KDF_VERSION to AuthKeyType.INT,
            SP_KDF_CUSTOM_M to AuthKeyType.INT,
            SP_KDF_CUSTOM_T to AuthKeyType.INT,
            SP_PIN_KDF_VERSION to AuthKeyType.INT,
            SP_KDF_PENDING_VERSION to AuthKeyType.INT,
            SP_KDF_PENDING_CUSTOM_M to AuthKeyType.INT,
            SP_KDF_PENDING_CUSTOM_T to AuthKeyType.INT,
            SP_SK_PENDING_TRANSITION_TYPE to AuthKeyType.INT,
            SP_SK_ACTIVE_ALIAS_VERSION to AuthKeyType.INT,
            SP_SK_PENDING_ALIAS_VERSION to AuthKeyType.INT,
            SP_KDF_PENDING_STARTED_AT to AuthKeyType.LONG,
            SP_SK_PENDING_STARTED_AT to AuthKeyType.LONG,
            SP_SK_GENERATED_AT to AuthKeyType.LONG,
            SP_SK_LAST_KIT_DOWNLOAD_AT to AuthKeyType.LONG,
        )

        for ((key, type) in AuthKeys.types) {
            assertEquals(key, notString[key] ?: AuthKeyType.STRING, type)
        }
    }

    @Test fun failureTexts_areExact() {
        assertEquals(
            "1Key could not save its settings. Nothing was changed. Free up some storage space, then try again.",
            AuthFailure.AuthStorageWrite().message,
        )
        assertEquals(
            "1Key could not save its settings earlier. Close 1Key completely and open it again, then try again.",
            AuthFailure.AuthStateReadOnly().message,
        )
        assertEquals(
            "1Key could not read its settings. Nothing was changed. Restart your phone and try again. " +
                "Do not uninstall 1Key - that would delete your vault.",
            AuthFailure.CorruptAuthState().message,
        )
    }

    @Test fun withoutGuard_failedChangeReachesDiskWithNextCommit() {
        seed(before)
        val notified = mutableListOf<String?>()
        prefs.registerOnSharedPreferenceChangeListener { _, key -> notified += key }
        prefs.failNextCommit()

        assertFalse(prefs.edit().putString(SP_PASSWORD_VERIFIER, "new-verifier").commit())

        assertEquals("new-verifier", prefs.getString(SP_PASSWORD_VERIFIER, null))
        assertEquals("disk", before, prefs.onDisk())
        assertEquals("listeners hear about a failed commit", listOf<String?>(SP_PASSWORD_VERIFIER), notified)

        assertTrue(prefs.edit().putLong(SP_SK_LAST_KIT_DOWNLOAD_AT, 3_000L).commit())

        assertEquals("new-verifier", prefs.onDisk()[SP_PASSWORD_VERIFIER])
    }

    @Test fun withoutGuard_restartDropsWhatNeverReachedDisk() {
        seed(before)
        prefs.failNextCommit()
        assertFalse(prefs.edit().putString(SP_PASSWORD_VERIFIER, "new-verifier").commit())

        prefs.restart()

        assertEquals(before, prefs.all)
    }

    private fun seed(values: Map<String, Any>) {
        val editor = prefs.edit()
        for ((key, value) in values) {
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> editor.putStringSet(key, value.mapTo(HashSet()) { it as String })
                else -> error("Unexpected seed value")
            }
        }
        assertTrue(editor.commit())
    }

    private fun assertUnchanged() {
        assertEquals("memory", before, prefs.all)
        assertEquals("disk", before, prefs.onDisk())
    }

    /** Waits until [thread] waits for a lock or has finished. */
    private fun awaitWaitingOrDone(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        while (thread.state !in WAITING_OR_DONE) {
            check(System.nanoTime() < deadline) { "The other save neither waited nor finished" }
            Thread.sleep(1)
        }
    }

    /** Getters that return the default for a value of another type, as EncryptedSharedPreferences does. */
    private class LenientPrefs(private val inner: SharedPreferences) : SharedPreferences by inner {
        override fun getString(key: String, defValue: String?): String? = inner.all[key] as? String ?: defValue

        override fun getBoolean(key: String, defValue: Boolean): Boolean = inner.all[key] as? Boolean ?: defValue

        override fun getInt(key: String, defValue: Int): Int = inner.all[key] as? Int ?: defValue

        override fun getLong(key: String, defValue: Long): Long = inner.all[key] as? Long ?: defValue
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
        val WAITING_OR_DONE = setOf(Thread.State.BLOCKED, Thread.State.WAITING, Thread.State.TERMINATED)
    }
}
