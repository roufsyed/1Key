package com.roufsyed.onekey.feature.vault.presentation.combine

import com.roufsyed.onekey.core.domain.combine.CombineAddition
import com.roufsyed.onekey.core.domain.combine.CombineBlocker
import com.roufsyed.onekey.core.domain.combine.CombineEligibility
import com.roufsyed.onekey.core.domain.combine.CombinePlan
import com.roufsyed.onekey.core.domain.combine.CombineResolution
import com.roufsyed.onekey.core.domain.combine.KeptField
import com.roufsyed.onekey.core.domain.combine.KeptLabelProblem
import com.roufsyed.onekey.core.domain.combine.PasskeyWarning
import com.roufsyed.onekey.core.domain.combine.PreviewCodeKind
import com.roufsyed.onekey.core.domain.combine.PreviewHistoryRow
import com.roufsyed.onekey.core.domain.combine.PreviewNotes
import com.roufsyed.onekey.core.domain.combine.PreviewPasskey
import com.roufsyed.onekey.core.domain.combine.PreviewSource
import com.roufsyed.onekey.core.domain.combine.Side
import com.roufsyed.onekey.core.domain.combine.SignInDecisionKind
import com.roufsyed.onekey.core.domain.combine.TwoFaLoss
import com.roufsyed.onekey.core.domain.model.CredentialHistoryEntry
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention

/** One "Added automatically" line, with the warning that belongs beside it. */
internal data class AdditionLine(val text: String, val warning: String? = null)

/** The texts of the combine review (plan sections 5 and 9). */
internal object CombineTexts {
    const val TOP_BAR = "Combine entries"
    const val CHOOSE_HEADING = "Choose what to keep"
    const val ADDED_HEADING = "Added automatically"
    const val NOTHING_TO_ADD = "Nothing from the other entry needs adding."
    const val HISTORY = "Values you don't keep are saved in this entry's history on this device. " +
        "History keeps title, username, password and website."
    const val CLEARED = "This changed. Choose again."
    const val READING = "Reading the entries..."
    const val READ_FAILED = "Couldn't read these entries."
    const val COMBINING = "Combining..."
    const val COMBINE = "Combine"

    const val TITLE_HEADING = "Title"
    const val WEBSITE_HEADING = "Website"
    const val WEBSITE_DIFFERENT = "The entries have different websites. Autofill offers this entry only on the one you keep."
    const val WEBSITE_WAITS = "Choose the sign-in above first. Whether the website needs a choice depends on the password you keep."
    const val NO_WEBSITE = "No website"
    const val NO_WEBSITE_DETAIL = "Autofill won't offer this entry anywhere until you add a website."
    const val NO_USERNAME = "No username"
    const val NO_PASSWORD = "No password"
    const val DIFFERENT_USERNAMES = "The usernames are different. Only continue if you're certain these are the same account."

    const val TWO_FA_HEADING = "2FA"
    const val TWO_FA_INTRO = "Both entries have 2FA, and they're different. An entry can keep only one."
    const val TWO_FA_ADVICE = "Not sure which one the site uses? Enter a code below where the site asks for one, " +
        "for example on your computer, or cancel and check in the 2FA tab, where you can also remove the wrong one."
    const val KEY_CANNOT_BE_KEPT = "This setup key doesn't look valid, so it can't be kept."
    const val KEY_MAY_NOT_WORK = "This setup key doesn't look valid. Its codes may not work."

    const val KEEP_OTHER = "Also keep the other one as a custom field"
    const val KEEP_OTHER_NO_ROOM = "No room: an entry can hold ${CustomField.MAX_FIELDS} custom fields."

    // The preview of the one entry Combine saves.
    const val PREVIEW = "Preview"
    const val PREVIEW_INTRO = "This is the one entry you'll have after you tap Combine."
    const val TITLE_LABEL = "Title"
    const val USERNAME_LABEL = "Username"
    const val PASSWORD_LABEL = "Password"
    const val WEBSITE_LABEL = "Website"
    const val TWO_FA_LABEL = "2FA"
    const val NOTES_LABEL = "Notes"
    const val CATEGORIES_LABEL = "Categories"
    const val CUSTOM_FIELDS_LABEL = "Custom fields"
    const val PASSKEYS_LABEL = "Passkeys"
    const val BOTH = "Both"

