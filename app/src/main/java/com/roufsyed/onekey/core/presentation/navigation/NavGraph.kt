package com.roufsyed.onekey.core.presentation.navigation

import android.app.Activity
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import com.roufsyed.onekey.core.presentation.theme.FavoriteIconSize
import com.roufsyed.onekey.core.presentation.theme.FavoriteIcons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.*
import androidx.navigation.navArgument
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.presentation.animation.UnlockOverlay
import com.roufsyed.onekey.core.presentation.chip.SyncChip
import com.roufsyed.onekey.core.presentation.util.showDeleteMessage
import com.roufsyed.onekey.core.presentation.viewmodel.AppViewModel
import com.roufsyed.onekey.feature.auth.presentation.screen.ChangePasswordScreen
import com.roufsyed.onekey.feature.auth.presentation.screen.LockScreen
import com.roufsyed.onekey.feature.auth.presentation.screen.OnboardingScreen
import com.roufsyed.onekey.feature.auth.presentation.screen.SetupPinScreen
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthViewModel
import com.roufsyed.onekey.feature.importexport.presentation.screen.BackupScreen
import com.roufsyed.onekey.feature.settings.presentation.screen.EmergencyKitSavePromptScreen
import com.roufsyed.onekey.feature.settings.presentation.screen.ManageCategoriesScreen
import com.roufsyed.onekey.feature.settings.presentation.screen.SecretKeyEnableExplainerScreen
import com.roufsyed.onekey.feature.settings.presentation.screen.SettingsFaqScreen
import com.roufsyed.onekey.feature.settings.presentation.screen.SettingsGeneralScreen
import com.roufsyed.onekey.feature.settings.presentation.screen.SettingsPrivacyPolicyScreen
import com.roufsyed.onekey.feature.settings.presentation.screen.SettingsAutofillScreen
import com.roufsyed.onekey.feature.settings.presentation.screen.SettingsPasskeysScreen
import com.roufsyed.onekey.feature.settings.presentation.screen.SettingsScreen
import com.roufsyed.onekey.feature.settings.presentation.screen.SettingsKdfStrengthScreen
import com.roufsyed.onekey.feature.settings.presentation.screen.SettingsSecretKeyScreen
import com.roufsyed.onekey.feature.settings.presentation.screen.SettingsSecurityScreen
import com.roufsyed.onekey.feature.settings.presentation.screen.SettingsSyncScreen
import com.roufsyed.onekey.feature.twofa.presentation.screen.QrScannerScreen
import com.roufsyed.onekey.feature.twofa.presentation.screen.TwoFaListScreen
import com.roufsyed.onekey.feature.vault.presentation.combine.CombineScreen
import com.roufsyed.onekey.feature.vault.presentation.combine.CombineViewModel
import com.roufsyed.onekey.feature.vault.presentation.movepasskey.MovePasskeyScreen
import com.roufsyed.onekey.feature.vault.presentation.movepasskey.MovePasskeyViewModel
import com.roufsyed.onekey.feature.vault.presentation.movepasskey.PasskeyMovedResult
import com.roufsyed.onekey.feature.vault.presentation.screen.CredentialDetailScreen
import com.roufsyed.onekey.feature.vault.presentation.screen.FavouritesScreen
import com.roufsyed.onekey.feature.vault.presentation.screen.passkey.PasskeyListScreen
import com.roufsyed.onekey.feature.vault.presentation.screen.RecycleBinScreen
import com.roufsyed.onekey.feature.vault.presentation.screen.TaggedCredentialListScreen
import com.roufsyed.onekey.feature.vault.presentation.screen.VaultScreen
import com.roufsyed.onekey.feature.vault.presentation.viewmodel.DeleteKind
import kotlinx.coroutines.launch

/**
 * SavedStateHandle key used by [Screen.SecretKeyImportScanner] to return
 * the decoded Secret Key canonical-form string to the previous back-stack
 * entry. The Onboarding screen (which hosts the restore-from-backup
 * dialog) reads this key after the scanner pops to populate its SK input.
 *
 * Value type: String (the 26-char canonical form WITHOUT the "A3-"
 * prefix, as produced by [com.roufsyed.onekey.feature.secretkey.scan.parseEmergencyKitQr]
 * Ok branch). Null / absent means the user cancelled or scanned a
 * non-emergency-kit QR.
 */
