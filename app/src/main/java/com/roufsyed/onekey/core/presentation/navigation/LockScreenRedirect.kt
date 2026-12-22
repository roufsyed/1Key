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
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Whether the screen at [route] may be on top while the vault is locked. [previousRoute] is
 * the screen under it. Any screen not named here needs an open vault, also one added later.
 * While no vault exists, [mayShowWithoutVault] decides instead.
 *
 * - The Lock screen itself.
 * - Onboarding, until its sign-up is finished ([signUpFinished]). Until then there is no vault, or
 *   the set-up or restore that makes one still runs or ended with an error to show. The last pages
 *   (the Emergency Kit, "vault is ready") come after that and need the open vault: without it there
 *   is no Secret Key to show or to save.
 * - The Secret Key scanner, but only over such an onboarding, where it reads an Emergency Kit for a
 *   restore. Backup opens the same scanner for an import into the open vault, so over Backup a lock
 *   has to cover it like any other screen.
 * - No route: no screen is up yet, so there is nothing to cover.
 */
internal fun mayShowWhileLocked(route: String?, previousRoute: String?, signUpFinished: Boolean): Boolean = when (route) {
    null, Screen.Lock.route -> true
    Screen.Onboarding.route -> !signUpFinished
    Screen.SecretKeyImportScanner.route -> previousRoute == Screen.Onboarding.route && !signUpFinished
    else -> false
}

/**
 * Whether the screen at [route] may be on top while no vault exists. [previousRoute] is the screen
 * under it. Only the sign-up, which makes a vault, and the Secret Key scanner that it opens over
 * itself for a restore. Every other screen needs a vault, also one added later, and so does the
 * Lock screen: without a vault there is nothing to unlock. No route: no screen is up yet, so there
 * is nothing to replace.
 */
internal fun mayShowWithoutVault(route: String?, previousRoute: String?): Boolean = when (route) {
    null, Screen.Onboarding.route -> true
    Screen.SecretKeyImportScanner.route -> previousRoute == Screen.Onboarding.route
    else -> false
}

/**
 * Goes to the Lock screen whenever the vault is locked and the screen on top needs it open (see
 * [mayShowWhileLocked]), however it got there: a lock, a back stack restored after Android
 * closed the app, a sign-up that finished after its vault had locked, the end of onboarding, an
 * unlock that a new lock overtook, or another screen that popped itself.
 *
 * Goes to the sign-up instead whenever no vault exists and the screen on top is not part of it
 * (see [mayShowWithoutVault]): after "Delete vault", whose lock brings up the Lock screen while the
 * delete runs, and on a back stack that Android restored after the vault was gone. Once it has
 * read that no vault exists, it brings up no Lock screen, and the sign-up takes the place of one
 * that is up. While the app is in the background it waits, and it checks again on return.
 *
 * @param vaultOpen the vault's own state. A copy of it could still say locked right after an unlock.
 * @param vaultExists whether a vault exists, from the auth store itself (AuthRepository.isSetupComplete).
 * @param signUpState the state of the sign-up that an onboarding entry shows, from the entry's own
 *   view model: a copy that the screen keeps stands still in the background.
 * @param keepBackStack whether the screens stay in place under the Lock screen, so that the
 *   unlock returns to the last one ("Pick up where you left off"). If not, they are dropped and
 *   the unlock starts at the Vault screen. A finished sign-up stays either way (see
 *   [leaveLockScreen]).
 */
@Composable
internal fun LockScreenRedirect(
    navController: NavController,
    vaultOpen: Flow<Boolean>,
    vaultExists: Flow<Boolean>,
    signUpState: (NavBackStackEntry) -> StateFlow<AuthUiState>,
    keepBackStack: suspend () -> Boolean,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentSignUpState by rememberUpdatedState(signUpState)
    val currentKeepBackStack by rememberUpdatedState(keepBackStack)
    LaunchedEffect(navController, vaultOpen, vaultExists, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { navController.showSignUpWhenNoVault(vaultExists) }
            navController.showLockScreenWhenLocked(
                vaultOpen = vaultOpen,
                vaultExists = vaultExists,
                signUpState = { onboarding -> currentSignUpState(onboarding) },
                keepBackStack = { currentKeepBackStack() },
            )
        }
    }
}

/**
 * The Lock screen's part of [LockScreenRedirect], until it is cancelled. Each decision reads the
 * vault, the sign-up and the back stack as they are at that moment, so it does not matter which
 * change is noticed first: after an unlock the vault is open by the time the Lock screen goes, and
 * a lock that came just before a screen, or before a sign-up finished, is still found. It brings
 * up no Lock screen once it has read that the vault is gone, also when the vault goes while the
 * setting is read. A vault that goes in the few turns of the main thread between its last read
 * and the Lock screen gets that Lock screen, and [showSignUpWhenNoVault] then puts the sign-up in
 * its place.
 */