    /** A custom field without a label, in the review's word for it. */
    const val UNNAMED_FIELD = "Unnamed field"

    /** A history row without a title, as the review's headers show an entry without one. */
    const val NO_TITLE = "No title"
    const val WHAT_ELSE_HEADING = "What else happens"
    const val HISTORY_HEADING = "Saved in this entry's history"
    const val OTHER_HISTORY_MOVES = "The other entry's history moves to this entry too."

    fun sideLabel(side: Side): String = if (side == Side.SURVIVOR) "This entry" else "Other entry"

    /** The tag of a value on the preview: the entry it came from, or both. */
    fun sourceLabel(source: PreviewSource): String = when (source) {
        PreviewSource.SURVIVOR -> sideLabel(Side.SURVIVOR)
        PreviewSource.ABSORBED -> sideLabel(Side.ABSORBED)
        PreviewSource.BOTH -> BOTH
    }

    /** What the combined entry's notes are. The preview describes them and never shows them. */
    fun notes(notes: PreviewNotes): String = when (notes) {
        PreviewNotes.JOINED -> "This entry's notes, then the other entry's notes"
        PreviewNotes.OTHER -> "The other entry's notes"
        PreviewNotes.SAME -> "The same notes in both entries"
        PreviewNotes.THIS -> "This entry's notes"
    }

    /** A passkey on the preview, named as the review's passkey line names it, without its "Passkey: ". */
    fun passkey(passkey: PreviewPasskey): String =
        if (passkey.userName.isBlank()) passkey.rpId else "${passkey.rpId} (${passkey.userName})"

    /** The line under a history row's title: its username and site, or its site alone when it has no username. */
    fun historyDetail(row: PreviewHistoryRow): String {
        val site = row.site?.let { site(it.host, it.app) } ?: NO_WEBSITE
        return if (row.username.isBlank()) site else "${row.username} - $site"
    }

    /** A site as autofill reads it, never the raw address, which can hide its real host. */
    fun site(host: String?, app: Boolean): String = when {
        host == null -> "Address autofill can't use"
        app -> "$host (Android app)"
        else -> host
    }

    /** What happens to the other entry, shown under it. */
    fun fate(recycleBinEnabled: Boolean, retention: RecycleBinRetention, absorbedHasPasskeys: Boolean): List<String> =
        if (!recycleBinEnabled) {
            listOf("Deleted permanently after combining - there's no recycle bin to restore it from.")
        } else {
            listOfNotNull(
                if (retention == RecycleBinRetention.NEVER) {
                    "Moves to the recycle bin after combining and stays there until you empty the bin."
                } else {
                    "Moves to the recycle bin after combining and is removed for good after ${retention.label.lowercase()}."
                },
                if (absorbedHasPasskeys) {
                    // Restore shows "Already in your vault" when an active entry has the same
                    // title and username; only Keep both gives back a separate entry there.
                    "Restoring it later brings back a separate copy without its passkeys. " +
                        "If 1Key says it's already in your vault, choose Keep both."
                } else {
                    null
                },
            )
        }

    fun duplicates(recycleBinEnabled: Boolean): String =
        "These entries hold the same sign-in details. Combining keeps this one and " +
            if (recycleBinEnabled) "moves the other one to the recycle bin." else "deletes the other one permanently."

    fun blocker(blocker: CombineBlocker): String = when (blocker) {
        CombineBlocker.NoTitle -> "Neither entry has a title. Add one first."
        CombineBlocker.NotesUnsavable -> "The notes contain a character 1Key can't save. Edit them first."
        CombineBlocker.NotesTooLong -> "Together the notes are too long for one entry. Shorten one of them first."
        is CombineBlocker.TooManyCustomFields ->
            "Together these entries have ${blocker.count} custom fields. An entry can hold ${CustomField.MAX_FIELDS}. Remove some first."
        is CombineBlocker.TypeNotCombinable -> {
            val allowed = CredentialType.entries.filter(CombineEligibility::canCombine).map { it.displayName }
            val only = "Only ${joinWithAnd(allowed)} entries can be combined."
            if (blocker.side == Side.SURVIVOR) {
                "This entry's type is ${blocker.type.displayName}. $only"
            } else {
                "The other entry's type is ${blocker.type.displayName}. $only Choose another entry."
            }
        }
    }

