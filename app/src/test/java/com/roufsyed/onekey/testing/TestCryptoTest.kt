package com.roufsyed.onekey.testing

import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V1
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The Keystore that [TestCrypto] stands in for must not hide the race that the real one
 * has. `CryptoManager.getOrCreateKeystoreKey` checks whether its alias holds a key and
 * then generates one, in two steps, and generating under an alias that holds a key
 * destroys that key. A test of two callers that both want a Keystore key relies on the
 * double to do the same: with a get-or-create that was one step, such a test would pass
 * whether or not the callers share a lock.
 */
class TestCryptoTest {

    @Test fun get_or_create_checks_and_then_generates_so_two_callers_with_no_lock_both_generate() {
        val crypto = TestCrypto()
        val firstCaller = Executors.newSingleThreadExecutor()
        crypto.keyGenerationGate.holdNext()
        try {
            val first = firstCaller.submit(Callable { crypto.getOrCreateLegacyKeystoreKey() })
            // The first caller has found the alias empty and has not generated yet.
            crypto.keyGenerationGate.awaitHeld()
            assertEquals(emptyList<String>(), crypto.keysCreated)

            // A second caller finds the alias empty as well, generates, and is not held:
            // the gate was armed for one caller.
            val secondKey = crypto.getOrCreateLegacyKeystoreKey()
            assertEquals(listOf(KEYSTORE_ALIAS_V1), crypto.keysCreated)
            assertSame(secondKey, crypto.keyUnder(KEYSTORE_ALIAS_V1))

            crypto.keyGenerationGate.release()
            val firstKey = first.get(DEADLOCK_GUARD_SECONDS, TimeUnit.SECONDS)

            assertEquals(
                "Both callers must have generated a key",
                listOf(KEYSTORE_ALIAS_V1, KEYSTORE_ALIAS_V1),
                crypto.keysCreated,
            )
            assertSame("The alias must hold the key generated last", firstKey, crypto.keyUnder(KEYSTORE_ALIAS_V1))
            assertFalse(
                "The key the second caller was given must be gone",
                firstKey.encoded.contentEquals(secondKey.encoded),
            )
        } finally {
            crypto.keyGenerationGate.release()
            firstCaller.shutdownNow()
        }
    }

    private companion object {
        /** Only so that a deadlock fails the test and cannot hang the suite. */
        const val DEADLOCK_GUARD_SECONDS = 30L
    }
}
