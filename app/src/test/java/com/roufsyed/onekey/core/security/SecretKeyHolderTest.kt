package com.roufsyed.onekey.core.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * Behavioural locks for [SecretKeyHolder]. The holder is pure JVM state (no
 * Android dependencies) so this test runs without Robolectric.
 *
 * The contract pinned here:
 *  - [SecretKeyHolder.setBytes] copies its input; the caller may zero its
 *    own array without disturbing what the holder serves to [withBytes].
 *  - [SecretKeyHolder.setBytes] rejects any length other than the
 *    locked-design 16 bytes - the wrong size would silently propagate into
 *    Argon2id with no other sanity check downstream.
 *  - [SecretKeyHolder.setBytes] zeros the prior held bytes on overwrite.
 *    During rotate the OLD SK should not linger in heap once the NEW one
 *    is staged.
 *  - [SecretKeyHolder.withBytes] hands the block a FRESH defensive copy
 *    every call. Two concurrent / nested call sites cannot interfere with
 *    each other's lambda state.
 *  - [SecretKeyHolder.withBytes] zeros that copy in `finally`, so a block
 *    that escapes the array reference sees a zero-filled array on
 *    re-read (the published contract).
 *  - [SecretKeyHolder.withBytesOrNull] returns null without running the
 *    block when no SK is held, also once [SecretKeyHolder.clear] has run,
 *    and otherwise hands the block a defensive copy that it zeroes in
 *    `finally`, leaving the held SK intact, as [withBytes] does.
 *  - [SecretKeyHolder.isPresent] reflects setBytes/clear, never lies after
 *    a throw out of [withBytes].
 *  - [SecretKeyHolder.clear] is idempotent and observable.
 *  - A reader's copy and a writer's swap-and-zero take turns: a
 *    [SecretKeyHolder.clear] or [SecretKeyHolder.setBytes] that comes while
 *    a reader copies the held SK waits until the copy is made, so the reader
 *    gets the whole SK and the old one is zeroed only after that. The
 *    holder's test hook pauses the reader there, and the tests wait for the
 *    writer to block or finish, not for any length of time.
 *  - A reader's block, of [SecretKeyHolder.withBytes] or
 *    [SecretKeyHolder.withBytesOrNull], runs outside that turn:
 *    [SecretKeyHolder.clear] does not wait for it, and leaves the block's own
 *    copy whole.
 *
 * [SecretKeyHolder.isPresent] reads under the same monitor only so that it
 * sees the latest write from any thread. No test here pins that: a stale read
 * cannot be produced on demand.
 *
 * The class lives in core/security alongside [VaultKeyHolder] which has an
 * analogous memory-hygiene story; the two holders MUST behave identically
 * with respect to "lambda-scoped plaintext, zeroed on exit".
 */
class SecretKeyHolderTest {

    private fun makeKey(seed: Int): ByteArray =
        ByteArray(SecretKeyHolder.SECRET_KEY_RAW_LENGTH) { (seed + it).toByte() }

    @Test fun isPresent_is_false_on_construction() {
        val holder = SecretKeyHolder()
        assertFalse(
            "Fresh holder must report no SK loaded",
            holder.isPresent(),
        )
    }

    @Test fun withBytes_throws_when_no_secret_key_is_loaded() {
        val holder = SecretKeyHolder()
        assertThrows(
            "withBytes must throw when isPresent() is false",
            IllegalStateException::class.java,
        ) {
            holder.withBytes { it.size }
        }
    }

    @Test fun setBytes_rejects_wrong_length() {
        val holder = SecretKeyHolder()
        assertThrows(
            "setBytes must reject any length other than 16 bytes",
            IllegalArgumentException::class.java,
        ) {
            holder.setBytes(ByteArray(15))
        }
        assertThrows(
            "setBytes must reject any length other than 16 bytes",
            IllegalArgumentException::class.java,
        ) {
            holder.setBytes(ByteArray(17))
        }
        // Length checks must not have leaked the SK into the holder.
        assertFalse(holder.isPresent())
    }

    @Test fun setBytes_copies_input_array() {
        val holder = SecretKeyHolder()
        val input = makeKey(seed = 1)
        holder.setBytes(input)

        // Mutate the caller's array; the holder MUST still serve the
        // original bytes. This is the "defensive copy" contract that lets
        // the caller zero its own array safely after setBytes returns.
        input.fill(0)
        holder.withBytes { sk ->
            assertArrayEquals(
                "withBytes must serve the original bytes after caller mutation",
                makeKey(seed = 1),
                sk,
            )
        }
    }

