package com.roufsyed.onekey.feature.vault.presentation.screen

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import com.roufsyed.onekey.core.presentation.util.oneKeyTopBarColors
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import com.roufsyed.onekey.core.presentation.lockaware.LockAwareDialog
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.RecycleBinEvent
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.RecycleBinItem
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.RecycleBinViewModel
import kotlinx.coroutines.flow.collectLatest

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecycleBinScreen(
    onBack: () -> Unit,
    viewModel: RecycleBinViewModel = hiltViewModel(),
) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    val isWorking by viewModel.isWorking.collectAsStateWithLifecycle()
    val retention by viewModel.retention.collectAsStateWithLifecycle()
    val pendingConflict by viewModel.pendingConflict.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    var pendingPurge by remember { mutableStateOf<RecycleBinItem?>(null) }
    var showEmptyDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.events.collectLatest { event ->
            val message = when (event) {
                is RecycleBinEvent.Restored -> "Restored \"${event.title}\""
                is RecycleBinEvent.Merged -> "Merged \"${event.title}\" into the existing item"
                is RecycleBinEvent.Purged -> "\"${event.title}\" deleted permanently"
                is RecycleBinEvent.Emptied -> if (event.count == 1) "1 item deleted permanently" else "${event.count} items deleted permanently"
                is RecycleBinEvent.Error -> event.message
            }
            snackbarHostState.showSnackbar(message)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                expandedHeight = 56.dp,
                colors = oneKeyTopBarColors(),
                title = { Text("Recycle bin") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (items.isNotEmpty()) {
                        TextButton(
                            onClick = { showEmptyDialog = true },
                            enabled = !isWorking,
                        ) {
                            Text("Empty bin", color = MaterialTheme.colorScheme.error)
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        if (items.isEmpty()) {
            EmptyBinState(modifier = Modifier.padding(padding), retention = retention)
        } else {
            Column(modifier = Modifier.padding(padding).fillMaxSize()) {
                BinHeader(count = items.size, retention = retention)
                LazyColumn(
                    modifier = Modifier.preferredFrameRate(FrameRateCategory.High),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(items, key = { it.credential.id }) { item ->
                        RecycleBinRow(
                            item = item,
                            enabled = !isWorking,
                            onRestore = { viewModel.restore(item) },
                            onDelete = { pendingPurge = item },
                        )
                    }
                }
            }
        }
    }

    pendingPurge?.let { item ->
        LockAwareDialog(
            onDismissRequest = { pendingPurge = null },
            icon = { Icon(Icons.Default.DeleteForever, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Delete \"${item.credential.title}\" permanently?") },
            text = { Text("This action cannot be undone. The credential and its history will be erased.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.purge(item)
                        pendingPurge = null
                    },
                ) {
                    Text("Delete forever", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingPurge = null }) { Text("Cancel") }
            },
        )
    }

    if (showEmptyDialog) {
        LockAwareDialog(
            onDismissRequest = { showEmptyDialog = false },
            icon = { Icon(Icons.Default.DeleteSweep, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Empty the recycle bin?") },
            text = {
                Text(
                    "All ${items.size} item${if (items.size == 1) "" else "s"} in the bin will be deleted " +
                        "permanently. This action cannot be undone.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.emptyAll()
                        showEmptyDialog = false
                    },
                ) {
                    Text("Empty bin", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showEmptyDialog = false }) { Text("Cancel") }
            },
        )
    }

    pendingConflict?.let { conflict ->
        RestoreConflictDialog(
            title = conflict.binItem.title,
            username = conflict.binItem.username,
            canMerge = conflict.canMerge,
            onMerge = viewModel::resolveConflictByMerging,
            onKeepBoth = viewModel::resolveConflictByKeepingBoth,
            onCancel = viewModel::cancelConflict,
        )
    }
}

@Composable
private fun BinHeader(count: Int, retention: RecycleBinRetention) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Default.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(12.dp))
            Text(
                retentionHeaderText(retention),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun retentionHeaderText(retention: RecycleBinRetention): String = when (retention) {
    RecycleBinRetention.NEVER ->
        "Items here stay until you delete or empty them. Auto-clear is off - change it in Settings."
    else ->
        "Items here are kept for ${retention.label.lowercase()}, then deleted automatically. You can restore any of them before that."
}

@Composable
private fun RecycleBinRow(
    item: RecycleBinItem,
    enabled: Boolean,
    onRestore: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                item.credential.title.ifBlank { "(untitled)" },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            if (item.credential.username.isNotBlank()) {
                Text(
                    item.credential.username,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                purgeLabel(item.daysUntilPurge),
                style = MaterialTheme.typography.labelSmall,
                color = if (item.daysUntilPurge != null && item.daysUntilPurge <= 3)
                    MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onRestore, enabled = enabled) {
                    Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Restore")
                }
                TextButton(onClick = onDelete, enabled = enabled) {
                    Icon(
                        Icons.Default.DeleteForever,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("Delete now", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun EmptyBinState(modifier: Modifier = Modifier, retention: RecycleBinRetention) {
    val subtitle = when (retention) {
        RecycleBinRetention.NEVER ->
            "Deleted credentials will wait here until you remove them - auto-clear is off."
        else ->
            "Deleted credentials wait here for ${retention.label.lowercase()} before being removed for good."
    }
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(32.dp),
        ) {
            Icon(
                Icons.Default.Delete,
                contentDescription = null,
                modifier = Modifier.size(72.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            Text(
                "Recycle bin is empty",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

private fun purgeLabel(days: Int?): String = when {
    days == null -> "Won't auto-clear"
    days <= 0 -> "Will be deleted any moment"
    days == 1 -> "Deletes in 1 day"
    else -> "Deletes in $days days"
}
