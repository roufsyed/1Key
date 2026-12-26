package com.roufsyed.onekey.core.domain.combine

import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialHistoryEntry
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.usecase.siteOf

/**
 * The one entry a combine saves, as the preview shows it, and what else the
 * combine does. [previewCombine] makes it from the resolution Combine saves
 * from ([resolve] on the plan, the answers and the labels), so it shows what
 * Combine saves. It never holds a password, notes, a custom field's value, a
 * 2FA setup key or a code. It does hold titles, usernames and sites, so keep
 * it no longer than the plan it was made from.
 */
class CombinePreview internal constructor(
    /** The combined entry's title. A combine always has one. */
    val title: PreviewValue<String>,
    /** Null when neither entry has a username. */
    val username: PreviewOptional<String>?,
    /** Null when neither entry has a password. */
    val password: PreviewPassword?,
    /** The site autofill reads from the combined entry's address; null when neither entry has a website. */
    val website: PreviewOptional<PreviewSite>?,
    /** The kind of code the combined entry's 2FA makes; null when it has no 2FA. */
    val twoFa: PreviewValue<PreviewCodeKind>?,
    /** What the combined entry's notes are; null when it has none. */
    val notes: PreviewValue<PreviewNotes>?,
    /** The combined entry's categories, in order; null when it has none. */
    val categories: PreviewValue<List<String>>?,
    /** The combined entry's custom fields by label, never by value, in order. A blank label is a field without one. */
    val customFields: List<PreviewValue<String>>,
    /**
     * The passkeys of both entries, which the combined entry holds: this
     * entry's, then the other entry's. Like every passkey list, they leave out
     * one that cannot be decrypted, which still moves ([CombineSource.survivorPasskeys]).
     */
    val passkeys: List<PreviewValue<PreviewPasskey>>,
    /** What keeping the chosen 2FA does to the other one; null when there was no 2FA question. */
    val twoFaLoss: TwoFaLoss?,
    /** What the combine does to this entry's history; null when it adds, moves and removes no row. */
    val history: PreviewHistory?,
)

/** The entry a value of the combined entry came from. */
enum class PreviewSource {
    /** This entry, the one the combine keeps ([Side.SURVIVOR]). */
    SURVIVOR,

    /** The other entry ([Side.ABSORBED]). */
    ABSORBED,

    /** Both entries held the value. */
    BOTH,
}

/** A value of the combined entry and the entry it came from. */
data class PreviewValue<out T>(val value: T, val source: PreviewSource)

/**
 * A value that either entry may hold, which the preview lists whenever one
 * of them does. [kept] is the combined entry's value, or null when it keeps
 * none.
 */
data class PreviewOptional<out T>(val kept: PreviewValue<T>?)

/**
 * The password, which the preview never holds: only the entry the combined
 * entry's password came from, or null when it has none.
 */
data class PreviewPassword(val source: PreviewSource?)

/** A website as autofill reads it ([siteOf]), never the raw address, which can hide its real host. */
data class PreviewSite(
    /** The host autofill reads; null when it can't read the address. */
    val host: String?,
    /** The address names an Android app (`androidapp://`), not a website. */
    val app: Boolean,
)

/** The kind of code a 2FA setup makes, without its setup key. */
data class PreviewCodeKind(val type: OtpType, val digits: Int, val period: Long)

/** What the combined entry's notes are. The preview describes them and never shows them. */
enum class PreviewNotes {
    /** This entry's notes, then the other entry's. */
    JOINED,

    /** The other entry's notes; this entry had none. */
    OTHER,

    /** The notes both entries hold. */
    SAME,

    /** This entry's notes; the other entry had none. */
    THIS,
}

/** A passkey of the combined entry: its site and user name, nothing secret. */
data class PreviewPasskey(val rpId: String, val userName: String)

/** What the combine does to this entry's history. */
data class PreviewHistory(
    /** The rows the combine adds, each with the entry it keeps: this entry as it was, then the other entry. */
    val rows: List<PreviewValue<PreviewHistoryRow>>,
    /** The other entry's own history rows move to this entry. */
    val movesOtherHistory: Boolean,
    /** Old rows the trim to the newest [CredentialHistoryEntry.MAX_PER_ENTRY] removes. */
    val droppedRows: Int,
)

/** A row the combine adds to this entry's history, without its password. */
data class PreviewHistoryRow(
    val title: String,
    val username: String,
    /** Null when the row has no website. */
    val site: PreviewSite?,
)

