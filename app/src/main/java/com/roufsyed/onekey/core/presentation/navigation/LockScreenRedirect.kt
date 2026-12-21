package com.roufsyed.onekey.core.presentation.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

/**
 * Whether the screen at [route] may be on top while the vault is locked. [previousRoute] is
 * the screen under it. Any screen not named here needs an open vault, also one added later.
 *
 * - The Lock screen itself.
 * - Onboarding: it runs before there is a vault, and its last pages (the Emergency Kit, "vault
 *   is ready") stay up when the new vault locks.
 * - The Secret Key scanner, but only over onboarding, where it reads an Emergency Kit for a
 *   restore, before there is a vault. Backup opens the same scanner for an import into the open
 *   vault, so over Backup a lock has to cover it like any other screen.
 * - No route: no screen is up yet, so there is nothing to cover.
 */
internal fun mayShowWhileLocked(route: String?, previousRoute: String?): Boolean = when (route) {
    null, Screen.Lock.route, Screen.Onboarding.route -> true
    Screen.SecretKeyImportScanner.route -> previousRoute == Screen.Onboarding.route
    else -> false
}

/**
 * Goes to the Lock screen whenever the vault is locked and the screen on top needs it open (see
 * [mayShowWhileLocked]), however it got there: a lock, a back stack restored after Android
 * closed the app, the end of onboarding, an unlock that a new lock overtook, or another screen
 * that popped itself. While the app is in the background it waits, and it checks again on return.
 *
 * @param vaultOpen the vault's own state. A copy of it could still say locked right after an unlock.
 * @param keepBackStack whether the screens stay in place under the Lock screen, so that the
 *   unlock returns to the last one ("Pick up where you left off"). If not, they are dropped and
 *   the unlock starts at the Vault screen.
 */
@Composable
internal fun LockScreenRedirect(
    navController: NavController,
    vaultOpen: Flow<Boolean>,
    keepBackStack: suspend () -> Boolean,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentKeepBackStack by rememberUpdatedState(keepBackStack)
    LaunchedEffect(navController, vaultOpen, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            navController.showLockScreenWhenLocked(vaultOpen) { currentKeepBackStack() }
        }
    }
}

/**
 * The work of [LockScreenRedirect], until it is cancelled. Each decision reads the vault and the
 * back stack as they are at that moment, so it does not matter whether the change of the vault or
 * the change of the screen is noticed first: after an unlock the vault is open by the time the
 * Lock screen goes, and a lock that came just before a screen is still found.
 */
internal suspend fun NavController.showLockScreenWhenLocked(
    vaultOpen: Flow<Boolean>,
    keepBackStack: suspend () -> Boolean,
) {
    // Runs again for every screen that comes on top, and for the one that is there at the start.
    currentBackStackEntryFlow.collectLatest {
        while (topNeedsOpenVault()) {
            vaultOpen.first { open -> !open }
            // Something came up over the Lock screen. It goes, so there is never a second Lock screen.
            if (popBackStack(Screen.Lock.route, inclusive = false)) break
            val keep = keepBackStack()
            // Reading that takes a moment, and by now the vault can be open or another screen on top.
            if (vaultOpen.first() || !topNeedsOpenVault()) continue
            navigate(Screen.Lock.route) {
                launchSingleTop = true
                if (!keep) popUpTo(graph.id) { inclusive = false }
            }
        }
    }
}

/** Whether the screen on top needs an open vault, by [mayShowWhileLocked]. */
internal fun NavController.topNeedsOpenVault(): Boolean = !mayShowWhileLocked(
    route = currentBackStackEntry?.destination?.route,
    previousRoute = previousBackStackEntry?.destination?.route,
)

/**
 * Whether [entry]'s screen is the one on top. A screen asks this before it closes itself, because
 * another one can be there by then: its work can end after a lock brought up the Lock screen, and a
 * tap can still reach it while it fades out. popBackStack would then take away the Lock screen, or,
 * after a double tap on Back, the screen below.
 */
internal fun NavController.isOnTop(entry: NavBackStackEntry): Boolean = currentBackStackEntry?.id == entry.id

/**
 * Closes [entry]'s screen if it is the one on top (see [isOnTop]). A screen that is done while it is
 * under the Lock screen closes after the unlock.
 */
internal fun NavController.popIfOnTop(entry: NavBackStackEntry) {
    if (isOnTop(entry)) popBackStack()
}

/**
 * Back on the Lock screen. With a screen under it, Back would uncover that screen while the vault
 * is locked, so it calls [leaveApp] instead. With nothing under it, this stays out of the way: the
 * system's own Back leaves the app, with its own animation.
 */
@Composable
internal fun LockScreenBackHandler(navController: NavController, leaveApp: () -> Unit) {
    BackHandler(enabled = navController.previousBackStackEntry != null, onBack = leaveApp)
}
