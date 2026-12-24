package com.roufsyed.onekey.core.security

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.testing.FakeBootStamp
import com.roufsyed.onekey.testing.vaultKeyCopiesOn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Behavioural locks for [KdfMigrator]'s structural surfaces that can be
 * exercised without running Argon2id.
 *
 * # Test-scope rationale
 *
 * `argon2kt` ships its native `.so` only for Android ABIs (arm64, armv7,
 * x86, x86_64). It does NOT load under a host-side Robolectric JVM on
 * macOS/Linux, so any test that actually drives `KdfMigrator.migrateTo`
 * through a successful Phase 1 derivation hits an `UnsatisfiedLinkError`.
 * The corresponding end-to-end coverage lives in `androidTest` (per the
 * design's test plan: `KdfMigrationE2ETest`). What we DO pin here is:
 *
 *  - [resumeIfPending] is a no-op when no pending state is on disk.
 *  - [resumeIfPending] unconditionally rolls back any pending state on
 *    process start (the rollback policy is "always backwards", never roll
 *    forward, because we can't get the master password during cold boot).
 *  - Recovery preserves the ACTIVE verifier + KDF version exactly. The
 *    user's vault still unlocks under the OLD config after recovery.
 *  - Recovery handles stale (24h+) pending state without crashing - only
 *    log severity changes, the data movement is identical.
 *  - The defence-in-depth check refuses migrations to a preset disabled
 *    on this device. This branch returns Error BEFORE any Argon2id work,
 *    so it's safely unit-testable on host JVM. CUSTOM is always allowed.
 *  - [KdfMigrator.presetToKdfVersionInt] is a stable lookup table - the
 *    integer codes 30..34 are persisted in `SP_KDF_VERSION` on disk, so a
 *    silent reshuffle would brick every existing install.
 *  - Every entry point runs under [AuthStoreGuard.mutex], and the migrator
 *    has no lock of its own. KdfMigratorLockTest covers two entry points
 *    that run at the same time.
 *
 * `application = Application::class` follows the other Robolectric tests
 * in the suite - bypasses HiltAndroidApp's eager EncryptedSharedPreferences
 * provisioning, which Robolectric's shadow KeyStore cannot resolve.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KdfMigratorTest {

    private lateinit var authPrefs: SharedPreferences
    private lateinit var crypto: CryptoManager
    private lateinit var detector: FakeDeviceCapacityDetector
    private lateinit var guard: AuthStoreGuard
    private lateinit var secretKeyWrapper: SecretKeyKeystoreWrapper
    private lateinit var copies: VaultKeyCopies
    private lateinit var keyHolder: VaultKeyHolder
    private lateinit var bootStamp: BootStamp

    @Before fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        // A plain in-memory SharedPreferences stands in for the production
        // EncryptedSharedPreferences. The migrator operates strictly on the
        // SharedPreferences interface (`getInt`, `getString`, `edit().commit()`);
        // the encryption layer in production is transparent at this level.
        authPrefs = context.getSharedPreferences("auth_test_${System.nanoTime()}", Context.MODE_PRIVATE)
        authPrefs.edit().clear().commit()
        crypto = CryptoManager()
        // The migrator now takes a SecretKeyKeystoreWrapper for SK transitions
        // (Stage 3). The wrapper uses the same in-memory SharedPreferences and
        // does not eagerly touch the Keystore in its constructor, so it is
        // safe to instantiate under Robolectric. Tests that exercise the
        // KDF-only paths don't trigger any wrapper Keystore calls; the SK
        // transition tests live in a separate test file that uses a stub
        // wrapper to avoid Robolectric's AndroidKeyStore absence.
        guard = AuthStoreGuard(authPrefs)
        secretKeyWrapper = SecretKeyKeystoreWrapper(authPrefs, guard)
        copies = vaultKeyCopiesOn(authPrefs, crypto)
        keyHolder = VaultKeyHolder()
        bootStamp = FakeBootStamp(context)
        detector = FakeDeviceCapacityDetector(
            snapshot = CapacitySnapshot(
                totalRamMb = 4_096L,
                isLowRamDevice = false,
                availableCores = 4,
                socModel = "unknown",
                maxArgon2MemoryMb = 256,
                recommendedPreset = KdfPreset.HARDENED,
                enabledPresets = setOf(
                    KdfPreset.STANDARD,
                    KdfPreset.STANDARD_PLUS,
                    KdfPreset.HARDENED,
                ),
            ),
            context = context,
        )
    }

    @After fun tearDown() {
        authPrefs.edit().clear().commit()
    }

    // ── resumeIfPending: no-op when no pending state exists ────────────────

    @Test fun resumeIfPending_returns_false_when_no_pending_state() = runBlocking {
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val rolledBack = migrator.resumeIfPending()

        assertFalse(
            "resumeIfPending must return false when nothing is pending",
            rolledBack,
        )
    }

    @Test fun resumeIfPending_does_not_touch_active_verifier_when_nothing_pending() = runBlocking {
        // Pre-seed an "active" verifier blob and KDF version. Recovery on a
        // clean app start (no pending state) must leave those EXACT bytes
        // alone - any clobber would mean the vault refuses to unlock on next
        // launch.
        authPrefs.edit().apply {
            putString(SP_PASSWORD_VERIFIER, "salt_b64:ct_b64:iv_b64")
            putInt(SP_KDF_VERSION, KDF_V3_STANDARD)
        }.commit()

        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)
        migrator.resumeIfPending()

        assertEquals("salt_b64:ct_b64:iv_b64", authPrefs.getString(SP_PASSWORD_VERIFIER, null))
        assertEquals(KDF_V3_STANDARD, authPrefs.getInt(SP_KDF_VERSION, -1))
    }

    // ── resumeIfPending: unconditional rollback ────────────────────────────

    @Test fun resumeIfPending_clears_all_pending_keys_when_state_exists() = runBlocking {
        // Simulate the on-disk state that survives a crash mid-Phase-1:
        // pending fields populated, active fields still pointing at the
        // OLD preset. The recovery contract is "always roll backwards"
        // (rolling forward needs the master password, which we don't have
        // during cold boot).
        seedActiveVerifier()
        seedPendingState(
            pendingVersion = KDF_V3_HARDENED,
            pendingVerifier = "newsalt:newct:newiv",
            startedAtMs = System.currentTimeMillis(),
        )

        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)
        val rolledBack = migrator.resumeIfPending()

        assertTrue(
            "resumeIfPending must return true when it cleans up pending state",
            rolledBack,
        )
        // Every pending key removed.
        assertEquals(0, authPrefs.getInt(SP_KDF_PENDING_VERSION, 0))
        assertNull(authPrefs.getString(SP_KDF_PENDING_VERIFIER, null))
        assertNull(authPrefs.getString(SP_KDF_PENDING_DIGEST, null))
        assertEquals(0L, authPrefs.getLong(SP_KDF_PENDING_STARTED_AT, 0L))
        assertEquals(0, authPrefs.getInt(SP_KDF_PENDING_CUSTOM_M, 0))
        assertEquals(0, authPrefs.getInt(SP_KDF_PENDING_CUSTOM_T, 0))
        assertNull(authPrefs.getString(SP_KDF_PENDING_VK_PW_COPY, null))
    }

    @Test fun resumeIfPending_preserves_active_verifier_and_KDF_version() = runBlocking {
        // The fundamental safety property: recovery moves the user BACK to
        // the prior config, never to the half-staged new one. Pin that the
        // ACTIVE values are byte-identical after rollback.
        val activeVerifier = "active_salt_b64:active_ct_b64:active_iv_b64"
        val activeVersion = KDF_V3_STANDARD
        authPrefs.edit().apply {
            putString(SP_PASSWORD_VERIFIER, activeVerifier)
            putInt(SP_KDF_VERSION, activeVersion)
        }.commit()
        seedPendingState(
            pendingVersion = KDF_V3_MAXIMUM,
            pendingVerifier = "different_salt:different_ct:different_iv",
            startedAtMs = System.currentTimeMillis(),
        )

        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)
        migrator.resumeIfPending()

        assertEquals(
            "Active verifier must be the OLD one after rollback",
            activeVerifier,
            authPrefs.getString(SP_PASSWORD_VERIFIER, null),
        )
        assertEquals(
            "Active KDF version must be the OLD one after rollback",
            activeVersion,
            authPrefs.getInt(SP_KDF_VERSION, -1),
        )
    }

    @Test fun resumeIfPending_clears_pending_custom_M_and_T_when_pending_was_CUSTOM() = runBlocking {
        // A CUSTOM-target pending state carries (m, t) in the side-table.
        // Recovery must wipe those alongside the rest of the pending keys -
        // a stranded SP_KDF_PENDING_CUSTOM_M after rollback would confuse
        // the next attempted migration (or, worse, leak as a stale UI
        // subtitle if it ever got read).
        seedActiveVerifier()
        seedPendingState(
            pendingVersion = KDF_V3_CUSTOM,
            pendingVerifier = "salt:ct:iv",
            startedAtMs = System.currentTimeMillis(),
            pendingCustomM = 96,
            pendingCustomT = 5,
        )

        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)
        migrator.resumeIfPending()

        assertEquals(0, authPrefs.getInt(SP_KDF_PENDING_CUSTOM_M, 0))
        assertEquals(0, authPrefs.getInt(SP_KDF_PENDING_CUSTOM_T, 0))
    }

    @Test fun resumeIfPending_handles_stale_pending_state_without_crashing() = runBlocking {
        // Anything > 24h old is "stale": the log severity flips from info
        // to warn, but the data movement is unchanged. Pin that the stale
        // path doesn't crash (a misuse of `startedAt` or its arithmetic
        // would be a bug we catch here rather than at runtime).
        seedActiveVerifier()
        val twoDaysAgo = System.currentTimeMillis() - (48L * 60L * 60L * 1000L)
        seedPendingState(
            pendingVersion = KDF_V3_HARDENED,
            pendingVerifier = "salt:ct:iv",
            startedAtMs = twoDaysAgo,
        )

        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)
        val rolledBack = migrator.resumeIfPending()

        assertTrue("Stale pending state must still trigger rollback", rolledBack)
        assertEquals(0, authPrefs.getInt(SP_KDF_PENDING_VERSION, 0))
    }

    @Test fun resumeIfPending_handles_pending_state_with_future_started_at_timestamp() = runBlocking {
        // Defensive: a clock skew (NTP fix, user-set time travel) could
        // produce a `startedAt` in the future. The implementation uses
        // `coerceAtLeast(0L)` on the age computation; this test confirms
        // the negative-delta branch doesn't crash.
        seedActiveVerifier()
        val anHourFromNow = System.currentTimeMillis() + (60L * 60L * 1000L)
        seedPendingState(
            pendingVersion = KDF_V3_HARDENED,
            pendingVerifier = "salt:ct:iv",
            startedAtMs = anHourFromNow,
        )

        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)
        val rolledBack = migrator.resumeIfPending()

        assertTrue(rolledBack)
        assertEquals(0, authPrefs.getInt(SP_KDF_PENDING_VERSION, 0))
    }

    @Test fun resumeIfPending_is_idempotent_under_repeated_calls() = runBlocking {
        // Calling resumeIfPending twice in a row (e.g. from `init` AND
        // from a defensive top-of-migration call inside migrateTo) must
        // not double-write or corrupt anything. The second call should
        // simply observe "no pending state" and return false.
        seedActiveVerifier()
        seedPendingState(
            pendingVersion = KDF_V3_HARDENED,
            pendingVerifier = "salt:ct:iv",
            startedAtMs = System.currentTimeMillis(),
        )

        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)
        val firstRollback = migrator.resumeIfPending()
        val secondRollback = migrator.resumeIfPending()

        assertTrue(firstRollback)
        assertFalse(
            "Second resumeIfPending must be a no-op (pending state already cleared)",
            secondRollback,
        )
    }

    // ── Defence-in-depth: refuse disabled preset ──────────────────────────

    @Test fun migrateTo_refuses_preset_not_in_devices_enabled_set() = runBlocking {
        // detector advertises only {STANDARD, STANDARD_PLUS, HARDENED} -
        // MAXIMUM must be rejected BEFORE any Argon2id derivation runs.
        // The error path returns Error AND leaves everything on disk
        // untouched.
        seedActiveVerifier()
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val result = migrator.migrateTo(
            newParams = KdfPreset.MAXIMUM.toKdfParams(),
            newPreset = KdfPreset.MAXIMUM,
            masterPassword = "doesnotmatter".toCharArray(),
        )

        assertTrue(
            "Migration to disabled preset must fail at the gating check",
            result is AppResult.Error,
        )
        val error = result as AppResult.Error
        assertNotNull("Error must carry a user-facing message", error.message)
        assertTrue(
            "Error message must mention the preset name or RAM: ${error.message}",
            error.message!!.contains("Maximum") || error.message!!.contains("RAM"),
        )
        // Active config untouched.
        assertEquals(KDF_V3_STANDARD, authPrefs.getInt(SP_KDF_VERSION, -1))
        // No pending state written.
        assertEquals(0, authPrefs.getInt(SP_KDF_PENDING_VERSION, 0))
    }

    @Test fun migrateTo_allows_CUSTOM_even_when_not_in_enabled_set() = runBlocking {
        // CUSTOM is always considered allowed at the migrator layer; its
        // memory cap is enforced by the dialog UI's slider valueRange. The
        // defence-in-depth check explicitly skips the enabled-set lookup
        // for CUSTOM (see `newPreset != KdfPreset.CUSTOM &&` in the impl).
        // We can't observe a successful Phase 1 derivation without Argon2id,
        // but we CAN observe that the path does NOT bail at the gating
        // check - it proceeds past it. The next observable failure (no
        // active verifier on disk, or a real verifier mismatch) is the
        // actual evidence the gate didn't short-circuit.
        //
        // To make this test deterministic without running Argon2id, we
        // start with NO active verifier - the migrator's verify step will
        // fail with "No verifier stored", proving the gate let CUSTOM
        // through past the enabled-set check.
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val result = migrator.migrateTo(
            newParams = KdfParams(mCostKiB = 96 * 1024, tCost = 5, parallelism = 1),
            newPreset = KdfPreset.CUSTOM,
            masterPassword = "anything".toCharArray(),
        )

        assertTrue(result is AppResult.Error)
        val error = result as AppResult.Error
        // The verify step fired (we got past the gate). Its specific error
        // message references the missing verifier, NOT the disabled preset
        // copy. That's the proof CUSTOM was admitted past the gating check.
        assertNotNull(error.message)
        assertFalse(
            "CUSTOM must not be rejected for being 'disabled'; got: ${error.message}",
            error.message!!.contains("not enabled") ||
                error.message!!.contains("requires more"),
        )
    }

    @Test fun migrateTo_zeros_the_master_password_array_in_finally() = runBlocking {
        // Defensive: any return path (success or failure) must zero the
        // caller's password CharArray. We exercise the failure path via the
        // disabled-preset gate (no Argon2id needed) and confirm the array
        // is all-spaces after.
        seedActiveVerifier()
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)
        val password = "secretmasterpassword".toCharArray()

        migrator.migrateTo(
            newParams = KdfPreset.MAXIMUM.toKdfParams(),
            newPreset = KdfPreset.MAXIMUM,
            masterPassword = password,
        )

        val allSpaces = password.all { it == ' ' }
        assertTrue(
            "Password CharArray must be zeroed (filled with ' ') after migrateTo",
            allSpaces,
        )
    }

    @Test fun migrateTo_returns_error_message_with_actionable_guidance() = runBlocking {
        // The picker surfaces this message verbatim in a Toast / snackbar.
        // It must be a sentence (not an exception stack tag), and it must
        // identify the actionable problem. Pin the string shape.
        seedActiveVerifier()
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val result = migrator.migrateTo(
            newParams = KdfPreset.MAXIMUM.toKdfParams(),
            newPreset = KdfPreset.MAXIMUM,
            masterPassword = "x".toCharArray(),
        )

        val error = result as AppResult.Error
        assertTrue(
            "Error message must be a user-facing sentence, was: ${error.message}",
            (error.message ?: "").length > 10,
        )
    }

    // ── Reauth: wrong-password rejection without Argon2id ─────────────────

    @Test fun migrateTo_returns_error_when_no_verifier_is_stored() = runBlocking {
        // Phase 1a verification reads SP_PASSWORD_VERIFIER; if absent the
        // verify step throws "No verifier stored" which the migrator
        // surfaces as Error. Confirms the early-bail path doesn't write
        // any pending state.
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val result = migrator.migrateTo(
            newParams = KdfPreset.HARDENED.toKdfParams(),
            newPreset = KdfPreset.HARDENED,
            masterPassword = "anypassword".toCharArray(),
        )

        assertTrue(result is AppResult.Error)
        // No pending state should have been written.
        assertEquals(0, authPrefs.getInt(SP_KDF_PENDING_VERSION, 0))
        assertNull(authPrefs.getString(SP_KDF_PENDING_VERIFIER, null))
    }

    @Test fun migrateTo_returns_error_when_verifier_is_corrupted() = runBlocking {
        // A two-part instead of three-part verifier string forces the
        // verify branch to throw via `parts.size != 3`. Pin that this is
        // surfaced as an Error rather than crashing.
        authPrefs.edit().apply {
            putString(SP_PASSWORD_VERIFIER, "only_one_part")
            putInt(SP_KDF_VERSION, KDF_V3_STANDARD)
        }.commit()
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val result = migrator.migrateTo(
            newParams = KdfPreset.HARDENED.toKdfParams(),
            newPreset = KdfPreset.HARDENED,
            masterPassword = "anything".toCharArray(),
        )

        assertTrue(result is AppResult.Error)
        // No pending state escaped.
        assertEquals(0, authPrefs.getInt(SP_KDF_PENDING_VERSION, 0))
    }

    // ── presetToKdfVersionInt mapping ──────────────────────────────────────

    @Test fun presetToKdfVersionInt_maps_each_preset_to_its_stable_integer_code() {
        // These integer codes land in SP_KDF_VERSION on disk. Every
        // existing install on every existing device reads them back on
        // unlock. A silent shuffle (e.g. swapping 30 and 31) would brick
        // every Standard install in the next release: their stored value
        // would suddenly mean Standard-plus, the verifier wouldn't decrypt,
        // and they'd see "Incorrect master password".
        //
        // The codes documented in `kdf_version_storage`:
        //   STANDARD       -> 30
        //   STANDARD_PLUS  -> 31
        //   HARDENED       -> 32
        //   MAXIMUM        -> 33
        //   CUSTOM         -> 34
        assertEquals(30, KdfMigrator.presetToKdfVersionInt(KdfPreset.STANDARD))
        assertEquals(31, KdfMigrator.presetToKdfVersionInt(KdfPreset.STANDARD_PLUS))
        assertEquals(32, KdfMigrator.presetToKdfVersionInt(KdfPreset.HARDENED))
        assertEquals(33, KdfMigrator.presetToKdfVersionInt(KdfPreset.MAXIMUM))
        assertEquals(34, KdfMigrator.presetToKdfVersionInt(KdfPreset.CUSTOM))
    }

    @Test fun presetToKdfVersionInt_maps_to_KDF_V3_constants() {
        // Cross-check that the named constants and the literal integers
        // agree. If a refactor changes one without the other, this test
        // catches the mismatch immediately.
        assertEquals(KDF_V3_STANDARD, KdfMigrator.presetToKdfVersionInt(KdfPreset.STANDARD))
        assertEquals(KDF_V3_STANDARD_PLUS, KdfMigrator.presetToKdfVersionInt(KdfPreset.STANDARD_PLUS))
        assertEquals(KDF_V3_HARDENED, KdfMigrator.presetToKdfVersionInt(KdfPreset.HARDENED))
        assertEquals(KDF_V3_MAXIMUM, KdfMigrator.presetToKdfVersionInt(KdfPreset.MAXIMUM))
        assertEquals(KDF_V3_CUSTOM, KdfMigrator.presetToKdfVersionInt(KdfPreset.CUSTOM))
    }

    @Test fun KDF_version_codes_are_in_the_30s_range() {
        // The "30+ range" property is what differentiates v3 codes from
        // the legacy (0, 1) values. Recovery and migration paths rely on
        // a simple `>= 30` to identify v3 storage shape. If a future
        // preset code lands at, say, 9 or 100, the recovery path's
        // `else -> error("Unknown KDF version")` branch would fire on
        // existing installs.
        listOf(
            KDF_V3_STANDARD,
            KDF_V3_STANDARD_PLUS,
            KDF_V3_HARDENED,
            KDF_V3_MAXIMUM,
            KDF_V3_CUSTOM,
        ).forEach { code ->
            assertTrue(
                "KDF v3 code $code must be >= 30",
                code >= 30,
            )
            assertTrue(
                "KDF v3 code $code must be < 100",
                code < 100,
            )
        }
    }

    @Test fun KDF_version_codes_are_unique() {
        // No two presets share an integer code; otherwise the encode-and-
        // decode round trip would lose information and the "active" view
        // of the preset would be ambiguous.
        val codes = listOf(
            KDF_V3_STANDARD,
            KDF_V3_STANDARD_PLUS,
            KDF_V3_HARDENED,
            KDF_V3_MAXIMUM,
            KDF_V3_CUSTOM,
        )
        assertEquals(
            "Each v3 KDF code must be distinct",
            codes.size,
            codes.toSet().size,
        )
    }

    @Test fun KDF_legacy_codes_are_outside_v3_range() {
        // Legacy values 0 and 1 are read-only on existing installs. They
        // MUST stay outside the v3 code range so a future "I'll just bump
        // the codes" PR doesn't accidentally collide with PBKDF2 (0) or
        // legacy Argon2id (1) and re-interpret old verifiers under the
        // wrong params.
        assertEquals(0, KDF_LEGACY_PBKDF2)
        assertEquals(1, KDF_LEGACY_ARGON2ID)
        assertTrue(KDF_LEGACY_PBKDF2 < 30)
        assertTrue(KDF_LEGACY_ARGON2ID < 30)
    }

    // ── Secret Key transition: rejected paths (no Argon2id required) ──────
    //
    // Argon2id is unavailable on host JVMs (argon2kt's .so targets Android
    // ABIs only - see the test-scope rationale comment at the top of this
    // file). The transition paths that fail BEFORE any Argon2id derivation
    // are unit-testable here; the happy-path coverage lives in androidTest.

    @Test fun runSecretKeyTransition_zeros_the_master_password_array() = runBlocking {
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)
        val password = "anothermasterpassword".toCharArray()

        // No active verifier -> verifyAgainstActive returns Error -> the
        // try/finally still zeros the password before returning.
        migrator.runSecretKeyTransition(
            masterPassword = password,
            transition = SecretKeyTransition.Enable(newSk = ByteArray(16) { (it + 1).toByte() }),
        )

        assertTrue(
            "Password CharArray must be zeroed (filled with ' ') after runSecretKeyTransition",
            password.all { it == ' ' },
        )
    }

    @Test fun runSecretKeyTransition_Enable_refuses_when_SK_is_already_enabled() = runBlocking {
        // Defence in depth: the use cases SHOULD validate the precondition
        // before calling the migrator, but the migrator refuses the
        // contradictory transition without doing any crypto work either way.
        seedActiveVerifier()
        authPrefs.edit().putBoolean(SP_SECRET_KEY_ENABLED, true).commit()
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val result = migrator.runSecretKeyTransition(
            masterPassword = "x".toCharArray(),
            transition = SecretKeyTransition.Enable(newSk = ByteArray(16)),
        )

        assertTrue(result is AppResult.Error)
        val error = result as AppResult.Error
        assertNotNull(error.message)
        assertTrue(
            "Enable must surface the 'already enabled' message: ${error.message}",
            error.message!!.contains("already enabled"),
        )
        // No pending state should have leaked through the rejection path.
        assertEquals(-1, authPrefs.getInt(SP_SK_PENDING_TRANSITION_TYPE, -1))
    }

    @Test fun runSecretKeyTransition_Disable_refuses_when_SK_is_already_disabled() = runBlocking {
        seedActiveVerifier()
        // SP_SECRET_KEY_ENABLED defaults to false on a fresh test SP.
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val result = migrator.runSecretKeyTransition(
            masterPassword = "x".toCharArray(),
            transition = SecretKeyTransition.Disable,
        )

        assertTrue(result is AppResult.Error)
        val error = result as AppResult.Error
        assertNotNull(error.message)
        assertTrue(
            "Disable must surface the 'already disabled' message: ${error.message}",
            error.message!!.contains("already disabled"),
        )
        assertEquals(-1, authPrefs.getInt(SP_SK_PENDING_TRANSITION_TYPE, -1))
    }

    @Test fun runSecretKeyTransition_Rotate_refuses_when_SK_is_not_enabled() = runBlocking {
        seedActiveVerifier()
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val result = migrator.runSecretKeyTransition(
            masterPassword = "x".toCharArray(),
            transition = SecretKeyTransition.Rotate(newSk = ByteArray(16)),
        )

        assertTrue(result is AppResult.Error)
        val error = result as AppResult.Error
        assertNotNull(error.message)
        assertTrue(
            "Rotate must surface the 'must be enabled' message: ${error.message}",
            error.message!!.contains("must be enabled"),
        )
        assertEquals(-1, authPrefs.getInt(SP_SK_PENDING_TRANSITION_TYPE, -1))
    }

    @Test fun runSecretKeyTransition_Enable_rejects_wrong_SK_length() = runBlocking {
        // The migrator checks length AFTER the precondition check (which
        // requires SP_SECRET_KEY_ENABLED to be false here) but BEFORE any
        // verifyAgainstActive call. The exception flows out via the catch-
        // all in the try/finally and is surfaced as Error.
        seedActiveVerifier()
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val result = migrator.runSecretKeyTransition(
            masterPassword = "x".toCharArray(),
            transition = SecretKeyTransition.Enable(newSk = ByteArray(15)),
        )

        assertTrue(result is AppResult.Error)
        // Length-rejected path must not have written any pending state.
        assertEquals(-1, authPrefs.getInt(SP_SK_PENDING_TRANSITION_TYPE, -1))
        assertEquals(0L, authPrefs.getLong(SP_SK_PENDING_STARTED_AT, 0L))
    }

    @Test fun runSecretKeyTransition_returns_error_when_no_verifier_is_stored() = runBlocking {
        // verifyAgainstActive's "No verifier stored" branch fires when
        // SP_PASSWORD_VERIFIER is absent. The migrator surfaces Error and
        // does NOT write any pending SK state.
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val result = migrator.runSecretKeyTransition(
            masterPassword = "x".toCharArray(),
            transition = SecretKeyTransition.Enable(newSk = ByteArray(16) { 0xAA.toByte() }),
        )

        assertTrue(result is AppResult.Error)
        assertEquals(-1, authPrefs.getInt(SP_SK_PENDING_TRANSITION_TYPE, -1))
        assertNull(authPrefs.getString(SP_SK_PENDING_VERIFIER, null))
    }

    // ── resumeIfPending: SK pending state ─────────────────────────────────

    @Test fun resumeIfPending_returns_true_when_only_SK_pending_state_exists() = runBlocking {
        // Pending KDF migration absent; pending SK transition present.
        // Recovery must report a non-trivial sweep so any UI snackbar can
        // surface the rollback to the user.
        seedSkPendingState(transition = 0, startedAtMs = System.currentTimeMillis())
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val rolledBack = migrator.resumeIfPending()

        assertTrue(
            "resumeIfPending must return true when SK pending state is present",
            rolledBack,
        )
    }

    @Test fun resumeIfPending_clears_all_SK_pending_keys_when_state_exists() = runBlocking {
        seedSkPendingState(transition = 2, startedAtMs = System.currentTimeMillis())
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        migrator.resumeIfPending()

        assertEquals(-1, authPrefs.getInt(SP_SK_PENDING_TRANSITION_TYPE, -1))
        assertNull(authPrefs.getString(SP_SK_PENDING_VERIFIER, null))
        assertNull(authPrefs.getString(SP_SK_PENDING_DIGEST, null))
        assertEquals(0L, authPrefs.getLong(SP_SK_PENDING_STARTED_AT, 0L))
        assertNull(authPrefs.getString(SP_SK_PENDING_VK_PW_COPY, null))
        // Pending-wrapped key (owned by the wrapper) must also be wiped.
        assertNull(authPrefs.getString(SP_SK_PENDING_WRAPPED, null))
    }

    @Test fun resumeIfPending_preserves_active_SK_blob_and_enabled_flag_when_only_pending_is_rolled_back() = runBlocking {
        // The fundamental safety property for SK recovery: rollback never
        // touches active state. We seed a pretend-active SK blob + enabled
        // flag and confirm recovery leaves them byte-identical.
        authPrefs.edit().apply {
            putString(SP_SECRET_KEY_WRAPPED, "active-wrapped-blob")
            putBoolean(SP_SECRET_KEY_ENABLED, true)
            putString(SP_PASSWORD_VERIFIER, "active-verifier")
        }.commit()
        seedSkPendingState(transition = 2, startedAtMs = System.currentTimeMillis())
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        migrator.resumeIfPending()

        assertEquals(
            "Active SK blob must survive SK rollback",
            "active-wrapped-blob",
            authPrefs.getString(SP_SECRET_KEY_WRAPPED, null),
        )
        assertTrue(
            "Active SK enabled flag must survive SK rollback",
            authPrefs.getBoolean(SP_SECRET_KEY_ENABLED, false),
        )
        assertEquals(
            "Active verifier must survive SK rollback",
            "active-verifier",
            authPrefs.getString(SP_PASSWORD_VERIFIER, null),
        )
    }

    @Test fun resumeIfPending_handles_stale_SK_pending_state_without_crashing() = runBlocking {
        val twoDaysAgo = System.currentTimeMillis() - (48L * 60L * 60L * 1000L)
        seedSkPendingState(transition = 1, startedAtMs = twoDaysAgo)
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val rolledBack = migrator.resumeIfPending()

        assertTrue("Stale SK pending state must still trigger rollback", rolledBack)
        assertEquals(-1, authPrefs.getInt(SP_SK_PENDING_TRANSITION_TYPE, -1))
    }

    @Test fun resumeIfPending_handles_both_KDF_and_SK_pending_state_in_same_sweep() = runBlocking {
        // The two transitions share a mutex but the pending key sets are
        // disjoint - recovery sweeps BOTH when called. Ensures one transition
        // can't dodge cleanup by being attempted in parallel with the other.
        seedActiveVerifier()
        seedPendingState(
            pendingVersion = KDF_V3_HARDENED,
            pendingVerifier = "salt:ct:iv",
            startedAtMs = System.currentTimeMillis(),
        )
        seedSkPendingState(transition = 0, startedAtMs = System.currentTimeMillis())

        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)
        val rolledBack = migrator.resumeIfPending()

        assertTrue(rolledBack)
        // KDF pending wiped.
        assertEquals(0, authPrefs.getInt(SP_KDF_PENDING_VERSION, 0))
        // SK pending wiped.
        assertEquals(-1, authPrefs.getInt(SP_SK_PENDING_TRANSITION_TYPE, -1))
    }

    @Test fun resumeIfPending_is_idempotent_under_repeated_SK_pending_calls() = runBlocking {
        seedSkPendingState(transition = 0, startedAtMs = System.currentTimeMillis())
        val migrator = KdfMigrator(authPrefs, crypto, detector, secretKeyWrapper, guard, copies, keyHolder, bootStamp)

        val first = migrator.resumeIfPending()
        val second = migrator.resumeIfPending()

        assertTrue(first)
        assertFalse(
            "Second resumeIfPending must be a no-op (pending state already cleared)",
            second,
        )
    }

    // ── The guard's Mutex is the migrator's only lock ──────────────────────

    @Test fun sharedLock_isUsed() = runBlocking {
        // The migrator takes AuthStoreGuard.mutex, the one lock for auth state,
        // and has no Mutex of its own. A lock of its own would keep its entry
        // points apart from each other only: every other holder of the guard's
        // Mutex could still run in the middle of a migration.
        val ownLocks = KdfMigrator::class.java.declaredFields
            .filter { Mutex::class.java.isAssignableFrom(it.type) }
            .map { it.name }
        assertEquals("KdfMigrator must have no Mutex of its own", emptyList<String>(), ownLocks)

        // Each entry point starts by rolling back what an interrupted change
        // left staged, and that step always ends with a sweep of the Secret Key
        // aliases. So a sweep shows that an entry point has started, and
        // whether the guard's Mutex is held while it works.
        val mutexHeldAtEachSweep = CopyOnWriteArrayList<Boolean>()
        val wrapper = object : SecretKeyKeystoreWrapper(authPrefs, guard) {
            override fun sweepOrphanAliases(keepVersions: Set<Int>) {
                mutexHeldAtEachSweep += guard.mutex.isLocked
            }
        }
        val migrator = KdfMigrator(authPrefs, crypto, detector, wrapper, guard, copies, keyHolder, bootStamp)
        // No vault is set up, so each change stops at its password check, after
        // the rollback step and before any Argon2id work.
        val entryPoints = listOf<Pair<String, suspend () -> Unit>>(
            "migrateTo" to {
                migrator.migrateTo(KdfPreset.HARDENED.toKdfParams(), KdfPreset.HARDENED, "x".toCharArray())
            },
            "runSecretKeyTransition" to {
                migrator.runSecretKeyTransition("x".toCharArray(), SecretKeyTransition.Enable(ByteArray(16)))
            },
            "resumeIfPending" to { migrator.resumeIfPending() },
        )
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            for ((name, call) in entryPoints) {
                mutexHeldAtEachSweep.clear()
                // This test holds the guard's Mutex, as another entry point would.
                // Started undispatched, the call runs on this thread until it
                // first suspends. An entry point that takes the guard's Mutex
                // suspends there, before any of its work. Nothing else in an
                // entry point suspends, so one that took any other lock would
                // have run to its end by the time async returns.
                guard.mutex.lock()
                val running = try {
                    scope.async(start = CoroutineStart.UNDISPATCHED) { call() }.also {
                        assertFalse("$name must wait for the guard's Mutex", it.isCompleted)
                        assertEquals(
                            "$name must not start before it has the guard's Mutex",
                            emptyList<Boolean>(),
                            mutexHeldAtEachSweep,
                        )
                    }
                } finally {
                    guard.mutex.unlock()
                }
                withTimeout(DEADLOCK_GUARD_MS) { running.await() }
                assertEquals(
                    "$name must hold the guard's Mutex while it works",
                    listOf(true),
                    mutexHeldAtEachSweep,
                )
                assertFalse("$name must give the guard's Mutex back", guard.mutex.isLocked)
            }
        } finally {
            scope.cancel()
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private fun seedActiveVerifier() {
        // A "valid-looking" verifier string that just needs to round-trip
        // through the migrator's split(":") and base64 decode in the case
        // we want the verify path to reach Argon2id rather than throwing
        // at the parsing step. For tests that only check rollback of
        // pending state, the exact bytes don't matter - what matters is
        // that the active verifier value is observable for the post-call
        // assertion.
        authPrefs.edit().apply {
            putString(SP_PASSWORD_VERIFIER, "active_salt_b64:active_ct_b64:active_iv_b64")
            putInt(SP_KDF_VERSION, KDF_V3_STANDARD)
        }.commit()
    }

    private fun seedPendingState(
        pendingVersion: Int,
        pendingVerifier: String,
        startedAtMs: Long,
        pendingCustomM: Int? = null,
        pendingCustomT: Int? = null,
    ) {
        authPrefs.edit().apply {
            putInt(SP_KDF_PENDING_VERSION, pendingVersion)
            putString(SP_KDF_PENDING_VERIFIER, pendingVerifier)
            putString(SP_KDF_PENDING_DIGEST, "fake_digest_b64")
            putLong(SP_KDF_PENDING_STARTED_AT, startedAtMs)
            putString(SP_KDF_PENDING_VK_PW_COPY, "staged_password_copy_b64")
            if (pendingCustomM != null) putInt(SP_KDF_PENDING_CUSTOM_M, pendingCustomM)
            if (pendingCustomT != null) putInt(SP_KDF_PENDING_CUSTOM_T, pendingCustomT)
        }.commit()
    }

    /**
     * Plants a complete Secret Key pending-state set on `authPrefs`. The
     * [transition] integer matches the migrator's internal codes: 0=Enable,
     * 1=Disable, 2=Rotate. The pending wrapped blob lives under the
     * wrapper-owned SP key, so we write that directly too.
     */
    private fun seedSkPendingState(transition: Int, startedAtMs: Long) {
        authPrefs.edit().apply {
            putInt(SP_SK_PENDING_TRANSITION_TYPE, transition)
            putString(SP_SK_PENDING_VERIFIER, "pending-sk-verifier")
            putString(SP_SK_PENDING_DIGEST, "pending-sk-digest")
            putLong(SP_SK_PENDING_STARTED_AT, startedAtMs)
            putBoolean(SP_SK_PENDING_ENABLED, transition != 1)
            putString(SP_SK_PENDING_VK_PW_COPY, "pending-sk-password-copy")
            putString(SP_SK_PENDING_WRAPPED, "pending-wrapped-blob")
        }.commit()
    }

    // SharedPreferences keys mirrored from KdfMigrator's private constants.
    // The whole point of the migrator's design is that these strings are
    // append-only and changes to either side trigger a regression here.
    private companion object {
        /** Only so that a deadlock fails the test and cannot hang the suite. */
        private const val DEADLOCK_GUARD_MS = 30_000L

        private const val SP_PASSWORD_VERIFIER = "password_verifier"
        private const val SP_KDF_VERSION       = "kdf_version"
        private const val SP_KDF_PENDING_VERSION    = "kdf_pending_version"
        private const val SP_KDF_PENDING_CUSTOM_M   = "kdf_pending_custom_m"
        private const val SP_KDF_PENDING_CUSTOM_T   = "kdf_pending_custom_t"
        private const val SP_KDF_PENDING_VERIFIER   = "kdf_pending_verifier"
        private const val SP_KDF_PENDING_STARTED_AT = "kdf_pending_started_at"
        private const val SP_KDF_PENDING_DIGEST     = "kdf_pending_digest"
        private const val SP_KDF_PENDING_VK_PW_COPY = "kdf_pending_vk_pw_copy"

        // SK transition staging keys mirror KdfMigrator's private constants
        // plus the wrapper-owned SP_SK_PENDING_WRAPPED literal. These strings
        // ship in the on-disk auth file, so any rename forces a migration
        // plan; the tests pin them here.
        private const val SP_SK_PENDING_VERIFIER        = "sk_pending_verifier"
        private const val SP_SK_PENDING_DIGEST          = "sk_pending_digest"
        private const val SP_SK_PENDING_STARTED_AT      = "sk_pending_started_at"
        private const val SP_SK_PENDING_TRANSITION_TYPE = "sk_pending_transition_type"
        private const val SP_SK_PENDING_ENABLED         = "sk_pending_enabled"
        private const val SP_SK_PENDING_VK_PW_COPY      = "sk_pending_vk_pw_copy"
        private const val SP_SK_PENDING_WRAPPED         = "sk_pending_wrapped"
        // Active SK state keys (subset of wrapper-owned constants).
        private const val SP_SECRET_KEY_ENABLED         = "secret_key_enabled"
        private const val SP_SECRET_KEY_WRAPPED         = "secret_key_wrapped"
    }
}

/**
 * Test-only [DeviceCapacityDetector] that returns a caller-supplied
 * [CapacitySnapshot] regardless of the underlying Android API state. The
 * production class is `open` specifically so this kind of stub can subclass
 * it without owning a Context-backed `ActivityManager`.
 *
 * Lives co-located with [KdfMigratorTest] (not exported to a separate file)
 * because the migrator is currently its only consumer. Promote to a shared
 * test fixture when a second test needs the same fake.
 */
private class FakeDeviceCapacityDetector(
    private val snapshot: CapacitySnapshot,
    context: Context,
) : DeviceCapacityDetector(context) {
    override fun snapshot(): CapacitySnapshot = snapshot
}
