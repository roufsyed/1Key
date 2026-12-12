package com.roufsyed.onekey.feature.vault.presentation.movepasskey

/** The texts of the screen that moves one passkey to another entry. */
internal object MovePasskeyTexts {
    const val TITLE = "Move passkey to"
    const val EMPTY = "There are no other entries to move this passkey to."
    const val TOO_LARGE = "Moving passkeys isn't available in a vault this large."
    const val GONE = "This passkey is no longer in this entry."
    const val CONFIRM_TITLE = "Move this passkey?"
    const val MOVE = "Move"
    const val CANCEL = "Cancel"

    /** [rpId] is null until the passkey is read. */
    fun helper(rpId: String?): String =
        if (rpId == null) {
            "Choose the entry this passkey belongs in."
        } else {
            "Choose the entry this passkey belongs in. It keeps working on $rpId as before."
        }

    fun matchesHeader(rpId: String): String = "Matches for $rpId"

    /** For example: The passkey for octocat on github.com moves to "GitHub" (me@x.com). */
    fun confirm(userName: String, rpId: String, targetTitle: String, targetUsername: String): String {
        val target = if (targetUsername.isBlank()) named(targetTitle) else "${named(targetTitle)} ($targetUsername)"
        return "The passkey for ${account(userName, rpId)} moves to $target. " +
            "It signs in exactly as before; nothing changes on the site."
    }

    fun alreadyHolds(targetTitle: String): String = "${namedFirst(targetTitle)} already holds this passkey."

    /** [count] is how many passkeys the entry will hold for this account once this one moves in. */
    fun sameAccount(targetTitle: String, count: Int, userName: String, rpId: String): String {
        val howMany = if (count == 2) "two" else "$count"
        return "${namedFirst(targetTitle)} will hold $howMany passkeys for ${account(userName, rpId)}."
    }

    private fun account(userName: String, rpId: String): String = if (userName.isBlank()) rpId else "$userName on $rpId"

    private fun named(title: String): String = if (title.isBlank()) "the chosen entry" else "\"$title\""

    private fun namedFirst(title: String): String = if (title.isBlank()) "The chosen entry" else "\"$title\""
}
