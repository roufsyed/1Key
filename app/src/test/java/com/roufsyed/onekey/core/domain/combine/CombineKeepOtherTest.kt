package com.roufsyed.onekey.core.domain.combine

import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Also keeping the value not chosen, as a custom field with a label the user
 * sets: what each question offers, the label rule, the room in an entry, and
 * everything that must stay as it is. S is the survivor, A the absorbed entry.
 */
class CombineKeepOtherTest {

    // ---- What each question offers ----

    @Test fun the_title_question_offers_the_title_not_chosen_from_the_start() {
        val p = plan(entry("s", title = "GitHub"), entry("a", title = " GitHub work "))
        val offer = resolve(p, CombineChoices()).keepOther.getValue(KeepOtherQuestion.TITLE)
        assertEquals(listOf(KeptField.TITLE), offer.fields)
        assertFalse(offer.ticked)
        assertTrue(offer.fits)

        val keep = CombineChoices().withKeepOther(KeepOtherQuestion.TITLE, true)
        val labels = mapOf(KeptField.TITLE to "Old title")
        val own = resolve(p, keep, labels)
        assertTrue(own.keepOther.getValue(KeepOtherQuestion.TITLE).ticked)
        val ownResult = own.result!!
        assertEquals("GitHub", ownResult.title)
        assertEquals("kept exactly as stored", listOf(CustomField("Old title", " GitHub work ", false)), ownResult.customFields)

        val other = resolve(p, keep.withTitle(Side.ABSORBED), labels).result!!
        assertEquals(" GitHub work ", other.title)
        assertEquals(listOf(CustomField("Old title", "GitHub", false)), other.customFields)
    }

    @Test fun the_username_question_offers_the_username_not_chosen_once_answered() {
        val p = plan(entry("s", username = "ann"), entry("a", username = "bob"))
        assertEquals(SignInDecisionKind.USERNAME, p.signInDecision?.kind)
        val keep = CombineChoices().withKeepOther(KeepOtherQuestion.SIGN_IN, true)
        assertNull("no answer yet", resolve(p, keep).keepOther[KeepOtherQuestion.SIGN_IN])

        val labels = mapOf(KeptField.USERNAME to "Work username")
        val own = resolve(p, keep.withSignIn(p, Side.SURVIVOR), labels)
        assertEquals(listOf(KeptField.USERNAME), own.keepOther.getValue(KeepOtherQuestion.SIGN_IN).fields)
        assertEquals(listOf(CustomField("Work username", "bob", false)), own.result!!.customFields)
        val other = resolve(p, keep.withSignIn(p, Side.ABSORBED), labels).result!!
        assertEquals("bob", other.username)
        assertEquals(listOf(CustomField("Work username", "ann", false)), other.customFields)
    }

    @Test fun the_password_question_offers_the_password_not_chosen_masked() {
        val p = plan(entry("s", username = "ann", password = "pw-1"), entry("a", username = "ann ", password = " pw-2 "))
        assertEquals(SignInDecisionKind.PASSWORD, p.signInDecision?.kind)
        val keep = CombineChoices().withKeepOther(KeepOtherQuestion.SIGN_IN, true)
        val labels = mapOf(KeptField.PASSWORD to "Old password")

        val own = resolve(p, keep.withSignIn(p, Side.SURVIVOR), labels)
        assertEquals("the same username is not offered", listOf(KeptField.PASSWORD), own.keepOther.getValue(KeepOtherQuestion.SIGN_IN).fields)
        assertEquals(listOf(CustomField("Old password", " pw-2 ", true)), own.result!!.customFields)
        val other = resolve(p, keep.withSignIn(p, Side.ABSORBED), labels).result!!
        assertEquals(" pw-2 ", other.password)
        assertEquals(listOf(CustomField("Old password", "pw-1", true)), other.customFields)
    }