    fun signInHeading(kind: SignInDecisionKind): String = when (kind) {
        SignInDecisionKind.USERNAME -> "Username"
        SignInDecisionKind.PASSWORD -> "Password"
        SignInDecisionKind.PAIR -> "Username and password"
    }

    fun signInIntro(kind: SignInDecisionKind): String = when (kind) {
        SignInDecisionKind.USERNAME -> "The entries have different usernames. Choose the one to keep."
        SignInDecisionKind.PASSWORD -> "The entries have different passwords. Choose the one to keep."
        SignInDecisionKind.PAIR -> "The entries sign in differently. Choose the username and password to keep; they stay together."
    }

    fun olderPassword(of: Side): String =
        if (of == Side.SURVIVOR) "An older password of this entry" else "An older password of the other entry"

    fun showPassword(side: Side): String =
        if (side == Side.SURVIVOR) "Show password from this entry" else "Show password from the other entry"

    fun newForPassword(site: String): String = "Autofill will offer this entry's password on $site. It was saved without a website."

    fun consentTitle(site: String): String = "Use this password on $site"

    fun consentDetail(site: String, savedForSite: String?): String {
        val saved = if (savedForSite == null) "It was saved for an address autofill can't use." else "It was saved for $savedForSite."
        return "$saved After combining, autofill offers it on $site without asking. Only continue if you're certain they're the same login."
    }

    fun codeKind(params: OtpParams): String = codeKind(params.type, params.digits, params.period)

    /** [codeKind] for the preview, which holds the kind of code and never the setup key. */
    fun codeKind(kind: PreviewCodeKind): String = codeKind(kind.type, kind.digits, kind.period)

    private fun codeKind(type: OtpType, digits: Int, period: Long): String = when (type) {
        OtpType.TOTP -> "$digits-digit code, every $period seconds"
        OtpType.STEAM -> "Steam code"
        OtpType.HOTP -> "Counter-based code"
    }

    fun twoFaLoss(loss: TwoFaLoss, absorbedTitle: String): String = when (loss) {
        TwoFaLoss.SURVIVOR_DELETED -> "The 2FA from this entry is deleted for good."
        TwoFaLoss.ABSORBED_IN_BIN -> "The 2FA from \"$absorbedTitle\" stays with it in the recycle bin until the bin clears it."
        TwoFaLoss.ABSORBED_DELETED -> "The 2FA from the other entry is deleted for good."
    }

    fun modified(date: String): String = "Modified $date"

    /**
     * The name of the box for [field]'s label, when a tick keeps [boxes]
     * values: "Label" for one. Only a sign-in keeps two, its username and its
     * password, and then each box names its value.
     */
    fun keptLabelBox(field: KeptField, boxes: Int): String =
        if (boxes == 1) {
            "Label"
        } else {
            when (field) {
                KeptField.USERNAME -> "Label for the other username"
                KeptField.PASSWORD -> "Label for the other password"
                KeptField.TITLE, KeptField.WEBSITE -> "Label"
            }
        }

    /** Why [label] can't be [field]'s label yet, shown under its box; null when it can. */
    fun keptLabelError(field: KeptField, label: String): String? = when (field.labelProblem(label)) {
        null -> null
        KeptLabelProblem.BLANK -> "Enter a label."
        KeptLabelProblem.OWN_NAME -> when (field) {
            KeptField.TITLE -> "Choose a label other than Title."
            KeptField.USERNAME -> "Choose a label other than Username."
            KeptField.PASSWORD -> "Choose a label other than Password."
            KeptField.WEBSITE -> "Choose a label other than Website or URL."
        }
    }

