package com.roufsyed.onekey.core.domain.combine

import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialHistoryEntry
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.usecase.newlyBindsPassword
import com.roufsyed.onekey.core.domain.usecase.siteOf

/**
 * The user's answers on the review. They name sides and questions, never
 * values, so a view model can keep them while the vault is locked. On a new
 * plan they mean the same only when neither entry changed (equal revisions).
 * After a change, clear the website answer and the confirmation when either
 * entry's password or website changed: they were given for one password on
 * one website. Clear a tick when the values of its question changed. Change
 * them through the `with` functions, which reset what a change makes stale.
 */
data class CombineChoices(
    /** The survivor's title is preselected. */
    val title: Side = Side.SURVIVOR,
    val signIn: Side? = null,
    val website: WebsiteChoice? = null,
    val twoFa: Side? = null,
    /** The sign-in and website the user confirmed [SiteConsent] for. It counts only while both are still chosen. */
    val confirmedSite: ConfirmedSite? = null,
    /**
     * The questions whose value not chosen is also kept, as a custom field. A
     * tick stays when its answer changes, and keeps something only while its
     * question has an offer ([CombineResolution.keepOther]).
     */
    val keepOther: Set<KeepOtherQuestion> = emptySet(),
) {
    fun withTitle(side: Side): CombineChoices = copy(title = side)

    /**
     * Another sign-in can make the password new to a website, or stop it
     * being new. A confirmation starts unticked again; when only one entry
     * has a website, its question starts unselected whenever it appears.
     */
    fun withSignIn(plan: CombinePlan, side: Side): CombineChoices =
        if (side == signIn) {
            this
        } else {
            copy(
                signIn = side,
                website = if (plan.website is WebsitePlan.OneSide) null else website,
                confirmedSite = null,
            )
        }

    fun withWebsite(choice: WebsiteChoice): CombineChoices =
        if (choice == website) this else copy(website = choice, confirmedSite = null)

    fun withTwoFa(side: Side): CombineChoices = copy(twoFa = side)

    fun withSiteConfirmed(confirmed: Boolean): CombineChoices =
        copy(confirmedSite = website?.takeIf { confirmed }?.let { ConfirmedSite(signIn, it) })

    fun withKeepOther(question: KeepOtherQuestion, keep: Boolean): CombineChoices =
        copy(keepOther = if (keep) keepOther + question else keepOther - question)
}

/** The sign-in and website a [SiteConsent] was ticked for. */
data class ConfirmedSite(val signIn: Side?, val website: WebsiteChoice)

/** A [CombinePlan] with the user's current [CombineChoices] applied. */
class CombineResolution internal constructor(
    /** The combined entry's title. */
    val title: String,
    /** The website question for the current sign-in, if it has one. */
    val websiteDecision: WebsiteDecision?,
    /** Whether the website needs a question depends on the sign-in, which is not chosen yet. */
    val websiteWaitsForSignIn: Boolean,
    /** The confirmation the chosen website needs, ticked or not. */
    val siteConsent: SiteConsent?,
    val siteConfirmed: Boolean,
    /** The "Added automatically" lines, in the review's order. */
    val additions: List<CombineAddition>,
    /** Questions on the review that have no answer yet. */
    val openDecisions: Int,
    /**
     * The entries hold the same username, password, website (the same site
     * counts) and 2FA, and the combine asks nothing and adds nothing. The
     * history still changes: the absorbed entry's rows move over, a website
     * written differently is kept there, and [droppedHistoryRows] applies.
     */
    val exactDuplicates: Boolean,
    /**
     * What each question can also keep as a custom field now, in the review's
     * order. A question is in it only while it is on the review, has an answer
     * and has a value to keep ([KeepOtherOffer]).
     */
    val keepOther: Map<KeepOtherQuestion, KeepOtherOffer>,
    /** A ticked box doesn't fit: the ticked boxes add more custom fields than the entry has room for. */
    val keptFieldsDontFit: Boolean,
    /** Fields of ticked boxes whose label the rule still refuses ([KeptField.labelProblem]). */
    val labelsToSet: Int,
    /**
     * The combined entry; null while a question is open, the confirmation is
     * unticked, a blocker stands, a ticked box doesn't fit or a label is still
     * to set. The values kept as custom fields follow the plan's fields.
     */
    val result: Credential?,
    /** The survivor as it was, for its history, when the combine changes its title, username, password or website. */
    val survivorBefore: Credential?,
    /** The absorbed entry, for the survivor's history, when it has a title, username, password or website the result doesn't keep. */
    val absorbedBefore: Credential?,
    /**
     * Old history rows removed by the trim to the newest
     * [CredentialHistoryEntry.MAX_PER_ENTRY]. While a question is open it
     * counts both rows the combine may add.
     */
    val droppedHistoryRows: Int,
)

