package com.roufsyed.onekey.core.domain.model

/**
 * Auth failures that reach the user. Each carries the text the user sees as its
 * message, so [runCatchingResult] turns it into an [AppResult.Error] with that text.
 */
sealed class AuthFailure(message: String) : IllegalStateException(message) {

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
     * An unlock ran while the vault was open, and the stored vault key opened to another key
     * than the one the open vault holds. The vault stays open with the key it holds, and the
     * unlock saved, deleted and replaced nothing.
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
