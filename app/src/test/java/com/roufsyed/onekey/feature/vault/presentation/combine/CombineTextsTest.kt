package com.roufsyed.onekey.feature.vault.presentation.combine

import com.roufsyed.onekey.core.domain.combine.CombineAddition
import com.roufsyed.onekey.core.domain.combine.CombineBlocker
import com.roufsyed.onekey.core.domain.combine.CombineChoices
import com.roufsyed.onekey.core.domain.combine.PasskeyWarning
import com.roufsyed.onekey.core.domain.combine.Side
import com.roufsyed.onekey.core.domain.combine.TwoFaLoss
import com.roufsyed.onekey.core.domain.combine.WebsiteChoice
import com.roufsyed.onekey.core.domain.combine.planCombine
import com.roufsyed.onekey.core.domain.combine.resolve
import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The review's wording (plan sections 5 and 9.3). */
class CombineTextsTest {

    @Test fun the_other_entry_fate_follows_the_recycle_bin_setting() {
        assertEquals(
            listOf("Moves to the recycle bin after combining and is removed for good after 30 days."),
            CombineTexts.fate(recycleBinEnabled = true, retention = RecycleBinRetention.DAYS_30, absorbedHasPasskeys = false),
        )
        assertEquals(
            "Moves to the recycle bin after combining and is removed for good after 1 week.",
            CombineTexts.fate(true, RecycleBinRetention.ONE_WEEK, false).single(),
        )
        assertEquals(
            "Moves to the recycle bin after combining and stays there until you empty the bin.",
            CombineTexts.fate(true, RecycleBinRetention.NEVER, false).single(),
        )
        assertEquals(
            listOf("Deleted permanently after combining - there's no recycle bin to restore it from."),
            CombineTexts.fate(recycleBinEnabled = false, retention = RecycleBinRetention.DAYS_30, absorbedHasPasskeys = true),
        )
    }

    @Test fun a_binned_entry_with_passkeys_warns_that_a_restore_comes_back_without_them() {
        // A restore meets the "Already in your vault" dialog when an active entry has the
        // same title and username; only Keep both gives the separate copy.
        assertEquals(
            "Restoring it later brings back a separate copy without its passkeys. " +
                "If 1Key says it's already in your vault, choose Keep both.",
            CombineTexts.fate(true, RecycleBinRetention.SIX_MONTHS, absorbedHasPasskeys = true).last(),
        )
    }

    @Test fun combine_says_why_it_is_disabled() {
        // The passwords differ: one question.
        val plan = planCombine(source(entry("s", password = "pw-1"), entry("a", password = "pw-2")), recycleBinEnabled = true)
        assertEquals("Choose a value for 1 field to continue.", CombineTexts.disabledReason(plan, resolve(plan, CombineChoices())))
        assertNull(CombineTexts.disabledReason(plan, resolve(plan, CombineChoices().withSignIn(plan, Side.SURVIVOR))))

        // The passwords and the 2FA keys differ: two questions.
        val two = planCombine(
            source(
                entry("s", password = "pw-1", otp = OtpParams(OtpType.TOTP, "JBSWY3DPEHPK3PXP")),
                entry("a", password = "pw-2", otp = OtpParams(OtpType.TOTP, "KRSXG5CTMVRXEZLU")),
            ),
            recycleBinEnabled = true,
        )
        assertEquals("Choose a value for 2 fields to continue.", CombineTexts.disabledReason(two, resolve(two, CombineChoices())))

        val untitled = planCombine(source(entry("s", title = ""), entry("a", title = " ")), recycleBinEnabled = true)
        assertEquals("Fix the problem above to continue.", CombineTexts.disabledReason(untitled, resolve(untitled, CombineChoices())))
    }

    @Test fun an_unticked_confirmation_names_the_site() {
        // Keeping the other entry's password, saved for gitlab.com, on this entry's github.com.
        val plan = planCombine(
            source(
                entry("s", password = "pw-1", url = "https://github.com"),
                entry("a", password = "pw-2", url = "https://gitlab.com"),
            ),
            recycleBinEnabled = true,
        )
        val choices = CombineChoices().withSignIn(plan, Side.ABSORBED).withWebsite(WebsiteChoice.SURVIVOR)
        assertEquals("Tick \"Use this password on github.com\" to continue.", CombineTexts.disabledReason(plan, resolve(plan, choices)))
        assertNull(CombineTexts.disabledReason(plan, resolve(plan, choices.withSiteConfirmed(true))))
    }

