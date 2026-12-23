package com.roufsyed.onekey.core.security

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** The boot count in a stamp from a phone that keeps none. */
private const val UNKNOWN_BOOT_COUNT = -1

/**
 * Boot stamps, "bootCount:elapsedRealtimeMs": the phone's boot count and the milliseconds since
 * this boot began. The save that first stores the password copy keeps one as vk_pw_since, so
 * that a later unlock can tell whether the phone has restarted since then.
 *
 * The boot count is Settings.Global.BOOT_COUNT, which counts the boots since the phone first ran
 * API level 24 or higher; apps may read it and need no permission for that. It is -1 when the
 * phone keeps none. The time since boot is SystemClock.elapsedRealtime(), which includes deep
 * sleep.
 *
 * Open so that a test can set the stamp.
 */
@Singleton
open class BootStamp @Inject constructor(@ApplicationContext private val context: Context) {

    /** The boot stamp of this moment. */
    open fun now(): String {
        val bootCount = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, UNKNOWN_BOOT_COUNT)
        return "$bootCount:${SystemClock.elapsedRealtime()}"
    }
}
