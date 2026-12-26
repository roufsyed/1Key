package com.roufsyed.onekey.core.domain.combine

import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialHistoryEntry
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import com.roufsyed.onekey.core.domain.usecase.siteOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier
import java.util.IdentityHashMap

/**
 * The preview of the one entry a combine saves: there is one exactly when
 * Combine has a result, it shows that result's values, tags each with the
 * entry it came from, and holds nothing secret. S is the survivor, A the
 * absorbed entry.
 */
class CombinePreviewTest {

    // ---- When there is a preview ----

    @Test fun no_preview_while_a_question_is_open() {
        val p = plan(
            entry("s", title = "GitHub", username = "ann", password = "pw1", otp = TOTP),
            entry("a", title = "GitHub work", username = "ann", password = "pw2", otp = EIGHT_DIGITS),
        )
        assertNull(preview(p, CombineChoices()))
        assertNull("the 2FA is still open", preview(p, CombineChoices().withSignIn(p, Side.SURVIVOR)))
        assertNull("the sign-in is still open", preview(p, CombineChoices().withTwoFa(Side.SURVIVOR)))
        assertNotNull(preview(p, CombineChoices().withSignIn(p, Side.SURVIVOR).withTwoFa(Side.SURVIVOR)))
    }

    @Test fun no_preview_while_the_website_question_is_open() {
        // This entry's password is new to the other entry's website.
        val p = plan(entry("s", password = "pw1"), entry("a", password = "pw2", url = "https://github.com"))
        val signIn = CombineChoices().withSignIn(p, Side.SURVIVOR)
        assertNull(preview(p, signIn))
        assertNotNull(preview(p, signIn.withWebsite(WebsiteChoice.NONE)))
    }

    @Test fun no_preview_while_the_confirmation_is_unticked() {
        val p = plan(
            entry("s", username = "ann", password = "pw1", url = "https://github.com"),
            entry("a", username = "ann", password = "pw2", url = "https://gitlab.com"),
        )
        // This entry's password on the other entry's website needs a confirmation.
        val choices = CombineChoices().withSignIn(p, Side.SURVIVOR).withWebsite(WebsiteChoice.ABSORBED)
        assertNotNull(resolve(p, choices).siteConsent)
        assertNull(preview(p, choices))
        assertNotNull(preview(p, choices.withSiteConfirmed(true)))
    }

    @Test fun no_preview_while_a_blocker_stands() {
        val p = plan(entry("s", title = " "), entry("a", title = ""))
        assertEquals(listOf(CombineBlocker.NoTitle), p.blockers)
        assertNull(preview(p, CombineChoices()))
    }

    @Test fun no_preview_while_a_label_is_still_to_set() {
        val p = plan(entry("s", title = "GitHub"), entry("a", title = "GitHub work"))
        val ticked = CombineChoices().withKeepOther(KeepOtherQuestion.TITLE, true)
        assertEquals(1, resolve(p, ticked).labelsToSet)
        assertNull(preview(p, ticked))
        assertNotNull(preview(p, ticked, EVERY_LABEL))
    }

    @Test fun no_preview_while_the_kept_fields_do_not_fit() {
        val p = plan(entry("s", title = "GitHub", fields = fields("f", CustomField.MAX_FIELDS)), entry("a", title = "GitHub work"))
        val ticked = CombineChoices().withKeepOther(KeepOtherQuestion.TITLE, true)
        assertTrue(resolve(p, ticked, EVERY_LABEL).keptFieldsDontFit)
        assertNull(preview(p, ticked, EVERY_LABEL))
        assertNotNull(preview(p, CombineChoices(), EVERY_LABEL))
    }

    // ---- The preview is what Combine saves ----

    /**
     * Every answer, tick and label on the planner's cases: a preview exactly
     * when Combine has a result, holding the result's values, each tagged with
     * the entries that hold it, and the history rows Combine adds.
     */
    @Test fun the_preview_shows_what_combine_saves_for_every_answer() {
        val choices = everyChoice()
        val full = CredentialHistoryEntry.MAX_PER_ENTRY
        var previews = 0
        cases.forEachIndexed { index, (s, a) ->
            // Without history, then with a full history in either entry, passkeys and no recycle bin.
            for ((survivorHistory, absorbedHistory) in listOf(0 to 0, full to 0, 0 to full)) {
                val extras = survivorHistory + absorbedHistory > 0
                val p = plan(
                    s,
                    a,
                    recycleBinEnabled = !extras,
                    survivorPasskeys = if (extras) listOf(passkey("p1", "github.com", "ann", 1)) else emptyList(),
                    absorbedPasskeys = if (extras) listOf(passkey("p2", "gitlab.com", "bob", 2)) else emptyList(),
                    survivorHistory = survivorHistory,
                    absorbedHistory = absorbedHistory,
                )
                for (answers in choices) {
                    for (labels in listOf(emptyMap<KeptField, String>(), EVERY_LABEL)) {
                        val label = "case $index, history $survivorHistory and $absorbedHistory, $answers, ${labels.size} labels"
                        val r = resolve(p, answers, labels)
                        val preview = previewCombine(p, answers, r)
                        assertEquals(label, r.result != null, preview != null)
                        if (preview != null) {
                            checkPreview(label, p, r, preview)
                            previews++
                        }
                    }
                }
            }
        }
        assertTrue("only $previews previews", previews > 10_000)
    }

    // ---- Title ----

    @Test fun the_title_is_tagged_with_the_answer() {
        val p = plan(entry("s", title = "GitHub"), entry("a", title = "GitHub work"))
        assertEquals(PreviewValue("GitHub", PreviewSource.SURVIVOR), previewOf(p).title)
        assertEquals(PreviewValue("GitHub work", PreviewSource.ABSORBED), previewOf(p, CombineChoices().withTitle(Side.ABSORBED)).title)
    }

    @Test fun a_title_only_this_entry_has_is_this_entrys() {
        val preview = previewOf(plan(entry("s", title = "GitHub"), entry("a", title = " ")))
        assertEquals(PreviewValue("GitHub", PreviewSource.SURVIVOR), preview.title)
    }

    @Test fun a_title_both_entries_hold_is_tagged_both() {
        // Text compares trimmed, as the planner compares it; the preview shows the text kept.
        val preview = previewOf(plan(entry("s", title = "GitHub "), entry("a", title = "GitHub")))
        assertEquals(PreviewValue("GitHub ", PreviewSource.BOTH), preview.title)
    }

