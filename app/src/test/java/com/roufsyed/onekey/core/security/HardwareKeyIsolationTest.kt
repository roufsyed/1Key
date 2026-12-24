package com.roufsyed.onekey.core.security

import android.app.Application
import android.security.keystore.KeyProperties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyStoreException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKey

/**
 * Behavioural locks for [HardwareKeyIsolationProbe].
 *
 * ## Robolectric AndroidKeyStore limitation
 *
 * Robolectric 4.13 does NOT ship a shadow for the `AndroidKeyStore` JCA provider.
 * Calling `KeyStore.getInstance("AndroidKeyStore")` from any test running under
 * `RobolectricTestRunner` throws `NoSuchAlgorithmException: AndroidKeyStore
 * KeyStore not available`. That means the probe cannot reach a real
 * [android.security.keystore.KeyInfo] under unit tests - the full
 * "classify a real Keystore key" flow is only exercisable on an instrumented
 * device (covered by the separate `HardwareKeyIsolationOnDeviceTest` in the
 * androidTest source set).
 *
 * What IS testable in Robolectric:
 *  - The pre-setup placeholder branch (`probeOnce` returns
 *    `HardwareKeyIsolationStatus(tier = TEE, detail = "Before vault setup; ...")`)
 *    when both V1 and V2 keystore lookups return null.
 *  - The idempotence of [HardwareKeyIsolationProbe.start]: only its first
 *    call probes.
 *  - The `StateFlow<HardwareKeyIsolationStatus?>` lifecycle - null before
 *    `start`, non-null after the background probe completes - and how
 *    [HardwareKeyIsolationProbe.refresh] and `start` combine: a refresh made
 *    before `start` is kept for it, and a probe launched earlier never
 *    overwrites the result of one launched later.
 *  - The classification for each API level and for the password-only state,
 *    through the internal constructor, which takes the API level, what the
 *    KeyInfo of each key says ([KeyIsolationFacts]) and the StrongBox hint.
 *
 * To exercise these branches without poking the real AndroidKeyStore, we
 * subclass [CryptoManager] (which became `open` for exactly this test seam)
 * and override only [CryptoManager.loadKeystoreKey] so it returns whatever
 * the test stages, never invoking `KeyStore.getInstance`. Only reading a real
 * `KeyInfo` from the AndroidKeyStore provider (what Hilt's constructor passes)
 * needs a real AndroidKeyStore-backed `SecretKey`, which Robolectric does not
 * provide; that reading is pinned by manual verification on real hardware.
 *
 * `@Config(sdk = [33], application = Application::class)` mirrors the existing
 * Robolectric tests in this module: sdk=33 puts us on a modern API level for
 * any framework calls the probe makes, and `application = Application::class`
 * bypasses `HiltAndroidApp`'s eager EncryptedSharedPreferences provisioning
 * (which Robolectric's missing keystore cannot satisfy).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class HardwareKeyIsolationTest {

    // The probe's `start()` always launches on `Dispatchers.IO` regardless of
    // the scope's own dispatcher (`appScope.launch(Dispatchers.IO)` overrides
    // the parent dispatcher). That means `runTest` + a test dispatcher cannot
    // drive the probe coroutine to completion - the IO thread is real. We
    // therefore drive the StateFlow assertions with `runBlocking` + `first {
    // it != null }` under a generous timeout. The placeholder-branch probe
    // completes in microseconds (no JCE traffic), and the other probes awaited
    // here take milliseconds (stated facts, a simulated lookup failure, or a
    // KeyInfo lookup that fails at once on Robolectric), so a 2-second timeout
    // is ample.
    private lateinit var appScope: CoroutineScope
    private lateinit var fakeCrypto: FakeCryptoManager
    private lateinit var probe: HardwareKeyIsolationProbe

    @Before fun setup() {
        appScope = CoroutineScope(SupervisorJob())
        fakeCrypto = FakeCryptoManager()
        probe = HardwareKeyIsolationProbe(fakeCrypto, appScope)
    }

    @After fun tearDown() {
        fakeCrypto.releaseHeldLookups()
        appScope.cancel()
    }

    // ── Pre-setup placeholder (no key yet) ────────────────────────────────────

    @Test fun probeOnce_with_no_key_returns_before_vault_setup_placeholder() {
        // Brand-new install: setupMasterPassword has not run, so neither
        // KEYSTORE_ALIAS_V1 nor KEYSTORE_ALIAS_V2 exists. The probe must emit
        // a best-effort placeholder rather than throw or hit AndroidKeyStore.
        fakeCrypto.v1Key = null
        fakeCrypto.v2Key = null

        val status = probe.probeOnce(passwordOnly = false)

        // Per the design, the placeholder reports TEE (the safer-to-claim
        // baseline) on API 28+; the detail string records "Before vault setup"
        // so consumers know the result is provisional.
        assertEquals(HardwareKeyIsolationTier.TEE, status.tier)
        assertTrue(
            "detail must signal pre-setup state, got: ${status.detail}",
            status.detail.contains("Before vault setup"),
        )
        assertTrue(
            "detail must record the API level, got: ${status.detail}",
            status.detail.contains("API 33"),
        )
        assertFalse("not password-only", status.passwordOnly)
    }

    @Test fun probeOnce_looks_up_V2_first_then_falls_back_to_V1() {
        // The probe documents that it loads KEYSTORE_ALIAS_V2 first and falls
        // back to KEYSTORE_ALIAS_V1. We assert the read order by tracking the
        // alias arguments seen by the fake.
        fakeCrypto.v1Key = null
        fakeCrypto.v2Key = null

        probe.probeOnce(passwordOnly = false)

        // Both aliases were consulted, in the V2-then-V1 order.
        assertEquals(
            listOf(KEYSTORE_ALIAS_V2, KEYSTORE_ALIAS_V1),
            fakeCrypto.loadKeystoreKeyCalls,
        )
    }

    @Test fun probeOnce_stops_at_V2_when_V2_key_exists() {
        // When V2 exists, V1 must NOT be consulted (the `?: ` short-circuits).
        fakeCrypto.v2Key = SoftwareSecretKey
        fakeCrypto.v1Key = SoftwareSecretKey

        try {
            probe.probeOnce(passwordOnly = false)
        } catch (_: Throwable) {
            // probeOnce will try to extract KeyInfo from the fake key and fail
            // since SecretKeyFactory.getInstance("AndroidKeyStore") throws on
            // Robolectric. That's fine for this assertion - we only care that
            // V2 was read before any error.
        }

        // V2 was consulted; V1 was NOT (the short-circuit held).
        assertEquals(listOf(KEYSTORE_ALIAS_V2), fakeCrypto.loadKeystoreKeyCalls)
    }

    // ── `start` -> `status` flow (pre-setup branch) ──────────────────────────

    @Test fun start_emits_placeholder_through_StateFlow_when_no_key_exists() {
        // Before start, status must be null (probe pending).
        assertNull(probe.status.value)

        probe.start()

        val status = awaitProbeResult()
        assertEquals(HardwareKeyIsolationTier.TEE, status.tier)
        assertTrue(status.detail.contains("Before vault setup"))
    }

    // ── Idempotence ──────────────────────────────────────────────────────────

    @Test fun start_is_idempotent_across_repeated_calls() {
        probe.start()
        val firstSnapshot = awaitProbeResult()

        // Record the call count after the first probe finished so we can
        // prove the second start() did NOT re-invoke loadKeystoreKey.
        val callsAfterFirstStart = fakeCrypto.loadKeystoreKeyCalls.size

        // Second call must be a no-op: only the first start() probes, so no
        // background launch happens.
        probe.start()
        val secondSnapshot = probe.status.value
        assertNotNull("status must still be populated", secondSnapshot)

        // Same instance, not a fresh probeOnce-allocated copy.
        assertSame(
            "repeated start() must keep the cached value instance",
            firstSnapshot,
            secondSnapshot,
        )
        // And the fake saw no additional loadKeystoreKey traffic.
        assertEquals(
            "repeated start() must not re-probe the crypto manager",
            callsAfterFirstStart,
            fakeCrypto.loadKeystoreKeyCalls.size,
        )
    }

    @Test fun probeOnce_called_twice_returns_equal_placeholder_results() {
        // Direct probeOnce is not cached (caching lives in start/status), but
        // the classification logic is deterministic for the same fake state.
        // Two calls back-to-back must produce status objects that compare equal.
        val first = probe.probeOnce(passwordOnly = false)
        val second = probe.probeOnce(passwordOnly = false)

        assertEquals(first.tier, second.tier)
        assertEquals(first.detail, second.detail)
    }

    // ── Classification of the quick copy's key: as before ────────────────────

    @Test fun quick_copy_key_on_API_31_and_later_takes_its_tier_from_the_security_level() {
        fakeCrypto.v2Key = QuickKey
        val cases = listOf(
            facts(true, KeyProperties.SECURITY_LEVEL_STRONGBOX) to
                status(HardwareKeyIsolationTier.STRONGBOX, "API 33; SecurityLevel=STRONGBOX"),
            facts(true, KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT) to
                status(HardwareKeyIsolationTier.TEE, "API 33; SecurityLevel=TRUSTED_ENVIRONMENT"),
            facts(false, KeyProperties.SECURITY_LEVEL_SOFTWARE) to
                status(HardwareKeyIsolationTier.SOFTWARE, "API 33; SecurityLevel=SOFTWARE"),
            facts(true, KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE) to
                status(HardwareKeyIsolationTier.TEE, "API 33; SecurityLevel=UNKNOWN_SECURE"),
            facts(true, KeyProperties.SECURITY_LEVEL_UNKNOWN) to
                status(HardwareKeyIsolationTier.TEE, "API 33; SecurityLevel=UNKNOWN (in secure hw)"),
            facts(false, KeyProperties.SECURITY_LEVEL_UNKNOWN) to
                status(HardwareKeyIsolationTier.SOFTWARE, "API 33; SecurityLevel=UNKNOWN (not in secure hw)"),
            facts(true, 99) to status(HardwareKeyIsolationTier.TEE, "API 33; SecurityLevel=UNRECOGNIZED(99)"),
            facts(false, 99) to status(HardwareKeyIsolationTier.SOFTWARE, "API 33; SecurityLevel=UNRECOGNIZED(99)"),
        )
        for ((facts, expected) in cases) {
            // The StrongBox hint plays no part on API 31+.
            val probe = probeOn(sdkInt = 33, strongBoxHint = true, QuickKey to facts)
            assertEquals("$facts", expected, probe.probeOnce(passwordOnly = false))
        }
    }

    @Test fun quick_copy_key_on_API_28_to_30_keeps_the_StrongBox_hint() {
        fakeCrypto.v2Key = QuickKey
        assertEquals(
            status(
                HardwareKeyIsolationTier.STRONGBOX,
                "API 29; isInsideSecureHardware=true; lastKeyCreatedWithStrongBox=true",
            ),
            probeOn(sdkInt = 29, strongBoxHint = true, QuickKey to facts(true)).probeOnce(passwordOnly = false),
        )
        assertEquals(
            status(
                HardwareKeyIsolationTier.TEE,
                "API 30; isInsideSecureHardware=true; lastKeyCreatedWithStrongBox=false",
            ),
            probeOn(sdkInt = 30, strongBoxHint = false, QuickKey to facts(true)).probeOnce(passwordOnly = false),
        )
        assertEquals(
            status(HardwareKeyIsolationTier.SOFTWARE, "API 28; isInsideSecureHardware=false"),
            probeOn(sdkInt = 28, strongBoxHint = true, QuickKey to facts(false)).probeOnce(passwordOnly = false),
        )
    }

    @Test fun quick_copy_key_below_API_28_takes_its_tier_from_isInsideSecureHardware() {
        fakeCrypto.v1Key = QuickKey
        assertEquals(
            status(
                HardwareKeyIsolationTier.TEE,
                "API 27 (< 28); isInsideSecureHardware=true; StrongBox unsupported on this Android version",
            ),
            probeOn(sdkInt = 27, strongBoxHint = true, QuickKey to facts(true)).probeOnce(passwordOnly = false),
        )
        assertEquals(
            status(
                HardwareKeyIsolationTier.SOFTWARE,
                "API 26 (< 28); isInsideSecureHardware=false; StrongBox unsupported on this Android version",
            ),
            probeOn(sdkInt = 26, strongBoxHint = false, QuickKey to facts(false)).probeOnce(passwordOnly = false),
        )
    }

    // ── Password-only: the auth store key ────────────────────────────────────

    @Test fun passwordOnly_whenNoQuickAlias() {
        // Neither V1 nor V2 exists; AuthRepositoryImpl reports the vault as
        // master-password-only. The status says so, with the tier of the auth
        // store key, which is the key looked up and the only one.
        fakeCrypto.authStoreKey = AuthStoreKey
        val probe = probeOn(sdkInt = 33, strongBoxHint = true, AuthStoreKey to facts(true, KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT))

        probe.refresh(passwordOnly = true)
        probe.start()

        assertEquals(
            HardwareKeyIsolationStatus(
                tier = HardwareKeyIsolationTier.TEE,
                detail = "Auth store key; API 33; SecurityLevel=TRUSTED_ENVIRONMENT",
                passwordOnly = true,
            ),
            awaitProbeResult(probe),
        )
        assertEquals(listOf(AUTH_STORE_KEY_ALIAS), fakeCrypto.loadKeystoreKeyCalls)
    }

    @Test fun passwordOnly_auth_store_key_on_API_28_to_30_takes_its_tier_from_isInsideSecureHardware_alone() {
        // The StrongBox hint says the last V1 or V2 key went to StrongBox; the
        // MasterKeys key never asks for StrongBox, so the hint must not apply.
        fakeCrypto.authStoreKey = AuthStoreKey
        fakeCrypto.v2Key = QuickKey
        val inSecureHardware = probeOn(sdkInt = 29, strongBoxHint = true, AuthStoreKey to facts(true), QuickKey to facts(true))

        assertEquals(
            HardwareKeyIsolationStatus(
                tier = HardwareKeyIsolationTier.TEE,
                detail = "Auth store key; API 29; isInsideSecureHardware=true",
                passwordOnly = true,
            ),
            inSecureHardware.probeOnce(passwordOnly = true),
        )
        // The same hint still names the quick copy's key STRONGBOX, as before.
        assertEquals(
            HardwareKeyIsolationTier.STRONGBOX,
            inSecureHardware.probeOnce(passwordOnly = false).tier,
        )
        assertEquals(
            HardwareKeyIsolationStatus(
                tier = HardwareKeyIsolationTier.SOFTWARE,
                detail = "Auth store key; API 30; isInsideSecureHardware=false",
                passwordOnly = true,
            ),
            probeOn(sdkInt = 30, strongBoxHint = true, AuthStoreKey to facts(false)).probeOnce(passwordOnly = true),
        )
    }

    @Test fun passwordOnly_with_the_auth_store_key_not_found_claims_no_secure_hardware() {
        fakeCrypto.authStoreKey = null
        fakeCrypto.v2Key = QuickKey

        assertEquals(
            HardwareKeyIsolationStatus(
                tier = HardwareKeyIsolationTier.SOFTWARE,
                detail = "Auth store key not found; API 33",
                passwordOnly = true,
            ),
            probe.probeOnce(passwordOnly = true),
        )
        assertEquals(listOf(AUTH_STORE_KEY_ALIAS), fakeCrypto.loadKeystoreKeyCalls)
    }

    @Test fun a_lookup_that_throws_reports_SOFTWARE_and_the_probe_still_publishes() {
        fakeCrypto.lookupFailure = KeyStoreException("simulated keystore failure")

        for (passwordOnly in listOf(false, true)) {
            assertEquals(
                HardwareKeyIsolationStatus(
                    tier = HardwareKeyIsolationTier.SOFTWARE,
                    detail = "Keystore lookup failed: KeyStoreException",
                    passwordOnly = passwordOnly,
                ),
                probe.probeOnce(passwordOnly),
            )
        }
        probe.start()
        assertEquals(HardwareKeyIsolationTier.SOFTWARE, awaitProbeResult().tier)
    }

    // ── refresh and start together ───────────────────────────────────────────

    @Test fun a_refresh_before_start_is_kept_for_start() {
        fakeCrypto.authStoreKey = SoftwareSecretKey
        fakeCrypto.v2Key = SoftwareSecretKey

        probe.refresh(passwordOnly = true)
        // Nothing is probed before start().
        assertEquals(emptyList<String>(), fakeCrypto.loadKeystoreKeyCalls)
        assertNull(probe.status.value)

        probe.start()

        val status = awaitProbeResult()
        assertTrue("the refresh's state must reach the result, got $status", status.passwordOnly)
        joinProbes()
        assertEquals(
            "start() must probe the auth store key alone",
            listOf(AUTH_STORE_KEY_ALIAS),
            fakeCrypto.loadKeystoreKeyCalls,
        )
    }

    @Test fun a_start_probe_that_finishes_after_a_refresh_does_not_overwrite_its_result() {
        fakeCrypto.authStoreKey = SoftwareSecretKey
        fakeCrypto.v2Key = SoftwareSecretKey
        // The probe of start() is held in its V2 lookup.
        val v2Lookup = fakeCrypto.holdLookupsOf(KEYSTORE_ALIAS_V2)
        probe.start()
        assertTrue("the probe of start() must reach its lookup", v2Lookup.reached.await(2, TimeUnit.SECONDS))

        probe.refresh(passwordOnly = true)
        val refreshed = awaitProbeResult()
        assertTrue("the refresh's result must be published, got $refreshed", refreshed.passwordOnly)

        // Now the older probe finishes, with a result for the other state.
        v2Lookup.release()
        joinProbes()

        assertSame("the older probe must not overwrite the refresh's result", refreshed, probe.status.value)
    }

    @Test fun a_refresh_that_changes_the_state_drops_the_old_result_until_its_own_arrives() {
        fakeCrypto.authStoreKey = SoftwareSecretKey
        probe.start()
        val before = awaitProbeResult()
        assertFalse(before.passwordOnly)

        val authStoreLookup = fakeCrypto.holdLookupsOf(AUTH_STORE_KEY_ALIAS)
        probe.refresh(passwordOnly = true)
        assertNull("the result for the other state must go at once", probe.status.value)

        authStoreLookup.release()
        assertTrue(awaitProbeResult().passwordOnly)
    }

    @Test fun a_refresh_after_start_probes_again_and_replaces_the_placeholder() {
        // As after a sign-up: start() found no key yet; the sign-up made the
        // V2 key and reported the vault as not password-only.
        val probe = probeOn(sdkInt = 33, strongBoxHint = false, QuickKey to facts(true, KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT))
        probe.start()
        val placeholder = awaitProbeResult(probe)
        assertTrue(placeholder.detail.contains("Before vault setup"))

        fakeCrypto.v2Key = QuickKey
        val v2Lookup = fakeCrypto.holdLookupsOf(KEYSTORE_ALIAS_V2)
        probe.refresh(passwordOnly = false)
        assertTrue("the refresh must probe again", v2Lookup.reached.await(2, TimeUnit.SECONDS))
        // The state did not change, so the result stays until the new one
        // replaces it: no "Checking..." in Settings meanwhile.
        assertSame("the result must stay while the refresh probes", placeholder, probe.status.value)

        v2Lookup.release()
        joinProbes()

        // The tier of the V2 key, no longer the placeholder.
        assertEquals(
            status(HardwareKeyIsolationTier.TEE, "API 33; SecurityLevel=TRUSTED_ENVIRONMENT"),
            probe.status.value,
        )
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Block the test thread until [HardwareKeyIsolationProbe.status] emits a
     * non-null value, then return it. The probe launches on `Dispatchers.IO`
     * (a real thread pool) so we cannot drive it with virtual time; a real
     * blocking await is the simplest correct synchronisation.
     *
     * 2-second timeout is far longer than any probe here needs (milliseconds
     * at most; the placeholder probe does no JCE work) but short enough that a
     * regression that wedges the StateFlow surfaces fast rather than hanging CI.
     */
    private fun awaitProbeResult(probe: HardwareKeyIsolationProbe = this.probe): HardwareKeyIsolationStatus =
        runBlocking {
            withTimeout(2_000) { probe.status.filterNotNull().first() }
        }

    /** Waits until every probe launched on [appScope] has finished. */
    private fun joinProbes() = runBlocking {
        withTimeout(2_000) { appScope.coroutineContext.job.children.toList().forEach { it.join() } }
    }

    /**
     * A probe on [fakeCrypto] for a phone on API [sdkInt], whose StrongBox hint
     * is [strongBoxHint] and whose KeyInfo reports [facts] for each key.
     */
    private fun probeOn(
        sdkInt: Int,
        strongBoxHint: Boolean,
        vararg facts: Pair<SecretKey, KeyIsolationFacts>,
    ): HardwareKeyIsolationProbe {
        val factsByKey = mapOf(*facts)
        return HardwareKeyIsolationProbe(
            crypto = fakeCrypto,
            appScope = appScope,
            sdkInt = sdkInt,
            keyFacts = { key -> factsByKey.getValue(key) },
            strongBoxHint = { strongBoxHint },
        )
    }

    private fun facts(insideSecureHardware: Boolean, securityLevel: Int? = null) =
        KeyIsolationFacts(insideSecureHardware, securityLevel)

    private fun status(tier: HardwareKeyIsolationTier, detail: String) = HardwareKeyIsolationStatus(tier, detail)

    // ── Test fake ─────────────────────────────────────────────────────────────

    /**
     * Minimal stand-in for [CryptoManager] that records every
     * [loadKeystoreKey] call and serves keys from in-memory state. Does not
     * touch the JCA provider, so it works under Robolectric where the
     * AndroidKeyStore provider is missing.
     *
     * Only [loadKeystoreKey] is overridden; the rest of CryptoManager (HKDF,
     * AES-GCM, Argon2id helpers) is unused by [HardwareKeyIsolationProbe] and
     * inherits unchanged. The [CryptoManager.lastKeyCreatedWithStrongBox]
     * flag stays at its default value of `false`.
     *
     * A lookup can throw [lookupFailure], and the lookups of one alias can be
     * held until the test releases them ([holdLookupsOf]).
     */
    private class FakeCryptoManager : CryptoManager() {
        @Volatile var v1Key: SecretKey? = null
        @Volatile var v2Key: SecretKey? = null
        @Volatile var authStoreKey: SecretKey? = null
        @Volatile var lookupFailure: Exception? = null
        val loadKeystoreKeyCalls: MutableList<String> = CopyOnWriteArrayList()
        private val held = CopyOnWriteArrayList<HeldLookups>()

        override fun loadKeystoreKey(alias: String): SecretKey? {
            loadKeystoreKeyCalls += alias
            held.filter { it.alias == alias }.forEach { it.hold() }
            lookupFailure?.let { throw it }
            return when (alias) {
                KEYSTORE_ALIAS_V1 -> v1Key
                KEYSTORE_ALIAS_V2 -> v2Key
                AUTH_STORE_KEY_ALIAS -> authStoreKey
                else -> null
            }
        }

        /** Holds every later lookup of [alias] until [HeldLookups.release]. */
        fun holdLookupsOf(alias: String): HeldLookups = HeldLookups(alias).also { held += it }

        fun releaseHeldLookups() = held.forEach { it.release() }
    }

    /** Lookups of [alias] held until [release]; [reached] counts down when the first arrives. */
    private class HeldLookups(val alias: String) {
        val reached = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun hold() {
            reached.countDown()
            released.await(5, TimeUnit.SECONDS)
        }

        fun release() = released.countDown()
    }

    /**
     * Sentinel non-AndroidKeyStore [SecretKey] used to signal "a key exists"
     * for the V2-short-circuit test. The probe will try to extract a KeyInfo
     * from this key and fail on Robolectric (SecretKeyFactory.getInstance
     * also throws "AndroidKeyStore not available"), which is expected and
     * caught by the test. The point of the sentinel is to confirm the call
     * ordering, not to drive a successful classification.
     */
    private object SoftwareSecretKey : SecretKey {
        override fun getAlgorithm(): String = "AES"
        override fun getFormat(): String = "RAW"
        override fun getEncoded(): ByteArray = ByteArray(32)
    }

    /** A key under V1 or V2, for the probes whose KeyInfo the test states. */
    private object QuickKey : SecretKey {
        override fun getAlgorithm(): String = "AES"
        override fun getFormat(): String = "RAW"
        override fun getEncoded(): ByteArray = ByteArray(32)
    }

    /** The auth store key, for the probes whose KeyInfo the test states. */
    private object AuthStoreKey : SecretKey {
        override fun getAlgorithm(): String = "AES"
        override fun getFormat(): String = "RAW"
        override fun getEncoded(): ByteArray = ByteArray(32)
    }

    private companion object {
        /**
         * The alias under which EncryptedAuthPrefsModule keeps the auth store key: that of
         * MasterKeys.AES256_GCM_SPEC, which is MasterKey.DEFAULT_MASTER_KEY_ALIAS in
         * androidx.security:security-crypto.
         */
        const val AUTH_STORE_KEY_ALIAS = "_androidx_security_master_key_"
    }
}