    @Test fun setBytes_overwrite_zeros_prior_held_bytes() {
        val holder = SecretKeyHolder()
        val first = makeKey(seed = 7)
        holder.setBytes(first)

        // Snapshot a reference to the first defensive copy by extracting
        // the field via reflection. We never expose this in production
        // but the test needs it to assert the old buffer is wiped before
        // the new one takes over.
        val firstBuffer = heldArray(holder)
        assertArrayEquals("Defensive copy must equal source", first, firstBuffer)

        // Overwrite with a different value. The old buffer should be zeroed
        // in place by setBytes before the new one is published.
        val second = makeKey(seed = 42)
        holder.setBytes(second)

        assertTrue(
            "Prior held buffer must be zero-filled after overwrite",
            firstBuffer.all { it == 0.toByte() },
        )
        holder.withBytes { sk ->
            assertArrayEquals("Holder now serves the new SK", second, sk)
        }
    }

    @Test fun withBytes_returns_generic_result_type() {
        val holder = SecretKeyHolder()
        holder.setBytes(makeKey(seed = 3))

        // The <R> generic must allow arbitrary return types (String,
        // SecretKey, Int, etc.) so callers can extract a non-secret
        // value out of the lambda without smuggling the bytes themselves.
        val length: Int = holder.withBytes { sk -> sk.size }
        assertEquals(16, length)

        val firstByte: Byte = holder.withBytes { sk -> sk[0] }
        assertEquals(3.toByte(), firstByte)
    }

    @Test fun withBytes_hands_a_fresh_defensive_copy_each_call() {
        val holder = SecretKeyHolder()
        holder.setBytes(makeKey(seed = 5))

        var firstRef: ByteArray? = null
        var secondRef: ByteArray? = null
        holder.withBytes { sk -> firstRef = sk }
        holder.withBytes { sk -> secondRef = sk }

        assertNotSame(
            "withBytes must hand a different defensive copy on each call",
            firstRef,
            secondRef,
        )
        // Both arrays are zero-filled by the time we see them outside the
        // lambda, but their identity must differ - that's what we pin.
    }

    @Test fun withBytes_zeros_the_defensive_copy_in_finally() {
        val holder = SecretKeyHolder()
        holder.setBytes(makeKey(seed = 9))

        var escaped: ByteArray? = null
        holder.withBytes { sk ->
            // Capture the reference (escaping the lambda is the
            // anti-pattern callers are warned against, but the contract
            // is that escape -> zeros).
            escaped = sk
            // Sanity inside the lambda: bytes are still live.
            assertEquals(9.toByte(), sk[0])
        }
        // Outside the lambda the copy MUST be zeroed.
        assertTrue(
            "Defensive copy must be zero-filled after withBytes returns",
            escaped!!.all { it == 0.toByte() },
        )
    }

    @Test fun withBytes_zeros_the_defensive_copy_when_block_throws() {
        val holder = SecretKeyHolder()
        holder.setBytes(makeKey(seed = 11))

        var escaped: ByteArray? = null
        assertThrows(IllegalStateException::class.java) {
            holder.withBytes { sk ->
                escaped = sk
                throw IllegalStateException("simulated failure")
            }
        }
        assertTrue(
            "Defensive copy must be zero-filled even when the block throws",
            escaped!!.all { it == 0.toByte() },
        )
        // The HOLDER's copy is unaffected; the SK is still live for the
        // next caller. isPresent() must remain true.
        assertTrue(
            "withBytes throws must NOT clear the holder's reference",
            holder.isPresent(),
        )
        holder.withBytes { sk ->
            assertEquals(11.toByte(), sk[0])
        }
    }

    @Test fun withBytesOrNull_returns_null_without_running_the_block_when_no_secret_key_is_held() {
        val holder = SecretKeyHolder()
        var ran = false

        val result = holder.withBytesOrNull { ran = true; it.size }

        assertNull("An empty holder must report null, not throw", result)
        assertFalse("The block must not run without a Secret Key", ran)
    }

    @Test fun withBytesOrNull_returns_null_once_clear_has_emptied_the_holder() {
        // The Secret Key was loaded, then a clear() (a vault lock) emptied the holder. It
        // must then report no Secret Key, as one that never held any does, and never hand
        // the block the zeroed bytes.
        val holder = SecretKeyHolder()
        holder.setBytes(makeKey(seed = 19))
        holder.clear()
        var ran = false

        val result = holder.withBytesOrNull { ran = true; it.size }

        assertNull("A cleared holder must report null, not throw", result)
        assertFalse("The block must not run after clear", ran)
    }

    @Test fun withBytesOrNull_hands_the_block_the_held_bytes_and_zeroes_its_copy() {
        val holder = SecretKeyHolder()
        holder.setBytes(makeKey(seed = 23))

        var escaped: ByteArray? = null
        val result = holder.withBytesOrNull { sk ->
            escaped = sk
            sk.copyOf()
        }

        assertArrayEquals("The block must get the held Secret Key", makeKey(seed = 23), result)
        assertTrue(
            "The copy handed to the block must be zero-filled once the call returns",
            escaped!!.all { it == 0.toByte() },
        )
        assertArrayEquals(
            "Reading the Secret Key must leave the held one intact",
            makeKey(seed = 23),
            holder.withBytes { it.copyOf() },
        )
    }

