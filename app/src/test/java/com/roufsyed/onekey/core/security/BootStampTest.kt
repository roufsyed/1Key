package com.roufsyed.onekey.core.security

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import org.junit.Assert.assertEquals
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
}