    @Test fun the_pair_question_keeps_the_other_sign_in_together_in_one_or_two_fields() {
        val p = plan(entry("s", username = "ann", password = "pw-1"), entry("a", password = "pw-2"))
        assertEquals(SignInDecisionKind.PAIR, p.signInDecision?.kind)
        val keep = CombineChoices().withKeepOther(KeepOtherQuestion.SIGN_IN, true)
        val labels = mapOf(KeptField.USERNAME to "Other username", KeptField.PASSWORD to "Other password")

        // The other pair has no username, so only its password is kept.
        val own = resolve(p, keep.withSignIn(p, Side.SURVIVOR), labels)
        assertEquals(listOf(KeptField.PASSWORD), own.keepOther.getValue(KeepOtherQuestion.SIGN_IN).fields)
        assertEquals(listOf(CustomField("Other password", "pw-2", true)), own.result!!.customFields)

        // This entry's pair is kept together, the username first.
        val other = resolve(p, keep.withSignIn(p, Side.ABSORBED), labels)
        assertEquals(listOf(KeptField.USERNAME, KeptField.PASSWORD), other.keepOther.getValue(KeepOtherQuestion.SIGN_IN).fields)
        assertEquals(
            listOf(CustomField("Other username", "ann", false), CustomField("Other password", "pw-1", true)),
            other.result!!.customFields,
        )
    }

    @Test fun a_pair_with_the_same_password_keeps_only_the_other_username() {
        val p = plan(entry("s", username = "ann", password = "pw"), entry("a", username = "bob", password = "pw"))
        assertEquals(SignInDecisionKind.PAIR, p.signInDecision?.kind)
        val keep = CombineChoices().withKeepOther(KeepOtherQuestion.SIGN_IN, true).withSignIn(p, Side.SURVIVOR)
        val r = resolve(p, keep, mapOf(KeptField.USERNAME to "Other username"))
        assertEquals(listOf(KeptField.USERNAME), r.keepOther.getValue(KeepOtherQuestion.SIGN_IN).fields)
        assertEquals(listOf(CustomField("Other username", "bob", false)), r.result!!.customFields)
    }

    @Test fun the_question_for_two_websites_offers_the_website_not_chosen_as_stored() {
        val p = plan(entry("s", url = "https://github.com"), entry("a", url = " https://gitlab.com/login "))
        assertEquals(WebsiteDecisionKind.DIFFERENT, resolve(p, CombineChoices()).websiteDecision?.kind)
        val keep = CombineChoices().withKeepOther(KeepOtherQuestion.WEBSITE, true)
        assertNull("no answer yet", resolve(p, keep).keepOther[KeepOtherQuestion.WEBSITE])

        val labels = mapOf(KeptField.WEBSITE to "Work site")
        val own = resolve(p, keep.withWebsite(WebsiteChoice.SURVIVOR), labels)
        assertEquals(listOf(KeptField.WEBSITE), own.keepOther.getValue(KeepOtherQuestion.WEBSITE).fields)
        assertEquals(listOf(CustomField("Work site", " https://gitlab.com/login ", false)), own.result!!.customFields)
        val other = resolve(p, keep.withWebsite(WebsiteChoice.ABSORBED), labels).result!!
        assertEquals(" https://gitlab.com/login ", other.url)
        assertEquals(listOf(CustomField("Work site", "https://github.com", false)), other.customFields)
    }

