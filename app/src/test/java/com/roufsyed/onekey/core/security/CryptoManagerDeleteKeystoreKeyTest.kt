package com.roufsyed.onekey.core.security

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreException
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [CryptoManager.deleteKeystoreKey] on API 31+: it calls deleteEntry without asking
 * containsAlias first, so a delete that fails reaches the caller instead of being skipped.
 *
 * Robolectric registers no AndroidKeyStore (CryptoManagerStrongBoxFallbackTest), so each test
 * registers a JCA provider of its own whose KeyStore "AndroidKeyStore" records the calls made
 * to it and answers containsAlias with false, as the Keystore does on any error. The provider
 * is removed after each test, so no other test finds it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CryptoManagerDeleteKeystoreKeyTest {

    private val keystore = RecordingKeyStoreSpi()

    @Before fun registerTheKeystore() {
        check(Security.addProvider(TestKeystoreProvider(keystore)) != -1) { "$PROVIDER_NAME is registered already" }
    }

    @After fun removeTheKeystore() {
        Security.removeProvider(PROVIDER_NAME)
    }

    @Test fun api31_deletesWithoutAskingWhetherTheAliasHoldsAKey() {
        CryptoManager().deleteKeystoreKey(KEYSTORE_ALIAS_V1)

        assertEquals(listOf("deleteEntry($KEYSTORE_ALIAS_V1)"), keystore.calls)
    }

    @Test fun api31_aDeleteThatFailsReachesTheCaller() {
        val failure = KeyStoreException("Simulated: the Keystore failed")
        keystore.deleteError = failure

        val thrown = assertThrows(KeyStoreException::class.java) {
            CryptoManager().deleteKeystoreKey(KEYSTORE_ALIAS_V2)
        }

        assertSame(failure, thrown)
        assertEquals(listOf("deleteEntry($KEYSTORE_ALIAS_V2)"), keystore.calls)
    }

    /**
     * A provider whose only service is the KeyStore "AndroidKeyStore", which is [spi]. Made with
     * the constructor that takes the version as a number: the one that takes it as a string is
     * not on the compile classpath of the unit tests.
     */
    private class TestKeystoreProvider(spi: KeyStoreSpi) :
        Provider(PROVIDER_NAME, 1.0, "The AndroidKeyStore of CryptoManagerDeleteKeystoreKeyTest") {
        init {
            putService(
                object : Provider.Service(this, "KeyStore", "AndroidKeyStore", spi.javaClass.name, null, null) {
                    override fun newInstance(constructorParameter: Any?): Any = spi
                },
            )
        }
    }

    /**
     * A KeyStore that holds no entry. It records each containsAlias and deleteEntry in
     * [calls], answers containsAlias with false, and throws [deleteError] from deleteEntry
     * when that is set.
     */
    private class RecordingKeyStoreSpi : KeyStoreSpi() {
        val calls: MutableList<String> = CopyOnWriteArrayList()

        @Volatile var deleteError: KeyStoreException? = null

        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit

        override fun engineContainsAlias(alias: String): Boolean {
            calls += "containsAlias($alias)"
            return false
        }

        override fun engineDeleteEntry(alias: String) {
            calls += "deleteEntry($alias)"
            deleteError?.let { throw it }
        }

        override fun engineGetKey(alias: String, password: CharArray?): Key? = null

        override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null

        override fun engineGetCertificate(alias: String): Certificate? = null

        override fun engineGetCreationDate(alias: String): Date? = null

        override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<Certificate>?) {
            unused()
        }

        override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<Certificate>?) {
            unused()
        }

        override fun engineSetCertificateEntry(alias: String, cert: Certificate) {
            unused()
        }

        override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()

        override fun engineSize(): Int = 0

        override fun engineIsKeyEntry(alias: String): Boolean = false

        override fun engineIsCertificateEntry(alias: String): Boolean = false

        override fun engineGetCertificateAlias(cert: Certificate): String? = null

        override fun engineStore(stream: OutputStream?, password: CharArray?) {
            unused()
        }

        private fun unused(): Nothing = throw UnsupportedOperationException("Not used by deleteKeystoreKey")
    }

    private companion object {
        const val PROVIDER_NAME = "OneKeyTestAndroidKeyStore"
    }
}
