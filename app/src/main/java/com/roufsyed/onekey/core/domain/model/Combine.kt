package com.roufsyed.onekey.core.domain.model

/**
 * Two active entries read for combining, at one moment. [survivor] keeps its
 * id and receives everything; [absorbed] is merged into it and then goes to
 * the recycle bin, or is deleted when the bin is off.
 */
class CombineSource(
    val survivor: Credential,
    val absorbed: Credential,
    /**
     * The passkeys each entry holds, as every passkey list shows them: one
     * that cannot be decrypted is left out, and still moves with the entry.
     */
    val survivorPasskeys: List<PasskeySummary>,
    val absorbedPasskeys: List<PasskeySummary>,
    /** History rows each entry holds now. The commit moves the absorbed entry's rows over and keeps the newest 20. */
    val survivorHistoryCount: Int,
    val absorbedHistoryCount: Int,
    /** Passwords found in each entry's history, so the review can label an option as an older password. */
    val survivorHistoryPasswords: Set<String>,
    val absorbedHistoryPasswords: Set<String>,
    /**
     * Both entries and the passkeys each owned, as read. [CombineCommit] hands
     * it back, and the commit refuses when anything in it changed since.
     * Two loads with nothing changed in between give equal revisions.
     */
    val revision: EntryRevision,
)

/** The entry [entryId] is in the recycle bin or gone. */
class EntryNotActiveException(val entryId: String) : NoSuchElementException("Entry $entryId is not active")

/** One combine, as decided on the review. */
class CombineCommit(
    /**
     * The combined entry. Its id must be the survivor's and it must be active.
     * The commit stamps `updatedAt`; every other value is stored as given.
     */
    val result: Credential,
    /**
     * The survivor's title, username, password and website before the
     * combine, kept in its history dated just below the commit; null when the
     * combine changes none of them. Nothing else of it is stored.
     */
    val survivorBefore: Credential?,
    /**
     * The absorbed entry's title, username, password and website, kept in the
     * survivor's history dated just below [survivorBefore]; null when they add
     * nothing. Nothing else of it is stored.
     */
    val absorbedBefore: Credential?,
    /** True: the absorbed entry goes to the recycle bin. False: it is deleted for good. */
    val recycleBinEnabled: Boolean,
    /** [CombineSource.revision] of the load the review was built from. */
    val revision: EntryRevision,
)

/** How a combine commit ended. Anything but [COMBINED] wrote nothing. */
enum class CombineCommitResult {
    /** Everything was written in one transaction. */
    COMBINED,

    /** An entry or the passkeys of one changed, went to the bin or were deleted since the load. */
    CHANGED,

    /** An entry still uses an old storage format that 1Key is converting; try again in a moment. */
    NOT_READY,

    /** The vault locked before anything was encrypted. */
    VAULT_LOCKED,

    /** Something unexpected failed; the transaction rolled back. */
    FAILED,
}

/** How moving one passkey to another entry ended. Anything but [MOVED] wrote nothing. */
enum class PasskeyMoveResult {
    MOVED,

    /** The passkey left its entry or is gone, or either entry is in the recycle bin or gone. */
    CHANGED,

    FAILED,
}