    @Test fun a_blank_value_is_never_offered() {
        // The other pair holds only a password of spaces, which a custom field drops on save.
        val pair = plan(entry("s", username = "ann", password = "pw-1"), entry("a", password = "   "))
        val keep = CombineChoices().withKeepOther(KeepOtherQuestion.SIGN_IN, true)
        val own = resolve(pair, keep.withSignIn(pair, Side.SURVIVOR))
        assertNull(own.keepOther[KeepOtherQuestion.SIGN_IN])
        assertEquals("a tick with nothing to keep asks for no label", 0, own.labelsToSet)
        assertEquals("and adds nothing", emptyList<CustomField>(), own.result!!.customFields)
        assertEquals(
            listOf(KeptField.USERNAME, KeptField.PASSWORD),
            resolve(pair, keep.withSignIn(pair, Side.ABSORBED)).keepOther.getValue(KeepOtherQuestion.SIGN_IN).fields,
        )

        val password = plan(entry("s", username = "ann", password = "pw-1"), entry("a", username = "ann", password = " \t "))
        assertEquals(SignInDecisionKind.PASSWORD, password.signInDecision?.kind)
        assertNull(resolve(password, keep.withSignIn(password, Side.SURVIVOR)).keepOther[KeepOtherQuestion.SIGN_IN])
        assertNotNull(resolve(password, keep.withSignIn(password, Side.ABSORBED)).keepOther[KeepOtherQuestion.SIGN_IN])
    }

    @Test fun the_2fa_question_and_the_website_or_no_website_question_offer_nothing() {
        // A password saved without a website, an entry with one, and two different 2FA setups.
        val p = plan(
            entry("s", username = "ann", password = "pw", otp = TOTP),
            entry("a", username = "ann", url = "https://github.com", otp = OTHER_TOTP),
        )
        assertNotNull(p.twoFaDecision)
        for (website in listOf(WebsiteChoice.ABSORBED, WebsiteChoice.NONE)) {
            for (twoFa in Side.entries) {
                val r = resolve(p, CombineChoices().tickAll().withWebsite(website).withTwoFa(twoFa), EVERY_LABEL)
                assertEquals(WebsiteDecisionKind.NEW_FOR_PASSWORD, r.websiteDecision?.kind)
                assertTrue("$website, $twoFa", r.keepOther.isEmpty())
                assertEquals(emptyList<CustomField>(), r.result!!.customFields)
            }
        }
    }

    @Test fun lines_settled_without_a_question_offer_nothing() {
        // One title is blank, only one entry has a password, and both websites are one site.
        val p = plan(
            entry("s", title = " ", username = "ann", password = "pw", url = "https://github.com"),
            entry("a", title = "GitHub", username = "bob", url = "https://github.com/login"),
        )
        val r = resolve(p, CombineChoices().tickAll(), EVERY_LABEL)
        assertTrue(CombineAddition.OtherUsernameToHistory("bob") in r.additions)
        assertTrue(r.keepOther.isEmpty())
        assertEquals(emptyList<CustomField>(), r.result!!.customFields)
    }

    @Test fun each_question_adds_only_its_own_fields_in_order() {
        assertEquals(listOf(KeptField.TITLE), KeepOtherQuestion.TITLE.fields)
        assertEquals(listOf(KeptField.USERNAME, KeptField.PASSWORD), KeepOtherQuestion.SIGN_IN.fields)
        assertEquals(listOf(KeptField.WEBSITE), KeepOtherQuestion.WEBSITE.fields)
        assertEquals("only a password is masked", listOf(KeptField.PASSWORD), KeptField.entries.filter { it.isSensitive })
    }

    // ---- The ticks ----

    @Test fun choices_start_with_nothing_ticked() {
        assertEquals(emptySet<KeepOtherQuestion>(), CombineChoices().keepOther)
        val ticked = CombineChoices().withKeepOther(KeepOtherQuestion.TITLE, true)
        assertEquals(setOf(KeepOtherQuestion.TITLE), ticked.keepOther)
        assertEquals(CombineChoices(), ticked.withKeepOther(KeepOtherQuestion.TITLE, false))
    }

