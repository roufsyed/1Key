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
 * this boot began. The save that first stores the password copy, or seals it again from another
 * copy than itself, keeps one as vk_pw_since, so that a later unlock can tell whether the phone
 * has restarted since then ([isLaterBoot]).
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

    /**
     * Whether this moment ([now]) is in a later boot than [stamp]: true when both boot counts
     * are known and this one is higher, or when the time since boot is now less than [stamp]'s,
     * which it can only be after a restart.
     *
     * A boot count of -1, from a phone that keeps none, is not known, so the time since boot
     * alone decides then. A stamp that does not read as two whole numbers with one colon
     * between them, a boot count of -1 or more and a time of 0 or more, gives false, whether it
     * is [stamp] or the stamp of this moment: nothing that waits for a later boot happens on a
     * stamp that cannot be read.
     */
    fun isLaterBoot(stamp: String): Boolean {
        val then = parse(stamp) ?: return false
        val current = parse(now()) ?: return false
        val bootCountsKnown = then.bootCount != UNKNOWN_BOOT_COUNT && current.bootCount != UNKNOWN_BOOT_COUNT
        return (bootCountsKnown && current.bootCount > then.bootCount) || current.elapsedMs < then.elapsedMs
    }

    /** A boot stamp read back: the boot count, -1 when unknown, and the milliseconds since that boot began. */
    private class Parsed(val bootCount: Int, val elapsedMs: Long)

    /** [stamp] read back, or null when it does not read as a boot stamp (see [isLaterBoot]). */
    private fun parse(stamp: String): Parsed? {
        val parts = stamp.split(':')
        if (parts.size != 2) return null
        val bootCount = parts[0].toIntOrNull() ?: return null
        val elapsedMs = parts[1].toLongOrNull() ?: return null
        if (bootCount < UNKNOWN_BOOT_COUNT || elapsedMs < 0) return null
        return Parsed(bootCount, elapsedMs)
    }
}
