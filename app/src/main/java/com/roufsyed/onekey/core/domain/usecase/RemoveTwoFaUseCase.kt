package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.map
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import javax.inject.Inject

/**
 * Remove on the 2FA tab. An entry that holds anything besides its 2FA (see
 * [holdsMoreThanTwoFa]) loses only the 2FA and keeps everything else. An entry
 * that is nothing but a 2FA is handled as the user agreed in the dialog
 * ([IfOnlyTwoFa]): kept without its 2FA, moved to the recycle bin, or deleted
 * permanently when the bin is off.
 *
 * The decision is made from the stored entry, read again here, not from the
 * row the user pressed, so a password or passkey added since the list last
 * drew still counts, and the entry is never removed when it holds more than
 * the dialog showed. Passkeys are counted from the plaintext owner column
 * ([PasskeyRepository.countForCredential]), never from a decrypted list, which
 * is empty while the vault is locked. An entry holding a passkey is therefore
 * never deleted by this path.
 *
 * The entry is saved through the repository rather than [SaveCredentialUseCase]:
 * clearing one field of an entry that is already stored must not be refused
 * over the entry's other fields, such as a blank title left by an import.
 */
class RemoveTwoFaUseCase @Inject constructor(
    private val credentialRepository: CredentialRepository,
    private val passkeyRepository: PasskeyRepository,
    private val deleteCredential: DeleteCredentialUseCase,
    private val hardDeleteCredential: HardDeleteCredentialUseCase,
) {

    /** What the user agreed to in the dialog for an entry that holds nothing but its 2FA. */
    enum class IfOnlyTwoFa {
        /** The dialog said only the 2FA goes. */
        KEEP_ENTRY,

        /** The dialog said the entry moves to the recycle bin. */
        MOVE_TO_BIN,

        /** The dialog said the entry is removed for good (recycle bin off). */
        DELETE_PERMANENTLY,
    }

    enum class Outcome {
        /** Only the 2FA was removed; the entry and everything else in it stay. */
        TWO_FA_REMOVED,

        /** The entry held only the 2FA and is now in the recycle bin. */
        MOVED_TO_BIN,

        /** The entry held only the 2FA and is deleted permanently. */
        DELETED,

        /** Nothing to do: the entry, or its 2FA, was already gone. */
        NOTHING_TO_REMOVE,
    }

    suspend operator fun invoke(credentialId: String, ifOnlyTwoFa: IfOnlyTwoFa): AppResult<Outcome> {
        val credential = when (val read = credentialRepository.getCredential(credentialId)) {
            is AppResult.Success -> read.data
            is AppResult.Error ->
                return if (read.exception is NoSuchElementException) AppResult.Success(Outcome.NOTHING_TO_REMOVE) else read
        }
        if (credential.otpParams == null) return AppResult.Success(Outcome.NOTHING_TO_REMOVE)

        val passkeyCount = when (val count = passkeyRepository.countForCredential(credentialId)) {
            is AppResult.Success -> count.data
            is AppResult.Error -> return count
        }
        val keepEntry = ifOnlyTwoFa == IfOnlyTwoFa.KEEP_ENTRY ||
            credential.holdsMoreThanTwoFa(holdsPasskeys = passkeyCount > 0)
        return when {
            keepEntry ->
                credentialRepository.saveCredential(credential.copy(otpParams = null)).map { Outcome.TWO_FA_REMOVED }
            ifOnlyTwoFa == IfOnlyTwoFa.MOVE_TO_BIN ->
                deleteCredential(credentialId).map { Outcome.MOVED_TO_BIN }
            else ->
                hardDeleteCredential(credentialId).map { Outcome.DELETED }
        }
    }
}

/**
 * Whether this entry holds anything besides its 2FA: a password, notes, a
 * website, custom fields or a passkey. The title, username and categories do
 * not count, because they only label the 2FA. Removing the 2FA keeps such an
 * entry, and the 2FA tab marks its row as belonging to a login.
 */
fun Credential.holdsMoreThanTwoFa(holdsPasskeys: Boolean): Boolean =
    holdsPasskeys ||
        password.isNotEmpty() ||
        notes.isNotEmpty() ||
        url.isNotEmpty() ||
        customFields.isNotEmpty()