    @Test fun a_tick_stays_when_its_answer_changes() {
        val p = plan(
            entry("s", title = "GitHub", username = "ann", password = "pw-1", url = "https://github.com"),
            entry("a", title = "GitHub work", password = "pw-2", url = "https://gitlab.com"),
        )
        val ticked = CombineChoices().tickAll().withSignIn(p, Side.SURVIVOR).withWebsite(WebsiteChoice.SURVIVOR)
        assertEquals(listOf(KeptField.PASSWORD), resolve(p, ticked).keepOther.getValue(KeepOtherQuestion.SIGN_IN).fields)

        val changed = ticked.withTitle(Side.ABSORBED).withSignIn(p, Side.ABSORBED).withWebsite(WebsiteChoice.ABSORBED)
        assertEquals(KeepOtherQuestion.entries.toSet(), changed.keepOther)
        val r = resolve(p, changed)
        assertTrue(r.keepOther.values.all { it.ticked })
        assertEquals("the other pair now has two values", listOf(KeptField.USERNAME, KeptField.PASSWORD), r.keepOther.getValue(KeepOtherQuestion.SIGN_IN).fields)
    }

    @Test fun kept_fields_follow_the_plans_fields_in_question_order() {
        val p = plan(
            entry("s", title = "GitHub", username = "ann", password = "pw-1", url = "https://github.com", fields = listOf(PIN)),
            entry("a", title = "GitHub work", password = "pw-2", url = "https://gitlab.com", fields = listOf(RECOVERY)),
        )
        val choices = CombineChoices().tickAll().withSignIn(p, Side.ABSORBED).withWebsite(WebsiteChoice.ABSORBED)
        assertEquals(
            listOf(
                PIN,
                RECOVERY,
                CustomField("Old title", "GitHub work", false),
                CustomField("Old username", "ann", false),
                CustomField("Old password", "pw-1", true),
                CustomField("Old website", "https://github.com", false),
            ),
            resolve(p, choices, EVERY_LABEL).result!!.customFields,
        )
    }

    @Test fun with_nothing_ticked_the_result_is_the_answers_alone() {
        val s = entry("s", title = "GitHub", username = "ann", password = "pw-1", url = "https://github.com", fields = listOf(PIN))
        val a = entry("a", title = "GitHub work", password = "pw-2", url = "https://gitlab.com", fields = listOf(RECOVERY))
        val p = plan(s, a)
        val answers = CombineChoices().withTitle(Side.ABSORBED).withSignIn(p, Side.ABSORBED).withWebsite(WebsiteChoice.ABSORBED)
        val r = resolve(p, answers, EVERY_LABEL)
        assertEquals(KeepOtherQuestion.entries, r.keepOther.keys.toList())
        assertTrue(r.keepOther.values.none { it.ticked })
        assertFalse(r.keptFieldsDontFit)
        assertEquals(0, r.labelsToSet)
        assertEquals(
            s.copy(title = "GitHub work", username = "", password = "pw-2", url = "https://gitlab.com", customFields = listOf(PIN, RECOVERY)),
            r.result,
        )
        assertEquals("labels without a tick change nothing", r.result, resolve(p, answers).result)
    }

    @Test fun exact_duplicates_offer_nothing_and_stay_as_they_are() {
        val s = entry("s", title = "GitHub", username = "ann", password = "pw", url = "https://github.com", otp = TOTP, fields = listOf(PIN))
        val p = plan(s, s.copy(id = "a"))
        val plain = resolve(p, CombineChoices())
        val ticked = resolve(p, CombineChoices().tickAll(), EVERY_LABEL)
        assertTrue(ticked.exactDuplicates)
        assertTrue(ticked.keepOther.isEmpty())
        assertEquals(plain.result, ticked.result)
        assertEquals(listOf(PIN), ticked.result!!.customFields)
    }

    // ---- History ----

