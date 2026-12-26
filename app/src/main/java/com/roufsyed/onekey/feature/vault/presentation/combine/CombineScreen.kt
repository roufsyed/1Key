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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.roufsyed.onekey.core.domain.combine.CombinePreview
import com.roufsyed.onekey.core.domain.combine.previewCombine
import com.roufsyed.onekey.core.presentation.util.oneKeyTopBarColors
import com.roufsyed.onekey.feature.vault.presentation.picker.CombinePickerTexts
import com.roufsyed.onekey.feature.vault.presentation.picker.CombineMatchRule
import com.roufsyed.onekey.feature.vault.presentation.picker.EntryPicker
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.PasskeyBadgesViewModel

/**
 * Combining the entry the user came from with another one: the picker, then
 * the review and its preview. One route; the steps live in [CombineViewModel].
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
    // and the review's survives a lock and a visit to the preview. A review of another entry
    // starts at the top.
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
    // On the preview Back returns to the review, on the review to the picker; while committing it is ignored.
    BackHandler(enabled = step == CombineStep.Review || step == CombineStep.Committing || step == CombineStep.Error) {
        viewModel.back()
    }
    val preview = rememberPreview(state)

    val survivorTitle = survivor?.title.orEmpty()
    Scaffold(
        topBar = {
            TopAppBar(
                expandedHeight = 56.dp,
                colors = oneKeyTopBarColors(),
                title = {
                    Text(
                        when {
                            step == CombineStep.Picker -> CombinePickerTexts.title(survivorTitle)
                            preview != null -> CombineTexts.PREVIEW
                            else -> CombineTexts.TOP_BAR
                        },
                    )
                },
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
                    // The preview opens only once Combine is enabled, so it has no reason to give.
                    reason = if (preview == null) CombineTexts.disabledReason(plan, resolution) else null,
                    onCombine = viewModel::combine,
                    onPreview = if (preview == null) viewModel::openPreview else null,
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
                    val plan = review.plan
                    if (preview != null && plan != null) {
                        CombinePreviewPage(preview = preview, plan = plan, retention = review.retention)
                    } else {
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
                }
                CombineStep.Done -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                CombineStep.Error -> ReadFailed(onBack = { viewModel.back() })
            }
        }
    }
}

/**
 * The preview of the entry Combine saves, while it shows, else null. It is
 * made from the review's plan and resolution, which a lock clears, and from
 * its answers, and is remembered only while it shows: never saved.
 */
@Composable
private fun rememberPreview(state: CombineUiState): CombinePreview? {
    val review = state.review
    val plan = review?.plan
    val resolution = review?.resolution
    val shows = (state.step == CombineStep.Review || state.step == CombineStep.Committing) && review?.previewing == true
    if (!shows || plan == null || resolution == null) return null
    return remember(plan, review.choices, resolution) { previewCombine(plan, review.choices, resolution) }
}

/**
 * Combine, with Preview before it on the review ([onPreview] set): side by
 * side, Preview in the start half and Combine in the end half, when each label
 * fits on one line in its half, "Combining..." with its spinner too; otherwise
 * Preview above Combine, both as wide as the bar, where a label still too long
 * wraps instead of being cut off. The arrangement never depends on whether
 * Combine is combining, so neither button moves when a tap starts it or when
 * the review comes back after a failed write, unless "Combining..." with its
 * spinner wraps even at the bar's full width: then Combine is taller while it
 * combines, and the bar with it. Both are enabled together, and the reason
 * Combine is disabled shows under them. On the preview Combine keeps its size
 * and place and nothing takes Preview's, so the second tap of a double tap on
 * Preview never combines.
 */
