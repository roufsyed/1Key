package com.roufsyed.onekey.feature.vault.presentation.movepasskey

import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.OtpParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The message on the entry a passkey left, and when it offers Delete (plan section 7.6, D7). */
class PasskeyMovedMessageTest {

    @Test fun an_entry_left_with_only_its_name_and_sign_in_details_offers_delete() {
        val husk = entry(notes = " \n", fields = listOf(CustomField("PIN", "", isSensitive = true)))
        assertEquals(
            PasskeyMovedMessage("Passkey moved to \"GitHub\". Nothing else is left in this entry.", offersDelete = true),
            message(husk),
        )
    }

    @Test fun anything_else_left_in_the_entry_means_no_delete() {
        val holding = listOf(
            "a password" to entry(password = "pw"),
            "a password of spaces" to entry(password = "  "),
            "2FA" to entry(otp = OtpParams.defaultTotp("JBSWY3DPEHPK3PXP")),
            "notes" to entry(notes = "recovery codes"),
            "a custom field" to entry(fields = listOf(CustomField("PIN", "1234", isSensitive = true))),
        )
        holding.forEach { (what, source) ->
            assertEquals(what, PasskeyMovedMessage("Passkey moved to \"GitHub\"", offersDelete = false), message(source))
        }
        assertFalse("another passkey", message(entry(), passkeysLeft = 1).offersDelete)
        assertFalse("an old password in its history", message(entry(), oldPasswords = true).offersDelete)
    }

    @Test fun anything_that_could_not_be_read_offers_nothing() {
        assertFalse(message(null).offersDelete)
        assertFalse("the passkey count", message(entry(), passkeysLeft = null).offersDelete)
        assertFalse("the history", message(entry(), oldPasswords = null).offersDelete)
        assertFalse("in the recycle bin", message(entry(deletedAt = 5L)).offersDelete)
    }

    @Test fun a_target_that_can_no_longer_be_read_is_not_named() {
        assertEquals("Passkey moved.", message(entry(password = "pw"), title = null).text)
        assertEquals("Passkey moved. Nothing else is left in this entry.", message(entry(), title = " ").text)
    }

    private fun message(
        source: Credential?,
        passkeysLeft: Int? = 0,
        oldPasswords: Boolean? = false,
        title: String? = "GitHub",
    ) = passkeyMovedMessage(source, passkeysLeft, oldPasswords, title)

    private fun entry(
        password: String = "",
        notes: String = "",
        otp: OtpParams? = null,
        fields: List<CustomField> = emptyList(),
        deletedAt: Long? = null,
    ) = Credential(
        id = "s",
        title = "github.com",
        username = "octocat",
        password = password,
        url = "https://github.com",
        notes = notes,
        otpParams = otp,
        tags = emptyList(),
        customFields = fields,
        createdAt = 10L,
        updatedAt = 20L,
        deletedAt = deletedAt,
    )
}