/**
 * Applies [choices] to [plan]: the values that follow, what is still open, and
 * the combined entry once nothing is. [labels] are the labels typed for the
 * values the ticks keep as custom fields.
 */
fun resolve(plan: CombinePlan, choices: CombineChoices, labels: Map<KeptField, String> = emptyMap()): CombineResolution {
    val s = plan.survivor
    val a = plan.absorbed
    val title = if (plan.titleDecision != null && choices.title == Side.ABSORBED) a.title else plan.autoTitle
    val signIn = plan.autoSignIn ?: plan.signInDecision?.let { decision ->
        choices.signIn?.let { side ->
            val option = decision.option(side)
            SignInValues(option.username, option.password, passwordFrom = side.takeIf { option.password.isNotEmpty() })
        }
    }
    val website = resolveWebsite(plan, signIn, choices.website)
    val siteConfirmed = website.consent != null &&
        choices.confirmedSite != null && choices.confirmedSite == choices.website?.let { ConfirmedSite(choices.signIn, it) }
    val twoFaDecision = plan.twoFaDecision
    val otp: OtpParams? = if (twoFaDecision == null) {
        plan.autoOtp
    } else {
        choices.twoFa?.let(twoFaDecision::option)?.takeIf { it.selectable }?.params
    }
    val openDecisions = listOf(
        signIn == null,
        website.decision != null && website.url == null,
        twoFaDecision != null && otp == null,
    ).count { it }
    val additions = plan.additionsBeforeWebsite + listOfNotNull(website.addition) + plan.additionsAfterWebsite

    val ready = openDecisions == 0 && (website.consent == null || siteConfirmed) && plan.blockers.isEmpty()
    // The combined entry the answers make, before any value kept as a custom field.
    val answered = if (ready && signIn != null && website.url != null) {
        s.copy(
            title = title,
            username = signIn.username,
            password = signIn.password,
            url = website.url,
            notes = plan.notes,
            otpParams = otp,
            tags = plan.tags,
            customFields = plan.customFields,
            isFavorite = s.isFavorite || a.isFavorite,
            accessedAt = listOfNotNull(s.accessedAt, a.accessedAt).maxOrNull(),
            deletedAt = null,
        )
    } else {
        null
    }
    val survivorBefore = answered?.let { combined -> s.takeIf { changesTracked(it, combined) }?.forHistory() }
    val absorbedBefore = answered?.let { combined -> a.takeIf { addsTracked(it, combined) }?.forHistory() }
    val newRows = if (answered == null) 2 else listOfNotNull(survivorBefore, absorbedBefore).size
    val dropped = plan.source.survivorHistoryCount + plan.source.absorbedHistoryCount + newRows -
        CredentialHistoryEntry.MAX_PER_ENTRY
    // Values kept as custom fields change no history, so they are checked
    // after everything else and only hold the result back.
    val kept = keepOthers(plan, choices, labels)
    val result = answered?.takeIf { !kept.dontFit && kept.labelsToSet == 0 }
        ?.let { it.copy(customFields = it.customFields + kept.fields) }

    return CombineResolution(
        title = title,
        websiteDecision = website.decision,
        websiteWaitsForSignIn = website.waitsForSignIn,
        siteConsent = website.consent,
        siteConfirmed = siteConfirmed,
        additions = additions,
        openDecisions = openDecisions,
        // Both entries have 2FA or neither does; when both do, no 2FA question means it is one setup.
        exactDuplicates = s.username.sameText(a.username) && s.password == a.password &&
            plan.website is WebsitePlan.Settled && (s.otpParams == null) == (a.otpParams == null) &&
            plan.blockers.isEmpty() && plan.titleDecision == null && plan.twoFaDecision == null &&
            additions.all { it is CombineAddition.SameTwoFaKept },
        keepOther = kept.offers.associateBy { it.question },
        keptFieldsDontFit = kept.dontFit,
        labelsToSet = kept.labelsToSet,
        result = result,
        // History goes with the result, so a commit gets both or neither.
        survivorBefore = survivorBefore.takeIf { result != null },
        absorbedBefore = absorbedBefore.takeIf { result != null },
        droppedHistoryRows = dropped.coerceAtLeast(0),
    )
}

