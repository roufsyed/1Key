package com.roufsyed.onekey.feature.vault.presentation.combine

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.roufsyed.onekey.core.presentation.util.oneKeyTopBarColors
import com.roufsyed.onekey.feature.vault.presentation.picker.CombinePickerTexts
import com.roufsyed.onekey.feature.vault.presentation.picker.CombineMatchRule
import com.roufsyed.onekey.feature.vault.presentation.picker.EntryPicker
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.PasskeyBadgesViewModel

/**
 * Combining the entry the user came from with another one: the picker, then
 * the review. One route; the steps live in [CombineViewModel].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CombineScreen(
    onClose: () -> Unit,
    viewModel: CombineViewModel = hiltViewModel(),
    passkeyBadges: PasskeyBadgesViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val picker by viewModel.picker.collectAsStateWithLifecycle()
    val survivor by viewModel.survivor.collectAsStateWithLifecycle()
    val passkeyOwners by passkeyBadges.credentialIdsWithPasskeys.collectAsStateWithLifecycle()
    // Hoisted above the steps so the picker's scroll position survives a visit to the review,
    // and the review's survives a lock. A review of another entry starts at the top.
    val pickerListState = rememberLazyListState()
    val reviewScrollState = key(state.review?.absorbedId) { rememberScrollState() }

    // The close request is handled only while this screen is showing, so
    // nothing navigates while the Lock screen is on top: after unlock the
    // screen resumes and closes then. It never pops the Lock screen.
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.closeRequests.collect { onClose() }
        }
    }

    val step = state.step
    // On the review Back returns to the picker; while committing it is ignored.
    BackHandler(enabled = step == CombineStep.Review || step == CombineStep.Committing || step == CombineStep.Error) {
        viewModel.back()
    }

    val survivorTitle = survivor?.title.orEmpty()
    Scaffold(
        topBar = {
            TopAppBar(
                expandedHeight = 56.dp,
                colors = oneKeyTopBarColors(),
                title = { Text(if (step == CombineStep.Picker) CombinePickerTexts.title(survivorTitle) else CombineTexts.TOP_BAR) },
                navigationIcon = {
                    IconButton(
                        onClick = { if (!viewModel.back()) onClose() },
                        enabled = step != CombineStep.Committing,
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
        bottomBar = {
            val review = state.review
            val plan = review?.plan
            val resolution = review?.resolution
            if ((step == CombineStep.Review || step == CombineStep.Committing) && plan != null && resolution != null) {
                CombineBar(
                    committing = step == CombineStep.Committing,
                    enabled = step == CombineStep.Review && resolution.result != null,
                    reason = CombineTexts.disabledReason(plan, resolution),
                    onCombine = viewModel::combine,
                )
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (step) {
                CombineStep.Picker -> Column {
                    state.pickerNotice?.let { Notice(it) }
                    val anchor = survivor
                    EntryPicker(
                        state = picker,
                        query = state.query,
                        onQueryChange = viewModel::setQuery,
                        helper = CombinePickerTexts.helper(survivorTitle),
                        tooLargeHelper = CombinePickerTexts.TOO_LARGE,
                        matchesHeader = anchor?.let { CombinePickerTexts.matchesHeader(CombineMatchRule(it).anchorHost, it.title) },
                        emptyText = CombinePickerTexts.EMPTY,
                        hiddenFooter = CombinePickerTexts::hiddenFooter,
                        passkeyOwners = passkeyOwners,
                        listState = pickerListState,
                        onPick = { viewModel.pick(it.id) },
                    )
                }
                CombineStep.Review, CombineStep.Committing -> state.review?.let { review ->
                    CombineReview(
                        review = review,
                        enabled = step == CombineStep.Review,
                        scrollState = reviewScrollState,
                        onTitle = viewModel::chooseTitle,
                        onSignIn = viewModel::chooseSignIn,
                        onWebsite = viewModel::chooseWebsite,
                        onConfirmSite = viewModel::confirmSite,
                        onTwoFa = viewModel::chooseTwoFa,
                        onKeepOther = viewModel::keepOther,
                        onKeptLabel = viewModel::setKeptLabel,
                        // Edge to edge, the keyboard covers the review instead of resizing it. This pads the
                        // review by the keyboard's height less the bottom bar, so it ends at or above the
                        // keyboard's top and its scroll keeps a focused label box in view. Without a keyboard
                        // it adds nothing.
                        modifier = Modifier.consumeWindowInsets(padding).imePadding(),
                    )
                }
                CombineStep.Done -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                CombineStep.Error -> ReadFailed(onBack = { viewModel.back() })
            }
        }
    }
}

@Composable
private fun CombineBar(committing: Boolean, enabled: Boolean, reason: String?, onCombine: () -> Unit) {
    Surface(tonalElevation = 3.dp) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Button(onClick = onCombine, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                if (committing) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(CombineTexts.COMBINING)
                } else {
                    Text(CombineTexts.COMBINE)
                }
            }
            if (!committing && reason != null) {
                Text(
                    reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
internal fun Notice(text: String, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
            Icon(Icons.Outlined.Info, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
            Spacer(Modifier.width(12.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

@Composable
private fun ReadFailed(onBack: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(CombineTexts.READ_FAILED, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.size(16.dp))
        Button(onClick = onBack) { Text("Choose another entry") }
    }
}