/**
 * The preview of the entry [resolution] combines into, or null while it has
 * no result: a question is open, the confirmation is unticked, a blocker
 * stands, a ticked box doesn't fit or a label is still to set. [resolution]
 * must be what [resolve] gives for [plan], [choices] and the labels typed.
 * Every value is read from them and never worked out again. Each value is
 * tagged with the entry it came from: by the planner's comparisons where both
 * entries can hold it (text trimmed, a password exactly), else by the plan and
 * the answers.
 */
fun previewCombine(plan: CombinePlan, choices: CombineChoices, resolution: CombineResolution): CombinePreview? {
    val result = resolution.result ?: return null
    val s = plan.survivor
    val a = plan.absorbed
    return CombinePreview(
        title = PreviewValue(result.title, textSource(result.title, s.title, a.title)),
        username = usernameRow(result, s, a),
        password = passwordRow(result, s, a),
        website = websiteRow(result, s, a),
        twoFa = result.otpParams?.let { otp ->
            PreviewValue(PreviewCodeKind(otp.type, otp.digits, otp.period), twoFaSource(plan, choices, resolution.additions))
        },
        notes = result.notes.takeIf { it.isNotBlank() }?.let { notesOf(a, resolution.additions) },
        categories = categoriesRow(result, s, a),
        customFields = customFields(result, a, choices, resolution),
        passkeys = passkeys(plan.source),
        twoFaLoss = plan.twoFaDecision?.let { decision -> choices.twoFa?.let { decision.option(it).lossIfKept } },
        history = history(plan.source, resolution),
    )
}

private fun usernameRow(result: Credential, s: Credential, a: Credential): PreviewOptional<String>? {
    if (s.username.isBlank() && a.username.isBlank()) return null
    val kept = result.username.takeIf { it.isNotBlank() }
    return PreviewOptional(kept?.let { PreviewValue(it, textSource(it, s.username, a.username)) })
}

/** A password compares exactly, as the planner compares it. */
private fun passwordRow(result: Credential, s: Credential, a: Credential): PreviewPassword? {
    if (s.password.isEmpty() && a.password.isEmpty()) return null
    val kept = result.password.takeIf { it.isNotEmpty() }
    return PreviewPassword(kept?.let { sourceOf(inSurvivor = it == s.password, inAbsorbed = it == a.password) })
}

/**
 * The stored addresses compare as text, not as sites: one site written two
 * ways is two values, and history keeps the one not kept.
 */
private fun websiteRow(result: Credential, s: Credential, a: Credential): PreviewOptional<PreviewSite>? {
    if (s.url.isBlank() && a.url.isBlank()) return null
    val kept = previewSite(result.url)
    return PreviewOptional(kept?.let { PreviewValue(it, textSource(result.url, s.url, a.url)) })
}

/** Both entries when each holds a listed category, else the one that does. */
private fun categoriesRow(result: Credential, s: Credential, a: Credential): PreviewValue<List<String>>? {
    val tags = result.tags.takeIf { it.isNotEmpty() } ?: return null
    return PreviewValue(tags, sourceOf(inSurvivor = tags.any { it in s.tags }, inAbsorbed = tags.any { it in a.tags }))
}

/** Where a text value came from. The planner compares text trimmed ([sameText]). */
private fun textSource(value: String, survivorValue: String, absorbedValue: String): PreviewSource =
    sourceOf(inSurvivor = value.sameText(survivorValue), inAbsorbed = value.sameText(absorbedValue))

/** Every value of the combined entry is one entry's, so a value this entry doesn't hold came from the other. */
private fun sourceOf(inSurvivor: Boolean, inAbsorbed: Boolean): PreviewSource = when {
    inSurvivor && inAbsorbed -> PreviewSource.BOTH
    inSurvivor -> PreviewSource.SURVIVOR
    else -> PreviewSource.ABSORBED
}

private fun Side.asSource(): PreviewSource = if (this == Side.SURVIVOR) PreviewSource.SURVIVOR else PreviewSource.ABSORBED

/** The site autofill reads from [url]; null when there is no website. */
private fun previewSite(url: String): PreviewSite? {
    if (url.isBlank()) return null
    val site = siteOf(url)
    return PreviewSite(host = site?.second, app = site?.first == true)
}