    @Test fun a_title_from_the_other_entry_is_the_other_entrys() {
        val preview = previewOf(plan(entry("s", title = "  "), entry("a", title = "GitHub")))
        assertEquals(PreviewValue("GitHub", PreviewSource.ABSORBED), preview.title)
    }

    // ---- Username and password ----

    @Test fun a_username_question_tags_the_username_with_the_answer() {
        val p = plan(entry("s", username = "ann"), entry("a", username = "bob"))
        assertEquals(SignInDecisionKind.USERNAME, p.signInDecision?.kind)
        val survivor = previewOf(p, CombineChoices().withSignIn(p, Side.SURVIVOR))
        assertEquals(PreviewOptional(PreviewValue("ann", PreviewSource.SURVIVOR)), survivor.username)
        assertNull("neither entry has a password", survivor.password)
        val absorbed = previewOf(p, CombineChoices().withSignIn(p, Side.ABSORBED))
        assertEquals(PreviewOptional(PreviewValue("bob", PreviewSource.ABSORBED)), absorbed.username)
    }

    @Test fun a_password_question_tags_the_password_with_the_answer() {
        // A password compares exactly: with a space at the end it is another password.
        val p = plan(entry("s", username = "ann", password = "pw"), entry("a", username = "ann", password = "pw "))
        assertEquals(SignInDecisionKind.PASSWORD, p.signInDecision?.kind)
        val survivor = previewOf(p, CombineChoices().withSignIn(p, Side.SURVIVOR))
        assertEquals(PreviewPassword(PreviewSource.SURVIVOR), survivor.password)
        assertEquals(PreviewOptional(PreviewValue("ann", PreviewSource.BOTH)), survivor.username)
        assertEquals(PreviewPassword(PreviewSource.ABSORBED), previewOf(p, CombineChoices().withSignIn(p, Side.ABSORBED)).password)
    }

    @Test fun a_pair_question_tags_both_values_with_the_answer() {
        val p = plan(entry("s", username = "ann", password = "pw1"), entry("a", username = "bob", password = "pw2"))
        assertEquals(SignInDecisionKind.PAIR, p.signInDecision?.kind)
        val survivor = previewOf(p, CombineChoices().withSignIn(p, Side.SURVIVOR))
        assertEquals(PreviewOptional(PreviewValue("ann", PreviewSource.SURVIVOR)), survivor.username)
        assertEquals(PreviewPassword(PreviewSource.SURVIVOR), survivor.password)
        val absorbed = previewOf(p, CombineChoices().withSignIn(p, Side.ABSORBED))
        assertEquals(PreviewOptional(PreviewValue("bob", PreviewSource.ABSORBED)), absorbed.username)
        assertEquals(PreviewPassword(PreviewSource.ABSORBED), absorbed.password)
    }

    @Test fun a_pair_without_a_username_shows_no_username() {
        val p = plan(entry("s", password = "pw1"), entry("a", username = "bob", password = "pw2"))
        assertEquals(SignInDecisionKind.PAIR, p.signInDecision?.kind)
        val survivor = previewOf(p, CombineChoices().withSignIn(p, Side.SURVIVOR))
        assertEquals("the other entry has one, so the row stays", PreviewOptional<String>(null), survivor.username)
        assertEquals(PreviewPassword(PreviewSource.SURVIVOR), survivor.password)
    }

    @Test fun a_password_both_pairs_hold_is_tagged_both() {
        val p = plan(entry("s", username = "ann", password = "pw"), entry("a", username = "bob", password = "pw"))
        assertEquals(SignInDecisionKind.PAIR, p.signInDecision?.kind)
        val absorbed = previewOf(p, CombineChoices().withSignIn(p, Side.ABSORBED))
        assertEquals(PreviewOptional(PreviewValue("bob", PreviewSource.ABSORBED)), absorbed.username)
        assertEquals(PreviewPassword(PreviewSource.BOTH), absorbed.password)
    }

    @Test fun a_username_from_the_other_entry_is_the_other_entrys() {
        // The only password was saved without a username, so it takes the other entry's.
        val onePassword = previewOf(plan(entry("s", password = "pw"), entry("a", username = "bob")))
        assertEquals(PreviewOptional(PreviewValue("bob", PreviewSource.ABSORBED)), onePassword.username)
        assertEquals(PreviewPassword(PreviewSource.SURVIVOR), onePassword.password)
        val noPassword = previewOf(plan(entry("s"), entry("a", username = "bob")))
        assertEquals(PreviewOptional(PreviewValue("bob", PreviewSource.ABSORBED)), noPassword.username)
        assertNull(noPassword.password)
    }

    @Test fun a_password_from_the_other_entry_is_the_other_entrys() {
        val sameUsername = previewOf(plan(entry("s", username = "ann"), entry("a", username = " ann", password = "pw")))
        assertEquals(PreviewOptional(PreviewValue(" ann", PreviewSource.BOTH)), sameUsername.username)
        assertEquals(PreviewPassword(PreviewSource.ABSORBED), sameUsername.password)
        // The password keeps the username it was saved with.
        val otherUsername = previewOf(plan(entry("s", username = "ann"), entry("a", username = "bob", password = "pw")))
        assertEquals(PreviewOptional(PreviewValue("bob", PreviewSource.ABSORBED)), otherUsername.username)
        assertEquals(PreviewPassword(PreviewSource.ABSORBED), otherUsername.password)
    }

    @Test fun a_sign_in_both_entries_hold_is_tagged_both() {
        val preview = previewOf(plan(entry("s", username = "ann", password = "pw"), entry("a", username = "ann ", password = "pw")))
        assertEquals(PreviewOptional(PreviewValue("ann", PreviewSource.BOTH)), preview.username)
        assertEquals(PreviewPassword(PreviewSource.BOTH), preview.password)
    }

    @Test fun rows_neither_entry_has_are_left_out() {
        val preview = previewOf(plan(entry("s", username = " ", url = "  "), entry("a")))
        assertEquals(PreviewValue("GitHub", PreviewSource.BOTH), preview.title)
        assertNull(preview.username)
        assertNull(preview.password)
        assertNull(preview.website)
        assertNull(preview.twoFa)
        assertNull(preview.notes)
        assertNull(preview.categories)
        assertEquals(emptyList<PreviewValue<String>>(), preview.customFields)
        assertEquals(emptyList<PreviewValue<PreviewPasskey>>(), preview.passkeys)
        assertNull(preview.twoFaLoss)
        assertNull(preview.history)
    }