const val SK_IMPORT_SCAN_RESULT_KEY = "sk_import_scan_result"

sealed class Screen(val route: String) {
    data object Onboarding : Screen("onboarding")
    data object Lock : Screen("lock")
    data object Vault : Screen("vault")
    data object Favourites : Screen("favourites")
    data object CredentialDetail : Screen("credential/{credentialId}?initialTag={initialTag}&initialType={initialType}") {
        fun createRoute(id: String?, initialTag: String = "", initialType: String = "") =
            "credential/${id ?: "new"}?initialTag=${Uri.encode(initialTag)}&initialType=${Uri.encode(initialType)}"
    }
    /** Combining [CombineViewModel.SURVIVOR_ID_ARG], the entry that stays, with one picked on the screen. */
    data object Combine : Screen("combine/{${CombineViewModel.SURVIVOR_ID_ARG}}") {
        fun createRoute(survivorId: String) = "combine/$survivorId"
    }
    /** Moving passkey [MovePasskeyViewModel.PASSKEY_ID_ARG] from entry [MovePasskeyViewModel.CREDENTIAL_ID_ARG] to one picked on the screen. */
    data object MovePasskey : Screen(
        "passkey/move/{${MovePasskeyViewModel.CREDENTIAL_ID_ARG}}/{${MovePasskeyViewModel.PASSKEY_ID_ARG}}",
    ) {
        fun createRoute(credentialId: String, passkeyId: String) = "passkey/move/$credentialId/$passkeyId"
    }
    data object TwoFaList : Screen("two_fa_list")
    data object Passkeys : Screen("passkeys")
    data object Settings : Screen("settings")
    data object SetupPin : Screen("setup_pin")
    data object ChangePassword : Screen("change_password")
    data object TaggedList : Screen("tagged/{tagName}") {
        fun createRoute(tagName: String) = "tagged/${Uri.encode(tagName)}"
    }
    data object QrScanner : Screen("qr_scanner")
    /**
     * Dedicated QR scanner for the Secret-Key-required restore flow. Distinct
     * from [QrScanner] (which is 2FA-only and saves OTP credentials directly
     * to the database). This route returns the decoded payload to the
     * previous back-stack entry via SavedStateHandle key
     * [SK_IMPORT_SCAN_RESULT_KEY] so the onboarding restore dialog can
     * populate its SK input field.
     */
    data object SecretKeyImportScanner : Screen("secret_key_import_scanner")
    data object Backup : Screen("backup")
    data object RecycleBin : Screen("recycle_bin")
    data object SettingsGeneral : Screen("settings/general")
    data object SettingsSecurity : Screen("settings/security")
    data object SettingsKdfStrength : Screen("settings/security/kdf_strength")
    data object SettingsSecretKey : Screen("settings/security/secret_key")
    data object SettingsSecretKeyEnableExplainer : Screen("settings/security/secret_key/explainer")
    data object SettingsSecretKeyEmergencyKit : Screen("settings/security/secret_key/emergency_kit")
    data object SettingsAutofill : Screen("settings/autofill")
    data object SettingsPasskeys : Screen("settings/passkeys")
    data object SettingsSync : Screen("settings/sync")
    data object SettingsPrivacyPolicy : Screen("settings/privacy_policy")
    data object SettingsFaq : Screen("settings/faq")
    data object ManageCategories : Screen("manage_categories")
}

private val BOTTOM_NAV_ROUTES = setOf(
    Screen.Vault.route,
    Screen.Favourites.route,
    Screen.TwoFaList.route,
    Screen.Passkeys.route,
    Screen.Settings.route,
)

private const val NAV_TRANSITION_MS = 280

