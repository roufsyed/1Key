package com.roufsyed.onekey.core.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * [VaultKeyHolder.compareWithHeldKey] tells whether a key has the same bytes as the key held,
 * without handing out the bytes of either, and zeroes each copy of them it reads. A key that
 * differs anywhere, in its first byte, its last byte or its length, is a different key, and no
 * key held is its own answer. That the comparison never stops at the first difference cannot be
 * measured here; SourceGuardTest.theHeldKeyComparisonNeverStopsAtTheFirstDifference pins how it
 * is written.
 *
 * Plain JVM, like VaultKeyHolderLockOrderTest: the holder needs no Android class.
 */
class VaultKeyHolderCompareTest {

    private val keyBytes = ByteArray(32) { (it * 5 + 1).toByte() }

    @Test fun a_key_with_the_same_bytes_is_the_same() {
        val holder = holding(keyBytes)

        assertEquals(HeldKeyComparison.SAME, holder.compareWithHeldKey(SecretKeySpec(keyBytes, "AES")))
    }

    @Test fun a_key_that_differs_in_its_first_byte_is_different() {
        val holder = holding(keyBytes)
        val other = keyBytes.copyOf().also { it[0] = (it[0] + 1).toByte() }

        assertEquals(HeldKeyComparison.DIFFERENT, holder.compareWithHeldKey(SecretKeySpec(other, "AES")))
    }

    @Test fun a_key_that_differs_in_its_last_byte_is_different() {
        val holder = holding(keyBytes)
        val other = keyBytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex] + 1).toByte() }

        assertEquals(HeldKeyComparison.DIFFERENT, holder.compareWithHeldKey(SecretKeySpec(other, "AES")))
    }

    @Test fun a_key_that_differs_in_its_length_is_different() {
        val holder = holding(keyBytes)
        // Every byte that the two share matches: only the length tells them apart.
        val shorter = keyBytes.copyOf(keyBytes.size - 1)
        val longer = keyBytes.copyOf(keyBytes.size + 1)

        assertEquals(
            "A key one byte shorter",
            HeldKeyComparison.DIFFERENT,
            holder.compareWithHeldKey(SecretKeySpec(shorter, "AES")),
        )
        assertEquals(
            "A key one byte longer",
            HeldKeyComparison.DIFFERENT,
            holder.compareWithHeldKey(SecretKeySpec(longer, "AES")),
        )
        assertEquals(
            "A held key one byte shorter than the key compared",
            HeldKeyComparison.DIFFERENT,
            holding(shorter).compareWithHeldKey(SecretKeySpec(keyBytes, "AES")),
        )
    }

    @Test fun no_key_is_held_before_a_key_is_put_in_and_after_a_lock() {
        val holder = VaultKeyHolder()
        val key = SecretKeySpec(keyBytes, "AES")

        assertEquals("Before a key is put in", HeldKeyComparison.NO_KEY_HELD, holder.compareWithHeldKey(key))
        holder.setKey(SecretKeySpec(keyBytes, "AES"))
        holder.lock()
        assertEquals("After a lock", HeldKeyComparison.NO_KEY_HELD, holder.compareWithHeldKey(key))
    }

    @Test fun a_comparison_zeroes_each_copy_it_reads_and_leaves_both_keys_and_the_holder_as_they_were() {
        val another = keyBytes.copyOf().also { it[7] = (it[7] + 1).toByte() }
        val cases = listOf(
            Triple("the same", keyBytes, HeldKeyComparison.SAME),
            Triple("another", another, HeldKeyComparison.DIFFERENT),
        )
        for ((what, compared, expected) in cases) {
            val heldKey = RecordingKey(keyBytes)
            val holder = VaultKeyHolder()
            holder.setKey(heldKey)
            // setKey reads the key too, and zeroes the copy it read: only what the comparison
            // reads counts here.
            heldKey.handedOut.clear()
            val key = RecordingKey(compared)

            assertEquals("$what key", expected, holder.compareWithHeldKey(key))

            assertEquals("$what key: copies of the held key that the comparison read", 1, heldKey.handedOut.size)
            assertEquals("$what key: copies of the key compared that it read", 1, key.handedOut.size)
            assertTrue(
                "$what key: each copy must be zeroed",
                (heldKey.handedOut + key.handedOut).all { copy -> copy.all { it == 0.toByte() } },
            )
            assertArrayEquals("$what key: the held key keeps its bytes", keyBytes, heldKey.bytes())
            assertArrayEquals("$what key: so does the key compared", compared, key.bytes())
            assertTrue("$what key: the vault stays open", holder.isUnlocked())
            assertSame("$what key: with the key it held", heldKey, holder.requireKey())
        }
    }

    @Test fun a_key_that_is_not_a_SecretKeySpec_is_never_the_same_and_its_bytes_are_never_read() {
        val other = OtherKindOfKey(keyBytes)

        assertEquals(
            "Another kind of key, compared",
            HeldKeyComparison.DIFFERENT,
            holding(keyBytes).compareWithHeldKey(other),
        )
        val holder = VaultKeyHolder()
        holder.setKey(other)
        assertEquals(
            "Another kind of key, held",
            HeldKeyComparison.DIFFERENT,
            holder.compareWithHeldKey(SecretKeySpec(keyBytes, "AES")),
        )
        assertEquals("Its bytes must never be read", 0, other.reads)
    }

    private fun holding(bytes: ByteArray) = VaultKeyHolder().apply { setKey(SecretKeySpec(bytes, "AES")) }

    /** A key like those the app holds, which keeps each copy of its bytes that it hands out. */
    private class RecordingKey(bytes: ByteArray) : SecretKeySpec(bytes, "AES") {
        val handedOut: MutableList<ByteArray> = CopyOnWriteArrayList()

        override fun getEncoded(): ByteArray = super.getEncoded().also { handedOut += it }

        /** Its bytes, read without being recorded. */
        fun bytes(): ByteArray = super.getEncoded()
    }

    /**
     * A key of a kind other than [SecretKeySpec]. Its bytes come straight from its own array,
     * so a caller that zeroed them would destroy the key: the holder must not read them.
     */
    private class OtherKindOfKey(private val bytes: ByteArray) : SecretKey {
        var reads = 0

        override fun getAlgorithm() = "AES"

        override fun getFormat() = "RAW"

        override fun getEncoded(): ByteArray {
            reads++
            return bytes
        }
    }
}
