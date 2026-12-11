package com.roufsyed.onekey.core.domain.combine

import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import com.roufsyed.onekey.core.domain.notes.notesNormalize
import com.roufsyed.onekey.core.domain.usecase.siteOf

/**
 * Plans combining [CombineSource.absorbed] into [CombineSource.survivor]:
 * every value the two entries settle on their own, the questions for the
 * user, the warnings, and what stops the combine. Text compares after
 * trimming, a password compares exactly, and blank means empty after
 * trimming. The user's answers come in through [resolve].
 */
fun planCombine(source: CombineSource, recycleBinEnabled: Boolean): CombinePlan {
    val s = source.survivor
    val a = source.absorbed
    require(s.id != a.id) { "An entry cannot be combined with itself" }

    val blockers = mutableListOf<CombineBlocker>()
    for (side in Side.entries) {
        val type = source.entry(side).type
        if (!CombineEligibility.canCombine(type)) blockers += CombineBlocker.TypeNotCombinable(side, type)
    }

    val before = mutableListOf<CombineAddition>()
    var titleDecision: TitleDecision? = null
    val autoTitle = when {
        s.title.isBlank() && a.title.isBlank() -> {
            blockers += CombineBlocker.NoTitle
            s.title
        }
        a.title.isBlank() || s.title.sameText(a.title) -> s.title
        s.title.isBlank() -> {
            before += CombineAddition.TitleFromOther
            a.title
        }
        else -> {
            titleDecision = TitleDecision(survivorTitle = s.title, absorbedTitle = a.title)
            s.title
        }
    }

    val signIn = planSignIn(source)
    before += signIn.additions

    val after = mutableListOf<CombineAddition>()
    val twoFa = planTwoFa(s, a, recycleBinEnabled)
    twoFa.addition?.let { after += it }

    val notes = planNotes(s.notes, a.notes)
    notes.addition?.let { after += it }
    notes.blocker?.let { blockers += it }

    val addedTags = a.tags.filter { it !in s.tags }.distinct()
    if (addedTags.isNotEmpty()) after += CombineAddition.CategoriesFromOther(addedTags)

    val fields = planCustomFields(s.customFields, a.customFields)
    if (fields.added.isNotEmpty()) after += CombineAddition.CustomFieldsFromOther(fields.added)
    if (fields.fields.size > CustomField.MAX_FIELDS) blockers += CombineBlocker.TooManyCustomFields(fields.fields.size)

    if (a.isFavorite && !s.isFavorite) after += CombineAddition.AddedToFavourites
    source.absorbedPasskeys.forEach { after += CombineAddition.PasskeyFromOther(it.rpId, it.userName) }

    return CombinePlan(
        source = source,
        recycleBinEnabled = recycleBinEnabled,
        titleDecision = titleDecision,
        signInDecision = signIn.decision,
        twoFaDecision = twoFa.decision,
        passkeyWarnings = passkeyWarnings(source.survivorPasskeys, source.absorbedPasskeys),
        blockers = blockers,
        autoTitle = autoTitle,
        autoSignIn = signIn.auto,
        website = planWebsite(s.url, a.url),
        autoOtp = twoFa.auto,
        notes = notes.notes,
        tags = s.tags + addedTags,
        customFields = fields.fields,
        additionsBeforeWebsite = before,
        additionsAfterWebsite = after,
    )
}

internal fun String.sameText(other: String): Boolean = trim() == other.trim()

internal fun CombineSource.entry(side: Side): Credential = if (side == Side.SURVIVOR) survivor else absorbed

/**
 * Whether two 2FA setups are one enrolment, so keeping one of them loses
 * nothing: the same kind of code from the same key. Digits don't matter for
 * Steam codes and the period doesn't matter for counter-based ones. Keys
 * match when they are stored identically, or when both are valid and read
 * the same once cleaned.
 */
