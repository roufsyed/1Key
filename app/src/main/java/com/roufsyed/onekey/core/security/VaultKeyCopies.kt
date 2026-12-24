package com.roufsyed.onekey.core.security

import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Base64
import android.util.Log
import androidx.annotation.ChecksSdkIntAtLeast
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

private const val TAG = "VaultKeyCopies"

/** The HKDF info of KW, the key that seals the password copy. Differs from the field and title labels. */
private const val HKDF_VAULT_KEY_WRAP_INFO = "1key-vault-key-wrap-v1"

/** The first byte of a password copy in format 1, the only format this build writes or reads. */
private const val PW_COPY_FORMAT_V1: Byte = 0x01
private const val PW_COPY_IV_BYTES = 12
private const val PW_COPY_KEY_BYTES = 32
private const val PW_COPY_TAG_BYTES = 16

/** A password copy in format 1, decoded: header, IV, the sealed vault key and its tag. 61 bytes. */
private const val PW_COPY_BYTES = 1 + PW_COPY_IV_BYTES + PW_COPY_KEY_BYTES + PW_COPY_TAG_BYTES

/** The AAD of a password copy in format 1: these ASCII bytes, then the header byte, so the tag covers the header. */
private const val PW_COPY_AAD_LABEL = "1key-vk-pw-v1"

/** What the password check seals; an unlock compares the opened text with it. */
private const val VERIFIER_TEXT = "VALID"

/**
 * The Argon2id parameters that a stored kdf_version code stands for. For [KDF_V3_CUSTOM]
 * they come from [customMemoryMiBAndIterations], which gives kdf_custom_m in MiB and
 * kdf_custom_t and is called only for that code. Throws [IllegalStateException] for every
 * other code, PBKDF2's 0 among them, which has no Argon2id parameters.
 *
 * AuthRepositoryImpl derives the key of the password check with these parameters, and
 * [VaultKeyCopies] checks with this same function that the values a new password copy's
 * spec stores give the parameters that its K was derived with ([PasswordCopyProof.PARAMS]),
 * so the two cannot drift apart. KdfMigrator still keeps a copy of its own (paramsForVersion).
 */
internal fun kdfParamsForStoredVersion(
    kdfVersion: Int,
    customMemoryMiBAndIterations: () -> Pair<Int, Int>,
): KdfParams = when (kdfVersion) {
    KDF_LEGACY_ARGON2ID, KDF_V3_STANDARD -> KdfPreset.STANDARD.toKdfParams()
    KDF_V3_STANDARD_PLUS -> KdfPreset.STANDARD_PLUS.toKdfParams()
    KDF_V3_HARDENED -> KdfPreset.HARDENED.toKdfParams()
    KDF_V3_MAXIMUM -> KdfPreset.MAXIMUM.toKdfParams()
    KDF_V3_CUSTOM -> {
        val (mMiB, tCost) = customMemoryMiBAndIterations()
        KdfParams(mCostKiB = mMiB * 1024, tCost = tCost, parallelism = 1)
    }
    else -> error("Unknown KDF version: $kdfVersion")
}

/** Where a copy of the vault key that opened came from. */
enum class CopySource { PASSWORD, QUICK_V1, QUICK_V2 }

/** Why a copy of the vault key did not open. */
enum class BrokenReason {
    /**
     * Not in the form that 1Key writes. A password copy: not the Base64 that NO_WRAP makes of
     * its bytes, or not 61 bytes. A quick copy: half of a pair, or Base64 that Android's
     * decoder refuses.
     */
    MALFORMED,

    /** The first byte of a password copy names a format that this build does not know. */
    UNKNOWN_VERSION,

    /** AES-GCM refused the tag: the copy was not sealed with this key, or its bytes changed. */
    TAG,

    /**
     * A password copy opened to a key that is not 32 bytes long. Format 1's fixed length rules
     * this out, so no copy gives it; the check stays as the format's own rule for the key.
     */
    WRONG_KEY_LENGTH,

    /** The Keystore reports no key under the alias of a quick copy. */
    ALIAS_MISSING,

    /** The auth store could not read the copy. */
    STORE_READ,

