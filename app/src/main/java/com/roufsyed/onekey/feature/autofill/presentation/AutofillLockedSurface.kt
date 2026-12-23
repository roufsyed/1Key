package com.roufsyed.onekey.feature.autofill.presentation

import android.app.Activity
import android.view.ViewTreeObserver
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.roufsyed.onekey.core.presentation.animation.PremiumMorphEasing
import com.roufsyed.onekey.core.presentation.animation.UnlockTransitionPhase
import com.roufsyed.onekey.core.presentation.animation.UnlockTransitionTimings
import com.roufsyed.onekey.core.presentation.lockaware.LockLogoSection
import com.roufsyed.onekey.core.presentation.lockaware.PasswordUnlockSection
import com.roufsyed.onekey.core.presentation.lockaware.PinUnlockSection
import com.roufsyed.onekey.core.presentation.util.BiometricPromptController
import com.roufsyed.onekey.core.presentation.util.rememberCanUseBiometric
import com.roufsyed.onekey.core.presentation.viewmodel.AppViewModel
import com.roufsyed.onekey.core.security.LockReason
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthEvent
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthUiState
import com.roufsyed.onekey.feature.auth.presentation.viewmodel.AuthViewModel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Same-frame jitter absorber applied AFTER the auto-trigger observes window
 * focus returned. See `LockScreen.POST_FOCUS_SETTLE_MS` for the rationale -
 * the two surfaces share the same race against power-press-driven onPause,
 * and both gate on `View.hasWindowFocus()` which empirically dispatches on
 * the main looper before `onPause` does, paired with `repeatOnLifecycle`
 * and a re-check after the settle for defense in depth.
 */
private const val POST_FOCUS_SETTLE_MS = 50L

/**
 * Shared lock surface for the autofill activities, replacing the per-activity
 * master-password-only panes. Mirrors the main [com.roufsyed.onekey.feature.auth.presentation.screen.LockScreen]
 * unlock decision tree exactly - biometric (auto-triggered if enabled), PIN
 * (if set up), master password (always available as fallback) - minus the
 * animated logo, morph transition, and full LockReason modal. The autofill
 * activity is a thin one-shot surface; the modal explanation is shown once
 * in the main app when the lockout fires, and re-showing it on every
 * autofill picker would train the user to dismiss security warnings.
 *
 * Mode selection follows the same priority order as `LockScreen`:
 *
 *  1. `mustUsePassword` (= `requiresMasterPasswordRecheck || lockReason != null ||
 *     quickUnlockUnavailable`) → render password section, suppress biometric and PIN
 *     affordances.
 *  2. `isPinSetup && !forcePasswordFallback` → render PIN section + biometric
 *     trigger.
 *  3. Otherwise → render password section + biometric trigger.
 *
 * The auto-biometric trigger fires once per surface entry, gated on
 * `state is AuthUiState.Idle` so it won't fire during a recompose triggered
 * by `_state` flipping after a successful unlock. `rememberSaveable`
 * persistence prevents a rotation mid-prompt from re-firing it.
 *
 * `LockReason` and `requiresMasterPasswordRecheck` flips during the user's
 * stay on the screen are honoured live - the [BiometricPromptController]
 * cancels any in-flight prompt and the section flips to password-only.
 *
 * @param target friendly destination string ("github.com" / "com.acme.app")
 * @param headlineText e.g. "Unlock 1Key to fill" / "Unlock 1Key to save"
 * @param submitButtonLabel passed through to [PasswordUnlockSection]'s button
 * @param appViewModel app-scope ViewModel that owns the global unlock-morph
 *   phase the same way it does for [com.roufsyed.onekey.feature.auth.presentation.screen.LockScreen].
 *   The hosting activity must mount [com.roufsyed.onekey.core.presentation.animation.UnlockOverlay]
 *   bound to this same instance so the morph circle has a Canvas to draw on.
 * @param biometricController activity-scoped lifecycle holder for the
 *   BiometricPrompt (survives configuration change, cancels in `onDestroy`)
 * @param onUnlocked fired after the celebration + morph reaches `Held`,
 *   plus a [UnlockTransitionTimings.POST_HELD_NAV_BUFFER_MS] buffer, and only
 *   if the vault is still open by then. The activity should swap to its
 *   post-unlock surface in response. Mirrors `LockScreen`'s `onUnlocked`
 *   contract exactly.
 * @param onAbort cancel-and-finish from the activity
 */
