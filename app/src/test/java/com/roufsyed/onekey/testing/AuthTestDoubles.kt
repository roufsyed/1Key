package com.roufsyed.onekey.testing

import android.content.Context
import android.content.SharedPreferences
import com.roufsyed.onekey.core.security.CapacitySnapshot
import com.roufsyed.onekey.core.security.CryptoManager
import com.roufsyed.onekey.core.security.DeviceCapacityDetector
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V1
import com.roufsyed.onekey.core.security.KEYSTORE_ALIAS_V2
import com.roufsyed.onekey.core.security.KdfParams
import com.roufsyed.onekey.core.security.KdfPreset
import com.roufsyed.onekey.core.security.SecretKeyKeystoreWrapper
import com.roufsyed.onekey.feature.sync.domain.SyncEngine
import com.roufsyed.onekey.feature.sync.domain.SyncState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Test doubles for the tests that run the real auth code on Robolectric, in one
 * file so those tests can share them. Robolectric has no AndroidKeyStore, and
 * Argon2id needs a native library the host JVM lacks, so these stand in for the
 * Keystore keys, the Secret Key wrap and Argon2id. The file also holds a fixed
 * device capacity and a sync engine that never syncs.
 */

/** Counts PBKDF2 calls; stands in for the two Keystore keys and for Argon2id. */
internal class TestCrypto : CryptoManager() {
    val pbkdf2Calls = AtomicInteger()
    val legacyKey: SecretKey = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    val upgradedKey: SecretKey = SecretKeySpec(ByteArray(32) { (it + 64).toByte() }, "AES")
    @Volatile var failUpgradedKey = false
    @Volatile private var upgradedKeyMade = false

    override fun getOrCreateLegacyKeystoreKey(): SecretKey = legacyKey

    override fun createUpgradedKeystoreKey(): SecretKey {
        if (failUpgradedKey) throw java.security.ProviderException("No upgraded key in this test")
        upgradedKeyMade = true
        return upgradedKey
    }

    override fun loadKeystoreKey(alias: String): SecretKey? = when (alias) {
        KEYSTORE_ALIAS_V2 -> upgradedKey.takeIf { upgradedKeyMade }
        KEYSTORE_ALIAS_V1 -> legacyKey
        else -> null
    }

    override fun deriveKeyFromPassword(password: CharArray, salt: ByteArray): SecretKey {
        pbkdf2Calls.incrementAndGet()
        return super.deriveKeyFromPassword(password, salt)
    }

    override fun deriveKeyFromPasswordArgon2id(password: CharArray, salt: ByteArray): SecretKey =
        fastKey(password, salt, null)

    override fun deriveKeyFromPasswordArgon2id(password: CharArray, salt: ByteArray, params: KdfParams): SecretKey =
        fastKey(password, salt, null)

    override fun deriveKeyFromPasswordWithSecretKeyArgon2id(
        password: CharArray,
        secretKey: ByteArray,
        salt: ByteArray,
        params: KdfParams,
    ): SecretKey = fastKey(password, salt, secretKey)

    private fun fastKey(password: CharArray, salt: ByteArray, secretKey: ByteArray?): SecretKey {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(String(password).toByteArray())
        digest.update(salt)
        secretKey?.let(digest::update)
        return SecretKeySpec(digest.digest(), "AES")
    }
}

/** Keeps the Secret Key in memory in place of the Keystore wrap. */
internal class InMemorySkWrapper(prefs: SharedPreferences) : SecretKeyKeystoreWrapper(prefs) {
    private var held: ByteArray? = null

    override fun wrap(skRaw: ByteArray, targetVersion: Int): String {
        held = skRaw.copyOf()
        return "in-memory-v$targetVersion"
    }

    override fun unwrap(): ByteArray? = held?.copyOf()
}

internal class FixedCapacity(context: Context) : DeviceCapacityDetector(context) {
    override fun snapshot() = CapacitySnapshot(
        totalRamMb = 4_096L,
        isLowRamDevice = false,
        availableCores = 4,
        socModel = "unknown",
        maxArgon2MemoryMb = 256,
        recommendedPreset = KdfPreset.STANDARD,
        enabledPresets = setOf(KdfPreset.STANDARD),
    )
}

internal object NoSync : SyncEngine {
    override val state: StateFlow<SyncState> = MutableStateFlow(SyncState.Idle)

    override fun maybeTriggerSync(password: CharArray, secretKey: ByteArray?) {
        // The real engine consumes both buffers.
        password.fill(' ')
        secretKey?.fill(0)
    }

    override fun dismissChip() = Unit
}
