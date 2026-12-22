package com.roufsyed.onekey.feature.settings.presentation.viewmodel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rule by which Settings > Secret Key counts the Emergency Kit saved last on this device as
 * holding the Secret Key in use ([isEmergencyKitUpToDate]), from the time the Secret Key took
 * effect, the time the kit was saved and the generation of the Secret Key in use: 1 after a set-up
 * or an Enable, one more after each Rotate. SettingsSecretKeyKitCardTest shows what the screen makes
 * of it after a sign-up, a restore and a rotate.
 */
class EmergencyKitUpToDateTest {

    @Test fun a_kit_saved_at_or_after_the_time_the_Secret_Key_took_effect_is_up_to_date() {
        for (version in listOf(1, 2)) {
            assertTrue("Generation $version, saved in the same millisecond", upToDate(1_000L, 1_000L, version))
            assertTrue("Generation $version, saved later", upToDate(1_000L, 1_001L, version))
        }
    }

    @Test fun a_kit_saved_before_the_Secret_Key_took_effect_is_not() {
        for (version in listOf(1, 2)) {
            assertFalse("Generation $version", upToDate(1_000L, 999L, version))
        }
    }

    @Test fun no_kit_saved_is_never_up_to_date() {
        for (version in listOf(1, 2)) {
            assertFalse("Generation $version, with a time for the Secret Key", upToDate(1_000L, null, version))
            assertFalse("Generation $version, without one", upToDate(null, null, version))
        }
    }

    @Test fun without_a_time_a_kit_counts_for_the_Secret_Key_of_a_set_up_or_an_Enable() {
        assertTrue(upToDate(generationDateMs = null, lastKitDownloadAtMs = 1L, secretKeyVersion = 1))
    }

    @Test fun without_a_time_no_kit_counts_once_a_Rotate_replaced_that_Secret_Key() {
        for (version in listOf(2, 3)) {
            assertFalse("Generation $version", upToDate(null, 1L, version))
        }
    }

    @Test fun without_a_time_no_kit_counts_without_a_Secret_Key() {
        assertFalse(upToDate(generationDateMs = null, lastKitDownloadAtMs = 1L, secretKeyVersion = 0))
    }

    private fun upToDate(generationDateMs: Long?, lastKitDownloadAtMs: Long?, secretKeyVersion: Int): Boolean =
        isEmergencyKitUpToDate(generationDateMs, lastKitDownloadAtMs, secretKeyVersion)
}
