package com.monroeworld.dirduo.pair

import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager

/**
 * This device's permanent identity: a key pair with a self-signed certificate.
 * On Android it lives in AndroidKeyStore, so the private key can't be copied off the device.
 */
class Identity(keyStore: KeyStore, alias: String, password: CharArray?) {
    val certificate = keyStore.getCertificate(alias) as X509Certificate
    val fingerprint: String = fingerprintOf(certificate)

    val sslContext: SSLContext = run {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, password)
        SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, arrayOf(PinnedLater), null) }
    }
}

fun fingerprintOf(cert: X509Certificate): String =
    MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }

/**
 * There is no certificate authority between two phones, so chain checks mean nothing here.
 * TLS still proves the peer holds the key for the certificate it shows. WHO that is gets decided
 * right after the handshake, by comparing fingerprints. Never use this context without that check.
 */
private object PinnedLater : X509ExtendedTrustManager() {
    private fun check(chain: Array<out X509Certificate>?) {
        if (chain.isNullOrEmpty()) throw CertificateException("Peer sent no certificate")
    }
    override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) = check(c)
    override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) = check(c)
    override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, s: Socket?) = check(c)
    override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, s: Socket?) = check(c)
    override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, e: SSLEngine?) = check(c)
    override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, e: SSLEngine?) = check(c)
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Finishes the handshake (modern TLS only) and returns the peer's fingerprint. */
internal fun SSLSocket.handshakeFingerprint(): String {
    enabledProtocols = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
    startHandshake()
    return fingerprintOf(session.peerCertificates[0] as X509Certificate)
}
