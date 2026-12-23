package com.roufsyed.onekey.core.security

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * [BootStamp.now]: "bootCount:elapsedRealtimeMs", the boot count from Settings.Global.BOOT_COUNT
 * and the milliseconds since boot from SystemClock.elapsedRealtime(), deep sleep included.
 * Robolectric keeps the global settings in memory and runs a clock that moves only when a test
 * moves it.
 *
 * [BootStamp.isLaterBoot]: whether this moment is in a later boot than a stamp. Most tests set
 * this moment's stamp themselves, through [at].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BootStampTest {

    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
    }

    @Test fun now_isTheBootCountAndTheTimeSinceBoot() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        val stamp = BootStamp(context)
        val start = SystemClock.elapsedRealtime()

        assertEquals("7:$start", stamp.now())

        ShadowSystemClock.advanceBy(Duration.ofMillis(2_500))
        assertEquals("The time moves on", "7:${start + 2_500}", stamp.now())

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(60_000))
        assertEquals("Deep sleep counts", "7:${start + 62_500}", stamp.now())

        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 8)
        assertEquals("The boot count is read again", "8:${start + 62_500}", stamp.now())
    }

    @Test fun now_withoutABootCount_givesMinusOne() {
        assertEquals("-1:${SystemClock.elapsedRealtime()}", BootStamp(context).now())
    }

    @Test fun isLaterBoot_aHigherBootCountIsALaterBoot() {
        assertTrue("More time since boot", at("8:9000").isLaterBoot("7:5000"))
        assertTrue("Less time since boot", at("8:100").isLaterBoot("7:5000"))
        assertTrue("Many boots later", at("40:5000").isLaterBoot("7:5000"))
    }

    @Test fun isLaterBoot_theSameBootCountWithNoLessTimeIsTheSameBoot() {
        assertFalse("The same moment", at("7:5000").isLaterBoot("7:5000"))
        assertFalse("Later in the same boot", at("7:9000").isLaterBoot("7:5000"))
    }

    @Test fun isLaterBoot_lessTimeSinceBootIsALaterBoot() {
        // The time since boot goes back only when the phone restarts, whatever the boot counts say.
        assertTrue("The same boot count", at("7:4999").isLaterBoot("7:5000"))
        assertTrue("A lower boot count", at("6:100").isLaterBoot("7:5000"))
        assertTrue("A time of 0", at("7:0").isLaterBoot("7:5000"))
    }

    @Test fun isLaterBoot_aLowerBootCountWithMoreTimeIsNotALaterBoot() {
        assertFalse(at("6:9000").isLaterBoot("7:5000"))
    }

    @Test fun isLaterBoot_anUnknownBootCountLeavesItToTheTimeSinceBoot() {
        val withMoreTime = listOf("-1:9000" to "-1:5000", "8:9000" to "-1:5000", "-1:9000" to "7:5000")
        for ((now, stamp) in withMoreTime) {
            assertFalse("Now $now, stamp $stamp", at(now).isLaterBoot(stamp))
        }
        val withLessTime = listOf("-1:100" to "-1:5000", "8:100" to "-1:5000", "-1:100" to "7:5000")
        for ((now, stamp) in withLessTime) {
            assertTrue("Now $now, stamp $stamp", at(now).isLaterBoot(stamp))
        }
    }

    @Test fun isLaterBoot_aStampThatDoesNotReadIsNotALaterBoot() {
        // This moment is a later boot than any stamp that reads: a higher boot count, and less
        // time since boot.
        val now = at("9:1")
        val stamps = listOf(
            "", "7", "7:", ":5", ":", "a:b", "7:x", "x:5", "7:1:2", "7:5:", "7;5", " 7:5", "7:5 ", "7:3.5",
            "-2:5", "7:-1", "2147483648:5", "7:9223372036854775808",
        )
        for (stamp in stamps) {
            assertFalse("Stamp \"$stamp\"", now.isLaterBoot(stamp))
        }
    }

    @Test fun isLaterBoot_whenThisMomentDoesNotReadItIsNotALaterBoot() {
        // A later boot than the stamp, by its boot count and by its time since boot, if it read.
        val stamp = "7:5000"
        for (now in listOf("", "8", "8:", "8:100:1", "x:100", "8:x", "-2:100", "8:-5")) {
            assertFalse("Now \"$now\"", at(now).isLaterBoot(stamp))
        }
    }

    @Test fun isLaterBoot_readsTheStampsThatNowGives() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        val bootStamp = BootStamp(context)
        val stamp = bootStamp.now()

        assertFalse("The same moment", bootStamp.isLaterBoot(stamp))
        ShadowSystemClock.advanceBy(Duration.ofMillis(60_000))
        assertFalse("Later in the same boot", bootStamp.isLaterBoot(stamp))

        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 8)
        assertTrue("The next boot", bootStamp.isLaterBoot(stamp))
    }

    @Test fun isLaterBoot_withoutABootCount_readsTheStampsThatNowGives() {
        val bootStamp = BootStamp(context)
        val stamp = bootStamp.now()

        ShadowSystemClock.advanceBy(Duration.ofMillis(60_000))
        assertFalse("Later in the same boot", bootStamp.isLaterBoot(stamp))
        assertTrue(
            "A stamp with more time since boot than now is from an earlier boot",
            bootStamp.isLaterBoot("-1:${SystemClock.elapsedRealtime() + 1}"),
        )
    }

    /** A [BootStamp] whose [BootStamp.now] gives [stamp]. */
    private fun at(stamp: String): BootStamp = object : BootStamp(context) {
        override fun now(): String = stamp
    }
}
