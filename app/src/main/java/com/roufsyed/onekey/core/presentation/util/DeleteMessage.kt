package com.roufsyed.onekey.core.presentation.util

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult

/**
 * Shows the message after a delete. A delete to the recycle bin ([undoable]) offers Undo
 * and a close button; a permanent delete offers neither.
 *
 * The duration is always given. With an action label and no duration, Material 3 keeps
 * the message up until it is tapped: it then stays on every screen the host covers,
 * hides the screen's own messages and buttons beneath it, and holds back every message
 * queued behind it on the same host.
 */
suspend fun SnackbarHostState.showDeleteMessage(message: String, undoable: Boolean): SnackbarResult =
    showSnackbar(
        message = message,
        actionLabel = if (undoable) "Undo" else null,
        withDismissAction = undoable,
        duration = if (undoable) SnackbarDuration.Long else SnackbarDuration.Short,
    )