    @Test fun a_tick_changes_no_history() {
        val p = plan(
            entry("s", title = "GitHub", username = "ann", password = "pw-1", url = "https://github.com"),
            entry("a", title = "GitHub work", password = "pw-2", url = "https://gitlab.com"),
            survivorHistory = 20,
            absorbedHistory = 1,
        )
        for (title in Side.entries) {
            for (signIn in Side.entries) {
                val answers = CombineChoices().withTitle(title).withSignIn(p, signIn).withWebsite(websiteOf(signIn))
                val label = "title $title, sign-in $signIn"
                val plain = resolve(p, answers)
                val ticked = resolve(p, answers.tickAll(), EVERY_LABEL)
                assertNotNull(label, ticked.result)
                assertEquals(label, plain.survivorBefore, ticked.survivorBefore)
                assertEquals(label, plain.absorbedBefore, ticked.absorbedBefore)
                assertEquals(label, plain.droppedHistoryRows, ticked.droppedHistoryRows)
                // A label still to set holds the result back but counts the same history rows.
                assertEquals(label, plain.droppedHistoryRows, resolve(p, answers.tickAll()).droppedHistoryRows)
            }
        }
        // Keeping all of this entry: only the other entry's values go to history, in one new row.
        val own = CombineChoices().withSignIn(p, Side.SURVIVOR).withWebsite(WebsiteChoice.SURVIVOR).tickAll()
        val kept = resolve(p, own, EVERY_LABEL)
        assertNull(kept.survivorBefore)
        assertEquals("pw-2", kept.absorbedBefore?.password)
        assertEquals(2, kept.droppedHistoryRows)
        val unlabelled = resolve(p, own)
        assertNull(unlabelled.result)
        assertNull("no history rows without a result", unlabelled.absorbedBefore)
        assertEquals(2, unlabelled.droppedHistoryRows)
    }

    // ---- The label rule ----

    @Test fun a_label_must_not_be_blank() {
        for (blank in listOf("", "   ", "\t", "\n", " \r\n ", "\u2028", "\u0085")) {
            for (field in KeptField.entries) {
                assertEquals("$field ${blank.map { it.code }}", KeptLabelProblem.BLANK, field.labelProblem(blank))
            }
        }
    }

    @Test fun a_label_must_not_be_the_fields_own_name_in_any_letter_case() {
        assertEquals(listOf("Title", "Username", "Password", "Website"), KeptField.entries.map { it.startLabel })
        KeptField.entries.forEach { assertEquals("$it", KeptLabelProblem.OWN_NAME, it.labelProblem(it.startLabel)) }
        val ownNames = mapOf(
            KeptField.TITLE to listOf("title", " TITLE ", "\tTiTlE\n"),
            KeptField.USERNAME to listOf("username", " USERNAME"),
            KeptField.PASSWORD to listOf("PASSWORD", "password\u2029"),
            KeptField.WEBSITE to listOf("website ", "WEBSITE", "URL", "url", " Url\r\n"),
        )
        ownNames.forEach { (field, labels) ->
            labels.forEach { assertEquals("$field \"$it\"", KeptLabelProblem.OWN_NAME, field.labelProblem(it)) }
        }
    }

    @Test fun any_other_label_is_accepted() {
        assertNull(KeptField.TITLE.labelProblem("Old title"))
        assertNull("another field's own name", KeptField.TITLE.labelProblem("Password"))
        assertNull("only the website goes by URL", KeptField.TITLE.labelProblem("URL"))
        assertNull(KeptField.USERNAME.labelProblem("Title"))
        assertNull(KeptField.PASSWORD.labelProblem("Passwords"))
        assertNull("a line break inside becomes a space", KeptField.PASSWORD.labelProblem("Pass\nword"))
        assertNull(KeptField.WEBSITE.labelProblem("Web site"))
        assertNull("no length limit", KeptField.WEBSITE.labelProblem("x".repeat(10_000)))
    }

    @Test fun a_label_another_custom_field_already_uses_is_accepted() {
        val p = plan(entry("s", title = "GitHub", fields = listOf(PIN)), entry("a", title = "GitHub work"))
        val keep = CombineChoices().withKeepOther(KeepOtherQuestion.TITLE, true)
        assertEquals(
            listOf(PIN, CustomField("PIN", "GitHub work", false)),
            resolve(p, keep, mapOf(KeptField.TITLE to "PIN")).result!!.customFields,
        )
    }

