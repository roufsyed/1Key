package com.roufsyed.onekey.feature.vault.presentation.screen

import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The delete dialog promises the restore window the user's setting really gives. */
class BulkDeleteMessageTest {

    @Test
    fun one_item_gets_the_window_from_the_setting() {
        val expected = mapOf(
            RecycleBinRetention.ONE_WEEK to "It moves to the recycle bin. You can restore it within 1 week.",
            RecycleBinRetention.DAYS_30 to "It moves to the recycle bin. You can restore it within 30 days.",
            RecycleBinRetention.SIX_MONTHS to "It moves to the recycle bin. You can restore it within 6 months.",
            RecycleBinRetention.ONE_YEAR to "It moves to the recycle bin. You can restore it within 1 year.",
            RecycleBinRetention.NEVER to "It moves to the recycle bin. You can restore it until you empty the bin.",
        )
        assertEquals(RecycleBinRetention.entries.toSet(), expected.keys)
        expected.forEach { (retention, text) -> assertEquals(text, bulkDeleteMessage(1, binEnabled = true, retention)) }
    }

    @Test
    fun several_items_get_the_same_window() {
        assertEquals(
            "They move to the recycle bin. You can restore them within 6 months.",
            bulkDeleteMessage(3, binEnabled = true, RecycleBinRetention.SIX_MONTHS),
        )
        assertEquals(
            "They move to the recycle bin. You can restore them until you empty the bin.",
            bulkDeleteMessage(3, binEnabled = true, RecycleBinRetention.NEVER),
        )
    }

    @Test
    fun only_the_30_day_setting_promises_30_days() {
        RecycleBinRetention.entries.filter { it != RecycleBinRetention.DAYS_30 }.forEach { retention ->
            assertFalse(retention.name, bulkDeleteMessage(1, binEnabled = true, retention).contains("30 days"))
        }
    }

    @Test
    fun with_the_bin_off_it_says_the_delete_is_permanent() {
        RecycleBinRetention.entries.forEach { retention ->
            assertEquals(
                "This is permanent - there's no recycle bin to restore from.",
                bulkDeleteMessage(1, binEnabled = false, retention),
            )
            assertEquals(
                "This is permanent for all 2 items - there's no recycle bin to restore from.",
                bulkDeleteMessage(2, binEnabled = false, retention),
            )
        }
    }
}