    // ---- Website ----

    @Test fun a_website_both_entries_hold_is_tagged_both() {
        val preview = previewOf(plan(entry("s", url = "https://github.com/login"), entry("a", url = " https://github.com/login ")))
        assertEquals(PreviewOptional(PreviewValue(PreviewSite("github.com", app = false), PreviewSource.BOTH)), preview.website)
    }

    @Test fun one_site_written_two_ways_is_this_entrys_website() {
        // Autofill reads one site from both, but the addresses differ: this entry's is kept, the other goes to history.
        val preview = previewOf(plan(entry("s", url = "https://github.com/login"), entry("a", url = "github.com")))
        assertEquals(PreviewOptional(PreviewValue(PreviewSite("github.com", app = false), PreviewSource.SURVIVOR)), preview.website)
        assertEquals(
            listOf(PreviewValue(PreviewHistoryRow("GitHub", "", PreviewSite("github.com", app = false)), PreviewSource.ABSORBED)),
            preview.history?.rows,
        )
    }

    @Test fun a_website_only_one_entry_has_is_that_entrys() {
        val survivor = previewOf(plan(entry("s", password = "pw", url = "https://github.com"), entry("a", password = "pw")))
        assertEquals(PreviewOptional(PreviewValue(PreviewSite("github.com", app = false), PreviewSource.SURVIVOR)), survivor.website)
        val absorbed = previewOf(plan(entry("s", password = "pw"), entry("a", password = "pw", url = "https://github.com")))
        assertEquals(PreviewOptional(PreviewValue(PreviewSite("github.com", app = false), PreviewSource.ABSORBED)), absorbed.website)
    }

    @Test fun the_question_for_a_password_new_to_the_website_shows_the_answer() {
        val p = plan(entry("s", password = "pw1"), entry("a", password = "pw2", url = "https://github.com"))
        val signIn = CombineChoices().withSignIn(p, Side.SURVIVOR)
        assertEquals(WebsiteDecisionKind.NEW_FOR_PASSWORD, resolve(p, signIn).websiteDecision?.kind)
        val kept = previewOf(p, signIn.withWebsite(WebsiteChoice.ABSORBED))
        assertEquals(PreviewOptional(PreviewValue(PreviewSite("github.com", app = false), PreviewSource.ABSORBED)), kept.website)
        val none = previewOf(p, signIn.withWebsite(WebsiteChoice.NONE))
        assertEquals("the other entry has one, so the row stays", PreviewOptional<PreviewSite>(null), none.website)
    }

    @Test fun the_question_for_two_websites_shows_the_answer() {
        // Both entries hold the password, so neither website needs a confirmation.
        val p = plan(entry("s", password = "pw", url = "https://github.com"), entry("a", password = "pw", url = "https://gitlab.com"))
        assertEquals(WebsiteDecisionKind.DIFFERENT, resolve(p, CombineChoices()).websiteDecision?.kind)
        val survivor = previewOf(p, CombineChoices().withWebsite(WebsiteChoice.SURVIVOR))
        assertEquals(PreviewOptional(PreviewValue(PreviewSite("github.com", app = false), PreviewSource.SURVIVOR)), survivor.website)
        val absorbed = previewOf(p, CombineChoices().withWebsite(WebsiteChoice.ABSORBED))
        assertEquals(PreviewOptional(PreviewValue(PreviewSite("gitlab.com", app = false), PreviewSource.ABSORBED)), absorbed.website)
    }

    @Test fun a_website_shows_the_site_autofill_reads() {
        val app = previewOf(plan(entry("s", url = "androidapp://com.github.android"), entry("a")))
        assertEquals(PreviewOptional(PreviewValue(PreviewSite("com.github.android", app = true), PreviewSource.SURVIVOR)), app.website)
        val unreadable = previewOf(plan(entry("s", url = "https://git hub.com"), entry("a")))
        assertEquals(PreviewOptional(PreviewValue(PreviewSite(host = null, app = false), PreviewSource.SURVIVOR)), unreadable.website)
    }

    // ---- 2FA ----

    @Test fun a_2fa_question_tags_the_code_kind_with_the_answer() {
        val p = plan(entry("s", otp = TOTP), entry("a", otp = EIGHT_DIGITS))
        assertNotNull(p.twoFaDecision)
        val survivor = previewOf(p, CombineChoices().withTwoFa(Side.SURVIVOR))
        assertEquals(PreviewValue(PreviewCodeKind(OtpType.TOTP, digits = 6, period = 30), PreviewSource.SURVIVOR), survivor.twoFa)
        assertEquals(TwoFaLoss.ABSORBED_IN_BIN, survivor.twoFaLoss)
        val absorbed = previewOf(p, CombineChoices().withTwoFa(Side.ABSORBED))
        assertEquals(PreviewValue(PreviewCodeKind(OtpType.TOTP, digits = 8, period = 60), PreviewSource.ABSORBED), absorbed.twoFa)
        assertEquals(TwoFaLoss.SURVIVOR_DELETED, absorbed.twoFaLoss)
    }

    @Test fun without_a_recycle_bin_the_other_2fa_is_deleted() {
        val p = plan(entry("s", otp = TOTP), entry("a", otp = EIGHT_DIGITS), recycleBinEnabled = false)
        assertEquals(TwoFaLoss.ABSORBED_DELETED, previewOf(p, CombineChoices().withTwoFa(Side.SURVIVOR)).twoFaLoss)
        assertEquals(TwoFaLoss.SURVIVOR_DELETED, previewOf(p, CombineChoices().withTwoFa(Side.ABSORBED)).twoFaLoss)
    }

    @Test fun one_2fa_in_both_entries_is_tagged_both() {
        // The same key written another way is one setup.
        val preview = previewOf(plan(entry("s", otp = TOTP), entry("a", otp = TOTP.copy(secret = "jbsw y3dp ehpk 3pxp"))))
        assertEquals(PreviewValue(PreviewCodeKind(OtpType.TOTP, digits = 6, period = 30), PreviewSource.BOTH), preview.twoFa)
        assertNull("there was no 2FA question", preview.twoFaLoss)
    }

    @Test fun a_2fa_from_the_other_entry_is_the_other_entrys() {
        val preview = previewOf(plan(entry("s"), entry("a", otp = STEAM)))
        assertEquals(PreviewValue(PreviewCodeKind(OtpType.STEAM, digits = 6, period = 30), PreviewSource.ABSORBED), preview.twoFa)
        assertNull(preview.twoFaLoss)
    }

