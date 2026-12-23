package com.roufsyed.onekey.core.security

import android.app.Application
import android.app.KeyguardManager
import android.content.SharedPreferences
import android.util.Base64
import com.roufsyed.onekey.core.domain.model.AuthFailure
import com.roufsyed.onekey.core.domain.model.isWrongCredential
import com.roufsyed.onekey.testing.SimulatedDiskPrefs
import com.roufsyed.onekey.testing.TestCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.ProviderException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The stored copies of the vault key ([VaultKeyCopies]): the format of the password copy, the
 * three proofs that a new password check and copy pass before they are handed out, how the
 * quick copy opens without creating a Keystore key and how it is sealed, and which failures
 * count as clearly broken.
 *
 * The password copy's format is pinned from outside: the tests seal and open copies with
 * javax.crypto alone, by the layout the class KDoc gives (0x01, a 12-byte IV, AES-256-GCM
 * under HKDF-Expand(K, "1key-vault-key-wrap-v1") with the AAD "1key-vk-pw-v1" || 0x01).
 *
 * Robolectric runs at API 34 and has no AndroidKeyStore, so [TestCrypto] stands in for the
 * Keystore and for Argon2id. Its K ignores the Argon2id parameters, so with it the parameter
 * proof is about the values a spec stores; [RecordingCrypto], whose K depends on them, shows
 * that K is derived with the spec's parameters, and sees the plaintexts that opening a
 * password copy gives. The API level that decides how a missing alias counts, and whether the
 * upgraded key may be used, is passed to the constructor that the tests use; one test goes
 * through the constructor that Hilt uses, with Robolectric's KeyguardManager.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VaultKeyCopiesTest {

    private val prefs = SimulatedDiskPrefs()
    private val guard = AuthStoreGuard(prefs)
    private val crypto = TestCrypto()
    private val password = "correct horse battery staple".toCharArray()
    private val vaultKeyBytes = ByteArray(32) { (it * 7 + 3).toByte() }
    private val vaultKey: SecretKey get() = SecretKeySpec(vaultKeyBytes, "AES")
    private val standardParams = KdfPreset.STANDARD.toKdfParams()
    private val standard = PasswordCopySpec.forParams(KDF_LEGACY_ARGON2ID, standardParams)

    private fun copies(sdkInt: Int = 34, deviceSecure: () -> Boolean = { true }) =
        VaultKeyCopies(prefs, crypto, sdkInt, deviceSecure)

    // ── Password copy: format ────────────────────────────────────────────────

    @Test fun roundTrip() {
        val copies = copies()
        val material = copies.buildPasswordMaterial(password, null, standard, vaultKey)
        val k = keyOf(material)

        val opened = copies.openPasswordCopyFrom(material.passwordCopy, k)

        assertTrue("The copy opens, got $opened", opened is CopyOpen.Opened)
        opened as CopyOpen.Opened
        assertArrayEquals("to the vault key", vaultKeyBytes, opened.key.encoded)
        assertEquals(CopySource.PASSWORD, opened.source)
        assertSame("The spec to store is the one given", standard, material.spec)
        assertEquals("VALID", crypto.decryptString(verifierParts(material.verifier).second, k))

        // And from the auth store, once a save put it there.
        assertTrue(guard.commit(copies.putPasswordCopy(AuthChanges(), material.passwordCopy)))
        assertEquals(material.passwordCopy, prefs.onDisk()[SP_VK_PW_COPY])
        val fromStore = copies.openPasswordCopy(k)
        assertTrue("The stored copy opens, got $fromStore", fromStore is CopyOpen.Opened)
        assertArrayEquals(vaultKeyBytes, (fromStore as CopyOpen.Opened).key.encoded)
    }

    @Test fun format_isTheDocumentedLayout_readFromOutside() {
        val material = copies().buildPasswordMaterial(password, null, standard, vaultKey)
        val k = keyOf(material)

        assertEquals("61 bytes are 84 Base64 characters, without a line break", 84, material.passwordCopy.length)
        val blob = Base64.decode(material.passwordCopy, Base64.NO_WRAP)
        assertEquals(61, blob.size)
        assertEquals("header", 0x01.toByte(), blob[0])
        val iv = blob.copyOfRange(1, 13)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, documentedKw(k), GCMParameterSpec(128, iv))
        cipher.updateAAD(DOCUMENTED_AAD)

        assertArrayEquals(vaultKeyBytes, cipher.doFinal(blob.copyOfRange(13, 61)))
    }

    @Test fun format_aCopySealedFromOutsideOpens() {
        val k = randomKey()
        val sealed = sealFromOutside(k, vaultKeyBytes, randomIv())

        val opened = copies().openPasswordCopyFrom(sealed, k)

        assertTrue("A copy in the documented format opens, got $opened", opened is CopyOpen.Opened)
        assertArrayEquals(vaultKeyBytes, (opened as CopyOpen.Opened).key.encoded)
    }

    @Test fun wrongK_isBroken() {
        val copies = copies()
        val material = copies.buildPasswordMaterial(password, null, standard, vaultKey)
        val otherPassword = crypto.deriveKeyFromPasswordArgon2id(
            "not the password".toCharArray(),
            verifierParts(material.verifier).first,
            standardParams,
        )

        // Never a wrong password: only the password check says that, and it comes first.
        for (wrong in listOf(otherPassword, randomKey())) {
            assertEquals(
                CopyOpen.Broken(clearly = true, reason = BrokenReason.TAG),
                copies.openPasswordCopyFrom(material.passwordCopy, wrong),
            )
        }
    }

    @Test fun tamperedHeader_failsTag() {
        val k = randomKey()
        val iv = randomIv()
        // Sealed with the header byte left out of the AAD, or another header byte in it, while
        // the copy still starts with 0x01: the tag must catch it.
        val withoutHeader = sealFromOutside(k, vaultKeyBytes, iv, aad = "1key-vk-pw-v1".toByteArray(Charsets.US_ASCII))
        val otherHeader = sealFromOutside(k, vaultKeyBytes, iv, aad = "1key-vk-pw-v1".toByteArray(Charsets.US_ASCII) + 0x02)
        val otherLabel = sealFromOutside(k, vaultKeyBytes, iv, aad = "1key-vk-pw-v2".toByteArray(Charsets.US_ASCII) + 0x01)

        for ((what, copy) in listOf("no header" to withoutHeader, "header 2" to otherHeader, "label v2" to otherLabel)) {
            assertEquals(what, CopyOpen.Broken(clearly = true, reason = BrokenReason.TAG), copies().openPasswordCopyFrom(copy, k))
        }
        // The same bytes with the documented AAD open, so it was the AAD that failed them.
        assertTrue(copies().openPasswordCopyFrom(sealFromOutside(k, vaultKeyBytes, iv), k) is CopyOpen.Opened)
    }

    @Test fun strictLength61() {
        val k = randomKey()
        val blob = Base64.decode(sealFromOutside(k, vaultKeyBytes, randomIv()), Base64.NO_WRAP)
        val cases = mapOf(
            "60 bytes" to blob.copyOf(60),
            "62 bytes" to blob + 0x00,
            "62 bytes, a valid copy with one byte more" to blob + blob[60],
            "the header alone" to byteArrayOf(0x01),
            "nothing" to ByteArray(0),
            "a header and an IV" to blob.copyOf(13),
        )
        for ((what, bytes) in cases) {
            assertEquals(
                what,
                CopyOpen.Broken(clearly = true, reason = BrokenReason.MALFORMED),
                copies().openPasswordCopyFrom(Base64.encodeToString(bytes, Base64.NO_WRAP), k),
            )
        }
        assertEquals(
            "An empty string",
            CopyOpen.Broken(clearly = true, reason = BrokenReason.MALFORMED),
            copies().openPasswordCopyFrom("", k),
        )
    }

    @Test fun strictParse_takesOnlyTheBase64ThatNoWrapMakes() {
        val k = randomKey()
        val copy = sealFromOutside(k, vaultKeyBytes, randomIv())
        // The last character before "==" carries 4 unused bits; changing them keeps the bytes.
        val last = copy[copy.length - 3]
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val otherBits = alphabet[alphabet.indexOf(last) xor 0x01]
        val variants = mapOf(
            "a line break at the end" to copy + "\n",
            "Base64.DEFAULT, with its line breaks" to Base64.encodeToString(Base64.decode(copy, Base64.NO_WRAP), Base64.DEFAULT),
            "no padding" to copy.dropLast(2),
            "a space inside" to copy.substring(0, 10) + " " + copy.substring(10),
            "other unused bits" to copy.substring(0, copy.length - 3) + otherBits + "==",
        )
        for ((what, variant) in variants) {
            // Android's decoder takes each of these, to the very bytes of the copy.
            assertArrayEquals(what, Base64.decode(copy, Base64.NO_WRAP), Base64.decode(variant, Base64.NO_WRAP))
            assertEquals(
                what,
                CopyOpen.Broken(clearly = true, reason = BrokenReason.MALFORMED),
                copies().openPasswordCopyFrom(variant, k),
            )
        }
        assertEquals(
            "Not Base64 at all",
            CopyOpen.Broken(clearly = true, reason = BrokenReason.MALFORMED),
            copies().openPasswordCopyFrom("A", k),
        )
    }

    @Test fun unknownVersion_isBroken() {
        val k = randomKey()
        val iv = randomIv()
        for (header in listOf(0x00, 0x02, 0x7f, 0xff).map { it.toByte() }) {
            // Sealed with the AAD that goes with that header, so only the header is unknown.
            val copy = sealFromOutside(
                k,
                vaultKeyBytes,
                iv,
                aad = "1key-vk-pw-v1".toByteArray(Charsets.US_ASCII) + header,
                header = header,
            )
            assertEquals(
                "header $header",
                CopyOpen.Broken(clearly = true, reason = BrokenReason.UNKNOWN_VERSION),
                copies().openPasswordCopyFrom(copy, k),
            )
        }
    }

    @Test fun aCopyNeverThrowsAndNeverOpensFromRandomBytes() {
        val k = randomKey()
        val random = SecureRandom()
        repeat(200) { round ->
            val bytes = ByteArray(round % 70).also(random::nextBytes)
            if (bytes.size == 61) bytes[0] = 0x01
            val result = copies().openPasswordCopyFrom(Base64.encodeToString(bytes, Base64.NO_WRAP), k)
            assertTrue("${bytes.size} random bytes: $result", result is CopyOpen.Broken && result.clearly)
        }
    }

    @Test fun absent_whenNoCopyIsStored() {
        assertEquals(CopyOpen.Absent, copies().openPasswordCopyFrom(null, randomKey()))
        assertEquals(CopyOpen.Absent, copies().openPasswordCopy(randomKey()))
    }

    @Test fun aStoreThatCannotBeRead_isNotClearlyBroken() {
        val material = copies().buildPasswordMaterial(password, null, standard, vaultKey)
        assertTrue(guard.commit(copies().putPasswordCopy(AuthChanges(), material.passwordCopy)))

        val unreadable = VaultKeyCopies(UnreadableKey(prefs, SP_VK_PW_COPY), crypto, 34) { true }

        assertEquals(
            CopyOpen.Broken(clearly = false, reason = BrokenReason.STORE_READ),
            unreadable.openPasswordCopy(keyOf(material)),
        )
    }

    @Test fun aPasswordCopyThatFailsToOpenOtherThanByItsTag_isNotClearlyBroken() {
        val material = copies().buildPasswordMaterial(password, null, standard, vaultKey)
        // KW cannot be made from a K without bytes: IllegalArgumentException, not a tag failure.
        val keyWithoutBytes = OtherKindOfKey(ByteArray(0))

        assertEquals(
            CopyOpen.Broken(clearly = false, reason = BrokenReason.OPEN_ERROR),
            copies().openPasswordCopyFrom(material.passwordCopy, keyWithoutBytes),
        )
    }

    @Test fun twoSeals_differ() {
        val copies = copies()
        val material = copies.buildPasswordMaterial(password, null, standard, vaultKey)
        val k = keyOf(material)
        // A second instance, as each start of the app makes one: IVs from a counter or a fixed
        // seed would repeat across the two, though not within one.
        val again = copies()

        val seals = (1..25).map { copies.sealPasswordCopyOnly(k, material.verifier, standard, vaultKey) } +
            (1..25).map { again.sealPasswordCopyOnly(k, material.verifier, standard, vaultKey) } +
            material.passwordCopy
        val ivs = seals.map { Base64.decode(it, Base64.NO_WRAP).copyOfRange(1, 13).toList() }

        assertEquals("Every seal of the same key under the same K differs", seals.size, seals.toSet().size)
        assertEquals("in its IV", seals.size, ivs.toSet().size)
        for (seal in seals) assertTrue(copies.openPasswordCopyFrom(seal, k) is CopyOpen.Opened)
        val other = copies.buildPasswordMaterial(password, null, standard, vaultKey)
        assertNotEquals("Two builds use two salts", verifierParts(material.verifier).first.toList(), verifierParts(other.verifier).first.toList())
    }

    // ── Password copy: the three proofs ──────────────────────────────────────

    @Test fun proofs_catchParamMismatch() {
        val custom = KdfParams(mCostKiB = 96 * 1024, tCost = 5, parallelism = 1)
        val mismatches = mapOf(
            "custom m stored in KiB" to PasswordCopySpec(KDF_V3_CUSTOM, custom, customMemoryMiB = 96 * 1024, customIterations = 5),
            "custom t stored wrong" to PasswordCopySpec(KDF_V3_CUSTOM, custom, customMemoryMiB = 96, customIterations = 4),
            "custom without its values" to PasswordCopySpec(KDF_V3_CUSTOM, custom),
            "custom with m only" to PasswordCopySpec(KDF_V3_CUSTOM, custom, customMemoryMiB = 96),
            "a preset with other parameters" to PasswordCopySpec(KDF_V3_HARDENED, standardParams),
            "a preset with custom values" to PasswordCopySpec(KDF_V3_STANDARD, standardParams, 64, 3),
            "PBKDF2, which never seals" to PasswordCopySpec(KDF_LEGACY_PBKDF2, standardParams),
            "an unknown version" to PasswordCopySpec(99, standardParams),
        )
        for ((what, spec) in mismatches) {
            val e = assertThrows(what, PasswordCopyProofException::class.java) {
                copies().buildPasswordMaterial(password, null, spec, vaultKey)
            }
            assertEquals(what, PasswordCopyProof.PARAMS, e.proof)
            assertNotAWrongPassword(e)
        }
    }

    @Test fun proofs_passForEveryVersionThatForParamsDescribes() {
        val cases = listOf(
            KDF_LEGACY_ARGON2ID to KdfPreset.STANDARD.toKdfParams(),
            KDF_V3_STANDARD to KdfPreset.STANDARD.toKdfParams(),
            KDF_V3_STANDARD_PLUS to KdfPreset.STANDARD_PLUS.toKdfParams(),
            KDF_V3_HARDENED to KdfPreset.HARDENED.toKdfParams(),
            KDF_V3_MAXIMUM to KdfPreset.MAXIMUM.toKdfParams(),
            KDF_V3_CUSTOM to KdfParams(mCostKiB = 96 * 1024, tCost = 5, parallelism = 1),
        )
        for ((version, params) in cases) {
            val spec = PasswordCopySpec.forParams(version, params)
            val material = copies().buildPasswordMaterial(password, null, spec, vaultKey)
            assertSame("version $version", spec, material.spec)
        }
        val custom = PasswordCopySpec.forParams(KDF_V3_CUSTOM, KdfParams(mCostKiB = 96 * 1024, tCost = 5, parallelism = 1))
        assertEquals("custom m is stored in MiB", 96, custom.customMemoryMiB)
        assertEquals(5, custom.customIterations)
        assertNull("a preset stores no custom values", PasswordCopySpec.forParams(KDF_V3_HARDENED, KdfPreset.HARDENED.toKdfParams()).customMemoryMiB)
        // A custom m that is not a whole number of MiB cannot be stored as it is: caught.
        val notWholeMiB = PasswordCopySpec.forParams(KDF_V3_CUSTOM, KdfParams(mCostKiB = 96 * 1024 + 512, tCost = 5, parallelism = 1))
        val e = assertThrows(PasswordCopyProofException::class.java) {
            copies().buildPasswordMaterial(password, null, notWholeMiB, vaultKey)
        }
        assertEquals(PasswordCopyProof.PARAMS, e.proof)
    }

    @Test fun proofs_catchAPasswordCheckThatDoesNotOpen() {
        val copies = copies()
        val material = copies.buildPasswordMaterial(password, null, standard, vaultKey)
        val k = keyOf(material)
        val otherCheck = copies.buildPasswordMaterial("another".toCharArray(), null, standard, vaultKey).verifier
        val notValid = encodeCheck(crypto.generateSalt(), crypto.encryptString("INVALID", k))
        val cases = mapOf(
            "the check of another password" to otherCheck,
            "a check that opens to another text" to notValid,
            "two parts" to otherCheck.substringBeforeLast(":"),
            "four parts" to "$otherCheck:AAAA",
            // Android's decoder skips characters outside the alphabet, so each part is empty.
            "empty parts" to "%%%:%%%:%%%",
            "parts that Android's decoder refuses" to "A:A:A",
        )
        for ((what, check) in cases) {
            val e = assertThrows(what, PasswordCopyProofException::class.java) {
                copies.sealPasswordCopyOnly(k, check, standard, vaultKey)
            }
            assertEquals(what, PasswordCopyProof.VERIFIER, e.proof)
            assertNotAWrongPassword(e)
        }
        // The stored check of this password passes.
        assertTrue(copies.openPasswordCopyFrom(copies.sealPasswordCopyOnly(k, material.verifier, standard, vaultKey), k) is CopyOpen.Opened)
    }

    @Test fun proofs_catchACopyThatDoesNotReopenToTheVaultKey() {
        val copies = copies()
        val material = copies.buildPasswordMaterial(password, null, standard, vaultKey)
        val k = keyOf(material)
        // A key of 16 bytes seals to 45 bytes, which the strict parse refuses; a key that is not
        // a SecretKeySpec seals, but sameKey never reads it.
        val cases = mapOf(
            "a 16-byte key" to SecretKeySpec(ByteArray(16) { 1 }, "AES"),
            "a key of another kind" to OtherKindOfKey(vaultKeyBytes.copyOf()),
        )
        for ((what, key) in cases) {
            val built = assertThrows(what, PasswordCopyProofException::class.java) {
                copies.buildPasswordMaterial(password, null, standard, key)
            }
            assertEquals(what, PasswordCopyProof.REOPEN, built.proof)
            val repaired = assertThrows(what, PasswordCopyProofException::class.java) {
                copies.sealPasswordCopyOnly(k, material.verifier, standard, key)
            }
            assertEquals(what, PasswordCopyProof.REOPEN, repaired.proof)
            assertNotAWrongPassword(built)
        }
    }

    @Test fun buildPasswordMaterial_derivesKOnce_andZeroesNoArrayItWasHanded() {
        val secretKey = ByteArray(16) { (it + 40).toByte() }
        val passwordBefore = password.copyOf()
        val secretKeyBefore = secretKey.copyOf()
        val before = crypto.argon2idCalls.get()

        val material = copies().buildPasswordMaterial(password, secretKey, standard, vaultKey)

        assertEquals("One Argon2id derivation", 1, crypto.argon2idCalls.get() - before)
        assertArrayEquals("The password is its owner's to zero", passwordBefore, password)
        assertArrayEquals("So is the Secret Key", secretKeyBefore, secretKey)
        val k = keyOf(material, secretKey)
        val repairBefore = crypto.argon2idCalls.get()
        copies().sealPasswordCopyOnly(k, material.verifier, standard, vaultKey)
        assertEquals("A repair derives nothing", 0, crypto.argon2idCalls.get() - repairBefore)
    }

    @Test fun buildPasswordMaterial_derivesKWithTheSpecsParameters() {
        // Not Standard: a derivation with the default parameters must not pass for these.
        val specs = listOf(
            PasswordCopySpec.forParams(KDF_V3_STANDARD_PLUS, KdfPreset.STANDARD_PLUS.toKdfParams()),
            PasswordCopySpec.forParams(KDF_V3_HARDENED, KdfPreset.HARDENED.toKdfParams()),
            PasswordCopySpec.forParams(KDF_V3_CUSTOM, KdfParams(mCostKiB = 96 * 1024, tCost = 5, parallelism = 1)),
        )
        for (spec in specs) {
            for (secretKey in listOf(null, ByteArray(16) { (it + 40).toByte() })) {
                val what = "version ${spec.kdfVersion}, Secret Key ${secretKey != null}"
                val crypto = RecordingCrypto()
                val copies = VaultKeyCopies(SimulatedDiskPrefs(), crypto, 34) { true }

                val material = copies.buildPasswordMaterial(password, secretKey, spec, vaultKey)

                assertEquals(what, listOf(spec.params), crypto.derivedWith.toList())
                // An unlock resolves the values that the spec stores and derives K again: the
                // check opens under that K, and so does the copy.
                val stored = kdfParamsForStoredVersion(spec.kdfVersion) {
                    checkNotNull(spec.customMemoryMiB) to checkNotNull(spec.customIterations)
                }
                val (salt, check) = verifierParts(material.verifier)
                val k = if (secretKey == null) {
                    crypto.deriveKeyFromPasswordArgon2id(password, salt, stored)
                } else {
                    crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(password, secretKey, salt, stored)
                }
                assertEquals(what, "VALID", crypto.decryptString(check, k))
                val opened = copies.openPasswordCopyFrom(material.passwordCopy, k)
                assertArrayEquals(what, vaultKeyBytes, (opened as CopyOpen.Opened).key.encoded)
            }
        }
    }

    @Test fun withSecretKey_theCopyNeedsTheSecretKey() {
        val secretKey = ByteArray(16) { (it + 40).toByte() }
        val material = copies().buildPasswordMaterial(password, secretKey, standard, vaultKey)

        assertEquals(
            "K from the password alone",
            CopyOpen.Broken(clearly = true, reason = BrokenReason.TAG),
            copies().openPasswordCopyFrom(material.passwordCopy, keyOf(material)),
        )
        val withSecretKey = copies().openPasswordCopyFrom(material.passwordCopy, keyOf(material, secretKey))
        assertArrayEquals(vaultKeyBytes, (withSecretKey as CopyOpen.Opened).key.encoded)
    }

    /**
     * The copies that keys hand out. [everyPlaintextThatOpeningAPasswordCopyGives_isZeroed] checks
     * the plaintexts that decrypt hands out.
     */
    @Test fun everyCopyOfTheVaultKeysBytesIsZeroed() {
        val key = RecordingKey(vaultKeyBytes)
        val copies = copies()

        val material = copies.buildPasswordMaterial(password, null, standard, key)
        val k = RecordingKey(keyOf(material).encoded)
        copies.sealPasswordCopyOnly(keyOf(material), material.verifier, standard, key)
        copies.openPasswordCopyFrom(material.passwordCopy, k)
        copies.sealQuickCopy(key, QuickSealMode.STRICT)

        assertTrue("The vault key's bytes were read", key.handedOut.isNotEmpty())
        assertTrue("and each copy zeroed", key.handedOut.all { copy -> copy.all { it == 0.toByte() } })
        // Opening reads K once, in CryptoManager.deriveSubkey, which zeroes that copy.
        assertEquals(1, k.handedOut.size)
        assertTrue(k.handedOut.single().all { it == 0.toByte() })
        assertArrayEquals("The key itself keeps its bytes", vaultKeyBytes, key.bytes())
    }

    @Test fun everyPlaintextThatOpeningAPasswordCopyGives_isZeroed() {
        val crypto = RecordingCrypto()
        val copies = VaultKeyCopies(SimulatedDiskPrefs(), crypto, 34) { true }

        // Each of these opens a password copy once: the proof of a build, the proof of a
        // repair, and an open.
        val material = copies.buildPasswordMaterial(password, null, standard, vaultKey)
        val k = crypto.deriveKeyFromPasswordArgon2id(password, verifierParts(material.verifier).first, standard.params)
        copies.sealPasswordCopyOnly(k, material.verifier, standard, vaultKey)
        val opened = copies.openPasswordCopyFrom(material.passwordCopy, k)

        val vaultKeyPlaintexts = crypto.decrypted.filter { (aad, _) -> aad.contentEquals(DOCUMENTED_AAD) }.map { it.second }
        assertEquals("Three openings", 3, vaultKeyPlaintexts.size)
        assertTrue("and each plaintext zeroed", vaultKeyPlaintexts.all { plain -> plain.all { it == 0.toByte() } })
        assertArrayEquals("The key that opened holds its own copy", vaultKeyBytes, (opened as CopyOpen.Opened).key.encoded)
    }

    @Test fun aProofFailureIsNeverAWrongPassword() {
        val e = assertThrows(PasswordCopyProofException::class.java) {
            copies().buildPasswordMaterial(password, null, PasswordCopySpec(99, standardParams), vaultKey)
        }
        assertNotAWrongPassword(e)
    }

    // ── Quick copy: opening ──────────────────────────────────────────────────

    @Test fun openQuickCopy_opensThePairInUse() {
        val copies = copies()
        store(copies.sealQuickCopy(vaultKey, QuickSealMode.STRICT))

        val result = copies.openQuickCopy()

        assertEquals(QuickPair.V2, result.referencedPair)
        val opened = result.referenced as CopyOpen.Opened
        assertEquals(CopySource.QUICK_V2, opened.source)
        assertArrayEquals(vaultKeyBytes, opened.key.encoded)
        assertNull("The other pair is not tried", result.other)
        assertSame(opened, result.opened)
    }

    @Test fun openQuickCopy_neverCreatesKeys() {
        val copies = copies()
        val v2 = copies.sealQuickCopy(vaultKey, QuickSealMode.STRICT)
        val v1 = copies(sdkInt = 27).sealQuickCopy(vaultKey, QuickSealMode.STRICT)
        val created = crypto.keysCreated

        // Nothing stored yet.
        assertEquals(CopyOpen.Absent, copies.openQuickCopy().referenced)
        store(v1)
        store(v2)
        // Both pairs stored, each alias gone in turn, then both, then reported missing.
        crypto.loseAlias(KEYSTORE_ALIAS_V2)
        assertTrue(copies.openQuickCopy().opened != null)
        crypto.loseAlias(KEYSTORE_ALIAS_V1)
        assertNull(copies.openQuickCopy().opened)
        assertNull(copies(sdkInt = 30).openQuickCopy().opened)
        prefs.edit().putBoolean(SP_KEYSTORE_UPGRADED, false).commit()
        assertNull(copies.openQuickCopy().opened)

        assertEquals("No key was created", created, crypto.keysCreated)
        assertNull(crypto.keyUnder(KEYSTORE_ALIAS_V1))
        assertNull(crypto.keyUnder(KEYSTORE_ALIAS_V2))
    }

    @Test fun openQuickCopy_triesOtherPairReadOnly() {
        val copies = copies()
        store(copies(sdkInt = 27).sealQuickCopy(vaultKey, QuickSealMode.STRICT))
        store(copies.sealQuickCopy(vaultKey, QuickSealMode.STRICT))
        val created = crypto.keysCreated
        crypto.loseAlias(KEYSTORE_ALIAS_V2)

        val result = copies.openQuickCopy()

        assertEquals(QuickPair.V2, result.referencedPair)
        assertEquals(CopyOpen.Broken(clearly = true, reason = BrokenReason.ALIAS_MISSING), result.referenced)
        val other = result.other as CopyOpen.Opened
        assertEquals(CopySource.QUICK_V1, other.source)
        assertArrayEquals(vaultKeyBytes, other.key.encoded)
        assertSame(other, result.opened)
        assertEquals("Read-only", created, crypto.keysCreated)
    }

    @Test fun openQuickCopy_triesTheUpgradedPairWhenTheLegacyPairIsInUseAndFails() {
        val copies = copies()
        store(copies.sealQuickCopy(vaultKey, QuickSealMode.STRICT))
        store(copies(sdkInt = 27).sealQuickCopy(vaultKey, QuickSealMode.STRICT))
        assertFalse(prefs.getBoolean(SP_KEYSTORE_UPGRADED, true))
        tamper(SP_WRAPPED_KEY_CT)

        val result = copies.openQuickCopy()

        assertEquals(QuickPair.V1, result.referencedPair)
        assertEquals(CopyOpen.Broken(clearly = true, reason = BrokenReason.TAG), result.referenced)
        assertEquals(CopySource.QUICK_V2, (result.other as CopyOpen.Opened).source)
    }

    @Test fun falseMissingAlias_api26to30_notClearlyBroken() {
        for (sdkInt in 26..34) {
            val prefs = SimulatedDiskPrefs()
            val crypto = TestCrypto()
            val copies = VaultKeyCopies(prefs, crypto, sdkInt) { true }
            val sealed = copies.sealQuickCopy(vaultKey, QuickSealMode.SIGN_UP)
            assertTrue(AuthStoreGuard(prefs).commit(copies.putQuickCopy(AuthChanges(), sealed)))
            crypto.falseMissing(sealed.pair.alias)

            val result = copies.openQuickCopy()

            assertEquals(
                "API $sdkInt",
                CopyOpen.Broken(clearly = sdkInt >= 31, reason = BrokenReason.ALIAS_MISSING),
                result.referenced,
            )
            assertEquals("API $sdkInt: the other pair", CopyOpen.Absent, result.other)
            // The key was there all along: the next open finds it.
            assertTrue("API $sdkInt: opens again", copies.openQuickCopy().referenced is CopyOpen.Opened)
        }
    }

    @Test fun aGoneAlias_api26to30_isNotClearlyBroken_either() {
        val copies = copies(sdkInt = 30)
        store(copies.sealQuickCopy(vaultKey, QuickSealMode.STRICT))
        crypto.loseAlias(KEYSTORE_ALIAS_V2)

        assertEquals(
            "On API 26-30 a key that is gone and a key that is not reported look the same",
            CopyOpen.Broken(clearly = false, reason = BrokenReason.ALIAS_MISSING),
            copies.openQuickCopy().referenced,
        )
    }

    @Test fun aTagFailureOrAHalfPair_isClearlyBroken() {
        val copies = copies()
        store(copies.sealQuickCopy(vaultKey, QuickSealMode.STRICT))
        tamper(SP_WRAPPED_KEY_CT_V2)
        assertEquals(CopyOpen.Broken(clearly = true, reason = BrokenReason.TAG), copies.openQuickCopy().referenced)

        assertTrue(guard.commit(AuthChanges().remove(SP_WRAPPED_KEY_IV_V2)))
        assertEquals(CopyOpen.Broken(clearly = true, reason = BrokenReason.MALFORMED), copies.openQuickCopy().referenced)

        assertTrue(guard.commit(AuthChanges().putString(SP_WRAPPED_KEY_IV_V2, "A")))
        assertEquals(
            "Not Base64",
            CopyOpen.Broken(clearly = true, reason = BrokenReason.MALFORMED),
            copies.openQuickCopy().referenced,
        )
    }

    @Test fun aStoreThatCannotBeReadOrAKeystoreThatThrows_isNotClearlyBroken() {
        store(copies().sealQuickCopy(vaultKey, QuickSealMode.STRICT))

        val throwingKeystore = object : CryptoManager() {
            override fun loadKeystoreKey(alias: String): SecretKey? = throw ProviderException("Keystore busy")
        }
        val result = VaultKeyCopies(prefs, throwingKeystore, 34) { true }.openQuickCopy()
        assertEquals(CopyOpen.Broken(clearly = false, reason = BrokenReason.KEYSTORE_ERROR), result.referenced)

        val unreadablePair = VaultKeyCopies(UnreadableKey(prefs, SP_WRAPPED_KEY_CT_V2), crypto, 34) { true }
        assertEquals(CopyOpen.Broken(clearly = false, reason = BrokenReason.STORE_READ), unreadablePair.openQuickCopy().referenced)

        val unreadable = VaultKeyCopies(UnreadableKey(prefs, SP_KEYSTORE_UPGRADED), crypto, 34) { true }.openQuickCopy()
        assertNull("Which pair is in use cannot be read", unreadable.referencedPair)
        assertEquals(CopyOpen.Broken(clearly = false, reason = BrokenReason.STORE_READ), unreadable.referenced)
        assertNull("and no pair is tried", unreadable.other)
    }

    @Test fun aQuickCopyWhoseKeystoreKeyTheCipherRefuses_isNotClearlyBroken() {
        store(copies().sealQuickCopy(vaultKey, QuickSealMode.STRICT))
        // The key loads, but the cipher refuses it as it starts: an InvalidKeyException, as
        // keystore2 gives for most failures to start an operation, UserNotAuthenticatedException
        // among them (KeyStoreCryptoOperationUtils.getExceptionForCipherInit, API 34).
        val refusedKey = object : CryptoManager() {
            override fun loadKeystoreKey(alias: String): SecretKey? = SecretKeySpec(ByteArray(7), "AES")
        }

        val result = VaultKeyCopies(prefs, refusedKey, 34) { true }.openQuickCopy()

        assertEquals(CopyOpen.Broken(clearly = false, reason = BrokenReason.OPEN_ERROR), result.referenced)
    }

    // ── Quick copy: sealing ──────────────────────────────────────────────────

    @Test fun sealQuick_usesTheUpgradedKeyFromApi28() {
        for (mode in QuickSealMode.entries) {
            for (sdkInt in listOf(28, 34)) {
                val crypto = TestCrypto()
                val sealed = VaultKeyCopies(SimulatedDiskPrefs(), crypto, sdkInt) { true }.sealQuickCopy(vaultKey, mode)
                assertEquals("$mode on API $sdkInt", QuickPair.V2, sealed.pair)
                assertEquals("$mode on API $sdkInt", listOf(KEYSTORE_ALIAS_V2), crypto.keysCreated)
            }
        }
    }

    @Test fun sealQuick_usesTheLegacyKeyBelowApi28() {
        // UPGRADE never uses the legacy key: see sealQuick_upgrade_neverUsesTheLegacyKey.
        for (mode in listOf(QuickSealMode.SIGN_UP, QuickSealMode.STRICT)) {
            val crypto = TestCrypto()
            val sealed = VaultKeyCopies(SimulatedDiskPrefs(), crypto, 27) { true }.sealQuickCopy(vaultKey, mode)
            assertEquals("$mode", QuickPair.V1, sealed.pair)
            assertEquals("$mode: the upgraded key is never tried", listOf(KEYSTORE_ALIAS_V1), crypto.keysCreated)
        }
    }

    @Test fun sealQuick_strict_noV1FallbackOnSecureDevice() {
        crypto.failUpgradedKey = true

        assertThrows(ProviderException::class.java) {
            copies(deviceSecure = { true }).sealQuickCopy(vaultKey, QuickSealMode.STRICT)
        }
        assertEquals("No legacy key was made", emptyList<String>(), crypto.keysCreated)
        assertNull(crypto.keyUnder(KEYSTORE_ALIAS_V1))
    }

    @Test fun sealQuick_strict_fallsBackToV1OnlyWithoutASecureLockScreen() {
        crypto.failUpgradedKey = true

        val sealed = copies(deviceSecure = { false }).sealQuickCopy(vaultKey, QuickSealMode.STRICT)

        assertEquals(QuickPair.V1, sealed.pair)
        store(sealed)
        assertArrayEquals(vaultKeyBytes, (copies().openQuickCopy().referenced as CopyOpen.Opened).key.encoded)
    }

    @Test fun sealQuick_upgrade_neverUsesTheLegacyKey() {
        // No upgraded key can be made, on a phone without a secure lock screen, where a strict
        // seal would take the legacy key; and below API 28 there is no upgraded key at all.
        crypto.failUpgradedKey = true

        assertThrows(ProviderException::class.java) {
            copies(deviceSecure = { false }).sealQuickCopy(vaultKey, QuickSealMode.UPGRADE)
        }
        assertThrows(IllegalStateException::class.java) {
            copies(sdkInt = 27, deviceSecure = { false }).sealQuickCopy(vaultKey, QuickSealMode.UPGRADE)
        }
        assertEquals("No legacy key was made", emptyList<String>(), crypto.keysCreated)
        assertNull(crypto.keyUnder(KEYSTORE_ALIAS_V1))
    }

    @Test fun sealQuick_signUp_fallsBackToV1() {
        crypto.failUpgradedKey = true
        val askedAboutTheLockScreen = AtomicInteger()

        val sealed = copies(deviceSecure = { askedAboutTheLockScreen.incrementAndGet(); true })
            .sealQuickCopy(vaultKey, QuickSealMode.SIGN_UP)

        assertEquals(QuickPair.V1, sealed.pair)
        assertEquals("Sign-up does not ask", 0, askedAboutTheLockScreen.get())
        store(sealed)
        assertArrayEquals(vaultKeyBytes, (copies().openQuickCopy().referenced as CopyOpen.Opened).key.encoded)
    }

    @Test fun sealQuick_provesTheCopyWithTheKeyThatALoadFinds() {
        // The upgraded key is made, but a load right after reports none: the proof must fail,
        // so a strict seal on a phone with a lock screen fails and a sign-up takes the legacy key.
        crypto.onKeyGenerated = { alias -> if (alias == KEYSTORE_ALIAS_V2) crypto.falseMissing(KEYSTORE_ALIAS_V2) }
        assertThrows(IllegalStateException::class.java) {
            copies(deviceSecure = { true }).sealQuickCopy(vaultKey, QuickSealMode.STRICT)
        }

        val freshCrypto = TestCrypto()
        freshCrypto.onKeyGenerated = { alias -> if (alias == KEYSTORE_ALIAS_V2) freshCrypto.falseMissing(KEYSTORE_ALIAS_V2) }
        val sealed = VaultKeyCopies(SimulatedDiskPrefs(), freshCrypto, 34) { true }.sealQuickCopy(vaultKey, QuickSealMode.SIGN_UP)
        assertEquals(QuickPair.V1, sealed.pair)
    }

    @Test fun theAppConstructorAsksKeyguardManagerAboutTheLockScreen() {
        val context = RuntimeEnvironment.getApplication()
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        crypto.failUpgradedKey = true
        val copies = VaultKeyCopies(prefs, crypto, context)

        keyguard.setIsDeviceSecure(true)
        assertThrows(ProviderException::class.java) { copies.sealQuickCopy(vaultKey, QuickSealMode.STRICT) }
        assertNull(crypto.keyUnder(KEYSTORE_ALIAS_V1))

        keyguard.setIsDeviceSecure(false)
        assertEquals(QuickPair.V1, copies.sealQuickCopy(vaultKey, QuickSealMode.STRICT).pair)
    }

    // ── Quick copy: saving and removing ──────────────────────────────────────

    @Test fun putQuickCopy_writesOnePairAndNamesIt_leavingTheOtherPair() {
        val v1 = copies(sdkInt = 27).sealQuickCopy(vaultKey, QuickSealMode.STRICT)
        store(v1)
        assertEquals(false, prefs.onDisk()[SP_KEYSTORE_UPGRADED])
        val v2 = copies().sealQuickCopy(vaultKey, QuickSealMode.STRICT)

        store(v2)

        val disk = prefs.onDisk()
        assertEquals(true, disk[SP_KEYSTORE_UPGRADED])
        assertEquals(v2.ciphertext, disk[SP_WRAPPED_KEY_CT_V2])
        assertEquals(v2.iv, disk[SP_WRAPPED_KEY_IV_V2])
        assertEquals("The legacy pair stays", v1.ciphertext, disk[SP_WRAPPED_KEY_CT])
        assertEquals(v1.iv, disk[SP_WRAPPED_KEY_IV])
    }

    @Test fun removeQuickCopy_removesFiveKeys() {
        store(copies(sdkInt = 27).sealQuickCopy(vaultKey, QuickSealMode.STRICT))
        store(copies().sealQuickCopy(vaultKey, QuickSealMode.STRICT))
        val material = copies().buildPasswordMaterial(password, null, standard, vaultKey)
        assertTrue(
            guard.commit(
                copies().putPasswordCopy(AuthChanges(), material.passwordCopy)
                    .putString(SP_PASSWORD_VERIFIER, material.verifier)
                    .putInt(SP_KDF_VERSION, material.spec.kdfVersion),
            ),
        )
        val keysBefore = crypto.keysCreated

        assertTrue(guard.commit(copies().removeQuickCopy(AuthChanges())))

        val disk = prefs.onDisk()
        for (key in listOf(SP_WRAPPED_KEY_CT, SP_WRAPPED_KEY_IV, SP_WRAPPED_KEY_CT_V2, SP_WRAPPED_KEY_IV_V2, SP_KEYSTORE_UPGRADED)) {
            assertFalse("$key is removed", key in disk)
        }
        assertEquals(setOf(SP_VK_PW_COPY, SP_PASSWORD_VERIFIER, SP_KDF_VERSION), disk.keys)
        assertEquals(CopyOpen.Absent, copies().openQuickCopy().referenced)
        assertEquals(CopyOpen.Absent, copies().openQuickCopy().other)
        assertEquals("No alias is touched", keysBefore, crypto.keysCreated)
        assertTrue(crypto.keyUnder(KEYSTORE_ALIAS_V1) != null && crypto.keyUnder(KEYSTORE_ALIAS_V2) != null)
    }

    @Test fun thePasswordCopyIsAStringKeyOfTheAuthStore() {
        assertEquals(AuthKeyType.STRING, AuthKeys.types[SP_VK_PW_COPY])
        assertEquals("vk_pw_copy", SP_VK_PW_COPY)
        assertThrows(IllegalArgumentException::class.java) { AuthChanges().putInt(SP_VK_PW_COPY, 1) }
    }

    // ── Shared ───────────────────────────────────────────────────────────────

    @Test fun sameKey_comparesEveryByteAndTheLength() {
        val copies = copies()
        val first = vaultKeyBytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val last = vaultKeyBytes.copyOf().also { it[31] = (it[31] + 1).toByte() }

        assertTrue(copies.sameKey(vaultKey, SecretKeySpec(vaultKeyBytes.copyOf(), "AES")))
        assertFalse("first byte", copies.sameKey(vaultKey, SecretKeySpec(first, "AES")))
        assertFalse("last byte", copies.sameKey(vaultKey, SecretKeySpec(last, "AES")))
        assertFalse("shorter", copies.sameKey(vaultKey, SecretKeySpec(vaultKeyBytes.copyOf(31), "AES")))
        assertFalse("longer", copies.sameKey(SecretKeySpec(vaultKeyBytes.copyOf(33), "AES"), vaultKey))
    }

    @Test fun sameKey_zeroesWhatItReads_andNeverReadsAnotherKindOfKey() {
        val copies = copies()
        val a = RecordingKey(vaultKeyBytes)
        val b = RecordingKey(vaultKeyBytes)
        assertTrue(copies.sameKey(a, b))
        assertEquals(1, a.handedOut.size)
        assertEquals(1, b.handedOut.size)
        assertTrue((a.handedOut + b.handedOut).all { copy -> copy.all { it == 0.toByte() } })
        assertArrayEquals(vaultKeyBytes, a.bytes())

        val other = OtherKindOfKey(vaultKeyBytes.copyOf())
        assertFalse(copies.sameKey(other, vaultKey))
        assertFalse(copies.sameKey(vaultKey, other))
        assertEquals("Its bytes are never read", 0, other.reads)
    }

    @Test fun logs_nameOnlyClassesEnumsAndBooleans() {
        ShadowLog.clear()
        val copies = copies()
        val material = copies.buildPasswordMaterial(password, null, standard, vaultKey)
        val k = keyOf(material)
        copies.openPasswordCopyFrom(material.passwordCopy, randomKey())
        copies.openPasswordCopyFrom(material.passwordCopy + "\n", k)
        assertThrows(PasswordCopyProofException::class.java) {
            copies.sealPasswordCopyOnly(k, "%%%:%%%:%%%", standard, vaultKey)
        }
        assertThrows(PasswordCopyProofException::class.java) {
            copies.buildPasswordMaterial(password, null, PasswordCopySpec(99, standardParams), vaultKey)
        }
        crypto.failUpgradedKey = true
        assertThrows(ProviderException::class.java) { copies.sealQuickCopy(vaultKey, QuickSealMode.STRICT) }
        store(copies(deviceSecure = { false }).sealQuickCopy(vaultKey, QuickSealMode.STRICT))
        crypto.failUpgradedKey = false
        store(copies(sdkInt = 27).sealQuickCopy(vaultKey, QuickSealMode.STRICT))
        assertTrue(guard.commit(AuthChanges().putBoolean(SP_KEYSTORE_UPGRADED, true).putString(SP_WRAPPED_KEY_CT_V2, "AAAA")))
        assertTrue(copies.openQuickCopy().other is CopyOpen.Opened)

        // A class name starts with a capital letter, so a number never passes for one.
        val className = """[A-Z][A-Za-z]*"""
        val allowed = listOf(
            Regex("""The (password copy|quick copy|quick copy V1|quick copy V2) did not open: [A-Z_]+, clearly broken: (true|false)(, $className)?"""),
            Regex("""The password check did not open in its proof: $className"""),
            Regex("""The KDF values to store do not resolve: $className"""),
            Regex("""A new password copy failed its [A-Z]+ proof"""),
            Regex("""The quick copy opened from the other pair, QUICK_V[12]"""),
            Regex("""The upgraded quick copy could not be made: $className; mode [A-Z_]+, legacy key allowed: (true|false)"""),
        )
        val logs = ShadowLog.getLogsForTag("VaultKeyCopies")
        assertTrue("Each failure above logs, got ${logs.size}", logs.size >= 8)
        for (log in logs) {
            assertNull("No exception is logged, only its class name: ${log.msg}", log.throwable)
            assertTrue("Only classes, enums and booleans: ${log.msg}", allowed.any { it.matches(log.msg) })
        }
    }

    @Test fun theStoredKdfVersionsResolveAsTheUnlockResolvesThem() {
        val presets = mapOf(
            KDF_LEGACY_ARGON2ID to KdfPreset.STANDARD,
            KDF_V3_STANDARD to KdfPreset.STANDARD,
            KDF_V3_STANDARD_PLUS to KdfPreset.STANDARD_PLUS,
            KDF_V3_HARDENED to KdfPreset.HARDENED,
            KDF_V3_MAXIMUM to KdfPreset.MAXIMUM,
        )
        for ((version, preset) in presets) {
            assertEquals("$version", preset.toKdfParams(), kdfParamsForStoredVersion(version) { error("not custom") })
        }
        val reads = AtomicInteger()
        assertEquals(
            KdfParams(mCostKiB = 96 * 1024, tCost = 5, parallelism = 1),
            kdfParamsForStoredVersion(KDF_V3_CUSTOM) { reads.incrementAndGet(); 96 to 5 },
        )
        assertEquals("The custom values are read once", 1, reads.get())
        for (unknown in listOf(KDF_LEGACY_PBKDF2, 2, 29, 35, -1)) {
            assertThrows("$unknown", IllegalStateException::class.java) {
                kdfParamsForStoredVersion(unknown) { 64 to 3 }
            }
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun store(sealed: SealedQuickCopy) {
        assertTrue(guard.commit(copies().putQuickCopy(AuthChanges(), sealed)))
    }

    /** Flips one bit of the Base64 value under [key], keeping it canonical Base64. */
    private fun tamper(key: String) {
        val bytes = Base64.decode(prefs.getString(key, null), Base64.NO_WRAP)
        bytes[0] = (bytes[0].toInt() xor 0x01).toByte()
        assertTrue(guard.commit(AuthChanges().putString(key, Base64.encodeToString(bytes, Base64.NO_WRAP))))
    }

    /** The salt and the sealed "VALID" of a password check, read as an unlock reads them. */
    private fun verifierParts(verifier: String): Pair<ByteArray, EncryptedData> {
        val parts = verifier.split(":")
        assertEquals(3, parts.size)
        return Base64.decode(parts[0], Base64.NO_WRAP) to
            EncryptedData(Base64.decode(parts[1], Base64.NO_WRAP), Base64.decode(parts[2], Base64.NO_WRAP))
    }

    /** K of [material], derived again from the password, its salt and [secretKey], as an unlock derives it. */
    private fun keyOf(material: PasswordMaterial, secretKey: ByteArray? = null): SecretKey {
        val salt = verifierParts(material.verifier).first
        return if (secretKey == null) {
            crypto.deriveKeyFromPasswordArgon2id(password, salt, material.spec.params)
        } else {
            crypto.deriveKeyFromPasswordWithSecretKeyArgon2id(password, secretKey, salt, material.spec.params)
        }
    }

    private fun encodeCheck(salt: ByteArray, sealed: EncryptedData): String =
        Base64.encodeToString(salt, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(sealed.ciphertext, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(sealed.iv, Base64.NO_WRAP)

    private fun randomKey(): SecretKey = SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "AES")

    private fun randomIv(): ByteArray = ByteArray(12).also(SecureRandom()::nextBytes)

    private fun assertNotAWrongPassword(e: Throwable) {
        assertFalse("Not counted as a wrong password", e.isWrongCredential())
        assertFalse(e is AuthFailure)
        assertNotEquals(AuthFailure.WrongMasterPassword().message, e.message)
    }

    /** A key like those the app holds, which keeps each copy of its bytes that it hands out. */
    private class RecordingKey(bytes: ByteArray) : SecretKeySpec(bytes, "AES") {
        val handedOut: MutableList<ByteArray> = CopyOnWriteArrayList()

        override fun getEncoded(): ByteArray = super.getEncoded().also { handedOut += it }

        /** Its bytes, read without being recorded. */
        fun bytes(): ByteArray = super.getEncoded()
    }

    /** A key of a kind other than [SecretKeySpec]: it hands out a copy of its bytes and counts the reads. */
    private class OtherKindOfKey(private val bytes: ByteArray) : SecretKey {
        var reads = 0

        override fun getAlgorithm() = "AES"

        override fun getFormat() = "RAW"

        override fun getEncoded(): ByteArray {
            reads++
            return bytes.copyOf()
        }
    }

    /**
     * The auth store with one key that cannot be read: its getters throw SecurityException, as
     * EncryptedSharedPreferences's do for a value that it cannot decrypt (security-crypto 1.1.0,
     * getDecryptedObject). Every other read, and every write, goes to [store].
     */
    private class UnreadableKey(private val store: SharedPreferences, private val key: String) :
        SharedPreferences by store {

        override fun getString(key: String, defValue: String?): String? =
            if (key == this.key) unreadable() else store.getString(key, defValue)

        override fun getBoolean(key: String, defValue: Boolean): Boolean =
            if (key == this.key) unreadable() else store.getBoolean(key, defValue)

        private fun unreadable(): Nothing = throw SecurityException("Could not decrypt value.")
    }

    /**
     * Argon2id's stand-in where [TestCrypto] cannot serve: its K comes from the password, the
     * salt, the Secret Key and every [KdfParams] field (as BackupEncryptionV5Test's stand-in
     * does), and it records the parameters of each derivation in [derivedWith]. It also keeps
     * each plaintext that [decrypt] hands out, with its AAD, in [decrypted], so a test can check
     * that the code zeroed it. It has no Keystore, so it serves the password copy only.
     */
    private class RecordingCrypto : CryptoManager() {
        val derivedWith: MutableList<KdfParams> = CopyOnWriteArrayList()
        val decrypted: MutableList<Pair<ByteArray?, ByteArray>> = CopyOnWriteArrayList()

        override fun deriveKeyFromPasswordArgon2id(password: CharArray, salt: ByteArray, params: KdfParams): SecretKey =
            keyFor(password, salt, null, params)

        override fun deriveKeyFromPasswordWithSecretKeyArgon2id(
            password: CharArray,
            secretKey: ByteArray,
            salt: ByteArray,
            params: KdfParams,
        ): SecretKey = keyFor(password, salt, secretKey, params)

        override fun decrypt(data: EncryptedData, key: SecretKey, aad: ByteArray?): ByteArray =
            super.decrypt(data, key, aad).also { decrypted += aad?.copyOf() to it }

        private fun keyFor(password: CharArray, salt: ByteArray, secretKey: ByteArray?, params: KdfParams): SecretKey {
            derivedWith += params
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(String(password).toByteArray(Charsets.UTF_8))
            digest.update(salt)
            secretKey?.let(digest::update)
            for (field in intArrayOf(params.mCostKiB, params.tCost, params.parallelism, params.hashLengthBytes)) {
                digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(field).array())
            }
            return SecretKeySpec(digest.digest(), "AES")
        }
    }

    private companion object {
        /** The AAD that the class KDoc of [VaultKeyCopies] gives for format 1. */
        val DOCUMENTED_AAD = "1key-vk-pw-v1".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x01)

        /** KW as the format defines it, HKDF-Expand(K, "1key-vault-key-wrap-v1") for 32 bytes, made here with javax.crypto. */
        fun documentedKw(k: SecretKey): SecretKey {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(k.encoded, "HmacSHA256"))
            val t1 = mac.doFinal("1key-vault-key-wrap-v1".toByteArray(Charsets.UTF_8) + byteArrayOf(0x01))
            return SecretKeySpec(t1, "AES")
        }

        /** A password copy sealed with javax.crypto alone, by the documented layout unless told otherwise. */
        fun sealFromOutside(
            k: SecretKey,
            vaultKey: ByteArray,
            iv: ByteArray,
            aad: ByteArray = DOCUMENTED_AAD,
            header: Byte = 0x01,
        ): String {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, documentedKw(k), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return Base64.encodeToString(byteArrayOf(header) + iv + cipher.doFinal(vaultKey), Base64.NO_WRAP)
        }
    }
}