/** The 2FA's entry, from the plan and never by comparing setups: the answer, or the line about the 2FA. */
private fun twoFaSource(plan: CombinePlan, choices: CombineChoices, additions: List<CombineAddition>): PreviewSource {
    val chosen = choices.twoFa
    return when {
        // A result exists only once a 2FA question is answered.
        plan.twoFaDecision != null && chosen != null -> chosen.asSource()
        additions.any { it is CombineAddition.SameTwoFaKept } -> PreviewSource.BOTH
        additions.any { it is CombineAddition.TwoFaFromOther } -> PreviewSource.ABSORBED
        else -> PreviewSource.SURVIVOR
    }
}

/**
 * What the notes are, from the plan's line about them. Without one, the
 * other entry's notes were blank or the same as this entry's (planNotes).
 */
private fun notesOf(absorbed: Credential, additions: List<CombineAddition>): PreviewValue<PreviewNotes> {
    val fromOther = additions.firstNotNullOfOrNull { it as? CombineAddition.NotesFromOther }
    return when {
        fromOther?.appended == true -> PreviewValue(PreviewNotes.JOINED, PreviewSource.BOTH)
        fromOther != null -> PreviewValue(PreviewNotes.OTHER, PreviewSource.ABSORBED)
        absorbed.notes.isNotBlank() -> PreviewValue(PreviewNotes.SAME, PreviewSource.BOTH)
        else -> PreviewValue(PreviewNotes.THIS, PreviewSource.SURVIVOR)
    }
}

/**
 * The combined entry's custom fields by label, in the order [resolve] keeps
 * them: this entry's fields, then the ones the plan adds from the other
 * entry, then the values the ticks keep, in the order of their questions.
 */
private fun customFields(
    result: Credential,
    absorbed: Credential,
    choices: CombineChoices,
    resolution: CombineResolution,
): List<PreviewValue<String>> {
    val keptFrom = resolution.keepOther.values
        .filter { it.ticked }
        .flatMap { offer -> offer.fields.map { notChosen(offer.question, choices) } }
    val added = resolution.additions.firstNotNullOfOrNull { it as? CombineAddition.CustomFieldsFromOther }?.labels?.size ?: 0
    val planFields = result.customFields.size - keptFrom.size
    val survivorFields = planFields - added
    return result.customFields.mapIndexed { index, field ->
        val source = when {
            index < survivorFields -> {
                // As the planner does, a field of the other entry with the same label and value is this field.
                val inOther = absorbed.customFields.any { it.key == field.key && it.value == field.value }
                if (inOther) PreviewSource.BOTH else PreviewSource.SURVIVOR
            }
            index < planFields -> PreviewSource.ABSORBED
            else -> keptFrom[index - planFields]
        }
        PreviewValue(field.key, source)
    }
}

/**
 * The entry whose value a tick on [question] keeps: the one its answer did
 * not choose. A tick keeps a value only once its question has an answer.
 */
private fun notChosen(question: KeepOtherQuestion, choices: CombineChoices): PreviewSource = when (question) {
    KeepOtherQuestion.TITLE -> choices.title.other.asSource()
    KeepOtherQuestion.SIGN_IN -> if (choices.signIn == Side.ABSORBED) PreviewSource.SURVIVOR else PreviewSource.ABSORBED
    KeepOtherQuestion.WEBSITE -> if (choices.website == WebsiteChoice.ABSORBED) PreviewSource.SURVIVOR else PreviewSource.ABSORBED
}

private fun passkeys(source: CombineSource): List<PreviewValue<PreviewPasskey>> =
    source.survivorPasskeys.map { PreviewValue(PreviewPasskey(it.rpId, it.userName), PreviewSource.SURVIVOR) } +
        source.absorbedPasskeys.map { PreviewValue(PreviewPasskey(it.rpId, it.userName), PreviewSource.ABSORBED) }

private fun history(source: CombineSource, resolution: CombineResolution): PreviewHistory? {
    val rows = listOfNotNull(
        resolution.survivorBefore?.let { PreviewValue(historyRow(it), PreviewSource.SURVIVOR) },
        resolution.absorbedBefore?.let { PreviewValue(historyRow(it), PreviewSource.ABSORBED) },
    )
    val moves = source.absorbedHistoryCount > 0
    val dropped = resolution.droppedHistoryRows
    return if (rows.isEmpty() && !moves && dropped == 0) null else PreviewHistory(rows, moves, dropped)
}

private fun historyRow(entry: Credential) = PreviewHistoryRow(entry.title, entry.username, previewSite(entry.url))
