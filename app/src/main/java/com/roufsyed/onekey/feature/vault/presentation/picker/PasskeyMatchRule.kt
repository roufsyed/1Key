package com.roufsyed.onekey.feature.vault.presentation.picker

import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.domain.url.HostExtractor

/**
 * The "Matches" rule of the picker that moves a passkey: the entries whose
 * website is the passkey's site, by the same rule the passkey save sheet uses
 * (`PasskeySaveTarget.sheet`): the host of the entry's URL equals the rpId
 * without "www.". No other matching: a look-alike site never matches. The
 * most recently changed come first.
 */
class PasskeyMatchRule(rpId: String) : EntryMatchRule {
    private val site = rpId.removePrefix("www.")

    override fun matches(candidate: SnapshotCredential): Boolean = HostExtractor.hostOf(candidate.url) == site

    override val order: Comparator<SnapshotCredential> = compareByDescending { it.updatedAt }
}
