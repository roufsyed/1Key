package com.roufsyed.onekey.feature.vault.presentation.screen

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import com.roufsyed.onekey.core.presentation.lockaware.LockAwareDialog
import com.roufsyed.onekey.core.presentation.util.recycleBinRestoreWindow

/**
 * Reframed delete confirmation. When the recycle bin is enabled it offers
 * Move to bin / Delete now / Cancel. When the bin is disabled the destructive
 * choice collapses to a single Delete button so the user isn't offered a
 * "move to bin" option that doesn't apply. The restore window comes from the
 * user's [retention] setting.
 */
@Composable
fun BulkDeleteDialog(
    count: Int,
    binEnabled: Boolean,
    retention: RecycleBinRetention,
    onMoveToBin: () -> Unit,
    onDeleteNow: () -> Unit,
    onCancel: () -> Unit,
) {
    val title = if (count == 1) "Delete this credential?" else "Delete $count credentials?"
    val subtitle = bulkDeleteMessage(count, binEnabled, retention)
    LockAwareDialog(
        onDismissRequest = onCancel,
        title = { Text(title) },
        text = { Text(subtitle) },
        confirmButton = {
            if (binEnabled) {
                TextButton(onClick = onMoveToBin) { Text("Move to bin") }
            } else {
                TextButton(onClick = onDeleteNow) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        dismissButton = {
            Row {
                if (binEnabled) {
                    TextButton(onClick = onDeleteNow) {
                        Text("Delete now", color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onCancel) { Text("Cancel") }
            }
        },
    )
}

/** The body of [BulkDeleteDialog]: where the items go, and for how long they can come back. */
internal fun bulkDeleteMessage(count: Int, binEnabled: Boolean, retention: RecycleBinRetention): String =
    if (binEnabled) {
        val moves = if (count == 1) "It moves to the recycle bin." else "They move to the recycle bin."
        "$moves ${recycleBinRestoreWindow(retention, count)}"
    } else {
        if (count == 1) "This is permanent - there's no recycle bin to restore from."
        else "This is permanent for all $count items - there's no recycle bin to restore from."
    }