@Composable
fun OneKeyNavGraph(
    navController: NavHostController = rememberNavController(),
    startDestination: String,
) {
    val appViewModel: AppViewModel = hiltViewModel()
    val isUnlocked by appViewModel.isUnlocked.collectAsStateWithLifecycle()
    val isShowFavourites by appViewModel.isShowFavourites.collectAsStateWithLifecycle()
    val isShowPasskeys by appViewModel.isShowPasskeys.collectAsStateWithLifecycle()
    val restoreLastScreenOnUnlock by appViewModel.isRestoreLastScreenOnUnlock.collectAsStateWithLifecycle()

    val currentBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = currentBackStackEntry?.destination?.route
    val showBottomNav = currentRoute in BOTTOM_NAV_ROUTES
    val syncChipState by appViewModel.syncChipState.collectAsStateWithLifecycle()

    // App-root snackbar host for transient post-action toasts that must survive a
    // back-stack pop (e.g. "Moved to recycle bin" after deleting from the
    // credential detail screen - the toast outlives the disposing detail composable
    // and renders on the list the user lands on).
    val snackbarHostState = remember { SnackbarHostState() }
    val snackbarScope = rememberCoroutineScope()

    // Messages from work that can finish while the vault is locked, such as
    // combining two entries. They wait in AppMessageCenter and show only while
    // the vault is unlocked and the Lock screen is gone: it stays up for its
    // unlock animation, and when another 1Key screen, such as autofill, did
    // the unlock. deliverMessages follows the lock itself, in the background
    // too; a lock takes the message on screen down and keeps it queued, so no
    // title shows over the Lock screen or waits on screen while locked.
    // Other snackbars, such as the delete toast above, are left as they are.
    val messagesCanShow = currentRoute != null &&
        currentRoute != Screen.Lock.route &&
        currentRoute != Screen.Onboarding.route
    LaunchedEffect(messagesCanShow) {
        if (messagesCanShow) {
            appViewModel.deliverMessages { display ->
                snackbarHostState.showSnackbar(
                    message = display.text,
                    withDismissAction = display.long,
                    duration = if (display.long) SnackbarDuration.Long else SnackbarDuration.Short,
                )
            }
        }
    }

    // Navigate to Lock whenever the vault is locked under a screen that needs it open.
    // When "restore last screen" is enabled we just push Lock on top of the existing
    // back stack - popping it on unlock returns the user to whatever they were on.
    // When disabled we drop the back stack so unlock always lands on Vault.
    LockScreenRedirect(
        navController = navController,
        vaultOpen = appViewModel.vaultOpen,
        keepBackStack = appViewModel::keepsScreensOnLock,
    )

    // If Favourites is hidden while the user is on that tab, bounce them to Vault.
    LaunchedEffect(isShowFavourites) {
        if (!isShowFavourites && currentRoute == Screen.Favourites.route) {
            navController.navigate(Screen.Vault.route) {
                popUpTo(Screen.Vault.route) { inclusive = false }
                launchSingleTop = true
            }
        }
    }

    // Same for the Passkeys tab.
    LaunchedEffect(isShowPasskeys) {
        if (!isShowPasskeys && currentRoute == Screen.Passkeys.route) {
            navController.navigate(Screen.Vault.route) {
                popUpTo(Screen.Vault.route) { inclusive = false }
                launchSingleTop = true
            }
        }
    }

    // The outer Box hosts an UnlockOverlay sibling above the Scaffold. Keeping the morph at
    // app root means the bottom-nav appearing and the NavHost cross-fade both happen
    // *under* the curtain, eliminating the layout pop the user would otherwise see when
    // LockScreen -> Vault navigation flips showBottomNav to true.
    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            bottomBar = {
                AnimatedVisibility(
                    visible = showBottomNav,
                    enter = slideInVertically(
                        animationSpec = tween(280, easing = FastOutSlowInEasing),
                        initialOffsetY = { it },
                    ) + fadeIn(tween(180)),
                    exit = slideOutVertically(
                        animationSpec = tween(220, easing = FastOutLinearInEasing),
                        targetOffsetY = { it },
                    ) + fadeOut(tween(160)),
                ) {
                    OneKeyBottomNav(
                        currentRoute = currentRoute,
                        showFavourites = isShowFavourites,
                        showPasskeys = isShowPasskeys,
                        onNavigate = { navController.navigateToTab(it) },
                    )
                }
            },
            snackbarHost = { SnackbarHost(snackbarHostState) },
        ) { innerPadding ->
            NavHost(
                navController = navController,
                startDestination = startDestination,
                modifier = Modifier.padding(bottom = innerPadding.calculateBottomPadding()),
                enterTransition = { fadeIn(tween(NAV_TRANSITION_MS)) },
                exitTransition = { fadeOut(tween(NAV_TRANSITION_MS)) },
                popEnterTransition = { fadeIn(tween(NAV_TRANSITION_MS)) },
                popExitTransition = { fadeOut(tween(NAV_TRANSITION_MS)) },
            ) {

                composable(Screen.Onboarding.route) { backStackEntry ->
                    val vm = hiltViewModel<AuthViewModel>()
                    val onSetupComplete = {
                        navController.navigate(Screen.Vault.route) {
                            popUpTo(Screen.Onboarding.route) { inclusive = true }
                        }
                    }
                    // A back stack restored after Android closed the app can still hold the
                    // sign-up of a vault that exists by now. It must not start again.
                    val setupWasAlreadyComplete by vm.setupWasAlreadyComplete.collectAsStateWithLifecycle()
                    if (setupWasAlreadyComplete) {
                        LaunchedEffect(Unit) {
                            // Android can also close only the activity under the sign-up's file
                            // picker, as the developer option "Don't keep activities" does. The
                            // picker's result then finds no screen to receive it, so the picker's
                            // hold on auto-lock has to end here.
                            vm.notifyPickerDone()
                            onSetupComplete()
                        }
                        return@composable
                    }
                    // SavedStateHandle landing pad for the SK scanner's
                    // result. When the scanner pops it writes the
                    // canonical SK string under SK_IMPORT_SCAN_RESULT_KEY;
                    // the onboarding screen reads it on the next
                    // composition and forwards to the restore dialog.
                    val scannedSk: String? = backStackEntry
                        .savedStateHandle
                        .remove(SK_IMPORT_SCAN_RESULT_KEY)
                    OnboardingScreen(
                        viewModel = vm,
                        onSetupComplete = onSetupComplete,
                        onScanEmergencyKitQr = {
                            navController.navigate(Screen.SecretKeyImportScanner.route)
                        },
                        scannedSecretKey = scannedSk,
                    )
                }

                composable(Screen.Lock.route) {
                    val vm = hiltViewModel<AuthViewModel>()
                    val activity = LocalContext.current as? Activity
                    // To the background, as Android 12 and later do on Back themselves: the
                    // screens under Lock stay for after the unlock.
                    LockScreenBackHandler(navController, leaveApp = { activity?.moveTaskToBack(true) })
                    LockScreen(
                        viewModel = vm,
                        appViewModel = appViewModel,
                        onUnlocked = {
                            if (restoreLastScreenOnUnlock) {
                                // Pop Lock off the top - the screen the user was on before
                                // auto-lock is right underneath, so this returns them there.
                                val popped = navController.popBackStack(Screen.Lock.route, inclusive = true)
                                // Cold-start fallback: if Lock was the only entry on the stack
                                // (no prior screen to return to), navigate to Vault.
                                if (!popped || navController.currentBackStackEntry == null) {
                                    navController.navigate(Screen.Vault.route) {
                                        popUpTo(navController.graph.id) { inclusive = true }
                                    }
                                }
                            } else {
                                navController.navigate(Screen.Vault.route) {
                                    popUpTo(Screen.Lock.route) { inclusive = true }
                                }
                            }
                        }
                    )
                }

                composable(Screen.Vault.route) {
                    VaultScreen(
                        onAddClick = { type ->
                            // Auto-apply matching tag (Bank Account, Login, …) so the new
                            // credential lands in the user's existing tag-based grouping.
                            // OTHER stays untagged.
                            val initialTag = if (type == CredentialType.OTHER) "" else type.displayName
                            navController.navigate(
                                Screen.CredentialDetail.createRoute(null, initialTag, type.name)
                            )
                        },
                        onTagClick = { tagName ->
                            navController.navigate(Screen.TaggedList.createRoute(tagName))
                        },
                        onCredentialClick = { id ->
                            navController.navigate(Screen.CredentialDetail.createRoute(id))
                        },
                        onRecycleBinClick = { navController.navigate(Screen.RecycleBin.route) },
                    )
                }

                composable(Screen.Favourites.route) {
                    FavouritesScreen(
                        onCredentialClick = { id ->
                            navController.navigate(Screen.CredentialDetail.createRoute(id))
                        },
                    )
                }

                composable(
                    route = Screen.CredentialDetail.route,
                    arguments = listOf(
                        navArgument("credentialId") { type = NavType.StringType },
                        navArgument("initialTag") { type = NavType.StringType; defaultValue = "" },
                        navArgument("initialType") { type = NavType.StringType; defaultValue = "" },
                    ),
                ) { backStackEntry ->
                    // Where one of this entry's passkeys just moved, left by the move screen.
                    val movedResults = backStackEntry.savedStateHandle
                    val passkeyMovedTo by remember(movedResults) { PasskeyMovedResult.observe(movedResults) }
                        .collectAsStateWithLifecycle()
                    CredentialDetailScreen(
                        onBack = { navController.popIfOnTop(backStackEntry) },
                        onDeleted = { kind, credentialId ->
                            // Show the toast on the app-root SnackbarHost so it survives
                            // the imminent disposal of the detail composable. snackbarScope
                            // is tied to the NavGraph composable (app shell), not the
                            // popping screen, so the launched showSnackbar runs to
                            // completion on the list the user lands on. SOFT deletes get
                            // an Undo action that restores the credential via AppViewModel
                            // (which holds the use case across the back-stack pop).
                            snackbarScope.launch {
                                val result = snackbarHostState.showDeleteMessage(
                                    message = when (kind) {
                                        DeleteKind.SOFT -> "Moved to recycle bin"
                                        DeleteKind.HARD -> "Deleted"
                                    },
                                    undoable = kind == DeleteKind.SOFT,
                                )
                                if (result == SnackbarResult.ActionPerformed &&
                                    kind == DeleteKind.SOFT
                                ) {
                                    appViewModel.undoRecycleBinDelete(credentialId)
                                }
                            }
                            navController.popIfOnTop(backStackEntry)
                        },
                        onSavedNew = { newId ->
                            // Replace the "new credential" entry on the back stack with
                            // the freshly-created detail view so system-back lands on
                            // the list (where it would have been if the user had
                            // cancelled), not back inside the editor.
                            if (navController.isOnTop(backStackEntry)) {
                                navController.popBackStack()
                                navController.navigate(Screen.CredentialDetail.createRoute(newId))
                            }
                        },
                        onCombine = { id -> navController.navigate(Screen.Combine.createRoute(id)) },
                        onMovePasskey = { credentialId, passkeyId ->
                            // Single top, so a double tap on the button opens one screen.
                            navController.navigate(Screen.MovePasskey.createRoute(credentialId, passkeyId)) {
                                launchSingleTop = true
                            }
                        },
                        passkeyMovedTo = passkeyMovedTo,
                        // Read when the message ends: a lock that cut it short keeps it for after unlock.
                        onPasskeyMovedEnded = { PasskeyMovedResult.ended(movedResults, vaultUnlocked = isUnlocked) },
                    )
                }

                composable(
                    route = Screen.Combine.route,
                    arguments = listOf(navArgument(CombineViewModel.SURVIVOR_ID_ARG) { type = NavType.StringType }),
                ) { backStackEntry ->
                    CombineScreen(
                        onClose = {
                            // Pops this screen only, back to the entry that stays. The close
                            // request arrives only while this screen is resumed, so it is on top.
                            if (navController.currentBackStackEntry?.id == backStackEntry.id) navController.popBackStack()
                        },
                    )
                }

                composable(
                    route = Screen.MovePasskey.route,
                    arguments = listOf(
                        navArgument(MovePasskeyViewModel.CREDENTIAL_ID_ARG) { type = NavType.StringType },
                        navArgument(MovePasskeyViewModel.PASSKEY_ID_ARG) { type = NavType.StringType },
                    ),
                ) { backStackEntry ->
                    MovePasskeyScreen(
                        onClose = {
                            if (navController.currentBackStackEntry?.id == backStackEntry.id) navController.popBackStack()
                        },
                        onMoved = { targetId ->
                            // The entry the passkey left, under this screen, says where it went.
                            // The result arrives only while this screen is resumed, so it is on top.
                            val onTop = navController.currentBackStackEntry?.id == backStackEntry.id
                            if (onTop) {
                                navController.previousBackStackEntry?.savedStateHandle?.let { PasskeyMovedResult.leave(it, targetId) }
                                navController.popBackStack()
                            }
                            onTop
                        },
                    )
                }

                composable(Screen.TwoFaList.route) {
                    TwoFaListScreen(
                        onBack = { navController.popIfOnTop(it) },
                        showBack = false,
                        onScanQr = { navController.navigate(Screen.QrScanner.route) },
                    )
                }

                composable(Screen.Passkeys.route) {
                    PasskeyListScreen(
                        onCredentialClick = { id ->
                            navController.navigate(Screen.CredentialDetail.createRoute(id))
                        },
                    )
                }

                composable(Screen.QrScanner.route) { backStackEntry ->
                    QrScannerScreen(
                        onBack = { navController.popIfOnTop(backStackEntry) },
                        onSaved = { navController.popIfOnTop(backStackEntry) },
                    )
                }

                composable(Screen.SecretKeyImportScanner.route) { backStackEntry ->
                    // On a successful scan, write the canonical SK
                    // string to the PREVIOUS back-stack entry's
                    // SavedStateHandle under SK_IMPORT_SCAN_RESULT_KEY
                    // and pop. The onboarding screen (which owns the
                    // restore-from-backup dialog) observes that key
                    // and populates its SK input field. Using
                    // SavedStateHandle survives configuration changes
                    // and rotates - the field will still be filled
                    // even if the user rotates the device on the way
                    // back from the scanner. Only while this screen is on
                    // top: under the Lock screen, the previous entry is
                    // not the one that asked for the scan.
                    com.roufsyed.onekey.feature.secretkey.scan.SecretKeyImportScannerScreen(
                        onScanned = { canonicalSk ->
                            if (navController.isOnTop(backStackEntry)) {
                                navController.previousBackStackEntry
                                    ?.savedStateHandle
                                    ?.set(SK_IMPORT_SCAN_RESULT_KEY, canonicalSk)
                                navController.popBackStack()
                            }
                        },
                        onCancel = { navController.popIfOnTop(backStackEntry) },
                    )
                }

                composable(Screen.Settings.route) {
                    SettingsScreen(
                        onBack = { navController.popIfOnTop(it) },
                        showBack = false,
                        onSetupPin = { navController.navigate(Screen.SetupPin.route) },
                        onChangePassword = { navController.navigate(Screen.ChangePassword.route) },
                        onVaultReset = {
                            navController.navigate(Screen.Onboarding.route) {
                                popUpTo(navController.graph.id) { inclusive = true }
                            }
                        },
                        onGeneral = { navController.navigate(Screen.SettingsGeneral.route) },
                        onSecurity = { navController.navigate(Screen.SettingsSecurity.route) },
                        onAutofill = { navController.navigate(Screen.SettingsAutofill.route) },
                        onPasskeys = { navController.navigate(Screen.SettingsPasskeys.route) },
                        onBackup = { navController.navigate(Screen.Backup.route) },
                        onSync = { navController.navigate(Screen.SettingsSync.route) },
                        onPrivacyPolicy = { navController.navigate(Screen.SettingsPrivacyPolicy.route) },
                        onFaq = { navController.navigate(Screen.SettingsFaq.route) },
                    )
                }

                composable(Screen.SettingsGeneral.route) {
                    SettingsGeneralScreen(
                        onBack = { navController.popIfOnTop(it) },
                        onManageCategories = { navController.navigate(Screen.ManageCategories.route) },
                    )
                }

                composable(Screen.SettingsSecurity.route) {
                    SettingsSecurityScreen(
                        onBack = { navController.popIfOnTop(it) },
                        onSetupPin = { navController.navigate(Screen.SetupPin.route) },
                        onChangePassword = { navController.navigate(Screen.ChangePassword.route) },
                        onEncryptionStrength = {
                            navController.navigate(Screen.SettingsKdfStrength.route)
                        },
                        onSecretKey = {
                            navController.navigate(Screen.SettingsSecretKey.route)
                        },
                    )
                }

                composable(Screen.SettingsKdfStrength.route) {
                    SettingsKdfStrengthScreen(onBack = { navController.popIfOnTop(it) })
                }

                composable(Screen.SettingsSecretKey.route) {
                    SettingsSecretKeyScreen(
                        onBack = { navController.popIfOnTop(it) },
                        onNavigateToEnableExplainer = {
                            navController.navigate(Screen.SettingsSecretKeyEnableExplainer.route)
                        },
                        onNavigateToSaveKitPrompt = {
                            navController.navigate(Screen.SettingsSecretKeyEmergencyKit.route)
                        },
                    )
                }

                composable(Screen.SettingsSecretKeyEnableExplainer.route) {
                    // The explainer reuses the SK Settings VM scoped to the
                    // PARENT (SettingsSecretKey) back-stack entry, so the
                    // markEnableRequested call lands on the same VM instance
                    // SettingsSecretKeyScreen will observe after the pop.
                    val parentEntry = remember(it) {
                        navController.getBackStackEntry(Screen.SettingsSecretKey.route)
                    }
                    val skSettingsVm: com.roufsyed.onekey.feature.settings.presentation.viewmodel
                        .SecretKeySettingsViewModel = hiltViewModel(parentEntry)
                    SecretKeyEnableExplainerScreen(
                        // Continue signals the parent screen (via the shared
                        // VM) to mount the master-password reauth dialog.
                        // Without this signal-then-pop pair, popping the
                        // explainer would return the user to a static
                        // SettingsSecretKeyScreen with no reauth surface,
                        // and the user could never actually enable SK -
                        // see blocker B4.
                        onContinue = {
                            if (navController.isOnTop(it)) {
                                skSettingsVm.markEnableRequested()
                                navController.popBackStack()
                            }
                        },
                        onCancel = { navController.popIfOnTop(it) },
                    )
                }

                composable(Screen.SettingsSecretKeyEmergencyKit.route) {
                    // Share the SK Settings VM scoped to the PARENT
                    // (SettingsSecretKey) back-stack entry. Without this
                    // shared scope, hiltViewModel() defaults to the
                    // kit-save back-stack entry and we get a SEPARATE
                    // VM instance from the one SettingsSecretKeyScreen
                    // is observing. After a successful save the kit-
                    // save VM's refreshState() would update its own
                    // _state, but the parent's _state would stay stale
                    // until something else forced a re-read - leaving
                    // the "Save a fresh Emergency Kit" banner stuck on
                    // the parent screen after a successful save.
                    val parentEntry = remember(it) {
                        navController.getBackStackEntry(Screen.SettingsSecretKey.route)
                    }
                    val skSettingsVm: com.roufsyed.onekey.feature.settings.presentation.viewmodel
                        .SecretKeySettingsViewModel = hiltViewModel(parentEntry)
                    EmergencyKitSavePromptScreen(
                        onDone = { navController.popIfOnTop(it) },
                        onBack = { navController.popIfOnTop(it) },
                        vm = skSettingsVm,
                    )
                }

                composable(Screen.SettingsAutofill.route) {
                    SettingsAutofillScreen(onBack = { navController.popIfOnTop(it) })
                }

                composable(Screen.SettingsPasskeys.route) {
                    SettingsPasskeysScreen(
                        onBack = { navController.popIfOnTop(it) },
                        onOpenBackup = { navController.navigate(Screen.Backup.route) },
                    )
                }

                composable(Screen.SettingsSync.route) {
                    SettingsSyncScreen(onBack = { navController.popIfOnTop(it) })
                }

                composable(Screen.SettingsPrivacyPolicy.route) {
                    SettingsPrivacyPolicyScreen(onBack = { navController.popIfOnTop(it) })
                }

                composable(Screen.SettingsFaq.route) {
                    SettingsFaqScreen(onBack = { navController.popIfOnTop(it) })
                }

                composable(Screen.ManageCategories.route) {
                    ManageCategoriesScreen(onBack = { navController.popIfOnTop(it) })
                }

                composable(Screen.RecycleBin.route) {
                    RecycleBinScreen(onBack = { navController.popIfOnTop(it) })
                }

                composable(Screen.Backup.route) { backStackEntry ->
                    // Same SavedStateHandle pattern as the Onboarding host:
                    // when the SK scanner pops it leaves the canonical SK
                    // string under SK_IMPORT_SCAN_RESULT_KEY. BackupScreen
                    // reads + clears the value, then forwards it into
                    // ImportSecretKeyDialog's preFilledFromScan parameter
                    // so the field auto-fills on return from the scanner.
                    val scannedSk: String? = backStackEntry
                        .savedStateHandle
                        .remove(SK_IMPORT_SCAN_RESULT_KEY)
                    BackupScreen(
                        onBack = { navController.popIfOnTop(backStackEntry) },
                        onNavigateToVault = {
                            navController.navigate(Screen.Vault.route) {
                                popUpTo(Screen.Vault.route) { inclusive = false }
                                launchSingleTop = true
                            }
                        },
                        onScanEmergencyKitQr = {
                            navController.navigate(Screen.SecretKeyImportScanner.route)
                        },
                        scannedSecretKey = scannedSk,
                    )
                }

                composable(Screen.SetupPin.route) { backStackEntry ->
                    val vm = hiltViewModel<AuthViewModel>()
                    SetupPinScreen(
                        viewModel = vm,
                        onPinSet = { navController.popIfOnTop(backStackEntry) },
                        onBack = { navController.popIfOnTop(backStackEntry) },
                    )
                }

                composable(Screen.ChangePassword.route) { backStackEntry ->
                    ChangePasswordScreen(
                        onBack = { navController.popIfOnTop(backStackEntry) },
                        onSuccess = { navController.popIfOnTop(backStackEntry) },
                    )
                }

                composable(
                    route = Screen.TaggedList.route,
                    arguments = listOf(navArgument("tagName") { type = NavType.StringType }),
                ) {
                    TaggedCredentialListScreen(
                        onBack = { navController.popIfOnTop(it) },
                        onCredentialClick = { id ->
                            navController.navigate(Screen.CredentialDetail.createRoute(id))
                        },
                        onAddCredential = { type, initialTag ->
                            navController.navigate(
                                Screen.CredentialDetail.createRoute(null, initialTag, type.name)
                            )
                        },
                    )
                }
            }
        }

        UnlockOverlay(appViewModel = appViewModel)

        // Sync chip overlays the top of the screen. Hidden on the Lock and Onboarding
        // routes (showBottomNav is the proxy for "vault is unlocked and on a main
        // surface"). The chip itself is also Idle-aware - it occupies zero height
        // when the engine reports SyncState.Idle, so layout never jumps.
        if (showBottomNav) {
            SyncChip(
                state = syncChipState,
                onDismiss = { appViewModel.dismissSyncChip() },
                onFailureTap = { navController.navigate(Screen.SettingsSync.route) },
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }
    }
}