internal fun sameEnrolment(x: OtpParams, y: OtpParams): Boolean {
    if (x.type != y.type || x.algorithm != y.algorithm) return false
    if (x.type != OtpType.STEAM && x.digits != y.digits) return false
    if (x.type != OtpType.HOTP && x.period != y.period) return false
    if (x.secret == y.secret) return true
    return !isMalformedSecret(x.secret) && !isMalformedSecret(y.secret) &&
        OtpParams.canonicalSecret(x.secret) == OtpParams.canonicalSecret(y.secret)
}

/**
 * A 2FA key that doesn't look like a base32 setup key: a whole `otpauth://`
 * link stored as the key (an import that couldn't read it keeps it whole),
 * any character besides the letters A to Z, the digits 2 to 7, `=`, `-` and
 * white space, or nothing left once cleaned. Its codes may not be the site's.
 * White space of any kind only formats a key: the generator drops it.
 */
internal fun isMalformedSecret(secret: String): Boolean {
    val trimmed = secret.trim()
    if (trimmed.startsWith("otpauth://", ignoreCase = true)) return true
    if (trimmed.any { !it.isSecretChar() }) return true
    return OtpParams.canonicalSecret(trimmed).isEmpty()
}

private fun Char.isSecretChar(): Boolean =
    this in 'A'..'Z' || this in 'a'..'z' || this in '2'..'7' || this == '=' || this == '-' || isWhitespace()

private class SignInPlan(
    val auto: SignInValues?,
    val decision: SignInDecision?,
    val additions: List<CombineAddition>,
)

/**
 * The username and password, chosen together as one sign-in: a username is
 * never paired with a password it was not saved with, except to fill a
 * password that was saved without a username.
 */
private fun planSignIn(source: CombineSource): SignInPlan {
    val s = source.survivor
    val a = source.absorbed
    val sameUsername = s.username.sameText(a.username)
    val bothUsernames = s.username.isNotBlank() && a.username.isNotBlank()

    fun option(side: Side): SignInOption {
        val entry = source.entry(side)
        val otherHistory = if (side == Side.SURVIVOR) source.absorbedHistoryPasswords else source.survivorHistoryPasswords
        val older = side.other.takeIf { entry.password.isNotEmpty() && entry.password in otherHistory }
        return SignInOption(side, entry.username, entry.password, modifiedAt = entry.updatedAt, olderPasswordOf = older)
    }

    fun decide(kind: SignInDecisionKind) = SignInPlan(
        auto = null,
        decision = SignInDecision(
            kind = kind,
            survivor = option(Side.SURVIVOR),
            absorbed = option(Side.ABSORBED),
            differentUsernames = bothUsernames && !sameUsername,
        ),
        additions = emptyList(),
    )

    val sHas = s.password.isNotEmpty()
    val aHas = a.password.isNotEmpty()
    return when {
        sHas != aHas -> {
            // One password: it keeps the username it was saved with, or the
            // other entry's when it was saved without one.
            val side = if (sHas) Side.SURVIVOR else Side.ABSORBED
            val withPassword = source.entry(side)
            val other = source.entry(side.other)
            val username = withPassword.username.ifBlank { other.username }
            val additions = mutableListOf<CombineAddition>()
            if (side == Side.ABSORBED) additions += CombineAddition.PasswordFromOther
            if (s.username.isBlank() && username.isNotBlank()) additions += CombineAddition.UsernameFromOther
            if (withPassword.username.isNotBlank() && other.username.isNotBlank() && !other.username.sameText(withPassword.username)) {
                additions += CombineAddition.OtherUsernameToHistory(other.username)
            }
            SignInPlan(SignInValues(username, withPassword.password, side), decision = null, additions = additions)
        }
        sHas && s.password != a.password ->
            decide(if (sameUsername) SignInDecisionKind.PASSWORD else SignInDecisionKind.PAIR)
        // From here neither entry has a password, or both have the same one.
        sameUsername || a.username.isBlank() ->
            SignInPlan(SignInValues(s.username, s.password, Side.SURVIVOR.takeIf { sHas }), decision = null, additions = emptyList())
        s.username.isBlank() ->
            SignInPlan(
                SignInValues(a.username, s.password, Side.SURVIVOR.takeIf { sHas }),
                decision = null,
                additions = listOf(CombineAddition.UsernameFromOther),
            )
        else -> decide(if (sHas) SignInDecisionKind.PAIR else SignInDecisionKind.USERNAME)
    }
}

