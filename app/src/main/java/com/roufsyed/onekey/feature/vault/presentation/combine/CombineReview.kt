package com.roufsyed.onekey.feature.vault.presentation.combine

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import com.roufsyed.onekey.core.domain.combine.CombinePlan
import com.roufsyed.onekey.core.domain.combine.CombineResolution
import com.roufsyed.onekey.core.domain.combine.KeepOtherOffer
import com.roufsyed.onekey.core.domain.combine.KeepOtherQuestion
import com.roufsyed.onekey.core.domain.combine.KeptField
import com.roufsyed.onekey.core.domain.combine.PasskeyWarning
import com.roufsyed.onekey.core.domain.combine.Side
import com.roufsyed.onekey.core.domain.combine.SignInDecision
import com.roufsyed.onekey.core.domain.combine.SignInDecisionKind
import com.roufsyed.onekey.core.domain.combine.SiteConsent
import com.roufsyed.onekey.core.domain.combine.TitleDecision
import com.roufsyed.onekey.core.domain.combine.TwoFaDecision
import com.roufsyed.onekey.core.domain.combine.WebsiteChoice
import com.roufsyed.onekey.core.domain.combine.WebsiteDecision
import com.roufsyed.onekey.core.domain.combine.WebsiteDecisionKind
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.OtpParams
import com.roufsyed.onekey.core.domain.model.OtpType
import com.roufsyed.onekey.core.domain.usecase.siteOf
import com.roufsyed.onekey.core.presentation.lockaware.LockAwareOutlinedTextField
import com.roufsyed.onekey.core.presentation.monogram.SiteColours
import com.roufsyed.onekey.core.presentation.monogram.SiteMonogram
import com.roufsyed.onekey.core.presentation.util.toFormattedDate
import com.roufsyed.onekey.feature.twofa.domain.OtpCode
import com.roufsyed.onekey.feature.twofa.domain.OtpGenerator
import com.roufsyed.onekey.feature.twofa.presentation.screen.formatOtpCode
import com.roufsyed.onekey.feature.vault.presentation.screen.card.CARD_REVEAL_TIMEOUT_MS
import kotlinx.coroutines.delay

/**
 * The review: who is who and what happens to the other entry, then what
 * stops the combine, the questions, what is added without asking, and what
 * history keeps (plan section 9.3). Notes and custom field values are never
 * shown; passwords are masked with their own reveal. Under a question with
 * an answer, a box can also keep the value not chosen as a custom field.
 */
