package com.appcloner.work.data.cloner

import android.content.Context
import com.android.apksig.ApkSigner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Generates and persists a dedicated RSA-2048 PKCS12 signing identity in app-private storage
 * so cloned standalone APKs are signed consistently via Google's apksig (v1 + v2 + v3).
 */
class ClonerKeystoreManager(private val context: Context) {

    private val keystoreFile: File
        get() = File(context.filesDir, "cloner_release_key.p12")

    @Synchronized
    fun getSignerConfig(): ApkSigner.SignerConfig {
        val (privateKey, cert) = loadOrCreateKeyPair()
        return ApkSigner.SignerConfig.Builder("appcloner", privateKey, listOf(cert)).build()
    }

    private fun loadOrCreateKeyPair(): Pair<PrivateKey, X509Certificate> {
        val ks = KeyStore.getInstance("PKCS12")
        if (keystoreFile.exists()) {
            runCatching {
                keystoreFile.inputStream().use { ks.load(it, STORE_PASSWORD) }
                val key = ks.getKey(KEY_ALIAS, STORE_PASSWORD) as PrivateKey
                val cert = ks.getCertificate(KEY_ALIAS) as X509Certificate
                return key to cert
            }
        }

        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val keyPair = kpg.generateKeyPair()
        val cert = createSelfSignedX509Cert(keyPair.public.encoded, keyPair.private)

        ks.load(null, null)
        ks.setKeyEntry(KEY_ALIAS, keyPair.private, STORE_PASSWORD, arrayOf(cert))
        keystoreFile.outputStream().use { ks.store(it, STORE_PASSWORD) }

        return keyPair.private to cert
    }

    private fun createSelfSignedX509Cert(
        subjectPublicKeyInfoDer: ByteArray,
        privateKey: PrivateKey,
    ): X509Certificate {
        val serial = BigInteger(64, SecureRandom()).abs().max(BigInteger.ONE)
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 60 * 60 * 1000)
        val notAfter = Date(now + 25L * 365 * 24 * 60 * 60 * 1000)

        // OID 1.2.840.113549.1.1.11 = sha256WithRSAEncryption
        val sigAlgId = derSequence(
            derOid(byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B)),
            byteArrayOf(0x05, 0x00), // NULL
        )

        // CN=App Cloner
        val cnAttr = derSequence(
            derOid(byteArrayOf(0x55, 0x04, 0x03)), // 2.5.4.3
            derUtf8String("App Cloner"),
        )
        val rdnSet = derTag(0x31, cnAttr)
        val name = derSequence(rdnSet)

        val validity = derSequence(
            derUtcTime(notBefore),
            derUtcTime(notAfter),
        )

        val versionExplicit = derTag(0xA0.toInt(), derInteger(BigInteger.valueOf(2))) // v3

        val tbsCert = derSequence(
            versionExplicit,
            derInteger(serial),
            sigAlgId,
            name, // issuer
            validity,
            name, // subject
            subjectPublicKeyInfoDer,
        )

        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(privateKey)
        sig.update(tbsCert)
        val signatureBytes = sig.sign()

        val fullCertDer = derSequence(
            tbsCert,
            sigAlgId,
            derBitString(signatureBytes),
        )

        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(fullCertDer)) as X509Certificate
    }

    private fun derSequence(vararg parts: ByteArray): ByteArray = derTag(0x30, *parts)

    private fun derTag(tag: Int, vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        parts.forEach { body.write(it) }
        val payload = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(tag)
        writeDerLength(out, payload.size)
        out.write(payload)
        return out.toByteArray()
    }

    private fun derInteger(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return derTag(0x02, bytes)
    }

    private fun derOid(oidBytes: ByteArray): ByteArray = derTag(0x06, oidBytes)

    private fun derUtf8String(text: String): ByteArray = derTag(0x0C, text.toByteArray(Charsets.UTF_8))

    private fun derUtcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTag(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun derBitString(bytes: ByteArray): ByteArray {
        val padded = ByteArray(bytes.size + 1)
        padded[0] = 0x00 // 0 unused bits
        System.arraycopy(bytes, 0, padded, 1, bytes.size)
        return derTag(0x03, padded)
    }

    private fun writeDerLength(out: ByteArrayOutputStream, len: Int) {
        if (len < 128) {
            out.write(len)
        } else {
            val lenBytes = mutableListOf<Byte>()
            var temp = len
            while (temp > 0) {
                lenBytes.add(0, (temp and 0xFF).toByte())
                temp = temp ushr 8
            }
            out.write(0x80 or lenBytes.size)
            lenBytes.forEach { out.write(it.toInt()) }
        }
    }

    companion object {
        private const val KEY_ALIAS = "app_cloner_key"
        private val STORE_PASSWORD = "appcloner_p12_secret".toCharArray()
    }
}
