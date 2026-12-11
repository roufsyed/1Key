package com.roufsyed.onekey.core.domain.combine

import com.roufsyed.onekey.core.domain.model.CardTheme
import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.OtpAlgorithm
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.model.PasskeyOrigin
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The field rules of combining two entries (plan sections 5 and 6.4). S is the survivor, A the absorbed entry. */
class CombinePlannerTest {

    // ---- Title (5.1) ----

    @Test fun titles_equal_after_trimming_keep_the_survivors() {
        val r = resolved(entry("s", title = "GitHub "), entry("a", title = "GitHub"))
        assertNull(r.plan.titleDecision)
        assertEquals("GitHub ", r.result().title)
    }

    @Test fun a_blank_survivor_title_takes_the_other() {
        val r = resolved(entry("s", title = "  "), entry("a", title = "GitHub"))
        assertEquals("GitHub", r.result().title)
        assertTrue(CombineAddition.TitleFromOther in r.resolution.additions)
    }

    @Test fun a_blank_absorbed_title_keeps_the_survivors() {
        val r = resolved(entry("s", title = "GitHub"), entry("a", title = ""))
        assertEquals("GitHub", r.result().title)
        assertTrue(r.resolution.additions.isEmpty())
    }

    @Test fun different_titles_ask_with_the_survivors_preselected() {
        val p = plan(entry("s", title = "GitHub"), entry("a", title = "GitHub work"))
        assertEquals("GitHub work", p.titleDecision?.absorbedTitle)
        assertEquals("GitHub", resolve(p, CombineChoices()).result?.title)
        assertEquals("GitHub work", resolve(p, CombineChoices().withTitle(Side.ABSORBED)).result?.title)
    }

    @Test fun no_title_on_either_side_blocks() {
        val p = plan(entry("s", title = " "), entry("a", title = ""))
        assertEquals(listOf(CombineBlocker.NoTitle), p.blockers)
        assertNull(resolve(p, CombineChoices()).result)
    }

    @Test fun an_entry_type_that_cannot_be_combined_blocks() {
        val p = plan(entry("s"), entry("a", type = CredentialType.SECURE_NOTE))
        assertEquals(listOf(CombineBlocker.TypeNotCombinable(Side.ABSORBED, CredentialType.SECURE_NOTE)), p.blockers)
        assertNull(resolve(p, CombineChoices()).result)
    }

    @Test fun an_entry_cannot_be_combined_with_itself() {
        assertThrows(IllegalArgumentException::class.java) { plan(entry("s"), entry("s")) }
    }

    // ---- Sign-in (5.2) ----

    @Test fun no_passwords_and_the_same_username_keep_the_survivors() {
        val r = resolved(entry("s", username = "ann@example.com"), entry("a", username = " ann@example.com"))
        assertNull(r.plan.signInDecision)
        assertEquals("ann@example.com", r.result().username)
    }

    @Test fun no_passwords_and_a_blank_survivor_username_take_the_other() {
        val r = resolved(entry("s"), entry("a", username = "ann@example.com"))
        assertEquals("ann@example.com", r.result().username)
        assertEquals(listOf(CombineAddition.UsernameFromOther), r.resolution.additions)
    }

    @Test fun no_passwords_and_different_usernames_ask_for_the_username() {
        val p = plan(entry("s", username = "ann"), entry("a", username = "bob"))
        val decision = p.signInDecision!!
        assertEquals(SignInDecisionKind.USERNAME, decision.kind)
        assertTrue(decision.differentUsernames)
        assertNull(resolve(p, CombineChoices()).result)
        assertEquals(1, resolve(p, CombineChoices()).openDecisions)
        val chosen = resolve(p, CombineChoices().withSignIn(p, Side.ABSORBED)).result!!
        assertEquals("bob", chosen.username)
        assertEquals("", chosen.password)
    }

    @Test fun only_the_survivor_has_a_password_so_its_sign_in_is_kept() {
        val r = resolved(entry("s", username = "ann", password = "pw-1"), entry("a", username = "bob"))
        assertNull(r.plan.signInDecision)
        assertEquals("ann" to "pw-1", r.result().username to r.result().password)
        assertEquals(listOf(CombineAddition.OtherUsernameToHistory("bob")), r.resolution.additions)
        assertEquals("bob", r.resolution.absorbedBefore?.username)
    }

    @Test fun only_the_absorbed_has_a_password_so_its_sign_in_is_taken() {
        val r = resolved(entry("s", username = "ann"), entry("a", username = "bob", password = "pw-2"))
        assertEquals("bob" to "pw-2", r.result().username to r.result().password)
        assertEquals(
            listOf(CombineAddition.PasswordFromOther, CombineAddition.OtherUsernameToHistory("ann")),
            r.resolution.additions,
        )
        assertEquals("ann", r.resolution.survivorBefore?.username)
    }

