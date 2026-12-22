package com.roufsyed.onekey.feature.secretkey.domain

import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec

/**
 * [holdNewSecretKeyWhileUnlocked], which puts the Secret Key that an enable or a rotate made
 * into the holder, only while the vault is open.
 *
 * The auth repository's lock() clears the holder first and then marks the vault locked. The
 * tests put a lock at the moments that the function's two checks are for. To stop the function
 * at an exact point, a reader of the holder is paused, through the holder's test hook, while it
 * holds the holder's monitor: a put waits for it there, and the test sees that wait as the
 * putting thread being BLOCKED. The tests wait for a thread to block or finish, never for a
 * length of time. The reader needs a Secret Key to copy, so the holder holds one; a put
 * replaces it whatever it is.
 *
 * A plain JVM test: both holders are plain Kotlin.
 */
class HoldNewSecretKeyTest {

    private val oldSk = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it + 1).toByte() }
    private val newSk = ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (it + 101).toByte() }

    @Test fun an_open_vault_gets_the_new_secret_key() {
        val holder = SecretKeyHolder()
        holder.setBytes(oldSk)

        holdNewSecretKeyWhileUnlocked(holder, openVault(), newSk)

        holder.withBytes { assertArrayEquals("The open vault must hold the new Secret Key", newSk, it) }
    }

    @Test fun a_vault_that_locks_while_the_new_secret_key_goes_in_ends_with_its_holder_empty() {
        val pausedReader = PausedReader()
        val vault = openVault()
        try {
            val put = FutureTask(Callable { holdNewSecretKeyWhileUnlocked(pausedReader.holder, vault, newSk) })
            val putter = Thread(put, "putter").apply { start() }
            assertEquals(
                "The put must find the vault open and wait for the reader",
                Thread.State.BLOCKED,
                awaitBlockedOrTerminated(putter),
            )

            // The lock marks the vault locked while the new Secret Key waits to go in.
            vault.lock()
            pausedReader.resume()
            put.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            pausedReader.resume()
        }

        assertFalse("The locked vault must hold no Secret Key", pausedReader.holder.isPresent())
    }

    @Test fun a_locked_vault_never_gets_the_new_secret_key_into_its_holder() {
        // The holder cannot show a Secret Key that was put in and taken out again at once.
        // Here a put would wait for the paused reader, so the test would see it.
        val pausedReader = PausedReader()
        val vault = VaultKeyHolder()
        val putterState = try {
            val put = FutureTask(Callable { holdNewSecretKeyWhileUnlocked(pausedReader.holder, vault, newSk) })
            val putter = Thread(put, "putter").apply { start() }
            awaitBlockedOrTerminated(putter).also { if (it == Thread.State.TERMINATED) put.get() }
        } finally {
            pausedReader.resume()
        }

        assertEquals(
            "With the vault locked, nothing may be put into the holder",
            Thread.State.TERMINATED,
            putterState,
        )
        pausedReader.holder.withBytes {
            assertArrayEquals("The holder must be left as it was", oldSk, it)
        }
    }

    /** A vault opened with a key of its own. */
    private fun openVault() = VaultKeyHolder().apply { setKey(SecretKeySpec(ByteArray(32) { 7 }, "AES")) }

    /**
     * A holder that holds [oldSk], and a reader of it that is paused, on a thread of its own,
     * between its read and its copy: it holds the holder's monitor until [resume].
     */
    private inner class PausedReader {
        private val paused = CountDownLatch(1)
        private val resumed = CountDownLatch(1)
        val holder = SecretKeyHolder(
            betweenReadAndCopy = {
                paused.countDown()
                assertTrue("The reader was never resumed", resumed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            },
        )

        init {
            holder.setBytes(oldSk)
            Thread({ holder.withBytesOrNull { it.copyOf() } }, "reader").start()
            assertTrue("The reader never reached its copy", paused.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        }

        fun resume() = resumed.countDown()
    }

    /**
     * Waits until [thread] is blocked, waiting to enter a synchronized block, or has finished,
     * and returns which. How long either takes does not matter: a thread that waits to enter a
     * synchronized block is [Thread.State.BLOCKED] until the monitor it waits for is free. A
     * finished thread is joined first, so what it did is seen by the caller.
     */
    private fun awaitBlockedOrTerminated(thread: Thread): Thread.State {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        while (true) {
            when (thread.state) {
                Thread.State.BLOCKED -> return Thread.State.BLOCKED
                Thread.State.TERMINATED -> {
                    thread.join()
                    return Thread.State.TERMINATED
                }
                else -> {
                    check(System.nanoTime() < deadline) { "${thread.name} neither blocked nor finished" }
                    Thread.sleep(1)
                }
            }
        }
    }

    private companion object {
        /** How long a step that must happen may take before the test fails rather than hangs. */
        const val TIMEOUT_SECONDS = 10L
    }
}