@Composable
fun AutofillLockedSurface(
    target: String,
    headlineText: String,
    submitButtonLabel: String,
    authViewModel: AuthViewModel,
    appViewModel: AppViewModel,
    biometricController: BiometricPromptController,
    onUnlocked: () -> Unit,
    onAbort: () -> Unit,
    cancelLabel: String = "Cancel autofill",
) {
    val state by authViewModel.state.collectAsStateWithLifecycle()
    val isPinSetup by authViewModel.isPinSetup.collectAsStateWithLifecycle()
    val isBiometricEnabled by authViewModel.isBiometricEnabled.collectAsStateWithLifecycle()
    val requiresMasterPasswordRecheck by authViewModel.requiresMasterPasswordRecheck.collectAsStateWithLifecycle()
    val lockReason by authViewModel.lockReason.collectAsStateWithLifecycle()
    val passwordLockoutUntilMs by authViewModel.passwordLockoutUntilMs.collectAsStateWithLifecycle()
    val pinLockoutUntilMs by authViewModel.pinLockoutUntilMs.collectAsStateWithLifecycle()
    val biometricUnlockGate by authViewModel.biometricUnlockGate.collectAsStateWithLifecycle()
    val biometricAttemptsRemaining by authViewModel.biometricAttemptsRemaining.collectAsStateWithLifecycle()
    // Set once a PIN or biometric unlock has found that it cannot work right now (for how long,
    // see AuthViewModel.quickUnlockUnavailable): only the master password is offered then
    // (mustUsePassword below).
    val quickUnlockUnavailable by authViewModel.quickUnlockUnavailable.collectAsStateWithLifecycle()
    val canUseBiometric = rememberCanUseBiometric()

    // Local fallback flag: flipped by "Forgot PIN?" or PinAttemptsExhausted event.
    // rememberSaveable so a configuration change mid-fallback doesn't bounce the
    // user back to the PIN screen while they're typing their password.
    var forcePasswordFallback by rememberSaveable { mutableStateOf(false) }

    // Single-shot biometric auto-trigger flag.
    //
    // `rememberSaveable` so a rotation does not re-fire the prompt under a user
    // who already dismissed it; the companion ON_PAUSE observer below resets it
    // when the activity is actually going to background (screen-off, finish,
    // navigation away) so the next ON_RESUME re-fires cleanly.
    var autoTriggeredBiometric by rememberSaveable { mutableStateOf(false) }

    // Listen for the PinAttemptsExhausted event so the autofill surface flips
    // to the master-password fallback identically to the main LockScreen. The
    // VM emits this event from `unlockWithPin` after the 3rd wrong PIN.
    LaunchedEffect(Unit) {
        authViewModel.events.collect { event ->
            if (event is AuthEvent.PinAttemptsExhausted) {
                forcePasswordFallback = true
            }
        }
    }

    // Cancel any in-flight biometric prompt the moment a lock reason lands.
    // This handles the recordBiometricFailure → lock() → lockReason flips
    // path while the system prompt is still on screen.
    LaunchedEffect(lockReason) {
        if (lockReason != null) {
            biometricController.cancel()
        }
    }

    // Drives the LockScreen-style slide-up + fade as the morph overlay
    // expands. Value goes 0 → 1 over `MORPH_EXPAND_DURATION_MS`-ish so
    // the surface clears the way for the [UnlockOverlay] Canvas circle.
    val lockScreenExitProgress = remember { Animatable(0f) }

    // Logo celebration plays first (LockLogoSection's pulse + rotate + ripple
    // on the `AuthUiState.Unlocked` LaunchedEffect), then we hand the morph
    // off to the activity-mounted UnlockOverlay so its expanding-circle
    // takes over while we slide the lock surface out. Identical pipeline
    // to LockScreen.kt - same delay constants, same morph hooks, same
    // Held-phase gate and check of the vault before invoking onUnlocked.
    LaunchedEffect(state) {
        if (state is AuthUiState.Unlocked) {
            lockScreenExitProgress.snapTo(0f)
            delay(UnlockTransitionTimings.LOGO_CELEBRATION_DELAY_MS)
            appViewModel.beginUnlockMorph()
            coroutineScope {
                launch {
                    delay(230)
                    lockScreenExitProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = 860, easing = PremiumMorphEasing),
                    )
                }
                launch {
                    appViewModel.unlockPhase.first { it is UnlockTransitionPhase.Held }
                    delay(UnlockTransitionTimings.POST_HELD_NAV_BUFFER_MS)
                    if (authViewModel.confirmStillOpen()) onUnlocked()
                }
            }
        } else {
            lockScreenExitProgress.snapTo(0f)
            appViewModel.resetUnlockMorph()
        }
    }

    val biometricBlockedByLockReason = lockReason != null
    val mustUsePassword = requiresMasterPasswordRecheck || biometricBlockedByLockReason || quickUnlockUnavailable

    val context = LocalContext.current

    // Window-focus gate: a redundant guard on top of `repeatOnLifecycle(RESUMED)`
    // that catches power-press races the lifecycle gate alone misses.
    //
    // Both the window-focus dispatch and `onPause` ride the main looper. In
    // practice the focus-loss dispatch lands earlier on a power-press, so
    // observing `hasWindowFocus == false` is an earlier "user has stopped
    // looking" signal than the lifecycle's `RESUMED -> STARTED` transition.
    // The combination survives heavy main-thread load (the autofill lock()
    // path can block main for several hundred ms).
    //
    // Re-read `view.hasWindowFocus()` immediately after attaching the
    // listener so the initial state catches up if focus was lost between
    // the `remember` snapshot and the attach.
    val view = LocalView.current
    var hasWindowFocus by remember { mutableStateOf(view.hasWindowFocus()) }
    DisposableEffect(view) {
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            hasWindowFocus = focused
        }
        val attachedObserver = view.viewTreeObserver
        attachedObserver.addOnWindowFocusChangeListener(listener)
        hasWindowFocus = view.hasWindowFocus()
        onDispose {
            // Use the observer we attached to; if it has been killed (merged
            // into a parent on view detach), fall back to the View's current
            // ViewTreeObserver and swallow the documented IllegalStateException
            // a dead observer raises on removal.
            val target = if (attachedObserver.isAlive) attachedObserver else view.viewTreeObserver
            try {
                target.removeOnWindowFocusChangeListener(listener)
            } catch (_: IllegalStateException) {
                // Observer killed between the isAlive check and the call.
                // The listener is unreachable anyway.
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    // Reset the single-shot flag on real background transitions but NOT on
    // configuration changes. The bug this fixes: pressing power on the
    // autofill picker fires `biometricController.show()` while the activity
    // is moving through ON_PAUSE -> ON_STOP; the system cancels that prompt,
    // but `rememberSaveable` keeps `autoTriggeredBiometric == true`, so on
    // screen-wake nothing re-fires and the user has to tap "Use biometric"
    // manually. The `isChangingConfigurations` guard preserves the rotation
    // invariant: rotating mid-prompt does not re-fire under a typing user.
    //
    // `biometricController.cancel()` is idempotent (BiometricPromptController.kt)
    // and atomically releases the AutoLockManager inactivity suppression.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                val isConfigChange = (context as? Activity)?.isChangingConfigurations == true
                if (!isConfigChange) {
                    biometricController.cancel()
                    autoTriggeredBiometric = false
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Auto-trigger biometric exactly once per surface entry.
    //
    // Two gates compose into the trigger:
    //   1. `repeatOnLifecycle(RESUMED)` cancels the coroutine on ON_PAUSE.
    //   2. `snapshotFlow { hasWindowFocus }.filter { it }.first()` suspends
    //      until our window actually has user focus.
    // Each gate alone is insufficient: a lifecycle-only gate races onPause
    // dispatch (same main looper our lock() path can saturate), and a
    // focus-only check would have a small read-vs-listener race. The
    // combination catches the power-press race that the previous time-based
    // delay missed under heavy main-thread load.
    //
    // The settle delay absorbs same-frame jitter. After settle, we re-check
    // `hasWindowFocus` in the gate body: between `first()` and the body,
    // a queued focus-loss could have flipped the flag back to false, and
    // without the re-check we would fire on an unfocused window.
    //
    // The `autoTriggeredBiometric = true` latch is set AFTER
    // `biometricController.show(...)` returns. A failure-to-mount (exception,
    // host-cast misuse) leaves the latch unset so the next ON_RESUME cycle
    // can retry.
    //
    // Gates inside the block (post-settle):
    //  - we haven't fired yet (`rememberSaveable` flag),
    //  - window focus is still ours (re-check vs `first()` race),
    //  - the unified atomic gate from AuthViewModel says biometric is OK
    //    (biometric pref on AND no lock reason - read together to avoid the
    //    cold-start race where one half flipped first),
    //  - the OS reports biometric is currently available,
    //  - the master-password recheck interval has not elapsed,
    //  - no PIN or biometric unlock found that it cannot work right now,
    //  - the VM is sitting in Idle (avoids re-fire during a Loading->Unlocked
    //    transition where the gate momentarily re-emits the same value).
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { hasWindowFocus }.filter { it }.first()
            delay(POST_FOCUS_SETTLE_MS)
            if (!autoTriggeredBiometric &&
                hasWindowFocus &&
                state is AuthUiState.Idle &&
                biometricUnlockGate.biometricEnabled &&
                !biometricUnlockGate.lockReasonSet &&
                canUseBiometric &&
                !requiresMasterPasswordRecheck &&
                !quickUnlockUnavailable
            ) {
                biometricController.show(
                    onSuccess = { authViewModel.unlockWithBiometric() },
                    onError = { msg -> authViewModel.setBiometricError(msg) },
                    onAuthFailed = { authViewModel.recordBiometricFailure() },
                )
                autoTriggeredBiometric = true
            }
        }
    }

    val errorMessage = (state as? AuthUiState.Error)?.message

    // Mirrors LockScreen exactly:
    //   * BoxWithConstraints + vertical-gradient background for the same
    //     atmospheric tint as the main lock screen.
    //   * Responsive horizontal padding (24/32 dp by screen width).
    //   * Proportional top spacing clamped to 44-120 dp, so the logo lands
    //     in the same band on every device.
    //   * Outer Column wears the slide-up/fade graphicsLayer driven by
    //     `lockScreenExitProgress`, the same Animatable LockScreen uses.
    //   * Two-section split (hero on top, form pinned bottom) so the
    //     keyboard never hides the unlock button.
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.background,
                        MaterialTheme.colorScheme.background,
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                    ),
                )
            ),
    ) {
        val density = LocalDensity.current
        val horizontalPadding = if (maxWidth < 400.dp) 24.dp else 32.dp
        val topSpacing = (maxHeight * 0.13f).coerceIn(44.dp, 120.dp)
        val exitTravelPx = remember(maxHeight, density) { with(density) { maxHeight.toPx() * 1.08f } }
        val exitProgress = lockScreenExitProgress.value

        Column(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationY = -exitTravelPx * exitProgress
                    alpha = 1f - (0.24f * exitProgress)
                },
        ) {
            // ── Hero ────────────────────────────────────────────────────
            Column(
                modifier = Modifier
                    .weight(1f, fill = true)
                    .statusBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = horizontalPadding),
                horizontalAlignment = Alignment.Start,
            ) {
                Spacer(Modifier.height(topSpacing))
                LockLogoSection(
                    state = state,
                    modifier = Modifier
                        .align(Alignment.Start)
                        .padding(start = 16.dp),
                )
                Spacer(Modifier.height(28.dp))
                Text(
                    "$headlineText.",
                    style = MaterialTheme.typography.displayMedium,
                    fontWeight = FontWeight.ExtraBold,
                    lineHeight = MaterialTheme.typography.displayMedium.lineHeight,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(Modifier.height(12.dp))
                // The site/app we are filling into, on a tinted surface so
                // it reads as a distinct identifier (not body copy). Slots
                // into LockScreen's subtitle position with matching
                // typography (titleMedium).
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Text(
                        text = target,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Start,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
            }

            // ── Form ────────────────────────────────────────────────────
            Column(
                modifier = Modifier
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = horizontalPadding, vertical = 16.dp),
                horizontalAlignment = Alignment.Start,
            ) {
                // Inline banners explain why the user is being forced to
                // type their master password. Two reasons may compose; show
                // the more-specific lock-reason copy when both are true.
                when {
                    biometricBlockedByLockReason -> {
                        LockReasonBanner(lockReason!!)
                        Spacer(Modifier.height(14.dp))
                    }
                    requiresMasterPasswordRecheck -> {
                        RecheckBanner()
                        Spacer(Modifier.height(14.dp))
                    }
                }

                when {
                    mustUsePassword -> {
                        PasswordUnlockSection(
                            state = state,
                            lockoutUntilMs = passwordLockoutUntilMs,
                            onPasswordSubmit = { authViewModel.unlockWithPassword(it) },
                            submitButtonLabel = submitButtonLabel,
                        )
                    }
                    isPinSetup && !forcePasswordFallback -> {
                        PinUnlockSection(
                            state = state,
                            lockoutUntilMs = pinLockoutUntilMs,
                            onPinSubmit = { pin -> authViewModel.unlockWithPin(pin.toCharArray()) },
                            onFallbackToPassword = {
                                forcePasswordFallback = true
                                authViewModel.clearError()
                            },
                        )
                    }
                    else -> {
                        PasswordUnlockSection(
                            state = state,
                            lockoutUntilMs = passwordLockoutUntilMs,
                            onPasswordSubmit = { authViewModel.unlockWithPassword(it) },
                            submitButtonLabel = submitButtonLabel,
                        )
                        if (isPinSetup && forcePasswordFallback && !mustUsePassword) {
                            TextButton(
                                modifier = Modifier.align(Alignment.CenterHorizontally),
                                onClick = {
                                    forcePasswordFallback = false
                                    authViewModel.clearError()
                                },
                            ) { Text("Use PIN instead") }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 20.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (errorMessage != null) {
                        Text(
                            errorMessage,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                // Biometric chip: visible when biometric is configured and
                // not blocked. Tapping always re-opens the system prompt;
                // the controller cancels any existing prompt first to
                // avoid stacking.
                if (isBiometricEnabled && canUseBiometric && !mustUsePassword) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = {
                                biometricController.show(
                                    onSuccess = { authViewModel.unlockWithBiometric() },
                                    onError = { msg -> authViewModel.setBiometricError(msg) },
                                    onAuthFailed = { authViewModel.recordBiometricFailure() },
                                )
                            },
                            enabled = state !is AuthUiState.Loading,
                        ) {
                            Icon(
                                Icons.Default.Fingerprint,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Use biometric", style = MaterialTheme.typography.titleSmall)
                        }
                    }
                    if (biometricAttemptsRemaining in 1 until 3) {
                        Text(
                            text = "$biometricAttemptsRemaining biometric ${if (biometricAttemptsRemaining == 1) "attempt" else "attempts"} remaining",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterHorizontally),
                        )
                    }
                }

                TextButton(
                    onClick = onAbort,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                ) { Text(cancelLabel) }
            }
        }
    }
}

