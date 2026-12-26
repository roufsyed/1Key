package com.roufsyed.onekey.feature.vault.presentation.combine

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import com.roufsyed.onekey.core.domain.combine.CombinePlan
import com.roufsyed.onekey.core.domain.combine.CombinePreview
import com.roufsyed.onekey.core.domain.combine.PreviewHistory
import com.roufsyed.onekey.core.domain.combine.PreviewHistoryRow
import com.roufsyed.onekey.core.domain.combine.PreviewPassword
import com.roufsyed.onekey.core.domain.combine.PreviewSource
import com.roufsyed.onekey.core.domain.combine.PreviewValue
import com.roufsyed.onekey.core.domain.combine.Side
import com.roufsyed.onekey.core.domain.model.RecycleBinRetention
import kotlin.math.max

/**
 * The preview: the one entry the combine saves, each value tagged with the
 * entry it came from, then what else the combine does: the other entry's
 * fate, the 2FA the answer gives up and what history keeps. [preview] is made
 * from the resolution Combine commits, so it shows what Combine saves. Notes,
 * custom field values, 2FA setup keys and 2FA codes never show here: notes are
 * described, custom fields named and a 2FA given by its kind of code. Plan
 * section 9.4 keeps notes and custom field values off the review, and its 2FA
 * codes to its 2FA question. The password shows as the review's fixed dots,
 * here without a reveal.
 */
@Composable
internal fun CombinePreviewPage(
    preview: CombinePreview,
    plan: CombinePlan,
    retention: RecycleBinRetention,
    modifier: Modifier = Modifier,
) {
    // Its own scroll state, so the review keeps its place. Not saved, as nothing of the preview
    // is: it opens at its top every time.
    val scrollState = remember { ScrollState(initial = 0) }
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(top = 8.dp, bottom = 16.dp),
    ) {
        Paragraph(CombineTexts.PREVIEW_INTRO)
        EntryGroup(preview)
        SectionDivider()
        SectionHeading(CombineTexts.WHAT_ELSE_HEADING)
        EntryHeader(
            Side.ABSORBED,
            plan.absorbed,
            fate = CombineTexts.fate(plan.recycleBinEnabled, retention, plan.source.absorbedPasskeys.isNotEmpty()),
        )
        preview.twoFaLoss?.let { Flag(CombineTexts.twoFaLoss(it, plan.absorbed.title), FlagKind.WARNING) }
        preview.history?.let { HistoryPart(it) }
    }
}

/** The combined entry's fields in one outlined group. */
@Composable
private fun EntryGroup(preview: CombinePreview) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column {
            // A combine always has a title, so every other row follows a divider.
            ValueRow(CombineTexts.TITLE_LABEL, preview.title.value, preview.title.source)
            preview.username?.let { username ->
                RowDivider()
                val kept = username.kept
                ValueRow(CombineTexts.USERNAME_LABEL, kept?.value ?: CombineTexts.NO_USERNAME, kept?.source)
            }
            preview.password?.let {
                RowDivider()
                PasswordRow(it)
            }
            preview.website?.let { website ->
                RowDivider()
                val kept = website.kept
                val site = kept?.let { CombineTexts.site(it.value.host, it.value.app) } ?: CombineTexts.NO_WEBSITE
                ValueRow(CombineTexts.WEBSITE_LABEL, site, kept?.source)
            }
            preview.twoFa?.let {
                RowDivider()
                ValueRow(CombineTexts.TWO_FA_LABEL, CombineTexts.codeKind(it.value), it.source)
            }
            preview.notes?.let {
                RowDivider()
                ValueRow(CombineTexts.NOTES_LABEL, CombineTexts.notes(it.value), it.source)
            }
            preview.categories?.let {
                RowDivider()
                ValueRow(CombineTexts.CATEGORIES_LABEL, it.value.joinToString(", "), it.source)
            }
            if (preview.customFields.isNotEmpty()) {
                RowDivider()
                ListRow(
                    CombineTexts.CUSTOM_FIELDS_LABEL,
                    preview.customFields.map { PreviewValue(it.value.ifBlank { CombineTexts.UNNAMED_FIELD }, it.source) },
                )
            }
            if (preview.passkeys.isNotEmpty()) {
                RowDivider()
                ListRow(CombineTexts.PASSKEYS_LABEL, preview.passkeys.map { PreviewValue(CombineTexts.passkey(it.value), it.source) })
            }
        }
    }
}

/**
 * One field of the combined entry in the entry screen's look: its label with,
 * at the end of the label's line, the tag of the entry the value came from,
 * and the value under them at the row's full width; no tag when the entry
 * keeps no value. TalkBack reads the label, the value and the tag as one.
 */