    @Test fun a_password_saved_without_a_username_takes_the_other_username_without_a_website_question() {
        // A password entry with a website and a scanned 2FA entry that stores the account as its username.
        val r = resolved(
            entry("s", password = "pw-1", url = "https://github.com"),
            entry("a", username = "ann@example.com", otp = TOTP),
        )
        assertNull(r.resolution.websiteDecision)
        assertEquals(listOf("ann@example.com", "pw-1", "https://github.com"), r.result().let { listOf(it.username, it.password, it.url) })
        assertEquals(CombineAddition.UsernameFromOther, r.resolution.additions.first())
    }

    @Test fun the_same_password_with_different_usernames_asks_for_the_pair() {
        val p = plan(entry("s", username = "ann", password = "pw"), entry("a", username = "bob", password = "pw"))
        assertEquals(SignInDecisionKind.PAIR, p.signInDecision?.kind)
        assertTrue(p.signInDecision!!.differentUsernames)
    }

    @Test fun the_same_password_with_one_blank_username_takes_the_filled_one() {
        val r = resolved(entry("s", password = "pw"), entry("a", username = "bob", password = "pw"))
        assertNull(r.plan.signInDecision)
        assertEquals("bob", r.result().username)
        assertEquals(listOf(CombineAddition.UsernameFromOther), r.resolution.additions)
    }

    @Test fun different_passwords_with_the_same_username_ask_for_the_password() {
        val p = plan(entry("s", username = "ann", password = "pw-1"), entry("a", username = "ann ", password = "pw-2"))
        assertEquals(SignInDecisionKind.PASSWORD, p.signInDecision?.kind)
        assertFalse(p.signInDecision!!.differentUsernames)
        val chosen = resolve(p, CombineChoices().withSignIn(p, Side.ABSORBED)).result!!
        assertEquals("ann " to "pw-2", chosen.username to chosen.password)
    }

    @Test fun a_chosen_pair_is_kept_exactly_even_with_a_blank_username() {
        val p = plan(entry("s", username = "ann", password = "pw-1"), entry("a", password = "pw-2"))
        val decision = p.signInDecision!!
        assertEquals(SignInDecisionKind.PAIR, decision.kind)
        assertFalse(decision.differentUsernames)
        val chosen = resolve(p, CombineChoices().withSignIn(p, Side.ABSORBED)).result!!
        assertEquals("" to "pw-2", chosen.username to chosen.password)
    }

    @Test fun different_passwords_and_usernames_warn_about_two_accounts() {
        val p = plan(entry("s", username = "ann", password = "pw-1"), entry("a", username = "bob", password = "pw-2"))
        assertEquals(SignInDecisionKind.PAIR, p.signInDecision?.kind)
        assertTrue(p.signInDecision!!.differentUsernames)
    }

    @Test fun an_older_password_of_either_entry_is_labelled() {
        val s = entry("s", username = "ann", password = "pw-1")
        val a = entry("a", username = "ann", password = "pw-2")
        val olderOfSurvivor = plan(s, a, survivorHistoryPasswords = setOf("pw-2")).signInDecision!!
        assertEquals(Side.SURVIVOR, olderOfSurvivor.absorbed.olderPasswordOf)
        assertNull(olderOfSurvivor.survivor.olderPasswordOf)
        val olderOfAbsorbed = plan(s, a, absorbedHistoryPasswords = setOf("pw-1")).signInDecision!!
        assertEquals(Side.ABSORBED, olderOfAbsorbed.survivor.olderPasswordOf)
        assertNull(olderOfAbsorbed.absorbed.olderPasswordOf)
    }

    // ---- Website (5.3) ----

    @Test fun no_website_on_either_side_gives_none() {
        assertEquals("", resolved(entry("s", url = "  "), entry("a")).result().url)
    }

    @Test fun the_same_site_keeps_the_survivors_address() {
        val r = resolved(entry("s", url = "https://www.github.com:443/login"), entry("a", url = "github.com"))
        assertNull(r.resolution.websiteDecision)
        assertEquals("https://www.github.com:443/login", r.result().url)
    }

    @Test fun two_identical_unreadable_addresses_ask_nothing() {
        val r = resolved(entry("s", url = "https://exa mple.com"), entry("a", url = " https://exa mple.com"))
        assertNull(r.resolution.websiteDecision)
        assertEquals("https://exa mple.com", r.result().url)
    }

    @Test fun different_sites_ask_and_show_the_host_autofill_reads() {
        val r = resolve(plan(entry("s", url = "https://paypal.com@evil.com"), entry("a", url = "https://paypal.com")), CombineChoices())
        val decision = r.websiteDecision!!
        assertEquals(WebsiteDecisionKind.DIFFERENT, decision.kind)
        assertEquals(listOf("evil.com", "paypal.com"), decision.options.map { it.host })
        assertNull(r.result)
    }

    @Test fun an_unreadable_or_unicode_address_has_no_host() {
        val r = resolve(plan(entry("s", url = "https://bücher.example"), entry("a", url = "https://exa mple.com")), CombineChoices())
        assertEquals(listOf(null, null), r.websiteDecision!!.options.map { it.host })
    }

