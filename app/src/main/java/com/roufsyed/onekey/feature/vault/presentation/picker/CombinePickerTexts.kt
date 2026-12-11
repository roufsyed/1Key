package com.roufsyed.onekey.feature.vault.presentation.picker

import com.roufsyed.onekey.core.domain.combine.CombineEligibility
import com.roufsyed.onekey.core.domain.model.CredentialType

/** The texts of the entry picker when it picks the entry to combine with. */
internal object CombinePickerTexts {
    const val EMPTY = "No other entries can be combined with this one."
    const val TOO_LARGE = "Combining entries isn't available in a vault this large."

    fun title(survivorTitle: String): String =
        if (survivorTitle.isBlank()) "Combine with another entry" else "Combine with \"$survivorTitle\""

    fun helper(survivorTitle: String): String =
        if (survivorTitle.isBlank()) {
            "Choose the other entry. Its details are added to this one and it is removed."
        } else {
            "Choose the other entry. Its details are added to \"$survivorTitle\" and it is removed."
        }

    /** Named after the survivor's site when autofill can read one, else after its title. */
    fun matchesHeader(survivorHost: String?, survivorTitle: String): String =
        if (survivorHost != null) "Matches for $survivorHost" else "Matches for \"$survivorTitle\""

    fun hiddenFooter(count: Int): String {
        val types = CredentialType.entries.filterNot(CombineEligibility::canCombine).map { it.displayName }
        val lead = if (count == 1) "1 matching entry is not shown" else "$count matching entries are not shown"
        return "$lead: ${joinWithAnd(types)} entries can't be combined."
    }

    private fun joinWithAnd(items: List<String>): String =
        if (items.size <= 1) items.joinToString() else items.dropLast(1).joinToString(", ") + " and " + items.last()
}
