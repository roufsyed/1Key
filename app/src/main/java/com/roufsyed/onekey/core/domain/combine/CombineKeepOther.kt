package com.roufsyed.onekey.core.domain.combine

import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.usecase.asSavedName

/**
 * A question on the review whose value not chosen can also be kept, as a new
 * custom field with a label the user sets. Never 2FA: an entry keeps one 2FA.
 * The website only on the question for two different websites.
 */
enum class KeepOtherQuestion(
    /** The fields this question can add, in the order it adds them. Which of them it adds depends on the answer. */
    val fields: List<KeptField>,
) {
    TITLE(listOf(KeptField.TITLE)),

    /** A username, a password, or for a sign-in chosen as a pair, each value of the other pair the kept one doesn't hold. */
    SIGN_IN(listOf(KeptField.USERNAME, KeptField.PASSWORD)),

    WEBSITE(listOf(KeptField.WEBSITE)),
}

/**
 * A value of the entry not chosen, kept as a custom field. Its label starts
 * as the field's own name, which [labelProblem] refuses, so the user always
 * sets one. A password is kept masked.
 */
enum class KeptField(
    val isSensitive: Boolean,
    /** The names the field already goes by: the review's word, and for the website also the entry screen's. */
    private val ownNames: List<String>,
) {
    TITLE(isSensitive = false, ownNames = listOf("Title")),
    USERNAME(isSensitive = false, ownNames = listOf("Username")),
    PASSWORD(isSensitive = true, ownNames = listOf("Password")),
    WEBSITE(isSensitive = false, ownNames = listOf("Website", "URL")),
    ;

    /** What the label box starts with: the field's own name. */
    val startLabel: String get() = ownNames.first()

    /**
     * Why [label] can't be this field's label yet; null when it can. The
     * label is judged as it is saved, on one line and trimmed: it must not be
     * blank or one of the field's own names, ignoring letter case. Any other
     * label is accepted, even one another custom field has or another field's
     * own name.
     */
    fun labelProblem(label: String): KeptLabelProblem? {
        val saved = label.asSavedName()
        return when {
            saved.isEmpty() -> KeptLabelProblem.BLANK
            ownNames.any { it.equals(saved, ignoreCase = true) } -> KeptLabelProblem.OWN_NAME
            else -> null
        }
    }
}

/** Why a label can't be a [KeptField]'s label yet. */
enum class KeptLabelProblem {
    /** Nothing is left once the label is on one line and trimmed. */
    BLANK,

    /** The label is the field's own name, such as "Title" for a title. */
    OWN_NAME,
}

/**
 * What [question] can also keep now, and its tick. A question has an offer
 * only while it has an answer and the entry not chosen holds a value to keep:
 * never a blank one, which a custom field drops on save
 * ([CustomField.pruneBlank]), nor one the kept sign-in already holds.
 */
class KeepOtherOffer internal constructor(
    val question: KeepOtherQuestion,
    /** The values the tick keeps, exactly as stored, in the order their fields are added. Never empty. */
    internal val values: List<OtherValue>,
    val ticked: Boolean,
    /**
     * Its fields fit in the room that the plan's custom fields and the other
     * ticked boxes leave in one entry ([CustomField.MAX_FIELDS]). While a
     * ticked box doesn't fit, the combine has no result
     * ([CombineResolution.keptFieldsDontFit]).
     */
    val fits: Boolean,
) {
    /** The custom fields the tick adds, one per value, in order. */
    val fields: List<KeptField> = values.map { it.field }
}

/** A value of the entry not chosen, exactly as stored, and the field that keeps it. */
internal class OtherValue(val field: KeptField, val value: String)

/** Every offer with the current choices, and what the ticked ones add to the combined entry. */
internal class KeptOthers(
    /** The offers of the questions that have one now, in the review's order. */
    val offers: List<KeepOtherOffer>,
    /** The custom fields the ticked offers add, in the order of [offers], with their labels as saved. */
    val fields: List<CustomField>,
    /** A ticked offer doesn't fit. */
    val dontFit: Boolean,
    /** The fields of ticked offers whose label the rule still refuses ([KeptField.labelProblem]). */
    val labelsToSet: Int,
)

