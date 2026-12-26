package com.roufsyed.onekey.feature.vault.presentation.combine

import com.roufsyed.onekey.core.domain.combine.CombineAddition
import com.roufsyed.onekey.core.domain.combine.CombineBlocker
import com.roufsyed.onekey.core.domain.combine.CombineChoices
import com.roufsyed.onekey.core.domain.combine.KeepOtherQuestion
import com.roufsyed.onekey.core.domain.combine.KeptField
import com.roufsyed.onekey.core.domain.combine.PasskeyWarning
import com.roufsyed.onekey.core.domain.combine.PreviewCodeKind
import com.roufsyed.onekey.core.domain.combine.PreviewHistoryRow
import com.roufsyed.onekey.core.domain.combine.PreviewNotes
import com.roufsyed.onekey.core.domain.combine.PreviewPasskey
import com.roufsyed.onekey.core.domain.combine.PreviewSite
import com.roufsyed.onekey.core.domain.combine.PreviewSource
import com.roufsyed.onekey.core.domain.combine.Side
import com.roufsyed.onekey.core.domain.combine.TwoFaLoss
import com.roufsyed.onekey.core.domain.combine.WebsiteChoice
import com.roufsyed.onekey.core.domain.combine.planCombine
import com.roufsyed.onekey.core.domain.combine.resolve
import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    // ---- Keeping the other value as a custom field ----

    @Test fun the_keep_other_row_and_its_no_room_reason() {
        assertEquals("Also keep the other one as a custom field", CombineTexts.KEEP_OTHER)
        assertEquals("No room: an entry can hold 20 custom fields.", CombineTexts.KEEP_OTHER_NO_ROOM)
    }

    @Test fun a_label_box_names_its_value_only_when_a_tick_keeps_two() {
        KeptField.entries.forEach { assertEquals(it.name, "Label", CombineTexts.keptLabelBox(it, boxes = 1)) }
        assertEquals("Label for the other username", CombineTexts.keptLabelBox(KeptField.USERNAME, boxes = 2))
        assertEquals("Label for the other password", CombineTexts.keptLabelBox(KeptField.PASSWORD, boxes = 2))
    }

    @Test fun a_label_error_says_what_to_change() {
        KeptField.entries.forEach {
            assertEquals(it.name, "Enter a label.", CombineTexts.keptLabelError(it, ""))
            assertEquals(it.name, "Enter a label.", CombineTexts.keptLabelError(it, " \n "))
        }
        assertEquals("Choose a label other than Title.", CombineTexts.keptLabelError(KeptField.TITLE, "Title"))
        assertEquals("Choose a label other than Username.", CombineTexts.keptLabelError(KeptField.USERNAME, " username "))
        assertEquals("Choose a label other than Password.", CombineTexts.keptLabelError(KeptField.PASSWORD, "PASSWORD"))
        assertEquals("Choose a label other than Website or URL.", CombineTexts.keptLabelError(KeptField.WEBSITE, "Website"))
        assertEquals("Choose a label other than Website or URL.", CombineTexts.keptLabelError(KeptField.WEBSITE, "url"))
        assertNull(CombineTexts.keptLabelError(KeptField.TITLE, "Old title"))
        assertNull("another field's own name is accepted", CombineTexts.keptLabelError(KeptField.PASSWORD, "Username"))
    }

    @Test fun boxes_left_unticked_change_no_reason() {
        // The titles and the passwords differ: each question offers a box once answered, and none is ticked.
        val plan = planCombine(
            source(entry("s", password = "pw-1"), entry("a", title = "GitHub (work)", password = "pw-2")),
            recycleBinEnabled = true,
        )
        val open = resolve(plan, CombineChoices())
        assertEquals(setOf(KeepOtherQuestion.TITLE), open.keepOther.keys)
        assertEquals("Choose a value for 1 field to continue.", CombineTexts.disabledReason(plan, open))
        val answered = resolve(plan, CombineChoices().withSignIn(plan, Side.SURVIVOR))
        assertEquals(setOf(KeepOtherQuestion.TITLE, KeepOtherQuestion.SIGN_IN), answered.keepOther.keys)
        assertNull(CombineTexts.disabledReason(plan, answered))

        // No room for a box: still no reason while it stays unticked.
        val full = planCombine(
            source(entry("s", fields = fields("s", 10)), entry("a", title = "GitHub (work)", fields = fields("a", 10))),
            recycleBinEnabled = true,
        )
        val fullOpen = resolve(full, CombineChoices())
        assertFalse(fullOpen.keepOther.getValue(KeepOtherQuestion.TITLE).fits)
        assertNull(CombineTexts.disabledReason(full, fullOpen))
    }

    @Test fun a_label_to_set_is_the_reason_once_nothing_else_is() {
        val plan = planCombine(
            source(entry("s", password = "pw-1"), entry("a", title = "GitHub (work)", password = "pw-2")),
            recycleBinEnabled = true,
        )
        val title = CombineChoices().withKeepOther(KeepOtherQuestion.TITLE, true)
        assertEquals(
            "an open question comes first",
            "Choose a value for 1 field to continue.",
            CombineTexts.disabledReason(plan, resolve(plan, title)),
        )
        val answered = title.withSignIn(plan, Side.SURVIVOR)
        assertEquals(
            "Choose a new label for the custom field you keep to continue.",
            CombineTexts.disabledReason(plan, resolve(plan, answered)),
        )
        val both = answered.withKeepOther(KeepOtherQuestion.SIGN_IN, true)
        assertEquals(
            "Choose new labels for the custom fields you keep to continue.",
            CombineTexts.disabledReason(plan, resolve(plan, both)),
        )
        assertEquals(
            "Choose a new label for the custom field you keep to continue.",
            CombineTexts.disabledReason(plan, resolve(plan, both, mapOf(KeptField.PASSWORD to "Old password"))),
        )
        val labels = mapOf(KeptField.TITLE to "Old title", KeptField.PASSWORD to "Old password")
        assertNull(CombineTexts.disabledReason(plan, resolve(plan, both, labels)))
    }

    @Test fun an_unticked_confirmation_comes_before_a_label_to_set() {
        val plan = planCombine(
            source(
                entry("s", password = "pw-1", url = "https://github.com"),
                entry("a", password = "pw-2", url = "https://gitlab.com"),
            ),
            recycleBinEnabled = true,
        )
        val choices = CombineChoices().withSignIn(plan, Side.ABSORBED).withWebsite(WebsiteChoice.SURVIVOR)
            .withKeepOther(KeepOtherQuestion.WEBSITE, true)
        assertEquals("Tick \"Use this password on github.com\" to continue.", CombineTexts.disabledReason(plan, resolve(plan, choices)))
        assertEquals(
            "Choose a new label for the custom field you keep to continue.",
            CombineTexts.disabledReason(plan, resolve(plan, choices.withSiteConfirmed(true))),
        )
    }

    @Test fun kept_fields_without_room_come_before_a_label_to_set() {
        // 19 fields leave room for one: the other title fits alone, not with the other password.
        val plan = planCombine(
            source(entry("s", password = "pw-1", fields = fields("s", 10)), entry("a", title = "GitHub (work)", password = "pw-2", fields = fields("a", 9))),
            recycleBinEnabled = true,
        )
        val both = CombineChoices().withSignIn(plan, Side.SURVIVOR)
            .withKeepOther(KeepOtherQuestion.TITLE, true)
            .withKeepOther(KeepOtherQuestion.SIGN_IN, true)
        val tooMany = "Too many custom fields: an entry can hold 20. Untick a box above to continue."
        assertEquals(tooMany, CombineTexts.disabledReason(plan, resolve(plan, both)))
        val labels = mapOf(KeptField.TITLE to "Old title", KeptField.PASSWORD to "Old password")
        assertEquals(tooMany, CombineTexts.disabledReason(plan, resolve(plan, both, labels)))
        // 21 fields: the plan itself is blocked, and a ticked title can't fit either.
        val overfull = planCombine(
            source(entry("s", fields = fields("s", 11)), entry("a", title = "GitHub (work)", fields = fields("a", 10))),
            recycleBinEnabled = true,
        )
        val overfullTicked = resolve(overfull, CombineChoices().withKeepOther(KeepOtherQuestion.TITLE, true))
        assertTrue(overfullTicked.keptFieldsDontFit)
        assertEquals("a blocker comes first", "Fix the problem above to continue.", CombineTexts.disabledReason(overfull, overfullTicked))
        assertEquals(
            "Choose a new label for the custom field you keep to continue.",
            CombineTexts.disabledReason(plan, resolve(plan, both.withKeepOther(KeepOtherQuestion.SIGN_IN, false))),
        )
        assertNull(CombineTexts.disabledReason(plan, resolve(plan, both.withKeepOther(KeepOtherQuestion.SIGN_IN, false), labels)))
    }

    // ---- The preview ----

    @Test fun the_preview_tags_each_value_with_its_entry_or_both() {
        assertEquals("This entry", CombineTexts.sourceLabel(PreviewSource.SURVIVOR))
        assertEquals("Other entry", CombineTexts.sourceLabel(PreviewSource.ABSORBED))
        assertEquals("Both", CombineTexts.sourceLabel(PreviewSource.BOTH))
    }

    @Test fun the_preview_describes_the_notes_and_never_shows_them() {
        assertEquals("This entry's notes, then the other entry's notes", CombineTexts.notes(PreviewNotes.JOINED))
        assertEquals("The other entry's notes", CombineTexts.notes(PreviewNotes.OTHER))
        assertEquals("The same notes in both entries", CombineTexts.notes(PreviewNotes.SAME))
        assertEquals("This entry's notes", CombineTexts.notes(PreviewNotes.THIS))
    }

    @Test fun the_preview_words_a_2fa_as_the_review_does() {
        val setups = listOf(
            OtpParams(OtpType.TOTP, "JBSWY3DPEHPK3PXP"),
            OtpParams(OtpType.TOTP, "JBSWY3DPEHPK3PXP", digits = 8, period = 60),
            OtpParams(OtpType.STEAM, "JBSWY3DPEHPK3PXP"),
            OtpParams(OtpType.HOTP, "JBSWY3DPEHPK3PXP", counter = 4),
        )
        assertEquals(
            listOf("6-digit code, every 30 seconds", "8-digit code, every 60 seconds", "Steam code", "Counter-based code"),
            setups.map { CombineTexts.codeKind(it) },
        )
        setups.forEach {
            assertEquals(CombineTexts.codeKind(it), CombineTexts.codeKind(PreviewCodeKind(it.type, it.digits, it.period)))
        }
    }

    @Test fun a_passkey_on_the_preview_is_named_without_a_blank_user_name() {
        assertEquals("github.com (ann)", CombineTexts.passkey(PreviewPasskey("github.com", "ann")))
        assertEquals("github.com", CombineTexts.passkey(PreviewPasskey("github.com", " ")))
    }

    @Test fun a_history_row_shows_its_username_and_site_as_autofill_reads_it() {
        assertEquals(
            "ann - github.com",
            CombineTexts.historyDetail(PreviewHistoryRow("GitHub", "ann", PreviewSite("github.com", app = false))),
        )
        assertEquals(
            "com.example.app (Android app)",
            CombineTexts.historyDetail(PreviewHistoryRow("App", " ", PreviewSite("com.example.app", app = true))),
        )
        assertEquals(
            "ann - Address autofill can't use",
            CombineTexts.historyDetail(PreviewHistoryRow("x", "ann", PreviewSite(host = null, app = false))),
        )
        assertEquals("ann - No website", CombineTexts.historyDetail(PreviewHistoryRow("x", "ann", site = null)))
    }

    private fun fields(prefix: String, count: Int) = (1..count).map { CustomField("$prefix$it", "v", false) }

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

    private fun entry(
        id: String,
        title: String = "GitHub",
        password: String = "",
        url: String = "",
        otp: OtpParams? = null,
        fields: List<CustomField> = emptyList(),
    ) =
        Credential(
            id = id,
            title = title,
            username = "ann@example.com",
            password = password,
            url = url,
            notes = "",
            otpParams = otp,
            tags = emptyList(),
            customFields = fields,
            createdAt = 10L,
            updatedAt = 20L,
        )
}