    /** Loading the Keystore key of a quick copy threw. */
    KEYSTORE_ERROR,

    /** Opening the copy threw something other than a tag failure. */
    OPEN_ERROR,
}

/** What an attempt to open one copy of the vault key gave. */
sealed interface CopyOpen {

    /** The copy opened to [key]. */
    class Opened(val key: SecretKey, val source: CopySource) : CopyOpen

    /** The auth store holds no such copy. */
    data object Absent : CopyOpen

    /**
     * The copy did not open. [clearly] is true only when it never will: it is missing in part or
     * malformed, its GCM tag fails, or, on API 31+, its Keystore alias holds no key. Only such a
     * copy may be sealed again, by a caller allowed to. Any other failure may pass, so nothing
     * is repaired and nothing is deleted for it.
     */
    data class Broken(val clearly: Boolean, val reason: BrokenReason) : CopyOpen
}

/** The two stored pairs of the quick copy: the Keystore alias that wraps each one, and its keys in the auth store. */
enum class QuickPair(val alias: String, val ciphertextKey: String, val ivKey: String, val source: CopySource) {
    /** The legacy alias, without the unlocked-device flag. */
    V1(KEYSTORE_ALIAS_V1, SP_WRAPPED_KEY_CT, SP_WRAPPED_KEY_IV, CopySource.QUICK_V1),

    /** The upgraded alias, with the unlocked-device flag (API 28+). */
    V2(KEYSTORE_ALIAS_V2, SP_WRAPPED_KEY_CT_V2, SP_WRAPPED_KEY_IV_V2, CopySource.QUICK_V2),
    ;

    val other: QuickPair get() = if (this == V1) V2 else V1
}

/**
 * What [VaultKeyCopies.openQuickCopy] found: what the pair that ks_upgraded names gave and,
 * when that pair did not open, what the other pair gave.
 *
 * @property referencedPair the pair that ks_upgraded names; null when ks_upgraded could not
 *   be read, and then neither pair was tried.
 * @property referenced what [referencedPair] gave: whether the quick copy in use is absent,
 *   opens, or is broken, and how clearly.
 * @property other what the other pair gave when [referenced] did not open; null when it was
 *   not tried.
 */
class QuickCopyOpen(
    val referencedPair: QuickPair?,
    val referenced: CopyOpen,
    val other: CopyOpen?,
) {
    /** The copy that opened: the referenced pair's, else the other pair's; null when neither opened. */
    val opened: CopyOpen.Opened?
        get() = referenced as? CopyOpen.Opened ?: other as? CopyOpen.Opened
}

/** When [VaultKeyCopies.sealQuickCopy] may use the legacy alias. */
enum class QuickSealMode {
    /**
     * Sign-up, where nothing references either alias yet: the upgraded alias on API 28+, and
     * the legacy alias after any failure there, as sign-up has always done.
     */
    SIGN_UP,

    /**
     * Every seal after sign-up but the move off the legacy alias ([UPGRADE]): the upgraded
     * alias on API 28+, and the legacy alias only below API 28, or when the phone has no
     * secure lock screen and the upgraded alias failed. Otherwise the seal fails.
     */
    STRICT,

    /**
     * The move of a quick copy from the legacy alias to the upgraded alias: the upgraded alias
     * only, never the legacy alias, whose key the copy being moved still needs. The seal fails
     * when the upgraded alias gives no proven copy, and below API 28.
     */
    UPGRADE,
}

/** A quick copy sealed and proven by [VaultKeyCopies.sealQuickCopy], in Base64 (NO_WRAP), for [VaultKeyCopies.putQuickCopy]. */
class SealedQuickCopy(val pair: QuickPair, val ciphertext: String, val iv: String)

/**
 * The KDF of a password check and its password copy: the kdf_version code, the Argon2id
 * parameters that K is derived with, and, for [KDF_V3_CUSTOM] only, the values that the auth
 * store keeps of those parameters, kdf_custom_m in MiB and kdf_custom_t. A caller stores
 * exactly these values with the check and the copy. [PasswordCopyProof.PARAMS] checks that
 * they give [params] again through [kdfParamsForStoredVersion].
 */