/**
 * The website as far as the addresses decide it. Two addresses are the same
 * website when their text matches or autofill reads the same site from both
 * ([siteOf]: the host plus whether it names an app).
 */
private fun planWebsite(survivorUrl: String, absorbedUrl: String): WebsitePlan = when {
    survivorUrl.isBlank() && absorbedUrl.isBlank() -> WebsitePlan.Settled("")
    survivorUrl.sameText(absorbedUrl) -> WebsitePlan.Settled(survivorUrl)
    survivorUrl.isBlank() -> WebsitePlan.OneSide(Side.ABSORBED, absorbedUrl)
    absorbedUrl.isBlank() -> WebsitePlan.OneSide(Side.SURVIVOR, survivorUrl)
    siteOf(survivorUrl).let { it != null && it == siteOf(absorbedUrl) } -> WebsitePlan.Settled(survivorUrl)
    else -> WebsitePlan.Different
}

private class TwoFaPlan(val auto: OtpParams?, val decision: TwoFaDecision?, val addition: CombineAddition?)

private fun planTwoFa(s: Credential, a: Credential, recycleBinEnabled: Boolean): TwoFaPlan {
    val sOtp = s.otpParams
    val aOtp = a.otpParams ?: return TwoFaPlan(sOtp, decision = null, addition = null)
    if (sOtp == null) {
        return TwoFaPlan(aOtp, decision = null, addition = CombineAddition.TwoFaFromOther(isMalformedSecret(aOtp.secret)))
    }
    if (sameEnrolment(sOtp, aOtp)) {
        // A counter never goes back, or the site would refuse the next codes.
        val kept = if (sOtp.type == OtpType.HOTP) sOtp.copy(counter = maxOf(sOtp.counter, aOtp.counter)) else sOtp
        return TwoFaPlan(kept, decision = null, addition = CombineAddition.SameTwoFaKept(isMalformedSecret(sOtp.secret)))
    }
    val sMalformed = isMalformedSecret(sOtp.secret)
    val aMalformed = isMalformedSecret(aOtp.secret)
    val decision = TwoFaDecision(
        survivor = TwoFaOption(
            side = Side.SURVIVOR,
            title = s.title,
            username = s.username,
            params = sOtp,
            modifiedAt = s.updatedAt,
            malformed = sMalformed,
            selectable = !sMalformed || aMalformed,
            lossIfKept = if (recycleBinEnabled) TwoFaLoss.ABSORBED_IN_BIN else TwoFaLoss.ABSORBED_DELETED,
        ),
        absorbed = TwoFaOption(
            side = Side.ABSORBED,
            title = a.title,
            username = a.username,
            params = aOtp,
            modifiedAt = a.updatedAt,
            malformed = aMalformed,
            selectable = !aMalformed || sMalformed,
            lossIfKept = TwoFaLoss.SURVIVOR_DELETED,
        ),
    )
    return TwoFaPlan(auto = null, decision = decision, addition = null)
}

private class NotesPlan(val notes: String, val addition: CombineAddition?, val blocker: CombineBlocker?)

/**
 * Notes that differ are joined, the survivor's first, with a blank line
 * between. Only joined notes are held to the size cap: an entry may already
 * hold longer notes, which the combine keeps as they are.
 */