    @Test fun a_2fa_only_this_entry_has_is_this_entrys() {
        val preview = previewOf(plan(entry("s", otp = HOTP), entry("a")))
        assertEquals(PreviewValue(PreviewCodeKind(OtpType.HOTP, digits = 6, period = 30), PreviewSource.SURVIVOR), preview.twoFa)
        assertNull(preview.twoFaLoss)
    }

    // ---- Notes ----

    @Test fun notes_from_both_entries_are_joined() {
        val preview = previewOf(plan(entry("s", notes = "One"), entry("a", notes = "Two")))
        assertEquals(PreviewValue(PreviewNotes.JOINED, PreviewSource.BOTH), preview.notes)
    }

    @Test fun notes_only_the_other_entry_has_are_the_other_entrys() {
        val preview = previewOf(plan(entry("s", notes = " "), entry("a", notes = "Two")))
        assertEquals(PreviewValue(PreviewNotes.OTHER, PreviewSource.ABSORBED), preview.notes)
    }

    @Test fun notes_both_entries_hold_are_the_same_notes() {
        val preview = previewOf(plan(entry("s", notes = "One"), entry("a", notes = "One\n")))
        assertEquals(PreviewValue(PreviewNotes.SAME, PreviewSource.BOTH), preview.notes)
    }

    @Test fun notes_only_this_entry_has_are_this_entrys() {
        val preview = previewOf(plan(entry("s", notes = "One"), entry("a", notes = "\n")))
        assertEquals(PreviewValue(PreviewNotes.THIS, PreviewSource.SURVIVOR), preview.notes)
    }

    @Test fun blank_notes_are_no_notes() {
        assertNull(previewOf(plan(entry("s", notes = " "), entry("a", notes = "\n"))).notes)
    }

    // ---- Categories ----

    @Test fun categories_only_this_entry_has_are_this_entrys() {
        val preview = previewOf(plan(entry("s", tags = listOf("Work", "Bank")), entry("a")))
        assertEquals(PreviewValue(listOf("Work", "Bank"), PreviewSource.SURVIVOR), preview.categories)
    }

    @Test fun categories_only_the_other_entry_has_are_the_other_entrys() {
        val preview = previewOf(plan(entry("s"), entry("a", tags = listOf("Work", "Bank"))))
        assertEquals(PreviewValue(listOf("Work", "Bank"), PreviewSource.ABSORBED), preview.categories)
    }

    @Test fun categories_from_each_entry_are_tagged_both() {
        // This entry's first, then the other entry's new ones.
        val preview = previewOf(plan(entry("s", tags = listOf("Work")), entry("a", tags = listOf("Home"))))
        assertEquals(PreviewValue(listOf("Work", "Home"), PreviewSource.BOTH), preview.categories)
    }

    @Test fun shared_categories_are_tagged_both() {
        val shared = previewOf(plan(entry("s", tags = listOf("Work")), entry("a", tags = listOf("Work"))))
        assertEquals(PreviewValue(listOf("Work"), PreviewSource.BOTH), shared.categories)
        val more = previewOf(plan(entry("s", tags = listOf("Work")), entry("a", tags = listOf("Home", "Work"))))
        assertEquals(PreviewValue(listOf("Work", "Home"), PreviewSource.BOTH), more.categories)
    }

    // ---- Custom fields ----

    @Test fun this_entrys_custom_fields_are_its_own() {
        // A field without a label keeps its blank label; the screen names it.
        val preview = previewOf(plan(entry("s", fields = listOf(PIN, NO_LABEL)), entry("a")))
        assertEquals(listOf(PreviewValue("PIN", PreviewSource.SURVIVOR), PreviewValue("", PreviewSource.SURVIVOR)), preview.customFields)
    }

    @Test fun a_custom_field_both_entries_hold_is_tagged_both() {
        // The same label and value; the other entry's only adds its masking.
        val preview = previewOf(plan(entry("s", fields = listOf(PIN)), entry("a", fields = listOf(PIN.copy(isSensitive = true)))))
        assertEquals(listOf(PreviewValue("PIN", PreviewSource.BOTH)), preview.customFields)
    }

    @Test fun custom_fields_from_the_other_entry_are_the_other_entrys() {
        // A field with this entry's label but another value is a field of its own.
        val preview = previewOf(plan(entry("s", fields = listOf(PIN)), entry("a", fields = listOf(PIN.copy(value = "9876"), RECOVERY))))
        assertEquals(
            listOf(
                PreviewValue("PIN", PreviewSource.SURVIVOR),
                PreviewValue("PIN", PreviewSource.ABSORBED),
                PreviewValue("Recovery", PreviewSource.ABSORBED),
            ),
            preview.customFields,
        )
    }

    @Test fun a_ticked_title_is_kept_from_the_entry_not_chosen() {
        val p = plan(entry("s", title = "GitHub"), entry("a", title = "GitHub work"))
        val ticked = CombineChoices().withKeepOther(KeepOtherQuestion.TITLE, true)
        assertEquals(listOf(PreviewValue("Old title", PreviewSource.ABSORBED)), previewOf(p, ticked, EVERY_LABEL).customFields)
        val absorbed = previewOf(p, ticked.withTitle(Side.ABSORBED), EVERY_LABEL)
        assertEquals(listOf(PreviewValue("Old title", PreviewSource.SURVIVOR)), absorbed.customFields)
    }

    @Test fun a_ticked_sign_in_is_kept_from_the_entry_not_chosen() {
        val p = plan(entry("s", username = "ann", password = "pw1"), entry("a", username = "ann", password = "pw2"))
        val ticked = CombineChoices().withKeepOther(KeepOtherQuestion.SIGN_IN, true)
        val survivor = previewOf(p, ticked.withSignIn(p, Side.SURVIVOR), EVERY_LABEL)
        assertEquals(listOf(PreviewValue("Old password", PreviewSource.ABSORBED)), survivor.customFields)
        val absorbed = previewOf(p, ticked.withSignIn(p, Side.ABSORBED), EVERY_LABEL)
        assertEquals(listOf(PreviewValue("Old password", PreviewSource.SURVIVOR)), absorbed.customFields)
    }

    @Test fun a_ticked_pair_keeps_both_values_of_the_entry_not_chosen() {
        val p = plan(entry("s", username = "ann", password = "pw1"), entry("a", username = "bob", password = "pw2"))
        val ticked = CombineChoices().withKeepOther(KeepOtherQuestion.SIGN_IN, true).withSignIn(p, Side.ABSORBED)
        assertEquals(
            listOf(PreviewValue("Old username", PreviewSource.SURVIVOR), PreviewValue("Old password", PreviewSource.SURVIVOR)),
            previewOf(p, ticked, EVERY_LABEL).customFields,
        )
    }