/**
 * Applies the ticks in [choices] to [plan], with the [labels] the user typed.
 * A field without a typed label still has its start label, which the rule
 * refuses.
 */
internal fun keepOthers(plan: CombinePlan, choices: CombineChoices, labels: Map<KeptField, String>): KeptOthers {
    val keepable = KeepOtherQuestion.entries.mapNotNull { question ->
        otherValues(plan, choices, question).takeIf { it.isNotEmpty() }?.let { question to it }
    }
    val ticked = keepable.filter { (question, _) -> question in choices.keepOther }
    val tickedFields = ticked.sumOf { (_, values) -> values.size }
    val room = CustomField.MAX_FIELDS - plan.customFields.size
    val offers = keepable.map { (question, values) ->
        val isTicked = question in choices.keepOther
        // A box has the room the plan's fields and every other ticked box leave.
        val othersTicked = tickedFields - if (isTicked) values.size else 0
        KeepOtherOffer(question, values, isTicked, fits = values.size <= room - othersTicked)
    }
    val kept = ticked.flatMap { (_, values) -> values }
    fun labelOf(field: KeptField): String = labels[field] ?: field.startLabel
    return KeptOthers(
        offers = offers,
        fields = kept.map { CustomField(key = labelOf(it.field).asSavedName(), value = it.value, isSensitive = it.field.isSensitive) },
        dontFit = offers.any { it.ticked && !it.fits },
        labelsToSet = kept.count { it.field.labelProblem(labelOf(it.field)) != null },
    )
}

/** What [question] keeps of the entry not chosen with the current answer; empty without an answer. */
private fun otherValues(plan: CombinePlan, choices: CombineChoices, question: KeepOtherQuestion): List<OtherValue> =
    when (question) {
        KeepOtherQuestion.TITLE -> plan.titleDecision?.let { decision ->
            val other = if (choices.title == Side.SURVIVOR) decision.absorbedTitle else decision.survivorTitle
            listOfNotNull(otherValue(KeptField.TITLE, other))
        }
        KeepOtherQuestion.SIGN_IN -> plan.signInDecision?.let { decision ->
            choices.signIn?.let { side -> otherSignIn(decision, side) }
        }
        KeepOtherQuestion.WEBSITE -> if (plan.website is WebsitePlan.Different) {
            when (choices.website) {
                WebsiteChoice.SURVIVOR -> listOfNotNull(otherValue(KeptField.WEBSITE, plan.absorbed.url))
                WebsiteChoice.ABSORBED -> listOfNotNull(otherValue(KeptField.WEBSITE, plan.survivor.url))
                WebsiteChoice.NONE, null -> null
            }
        } else {
            null
        }
    }.orEmpty()

/**
 * The other sign-in's username or password, as the question asks for it.
 * A sign-in chosen as a pair keeps the other pair together: each of its two
 * values the kept pair doesn't already hold, the username first.
 */
private fun otherSignIn(decision: SignInDecision, chosen: Side): List<OtherValue> {
    val kept = decision.option(chosen)
    val other = decision.option(chosen.other)
    val username = otherValue(KeptField.USERNAME, other.username)?.takeIf { !other.username.sameText(kept.username) }
    val password = otherValue(KeptField.PASSWORD, other.password)?.takeIf { other.password != kept.password }
    return when (decision.kind) {
        SignInDecisionKind.USERNAME -> listOfNotNull(username)
        SignInDecisionKind.PASSWORD -> listOfNotNull(password)
        SignInDecisionKind.PAIR -> listOfNotNull(username, password)
    }
}

/** [value] kept as [field]; null for a blank value, which a custom field drops on save ([CustomField.pruneBlank]). */
private fun otherValue(field: KeptField, value: String): OtherValue? = if (value.isBlank()) null else OtherValue(field, value)
