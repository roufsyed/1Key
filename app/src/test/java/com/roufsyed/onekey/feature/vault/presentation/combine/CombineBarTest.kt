package com.roufsyed.onekey.feature.vault.presentation.combine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When Preview and Combine sit side by side on the bar: each label, "Combining..." with its spinner
 * too, must fit on one line in its button's half less what the button keeps around it. In pixels.
 */
class CombineBarTest {

    @Test fun side_by_side_when_every_label_fits_its_half_to_the_pixel() {
        // 300 less the 8 between the two leaves 146 for each, and 98 inside the 48 around a label.
        assertEquals(146, startHalf(width = 300, gap = 8))
        assertTrue(fitsSideBySide(width = 300, gap = 8, inset = 48, preview = 98, combine = 98, combining = 98))
    }

    @Test fun preview_a_pixel_too_wide_goes_above_combine() {
        assertFalse(fitsSideBySide(width = 300, gap = 8, inset = 48, preview = 99, combine = 98, combining = 98))
    }

    @Test fun combine_a_pixel_too_wide_goes_under_preview() {
        assertFalse(fitsSideBySide(width = 300, gap = 8, inset = 48, preview = 98, combine = 99, combining = 98))
    }

    @Test fun combine_that_fits_while_combining_with_its_spinner_does_not_goes_under_preview() {
        assertFalse(fitsSideBySide(width = 300, gap = 8, inset = 48, preview = 60, combine = 60, combining = 99))
    }

    @Test fun a_pixel_narrower_bar_puts_preview_above_combine() {
        // 299 less 8 leaves 291: Preview 145 with 97 inside, Combine 146 with 98 inside.
        assertEquals(145, startHalf(width = 299, gap = 8))
        assertFalse(fitsSideBySide(width = 299, gap = 8, inset = 48, preview = 98, combine = 98, combining = 98))
        assertTrue(fitsSideBySide(width = 299, gap = 8, inset = 48, preview = 97, combine = 98, combining = 98))
    }

    @Test fun on_an_odd_width_preview_has_the_narrower_half() {
        // 301 less 8 leaves 293: Preview 146 with 98 inside, Combine 147 with 99 inside.
        assertEquals(146, startHalf(width = 301, gap = 8))
        assertTrue(fitsSideBySide(width = 301, gap = 8, inset = 48, preview = 98, combine = 99, combining = 99))
        assertFalse(fitsSideBySide(width = 301, gap = 8, inset = 48, preview = 99, combine = 99, combining = 99))
        assertFalse(fitsSideBySide(width = 301, gap = 8, inset = 48, preview = 98, combine = 100, combining = 99))
        assertFalse(fitsSideBySide(width = 301, gap = 8, inset = 48, preview = 98, combine = 99, combining = 100))
    }

    @Test fun a_bar_narrower_than_the_gap_has_no_halves() {
        assertEquals(0, startHalf(width = 6, gap = 8))
        assertFalse(fitsSideBySide(width = 6, gap = 8, inset = 0, preview = 0, combine = 0, combining = 0))
    }
}