    @Test fun withBytesOrNull_zeroes_its_copy_when_the_block_throws() {
        val holder = SecretKeyHolder()
        holder.setBytes(makeKey(seed = 29))

        var escaped: ByteArray? = null
        assertThrows(IllegalArgumentException::class.java) {
            holder.withBytesOrNull { sk ->
                escaped = sk
                throw IllegalArgumentException("simulated failure")
            }
        }
        assertTrue(
            "The copy must be zero-filled even when the block throws",
            escaped!!.all { it == 0.toByte() },
        )
        assertArrayEquals(
            "A throwing block must leave the held Secret Key intact",
            makeKey(seed = 29),
            holder.withBytes { it.copyOf() },
        )
    }

    @Test fun isPresent_flips_with_setBytes_and_clear() {
        val holder = SecretKeyHolder()
        assertFalse(holder.isPresent())

        holder.setBytes(makeKey(seed = 1))
        assertTrue(holder.isPresent())

        holder.clear()
        assertFalse(holder.isPresent())
    }

    @Test fun clear_zeros_the_held_buffer_in_place() {
        val holder = SecretKeyHolder()
        holder.setBytes(makeKey(seed = 13))

        val buffer = heldArray(holder)
        assertArrayEquals(makeKey(seed = 13), buffer)

        holder.clear()

        assertTrue(
            "clear must zero the previously held buffer in place",
            buffer.all { it == 0.toByte() },
        )
        // And drop the reference so withBytes throws.
        assertThrows(IllegalStateException::class.java) {
            holder.withBytes { it.size }
        }
    }

    @Test fun clear_is_idempotent() {
        val holder = SecretKeyHolder()
        holder.setBytes(makeKey(seed = 17))

        holder.clear()
        // Second clear must NOT throw.
        holder.clear()
        assertFalse(holder.isPresent())
    }

    @Test fun two_distinct_keys_round_trip_independently() {
        // Regression guard: setBytes -> clear -> setBytes must not mix
        // residual bytes from the previous SK into the new one.
        val holder = SecretKeyHolder()
        holder.setBytes(makeKey(seed = 1))
        holder.clear()
        holder.setBytes(makeKey(seed = 100))

        holder.withBytes { sk ->
            assertArrayEquals(
                "Holder must serve only the most recently set SK",
                makeKey(seed = 100),
                sk,
            )
            assertNotEquals(
                "Sanity: the test keys must differ",
                makeKey(seed = 1).first(),
                sk.first(),
            )
        }
    }

    @Test fun clear_waits_while_a_reader_copies_the_held_key_and_the_reader_gets_all_of_it() {
        // A vault lock while the encrypted export reads the Secret Key. Had clear() zeroed
        // the held array during the copy, the export would have written a backup that the
        // real Secret Key cannot open, and reported success.
        assertAWriterWaitsForAReadersCopy(
            read = { holder -> holder.withBytesOrNull { it.copyOf() } },
            write = { holder -> holder.clear() },
        ) { holder ->
            assertNull("clear() must still empty the holder", holder.withBytesOrNull { it.size })
        }
    }

    @Test fun setBytes_waits_while_a_reader_copies_the_held_key_and_the_reader_gets_all_of_the_old_one() {
        // A Secret Key rotate while the Emergency Kit reads the Secret Key, which it would
        // otherwise show or print zeroed, wholly or in part.
        val newKey = makeKey(seed = 61)
        assertAWriterWaitsForAReadersCopy(
            read = { holder -> holder.withBytesOrNull { it.copyOf() } },
            write = { holder -> holder.setBytes(newKey) },
        ) { holder ->
            assertArrayEquals(
                "setBytes() must still put the new Secret Key in the holder",
                newKey,
                holder.withBytesOrNull { it.copyOf() },
            )
        }
    }

    @Test fun withBytes_gets_all_of_the_held_key_when_a_clear_comes_during_its_copy() {
        assertAWriterWaitsForAReadersCopy(
            read = { holder -> holder.withBytes { it.copyOf() } },
            write = { holder -> holder.clear() },
        ) { holder ->
            assertFalse("clear() must still empty the holder", holder.isPresent())
        }
    }

    @Test fun clear_does_not_wait_for_a_readers_block() {
        // The encrypted export derives its key inside the block, and the Emergency Kit
        // renders its PDF there. A vault lock meanwhile must neither wait for them nor zero
        // the copy they work on.
        assertClearDoesNotWaitForTheBlock { holder, block -> holder.withBytesOrNull(block) }
    }