    @Test fun an_app_and_a_website_with_the_same_name_are_different() {
        val r = resolve(plan(entry("s", url = "androidapp://com.example"), entry("a", url = "https://com.example")), CombineChoices())
        val options = r.websiteDecision!!.options
        assertEquals(listOf(true, false), options.map { it.app })
        assertEquals(listOf("com.example", "com.example"), options.map { it.host })
    }

    @Test fun the_other_website_is_taken_when_it_binds_nothing_new() {
        val r = resolved(entry("s", username = "ann", password = "pw"), entry("a", username = "ann", password = "pw", url = "https://github.com"))
        assertNull(r.resolution.websiteDecision)
        assertEquals("https://github.com", r.result().url)
        assertEquals(listOf(CombineAddition.WebsiteFromOther("https://github.com", "github.com", app = false)), r.resolution.additions)
    }

    @Test fun an_unreadable_website_from_the_other_entry_is_listed_without_a_host() {
        val r = resolved(entry("s"), entry("a", url = "https://exa mple.com"))
        assertEquals(listOf(CombineAddition.WebsiteFromOther("https://exa mple.com", null, app = false)), r.resolution.additions)
    }

    // ---- Website binding rule (5.4) ----

    @Test fun worked_case_1_a_password_with_its_website_and_a_2fa_entry_ask_nothing() {
        val r = resolved(
            entry("s", title = "GitHub", username = "ann", password = "pw", url = "https://github.com"),
            entry("a", title = "GitHub - ann", username = "ann", otp = TOTP),
            CombineChoices(),
        )
        assertNull(r.resolution.websiteDecision)
        assertNull(r.resolution.siteConsent)
        assertEquals("https://github.com", r.result().url)
    }

    @Test fun worked_case_2_a_password_without_a_website_asks_before_taking_one() {
        val p = plan(entry("s", username = "ann", password = "pw"), entry("a", username = "ann", url = "https://github.com"))
        val start = resolve(p, CombineChoices())
        val decision = start.websiteDecision!!
        assertEquals(WebsiteDecisionKind.NEW_FOR_PASSWORD, decision.kind)
        assertEquals(listOf(WebsiteChoice.ABSORBED, WebsiteChoice.NONE), decision.options.map { it.choice })
        assertEquals("github.com", decision.options[0].host)
        assertNull("nothing is preselected", start.result)

        val none = resolve(p, CombineChoices().withWebsite(WebsiteChoice.NONE))
        assertEquals("", none.result!!.url)
        assertEquals("the website not kept goes to history", "https://github.com", none.absorbedBefore?.url)
        assertEquals("https://github.com", resolve(p, CombineChoices().withWebsite(WebsiteChoice.ABSORBED)).result!!.url)
    }

    @Test fun worked_case_3_a_look_alike_site_is_shown_before_the_real_password_goes_there() {
        val p = plan(entry("s", title = "PayPal", username = "ann", password = "pw"), entry("a", title = "PayPal", username = "ann", url = "https://paypa1.com"))
        val decision = resolve(p, CombineChoices()).websiteDecision!!
        assertEquals(WebsiteDecisionKind.NEW_FOR_PASSWORD, decision.kind)
        assertEquals("paypa1.com", decision.options[0].host)
    }

    @Test fun worked_case_2_mirrored_the_survivors_website_is_asked_about_too() {
        val p = plan(entry("s", username = "ann", url = "https://github.com"), entry("a", username = "ann", password = "pw"))
        val decision = resolve(p, CombineChoices()).websiteDecision!!
        assertEquals(WebsiteDecisionKind.NEW_FOR_PASSWORD, decision.kind)
        assertEquals(listOf(WebsiteChoice.SURVIVOR, WebsiteChoice.NONE), decision.options.map { it.choice })
        val none = resolve(p, CombineChoices().withWebsite(WebsiteChoice.NONE))
        assertEquals("", none.result!!.url)
        assertEquals("the website not kept goes to history", "https://github.com", none.survivorBefore?.url)
        assertEquals("https://github.com", resolve(p, CombineChoices().withWebsite(WebsiteChoice.SURVIVOR)).result!!.url)
    }

    @Test fun a_website_that_can_never_be_a_question_is_shown_before_the_sign_in_is_chosen() {
        // Neither entry has a password, so only the username is a question.
        val p = plan(entry("s", username = "ann"), entry("a", username = "bob", url = "https://github.com"))
        val r = resolve(p, CombineChoices())
        assertFalse(r.websiteWaitsForSignIn)
        assertNull(r.websiteDecision)
        assertEquals(listOf(CombineAddition.WebsiteFromOther("https://github.com", "github.com", app = false)), r.additions)
        assertEquals(1, r.openDecisions)
    }

