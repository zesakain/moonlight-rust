package com.limelight.ui.host

import android.content.Context
import android.util.Base64
import com.limelight.nvstream.jni.MoonBridge
import java.io.ByteArrayInputStream
import java.io.File
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager

/**
 * Pure-Kotlin client X.509 identity manager replacing `AndroidCryptoProvider.java`.
 *
 * Uses the exact same `filesDir/client.crt` (PEM) and `filesDir/client.key` (PKCS8 DER)
 * files so existing Sunshine/Apollo pairings remain valid without re-pairing.
 */
class ClientIdentity(context: Context) {
    private val certFile = File(context.filesDir, "client.crt")
    private val keyFile = File(context.filesDir, "client.key")

    @Volatile
    private var cert: X509Certificate? = null

    @Volatile
    private var key: PrivateKey? = null

    @Volatile
    private var pemCertBytes: ByteArray? = null

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (cert != null && key != null && pemCertBytes != null) return true
        if (loadFromDisk()) return true
        return generateAndSave()
    }

    fun getCertificate(): X509Certificate {
        ensureLoaded()
        return requireNotNull(cert) { "Client certificate unavailable" }
    }

    fun getPrivateKey(): PrivateKey {
        ensureLoaded()
        return requireNotNull(key) { "Client private key unavailable" }
    }

    fun getClientCertPem(): String {
        ensureLoaded()
        return String(requireNotNull(pemCertBytes), StandardCharsets.UTF_8)
    }

    fun getClientKeyPem(): String {
        val der = getPrivateKey().encoded
        return encodePem("PRIVATE KEY", der)
    }

    fun createSslContext(expectedServerCert: X509Certificate? = null): Pair<SSLContext, X509TrustManager> {
        ensureLoaded()
        val clientCert = getCertificate()
        val clientKey = getPrivateKey()

        // Custom X509KeyManager unconditionally presents the self-signed client certificate
        // to Sunshine/Apollo (Android's default KeyManagerFactory refuses when issuers list is empty).
        val keyManager = object : X509KeyManager {
            override fun chooseClientAlias(keyTypes: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String =
                "Limelight-RSA"
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
            override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(clientCert)
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun getPrivateKey(alias: String?): PrivateKey = clientKey
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        }

        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (expectedServerCert != null && chain.isNotEmpty()) {
                    if (!chain[0].encoded.contentEquals(expectedServerCert.encoded)) {
                        throw java.security.cert.CertificateException("Server certificate mismatch")
                    }
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(arrayOf<KeyManager>(keyManager), arrayOf<TrustManager>(trustManager), SecureRandom())
        }
        return sslContext to trustManager
    }

    private fun loadFromDisk(): Boolean {
        if (!certFile.exists() || !keyFile.exists()) return false
        return try {
            val certBytes = certFile.readBytes()
            val keyBytes = keyFile.readBytes()
            val cf = CertificateFactory.getInstance("X.509")
            val parsedCert = cf.generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
            val kf = KeyFactory.getInstance(parsedCert.publicKey.algorithm)
            val parsedKey = kf.generatePrivate(PKCS8EncodedKeySpec(keyBytes))
            cert = parsedCert
            key = parsedKey
            pemCertBytes = certBytes
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun generateAndSave(): Boolean {
        val generated = MoonBridge.generateClientKeyPair(null, null, null, 0) ?: return false
        val certPem = generated.clientCertPem ?: return false
        val keyPem = generated.clientKeyPem ?: return false
        val certBytes = certPem.toByteArray(StandardCharsets.UTF_8)
        val keyDer = decodePem(keyPem)
        val cf = CertificateFactory.getInstance("X.509")
        val parsedCert = cf.generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
        val kf = KeyFactory.getInstance(parsedCert.publicKey.algorithm)
        val parsedKey = kf.generatePrivate(PKCS8EncodedKeySpec(keyDer))
        cert = parsedCert
        key = parsedKey
        pemCertBytes = certBytes
        certFile.writeBytes(certBytes)
        keyFile.writeBytes(parsedKey.encoded)
        return true
    }

    companion object {
        fun decodePem(pem: String): ByteArray {
            val sb = StringBuilder()
            for (line in pem.lines()) {
                val trimmed = line.trim()
                if (trimmed.isNotEmpty() && !trimmed.startsWith("-----")) {
                    sb.append(trimmed)
                }
            }
            return Base64.decode(sb.toString(), Base64.DEFAULT)
        }

        fun encodePem(type: String, der: ByteArray): String {
            val b64 = Base64.encodeToString(der, Base64.NO_WRAP)
            val sb = StringBuilder()
            sb.append("-----BEGIN ").append(type).append("-----\n")
            var i = 0
            while (i < b64.length) {
                sb.append(b64, i, minOf(i + 64, b64.length)).append('\n')
                i += 64
            }
            sb.append("-----END ").append(type).append("-----\n")
            return sb.toString()
        }

        fun parseServerCertPem(pem: String?): X509Certificate? {
            if (pem.isNullOrBlank()) return null
            return try {
                val cf = CertificateFactory.getInstance("X.509")
                cf.generateCertificate(ByteArrayInputStream(pem.toByteArray(StandardCharsets.UTF_8))) as X509Certificate
            } catch (_: Exception) {
                null
            }
        }
    }
}