class PasswordCopySpec(
    val kdfVersion: Int,
    val params: KdfParams,
    val customMemoryMiB: Int? = null,
    val customIterations: Int? = null,
) {
    companion object {
        /**
         * The spec of K derived with [params] under [kdfVersion]. For [KDF_V3_CUSTOM] it holds
         * the values to store: m in MiB, the unit AuthRepositoryImpl and KdfMigrator read it
         * in, and t.
         */
        fun forParams(kdfVersion: Int, params: KdfParams): PasswordCopySpec =
            if (kdfVersion == KDF_V3_CUSTOM) {
                PasswordCopySpec(kdfVersion, params, params.mCostKiB / 1024, params.tCost)
            } else {
                PasswordCopySpec(kdfVersion, params)
            }
    }
}

/**
 * A password check and a password copy made from one derivation of K, both proven. The
 * caller stores [verifier] as password_verifier, [passwordCopy] as vk_pw_copy and the values
 * of [spec], all in one save.
 */
class PasswordMaterial(val verifier: String, val passwordCopy: String, val spec: PasswordCopySpec)

/** The three proofs that a password check and its copy pass before either is handed out. */
enum class PasswordCopyProof {
    /** The check, as encoded for the store, opens to "VALID" under K, and holds the salt K came from. */
    VERIFIER,

    /** The copy, from its encoded string, opens under K to a key equal to the vault key, compared in constant time. */
    REOPEN,

    /** The KDF values to store resolve, as an unlock resolves them, to the parameters that K was derived with. */
    PARAMS,
}

/**
 * A new password check or copy failed one of its proofs, so nothing was handed out. Never a
 * wrong password: the code that throws it checks nothing that the user typed.
 */
class PasswordCopyProofException(val proof: PasswordCopyProof) :
    IllegalStateException("A new password copy of the vault key failed its ${proof.name} proof")

/**
 * The stored copies of the vault key (VK), and the format of the password copy.
 *
 * **Password copy.** VK sealed with KW = HKDF-Expand(K, "1key-vault-key-wrap-v1")
 * ([CryptoManager.deriveSubkey]), where K is the Argon2id key of the password check: from the
 * master password, and the Secret Key while it is on. Format 1, stored as Base64 (NO_WRAP)
 * under [SP_VK_PW_COPY]:
 *
 *     0x01 || iv (12 bytes) || AES-256-GCM(KW, iv, AAD, VK)
 *     AAD = ASCII "1key-vk-pw-v1" || 0x01
 *
 * 61 bytes in all. Every seal draws a new IV from SecureRandom. The parse is strict: only the
 * Base64 that NO_WRAP makes of the bytes it holds, the header 0x01, exactly 61 bytes, and a
 * 32-byte key inside. Anything else is a broken copy, never a wrong password: only the tag of
 * the password check itself says that a password is wrong, and an unlock must check it before
 * it opens this copy. AEADBadTagException is a BadPaddingException, so a caller must never map
 * a failure here to the wrong-password text.
 *
 * **Quick copy.** VK wrapped by a Keystore key: the pair under [QuickPair.V2], whose alias has
 * the unlocked-device flag, or under [QuickPair.V1]; ks_upgraded names the one in use.
 *
 * Nothing here takes the auth lock or saves: a caller holds [AuthStoreGuard.mutex] and puts
 * what this hands out into its own [AuthChanges]. Every copy of VK's bytes that this code reads
 * is zeroed before it returns or throws, and it never reads KW's bytes itself; the bytes
 * inside a [SecretKeySpec] cannot be zeroed. The password and Secret Key arrays a caller
 * passes are never zeroed here: their owners zero them. Logs name classes, enums and booleans
 * only.
 *
 * Hilt uses the other constructor, which passes the phone's API level and asks KeyguardManager
 * whether the phone has a secure lock screen.
 */
