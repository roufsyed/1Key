package com.roufsyed.onekey.feature.importexport.domain

import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.Passkey

data class ImportResult(
    /** Brand-new credentials inserted (no match in active or recycle bin). */
    val imported: Int,
    /** Existing credentials that were enriched by silently merging compatible fields. */
    val autoMerged: Int = 0,
    /** Conflicting credentials merged into existing per the user's choice. */
    val mergedOnConflict: Int = 0,
    /** Conflicting credentials inserted as separate items per the user's choice. */
    val addedSeparately: Int = 0,
    /** Items restored from the recycle bin as part of the merge. */
    val restoredFromBin: Int = 0,
    val skipped: List<SkippedCredential>,
    val failed: List<FailedEntry>,
    /**
     * Passkeys written to the vault by this import. The import from Settings writes no passkey
     * that it found in the vault or that it wrote earlier in the same import; a restore into a
     * new vault skips none, so each copy of a passkey that it writes counts.
     */
    val importedPasskeys: Int = 0,
    /**
     * Passkeys of the file that this import tried to write and could not, because the vault
     * refused or failed to save them. A passkey is its relying party with its WebAuthn
     * credential ID, as the import's de-duplication tells passkeys apart: copies of one passkey
     * whose saves all failed count once, and a passkey does not count once a copy of it was
     * written. Not counted: a passkey that the import from Settings found in the vault, which it
     * does not try to write, and one that the importer could not read ([unreadablePasskeys]).
     * When that import cannot list the vault's passkeys of a relying party, it does not know
     * which of them the vault holds, so one that the vault holds already can count if its save
     * fails.
     */
    val unsavedPasskeys: Int = 0,
    /** Passkeys in the file that the importer could not read ([ParsedImport.unreadablePasskeys]). */
    val unreadablePasskeys: Int = 0,
)

data class ParsedImport(
    val credentials: List<Credential>,
    val failed: List<FailedEntry>,
    /**
     * Passkeys in the file that belong to the [credentials] but that the importer could not
     * read, so they are missing from them. Only the JSON importer counts them here, from the
     * `passkeys` array that an entry of a 1Key backup carries. An entry that could not be read
     * is in [failed] alone, its passkeys with it, and the KeePass XML importer reports a passkey
     * that it cannot read as a [FailedEntry] instead.
     */
    val unreadablePasskeys: Int = 0,
) {
    /** Passkeys carried by the parsed credentials; shown in the import preview. */
    val passkeyCount: Int get() = credentials.sumOf { it.passkeys.size }
}

data class SkippedCredential(
    val title: String,
    val username: String,
    val reason: SkipReason,
)

enum class SkipReason {
    DUPLICATE_ID,
    DUPLICATE_TITLE_USERNAME,
}

data class FailedEntry(
    val rowIndex: Int,
    val reason: String,
)

/**
 * Pre-flight classification of an import. Built by [com.roufsyed.onekey.core.domain.usecase.ImportVaultUseCase.planImport]
 * and applied by [com.roufsyed.onekey.core.domain.usecase.ImportVaultUseCase.applyPlan] once the user
 * has chosen a [ConflictResolution].
 */
data class ImportPlan(
    val newItems: List<Credential>,
    val autoMerges: List<MergePair>,
    val conflicts: List<ConflictPair>,
    val skipped: List<SkippedCredential>,
    val failed: List<FailedEntry>,
    /**
     * Passkeys from credentials skipped as DUPLICATE_ID. The credential row
     * already exists on this device, but a passkey added to it on another
     * device must still arrive (plan section 9.3), so these are saved onto the
     * existing row when the plan is applied.
     */
    val passkeyAttachments: List<Passkey> = emptyList(),
    /** Passkeys in the file that the importer could not read ([ParsedImport.unreadablePasskeys]). */
    val unreadablePasskeys: Int = 0,
) {
    /** True when the plan can be applied silently - no user decision needed. */
    val needsConflictResolution: Boolean get() = conflicts.isNotEmpty()
}

/** A clean (no-conflict) merge: fill compatible fields from [incoming] into [existing]. */
data class MergePair(
    val existing: Credential,
    val incoming: Credential,
    /** True if [existing] currently lives in the recycle bin and will be restored on apply. */
    val restoreFromBin: Boolean,
)

/** A merge with at least one field clash - needs a user decision. */
data class ConflictPair(
    val existing: Credential,
    val incoming: Credential,
    /** Field names with non-empty differing values, e.g. ["password", "notes"]. */
    val conflictingFields: List<String>,
    val restoreFromBin: Boolean,
)

/** What to do with conflicts: merge into existing (existing wins), or add as a separate item. */
enum class ConflictResolution { MERGE, ADD_AS_SEPARATE }

/**
 * Result of a `parseEncrypted` call. Three terminal states:
 *  - [Success] - the file decrypted and parsed; carries the [ParsedImport].
 *  - [Failure] - the file is corrupt, the password is wrong, the format is
 *    unrecognised, or any other error surfaced with a user-facing message.
 *  - [SecretKeyRequired] - the file is a V5 envelope whose FLAGS bit 0 is
 *    set but the caller passed no SK. The ViewModel pivots to the SK
 *    scanner UI, retrieves the user's SK, and calls `parseEncrypted` again
 *    with the [BackupEncryption.SecretKeyRequiredException.createdAtMs] /
 *    [BackupEncryption.SecretKeyRequiredException.vaultVersion] available
 *    for display ("This backup was taken on Jun 10, vault v42, scan your
 *    Secret Key to restore").
 *
 * Using a sealed interface rather than [com.roufsyed.onekey.core.domain.model.AppResult]
 * is deliberate: the SK-required pivot is not a failure but a control-flow
 * branch the UI is expected to handle. Squeezing it into AppResult.Error
 * would force string-matching in the UI layer and would prevent the
 * timestamp / vault-version metadata from flowing through.
 */
sealed interface EncryptedParseResult {
    data class Success(val parsed: ParsedImport) : EncryptedParseResult
    data class Failure(val throwable: Throwable, val message: String) : EncryptedParseResult
    data class SecretKeyRequired(val createdAtMs: Long, val vaultVersion: Int) : EncryptedParseResult
}

