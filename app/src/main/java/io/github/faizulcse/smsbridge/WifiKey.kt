package io.github.faizulcse.smsbridge

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

/**
 * The phone's identity on Wi-Fi: an EC P-256 key made once in the Android Keystore (it never leaves the phone) and its
 * self-signed certificate. Computers pin the certificate's SHA-256 fingerprint; there is no certificate authority.
 */
object WifiKey {
    private const val ALIAS = "sms-bridge-wifi"

    private fun store(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Synchronized
    private fun ensure(ks: KeyStore) {
        if (ks.containsAlias(ALIAS)) return
        val now = System.currentTimeMillis()
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        kpg.initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                // TLS 1.3 signs with SHA-256; TLS 1.2 stacks may hash first and ask for NONE.
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setCertificateSubject(X500Principal("CN=SMS Bridge"))
                .setCertificateSerialNumber(BigInteger(63, SecureRandom()))
                .setCertificateNotBefore(Date(now - DAY))
                .setCertificateNotAfter(Date(now + 30 * 365 * DAY))
                .build(),
        )
        kpg.generateKeyPair()
    }

    fun certificate(): X509Certificate {
        val ks = store()
        ensure(ks)
        return ks.getCertificate(ALIAS) as X509Certificate
    }

    /** SHA-256 of the certificate, lowercase hex: what computers pin. */
    fun fingerprint(): String = MessageDigest.getInstance("SHA-256").digest(certificate().encoded).joinToString("") { "%02x".format(it) }

    /** What the user compares at pairing: the fingerprint's first 6 hex, upper case. */
    fun checkCode(fingerprint: String = fingerprint()): String = fingerprint.take(6).uppercase()

    /** A TLS context that serves the Keystore key; the private key stays in the Keystore (signing happens there). */
    fun sslContext(): SSLContext {
        val ks = store()
        ensure(ks)
        val chain = arrayOf(ks.getCertificate(ALIAS) as X509Certificate)
        val key = ks.getKey(ALIAS, null) as PrivateKey
        val km = object : X509ExtendedKeyManager() {
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
            override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
            override fun getCertificateChain(alias: String?) = chain
            override fun getPrivateKey(alias: String?) = key
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        }
        return SSLContext.getInstance("TLS").apply { init(arrayOf(km), null, null) }
    }

    private const val DAY = 24L * 60 * 60 * 1000
}