@Composable
private fun CombineBar(
    committing: Boolean,
    enabled: Boolean,
    reason: String?,
    onCombine: () -> Unit,
    onPreview: (() -> Unit)?,
) {
    Surface(tonalElevation = 3.dp) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            BarButtons(committing = committing, enabled = enabled, onCombine = onCombine, onPreview = onPreview)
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

/**
 * Preview, when [onPreview] is set, and Combine, side by side or Preview above
 * Combine as [CombineBar] says, in the whole width they are given, which must
 * be bounded. The labels are measured as wide as they are on one line, in the
 * style they are drawn in: the one Material3's Button gives its content, the
 * theme's labelLarge over the text style around it. Each must fit inside its
 * button less the button's [BUTTON_PADDING]. Where Preview is not, the room it
 * would take stays empty, so Combine stays where it is beside or under
 * Preview: as tall as Material3's Button makes Preview, its label with the
 * padding above and below it, at least [ButtonDefaults.MinHeight] and the
 * minimum touch size.
 */
@Composable
private fun BarButtons(committing: Boolean, enabled: Boolean, onCombine: () -> Unit, onPreview: (() -> Unit)?) {
    val labelStyle = LocalTextStyle.current.merge(MaterialTheme.typography.labelLarge)
    val minTouchSize = LocalMinimumInteractiveComponentSize.current
    val textMeasurer = rememberTextMeasurer()
    Layout(
        contents = listOf(
            {
                if (onPreview != null) {
                    OutlinedButton(onClick = onPreview, enabled = enabled, contentPadding = BUTTON_PADDING) {
                        Text(CombineTexts.PREVIEW, style = labelStyle)
                    }
                }
            },
            {
                Button(onClick = onCombine, enabled = enabled, contentPadding = BUTTON_PADDING) {
                    if (committing) {
                        CircularProgressIndicator(modifier = Modifier.size(SPINNER_SIZE), strokeWidth = 2.dp)
                        Spacer(Modifier.width(SPINNER_GAP))
                        Text(CombineTexts.COMBINING, style = labelStyle)
                    } else {
                        Text(CombineTexts.COMBINE, style = labelStyle)
                    }
                }
            },
        ),
        modifier = Modifier.fillMaxWidth(),
    ) { (previewSlot, combineSlot), constraints ->
        val width = constraints.maxWidth
        val gap = BUTTON_GAP.roundToPx()
        // Each side rounded on its own, as the padding modifier does.
        val inset = BUTTON_PADDING.calculateLeftPadding(layoutDirection).roundToPx() +
            BUTTON_PADDING.calculateRightPadding(layoutDirection).roundToPx()
        fun label(text: String, maxWidth: Int = Constraints.Infinity) =
            textMeasurer.measure(text, labelStyle, constraints = Constraints(maxWidth = maxWidth))
        val sideBySide = fitsSideBySide(
            width = width,
            gap = gap,
            inset = inset,
            preview = label(CombineTexts.PREVIEW).size.width,
            combine = label(CombineTexts.COMBINE).size.width,
            combining = SPINNER_SIZE.roundToPx() + SPINNER_GAP.roundToPx() + label(CombineTexts.COMBINING).size.width,
        )
        val previewWidth = if (sideBySide) startHalf(width, gap) else width
        val combineWidth = if (sideBySide) width - gap - previewWidth else width
        val buttonConstraints = constraints.copy(minHeight = 0)
        val preview = previewSlot.firstOrNull()?.measure(buttonConstraints.copy(minWidth = previewWidth, maxWidth = previewWidth))
        val combine = combineSlot.single().measure(buttonConstraints.copy(minWidth = combineWidth, maxWidth = combineWidth))
        val previewHeight = preview?.height ?: maxOf(
            if (minTouchSize.isSpecified && minTouchSize > 0.dp) minTouchSize.roundToPx() else 0,
            ButtonDefaults.MinHeight.roundToPx(),
            label(CombineTexts.PREVIEW, (previewWidth - inset).coerceAtLeast(0)).size.height +
                BUTTON_PADDING.calculateTopPadding().roundToPx() + BUTTON_PADDING.calculateBottomPadding().roundToPx(),
        )
        if (sideBySide) {
            val height = maxOf(previewHeight, combine.height)
            layout(width, constraints.constrainHeight(height)) {
                preview?.placeRelative(0, Alignment.CenterVertically.align(preview.height, height))
                combine.placeRelative(width - combineWidth, Alignment.CenterVertically.align(combine.height, height))
            }
        } else {
            val combineTop = previewHeight + gap
            layout(width, constraints.constrainHeight(combineTop + combine.height)) {
                preview?.placeRelative(0, 0)
                combine.placeRelative(0, combineTop)
            }
        }
    }
}

/**
 * Whether Preview and Combine sit side by side in a bar [width] pixels wide,
 * [gap] pixels apart: when the [preview] label, the [combine] label and the
 * [combining] label with its spinner, each as wide in pixels as on one line,
 * fit in their button less the [inset] the button keeps around its content.
 * Preview has the start half, rounded down ([startHalf]), and Combine the rest.
 */
internal fun fitsSideBySide(width: Int, gap: Int, inset: Int, preview: Int, combine: Int, combining: Int): Boolean {
    val previewRoom = startHalf(width, gap) - inset
    val combineRoom = width - gap - startHalf(width, gap) - inset
    return preview <= previewRoom && combine <= combineRoom && combining <= combineRoom
}

/**
 * How wide Preview is, in pixels, beside Combine in a bar [width] pixels wide:
 * half of what the [gap] leaves, rounded down, and 0 if it leaves nothing.
 */
internal fun startHalf(width: Int, gap: Int): Int = ((width - gap) / 2).coerceAtLeast(0)

/** The space between Preview and Combine, beside each other or one above the other. */
private val BUTTON_GAP = 8.dp

/** The padding inside Preview and Combine: Material3's default for both, given to them and to the measurement. */
private val BUTTON_PADDING = ButtonDefaults.ContentPadding

/** How big the spinner is that Combine shows while it combines. */
private val SPINNER_SIZE = 18.dp

/** The space between that spinner and "Combining...". */
private val SPINNER_GAP = 8.dp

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
