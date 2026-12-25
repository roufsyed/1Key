package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.PasskeySummary
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import com.roufsyed.onekey.core.security.VaultLockedException
import javax.inject.Inject

/**
 * The three names of a passkey that the user can edit: the site name
 * ([rpName]), the username ([userName]) and the account name
 * ([userDisplayName]). They label the passkey in 1Key and in Android's
 * passkey chooser, and 1Key's same-account warnings compare usernames. None
 * of them is signed, sent to the site or matched against a site's request.
 */
data class PasskeyNames(
    val rpName: String,
    val userName: String,
    val userDisplayName: String,
) {
    /**
     * True when the username and the account name are both blank once each is
     * on one line and trimmed, as [toSaveOver] saves them. Such names are never
     * saved: Android refuses a passkey entry without a username, and 1Key gives
     * it the account name when the username is blank.
     */
    val needsAccountNameOrUsername: Boolean
        get() = userName.asSavedName().isEmpty() && userDisplayName.asSavedName().isEmpty()

    /**
     * These names as a save over [stored] writes them: each on one line and
     * trimmed. Null when they cannot be saved: the username and the account
     * name are both blank ([needsAccountNameOrUsername]), or the result equals
     * [stored], so a save would change nothing. The site name may be blank:
     * 1Key's passkey rows then show the site's address in its place.
     */
    fun toSaveOver(stored: PasskeyNames): PasskeyNames? {
        if (needsAccountNameOrUsername) return null
        val saved = PasskeyNames(
            rpName = rpName.asSavedName(),
            userName = userName.asSavedName(),
            userDisplayName = userDisplayName.asSavedName(),
        )
        return saved.takeIf { it != stored }
    }

    companion object {
        /** The names [passkey] holds now. */
        fun of(passkey: PasskeySummary): PasskeyNames = PasskeyNames(
            rpName = passkey.rpName,
            userName = passkey.userName,
            userDisplayName = passkey.userDisplayName,
        )
    }
}

/**
 * This name as it is saved: every line break replaced by a space, then
 * trimmed. A single-line text field still accepts a line break that is pasted
 * or committed by the keyboard. The line breaks are Unicode's: LF, VT, FF, CR,
 * NEL, LS and PS, with CR LF counted as one. Combine saves the label of a
 * value it keeps as a custom field the same way.
 */
internal fun String.asSavedName(): String {
    val crLfJoined = replace("\r\n", " ")
    return buildString(crLfJoined.length) {
        for (c in crLfJoined) append(if (c in LINE_BREAKS) ' ' else c)
    }.trim()
}

private const val LINE_BREAKS = "\n\u000B\u000C\r\u0085\u2028\u2029"

/** How editing a passkey's names ended. Anything but [SAVED] wrote nothing. */
enum class PasskeyNamesEditOutcome {
    SAVED,

    /** The passkey is gone, or its entry is in the recycle bin or gone. */
    GONE,

    VAULT_LOCKED,

    /** The write failed, or [PasskeyNames.toSaveOver] refused the names. */
    FAILED,
}

/** Saves the names the user gave one passkey. */
class EditPasskeyNamesUseCase @Inject constructor(
    private val repository: PasskeyRepository,
) {
    /**
     * Saves [edited] over the names [passkey] holds, as [PasskeyNames.toSaveOver]
     * gives them. Only the names change: the key, the passkey's identity and its
     * timestamps stay as they are. Names that rule refuses are not written.
     */
    suspend operator fun invoke(passkey: PasskeySummary, edited: PasskeyNames): PasskeyNamesEditOutcome {
        val names = edited.toSaveOver(PasskeyNames.of(passkey)) ?: return PasskeyNamesEditOutcome.FAILED
        val result = repository.updateNames(
            passkeyId = passkey.id,
            rpName = names.rpName,
            userName = names.userName,
            userDisplayName = names.userDisplayName,
        )
        return when (result) {
            is AppResult.Success -> if (result.data) PasskeyNamesEditOutcome.SAVED else PasskeyNamesEditOutcome.GONE
            is AppResult.Error -> when (result.exception) {
                is VaultLockedException -> PasskeyNamesEditOutcome.VAULT_LOCKED
                else -> PasskeyNamesEditOutcome.FAILED
            }
        }
    }
}
