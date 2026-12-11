package com.roufsyed.onekey.feature.vault.presentation.picker

import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.domain.url.HostExtractor
import com.roufsyed.onekey.core.domain.usecase.siteOf

/**
 * The strict "Matches" rule of the combine picker, for a candidate against
 * the [anchor] entry the combine starts from:
 *
 *  - both websites are readable and are the same site; or
 *  - at least one entry has no website, and either their titles cut at the
 *    first " - " are equal, or the cut title of the entry without a website
 *    is the brand name of the other entry's website, ignoring case.
 *
 * Never a candidate whose readable site differs from the anchor's, and never
 * a substring or fuzzy match: a look-alike site controls the title of the
 * entry its passkey creates. Equal usernames sort first, then the most
 * recently changed.
 */
class CombineMatchRule(private val anchor: SnapshotCredential) : EntryMatchRule {
    private val anchorSite = siteOf(anchor.url)
    private val anchorCut = cutTitle(anchor.title)
    private val anchorUsername = anchor.username.trim()

    /** What the matches are for: the anchor's site when it has a readable one. */
    val anchorHost: String? = anchorSite?.second

    override fun matches(candidate: SnapshotCredential): Boolean {
        val site = siteOf(candidate.url)
        if (anchorSite != null && site != null) return site == anchorSite
        val anchorHasWebsite = anchor.url.isNotBlank()
        val candidateHasWebsite = candidate.url.isNotBlank()
        if (anchorHasWebsite && candidateHasWebsite) return false
        val candidateCut = cutTitle(candidate.title)
        if (sameName(anchorCut, candidateCut)) return true
        return when {
            !anchorHasWebsite && candidateHasWebsite -> sameName(anchorCut, HostExtractor.registrableNameOf(candidate.url))
            anchorHasWebsite && !candidateHasWebsite -> sameName(candidateCut, HostExtractor.registrableNameOf(anchor.url))
            else -> false
        }
    }

    override val order: Comparator<SnapshotCredential> =
        compareByDescending<SnapshotCredential> { sameUsername(it) }.thenByDescending { it.updatedAt }

    private fun sameUsername(candidate: SnapshotCredential): Boolean =
        anchorUsername.isNotEmpty() && candidate.username.trim().equals(anchorUsername, ignoreCase = true)

    internal companion object {
        /** The title before its first " - ", trimmed: "GitHub - octocat" gives "GitHub". */
        fun cutTitle(title: String): String = title.substringBefore(" - ").trim()

        private fun sameName(a: String, b: String?): Boolean = a.isNotEmpty() && b != null && a.equals(b.trim(), ignoreCase = true)
    }
}
