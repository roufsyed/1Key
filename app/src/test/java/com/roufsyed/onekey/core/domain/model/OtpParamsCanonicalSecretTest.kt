package com.roufsyed.onekey.core.domain.model

import com.roufsyed.onekey.core.domain.model.OtpParams.Companion.canonicalSecret
import org.junit.Assert.assertEquals
import org.junit.Test

class OtpParamsCanonicalSecretTest {

    @Test
    fun a_clean_key_is_unchanged() {
        assertEquals("JBSWY3DPEHPK3PXP", canonicalSecret("JBSWY3DPEHPK3PXP"))
    }

    @Test
    fun lower_case_becomes_upper_case() {
        assertEquals("JBSWY3DPEHPK3PXP", canonicalSecret("jbswy3dpehpk3pxp"))
    }

    @Test
    fun spaces_tabs_and_dashes_are_removed() {
        assertEquals("JBSWY3DPEHPK3PXP", canonicalSecret(" jbsw y3dp-ehpk\t3pxp "))
    }

    @Test
    fun padding_is_removed() {
        assertEquals("JBSWY3DP", canonicalSecret("JBSWY3DP===="))
    }

    @Test
    fun characters_outside_the_alphabet_are_removed() {
        // 0, 1, 8 and 9 are not base32 digits.
        assertEquals("AB", canonicalSecret("A0189B!"))
    }

    @Test
    fun a_key_with_nothing_usable_is_empty() {
        assertEquals("", canonicalSecret("===="))
        assertEquals("", canonicalSecret("0189 -"))
    }

    @Test
    fun one_key_written_two_ways_is_the_same_key() {
        assertEquals(canonicalSecret("JBSW Y3DP"), canonicalSecret("jbsw-y3dp=="))
    }
}