    @Test fun a_website_new_to_the_chosen_password_needs_a_tick() {
        val p = plan(
            entry("s", username = "ann", password = "pw-1", url = "https://github.com"),
            entry("a", username = "ann", password = "pw-2", url = "https://gitlab.com"),
        )
        val choices = CombineChoices().withSignIn(p, Side.SURVIVOR).withWebsite(WebsiteChoice.ABSORBED)
        val unticked = resolve(p, choices)
        val consent = unticked.siteConsent!!
        assertEquals("gitlab.com" to "github.com", consent.host to consent.savedForHost)
        assertFalse(unticked.siteConfirmed)
        assertNull(unticked.result)
        assertEquals(0, unticked.openDecisions)

        val ticked = resolve(p, choices.withSiteConfirmed(true))
        assertTrue(ticked.siteConfirmed)
        assertEquals("https://gitlab.com", ticked.result!!.url)

        // Picking the website the password was saved with declines.
        val declined = resolve(p, choices.withWebsite(WebsiteChoice.SURVIVOR))
        assertNull(declined.siteConsent)
        assertEquals("https://github.com", declined.result!!.url)
    }

    @Test fun changing_the_sign_in_unticks_the_confirmation() {
        val p = plan(
            entry("s", username = "ann", password = "pw-1", url = "https://github.com"),
            entry("a", username = "ann", password = "pw-2", url = "https://gitlab.com"),
        )
        val ticked = CombineChoices().withSignIn(p, Side.SURVIVOR).withWebsite(WebsiteChoice.ABSORBED).withSiteConfirmed(true)
        val otherPassword = ticked.withSignIn(p, Side.ABSORBED)
        assertNull("the website keeps its own password: nothing to confirm", resolve(p, otherPassword).siteConsent)
        assertEquals(WebsiteChoice.ABSORBED, otherPassword.website)
        val back = resolve(p, otherPassword.withSignIn(p, Side.SURVIVOR))
        assertNotNull(back.siteConsent)
        assertFalse("a confirmation that appears starts unticked", back.siteConfirmed)
    }

    @Test fun a_tick_never_counts_for_another_password_and_website() {
        val p = plan(
            entry("s", username = "ann", password = "pw-1", url = "https://github.com"),
            entry("a", username = "ann", password = "pw-2", url = "https://gitlab.com"),
        )
        val ticked = CombineChoices(signIn = Side.SURVIVOR, website = WebsiteChoice.ABSORBED).withSiteConfirmed(true)
        val swapped = resolve(p, ticked.copy(signIn = Side.ABSORBED, website = WebsiteChoice.SURVIVOR))
        assertNotNull(swapped.siteConsent)
        assertFalse(swapped.siteConfirmed)
        assertNull(swapped.result)
    }

    @Test fun the_website_question_appears_and_disappears_with_the_sign_in() {
        val p = plan(
            entry("s", username = "ann", password = "pw-1"),
            entry("a", username = "ann", password = "pw-2", url = "https://github.com"),
        )
        val start = resolve(p, CombineChoices())
        assertTrue(start.websiteWaitsForSignIn)
        assertNull(start.websiteDecision)

        val other = CombineChoices().withSignIn(p, Side.ABSORBED)
        assertNull("its own website binds nothing new", resolve(p, other).websiteDecision)
        assertEquals("https://github.com", resolve(p, other).result!!.url)

        val own = other.withSignIn(p, Side.SURVIVOR)
        assertNotNull(resolve(p, own).websiteDecision)
        assertNull("the question appears unselected", own.website)
        val picked = own.withWebsite(WebsiteChoice.ABSORBED)
        assertEquals("https://github.com", resolve(p, picked).result!!.url)
        val again = picked.withSignIn(p, Side.ABSORBED).withSignIn(p, Side.SURVIVOR)
        assertNull("an answer never carries over to a question that appears again", again.website)
        assertNull(resolve(p, again).result)
    }

    // ---- 2FA (5.5) ----

    @Test fun no_2fa_on_either_side_gives_none() {
        assertNull(resolved(entry("s"), entry("a")).result().otpParams)
    }

    @Test fun the_survivors_own_2fa_is_kept_without_a_line() {
        val r = resolved(entry("s", otp = TOTP), entry("a"))
        assertSame(TOTP, r.result().otpParams)
        assertTrue(r.resolution.additions.isEmpty())
    }

    @Test fun the_other_entrys_2fa_moves_with_a_line() {
        val r = resolved(entry("s"), entry("a", otp = TOTP))
        assertSame(TOTP, r.result().otpParams)
        assertEquals(listOf(CombineAddition.TwoFaFromOther(malformed = false)), r.resolution.additions)
    }

    @Test fun a_malformed_2fa_from_the_other_entry_moves_with_a_warning() {
        val r = resolved(entry("s"), entry("a", otp = OtpParams(OtpType.TOTP, URI_SECRET)))
        assertEquals(listOf(CombineAddition.TwoFaFromOther(malformed = true)), r.resolution.additions)
    }

    @Test fun the_same_key_written_differently_is_one_setup() {
        val r = resolved(entry("s", otp = TOTP), entry("a", otp = TOTP.copy(secret = "jbsw y3dp-ehpk 3pxp==")))
        assertNull(r.plan.twoFaDecision)
        assertSame(TOTP, r.result().otpParams)
        assertEquals(listOf(CombineAddition.SameTwoFaKept(malformed = false)), r.resolution.additions)
    }