    @Test fun the_history_trim_line_counts_the_rows() {
        assertNull(CombineTexts.droppedHistory(0))
        assertEquals("History keeps the 20 newest changes; 1 older one will be removed.", CombineTexts.droppedHistory(1))
        assertEquals("History keeps the 20 newest changes; 3 older ones will be removed.", CombineTexts.droppedHistory(3))
    }

    @Test fun passkey_warnings_name_the_account_and_count() {
        assertEquals(
            "This entry will hold two passkeys for ann on github.com. You can delete the one you don't use afterwards.",
            CombineTexts.passkeyWarning(PasskeyWarning.TwoForOneAccount("github.com", "ann", 2)),
        )
        assertEquals(
            "This entry will hold 3 passkeys for github.com. You can delete the ones you don't use afterwards.",
            CombineTexts.passkeyWarning(PasskeyWarning.TwoForOneAccount("github.com", "", 3)),
        )
        assertEquals(
            "This entry will hold more than one copy of the same passkey for ann on github.com. You can delete the extra copies afterwards.",
            CombineTexts.passkeyWarning(PasskeyWarning.IdenticalCopies("github.com", "ann")),
        )
    }

    @Test fun additions_show_sites_as_autofill_reads_them() {
        assertEquals(
            "Website from the other entry: github.com",
            CombineTexts.addition(CombineAddition.WebsiteFromOther("https://github.com/login", "github.com", false), "GitHub").text,
        )
        assertEquals(
            "Website from the other entry: com.example.app (Android app)",
            CombineTexts.addition(CombineAddition.WebsiteFromOther("androidapp://com.example.app", "com.example.app", true), "x").text,
        )
        assertEquals(
            "Website from the other entry. Autofill can't use this address, so this entry won't be offered anywhere.",
            CombineTexts.addition(CombineAddition.WebsiteFromOther("not a url", null, false), "x").text,
        )
        val twoFa = CombineTexts.addition(CombineAddition.TwoFaFromOther(malformed = true), "GitHub")
        assertEquals("2FA code from the other entry, listed as \"GitHub\"", twoFa.text)
        assertEquals("The 2FA setup key from the other entry doesn't look valid. Its codes may not work.", twoFa.warning)
        assertEquals(
            "Custom fields: PIN, Unnamed field",
            CombineTexts.addition(CombineAddition.CustomFieldsFromOther(listOf("PIN", "")), "x").text,
        )
    }

    @Test fun a_type_that_cannot_be_combined_lists_the_ones_that_can() {
        assertEquals(
            "The other entry's type is Secure Note. Only Login, Password, Database, Email Account and Server entries can be combined. " +
                "Choose another entry.",
            CombineTexts.blocker(CombineBlocker.TypeNotCombinable(Side.ABSORBED, CredentialType.SECURE_NOTE)),
        )
    }

    @Test fun the_2fa_loss_names_the_other_entry_when_it_stays_in_the_bin() {
        assertEquals(
            "The 2FA from \"GitHub (old)\" stays with it in the recycle bin until the bin clears it.",
            CombineTexts.twoFaLoss(TwoFaLoss.ABSORBED_IN_BIN, "GitHub (old)"),
        )
    }

    private fun source(s: Credential, a: Credential) = CombineSource(
        survivor = s,
        absorbed = a,
        survivorPasskeys = emptyList(),
        absorbedPasskeys = emptyList(),
        survivorHistoryCount = 0,
        absorbedHistoryCount = 0,
        survivorHistoryPasswords = emptySet(),
        absorbedHistoryPasswords = emptySet(),
        revision = object : EntryRevision {},
    )

    private fun entry(id: String, title: String = "GitHub", password: String = "", url: String = "", otp: OtpParams? = null) =
        Credential(
            id = id,
            title = title,
            username = "ann@example.com",
            password = password,
            url = url,
            notes = "",
            otpParams = otp,
            tags = emptyList(),
            customFields = emptyList(),
            createdAt = 10L,
            updatedAt = 20L,
        )
}
