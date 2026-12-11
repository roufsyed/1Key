package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.ConditionalSaveResult
import com.roufsyed.onekey.core.domain.model.runCatchingResult
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.domain.repository.TagRepository
import javax.inject.Inject

class DeleteTagUseCase @Inject constructor(
    private val tagRepository: TagRepository,
    private val credentialRepository: CredentialRepository,
) {
    suspend operator fun invoke(name: String): AppResult<Unit> = runCatchingResult {
        val credentials = when (val r = credentialRepository.getAllCredentials()) {
            is AppResult.Success -> r.data
            is AppResult.Error -> throw r.exception
        }

        // Strip the deleted tag from every credential that carries it. The list
        // above only says which entries to visit: on a large vault the loop takes
        // a while, and an entry edited meanwhile must keep that edit, so each one
        // is read again and saved only if unchanged since that read.
        credentials
            .filter { name in it.tags }
            .forEach { removeTag(it.id, name) }

        // Only delete the tag entry once all credentials are clean.
        when (val r = tagRepository.deleteTag(name)) {
            is AppResult.Error -> throw r.exception
            else -> Unit
        }
    }

    private suspend fun removeTag(id: String, name: String) {
        repeat(MAX_ATTEMPTS) {
            val editable = when (val read = credentialRepository.getForUpdate(id)) {
                is AppResult.Success -> read.data
                // Moved to the recycle bin or deleted since the list was read: nothing to strip.
                is AppResult.Error -> if (read.exception is NoSuchElementException) return else throw read.exception
            }
            val fresh = editable.credential
            if (name !in fresh.tags) return
            when (val saved = credentialRepository.saveIfUnchanged(fresh.copy(tags = fresh.tags - name), editable.revision)) {
                is AppResult.Success -> if (saved.data == ConditionalSaveResult.SAVED) return
                is AppResult.Error -> throw saved.exception
            }
            // Changed between the read and the save: read it again.
        }
        throw IllegalStateException("An entry kept changing while the category was being removed. Try again.")
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
    }
}