private class WebsiteResolution(
    /** Null while the website is open. */
    val url: String?,
    val decision: WebsiteDecision? = null,
    val waitsForSignIn: Boolean = false,
    val consent: SiteConsent? = null,
    val addition: CombineAddition? = null,
)

/**
 * The website with the current sign-in. A password never reaches a website
 * it was not saved with unless the user says so: when one entry has no
 * website, keeping the other's becomes a question, and when the entries have
 * different websites, choosing one needs a confirmation ([newlyBindsPassword]).
 */
private fun resolveWebsite(plan: CombinePlan, signIn: SignInValues?, choice: WebsiteChoice?): WebsiteResolution {
    val inputs = listOf(plan.survivor, plan.absorbed)
    return when (val website = plan.website) {
        is WebsitePlan.Settled -> WebsiteResolution(website.url)
        is WebsitePlan.OneSide -> when {
            // While the sign-in is open, wait only if one of its options would make this a question.
            signIn == null && plan.signInDecision.let { decision ->
                decision != null && listOf(decision.survivor, decision.absorbed).any {
                    newlyBindsPassword(it.password, website.url, inputs)
                }
            } -> WebsiteResolution(url = null, waitsForSignIn = true)
            signIn != null && newlyBindsPassword(signIn.password, website.url, inputs) -> {
                val keep = website.side.asWebsiteChoice()
                WebsiteResolution(
                    url = when (choice) {
                        keep -> website.url
                        WebsiteChoice.NONE -> ""
                        else -> null
                    },
                    decision = WebsiteDecision(
                        WebsiteDecisionKind.NEW_FOR_PASSWORD,
                        listOf(websiteOption(keep, website.url), websiteOption(WebsiteChoice.NONE, "")),
                    ),
                )
            }
            else -> WebsiteResolution(
                url = website.url,
                addition = if (website.side == Side.ABSORBED) {
                    val site = siteOf(website.url)
                    CombineAddition.WebsiteFromOther(website.url, host = site?.second, app = site?.first == true)
                } else {
                    null
                },
            )
        }
        WebsitePlan.Different -> {
            val url = when (choice) {
                WebsiteChoice.SURVIVOR -> plan.survivor.url
                WebsiteChoice.ABSORBED -> plan.absorbed.url
                else -> null
            }
            val consent = if (url != null && signIn != null && newlyBindsPassword(signIn.password, url, inputs)) {
                val site = siteOf(url)
                val savedFor = signIn.passwordFrom?.let { siteOf(plan.entry(it).url) }
                site?.let { SiteConsent(host = it.second, app = it.first, savedForHost = savedFor?.second, savedForApp = savedFor?.first == true) }
            } else {
                null
            }
            WebsiteResolution(
                url = url,
                decision = WebsiteDecision(
                    WebsiteDecisionKind.DIFFERENT,
                    listOf(websiteOption(WebsiteChoice.SURVIVOR, plan.survivor.url), websiteOption(WebsiteChoice.ABSORBED, plan.absorbed.url)),
                ),
                consent = consent,
            )
        }
    }
}

private fun Side.asWebsiteChoice(): WebsiteChoice = if (this == Side.SURVIVOR) WebsiteChoice.SURVIVOR else WebsiteChoice.ABSORBED

private fun websiteOption(choice: WebsiteChoice, url: String): WebsiteOption {
    val site = siteOf(url)
    return WebsiteOption(choice, url, host = site?.second, app = site?.first == true)
}

/** The entry's title, username, password or website differs from [combined]'s. */
private fun changesTracked(entry: Credential, combined: Credential): Boolean =
    !entry.title.sameText(combined.title) || !entry.username.sameText(combined.username) ||
        entry.password != combined.password || !entry.url.sameText(combined.url)

/** The entry has a title, username, password or website that [combined] doesn't keep. */
private fun addsTracked(entry: Credential, combined: Credential): Boolean =
    (entry.title.isNotBlank() && !entry.title.sameText(combined.title)) ||
        (entry.username.isNotBlank() && !entry.username.sameText(combined.username)) ||
        (entry.password.isNotEmpty() && entry.password != combined.password) ||
        (entry.url.isNotBlank() && !entry.url.sameText(combined.url))

/** History stores a website only when it has one: a website of only spaces is stored as none. */
private fun Credential.forHistory(): Credential = if (url.isBlank() && url.isNotEmpty()) copy(url = "") else this