@Composable
private fun FieldRow(label: String, source: PreviewSource?, value: @Composable () -> Unit) {
    TaggedLines(
        source = source,
        top = { Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary) },
        below = value,
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

@Composable
private fun ValueRow(label: String, value: String, source: PreviewSource?) {
    FieldRow(label, source) { Text(value, style = MaterialTheme.typography.bodyMedium) }
}

/** The password, which the preview never holds: the review's fixed dots, never as many as its letters, and no reveal. */
@Composable
private fun PasswordRow(password: PreviewPassword) {
    val source = password.source
    if (source == null) {
        ValueRow(CombineTexts.PASSWORD_LABEL, CombineTexts.NO_PASSWORD, source = null)
        return
    }
    FieldRow(CombineTexts.PASSWORD_LABEL, source) {
        Text(
            "••••••••",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.clearAndSetSemantics { contentDescription = "Sensitive value hidden" },
        )
    }
}

/**
 * A field of the combined entry with several values: its label on a line of
 * its own, then one line for each value with its own tag at the line's end,
 * so that a tag stays beside the value it names. The label shows above the
 * first value only, but each value is one stop for TalkBack that reads the
 * label, the value and the tag together.
 */
@Composable
private fun ListRow(label: String, lines: List<PreviewValue<String>>) {
    Column(Modifier.padding(vertical = 8.dp)) {
        lines.forEachIndexed { index, line ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) { if (index > 0) text = AnnotatedString(label) }
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            ) {
                if (index == 0) Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    Text(line.value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(TAG_GAP))
                    SourceTag(line.source)
                }
            }
        }
    }
}

@Composable
private fun RowDivider() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(horizontal = 16.dp))
}

/**
 * The entry a value came from, as a small plain label. Not a chip, which
 * would look tappable, and not in the theme's tertiary red, which marks
 * warnings on the review.
 */
@Composable
private fun SourceTag(source: PreviewSource) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.extraSmall,
        color = when (source) {
            PreviewSource.SURVIVOR -> colors.primaryContainer
            PreviewSource.ABSORBED -> colors.secondaryContainer
            PreviewSource.BOTH -> colors.surface
        },
        border = if (source == PreviewSource.BOTH) BorderStroke(1.dp, colors.outline) else null,
    ) {
        Text(
            CombineTexts.sourceLabel(source),
            style = MaterialTheme.typography.labelSmall,
            color = when (source) {
                PreviewSource.SURVIVOR -> colors.onPrimaryContainer
                PreviewSource.ABSORBED -> colors.onSecondaryContainer
                PreviewSource.BOTH -> colors.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

/** What history keeps: the rows the combine adds, without their passwords, and what moves or goes. */
@Composable
private fun HistoryPart(history: PreviewHistory) {
    SectionDivider()
    SectionHeading(CombineTexts.HISTORY_HEADING)
    Paragraph(CombineTexts.HISTORY, muted = true)
    history.rows.forEach { HistoryRow(it.value, it.source) }
    if (history.movesOtherHistory) Paragraph(CombineTexts.OTHER_HISTORY_MOVES, muted = true)
    CombineTexts.droppedHistory(history.droppedRows)?.let { Paragraph(it, muted = true) }
}

/**
 * A row the combine adds to history: its title with the tag of the entry it
 * keeps at the end of the title's line, then its username and site under them
 * at the row's full width. One stop for TalkBack, which reads the title, the
 * username and site, then the tag.
 */
@Composable
private fun HistoryRow(row: PreviewHistoryRow, source: PreviewSource) {
    TaggedLines(
        source = source,
        top = { Text(row.title.ifBlank { CombineTexts.NO_TITLE }, style = MaterialTheme.typography.bodyLarge) },
        below = {
            Text(
                CombineTexts.historyDetail(row),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 16.dp, vertical = 8.dp),
        spacing = 2.dp,
    )
}

/**
 * The [top] line with the tag of [source] at its end, top-aligned, and
 * [below] under the taller of the two, [spacing] lower, at the full width;
 * with no [source] the top line has the full width too. Takes the whole width
 * it is given, which must be bounded. Right to left it mirrors, so the tag
 * is on the left.
 *
 * The three are placed in the order top, below, tag because a row that merges
 * its descendants reads them to TalkBack in the order they are placed
 * (SemanticsNode takes its children in z-index, then placement order). A Row
 * of the top line and the tag above [below] would read the tag before [below].
 */
@Composable
private fun TaggedLines(
    source: PreviewSource?,
    top: @Composable () -> Unit,
    below: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    spacing: Dp = 0.dp,
) {
    Layout(
        contents = listOf(top, below, { if (source != null) SourceTag(source) }),
        modifier = modifier,
    ) { (topLine, belowLines, tags), constraints ->
        val width = constraints.maxWidth
        val free = constraints.copy(minWidth = 0, minHeight = 0)
        val gap = TAG_GAP.roundToPx()
        // The tag first, as a Row measures what has no weight first: a long tag narrows the top line.
        val tag = if (source == null) null else tags.single().measure(free.copy(maxWidth = (width - gap).coerceAtLeast(0)))
        val topWidth = if (tag == null) width else (width - gap - tag.width).coerceAtLeast(0)
        val first = topLine.single().measure(free.copy(maxWidth = topWidth))
        val second = belowLines.single().measure(free)
        val belowY = max(first.height, tag?.height ?: 0) + spacing.roundToPx()
        layout(width, constraints.constrainHeight(belowY + second.height)) {
            first.placeRelative(0, 0)
            second.placeRelative(0, belowY)
            tag?.placeRelative(width - tag.width, 0)
        }
    }
}

/** The space between a tag and the text on its line. */
private val TAG_GAP = 12.dp