@Composable
private fun OneKeyBottomNav(
    currentRoute: String?,
    showFavourites: Boolean,
    showPasskeys: Boolean,
    onNavigate: (String) -> Unit,
) {
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    NavigationBar(
        modifier = Modifier.height(64.dp + bottomInset),
        windowInsets = WindowInsets(bottom = bottomInset),
    ) {
        NavigationBarItem(
            selected = currentRoute == Screen.Vault.route,
            onClick = { onNavigate(Screen.Vault.route) },
            icon = { Icon(Icons.Default.Home, contentDescription = "Vault") },
            label = { Text("Vault") },
            alwaysShowLabel = false,
        )
        if (showFavourites) {
            NavigationBarItem(
                selected = currentRoute == Screen.Favourites.route,
                onClick = { onNavigate(Screen.Favourites.route) },
                icon = { Icon(FavoriteIcons.Filled, contentDescription = "Favourites", modifier = Modifier.size(FavoriteIconSize)) },
                label = { Text("Favourites") },
                alwaysShowLabel = false,
            )
        }
        NavigationBarItem(
            selected = currentRoute == Screen.TwoFaList.route,
            onClick = { onNavigate(Screen.TwoFaList.route) },
            icon = { Icon(Icons.Default.Security, contentDescription = "2FA") },
            label = { Text("2FA") },
            alwaysShowLabel = false,
        )
        if (showPasskeys) {
            NavigationBarItem(
                selected = currentRoute == Screen.Passkeys.route,
                onClick = { onNavigate(Screen.Passkeys.route) },
                icon = { Icon(Icons.Default.Key, contentDescription = "Passkeys") },
                label = { Text("Passkeys") },
                alwaysShowLabel = false,
            )
        }
        NavigationBarItem(
            selected = currentRoute == Screen.Settings.route,
            onClick = { onNavigate(Screen.Settings.route) },
            icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
            label = { Text("Settings") },
            alwaysShowLabel = false,
        )
    }
}

// Pop up to Vault so tabs never build an unbounded back stack.
// saveState/restoreState preserves per-tab scroll position across tab switches.
internal fun NavController.navigateToTab(route: String) {
    // The bar still takes taps while it slides out. One right after a lock would save the Lock screen
    // with the tab it leaves, to come back with that tab over an open vault. One right after "Delete
    // vault" would open a tab with no vault behind it.
    if (!topNeedsOpenVault()) return
    navigate(route) {
        popUpTo(Screen.Vault.route) {
            saveState = true
        }
        launchSingleTop = true
        restoreState = true
    }
}