    @Test fun a_label_is_saved_on_one_line_and_trimmed() {
        val p = plan(entry("s", title = "GitHub"), entry("a", title = "GitHub work"))
        val keep = CombineChoices().withKeepOther(KeepOtherQuestion.TITLE, true)
        assertEquals("Old title", resolve(p, keep, mapOf(KeptField.TITLE to "  Old\r\ntitle\u2028 ")).result!!.customFields.single().key)
        assertEquals("Old work title", resolve(p, keep, mapOf(KeptField.TITLE to "\tOld\nwork\u0085title")).result!!.customFields.single().key)
    }

    @Test fun every_ticked_field_needs_a_new_label_before_there_is_a_result() {
        val p = plan(entry("s", username = "ann", password = "pw-1"), entry("a", password = "pw-2"))
        val keep = CombineChoices().withSignIn(p, Side.ABSORBED).withKeepOther(KeepOtherQuestion.SIGN_IN, true)

        val none = resolve(p, keep)
        assertEquals(0, none.openDecisions)
        assertEquals(2, none.labelsToSet)
        assertNull(none.result)
        val one = resolve(p, keep, mapOf(KeptField.USERNAME to "Old username", KeptField.PASSWORD to " PASSWORD "))
        assertEquals(1, one.labelsToSet)
        assertNull(one.result)
        val both = resolve(p, keep, mapOf(KeptField.USERNAME to "Old username", KeptField.PASSWORD to "Old password"))
        assertEquals(0, both.labelsToSet)
        assertNotNull(both.result)

        val unticked = resolve(p, keep.withKeepOther(KeepOtherQuestion.SIGN_IN, false))
        assertEquals("an unticked box needs no label", 0, unticked.labelsToSet)
        assertNotNull(unticked.result)
    }

    @Test fun a_label_to_set_is_counted_beside_an_open_question() {
        val p = plan(entry("s", title = "GitHub", username = "ann", password = "pw-1"), entry("a", title = "GitHub work", username = "ann", password = "pw-2"))
        val r = resolve(p, CombineChoices().withKeepOther(KeepOtherQuestion.TITLE, true))
        assertEquals(1, r.openDecisions)
        assertEquals(1, r.labelsToSet)
        assertFalse(r.keptFieldsDontFit)
        assertNull(r.result)
    }

    // ---- Room in one entry ----

    @Test fun a_box_without_room_does_not_fit_and_holds_the_result_back_while_ticked() {
        val full = plan(entry("s", title = "GitHub", fields = fields("s", 10)), entry("a", title = "GitHub work", fields = fields("a", 10)))
        val open = resolve(full, CombineChoices())
        assertFalse(open.keepOther.getValue(KeepOtherQuestion.TITLE).fits)
        assertFalse(open.keptFieldsDontFit)
        assertEquals(CustomField.MAX_FIELDS, open.result!!.customFields.size)
        val ticked = resolve(full, CombineChoices().withKeepOther(KeepOtherQuestion.TITLE, true), EVERY_LABEL)
        assertTrue(ticked.keptFieldsDontFit)
        assertNull(ticked.result)

        val roomForOne = plan(entry("s", title = "GitHub", fields = fields("s", 10)), entry("a", title = "GitHub work", fields = fields("a", 9)))
        val one = resolve(roomForOne, CombineChoices().withKeepOther(KeepOtherQuestion.TITLE, true), EVERY_LABEL)
        assertTrue(one.keepOther.getValue(KeepOtherQuestion.TITLE).fits)
        assertFalse(one.keptFieldsDontFit)
        assertEquals(CustomField.MAX_FIELDS, one.result!!.customFields.size)
    }

