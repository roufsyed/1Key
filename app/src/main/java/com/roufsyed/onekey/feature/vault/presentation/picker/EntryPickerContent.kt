package com.roufsyed.onekey.feature.vault.presentation.picker

import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.data.snapshot.matchesSearch
import com.roufsyed.onekey.core.domain.model.CredentialSortOrder
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.snapshotComparator

/** What the entry picker shows. */
sealed interface EntryPickerState {
    /** The vault list is still being read; the search text is kept. */
    data object Loading : EntryPickerState

    /** The vault is too large for the in-memory list the picker needs. */
    data object TooLarge : EntryPickerState

    data class Ready(val content: EntryPickerContent) : EntryPickerState
}

/** The rows of the entry picker for the current search. */
data class EntryPickerContent(
    /** Entries the caller's rule says likely belong with the anchor entry, best first. */
    val matches: List<SnapshotCredential>,
    /** Every entry that can be picked, matches included, in the user's sort order. */
    val all: List<SnapshotCredential>,
    /** Entries the search finds that can't be picked because of their type. Counted only for a search. */
    val hiddenByType: Int,
)

/**
 * A rule that puts likely partners of the anchor entry in their own section
 * above the full list. It only orders the list: picking any entry leads to the
 * same full review.
 */
interface EntryMatchRule {
    fun matches(candidate: SnapshotCredential): Boolean

    /** The order inside the matches section. */
    val order: Comparator<SnapshotCredential>
}

/**
 * The picker's rows: every active entry except [anchorId] that [canPick]
 * allows, filtered by [query] with the vault's search rule (title, username or
 * website). Entries of other types are hidden, never greyed out, and counted
 * when a search finds them.
 */
fun entryPickerContent(
    credentials: List<SnapshotCredential>,
    anchorId: String,
    query: String,
    sortOrder: CredentialSortOrder,
    canPick: (CredentialType) -> Boolean,
    matchRule: EntryMatchRule?,
): EntryPickerContent {
    val searching = query.isNotBlank()
    val found = credentials.filter { it.id != anchorId && (!searching || it.matchesSearch(query)) }
    val (pickable, hidden) = found.partition { canPick(it.type) }
    return EntryPickerContent(
        matches = matchRule?.let { rule -> pickable.filter(rule::matches).sortedWith(rule.order) }.orEmpty(),
        all = pickable.sortedWith(sortOrder.snapshotComparator()),
        hiddenByType = if (searching) hidden.size else 0,
    )
}