    @Test fun steam_digits_and_counter_based_periods_are_not_compared() {
        val steam = OtpParams(OtpType.STEAM, KEY, digits = 6)
        assertTrue(sameEnrolment(steam, steam.copy(digits = 7)))
        val hotp = OtpParams(OtpType.HOTP, KEY, period = 30)
        assertTrue(sameEnrolment(hotp, hotp.copy(period = 60)))
        assertFalse(sameEnrolment(TOTP, TOTP.copy(period = 60)))
        assertFalse(sameEnrolment(TOTP, TOTP.copy(digits = 8)))
        assertFalse(sameEnrolment(TOTP, TOTP.copy(algorithm = OtpAlgorithm.SHA256)))
    }

    @Test fun one_counter_based_setup_keeps_the_higher_counter() {
        val hotp = OtpParams(OtpType.HOTP, KEY, counter = 5)
        assertEquals(9L, resolved(entry("s", otp = hotp), entry("a", otp = hotp.copy(counter = 9))).result().otpParams?.counter)
        assertEquals(9L, resolved(entry("s", otp = hotp.copy(counter = 9)), entry("a", otp = hotp)).result().otpParams?.counter)
    }

    @Test fun a_malformed_key_never_matches_by_its_cleaned_form() {
        // Cleaning drops the 1, so both read JBSWY3DPEHPK3PXP; the 1 says the key was mistyped.
        assertNotNull(plan(entry("s", otp = TOTP), entry("a", otp = TOTP.copy(secret = "JBSW1Y3DPEHPK3PXP"))).twoFaDecision)
    }

    @Test fun two_identical_malformed_keys_are_one_setup_with_a_warning() {
        val uri = OtpParams(OtpType.TOTP, URI_SECRET)
        val r = resolved(entry("s", otp = uri), entry("a", otp = uri.copy()))
        assertNull(r.plan.twoFaDecision)
        assertEquals(listOf(CombineAddition.SameTwoFaKept(malformed = true)), r.resolution.additions)
    }

    @Test fun different_keys_ask_with_nothing_preselected_and_keep_the_pick_whole() {
        val other = OtpParams(OtpType.HOTP, "GEZDGNBVGY3TQOJQ", algorithm = OtpAlgorithm.SHA256, digits = 8, counter = 4)
        val p = plan(entry("s", otp = TOTP), entry("a", otp = other))
        assertNotNull(p.twoFaDecision)
        assertNull(resolve(p, CombineChoices()).result)
        assertSame(other, resolve(p, CombineChoices().withTwoFa(Side.ABSORBED)).result!!.otpParams)
        assertSame(TOTP, resolve(p, CombineChoices().withTwoFa(Side.SURVIVOR)).result!!.otpParams)
    }

    @Test fun the_same_key_with_other_settings_asks() {
        assertNotNull(plan(entry("s", otp = TOTP), entry("a", otp = TOTP.copy(digits = 8))).twoFaDecision)
        // A Steam setup and a TOTP one from the same key give different codes.
        assertNotNull(plan(entry("s", otp = TOTP), entry("a", otp = TOTP.copy(type = OtpType.STEAM))).twoFaDecision)
    }

    @Test fun what_each_pick_deletes_depends_on_the_recycle_bin() {
        val binOn = plan(entry("s", otp = TOTP), entry("a", otp = OTHER_TOTP), recycleBinEnabled = true).twoFaDecision!!
        assertEquals(TwoFaLoss.ABSORBED_IN_BIN, binOn.survivor.lossIfKept)
        assertEquals(TwoFaLoss.SURVIVOR_DELETED, binOn.absorbed.lossIfKept)
        val binOff = plan(entry("s", otp = TOTP), entry("a", otp = OTHER_TOTP), recycleBinEnabled = false).twoFaDecision!!
        assertEquals(TwoFaLoss.ABSORBED_DELETED, binOff.survivor.lossIfKept)
        assertEquals(TwoFaLoss.SURVIVOR_DELETED, binOff.absorbed.lossIfKept)
    }

    @Test fun a_malformed_key_cannot_replace_a_valid_one() {
        val p = plan(entry("s", otp = OtpParams(OtpType.TOTP, URI_SECRET)), entry("a", otp = TOTP))
        val decision = p.twoFaDecision!!
        assertTrue(decision.survivor.malformed)
        assertFalse(decision.survivor.selectable)
        assertTrue(decision.absorbed.selectable)
        val pickedMalformed = resolve(p, CombineChoices().withTwoFa(Side.SURVIVOR))
        assertNull(pickedMalformed.result)
        assertEquals(1, pickedMalformed.openDecisions)
    }

    @Test fun two_malformed_keys_can_both_be_kept() {
        val decision = plan(
            entry("s", otp = OtpParams(OtpType.TOTP, URI_SECRET)),
            entry("a", otp = OtpParams(OtpType.TOTP, "JBSW1")),
        ).twoFaDecision!!
        assertTrue(decision.survivor.selectable && decision.absorbed.selectable)
        assertTrue(decision.survivor.malformed && decision.absorbed.malformed)
    }