    @Test fun ticked_boxes_share_the_room() {
        // 19 fields leave room for one more: the other title or the other username, not both.
        val p = plan(entry("s", title = "GitHub", username = "ann", fields = fields("s", 19)), entry("a", title = "GitHub work", username = "bob"))
        val answered = CombineChoices().withSignIn(p, Side.SURVIVOR)
        assertTrue(resolve(p, answered).keepOther.values.all { it.fits })

        val title = resolve(p, answered.withKeepOther(KeepOtherQuestion.TITLE, true), EVERY_LABEL)
        assertTrue(title.keepOther.getValue(KeepOtherQuestion.TITLE).fits)
        assertFalse(title.keepOther.getValue(KeepOtherQuestion.SIGN_IN).fits)
        assertEquals(CustomField.MAX_FIELDS, title.result!!.customFields.size)

        val both = resolve(p, answered.withKeepOther(KeepOtherQuestion.TITLE, true).withKeepOther(KeepOtherQuestion.SIGN_IN, true), EVERY_LABEL)
        assertFalse(both.keepOther.getValue(KeepOtherQuestion.TITLE).fits)
        assertFalse(both.keepOther.getValue(KeepOtherQuestion.SIGN_IN).fits)
        assertTrue(both.keptFieldsDontFit)
        assertNull(both.result)

        val username = resolve(p, answered.withKeepOther(KeepOtherQuestion.SIGN_IN, true), EVERY_LABEL)
        assertTrue(username.keepOther.getValue(KeepOtherQuestion.SIGN_IN).fits)
        assertFalse(username.keepOther.getValue(KeepOtherQuestion.TITLE).fits)
        assertEquals(CustomField("Old username", "bob", false), username.result!!.customFields.last())
    }

    @Test fun an_answer_that_needs_a_second_field_blocks_until_a_box_is_unticked() {
        // 18 fields leave room for two more. Keeping this entry's pair keeps one other value; keeping the other pair, two.
        val p = plan(
            entry("s", title = "GitHub", username = "ann", password = "pw-1", fields = fields("s", 18)),
            entry("a", title = "GitHub work", password = "pw-2"),
        )
        val ticks = CombineChoices().withKeepOther(KeepOtherQuestion.TITLE, true).withKeepOther(KeepOtherQuestion.SIGN_IN, true)
        assertEquals(CustomField.MAX_FIELDS, resolve(p, ticks.withSignIn(p, Side.SURVIVOR), EVERY_LABEL).result!!.customFields.size)

        val other = resolve(p, ticks.withSignIn(p, Side.SURVIVOR).withSignIn(p, Side.ABSORBED), EVERY_LABEL)
        assertEquals(listOf(KeptField.USERNAME, KeptField.PASSWORD), other.keepOther.getValue(KeepOtherQuestion.SIGN_IN).fields)
        assertTrue("the ticks stay", other.keepOther.values.all { it.ticked })
        assertFalse(other.keepOther.getValue(KeepOtherQuestion.SIGN_IN).fits)
        assertFalse(other.keepOther.getValue(KeepOtherQuestion.TITLE).fits)
        assertEquals(0, other.openDecisions)
        assertTrue(other.keptFieldsDontFit)
        assertNull(other.result)

        val unticked = resolve(p, ticks.withSignIn(p, Side.ABSORBED).withKeepOther(KeepOtherQuestion.TITLE, false), EVERY_LABEL)
        assertTrue(unticked.keepOther.getValue(KeepOtherQuestion.SIGN_IN).fits)
        assertFalse(unticked.keptFieldsDontFit)
        assertEquals(CustomField.MAX_FIELDS, unticked.result!!.customFields.size)
    }

