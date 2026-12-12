package com.roufsyed.onekey.core.presentation.message

import com.roufsyed.onekey.core.domain.usecase.CombineOutcome
import com.roufsyed.onekey.core.domain.usecase.PasskeyMoveOutcome
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A message for the app-root snackbar about work that can outlive its screen.
 * It holds a kind and entry ids, never decrypted text: the text is built when
 * the message is shown, after unlock ([appMessageDisplay]).
 */
sealed interface AppMessage {
    /** A combine ended with [outcome]. */
    data class CombineEnded(val outcome: CombineOutcome) : AppMessage

    /** The entry a combine review started from left the vault, so the review closed. */
    data object CombineEntryGone : AppMessage

    /** A passkey move ended with [outcome] after its screen was gone; [targetId] is the entry it was moving to. */
    data class PasskeyMoveEnded(val outcome: PasskeyMoveOutcome, val targetId: String) : AppMessage
}

/**
 * Messages waiting for the app-root snackbar. Work that can finish while the
 * vault is locked posts here instead of showing a snackbar itself, so no title
 * appears over the Lock screen and nothing decrypted waits while locked.
 * Messages live in memory only.
 */
@Singleton
class AppMessageCenter @Inject constructor() {
    private val queue = MutableStateFlow<List<AppMessage>>(emptyList())

    /** The messages not shown yet, oldest first. */
    val pending: StateFlow<List<AppMessage>> = queue.asStateFlow()

    fun post(message: AppMessage) {
        queue.update { it + message }
    }

    /**
     * Runs [deliver] while [unlocked] says the vault is unlocked, until
     * cancelled. A lock cancels the message on screen, which stays queued and
     * is shown again after unlock. Pass a flow that follows the lock while the
     * app is in the background too, so a lock there also takes the message
     * down and no title waits on screen while locked.
     */
    suspend fun deliverWhileUnlocked(unlocked: Flow<Boolean>, show: suspend (AppMessage) -> Unit) {
        unlocked.distinctUntilChanged().collectLatest { isUnlocked -> if (isUnlocked) deliver(show) }
    }

    /**
     * Shows the messages one at a time through [show], oldest first, until
     * cancelled. Run it only while the vault is unlocked. A message leaves the
     * queue once [show] returns, so one cut off by a cancellation, such as the
     * vault locking while it is on screen, is shown again by the next call.
     */
    suspend fun deliver(show: suspend (AppMessage) -> Unit): Nothing {
        while (true) {
            val next = queue.first { it.isNotEmpty() }[0]
            show(next)
            queue.update { messages ->
                val index = messages.indexOfFirst { it === next }
                if (index < 0) messages else messages.toMutableList().apply { removeAt(index) }
            }
        }
    }
}
