package com.roufsyed.onekey.feature.vault.presentation.picker

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.roufsyed.onekey.core.data.snapshot.SnapshotCredential
import com.roufsyed.onekey.core.domain.url.HostExtractor
import com.roufsyed.onekey.core.presentation.lockaware.LockAwareOutlinedTextField
import com.roufsyed.onekey.core.presentation.monogram.SiteColours
import com.roufsyed.onekey.core.presentation.monogram.SiteMonogram
import com.roufsyed.onekey.feature.vault.presentation.screen.VaultTooLargeState

/**
 * Lists the vault's entries for picking a second one: a search field, an
 * optional "Matches" section and every entry that can be picked. Shared by
 * combining entries and moving a passkey; the caller supplies the texts.
 * The search text and [listState] belong to the caller, so both survive
 * leaving the picker and coming back.
 */
@Composable
internal fun EntryPicker(
    state: EntryPickerState,
    query: String,
    onQueryChange: (String) -> Unit,
    /** What picking does, shown above the search field. */
    helper: String,
    /** Shown in place of [helper] when the vault is too large for the picker. */
    tooLargeHelper: String,
    /** The heading of the matches section; the section is left out when null. */
    matchesHeader: String?,
    /** Shown when there is nothing to pick and no search. */
    emptyText: String,
    /** The footer for entries a search found but that can't be picked, given how many. */
    hiddenFooter: (Int) -> String,
    passkeyOwners: Set<String>,
    listState: LazyListState,
    onPick: (SnapshotCredential) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        Text(
            text = if (state is EntryPickerState.TooLarge) tooLargeHelper else helper,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
        )
        when (state) {
            EntryPickerState.TooLarge -> VaultTooLargeState()
            EntryPickerState.Loading -> {
                SearchField(query, onQueryChange)
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
            is EntryPickerState.Ready -> {
                SearchField(query, onQueryChange)
                PickerList(
                    content = state.content,
                    query = query,
                    matchesHeader = matchesHeader,
                    emptyText = emptyText,
                    hiddenFooter = hiddenFooter,
                    passkeyOwners = passkeyOwners,
                    listState = listState,
                    onPick = onPick,
                )
            }
        }
    }
}

@Composable
private fun SearchField(query: String, onQueryChange: (String) -> Unit) {
    LockAwareOutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = { Text("Search entries") },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = if (query.isNotEmpty()) {
            { IconButton(onClick = { onQueryChange("") }) { Icon(Icons.Default.Clear, contentDescription = "Clear search") } }
        } else {
            null
        },
        singleLine = true,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
private fun PickerList(
    content: EntryPickerContent,
    query: String,
    matchesHeader: String?,
    emptyText: String,
    hiddenFooter: (Int) -> String,
    passkeyOwners: Set<String>,
    listState: LazyListState,
    onPick: (SnapshotCredential) -> Unit,
) {
    if (content.all.isEmpty()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = if (query.isBlank()) emptyText else "No entries match \"$query\".",
                style = MaterialTheme.typography.bodyLarge,
            )
            if (content.hiddenByType > 0) Footer(hiddenFooter(content.hiddenByType))
        }
        return
    }
    val showMatches = matchesHeader != null && content.matches.isNotEmpty()
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        if (showMatches) {
            item(key = "header:matches") { SectionHeader(matchesHeader.orEmpty()) }
            items(content.matches, key = { "match:${it.id}" }) { entry ->
                PickerRow(entry, hasPasskey = entry.id in passkeyOwners, onClick = { onPick(entry) })
            }
            item(key = "header:all") { SectionHeader("All entries") }
        }
        items(content.all, key = { "all:${it.id}" }) { entry ->
            PickerRow(entry, hasPasskey = entry.id in passkeyOwners, onClick = { onPick(entry) })
        }
        if (content.hiddenByType > 0) {
            item(key = "footer") { Footer(hiddenFooter(content.hiddenByType), Modifier.padding(16.dp)) }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)
            .semantics { heading() },
    )
}

@Composable
private fun Footer(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/**
 * One entry: its monogram, title, username and the host autofill reads
 * (never the raw address, which can hide its real host), and the 2FA and
 * passkey badges. Entries with the same title still differ by host and badges.
 */
@Composable
private fun PickerRow(entry: SnapshotCredential, hasPasskey: Boolean, onClick: () -> Unit) {
    val subtitle = listOfNotNull(
        entry.username.trim().takeIf { it.isNotEmpty() },
        HostExtractor.hostOf(entry.url),
    ).joinToString(" - ")
    ListItem(
        leadingContent = { SiteMonogram(label = entry.title, colourKey = SiteColours.keyFor(entry.url, entry.title)) },
        headlineContent = {
            Text(entry.title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        supportingContent = subtitle.takeIf { it.isNotEmpty() }?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        trailingContent = if (entry.hasOtp || hasPasskey) {
            {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (entry.hasOtp) {
                        Icon(
                            Icons.Outlined.Security,
                            contentDescription = "Has 2FA",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    if (hasPasskey) {
                        Icon(
                            Icons.Outlined.Key,
                            contentDescription = "Has a passkey",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        } else {
            null
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    )
}
