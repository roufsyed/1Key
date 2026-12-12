package com.roufsyed.onekey.feature.vault.presentation.movepasskey

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.roufsyed.onekey.core.domain.usecase.PasskeyMoveOutcome
import com.roufsyed.onekey.core.presentation.lockaware.LockAwareDialog
import com.roufsyed.onekey.core.presentation.util.oneKeyTopBarColors
import com.roufsyed.onekey.feature.vault.presentation.combine.Notice
import com.roufsyed.onekey.feature.vault.presentation.picker.EntryPicker
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.PasskeyBadgesViewModel
import kotlinx.coroutines.flow.filterNotNull

/**
 * Moves one passkey to another entry: the shared entry picker, then a
 * confirmation. [onMoved] gets the entry it moved to, closes the screen and
 * returns true; the entry it left says where it went. It returns false when
 * this screen is not on top, and nothing happened.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MovePasskeyScreen(
    onClose: () -> Unit,
    onMoved: (targetId: String) -> Boolean,
    viewModel: MovePasskeyViewModel = hiltViewModel(),
    passkeyBadges: PasskeyBadgesViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val picker by viewModel.picker.collectAsStateWithLifecycle()
    val passkey by viewModel.passkey.collectAsStateWithLifecycle()
    val confirm by viewModel.confirm.collectAsStateWithLifecycle()
    val passkeyOwners by passkeyBadges.credentialIdsWithPasskeys.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()

    // A finished move is taken only while this screen is in front, so nothing
    // navigates under the Lock screen and no reason goes unseen: after unlock,
    // or back from the background, the screen takes it then.
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.ended.filterNotNull().collect { ended ->
                if (ended.outcome != PasskeyMoveOutcome.MOVED || onMoved(ended.targetId)) viewModel.taken(ended)
            }
        }
    }

    val step = state.step
    // Back waits while the move is written; the screen closes when it ends.
    BackHandler(enabled = step == MoveStep.MOVING) {}

    Scaffold(
        topBar = {
            TopAppBar(
                expandedHeight = 56.dp,
                colors = oneKeyTopBarColors(),
                title = { Text(MovePasskeyTexts.TITLE) },
                navigationIcon = {
                    IconButton(onClick = onClose, enabled = step != MoveStep.MOVING) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (step != MoveStep.PICKING) LinearProgressIndicator(Modifier.fillMaxWidth())
            val current = passkey
            if (current is MovedPasskey.Gone && step == MoveStep.PICKING) {
                Notice(MovePasskeyTexts.GONE)
            } else {
                state.notice?.let { Notice(it) }
                val rpId = (current as? MovedPasskey.Ready)?.summary?.rpId
                EntryPicker(
                    state = picker,
                    query = state.query,
                    onQueryChange = viewModel::setQuery,
                    helper = MovePasskeyTexts.helper(rpId),
                    tooLargeHelper = MovePasskeyTexts.TOO_LARGE,
                    matchesHeader = rpId?.let(MovePasskeyTexts::matchesHeader),
                    emptyText = MovePasskeyTexts.EMPTY,
                    // Every type can take a passkey, so a search hides nothing.
                    hiddenFooter = { "" },
                    passkeyOwners = passkeyOwners,
                    listState = listState,
                    onPick = { viewModel.pick(it.id) },
                )
            }
        }
    }

    confirm
        ?.takeIf { step == MoveStep.PICKING && it.targetId == state.pendingTargetId }
        ?.let { MovePasskeyDialog(confirm = it, onMove = viewModel::move, onCancel = viewModel::cancel) }
}

/** Confirms the move. Its open state lives in the view model, which closes it on lock. */
@Composable
private fun MovePasskeyDialog(confirm: MoveConfirm, onMove: () -> Unit, onCancel: () -> Unit) {
    LockAwareDialog(
        onDismissRequest = onCancel,
        icon = { Icon(Icons.AutoMirrored.Outlined.DriveFileMove, contentDescription = null) },
        title = { Text(MovePasskeyTexts.CONFIRM_TITLE) },
        text = {
            Column {
                Text(confirm.text)
                confirm.blocker?.let { DialogFlag(it, Icons.Outlined.ErrorOutline, problem = true) }
                confirm.warning?.let { DialogFlag(it, Icons.Outlined.WarningAmber, problem = false) }
            }
        },
        confirmButton = {
            TextButton(onClick = onMove, enabled = confirm.canMove) { Text(MovePasskeyTexts.MOVE) }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text(MovePasskeyTexts.CANCEL) } },
    )
}

/** A problem or warning: always an icon and text, never colour alone. */
@Composable
private fun DialogFlag(text: String, icon: ImageVector, problem: Boolean) {
    val tint = if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary
    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.Top) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}
