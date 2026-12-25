package com.roufsyed.onekey.core.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Lists of summaries feed state flows, which drop a value equal to the current
 * one. Equality must therefore change whenever a column that can change after
 * creation changes, or the screen keeps showing the old value.
 */
class PasskeySummaryTest {

    private fun summary(
        credentialId: String = "c1",
        lastUsedAt: Long? = null,
        backedUpAt: Long? = null,
        rpName: String = "GitHub",
        userName: String = "octocat",
        userDisplayName: String = "",
    ) = PasskeySummary(
        id = "p1",
        credentialId = credentialId,
        rpId = "github.com",
        rpName = rpName,
        userName = userName,
        userDisplayName = userDisplayName,
        webauthnCredentialId = byteArrayOf(1, 2, 3),
        origin = PasskeyOrigin.Browser("https://github.com"),
        createdAt = 0L,
        lastUsedAt = lastUsedAt,
        backedUpAt = backedUpAt,
    )

    @Test fun the_same_stored_row_is_equal_with_the_same_hash() {
        assertEquals(summary(), summary())
        assertEquals(summary().hashCode(), summary().hashCode())
    }

    @Test fun a_passkey_moved_to_another_entry_is_a_new_value() {
        assertNotEquals(summary(credentialId = "c1"), summary(credentialId = "c2"))
        assertNotEquals(listOf(summary(credentialId = "c1")), listOf(summary(credentialId = "c2")))
    }

    @Test fun use_and_backup_times_still_make_a_new_value() {
        assertNotEquals(summary(lastUsedAt = null), summary(lastUsedAt = 5L))
        assertNotEquals(summary(backedUpAt = null), summary(backedUpAt = 5L))
    }

    @Test fun an_edited_name_is_a_new_value() {
        assertNotEquals("site name", summary(), summary(rpName = "Work GitHub"))
        assertNotEquals("username", summary(), summary(userName = "octo"))
        assertNotEquals("account name", summary(), summary(userDisplayName = "Octo Cat"))
        assertNotEquals(listOf(summary()), listOf(summary(rpName = "Work GitHub")))
    }
}