@Composable
private fun LockReasonBanner(reason: LockReason) {
    val (title, body) = when (reason) {
        LockReason.TooManyFailedBiometricAttempts ->
            "Biometric paused" to "Too many failed biometric attempts. Enter your master password to re-enable."
        LockReason.TooManyFailedPinAttempts ->
            "PIN paused" to "Too many wrong PINs. Enter your master password to re-enable PIN unlock."
        is LockReason.TooManyFailedAttempts ->
            "Vault locked" to "Too many wrong attempts during ${reason.context}. Enter your master password to continue."
    }
    BannerSurface(icon = Icons.Default.Lock, title = title, body = body, isError = true)
}

@Composable
private fun RecheckBanner() {
    BannerSurface(
        icon = Icons.Default.Info,
        title = "Master password required",
        body = "It's been a while since you last entered your master password. " +
            "Confirm it to continue using biometric and PIN.",
        isError = false,
    )
}

@Composable
private fun BannerSurface(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    body: String,
    isError: Boolean,
) {
    val container = if (isError) MaterialTheme.colorScheme.errorContainer
    else MaterialTheme.colorScheme.primaryContainer
    val onContainer = if (isError) MaterialTheme.colorScheme.onErrorContainer
    else MaterialTheme.colorScheme.onPrimaryContainer
    Surface(
        color = container,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = onContainer,
                modifier = Modifier.size(20.dp),
            )
            Column {
                Text(
                    title,
                    style = MaterialTheme.typography.labelLarge,
                    color = onContainer,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    body,
                    style = MaterialTheme.typography.bodySmall,
                    color = onContainer.copy(alpha = 0.85f),
                )
            }
        }
    }
}