    @Test fun malformed_keys_are_recognised() {
        listOf("JBSWY3DP", "jbsw y3dp", " JBSW-Y3DP== ", "JBSW\tY3DP", "JBSW\nY3DP").forEach { assertFalse(it, isMalformedSecret(it)) }
        listOf(URI_SECRET, "OTPAUTH://totp/x", "JBSW1", "JBSW_Y3DP", "====", "JBSWé").forEach { assertTrue(it, isMalformedSecret(it)) }
    }

    @Test fun a_key_with_tabs_is_the_same_key() {
        // The generator drops white space of every kind, so both give the same codes.
        assertTrue(sameEnrolment(TOTP, TOTP.copy(secret = "JBSW\tY3DP EHPK 3PXP")))
    }

    // ---- Notes (5.6) ----

    @Test fun different_notes_are_joined_with_a_blank_line() {
        val r = resolved(entry("s", notes = "Recovery codes in the safe\n"), entry("a", notes = "\nPIN is 4 digits"))
        assertEquals("Recovery codes in the safe\n\nPIN is 4 digits", r.result().notes)
        assertEquals(listOf(CombineAddition.NotesFromOther(appended = true)), r.resolution.additions)
    }

    @Test fun empty_notes_take_the_others_and_equal_notes_are_kept() {
        val taken = resolved(entry("s", notes = " "), entry("a", notes = "PIN is 4 digits"))
        assertEquals("PIN is 4 digits", taken.result().notes)
        assertEquals(listOf(CombineAddition.NotesFromOther(appended = false)), taken.resolution.additions)
        val kept = resolved(entry("s", notes = "PIN"), entry("a", notes = "PIN\n"))
        assertEquals("PIN", kept.result().notes)
        assertTrue(kept.resolution.additions.isEmpty())
    }

    @Test fun joined_notes_may_fill_the_cap_exactly_but_not_one_byte_more() {
        val first = "é".repeat(16_383) // 32,766 bytes
        val second = "€".repeat(10_922) + "é" // 32,768 bytes, a 2-byte character last
        val atCap = resolved(entry("s", notes = first), entry("a", notes = second))
        assertEquals(Credential.NOTES_MAX_BYTES, atCap.result().notes.toByteArray(Charsets.UTF_8).size)
        assertEquals(listOf(CombineBlocker.NotesTooLong), plan(entry("s", notes = first), entry("a", notes = second + "x")).blockers)
    }

    @Test fun notes_already_over_the_cap_are_kept() {
        val long = "x".repeat(Credential.NOTES_MAX_BYTES + 10)
        assertTrue(plan(entry("s", notes = long), entry("a")).blockers.isEmpty())
        assertTrue(plan(entry("s"), entry("a", notes = long)).blockers.isEmpty())
        assertTrue(plan(entry("s", notes = long), entry("a", notes = long)).blockers.isEmpty())
    }

    @Test fun line_endings_are_normalised_before_counting() {
        // 80,002 bytes as stored, 60,001 once CRLF becomes LF.
        val r = resolved(entry("s", notes = "x\r\n".repeat(20_000)), entry("a", notes = "y".repeat(20_000)))
        assertFalse(r.result().notes.contains('\r'))
        assertEquals(60_001, r.result().notes.toByteArray(Charsets.UTF_8).size)
    }

    @Test fun a_nul_in_the_notes_blocks() {
        assertEquals(listOf(CombineBlocker.NotesUnsavable), plan(entry("s", notes = "a\u0000b"), entry("a", notes = "c")).blockers)
    }

    // ---- Categories, custom fields and the rest (5.7 to 5.9) ----

    @Test fun categories_keep_the_survivors_then_add_the_others() {
        val r = resolved(entry("s", tags = listOf("Work", "Mail")), entry("a", tags = listOf("Mail", "Bank", "Bank")))
        assertEquals(listOf("Work", "Mail", "Bank"), r.result().tags)
        assertEquals(listOf(CombineAddition.CategoriesFromOther(listOf("Bank"))), r.resolution.additions)
    }

    @Test fun custom_fields_are_pruned_joined_and_listed_by_label() {
        val r = resolved(
            entry("s", fields = listOf(CustomField("PIN", "1234", false), CustomField("Empty", " ", false), CustomField("Note", "x", false))),
            entry("a", fields = listOf(CustomField("PIN", "1234", true), CustomField("PIN", "9999", false), CustomField("", "code", true), CustomField("Blank", "", false))),
        )
        assertEquals(
            listOf(CustomField("PIN", "1234", true), CustomField("Note", "x", false), CustomField("PIN", "9999", false), CustomField("", "code", true)),
            r.result().customFields,
        )
        assertEquals(listOf(CombineAddition.CustomFieldsFromOther(listOf("PIN", ""))), r.resolution.additions)
    }