    @Test fun a_ticked_website_is_kept_from_the_entry_not_chosen() {
        val p = plan(entry("s", password = "pw", url = "https://github.com"), entry("a", password = "pw", url = "https://gitlab.com"))
        val ticked = CombineChoices().withKeepOther(KeepOtherQuestion.WEBSITE, true)
        val survivor = previewOf(p, ticked.withWebsite(WebsiteChoice.SURVIVOR), EVERY_LABEL)
        assertEquals(listOf(PreviewValue("Old website", PreviewSource.ABSORBED)), survivor.customFields)
        val absorbed = previewOf(p, ticked.withWebsite(WebsiteChoice.ABSORBED), EVERY_LABEL)
        assertEquals(listOf(PreviewValue("Old website", PreviewSource.SURVIVOR)), absorbed.customFields)
    }

    @Test fun kept_values_follow_the_plans_fields_in_the_order_of_their_questions() {
        val p = plan(
            entry("s", title = "GitHub", username = "ann", password = "pw1", url = "https://github.com", fields = listOf(PIN)),
            entry(
                "a",
                title = "GitHub work",
                username = "bob",
                password = "pw2",
                url = "https://gitlab.com",
                fields = listOf(PIN, RECOVERY),
            ),
        )
        val choices = CombineChoices().withTitle(Side.ABSORBED).withSignIn(p, Side.SURVIVOR).withWebsite(WebsiteChoice.SURVIVOR)
            .withKeepOther(KeepOtherQuestion.WEBSITE, true)
            .withKeepOther(KeepOtherQuestion.SIGN_IN, true)
            .withKeepOther(KeepOtherQuestion.TITLE, true)
        assertEquals(
            listOf(
                PreviewValue("PIN", PreviewSource.BOTH),
                PreviewValue("Recovery", PreviewSource.ABSORBED),
                PreviewValue("Old title", PreviewSource.SURVIVOR),
                PreviewValue("Old username", PreviewSource.ABSORBED),
                PreviewValue("Old password", PreviewSource.ABSORBED),
                PreviewValue("Old website", PreviewSource.ABSORBED),
            ),
            previewOf(p, choices, EVERY_LABEL).customFields,
        )
    }

    // ---- Passkeys ----

    @Test fun passkeys_list_this_entrys_then_the_other_entrys() {
        val p = plan(
            entry("s"),
            entry("a"),
            survivorPasskeys = listOf(passkey("p1", "github.com", "ann", 1)),
            absorbedPasskeys = listOf(passkey("p2", "gitlab.com", "bob", 2), passkey("p3", "github.com", "ann", 3)),
        )
        assertEquals(
            listOf(
                PreviewValue(PreviewPasskey("github.com", "ann"), PreviewSource.SURVIVOR),
                PreviewValue(PreviewPasskey("gitlab.com", "bob"), PreviewSource.ABSORBED),
                PreviewValue(PreviewPasskey("github.com", "ann"), PreviewSource.ABSORBED),
            ),
            previewOf(p).passkeys,
        )
    }

    // ---- History ----

    @Test fun history_rows_show_each_entry_as_it_was_without_its_password() {
        val p = plan(
            entry("s", title = "GitHub", username = "ann", password = "pw1", url = "https://github.com/login"),
            entry("a", title = "GitHub work", username = "bob", password = "pw2", url = "https://gitlab.com"),
        )
        // This entry's title with the other entry's sign-in and website: each entry has a value the combine doesn't keep.
        val choices = CombineChoices().withSignIn(p, Side.ABSORBED).withWebsite(WebsiteChoice.ABSORBED)
        assertEquals(
            PreviewHistory(
                rows = listOf(
                    PreviewValue(PreviewHistoryRow("GitHub", "ann", PreviewSite("github.com", app = false)), PreviewSource.SURVIVOR),
                    PreviewValue(PreviewHistoryRow("GitHub work", "bob", PreviewSite("gitlab.com", app = false)), PreviewSource.ABSORBED),
                ),
                movesOtherHistory = false,
                droppedRows = 0,
            ),
            previewOf(p, choices).history,
        )
    }

    @Test fun a_history_row_without_a_website_has_no_site() {
        val p = plan(entry("s", title = "GitHub", url = "  "), entry("a", title = "GitHub work"))
        val history = previewOf(p, CombineChoices().withTitle(Side.ABSORBED)).history
        assertEquals(listOf(PreviewValue(PreviewHistoryRow("GitHub", "", site = null), PreviewSource.SURVIVOR)), history?.rows)
    }

    @Test fun the_other_entrys_own_history_moves_over() {
        // Two copies of one entry add no row, but the other entry's rows still move.
        val preview = previewOf(plan(entry("s"), entry("a"), absorbedHistory = 3))
        assertEquals(PreviewHistory(rows = emptyList(), movesOtherHistory = true, droppedRows = 0), preview.history)
    }

    @Test fun the_history_counts_the_old_rows_the_trim_removes() {
        // The other entry's title, which the combine doesn't keep, adds a row to a full history.
        val p = plan(
            entry("s", title = "GitHub"),
            entry("a", title = "GitHub work"),
            survivorHistory = CredentialHistoryEntry.MAX_PER_ENTRY,
        )
        val history = previewOf(p).history
        assertEquals(1, history?.rows?.size)
        assertEquals(1, history?.droppedRows)
        assertEquals(false, history?.movesOtherHistory)
    }

    @Test fun no_history_part_when_the_history_does_not_change() {
        assertNull(previewOf(plan(entry("s", username = "ann"), entry("a", username = "ann"), survivorHistory = 5)).history)
    }

    // ---- Nothing secret ----