@Composable
internal fun CombineReview(
    review: ReviewState,
    enabled: Boolean,
    scrollState: ScrollState,
    onTitle: (Side) -> Unit,
    onSignIn: (Side) -> Unit,
    onWebsite: (WebsiteChoice) -> Unit,
    onConfirmSite: (Boolean) -> Unit,
    onTwoFa: (Side) -> Unit,
    onKeepOther: (KeepOtherQuestion, Boolean) -> Unit,
    onKeptLabel: (KeptField, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val plan = review.plan
    val resolution = review.resolution
    if (plan == null || resolution == null) {
        Column(
            modifier = modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator()
            Spacer(Modifier.size(12.dp))
            Text(CombineTexts.READING, style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(bottom = 16.dp),
    ) {
        review.notice?.let { Notice(it) }
        EntryHeader(Side.SURVIVOR, plan.survivor, fate = emptyList())
        EntryHeader(
            Side.ABSORBED,
            plan.absorbed,
            fate = CombineTexts.fate(plan.recycleBinEnabled, review.retention, plan.source.absorbedPasskeys.isNotEmpty()),
        )
        plan.blockers.forEach { Flag(CombineTexts.blocker(it), FlagKind.PROBLEM) }
        if (resolution.exactDuplicates) Paragraph(CombineTexts.duplicates(plan.recycleBinEnabled))

        val hasQuestions = plan.titleDecision != null || plan.signInDecision != null || plan.twoFaDecision != null ||
            resolution.websiteDecision != null || resolution.websiteWaitsForSignIn
        if (hasQuestions) {
            SectionDivider()
            SectionHeading(CombineTexts.CHOOSE_HEADING)
            plan.titleDecision?.let { TitleQuestion(it, review, enabled, onTitle) }
            resolution.keepOther[KeepOtherQuestion.TITLE]?.let { KeepOther(it, review.labels, enabled, onKeepOther, onKeptLabel) }
            plan.signInDecision?.let { SignInQuestion(it, review, enabled, onSignIn) }
            resolution.keepOther[KeepOtherQuestion.SIGN_IN]?.let { KeepOther(it, review.labels, enabled, onKeepOther, onKeptLabel) }
            WebsiteQuestion(resolution, review, enabled, onWebsite, onConfirmSite)
            resolution.keepOther[KeepOtherQuestion.WEBSITE]?.let { KeepOther(it, review.labels, enabled, onKeepOther, onKeptLabel) }
            plan.twoFaDecision?.let { TwoFaQuestion(it, plan, review, enabled, onTwoFa) }
        }

        if (resolution.additions.isNotEmpty()) {
            SectionDivider()
            SectionHeading(CombineTexts.ADDED_HEADING)
            resolution.additions.forEach { addition ->
                val line = CombineTexts.addition(addition, resolution.title)
                Paragraph(line.text)
                line.warning?.let { Flag(it, FlagKind.WARNING) }
            }
            // Passkeys are the last lines, so their warnings sit beside them.
            plan.passkeyWarnings.forEach { Flag(CombineTexts.passkeyWarning(it), FlagKind.WARNING) }
        } else if (!resolution.exactDuplicates && !hasQuestions) {
            Paragraph(CombineTexts.NOTHING_TO_ADD)
        }

        SectionDivider()
        Paragraph(CombineTexts.HISTORY, muted = true)
        CombineTexts.droppedHistory(resolution.droppedHistoryRows)?.let { Paragraph(it, muted = true) }
    }
}

@Composable
internal fun EntryHeader(side: Side, entry: Credential, fate: List<String>) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        SiteMonogram(label = entry.title, colourKey = SiteColours.keyFor(entry.url, entry.title))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(CombineTexts.sideLabel(side), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            Text(entry.title.ifBlank { "No title" }, style = MaterialTheme.typography.titleMedium)
            if (entry.username.isNotBlank()) Text(entry.username, style = MaterialTheme.typography.bodyMedium)
            Text(
                entrySite(entry.url),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            fate.forEach { line ->
                Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.Top) {
                    Icon(
                        Icons.Outlined.DeleteOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(line, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

private fun entrySite(url: String): String {
    if (url.isBlank()) return CombineTexts.NO_WEBSITE
    val site = siteOf(url)
    return CombineTexts.site(site?.second, site?.first == true)
}

@Composable
private fun TitleQuestion(decision: TitleDecision, review: ReviewState, enabled: Boolean, onTitle: (Side) -> Unit) {
    Question(CombineTexts.TITLE_HEADING, cleared = ReviewQuestion.TITLE in review.cleared) {
        Options {
            Side.entries.forEach { side ->
                Option(selected = review.choices.title == side, enabled = enabled, onSelect = { onTitle(side) }) {
                    OptionLabel(CombineTexts.sideLabel(side))
                    OptionValue(if (side == Side.SURVIVOR) decision.survivorTitle else decision.absorbedTitle)
                }
            }
        }
    }
}

@Composable
private fun SignInQuestion(decision: SignInDecision, review: ReviewState, enabled: Boolean, onSignIn: (Side) -> Unit) {
    Question(
        CombineTexts.signInHeading(decision.kind),
        intro = CombineTexts.signInIntro(decision.kind),
        cleared = ReviewQuestion.SIGN_IN in review.cleared,
    ) {
        if (decision.differentUsernames) Flag(CombineTexts.DIFFERENT_USERNAMES, FlagKind.WARNING)
        Options {
            Side.entries.forEach { side ->
                val option = decision.option(side)
                Option(selected = review.choices.signIn == side, enabled = enabled, onSelect = { onSignIn(side) }) {
                    OptionLabel(CombineTexts.sideLabel(side))
                    OptionValue(option.username.ifBlank { CombineTexts.NO_USERNAME })
                    if (decision.kind != SignInDecisionKind.USERNAME) PasswordValue(option.password, side)
                    option.olderPasswordOf?.let {
                        Text(CombineTexts.olderPassword(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    OptionDetail(CombineTexts.modified(option.modifiedAt.toFormattedDate()))
                }
            }
        }
    }
}

@Composable
private fun WebsiteQuestion(
    resolution: CombineResolution,
    review: ReviewState,
    enabled: Boolean,
    onWebsite: (WebsiteChoice) -> Unit,
    onConfirmSite: (Boolean) -> Unit,
) {
    val decision = resolution.websiteDecision
    if (decision == null) {
        if (resolution.websiteWaitsForSignIn) Question(CombineTexts.WEBSITE_HEADING, intro = CombineTexts.WEBSITE_WAITS) {}
        return
    }
    Question(
        CombineTexts.WEBSITE_HEADING,
        intro = CombineTexts.WEBSITE_DIFFERENT.takeIf { decision.kind == WebsiteDecisionKind.DIFFERENT },
        cleared = ReviewQuestion.WEBSITE in review.cleared,
    ) {
        WebsiteOptions(decision, review.choices.website, enabled, onWebsite)
        resolution.siteConsent?.let { ConsentRow(it, checked = resolution.siteConfirmed, enabled = enabled, onConfirm = onConfirmSite) }
    }
}

@Composable
private fun WebsiteOptions(decision: WebsiteDecision, chosen: WebsiteChoice?, enabled: Boolean, onWebsite: (WebsiteChoice) -> Unit) {
    Options {
        decision.options.forEach { option ->
            Option(selected = chosen == option.choice, enabled = enabled, onSelect = { onWebsite(option.choice) }) {
                if (option.choice == WebsiteChoice.NONE) {
                    OptionValue(CombineTexts.NO_WEBSITE)
                    OptionDetail(CombineTexts.NO_WEBSITE_DETAIL)
                } else {
                    val site = CombineTexts.site(option.host, option.app)
                    if (decision.kind == WebsiteDecisionKind.DIFFERENT) {
                        OptionLabel(CombineTexts.sideLabel(if (option.choice == WebsiteChoice.SURVIVOR) Side.SURVIVOR else Side.ABSORBED))
                    }
                    OptionValue(site)
                    if (decision.kind == WebsiteDecisionKind.NEW_FOR_PASSWORD) OptionDetail(CombineTexts.newForPassword(site))
                }
            }
        }
    }
}

/** The required, unticked confirmation for a website new to the password (plan section 5.4). */
@Composable
private fun ConsentRow(consent: SiteConsent, checked: Boolean, enabled: Boolean, onConfirm: (Boolean) -> Unit) {
    val site = CombineTexts.site(consent.host, consent.app)
    val savedFor = consent.savedForHost?.let { CombineTexts.site(it, consent.savedForApp) }
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier
                .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onConfirm)
                .padding(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
            Spacer(Modifier.width(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    CombineTexts.consentTitle(site),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    CombineTexts.consentDetail(site, savedFor),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

/**
 * The last row of a question with an answer: also keep the value not chosen,
 * as a custom field. It starts unticked and, like [ConsentRow], the whole row
 * is the checkbox. Ticked, it shows a box for each value's label, which
 * starts as the field's own name and says why a label can't stay. Without
 * room the row says so, and it is disabled unless ticked: a ticked box can
 * always be unticked.
 */
@Composable
private fun KeepOther(
    offer: KeepOtherOffer,
    labels: Map<KeptField, String>,
    enabled: Boolean,
    onKeep: (KeepOtherQuestion, Boolean) -> Unit,
    onLabel: (KeptField, String) -> Unit,
) {
    val canToggle = enabled && (offer.ticked || offer.fits)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = offer.ticked,
                enabled = canToggle,
                role = Role.Checkbox,
                onValueChange = { onKeep(offer.question, it) },
            )
            // 12dp above and below the 24dp checkbox make the row at least 48dp tall, the least touch
            // target, also when its text fits on one line.
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Checkbox(checked = offer.ticked, onCheckedChange = null, enabled = canToggle)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(CombineTexts.KEEP_OTHER, style = MaterialTheme.typography.bodyLarge)
            if (!offer.fits) OptionDetail(CombineTexts.KEEP_OTHER_NO_ROOM)
        }
    }
    if (!offer.ticked) return
    offer.fields.forEach { field ->
        // Keyed by its field, so a box keeps its focus and keyboard when the sign-in's other pair
        // gains or loses a value and the boxes before it change.
        key(field) {
            val label = labels[field] ?: field.startLabel
            val error = CombineTexts.keptLabelError(field, label)
            LockAwareOutlinedTextField(
                value = label,
                onValueChange = { onLabel(field, it) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = KEPT_LABEL_INDENT, end = 16.dp, bottom = 8.dp),
                enabled = enabled,
                label = { Text(CombineTexts.keptLabelBox(field, offer.fields.size)) },
                supportingText = if (error != null) {
                    { Text(error) }
                } else {
                    null
                },
                isError = error != null,
                // As the entry editor's custom field label.
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                singleLine = true,
            )
        }
    }
}

/**
 * Where the label boxes start, under the text of the row above them: its
 * 16dp padding, the checkbox's 24dp (a 20dp box with 2dp around it) and the
 * 12dp gap.
 */
private val KEPT_LABEL_INDENT = 52.dp

@Composable
private fun TwoFaQuestion(decision: TwoFaDecision, plan: CombinePlan, review: ReviewState, enabled: Boolean, onTwoFa: (Side) -> Unit) {
    Question(CombineTexts.TWO_FA_HEADING, intro = CombineTexts.TWO_FA_INTRO, cleared = ReviewQuestion.TWO_FA in review.cleared) {
        Paragraph(CombineTexts.TWO_FA_ADVICE, muted = true)
        Options {
            Side.entries.forEach { side ->
                val option = decision.option(side)
                Option(
                    selected = review.choices.twoFa == side,
                    enabled = enabled && option.selectable,
                    onSelect = { onTwoFa(side) },
                ) {
                    OptionLabel(CombineTexts.sideLabel(side))
                    OptionValue(option.title)
                    if (option.username.isNotBlank()) OptionDetail(option.username)
                    OptionDetail("${CombineTexts.codeKind(option.params)} - ${CombineTexts.modified(option.modifiedAt.toFormattedDate())}")
                    // A counter-based code shows nothing: making one advances the counter, a write to the entry.
                    if (option.params.type != OtpType.HOTP) LiveCode(option.params)
                    when {
                        !option.selectable -> Flag(CombineTexts.KEY_CANNOT_BE_KEPT, FlagKind.PROBLEM, inset = false)
                        option.malformed -> Flag(CombineTexts.KEY_MAY_NOT_WORK, FlagKind.WARNING, inset = false)
                    }
                }
            }
        }
        review.choices.twoFa?.let { side ->
            val kept = decision.option(side)
            if (kept.selectable) Flag(CombineTexts.twoFaLoss(kept.lossIfKept, plan.absorbed.title), FlagKind.WARNING)
        }
    }
}

/**
 * The current code of a time-based 2FA with its countdown, refreshed every
 * second, in the 2FA list's style. Not the detail screen's `TotpWidget`: its
 * view model is shared by every widget on a screen, so two options would show
 * one code, and it would outlive a lock. This state lives only while shown. A
 * key that can't make a code shows none.
 */
@Composable
private fun LiveCode(params: OtpParams) {
    val generator = remember { OtpGenerator() }
    // The first code is made at once, not a frame later: the review's first frame back from the preview
    // or a lock is then as tall as the frames after it, so its scroll position is not cut back.
    val code by produceState<OtpCode?>(
        initialValue = remember(params) { runCatching { generator.generate(params) }.getOrNull() },
        params,
    ) {
        while (true) {
            value = runCatching { generator.generate(params) }.getOrNull()
            delay(1_000)
        }
    }
    val current = code ?: return
    Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            formatOtpCode(params, current.code),
            style = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace, letterSpacing = 2.sp),
        )
        val remaining = current.remainingSeconds
        val progress = current.progress
        if (remaining != null && progress != null) {
            Spacer(Modifier.width(12.dp))
            CircularProgressIndicator(
                progress = { progress },
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = if (remaining <= 5) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(6.dp))
            Text("${remaining}s", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * A password, masked until its own eye is tapped. The reveal is plain
 * `remember` state: it masks again after 30 seconds and whenever the screen
 * stops, and the value is hidden from accessibility services.
 */
@Composable
private fun PasswordValue(password: String, side: Side) {
    if (password.isEmpty()) {
        OptionDetail(CombineTexts.NO_PASSWORD)
        return
    }
    var revealed by remember(password) { mutableStateOf(false) }
    LaunchedEffect(revealed) {
        if (revealed) {
            delay(CARD_REVEAL_TIMEOUT_MS)
            revealed = false
        }
    }
    LifecycleStartEffect(Unit) {
        onStopOrDispose { revealed = false }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        DisableSelection {
            Text(
                if (revealed) password else "••••••••",
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier
                    .weight(1f, fill = false)
                    .clearAndSetSemantics { contentDescription = "Sensitive value hidden" },
            )
        }
        IconButton(onClick = { revealed = !revealed }) {
            Icon(
                if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                contentDescription = if (revealed) "Hide password" else CombineTexts.showPassword(side),
            )
        }
    }
}

@Composable
private fun Question(heading: String, intro: String? = null, cleared: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Text(
            heading,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .semantics { heading() },
        )
        intro?.let { Paragraph(it) }
        if (cleared) Flag(CombineTexts.CLEARED, FlagKind.INFO)
        content()
    }
}

/** One radio group: a single focus stop per option, with the radio inside the row (plan section 9.4). */
@Composable
private fun Options(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().selectableGroup(), content = content)
}

@Composable
private fun Option(selected: Boolean, enabled: Boolean, onSelect: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp), content = content)
    }
}

@Composable
private fun OptionLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun OptionValue(text: String) {
    Text(text, style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun OptionDetail(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

internal enum class FlagKind { PROBLEM, WARNING, INFO }

/** A problem, warning or note: always an icon and text, never colour alone. */
@Composable
internal fun Flag(text: String, kind: FlagKind, inset: Boolean = true) {
    val tint = when (kind) {
        FlagKind.PROBLEM -> MaterialTheme.colorScheme.error
        FlagKind.WARNING -> MaterialTheme.colorScheme.tertiary
        FlagKind.INFO -> MaterialTheme.colorScheme.primary
    }
    val icon = when (kind) {
        FlagKind.PROBLEM -> Icons.Outlined.ErrorOutline
        FlagKind.WARNING -> Icons.Outlined.WarningAmber
        FlagKind.INFO -> Icons.Outlined.Info
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = if (inset) 16.dp else 0.dp, vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun Paragraph(text: String, muted: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
internal fun SectionHeading(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .semantics { heading() },
    )
}

@Composable
internal fun SectionDivider() {
    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(vertical = 12.dp),
    )
}