    @Test fun twenty_custom_fields_are_allowed_and_twenty_one_block() {
        fun fields(prefix: String, n: Int) = (1..n).map { CustomField("$prefix$it", "v", false) }
        assertTrue(plan(entry("s", fields = fields("s", 10)), entry("a", fields = fields("a", 10))).blockers.isEmpty())
        assertEquals(
            listOf(CombineBlocker.TooManyCustomFields(21)),
            plan(entry("s", fields = fields("s", 10)), entry("a", fields = fields("a", 11))).blockers,
        )
    }

    @Test fun favourite_and_last_access_follow_either_entry_and_the_rest_is_the_survivors() {
        val s = entry("s", accessedAt = 100L).copy(createdAt = 7L, importedAt = 8L, type = CredentialType.EMAIL, cardTheme = CardTheme.MAROON)
        val a = entry("a", favorite = true, accessedAt = 300L).copy(createdAt = 1L, importedAt = null, cardTheme = CardTheme.MIDNIGHT)
        val r = resolved(s, a)
        val combined = r.result()
        assertTrue(combined.isFavorite)
        assertEquals(300L, combined.accessedAt)
        assertEquals(listOf<Any?>("s", 7L, 8L, CredentialType.EMAIL, CardTheme.MAROON, null), listOf(combined.id, combined.createdAt, combined.importedAt, combined.type, combined.cardTheme, combined.deletedAt))
        assertEquals(listOf(CombineAddition.AddedToFavourites), r.resolution.additions)
        assertEquals(100L, resolved(entry("s", accessedAt = 100L), entry("a")).result().accessedAt)
    }

    // ---- Passkeys (5.10) ----

    @Test fun every_passkey_of_the_other_entry_is_listed() {
        val r = resolved(entry("s"), entry("a"), absorbedPasskeys = listOf(passkey("p1", "github.com", "ann", 1), passkey("p2", "gitlab.com", "ann", 2)))
        assertEquals(
            listOf(CombineAddition.PasskeyFromOther("github.com", "ann"), CombineAddition.PasskeyFromOther("gitlab.com", "ann")),
            r.resolution.additions,
        )
        assertTrue(r.plan.passkeyWarnings.isEmpty())
    }

    @Test fun two_passkeys_for_one_account_warn_ignoring_the_case_of_the_site() {
        val p = plan(entry("s"), entry("a"), survivorPasskeys = listOf(passkey("p1", "GitHub.com", "ann", 1)), absorbedPasskeys = listOf(passkey("p2", "github.com", "ann", 2)))
        assertEquals(listOf(PasskeyWarning.TwoForOneAccount("github.com", "ann", count = 2)), p.passkeyWarnings)
    }

    @Test fun identical_passkey_copies_warn() {
        val p = plan(entry("s"), entry("a"), survivorPasskeys = listOf(passkey("p1", "github.com", "ann", 7)), absorbedPasskeys = listOf(passkey("p2", "github.com", "ann", 7)))
        assertEquals(listOf(PasskeyWarning.IdenticalCopies("github.com", "ann")), p.passkeyWarnings)
    }

    @Test fun a_copy_and_a_different_passkey_for_one_account_both_warn() {
        val p = plan(
            entry("s"),
            entry("a"),
            survivorPasskeys = listOf(passkey("p1", "github.com", "ann", 7)),
            absorbedPasskeys = listOf(passkey("p2", "github.com", "ann", 7), passkey("p3", "github.com", "ann", 8)),
        )
        assertEquals(
            listOf(PasskeyWarning.IdenticalCopies("github.com", "ann"), PasskeyWarning.TwoForOneAccount("github.com", "ann", count = 2)),
            p.passkeyWarnings,
        )
    }

    @Test fun passkeys_for_other_accounts_or_already_together_do_not_warn() {
        val p = plan(
            entry("s"),
            entry("a"),
            survivorPasskeys = listOf(passkey("p1", "github.com", "ann", 1), passkey("p2", "github.com", "ann", 1)),
            absorbedPasskeys = listOf(passkey("p3", "github.com", "bob", 3)),
        )
        assertTrue(p.passkeyWarnings.isEmpty())
    }

    // ---- Exact duplicates (5.11) ----

    @Test fun identical_entries_are_exact_duplicates_with_nothing_to_record() {
        val s = entry("s", title = "GitHub", username = "ann", password = "pw", url = "https://github.com", otp = TOTP)
        val r = resolved(s, s.copy(id = "a"))
        assertTrue(r.resolution.exactDuplicates)
        assertNull(r.resolution.survivorBefore)
        assertNull(r.resolution.absorbedBefore)
    }

    @Test fun the_same_site_written_differently_is_a_duplicate_that_still_records_history() {
        val p = plan(
            entry("s", username = "ann", password = "pw", url = "https://github.com"),
            entry("a", username = "ann", password = "pw", url = "https://github.com/login"),
            survivorHistory = 15,
            absorbedHistory = 10,
        )
        val r = resolve(p, CombineChoices())
        assertTrue(r.exactDuplicates)
        assertEquals("https://github.com/login", r.absorbedBefore?.url)
        assertEquals(6, r.droppedHistoryRows)
    }