    /**
     * Every answer and tick on two entries whose secrets are all marked: no
     * password, notes, custom field value, 2FA key or raw address reaches the
     * preview, not even in part, and it holds no type that could carry one.
     */
    @Test fun the_preview_holds_no_secret_for_any_answer() {
        val s = entry(
            "s",
            title = "GitHub",
            username = "ann",
            password = "MARKPWSURVIVOR",
            url = "https://github.com/login?next=MARKURLSURVIVOR",
            notes = "MARKNOTESSURVIVOR",
            otp = OtpParams(OtpType.TOTP, "MARKKEYSURVIVORA"),
            tags = listOf("Work"),
            fields = listOf(
                CustomField("PIN", "MARKFIELDSURVIVOR", isSensitive = false),
                CustomField("Shared", "MARKFIELDSHARED", isSensitive = true),
            ),
        )
        val a = entry(
            "a",
            title = "GitHub work",
            username = "bob",
            password = "MARKPWABSORBED",
            url = "https://gitlab.com/x?next=MARKURLABSORBED",
            notes = "MARKNOTESABSORBED",
            otp = OtpParams(OtpType.TOTP, "MARKKEYABSORBEDB"),
            tags = listOf("Home"),
            fields = listOf(
                CustomField("Recovery", "MARKFIELDABSORBED", isSensitive = true),
                CustomField("Shared", "MARKFIELDSHARED", isSensitive = false),
            ),
        )
        val p = plan(
            s,
            a,
            survivorPasskeys = listOf(passkey("p1", "github.com", "ann", 1)),
            absorbedPasskeys = listOf(passkey("p2", "gitlab.com", "bob", 2)),
            absorbedHistory = 3,
        )
        var previews = 0
        for (choices in everyChoice()) {
            val preview = previewCombine(p, choices, resolve(p, choices, EVERY_LABEL)) ?: continue
            previews++
            val texts = stringsIn(preview)
            // The walk reaches the values the preview does hold.
            val held = listOf(preview.title.value, "ann", "bob", "github.com", "gitlab.com", "Work", "Home", "PIN", "Shared", "Recovery")
            assertTrue("$choices: $texts", texts.containsAll(held))
            texts.forEach { assertFalse("$choices: $it", it.contains("MARK")) }
        }
        assertTrue("only $previews previews", previews > 100)
    }

    @Test fun the_secret_walk_finds_a_value_however_deep_and_refuses_other_types() {
        val history = PreviewHistory(
            rows = listOf(PreviewValue(PreviewHistoryRow("GitHub", "MARK", PreviewSite("MARKHOST", app = false)), PreviewSource.BOTH)),
            movesOtherHistory = false,
            droppedRows = 0,
        )
        assertEquals(setOf("GitHub", "MARK", "MARKHOST"), stringsIn(history).toSet())
        assertThrows(AssertionError::class.java) { stringsIn(PreviewValue(TOTP, PreviewSource.BOTH)) }
        assertThrows(AssertionError::class.java) { stringsIn(PreviewValue(mapOf("PIN" to "1234"), PreviewSource.BOTH)) }
    }

    // ---- Helpers ----

    /** The planner's cases: each kind of title, sign-in, website, 2FA, notes, categories, fields and blocker. */
    private val cases: List<Pair<Credential, Credential>> = listOf(
        entry("s", title = "GitHub") to entry("a", title = "GitHub work"),
        entry("s", title = "GitHub ") to entry("a", title = "GitHub"),
        entry("s", title = "  ") to entry("a", title = "GitHub"),
        entry("s", title = "GitHub") to entry("a", title = " "),
        entry("s", title = " ") to entry("a", title = ""),
        entry("s", username = "ann") to entry("a", username = "bob"),
        entry("s", username = "ann", password = "pw") to entry("a", username = "ann", password = "pw "),
        entry("s", username = "ann", password = "pw1") to entry("a", username = "bob", password = "pw2"),
        entry("s", password = "pw1") to entry("a", username = "bob", password = "pw2"),
        entry("s", username = "ann", password = "pw") to entry("a", username = "bob", password = "pw"),
        entry("s", password = "pw") to entry("a", username = "bob"),
        entry("s", username = "ann") to entry("a", username = "bob", password = "pw"),
        entry("s", username = "ann") to entry("a", username = " ann", password = "pw"),
        entry("s") to entry("a", username = "bob"),
        entry("s", username = "ann", password = "pw") to entry("a", username = "ann ", password = "pw"),
        entry("s", url = "https://github.com/login") to entry("a", url = " https://github.com/login "),
        entry("s", url = "https://github.com/login") to entry("a", url = "github.com"),
        entry("s", password = "pw", url = "https://github.com") to entry("a", password = "pw"),
        entry("s", password = "pw") to entry("a", password = "pw", url = "https://github.com"),
        entry("s", password = "pw1") to entry("a", password = "pw2", url = "https://github.com"),
        entry("s", password = "pw1", url = "androidapp://com.github.android") to entry("a", password = "pw2", url = " "),
        entry("s", url = "https://github.com") to entry("a", url = "https://gitlab.com"),
        entry("s", username = "ann", password = "pw1", url = "https://github.com") to
            entry("a", username = "ann", password = "pw2", url = "https://gitlab.com"),
        entry("s", password = "pw1", url = "https://git hub.com") to entry("a", password = "pw2", url = "https://gitlab.com"),
        entry("s", otp = TOTP) to entry("a", otp = EIGHT_DIGITS),
        entry("s", otp = TOTP) to entry("a", otp = TOTP.copy(secret = "jbsw y3dp ehpk 3pxp")),
        entry("s", otp = HOTP) to entry("a", otp = HOTP.copy(counter = 9)),
        entry("s") to entry("a", otp = STEAM),
        entry("s", otp = HOTP) to entry("a"),
        entry("s", otp = OtpParams(OtpType.TOTP, "otpauth://totp/GitHub:ann?secret=$KEY")) to entry("a", otp = EIGHT_DIGITS),
        entry("s", notes = "One") to entry("a", notes = "Two"),
        entry("s", notes = " ") to entry("a", notes = "Two"),
        entry("s", notes = "One") to entry("a", notes = "One\n"),
        entry("s", notes = "One") to entry("a", notes = "\n"),
        entry("s", tags = listOf("Work")) to entry("a"),
        entry("s") to entry("a", tags = listOf("Work")),
        entry("s", tags = listOf("Work")) to entry("a", tags = listOf("Home", "Work")),
        entry("s", fields = listOf(PIN, NO_LABEL)) to
            entry("a", fields = listOf(PIN.copy(isSensitive = true), RECOVERY, CustomField("Empty", " ", false))),
        entry("s", fields = listOf(PIN)) to entry("a", fields = listOf(PIN.copy(value = "9876"))),
        entry("s", title = "GitHub", password = "pw1", fields = fields("f", CustomField.MAX_FIELDS - 1)) to
            entry("a", title = "GitHub work", username = "bob", password = "pw2"),
        entry("s", fields = fields("f", CustomField.MAX_FIELDS)) to entry("a", fields = listOf(RECOVERY)),
        entry("s", type = CredentialType.SECURE_NOTE) to entry("a"),
        entry(
            "s",
            title = "GitHub",
            username = "ann",
            password = "pw1",
            url = "https://github.com/login",
            notes = "One",
            otp = TOTP,
            tags = listOf("Work"),
            fields = listOf(PIN),
        ) to entry(
            "a",
            title = "GitHub work",
            username = "bob",
            password = "pw2",
            url = "https://gitlab.com",
            notes = "Two",
            otp = EIGHT_DIGITS,
            tags = listOf("Home"),
            fields = listOf(PIN, RECOVERY),
        ),
    )