internal suspend fun NavController.showLockScreenWhenLocked(
    vaultOpen: Flow<Boolean>,
    vaultExists: Flow<Boolean>,
    signUpState: (NavBackStackEntry) -> StateFlow<AuthUiState>,
    keepBackStack: suspend () -> Boolean,
) {
    // A vault to unlock: one that exists and is not open.
    val locked = combine(vaultOpen, vaultExists) { open, exists -> exists && !open }
    fun signUpFinished() = signUpOnTop()?.let { signUpState(it).value } is AuthUiState.SetupComplete
    // Runs again for every screen that comes on top, and for the one that is there at the start.
    currentBackStackEntryFlow.collectLatest {
        // A sign-up finishes without a new screen on top, and its vault can lock before that.
        signUpOnTop()?.let { signUp -> signUpState(signUp).first { it is AuthUiState.SetupComplete } }
        while (topNeedsOpenVault(signUpFinished())) {
            locked.first { it }
            // Something came up over the Lock screen. It goes, so there is never a second Lock screen.
            if (popBackStack(Screen.Lock.route, inclusive = false)) break
            val keep = keepBackStack()
            // Reading that takes a moment, and by now the vault can be open or gone, or another
            // screen on top.
            if (!locked.first() || !topNeedsOpenVault(signUpFinished())) continue
            val signUpStays = signUpOnTop() != null
            navigate(Screen.Lock.route) {
                launchSingleTop = true
                if (signUpStays) {
                    popUpTo(Screen.Onboarding.route) { inclusive = false }
                } else if (!keep) {
                    popUpTo(graph.id) { inclusive = false }
                }
            }
        }
    }
}

/**
 * The sign-up's part of [LockScreenRedirect], until it is cancelled. While no vault exists, a screen
 * on top that [mayShowWithoutVault] does not allow goes, with every screen under it, and a new
 * sign-up takes their place, as at the first start of the app. A sign-up that is there stays as it
 * is, with its scanner, also while it makes the vault.
 */
internal suspend fun NavController.showSignUpWhenNoVault(vaultExists: Flow<Boolean>) {
    vaultExists.collectLatest { exists ->
        if (exists) return@collectLatest
        // Runs again for every screen that comes on top, and for the one that is there now.
        currentBackStackEntryFlow.collect {
            val top = currentBackStackEntry?.destination?.route
            if (!mayShowWithoutVault(top, previousBackStackEntry?.destination?.route)) {
                navigate(Screen.Onboarding.route) { popUpTo(graph.id) { inclusive = true } }
            }
        }
    }
}

/** Whether the screen on top needs an open vault, by [mayShowWhileLocked]. */
internal fun NavController.topNeedsOpenVault(signUpFinished: Boolean): Boolean = !mayShowWhileLocked(
    route = currentBackStackEntry?.destination?.route,
    previousRoute = previousBackStackEntry?.destination?.route,
    signUpFinished = signUpFinished,
)

/** The onboarding on top, also with the Secret Key scanner that it opened over it. Null for any other screen. */
private fun NavController.signUpOnTop(): NavBackStackEntry? {
    val scannerOnTop = currentBackStackEntry?.destination?.route == Screen.SecretKeyImportScanner.route
    val entry = if (scannerOnTop) previousBackStackEntry else currentBackStackEntry
    return entry?.takeIf { it.destination.route == Screen.Onboarding.route }
}

/**
 * Leaves the Lock screen after an unlock. With [keepBackStack] it goes back to the screen under it,
 * otherwise to the Vault screen. A finished sign-up under the Lock screen always comes back, because
 * its Emergency Kit may still have to be saved.
 */
internal fun NavController.leaveLockScreen(keepBackStack: Boolean) {
    val signUpIsUnder = previousBackStackEntry?.destination?.route == Screen.Onboarding.route
    if (keepBackStack || signUpIsUnder) {
        // Pop Lock off the top - the screen the user was on before
        // auto-lock is right underneath, so this returns them there.
        val popped = popBackStack(Screen.Lock.route, inclusive = true)
        // Cold-start fallback: if Lock was the only entry on the stack
        // (no prior screen to return to), navigate to Vault.
        if (!popped || currentBackStackEntry == null) {
            navigate(Screen.Vault.route) {
                popUpTo(graph.id) { inclusive = true }
            }
        }
    } else {
        navigate(Screen.Vault.route) {
            popUpTo(Screen.Lock.route) { inclusive = true }
        }
    }
}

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
