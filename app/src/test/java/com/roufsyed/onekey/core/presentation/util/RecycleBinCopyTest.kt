package com.roufsyed.onekey.core.presentation.util

import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import org.junit.Assert.assertEquals
import org.junit.Test

/** No screen may promise a restore window that the retention setting does not give. */
class RecycleBinCopyTest {

    @Test fun each_retention_promises_its_own_window() {
        assertEquals("You can restore it within 1 week.", recycleBinRestoreWindow(RecycleBinRetention.ONE_WEEK))
        assertEquals("You can restore it within 30 days.", recycleBinRestoreWindow(RecycleBinRetention.DAYS_30))
        assertEquals("You can restore it within 6 months.", recycleBinRestoreWindow(RecycleBinRetention.SIX_MONTHS))
        assertEquals("You can restore it within 1 year.", recycleBinRestoreWindow(RecycleBinRetention.ONE_YEAR))
        assertEquals("You can restore it until you empty the bin.", recycleBinRestoreWindow(RecycleBinRetention.NEVER))
    }

    @Test fun several_items_are_them() {
        assertEquals("You can restore them within 6 months.", recycleBinRestoreWindow(RecycleBinRetention.SIX_MONTHS, count = 3))
        assertEquals("You can restore them until you empty the bin.", recycleBinRestoreWindow(RecycleBinRetention.NEVER, count = 2))
    }

    @Test fun every_retention_value_has_a_sentence() {
        // A new retention value must get a deliberate sentence, never a fall-through to a wrong one.
        assertEquals(5, RecycleBinRetention.entries.size)
        RecycleBinRetention.entries.forEach { retention ->
            val text = recycleBinRestoreWindow(retention)
            if (retention == RecycleBinRetention.NEVER) assertEquals("You can restore it until you empty the bin.", text)
            else assertEquals("You can restore it within ${retention.label.lowercase()}.", text)
        }
    }
}