    @Test fun resolve_never_returns_more_than_twenty_custom_fields() {
        val tickSets = (0 until 8).map { bits -> KeepOtherQuestion.entries.filter { bits and (1 shl it.ordinal) != 0 }.toSet() }
        for (planFields in 0..CustomField.MAX_FIELDS + 1) {
            val p = plan(
                entry("s", title = "GitHub", username = "ann", password = "pw-1", url = "https://github.com", fields = fields("s", planFields)),
                entry("a", title = "GitHub work", password = "pw-2", url = "https://gitlab.com"),
            )
            for (title in Side.entries) {
                for (signIn in Side.entries) {
                    for (ticks in tickSets) {
                        val answers = CombineChoices().withTitle(title).withSignIn(p, signIn).withWebsite(websiteOf(signIn))
                        val r = resolve(p, ticks.fold(answers) { choices, question -> choices.withKeepOther(question, true) }, EVERY_LABEL)
                        val label = "plan $planFields, title $title, sign-in $signIn, ticks $ticks"
                        val added = ticks.sumOf { r.keepOther.getValue(it).fields.size }
                        val fits = planFields + added <= CustomField.MAX_FIELDS
                        r.result?.let { assertTrue(label, it.customFields.size <= CustomField.MAX_FIELDS) }
                        assertEquals(label, fits, r.result != null)
                        assertEquals(label, !fits && ticks.isNotEmpty(), r.keptFieldsDontFit)
                        r.keepOther.values.forEach { offer ->
                            // Ticked, a box fits when every ticked box fits; unticked, when it still would once ticked.
                            val wouldAdd = if (offer.ticked) added else added + offer.fields.size
                            assertEquals("$label, ${offer.question}", planFields + wouldAdd <= CustomField.MAX_FIELDS, offer.fits)
                            assertEquals("$label, ${offer.question}", offer.question.fields.filter { it in offer.fields }, offer.fields)
                        }
                    }
                }
            }
        }
    }

    // ---- Helpers ----

    private fun CombineChoices.tickAll(): CombineChoices =
        KeepOtherQuestion.entries.fold(this) { choices, question -> choices.withKeepOther(question, true) }

    /** The website each sign-in was saved with in these tests, so keeping both asks for no confirmation. */
    private fun websiteOf(signIn: Side): WebsiteChoice = if (signIn == Side.SURVIVOR) WebsiteChoice.SURVIVOR else WebsiteChoice.ABSORBED

    private fun fields(prefix: String, count: Int) = (1..count).map { CustomField("$prefix$it", "v", false) }

    private fun plan(
        s: Credential,
        a: Credential,
        survivorHistory: Int = 0,
        absorbedHistory: Int = 0,
    ): CombinePlan = planCombine(
        CombineSource(
            survivor = s,
            absorbed = a,
            survivorPasskeys = emptyList(),
            absorbedPasskeys = emptyList(),
            survivorHistoryCount = survivorHistory,
            absorbedHistoryCount = absorbedHistory,
            survivorHistoryPasswords = emptySet(),
            absorbedHistoryPasswords = emptySet(),
            revision = object : EntryRevision {},
        ),
        recycleBinEnabled = true,
    )

    private fun entry(
        id: String,
        title: String = "GitHub",
        username: String = "",
        password: String = "",
        url: String = "",
        otp: OtpParams? = null,
        fields: List<CustomField> = emptyList(),
    ) = Credential(
        id = id,
        title = title,
        username = username,
        password = password,
        url = url,
        notes = "",
        otpParams = otp,
        tags = emptyList(),
        customFields = fields,
        createdAt = 10L,
        updatedAt = 20L,
    )

    private companion object {
        val TOTP = OtpParams(OtpType.TOTP, "JBSWY3DPEHPK3PXP")
        val OTHER_TOTP = OtpParams(OtpType.TOTP, "GEZDGNBVGY3TQOJQ")
        val PIN = CustomField("PIN", "1234", false)
        val RECOVERY = CustomField("Recovery", "abc", true)
        val EVERY_LABEL = mapOf(
            KeptField.TITLE to "Old title",
            KeptField.USERNAME to "Old username",
            KeptField.PASSWORD to "Old password",
            KeptField.WEBSITE to "Old website",
        )
    }
}