    @Test fun clear_does_not_wait_for_a_withBytes_block() {
        assertClearDoesNotWaitForTheBlock { holder, block -> holder.withBytes(block) }
    }

    /**
     * Pauses [read] between its read of the held Secret Key and its copy, through the
     * holder's test hook, and runs [write] on another thread at that moment. Checks that
     * the reader gets the whole Secret Key that was held when it read, that the writer
     * waits for the copy and leaves the held array whole meanwhile, and that it zeroes
     * that array once the copy is made. [afterWrite] then checks what the writer left in
     * the holder.
     */
    private fun assertAWriterWaitsForAReadersCopy(
        read: (SecretKeyHolder) -> ByteArray?,
        write: (SecretKeyHolder) -> Unit,
        afterWrite: (SecretKeyHolder) -> Unit,
    ) {
        val readerPaused = CountDownLatch(1)
        val resumeReader = CountDownLatch(1)
        val holder = SecretKeyHolder(
            betweenReadAndCopy = {
                readerPaused.countDown()
                assertTrue("The reader was never resumed", resumeReader.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            },
        )
        val key = makeKey(seed = 53)
        holder.setBytes(key)
        val held = heldArray(holder)

        val reader = FutureTask(Callable { read(holder) })
        Thread(reader, "reader").start()
        assertTrue("The reader never reached its copy", readerPaused.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        val writer = FutureTask(Callable { write(holder) })
        val writerThread = Thread(writer, "writer").apply { start() }
        val (writerState, heldWhileTheReaderWasPaused) = try {
            awaitBlockedOrTerminated(writerThread) to held.copyOf()
        } finally {
            resumeReader.countDown()
        }
        val readerGot = reader.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        writer.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

        assertArrayEquals("The reader must get the whole Secret Key that was held when it read", key, readerGot)
        assertEquals(
            "The writer must wait while the reader copies the held Secret Key",
            Thread.State.BLOCKED,
            writerState,
        )
        assertArrayEquals(
            "Nothing may zero the held Secret Key while a reader copies it",
            key,
            heldWhileTheReaderWasPaused,
        )
        assertTrue("The writer must zero the old Secret Key once it is copied", held.all { it == 0.toByte() })
        afterWrite(holder)
    }

    /**
     * Runs [read] on another thread with a block that holds on until the test lets it
     * finish, and calls clear() on a third thread while the block runs. Checks that clear()
     * finishes without waiting for the block, zeroes the held Secret Key and empties the
     * holder, and that the block's own copy stays whole.
     */
    private fun assertClearDoesNotWaitForTheBlock(
        read: (SecretKeyHolder, (ByteArray) -> ByteArray) -> ByteArray?,
    ) {
        val holder = SecretKeyHolder()
        val key = makeKey(seed = 67)
        holder.setBytes(key)
        val held = heldArray(holder)
        val blockStarted = CountDownLatch(1)
        val finishBlock = CountDownLatch(1)
        val reader = FutureTask(
            Callable {
                read(holder) { sk ->
                    blockStarted.countDown()
                    assertTrue("The block was never let finish", finishBlock.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    sk.copyOf()
                }
            },
        )
        Thread(reader, "reader").start()
        assertTrue("The reader's block never started", blockStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

        val clearer = FutureTask(Callable { holder.clear() })
        val clearerThread = Thread(clearer, "clearer").apply { start() }
        try {
            assertEquals(
                "clear() must finish while a reader's block is still running",
                Thread.State.TERMINATED,
                awaitBlockedOrTerminated(clearerThread),
            )
            clearer.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertTrue("clear() must zero the held Secret Key", held.all { it == 0.toByte() })
            assertNull("clear() must empty the holder", holder.withBytesOrNull { it.size })
        } finally {
            finishBlock.countDown()
        }
        assertArrayEquals(
            "The block's own copy must stay whole when clear() runs during the block",
            key,
            reader.get(TIMEOUT_SECONDS, TimeUnit.SECONDS),
        )
    }

    /**
     * Waits until [thread] is blocked, waiting to enter a synchronized block, or has
     * finished, and returns which. How long either takes does not matter: a thread that
     * waits to enter a synchronized block is [Thread.State.BLOCKED] until the monitor it
     * waits for is free. A finished thread is joined first, so what it did is seen by the
     * caller.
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

    /**
     * The holder's own array, read by reflection without its monitor, so only on the
     * thread that put it there through setBytes.
     */
    private fun heldArray(holder: SecretKeyHolder): ByteArray =
        SecretKeyHolder::class.java.getDeclaredField("skBytes").apply { isAccessible = true }
            .get(holder) as ByteArray

    private companion object {
        /** How long a step that must happen may take before the test fails rather than hangs. */
        const val TIMEOUT_SECONDS = 10L
    }
}