    @Test fun anything_added_or_missing_is_not_an_exact_duplicate() {
        val s = entry("s", title = "GitHub", username = "ann", password = "pw")
        assertFalse(resolved(s, s.copy(id = "a", tags = listOf("Work"))).resolution.exactDuplicates)
        val lessThanSurvivor = resolved(s, s.copy(id = "a", password = ""))
        assertFalse(lessThanSurvivor.resolution.exactDuplicates)
        assertTrue("nothing to ask or add either way", lessThanSurvivor.resolution.additions.isEmpty())
        assertFalse(resolved(s.copy(otpParams = TOTP), s.copy(id = "a")).resolution.exactDuplicates)
    }

    // ---- History (6.4) ----

    @Test fun history_keeps_only_values_the_combine_replaces() {
        val p = plan(
            entry("s", title = "GitHub", username = "ann", password = "pw-1", url = "https://github.com"),
            entry("a", title = "GitHub", username = "ann", password = "pw-2", url = "https://github.com"),
        )
        val keepOwn = resolve(p, CombineChoices().withSignIn(p, Side.SURVIVOR))
        assertNull("the survivor does not change", keepOwn.survivorBefore)
        assertEquals("pw-2", keepOwn.absorbedBefore?.password)
        val takeOther = resolve(p, CombineChoices().withSignIn(p, Side.ABSORBED))
        assertEquals("pw-1", takeOther.survivorBefore?.password)
        assertNull("everything of the other entry is kept", takeOther.absorbedBefore)
    }

    @Test fun blank_values_of_the_other_entry_are_not_recorded() {
        assertNull(resolved(entry("s", title = "GitHub", username = "ann"), entry("a", title = " ", notes = "x")).resolution.absorbedBefore)
    }

    @Test fun a_website_of_only_spaces_is_recorded_as_none() {
        val r = resolved(entry("s", title = "GitHub", username = "ann", url = "   "), entry("a", username = "ann", url = "https://github.com"))
        assertEquals("", r.resolution.survivorBefore?.url)
    }

    @Test fun rows_over_the_history_cap_are_counted() {
        val p = plan(
            entry("s", title = "GitHub", username = "ann", password = "pw-1"),
            entry("a", title = "GitHub work", username = "ann", password = "pw-2"),
            survivorHistory = 20,
            absorbedHistory = 20,
        )
        assertEquals("while a question is open, both new rows count", 22, resolve(p, CombineChoices()).droppedHistoryRows)
        val both = resolve(p, CombineChoices().withTitle(Side.ABSORBED).withSignIn(p, Side.SURVIVOR))
        assertEquals(22, both.droppedHistoryRows)
        val one = resolve(p, CombineChoices().withSignIn(p, Side.SURVIVOR))
        assertEquals("only the other entry's revision is new", 21, one.droppedHistoryRows)
        val few = plan(entry("s", title = "GitHub"), entry("a", title = "GitHub"), survivorHistory = 5, absorbedHistory = 5)
        assertEquals(0, resolve(few, CombineChoices()).droppedHistoryRows)
    }

    // ---- Helpers ----

    private class Resolved(val plan: CombinePlan, val resolution: CombineResolution) {
        fun result(): Credential = resolution.result ?: error("open: ${resolution.openDecisions}, blockers: ${plan.blockers}")
    }

    private fun resolved(
        s: Credential,
        a: Credential,
        choices: CombineChoices = CombineChoices(),
        absorbedPasskeys: List<PasskeySummary> = emptyList(),
    ): Resolved {
        val p = plan(s, a, absorbedPasskeys = absorbedPasskeys)
        return Resolved(p, resolve(p, choices))
    }

    private fun plan(
        s: Credential,
        a: Credential,
        recycleBinEnabled: Boolean = true,
        survivorPasskeys: List<PasskeySummary> = emptyList(),
        absorbedPasskeys: List<PasskeySummary> = emptyList(),
        survivorHistory: Int = 0,
        absorbedHistory: Int = 0,
        survivorHistoryPasswords: Set<String> = emptySet(),
        absorbedHistoryPasswords: Set<String> = emptySet(),
    ): CombinePlan = planCombine(
        CombineSource(
            survivor = s,
            absorbed = a,
            survivorPasskeys = survivorPasskeys,
            absorbedPasskeys = absorbedPasskeys,
            survivorHistoryCount = survivorHistory,
            absorbedHistoryCount = absorbedHistory,
            survivorHistoryPasswords = survivorHistoryPasswords,
            absorbedHistoryPasswords = absorbedHistoryPasswords,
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
        favorite: Boolean = false,
        type: CredentialType = CredentialType.LOGIN,
        accessedAt: Long? = null,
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
        isFavorite = favorite,
        createdAt = 10L,
        updatedAt = 20L,
        type = type,
        accessedAt = accessedAt,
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
        const val URI_SECRET = "otpauth://totp/GitHub:ann?secret=JBSWY3DPEHPK3PXP"
        val TOTP = OtpParams(OtpType.TOTP, KEY)
        val OTHER_TOTP = OtpParams(OtpType.TOTP, "GEZDGNBVGY3TQOJQ")
    }
}
