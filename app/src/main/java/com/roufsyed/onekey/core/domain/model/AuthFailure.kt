package com.roufsyed.onekey.core.domain.model

/**
 * Auth failures that reach the user. Each carries the text the user sees as its
 * message, so [runCatchingResult] turns it into an [AppResult.Error] with that text.
 * Only [WrongMasterPassword] and [WrongPin] count as failed attempts ([isWrongCredential]).
 */
sealed class AuthFailure(message: String) : IllegalStateException(message) {

    /** The stored password check does not accept the master password. */
    class WrongMasterPassword : AuthFailure("Incorrect master password. Please try again.")

    /** The stored PIN check does not accept the PIN. */
    class WrongPin : AuthFailure("Incorrect PIN. Please try again.")

    /**
     * A PIN or biometric unlock cannot work right now, for a reason that the master-password
     * unlock does not share, such as a PIN unlock whose stored PIN check cannot be read. [method]
     * says which unlock, with the text the user sees. Not a failed attempt: the unlock checked
     * nothing that the user gave.
     */
    class QuickUnlockUnavailable(val method: Method) : AuthFailure(method.text) {

        /** The unlock that cannot work, and the text that sends the user to the master password. */
        enum class Method(val text: String) {
            PIN("PIN unlock is not available right now. Use your master password."),
            BIOMETRIC("Biometric unlock is not available right now. Use your master password."),
        }
    }

    /** A save to the auth store did not reach storage, and it was undone. */
    class AuthStorageWrite : AuthFailure(
        "1Key could not save its settings. Nothing was changed. " +
            "Free up some storage space, then try again.",
    )

    /**
     * An earlier save to the auth store failed in this process, so 1Key makes no
     * more changes to it until it restarts.
     */
    class AuthStateReadOnly : AuthFailure(
        "1Key could not save its settings earlier. " +
            "Close 1Key completely and open it again, then try again.",
    )

    /** A value in the auth store could not be read, so nothing was written. */
    class CorruptAuthState : AuthFailure(
        "1Key could not read its settings. Nothing was changed. " +
            "Restart your phone and try again. " +
            "Do not uninstall 1Key - that would delete your vault.",
    )

    /**
     * An unlock that ran while the vault was open, a password, encryption strength or Secret Key
     * change, a PIN set, a turn-on of biometric unlock, or a PIN removal, found that the stored
     * vault key opened to another key than the one the open vault holds; or a password,
     * encryption strength or Secret Key change found that the two stored copies of the vault key
     * opened to different keys. An open vault stays open with the key it holds, and the unlock,
     * change, PIN set, turn-on or PIN removal saved, deleted and replaced nothing, apart from the
     * recovery that a strength or Secret Key change runs first (KdfMigrator.migrateTo,
     * KdfMigrator.runSecretKeyTransition).
     */
    class StoredCopyMismatch : AuthFailure(
        "1Key found a problem with a stored copy of your vault key. " +
            "Nothing was changed, and your vault stays open.",
    )

    /**
     * Secret Key is on, but no Secret Key is loaded in memory, so 1Key cannot use it.
     * An encrypted backup is then refused rather than written without it.
     */
    class SecretKeyNotLoaded : AuthFailure(MESSAGE) {
        companion object {
            /** The text the user sees, as a constant so that a screen can show it without this failure. */
            const val MESSAGE =
                "1Key couldn't load your Secret Key. " +
                    "Unlock with your master password, then try again."
        }
    }
}

/**
 * Whether this is a wrong master password or a wrong PIN. Of the failures of a password or PIN
 * check, only these two count as a failed attempt, lock the vault after too many, or tell the
 * user that what they typed is wrong. Every other one comes before the comparison, so it says
 * nothing about the guess, or after a match, so it says no more than a success would.
 */
fun Throwable.isWrongCredential(): Boolean =
    this is AuthFailure.WrongMasterPassword || this is AuthFailure.WrongPin