    /**
     * The preview must be [resolution]'s result: each value tagged with the
     * entries that hold it, worked out here from the entries, not the plan.
     */
    private fun checkPreview(label: String, p: CombinePlan, resolution: CombineResolution, preview: CombinePreview) {
        val result = resolution.result ?: throw AssertionError("$label: a preview without a result")
        val s = p.survivor
        val a = p.absorbed

        val title = PreviewValue(result.title, heldBy(label, result.title.sameText(s.title), result.title.sameText(a.title)))
        assertEquals(label, title, preview.title)

        if (s.username.isBlank() && a.username.isBlank()) {
            assertNull(label, preview.username)
        } else {
            val kept = result.username.takeIf { it.isNotBlank() }?.let {
                PreviewValue(it, heldBy(label, it.sameText(s.username), it.sameText(a.username)))
            }
            assertEquals(label, PreviewOptional(kept), preview.username)
        }

        if (s.password.isEmpty() && a.password.isEmpty()) {
            assertNull(label, preview.password)
        } else {
            val kept = result.password.takeIf { it.isNotEmpty() }?.let { heldBy(label, it == s.password, it == a.password) }
            assertEquals(label, PreviewPassword(kept), preview.password)
        }

        if (s.url.isBlank() && a.url.isBlank()) {
            assertNull(label, preview.website)
        } else {
            val kept = result.url.takeIf { it.isNotBlank() }?.let {
                PreviewValue(siteOfAddress(it), heldBy(label, it.sameText(s.url), it.sameText(a.url)))
            }
            assertEquals(label, PreviewOptional(kept), preview.website)
        }

        val otp = result.otpParams
        val sOtp = s.otpParams
        val aOtp = a.otpParams
        val twoFa = otp?.let {
            val source = when {
                // One setup in both entries: this entry's is kept, its counter never going back.
                sOtp != null && aOtp != null && sameEnrolment(sOtp, aOtp) -> PreviewSource.BOTH
                it == sOtp -> PreviewSource.SURVIVOR
                it == aOtp -> PreviewSource.ABSORBED
                else -> throw AssertionError("$label: neither entry's 2FA")
            }
            PreviewValue(PreviewCodeKind(it.type, it.digits, it.period), source)
        }
        assertEquals(label, twoFa, preview.twoFa)
        // Only a 2FA question loses a 2FA: the one not kept.
        val loss = p.twoFaDecision?.let {
            when {
                otp != sOtp -> TwoFaLoss.SURVIVOR_DELETED
                p.recycleBinEnabled -> TwoFaLoss.ABSORBED_IN_BIN
                else -> TwoFaLoss.ABSORBED_DELETED
            }
        }
        assertEquals(label, loss, preview.twoFaLoss)

        val notes = when {
            result.notes.isBlank() -> null
            a.notes.isBlank() -> PreviewValue(PreviewNotes.THIS, PreviewSource.SURVIVOR)
            s.notes.isBlank() -> PreviewValue(PreviewNotes.OTHER, PreviewSource.ABSORBED)
            s.notes.sameText(a.notes) -> PreviewValue(PreviewNotes.SAME, PreviewSource.BOTH)
            else -> PreviewValue(PreviewNotes.JOINED, PreviewSource.BOTH)
        }
        assertEquals(label, notes, preview.notes)

        val categories = result.tags.takeIf { it.isNotEmpty() }?.let { tags ->
            PreviewValue(tags, heldBy(label, tags.any { it in s.tags }, tags.any { it in a.tags }))
        }
        assertEquals(label, categories, preview.categories)

        val expectedFields = result.customFields.map { field ->
            val kept = KEPT_BY_LABEL[field.key]
            val source = if (kept == null) {
                fun Credential.holds() = customFields.any { it.key == field.key && it.value == field.value }
                heldBy(label, s.holds(), a.holds())
            } else {
                // A value a tick keeps is exactly the value of the entry not chosen.
                heldBy(label, field.value == s.valueOf(kept), field.value == a.valueOf(kept))
            }
            PreviewValue(field.key, source)
        }
        assertEquals(label, expectedFields, preview.customFields)

        val passkeys = p.source.survivorPasskeys.map { PreviewValue(PreviewPasskey(it.rpId, it.userName), PreviewSource.SURVIVOR) } +
            p.source.absorbedPasskeys.map { PreviewValue(PreviewPasskey(it.rpId, it.userName), PreviewSource.ABSORBED) }
        assertEquals(label, passkeys, preview.passkeys)

        val rows = listOfNotNull(
            resolution.survivorBefore?.let { PreviewValue(rowOf(it), PreviewSource.SURVIVOR) },
            resolution.absorbedBefore?.let { PreviewValue(rowOf(it), PreviewSource.ABSORBED) },
        )
        val moves = p.source.absorbedHistoryCount > 0
        val history = PreviewHistory(rows, moves, resolution.droppedHistoryRows)
            .takeIf { rows.isNotEmpty() || moves || resolution.droppedHistoryRows > 0 }
        assertEquals(label, history, preview.history)
    }

    /** The tag of a value that [inSurvivor] and [inAbsorbed] say which entries hold. Every kept value is one entry's. */
    private fun heldBy(label: String, inSurvivor: Boolean, inAbsorbed: Boolean): PreviewSource = when {
        inSurvivor && inAbsorbed -> PreviewSource.BOTH
        inSurvivor -> PreviewSource.SURVIVOR
        inAbsorbed -> PreviewSource.ABSORBED
        else -> throw AssertionError("$label: neither entry holds the value")
    }

    private fun siteOfAddress(url: String): PreviewSite = siteOf(url).let { PreviewSite(host = it?.second, app = it?.first == true) }

    private fun rowOf(entry: Credential) =
        PreviewHistoryRow(entry.title, entry.username, site = entry.url.takeIf { it.isNotBlank() }?.let(::siteOfAddress))

