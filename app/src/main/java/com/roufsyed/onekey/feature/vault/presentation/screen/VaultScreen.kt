package com.roufsyed.onekey.feature.vault.presentation.screen

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import com.roufsyed.onekey.core.presentation.theme.FavoriteIcons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.automirrored.filled.LabelOff
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import com.roufsyed.onekey.core.presentation.util.oneKeyTopBarColors
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.presentation.lockaware.LockAwareModalBottomSheet
import com.roufsyed.onekey.core.presentation.lockaware.LockAwareTextField
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.PasskeyBadgesViewModel
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.VaultViewModel
import kotlinx.coroutines.delay

// Sentinel used to signal "show all credentials" to TaggedCredentialListScreen.
const val TAG_ALL = "_all"
const val TAG_FAVORITES = "_favorites"
// Sentinel for the credentials with no category at all. Not a real category: the app
// never writes it to the database.
const val TAG_UNCATEGORISED = "_uncategorised"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultScreen(
    onAddClick: (CredentialType) -> Unit,
    onTagClick: (String) -> Unit,
    onCredentialClick: (String) -> Unit,
    onRecycleBinClick: () -> Unit,
    viewModel: VaultViewModel = hiltViewModel(),
    passkeyBadges: PasskeyBadgesViewModel = hiltViewModel(),
) {
    val tagCounts by viewModel.tagCounts.collectAsStateWithLifecycle()
    val passkeyIds by passkeyBadges.credentialIdsWithPasskeys.collectAsStateWithLifecycle()
    val totalCount by viewModel.totalCount.collectAsStateWithLifecycle()
    val favoriteCount by viewModel.favoriteCount.collectAsStateWithLifecycle()
    val uncategorisedCount by viewModel.uncategorisedCount.collectAsStateWithLifecycle()
    val recycleBinCount by viewModel.recycleBinCount.collectAsStateWithLifecycle()
    val isRecycleBinEnabled by viewModel.isRecycleBinEnabled.collectAsStateWithLifecycle()
    val isVaultFooterVisible by viewModel.isVaultFooterVisible.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val hideTopBarOnScroll by viewModel.hideTopBarOnScroll.collectAsStateWithLifecycle()
    val searchState by viewModel.searchResults.collectAsStateWithLifecycle()

    // rememberSaveable so a rotation mid-search doesn't collapse the search bar back into
    // the list (the searchQuery itself lives in the VM and is unaffected) and so the
    // add-credential bottom sheet stays open through a config change.
    var isSearchActive by rememberSaveable { mutableStateOf(false) }
    var showBottomSheet by rememberSaveable { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }

    // Pre-seed and clamp the scroll state to the smaller (56 dp) bar height.
    // M3 1.3.2 sets heightOffsetLimit via a SideEffect inside TopAppBar that
    // fires after the first measure - a saved heightOffset from a previous
    // session (default limit -Float.MAX_VALUE) could otherwise drive the
    // bar's layout height negative on the first frame and crash layout(...).
    val barHeightLimitPx = with(LocalDensity.current) { -56.dp.toPx() }
    val topAppBarState = rememberTopAppBarState(initialHeightOffsetLimit = barHeightLimitPx)
    if (topAppBarState.heightOffsetLimit != barHeightLimitPx) {
        topAppBarState.heightOffsetLimit = barHeightLimitPx
    }
    if (topAppBarState.heightOffset < barHeightLimitPx) {
        topAppBarState.heightOffset = barHeightLimitPx
    }
    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior(
        state = topAppBarState,
        canScroll = { hideTopBarOnScroll },
    )
    LaunchedEffect(hideTopBarOnScroll) {
        if (!hideTopBarOnScroll) {
            topAppBarState.heightOffset = 0f
            topAppBarState.contentOffset = 0f
        }
    }

    BackHandler(enabled = isSearchActive) {
        isSearchActive = false
        viewModel.setSearchQuery("")
    }

    LaunchedEffect(isSearchActive) {
        if (isSearchActive) {
            delay(50) // allow the TextField to enter composition before requesting focus
            focusRequester.requestFocus()
        }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            if (isSearchActive) {
                TopAppBar(
                    expandedHeight = 56.dp,
                    colors = oneKeyTopBarColors(),
                    navigationIcon = {
                        IconButton(onClick = {
                            isSearchActive = false
                            viewModel.setSearchQuery("")
                        }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close search")
                        }
                    },
                    title = {
                        LockAwareTextField(
                            value = searchQuery,
                            onValueChange = { viewModel.setSearchQuery(it) },
                            placeholder = {
                                Text(
                                    "Search credentials…",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            singleLine = true,
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent,
                                disabledIndicatorColor = Color.Transparent,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester),
                        )
                    },
                    actions = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { viewModel.setSearchQuery("") }) {
                                Icon(Icons.Default.Clear, contentDescription = "Clear search")
                            }
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            } else {
                TopAppBar(
                    expandedHeight = 56.dp,
                    colors = oneKeyTopBarColors(),
                    title = { Text("1Key") },
                    actions = {
                        IconButton(onClick = { isSearchActive = true }) {
                            Icon(Icons.Default.Search, contentDescription = "Search")
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            }
        },
        floatingActionButton = {
            if (!isSearchActive) {
                FloatingActionButton(
                    onClick = { showBottomSheet = true },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ) {
                    Icon(Icons.Default.Add, contentDescription = "Add credential")
                }
            }
        },
    ) { padding ->
        if (isSearchActive) {
            SearchResultsContent(
                query = searchQuery,
                state = searchState,
                padding = padding,
                passkeyIds = passkeyIds,
                onCredentialClick = onCredentialClick,
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .preferredFrameRate(FrameRateCategory.High),
                contentPadding = PaddingValues(bottom = 88.dp), // clear FAB
            ) {
                // ── All items ──────────────────────────────────────────────────────
                item(key = "all") {
                    TagRow(
                        icon = Icons.Default.GridView,
                        name = "All Items",
                        count = totalCount,
                        onClick = { onTagClick(TAG_ALL) },
                    )
                }

                // ── Favorites ─────────────────────────────────────────────────────
                item(key = "favorites") {
                    TagRow(
                        icon = FavoriteIcons.Outlined,
                        name = "Favorites",
                        count = favoriteCount,
                        onClick = { onTagClick(TAG_FAVORITES) },
                    )
                }

                // ── Section label ─────────────────────────────────────────────────
                item(key = "section_header") {
                    Text(
                        "Categories",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }

                // ── Tag rows ──────────────────────────────────────────────────────
                // The prefix stops a category named like a fixed row's key from crashing the list.
                items(items = tagCounts, key = { "tag:${it.tag.name}" }) { tagWithCount ->
                    TagRow(
                        icon = tagIcon(tagWithCount.tag.name),
                        name = tagWithCount.tag.name,
                        count = tagWithCount.count,
                        onClick = { onTagClick(tagWithCount.tag.name) },
                    )
                }

                // ── Uncategorised ─────────────────────────────────────────────────
                // Credentials with no category, worked out from the credentials like All
                // Items and Favorites. Shown only while there are some. The key is the
                // sentinel, which no category can take: the category rows' keys carry a prefix.
                if (uncategorisedCount > 0) {
                    item(key = TAG_UNCATEGORISED) {
                        TagRow(
                            icon = Icons.AutoMirrored.Filled.LabelOff,
                            name = "Uncategorised",
                            count = uncategorisedCount,
                            onClick = { onTagClick(TAG_UNCATEGORISED) },
                        )
                    }
                }

                // ── Recycle bin ───────────────────────────────────────────────────
                // Render when the bin is enabled, OR when items still live in it after
                // the user disabled the toggle - the disable-confirmation dialog promises
                // those residuals stay restorable, so the entry has to remain reachable
                // until the bin drains. Once empty + disabled, the tile hides cleanly.
                if (isRecycleBinEnabled || recycleBinCount > 0) {
                    item(key = "recycle_bin") {
                        TagRow(
                            icon = Icons.Default.Delete,
                            name = "Recycle Bin",
                            count = recycleBinCount,
                            onClick = onRecycleBinClick,
                        )
                    }
                }


                if (isVaultFooterVisible) {
                    item(key = "privacy_footer") {
                        Text(
                            "Your vault is encrypted and stored only on this device.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }
    }

    if (showBottomSheet) {
        AddCredentialBottomSheet(
            onTypePicked = { type ->
                showBottomSheet = false
                onAddClick(type)
            },
            onDismiss = { showBottomSheet = false },
        )
    }
}

/**
 * Shared "What are you saving?" type-picker sheet. Used by Vault home and the tagged-list
 * screen's TAG_ALL / TAG_FAVORITES / TAG_UNCATEGORISED branches - anywhere there's no
 * implicit credential type from the surrounding context.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AddCredentialBottomSheet(
    onTypePicked: (CredentialType) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    LockAwareModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Text(
            "What are you saving?",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 32.dp),
        ) {
            NEW_CREDENTIAL_TYPE_ORDER.forEach { type ->
                ListItem(
                    leadingContent = {
                        Icon(
                            tagIcon(type.displayName),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    },
                    headlineContent = { Text(type.displayName) },
                    modifier = Modifier.clickable { onTypePicked(type) },
                )
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            ListItem(
                leadingContent = {
                    Icon(
                        Icons.AutoMirrored.Filled.Label,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                headlineContent = {
                    Text(
                        "Other",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                modifier = Modifier.clickable { onTypePicked(CredentialType.OTHER) },
            )
        }
    }
}

// Display order for the "add credential" sheet. OTHER is rendered separately as a fallback.
private val NEW_CREDENTIAL_TYPE_ORDER = listOf(
    CredentialType.LOGIN,
    CredentialType.SECURE_NOTE,
    CredentialType.CREDIT_CARD,
    CredentialType.PASSWORD,
    CredentialType.BANK_ACCOUNT,
    CredentialType.DATABASE,
    CredentialType.EMAIL,
    CredentialType.SERVER,
)

@Composable
private fun SearchResultsContent(
    query: String,
    state: VaultViewModel.SearchState,
    padding: PaddingValues,
    passkeyIds: Set<String>,
    onCredentialClick: (String) -> Unit,
) {
    // Blank-query short-circuit: react to the raw query value rather than wait
    // for the VM's debounced flow, so clearing the field collapses back to the
    // hint immediately instead of showing the previous results for 150 ms.
    if (query.isBlank()) {
        CenteredHint(padding, "Type to search credentials…")
        return
    }
    when (state) {
        is VaultViewModel.SearchState.Idle -> {
            // Reached with a non-blank query only when the snapshot reports
            // Locked - which can only happen during the lock-screen overlay
            // transition. Show the spinner so an in-flight transition reads
            // as "settling" rather than "nothing to search".
            CenteredSpinner(padding)
        }
        is VaultViewModel.SearchState.Loading -> {
            CenteredSpinner(padding)
        }
        is VaultViewModel.SearchState.Bypassed -> {
            CenteredHint(
                padding,
                "Vault is very large \u2014 fast search is disabled. Use All Items to browse.",
            )
        }
        is VaultViewModel.SearchState.Loaded -> {
            if (state.credentials.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            "No results for \u201c$query\u201d",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Try a different search term",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .padding(padding)
                        .preferredFrameRate(FrameRateCategory.High),
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    items(items = state.credentials, key = { it.id }) { credential ->
                        CredentialCard(
                            credential = credential,
                            onClick = { onCredentialClick(credential.id) },
                            hasPasskey = credential.id in passkeyIds,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CenteredHint(padding: PaddingValues, text: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CenteredSpinner(padding: PaddingValues) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator()
    }
}

@Composable
internal fun TagRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    name: String,
    count: Int,
    onClick: () -> Unit,
) {
    ListItem(
        leadingContent = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        headlineContent = {
            Text(name, fontWeight = FontWeight.Medium)
        },
        trailingContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    count.toString(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Icon(
                    Icons.Default.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        // Transparent so the row picks up the Scaffold's background instead of
        // the M3 ListItem default of `surface` (which differs from `background`
        // in our palette by a few % and produces visible card-on-bg banding).
        colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    )
}

internal fun tagIcon(name: String) = when (name) {
    "Login"        -> Icons.Default.Lock
    "Secure Note"  -> Icons.Default.Description
    "Credit Card"  -> Icons.Default.CreditCard
    "Password"     -> Icons.Default.Key
    "Bank Account" -> Icons.Default.AccountBalance
    "Database"     -> Icons.Default.Storage
    "Email Account"-> Icons.Default.Email
    "Server"       -> Icons.Default.Computer
    else           -> Icons.AutoMirrored.Filled.Label
}
