package com.roufsyed.onekey.feature.vault.presentation.movepasskey

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.CredentialHistoryRepository
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * Reads what the message on the entry a passkey left needs, at the moment it
 * shows: the title of the entry it moved to, the passkeys still on the entry
 * it left, and whether that entry's history keeps an old password. History
 * read while the vault is locked is empty, so a read then counts as unknown.
 */
class PasskeyMovedMessageReader @Inject constructor(
    private val credentialRepository: CredentialRepository,
    private val passkeyRepository: PasskeyRepository,
    private val historyRepository: CredentialHistoryRepository,
    private val authRepository: AuthRepository,
) {

    /** The message for [source], the entry the passkey left as it is shown now, after a move to [targetId]. */
    suspend fun read(source: Credential?, targetId: String): PasskeyMovedMessage {
        val targetTitle = (credentialRepository.getCredential(targetId) as? AppResult.Success)?.data?.title
        val passkeysLeft = source?.let { (passkeyRepository.countForCredential(it.id) as? AppResult.Success)?.data }
        val oldPasswords = source?.let { oldPasswordsIn(it.id) }
        return passkeyMovedMessage(source, passkeysLeft, oldPasswords, targetTitle)
    }

    private suspend fun oldPasswordsIn(credentialId: String): Boolean? = try {
        val any = historyRepository.observeHistory(credentialId).first().any { it.password.isNotEmpty() }
        any.takeIf { authRepository.isUnlocked().first() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}
