package com.roufsyed.onekey.core.domain.model

/**
 * An entry's stored state at the moment it was read, opaque outside the data
 * layer. A conditional save compares the stored row with it and refuses when
 * anything changed in between, so a read-modify-write never reverts another
 * writer's change.
 */
interface EntryRevision

/** An active entry read for a read-modify-write, with the revision a conditional save checks. */
class EditableCredential(
    val credential: Credential,
    val revision: EntryRevision,
)

/** Result of a conditional save. */
enum class ConditionalSaveResult {
    /** The stored row was still the one that was read, and the new values replaced it. */
    SAVED,

    /** The row changed, moved to the recycle bin or was deleted since it was read; nothing was written. */
    CHANGED,
}
