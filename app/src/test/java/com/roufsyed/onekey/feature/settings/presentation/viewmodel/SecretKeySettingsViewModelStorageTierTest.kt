package com.roufsyed.onekey.feature.settings.presentation.viewmodel

import com.roufsyed.onekey.core.security.HardwareKeyIsolationStatus
import com.roufsyed.onekey.core.security.HardwareKeyIsolationTier
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * How Settings > Secret Key labels where its Keystore alias is kept before API 31
 * ([secretKeyStorageTierBelowApi31], which SecretKeySettingsViewModel.resolveStorageTier uses
 * there). The alias' KeyInfo then says only whether the alias is inside secure hardware, so the
 * tier of the hardware isolation probe stands in, for the same-process StrongBox hint that the
 * probe has. While the vault is master-password-only, the probe's tier is that of the auth store
 * key, so the alias' own isInsideSecureHardware decides: TEE or SOFTWARE.
 *
 * resolveStorageTier itself reads the alias from the AndroidKeyStore, which Robolectric does not
 * have, and takes this path only below API 31, where Robolectric has no offline runtime here.
 */
class SecretKeySettingsViewModelStorageTierTest {

    @Test fun while_the_vault_is_master_password_only_the_alias_own_isInsideSecureHardware_decides() {
        for (probeTier in HardwareKeyIsolationTier.entries) {
            val probe = HardwareKeyIsolationStatus(probeTier, "Auth store key; API 29", passwordOnly = true)
            assertEquals(
                "probe $probeTier, alias in secure hardware",
                SecretKeyStorageTier.TEE,
                secretKeyStorageTierBelowApi31(probe, insideSecureHardware = true),
            )
            assertEquals(
                "probe $probeTier, alias not in secure hardware",
                SecretKeyStorageTier.SOFTWARE,
                secretKeyStorageTierBelowApi31(probe, insideSecureHardware = false),
            )
        }
    }

    @Test fun otherwise_the_probe_tier_stands_in_as_before() {
        val expected = mapOf(
            HardwareKeyIsolationTier.STRONGBOX to SecretKeyStorageTier.STRONGBOX,
            HardwareKeyIsolationTier.TEE to SecretKeyStorageTier.TEE,
            HardwareKeyIsolationTier.SOFTWARE to SecretKeyStorageTier.SOFTWARE,
        )
        for ((probeTier, tier) in expected) {
            val probe = HardwareKeyIsolationStatus(probeTier, "API 29")
            for (insideSecureHardware in listOf(true, false)) {
                assertEquals(
                    "probe $probeTier, alias in secure hardware: $insideSecureHardware",
                    tier,
                    secretKeyStorageTierBelowApi31(probe, insideSecureHardware),
                )
            }
        }
    }

    @Test fun without_a_probe_result_the_alias_own_isInsideSecureHardware_decides_as_before() {
        assertEquals(SecretKeyStorageTier.TEE, secretKeyStorageTierBelowApi31(null, insideSecureHardware = true))
        assertEquals(SecretKeyStorageTier.SOFTWARE, secretKeyStorageTierBelowApi31(null, insideSecureHardware = false))
    }
}