@Singleton
class VaultKeyCopies internal constructor(
    private val authPrefs: SharedPreferences,
    private val crypto: CryptoManager,
    private val sdkInt: Int,
    private val deviceSecure: () -> Boolean,
) {

    @Inject constructor(
        @Named("auth") authPrefs: SharedPreferences,
        crypto: CryptoManager,
        @ApplicationContext context: Context,
    ) : this(authPrefs, crypto, Build.VERSION.SDK_INT, { hasSecureLockScreen(context) })

    private val random = SecureRandom()

    // ── Password copy ─────────────────────────────────────────────────────────

    /**
     * Makes a password check and a password copy of [vaultKey] from one derivation of K with a
     * new salt, and hands them out only once all three [PasswordCopyProof]s passed. K comes from
     * [password] and, when not null, [secretKey], with [spec]'s parameters.
     *
     * All or nothing: the check is never handed out without its proven copy, so no caller can
     * store one without the other by mistake. A caller that may go on without a copy makes its
     * password check another way when this throws.
     *
     * @throws PasswordCopyProofException when a proof failed. Nothing was handed out.
     * @throws Exception what deriving K, sealing the check or sealing the copy threw. Nothing
     *   was handed out.
     */
    fun buildPasswordMaterial(
        password: CharArray,
        secretKey: ByteArray?,
        spec: PasswordCopySpec,
        vaultKey: SecretKey,
    ): PasswordMaterial {
        val salt = crypto.generateSalt()
        val k = if (secretKey != null) {
            crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(password, secretKey, salt, spec.params)
        } else {
            crypto.deriveKeyFromPasswordArgon2id(password, salt, spec.params)
        }
        val sealed = crypto.encryptString(VERIFIER_TEXT, k)
        val verifier = Base64.encodeToString(salt, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(sealed.ciphertext, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(sealed.iv, Base64.NO_WRAP)
        val passwordCopy = sealAndProve(k, verifier, salt, spec, vaultKey)
        return PasswordMaterial(verifier, passwordCopy, spec)
    }

    /**
     * Seals a new password copy of [vaultKey] under [k], the key of the password check
     * [storedVerifier], and makes no check of its own: for a vault whose check stays as it is,
     * a repair of the password copy alone, or for a check that the caller made from [k] and
     * stores with the copy, as KdfMigrator.migrateTo does. The same proofs as
     * [buildPasswordMaterial], with that check and [spec], the KDF values stored with it,
     * except that the [PasswordCopyProof.VERIFIER] proof does not check the salt: the caller
     * must make sure that [storedVerifier] holds the salt that [k] was derived with.
     *
     * @return the password copy, for [putPasswordCopy].
     * @throws PasswordCopyProofException when a proof failed. Nothing was handed out.
     * @throws Exception what sealing the copy threw. Nothing was handed out.
     */
    fun sealPasswordCopyOnly(
        k: SecretKey,
        storedVerifier: String,
        spec: PasswordCopySpec,
        vaultKey: SecretKey,
    ): String = sealAndProve(k, storedVerifier, expectedSalt = null, spec = spec, vaultKey = vaultKey)

    /**
     * Opens the password copy that the auth store holds, with KW from [k], the key of a
     * password check that has just accepted the password. A store that cannot be read gives a
     * [CopyOpen.Broken] that is not clearly broken. See [openPasswordCopyFrom].
     */
    fun openPasswordCopy(k: SecretKey): CopyOpen {
        val encoded = try {
            authPrefs.getString(SP_VK_PW_COPY, null)
        } catch (e: Exception) {
            return broken("password copy", clearly = false, BrokenReason.STORE_READ, e)
        }
        return openPasswordCopyFrom(encoded, k)
    }

    /**
     * Opens [encoded], a password copy, with KW from [k]. Null is [CopyOpen.Absent]. A copy that
     * is not in format 1 as the class KDoc gives it, or whose tag fails, is clearly broken; any
     * other failure is not. Never throws for the copy, and never says that the password is wrong.
     */
    fun openPasswordCopyFrom(encoded: String?, k: SecretKey): CopyOpen {
        if (encoded == null) return CopyOpen.Absent
        val what = "password copy"
        val blob = decodeCanonical(encoded)
            ?: return broken(what, clearly = true, BrokenReason.MALFORMED)
        if (blob.isEmpty()) return broken(what, clearly = true, BrokenReason.MALFORMED)
        if (blob[0] != PW_COPY_FORMAT_V1) return broken(what, clearly = true, BrokenReason.UNKNOWN_VERSION)
        if (blob.size != PW_COPY_BYTES) return broken(what, clearly = true, BrokenReason.MALFORMED)
        val iv = blob.copyOfRange(1, 1 + PW_COPY_IV_BYTES)
        val ciphertext = blob.copyOfRange(1 + PW_COPY_IV_BYTES, PW_COPY_BYTES)
        var plain: ByteArray? = null
        return try {
            val kw = crypto.deriveSubkey(k, HKDF_VAULT_KEY_WRAP_INFO)
            val opened = crypto.decrypt(EncryptedData(ciphertext, iv), kw, passwordCopyAad())
            plain = opened
            // After the 61-byte check the 48 sealed bytes can only open to 32: see WRONG_KEY_LENGTH.
            if (opened.size != PW_COPY_KEY_BYTES) {
                broken(what, clearly = true, BrokenReason.WRONG_KEY_LENGTH)
            } else {
                CopyOpen.Opened(SecretKeySpec(opened, "AES"), CopySource.PASSWORD)
            }
        } catch (e: AEADBadTagException) {
            broken(what, clearly = true, BrokenReason.TAG, e)
        } catch (e: Exception) {
            broken(what, clearly = false, BrokenReason.OPEN_ERROR, e)
        } finally {
            plain?.fill(0)
        }
    }

    /** Puts [passwordCopy], a copy that passed its proofs, under vk_pw_copy in [changes]. */
    fun putPasswordCopy(changes: AuthChanges, passwordCopy: String): AuthChanges =
        changes.putString(SP_VK_PW_COPY, passwordCopy)

    /**
     * The one place where the [PasswordCopyProof]s run, for [buildPasswordMaterial] and
     * [sealPasswordCopyOnly]: seals a password copy of [vaultKey] under [k], then proves that
     * [verifier] opens under [k] (and holds [expectedSalt] when that is not null), that the copy
     * reopens to [vaultKey] from its encoded string, and that [spec]'s values give its parameters.
     */
    private fun sealAndProve(
        k: SecretKey,
        verifier: String,
        expectedSalt: ByteArray?,
        spec: PasswordCopySpec,
        vaultKey: SecretKey,
    ): String {
        val passwordCopy = sealPasswordCopy(k, vaultKey)
        requireProof(PasswordCopyProof.VERIFIER, verifierOpens(verifier, k, expectedSalt))
        requireProof(PasswordCopyProof.REOPEN, reopensTo(passwordCopy, k, vaultKey))
        requireProof(PasswordCopyProof.PARAMS, storedValuesGiveParams(spec))
        return passwordCopy
    }

    /** [vaultKey] sealed under KW from [k] in format 1, with a new IV, as Base64 (NO_WRAP). */
    private fun sealPasswordCopy(k: SecretKey, vaultKey: SecretKey): String {
        val kw = crypto.deriveSubkey(k, HKDF_VAULT_KEY_WRAP_INFO)
        val plain: ByteArray = vaultKey.encoded
        try {
            val iv = ByteArray(PW_COPY_IV_BYTES).also(random::nextBytes)
            val sealed = crypto.encryptWithIv(plain, kw, iv, passwordCopyAad())
            val blob = byteArrayOf(PW_COPY_FORMAT_V1) + iv + sealed.ciphertext
            return Base64.encodeToString(blob, Base64.NO_WRAP)
        } finally {
            plain.fill(0)
        }
    }

    /**
     * [PasswordCopyProof.VERIFIER]: [verifier], read the way an unlock reads password_verifier
     * (salt:ciphertext:iv, each part Base64), opens under [k] to "VALID", and holds
     * [expectedSalt] when that is not null.
     */
    private fun verifierOpens(verifier: String, k: SecretKey, expectedSalt: ByteArray?): Boolean = try {
        val parts = verifier.split(":")
        if (parts.size != 3) {
            false
        } else {
            val salt = Base64.decode(parts[0], Base64.NO_WRAP)
            val sealed = EncryptedData(
                ciphertext = Base64.decode(parts[1], Base64.NO_WRAP),
                iv = Base64.decode(parts[2], Base64.NO_WRAP),
            )
            (expectedSalt == null || salt.contentEquals(expectedSalt)) &&
                crypto.decryptString(sealed, k) == VERIFIER_TEXT
        }
    } catch (e: Exception) {
        Log.w(TAG, "The password check did not open in its proof: ${e.javaClass.simpleName}")
        false
    }

    /** [PasswordCopyProof.REOPEN]: [passwordCopy] opens under [k] from its encoded string to a key equal to [vaultKey]. */
    private fun reopensTo(passwordCopy: String, k: SecretKey, vaultKey: SecretKey): Boolean {
        val reopened = openPasswordCopyFrom(passwordCopy, k) as? CopyOpen.Opened ?: return false
        return sameKey(reopened.key, vaultKey)
    }

    /**
     * [PasswordCopyProof.PARAMS]: the values that [spec] stores give its parameters again,
     * through the resolver of the unlock. The custom values must be there for [KDF_V3_CUSTOM]
     * and only for it.
     */
    private fun storedValuesGiveParams(spec: PasswordCopySpec): Boolean {
        val custom = spec.kdfVersion == KDF_V3_CUSTOM
        val m = spec.customMemoryMiB
        val t = spec.customIterations
        if (custom != (m != null) || custom != (t != null)) return false
        val resolved = try {
            kdfParamsForStoredVersion(spec.kdfVersion) { checkNotNull(m) to checkNotNull(t) }
        } catch (e: Exception) {
            Log.w(TAG, "The KDF values to store do not resolve: ${e.javaClass.simpleName}")
            return false
        }
        return resolved == spec.params
    }

    private fun requireProof(proof: PasswordCopyProof, passed: Boolean) {
        if (!passed) {
            Log.w(TAG, "A new password copy failed its ${proof.name} proof")
            throw PasswordCopyProofException(proof)
        }
    }

    // ── Quick copy ────────────────────────────────────────────────────────────

    /**
     * Opens the quick copy without ever creating a Keystore key: it only calls
     * [CryptoManager.loadKeystoreKey], never a get-or-create, which would destroy a key that
     * the Keystore had only failed to report. First the pair that ks_upgraded names; when that
     * one does not open, the other pair, read-only as well. The vault key never changes, and
     * each set-up removes the pair it does not write, so a pair left from before holds the
     * same key.
     *
     * For each pair: no ciphertext and no IV is [CopyOpen.Absent]; one without the other, or
     * one that is not Base64, is clearly broken; a GCM tag failure is clearly broken; no key
     * under the alias is clearly broken on API 31+ only, where keystore2's getKey returns null
     * only when the key is not found, while on API 26-30 getKey also returns null when its call
     * to the keystore service fails; every other failure is not clearly broken.
     */
    fun openQuickCopy(): QuickCopyOpen {
        val referencedPair = try {
            if (authPrefs.getBoolean(SP_KEYSTORE_UPGRADED, false)) QuickPair.V2 else QuickPair.V1
        } catch (e: Exception) {
            return QuickCopyOpen(null, broken("quick copy", clearly = false, BrokenReason.STORE_READ, e), null)
        }
        val referenced = openPair(referencedPair)
        if (referenced is CopyOpen.Opened) return QuickCopyOpen(referencedPair, referenced, null)
        val other = openPair(referencedPair.other)
        if (other is CopyOpen.Opened) Log.i(TAG, "The quick copy opened from the other pair, ${other.source.name}")
        return QuickCopyOpen(referencedPair, referenced, other)
    }

    private fun openPair(pair: QuickPair): CopyOpen {
        val what = "quick copy ${pair.name}"
        val ciphertextText: String?
        val ivText: String?
        try {
            ciphertextText = authPrefs.getString(pair.ciphertextKey, null)
            ivText = authPrefs.getString(pair.ivKey, null)
        } catch (e: Exception) {
            return broken(what, clearly = false, BrokenReason.STORE_READ, e)
        }
        if (ciphertextText == null && ivText == null) return CopyOpen.Absent
        if (ciphertextText == null || ivText == null) return broken(what, clearly = true, BrokenReason.MALFORMED)
        val sealed = try {
            EncryptedData(
                ciphertext = Base64.decode(ciphertextText, Base64.NO_WRAP),
                iv = Base64.decode(ivText, Base64.NO_WRAP),
            )
        } catch (e: IllegalArgumentException) {
            return broken(what, clearly = true, BrokenReason.MALFORMED, e)
        }
        val keystoreKey = try {
            crypto.loadKeystoreKey(pair.alias)
        } catch (e: Exception) {
            return broken(what, clearly = false, BrokenReason.KEYSTORE_ERROR, e)
        } ?: return broken(what, clearly = sdkInt >= Build.VERSION_CODES.S, BrokenReason.ALIAS_MISSING)
        return try {
            CopyOpen.Opened(crypto.unwrapKey(sealed, keystoreKey), pair.source)
        } catch (e: AEADBadTagException) {
            broken(what, clearly = true, BrokenReason.TAG, e)
        } catch (e: Exception) {
            broken(what, clearly = false, BrokenReason.OPEN_ERROR, e)
        }
    }

    /**
     * Seals [vaultKey] as a quick copy, then proves it by opening it the way an unlock does:
     * with the key that [CryptoManager.loadKeystoreKey] now finds under the alias, not the key
     * object that sealed it. [mode] says when the legacy alias may be used.
     *
     * The caller holds the auth lock and must be allowed to make a key under the alias:
     * sign-up, where nothing references either alias yet; a PIN set that finds neither pair
     * stored, where nothing references either alias; or an operation in which the password
     * copy opened in this process and matched [vaultKey]. Getting the key may
     * generate one, and generating under an alias that still holds a key destroys that key.
     * A generation that fails can destroy it too: on API 26-30 the generator deletes the alias
     * before it generates and again when it fails, and on API 28-30 CryptoManager tries
     * StrongBox and then the TEE, deleting each time. So a failed seal never means that the
     * old key is still there.
     *
     * @return the proven copy, for [putQuickCopy].
     * @throws Exception what the last attempt threw, when no alias that [mode] allows gave a
     *   proven copy; [IllegalStateException] for [QuickSealMode.UPGRADE] below API 28, where
     *   it allows none.
     */
    fun sealQuickCopy(vaultKey: SecretKey, mode: QuickSealMode): SealedQuickCopy {
        if (upgradedKeyPossible()) {
            try {
                return provenQuickCopy(QuickPair.V2, vaultKey, crypto.createUpgradedKeystoreKey())
            } catch (e: Exception) {
                val legacyAllowed = when (mode) {
                    QuickSealMode.SIGN_UP -> true
                    QuickSealMode.STRICT -> !deviceSecure()
                    QuickSealMode.UPGRADE -> false
                }
                Log.w(
                    TAG,
                    "The upgraded quick copy could not be made: ${e.javaClass.simpleName}; " +
                        "mode ${mode.name}, legacy key allowed: $legacyAllowed",
                )
                if (!legacyAllowed) throw e
            }
        }
        check(mode != QuickSealMode.UPGRADE) { "The upgraded quick copy cannot be made below API 28" }
        return provenQuickCopy(QuickPair.V1, vaultKey, crypto.getOrCreateLegacyKeystoreKey())
    }

    private fun provenQuickCopy(pair: QuickPair, vaultKey: SecretKey, keystoreKey: SecretKey): SealedQuickCopy {
        val sealed = crypto.wrapKey(vaultKey, keystoreKey)
        val stored = crypto.loadKeystoreKey(pair.alias)
            ?: throw IllegalStateException("The Keystore reports no key under the alias of the new quick copy")
        check(sameKey(crypto.unwrapKey(sealed, stored), vaultKey)) {
            "The new quick copy does not open to the vault key"
        }
        return SealedQuickCopy(
            pair = pair,
            ciphertext = Base64.encodeToString(sealed.ciphertext, Base64.NO_WRAP),
            iv = Base64.encodeToString(sealed.iv, Base64.NO_WRAP),
        )
    }

    /**
     * Puts [sealed] in [changes] as the quick copy in use: its pair, and ks_upgraded naming it.
     * The other pair is left as it is: whether and when it goes is the caller's choice, and
     * its alias may be deleted only after a save that stopped referencing it.
     */
    fun putQuickCopy(changes: AuthChanges, sealed: SealedQuickCopy): AuthChanges =
        changes.putString(sealed.pair.ciphertextKey, sealed.ciphertext)
            .putString(sealed.pair.ivKey, sealed.iv)
            .putBoolean(SP_KEYSTORE_UPGRADED, sealed.pair == QuickPair.V2)

    /** Removes the whole quick copy in [changes]: both pairs and ks_upgraded, five keys. Deletes no alias. */
    fun removeQuickCopy(changes: AuthChanges): AuthChanges =
        changes.remove(SP_WRAPPED_KEY_CT)
            .remove(SP_WRAPPED_KEY_IV)
            .remove(SP_WRAPPED_KEY_CT_V2)
            .remove(SP_WRAPPED_KEY_IV_V2)
            .remove(SP_KEYSTORE_UPGRADED)

    // ── Shared ────────────────────────────────────────────────────────────────

    /**
     * Whether [a] and [b] hold the same bytes, compared by [constantTimeEquals] in a time that
     * depends on their lengths only. Only a [SecretKeySpec] is read, which hands out a copy of
     * its bytes; both copies are zeroed before this returns or throws. A key of another kind
     * is never the same: its bytes could be its own array, which zeroing would destroy.
     */
    fun sameKey(a: SecretKey, b: SecretKey): Boolean {
        var aBytes: ByteArray? = null
        var bBytes: ByteArray? = null
        try {
            aBytes = (a as? SecretKeySpec)?.encoded
            bBytes = (b as? SecretKeySpec)?.encoded
            return aBytes != null && bBytes != null && constantTimeEquals(aBytes, bBytes)
        } finally {
            aBytes?.fill(0)
            bBytes?.fill(0)
        }
    }

    @ChecksSdkIntAtLeast(api = Build.VERSION_CODES.P)
    private fun upgradedKeyPossible(): Boolean = sdkInt >= Build.VERSION_CODES.P

    private fun broken(what: String, clearly: Boolean, reason: BrokenReason, error: Exception? = null): CopyOpen.Broken {
        val cause = error?.let { ", ${it.javaClass.simpleName}" } ?: ""
        Log.w(TAG, "The $what did not open: ${reason.name}, clearly broken: $clearly$cause")
        return CopyOpen.Broken(clearly, reason)
    }
}

/** The AAD of a password copy in format 1: a new array each time, so no caller can change another's. */
private fun passwordCopyAad(): ByteArray =
    PW_COPY_AAD_LABEL.toByteArray(Charsets.US_ASCII) + byteArrayOf(PW_COPY_FORMAT_V1)

/**
 * [text] decoded from Base64, or null unless [text] is exactly what Base64 (NO_WRAP) makes of
 * the bytes it decodes to. android.util.Base64.decode skips every character outside the
 * alphabet, accepts missing padding and ignores the unused low bits of the last character, so
 * other strings decode to the same bytes; the strict parse takes only the one that 1Key writes.
 */
private fun decodeCanonical(text: String): ByteArray? {
    val bytes = try {
        Base64.decode(text, Base64.NO_WRAP)
    } catch (_: IllegalArgumentException) {
        return null
    }
    return if (Base64.encodeToString(bytes, Base64.NO_WRAP) == text) bytes else null
}

/**
 * Whether the phone has a secure lock screen (a PIN, pattern or password), as KeyguardManager
 * says. When it cannot be asked, the answer is yes, so a strict seal never falls back to the
 * legacy key on a phone that may have one. KeyguardManager itself answers no when its call to
 * the system fails, so its no is not a proof.
 */
private fun hasSecureLockScreen(context: Context): Boolean = try {
    context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure ?: true
} catch (_: Exception) {
    true
}
