package com.roufsyed.onekey.core.presentation.util

import com.roufsyed.onekey.core.domain.model.RecycleBinRetention

/**
 * The restore promise shown when something moves to the recycle bin, worded
 * from the user's retention setting so that no screen promises a window the
 * setting does not give. Items are purged on the first unlock after their
 * window ends, so "within" is always kept. [count] picks "it" or "them".
 */
fun recycleBinRestoreWindow(retention: RecycleBinRetention, count: Int = 1): String {
    val pronoun = if (count == 1) "it" else "them"
    return when (retention) {
        RecycleBinRetention.NEVER -> "You can restore $pronoun until you empty the bin."
        else -> "You can restore $pronoun within ${retention.label.lowercase()}."
    }
}