private fun planNotes(survivorNotes: String, absorbedNotes: String): NotesPlan {
    if (absorbedNotes.isBlank() || survivorNotes.sameText(absorbedNotes)) return keptNotes(survivorNotes, addition = null)
    if (survivorNotes.isBlank()) return keptNotes(absorbedNotes, CombineAddition.NotesFromOther(appended = false))
    val joinedAddition = CombineAddition.NotesFromOther(appended = true)
    val first = normalizedOrNull(survivorNotes)
    val second = normalizedOrNull(absorbedNotes)
    if (first == null || second == null) return NotesPlan(survivorNotes, joinedAddition, CombineBlocker.NotesUnsavable)
    val joined = first.trimEnd('\n') + "\n\n" + second.trimStart('\n')
    val tooLong = joined.toByteArray(Charsets.UTF_8).size > Credential.NOTES_MAX_BYTES
    return NotesPlan(joined, joinedAddition, CombineBlocker.NotesTooLong.takeIf { tooLong })
}

private fun keptNotes(notes: String, addition: CombineAddition?) =
    NotesPlan(notes, addition, CombineBlocker.NotesUnsavable.takeIf { normalizedOrNull(notes) == null })

private fun normalizedOrNull(notes: String): String? = try {
    notesNormalize(notes)
} catch (_: IllegalArgumentException) {
    null
}

private class FieldsPlan(val fields: List<CustomField>, val added: List<String>)

/**
 * Both entries' custom fields, the survivor's first. Fields without a value
 * are dropped, as every save does. A field of the absorbed entry with the
 * same label and value as one of the survivor's adds nothing but its
 * sensitivity: the kept field is sensitive if either one was.
 */
private fun planCustomFields(survivorFields: List<CustomField>, absorbedFields: List<CustomField>): FieldsPlan {
    val sFields = CustomField.pruneBlank(survivorFields)
    val aFields = CustomField.pruneBlank(absorbedFields)
    fun CustomField.sameAs(other: CustomField) = key == other.key && value == other.value
    val kept = sFields.map { field ->
        if (!field.isSensitive && aFields.any { it.isSensitive && it.sameAs(field) }) field.copy(isSensitive = true) else field
    }
    val added = aFields.filter { field -> sFields.none { it.sameAs(field) } }
    return FieldsPlan(kept + added, added.map { it.key })
}

/**
 * Warnings for each account the survivor would hold more than one passkey
 * for, when the absorbed entry brings one of them. Accounts match on the
 * site (ignoring case) and the user name. Copies of one passkey and
 * different passkeys of one account each get their own warning, so an
 * account can get both.
 */
private fun passkeyWarnings(survivorKeys: List<PasskeySummary>, absorbedKeys: List<PasskeySummary>): List<PasskeyWarning> {
    val all = survivorKeys.map { Side.SURVIVOR to it } + absorbedKeys.map { Side.ABSORBED to it }
    return all.groupBy { (_, key) -> key.rpId.lowercase() to key.userName }.values.flatMap { group ->
        // Only the pairs the combine creates: at least one passkey of each comes from the absorbed entry.
        val newPairs = group.indices.flatMap { i -> (i + 1 until group.size).map { j -> group[i] to group[j] } }
            .filter { (x, y) -> x.first == Side.ABSORBED || y.first == Side.ABSORBED }
            .map { (x, y) -> x.second.webauthnCredentialId.contentEquals(y.second.webauthnCredentialId) }
        if (newPairs.isEmpty()) return@flatMap emptyList()
        val shown = group.first { it.first == Side.ABSORBED }.second
        val distinct = group.map { it.second.webauthnCredentialId.toList() }.distinct().size
        listOfNotNull(
            PasskeyWarning.IdenticalCopies(shown.rpId, shown.userName).takeIf { true in newPairs },
            PasskeyWarning.TwoForOneAccount(shown.rpId, shown.userName, distinct).takeIf { false in newPairs },
        )
    }
}