    private fun Credential.valueOf(field: KeptField): String = when (field) {
        KeptField.TITLE -> title
        KeptField.USERNAME -> username
        KeptField.PASSWORD -> password
        KeptField.WEBSITE -> url
    }

    /** Every set of answers, ticks and confirmation the review can hold, answers it doesn't offer included. */
    private fun everyChoice(): List<CombineChoices> {
        val sides = listOf(null, Side.SURVIVOR, Side.ABSORBED)
        val websites = listOf(null) + WebsiteChoice.entries
        val tickSets = (0 until (1 shl KeepOtherQuestion.entries.size)).map { bits ->
            KeepOtherQuestion.entries.filterIndexed { i, _ -> bits and (1 shl i) != 0 }.toSet()
        }
        val all = mutableListOf<CombineChoices>()
        for (title in Side.entries) {
            for (signIn in sides) {
                for (website in websites) {
                    for (twoFa in sides) {
                        for (confirmed in listOf(false, true)) {
                            for (ticks in tickSets) {
                                val confirmedSite = website?.takeIf { confirmed }?.let { ConfirmedSite(signIn, it) }
                                all += CombineChoices(title, signIn, website, twoFa, confirmedSite, ticks)
                            }
                        }
                    }
                }
            }
        }
        return all.distinct()
    }

    /**
     * Every string [root] holds, however deep, read field by field. Fails on
     * an object of any type but the preview's own, such as an entry, a 2FA
     * setup or a map, which could carry a secret.
     */
    private fun stringsIn(root: Any): List<String> {
        val found = mutableListOf<String>()
        val seen = IdentityHashMap<Any, Unit>()
        fun visit(value: Any?) {
            when (value) {
                null, is Boolean, is Int, is Long, is Enum<*> -> Unit
                is String -> found += value
                is Collection<*> -> value.forEach { visit(it) }
                else -> {
                    if (seen.put(value, Unit) != null) return
                    if (value.javaClass !in PREVIEW_TYPES) throw AssertionError("The preview holds a ${value.javaClass.name}")
                    generateSequence<Class<*>>(value.javaClass) { it.superclass }
                        .flatMap { it.declaredFields.asSequence() }
                        .filterNot { Modifier.isStatic(it.modifiers) }
                        .forEach { field ->
                            field.isAccessible = true
                            visit(field.get(value))
                        }
                }
            }
        }
        visit(root)
        return found
    }

    private fun preview(p: CombinePlan, choices: CombineChoices, labels: Map<KeptField, String> = emptyMap()): CombinePreview? =
        previewCombine(p, choices, resolve(p, choices, labels))

    private fun previewOf(
        p: CombinePlan,
        choices: CombineChoices = CombineChoices(),
        labels: Map<KeptField, String> = emptyMap(),
    ): CombinePreview {
        val r = resolve(p, choices, labels)
        return previewCombine(p, choices, r)
            ?: throw AssertionError("no preview: ${r.openDecisions} open, blockers ${p.blockers}, ${r.labelsToSet} labels to set")
    }

    private fun fields(prefix: String, count: Int) = (1..count).map { CustomField("$prefix$it", "v", false) }

    private fun plan(
        s: Credential,
        a: Credential,
        recycleBinEnabled: Boolean = true,
        survivorPasskeys: List<PasskeySummary> = emptyList(),
        absorbedPasskeys: List<PasskeySummary> = emptyList(),
        survivorHistory: Int = 0,
        absorbedHistory: Int = 0,
    ): CombinePlan = planCombine(
        CombineSource(
            survivor = s,
            absorbed = a,
            survivorPasskeys = survivorPasskeys,
            absorbedPasskeys = absorbedPasskeys,
            survivorHistoryCount = survivorHistory,
            absorbedHistoryCount = absorbedHistory,
            survivorHistoryPasswords = emptySet(),
            absorbedHistoryPasswords = emptySet(),
            revision = object : EntryRevision {},
        ),
        recycleBinEnabled,
    )

    private fun entry(
        id: String,
        title: String = "GitHub",
        username: String = "",
        password: String = "",
        url: String = "",
        notes: String = "",
        otp: OtpParams? = null,
        tags: List<String> = emptyList(),
        fields: List<CustomField> = emptyList(),
        type: CredentialType = CredentialType.LOGIN,
    ) = Credential(
        id = id,
        title = title,
        username = username,
        password = password,
        url = url,
        notes = notes,
        otpParams = otp,
        tags = tags,
        customFields = fields,
        createdAt = 10L,
        updatedAt = 20L,
        type = type,
    )

    private fun passkey(id: String, rpId: String, userName: String, webauthnId: Int) = PasskeySummary(
        id = id,
        credentialId = "owner",
        rpId = rpId,
        rpName = rpId,
        userName = userName,
        userDisplayName = userName,
        webauthnCredentialId = byteArrayOf(webauthnId.toByte()),
        origin = PasskeyOrigin.Browser("https://$rpId"),
        createdAt = 1L,
        lastUsedAt = null,
        backedUpAt = null,
    )

    private companion object {
        const val KEY = "JBSWY3DPEHPK3PXP"
        val TOTP = OtpParams(OtpType.TOTP, KEY)
        val EIGHT_DIGITS = OtpParams(OtpType.TOTP, "GEZDGNBVGY3TQOJQ", digits = 8, period = 60)
        val STEAM = OtpParams(OtpType.STEAM, KEY)
        val HOTP = OtpParams(OtpType.HOTP, KEY, counter = 5)
        val PIN = CustomField("PIN", "1234", false)
        val RECOVERY = CustomField("Recovery", "abc", true)
        val NO_LABEL = CustomField("", "value", false)
        val EVERY_LABEL = mapOf(
            KeptField.TITLE to "Old title",
            KeptField.USERNAME to "Old username",
            KeptField.PASSWORD to "Old password",
            KeptField.WEBSITE to "Old website",
        )
        val KEPT_BY_LABEL = EVERY_LABEL.entries.associate { (field, label) -> label to field }
        val PREVIEW_TYPES: Set<Class<*>> = setOf(
            CombinePreview::class.java,
            PreviewValue::class.java,
            PreviewOptional::class.java,
            PreviewPassword::class.java,
            PreviewSite::class.java,
            PreviewCodeKind::class.java,
            PreviewPasskey::class.java,
            PreviewHistory::class.java,
            PreviewHistoryRow::class.java,
        )
    }
}