    /** [resultTitle] is the combined entry's title, which the 2FA tab and exports list a 2FA by. */
    fun addition(addition: CombineAddition, resultTitle: String): AdditionLine = when (addition) {
        CombineAddition.TitleFromOther -> AdditionLine("Title from the other entry: \"$resultTitle\"")
        CombineAddition.PasswordFromOther -> AdditionLine("Password from the other entry")
        CombineAddition.UsernameFromOther -> AdditionLine("Username from the other entry")
        is CombineAddition.OtherUsernameToHistory -> AdditionLine(
            "Keeps the username that belongs with the password. The other username (${addition.username}) is saved in history.",
        )
        is CombineAddition.WebsiteFromOther -> if (addition.host == null) {
            AdditionLine("Website from the other entry. Autofill can't use this address, so this entry won't be offered anywhere.")
        } else {
            AdditionLine("Website from the other entry: ${site(addition.host, addition.app)}")
        }
        is CombineAddition.TwoFaFromOther -> AdditionLine(
            "2FA code from the other entry, listed as \"$resultTitle\"",
            "The 2FA setup key from the other entry doesn't look valid. Its codes may not work.".takeIf { addition.malformed },
        )
        is CombineAddition.SameTwoFaKept -> AdditionLine(
            "Both entries have the same 2FA setup key. One copy is kept.",
            KEY_MAY_NOT_WORK.takeIf { addition.malformed },
        )
        is CombineAddition.NotesFromOther -> AdditionLine(
            if (addition.appended) "Notes from the other entry, added below this entry's notes" else "Notes from the other entry",
        )
        is CombineAddition.CategoriesFromOther -> AdditionLine("Categories: ${addition.names.joinToString(", ")}")
        is CombineAddition.CustomFieldsFromOther -> AdditionLine(
            "Custom fields: ${addition.labels.joinToString(", ") { it.ifBlank { "Unnamed field" } }}",
        )
        CombineAddition.AddedToFavourites -> AdditionLine("Adds this entry to favourites")
        is CombineAddition.PasskeyFromOther -> AdditionLine(
            if (addition.userName.isBlank()) "Passkey: ${addition.rpId}" else "Passkey: ${addition.rpId} (${addition.userName})",
        )
    }

    fun passkeyWarning(warning: PasskeyWarning): String {
        val account = if (warning.userName.isBlank()) warning.rpId else "${warning.userName} on ${warning.rpId}"
        return when (warning) {
            is PasskeyWarning.TwoForOneAccount -> if (warning.count == 2) {
                "This entry will hold two passkeys for $account. You can delete the one you don't use afterwards."
            } else {
                "This entry will hold ${warning.count} passkeys for $account. You can delete the ones you don't use afterwards."
            }
            is PasskeyWarning.IdenticalCopies ->
                "This entry will hold more than one copy of the same passkey for $account. You can delete the extra copies afterwards."
        }
    }

    fun droppedHistory(count: Int): String? = when {
        count <= 0 -> null
        count == 1 -> "History keeps the ${CredentialHistoryEntry.MAX_PER_ENTRY} newest changes; 1 older one will be removed."
        else -> "History keeps the ${CredentialHistoryEntry.MAX_PER_ENTRY} newest changes; $count older ones will be removed."
    }

    /**
     * Why Combine is disabled, shown under it; null when it is enabled. The
     * reasons about values kept as custom fields come last, so without a tick
     * the reasons are the ones the review gave before.
     */
    fun disabledReason(plan: CombinePlan, resolution: CombineResolution): String? {
        val consent = resolution.siteConsent
        return when {
            plan.blockers.isNotEmpty() -> "Fix the problem above to continue."
            resolution.openDecisions == 1 -> "Choose a value for 1 field to continue."
            resolution.openDecisions > 1 -> "Choose a value for ${resolution.openDecisions} fields to continue."
            consent != null && !resolution.siteConfirmed -> "Tick \"${consentTitle(site(consent.host, consent.app))}\" to continue."
            resolution.keptFieldsDontFit ->
                "Too many custom fields: an entry can hold ${CustomField.MAX_FIELDS}. Untick a box above to continue."
            resolution.labelsToSet == 1 -> "Choose a new label for the custom field you keep to continue."
            resolution.labelsToSet > 1 -> "Choose new labels for the custom fields you keep to continue."
            else -> null
        }
    }

    private fun joinWithAnd(items: List<String>): String =
        if (items.size <= 1) items.joinToString() else items.dropLast(1).joinToString(", ") + " and " + items.last()
}
